package org.cmotb.capture.core

/**
 * Defense-in-depth redaction for anything written to logs / exported text.
 * Passwords, RTSP userinfo and authentication headers must never reach the public artifacts.
 */
object Redactor {
    private val RTSP_USERINFO = Regex("(?i)(rtsps?://)[^/\\s@]+@")
    private val AUTH_HEADER = Regex(
        "(?i)\\b(authorization|www-authenticate|proxy-authorization|proxy-authenticate)\\s*:\\s*[^\\r\\n]*"
    )
    // Also matches JSON-style `"password":"secret"` where a quote sits between the key and the ':'.
    private val PASSWORD_FIELD = Regex("(?i)\\b(password|passwd|pwd)\"?\\s*[=:]\\s*\"?[^\\s,;\"&]+")

    /**
     * Removes userinfo from RTSP URLs, replaces auth header values and any known secret literals.
     * `secrets` should contain the configured password / username (short strings < 3 chars are
     * skipped to avoid mangling ordinary log text).
     */
    fun redact(text: String, secrets: Collection<String> = emptyList()): String {
        var out = RTSP_USERINFO.replace(text, "$1")
        out = AUTH_HEADER.replace(out) { m -> "${m.groupValues[1]}: <redacted>" }
        out = PASSWORD_FIELD.replace(out) { m -> "${m.groupValues[1]}=<redacted>" }
        for (secret in secrets) {
            if (secret.length >= 3) out = out.replace(secret, "<redacted>")
        }
        return out
    }

    /** Redacts a URL for display (no userinfo, no credentials). */
    fun redactUrl(url: String, secrets: Collection<String> = emptyList()): String =
        redact(url, secrets).substringBefore('?')
}
