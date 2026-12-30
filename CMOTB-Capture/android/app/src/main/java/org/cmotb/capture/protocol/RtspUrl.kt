package org.cmotb.capture.protocol

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Parsed RTSP endpoint. [username]/[password] are never rendered: [requestUri] and [redacted]
 * contain only scheme/host/port/path, which is what goes on the wire and into logs.
 */
data class RtspUrl(
    val host: String,
    val port: Int = DEFAULT_PORT,
    val path: String = DEFAULT_PATH,
    val username: String? = null,
    val password: String? = null,
) {
    val hostForUri: String
        get() = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host

    /** Request-URI for RTSP request lines. No userinfo. */
    val requestUri: String
        get() = "rtsp://$hostForUri:$port$path"

    /** Safe display form (no credentials). */
    fun redacted(): String = requestUri

    fun credentials(): RtspCredentials? =
        if (!username.isNullOrEmpty()) RtspCredentials(username, password ?: "") else null

    companion object {
        const val DEFAULT_PORT = 554
        const val DEFAULT_PATH = "/h264_stream"

        /**
         * Parses `rtsp://<user>:<pass>@host:port/path` (also tolerates missing port/path and IPv6
         * literals in brackets). Returns null for malformed input.
         */
        fun parse(raw: String): RtspUrl? {
            val s = raw.trim()
            if (!s.startsWith("rtsp://", ignoreCase = true)) return null
            var rest = s.substring(7)
            rest = rest.substringBefore('#')
            val cut = rest.indexOfFirst { it == '/' || it == '?' }
            val authority = if (cut < 0) rest else rest.substring(0, cut)
            var path = if (cut < 0) "" else rest.substring(cut)
            if (path.isEmpty()) path = DEFAULT_PATH
            if (path.startsWith("?")) path = DEFAULT_PATH + path
            if (!path.startsWith("/")) path = "/$path"
            if (authority.isEmpty() || authority.any { it.isWhitespace() }) return null

            var user: String? = null
            var pass: String? = null
            var hostPort = authority
            val at = authority.lastIndexOf('@')
            if (at >= 0) {
                val userinfo = authority.substring(0, at)
                hostPort = authority.substring(at + 1)
                val colon = userinfo.indexOf(':')
                user = percentDecode(if (colon >= 0) userinfo.substring(0, colon) else userinfo)
                pass = if (colon >= 0) percentDecode(userinfo.substring(colon + 1)) else ""
                if (user.isEmpty()) user = null
            }
            if (hostPort.isEmpty()) return null

            var host: String
            var port = DEFAULT_PORT
            if (hostPort.startsWith("[")) {
                val close = hostPort.indexOf(']')
                if (close < 0) return null
                host = hostPort.substring(1, close)
                val tail = hostPort.substring(close + 1)
                if (tail.startsWith(":")) {
                    val p = tail.substring(1).toIntOrNull() ?: return null
                    if (p !in 1..65535) return null
                    port = p
                } else if (tail.isNotEmpty()) return null
            } else {
                val colons = hostPort.count { it == ':' }
                if (colons == 1) {
                    val idx = hostPort.lastIndexOf(':')
                    host = hostPort.substring(0, idx)
                    val p = hostPort.substring(idx + 1).toIntOrNull() ?: return null
                    if (p !in 1..65535) return null
                    port = p
                } else {
                    host = hostPort // bare IPv6 literal (no port)
                }
            }
            if (host.isEmpty() || host.any { it.isWhitespace() || it == '/' || it == '@' }) return null
            return RtspUrl(host, port, path, user, pass)
        }

        /**
         * Builds a URL from independent settings fields. If [streamField] is a full `rtsp://...`
         * URL it wins for host/port/path (and credentials when present); otherwise it is treated
         * as a path (defaults to /h264_stream).
         */
        fun fromFields(
            host: String,
            port: Int,
            streamField: String,
            username: String?,
            password: String?,
        ): RtspUrl? {
            val field = streamField.trim()
            if (field.startsWith("rtsp://", ignoreCase = true)) {
                val parsed = parse(field) ?: return null
                return parsed.copy(
                    username = parsed.username ?: username?.takeIf { it.isNotEmpty() },
                    password = if (parsed.username != null) parsed.password else password,
                )
            }
            val h = host.trim()
            if (h.isEmpty() || h.any { it.isWhitespace() } || h.contains('/')) return null
            val p = if (port in 1..65535) port else DEFAULT_PORT
            return RtspUrl(
                host = h,
                port = p,
                path = normalizePath(field),
                username = username?.takeIf { it.isNotEmpty() },
                password = password,
            )
        }

        fun normalizePath(input: String): String {
            val t = input.trim()
            if (t.isEmpty()) return DEFAULT_PATH
            if (t.startsWith("rtsp://", ignoreCase = true)) return parse(t)?.path ?: DEFAULT_PATH
            return if (t.startsWith("/")) t else "/$t"
        }

        private fun percentDecode(value: String): String = try {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        } catch (e: Exception) {
            value
        }
    }
}
