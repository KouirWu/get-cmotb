package com.pocketstream.app.ezviz

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.interfaces.RSAPublicKey

/**
 * Offline vectors captured from the owned CS-C6CN-3B2WFR (V5.2.7) and the vendor SDK's own
 * port-8000 traffic. They contain no passwords: only public challenges, session ids and the
 * resulting auth words. Passing these tests proves the Kotlin wire implementation matches the
 * camera/SDK byte-for-byte before any live device request is made.
 */
class EzvizLegacyProtocolTest {

    private fun hex(s: String) = EzvizLegacyProtocol.hex(s)

    @Test
    fun ipWordIsReversedIpv4() {
        assertArrayEquals(byteArrayOf(0xB2.toByte(), 0x1F, 0xFE.toByte(), 0xA9.toByte()),
            EzvizLegacyProtocol.ipWord("169.254.31.178"))
    }

    @Test
    fun authWordMatchesCapturedSdkVectors() {
        // Run 1 (MITM capture): session 78a30033, seed 0x6d0caf70
        assertEquals(0xf9bdf25b.toInt(), EzvizLegacyProtocol.authWord(
            sessionId = hex("78a30033"), authSeed = 0x6d0caf70,
            commandId = 0x111096, challenge = "f6c009b06b38493d109433c3c3fc15ef".toByteArray(),
            addendDelta = -0x4CE))
        // Run 2: session 07cbe4c2, seed 0x21baaf42 (first two commands -0x4CE, later -0x4CD)
        val ch2 = "0d3299d81d2644cb16b8d31aa48f2a41".toByteArray()
        assertEquals(0x322b3874, EzvizLegacyProtocol.authWord(hex("07cbe4c2"), 0x21baaf42, 0x111096, ch2, addendDelta = -0x4CE))
        assertEquals(0xc1a47c6a.toInt(), EzvizLegacyProtocol.authWord(hex("07cbe4c2"), 0x21baaf42, 0x1110C2, ch2, addendDelta = -0x4CE))
        assertEquals(0x6e41cf1b, EzvizLegacyProtocol.authWord(hex("07cbe4c2"), 0x21baaf42, 0x110020, ch2, addendDelta = -0x4CD))
        assertEquals(0x33d096d9, EzvizLegacyProtocol.authWord(hex("07cbe4c2"), 0x21baaf42, 0x010100, ch2, addendDelta = -0x4CD))
        // Run 3 (1067 read, 1068 set, logout all with -0x4CD)
        val ch3 = "e5202114be0f46b734ff902749077863".toByteArray()
        assertEquals(0x1ba90acd, EzvizLegacyProtocol.authWord(hex("3737a4d7"), 0x73b3952c, 0x111096, ch3, addendDelta = -0x4CD))
        assertEquals(0x90cb1629.toInt(), EzvizLegacyProtocol.authWord(hex("3737a4d7"), 0x73b3952c, 0x111095, ch3, addendDelta = -0x4CD))
        assertEquals(0xd1716b62.toInt(), EzvizLegacyProtocol.authWord(hex("3737a4d7"), 0x73b3952c, 0x010100, ch3, addendDelta = -0x4CD))
    }

    @Test
    fun loginPrimaryProofMatchesCapturedSdkFrame() {
        val challenge = "f6c009b06b38493d109433c3c3fc15ef".toByteArray()
        // Captured frame2 primary field (zero padded to 32 bytes): dd5b473db33f137ed43d780e84c047ad00...
        val expectedPrefix = hex("dd5b473db33f137ed43d780e84c047ad")
        val primary = EzvizLegacyProtocol.hmacMd5(challenge, "admin".toByteArray()).copyOf(32)
        assertArrayEquals(expectedPrefix, primary.copyOf(16))
        assertTrue(primary.copyOfRange(16, 32).all { it == 0.toByte() })
    }

    @Test
    fun hmacMd5MatchesRfc2202TestCase1() {
        val key = ByteArray(16) { 0x0b }
        val mac = EzvizLegacyProtocol.hmacMd5(key, "Hi There".toByteArray())
        assertEquals("9294727a3638bb1c13f48ef8158bfc9d", mac.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun rsaPublicKeyDerIsPkcs1() {
        val (pub, _) = EzvizLegacyProtocol.generateRsaKeyPair()
        val der = EzvizLegacyProtocol.pkcs1PublicKeyDer(pub as RSAPublicKey)
        assertEquals(140, der.size)
        assertEquals(0x30, der[0].toInt() and 0xFF)
        assertEquals(0x81, der[1].toInt() and 0xFF)
        assertEquals(0x89, der[2].toInt() and 0xFF)
        assertEquals(0x02, der[3].toInt() and 0xFF)
    }

    @Test
    fun loginFrameHasExpectedLayout() {
        val (pub, _) = EzvizLegacyProtocol.generateRsaKeyPair()
        val body = EzvizLegacyProtocol.legacyLoginPrefix("169.254.31.178") +
            "admin".toByteArray().copyOf(48) + EzvizLegacyProtocol.pkcs1PublicKeyDer(pub as RSAPublicKey)
        val frame = EzvizLegacyProtocol.buildFrame(body, EzvizLegacyProtocol.LOGIN_FAMILY, 0, EzvizLegacyProtocol.LOGIN_HEADER_FIELD_12)
        assertEquals(224, frame.size)
        assertEquals("000000e05a0000000000000000010000", frame.copyOfRange(0, 16).joinToString("") { "%02x".format(it) })
        assertEquals("05013d4b00000001b21ffea9183d2dd1cc020f00", frame.copyOfRange(16, 36).joinToString("") { "%02x".format(it) })
        assertEquals("61646d696e", frame.copyOfRange(36, 41).joinToString("") { "%02x".format(it) })
    }

    @Test
    fun modalityModesMatchCameraContract() {
        assertEquals(0, ImagingModality.RGB.mode)
        assertEquals(1, ImagingModality.NIR.mode)
        assertEquals(2, ImagingModality.AUTO.mode)
        assertEquals(72, EzvizLegacyProtocol.DAY_NIGHT_OFFSET)
        assertEquals(152, EzvizLegacyProtocol.CAMERA_PARAM_SIZE)
        assertEquals(0x111096, EzvizLegacyProtocol.CMD_GET_CAMERA_PARAM)
        assertEquals(0x111095, EzvizLegacyProtocol.CMD_SET_CAMERA_PARAM)
    }

    @Test
    fun picCfgDecodingAndTimestampPatchTouchOnlyFlagBytes() {
        // Real captured PICCFG header (dwSize=0x7B0 BE) + non-zero payload around 0x78C.
        val body = ByteArray(EzvizLegacyProtocol.PIC_CFG_SIZE)
        body[3] = 0x7B.toByte()
        body[0] = 0x00; body[1] = 0x00; body[2] = 0x07; body[3] = 0xB0.toByte()
        for (i in 4 until body.size) body[i] = (i % 251).toByte()
        val off = EzvizLegacyProtocol.PIC_CFG_SHOW_OSD_OFFSET
        body[off] = 0; body[off + 1] = 0; body[off + 2] = 0; body[off + 3] = 1

        val record = EzvizLegacyProtocol.decodePicCfgBody(body)
        assertEquals(0x7B0, EzvizLegacyProtocol.PIC_CFG_SIZE)
        assertEquals(0x78C, off)
        assertTrue(EzvizLegacyProtocol.timestampWatermarkOf(record))

        val offRecord = EzvizLegacyProtocol.picCfgWithTimestamp(record, false)
        val diffs = record.indices.filter { record[it] != offRecord[it] }
        assertEquals(listOf(0x78F), diffs)
        assertFalse(EzvizLegacyProtocol.timestampWatermarkOf(offRecord))
        assertArrayEquals(record, EzvizLegacyProtocol.picCfgWithTimestamp(offRecord, true))

        assertThrows(EzvizLegacyException::class.java) {
            EzvizLegacyProtocol.decodePicCfgBody(ByteArray(100))
        }
        val badSize = body.copyOf()
        badSize[3] = 0x30
        assertThrows(EzvizLegacyException::class.java) {
            EzvizLegacyProtocol.decodePicCfgBody(badSize)
        }
    }

    @Test
    fun logoOverlayUsesCaptured36ByteLayoutAndEnableByte4() {
        // Captured on-wire s2c body from 0x113023 (logo enabled, x=16, y=24, 160x60).
        val onBody = hex("0000002401000000000000100000001800a0003c00000000000000000000000000000000")
        assertEquals(36, onBody.size)
        val record = EzvizLegacyProtocol.decodeLogoOverlayBody(onBody)
        assertTrue(EzvizLegacyProtocol.logoWatermarkOf(record))
        assertEquals(0x113023, EzvizLegacyProtocol.CMD_GET_LOGO_OVERLAY)
        assertEquals(0x113024, EzvizLegacyProtocol.CMD_SET_LOGO_OVERLAY)
        assertEquals(0x110010, EzvizLegacyProtocol.CMD_GET_PIC_CFG)
        assertEquals(0x110011, EzvizLegacyProtocol.CMD_SET_PIC_CFG)

        val offRecord = EzvizLegacyProtocol.logoOverlayWithEnable(record, false)
        assertEquals(
            "0000002400000000000000100000001800a0003c00000000000000000000000000000000",
            offRecord.joinToString("") { "%02x".format(it) },
        )
        assertFalse(EzvizLegacyProtocol.logoWatermarkOf(offRecord))
        assertArrayEquals(record, EzvizLegacyProtocol.logoOverlayWithEnable(offRecord, true))

        val badFlag = record.copyOf().also { it[4] = 2 }
        assertThrows(EzvizLegacyException::class.java) { EzvizLegacyProtocol.logoWatermarkOf(badFlag) }
        assertThrows(EzvizLegacyException::class.java) {
            EzvizLegacyProtocol.decodeLogoOverlayBody(ByteArray(20))
        }
    }

    @Test
    fun configWriteAckMatchesCapturedSetResponseHeader() {
        // Camera answered both 0x110011 and 0x113024 SET with (total=16, field4=1, field8=1, field12=0).
        assertTrue(EzvizLegacyProtocol.isConfigWriteAck(EzvizFrameHeader(16, 1, 1, 0)))
        assertFalse(EzvizLegacyProtocol.isConfigWriteAck(EzvizFrameHeader(16, 1, 0, 0)))
        assertFalse(EzvizLegacyProtocol.isConfigWriteAck(EzvizFrameHeader(52, 297, 1, 0)))
    }

    @Test
    fun ptzBodyAndSignedCommandMatchSdkCapturedFrames() {
        assertEquals(0x030203, EzvizLegacyProtocol.CMD_PTZ_CONTROL)
        assertEquals(0x63000000, EzvizLegacyProtocol.PTZ_FRAME_FAMILY)
        assertEquals(21, PtzDirection.UP.code)
        assertEquals(22, PtzDirection.DOWN.code)
        assertEquals(23, PtzDirection.LEFT.code)
        assertEquals(24, PtzDirection.RIGHT.code)

        assertEquals(23, EzvizLegacyProtocol.ptzSignedCommand(23, false))
        assertEquals(-24, EzvizLegacyProtocol.ptzSignedCommand(23, true))
        assertEquals(-22, EzvizLegacyProtocol.ptzSignedCommand(21, true))
        assertEquals(-23, EzvizLegacyProtocol.ptzSignedCommand(22, true))
        assertEquals(-25, EzvizLegacyProtocol.ptzSignedCommand(24, true))

        // Captured SDK LEFT start: tail = 00000001 00000017 00000004; LEFT stop: ffffffe8.
        val startBody = EzvizLegacyProtocol.buildPtzBody("10.136.48.83", hex("15707152"), 1, 23, 4)
        assertEquals(28, startBody.size)
        assertEquals("5330880a157071520000000000000000000000010000001700000004",
            startBody.joinToString("") { "%02x".format(it) })

        val stopBody = EzvizLegacyProtocol.buildPtzBody("10.136.48.83", hex("15707152"), 1, -24, 4)
        assertEquals("5330880a15707152000000000000000000000001ffffffe800000004",
            stopBody.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun ptzAuthWordUsesZeroMaskAndSessionAddend() {
        // Zero 6-byte mask seed + addendDelta = 0 -> folded + session_word, verified live on CS-C6CN V5.2.7.
        val auth = EzvizLegacyProtocol.authWord(
            sessionId = hex("78a30033"),
            authSeed = 0x6d0caf70,
            commandId = EzvizLegacyProtocol.CMD_PTZ_CONTROL,
            challenge = "f6c009b06b38493d109433c3c3fc15ef".toByteArray(),
            addendDelta = 0,
            maskSeed = ByteArray(6),
        )
        assertEquals(0xa0b461ba.toInt(), auth)
    }
}
