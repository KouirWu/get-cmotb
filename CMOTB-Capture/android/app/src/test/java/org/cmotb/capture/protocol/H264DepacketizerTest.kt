package org.cmotb.capture.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** RFC 6184 H.264 RTP depacketization: single NAL, STAP-A, FU-A and malformed input. */
class H264DepacketizerTest {

    private val depacketizer = H264Depacketizer()
    private val sps = byteArrayOf(0x67, 0x42, 0x00.toByte(), 0x1F, 0xAA.toByte())
    private val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
    private val idr = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x00, 0x11, 0x22)

    private fun fuA(type: Int, nalRefIdc: Int, start: Boolean, end: Boolean, body: ByteArray): ByteArray {
        val indicator = ((nalRefIdc and 0x03) shl 5) or 28
        var header = type and 0x1F
        if (start) header = header or 0x80
        if (end) header = header or 0x40
        val out = ByteArray(2 + body.size)
        out[0] = indicator.toByte()
        out[1] = header.toByte()
        System.arraycopy(body, 0, out, 2, body.size)
        return out
    }

    @Test
    fun singleIdrNalUnitIsKeyframe() {
        val au = depacketizer.depacketize(listOf(idr))
        assertTrue(au.complete)
        assertTrue(au.keyframe)
        assertTrue(au.isIdr)
        assertFalse(au.hasParameterSets)
        assertEquals(1, au.nals.size)
        assertArrayEquals(idr, au.nals[0])
        assertNull(au.error)
    }

    @Test
    fun singleNonIdrSliceIsNotKeyframe() {
        val au = depacketizer.depacketize(listOf(byteArrayOf(0x41, 0x9A.toByte(), 0x01, 0x02)))
        assertTrue(au.complete)
        assertFalse(au.keyframe)
        assertFalse(au.isIdr)
        assertNull(au.error)
    }

    @Test
    fun stapACombinesSpsAndPpsAndFlagsParameterSets() {
        val payload = stapA(sps, pps, idr.copyOfRange(0, 1))
        val au = depacketizer.depacketize(listOf(payload))
        assertTrue(au.complete)
        assertTrue(au.hasParameterSets)
        assertTrue(au.keyframe)
        assertEquals(3, au.nals.size)
        assertArrayEquals(sps, au.nals[0])
        assertArrayEquals(pps, au.nals[1])
    }

    @Test
    fun stapAWithOnlyParameterSetsIsNotKeyframe() {
        val au = depacketizer.depacketize(listOf(stapA(sps, pps)))
        assertTrue(au.complete)
        assertTrue(au.hasParameterSets)
        assertFalse(au.keyframe)
        assertEquals(2, au.nals.size)
    }

    @Test
    fun malformedStapALengthIsIncomplete() {
        val bad = byteArrayOf(0x78, 0x00, 0x10, 0x67, 0x42)
        val au = depacketizer.depacketize(listOf(bad))
        assertFalse(au.complete)
        assertNotNull(au.error)
        assertTrue(au.error!!.contains("STAP-A"))
    }

    @Test
    fun fuARebuildsFragmentedIdrNal() {
        val body = byteArrayOf(0x88.toByte(), 0x84.toByte(), 0x21, 0x43, 0x65, 0x87.toByte())
        val f1 = fuA(5, 3, start = true, end = false, body = body.copyOfRange(0, 2))
        val f2 = fuA(5, 3, start = false, end = false, body = body.copyOfRange(2, 4))
        val f3 = fuA(5, 3, start = false, end = true, body = body.copyOfRange(4, 6))
        val au = depacketizer.depacketize(listOf(f1, f2, f3))
        assertTrue(au.complete)
        assertTrue(au.isIdr)
        assertTrue(au.keyframe)
        assertEquals(1, au.nals.size)
        assertArrayEquals(byteArrayOf(0x65) + body, au.nals[0])
        assertNull(au.error)
    }

    @Test
    fun fuAWithStartAndEndInOnePacketIsAccepted() {
        val body = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte())
        val au = depacketizer.depacketize(listOf(fuA(1, 2, start = true, end = true, body = body)))
        assertTrue(au.complete)
        assertEquals(1, au.nals.size)
        assertArrayEquals(byteArrayOf(0x41, 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte()), au.nals[0])
        assertFalse(au.keyframe)
    }

    @Test
    fun fuAWithoutEndBitIsIncompleteAndProducesNoNal() {
        val au = depacketizer.depacketize(
            listOf(
                fuA(5, 3, start = true, end = false, body = byteArrayOf(1, 2, 3)),
                fuA(5, 3, start = false, end = false, body = byteArrayOf(4, 5)),
            ),
        )
        assertFalse(au.complete)
        assertTrue(au.nals.isEmpty())
        assertTrue(au.error!!.contains("without end bit"))
    }

    @Test
    fun fuAContinuationWithoutStartIsIncomplete() {
        val au = depacketizer.depacketize(listOf(fuA(1, 0, start = false, end = true, body = byteArrayOf(1, 2))))
        assertFalse(au.complete)
        assertTrue(au.error!!.contains("without start"))
    }

    @Test
    fun fuAInterruptedBySingleNalIsIncomplete() {
        val au = depacketizer.depacketize(
            listOf(
                fuA(5, 3, start = true, end = false, body = byteArrayOf(1, 2)),
                byteArrayOf(0x41, 0x9A.toByte()),
            ),
        )
        assertFalse(au.complete)
        assertTrue(au.error!!.contains("interrupted"))
        assertTrue(au.nals.any { H264Nal.type(it) == 1 })
    }

    @Test
    fun fuANalTypeChangeMidFragmentIsIncomplete() {
        val au = depacketizer.depacketize(
            listOf(
                fuA(5, 3, start = true, end = false, body = byteArrayOf(1, 2)),
                fuA(1, 3, start = false, end = true, body = byteArrayOf(3, 4)),
            ),
        )
        assertFalse(au.complete)
        assertTrue(au.error!!.contains("NAL type changed"))
    }

    @Test
    fun fuATooShortIsIncomplete() {
        val au = depacketizer.depacketize(listOf(byteArrayOf(0x7C)))
        assertFalse(au.complete)
        assertNotNull(au.error)
    }

    @Test
    fun unsupportedStapBAndMtapAreIncomplete() {
        val stapB = byteArrayOf(0x79, 0x00, 0x02, 0x01, 0x02)
        assertFalse(depacketizer.depacketize(listOf(stapB)).complete)
        val mtap = byteArrayOf(0x7A, 0x00, 0x02, 0x01, 0x02)
        assertFalse(depacketizer.depacketize(listOf(mtap)).complete)
        val fuB = byteArrayOf(0x7D, 0x85.toByte(), 0x00, 0x00, 0x01)
        assertFalse(depacketizer.depacketize(listOf(fuB)).complete)
    }

    @Test
    fun emptyPayloadListAndEmptyPayloadAreIncomplete() {
        assertFalse(depacketizer.depacketize(emptyList()).complete)
        assertFalse(depacketizer.depacketize(listOf(ByteArray(0))).complete)
    }

    @Test
    fun annexBJoinProducesExpectedLayout() {
        val joined = AnnexB.join(listOf(sps, pps, idr))
        val expectedLen = 3 * 4 + sps.size + pps.size + idr.size
        assertEquals(expectedLen, joined.size)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x67), joined.copyOfRange(0, 5))
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x68), joined.copyOfRange(4 + sps.size, 4 + sps.size + 5))
    }

    @Test
    fun fuARespectsNalRefIdcBitsInReconstructedHeader() {
        val body = byteArrayOf(0x11, 0x22, 0x33)
        val f1 = fuA(1, 2, start = true, end = false, body = body.copyOfRange(0, 1))
        val f2 = fuA(1, 2, start = false, end = true, body = body.copyOfRange(1, 3))
        val au = depacketizer.depacketize(listOf(f1, f2))
        assertTrue(au.complete)
        // NRI 2 (0x40) | type 1 => 0x41
        assertEquals(0x41, au.nals[0][0].toInt() and 0xFF)
    }

    private fun stapA(vararg nals: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(24) // STAP-A, NRI 0
        for (nal in nals) {
            out.write((nal.size shr 8) and 0xFF)
            out.write(nal.size and 0xFF)
            out.write(nal)
        }
        return out.toByteArray()
    }
}
