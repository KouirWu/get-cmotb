package org.cmotb.capture.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** RFC 7798 H.265/HEVC RTP depacketization: single NAL, AP (48) and FU (49). */
class H265DepacketizerTest {

    private val depacketizer = H265Depacketizer()

    // HEVC NAL headers: forbidden(1)=0 | type(6) | layerId(6)=0 | tid+1(3)=1.
    private val vps = byteArrayOf(0x40, 0x01, 0x0C, 0x01, 0xFF.toByte(), 0xFF.toByte())
    private val sps = byteArrayOf(0x42, 0x01, 0x01, 0x01, 0x60, 0x00, 0x00)
    private val pps = byteArrayOf(0x44, 0x01, 0xC1.toByte(), 0x72, 0xB4.toByte())
    private val idr = byteArrayOf(0x26, 0x01, 0xAF.toByte(), 0x08, 0x55, 0x66, 0x77)

    private fun ap(vararg nals: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x60) // type 48 << 1
        out.write(0x01)
        for (nal in nals) {
            out.write((nal.size shr 8) and 0xFF)
            out.write(nal.size and 0xFF)
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun fu(type: Int, start: Boolean, end: Boolean, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(49 shl 1) // 0x62
        out.write(0x01)
        var h = type and 0x3F
        if (start) h = h or 0x80
        if (end) h = h or 0x40
        out.write(h)
        out.write(body)
        return out.toByteArray()
    }

    @Test
    fun singleIdrWRadlIsKeyframe() {
        val au = depacketizer.depacketize(listOf(idr))
        assertTrue(au.complete)
        assertTrue(au.isIdr)
        assertTrue(au.keyframe)
        assertFalse(au.hasParameterSets)
        assertEquals(1, au.nals.size)
        assertArrayEquals(idr, au.nals[0])
        assertNull(au.error)
    }

    @Test
    fun singleIdrNLpIsAlsoIdr() {
        val idrNlp = byteArrayOf(0x28, 0x01, 0x11, 0x22)
        val au = depacketizer.depacketize(listOf(idrNlp))
        assertTrue(au.isIdr)
        assertTrue(au.keyframe)
        assertEquals(20, H265Nal.type(au.nals[0]))
    }

    @Test
    fun craKeyframeTypeIsKeyframeButNotIdr() {
        val cra = byteArrayOf(0x2A, 0x01, 0x11) // type 21 (CRA_NUT)
        val au = depacketizer.depacketize(listOf(cra))
        assertTrue(au.complete)
        assertTrue(au.keyframe)
        assertFalse(au.isIdr)
    }

    @Test
    fun nonKeyframeTrailSliceIsNotKeyframe() {
        val trail = byteArrayOf(0x02, 0x01, 0xAA.toByte(), 0xBB.toByte())
        val au = depacketizer.depacketize(listOf(trail))
        assertTrue(au.complete)
        assertFalse(au.keyframe)
        assertFalse(au.isIdr)
    }

    @Test
    fun aggregationPacketWithVpsSpsPpsIsComplete() {
        val au = depacketizer.depacketize(listOf(ap(vps, sps, pps)))
        assertTrue(au.complete)
        assertTrue(au.hasParameterSets)
        assertFalse(au.keyframe)
        assertEquals(3, au.nals.size)
        assertArrayEquals(vps, au.nals[0])
        assertArrayEquals(sps, au.nals[1])
        assertArrayEquals(pps, au.nals[2])
    }

    @Test
    fun aggregationPacketWithIdrIsKeyframe() {
        val au = depacketizer.depacketize(listOf(ap(sps, pps, idr)))
        assertTrue(au.complete)
        assertTrue(au.keyframe)
        assertTrue(au.isIdr)
        assertEquals(3, au.nals.size)
    }

    @Test
    fun malformedAggregationPacketIsIncomplete() {
        // Declares a 40-byte NAL but only provides 3 bytes.
        val bad = byteArrayOf(0x60, 0x01, 0x00, 0x28, 0x26, 0x01, 0xAA.toByte())
        val au = depacketizer.depacketize(listOf(bad))
        assertFalse(au.complete)
        assertTrue(au.error!!.contains("AP"))
    }

    @Test
    fun fuRebuildsFragmentedIdr() {
        val body = byteArrayOf(0xAF.toByte(), 0x08, 0x55, 0x66, 0x77, 0x88.toByte(), 0x99.toByte())
        val f1 = fu(19, start = true, end = false, body = body.copyOfRange(0, 2))
        val f2 = fu(19, start = false, end = false, body = body.copyOfRange(2, 5))
        val f3 = fu(19, start = false, end = true, body = body.copyOfRange(5, 7))
        val au = depacketizer.depacketize(listOf(f1, f2, f3))
        assertTrue(au.complete)
        assertTrue(au.isIdr)
        assertTrue(au.keyframe)
        assertEquals(1, au.nals.size)
        // Reconstructed header = type 19 (0x26) + second header byte 0x01, then the body.
        assertArrayEquals(byteArrayOf(0x26, 0x01) + body, au.nals[0])
        assertNull(au.error)
    }

    @Test
    fun fuWithStartAndEndInOnePacketIsAccepted() {
        val body = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte())
        val au = depacketizer.depacketize(listOf(fu(1, start = true, end = true, body = body)))
        assertTrue(au.complete)
        assertEquals(1, au.nals.size)
        assertArrayEquals(byteArrayOf(0x02, 0x01, 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte()), au.nals[0])
    }

    @Test
    fun fuWithoutEndBitIsIncomplete() {
        val au = depacketizer.depacketize(
            listOf(
                fu(19, start = true, end = false, body = byteArrayOf(1, 2)),
                fu(19, start = false, end = false, body = byteArrayOf(3, 4)),
            ),
        )
        assertFalse(au.complete)
        assertTrue(au.nals.isEmpty())
        assertTrue(au.error!!.contains("without end bit"))
    }

    @Test
    fun fuContinuationWithoutStartIsIncomplete() {
        val au = depacketizer.depacketize(listOf(fu(1, start = false, end = true, body = byteArrayOf(1, 2))))
        assertFalse(au.complete)
        assertTrue(au.error!!.contains("without start"))
    }

    @Test
    fun fuInterruptedBySingleNalIsIncomplete() {
        val au = depacketizer.depacketize(
            listOf(
                fu(19, start = true, end = false, body = byteArrayOf(1, 2)),
                byteArrayOf(0x02, 0x01, 0x33),
            ),
        )
        assertFalse(au.complete)
        assertTrue(au.error!!.contains("interrupted"))
    }

    @Test
    fun paciIsReportedUnsupportedAndIncomplete() {
        val paci = byteArrayOf(0x64, 0x01, 0x00, 0x01, 0x02)
        val au = depacketizer.depacketize(listOf(paci))
        assertFalse(au.complete)
        assertTrue(au.error!!.contains("unsupported"))
    }

    @Test
    fun tooShortPayloadsAreIncomplete() {
        assertFalse(depacketizer.depacketize(listOf(byteArrayOf(0x26))).complete)
        assertFalse(depacketizer.depacketize(emptyList()).complete)
        assertFalse(depacketizer.depacketize(listOf(byteArrayOf(0x62, 0x01, 0x93.toByte()))).complete)
    }
}
