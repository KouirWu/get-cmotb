package org.cmotb.capture.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Grouping RTP packets into access units: timestamp grouping, marker, gaps, parameter sets. */
class AccessUnitAssemblerTest {

    private val idr = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x11, 0x22)
    private val nonIdr = byteArrayOf(0x41, 0x9A.toByte(), 0x33, 0x44)
    private val sps320 = hex("6742c00bd901419f9f011000000300100000030140f142a480")
    private val pps = hex("68cb83cb20")
    private val sps640 = hex("6742c016d900a02ff97011000003000100000300140f162e48")

    private fun pkt(
        seq: Int,
        ts: Long,
        payload: ByteArray,
        marker: Boolean = false,
        arrivalMs: Long = 5_000L + seq,
        pt: Int = 96,
        ssrc: Long = 0xCAFEBABEL,
    ): RtpPacket = RtpPacket(
        marker = marker,
        payloadType = pt,
        sequenceNumber = seq,
        timestamp = ts,
        ssrc = ssrc,
        payload = payload,
        arrivalMonotonicMs = arrivalMs,
        arrivalUtcMs = 1_700_000_000_000L + arrivalMs,
    )

    private fun stapA(vararg nals: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(24)
        for (nal in nals) {
            out.write((nal.size shr 8) and 0xFF)
            out.write(nal.size and 0xFF)
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { i ->
        s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }

    @Test
    fun singlePacketIdrProducesCompleteAuWithAnnexB() {
        val a = AccessUnitAssembler(VideoCodec.H264)
        val out = a.onPacket(pkt(1, 9000, idr, marker = true, arrivalMs = 5000))
        assertEquals(1, out.size)
        val au = out[0]
        assertTrue(au.complete)
        assertTrue(au.keyframe)
        assertTrue(au.isIdr)
        assertArrayEquals(AnnexB.join(listOf(idr)), au.annexb)
        assertEquals(9000L, au.pts90k)
        assertEquals(5000L, au.receiveMonotonicMs)
        assertEquals(1_700_000_005_000L, au.receiveUtcMs)
        assertFalse(au.rtpSeqGap)
        assertEquals(0, au.rtpLostPackets)
        assertEquals(1, au.nals.size)
    }

    @Test
    fun fuAFragmentsAreAssembledIntoOneAu() {
        val a = AccessUnitAssembler(VideoCodec.H264)
        val f1 = byteArrayOf(0x7C, 0x85.toByte(), 0x11, 0x22)
        val f2 = byteArrayOf(0x7C, 0x05, 0x33)
        val f3 = byteArrayOf(0x7C, 0x45, 0x44, 0x55)
        assertTrue(a.onPacket(pkt(1, 10_000, f1)).isEmpty())
        assertTrue(a.onPacket(pkt(2, 10_000, f2)).isEmpty())
        val out = a.onPacket(pkt(3, 10_000, f3, marker = true, arrivalMs = 7777))
        assertEquals(1, out.size)
        val au = out[0]
        assertTrue(au.complete)
        assertTrue(au.isIdr)
        assertTrue(au.keyframe)
        assertArrayEquals(AnnexB.join(listOf(byteArrayOf(0x65, 0x11, 0x22, 0x33, 0x44, 0x55))), au.annexb)
        assertEquals(7777L, au.receiveMonotonicMs)
        assertEquals(0, a.droppedIncomplete)
    }

    @Test
    fun timestampChangeFinalizesPreviousUnmarkedAuAndEmitsBoth() {
        val a = AccessUnitAssembler(VideoCodec.H264)
        assertTrue(a.onPacket(pkt(10, 9000, idr)).isEmpty())
        val out = a.onPacket(pkt(11, 12_000, nonIdr, marker = true))
        assertEquals(2, out.size)
        assertEquals(9000L, out[0].pts90k)
        assertTrue(out[0].isIdr)
        assertTrue(out[0].complete)
        assertEquals(12_000L, out[1].pts90k)
        assertFalse(out[1].keyframe)
        assertTrue(out[1].complete)
    }

    @Test
    fun sequenceGapFlagsTheCurrentAu() {
        val a = AccessUnitAssembler(VideoCodec.H264)
        assertTrue(a.onPacket(pkt(10, 9000, idr)).isEmpty())
        val out = a.onPacket(pkt(13, 9000, nonIdr, marker = true))
        assertEquals(1, out.size)
        val au = out[0]
        assertTrue(au.complete)
        assertTrue(au.rtpSeqGap)
        assertEquals(2, au.rtpLostPackets)
        assertEquals(1, a.gapEvents)
        assertEquals(2, a.lostPackets)
        assertEquals(0, a.droppedIncomplete)
    }

    @Test
    fun missingFuFragmentMakesAuIncompleteAndIsDropped() {
        val a = AccessUnitAssembler(VideoCodec.H264)
        val f1 = byteArrayOf(0x7C, 0x85.toByte(), 0x11)
        val fEnd = byteArrayOf(0x7C, 0x45, 0x33)
        assertTrue(a.onPacket(pkt(10, 9000, f1)).isEmpty())
        val out = a.onPacket(pkt(12, 9000, fEnd, marker = true))
        assertEquals(1, out.size)
        val au = out[0]
        assertFalse(au.complete)
        assertTrue(au.annexb.isEmpty())
        assertTrue(au.nals.isEmpty())
        assertTrue(au.rtpSeqGap)
        assertEquals(1, au.rtpLostPackets)
        assertNotNull(au.error)
        assertEquals(1, a.droppedIncomplete)
        // The next temporal unit must assemble cleanly again.
        val next = a.onPacket(pkt(13, 12_000, nonIdr, marker = true))
        assertEquals(1, next.size)
        assertTrue(next[0].complete)
    }

    @Test
    fun foreignPayloadTypeIsIgnored() {
        val a = AccessUnitAssembler(VideoCodec.H264, payloadType = 96)
        assertTrue(a.onPacket(pkt(1, 9000, idr, marker = true, pt = 97)).isEmpty())
        assertEquals(1, a.droppedForeignPayload)
        val out = a.onPacket(pkt(2, 9000, idr, marker = true, pt = 96))
        assertEquals(1, out.size)
    }

    @Test
    fun timestampWrapAcross32BitBoundaryYieldsMonotonicPts() {
        val a = AccessUnitAssembler(VideoCodec.H264)
        val first = a.onPacket(pkt(100, 0xFFFFFFF0L, idr, marker = true))
        val second = a.onPacket(pkt(101, 0x00000010L, nonIdr, marker = true))
        assertEquals(0xFFFFFFF0L, first[0].pts90k)
        assertEquals(0xFFFFFFF0L + 32, second[0].pts90k)
        assertTrue(second[0].pts90k > first[0].pts90k)
    }

    @Test
    fun flushEmitsPendingUnmarkedAccessUnitOnce() {
        val a = AccessUnitAssembler(VideoCodec.H264)
        assertTrue(a.onPacket(pkt(5, 4500, idr, marker = false)).isEmpty())
        val out = a.flush()
        assertEquals(1, out.size)
        assertEquals(4500L, out[0].pts90k)
        assertTrue(out[0].complete)
        assertTrue(a.flush().isEmpty())
    }

    @Test
    fun inBandSpsPpsUpdatesParameterSetsAndDimensions() {
        val a = AccessUnitAssembler(VideoCodec.H264)
        val configAu = a.onPacket(pkt(1, 9000, stapA(sps320, pps), marker = true))
        assertEquals(1, configAu.size)
        assertTrue(configAu[0].complete)
        assertTrue(configAu[0].hasConfigNal)
        assertFalse(configAu[0].keyframe)
        assertEquals(1, a.configChanges)
        assertEquals(1, a.parameterSets.sps.size)
        assertEquals(1, a.parameterSets.pps.size)
        assertEquals(320, a.streamInfo.width)
        assertEquals(180, a.streamInfo.height)
        assertEquals(320, configAu[0].streamInfo.width)

        val idrAu = a.onPacket(pkt(2, 12_000, idr, marker = true))[0]
        assertFalse(idrAu.hasConfigNal)
        assertEquals(1, a.configChanges)
        assertEquals(320, idrAu.streamInfo.width)
        assertEquals(180, idrAu.streamInfo.height)

        // A new SPS in band is a config change and refreshes dimensions.
        val changed = a.onPacket(pkt(3, 15_000, stapA(sps640, pps), marker = true))[0]
        assertTrue(changed.hasConfigNal)
        assertEquals(2, a.configChanges)
        assertEquals(640, a.streamInfo.width)
        assertEquals(360, a.streamInfo.height)
    }

    @Test
    fun repeatedIdenticalParameterSetsDoNotCountAsConfigChange() {
        val a = AccessUnitAssembler(VideoCodec.H264)
        a.onPacket(pkt(1, 9000, stapA(sps320, pps), marker = true))
        val again = a.onPacket(pkt(2, 12_000, stapA(sps320, pps), marker = true))[0]
        assertTrue(again.hasConfigNal)
        assertEquals(1, a.configChanges)
    }

    @Test
    fun initialParameterSetsFromSdpFeedStreamInfoOnFirstIdr() {
        val initial = ParameterSets(sps = listOf(sps320), pps = listOf(pps))
        val a = AccessUnitAssembler(VideoCodec.H264, initialParameterSets = initial)
        val out = a.onPacket(pkt(1, 9000, idr, marker = true))
        assertEquals(1, out.size)
        assertTrue(out[0].isIdr)
        assertEquals(320, a.streamInfo.width)
        assertEquals(180, a.streamInfo.height)
        assertEquals(1, a.parameterSets.sps.size)
        assertEquals(0, a.configChanges)
    }

    @Test
    fun h265SingleIdrAuIsKeyframe() {
        val a = AccessUnitAssembler(VideoCodec.H265)
        val h265Idr = byteArrayOf(0x26, 0x01, 0xAF.toByte(), 0x08, 0x55)
        val out = a.onPacket(pkt(1, 9000, h265Idr, marker = true, pt = 98))
        assertEquals(1, out.size)
        assertTrue(out[0].complete)
        assertTrue(out[0].isIdr)
        assertTrue(out[0].keyframe)
        assertArrayEquals(AnnexB.join(listOf(h265Idr)), out[0].annexb)
    }

    @Test
    fun h265AggregationPacketSetsParametersAndDimensions() {
        val vps = hex("40010c01ffff01600000030090000003000003003c959809")
        val sps = hex("42010101600000030090000003000003003ca00a080b9f796566924caf0168080000030008000003005040")
        val pps = hex("4401c172b46240")
        val ap = java.io.ByteArrayOutputStream()
        ap.write(0x60); ap.write(0x01)
        for (nal in listOf(vps, sps, pps)) {
            ap.write((nal.size shr 8) and 0xFF); ap.write(nal.size and 0xFF); ap.write(nal)
        }
        val a = AccessUnitAssembler(VideoCodec.H265)
        val out = a.onPacket(pkt(1, 9000, ap.toByteArray(), marker = true, pt = 98))
        assertEquals(1, out.size)
        assertTrue(out[0].complete)
        assertTrue(out[0].hasConfigNal)
        assertEquals(1, a.parameterSets.vps.size)
        assertEquals(1, a.parameterSets.sps.size)
        assertEquals(1, a.parameterSets.pps.size)
        assertEquals(320, a.streamInfo.width)
        assertEquals(180, a.streamInfo.height)
        assertEquals(1, a.configChanges)
    }

    @Test
    fun seqDeltaWrapsAroundSixteenBits() {
        assertEquals(0, AccessUnitAssembler.seqDelta(5, 5))
        assertEquals(3, AccessUnitAssembler.seqDelta(2, 65535))
        assertEquals(-3, AccessUnitAssembler.seqDelta(65535, 2))
    }

    @Test
    fun resetDropsPendingPacketsWithoutEmitting() {
        val a = AccessUnitAssembler(VideoCodec.H264)
        assertTrue(a.onPacket(pkt(1, 9000, idr, marker = false)).isEmpty())
        a.reset()
        assertTrue(a.flush().isEmpty())
        val out = a.onPacket(pkt(100, 20_000, idr, marker = true))
        assertEquals(1, out.size)
        assertEquals(20_000L, out[0].pts90k)
    }
}
