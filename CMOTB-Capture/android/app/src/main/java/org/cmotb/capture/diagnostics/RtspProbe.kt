package org.cmotb.capture.diagnostics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.cmotb.capture.connection.EthernetMonitor
import org.cmotb.capture.connection.SocketConnector
import org.cmotb.capture.connection.TransportSelector
import org.cmotb.capture.connection.TransportUnavailableException
import org.cmotb.capture.core.Clock
import org.cmotb.capture.core.EventLog
import org.cmotb.capture.protocol.RtspClient
import org.cmotb.capture.protocol.RtspConnectOptions
import org.cmotb.capture.protocol.RtspException
import org.cmotb.capture.protocol.RtspUrl
import org.cmotb.capture.settings.AppSettings
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList

/** Result of a read-only RTSP handshake probe (OPTIONS + DESCRIBE only; no SETUP/PLAY). */
data class ProbeResult(
    val ok: Boolean,
    val summary: String,
    val detail: String = "",
    val steps: List<String> = emptyList(),
    val endpoint: String? = null,
    val transportLabel: String? = null,
    val isTestTransport: Boolean = false,
    val authScheme: String? = null,
    val codec: String? = null,
    val resolution: String? = null,
    val optionsStatus: Int? = null,
    val describeStatus: Int? = null,
    val elapsedMs: Long = 0,
)

/**
 * Read-only RTSP diagnostics. It opens a real TCP connection bound to the Ethernet Network (or the
 * explicit debug-only fallback), runs OPTIONS + DESCRIBE with the configured credentials, and
 * closes the connection without SETUP/PLAY. It never changes the live capture session.
 */
object RtspProbe {
    suspend fun probe(
        settings: AppSettings,
        ethernetMonitor: EthernetMonitor,
        log: EventLog,
        clock: Clock,
    ): ProbeResult = withContext(Dispatchers.IO) {
        val steps = CopyOnWriteArrayList<String>()
        val startedAt = clock.elapsedRealtimeNanosMs()
        fun elapsed(): Long = clock.elapsedRealtimeNanosMs() - startedAt
        var socket: Socket? = null
        var client: RtspClient? = null
        try {
            val url = RtspUrl.fromFields(
                host = settings.cameraIp,
                port = settings.rtspPort,
                streamField = settings.streamField,
                username = settings.username,
                password = settings.password,
            )
            if (url == null) {
                return@withContext ProbeResult(
                    ok = false,
                    summary = "RTSP 地址无效：请检查摄像机 IP / 端口 / 流路径",
                    steps = steps.toList(),
                    elapsedMs = elapsed(),
                )
            }
            val eth = ethernetMonitor.state.value
            val route = try {
                TransportSelector.resolve(eth, runCatching { ethernetMonitor.currentDefault() }.getOrNull())
            } catch (e: TransportUnavailableException) {
                log.warn("probe", "PROBE blocked: ${e.message}")
                return@withContext ProbeResult(
                    ok = false,
                    summary = "传输不可用：${e.message}",
                    detail = "未发送任何 RTSP 请求；请检查以太网/Wi-Fi 设置（TEST ONLY 联调通道仅 debug 构建可用）。",
                    steps = steps.toList(),
                    endpoint = url.requestUri,
                    elapsedMs = elapsed(),
                )
            }
            steps.add("传输: ${route.label}${if (route.isTestFallback) "（TEST ONLY 联调通道）" else ""}")
            steps.add("TCP 连接 ${url.requestUri} …")
            log.info("probe", "PROBE start ${url.requestUri} via ${if (route.isTestFallback) "TEST-ONLY default network" else "ethernet ${route.interfaceName ?: "?"}"}")
            val sock = SocketConnector.tcp(route, url.host, url.port, 5000)
            socket = sock
            val c = RtspClient(
                url = url,
                credentials = url.credentials(),
                socket = sock,
                options = RtspConnectOptions(handshakeTimeoutMs = 8000),
                logger = { level, msg ->
                    steps.add("[$level] $msg")
                    log.info("probe", msg)
                },
                wallMs = { clock.wallTimeMs() },
                monoMs = { clock.elapsedRealtimeNanosMs() },
            )
            client = c
            val info = c.handshake(probeOnly = true)
            val resolution = if (info.width != null && info.height != null) "${info.width}x${info.height}" else null
            val detail = buildString {
                append("codec=${info.codec.label}")
                append(" resolution=${resolution ?: "unknown(SPS/SDP)"}")
                append(" payload_type=${info.payloadType}")
                append(" clock_rate=${info.clockRate}")
                append(" framerate=${info.framerate ?: "n/a"}")
                append(" auth=${info.authScheme ?: "none"}")
                append(" sdp_bytes=${info.sdpBytes}")
                append(" server=${info.serverHeader ?: "n/a"}")
            }
            val res = ProbeResult(
                ok = true,
                summary = "RTSP 只读握手成功（OPTIONS + DESCRIBE；未 SETUP/PLAY，不影响当前会话）",
                detail = detail,
                steps = steps.toList(),
                endpoint = url.requestUri,
                transportLabel = route.label,
                isTestTransport = route.isTestFallback,
                authScheme = info.authScheme,
                codec = info.codec.label,
                resolution = resolution,
                optionsStatus = info.optionsStatus,
                describeStatus = info.describeStatus,
                elapsedMs = elapsed(),
            )
            log.info("probe", "PROBE ok ${res.detail}")
            res
        } catch (e: Exception) {
            val reason = describe(e)
            log.error("probe", "PROBE failed: $reason")
            ProbeResult(
                ok = false,
                summary = "RTSP 探测失败：$reason",
                detail = "已记录完整步骤；本次探测为只读（不会 SETUP/PLAY，也不会修改当前录像会话）。",
                steps = steps.toList(),
                elapsedMs = elapsed(),
            )
        } finally {
            runCatching { client?.shutdown(sendTeardown = false) }
            runCatching { client?.closeSilently() }
            runCatching { socket?.close() }
        }
    }

    private fun describe(e: Throwable): String = when (e) {
        is TransportUnavailableException -> e.message ?: "传输不可用"
        is RtspException -> e.message ?: "RTSP 错误"
        is SocketTimeoutException -> "连接/握手超时（${e.message ?: "timeout"}）"
        is ConnectException -> "连接被拒绝或主机不可达（${e.message ?: "connect failed"}）"
        is NoRouteToHostException -> "无法到达主机（${e.message ?: ""}）"
        is UnknownHostException -> "无法解析主机（${e.message ?: ""}）"
        is SocketException -> "套接字错误：${e.message ?: e.javaClass.simpleName}"
        is IOException -> "I/O 错误：${e.javaClass.simpleName}: ${e.message ?: ""}"
        else -> "${e.javaClass.simpleName}: ${e.message ?: "未知错误"}"
    }
}
