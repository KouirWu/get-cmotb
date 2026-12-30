package org.cmotb.capture.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Anomaly flagging per data-format §4 and recording math per §3. */
class FrameAnomalyTrackerTest {

    private fun input(
        i: Int,
        pts: Long,
        recv: Long,
        hash: String = "hash%016d".format(i),
        keyframe: Boolean = false,
        rtpGap: Boolean = false,
        rtpLost: Int = 0,
        discontinuity: Boolean = false,
        missingKey: Boolean = false,
        configChanged: Boolean = false,
    ) = FrameAnomalyTracker.Input(
        frameIndex = i,
        pts = pts,
        receiveMonotonicMs = recv,
        payloadSha256_16 = hash,
        keyframe = keyframe,
        rtpSequenceGap = rtpGap,
        rtpLostPackets = rtpLost,
        streamDiscontinuity = discontinuity,
        missingKeyframe = missingKey,
        configChanged = configChanged,
    )

    @Test
    fun cleanSteadyStreamProducesNoFlags() {
        val t = FrameAnomalyTracker(15.0)
        for (i in 0 until 6) {
            val r = t.onFrame(input(i, pts = i * 6000L, recv = 1000L + i * 67L, keyframe = i == 0))
            assertTrue("frame $i: ${r.flags}", r.flags.isEmpty())
            assertNull(r.gap)
        }
        assertEquals(0, t.anomalyRows)
        assertTrue(t.gaps.isEmpty())
        for (key in FrameAnomalyTracker.FLAG_KEYS) assertEquals(0, t.count(key))
        assertEquals(0, t.details().ptsGap)
        assertEquals(0, t.details().rtpLostPacket)
    }

    @Test
    fun ptsGapIsFlaggedAndProducesVideoTimestampGap() {
        val t = FrameAnomalyTracker(15.0)
        t.onFrame(input(0, 0, 1000))
        val r = t.onFrame(input(1, 12_000, 1100))
        assertEquals(listOf("pts_gap"), r.flags)
        val gap = r.gap!!
        assertEquals(0, gap.fromFrame)
        assertEquals(1, gap.toFrame)
        assertEquals(133.33, gap.gapMs, 0.001)
        assertEquals(66.67, gap.expectedMs, 0.001)
        assertEquals(1, t.count("pts_gap"))
        assertEquals(1, t.anomalyRows)
        assertEquals(1, t.gaps.size)
    }

    @Test
    fun adaptiveMedianAllowsSlightlySlowerSteadyCadenceAndFlagsRealGap() {
        // Observed cadence ~88.9 ms (11.25 fps) while target is 15 fps. After 3 frames the running
        // median raises the threshold from 100 ms to 133.3 ms so a 133 ms cadence is accepted...
        val t = FrameAnomalyTracker(15.0)
        val pts = listOf(0L, 8000, 16000, 24000, 36000, 48000, 63000)
        val recvs = listOf(1000L, 1090, 1180, 1270, 1410, 1550, 1700)
        val results = pts.indices.map { i -> t.onFrame(input(i, pts[i], recvs[i])) }
        for (i in 0..5) assertTrue("frame $i should be clean: ${results[i].flags}", results[i].flags.isEmpty())
        // ... but 166.7 ms is above 1.5 * median 88.9 ms and is flagged with the median as expected_ms.
        assertEquals(listOf("pts_gap"), results[6].flags)
        val gap = results[6].gap!!
        assertEquals(5, gap.fromFrame)
        assertEquals(6, gap.toFrame)
        assertEquals(166.67, gap.gapMs, 0.001)
        assertEquals(88.89, gap.expectedMs, 0.001)
    }

    @Test
    fun nonMonotonicPtsIsFlaggedWithoutPtsGap() {
        val t = FrameAnomalyTracker(15.0)
        t.onFrame(input(0, 0, 1000, keyframe = true))
        t.onFrame(input(1, 6000, 1067))
        val r = t.onFrame(input(2, 3000, 1134))
        assertEquals(listOf("pts_non_monotonic"), r.flags)
        assertEquals(1, t.count("pts_non_monotonic"))
        assertEquals(0, t.count("pts_gap"))
        val next = t.onFrame(input(3, 9000, 1201))
        assertTrue(next.flags.isEmpty())
    }

    @Test
    fun duplicatePtsSetsBothNonMonotonicAndDuplicate() {
        val t = FrameAnomalyTracker(15.0)
        t.onFrame(input(0, 0, 1000, keyframe = true))
        t.onFrame(input(1, 6000, 1067))
        val r = t.onFrame(input(2, 6000, 1134, hash = "unique-hash-2"))
        assertEquals(listOf("pts_non_monotonic", "pts_duplicate"), r.flags)
        assertEquals(1, t.count("pts_duplicate"))
        assertEquals(1, t.count("pts_non_monotonic"))
        val next = t.onFrame(input(3, 12000, 1201))
        assertTrue(next.flags.isEmpty())
    }

    @Test
    fun receiveGapUsesMaxOfTwoNominalIntervalsAnd500ms() {
        val t = FrameAnomalyTracker(15.0)
        t.onFrame(input(0, 0, 1000))
        // 500 ms is not > max(133.3, 500): no flag.
        val borderline = t.onFrame(input(1, 6000, 1500))
        assertTrue(borderline.flags.isEmpty())
        // 600 ms > 500: flagged.
        val r = t.onFrame(input(2, 12000, 2100))
        assertEquals(listOf("receive_gap"), r.flags)
        assertEquals(1, t.count("receive_gap"))
    }

    @Test
    fun payloadDuplicateDetectedOnlyWhenPtsAdvances() {
        val t = FrameAnomalyTracker(15.0)
        t.onFrame(input(0, 0, 1000, hash = "samehash12345678"))
        val dup = t.onFrame(input(1, 6000, 1067, hash = "samehash12345678"))
        assertEquals(listOf("payload_duplicate"), dup.flags)
        // Same hash at the *same* PTS is a duplicate PTS, not a payload duplicate.
        val same = t.onFrame(input(2, 6000, 1134, hash = "samehash12345678"))
        assertEquals(listOf("pts_non_monotonic", "pts_duplicate"), same.flags)
        val fresh = t.onFrame(input(3, 12000, 1201, hash = "freshhash1234567"))
        assertTrue(fresh.flags.isEmpty())
        assertEquals(1, t.count("payload_duplicate"))
    }

    @Test
    fun rtpAndInputDrivenFlagsFollowContractOrder() {
        val t = FrameAnomalyTracker(15.0)
        t.onFrame(input(0, 0, 1000, keyframe = true))
        val r = t.onFrame(
            input(
                1, 6000, 1067,
                rtpGap = true, rtpLost = 3, discontinuity = true, missingKey = true, configChanged = true,
            ),
        )
        assertEquals(
            listOf("rtp_sequence_gap", "rtp_lost_packet", "stream_discontinuity", "missing_keyframe", "config_changed"),
            r.flags,
        )
        assertEquals(1, t.count("rtp_lost_packet"))
        assertEquals(1, t.count("config_changed"))
        val d = t.details()
        assertEquals(1, d.rtpSequenceGap)
        assertEquals(1, d.rtpLostPacket)
        assertEquals(1, d.streamDiscontinuity)
        assertEquals(1, d.missingKeyframe)
        assertEquals(1, d.configChanged)
    }

    @Test
    fun initialMissingKeyframeAndConfigChangeAreFlaggedOnFirstFrame() {
        val t = FrameAnomalyTracker(15.0)
        val r = t.onFrame(input(0, 0, 1000, missingKey = true, configChanged = true))
        assertEquals(listOf("missing_keyframe", "config_changed"), r.flags)
        assertEquals(1, t.anomalyRows)
    }

    @Test
    fun combinedPtsGapReceiveGapAndPayloadDuplicateAllReported() {
        val t = FrameAnomalyTracker(15.0)
        t.onFrame(input(0, 0, 1000, hash = "dupdupdupdupdup1"))
        val r = t.onFrame(input(1, 15000, 1700, hash = "dupdupdupdupdup1"))
        assertTrue(r.flags.contains("pts_gap"))
        assertTrue(r.flags.contains("receive_gap"))
        assertTrue(r.flags.contains("payload_duplicate"))
        assertEquals(listOf("pts_gap", "receive_gap", "payload_duplicate"), r.flags)
        assertEquals(1, t.anomalyRows)
    }

    @Test
    fun resetClearsCountersAndHistory() {
        val t = FrameAnomalyTracker(15.0)
        t.onFrame(input(0, 0, 1000))
        t.onFrame(input(1, 12000, 1100))
        assertEquals(1, t.anomalyRows)
        t.reset()
        assertEquals(0, t.anomalyRows)
        assertEquals(0, t.count("pts_gap"))
        assertTrue(t.gaps.isEmpty())
        assertTrue(t.onFrame(input(0, 0, 1000)).flags.isEmpty())
    }

    @Test
    fun medianHelperHandlesOddEvenAndEmpty() {
        assertEquals(3.0, RecordingMath.median(listOf(1.0, 3.0, 5.0))!!, 0.0)
        assertEquals(2.5, RecordingMath.median(listOf(4.0, 1.0, 3.0, 2.0))!!, 0.0)
        assertNull(RecordingMath.median(emptyList()))
        assertEquals(2.5, RecordingMath.round2(2.5), 0.0)
        assertEquals(3.33, RecordingMath.round2(3.333333), 0.0001)
    }

    @Test
    fun recordingStatsUsesSourcePtsSpanPlusMedianInterval() {
        val stats = RecordingMath.stats(listOf(0L, 6000L, 12000L, 18000L), 15.0)
        assertEquals(4, stats.totalFrames)
        assertEquals(0.27, stats.durationS!!, 0.0001)
        assertEquals(15.0, stats.actualAverageFps!!, 0.0001)
        assertEquals(66.67, stats.frameIntervalMedianMs!!, 0.0001)
    }

    @Test
    fun recordingStatsHandlesSingleFrameUsingNominalInterval() {
        val stats = RecordingMath.stats(listOf(9000L), 15.0)
        assertEquals(1, stats.totalFrames)
        assertEquals(0.07, stats.durationS!!, 0.0001)
        assertEquals(15.0, stats.actualAverageFps!!, 0.0001)
        assertEquals(66.67, stats.frameIntervalMedianMs!!, 0.0001)
    }

    @Test
    fun recordingStatsHandlesNoFrames() {
        val stats = RecordingMath.stats(emptyList(), 15.0)
        assertEquals(0, stats.totalFrames)
        assertNull(stats.durationS)
        assertNull(stats.actualAverageFps)
        assertNull(stats.frameIntervalMedianMs)
    }

    @Test
    fun recordingStatsIgnoresNonPositiveIntervals() {
        val stats = RecordingMath.stats(listOf(0L, 0L, 6000L), 15.0)
        assertEquals(3, stats.totalFrames)
        assertEquals(66.67, stats.frameIntervalMedianMs!!, 0.0001)
        // span 6000/90 = 66.67 ms + median 66.67 = 133.33 ms -> 0.13 s, 3 / 0.1333 = 22.5 fps.
        assertEquals(0.13, stats.durationS!!, 0.0001)
        assertEquals(22.5, stats.actualAverageFps!!, 0.0001)
        assertFalse(stats.durationS!! <= 0.0)
    }

    @Test
    fun sourceSpanMsIsZeroForFewerThanTwoFrames() {
        assertEquals(0.0, sourceSpanMs(emptyList()), 0.0)
        assertEquals(0.0, sourceSpanMs(listOf(5L)), 0.0)
        assertEquals(66.6667, sourceSpanMs(listOf(0L, 6000L)), 0.01)
    }

    @Test
    fun overgrownIntervalHistoryDoesNotBreakStatistics() {
        val t = FrameAnomalyTracker(25.0)
        var pts = 0L
        for (i in 0 until 150) {
            val r = t.onFrame(input(i, pts, 1000L + i * 40L))
            assertTrue("frame $i: ${r.flags}", r.flags.isEmpty())
            pts += 3600L // 40 ms @ 90 kHz = 25 fps
        }
        assertEquals(0, t.anomalyRows)
        assertNotNull(t.details())
    }
}
