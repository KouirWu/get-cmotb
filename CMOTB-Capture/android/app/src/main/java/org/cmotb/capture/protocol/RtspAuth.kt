package org.cmotb.capture.protocol

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class RtspCredentials(val username: String, val password: String)

sealed class AuthChallenge {
    data class Digest(
        val realm: String,
        val nonce: String,
        val opaque: String? = null,
        val qop: List<String> = emptyList(),
        val algorithm: String? = null,
        val stale: Boolean = false,
    ) : AuthChallenge()

    data class Basic(val realm: String? = null) : AuthChallenge()
}

/**
 * RFC 2617 Digest (MD5, qop=auth) and RFC 7617 Basic helpers.
 * Pure functions so they can be verified against the RFC test vector in JVM unit tests.
 */
object DigestAuth {
    fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return hex(digest)
    }

    fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format("%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    fun ncHex(nc: Int): String = String.format("%08x", nc)

    /** Computes the `response` value. [qop] may be null for legacy RFC 2069 mode. */
    fun response(
        username: String,
        password: String,
        realm: String,
        nonce: String,
        uri: String,
        method: String,
        qop: String? = null,
        nc: Int? = null,
        cnonce: String? = null,
    ): String {
        val ha1 = md5Hex("$username:$realm:$password")
        val ha2 = md5Hex("$method:$uri")
        return if (qop == null) {
            md5Hex("$ha1:$nonce:$ha2")
        } else {
            require(nc != null && cnonce != null) { "qop requires nc and cnonce" }
            md5Hex("$ha1:$nonce:${ncHex(nc)}:$cnonce:$qop:$ha2")
        }
    }

    /**
     * Builds the full `Authorization: Digest ...` header value (without the header name).
     * [algorithm] is emitted only when the server supplied one (MD5 is the default).
     */
    fun buildAuthorization(
        username: String,
        password: String,
        realm: String,
        nonce: String,
        uri: String,
        method: String,
        qop: String? = null,
        nc: Int? = null,
        cnonce: String? = null,
        opaque: String? = null,
        algorithm: String? = null,
    ): String {
        val resp = response(username, password, realm, nonce, uri, method, qop, nc, cnonce)
        val sb = StringBuilder("Digest ")
        sb.append("username=\"").append(escapeQuoted(username)).append("\", ")
        sb.append("realm=\"").append(escapeQuoted(realm)).append("\", ")
        sb.append("nonce=\"").append(escapeQuoted(nonce)).append("\", ")
        sb.append("uri=\"").append(escapeQuoted(uri)).append("\", ")
        sb.append("response=\"").append(resp).append("\"")
        if (algorithm != null && algorithm.isNotBlank()) sb.append(", algorithm=").append(algorithm.trim())
        if (qop != null) {
            sb.append(", qop=").append(qop)
            sb.append(", nc=").append(ncHex(nc ?: 1))
            sb.append(", cnonce=\"").append(escapeQuoted(cnonce ?: "")).append("\"")
        }
        if (!opaque.isNullOrEmpty()) sb.append(", opaque=\"").append(escapeQuoted(opaque)).append("\"")
        return sb.toString()
    }

    fun basicAuthorization(username: String, password: String): String {
        val token = Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
        return "Basic $token"
    }

    private fun escapeQuoted(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")
}

object WwwAuthenticate {
    private val PARAM = Regex("([A-Za-z0-9_-]+)\\s*=\\s*(?:\"((?:[^\"\\\\]|\\\\.)*)\"|([^,\\s]+))")
    private val BASIC_REALM = Regex("(?i)realm\\s*=\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")

    /** Parses all WWW-Authenticate header values (one challenge per header, Digest preferred later). */
    fun parse(headers: List<String>): List<AuthChallenge> {
        val out = mutableListOf<AuthChallenge>()
        for (raw in headers) {
            val value = raw.trim()
            when {
                value.startsWith("Digest ", ignoreCase = true) ||
                    value.equals("Digest", ignoreCase = true) -> parseDigest(value.substring(6))?.let { out.add(it) }
                value.startsWith("Basic", ignoreCase = true) -> {
                    val realm = BASIC_REALM.find(value)?.groupValues?.get(1)?.let { unescape(it) }
                    out.add(AuthChallenge.Basic(realm))
                }
            }
        }
        return out
    }

    fun parseDigest(params: String): AuthChallenge.Digest? {
        val map = HashMap<String, String>()
        for (m in PARAM.findAll(params)) {
            val key = m.groupValues[1].lowercase()
            val value = if (m.groupValues[2].isNotEmpty() || m.value.contains('"')) unescape(m.groupValues[2]) else m.groupValues[3]
            map[key] = value
        }
        val realm = map["realm"] ?: return null
        val nonce = map["nonce"] ?: return null
        if (nonce.isEmpty()) return null
        val qop = map["qop"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        return AuthChallenge.Digest(
            realm = realm,
            nonce = nonce,
            opaque = map["opaque"],
            qop = qop,
            algorithm = map["algorithm"],
            stale = map["stale"]?.equals("true", ignoreCase = true) == true,
        )
    }

    private fun unescape(value: String): String {
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                sb.append(value[i + 1]); i += 2
            } else {
                sb.append(c); i++
            }
        }
        return sb.toString()
    }
}

/**
 * Stateful authenticator for one RTSP session. It never logs or exposes its header value.
 * Call [onUnauthorized] with the parsed challenges, then retry the request with
 * [authorizationHeader].
 */
class RtspAuthenticator(
    private val credentials: RtspCredentials?,
    private val cnonceFactory: () -> String = { randomHex(16) },
) {
    private var digest: AuthChallenge.Digest? = null
    private var useBasic = false
    private var nc = 0

    var lastScheme: String? = null
        private set

    val hasCredentials: Boolean
        get() = credentials != null && credentials.username.isNotEmpty()

    @Synchronized
    fun onUnauthorized(challenges: List<AuthChallenge>): Boolean {
        if (!hasCredentials) return false
        val digestChallenge = challenges.filterIsInstance<AuthChallenge.Digest>().firstOrNull {
            it.algorithm == null || it.algorithm.equals("MD5", ignoreCase = true)
        }
        if (digestChallenge != null) {
            val previous = digest
            digest = digestChallenge
            if (previous == null || previous.nonce != digestChallenge.nonce) nc = 0
            useBasic = false
            return true
        }
        val basic = challenges.filterIsInstance<AuthChallenge.Basic>().firstOrNull()
        if (basic != null) {
            useBasic = true
            return true
        }
        return false
    }

    /**
     * Synchronized because the read-loop (keep-alive) and the UI thread (TEARDOWN on disconnect)
     * may both ask for a header, and both read/increment the same nonce counter state.
     */
    @Synchronized
    fun authorizationHeader(method: String, uri: String): String? {
        val creds = credentials ?: return null
        if (!hasCredentials) return null
        val d = digest
        if (d != null) {
            val qopValue = when {
                d.qop.isEmpty() -> null
                d.qop.any { it.equals("auth", ignoreCase = true) } -> "auth"
                else -> return null // auth-int only: not supported
            }
            nc += 1
            lastScheme = "Digest"
            return DigestAuth.buildAuthorization(
                username = creds.username,
                password = creds.password,
                realm = d.realm,
                nonce = d.nonce,
                uri = uri,
                method = method,
                qop = qopValue,
                nc = if (qopValue != null) nc else null,
                cnonce = if (qopValue != null) cnonceFactory() else null,
                opaque = d.opaque,
                algorithm = d.algorithm,
            )
        }
        if (useBasic) {
            lastScheme = "Basic"
            return DigestAuth.basicAuthorization(creds.username, creds.password)
        }
        return null
    }

    companion object {
        private val random = SecureRandom()

        fun randomHex(byteCount: Int): String {
            val bytes = ByteArray(byteCount)
            random.nextBytes(bytes)
            return DigestAuth.hex(bytes)
        }
    }
}
