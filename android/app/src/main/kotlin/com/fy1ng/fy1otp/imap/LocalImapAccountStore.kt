package com.fy1ng.fy1otp.imap

import android.content.Context
import com.fy1ng.fy1otp.core.AndroidKeystoreEnvelopeCipher
import com.fy1ng.fy1otp.core.EnvelopeCipher
import com.fy1ng.fy1otp.core.LocalImapAccountConfig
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
    val password: String = "",
    val mailbox: String = "INBOX",
    val monitorSpam: Boolean = false,
    val sendImapId: Boolean = false,
    val markReadOnCopy: Boolean = false,
    val enabled: Boolean = true,
) {
    fun toConfig(): LocalImapAccountConfig = LocalImapAccountConfig(
        id = id,
        version = version.coerceAtLeast(1L),
        name = name,
        provider = provider,
        email = email,
        imapHost = imapHost,
        imapPort = imapPort.coerceIn(1, 65535),
        useTls = useTls,
        password = password,
        mailbox = mailbox.trim().ifEmpty { "INBOX" },
        monitorSpam = monitorSpam,
        sendImapId = ImapProviderPresets.shouldSendImapId(imapHost, sendImapId),
        markReadOnCopy = markReadOnCopy,
        enabled = enabled,
    )

    companion object {
        fun fromConfig(cfg: LocalImapAccountConfig): StoredLocalImapAccountDto =
            StoredLocalImapAccountDto(
                id = cfg.id,
                version = cfg.version.coerceAtLeast(1L),
                name = cfg.name,
                provider = cfg.provider,
                email = cfg.email,
                imapHost = cfg.imapHost,
                imapPort = cfg.imapPort,
                useTls = cfg.useTls,
                password = cfg.password,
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

            val effectivePassword = if (account.password.isEmpty() && existing != null) {
                existing.password
            } else {
                account.password
            }
            if (effectivePassword.isEmpty()) {
                return Result.failure(IllegalArgumentException("授权码或密码不能为空"))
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
                provider = account.provider.trim().lowercase().ifEmpty { "custom" },
                email = email,
                imapHost = host,
                imapPort = account.imapPort,
                password = effectivePassword,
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
