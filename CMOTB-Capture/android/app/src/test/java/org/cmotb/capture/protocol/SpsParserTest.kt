package org.cmotb.capture.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SPS dimension parsing against real parameter sets produced by ffmpeg/libx264/libx265
 * (the encoded streams are kept under src/test/resources for reference).
 */
class SpsParserTest {

    // ffmpeg testsrc 320x180 baseline H.264 (height not a multiple of 16 => crop must be applied).
    private val sps320x180 = hex("6742c00bd901419f9f011000000300100000030140f142a480")
    private val sps640x360 = hex("6742c016d900a02ff97011000003000100000300140f162e48")
    private val h265Sps320x180 = hex(
        "42010101600000030090000003000003003ca00a080b9f796566924caf0168080000030008000003005040",
    )

    // ffmpeg testsrc 320x180 (cropped 180 -> 320x176) is still a useful known SPS: 320x180 is expected
    // from the parser because it applies the frame cropping rectangle.
    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { i ->
        s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }

    @Test
    fun h264SpsParses320x180WithCrop() {
        val info = H264SpsParser.parse(sps320x180)
        assertNotNull(info)
        assertEquals(320, info!!.width)
        assertEquals(180, info.height)
    }

    @Test
    fun h264SpsParses640x360WithCrop() {
        val info = H264SpsParser.parse(sps640x360)!!
        assertEquals(640, info.width)
        assertEquals(360, info.height)
    }

    @Test
    fun h265SpsParses320x180() {
        val info = H265SpsParser.parse(h265Sps320x180)
        assertNotNull(info)
        assertEquals(320, info!!.width)
        assertEquals(180, info.height)
    }

    @Test
    fun resolverSelectsParserByCodec() {
        val h264 = SpsResolver.parse(VideoCodec.H264, listOf(sps320x180))
        assertEquals(320, h264!!.width)
        assertEquals(180, h264.height)
        val h265 = SpsResolver.parse(VideoCodec.H265, listOf(h265Sps320x180))
        assertEquals(320, h265!!.width)
        assertEquals(180, h265.height)
        // Feeding the wrong codec's SPS must not crash or fabricate dimensions.
        assertNull(SpsResolver.parse(VideoCodec.H265, listOf(sps320x180)))
        assertNull(SpsResolver.parse(VideoCodec.H264, listOf(h265Sps320x180)))
    }

    @Test
    fun resolverSkipsLeadingGarbageNalsAndFindsSps() {
        val info = SpsResolver.parse(VideoCodec.H264, listOf(byteArrayOf(0x65, 1, 2), byteArrayOf(0x68, 1), sps320x180))
        assertEquals(320, info!!.width)
        assertNull(SpsResolver.parse(VideoCodec.H264, emptyList()))
    }

    @Test
    fun rejectsMalformedAndWrongTypeInput() {
        assertNull(H264SpsParser.parse(ByteArray(0)))
        assertNull(H264SpsParser.parse(byteArrayOf(0x67, 0x42)))
        assertNull(H264SpsParser.parse(byteArrayOf(0x68, 0x42, 0x00, 0x1F, 0x00)))
        assertNull(H265SpsParser.parse(byteArrayOf(0x42, 0x01, 0x01)))
        assertNull(H265SpsParser.parse(byteArrayOf(0x44, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00)))
        // Truncated real SPS must yield null rather than an exception.
        assertNull(H264SpsParser.parse(sps320x180.copyOfRange(0, 8)))
    }

    @Test
    fun h264SpsReportsProfileAndLevelWhenAvailable() {
        val info = H264SpsParser.parse(sps320x180)!!
        // libx264 baseline profile (66), level 1.1 (11) for 320x180.
        assertTrue("profileIdc=${info.profileIdc}", info.profileIdc == 66)
        assertTrue("levelIdc=${info.levelIdc}", info.levelIdc == 11)
    }
}
