package org.cmotb.capture.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Digest/Basic auth: RFC 2617 vector, challenge parsing, state machine, no secret leaks. */
class RtspAuthTest {

    @Test
    fun digestMatchesRfc2617TestVector() {
        val response = DigestAuth.response(
            username = "Mufasa",
            password = "Circle Of Life",
            realm = "testrealm@host.com",
            nonce = "dcd98b7102dd2f0e8b11d0f600bfb0c093",
            uri = "/dir/index.html",
            method = "GET",
            qop = "auth",
            nc = 1,
            cnonce = "0a4f113b",
        )
        assertEquals("6629fae49393a05397450978507c4ef1", response)
    }

    @Test
    fun digestLegacyModeWithoutQopMatchesRfc2069Formula() {
        val ha1 = DigestAuth.md5Hex("user:realm:pass")
        val ha2 = DigestAuth.md5Hex("DESCRIBE:rtsp://cam:554/h264_stream")
        val expected = DigestAuth.md5Hex("$ha1:nonce123:$ha2")
        val actual = DigestAuth.response("user", "pass", "realm", "nonce123", "rtsp://cam:554/h264_stream", "DESCRIBE")
        assertEquals(expected, actual)
        assertEquals(32, actual.length)
        assertTrue(actual.all { it in "0123456789abcdef" })
    }

    @Test
    fun ncFormattingIsEightLowercaseHexDigits() {
        assertEquals("00000001", DigestAuth.ncHex(1))
        assertEquals("000000ff", DigestAuth.ncHex(255))
        assertEquals("00010000", DigestAuth.ncHex(65536))
    }

    @Test
    fun basicAuthorizationMatchesRfc7617Example() {
        assertEquals("Basic QWxhZGRpbjpvcGVuIHNlc2FtZQ==", DigestAuth.basicAuthorization("Aladdin", "open sesame"))
    }

    @Test
    fun buildAuthorizationContainsRequiredDigestFieldsAndNoPassword() {
        val header = DigestAuth.buildAuthorization(
            username = "Mufasa",
            password = "Circle Of Life",
            realm = "testrealm@host.com",
            nonce = "dcd98b7102dd2f0e8b11d0f600bfb0c093",
            uri = "/dir/index.html",
            method = "GET",
            qop = "auth",
            nc = 1,
            cnonce = "0a4f113b",
            opaque = "5ccc069c403ebaf9f0171e9517f40e41",
        )
        assertTrue(header.startsWith("Digest "))
        assertTrue(header.contains("username=\"Mufasa\""))
        assertTrue(header.contains("realm=\"testrealm@host.com\""))
        assertTrue(header.contains("nonce=\"dcd98b7102dd2f0e8b11d0f600bfb0c093\""))
        assertTrue(header.contains("uri=\"/dir/index.html\""))
        assertTrue(header.contains("response=\"6629fae49393a05397450978507c4ef1\""))
        assertTrue(header.contains("qop=auth"))
        assertTrue(header.contains("nc=00000001"))
        assertTrue(header.contains("cnonce=\"0a4f113b\""))
        assertTrue(header.contains("opaque=\"5ccc069c403ebaf9f0171e9517f40e41\""))
        assertFalse("secret must never be embedded in the header", header.contains("Circle Of Life"))
        assertFalse(header.contains("algorithm="))
    }

    @Test
    fun quotedValuesAreEscaped() {
        val header = DigestAuth.buildAuthorization("u\"x", "p", "re\"alm", "n", "/x", "GET")
        assertTrue(header.contains("username=\"u\\\"x\""))
        assertTrue(header.contains("realm=\"re\\\"alm\""))
    }

    @Test
    fun parsesDigestChallengeWithQopListAndOpaque() {
        val header = "Digest realm=\"testrealm@host.com\", qop=\"auth,auth-int\", " +
            "nonce=\"dcd98b7102dd2f0e8b11d0f600bfb0c093\", opaque=\"5ccc069c403ebaf9f0171e9517f40e41\", " +
            "algorithm=MD5, stale=FALSE"
        val list = WwwAuthenticate.parse(listOf(header))
        assertEquals(1, list.size)
        val d = list[0] as AuthChallenge.Digest
        assertEquals("testrealm@host.com", d.realm)
        assertEquals("dcd98b7102dd2f0e8b11d0f600bfb0c093", d.nonce)
        assertEquals("5ccc069c403ebaf9f0171e9517f40e41", d.opaque)
        assertEquals(listOf("auth", "auth-int"), d.qop)
        assertEquals("MD5", d.algorithm)
        assertFalse(d.stale)
    }

    @Test
    fun parsesStaleFlagAndUnquotedAlgorithm() {
        val d = WwwAuthenticate.parseDigest("realm=\"cam\", nonce=\"n1\", stale=TRUE, algorithm=MD5, qop=\"auth\"")!!
        assertTrue(d.stale)
        assertEquals("n1", d.nonce)
        assertEquals("MD5", d.algorithm)
        assertEquals(listOf("auth"), d.qop)
    }

    @Test
    fun parsesBasicChallengeAndRealm() {
        val challenges = WwwAuthenticate.parse(listOf("Basic realm=\"EZVIZ Camera\", charset=\"UTF-8\""))
        assertEquals(1, challenges.size)
        assertTrue(challenges[0] is AuthChallenge.Basic)
        assertEquals("EZVIZ Camera", (challenges[0] as AuthChallenge.Basic).realm)
    }

    @Test
    fun parsesMultipleChallengeHeaders() {
        val challenges = WwwAuthenticate.parse(
            listOf(
                "Basic realm=\"cam\"",
                "Digest realm=\"cam\", nonce=\"abc\", qop=\"auth\"",
            ),
        )
        assertEquals(2, challenges.size)
        assertTrue(challenges.any { it is AuthChallenge.Basic })
        assertTrue(challenges.any { it is AuthChallenge.Digest })
    }

    @Test
    fun malformedDigestWithoutNonceIsIgnored() {
        assertNull(WwwAuthenticate.parseDigest("realm=\"cam\""))
        assertNull(WwwAuthenticate.parseDigest("nonce=\"abc\""))
        assertNull(WwwAuthenticate.parseDigest("nonce=\"\""))
        assertTrue(WwwAuthenticate.parse(listOf("Negotiate")).isEmpty())
    }

    @Test
    fun authenticatorWithoutCredentialsRefusesChallenges() {
        val auth = RtspAuthenticator(null)
        assertFalse(auth.hasCredentials)
        assertFalse(auth.onUnauthorized(listOf(AuthChallenge.Basic("cam"))))
        assertNull(auth.authorizationHeader("DESCRIBE", "rtsp://h/x"))
        val blank = RtspAuthenticator(RtspCredentials("", "pw"))
        assertFalse(blank.hasCredentials)
        assertFalse(blank.onUnauthorized(listOf(AuthChallenge.Basic("cam"))))
    }

    @Test
    fun authenticatorPrefersDigestAndIncrementsNonceCount() {
        val auth = RtspAuthenticator(RtspCredentials("admin", "pw")) { "fixedcnonce" }
        val ok = auth.onUnauthorized(
            listOf(
                AuthChallenge.Basic("cam"),
                AuthChallenge.Digest(realm = "cam", nonce = "n1", qop = listOf("auth"), opaque = "op"),
            ),
        )
        assertTrue(ok)
        val first = auth.authorizationHeader("DESCRIBE", "rtsp://169.254.31.179:554/h264_stream")
        assertNotNull(first)
        assertTrue(first!!.startsWith("Digest "))
        assertTrue(first.contains("nc=00000001"))
        assertTrue(first.contains("cnonce=\"fixedcnonce\""))
        assertTrue(first.contains("opaque=\"op\""))
        assertTrue(first.contains("uri=\"rtsp://169.254.31.179:554/h264_stream\""))
        assertEquals("Digest", auth.lastScheme)
        val expected = DigestAuth.response(
            "admin", "pw", "cam", "n1", "rtsp://169.254.31.179:554/h264_stream", "DESCRIBE",
            qop = "auth", nc = 1, cnonce = "fixedcnonce",
        )
        assertTrue(first.contains("response=\"$expected\""))
        assertFalse(first.contains("pw"))

        val second = auth.authorizationHeader("SETUP", "rtsp://169.254.31.179:554/h264_stream/trackID=1")!!
        assertTrue(second.contains("nc=00000002"))
        assertFalse(second.contains("nc=00000001"))
    }

    @Test
    fun authenticatorFallsBackToBasicWhenOnlyBasicAdvertised() {
        val auth = RtspAuthenticator(RtspCredentials("admin", "pw"))
        assertTrue(auth.onUnauthorized(listOf(AuthChallenge.Basic("cam"))))
        val header = auth.authorizationHeader("DESCRIBE", "rtsp://h:554/h264_stream")
        assertEquals("Basic " + java.util.Base64.getEncoder().encodeToString("admin:pw".toByteArray()), header)
        assertEquals("Basic", auth.lastScheme)
    }

    @Test
    fun authenticatorResetsNonceCountWhenNonceChanges() {
        val auth = RtspAuthenticator(RtspCredentials("admin", "pw")) { "c" }
        auth.onUnauthorized(listOf(AuthChallenge.Digest(realm = "cam", nonce = "n1", qop = listOf("auth"))))
        assertTrue(auth.authorizationHeader("OPTIONS", "rtsp://h/x")!!.contains("nc=00000001"))
        assertTrue(auth.authorizationHeader("OPTIONS", "rtsp://h/x")!!.contains("nc=00000002"))
        auth.onUnauthorized(listOf(AuthChallenge.Digest(realm = "cam", nonce = "n2", qop = listOf("auth"))))
        val restarted = auth.authorizationHeader("OPTIONS", "rtsp://h/x")!!
        assertTrue(restarted.contains("nonce=\"n2\""))
        assertTrue(restarted.contains("nc=00000001"))
    }

    @Test
    fun authenticatorRejectsUnsupportedDigestAlgorithm() {
        val auth = RtspAuthenticator(RtspCredentials("admin", "pw"))
        assertFalse(auth.onUnauthorized(listOf(AuthChallenge.Digest(realm = "cam", nonce = "n", algorithm = "SHA-256"))))
        assertNull(auth.authorizationHeader("DESCRIBE", "rtsp://h/x"))
    }

    @Test
    fun authenticatorWithAuthIntOnlySendsNothing() {
        val auth = RtspAuthenticator(RtspCredentials("admin", "pw")) { "c" }
        assertTrue(auth.onUnauthorized(listOf(AuthChallenge.Digest(realm = "cam", nonce = "n", qop = listOf("auth-int")))))
        assertNull(auth.authorizationHeader("DESCRIBE", "rtsp://h/x"))
        assertNull(auth.lastScheme)
    }

    @Test
    fun authenticatorLegacyDigestWithoutQopOmitsQopFields() {
        val auth = RtspAuthenticator(RtspCredentials("admin", "pw"))
        assertTrue(auth.onUnauthorized(listOf(AuthChallenge.Digest(realm = "cam", nonce = "n"))))
        val header = auth.authorizationHeader("OPTIONS", "rtsp://h/x")!!
        assertTrue(header.startsWith("Digest "))
        assertFalse(header.contains("qop="))
        assertFalse(header.contains("nc="))
        assertFalse(header.contains("cnonce="))
    }
}
