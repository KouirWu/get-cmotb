package com.pocketstream.app.ezviz

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Real imaging modalities supported by the EZVIZ CS-C6CN-3B2WFR local day/night control. */
enum class ImagingModality(val mode: Int, val label: String) {
    RGB(0, "RGB"),   // byDayNightFilterType = 0 (forced day / colour, IR-cut in)
    NIR(1, "NIR"),   // byDayNightFilterType = 1 (forced night / monochrome, IR-cut out)
    AUTO(2, "AUTO")  // byDayNightFilterType = 2 (camera's own automatic switching)
}

data class EzvizLoginSession(
    val sessionId: ByteArray,
    val authSeed: Int,
    val challenge: ByteArray,
    val serial: String,
    val challengeLength: Int,
)

data class EzvizFrameHeader(val totalLength: Int, val field4: Int, val field8: Int, val field12: Int)

class EzvizLegacyException(message: String) : Exception(message)

/** Camera-side watermark visibility read back from port 8000 (true = drawn into the video). */
data class WatermarkState(val timestampVisible: Boolean, val logoVisible: Boolean)

/** Local PTZ directions (HCNetSDK TILT_UP / TILT_DOWN / PAN_LEFT / PAN_RIGHT codes). */
enum class PtzDirection(val code: Int) {
    UP(21),
    DOWN(22),
    LEFT(23),
    RIGHT(24),
}

/**
 * Authenticated local PTZ handle for port 8000. Holds one logged-in session so
 * START and STOP can reuse it over separate short-lived TCP control sockets.
 * Never blocks without a socket timeout; callers must invoke [stop] on release.
 */
class EzvizPtzSession internal constructor(
    private val host: String,
    private val localIp: String,
    private val channel: Int,
    private val port: Int,
    private val timeoutMs: Int,
    private val loginSession: EzvizLoginSession,
) {
    /** Starts rotating in [direction]. Throws unless the camera acknowledges the START. */
    fun start(direction: PtzDirection, speed: Int = EzvizLegacyProtocol.DEFAULT_PTZ_SPEED) {
        val (header, body) = EzvizLegacyProtocol.sendPtzCommand(host, localIp, loginSession, channel, direction.code, false, speed, port, timeoutMs)
        if (!EzvizLegacyProtocol.isConfigWriteAck(header)) {
            throw EzvizLegacyException("云台启动未获相机确认 (header=$header, body=${body.size})")
        }
    }

    /** Stops [direction] rotation (retries up to 3 attempts, each bounded by timeoutMs). */
    fun stop(direction: PtzDirection, speed: Int = EzvizLegacyProtocol.DEFAULT_PTZ_SPEED) {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                val (header, body) = EzvizLegacyProtocol.sendPtzCommand(host, localIp, loginSession, channel, direction.code, true, speed, port, timeoutMs)
                if (EzvizLegacyProtocol.isConfigWriteAck(header)) return
                lastError = EzvizLegacyException("云台停止未获相机确认 (header=$header, body=${body.size})")
            } catch (e: Exception) {
                lastError = e
            }
            if (attempt < 2) Thread.sleep(200L)
        }
        throw lastError ?: EzvizLegacyException("云台停止失败")
    }

    /** Best-effort stop of all four directions (for lifecycle / emergency cleanup). */
    fun stopAllBestEffort(speed: Int = EzvizLegacyProtocol.DEFAULT_PTZ_SPEED) {
        for (d in PtzDirection.values()) {
            runCatching { stop(d, speed) }
        }
    }
}

/**
 * Pure-JVM implementation of the legacy EZVIZ port-8000 ("HCNetSDK command port") protocol
 * as spoken by CS-C6CN-3B2WFR firmware V5.2.7:
 *
 *  - Login: RSA-1024 PKCS#1 v1.5 challenge (32 ASCII hex chars, no 64-byte password seed)
 *      primary   = HMAC-MD5(challenge, username)               (zero padded to 32 bytes)
 *      secondary = HMAC-MD5(challenge, verificationCode)[0:16]
 *  - Control frames (new TCP connection per command, fresh login per operation):
 *      body = client IPv4 word (reversed) + session id (4) + mask 183d2dd1cc02 + channel (2, BE)
 *             + command payload
 *      auth = four-round-AES fold + (session word + addendDelta)
 *      GET  camera params: 0x111096 (NET_DVR_GetDVRConfig 1067) -> 152-byte record
 *      SET  camera params: 0x111095 (NET_DVR_SetDVRConfig 1068) <- 152-byte record
 *      day/night mode is record byte 72.
 *      GET  picture/OSD config: 0x110010 (PICCFG) -> 1968-byte record (BIG-endian wire layout)
 *      SET  picture/OSD config: 0x110011 <- 1968-byte record; timestamp flag at 0x78C
 *      GET  logo overlay: 0x113023 (NET_DVR_LOGO_OVERLAYCFG) -> 36-byte struct
 *      SET  logo overlay: 0x113024 <- 36-byte struct; byEnable at byte 4
 *
 * Protocol parameters were established on the owned test camera using its own verification
 * code and the vendor SDK's own traffic (see research/evidence). Nothing here is simulated:
 * a switch is only reported after the SET write is acknowledged and verified by a fresh GET
 * read-back of the full record (1067/1068 for day/night, 0x110010/0x110011 for timestamp OSD,
 * 0x113023/0x113024 for logo overlay).
 */
object EzvizLegacyProtocol {

    const val DEFAULT_COMMAND_PORT = 8000
    const val LOGIN_FAMILY = 0x5A000000
    const val LOGIN_HEADER_FIELD_12 = 0x00010000
    const val CONTROL_FAMILY = 0x63000002
    const val CMD_GET_CAMERA_PARAM = 0x111096
    const val CMD_SET_CAMERA_PARAM = 0x111095
    const val CAMERA_PARAM_SIZE = 152
    const val DAY_NIGHT_OFFSET = 72
    const val DEFAULT_ADDEND_DELTA = -0x4CD
    const val MODE_DAY = 0
    const val MODE_NIGHT = 1
    const val MODE_AUTO = 2
    const val MODE_SCHEDULE = 3
    const val CMD_GET_PIC_CFG = 0x110010
    const val CMD_SET_PIC_CFG = 0x110011
    const val PIC_CFG_SIZE = 0x7B0
    const val PIC_CFG_SHOW_OSD_OFFSET = 0x78C
    const val CMD_GET_LOGO_OVERLAY = 0x113023
    const val CMD_SET_LOGO_OVERLAY = 0x113024
    const val LOGO_OVERLAY_SIZE = 36
    const val LOGO_OVERLAY_ENABLE_OFFSET = 4
    const val CMD_PTZ_CONTROL = 0x030203
    const val PTZ_FRAME_FAMILY = 0x63000000
    const val DEFAULT_PTZ_SPEED = 4

    private val LOGIN_SEED_PREFIX = byteArrayOf(0x05, 0x01, 0x3d, 0x4b, 0x00, 0x00, 0x00, 0x01)
    private val LEGACY_PREFIX_TAIL = hex("183d2dd1cc020f00")
    internal val LEGACY_CTRL_MASK = hex("183d2dd1cc02")

    // ---- small helpers ----

    internal fun hex(text: String): ByteArray {
        require(text.length % 2 == 0) { "hex length must be even" }
        return ByteArray(text.length / 2) { i ->
            text.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun u32be(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte()
    )

    private fun u32be(value: Long): ByteArray = u32be((value and 0xFFFFFFFFL).toInt())

    private fun u32le(value: Long): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(), ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(), ((value ushr 24) and 0xFF).toByte()
    )

    private fun readU32be(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)

    internal fun ipWord(ip: String): ByteArray {
        val parts = ip.trim().split(".")
        if (parts.size != 4) throw EzvizLegacyException("Invalid local IPv4 address: $ip")
        val octets = parts.map { it.toIntOrNull()?.takeIf { v -> v in 0..255 } ?: throw EzvizLegacyException("Invalid local IPv4 address: $ip") }
        return byteArrayOf(octets[3].toByte(), octets[2].toByte(), octets[1].toByte(), octets[0].toByte())
    }

    internal fun buildFrame(body: ByteArray, family: Int, field8: Int, field12: Int): ByteArray {
        val out = ByteArray(16 + body.size)
        System.arraycopy(u32be(16 + body.size), 0, out, 0, 4)
        System.arraycopy(u32be(family), 0, out, 4, 4)
        System.arraycopy(u32be(field8), 0, out, 8, 4)
        System.arraycopy(u32be(field12), 0, out, 12, 4)
        System.arraycopy(body, 0, out, 16, body.size)
        return out
    }

    private fun readFrame(input: DataInputStream): Pair<EzvizFrameHeader, ByteArray> {
        val header = ByteArray(16)
        input.readFully(header)
        val total = readU32be(header, 0)
        if (total < 16 || total > 8L * 1024 * 1024) throw EzvizLegacyException("Invalid frame length $total")
        val body = ByteArray((total - 16).toInt())
        if (body.isNotEmpty()) input.readFully(body)
        return EzvizFrameHeader(total.toInt(), readU32be(header, 4).toInt(), readU32be(header, 8).toInt(), readU32be(header, 12).toInt()) to body
    }

    // ---- PKCS#1 DER for the RSA public key (what the camera expects) ----

    private fun derLength(length: Int): ByteArray = when {
        length < 0x80 -> byteArrayOf(length.toByte())
        length < 0x100 -> byteArrayOf(0x81.toByte(), length.toByte())
        else -> byteArrayOf(0x82.toByte(), (length ushr 8).toByte(), length.toByte())
    }

    internal fun derInteger(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return byteArrayOf(0x02) + derLength(raw.size) + raw
    }

    internal fun derSequence(vararg parts: ByteArray): ByteArray {
        val body = parts.reduce { acc, part -> acc + part }
        return byteArrayOf(0x30) + derLength(body.size) + body
    }

    internal fun pkcs1PublicKeyDer(publicKey: RSAPublicKey): ByteArray =
        derSequence(derInteger(publicKey.modulus), derInteger(publicKey.publicExponent))

    // ---- cryptography ----

    internal fun hmacMd5(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(key, "HmacMD5"))
        return mac.doFinal(data)
    }

    internal fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    internal fun generateRsaKeyPair(): Pair<RSAPublicKey, RSAPrivateKey> {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(1024)
        val pair = generator.generateKeyPair()
        return pair.public as RSAPublicKey to pair.private as RSAPrivateKey
    }

    // ---- four-round AES-128 (command auth word) ----

    private val SBOX = IntArray(256).also { sbox ->
        var p = 1
        var q = 1
        fun rotl8(x: Int, s: Int) = ((x shl s) or (x ushr (8 - s))) and 0xFF
        while (true) {
            p = (p xor ((p shl 1) and 0xFF) xor (if (p and 0x80 != 0) 0x1B else 0)) and 0xFF
            q = q xor (q shl 1); q = q xor (q shl 2); q = q xor (q shl 4); q = q and 0xFF
            if (q and 0x80 != 0) q = q xor 0x09
            sbox[p] = (q xor rotl8(q, 1) xor rotl8(q, 2) xor rotl8(q, 3) xor rotl8(q, 4) xor 0x63) and 0xFF
            if (p == 1) break
        }
        sbox[0] = 0x63
    }
    private val RCON = intArrayOf(0x01, 0x02, 0x04, 0x08)
    private val SHIFT_ROWS = intArrayOf(0, 5, 10, 15, 4, 9, 14, 3, 8, 13, 2, 7, 12, 1, 6, 11)

    private fun xtime(v: Int) = ((v shl 1) xor (if (v and 0x80 != 0) 0x1B else 0)) and 0xFF

    internal fun fourRoundAes(block: ByteArray, key: ByteArray): ByteArray {
        require(block.size == 16 && key.size >= 16)
        val words = ArrayList<IntArray>()
        for (i in 0 until 16 step 4) words.add(intArrayOf(key[i].toInt() and 0xFF, key[i + 1].toInt() and 0xFF, key[i + 2].toInt() and 0xFF, key[i + 3].toInt() and 0xFF))
        while (words.size < 20) {
            var word = words[words.size - 1].copyOf()
            if (words.size % 4 == 0) {
                word = intArrayOf(SBOX[word[1]], SBOX[word[2]], SBOX[word[3]], SBOX[word[0]])
                word[0] = word[0] xor RCON[words.size / 4 - 1]
            }
            val prev = words[words.size - 4]
            words.add(intArrayOf(prev[0] xor word[0], prev[1] xor word[1], prev[2] xor word[2], prev[3] xor word[3]))
        }
        val roundKeys = Array(5) { r -> ByteArray(16) { i -> words[r * 4 + i / 4][i % 4].toByte() } }
        var state = ByteArray(16) { i -> (block[i].toInt() xor roundKeys[0][i].toInt()).toByte() }
        for (r in 1..3) {
            state = ByteArray(16) { i -> SBOX[state[i].toInt() and 0xFF].toByte() }
            state = ByteArray(16) { i -> state[SHIFT_ROWS[i]] }
            val mixed = ByteArray(16)
            for (c in 0 until 16 step 4) {
                val a = IntArray(4) { state[c + it].toInt() and 0xFF }
                val d = IntArray(4) { xtime(a[it]) }
                mixed[c] = (d[0] xor a[3] xor a[2] xor d[1] xor a[1]).toByte()
                mixed[c + 1] = (d[1] xor a[0] xor a[3] xor d[2] xor a[2]).toByte()
                mixed[c + 2] = (d[2] xor a[1] xor a[0] xor d[3] xor a[3]).toByte()
                mixed[c + 3] = (d[3] xor a[2] xor a[1] xor d[0] xor a[0]).toByte()
            }
            state = ByteArray(16) { i -> (mixed[i].toInt() xor roundKeys[r][i].toInt()).toByte() }
        }
        state = ByteArray(16) { i -> SBOX[state[i].toInt() and 0xFF].toByte() }
        state = ByteArray(16) { i -> state[SHIFT_ROWS[i]] }
        return ByteArray(16) { i -> (state[i].toInt() xor roundKeys[4][i].toInt()).toByte() }
    }

    /**
     * Command-header auth word. [addendDelta] is the session-relative offset observed from
     * the vendor SDK (-0x4CD on this firmware; ±1 varies between vendor processes).
     */
    fun authWord(
        sessionId: ByteArray,
        authSeed: Int,
        commandId: Int,
        challenge: ByteArray,
        addendDelta: Int = DEFAULT_ADDEND_DELTA,
        maskSeed: ByteArray = LEGACY_CTRL_MASK,
    ): Int {
        require(sessionId.size == 4) { "session id must be 4 bytes" }
        require(challenge.size >= 16) { "challenge must be at least 16 bytes" }
        require(maskSeed.size >= 6) { "mask seed must be 6 bytes" }
        val sessionWord = ((sessionId[0].toLong() and 0xFFL) shl 24) or
            ((sessionId[1].toLong() and 0xFFL) shl 16) or
            ((sessionId[2].toLong() and 0xFFL) shl 8) or
            (sessionId[3].toLong() and 0xFFL)
        var mask = 0L
        for (i in 0 until 6) {
            mask += (maskSeed[i].toLong() and 0xFFL) and ((sessionWord ushr (5 * i)) and 0xFFL)
        }
        val inputWord = ((authSeed.toLong() and 0xFFFFFFFFL) + 2L * (commandId.toLong() and 0xFFFFFFFFL) + mask) and 0xFFFFFFFFL
        val block = ByteArray(16)
        System.arraycopy(u32le(inputWord), 0, block, 0, 4)
        val transformed = fourRoundAes(block, challenge.copyOfRange(0, 16))
        val folded = (0 until 4).fold(0L) { acc, i ->
            acc or (((transformed[i].toInt() xor transformed[i + 4].toInt() xor transformed[i + 8].toInt() xor transformed[i + 12].toInt()) and 0xFF).toLong() shl (8 * i))
        }
        return (((folded + sessionWord + addendDelta) and 0xFFFFFFFFL)).toInt()
    }

    // ---- wire operations ----

    fun legacyLoginPrefix(localIp: String): ByteArray = LOGIN_SEED_PREFIX + ipWord(localIp) + LEGACY_PREFIX_TAIL

    /** Resolves the local source IPv4 the OS will use to reach [host]:[port] (for eth0/wlan0). */
    fun resolveLocalIp(host: String, port: Int = DEFAULT_COMMAND_PORT, timeoutMs: Int = 4000): String {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            return socket.localAddress.hostAddress ?: throw EzvizLegacyException("Local IPv4 unavailable")
        }
    }

    fun login(
        host: String,
        localIp: String,
        verificationCode: String,
        username: String = "admin",
        port: Int = DEFAULT_COMMAND_PORT,
        timeoutMs: Int = 8000,
    ): EzvizLoginSession {
        val code = verificationCode.trim()
        if (code.isEmpty()) throw EzvizLegacyException("Missing device verification code")
        if (username.isEmpty() || username.length > 48) throw EzvizLegacyException("Invalid username")
        val (publicKey, privateKey) = generateRsaKeyPair()
        val prefix = legacyLoginPrefix(localIp)
        val userField = username.toByteArray(Charsets.UTF_8).copyOf(48)
        val frame1 = buildFrame(prefix + userField + pkcs1PublicKeyDer(publicKey), LOGIN_FAMILY, 0, LOGIN_HEADER_FIELD_12)

        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.soTimeout = timeoutMs
            socket.tcpNoDelay = true
            socket.getOutputStream().apply { write(frame1); flush() }
            val input = DataInputStream(socket.getInputStream())
            val (_, body1) = readFrame(input)
            if (body1.size != 128) throw EzvizLegacyException("Unexpected login challenge length ${body1.size}")
            val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            cipher.init(Cipher.DECRYPT_MODE, privateKey)
            val decrypted = cipher.doFinal(body1)
            var challengeEnd = decrypted.size
            while (challengeEnd > 0 && decrypted[challengeEnd - 1].toInt() == 0) challengeEnd--
            val challenge = decrypted.copyOf(challengeEnd)
            if (challenge.isEmpty()) throw EzvizLegacyException("RSA challenge decrypt failed")

            val primary = hmacMd5(challenge, username.toByteArray(Charsets.UTF_8)).copyOf(32)
            val secondary = hmacMd5(challenge, code.toByteArray(Charsets.UTF_8)).copyOf(16)
            val frame2 = buildFrame(prefix + primary + secondary, LOGIN_FAMILY, 0, LOGIN_HEADER_FIELD_12)
            socket.getOutputStream().apply { write(frame2); flush() }
            val (header2, body2) = readFrame(input)
            if (body2.size < 4 || body2.copyOfRange(0, 4).all { it == 0.toByte() }) {
                throw EzvizLegacyException("Device rejected LAN login (check the verification code)")
            }
            val serialBytes = body2.copyOfRange(4, minOf(48, body2.size))
            val serial = String(serialBytes, Charsets.US_ASCII).substringBefore('\u0000')
            return EzvizLoginSession(
                sessionId = body2.copyOfRange(0, 4),
                authSeed = header2.field4,
                challenge = challenge,
                serial = serial,
                challengeLength = challenge.size,
            )
        }
    }

    private fun control(
        host: String,
        localIp: String,
        verificationCode: String,
        commandId: Int,
        channel: Int,
        payload: ByteArray,
        port: Int = DEFAULT_COMMAND_PORT,
        timeoutMs: Int = 8000,
        session: EzvizLoginSession = login(host, localIp, verificationCode, port = port, timeoutMs = timeoutMs),
    ): Pair<EzvizFrameHeader, ByteArray> {
        val mask = LEGACY_CTRL_MASK
        val body = ByteArrayOutputStream()
        body.write(ipWord(localIp))
        body.write(session.sessionId)
        body.write(mask)
        body.write(byteArrayOf(((channel ushr 8) and 0xFF).toByte(), channel.toByte()))
        body.write(payload)
        val auth = authWord(session.sessionId, session.authSeed, commandId, session.challenge)
        val frame = buildFrame(body.toByteArray(), CONTROL_FAMILY, auth, commandId)
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.soTimeout = timeoutMs
            socket.tcpNoDelay = true
            socket.getOutputStream().apply { write(frame); flush() }
            return readFrame(DataInputStream(socket.getInputStream()))
        }
    }

    private fun writeU32be(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value ushr 24).toByte()
        bytes[offset + 1] = (value ushr 16).toByte()
        bytes[offset + 2] = (value ushr 8).toByte()
        bytes[offset + 3] = value.toByte()
    }

    internal fun isConfigWriteAck(header: EzvizFrameHeader): Boolean =
        header.totalLength == 16 && header.field4 == 1 && header.field8 == 1

    internal fun decodePicCfgBody(body: ByteArray): ByteArray {
        if (body.size < PIC_CFG_SIZE) {
            throw EzvizLegacyException("Short picture config response (body=${body.size}, expected $PIC_CFG_SIZE)")
        }
        val declared = readU32be(body, 0)
        if (declared != PIC_CFG_SIZE.toLong()) throw EzvizLegacyException("Unexpected picture config size $declared")
        return body.copyOf(PIC_CFG_SIZE)
    }

    internal fun timestampWatermarkOf(record: ByteArray): Boolean {
        val value = readU32be(record, PIC_CFG_SHOW_OSD_OFFSET)
        if (value != 0L && value != 1L) throw EzvizLegacyException("Unexpected timestamp watermark flag $value")
        return value == 1L
    }

    internal fun picCfgWithTimestamp(record: ByteArray, visible: Boolean): ByteArray {
        if (record.size != PIC_CFG_SIZE) throw EzvizLegacyException("Picture config record must be $PIC_CFG_SIZE bytes")
        val payload = record.copyOf()
        writeU32be(payload, PIC_CFG_SHOW_OSD_OFFSET, if (visible) 1 else 0)
        return payload
    }

    internal fun decodeLogoOverlayBody(body: ByteArray): ByteArray {
        if (body.size < LOGO_OVERLAY_SIZE) {
            throw EzvizLegacyException("Short logo overlay response (body=${body.size}, expected $LOGO_OVERLAY_SIZE)")
        }
        val declared = readU32be(body, 0)
        if (declared != LOGO_OVERLAY_SIZE.toLong()) throw EzvizLegacyException("Unexpected logo overlay size $declared")
        return body.copyOf(LOGO_OVERLAY_SIZE)
    }

    internal fun logoWatermarkOf(record: ByteArray): Boolean {
        val value = record[LOGO_OVERLAY_ENABLE_OFFSET].toInt() and 0xFF
        if (value != 0 && value != 1) throw EzvizLegacyException("Unexpected logo watermark flag $value")
        return value == 1
    }

    internal fun logoOverlayWithEnable(record: ByteArray, visible: Boolean): ByteArray {
        if (record.size != LOGO_OVERLAY_SIZE) throw EzvizLegacyException("Logo overlay record must be $LOGO_OVERLAY_SIZE bytes")
        val payload = record.copyOf()
        payload[LOGO_OVERLAY_ENABLE_OFFSET] = if (visible) 1 else 0
        return payload
    }

    /** Camera 8000 occasionally resets a TCP handshake under rapid reconnects; retry briefly. */
    private fun loginWithRetry(host: String, localIp: String, code: String, port: Int, timeoutMs: Int): EzvizLoginSession {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                return login(host, localIp, code, port = port, timeoutMs = timeoutMs)
            } catch (e: Exception) {
                lastError = e
                if (attempt < 2) Thread.sleep(700L * (attempt + 1))
            }
        }
        throw lastError ?: EzvizLegacyException("Login failed")
    }

    private fun readPicCfg(
        host: String,
        localIp: String,
        code: String,
        port: Int,
        timeoutMs: Int,
        session: EzvizLoginSession,
    ): ByteArray {
        // Config GETs carry a 4-byte selector (1) after the 16-byte control prefix.
        val (_, body) = control(host, localIp, code, CMD_GET_PIC_CFG, 1, u32be(1), port, timeoutMs, session)
        return decodePicCfgBody(body)
    }

    private fun writePicCfg(
        host: String,
        localIp: String,
        code: String,
        record: ByteArray,
        port: Int,
        timeoutMs: Int,
        session: EzvizLoginSession,
    ) {
        if (record.size != PIC_CFG_SIZE) throw EzvizLegacyException("Picture config record must be $PIC_CFG_SIZE bytes")
        val (header, body) = control(host, localIp, code, CMD_SET_PIC_CFG, 1, u32be(1) + record, port, timeoutMs, session)
        if (!isConfigWriteAck(header)) {
            throw EzvizLegacyException("Camera did not acknowledge picture config write (header=$header, body=${body.size})")
        }
    }

    private fun readLogoOverlayRaw(
        host: String,
        localIp: String,
        code: String,
        port: Int,
        timeoutMs: Int,
        session: EzvizLoginSession,
    ): ByteArray {
        val (_, body) = control(host, localIp, code, CMD_GET_LOGO_OVERLAY, 1, u32be(1), port, timeoutMs, session)
        return decodeLogoOverlayBody(body)
    }

    /** Reads both watermark switches with a single camera login. True = watermark is shown. */
    fun readWatermarks(
        host: String,
        localIp: String,
        code: String,
        port: Int = DEFAULT_COMMAND_PORT,
        timeoutMs: Int = 8000,
    ): WatermarkState {
        val session = loginWithRetry(host, localIp, code, port, timeoutMs)
        val timestamp = timestampWatermarkOf(readPicCfg(host, localIp, code, port, timeoutMs, session))
        val logo = logoWatermarkOf(readLogoOverlayRaw(host, localIp, code, port, timeoutMs, session))
        return WatermarkState(timestampVisible = timestamp, logoVisible = logo)
    }

    /** Reads the camera's bottom-right timestamp OSD switch (PICCFG dwShowOsd at 0x78C). */
    fun readTimestampWatermark(host: String, localIp: String, code: String, port: Int = DEFAULT_COMMAND_PORT, timeoutMs: Int = 8000): Boolean {
        val session = loginWithRetry(host, localIp, code, port, timeoutMs)
        return timestampWatermarkOf(readPicCfg(host, localIp, code, port, timeoutMs, session))
    }

    /**
     * Turns the camera's timestamp OSD on/off with read-modify-write of the complete PICCFG record,
     * then reads the record back and verifies both the flag and that no other byte changed.
     */
    fun setTimestampWatermark(
        host: String,
        localIp: String,
        code: String,
        visible: Boolean,
        port: Int = DEFAULT_COMMAND_PORT,
        timeoutMs: Int = 8000,
    ): Boolean {
        val session = loginWithRetry(host, localIp, code, port, timeoutMs)
        val before = readPicCfg(host, localIp, code, port, timeoutMs, session)
        if (timestampWatermarkOf(before) == visible) return visible
        val payload = picCfgWithTimestamp(before, visible)
        writePicCfg(host, localIp, code, payload, port, timeoutMs, session)
        val after = readPicCfg(host, localIp, code, port, timeoutMs, session)
        val actual = timestampWatermarkOf(after)
        if (!after.contentEquals(payload) || actual != visible) {
            throw EzvizLegacyException("Timestamp watermark read-back mismatch (flag=$actual, expected=$visible)")
        }
        return actual
    }

    /** Reads the camera's top-left EZVIZ logo watermark switch (NET_DVR_LOGO_OVERLAYCFG.byEnable). */
    fun readLogoWatermark(host: String, localIp: String, code: String, port: Int = DEFAULT_COMMAND_PORT, timeoutMs: Int = 8000): Boolean {
        val session = loginWithRetry(host, localIp, code, port, timeoutMs)
        return logoWatermarkOf(readLogoOverlayRaw(host, localIp, code, port, timeoutMs, session))
    }

    /**
     * Turns the camera's EZVIZ logo overlay on/off, then reads the 36-byte struct back and
     * verifies the enable byte and the whole record.
     */
    fun setLogoWatermark(
        host: String,
        localIp: String,
        code: String,
        visible: Boolean,
        port: Int = DEFAULT_COMMAND_PORT,
        timeoutMs: Int = 8000,
    ): Boolean {
        val session = loginWithRetry(host, localIp, code, port, timeoutMs)
        val before = readLogoOverlayRaw(host, localIp, code, port, timeoutMs, session)
        if (logoWatermarkOf(before) == visible) return visible
        val payload = logoOverlayWithEnable(before, visible)
        val (header, body) = control(host, localIp, code, CMD_SET_LOGO_OVERLAY, 1, u32be(1) + payload, port, timeoutMs, session)
        if (!isConfigWriteAck(header)) {
            throw EzvizLegacyException("Camera did not acknowledge logo overlay write (header=$header, body=${body.size})")
        }
        val after = readLogoOverlayRaw(host, localIp, code, port, timeoutMs, session)
        val actual = logoWatermarkOf(after)
        if (!after.contentEquals(payload) || actual != visible) {
            throw EzvizLegacyException("Logo watermark read-back mismatch (flag=$actual, expected=$visible)")
        }
        return actual
    }

    // ---- PTZ (NET_DVR_PTZControlWithSpeed_Other on port 8000) ----
    // Verified on CS-C6CN-3B2WFR V5.2.7 via official HCNetSDK capture and native on-phone Java
    // (see research/evidence/ptz/README.md). Unlike config commands, PTZ uses family 0x63000000,
    // 8 zero bytes after the session id in the body, zero auth mask seed and addend = session word.

    internal fun ptzSignedCommand(directionCode: Int, stop: Boolean): Int =
        if (stop) -(directionCode + 1) else directionCode

    private fun u32beSigned(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte()
    )

    internal fun buildPtzBody(
        localIp: String,
        sessionId: ByteArray,
        channel: Int,
        signedCmd: Int,
        speed: Int,
    ): ByteArray {
        require(sessionId.size == 4) { "session id must be 4 bytes" }
        val body = ByteArrayOutputStream()
        body.write(ipWord(localIp))
        body.write(sessionId)
        body.write(ByteArray(8))
        body.write(u32be(channel))
        body.write(u32beSigned(signedCmd))
        body.write(u32be(speed))
        return body.toByteArray()
    }

    internal fun sendPtzCommand(
        host: String,
        localIp: String,
        session: EzvizLoginSession,
        channel: Int,
        directionCode: Int,
        stop: Boolean,
        speed: Int,
        port: Int,
        timeoutMs: Int,
    ): Pair<EzvizFrameHeader, ByteArray> {
        if (directionCode !in intArrayOf(21, 22, 23, 24)) throw EzvizLegacyException("Unsupported PTZ direction code $directionCode")
        if (channel !in 1..64) throw EzvizLegacyException("Invalid PTZ channel $channel")
        if (speed !in 1..7) throw EzvizLegacyException("PTZ speed must be 1..7 (was $speed)")
        val body = buildPtzBody(localIp, session.sessionId, channel, ptzSignedCommand(directionCode, stop), speed)
        val auth = authWord(
            session.sessionId,
            session.authSeed,
            CMD_PTZ_CONTROL,
            session.challenge,
            addendDelta = 0,
            maskSeed = ByteArray(6),
        )
        val frame = buildFrame(body, PTZ_FRAME_FAMILY, auth, CMD_PTZ_CONTROL)
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.soTimeout = timeoutMs
            socket.tcpNoDelay = true
            socket.getOutputStream().apply { write(frame); flush() }
            return readFrame(DataInputStream(socket.getInputStream()))
        }
    }

    /** Opens a logged-in PTZ session (with login retry) for repeated START/STOP without re-logging in. */
    fun openPtzSession(
        host: String,
        localIp: String,
        code: String,
        channel: Int = 1,
        port: Int = DEFAULT_COMMAND_PORT,
        timeoutMs: Int = 6000,
    ): EzvizPtzSession {
        val session = loginWithRetry(host, localIp, code, port, timeoutMs)
        return EzvizPtzSession(host, localIp, channel, port, timeoutMs, session)
    }

    /** Reads the 152-byte NET_DVR_CAMERAPARAMCFG record (command 1067) with a fresh login. */
    fun readCameraParam(host: String, localIp: String, code: String, port: Int = DEFAULT_COMMAND_PORT, timeoutMs: Int = 8000): ByteArray {
        val (header, body) = control(host, localIp, code, CMD_GET_CAMERA_PARAM, 1, ByteArray(0), port, timeoutMs)
        if (body.size < CAMERA_PARAM_SIZE) throw EzvizLegacyException("Short camera parameter response (header=$header, body=${body.size})")
        val declared = ((body[0].toLong() and 0xFF) shl 24) or ((body[1].toLong() and 0xFF) shl 16) or ((body[2].toLong() and 0xFF) shl 8) or (body[3].toLong() and 0xFF)
        if (declared != CAMERA_PARAM_SIZE.toLong()) throw EzvizLegacyException("Unexpected camera parameter size $declared")
        return body.copyOf(CAMERA_PARAM_SIZE)
    }

    /** Writes the complete 152-byte record (command 1068). Only whole-record read-modify-write is used. */
    fun writeCameraParam(host: String, localIp: String, code: String, payload: ByteArray, port: Int = DEFAULT_COMMAND_PORT, timeoutMs: Int = 8000) {
        if (payload.size != CAMERA_PARAM_SIZE) throw EzvizLegacyException("Camera parameter record must be $CAMERA_PARAM_SIZE bytes")
        val (header, body) = control(host, localIp, code, CMD_SET_CAMERA_PARAM, 1, payload, port, timeoutMs)
        if (!(header.totalLength == 16 && header.field4 == 1 && header.field8 == 1)) {
            throw EzvizLegacyException("Camera did not acknowledge parameter write (header=$header, body=${body.size})")
        }
    }

    /**
     * Switches day/night mode (RGB=0, NIR=1, AUTO=2), then reads the record back and verifies
     * that the mode byte took effect. Returns the read-back mode.
     */
    fun setDayNightMode(host: String, localIp: String, code: String, mode: Int, port: Int = DEFAULT_COMMAND_PORT, timeoutMs: Int = 8000): Int {
        if (mode !in 0..3) throw EzvizLegacyException("Unsupported day/night mode $mode")
        val before = readCameraParam(host, localIp, code, port, timeoutMs)
        val payload = before.copyOf()
        if ((payload[DAY_NIGHT_OFFSET].toInt() and 0xFF) != mode) {
            payload[DAY_NIGHT_OFFSET] = mode.toByte()
            writeCameraParam(host, localIp, code, payload, port, timeoutMs)
        }
        val after = readCameraParam(host, localIp, code, port, timeoutMs)
        if (!after.contentEquals(payload)) {
            throw EzvizLegacyException("Camera read-back mismatch (mode=${after[DAY_NIGHT_OFFSET].toInt() and 0xFF}, expected $mode)")
        }
        return after[DAY_NIGHT_OFFSET].toInt() and 0xFF
    }
}
