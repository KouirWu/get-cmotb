package org.cmotb.capture.recording

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.StatFs
import org.cmotb.capture.camera.ModalityRequestOutcome
import org.cmotb.capture.core.Clock
import org.cmotb.capture.core.EventLog
import org.cmotb.capture.core.Hashing
import org.cmotb.capture.core.IsoTime
import org.cmotb.capture.dataset.APP_VERSION
import org.cmotb.capture.dataset.CaptureMetadata
import org.cmotb.capture.dataset.DatasetStore
import org.cmotb.capture.dataset.ModalitySwitchDetails
import org.cmotb.capture.dataset.QualityReport
import org.cmotb.capture.dataset.RecordingIntegrityDetails
import org.cmotb.capture.dataset.RecordingJournal
import org.cmotb.capture.dataset.SwitchEvent
import org.cmotb.capture.dataset.SwitchEventsFile
import org.cmotb.capture.dataset.TimestampCsv
import org.cmotb.capture.dataset.JsonCodec
import org.cmotb.capture.modality.Modality
import org.cmotb.capture.protocol.AccessUnit
import org.cmotb.capture.protocol.AnnexB
import org.cmotb.capture.protocol.ParameterSets
import org.cmotb.capture.protocol.VideoCodec
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import kotlin.math.roundToInt

/** Device free-space probe (isolated so the rest of the recorder stays readable). */
object StorageProbe {
    /** Available bytes for the path, or -1 if StatFs fails. */
    fun availableBytes(path: String): Long = try {
        StatFs(path).availableBytes
    } catch (_: Throwable) {
        -1L
    }
}

/**
 * One in-progress recording (one sequence directory). It receives access units from the single
 * RTSP reader thread, writes the original Annex-B compressed stream unchanged into a MediaMuxer
 * MP4 (no re-encode), records timestamps.csv rows and the raw stream (for crash recovery), and
 * finalizes all artifacts. All entry points are thread-safe (single lock); finalization is
 * idempotent and never throws to the caller.
 */
class RecordingSession(
    val store: DatasetStore,
    val ctx: RecordingContext,
    private val clock: Clock,
    private val log: EventLog,
    private val onFinished: (RecordingResult) -> Unit,
) {
    val dir: File = File(store.datasetDir, ctx.sequenceId)
    private val lock = Any()

    @Volatile
    var phase: RecordingPhase = RecordingPhase.WAITING_FOR_IDR
        private set

    private var finalized = false
    private var muxerStarted = false
    private var trackIndex = -1
    private var muxer: MediaMuxer? = null
    private var rawOut: BufferedOutputStream? = null
    private var csvOut: BufferedOutputStream? = null
    private var csvFile: File? = null
    private var rawFile: File? = null
    private var logWriter: BufferedWriter? = null
    private var logAttached = false

    private var framesWritten = 0
    private val allPts = ArrayList<Long>()
    private var firstPts: Long? = null
    private var lastPts: Long? = null
    private var firstFrameReceiveUtcMs: Long? = null
    private var firstFrameWriteMs: Long? = null
    private var stopRequestedAtMs: Long? = null
    private var storageFreeAtStart: Long? = null

    private var initialSets: ParameterSets? = null
    private var videoWidth: Int? = null
    private var videoHeight: Int? = null
    private var selectedCodec: VideoCodec = ctx.codec

    private val tracker = FrameAnomalyTracker(ctx.targetFps)
    private val events = ArrayList<SwitchEvent>()
    private val notes = ArrayList<String>()
    private var lastRequestedModality: String? = ctx.lastRequestedModalityAtStart

    private var cleanStop = false
    private var muxerErrors = 0
    private var networkLost = false
    private var storageError = false
    private var truncated = false
    private var droppedIncomplete = 0
    private var skippedBeforeIdr = 0
    private var streamInterruptions = 0
    private var pendingDiscontinuity = false
    private var configChangedSeen = false
    private var journalState = "WAITING_FOR_IDR"
    private var endingReason: String? = null

    private val logLock = Any()
    private val logListener: (EventLog.Entry) -> Unit = { entry -> writeLogLine(entry.line) }

    private val rawName: String = if (ctx.codec == VideoCodec.H264) "raw_stream.h264.tmp" else "raw_stream.h265.tmp"

    /** Appends one already-formatted, already-redacted log line to capture.log. Never throws. */
    private fun writeLogLine(line: String) {
        synchronized(logLock) {
            val w = logWriter ?: return
            try {
                w.write(line)
                w.newLine()
                w.flush()
            } catch (_: Throwable) {
                // Logging must never break the recording path.
            }
        }
    }

    // ------------------------------------------------------------------ setup

    /** Creates the sequence directory and opens all streams. Returns an error message, or null on success. */
    fun prepare(): String? {
        synchronized(lock) {
            try {
                if (dir.exists() && (dir.listFiles()?.isNotEmpty() == true)) {
                    return "序列目录已存在且非空: ${ctx.sequenceId}"
                }
                if (!dir.exists() && !dir.mkdirs()) return "无法创建序列目录: ${dir.absolutePath}"
                val free = StorageProbe.availableBytes(dir.absolutePath)
                if (free in 0 until ctx.minFreeBytes) {
                    return "存储空间不足：可用 ${free / (1024 * 1024)} MB，至少需要 ${ctx.minFreeBytes / (1024 * 1024)} MB"
                }
                storageFreeAtStart = if (free >= 0) free else ctx.storageFreeAtStart

                rawFile = File(dir, rawName)
                rawOut = BufferedOutputStream(FileOutputStream(rawFile!!, false), 64 * 1024)
                csvFile = File(dir, TimestampCsv.FILE_NAME)
                csvOut = BufferedOutputStream(FileOutputStream(csvFile!!, false), 16 * 1024)
                csvOut!!.write((TimestampCsv.HEADER + "\n").toByteArray(StandardCharsets.UTF_8))
                csvOut!!.flush()

                DatasetStore.writeAtomic(File(dir, DatasetStore.SWITCH_FILE), JsonCodec.encode(SwitchEventsFile(sequenceId = ctx.sequenceId, events = emptyList())))
                writeJournalLocked("WAITING_FOR_IDR")

                logWriter = BufferedWriter(
                    OutputStreamWriter(FileOutputStream(File(dir, DatasetStore.LOG_FILE), true), StandardCharsets.UTF_8),
                )
                log.attach(
                    snapshotSink = { entries ->
                        synchronized(logLock) {
                            val w = logWriter
                            if (w != null) {
                                try {
                                    for (e in entries) {
                                        w.write(e.line)
                                        w.newLine()
                                    }
                                    w.flush()
                                } catch (_: Exception) {
                                }
                            }
                        }
                    },
                    listener = logListener,
                )
                logAttached = true
                log.info(
                    "recording",
                    "START wait_for_idr requested seq=${ctx.sequenceId} codec=${ctx.codec.label} path=${ctx.streamPath ?: "?"} target_fps=${ctx.targetFps ?: "?"}",
                )
                return null
            } catch (t: Throwable) {
                runCatching { closeStreamsLocked() }
                runCatching { detachLogLocked() }
                if (dir.exists() && (dir.listFiles()?.isNotEmpty() != true)) runCatching { dir.delete() }
                return "无法开始录像: ${t.message ?: t.javaClass.simpleName}"
            }
        }
    }

    // ------------------------------------------------------------------ ingest

    /** Feeds one assembled access unit. May be called from the RTSP reader thread only. */
    fun onAccessUnit(au: AccessUnit) {
        synchronized(lock) {
            if (finalized) return
            if (phase == RecordingPhase.WAITING_FOR_IDR) {
                val now = clock.elapsedRealtimeNanosMs()
                val waited = now - ctx.recordStartRequestedAtMs
                if (waited > ctx.waitForIdrTimeoutMs) {
                    log.warn("recording", "wait_for_idr timed out after ${waited} ms; no video written (skipped_non_idr=$skippedBeforeIdr)")
                    finalizeInternal(clean = false, reason = "等待 IDR 关键帧超时（${ctx.waitForIdrTimeoutMs / 1000} 秒内未收到 IDR）", timeout = true)
                    return
                }
                if (!au.complete) {
                    log.info("recording", "wait_for_idr: ignoring incomplete AU pts=${au.pts90k} err=${au.error ?: "unknown"}")
                    return
                }
                if (!au.isIdr) {
                    skippedBeforeIdr++
                    return
                }
                val sets = au.parameterSets ?: initialSets ?: ParameterSets()
                if (!sets.isCompleteFor(ctx.codec)) {
                    log.warn("recording", "IDR received but parameter sets incomplete (sps=${sets.sps.size} pps=${sets.pps.size} vps=${sets.vps.size}); waiting")
                    return
                }
                if (!startMuxerLocked(au, sets)) return
            }
            if (phase == RecordingPhase.RECORDING) writeFrameLocked(au)
        }
    }

    /** Periodic tick from the engine: finalizes a WAITING_FOR_IDR session that never saw an IDR. */
    fun tick() {
        synchronized(lock) {
            if (finalized || phase != RecordingPhase.WAITING_FOR_IDR) return
            val waited = clock.elapsedRealtimeNanosMs() - ctx.recordStartRequestedAtMs
            if (waited > ctx.waitForIdrTimeoutMs) {
                log.warn("recording", "wait_for_idr timed out after ${waited} ms (no video written)")
                finalizeInternal(clean = false, reason = "等待 IDR 关键帧超时（${ctx.waitForIdrTimeoutMs / 1000} 秒内未收到 IDR）", timeout = true)
            }
        }
    }

    private fun startMuxerLocked(au: AccessUnit, sets: ParameterSets): Boolean {
        val w = au.streamInfo.width ?: ctx.width
        val h = au.streamInfo.height ?: ctx.height
        if (w == null || h == null || w <= 0 || h <= 0) {
            log.error("recording", "cannot start muxer: unknown video resolution (SPS/SDP had no width/height)")
            finalizeInternal(clean = false, reason = "无法确定视频分辨率（SPS/SDP 未给出宽高），未写入 MP4")
            return false
        }
        val part = File(dir, DatasetStore.VIDEO_PART_FILE)
        try {
            val format = buildFormat(sets, w, h)
            val m = MediaMuxer(part.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val idx = m.addTrack(format)
            m.start()
            muxer = m
            trackIndex = idx
            muxerStarted = true
            videoWidth = w
            videoHeight = h
            selectedCodec = ctx.codec
            initialSets = sets.copyDeep()
            phase = RecordingPhase.RECORDING
            journalState = "RECORDING"
            log.info(
                "recording",
                "muxer started: codec=${ctx.codec.label} ${w}x${h} (from SPS/SDP) csd=(sps=${sets.sps.size},pps=${sets.pps.size},vps=${sets.vps.size}) pass-through",
            )
            return true
        } catch (t: Throwable) {
            muxerErrors++
            runCatching { muxer?.release() }
            muxer = null
            muxerStarted = false
            log.error("recording", "muxer start failed: ${t.javaClass.simpleName}: ${t.message}")
            finalizeInternal(clean = false, reason = "MediaMuxer 启动失败: ${t.message ?: t.javaClass.simpleName}")
            return false
        }
    }

    private fun buildFormat(sets: ParameterSets, width: Int, height: Int): MediaFormat {
        val format = MediaFormat.createVideoFormat(ctx.codec.mime, width, height)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, (ctx.targetFps ?: 15.0).roundToInt().coerceAtLeast(1))
        when (ctx.codec) {
            VideoCodec.H264 -> {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(AnnexB.join(sets.sps)))
                format.setByteBuffer("csd-1", ByteBuffer.wrap(AnnexB.join(sets.pps)))
            }
            VideoCodec.H265 -> {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(AnnexB.join(sets.vps)))
                format.setByteBuffer("csd-1", ByteBuffer.wrap(AnnexB.join(sets.sps)))
                format.setByteBuffer("csd-2", ByteBuffer.wrap(AnnexB.join(sets.pps)))
            }
        }
        return format
    }

    private fun writeFrameLocked(au: AccessUnit) {
        if (finalized) return
        if (!au.complete || au.annexb.isEmpty()) {
            // An incomplete AU must not be written as a fabricated frame. The stream can only be
            // continued honestly from the next intact AU; flag the next written frame as a
            // discontinuity and record the interruption.
            droppedIncomplete++
            streamInterruptions++
            pendingDiscontinuity = true
            log.warn(
                "recording",
                "dropping incomplete access unit pts=${au.pts90k} err=${au.error ?: "incomplete"} (not written; dropped_total=$droppedIncomplete)",
            )
            return
        }
        val m = muxer ?: return
        if (!muxerStarted) return

        val frameIndex = framesWritten
        val isFirst = frameIndex == 0
        val first = firstPts ?: au.pts90k
        val initial = initialSets
        val changedConfig = au.hasConfigNal && initial != null && !(au.parameterSets ?: initial).sameAs(initial)
        if (changedConfig) configChangedSeen = true
        val discontinuity = pendingDiscontinuity
        val ptsUs = ((au.pts90k - first) * 1_000_000L) / 90_000L

        // 1) Raw Annex-B append (so the MP4 sample and the raw copy use exactly the same bytes).
        val raw = rawOut
        val rawPosBefore = try {
            raw?.flush()
            rawFile?.length() ?: 0L
        } catch (_: Exception) {
            0L
        }
        try {
            raw?.write(au.annexb)
            raw?.flush()
        } catch (t: Throwable) {
            storageError = true
            log.error("recording", "raw stream write failed: ${t.javaClass.simpleName}: ${t.message}")
            finalizeInternal(clean = false, reason = "写入原始码流失败（存储错误）: ${t.message ?: t.javaClass.simpleName}")
            return
        }

        // 2) MediaMuxer pass-through (the MP4 sample order defines frame_index).
        try {
            val info = MediaCodec.BufferInfo()
            val flags = if (au.keyframe || au.isIdr) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            info.set(0, au.annexb.size, ptsUs, flags)
            m.writeSampleData(trackIndex, ByteBuffer.wrap(au.annexb), info)
        } catch (t: Throwable) {
            muxerErrors++
            runCatching {
                raw?.close()
                rawOut = null
                RandomAccessFile(rawFile, "rw").use { it.setLength(rawPosBefore) }
            }
            log.error("recording", "MediaMuxer writeSampleData failed at frame $frameIndex: ${t.javaClass.simpleName}: ${t.message}")
            finalizeInternal(clean = false, reason = "MediaMuxer 写入失败（第 $frameIndex 帧）: ${t.message ?: t.javaClass.simpleName}")
            return
        }

        // 3) Timestamp bookkeeping + CSV row (only after the sample was accepted by the muxer).
        val hash = Hashing.sha256Hex16(au.annexb)
        val flagged = tracker.onFrame(
            FrameAnomalyTracker.Input(
                frameIndex = frameIndex,
                pts = au.pts90k,
                receiveMonotonicMs = au.receiveMonotonicMs,
                payloadSha256_16 = hash,
                keyframe = au.keyframe || au.isIdr,
                rtpSequenceGap = au.rtpSeqGap,
                rtpLostPackets = au.rtpLostPackets,
                streamDiscontinuity = discontinuity,
                missingKeyframe = isFirst && !(au.keyframe || au.isIdr),
                configChanged = changedConfig,
            ),
        )
        pendingDiscontinuity = false
        val row = TimestampCsv.buildRow(
            frameIndex = frameIndex,
            sourcePts = au.pts90k,
            firstPts = first,
            receiveMonotonicMs = au.receiveMonotonicMs,
            receiveUtc = IsoTime.utc(au.receiveUtcMs),
            keyframe = au.keyframe || au.isIdr,
            auSize = au.annexb.size,
            payloadSha256_16 = hash,
            anomalyFlag = flagged.flags.joinToString(";"),
        )
        try {
            csvOut?.write((row.toCsvRow() + "\n").toByteArray(StandardCharsets.UTF_8))
            csvOut?.flush()
        } catch (t: Throwable) {
            storageError = true
            log.error("recording", "timestamps.csv write failed: ${t.javaClass.simpleName}: ${t.message}")
            finalizeInternal(clean = false, reason = "写入 timestamps.csv 失败（存储错误）: ${t.message ?: t.javaClass.simpleName}")
            return
        }

        // 4) Commit counters.
        if (firstPts == null) {
            firstPts = au.pts90k
            firstFrameReceiveUtcMs = au.receiveUtcMs
            firstFrameWriteMs = clock.wallTimeMs()
        }
        lastPts = au.pts90k
        allPts.add(au.pts90k)
        framesWritten++
        journalState = "RECORDING"

        if (flagged.flags.isNotEmpty()) {
            log.warn("recording", "frame $frameIndex pts=${au.pts90k} anomaly_flag=${flagged.flags.joinToString(";")}")
        }
        if (changedConfig) {
            log.warn("recording", "frame $frameIndex carries changed parameter sets (config_changed); MP4 track config was fixed at start")
        }
        if (discontinuity) {
            log.warn("recording", "frame $frameIndex written after dropped incomplete access unit (stream_discontinuity); continued from intact AU")
        }
        if (isFirst) {
            log.info(
                "recording",
                "first frame written: frame_index=0 pts=${au.pts90k} keyframe=${au.keyframe || au.isIdr} size=${au.annexb.size} idr_wait_ms=${clock.elapsedRealtimeNanosMs() - ctx.recordStartRequestedAtMs}",
            )
        }

        // 5) Periodic journal + free-space check.
        if (framesWritten % 15 == 0) {
            writeJournalLocked("RECORDING")
            val free = StorageProbe.availableBytes(dir.absolutePath)
            if (free in 0 until ctx.minWriteFreeBytes) {
                storageError = true
                log.error("recording", "low storage: free=${free / (1024 * 1024)} MB (< ${ctx.minWriteFreeBytes / (1024 * 1024)} MB) at frame $framesWritten")
                finalizeInternal(clean = false, reason = "存储空间不足（剩余 ${free / (1024 * 1024)} MB），已停止录像")
            }
        }
    }

    // ------------------------------------------------------------------ controls

    /** Clean user stop: finalize what was received (honest incomplete when nothing was written). */
    fun requestStop() {
        synchronized(lock) {
            if (finalized) return
            stopRequestedAtMs = clock.wallTimeMs()
            cleanStop = true
            log.info("recording", "STOP requested by operator seq=${ctx.sequenceId} frames=$framesWritten phase=$phase")
            finalizeInternal(clean = true, reason = null)
        }
    }

    /** Abnormal end: network loss, RTSP EOF/timeout, disconnect, storage failure, service stop. */
    fun abort(reason: String, networkLost: Boolean = false, storage: Boolean = false) {
        synchronized(lock) {
            if (finalized) return
            if (networkLost) {
                this.networkLost = true
                this.truncated = true
                streamInterruptions++
            }
            if (storage) this.storageError = true
            log.error("recording", "ABORT recording seq=${ctx.sequenceId} reason=$reason frames=$framesWritten network_lost=$networkLost")
            finalizeInternal(clean = false, reason = reason)
        }
    }

    /**
     * Records a user modality request event while recording is active. No command is sent for the
     * current camera: command_timestamp stays null and response_status is NOT_SENT_UNSUPPORTED.
     * Recording is never paused or restarted by this call.
     */
    fun addSwitchEvent(requested: Modality, clickWallMs: Long, clickMonoMs: Long, outcome: ModalityRequestOutcome): SwitchEvent? {
        synchronized(lock) {
            if (finalized) return null
            val event = SwitchEvent(
                eventId = String.format(Locale.US, "SW_%04d", events.size + 1),
                source = "MANUAL",
                fromModality = null,
                requestedModality = requested.label,
                userClickTimestamp = IsoTime.utc(clickWallMs),
                userClickMonotonicMs = clickMonoMs,
                commandTimestamp = outcome.commandTimestamp?.let { IsoTime.utc(it) },
                commandMonotonicMs = outcome.commandMonotonicMs,
                responseTimestamp = outcome.responseTimestamp?.let { IsoTime.utc(it) },
                responseMonotonicMs = outcome.responseMonotonicMs,
                responseStatus = outcome.responseStatus,
                responseLatencyMs = outcome.responseLatencyMs,
                videoFrameAtCommand = if (framesWritten > 0) framesWritten - 1 else null,
                // Same 6-dp rounding as the timestamps.csv cell of video_frame_at_command (last written frame).
                videoRelativeCommandS = if (framesWritten > 0 && firstPts != null && lastPts != null) {
                    RecordingMath.relativeSeconds6(lastPts!!, firstPts!!)
                } else null,
                estimatedTransitionStart = null,
                estimatedTransitionEnd = null,
                actualTransitionStartFrame = null,
                actualTransitionEndFrame = null,
                verificationStatus = "unverified",
                notes = outcome.notes,
            )
            events.add(event)
            lastRequestedModality = requested.label
            try {
                DatasetStore.writeAtomic(
                    File(dir, DatasetStore.SWITCH_FILE),
                    JsonCodec.encode(SwitchEventsFile(sequenceId = ctx.sequenceId, events = events.toList())),
                )
            } catch (t: Throwable) {
                log.warn("modality", "failed to persist switch_events.json after ${event.eventId}: ${t.javaClass.simpleName}: ${t.message}")
            }
            log.info(
                "modality",
                "REQUEST ${requested.label} event=${event.eventId} status=${event.responseStatus} command_sent=${outcome.commandTimestamp != null} verified=false frame_at_command=${event.videoFrameAtCommand} recording_continues=true",
            )
            return event
        }
    }

    fun snapshot(): RecordingSnapshot = synchronized(lock) {
        RecordingSnapshot(
            sequenceId = ctx.sequenceId,
            phase = phase,
            framesWritten = framesWritten,
            elapsedS = if (firstPts != null && lastPts != null) (lastPts!! - firstPts!!) / 90_000.0 else 0.0,
            eventCount = events.size,
            waitingForIdr = phase == RecordingPhase.WAITING_FOR_IDR,
        )
    }

    fun lastEventCount(): Int = synchronized(lock) { events.size }
    fun currentLastRequested(): String? = synchronized(lock) { lastRequestedModality }
    fun isFinalized(): Boolean = synchronized(lock) { finalized }

    // ------------------------------------------------------------------ finalize

    private fun closeStreamsLocked() {
        runCatching { csvOut?.flush() }
        runCatching { csvOut?.close() }
        csvOut = null
        runCatching { rawOut?.flush() }
        runCatching { rawOut?.close() }
        rawOut = null
    }

    private fun detachLogLocked() {
        if (logAttached) {
            runCatching { log.detach(logListener) }
            logAttached = false
        }
        synchronized(logLock) {
            runCatching { logWriter?.flush() }
            runCatching { logWriter?.close() }
            logWriter = null
        }
    }

    private fun writeJournalLocked(state: String) {
        try {
            val sets = initialSets
            val j = RecordingJournal(
                sequenceId = ctx.sequenceId,
                startedAtUtc = ctx.recordStartRequestedAtUtc,
                updatedAtUtc = IsoTime.utc(clock.wallTimeMs()),
                state = state,
                codec = ctx.codec.label,
                mime = ctx.codec.mime,
                width = videoWidth ?: ctx.width,
                height = videoHeight ?: ctx.height,
                vpsB64 = sets?.vps?.map { Base64.getEncoder().encodeToString(it) } ?: emptyList(),
                spsB64 = sets?.sps?.map { Base64.getEncoder().encodeToString(it) } ?: emptyList(),
                ppsB64 = sets?.pps?.map { Base64.getEncoder().encodeToString(it) } ?: emptyList(),
                rawFile = rawName,
                firstSourcePts = firstPts,
                lastSourcePts = lastPts,
                frames = framesWritten,
                cameraIp = ctx.cameraIp,
                rtspPort = ctx.rtspPort,
            )
            DatasetStore.writeAtomic(File(dir, DatasetStore.JOURNAL_FILE), JsonCodec.encode(j))
        } catch (t: Throwable) {
            log.warn("recording", "failed to write recording journal: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun finalizeInternal(clean: Boolean, reason: String?, timeout: Boolean = false) {
        if (finalized) return
        finalized = true
        endingReason = reason
        phase = RecordingPhase.FINISHED
        val endWallMs = clock.wallTimeMs()

        // Close raw + CSV first (their content is the source of truth for what was written).
        closeStreamsLocked()

        // Stop the muxer; only a successfully stopped muxer yields a playable video.mp4.
        var muxerStopped = false
        val m = muxer
        if (m != null) {
            if (muxerStarted) {
                try {
                    m.stop()
                    muxerStopped = true
                } catch (t: Throwable) {
                    muxerErrors++
                    log.error("recording", "muxer stop failed: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
            runCatching { m.release() }
            muxer = null
        }
        muxerStarted = muxerStopped

        var videoFile: File? = null
        val part = File(dir, DatasetStore.VIDEO_PART_FILE)
        if (muxerStopped) {
            if (part.isFile && part.length() > 0) {
                val target = File(dir, DatasetStore.VIDEO_FILE)
                target.delete()
                if (part.renameTo(target)) videoFile = target
            }
        } else if (part.isFile) {
            // Unfinalized MP4 fragment is not a valid video file; never present it as one.
            runCatching { part.delete() }
        }

        val stats = RecordingMath.stats(allPts.toList(), ctx.targetFps)
        val details = tracker.details()
        val anomalyRows = tracker.anomalyRows
        val frames = framesWritten

        if (frames == 0) {
            notes.add("No video frames were captured; no video.mp4 was produced (no IDR keyframe was written before recording ended).")
        }
        if (frames > 0 && videoFile == null) {
            notes.add("MediaMuxer did not finalize a playable video.mp4; the original Annex-B stream is kept in $rawName for recovery.")
        }
        if (muxerErrors > 0) notes.add("muxer_errors=$muxerErrors during recording/finalization.")
        if (timeout) notes.add("Timed out waiting for the first IDR keyframe (wait limit ${ctx.waitForIdrTimeoutMs / 1000}s); skipped_non_idr_aus=$skippedBeforeIdr.")
        if (skippedBeforeIdr > 0) notes.add("Skipped $skippedBeforeIdr non-IDR access units before the first keyframe (recording starts on the next IDR).")
        if (droppedIncomplete > 0) notes.add("Dropped $droppedIncomplete incomplete access unit(s); they are not written to timestamps.csv or the MP4 (stream_interruptions=$streamInterruptions).")
        if (networkLost) notes.add("Network/RTSP stream was lost during recording; saved frames received before the interruption.")
        if (storageError) notes.add("Recording stopped because of a storage error or low free space.")
        if (reason != null && !networkLost && !storageError && !timeout) notes.add("Recording ended abnormally: $reason")
        if (anomalyRows > 0) notes.add("$anomalyRows timestamp row(s) carry anomaly_flag values; review timestamps.csv and quality_report.json.")
        if (configChangedSeen) notes.add("SPS/PPS/VPS changed during recording (config_changed); the MP4 track config was fixed at start, review required.")
        if (clean && !networkLost) notes.add("Recording stopped by operator.")
        notes.add("Programmatic modality control is unavailable on this camera; modality requests are recorded as NOT_SENT_UNSUPPORTED (no command sent) and verified modality stays unknown.")
        if (ctx.testTransport) notes.add("TEST ONLY: connection used the debug-only non-Ethernet fallback; not a validated Ethernet capture.")

        val integrity: String = when {
            frames == 0 -> "incomplete"
            clean && cleanStop && muxerErrors == 0 && muxerStopped && videoFile != null && !truncated && !networkLost && !storageError -> "complete"
            else -> "incomplete"
        }
        val qualityStatus: String = when {
            integrity != "complete" -> "incomplete"
            anomalyRows > 0 || droppedIncomplete > 0 || streamInterruptions > 0 || configChangedSeen -> "needs_check"
            else -> "ok"
        }

        val validated = if (integrity == "complete") {
            "录像已保存并正常完成（complete）"
        } else if (frames == 0) {
            "录像未产生有效视频（incomplete）: ${reason ?: (if (clean) "在首个 IDR 关键帧到来前停止" else "未收到可写入的 IDR 帧")}"
        } else {
            "录像异常结束并已保存已收帧（incomplete，需检查）: ${reason ?: "unknown"}"
        }

        val eventSnapshot = events.toList()
        val verifiedCount = eventSnapshot.count { it.verificationStatus == "verified" }
        val commandsSent = eventSnapshot.count { it.commandTimestamp != null }
        val commandsOk = eventSnapshot.count { it.responseStatus == "OK" }

        val capturedAtMs = firstFrameWriteMs
        val metadata = CaptureMetadata(
            sequenceId = ctx.sequenceId,
            applicationVersion = ctx.appVersion,
            cameraModel = ctx.cameraModel,
            firmwareVersion = ctx.firmwareVersion,
            firmwareSource = if (!ctx.firmwareVersion.isNullOrBlank()) "operator_provided" else null,
            capturedAtUtc = capturedAtMs?.let { IsoTime.utc(it) },
            capturedAtLocal = capturedAtMs?.let { IsoTime.local(it, clock.zone()) },
            captureDate = capturedAtMs?.let { IsoTime.date(it, clock.zone()) },
            timezone = clock.zone().id,
            operatorId = ctx.operatorId,
            cameraIp = ctx.cameraIp,
            rtspPort = ctx.rtspPort,
            streamProfile = ctx.streamProfile,
            streamPath = ctx.streamPath,
            deviceConnection = ctx.deviceConnection,
            operatorNetwork = ctx.operatorNetwork,
            videoFile = if (videoFile != null) DatasetStore.VIDEO_FILE else null,
            width = videoWidth ?: ctx.width,
            height = videoHeight ?: ctx.height,
            resolution = (videoWidth ?: ctx.width)?.let { w -> (videoHeight ?: ctx.height)?.let { h -> "${w}x$h" } },
            videoCodec = selectedCodec.label,
            videoCodecMime = selectedCodec.mime,
            timeBase = "1/90000",
            targetFps = ctx.targetFps,
            actualAverageFps = stats.actualAverageFps,
            totalFrames = frames,
            durationS = stats.durationS,
            frameIntervalMedianMs = stats.frameIntervalMedianMs,
            recordStartRequestedAtUtc = ctx.recordStartRequestedAtUtc,
            firstFrameReceivedAtUtc = firstFrameReceiveUtcMs?.let { IsoTime.utc(it) },
            recordingStopRequestedAtUtc = if (clean && stopRequestedAtMs != null) IsoTime.utc(stopRequestedAtMs!!) else null,
            initialModality = null,
            initialModalitySource = "unconfirmed",
            lastRequestedModality = lastRequestedModality,
            switchCount = eventSnapshot.size,
            verifiedSwitchCount = verifiedCount,
            modalityVerificationStatus = "unverified",
            targetCategory = ctx.targetCategory,
            sceneType = ctx.sceneType,
            lightingEnvironment = ctx.lightingEnvironment,
            captureMethod = "MANUAL",
            switchingMode = "MANUAL",
            autoPlan = null,
            storageFreeBytesAtStart = storageFreeAtStart,
            storageFreeBytesAtEnd = StorageProbe.availableBytes(dir.absolutePath).takeIf { it >= 0 },
            videoSizeBytes = videoFile?.length(),
            dataQualityStatus = qualityStatus,
            recordingIntegrity = integrity,
            notes = notes.toList(),
        )

        val decodeErrors: Int? = runCatching { ctx.previewDecodeErrors() }.getOrNull()
        val qualityNotes = ArrayList<String>()
        qualityNotes.add("frozen_frames/decode_errors are not measured by the on-device receiver; run desktop verifier for decoded-frame analysis.")
        qualityNotes.add("rgb_phase_fps/nir_phase_fps/transition_phase_fps are null: no verified modality phases exist for this camera.")
        qualityNotes.add("modality_switch_command_success_rate is null when commands_sent == 0; no programmatic modality command channel is available.")
        if (anomalyRows > 0) qualityNotes.add("$anomalyRows row(s) in timestamps.csv have anomaly_flag; see timestamp_anomaly_details and video_timestamp_gaps.")
        qualityNotes.addAll(notes)

        val report = QualityReport(
            sequenceId = ctx.sequenceId,
            generatedAtUtc = IsoTime.utc(endWallMs),
            totalFrames = frames,
            actualAverageFps = stats.actualAverageFps,
            durationS = stats.durationS,
            rgbPhaseFps = null,
            nirPhaseFps = null,
            transitionPhaseFps = null,
            timestampAnomalies = anomalyRows,
            timestampAnomalyDetails = details,
            decodeErrors = decodeErrors,
            frozenFrames = null,
            suspectedDuplicateFrames = details.payloadDuplicate,
            streamInterruptions = streamInterruptions,
            videoTimestampGaps = tracker.gaps.toList(),
            recordingIntegrity = integrity,
            recordingIntegrityDetails = RecordingIntegrityDetails(
                cleanStop = clean && cleanStop,
                muxerErrors = muxerErrors,
                networkLost = networkLost,
                storageError = storageError,
                truncated = truncated || (frames > 0 && integrity != "complete"),
                recoveredFromPartial = false,
            ),
            modalitySwitchCommandSuccessRate = if (commandsSent == 0) null else commandsOk.toDouble() / commandsSent,
            modalitySwitchVerification = "unverified",
            modalitySwitchDetails = ModalitySwitchDetails(
                events = eventSnapshot.size,
                commandsSent = commandsSent,
                commandsOk = commandsOk,
                verifiedSwitches = verifiedCount,
                failedOrUnsent = eventSnapshot.count { it.responseStatus != "OK" },
            ),
            notes = qualityNotes,
        )

        // Write artifacts. Even if one of these fails we keep going to write as much as possible.
        runCatching { DatasetStore.writeAtomic(File(dir, DatasetStore.SWITCH_FILE), JsonCodec.encode(SwitchEventsFile(sequenceId = ctx.sequenceId, events = eventSnapshot))) }
            .onFailure { log.warn("recording", "failed to write switch_events.json at finalize: ${it.javaClass.simpleName}") }
        runCatching { DatasetStore.writeAtomic(File(dir, DatasetStore.QUALITY_FILE), JsonCodec.encode(report)) }
            .onFailure { log.warn("recording", "failed to write quality_report.json: ${it.javaClass.simpleName}: ${it.message}") }
        runCatching { DatasetStore.writeAtomic(File(dir, DatasetStore.METADATA_FILE), JsonCodec.encode(metadata)) }
            .onFailure { log.warn("recording", "failed to write metadata.json: ${it.javaClass.simpleName}: ${it.message}") }

        log.info(
            "recording",
            "FINALIZED seq=${ctx.sequenceId} frames=$frames duration_s=${stats.durationS ?: "null"} fps=${stats.actualAverageFps ?: "null"} integrity=$integrity data_quality_status=$qualityStatus muxer_errors=$muxerErrors video=${if (videoFile != null) "video.mp4 (${videoFile.length()} B)" else "none"} anomalies=$anomalyRows events=${eventSnapshot.size}",
        )
        if (reason != null) log.warn("recording", "ENDING reason=$reason clean_stop=${clean && cleanStop} network_lost=$networkLost storage_error=$storageError")

        detachLogLocked()

        // Journal: removed on normal finalize; kept when the raw stream still needs startup recovery.
        val needsRecovery = frames > 0 && videoFile == null && rawFile?.isFile == true
        if (needsRecovery) {
            journalState = "NEEDS_RECOVERY"
            writeJournalLocked("NEEDS_RECOVERY")
        } else {
            runCatching { File(dir, DatasetStore.JOURNAL_FILE).delete() }
        }

        runCatching { store.rebuildIndex() }
            .onFailure { log.warn("recording", "dataset index rebuild failed: ${it.javaClass.simpleName}: ${it.message}") }

        val result = RecordingResult(
            sequenceId = ctx.sequenceId,
            dirPath = dir.absolutePath,
            videoPath = videoFile?.absolutePath,
            totalFrames = frames,
            durationS = stats.durationS,
            integrity = integrity,
            dataQualityStatus = qualityStatus,
            message = validated,
            notes = notes.toList(),
        )
        runCatching { onFinished(result) }
    }

    // ------------------------------------------------------------------ recovery helpers

    /**
     * Static helper used by startup recovery: reconstruct a journal for a crashed session,
     * and build the muxer format from base64 CSD in a journal.
     */
    companion object {
        fun decodeCsd(list: List<String>): List<ByteArray> = list.mapNotNull { s ->
            runCatching { Base64.getDecoder().decode(s) }.getOrNull()
        }

        fun parameterSetsFromJournal(journal: RecordingJournal): ParameterSets = ParameterSets(
            sps = decodeCsd(journal.spsB64),
            pps = decodeCsd(journal.ppsB64),
            vps = decodeCsd(journal.vpsB64),
        )

        fun buildMuxerFormat(codec: VideoCodec, sets: ParameterSets, width: Int, height: Int): MediaFormat {
            val format = MediaFormat.createVideoFormat(codec.mime, width, height)
            when (codec) {
                VideoCodec.H264 -> {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(AnnexB.join(sets.sps)))
                    format.setByteBuffer("csd-1", ByteBuffer.wrap(AnnexB.join(sets.pps)))
                }
                VideoCodec.H265 -> {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(AnnexB.join(sets.vps)))
                    format.setByteBuffer("csd-1", ByteBuffer.wrap(AnnexB.join(sets.sps)))
                    format.setByteBuffer("csd-2", ByteBuffer.wrap(AnnexB.join(sets.pps)))
                }
            }
            return format
        }

        fun appVersion(): String = APP_VERSION
    }
}
