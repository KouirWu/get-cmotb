package org.cmotb.capture.protocol

import java.io.ByteArrayOutputStream
import java.io.InputStream

data class RtspResponse(
    val version: String,
    val statusCode: Int,
    val reason: String,
    val headers: Map<String, List<String>>,
    val body: ByteArray,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    fun headerAll(name: String): List<String> =
        headers.entries.filter { it.key.equals(name, ignoreCase = true) }.flatMap { it.value }

    val isSuccess: Boolean get() = statusCode in 200..299
    val statusLine: String get() = "$version $statusCode $reason"
}

sealed class RtspIncoming {
    data class Response(val response: RtspResponse, val cseq: Int?) : RtspIncoming()
    data class Interleaved(val channel: Int, val data: ByteArray) : RtspIncoming()
}

object RtspCodec {
    const val USER_AGENT = "CMOTB-Capture/0.1.0"

    /** Builds a request with CRLF line endings. No header value may contain CR/LF. */
    fun buildRequest(
        method: String,
        uri: String,
        cseq: Int,
        headers: List<Pair<String, String>> = emptyList(),
        body: ByteArray = ByteArray(0),
    ): ByteArray {
        val sb = StringBuilder()
        sb.append(method).append(' ').append(uri).append(" RTSP/1.0\r\n")
        sb.append("CSeq: ").append(cseq).append("\r\n")
        sb.append("User-Agent: ").append(USER_AGENT).append("\r\n")
        var hasContentLength = false
        for ((name, value) in headers) {
            // Header injection defense: CR/LF runs in names/values can never start a new header line.
            val cleanName = name.replace(Regex("[\\r\\n]+"), " ").trim()
            val cleanValue = value.replace(Regex("[\\r\\n]+"), " ")
            if (cleanName.equals("Content-Length", ignoreCase = true)) hasContentLength = true
            if (cleanName.equals("CSeq", ignoreCase = true)) continue
            if (cleanName.equals("User-Agent", ignoreCase = true)) continue
            sb.append(cleanName).append(": ").append(cleanValue).append("\r\n")
        }
        if (body.isNotEmpty() && !hasContentLength) sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("\r\n")
        val head = sb.toString().toByteArray(Charsets.ISO_8859_1)
        if (body.isEmpty()) return head
        return head + body
    }

    /** Parses a status line + header block (without body). */
    fun parseHeaderBlock(headerText: String): RtspResponse? {
        val lines = headerText.split("\r\n", "\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val statusParts = lines[0].trim().split(Regex("\\s+"), limit = 3)
        if (statusParts.size < 2 || !statusParts[0].startsWith("RTSP/", ignoreCase = true)) return null
        val code = statusParts[1].toIntOrNull() ?: return null
        val reason = statusParts.getOrElse(2) { "" }
        val headers = LinkedHashMap<String, MutableList<String>>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim()
            val value = line.substring(idx + 1).trim()
            headers.getOrPut(name) { mutableListOf() }.add(value)
        }
        return RtspResponse(
            version = statusParts[0],
            statusCode = code,
            reason = reason,
            headers = headers.mapValues { it.value.toList() },
            body = ByteArray(0),
        )
    }

    /** Parses a complete response buffer (handy in tests and for non-streaming use). */
    fun parseResponse(bytes: ByteArray): RtspResponse? {
        val headEnd = findHeaderEnd(bytes)
        if (headEnd < 0) return null
        val head = String(bytes, 0, headEnd, Charsets.ISO_8859_1)
        val base = parseHeaderBlock(head) ?: return null
        val body = bytes.copyOfRange(headEnd + 4, bytes.size)
        val declared = base.header("Content-Length")?.trim()?.toIntOrNull()
        val trimmed = if (declared != null && declared in 0..body.size) body.copyOfRange(0, declared) else body
        return base.copy(body = trimmed)
    }

    /**
     * Reads one RTSP message (or an interleaved `$` frame) from [input]. Returns null at EOF.
     * Blocking; socket timeouts surface as SocketTimeoutException to the caller.
     */
    fun readIncoming(input: InputStream, pendingByte: Int = -1): RtspIncoming? {
        var first = pendingByte
        if (first < 0) {
            first = input.read()
            if (first < 0) return null
        }
        if (first == '$'.code) {
            val header = ByteArray(3)
            if (!readFully(input, header)) return null
            val channel = header[0].toInt() and 0xFF
            val length = ((header[1].toInt() and 0xFF) shl 8) or (header[2].toInt() and 0xFF)
            val payload = ByteArray(length)
            if (!readFully(input, payload)) return null
            return RtspIncoming.Interleaved(channel, payload)
        }
        val line = readLine(input, first) ?: return null
        val headerLines = ArrayList<String>()
        headerLines.add(line)
        while (true) {
            val l = readLine(input) ?: return null
            if (l.isEmpty()) break
            headerLines.add(l)
        }
        val head = headerLines.joinToString("\r\n")
        val base = parseHeaderBlock(head) ?: return null
        val contentLength = base.header("Content-Length")?.trim()?.toIntOrNull() ?: 0
        val body = if (contentLength > 0) {
            val buf = ByteArray(contentLength)
            if (!readFully(input, buf)) return null
            buf
        } else ByteArray(0)
        val cseq = base.header("CSeq")?.trim()?.toIntOrNull()
        return RtspIncoming.Response(base.copy(body = body), cseq)
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var off = 0
        while (off < buffer.size) {
            val n = input.read(buffer, off, buffer.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    private fun readLine(input: InputStream, first: Int = -1): String? {
        val out = ByteArrayOutputStream()
        var b = first
        if (b < 0) b = input.read()
        if (b < 0) return null
        while (b >= 0) {
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
            b = input.read()
        }
        if (b < 0) return null
        return out.toString(Charsets.ISO_8859_1.name())
    }

    private fun findHeaderEnd(bytes: ByteArray): Int {
        for (i in 0 until bytes.size - 3) {
            if (bytes[i] == 13.toByte() && bytes[i + 1] == 10.toByte() &&
                bytes[i + 2] == 13.toByte() && bytes[i + 3] == 10.toByte()
            ) return i
        }
        return -1
    }
}
