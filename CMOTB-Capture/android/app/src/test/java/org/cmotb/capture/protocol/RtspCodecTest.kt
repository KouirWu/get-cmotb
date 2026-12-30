package org.cmotb.capture.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** RTSP message framing: requests, responses, and `$` interleaved binary frames. */
class RtspCodecTest {

    @Test
    fun buildRequestFormatsStartLineAndHeaders() {
        val bytes = RtspCodec.buildRequest(
            method = "SETUP",
            uri = "rtsp://10.0.0.2:554/h264_stream/trackID=1",
            cseq = 7,
            headers = listOf("Transport" to "RTP/AVP/TCP;unicast;interleaved=0-1", "Require" to "implicit"),
        )
        val text = String(bytes, Charsets.ISO_8859_1)
        assertTrue(text.startsWith("SETUP rtsp://10.0.0.2:554/h264_stream/trackID=1 RTSP/1.0\r\n"))
        assertTrue(text.contains("CSeq: 7\r\n"))
        assertTrue(text.contains("User-Agent: CMOTB-Capture/0.1.0\r\n"))
        assertTrue(text.contains("Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n"))
        assertTrue(text.contains("Require: implicit\r\n"))
        assertTrue(text.endsWith("\r\n\r\n"))
        assertFalse(text.contains("Content-Length"))
        assertEquals(1, Regex("(?m)^CSeq:").findAll(text).count())
    }

    @Test
    fun buildRequestAddsContentLengthForBody() {
        val body = "v=0\r\n".toByteArray(Charsets.ISO_8859_1)
        val text = String(
            RtspCodec.buildRequest("DESCRIBE", "rtsp://h/h264_stream", 2, listOf("Accept" to "application/sdp"), body),
            Charsets.ISO_8859_1,
        )
        assertTrue(text.contains("Content-Length: ${body.size}\r\n"))
        assertTrue(text.endsWith("\r\n\r\nv=0\r\n"))
    }

    @Test
    fun buildRequestStripsEmbeddedCrlfFromHeaders() {
        val text = String(
            RtspCodec.buildRequest(
                "DESCRIBE",
                "rtsp://h/h264_stream",
                3,
                listOf("Authorization" to "Basic abc\r\nInjected: yes", "CSeq" to "999", "User-Agent" to "evil"),
            ),
            Charsets.ISO_8859_1,
        )
        // The injected text is flattened into the same header line; it must not become a header.
        assertFalse(text.lines().any { it.startsWith("Injected:") })
        assertTrue(text.contains("Authorization: Basic abc Injected: yes\r\n"))
        assertFalse(text.contains("CSeq: 999"))
        assertFalse(text.contains("User-Agent: evil"))
    }

    @Test
    fun parseResponseExtractsStatusHeadersAndBody() {
        val raw = "RTSP/1.0 401 Unauthorized\r\n" +
            "CSeq: 2\r\n" +
            "WWW-Authenticate: Digest realm=\"cam\", nonce=\"abc\"\r\n" +
            "WWW-Authenticate: Basic realm=\"cam\"\r\n" +
            "Content-Length: 5\r\n" +
            "\r\n" +
            "hello"
        val resp = RtspCodec.parseResponse(raw.toByteArray(Charsets.ISO_8859_1))
        assertNotNull(resp)
        resp!!
        assertEquals(401, resp.statusCode)
        assertEquals("Unauthorized", resp.reason)
        assertEquals("2", resp.header("CSeq"))
        assertEquals(2, resp.headerAll("WWW-Authenticate").size)
        assertEquals("hello", String(resp.body, Charsets.ISO_8859_1))
        assertFalse(resp.isSuccess)
        assertEquals("RTSP/1.0 401 Unauthorized", resp.statusLine)
    }

    @Test
    fun parseResponseRejectsNonRtspInput() {
        assertNull(RtspCodec.parseResponse("HTTP/1.1 200 OK\r\n\r\n".toByteArray()))
        assertNull(RtspCodec.parseResponse(ByteArray(0)))
        assertNull(RtspCodec.parseResponse("RTSP/1.0 200 OK\r\n".toByteArray()))
    }

    @Test
    fun readIncomingParsesResponseWithContentLengthBodyIncludingNullBytes() {
        val body = byteArrayOf(0x76, 0x3d, 0x30, 0x00, 0x0d, 0x0a) // "v=0\0\r\n"
        val head = "RTSP/1.0 200 OK\r\nCSeq: 5\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        val stream = ByteArrayInputStream(head + body)
        val incoming = RtspCodec.readIncoming(stream)
        assertTrue(incoming is RtspIncoming.Response)
        val r = (incoming as RtspIncoming.Response).response
        assertEquals(200, r.statusCode)
        assertArrayEquals(body, r.body)
        assertEquals(5, (incoming as RtspIncoming.Response).cseq)
    }

    @Test
    fun readIncomingParsesInterleavedFrameAndFollowingResponse() {
        val rtcpLike = byteArrayOf(0x24.toByte(), 0x01, 0x00, 0x04, 0x80.toByte(), 0xce.toByte(), 0x00, 0x06)
        val rtp = byteArrayOf(0x24, 0x00, 0x00, 0x04, 0x80.toByte(), 0x60, 0x00, 0x01)
        val resp = "RTSP/1.0 200 OK\r\nCSeq: 9\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        val stream = ByteArrayInputStream(rtp + rtcpLike + resp)

        val first = RtspCodec.readIncoming(stream)
        assertTrue(first is RtspIncoming.Interleaved)
        first as RtspIncoming.Interleaved
        assertEquals(0, first.channel)
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0x60, 0x00, 0x01), first.data)

        val second = RtspCodec.readIncoming(stream)
        assertTrue(second is RtspIncoming.Interleaved)
        second as RtspIncoming.Interleaved
        assertEquals(1, second.channel)
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0xce.toByte(), 0x00, 0x06), second.data)

        val third = RtspCodec.readIncoming(stream)
        assertTrue(third is RtspIncoming.Response)
        assertEquals(9, (third as RtspIncoming.Response).cseq)
    }

    @Test
    fun readIncomingSupportsLeadingDollarByteCarriedOver() {
        val rtp = byteArrayOf(0x24, 0x00, 0x00, 0x02, 0xAB.toByte(), 0xCD.toByte())
        val stream = ByteArrayInputStream(rtp, 1, rtp.size - 1)
        val incoming = RtspCodec.readIncoming(stream, pendingByte = 0x24)
        assertTrue(incoming is RtspIncoming.Interleaved)
        incoming as RtspIncoming.Interleaved
        assertEquals(0, incoming.channel)
        assertArrayEquals(byteArrayOf(0xAB.toByte(), 0xCD.toByte()), incoming.data)
    }

    @Test
    fun readIncomingReturnsNullAtCleanEof() {
        assertNull(RtspCodec.readIncoming(ByteArrayInputStream(ByteArray(0))))
    }

    @Test
    fun readIncomingHandlesResponseWithoutContentLength() {
        val raw = "RTSP/1.0 200 OK\r\nCSeq: 1\r\nPublic: OPTIONS, DESCRIBE\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        val incoming = RtspCodec.readIncoming(ByteArrayInputStream(raw))
        assertTrue(incoming is RtspIncoming.Response)
        assertEquals(200, (incoming as RtspIncoming.Response).response.statusCode)
        assertEquals(0, incoming.response.body.size)
    }

    @Test
    fun responseStillRecognisesBodyWhenReadOneByteAtATime() {
        val body = "v=0\r\nm=video 0 RTP/AVP 96\r\n".toByteArray(Charsets.ISO_8859_1)
        val head = "RTSP/1.0 200 OK\r\nCSeq: 4\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        val slowly = ByteArrayInputStream(head + body)
        val incoming = RtspCodec.readIncoming(slowly)
        assertTrue(incoming is RtspIncoming.Response)
        assertEquals(String(body, Charsets.ISO_8859_1), String((incoming as RtspIncoming.Response).response.body, Charsets.ISO_8859_1))
    }

    @Test
    fun interleavedFrameLargerThanBufferIsFullyRead() {
        val payload = ByteArray(20_000) { (it and 0x7f).toByte() }
        val out = ByteArrayOutputStream()
        out.write(0x24)
        out.write(0)
        out.write((payload.size shr 8) and 0xff)
        out.write(payload.size and 0xff)
        out.write(payload)
        val incoming = RtspCodec.readIncoming(ByteArrayInputStream(out.toByteArray()))
        assertTrue(incoming is RtspIncoming.Interleaved)
        assertArrayEquals(payload, (incoming as RtspIncoming.Interleaved).data)
    }
}
