package com.fy1ng.fy1otp.core

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class AppPreferences(
    val monitoringEnabled: Boolean = false,
    val notificationFallbackEnabled: Boolean = false,
    val autoStartOnBoot: Boolean = true,
    val redactedMode: Boolean = false,
    val deviceId: String = "",
    val deviceName: String = defaultDeviceName(),
    val oemAutostartConfirmed: Boolean = false,
    val oemPowerUnrestrictedConfirmed: Boolean = false,
    val recentsLockConfirmed: Boolean = false,
    val reversePushEnabled: Boolean = true,
    val autoCopyEmailOtpToClipboard: Boolean = true,
    val nativeLiveUpdatesEnabled: Boolean = true,
    val floatingIslandEnabled: Boolean = false,
    val floatingIslandOffsetDp: Int = 6,
    val copyAutoMarksRead: Boolean = true,
    val lockScreenMaskCode: Boolean = true,
    val excludeFromRecents: Boolean = false,
    val screenOffKeepaliveEnabled: Boolean = false,
    val localImapCoexistenceMode: LocalImapCoexistenceMode = LocalImapCoexistenceMode.AUTO_PAUSE_WHEN_SERVER_CONNECTED,
) {
    companion object {
        fun defaultDeviceName(): String {
            val brand = (Build.MANUFACTURER ?: "").trim()
            val model = (Build.MODEL ?: "").trim()
            val combined = when {
                brand.isEmpty() && model.isEmpty() -> "Android 手机"
                model.startsWith(brand, ignoreCase = true) -> model
                brand.isEmpty() -> model
                model.isEmpty() -> brand
                else -> "$brand $model"
            }.trim()
            return combined.take(48).ifEmpty { "Android 手机" }
        }
    }
}

@Serializable
data class PairedServerCredentials(
    val origin: String,
    val authRequired: Boolean = false,
    val bearerToken: String = "",
    val serverOtpTtlSeconds: Int = 300,
    val pairedAtEpochMs: Long = 0L,
) {
    /**
     * Strict origin-bound credential check: never releases bearerToken to a different origin.
     */
    fun tokenForOrigin(targetOrigin: String): String? {
        if (origin.isBlank() || origin != targetOrigin) return null
        return bearerToken.takeIf { it.isNotBlank() }
    }
}

@Serializable
private data class EncryptedEnvelope(
    val v: Int = 1,
    val iv: String,
    val ct: String,
)

interface EnvelopeCipher {
    fun encrypt(plaintext: ByteArray): Pair<ByteArray, ByteArray>
    fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray
}

class AndroidKeystoreEnvelopeCipher(
    private val keyAlias: String = "fy1otp_paired_cred_v1",
) : EnvelopeCipher {

    override fun encrypt(plaintext: ByteArray): Pair<ByteArray, ByteArray> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        // Randomized encryption (default true) ensures Keystore generates a fresh 12-byte GCM IV.
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val ct = cipher.doFinal(plaintext)
        return cipher.iv to ct
    }

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val entry = ks.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
            ?: throw IllegalStateException("AndroidKeyStore missing secret key entry")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, entry.secretKey, GCMParameterSpec(128, iv))
        return cipher.doFinal(ciphertext)
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }
}

interface CredentialStorageBackend {
    fun loadPreferences(): AppPreferences
    fun savePreferences(prefs: AppPreferences)
    fun readEncryptedFile(): ByteArray?
    fun writeEncryptedFileAtomically(bytes: ByteArray)
    fun deleteEncryptedFile()
}

class AndroidFileStorageBackend(context: Context) : CredentialStorageBackend {
    private val appCtx = context.applicationContext
    private val prefs = appCtx.getSharedPreferences("fy1otp_prefs_v1", Context.MODE_PRIVATE)
    private val encFile = File(appCtx.filesDir, "paired_server_v1.enc")

    override fun loadPreferences(): AppPreferences {
        var deviceId = prefs.getString("device_id", null).orEmpty().trim()
        if (deviceId.isEmpty()) {
            deviceId = "and-" + UUID.randomUUID().toString().replace("-", "").take(12)
            prefs.edit().putString("device_id", deviceId).apply()
        }
        val rawName = prefs.getString("device_name", null)?.trim().orEmpty()
        val deviceName = rawName.ifEmpty { AppPreferences.defaultDeviceName() }
        val rawCoex = prefs.getString("local_imap_coexistence_mode", null).orEmpty()
        val coexistenceMode = LocalImapCoexistenceMode.entries.firstOrNull { it.name == rawCoex }
            ?: LocalImapCoexistenceMode.AUTO_PAUSE_WHEN_SERVER_CONNECTED
        return AppPreferences(
            monitoringEnabled = prefs.getBoolean("monitoring_enabled", false),
            notificationFallbackEnabled = prefs.getBoolean("notification_fallback_enabled", false),
            // Always enabled by product policy (toggle removed from UI; normalize legacy false values).
            autoStartOnBoot = true,
            redactedMode = prefs.getBoolean("redacted_mode", false),
            deviceId = deviceId,
            deviceName = deviceName,
            oemAutostartConfirmed = prefs.getBoolean("oem_autostart_confirmed", false),
            oemPowerUnrestrictedConfirmed = prefs.getBoolean("oem_power_confirmed", false),
            recentsLockConfirmed = prefs.getBoolean("recents_lock_confirmed", false),
            reversePushEnabled = prefs.getBoolean("reverse_push_enabled", true),
            autoCopyEmailOtpToClipboard = prefs.getBoolean("auto_copy_email_otp_to_clipboard", true),
            nativeLiveUpdatesEnabled = prefs.getBoolean("native_live_updates_enabled", true),
            floatingIslandEnabled = prefs.getBoolean("floating_island_enabled", false),
            floatingIslandOffsetDp = prefs.getInt("floating_island_offset_dp", 6).coerceIn(0, 48),
            // Always enabled by product policy (toggle removed from UI; normalize legacy false values).
            copyAutoMarksRead = true,
            lockScreenMaskCode = prefs.getBoolean("lock_screen_mask_code", true),
            excludeFromRecents = prefs.getBoolean("exclude_from_recents", false),
            screenOffKeepaliveEnabled = prefs.getBoolean("screen_off_keepalive_enabled", false),
            localImapCoexistenceMode = coexistenceMode,
        )
    }

    override fun savePreferences(prefs: AppPreferences) {
        this.prefs.edit()
            .putBoolean("monitoring_enabled", prefs.monitoringEnabled)
            .putBoolean("notification_fallback_enabled", prefs.notificationFallbackEnabled)
            .putBoolean("auto_start_boot", prefs.autoStartOnBoot)
            .putBoolean("redacted_mode", prefs.redactedMode)
            .putString("device_id", prefs.deviceId)
            .putString("device_name", prefs.deviceName.trim().take(48).ifEmpty { AppPreferences.defaultDeviceName() })
            .putBoolean("oem_autostart_confirmed", prefs.oemAutostartConfirmed)
            .putBoolean("oem_power_confirmed", prefs.oemPowerUnrestrictedConfirmed)
            .putBoolean("recents_lock_confirmed", prefs.recentsLockConfirmed)
            .putBoolean("reverse_push_enabled", prefs.reversePushEnabled)
            .putBoolean("auto_copy_email_otp_to_clipboard", prefs.autoCopyEmailOtpToClipboard)
            .putBoolean("native_live_updates_enabled", prefs.nativeLiveUpdatesEnabled)
            .putBoolean("floating_island_enabled", prefs.floatingIslandEnabled)
            .putInt("floating_island_offset_dp", prefs.floatingIslandOffsetDp.coerceIn(0, 48))
            .putBoolean("copy_auto_marks_read", true)
            .putBoolean("lock_screen_mask_code", prefs.lockScreenMaskCode)
            .putBoolean("exclude_from_recents", prefs.excludeFromRecents)
            .putBoolean("screen_off_keepalive_enabled", prefs.screenOffKeepaliveEnabled)
            .putString("local_imap_coexistence_mode", prefs.localImapCoexistenceMode.name)
            .apply()
    }

    override fun readEncryptedFile(): ByteArray? {
        if (!encFile.exists()) return null
        return encFile.readBytes()
    }

    override fun writeEncryptedFileAtomically(bytes: ByteArray) {
        val tmpFile = File(encFile.parentFile, "${encFile.name}.tmp")
        tmpFile.outputStream().use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (!tmpFile.renameTo(encFile)) {
            encFile.writeBytes(bytes)
            tmpFile.delete()
        }
    }

    override fun deleteEncryptedFile() {
        if (encFile.exists()) {
            encFile.delete()
        }
    }
}

/**
 * Thread-safe credential & preferences store.
 * Fails closed without crashing or silently overwriting if AndroidKeyStore decryption fails.
 */
class CredentialStore(
    private val backend: CredentialStorageBackend,
    private val cipher: EnvelopeCipher = AndroidKeystoreEnvelopeCipher(),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    private val _preferences = MutableStateFlow(AppPreferences())
    val preferences: StateFlow<AppPreferences> = _preferences.asStateFlow()

    private val _credentials = MutableStateFlow<PairedServerCredentials?>(null)
    val credentials: StateFlow<PairedServerCredentials?> = _credentials.asStateFlow()

    private val _keystoreError = MutableStateFlow<String?>(null)
    val keystoreError: StateFlow<String?> = _keystoreError.asStateFlow()

    init {
        reload()
    }

    fun reload() {
        synchronized(lock) {
            _preferences.value = backend.loadPreferences()
            val rawBytes = try {
                backend.readEncryptedFile()
            } catch (_: Exception) {
                _credentials.value = null
                _keystoreError.value = "本地加密配对配置读取异常, 已暂停转发保护凭据安全, 请重新扫码配对"
                return
            }
            if (rawBytes == null || rawBytes.isEmpty()) {
                _credentials.value = null
                _keystoreError.value = null
                return
            }
            try {
                val env = json.decodeFromString(EncryptedEnvelope.serializer(), rawBytes.decodeToString())
                val iv = Base64.getDecoder().decode(env.iv)
                val ct = Base64.getDecoder().decode(env.ct)
                val clearBytes = cipher.decrypt(iv, ct)
                val parsed = json.decodeFromString(PairedServerCredentials.serializer(), clearBytes.decodeToString())
                // Re-validate stored origin through EndpointPolicy on load.
                when (val check = EndpointPolicy.validate(parsed.origin)) {
                    is EndpointValidationResult.Valid -> {
                        _credentials.value = parsed.copy(
                            origin = check.endpoint.origin,
                            serverOtpTtlSeconds = parsed.serverOtpTtlSeconds.coerceIn(60, 900),
                        )
                        _keystoreError.value = null
                    }
                    is EndpointValidationResult.Invalid -> {
                        _credentials.value = null
                        _keystoreError.value = "已保存的服务端地址未通过安全策略校验, 请重新配对"
                    }
                }
            } catch (_: Exception) {
                // Fail-closed: never overwrite existing file automatically and never leak exception text.
                _credentials.value = null
                _keystoreError.value = "系统安全密钥库发生变更, 已自动暂停转发, 请重新扫码或保存配对"
            }
        }
    }

    fun updatePreferences(transform: (AppPreferences) -> AppPreferences): AppPreferences {
        synchronized(lock) {
            val next = transform(_preferences.value)
            backend.savePreferences(next)
            _preferences.value = next
            return next
        }
    }

    fun savePairedServer(cred: PairedServerCredentials): Result<PairedServerCredentials> {
        synchronized(lock) {
            val validated = when (val check = EndpointPolicy.validate(cred.origin)) {
                is EndpointValidationResult.Valid -> check.endpoint
                is EndpointValidationResult.Invalid -> return Result.failure(IllegalArgumentException(check.message))
            }
            val normalized = cred.copy(
                origin = validated.origin,
                bearerToken = cred.bearerToken.trim(),
                serverOtpTtlSeconds = cred.serverOtpTtlSeconds.coerceIn(60, 900),
            )
            return try {
                val clearBytes = json.encodeToString(PairedServerCredentials.serializer(), normalized).encodeToByteArray()
                val (iv, ct) = cipher.encrypt(clearBytes)
                clearBytes.fill(0)
                val env = EncryptedEnvelope(
                    v = 1,
                    iv = Base64.getEncoder().encodeToString(iv),
                    ct = Base64.getEncoder().encodeToString(ct),
                )
                backend.writeEncryptedFileAtomically(
                    json.encodeToString(EncryptedEnvelope.serializer(), env).encodeToByteArray()
                )
                _credentials.value = normalized
                _keystoreError.value = null
                Result.success(normalized)
            } catch (_: Exception) {
                Result.failure(IllegalStateException("无法写入系统硬件加密存储, 请检查设备锁屏安全状态后重试"))
            }
        }
    }

    fun updateServerOtpTtl(origin: String, ttlSeconds: Int) {
        synchronized(lock) {
            val cur = _credentials.value ?: return
            if (cur.origin != origin) return
            val clamped = ttlSeconds.coerceIn(60, 900)
            if (cur.serverOtpTtlSeconds == clamped) return
            savePairedServer(cur.copy(serverOtpTtlSeconds = clamped))
        }
    }

    fun clearPairedServer() {
        synchronized(lock) {
            backend.deleteEncryptedFile()
            _credentials.value = null
            _keystoreError.value = null
        }
    }
}
