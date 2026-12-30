package org.cmotb.capture.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

/** Redaction rules (public artifacts must never contain credentials) + ISO-8601 formatting helpers. */
class RedactorTimeTest {

    @Test
    fun rtspUserinfoIsStrippedFromUrls() {
        assertEquals(
            "Connect rtsp://169.254.31.179:554/h264_stream now",
            Redactor.redact("Connect rtsp://admin:hunter2@169.254.31.179:554/h264_stream now"),
        )
        assertEquals("rtsps://cam.local/stream", Redactor.redact("rtsps://user:p%40ss@cam.local/stream"))
    }

    @Test
    fun authorizationAndWwwAuthenticateValuesAreRedacted() {
        val auth = "Authorization: Digest username=\"admin\", realm=\"IP Camera\", nonce=\"abc\", uri=\"rtsp://h/x\", response=\"deadbeef\""
        val out = Redactor.redact(auth)
        assertEquals("Authorization: <redacted>", out)
        assertFalse(out.contains("deadbeef"))
        assertFalse(out.contains("nonce"))
        assertFalse(out.contains("admin"))

        val www = "WWW-Authenticate: Digest realm=\"IP Camera\", nonce=\"1234567890\", qop=\"auth\", stale=\"FALSE\""
        assertEquals("WWW-Authenticate: <redacted>", Redactor.redact(www))
        val basic = "Proxy-Authorization: Basic YWRtaW46cGFzcw=="
        assertEquals("Proxy-Authorization: <redacted>", Redactor.redact(basic))
    }

    @Test
    fun passwordAssignmentsAreRedacted() {
        assertEquals("password=<redacted> login failed", Redactor.redact("password=hunter2 login failed"))
        assertEquals("pwd=<redacted> ok", Redactor.redact("pwd: /etc/secret ok"))
        val json = Redactor.redact("{\"user\":\"a\",\"password\":\"topsecret\"}")
        assertFalse(json.contains("topsecret"))
        assertTrue(json.contains("password"))
    }

    @Test
    fun knownSecretsAreReplacedEvenWithoutContext() {
        val out = Redactor.redact("auth failed for hunter2 at rtsp://h:554/h264_stream", listOf("hunter2"))
        assertFalse(out.contains("hunter2"))
        assertTrue(out.contains("<redacted>"))
        assertEquals("abc", Redactor.redact("abc", listOf("ab"))) // secrets shorter than 3 chars are ignored
        assertEquals("<redacted>", Redactor.redact("abc", listOf("abc")))
        assertFalse(Redactor.redact("token=SECRETVALUE", listOf("SECRETVALUE")).contains("SECRETVALUE"))
    }

    @Test
    fun redactUrlDropsQueryAndCredentials() {
        assertEquals(
            "rtsp://192.168.1.64:554/h264_stream",
            Redactor.redactUrl("rtsp://admin:hunter2@192.168.1.64:554/h264_stream?token=abc123"),
        )
    }

    @Test
    fun redactionIsIdempotentAndLeavesOrdinaryLinesIntact() {
        val clean = "2026-12-29T15:00:00.000Z INFO  rtsp        CONNECT eth0 -> 169.254.31.179:554"
        assertEquals(clean, Redactor.redact(clean, listOf("hunter2", "admin")))
        val once = Redactor.redact("rtsp://u:p@h:554/x Authorization: Basic abc")
        assertEquals(once, Redactor.redact(once))
    }

    @Test
    fun isoUtcHasMillisecondPrecisionAndZSuffix() {
        assertEquals("1970-01-01T00:00:00.000Z", IsoTime.utc(0))
        assertEquals("2023-11-14T22:13:20.123Z", IsoTime.utc(1_700_000_000_123L))
        assertEquals("2026-12-29T15:00:00.000Z", IsoTime.utc(1_798_556_400_000L))
        assertEquals("2026-12-29T23:59:59.999Z", IsoTime.utc(1_798_588_799_999L))
    }

    @Test
    fun isoLocalUsesZoneOffsetAndDateFollowsZone() {
        val ms = 1_700_000_000_123L
        val shanghai = ZoneId.of("Asia/Shanghai")
        assertEquals("2023-11-15T06:13:20+08:00", IsoTime.local(ms, shanghai))
        assertEquals("2023-11-15", IsoTime.date(ms, shanghai))
        assertEquals("2023-11-14T22:13:20Z", IsoTime.local(ms, ZoneOffset.UTC))
        assertEquals("2023-11-14", IsoTime.date(ms, ZoneOffset.UTC))
        assertEquals("2023-11-14T17:13:20-05:00", IsoTime.local(ms, ZoneId.of("America/New_York")))
    }

    @Test
    fun fmtHelpersHandleNullsAndBoundaries() {
        assertEquals("--", Fmt.oneDecimal(null))
        assertEquals("--", Fmt.oneDecimal(Double.NaN))
        assertEquals("15.0", Fmt.oneDecimal(14.99))
        assertEquals("--", Fmt.twoDecimal(null))
        assertEquals("0.00", Fmt.twoDecimal(0.0))
        assertEquals("--", Fmt.bytes(null))
        assertEquals("512 B", Fmt.bytes(512))
        assertEquals("1.0 KB", Fmt.bytes(1024))
        assertEquals("1.5 MB", Fmt.bytes(1_572_864))
        assertEquals("2.50 GB", Fmt.bytes(2_684_354_560))
        assertEquals("00:00", Fmt.clock(0.0))
        assertEquals("01:05", Fmt.clock(65.2))
        assertEquals("1:01:01", Fmt.clock(3661.0))
        assertEquals("00:00", Fmt.clock(-5.0))
    }

    @Test
    fun isoTimeIsLocaleIndependent() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            assertEquals("2023-11-14T22:13:20.123Z", IsoTime.utc(1_700_000_000_123L))
            assertEquals("1.5", Fmt.oneDecimal(1.5))
        } finally {
            Locale.setDefault(old)
        }
    }
}
