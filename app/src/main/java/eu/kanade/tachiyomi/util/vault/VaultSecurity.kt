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
import tachiyomi.domain.vault.VaultCategoryVisibility

/** Small-file vault primitives. Private content remains locked unless explicitly unlocked in memory. */
class VaultSecurity(private val context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("vault_secure", Context.MODE_PRIVATE)
    private val random = SecureRandom()
    private val lock = Any()

    init {
        VaultCategoryVisibility.setProtectedIds(readProtectedCategoryIds())
        VaultCategoryVisibility.setUnlocked(sessionUnlocked)
    }

    val isUnlocked: Boolean get() = sessionUnlocked

    fun protectedCategoryIds(): Set<Long> = readProtectedCategoryIds()

    fun setCategoryVaultProtected(categoryId: Long, protected: Boolean) = synchronized(lock) {
        require(categoryId > 0L) { "System category cannot be Vault-Protected" }
        val updated = readProtectedCategoryIds().toMutableSet().apply {
            if (protected) add(categoryId) else remove(categoryId)
        }
        val data = updated.sorted().joinToString(",").toByteArray(Charsets.UTF_8)
        prefs.edit().putString("protected_categories", encrypt(data)).commit()
        data.fill(0)
        VaultCategoryVisibility.setProtectedIds(updated)
    }

    private fun readProtectedCategoryIds(): Set<Long> {
        val encoded = prefs.getString("protected_categories", null) ?: return emptySet()
        val decoded = runCatching { decrypt(encoded) }.getOrNull() ?: return emptySet()
        return try {
            decoded.toString(Charsets.UTF_8).split(',').mapNotNull { it.toLongOrNull() }.toSet()
        } finally {
            decoded.fill(0)
        }
    }

    fun pendingVaultEpisodeIds(): Set<Long> = readLongSet("pending_episode_ids")

    fun addPendingVaultEpisodeIds(ids: Collection<Long>) = synchronized(lock) {
        writeLongSet("pending_episode_ids", pendingVaultEpisodeIds() + ids)
    }

    fun removePendingVaultEpisodeId(id: Long) = synchronized(lock) {
        writeLongSet("pending_episode_ids", pendingVaultEpisodeIds() - id)
    }

    private fun readLongSet(prefKey: String): Set<Long> {
        val encoded = prefs.getString(prefKey, null) ?: return emptySet()
        val bytes = runCatching { decrypt(encoded) }.getOrNull() ?: return emptySet()
        return try { bytes.toString(Charsets.UTF_8).split(',').mapNotNull { it.toLongOrNull() }.toSet() } finally { bytes.fill(0) }
    }

    private fun writeLongSet(prefKey: String, values: Set<Long>) {
        val bytes = values.sorted().joinToString(",").toByteArray(Charsets.UTF_8)
        prefs.edit().putString(prefKey, encrypt(bytes)).commit()
        bytes.fill(0)
    }

    fun hasPin(): Boolean = prefs.contains("pin")
    fun biometricEnabled(): Boolean = prefs.getBoolean("biometric_enabled", false)
    fun setBiometricEnabled(enabled: Boolean) { prefs.edit().putBoolean("biometric_enabled", enabled).apply() }

    fun disablePin() = synchronized(lock) {
        prefs.edit().remove("pin").remove("audit").putInt("failed_pins", 0).apply()
        lock()
    }

    /** Stores a salted SHA-256 verifier inside an AES-GCM authenticated Keystore envelope. */
    fun setPin(pin: CharArray) = synchronized(lock) {
        require(pin.size in 4..6 && pin.all { it.isDigit() }) { "PIN must contain four to six digits" }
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
            if (valid) {
                sessionUnlocked = true
                VaultCategoryVisibility.setUnlocked(true)
                appendAudit(VaultAuditEvent.Type.UNLOCK, "")
            } else {
                prefs.edit().putInt("failed_pins", failedPinCount() + 1).apply()
                appendAudit(VaultAuditEvent.Type.FAILED_PIN, "")
            }
            salt.fill(0); expected.fill(0); actual.fill(0)
            valid
        } finally { decoded.fill(0); pin.fill('\u0000') }
    }

    fun unlockWithBiometric(): Boolean {
        if (!biometricEnabled() || !hasPin()) return false
        sessionUnlocked = true
        VaultCategoryVisibility.setUnlocked(true)
        appendAudit(VaultAuditEvent.Type.UNLOCK, "biometric")
        return true
    }

    fun lock() {
        sessionUnlocked = false
        VaultCategoryVisibility.setUnlocked(false)
        clearVaultPlayerTransition()
        LocalVaultStreamServer.stopAll()
    }

    fun failedPinCount(): Int = prefs.getInt("failed_pins", 0)

    fun recordAudit(type: VaultAuditEvent.Type, detail: String = "") = synchronized(lock) {
        check(isUnlocked) { "Vault must be unlocked to write audit events" }
        val safeDetail = detail.replace('\n', ' ').take(256)
        appendAudit(type, safeDetail)
    }

    private fun appendAudit(type: VaultAuditEvent.Type, detail: String) {
        val line = "${System.currentTimeMillis()}|${type.name}|${detail.take(256)}"
        val previous = prefs.getString("audit", null)?.let { runCatching { decrypt(it).toString(Charsets.UTF_8) }.getOrDefault("") }.orEmpty()
        val next = (previous.lineSequence().filter(String::isNotBlank).toList().takeLast(999) + line).joinToString("\n").toByteArray(Charsets.UTF_8)
        prefs.edit().putString("audit", encrypt(next)).commit()
        next.fill(0)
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

    /** Seal an already completed file; never call this on a temporary/resumable download. */
    @Synchronized
    fun sealCompletedMedia(source: File, animeId: Long, episodeId: Long, episodeTitle: String, animeTitle: String = ""): VaultMediaRecord {
        check(hasPin()) { "Create a Vault PIN before sealing media" }
        require(source.isFile && source.length() > 0L)
        val directory = File(context.filesDir, "vault_media").apply { mkdirs() }
        File(directory, ".nomedia").takeIf { !it.exists() }?.writeBytes(ByteArray(0))
        val destination = newVaultFile(directory)
        val fileId = destination.nameWithoutExtension
        val extension = source.extension.lowercase().take(12)
        try {
            source.inputStream().buffered().use { input ->
                destination.outputStream().buffered().use { output -> input.copyTo(output, 64 * 1024) }
            }
            val credential = credentialMaterial()
            try { obfuscateHeader(destination, credential) } finally { credential.fill(0) }
            val record = VaultMediaRecord(fileId, animeId, episodeId, episodeTitle, extension, destination.length(), animeTitle)
            saveVaultRecord(record)
            if (!source.delete()) {
                removeVaultRecord(record.numericFileId)
                error("Could not remove the original completed download")
            }
            runCatching { removePendingVaultEpisodeId(episodeId) }
            runCatching { appendAudit(VaultAuditEvent.Type.DOWNLOAD_COMPLETED, episodeTitle) }
            return record
        } catch (error: Throwable) {
            destination.delete()
            throw error
        }
    }

    fun vaultRecordForEpisode(episodeId: Long): VaultMediaRecord? = vaultRecords().firstOrNull { it.episodeId == episodeId }

    fun getVaultMediaFile(record: VaultMediaRecord): File {
        check(isUnlocked) { "Vault is locked" }
        require(record.numericFileId.all { it.isDigit() })
        val root = File(context.filesDir, "vault_media").canonicalFile
        val media = File(root, "${record.numericFileId}.avlt").canonicalFile
        require(media.parentFile == root && media.isFile) { "Vault media file is missing" }
        return media
    }

    fun createStreamXorKey(): ByteArray {
        check(isUnlocked) { "Vault is locked" }
        val credential = credentialMaterial()
        return try { MessageDigest.getInstance("SHA-256").digest(credential) } finally { credential.fill(0) }
    }

    /** Stream a playable clear container to the caller without staging a decrypted copy on disk. */
    fun exportVaultMedia(record: VaultMediaRecord, output: java.io.OutputStream) {
        check(isUnlocked) { "Vault is locked" }
        val file = getVaultMediaFile(record)
        val key = createStreamXorKey()
        var offset = 0L
        try {
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    check(isUnlocked) { "Vault locked during export" }
                    val count = input.read(buffer)
                    if (count < 0) break
                    val headerCount = minOf(count.toLong(), (HEADER_BYTES - offset).coerceAtLeast(0L)).toInt()
                    for (i in 0 until headerCount) buffer[i] = (buffer[i].toInt() xor key[((offset + i) % key.size).toInt()].toInt()).toByte()
                    output.write(buffer, 0, count)
                    buffer.fill(0, 0, count)
                    offset += count
                }
            }
            output.flush()
            appendAudit(VaultAuditEvent.Type.EXPORTED, record.episodeTitle)
        } finally { key.fill(0) }
    }

    fun deleteVaultMedia(record: VaultMediaRecord): Boolean {
        check(isUnlocked) { "Vault is locked" }
        val file = runCatching { getVaultMediaFile(record) }.getOrNull() ?: return false
        if (!file.delete()) return false
        removeVaultRecord(record.numericFileId)
        return true
    }

    fun vaultRecords(): List<VaultMediaRecord> {
        val encoded = prefs.getString("vault_media_records", null) ?: return emptyList()
        val bytes = runCatching { decrypt(encoded) }.getOrNull() ?: return emptyList()
        return try {
            bytes.toString(Charsets.UTF_8).lineSequence().mapNotNull { line ->
                val fields = line.split('|', limit = 7)
                if (fields.size !in 6..7) return@mapNotNull null
                val title = runCatching { String(Base64.decode(fields[3], Base64.NO_WRAP), Charsets.UTF_8) }.getOrNull() ?: return@mapNotNull null
                val animeTitle = fields.getOrNull(6)?.let { runCatching { String(Base64.decode(it, Base64.NO_WRAP), Charsets.UTF_8) }.getOrNull() }.orEmpty()
                runCatching { VaultMediaRecord(fields[0], fields[1].toLong(), fields[2].toLong(), title, fields[4], fields[5].toLong(), animeTitle) }.getOrNull()
            }.toList()
        } finally { bytes.fill(0) }
    }

    private fun encodeVaultRecord(record: VaultMediaRecord): String {
        val encodedEpisodeTitle = Base64.encodeToString(record.episodeTitle.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val encodedAnimeTitle = Base64.encodeToString(record.animeTitle.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return listOf(record.numericFileId, record.animeId, record.episodeId, encodedEpisodeTitle, record.originalExtension, record.fileSize, encodedAnimeTitle).joinToString("|")
    }

    private fun removeVaultRecord(fileId: String) = synchronized(lock) {
        val bytes = vaultRecords().filterNot { it.numericFileId == fileId }.map { record ->
            encodeVaultRecord(record)
        }.joinToString("\n").toByteArray(Charsets.UTF_8)
        prefs.edit().putString("vault_media_records", encrypt(bytes)).commit()
        bytes.fill(0)
    }

    private fun saveVaultRecord(record: VaultMediaRecord) = synchronized(lock) {
        val current = vaultRecords().filterNot { it.episodeId == record.episodeId }
        val bytes = (current.map(::encodeVaultRecord) + encodeVaultRecord(record)).joinToString("\n").toByteArray(Charsets.UTF_8)
        prefs.edit().putString("vault_media_records", encrypt(bytes)).commit()
        bytes.fill(0)
    }

    private fun credentialMaterial(): ByteArray {
        val verifier = prefs.getString("pin", null) ?: error("Vault PIN is not configured")
        return decrypt(verifier)
    }

    private fun recordAuditIfUnlocked(type: VaultAuditEvent.Type, detail: String) {
        if (isUnlocked) appendAudit(type, detail)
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
        @Volatile private var sessionUnlocked: Boolean = false
        @Volatile private var vaultPlayerTransition: Boolean = false

        fun beginVaultPlayerTransition() { vaultPlayerTransition = true }
        fun shouldKeepSessionForVaultPlayer(): Boolean = vaultPlayerTransition
        fun clearVaultPlayerTransition() { vaultPlayerTransition = false }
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
