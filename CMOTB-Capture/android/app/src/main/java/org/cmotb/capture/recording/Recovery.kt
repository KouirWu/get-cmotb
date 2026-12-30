package org.cmotb.capture.recording

import android.media.MediaCodec
import android.media.MediaMuxer
import org.cmotb.capture.core.Clock
import org.cmotb.capture.core.EventLog
import org.cmotb.capture.core.IsoTime
import org.cmotb.capture.dataset.APP_VERSION
import org.cmotb.capture.dataset.CaptureMetadata
import org.cmotb.capture.dataset.DatasetStore
import org.cmotb.capture.dataset.JsonCodec
import org.cmotb.capture.dataset.ModalitySwitchDetails
import org.cmotb.capture.dataset.QualityReport
import org.cmotb.capture.dataset.RecordingIntegrityDetails
import org.cmotb.capture.dataset.RecordingJournal
import org.cmotb.capture.dataset.SwitchEventsFile
import org.cmotb.capture.dataset.TimestampCsv
import org.cmotb.capture.dataset.TimestampRow
import org.cmotb.capture.dataset.VideoTimestampGap
import org.cmotb.capture.protocol.VideoCodec
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.time.Instant
import java.util.Locale

/**
 * Re-packages the raw Annex-B stream of an interrupted recording into an MP4. Used at startup
 * when the previous process died (or MediaMuxer failed) and only raw_stream.*.tmp + timestamps.csv
 * remain. It never invents frames: only rows already written to timestamps.csv are muxed.
 */
object RecoveryRemuxer {
    fun remux(dir: File, journal: RecordingJournal, rows: List<TimestampRow>, codec: VideoCodec): Boolean {
        val sets = RecordingSession.parameterSetsFromJournal(journal)
        val width = journal.width
        val height = journal.height
        if (width == null || height == null || width <= 0 || height <= 0) return false
        if (!sets.isCompleteFor(codec)) return false
        val raw = File(dir, journal.rawFile ?: return false)
        if (!raw.isFile) return false

        // Only a contiguous prefix starting at frame_index 0 is valid for a sample table.
        val prefix = ArrayList<TimestampRow>()
        for ((i, row) in rows.withIndex()) {
            if (row.frameIndex != i || row.auSize <= 0) break
            prefix.add(row)
        }
        if (prefix.isEmpty()) return false
        if (!prefix.first().keyframe) return false
        val totalBytes = prefix.sumOf { it.auSize.toLong() }
        if (raw.length() < totalBytes) return false

        val part = File(dir, DatasetStore.VIDEO_PART_FILE)
        part.delete()
        val muxer = try {
            MediaMuxer(part.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (_: Throwable) {
            return false
        }
        var started = false
        try {
            val format = RecordingSession.buildMuxerFormat(codec, sets, width, height)
            val track = muxer.addTrack(format)
            muxer.start()
            started = true
            val firstPts = prefix.first().sourcePts
            RandomAccessFile(raw, "r").use { raf ->
                var offset = 0L
                for (row in prefix) {
                    val buf = ByteArray(row.auSize)
                    raf.seek(offset)
                    raf.readFully(buf)
                    offset += row.auSize
                    val info = MediaCodec.BufferInfo()
                    val ptsUs = ((row.sourcePts - firstPts) * 1_000_000L) / 90_000L
                    info.set(0, row.auSize, ptsUs, if (row.keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer.writeSampleData(track, ByteBuffer.wrap(buf), info)
                }
            }
            muxer.stop()
            started = false
            muxer.release()
            val target = File(dir, DatasetStore.VIDEO_FILE)
            target.delete()
            val renamed = part.renameTo(target)
            if (!renamed) runCatching { part.delete() }
            return renamed
        } catch (t: Throwable) {
            runCatching { if (started) muxer.stop() }
            runCatching { muxer.release() }
            runCatching { part.delete() }
            return false
        }
    }
}

/**
 * Startup recovery: any sequence directory left with a journal, a missing metadata.json, or a
 * "complete" claim without a video is marked/salvaged as incomplete — it must never be
 * presented as a normal completed recording.
 */
class RecoveryManager(
    private val store: DatasetStore,
    private val clock: Clock,
    private val log: EventLog,
) {
    data class Report(val scanned: Int, val recoveredSequences: List<String>, val messages: List<String>)

    fun run(): Report {
        val messages = ArrayList<String>()
        val recovered = ArrayList<String>()
        val dirs = store.sequenceDirs()
        for (dir in dirs) {
            try {
                val msg = process(dir)
                if (msg != null) {
                    messages.add(msg)
                    recovered.add(dir.name)
                }
            } catch (t: Throwable) {
                val msg = "recovery failed for ${dir.name}: ${t.javaClass.simpleName}: ${t.message}"
                messages.add(msg)
                log.error("recovery", msg)
            }
        }
        if (recovered.isNotEmpty()) {
            runCatching { store.rebuildIndex() }
            log.info("recovery", "startup recovery handled ${recovered.size} sequence(s): ${recovered.joinToString(", ")}")
        }
        return Report(dirs.size, recovered, messages)
    }

    private fun process(dir: File): String? {
        val journal = store.readJournal(dir)
        val metadata = store.readMetadata(dir)
        val video = File(dir, DatasetStore.VIDEO_FILE)
        val hasVideo = video.isFile && video.length() > 0
        val journalFile = File(dir, DatasetStore.JOURNAL_FILE)

        if (journal == null) {
            if (metadata == null) {
                if (dir.listFiles()?.isNotEmpty() != true) return null
                val m = CaptureMetadata(
                    sequenceId = dir.name,
                    dataQualityStatus = "incomplete",
                    recordingIntegrity = "incomplete",
                    videoFile = if (hasVideo) DatasetStore.VIDEO_FILE else null,
                    totalFrames = 0,
                    videoSizeBytes = if (hasVideo) video.length() else null,
                    notes = listOf(
                        "Orphan sequence directory found at startup without metadata.json or recording journal; marked incomplete. No frames can be trusted.",
                    ),
                )
                DatasetStore.writeAtomic(File(dir, DatasetStore.METADATA_FILE), JsonCodec.encode(m))
                log.warn("recovery", "${dir.name}: orphan directory without metadata/journal -> marked incomplete")
                return "${dir.name}: orphan directory marked incomplete"
            }
            if (metadata.recordingIntegrity == "complete" && !hasVideo) {
                val m = metadata.copy(recordingIntegrity = "incomplete", dataQualityStatus = "incomplete", videoFile = null, notes = metadata.notes + "Startup check: metadata claimed complete but video.mp4 is missing; marked incomplete.")
                DatasetStore.writeAtomic(File(dir, DatasetStore.METADATA_FILE), JsonCodec.encode(m))
                markQualityIncomplete(dir, metadata.sequenceId, "video.mp4 missing at startup check")
                log.warn("recovery", "${dir.name}: metadata claimed complete but video.mp4 is missing -> marked incomplete")
                return "${dir.name}: marked incomplete (video.mp4 missing)"
            }
            return null
        }

        // --- interrupted recording (journal present) ---
        val rows = if (File(dir, DatasetStore.TIMESTAMPS_FILE).isFile) {
            TimestampCsv.parse(File(dir, DatasetStore.TIMESTAMPS_FILE).readText())
        } else emptyList()
        val codec = VideoCodec.fromLabel(journal.codec) ?: VideoCodec.H264
        var remuxed = false
        if (!hasVideo && rows.isNotEmpty()) {
            remuxed = RecoveryRemuxer.remux(dir, journal, rows, codec)
        }
        val finalVideo = hasVideo || remuxed
        log.warn(
            "recovery",
            "${dir.name}: interrupted recording found (journal state=${journal.state}, rows=${rows.size}); video_ok=$finalVideo remuxed=$remuxed",
        )

        val seqId = dir.name
        val existingEvents: SwitchEventsFile? = runCatching {
            val f = File(dir, DatasetStore.SWITCH_FILE)
            if (f.isFile) JsonCodec.decode<SwitchEventsFile>(f.readText()) else null
        }.getOrNull()
        val eventList = existingEvents?.events ?: emptyList()
        val verifiedCount = eventList.count { it.verificationStatus == "verified" }
        val commandsSent = eventList.count { it.commandTimestamp != null }
        val commandsOk = eventList.count { it.responseStatus == "OK" }

        val stats = RecordingMath.stats(rows.map { it.sourcePts }, null)
        val anomalyDetails = countFlags(rows)
        val anomalies = rows.count { it.anomalyFlag.isNotBlank() }
        val gaps = rebuildGaps(rows)
        val recoveredNote = if (remuxed) {
            "Interrupted recording recovered at startup: video.mp4 was re-packaged (lossless, no re-encode) from raw Annex-B stream and timestamps.csv rows. Recording integrity is incomplete."
        } else if (hasVideo) {
            "Interrupted recording finalized at startup: existing video.mp4 was kept but metadata was missing or stale. Recording integrity is incomplete."
        } else {
            "Interrupted recording could not be recovered into a playable video; partial artifacts were kept for inspection. Recording integrity is incomplete."
        }

        val firstPts = rows.firstOrNull()?.sourcePts
        val lastPts = rows.lastOrNull()?.sourcePts
        val base: CaptureMetadata = metadata ?: run {
            val firstUtc = rows.firstOrNull()?.receiveUtc
            val epoch = parseUtc(firstUtc)
            CaptureMetadata(
                sequenceId = seqId,
                applicationVersion = APP_VERSION,
                capturedAtUtc = firstUtc,
                capturedAtLocal = epoch?.let { IsoTime.local(it, clock.zone()) },
                captureDate = epoch?.let { IsoTime.date(it, clock.zone()) },
                timezone = clock.zone().id,
                cameraIp = journal.cameraIp,
                rtspPort = journal.rtspPort,
                videoFile = if (finalVideo) DatasetStore.VIDEO_FILE else null,
                width = journal.width,
                height = journal.height,
                resolution = if (journal.width != null && journal.height != null) "${journal.width}x${journal.height}" else null,
                videoCodec = codec.label,
                videoCodecMime = codec.mime,
                targetFps = null,
                actualAverageFps = stats.actualAverageFps,
                totalFrames = rows.size,
                durationS = stats.durationS,
                frameIntervalMedianMs = stats.frameIntervalMedianMs,
                recordStartRequestedAtUtc = journal.startedAtUtc,
                firstFrameReceivedAtUtc = firstUtc,
                recordingStopRequestedAtUtc = null,
                initialModality = null,
                initialModalitySource = "unconfirmed",
                lastRequestedModality = eventList.lastOrNull()?.requestedModality,
                switchCount = eventList.size,
                verifiedSwitchCount = verifiedCount,
                modalityVerificationStatus = "unverified",
                captureMethod = "MANUAL",
                switchingMode = "MANUAL",
                autoPlan = null,
                storageFreeBytesAtStart = null,
                storageFreeBytesAtEnd = null,
                videoSizeBytes = if (finalVideo) File(dir, DatasetStore.VIDEO_FILE).length() else null,
                dataQualityStatus = "incomplete",
                recordingIntegrity = "incomplete",
                notes = listOf(
                    recoveredNote,
                    "Recovered from an interrupted recording (journal state=${journal.state}); operator context (model, operator id, categories, target fps) was not persisted before the interruption.",
                    "captured_at_utc is approximated from the first frame's receive_utc; the exact write wall time was lost.",
                ),
            )
        }
        val updatedMeta = base.copy(
            videoFile = if (finalVideo) DatasetStore.VIDEO_FILE else null,
            width = journal.width ?: base.width,
            height = journal.height ?: base.height,
            resolution = (journal.width ?: base.width)?.let { w -> (journal.height ?: base.height)?.let { h -> "${w}x$h" } } ?: base.resolution,
            videoCodec = codec.label,
            videoCodecMime = codec.mime,
            actualAverageFps = stats.actualAverageFps,
            totalFrames = rows.size,
            durationS = stats.durationS,
            frameIntervalMedianMs = stats.frameIntervalMedianMs,
            firstFrameReceivedAtUtc = rows.firstOrNull()?.receiveUtc ?: base.firstFrameReceivedAtUtc,
            lastRequestedModality = eventList.lastOrNull()?.requestedModality ?: base.lastRequestedModality,
            switchCount = eventList.size,
            verifiedSwitchCount = verifiedCount,
            modalityVerificationStatus = "unverified",
            videoSizeBytes = if (finalVideo) File(dir, DatasetStore.VIDEO_FILE).length() else null,
            dataQualityStatus = "incomplete",
            recordingIntegrity = "incomplete",
            notes = (base.notes + recoveredNote).distinct(),
        )
        DatasetStore.writeAtomic(File(dir, DatasetStore.METADATA_FILE), JsonCodec.encode(updatedMeta))

        // quality report: preserve an existing one (e.g. written by finalize when muxer failed), update it.
        val existingQuality: QualityReport? = runCatching {
            val f = File(dir, DatasetStore.QUALITY_FILE)
            if (f.isFile) JsonCodec.decode<QualityReport>(f.readText()) else null
        }.getOrNull()
        val existingDetails = existingQuality?.recordingIntegrityDetails ?: RecordingIntegrityDetails()
        val q = QualityReport(
            sequenceId = seqId,
            generatedAtUtc = IsoTime.utc(clock.wallTimeMs()),
            totalFrames = rows.size,
            actualAverageFps = stats.actualAverageFps,
            durationS = stats.durationS,
            rgbPhaseFps = null,
            nirPhaseFps = null,
            transitionPhaseFps = null,
            timestampAnomalies = anomalies,
            timestampAnomalyDetails = anomalyDetails,
            decodeErrors = null,
            frozenFrames = null,
            suspectedDuplicateFrames = anomalyDetails.payloadDuplicate,
            streamInterruptions = existingQuality?.streamInterruptions ?: 0,
            videoTimestampGaps = gaps,
            recordingIntegrity = "incomplete",
            recordingIntegrityDetails = existingDetails.copy(
                cleanStop = false,
                truncated = true,
                recoveredFromPartial = remuxed,
                networkLost = existingDetails.networkLost,
                muxerErrors = existingDetails.muxerErrors,
                storageError = existingDetails.storageError,
            ),
            modalitySwitchCommandSuccessRate = if (commandsSent == 0) null else commandsOk.toDouble() / commandsSent,
            modalitySwitchVerification = "unverified",
            modalitySwitchDetails = ModalitySwitchDetails(
                events = eventList.size,
                commandsSent = commandsSent,
                commandsOk = commandsOk,
                verifiedSwitches = verifiedCount,
                failedOrUnsent = eventList.count { it.responseStatus != "OK" },
            ),
            notes = ((existingQuality?.notes ?: emptyList()) + recoveredNote + "Quality metrics were reconstructed at startup from timestamps.csv; stream_interruptions may be under-reported.").distinct(),
        )
        DatasetStore.writeAtomic(File(dir, DatasetStore.QUALITY_FILE), JsonCodec.encode(q))

        if (existingEvents == null) {
            runCatching {
                DatasetStore.writeAtomic(File(dir, DatasetStore.SWITCH_FILE), JsonCodec.encode(SwitchEventsFile(sequenceId = seqId, events = emptyList())))
            }
        }
        runCatching { journalFile.delete() }

        val msg = "${dir.name}: interrupted recording -> integrity=incomplete, frames=${rows.size}, remuxed=$remuxed, video=$finalVideo"
        log.warn("recovery", msg)
        return msg
    }

    private fun markQualityIncomplete(dir: File, sequenceId: String, why: String) {
        val f = File(dir, DatasetStore.QUALITY_FILE)
        val existing = runCatching { if (f.isFile) JsonCodec.decode<QualityReport>(f.readText()) else null }.getOrNull()
        val base = existing ?: QualityReport(sequenceId = sequenceId, generatedAtUtc = IsoTime.utc(clock.wallTimeMs()))
        val updated = base.copy(
            recordingIntegrity = "incomplete",
            recordingIntegrityDetails = base.recordingIntegrityDetails.copy(cleanStop = false, truncated = true),
            notes = (base.notes + "Startup check: $why; marked incomplete.").distinct(),
        )
        runCatching { DatasetStore.writeAtomic(f, JsonCodec.encode(updated)) }
    }

    private fun countFlags(rows: List<TimestampRow>): org.cmotb.capture.dataset.TimestampAnomalyDetails {
        val c = FrameAnomalyTracker.FLAG_KEYS.associateWith { 0 }.toMutableMap()
        for (row in rows) {
            for (flag in row.flags()) {
                if (c.containsKey(flag)) c[flag] = (c[flag] ?: 0) + 1
            }
        }
        return org.cmotb.capture.dataset.TimestampAnomalyDetails(
            ptsGap = c["pts_gap"] ?: 0,
            ptsNonMonotonic = c["pts_non_monotonic"] ?: 0,
            ptsDuplicate = c["pts_duplicate"] ?: 0,
            receiveGap = c["receive_gap"] ?: 0,
            payloadDuplicate = c["payload_duplicate"] ?: 0,
            rtpSequenceGap = c["rtp_sequence_gap"] ?: 0,
            rtpLostPacket = c["rtp_lost_packet"] ?: 0,
            streamDiscontinuity = c["stream_discontinuity"] ?: 0,
            missingKeyframe = c["missing_keyframe"] ?: 0,
            configChanged = c["config_changed"] ?: 0,
        )
    }

    private fun rebuildGaps(rows: List<TimestampRow>): List<VideoTimestampGap> {
        val positive = ArrayList<Double>()
        for (i in 1 until rows.size) {
            val d = (rows[i].sourcePts - rows[i - 1].sourcePts) / 90.0
            if (d > 0 && !rows[i].flags().contains("pts_gap")) positive.add(d)
        }
        val median = RecordingMath.median(positive)
        val expected = median ?: 66.67
        val gaps = ArrayList<VideoTimestampGap>()
        for (i in 1 until rows.size) {
            if (!rows[i].flags().contains("pts_gap")) continue
            val d = (rows[i].sourcePts - rows[i - 1].sourcePts) / 90.0
            gaps.add(
                VideoTimestampGap(
                    fromFrame = rows[i].frameIndex - 1,
                    toFrame = rows[i].frameIndex,
                    gapMs = RecordingMath.round2(d),
                    expectedMs = RecordingMath.round2(expected),
                ),
            )
        }
        return gaps
    }

    private fun parseUtc(text: String?): Long? = try {
        if (text == null) null else Instant.parse(text).toEpochMilli()
    } catch (_: Exception) {
        null
    }

    @Suppress("unused")
    private fun fmt(value: Double?): String = value?.let { String.format(Locale.US, "%.2f", it) } ?: "null"
}
