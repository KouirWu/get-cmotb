package org.cmotb.capture.protocol

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException

class RtspException(
    message: String,
    val statusCode: Int? = null,
    val kind: String = "RTSP",
) : Exception(message)

data class RtspConnectOptions(
    val handshakeTimeoutMs: Int = 8000,
    val readTimeoutMs: Int = 1500,
    val keepAliveIntervalMs: Long = 20_000L,
    val streamIdleTimeoutMs: Long = 10_000L,
    val preferredCodec: VideoCodec? = null,
    val transport: String = "RTP/AVP/TCP;unicast;interleaved=0-1",
)

data class RtspSessionInfo(
    val codec: VideoCodec,
    val payloadType: Int,
    val clockRate: Int,
    val framerate: Double?,
    val width: Int?,
    val height: Int?,
    val rtpChannel: Int,
    val rtcpChannel: Int,
    val sessionId: String,
    val controlUrl: String,
    val sdp: SdpDescription,
    val track: SdpVideoTrack,
    val authScheme: String?,
    val publicMethods: String?,
    val serverHeader: String?,
    val optionsStatus: Int?,
    val describeStatus: Int?,
    val sdpBytes: Int,
    val connectedAtMs: Long,
    val transportHeader: String?,
)

enum class ReadLoopExit { CLOSED, EOF, STREAM_TIMEOUT }

/**
 * RTSP 1.0 over TCP client for a single camera session.
 *
 * Sequence: OPTIONS -> DESCRIBE (Digest/Basic auth with 401 retry) -> SETUP (interleaved TCP) ->
 * PLAY -> read loop (RTP/RTCP interleaved + GET_PARAMETER keep-alive) -> TEARDOWN.
 *
 * The socket is supplied already connected (and bound to the Ethernet Network by the caller).
 * This class performs blocking I/O and must be driven from an IO thread. All writes are
 * serialized; [shutdown] may be called from another thread to abort the read loop.
 * Authentication headers are never logged.
 */
class RtspClient(
    private val url: RtspUrl,
    credentials: RtspCredentials?,
    private val socket: Socket,
    private val options: RtspConnectOptions = RtspConnectOptions(),
    private val logger: (String, String) -> Unit = { _, _ -> },
    private val wallMs: () -> Long = { System.currentTimeMillis() },
    private val monoMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val authenticator = RtspAuthenticator(credentials?.takeIf { it.username.isNotEmpty() })
    private val writeLock = Any()
    private val cseqLock = Any()
    private var cseq = 0
    private val baseUri: String = url.requestUri

    @Volatile
    private var closed = false
    private var input: BufferedInputStream? = null
    private var output: OutputStream? = null
    private var sessionId: String? = null
    private var keepAliveCseq: Int? = null
    private var keepAliveMethod = "GET_PARAMETER"

    var sessionInfo: RtspSessionInfo? = null
        private set
    var keepAliveOk = 0
        private set
    var keepAliveFailures = 0
        private set
    var malformedRtp = 0
        private set

    private fun log(level: String, message: String) = logger(level, message)

    private fun nextCseq(): Int = synchronized(cseqLock) { ++cseq }

    private fun writeRaw(bytes: ByteArray) {
        synchronized(writeLock) {
            val out = output ?: throw RtspException("RTSP 连接尚未建立", kind = "SOCKET")
            out.write(bytes)
            out.flush()
        }
    }

    private fun authorization(method: String, uri: String): String? =
        authenticator.authorizationHeader(method, uri)

    /**
     * Runs OPTIONS + DESCRIBE + SETUP + PLAY. On any failure throws [RtspException] whose
     * message is safe to show to the user and write to logs (no credentials).
     */
    fun handshake(probeOnly: Boolean = false): RtspSessionInfo {
        input = BufferedInputStream(socket.getInputStream(), 64 * 1024)
        output = socket.getOutputStream()
        socket.soTimeout = options.handshakeTimeoutMs

        // 1) OPTIONS
        log("INFO", "OPTIONS $baseUri")
        var optionsStatus: Int? = null
        var publicMethods: String? = null
        try {
            val opt = request("OPTIONS", baseUri)
            optionsStatus = opt.statusCode
            publicMethods = opt.header("Public")
            if (opt.isSuccess) {
                log("INFO", "OPTIONS -> ${opt.statusCode} ${opt.reason}; Public=${publicMethods ?: "-"}")
            } else {
                log("WARN", "OPTIONS -> ${opt.statusCode} ${opt.reason} (continuing with DESCRIBE)")
            }
        } catch (e: RtspException) {
            if (e.kind == "AUTH") throw e
            // OPTIONS is advisory; a server that drops it may still serve DESCRIBE.
            log("WARN", "OPTIONS failed: ${e.message}; continuing with DESCRIBE")
        }

        // 2) DESCRIBE
        log("INFO", "DESCRIBE $baseUri")
        val describe = request("DESCRIBE", baseUri, listOf("Accept" to "application/sdp"))
        if (!describe.isSuccess) {
            throw statusError("DESCRIBE", describe)
        }
        val sdpText = String(describe.body, Charsets.UTF_8)
        if (sdpText.isBlank() || !sdpText.contains("v=")) {
            throw RtspException("DESCRIBE 返回 200 但 SDP 为空或无法解析（${describe.body.size} 字节）", describe.statusCode, "SDP")
        }
        log("INFO", "DESCRIBE -> ${describe.statusCode} ${describe.reason}; SDP ${describe.body.size} 字节; Server=${describe.header("Server") ?: "-"}")
        val baseForControl = describe.header("Content-Base")?.trim()?.takeIf { it.isNotEmpty() }
            ?: describe.header("Content-Location")?.trim()?.takeIf { it.isNotEmpty() }
        val sdp = try {
            SdpParser.parse(sdpText, baseUri, baseForControl)
        } catch (e: Exception) {
            throw RtspException("SDP 解析失败: ${e.javaClass.simpleName}: ${e.message}", describe.statusCode, "SDP")
        }
        val track = sdp.pickVideoTrack(options.preferredCodec)
            ?: throw RtspException(
                "SDP 中没有受支持的视频轨道（需要 H.264/H.265；发现: ${sdp.availableCodecs.joinToString { it.label }.ifEmpty { "无" }}）",
                describe.statusCode,
                "SDP",
            )
        val spsInfo = SpsResolver.parse(track.codec, if (track.codec == VideoCodec.H264) track.sps else track.sps)
        log(
            "INFO",
            "SDP track: pt=${track.payloadType} ${track.codec.label} ${track.clockRate}Hz control=${track.controlUrl} " +
                "packetization-mode=${track.packetizationMode ?: "-"} sprop(sps=${track.sps.size},pps=${track.pps.size},vps=${track.vps.size}) " +
                "resolution=${spsInfo?.let { "${it.width}x${it.height}" } ?: "unknown"}",
        )

        if (probeOnly) {
            val info = RtspSessionInfo(
                codec = track.codec,
                payloadType = track.payloadType,
                clockRate = track.clockRate,
                framerate = track.framerate,
                width = spsInfo?.width,
                height = spsInfo?.height,
                rtpChannel = -1,
                rtcpChannel = -1,
                sessionId = "",
                controlUrl = track.controlUrl,
                sdp = sdp,
                track = track,
                authScheme = authenticator.lastScheme,
                publicMethods = publicMethods,
                serverHeader = describe.header("Server") ?: describe.header("Server-Version"),
                optionsStatus = optionsStatus,
                describeStatus = describe.statusCode,
                sdpBytes = describe.body.size,
                connectedAtMs = wallMs(),
                transportHeader = null,
            )
            sessionInfo = info
            return info
        }

        // 3) SETUP (interleaved RTP/RTCP over the same TCP connection)
        val setupUri = track.controlUrl.ifBlank { baseUri }
        log("INFO", "SETUP $setupUri (${options.transport})")
        val setup = request("SETUP", setupUri, listOf("Transport" to options.transport))
        if (!setup.isSuccess) throw statusError("SETUP", setup)
        val transportResp = setup.header("Transport")
        val channel = parseInterleaved(transportResp)
        val session = setup.header("Session")?.substringBefore(';')?.trim().orEmpty()
        if (session.isEmpty()) throw RtspException("SETUP 响应缺少 Session 头", setup.statusCode, "PROTOCOL")
        sessionId = session
        log("INFO", "SETUP -> ${setup.statusCode} ${setup.reason}; Transport=${transportResp ?: "-"}; Session established")

        // 4) PLAY
        log("INFO", "PLAY $baseUri (Session)")
        val play = request("PLAY", baseUri, listOf("Session" to session, "Range" to "npt=0.000-"))
        if (!play.isSuccess) throw statusError("PLAY", play)
        log("INFO", "PLAY -> ${play.statusCode} ${play.reason}")

        val info = RtspSessionInfo(
            codec = track.codec,
            payloadType = track.payloadType,
            clockRate = track.clockRate,
            framerate = track.framerate,
            width = spsInfo?.width,
            height = spsInfo?.height,
            rtpChannel = channel.first,
            rtcpChannel = channel.second,
            sessionId = session,
            controlUrl = setupUri,
            sdp = sdp,
            track = track,
            authScheme = authenticator.lastScheme,
            publicMethods = publicMethods,
            serverHeader = describe.header("Server") ?: describe.header("Server-Version"),
            optionsStatus = optionsStatus,
            describeStatus = describe.statusCode,
            sdpBytes = describe.body.size,
            connectedAtMs = wallMs(),
            transportHeader = transportResp,
        )
        sessionInfo = info
        log(
            "INFO",
            "RTSP session established: codec=${track.codec.label} ${info.width ?: "?"}x${info.height ?: "?"} " +
                "channels=${channel.first}/${channel.second} auth=${authenticator.lastScheme ?: "none"}",
        )
        return info
    }

    private fun parseInterleaved(transport: String?): Pair<Int, Int> {
        if (transport != null) {
            val m = Regex("interleaved\\s*=\\s*(\\d+)(?:-(\\d+))?", RegexOption.IGNORE_CASE).find(transport)
            if (m != null) {
                val a = m.groupValues[1].toIntOrNull() ?: 0
                val b = m.groupValues.getOrNull(2)?.toIntOrNull() ?: (a + 1)
                return a to b
            }
        }
        return 0 to 1
    }

    private fun statusError(step: String, resp: RtspResponse): RtspException {
        val hint = when (resp.statusCode) {
            401 -> "认证失败：用户名或密码错误，或相机不接受该认证方式"
            403 -> "服务器拒绝访问（403 Forbidden）"
            404 -> "流路径不存在（404 Not Found），请检查流地址/路径"
            405 -> "服务器不允许该 RTSP 方法（${resp.statusCode}）"
            453 -> "带宽/客户端数量不足（453 Not Enough Bandwidth）"
            454 -> "会话不存在或已过期（454 Session Not Found）"
            455 -> "服务器当前不可用（455 Method Not Valid in This State）"
            461 -> "服务器不支持所请求的传输方式（461 Unsupported Transport）"
            500 -> "服务器内部错误（500）"
            503 -> "服务器繁忙（503 Service Unavailable）"
            else -> "服务器返回 ${resp.statusCode} ${resp.reason}"
        }
        return RtspException("$step 失败：$hint", resp.statusCode, "RTSP_STATUS")
    }

    /**
     * Sends a request and waits for the matching response. Transparently handles 401 by
     * selecting Digest (preferred) or Basic and retrying up to two times.
     */
    private fun request(method: String, uri: String, extraHeaders: List<Pair<String, String>> = emptyList()): RtspResponse {
        var authAttempts = 0
        while (true) {
            val myCseq = nextCseq()
            val headers = ArrayList<Pair<String, String>>()
            headers.addAll(extraHeaders)
            authorization(method, uri)?.let { headers.add("Authorization" to it) }
            val bytes = RtspCodec.buildRequest(method, uri, myCseq, headers)
            writeRaw(bytes)
            val resp = readResponse(myCseq)
            if (resp.statusCode == 401) {
                val challenges = WwwAuthenticate.parse(resp.headerAll("WWW-Authenticate"))
                val schemes = challenges.joinToString(",") { if (it is AuthChallenge.Digest) "Digest" else "Basic" }
                if (authAttempts >= 2) {
                    throw RtspException("$method 认证失败（401）：用户名或密码不正确，或服务器要求的认证方式不受支持", 401, "AUTH")
                }
                if (!authenticator.onUnauthorized(challenges)) {
                    val why = if (authenticator.hasCredentials) "服务器未提供受支持的认证挑战（$schemes）"
                    else "服务器要求认证（401），但未配置用户名/密码"
                    throw RtspException("$method 认证失败：$why", 401, "AUTH")
                }
                authAttempts++
                log("INFO", "$method -> 401; challenge=[$schemes]; retry #$authAttempts with ${authenticator.lastScheme}")
                continue
            }
            return resp
        }
    }

    private fun readResponse(expectedCseq: Int): RtspResponse {
        while (true) {
            val incoming = try {
                RtspCodec.readIncoming(input!!)
            } catch (e: SocketTimeoutException) {
                throw RtspException("RTSP 握手超时（${options.handshakeTimeoutMs} ms 内未收到响应）", kind = "TIMEOUT")
            } catch (e: SocketException) {
                throw RtspException("RTSP 连接被关闭: ${e.message}", kind = "SOCKET")
            } catch (e: java.io.IOException) {
                throw RtspException("RTSP 读取失败: ${e.javaClass.simpleName}", kind = "IO")
            }
            if (incoming == null) throw RtspException("RTSP 连接在握手完成前被服务器关闭", kind = "EOF")
            when (incoming) {
                is RtspIncoming.Response -> {
                    val cseqHeader = incoming.response.header("CSeq")?.trim()?.toIntOrNull()
                    if (cseqHeader == null || cseqHeader == expectedCseq) return incoming.response
                }
                is RtspIncoming.Interleaved -> {
                    // Data arriving before PLAY is unexpected; ignore it.
                }
            }
        }
    }

    /**
     * Blocking read loop after PLAY. Invokes [onRtp] for RTP packets on the negotiated channel
     * (synchronously, in arrival order) and handles GET_PARAMETER keep-alive + RTCP.
     * Returns when closed locally, on EOF, or after the stream has been idle for
     * [RtspConnectOptions.streamIdleTimeoutMs]. Throws [RtspException] on socket/protocol errors.
     */
    fun readLoop(
        onRtp: (RtpPacket) -> Unit,
        onRtcp: (ByteArray) -> Unit = {},
    ): ReadLoopExit {
        val info = sessionInfo ?: throw RtspException("readLoop called before handshake", kind = "STATE")
        val stream = input ?: throw RtspException("RTSP input not initialized", kind = "STATE")
        socket.soTimeout = options.readTimeoutMs
        var lastRtpAt = monoMs()
        var lastKeepAliveSent = monoMs()
        log("INFO", "read loop started (rtp channel ${info.rtpChannel}, idle timeout ${options.streamIdleTimeoutMs} ms)")

        while (!closed) {
            val now = monoMs()
            if (now - lastKeepAliveSent >= options.keepAliveIntervalMs) {
                lastKeepAliveSent = now
                runCatching { sendKeepAlive() }.onFailure {
                    if (!closed) log("WARN", "keepalive send failed: ${it.javaClass.simpleName}")
                }
            }
            try {
                val incoming = RtspCodec.readIncoming(stream)
                if (incoming == null) {
                    log("INFO", "RTSP server closed the connection (EOF)")
                    return ReadLoopExit.EOF
                }
                when (incoming) {
                    is RtspIncoming.Interleaved -> {
                        when (incoming.channel) {
                            info.rtpChannel -> {
                                val pkt = RtpParser.parse(incoming.data)
                                if (pkt == null) {
                                    malformedRtp++
                                    if (malformedRtp <= 3 || malformedRtp % 50 == 0) {
                                        log("WARN", "malformed RTP datagram dropped (total $malformedRtp, ${incoming.data.size} bytes)")
                                    }
                                } else {
                                    lastRtpAt = monoMs()
                                    val stamped = pkt.copy(
                                        arrivalMonotonicMs = lastRtpAt,
                                        arrivalUtcMs = wallMs(),
                                    )
                                    onRtp(stamped)
                                }
                            }
                            info.rtcpChannel -> onRtcp(incoming.data)
                            else -> {
                                // Unknown interleaved channel: ignore quietly.
                            }
                        }
                    }
                    is RtspIncoming.Response -> handleKeepAliveResponse(incoming.response)
                }
            } catch (e: SocketTimeoutException) {
                if (closed) break
                if (monoMs() - lastRtpAt > options.streamIdleTimeoutMs) {
                    log("WARN", "no RTP received for ${options.streamIdleTimeoutMs} ms (stream idle timeout)")
                    return ReadLoopExit.STREAM_TIMEOUT
                }
            } catch (e: SocketException) {
                if (closed) break
                throw RtspException("RTSP 连接中断: ${e.message ?: e.javaClass.simpleName}", kind = "SOCKET")
            } catch (e: java.io.IOException) {
                if (closed) break
                throw RtspException("RTSP 读取异常: ${e.javaClass.simpleName}: ${e.message}", kind = "IO")
            }
        }
        return ReadLoopExit.CLOSED
    }

    private fun sendKeepAlive() {
        val uri = baseUri
        val myCseq = nextCseq()
        val headers = ArrayList<Pair<String, String>>()
        sessionId?.let { headers.add("Session" to it) }
        authorization(keepAliveMethod, uri)?.let { headers.add("Authorization" to it) }
        val req = RtspCodec.buildRequest(keepAliveMethod, uri, myCseq, headers)
        writeRaw(req)
        keepAliveCseq = myCseq
        log("DEBUG", "keepalive $keepAliveMethod sent (CSeq $myCseq)")
    }

    private fun handleKeepAliveResponse(resp: RtspResponse) {
        val respCseq = resp.header("CSeq")?.trim()?.toIntOrNull()
        if (respCseq == null || respCseq != keepAliveCseq) {
            log("DEBUG", "server response ${resp.statusCode} ${resp.reason} (CSeq ${respCseq ?: "?"}) ignored")
            return
        }
        when {
            resp.isSuccess -> {
                keepAliveOk++
                log("DEBUG", "keepalive $keepAliveMethod -> ${resp.statusCode} OK")
            }
            resp.statusCode == 401 -> {
                val challenges = WwwAuthenticate.parse(resp.headerAll("WWW-Authenticate"))
                if (authenticator.onUnauthorized(challenges)) {
                    log("INFO", "keepalive 401; re-authenticating with ${authenticator.lastScheme}")
                    runCatching { sendKeepAlive() }
                } else {
                    keepAliveFailures++
                    log("WARN", "keepalive 401 but no usable challenge")
                }
            }
            resp.statusCode == 405 || resp.statusCode == 501 -> {
                if (keepAliveMethod == "GET_PARAMETER") {
                    keepAliveMethod = "OPTIONS"
                    log("INFO", "GET_PARAMETER not supported (${resp.statusCode}); keepalive falls back to OPTIONS")
                    runCatching { sendKeepAlive() }
                } else {
                    keepAliveFailures++
                    log("WARN", "keepalive failed: ${resp.statusCode} ${resp.reason}")
                }
            }
            else -> {
                keepAliveFailures++
                log("WARN", "keepalive -> ${resp.statusCode} ${resp.reason}")
            }
        }
    }

    /** Sends TEARDOWN (best effort, no response wait) and closes the socket, unblocking readLoop. */
    fun shutdown(sendTeardown: Boolean = true) {
        if (closed) return
        closed = true
        if (sendTeardown) {
            runCatching {
                val session = sessionId
                if (session != null && output != null) {
                    val myCseq = nextCseq()
                    val headers = ArrayList<Pair<String, String>>()
                    headers.add("Session" to session)
                    authorization("TEARDOWN", baseUri)?.let { headers.add("Authorization" to it) }
                    writeRaw(RtspCodec.buildRequest("TEARDOWN", baseUri, myCseq, headers))
                    log("INFO", "TEARDOWN sent")
                }
            }
        }
        runCatching { socket.close() }
        closed = true
    }

    fun closeSilently() {
        closed = true
        runCatching { socket.close() }
    }

    fun isClosed(): Boolean = closed

    /** Keeps Kotlin from flagging the unused import when compiling on JVM. */
    @Suppress("unused")
    private fun inputStream(): InputStream? = input
}
