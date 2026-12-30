package com.pocketstream.app

import android.util.Log
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * Loopback RTSP proxy that rewrites the camera's SDP to be acceptable to Media3.
 *
 * This EZVIZ firmware advertises `sprop-parameter-sets=` with an empty value and
 * sends SPS/PPS in-band. Media3's RtspMediaTrack rejects that with "empty sprop
 * value", so this proxy injects the camera's real SPS/PPS (extracted from a
 * recording: 0x674d002a..., 0x68ce3c80) and aligns profile-level-id, and points
 * the SDP control URLs back at the proxy. RTP over TCP is relayed unchanged.
 */
class RtspSdpProxy(
    targetHost: String,
    targetPort: Int,
    private val userInfo: String?,
    private val path: String,
) {
    companion object {
        private const val TAG = "RtspSdpProxy"
        private const val SPS_B64 = "Z00AKpWoHgCJ+WbgICAgQA=="
        private const val PPS_B64 = "aO48gA=="
        private val CRLFCRLF = ByteArray(4) { if (it % 2 == 0) 13 else 10 }
    }

    val targetHost: String = targetHost
    val targetPort: Int = targetPort
    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    @Volatile private var running = false
    private val recorder = H264RtpRecorder()
    val port: Int get() = server?.localPort ?: -1

    /** Arms stream-copy recording of the same RTP flow used by the preview. */
    fun startRecording(file: java.io.File, width: Int, height: Int): Boolean =
        recorder.start(file, width, height)

    /** Stops recording and returns the finalized MP4, or null if no video was written. */
    fun stopRecording(): java.io.File? = recorder.stop()

    fun isRecording(): Boolean = recorder.isActive()
    fun recordedSamples(): Int = recorder.samplesWritten()

    fun start() {
        val srv = ServerSocket()
        srv.reuseAddress = true
        srv.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        server = srv
        running = true
        acceptThread = Thread({ acceptLoop(srv) }, "RtspSdpProxyAccept").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "proxy listening 127.0.0.1:${srv.localPort} -> $targetHost:$targetPort")
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
    }

    private fun acceptLoop(srv: ServerSocket) {
        while (running) {
            try {
                val client = srv.accept()
                Thread({ handle(client) }, "RtspSdpProxyConn").apply {
                    isDaemon = true
                    start()
                }
            } catch (e: Exception) {
                if (running) Log.w(TAG, "accept failed: ${e.message}")
            }
        }
    }

    private fun handle(client: Socket) {
        val camera = Socket()
        try {
            camera.connect(InetSocketAddress(targetHost, targetPort), 5000)
            camera.soTimeout = 0
            Log.i(TAG, "connection established to camera")
            Thread({
                try {
                    val cin = client.getInputStream()
                    val cout = camera.getOutputStream()
                    val buf = ByteArray(8192)
                    var first = true
                    while (true) {
                        val n = cin.read(buf)
                        if (n < 0) break
                        if (first) {
                            first = false
                            val preview = String(buf, 0, minOf(n, 160), StandardCharsets.ISO_8859_1)
                                .replace("\r", " ").replace("\n", " | ")
                            Log.i(TAG, "c2s first ${n}B: $preview")
                        }
                        cout.write(buf, 0, n)
                        cout.flush()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "c2s ended: ${e.message}")
                } finally {
                    runCatching { camera.shutdownOutput() }
                }
            }, "RtspSdpProxyC2S").apply { isDaemon = true; start() }
            rewriteCameraToClient(camera.getInputStream(), client.getOutputStream())
        } catch (e: Exception) {
            Log.w(TAG, "connection error: ${e.message}")
        } finally {
            runCatching { client.close() }
            runCatching { camera.close() }
        }
    }

    private fun rewriteCameraToClient(input: InputStream, rawOut: java.io.OutputStream) {
        val out = BufferedOutputStream(rawOut)
        val source = input.buffered(65536)
        var rewritten = 0
        while (true) {
            val first = source.read()
            if (first < 0) break
            if (first == '$'.code) {
                // RTP/RTCP interleaved frame: forward untouched and tap for recording.
                val hdr = readFully(source, 3) ?: break
                val length = ((hdr[1].toInt() and 0xFF) shl 8) or (hdr[2].toInt() and 0xFF)
                val payload = readFully(source, length) ?: break
                out.write('$'.code)
                out.write(hdr)
                out.write(payload)
                out.flush()
                try {
                    recorder.onRtpPacket(hdr[0].toInt() and 0xFF, payload)
                } catch (e: Exception) {
                    Log.w(TAG, "recorder error: ${e.message}")
                }
                continue
            }
            // RTSP text message (DESCRIBE/SETUP/PLAY responses, keep-alive replies...).
            val head = ByteArrayOutputStream()
            head.write(first)
            while (!endsWithCrlfCrlf(head)) {
                val b = source.read()
                if (b < 0) {
                    out.flush()
                    Log.i(TAG, "camera relay ended, sdp rewritten=$rewritten")
                    return
                }
                head.write(b)
            }
            val headerText = head.toString(StandardCharsets.ISO_8859_1.name())
            val contentLength = headerText.lineSequence()
                .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0
            val body = if (contentLength > 0) readFully(source, contentLength) ?: break else ByteArray(0)
            var outBody = body
            var outHeader = headerText
            if (headerText.startsWith("RTSP/", ignoreCase = true) &&
                headerText.contains("application/sdp", ignoreCase = true) &&
                contentLength > 0
            ) {
                val sdp = String(body, StandardCharsets.ISO_8859_1)
                val fixed = rewriteSdp(sdp)
                if (fixed != sdp) {
                    outBody = fixed.toByteArray(StandardCharsets.ISO_8859_1)
                    outHeader = headerText.split("\r\n").joinToString("\r\n") { line ->
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            "Content-Length: ${outBody.size}"
                        } else line
                    }
                    rewritten++
                    Log.i(TAG, "rewrote SDP: ${sdp.length} -> ${outBody.size} bytes, sprop=${fixed.contains("sprop-parameter-sets=$SPS_B64")}, localControl=${fixed.contains("127.0.0.1:$port")}")
                }
            }
            out.write(outHeader.toByteArray(StandardCharsets.ISO_8859_1))
            out.write(outBody)
            out.flush()
        }
        out.flush()
        Log.i(TAG, "camera relay ended, sdp rewritten=$rewritten")
    }

    private fun readFully(input: InputStream, count: Int): ByteArray? {
        if (count < 0) return null
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(buf, offset, count - offset)
            if (n < 0) return null
            offset += n
        }
        return buf
    }

    private fun rewriteSdp(sdp: String): String {
        var s = sdp
        // Point Content-Base and a=control URLs back at this loopback proxy.
        s = s.replace("rtsp://$targetHost:$targetPort", "rtsp://127.0.0.1:$port")
        s = s.replace("rtsp://$targetHost/", "rtsp://127.0.0.1:$port/")
        // Insert real SPS/PPS into an empty sprop-parameter-sets.
        s = s.replace(Regex("sprop-parameter-sets=(?=\\r?\\n)"), "sprop-parameter-sets=$SPS_B64,$PPS_B64")
        // Actual SPS is Main profile level 4.2 (0x4d002a); SDP advertises Baseline 4.1.
        s = s.replace("profile-level-id=420029", "profile-level-id=4d002a")
        return s
    }

    private fun endsWithCrlfCrlf(buf: ByteArrayOutputStream): Boolean {
        val a = buf.toByteArray()
        if (a.size < 4) return false
        return a[a.size - 4] == 13.toByte() && a[a.size - 3] == 10.toByte() &&
            a[a.size - 2] == 13.toByte() && a[a.size - 1] == 10.toByte()
    }
}
