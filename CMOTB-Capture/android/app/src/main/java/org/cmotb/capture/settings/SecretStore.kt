package org.cmotb.capture.settings

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Storage for the RTSP password. Plaintext never goes into SharedPreferences or any public file. */
interface PasswordStore {
    fun loadPassword(): String
    /** Returns false when the platform keystore could not encrypt (the caller should warn; nothing plaintext is written). */
    fun savePassword(password: String): Boolean
}

/** Pure-JVM AES-256-GCM box used by the Android Keystore store (and unit-testable). */
object AesGcmBox {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128

    fun seal(key: SecretKey, plaintext: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(plaintext)
    }

    fun open(key: SecretKey, ciphertext: ByteArray, iv: ByteArray): ByteArray? = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.doFinal(ciphertext)
    } catch (_: Exception) {
        null
    }

    fun format(iv: ByteArray, ciphertext: ByteArray): String {
        val enc = Base64.getEncoder()
        return "v1:" + enc.encodeToString(iv) + ":" + enc.encodeToString(ciphertext)
    }

    /** Parses `v1:<ivB64>:<ciphertextB64>`; returns (iv, ciphertext) or null. */
    fun parse(text: String?): Pair<ByteArray, ByteArray>? {
        if (text == null) return null
        val parts = text.split(':')
        if (parts.size != 3 || parts[0] != "v1") return null
        return try {
            val dec = Base64.getDecoder()
            val iv = dec.decode(parts[1])
            val ct = dec.decode(parts[2])
            if (iv.size != 12 || ct.isEmpty()) null else iv to ct
        } catch (_: Exception) {
            null
        }
    }

    fun randomIv(): ByteArray = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
}

/**
 * Android Keystore backed AES-GCM store (key never leaves the keystore; ciphertext in app-private
 * SharedPreferences). If the keystore is unavailable the password is kept in memory only for the
 * session and a warning is logged by the caller — it is never downgraded to plaintext storage.
 */
class KeystorePasswordStore(
    context: Context,
    private val onWarning: (String) -> Unit = {},
) : PasswordStore {
    private val prefs = context.applicationContext.getSharedPreferences("cmotb_secrets", Context.MODE_PRIVATE)

    @Synchronized
    private fun getOrCreateKey(): SecretKey? = try {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getKey(ALIAS, null) as? SecretKey
        if (existing != null) {
            existing
        } else {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            val spec = KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            generator.init(spec)
            generator.generateKey()
        }
    } catch (t: Throwable) {
        onWarning("Android Keystore 不可用，密码不会落盘: ${t.javaClass.simpleName}")
        null
    }

    override fun loadPassword(): String = synchronized(this) {
        val text = prefs.getString(KEY, null) ?: return ""
        val parsed = AesGcmBox.parse(text) ?: return ""
        val key = getOrCreateKey() ?: return ""
        val plain = AesGcmBox.open(key, parsed.second, parsed.first) ?: return ""
        String(plain, Charsets.UTF_8)
    }

    override fun savePassword(password: String): Boolean = synchronized(this) {
        try {
            if (password.isEmpty()) {
                prefs.edit().remove(KEY).apply()
                return true
            }
            val key = getOrCreateKey() ?: return false
            val iv = AesGcmBox.randomIv()
            val ct = AesGcmBox.seal(key, password.toByteArray(Charsets.UTF_8), iv)
            prefs.edit().putString(KEY, AesGcmBox.format(iv, ct)).apply()
            true
        } catch (t: Throwable) {
            onWarning("密码加密保存失败（不会写入明文）: ${t.javaClass.simpleName}")
            false
        }
    }

    companion object {
        private const val ALIAS = "cmotb_capture_settings_key"
        private const val KEY = "rtsp_password_v1"
    }
}
