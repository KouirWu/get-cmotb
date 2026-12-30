package org.cmotb.capture.recording

import org.cmotb.capture.dataset.TimestampAnomalyDetails
import org.cmotb.capture.dataset.VideoTimestampGap
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToLong

/** Pure-Kotlin recording math: duration / average fps / median interval per the data contract. */
object RecordingMath {
    fun round2(value: Double): Double = Math.round(value * 100.0) / 100.0

    /**
     * Relative video time for a switch event, rounded exactly like the timestamps.csv
     * `relative_timestamp` column (6 decimal places, `%.6f`). Using the same formatting rule
     * guarantees that `video_relative_command_s` of an event equals the CSV value of its
     * `video_frame_at_command` row bit-for-bit (validator tolerance is 0.002 s; we ship 0 diff).
     */
    fun relativeSeconds6(sourcePts: Long, firstPts: Long): Double =
        String.format(Locale.US, "%.6f", (sourcePts - firstPts) / 90_000.0).toDouble()

    fun median(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val n = sorted.size
        return if (n % 2 == 1) sorted[n / 2] else (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0
    }

    data class RecordingStats(
        val totalFrames: Int,
        val durationS: Double?,
        val actualAverageFps: Double?,
        val frameIntervalMedianMs: Double?,
    )

    /**
     * duration_s = (last_source_pts - first_source_pts) / 90000 + median frame interval.
     * For a single frame the nominal frame interval (1000 / target_fps) is used.
     * No frames -> all metrics null.
     */
    fun stats(sourcePts: List<Long>, targetFps: Double?): RecordingStats {
        val n = sourcePts.size
        if (n == 0) return RecordingStats(0, null, null, null)
        val nominalMs = if (targetFps != null && targetFps > 0) 1000.0 / targetFps else null
        val intervals = ArrayList<Double>()
        for (i in 1 until n) {
            val d = (sourcePts[i] - sourcePts[i - 1]) / 90.0
            if (d > 0) intervals.add(d)
        }
        val medianRaw = median(intervals)
        val medianMs = medianRaw ?: nominalMs
        val spanMs = (sourcePts.last() - sourcePts.first()) / 90.0
        val durationMs = if (n == 1) medianMs else spanMs + (medianMs ?: 0.0)
        if (durationMs == null || durationMs <= 0.0) {
            return RecordingStats(n, null, null, medianMs?.let { round2(it) })
        }
        val durationS = round2(durationMs / 1000.0)
        val fps = round2(n / (durationMs / 1000.0))
        return RecordingStats(n, durationS, fps, medianMs?.let { round2(it) })
    }
}

/**
 * Computes the contract anomaly flags for each written frame (schema §4) and the aggregate
 * counters used by quality_report.json (schema §5).
 *
 * Flag order follows the contract vocabulary:
 * pts_gap; pts_non_monotonic; pts_duplicate; receive_gap; payload_duplicate;
 * rtp_sequence_gap; rtp_lost_packet; stream_discontinuity; missing_keyframe; config_changed.
 */
class FrameAnomalyTracker(private val targetFps: Double?) {
    data class Input(
        val frameIndex: Int,
        val pts: Long,
        val receiveMonotonicMs: Long,
        val payloadSha256_16: String,
        val keyframe: Boolean = true,
        val rtpSequenceGap: Boolean = false,
        val rtpLostPackets: Int = 0,
        val streamDiscontinuity: Boolean = false,
        val missingKeyframe: Boolean = false,
        val configChanged: Boolean = false,
    )

    data class Flagged(val flags: List<String>, val gap: VideoTimestampGap?)

    private val nominalMs: Double = if (targetFps != null && targetFps > 0) 1000.0 / targetFps else 66.6667

    private var prevPts: Long? = null
    private var prevReceiveMs: Long? = null
    private var prevHash: String? = null

    /** Positive PTS intervals observed for "normal" frames, used for the adaptive median. */
    private val intervalHistory = ArrayDeque<Double>()
    private val counts = LinkedHashMap<String, Int>()

    val anomalyRows: Int get() = anomalyRowsInternal
    private var anomalyRowsInternal = 0
    val gaps = ArrayList<VideoTimestampGap>()

    init {
        for (key in FLAG_KEYS) counts[key] = 0
    }

    fun reset() {
        prevPts = null
        prevReceiveMs = null
        prevHash = null
        intervalHistory.clear()
        for (key in FLAG_KEYS) counts[key] = 0
        anomalyRowsInternal = 0
        gaps.clear()
    }

    fun count(flag: String): Int = counts[flag] ?: 0

    private fun add(flags: MutableList<String>, flag: String) {
        if (flag in flags) return
        flags.add(flag)
        counts[flag] = (counts[flag] ?: 0) + 1
    }

    private fun medianEnabled(frameIndex: Int): Boolean = frameIndex >= 3 && intervalHistory.size >= 2

    fun onFrame(input: Input): Flagged {
        val flags = ArrayList<String>(4)
        var gap: VideoTimestampGap? = null
        val pts = input.pts
        val prev = prevPts
        if (prev != null) {
            if (pts <= prev) {
                add(flags, "pts_non_monotonic")
                if (pts == prev) add(flags, "pts_duplicate")
            } else {
                val deltaMs = (pts - prev) / 90.0
                val enabled = medianEnabled(input.frameIndex)
                val median = if (enabled) RecordingMath.median(intervalHistory.toList()) else null
                val baseline = if (median != null) max(nominalMs, median) else nominalMs
                val threshold = 1.5 * baseline
                // Tiny epsilon: 12000/90.0 == 1.5 * (8000/90.0) mathematically, but not in binary
                // floating point (133.33333333333334 > 133.33333333333331). Do not flag that.
                if (deltaMs > threshold + 1e-6) {
                    add(flags, "pts_gap")
                    val g = VideoTimestampGap(
                        fromFrame = input.frameIndex - 1,
                        toFrame = input.frameIndex,
                        gapMs = RecordingMath.round2(deltaMs),
                        expectedMs = RecordingMath.round2(baseline),
                    )
                    gap = g
                    gaps.add(g)
                } else {
                    intervalHistory.addLast(deltaMs)
                    while (intervalHistory.size > 90) intervalHistory.removeFirst()
                }
            }
        }
        val prevRecv = prevReceiveMs
        if (prevRecv != null) {
            val receiveDelta = input.receiveMonotonicMs - prevRecv
            if (receiveDelta > max(2.0 * nominalMs, 500.0)) add(flags, "receive_gap")
        }
        if (prevHash != null && input.payloadSha256_16 == prevHash && (prev == null || pts > prev)) {
            add(flags, "payload_duplicate")
        }
        if (input.rtpSequenceGap) add(flags, "rtp_sequence_gap")
        if (input.rtpLostPackets > 0) add(flags, "rtp_lost_packet")
        if (input.streamDiscontinuity) add(flags, "stream_discontinuity")
        if (input.missingKeyframe) add(flags, "missing_keyframe")
        if (input.configChanged) add(flags, "config_changed")

        prevPts = pts
        prevReceiveMs = input.receiveMonotonicMs
        prevHash = input.payloadSha256_16
        if (flags.isNotEmpty()) anomalyRowsInternal++
        return Flagged(flags, gap)
    }

    fun details(): TimestampAnomalyDetails = TimestampAnomalyDetails(
        ptsGap = count("pts_gap"),
        ptsNonMonotonic = count("pts_non_monotonic"),
        ptsDuplicate = count("pts_duplicate"),
        receiveGap = count("receive_gap"),
        payloadDuplicate = count("payload_duplicate"),
        rtpSequenceGap = count("rtp_sequence_gap"),
        rtpLostPacket = count("rtp_lost_packet"),
        streamDiscontinuity = count("stream_discontinuity"),
        missingKeyframe = count("missing_keyframe"),
        configChanged = count("config_changed"),
    )

    companion object {
        val FLAG_KEYS: List<String> = listOf(
            "pts_gap", "pts_non_monotonic", "pts_duplicate", "receive_gap", "payload_duplicate",
            "rtp_sequence_gap", "rtp_lost_packet", "stream_discontinuity", "missing_keyframe", "config_changed",
        )
    }
}

/** Small helper for computing the written-frame duration from actual PTS values. */
fun sourceSpanMs(pts: List<Long>): Double = if (pts.size < 2) 0.0 else (pts.last() - pts.first()) / 90.0

@Suppress("unused")
private fun roundToLong(value: Double): Long = value.roundToLong()
