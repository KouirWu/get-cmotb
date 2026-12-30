package org.cmotb.capture.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** RFC 3550 RTP header parsing, 32-bit timestamp wrap, 16-bit sequence gap tracking. */
class RtpTest {

    private fun rtp(
        seq: Int,
        ts: Long,
        pt: Int = 96,
        marker: Boolean = false,
        ssrc: Long = 0x11223344L,
        payload: ByteArray = byteArrayOf(1, 2, 3),
    ): ByteArray {
        val out = ByteArray(12 + payload.size)
        out[0] = 0x80.toByte()
        out[1] = ((if (marker) 0x80 else 0) or (pt and 0x7F)).toByte()
        out[2] = ((seq shr 8) and 0xFF).toByte()
        out[3] = (seq and 0xFF).toByte()
        out[4] = ((ts shr 24) and 0xFF).toByte()
        out[5] = ((ts shr 16) and 0xFF).toByte()
        out[6] = ((ts shr 8) and 0xFF).toByte()
        out[7] = (ts and 0xFF).toByte()
        out[8] = ((ssrc shr 24) and 0xFF).toByte()
        out[9] = ((ssrc shr 16) and 0xFF).toByte()
        out[10] = ((ssrc shr 8) and 0xFF).toByte()
        out[11] = (ssrc and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 12, payload.size)
        return out
    }

    @Test
    fun parsesCanonicalHeaderFields() {
        val packet = RtpParser.parse(rtp(seq = 0x1234, ts = 0x01020304L, marker = true, pt = 96, ssrc = 0x55667788L, payload = byteArrayOf(0x65, 0x11, 0x22)))!!
        assertTrue(packet.marker)
        assertEquals(96, packet.payloadType)
        assertEquals(0x1234, packet.sequenceNumber)
        assertEquals(0x01020304L, packet.timestamp)
        assertEquals(0x55667788L, packet.ssrc)
        assertArrayEquals(byteArrayOf(0x65, 0x11, 0x22), packet.payload)
    }

    @Test
    fun parsesMarkerFalseAndHighPayloadType() {
        val packet = RtpParser.parse(rtp(seq = 1, ts = 2, pt = 127, marker = false))!!
        assertFalse(packet.marker)
        assertEquals(127, packet.payloadType)
        assertEquals(3, packet.payload.size)
    }

    @Test
    fun rejectsShortAndWrongVersionPackets() {
        assertNull(RtpParser.parse(ByteArray(11)))
        val v1 = rtp(1, 2).also { it[0] = 0x40 }
        assertNull(RtpParser.parse(v1))
        val v0 = rtp(1, 2).also { it[0] = 0x00 }
        assertNull(RtpParser.parse(v0))
    }

    @Test
    fun skipsCsrcList() {
        val payload = byteArrayOf(0xAA.toByte(), 0xBB.toByte())
        val base = rtp(5, 6, payload = payload)
        val out = ByteArray(12 + 8 + payload.size)
        System.arraycopy(base, 0, out, 0, 12)
        out[0] = (0x80 or 0x02).toByte() // CSRC count = 2
        out[12] = 1; out[13] = 2; out[14] = 3; out[15] = 4
        out[16] = 5; out[17] = 6; out[18] = 7; out[19] = 8
        System.arraycopy(payload, 0, out, 20, payload.size)
        val packet = RtpParser.parse(out)!!
        assertArrayEquals(payload, packet.payload)
        assertEquals(5, packet.sequenceNumber)
    }

    @Test
    fun skipsHeaderExtension() {
        val payload = byteArrayOf(0x99.toByte(), 0x88.toByte())
        val out = ByteArray(12 + 4 + 4 + payload.size)
        System.arraycopy(rtp(7, 8), 0, out, 0, 12)
        out[0] = (0x80 or 0x10).toByte() // extension
        out[12] = 0xBE.toByte(); out[13] = 0xDE.toByte()
        out[14] = 0x00; out[15] = 0x01 // one 32-bit word
        out[16] = 0x12; out[17] = 0x34; out[18] = 0x56; out[19] = 0x78
        System.arraycopy(payload, 0, out, 20, payload.size)
        val packet = RtpParser.parse(out)!!
        assertArrayEquals(payload, packet.payload)
    }

    @Test
    fun trimsPaddingBytes() {
        val payload = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val padded = payload + byteArrayOf(0, 0, 0, 4) // pad count 4
        val base = rtp(9, 10, payload = padded)
        base[0] = (0x80 or 0x20).toByte()
        val packet = RtpParser.parse(base)!!
        assertArrayEquals(payload, packet.payload)
    }

    @Test
    fun rejectsInvalidPaddingAndTruncatedStructures() {
        val badPad = rtp(9, 10, payload = byteArrayOf(1, 2, 3, 9))
        badPad[0] = (0x80 or 0x20).toByte()
        assertNull(RtpParser.parse(badPad))
        val truncatedCsrc = ByteArray(14).also { it[0] = (0x80 or 0x0F).toByte() }
        assertNull(RtpParser.parse(truncatedCsrc))
        val badExt = ByteArray(16).also { it[0] = (0x80 or 0x10).toByte(); it[15] = 9 }
        assertNull(RtpParser.parse(badExt))
    }

    @Test
    fun unwrapperKeepsFirstTimestampVerbatim() {
        val u = RtpTimestampUnwrapper()
        assertEquals(0xFFFFFFF0L, u.unwrap(0xFFFFFFF0L))
    }

    @Test
    fun unwrapperContinuesAcross32BitWrap() {
        val u = RtpTimestampUnwrapper()
        val a = u.unwrap(0xFFFFFFF0L) // 4294967280
        val b = u.unwrap(0x00000010L)
        val c = u.unwrap(0x00000100L)
        assertEquals(0xFFFFFFF0L, a)
        assertEquals(0xFFFFFFF0L + 32, b)
        assertEquals(0xFFFFFFF0L + 32 + 240, c)
    }

    @Test
    fun unwrapperHandlesSmallBackwardJumpAndReset() {
        val u = RtpTimestampUnwrapper()
        val a = u.unwrap(900_000L)
        val b = u.unwrap(899_100L)
        assertEquals(900_000L, a)
        assertEquals(899_100L, b)
        u.reset()
        assertEquals(123_456L, u.unwrap(123_456L))
    }

    @Test
    fun sequenceTrackerAcceptsSequentialPacketsAcrossWrap() {
        val t = RtpSequenceTracker()
        for (seq in listOf(65534, 65535, 0, 1, 2)) {
            val r = t.onPacket(seq)
            assertFalse("seq $seq should not gap", r.gap)
            assertEquals(0, r.lost)
        }
        assertEquals(0L, t.lostTotal)
        assertEquals(0, t.gapEvents)
    }

    @Test
    fun sequenceTrackerFlagsForwardGapAndCountsLost() {
        val t = RtpSequenceTracker()
        t.onPacket(10)
        val r = t.onPacket(13)
        assertTrue(r.gap)
        assertEquals(2, r.lost)
        assertEquals(2L, t.lostTotal)
        assertEquals(1, t.gapEvents)
        val next = t.onPacket(14)
        assertFalse(next.gap)
        assertEquals(0, next.lost)
        assertEquals(2L, t.lostTotal)
    }

    @Test
    fun sequenceTrackerFlagsDuplicateAndLatePacketsWithoutRewinding() {
        val t = RtpSequenceTracker()
        t.onPacket(10)
        t.onPacket(11)
        val dup = t.onPacket(11)
        assertTrue(dup.gap)
        assertEquals(0, dup.lost)
        val next = t.onPacket(12)
        assertFalse(next.gap)
        assertEquals(0L, t.lostTotal)
        assertEquals(1, t.gapEvents)
    }

    @Test
    fun sequenceTrackerTreatsHugeForwardJumpAsOutOfOrder() {
        val t = RtpSequenceTracker()
        t.onPacket(10)
        val r = t.onPacket(40000)
        assertTrue(r.gap)
        assertEquals(0, r.lost)
        assertEquals(0L, t.lostTotal)
    }

    @Test
    fun sequenceTrackerResetClearsState() {
        val t = RtpSequenceTracker()
        t.onPacket(10)
        t.onPacket(13)
        t.reset()
        assertEquals(0L, t.lostTotal)
        assertEquals(0, t.gapEvents)
        assertFalse(t.onPacket(500).gap)
    }
}
