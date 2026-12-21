package eu.kanade.tachiyomi.util.vault

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.io.RandomAccessFile
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Small-file vault primitives. Private content remains locked unless explicitly unlocked in memory. */
class VaultSecurity(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("vault_secure", Context.MODE_PRIVATE)
    private val random = SecureRandom()
    private val lock = Any()

    @Volatile
    var isUnlocked: Boolean = false
        private set

    fun hasPin(): Boolean = prefs.contains("pin")

    /** Stores a salted SHA-256 verifier inside an AES-GCM authenticated Keystore envelope. */
    fun setPin(pin: CharArray) = synchronized(lock) {
        require(pin.size >= 4) { "PIN must contain at least four digits" }
        val salt = ByteArray(32).also(random::nextBytes)
        val digest = pinDigest(pin, salt)
        val payload = ByteArray(salt.size + digest.size).also {
            salt.copyInto(it)
            digest.copyInto(it, salt.size)
        }
        prefs.edit().putString("pin", encrypt(payload)).commit()
        payload.fill(0); digest.fill(0); salt.fill(0); pin.fill('\u0000')
    }

    fun unlock(pin: CharArray): Boolean = synchronized(lock) {
        val stored = prefs.getString("pin", null) ?: run { pin.fill('\u0000'); return false }
        val decoded = runCatching { decrypt(stored) }.getOrElse { pin.fill('\u0000'); return false }
        try {
            val salt = decoded.copyOfRange(0, 32)
            val expected = decoded.copyOfRange(32, decoded.size)
            val actual = pinDigest(pin, salt)
            val valid = MessageDigest.isEqual(expected, actual)
            if (valid) isUnlocked = true
            salt.fill(0); expected.fill(0); actual.fill(0)
            valid
        } finally { decoded.fill(0); pin.fill('\u0000') }
    }

    fun lock() { isUnlocked = false }

    fun failedPinCount(): Int = prefs.getInt("failed_pins", 0)

    fun recordAudit(type: VaultAuditEvent.Type, detail: String = "") = synchronized(lock) {
        check(isUnlocked) { "Vault must be unlocked to write audit events" }
        val safeDetail = detail.replace('\n', ' ').take(256)
        val line = "${System.currentTimeMillis()}|${type.name}|$safeDetail"
        val previous = prefs.getString("audit", null)?.let { runCatching { decrypt(it).toString(Charsets.UTF_8) }.getOrDefault("") }.orEmpty()
        val next = (previous.lines().takeLast(999) + line).joinToString("\n").toByteArray(Charsets.UTF_8)
        prefs.edit().putString("audit", encrypt(next)).apply()
        next.fill(0)
        if (type == VaultAuditEvent.Type.FAILED_PIN) prefs.edit().putInt("failed_pins", failedPinCount() + 1).apply()
    }

    fun readAudit(): List<VaultAuditEvent> = synchronized(lock) {
        check(isUnlocked) { "Vault must be unlocked to view audit events" }
        val text = prefs.getString("audit", null)?.let { runCatching { decrypt(it).toString(Charsets.UTF_8) }.getOrDefault("") }.orEmpty()
        text.lineSequence().mapNotNull { line ->
            val parts = line.split('|', limit = 3)
            val time = parts.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
            val type = parts.getOrNull(1)?.let { runCatching { VaultAuditEvent.Type.valueOf(it) }.getOrNull() } ?: return@mapNotNull null
            VaultAuditEvent(time, type, parts.getOrElse(2) { "" })
        }.toList()
    }

    /** Toggle only the first 4096 bytes in-place; applying it twice restores original bytes. */
    fun obfuscateHeader(file: File, keyMaterial: ByteArray) {
        require(file.isFile && file.canWrite())
        val key = MessageDigest.getInstance("SHA-256").digest(keyMaterial)
        RandomAccessFile(file, "rw").use { raf ->
            val count = minOf(HEADER_BYTES.toLong(), raf.length()).toInt()
            val buffer = ByteArray(count)
            raf.readFully(buffer)
            for (i in buffer.indices) buffer[i] = (buffer[i].toInt() xor key[i % key.size].toInt()).toByte()
            raf.seek(0); raf.write(buffer); buffer.fill(0)
        }
        key.fill(0)
    }

    /** Numeric-only opaque vault filename; caller must keep the ID-to-content map encrypted. */
    fun newVaultFile(directory: File): File {
        directory.mkdirs()
        File(directory, ".nomedia").takeIf { !it.exists() }?.createNewFile()
        var file: File
        do {
            val bytes = ByteArray(8).also(random::nextBytes)
            val id = bytes.fold(0L) { acc, byte -> (acc shl 8) or (byte.toLong() and 0xff) }.ushr(1)
            bytes.fill(0)
            file = File(directory, "$id.avlt")
        } while (file.exists())
        return file
    }

    private fun pinDigest(pin: CharArray, salt: ByteArray): ByteArray {
        val input = String(pin).toByteArray(Charsets.UTF_8)
        return try { MessageDigest.getInstance("SHA-256").digest(salt + input) } finally { input.fill(0) }
    }

    private fun encrypt(data: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        val encrypted = cipher.doFinal(data)
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): ByteArray {
        val blob = Base64.decode(value, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        return cipher.doFinal(blob, 12, blob.size - 12)
    }

    private fun keystoreKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
            generateKey()
        }
    }

    companion object {
        const val HEADER_BYTES = 4096
        private const val KEY_ALIAS = "animiru_vault_key_v1"
    }
}

/** Session state intentionally begins locked; lifecycle owners should call lock() on ON_STOP. */
class VaultSessionManager(private val security: VaultSecurity) {
    val unlocked: Boolean get() = security.isUnlocked
    fun verify(pin: CharArray): Boolean = security.unlock(pin)
    fun lockImmediately() = security.lock()
}

/** Append-only event model; callers should persist this log only via an encrypted store. */
data class VaultAuditEvent(val timestampMillis: Long, val type: Type, val detail: String = "") {
    enum class Type { UNLOCK, FAILED_PIN, ITEM_ADDED, EXPORTED, DOWNLOAD_COMPLETED }
}
