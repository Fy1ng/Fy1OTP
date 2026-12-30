package com.fy1ng.fy1otp.imap

import android.content.Context
import com.fy1ng.fy1otp.core.AndroidKeystoreEnvelopeCipher
import com.fy1ng.fy1otp.core.EnvelopeCipher
import com.fy1ng.fy1otp.core.LocalImapAccountConfig
import com.fy1ng.fy1otp.core.LocalImapAuthType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Base64
import java.util.UUID

interface LocalImapStorageBackend {
    fun readEncryptedFile(): ByteArray?
    fun writeEncryptedFileAtomically(bytes: ByteArray)
    fun deleteEncryptedFile()
}

class AndroidLocalImapFileBackend(context: Context) : LocalImapStorageBackend {
    private val encFile = File(context.applicationContext.filesDir, ENCRYPTED_FILENAME)

    override fun readEncryptedFile(): ByteArray? {
        if (!encFile.exists()) return null
        return encFile.readBytes()
    }

    override fun writeEncryptedFileAtomically(bytes: ByteArray) {
        val parent = encFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmpFile = File(parent, "${encFile.name}.tmp")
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

    companion object {
        const val ENCRYPTED_FILENAME = "local_imap_accounts_v1.enc"
    }
}

@Serializable
private data class ImapEncryptedEnvelope(
    val v: Int = 1,
    val iv: String,
    val ct: String,
)

@Serializable
private data class StoredLocalImapAccountDto(
    val id: String,
    val version: Long = 1L,
    val name: String,
    val provider: String,
    val email: String,
    val imapHost: String,
    val imapPort: Int = 993,
    val useTls: Boolean = true,
    val authType: String = LocalImapAuthType.PASSWORD.name,
    val password: String = "",
    val oauthClientId: String = "",
    val oauthAccessToken: String = "",
    val oauthRefreshToken: String = "",
    val oauthTokenExpiresAtMs: Long = 0L,
    val mailbox: String = "INBOX",
    val monitorSpam: Boolean = false,
    val sendImapId: Boolean = false,
    val markReadOnCopy: Boolean = false,
    val enabled: Boolean = true,
) {
    fun toConfig(): LocalImapAccountConfig {
        val parsedAuthType = LocalImapAuthType.entries.firstOrNull {
            it.name.equals(authType, ignoreCase = true)
        } ?: LocalImapAuthType.PASSWORD
        return LocalImapAccountConfig(
            id = id,
            version = version.coerceAtLeast(1L),
            name = name,
            // Migrate legacy aliases (e.g. "126" -> "163") while preserving saved imapHost & sendImapId.
            provider = ImapProviderPresets.normalizeProviderId(provider),
            email = email,
            imapHost = imapHost,
            imapPort = imapPort.coerceIn(1, 65535),
            useTls = useTls,
            authType = parsedAuthType,
            password = password,
            oauthClientId = oauthClientId,
            oauthAccessToken = oauthAccessToken,
            oauthRefreshToken = oauthRefreshToken,
            oauthTokenExpiresAtMs = oauthTokenExpiresAtMs,
            mailbox = mailbox.trim().ifEmpty { "INBOX" },
            monitorSpam = monitorSpam,
            sendImapId = ImapProviderPresets.shouldSendImapId(imapHost, sendImapId),
            markReadOnCopy = markReadOnCopy,
            enabled = enabled,
        )
    }

    companion object {
        fun fromConfig(cfg: LocalImapAccountConfig): StoredLocalImapAccountDto =
            StoredLocalImapAccountDto(
                id = cfg.id,
                version = cfg.version.coerceAtLeast(1L),
                name = cfg.name,
                provider = ImapProviderPresets.normalizeProviderId(cfg.provider),
                email = cfg.email,
                imapHost = cfg.imapHost,
                imapPort = cfg.imapPort,
                useTls = cfg.useTls,
                authType = cfg.authType.name,
                password = cfg.password,
                oauthClientId = cfg.oauthClientId,
                oauthAccessToken = cfg.oauthAccessToken,
                oauthRefreshToken = cfg.oauthRefreshToken,
                oauthTokenExpiresAtMs = cfg.oauthTokenExpiresAtMs,
                mailbox = cfg.mailbox,
                monitorSpam = cfg.monitorSpam,
                sendImapId = cfg.sendImapId,
                markReadOnCopy = cfg.markReadOnCopy,
                enabled = cfg.enabled,
            )
    }
}

@Serializable
private data class StoredLocalImapAccountListDto(
    val v: Int = 1,
    val accounts: List<StoredLocalImapAccountDto> = emptyList(),
)

/**
 * Thread-safe hardware-backed AES-256-GCM store for local IMAP account credentials (`local_imap_accounts_v1.enc`).
 *
 * Security invariants:
 * - Strictly stores ONLY IMAP account credentials/configuration — NEVER OTPs, email subjects, or UIDs.
 * - Fails closed on Keystore or decryption error: exposes an error message without crashing,
 *   without leaking exception internals or secrets, and without silently overwriting the file.
 * - Auto-increments `version` on every account update so stale `LocalImapMailRef` mark-read requests
 *   from prior configurations are rejected cleanly.
 */
class LocalImapAccountStore(
    private val backend: LocalImapStorageBackend,
    private val cipher: EnvelopeCipher = AndroidKeystoreEnvelopeCipher(keyAlias = DEFAULT_KEY_ALIAS),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    private val _accounts = MutableStateFlow<List<LocalImapAccountConfig>>(emptyList())
    val accounts: StateFlow<List<LocalImapAccountConfig>> = _accounts.asStateFlow()

    private val _keystoreError = MutableStateFlow<String?>(null)
    val keystoreError: StateFlow<String?> = _keystoreError.asStateFlow()

    init {
        reload()
    }

    fun reload() {
        synchronized(lock) {
            val rawBytes = try {
                backend.readEncryptedFile()
            } catch (_: Exception) {
                _accounts.value = emptyList()
                _keystoreError.value = "本地邮箱加密配置读取异常, 已暂停直连邮箱以保护凭据安全"
                return
            }
            if (rawBytes == null || rawBytes.isEmpty()) {
                _accounts.value = emptyList()
                _keystoreError.value = null
                return
            }
            try {
                val env = json.decodeFromString(ImapEncryptedEnvelope.serializer(), rawBytes.decodeToString())
                val iv = Base64.getDecoder().decode(env.iv)
                val ct = Base64.getDecoder().decode(env.ct)
                val clearBytes = cipher.decrypt(iv, ct)
                val parsed = try {
                    json.decodeFromString(
                        StoredLocalImapAccountListDto.serializer(),
                        clearBytes.decodeToString(),
                    )
                } finally {
                    clearBytes.fill(0)
                }
                _accounts.value = parsed.accounts.map { it.toConfig() }
                _keystoreError.value = null
            } catch (_: Exception) {
                // Fail-closed: never overwrite existing file automatically and never leak secret details.
                _accounts.value = emptyList()
                _keystoreError.value = "系统安全密钥库发生变更或解密失败, 已暂停本机直连邮箱, 请重新保存邮箱凭据"
            }
        }
    }

    fun getAccount(accountId: String): LocalImapAccountConfig? {
        synchronized(lock) {
            return _accounts.value.firstOrNull { it.id == accountId }
        }
    }

    /**
     * Adds a new account or updates an existing account (matched by `id`).
     * Automatically increments `version` on update and preserves existing password if `account.password` is empty.
     */
    fun upsertAccount(account: LocalImapAccountConfig): Result<LocalImapAccountConfig> {
        synchronized(lock) {
            val email = account.email.trim()
            val host = account.imapHost.trim()
            if (email.isEmpty()) {
                return Result.failure(IllegalArgumentException("邮箱地址不能为空"))
            }
            if (host.isEmpty()) {
                return Result.failure(IllegalArgumentException("IMAP 服务器地址不能为空"))
            }
            if (account.imapPort !in 1..65535) {
                return Result.failure(IllegalArgumentException("IMAP 端口必须在 1-65535 之间"))
            }

            val current = _accounts.value
            val existingIdx = if (account.id.isNotBlank()) {
                current.indexOfFirst { it.id == account.id }
            } else {
                -1
            }
            val existing = if (existingIdx >= 0) current[existingIdx] else null

            val normalizedProvider = ImapProviderPresets.normalizeProviderId(account.provider)
            val cleanOAuthClientId = account.oauthClientId.trim()

            val effectivePassword: String
            val effectiveAccessToken: String
            val effectiveRefreshToken: String
            val effectiveTokenExpiresAtMs: Long

            if (account.authType == LocalImapAuthType.OAUTH_MICROSOFT) {
                effectivePassword = ""
                val sameOAuthIdentity = existing != null &&
                    existing.authType == LocalImapAuthType.OAUTH_MICROSOFT &&
                    existing.email.equals(email, ignoreCase = true) &&
                    existing.oauthClientId.trim() == cleanOAuthClientId
                effectiveAccessToken = when {
                    account.oauthAccessToken.isNotBlank() -> account.oauthAccessToken.trim()
                    sameOAuthIdentity -> existing!!.oauthAccessToken
                    else -> ""
                }
                effectiveRefreshToken = when {
                    account.oauthRefreshToken.isNotBlank() -> account.oauthRefreshToken.trim()
                    sameOAuthIdentity -> existing!!.oauthRefreshToken
                    else -> ""
                }
                effectiveTokenExpiresAtMs = when {
                    account.oauthAccessToken.isNotBlank() -> account.oauthTokenExpiresAtMs
                    sameOAuthIdentity -> existing!!.oauthTokenExpiresAtMs
                    else -> 0L
                }
                if (account.enabled && effectiveAccessToken.isBlank() && effectiveRefreshToken.isBlank()) {
                    return Result.failure(IllegalArgumentException("请先完成微软 OAuth2 授权后再启用监听"))
                }
            } else {
                val rawPwd = if (account.password.isEmpty() && existing != null &&
                    existing.authType == LocalImapAuthType.PASSWORD
                ) {
                    existing.password
                } else {
                    ImapProviderPresets.cleanPasswordForProvider(normalizedProvider, account.password)
                }
                if (rawPwd.isEmpty()) {
                    return Result.failure(IllegalArgumentException("授权码或密码不能为空"))
                }
                effectivePassword = rawPwd
                effectiveAccessToken = ""
                effectiveRefreshToken = ""
                effectiveTokenExpiresAtMs = 0L
            }

            val effectiveId = existing?.id ?: account.id.trim().ifEmpty {
                "imap-" + UUID.randomUUID().toString().replace("-", "").take(12)
            }
            val nextVersion = if (existing != null) {
                existing.version + 1L
            } else {
                account.version.coerceAtLeast(1L)
            }
            val normalized = account.copy(
                id = effectiveId,
                version = nextVersion,
                name = account.name.trim().ifEmpty { email }.take(48),
                provider = normalizedProvider,
                email = email,
                imapHost = host,
                imapPort = account.imapPort,
                authType = account.authType,
                password = effectivePassword,
                oauthClientId = if (account.authType == LocalImapAuthType.OAUTH_MICROSOFT) cleanOAuthClientId else "",
                oauthAccessToken = effectiveAccessToken,
                oauthRefreshToken = effectiveRefreshToken,
                oauthTokenExpiresAtMs = effectiveTokenExpiresAtMs,
                mailbox = account.mailbox.trim().ifEmpty { "INBOX" },
                sendImapId = ImapProviderPresets.shouldSendImapId(host, account.sendImapId),
            )

            val updated = current.toMutableList()
            if (existingIdx >= 0) {
                updated[existingIdx] = normalized
            } else {
                updated.add(normalized)
            }

            return persistLocked(updated).map { normalized }
        }
    }

    /**
     * Atomically updates OAuth2 tokens for an existing account.
     * - Rejects stale updates when `expectedVersion` does not match the stored account version.
     * - Preserves existing `oauthRefreshToken` if the provider omits a rotated one (RFC 6749 §6).
     * - When `bumpVersion == false` (background silent refresh), persists fresh tokens WITHOUT
     *   incrementing `version` so active IMAP workers are not killed and in-memory mark-read refs
     *   remain valid.
     * - When `bumpVersion == true` (interactive re-authorization), increments `version` and optionally
     *   enables the account so the worker restarts cleanly.
     */
    fun updateOAuthTokens(
        accountId: String,
        expectedVersion: Long,
        accessToken: String,
        refreshToken: String,
        expiresAtWallMs: Long,
        bumpVersion: Boolean,
        enableAccount: Boolean? = null,
    ): Result<LocalImapAccountConfig> {
        synchronized(lock) {
            val current = _accounts.value
            val idx = current.indexOfFirst { it.id == accountId }
            if (idx < 0) {
                return Result.failure(NoSuchElementException("未找到指定邮箱账号"))
            }
            val existing = current[idx]
            if (expectedVersion > 0L && existing.version != expectedVersion) {
                return Result.failure(IllegalStateException("邮箱配置已更新，忽略过期的令牌刷新"))
            }
            val cleanAccess = accessToken.trim()
            if (cleanAccess.isEmpty()) {
                return Result.failure(IllegalArgumentException("访问令牌不能为空"))
            }
            val effectiveRefresh = refreshToken.trim().ifEmpty { existing.oauthRefreshToken }
            val updatedAccount = existing.copy(
                version = if (bumpVersion) existing.version + 1L else existing.version,
                authType = LocalImapAuthType.OAUTH_MICROSOFT,
                password = "",
                oauthAccessToken = cleanAccess,
                oauthRefreshToken = effectiveRefresh,
                oauthTokenExpiresAtMs = expiresAtWallMs,
                enabled = enableAccount ?: existing.enabled,
            )
            val updated = current.toMutableList()
            updated[idx] = updatedAccount
            return persistLocked(updated).map { updatedAccount }
        }
    }

    /**
     * Atomically transforms an existing account and auto-increments its `version`.
     */
    fun updateAccount(
        accountId: String,
        transform: (LocalImapAccountConfig) -> LocalImapAccountConfig,
    ): Result<LocalImapAccountConfig> {
        synchronized(lock) {
            val existing = _accounts.value.firstOrNull { it.id == accountId }
                ?: return Result.failure(NoSuchElementException("未找到指定邮箱账号"))
            val next = transform(existing).copy(id = existing.id)
            return upsertAccount(next)
        }
    }

    fun deleteAccount(accountId: String): Result<Boolean> {
        synchronized(lock) {
            val current = _accounts.value
            val updated = current.filterNot { it.id == accountId }
            if (updated.size == current.size) {
                return Result.success(false)
            }
            return if (updated.isEmpty()) {
                try {
                    backend.deleteEncryptedFile()
                    _accounts.value = emptyList()
                    _keystoreError.value = null
                    Result.success(true)
                } catch (_: Exception) {
                    Result.failure(IllegalStateException("删除本地邮箱配置失败"))
                }
            } else {
                persistLocked(updated).map { true }
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            runCatching { backend.deleteEncryptedFile() }
            _accounts.value = emptyList()
            _keystoreError.value = null
        }
    }

    private fun persistLocked(accounts: List<LocalImapAccountConfig>): Result<Unit> {
        return try {
            val payload = StoredLocalImapAccountListDto(
                v = 1,
                accounts = accounts.map { StoredLocalImapAccountDto.fromConfig(it) },
            )
            val clearBytes = json.encodeToString(
                StoredLocalImapAccountListDto.serializer(),
                payload,
            ).encodeToByteArray()
            val (iv, ct) = try {
                cipher.encrypt(clearBytes)
            } finally {
                clearBytes.fill(0)
            }
            val env = ImapEncryptedEnvelope(
                v = 1,
                iv = Base64.getEncoder().encodeToString(iv),
                ct = Base64.getEncoder().encodeToString(ct),
            )
            val encBytes = json.encodeToString(ImapEncryptedEnvelope.serializer(), env).encodeToByteArray()
            backend.writeEncryptedFileAtomically(encBytes)
            _accounts.value = accounts
            _keystoreError.value = null
            Result.success(Unit)
        } catch (_: Exception) {
            Result.failure(IllegalStateException("无法写入系统硬件加密存储, 请检查设备锁屏安全状态后重试"))
        }
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "fy1otp_local_imap_accounts_v1"
    }
}
