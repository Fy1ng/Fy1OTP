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
            tmpFile.delete()
            throw java.io.IOException("原子替换本地邮箱加密文件失败")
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
                    MicrosoftOAuthClient.effectiveClientId(existing.oauthClientId) ==
                    MicrosoftOAuthClient.effectiveClientId(cleanOAuthClientId)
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
     * Transactionally imports a batch of PC-synced email accounts under a single lock and a single
     * encrypted store write:
     * - Fails closed whenever `_keystoreError` is set (never overwrites an unreadable keystore file).
     * - Validates every operation (including live `targetId + expectedVersion` optimistic concurrency
     *   and unique target IDs) BEFORE mutating or persisting anything.
     * - Preserves live Microsoft OAuth tokens and enabled state inside `lock` whenever effective
     *   Client IDs match (treating empty string and built-in default Client ID as equivalent),
     *   even if a background silent token refresh happened after preview without bumping `version`.
     * - Forces `enabled = false` with empty tokens for newly added or Client-ID-changed Microsoft
     *   OAuth accounts so the user completes independent phone Device Code authorization explicitly.
     */
    fun importSyncedAccounts(operations: List<AccountSyncCommitOp>): AccountSyncCommitResult {
        synchronized(lock) {
            if (_keystoreError.value != null) {
                return AccountSyncCommitResult.KeystoreUnavailable(
                    "本地邮箱加密存储当前异常，已中止导入以防覆盖原有数据，请先修复或重置本地邮箱存储"
                )
            }
            if (operations.isEmpty()) {
                return AccountSyncCommitResult.InvalidBatch("未选择任何要导入或更新的邮箱账号")
            }

            val current = _accounts.value
            val updated = current.toMutableList()
            val indexById = HashMap<String, Int>(current.size)
            for (i in current.indices) {
                indexById[current[i].id] = i
            }

            val touchedTargetIds = HashSet<String>()
            var addedCount = 0
            var updatedCount = 0
            var pendingOAuthCount = 0
            var preservedOAuthCount = 0

            for (op in operations) {
                val item = when (op) {
                    is AccountSyncCommitOp.AddNew -> op.item
                    is AccountSyncCommitOp.OverwriteExisting -> op.item
                }
                val email = item.email.trim()
                val host = item.imapHost.trim()
                if (email.isEmpty() || host.isEmpty() || item.imapPort !in 1..65535) {
                    return AccountSyncCommitResult.InvalidBatch("同步数据包含无效的邮箱地址、服务器或端口 (${item.email})")
                }
                if (item.isGoogleOAuth) {
                    return AccountSyncCommitResult.InvalidBatch("手机端暂不支持直接导入 Google OAuth 邮箱 ($email)")
                }

                val normalizedProvider = ImapProviderPresets.normalizeProviderId(item.provider)
                val authType = if (item.isMicrosoftOAuth) {
                    LocalImapAuthType.OAUTH_MICROSOFT
                } else {
                    LocalImapAuthType.PASSWORD
                }
                val cleanClientId = if (authType == LocalImapAuthType.OAUTH_MICROSOFT) {
                    item.oauthClientId.trim()
                } else {
                    ""
                }
                val cleanMailbox = item.mailbox.trim().ifEmpty { "INBOX" }
                val cleanName = item.name.trim().ifEmpty { email }.take(48)

                when (op) {
                    is AccountSyncCommitOp.AddNew -> {
                        val effectivePassword: String
                        val effectiveEnabled: Boolean
                        if (authType == LocalImapAuthType.OAUTH_MICROSOFT) {
                            effectivePassword = ""
                            effectiveEnabled = false
                            pendingOAuthCount++
                        } else {
                            effectivePassword = ImapProviderPresets.cleanPasswordForProvider(
                                normalizedProvider,
                                item.password,
                            )
                            if (effectivePassword.isEmpty()) {
                                return AccountSyncCommitResult.InvalidBatch("邮箱 $email 缺少有效密码/授权码，无法导入")
                            }
                            effectiveEnabled = item.enabled
                        }
                        val newId = "imap-" + UUID.randomUUID().toString().replace("-", "").take(12)
                        val cfg = LocalImapAccountConfig(
                            id = newId,
                            version = 1L,
                            name = cleanName,
                            provider = normalizedProvider,
                            email = email,
                            imapHost = host,
                            imapPort = item.imapPort,
                            useTls = item.useTls,
                            authType = authType,
                            password = effectivePassword,
                            oauthClientId = cleanClientId,
                            oauthAccessToken = "",
                            oauthRefreshToken = "",
                            oauthTokenExpiresAtMs = 0L,
                            mailbox = cleanMailbox,
                            monitorSpam = false,
                            sendImapId = ImapProviderPresets.shouldSendImapId(host, item.sendImapId),
                            markReadOnCopy = item.markReadOnCopy,
                            enabled = effectiveEnabled,
                        )
                        updated.add(cfg)
                        addedCount++
                    }

                    is AccountSyncCommitOp.OverwriteExisting -> {
                        if (!touchedTargetIds.add(op.targetId)) {
                            return AccountSyncCommitResult.InvalidBatch("多个同步项指向同一本机目标账号，已中止本次导入")
                        }
                        val liveIdx = indexById[op.targetId]
                        if (liveIdx == null) {
                            return AccountSyncCommitResult.StalePreview(
                                "预览期间目标邮箱 ($email) 已被删除，已刷新冲突列表，请重新确认"
                            )
                        }
                        val live = current[liveIdx]
                        if (live.version != op.expectedVersion) {
                            return AccountSyncCommitResult.StalePreview(
                                "预览期间本机邮箱 ($email) 配置已发生变动，已刷新冲突列表，请重新确认"
                            )
                        }

                        val effectivePassword: String
                        val effectiveAccess: String
                        val effectiveRefresh: String
                        val effectiveExpiresAt: Long
                        val effectiveEnabled: Boolean

                        if (authType == LocalImapAuthType.OAUTH_MICROSOFT) {
                            effectivePassword = ""
                            val sameOAuthIdentity = live.authType == LocalImapAuthType.OAUTH_MICROSOFT &&
                                live.email.equals(email, ignoreCase = true) &&
                                MicrosoftOAuthClient.effectiveClientId(live.oauthClientId) ==
                                MicrosoftOAuthClient.effectiveClientId(cleanClientId)
                            if (sameOAuthIdentity && live.hasOAuthCredentials) {
                                effectiveAccess = live.oauthAccessToken
                                effectiveRefresh = live.oauthRefreshToken
                                effectiveExpiresAt = live.oauthTokenExpiresAtMs
                                effectiveEnabled = live.enabled
                                preservedOAuthCount++
                            } else {
                                effectiveAccess = ""
                                effectiveRefresh = ""
                                effectiveExpiresAt = 0L
                                effectiveEnabled = false
                                pendingOAuthCount++
                            }
                        } else {
                            effectivePassword = ImapProviderPresets.cleanPasswordForProvider(
                                normalizedProvider,
                                item.password,
                            )
                            if (effectivePassword.isEmpty()) {
                                return AccountSyncCommitResult.InvalidBatch("邮箱 $email 缺少有效密码/授权码，无法覆盖")
                            }
                            effectiveAccess = ""
                            effectiveRefresh = ""
                            effectiveExpiresAt = 0L
                            effectiveEnabled = item.enabled
                        }

                        updated[liveIdx] = live.copy(
                            version = live.version + 1L,
                            name = cleanName,
                            provider = normalizedProvider,
                            email = email,
                            imapHost = host,
                            imapPort = item.imapPort,
                            useTls = item.useTls,
                            authType = authType,
                            password = effectivePassword,
                            oauthClientId = cleanClientId,
                            oauthAccessToken = effectiveAccess,
                            oauthRefreshToken = effectiveRefresh,
                            oauthTokenExpiresAtMs = effectiveExpiresAt,
                            mailbox = cleanMailbox,
                            sendImapId = ImapProviderPresets.shouldSendImapId(host, item.sendImapId),
                            markReadOnCopy = item.markReadOnCopy,
                            enabled = effectiveEnabled,
                        )
                        updatedCount++
                    }
                }
            }

            val persisted = persistLocked(updated)
            if (persisted.isFailure) {
                return AccountSyncCommitResult.PersistFailed(
                    persisted.exceptionOrNull()?.message ?: "写入系统硬件加密库失败，原邮箱配置保持不变"
                )
            }
            return AccountSyncCommitResult.Committed(
                addedCount = addedCount,
                updatedCount = updatedCount,
                pendingOAuthCount = pendingOAuthCount,
                preservedOAuthCount = preservedOAuthCount,
            )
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
