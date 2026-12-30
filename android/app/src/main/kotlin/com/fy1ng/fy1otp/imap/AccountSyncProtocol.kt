package com.fy1ng.fy1otp.imap

import com.fy1ng.fy1otp.core.LocalImapAccountConfig
import com.fy1ng.fy1otp.core.LocalImapAuthType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

const val ACCOUNT_SYNC_PROTOCOL_VERSION = 1
const val ACCOUNT_SYNC_KIND = "account_sync"
const val ACCOUNT_SYNC_AAD_PREFIX = "fy1otp:account-sync:v1:"

@Serializable
data class QrAccountSyncPayload(
    val v: Int = 0,
    val kind: String = "",
    val syncId: String = "",
    val endpoints: List<String> = emptyList(),
    val claimToken: String = "",
    val key: String = "",
    val pairingToken: String = "",
) {
    override fun toString(): String =
        "QrAccountSyncPayload(v=$v, kind=$kind, syncId=$syncId, endpoints=$endpoints, claimToken=***, key=***)"
}

@Serializable
data class SyncedEmailAccountItem(
    val sourceAccountId: String = "",
    val provider: String = "",
    val name: String = "",
    val email: String = "",
    val imapHost: String = "",
    val imapPort: Int = 993,
    val useTls: Boolean = true,
    val authType: String = "password",
    val password: String = "",
    val oauthClientId: String = "",
    val mailbox: String = "INBOX",
    val sendImapId: Boolean = false,
    val markReadOnCopy: Boolean = false,
    val enabled: Boolean = true,
) {
    val canonicalProvider: String
        get() = ImapProviderPresets.normalizeProviderId(provider)

    val normalizedAuthType: String
        get() = authType.trim().lowercase(Locale.US).ifEmpty { "password" }

    val isPasswordAuth: Boolean
        get() = normalizedAuthType == "password"

    val isMicrosoftOAuth: Boolean
        get() = normalizedAuthType == "oauth_microsoft"

    val isGoogleOAuth: Boolean
        get() = normalizedAuthType == "oauth_google"

    override fun toString(): String =
        "SyncedEmailAccountItem(sourceAccountId=$sourceAccountId, provider=$provider, " +
            "name=$name, email=$email, imapHost=$imapHost, imapPort=$imapPort, " +
            "authType=$authType, password=***, oauthClientId=$oauthClientId, mailbox=$mailbox)"
}

@Serializable
data class AccountSyncBundle(
    val v: Int = 0,
    val exportedAt: String = "",
    val accounts: List<SyncedEmailAccountItem> = emptyList(),
)

enum class AccountSyncMatchKind {
    NEW,
    CONFLICT_SINGLE,
    CONFLICT_AMBIGUOUS,
    UNSUPPORTED_GOOGLE_OAUTH,
}

enum class AccountSyncDecision {
    IMPORT_NEW,
    OVERWRITE_EXISTING,
    SKIP,
}

data class ExistingAccountTargetRef(
    val id: String,
    val version: Long,
    val name: String,
    val email: String,
    val provider: String,
    val mailbox: String,
    val authType: LocalImapAuthType,
    val oauthClientId: String,
    val hasOAuthCredentials: Boolean,
    val enabled: Boolean,
)

data class AccountSyncPreviewEntry(
    val index: Int,
    val incoming: SyncedEmailAccountItem,
    val matchKind: AccountSyncMatchKind,
    val candidateTargets: List<ExistingAccountTargetRef>,
    val selectedTargetId: String?,
    val decision: AccountSyncDecision,
    val hint: String = "",
) {
    val selectedTarget: ExistingAccountTargetRef?
        get() = selectedTargetId?.let { id -> candidateTargets.firstOrNull { it.id == id } }

    val canImportOrOverwrite: Boolean
        get() = matchKind != AccountSyncMatchKind.UNSUPPORTED_GOOGLE_OAUTH &&
            !(incoming.isPasswordAuth && incoming.password.isEmpty())

    fun canPreservePhoneOAuthFor(target: ExistingAccountTargetRef?): Boolean {
        if (!incoming.isMicrosoftOAuth || target == null) return false
        return target.authType == LocalImapAuthType.OAUTH_MICROSOFT &&
            target.hasOAuthCredentials &&
            MicrosoftOAuthClient.effectiveClientId(target.oauthClientId) ==
            MicrosoftOAuthClient.effectiveClientId(incoming.oauthClientId)
    }

    val singleTargetPreservesPhoneOAuth: Boolean
        get() = canPreservePhoneOAuthFor(candidateTargets.firstOrNull())

    val willPreservePhoneOAuthTokens: Boolean
        get() = decision == AccountSyncDecision.OVERWRITE_EXISTING &&
            canPreservePhoneOAuthFor(selectedTarget)
}

sealed interface AccountSyncCommitOp {
    data class AddNew(val item: SyncedEmailAccountItem) : AccountSyncCommitOp
    data class OverwriteExisting(
        val targetId: String,
        val expectedVersion: Long,
        val item: SyncedEmailAccountItem,
    ) : AccountSyncCommitOp
}

sealed interface AccountSyncCommitResult {
    data class Committed(
        val addedCount: Int,
        val updatedCount: Int,
        val pendingOAuthCount: Int,
        val preservedOAuthCount: Int,
    ) : AccountSyncCommitResult

    data class StalePreview(val message: String) : AccountSyncCommitResult
    data class KeystoreUnavailable(val message: String) : AccountSyncCommitResult
    data class InvalidBatch(val message: String) : AccountSyncCommitResult
    data class PersistFailed(val message: String) : AccountSyncCommitResult
}

object AccountSyncProtocol {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    fun isAccountSyncQrText(rawText: String): Boolean {
        val trimmed = rawText.trim()
        if (!trimmed.startsWith("{")) return false
        return runCatching {
            val parsed = json.decodeFromString(QrAccountSyncPayload.serializer(), trimmed)
            parsed.kind == ACCOUNT_SYNC_KIND
        }.getOrDefault(false)
    }

    fun parseQr(rawText: String): Result<QrAccountSyncPayload> {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("同步内容不能为空"))
        }
        val parsed = try {
            json.decodeFromString(QrAccountSyncPayload.serializer(), trimmed)
        } catch (_: Exception) {
            return Result.failure(IllegalArgumentException("二维码不是有效的 Fy1OTP 邮箱同步数据"))
        }
        if (parsed.kind != ACCOUNT_SYNC_KIND) {
            if (parsed.pairingToken.isNotBlank()) {
                return Result.failure(
                    IllegalArgumentException("这是服务端配对码，请在「偏好设置 -> 扫码配对」中使用")
                )
            }
            return Result.failure(IllegalArgumentException("二维码类型不匹配，请扫描电脑端「同步邮箱到手机」生成的二维码"))
        }
        if (parsed.v != ACCOUNT_SYNC_PROTOCOL_VERSION) {
            return Result.failure(IllegalArgumentException("不支持的同步协议版本 (v=${parsed.v})，请升级客户端"))
        }
        if (parsed.syncId.isBlank() || parsed.claimToken.isBlank() || parsed.endpoints.isEmpty()) {
            return Result.failure(IllegalArgumentException("同步二维码缺少必要参数，请在电脑端重新生成"))
        }
        val keyBytes = decodeBase64Url(parsed.key)
            ?: return Result.failure(IllegalArgumentException("同步二维码密钥格式无效"))
        try {
            if (keyBytes.size != 32) {
                return Result.failure(IllegalArgumentException("同步二维码密钥长度异常，请在电脑端重新生成"))
            }
        } finally {
            keyBytes.fill(0)
        }
        return Result.success(parsed)
    }

    fun decryptBundle(
        syncId: String,
        keyBase64Url: String,
        nonceBase64Url: String,
        ciphertextBase64Url: String,
    ): Result<AccountSyncBundle> {
        val keyBytes = decodeBase64Url(keyBase64Url)
            ?: return Result.failure(IllegalArgumentException("同步密钥格式无效"))
        val nonceBytes = decodeBase64Url(nonceBase64Url)
            ?: run {
                keyBytes.fill(0)
                return Result.failure(IllegalArgumentException("同步随机数格式无效"))
            }
        val ctBytes = decodeBase64Url(ciphertextBase64Url)
            ?: run {
                keyBytes.fill(0)
                nonceBytes.fill(0)
                return Result.failure(IllegalArgumentException("同步密文格式无效"))
            }
        if (keyBytes.size != 32 || nonceBytes.size != 12 || ctBytes.size < 16) {
            keyBytes.fill(0)
            nonceBytes.fill(0)
            return Result.failure(IllegalArgumentException("同步密文参数长度无效"))
        }

        var clearBytes: ByteArray? = null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val secretKey = SecretKeySpec(keyBytes, "AES")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, nonceBytes))
            cipher.updateAAD((ACCOUNT_SYNC_AAD_PREFIX + syncId.trim()).encodeToByteArray())
            clearBytes = cipher.doFinal(ctBytes)
            val bundle = json.decodeFromString(
                AccountSyncBundle.serializer(),
                clearBytes.decodeToString(),
            )
            if (bundle.v != ACCOUNT_SYNC_PROTOCOL_VERSION) {
                Result.failure(IllegalArgumentException("不支持的同步数据包版本 (v=${bundle.v})"))
            } else if (bundle.accounts.isEmpty()) {
                Result.failure(IllegalArgumentException("同步数据包中不包含任何邮箱账号"))
            } else {
                Result.success(bundle)
            }
        } catch (_: Exception) {
            Result.failure(IllegalArgumentException("加密同步包校验或解密失败，请在电脑端重新生成同步码"))
        } finally {
            keyBytes.fill(0)
            nonceBytes.fill(0)
            clearBytes?.fill(0)
        }
    }

    private fun decodeBase64Url(raw: String): ByteArray? {
        val clean = raw.trim()
        if (clean.isEmpty()) return null
        return runCatching {
            Base64.getUrlDecoder().decode(clean)
        }.getOrNull()
    }
}

object AccountSyncPlanner {

    fun plan(
        incoming: List<SyncedEmailAccountItem>,
        existing: List<LocalImapAccountConfig>,
    ): List<AccountSyncPreviewEntry> {
        val targetRefs = existing.map {
            ExistingAccountTargetRef(
                id = it.id,
                version = it.version,
                name = it.name,
                email = it.email,
                provider = ImapProviderPresets.normalizeProviderId(it.provider),
                mailbox = it.mailbox.trim().ifEmpty { "INBOX" },
                authType = it.authType,
                oauthClientId = it.oauthClientId,
                hasOAuthCredentials = it.hasOAuthCredentials,
                enabled = it.enabled,
            )
        }

        // First pass: find candidate targets for each incoming item.
        val rawCandidates = incoming.map { item ->
            if (item.isGoogleOAuth) {
                emptyList()
            } else {
                findCandidates(item, targetRefs)
            }
        }

        // Count how many incoming items uniquely point to the same existing target id
        // so two incoming items NEVER silently collide onto the same target record.
        val uniqueTargetCounts = HashMap<String, Int>()
        for (cands in rawCandidates) {
            if (cands.size == 1) {
                val tid = cands.first().id
                uniqueTargetCounts[tid] = (uniqueTargetCounts[tid] ?: 0) + 1
            }
        }

        return incoming.mapIndexed { idx, item ->
            val cands = rawCandidates[idx]
            when {
                item.isGoogleOAuth -> AccountSyncPreviewEntry(
                    index = idx,
                    incoming = item,
                    matchKind = AccountSyncMatchKind.UNSUPPORTED_GOOGLE_OAUTH,
                    candidateTargets = emptyList(),
                    selectedTargetId = null,
                    decision = AccountSyncDecision.SKIP,
                    hint = "手机端暂不支持 Google OAuth，请在手机侧改用 16 位应用专用密码添加",
                )

                item.isPasswordAuth && item.password.isEmpty() -> AccountSyncPreviewEntry(
                    index = idx,
                    incoming = item,
                    matchKind = AccountSyncMatchKind.UNSUPPORTED_GOOGLE_OAUTH,
                    candidateTargets = emptyList(),
                    selectedTargetId = null,
                    decision = AccountSyncDecision.SKIP,
                    hint = "电脑端该邮箱未保存密码/授权码，无法直连导入",
                )

                cands.isEmpty() -> AccountSyncPreviewEntry(
                    index = idx,
                    incoming = item,
                    matchKind = AccountSyncMatchKind.NEW,
                    candidateTargets = emptyList(),
                    selectedTargetId = null,
                    decision = AccountSyncDecision.IMPORT_NEW,
                    hint = if (item.isMicrosoftOAuth) {
                        "导入后需在手机端完成一次独立设备码授权（防两端互踢）"
                    } else {
                        "新邮箱，导入后立即可直连"
                    },
                )

                cands.size == 1 && (uniqueTargetCounts[cands.first().id] ?: 0) == 1 -> {
                    val target = cands.first()
                    val msKeep = item.isMicrosoftOAuth &&
                        target.authType == LocalImapAuthType.OAUTH_MICROSOFT &&
                        target.hasOAuthCredentials &&
                        MicrosoftOAuthClient.effectiveClientId(target.oauthClientId) ==
                        MicrosoftOAuthClient.effectiveClientId(item.oauthClientId)
                    val msWillClear = item.isMicrosoftOAuth &&
                        target.authType == LocalImapAuthType.OAUTH_MICROSOFT &&
                        target.hasOAuthCredentials &&
                        !msKeep
                    AccountSyncPreviewEntry(
                        index = idx,
                        incoming = item,
                        matchKind = AccountSyncMatchKind.CONFLICT_SINGLE,
                        candidateTargets = cands,
                        selectedTargetId = target.id,
                        decision = AccountSyncDecision.SKIP,
                        hint = when {
                            msKeep -> "本机已存在且已独立授权，覆盖更新时将保留手机现有微软令牌"
                            msWillClear -> "有效应用 ID 不同，覆盖更新将清除手机现有微软授权并暂停监听，需重新设备码授权"
                            item.isMicrosoftOAuth -> "本机已存在同地址邮箱，覆盖更新后需在手机完成独立授权"
                            else -> "本机已存在同地址邮箱，可选择覆盖更新或保留手机原配置"
                        },
                    )
                }

                else -> AccountSyncPreviewEntry(
                    index = idx,
                    incoming = item,
                    matchKind = AccountSyncMatchKind.CONFLICT_AMBIGUOUS,
                    candidateTargets = cands,
                    selectedTargetId = null,
                    decision = AccountSyncDecision.SKIP,
                    hint = "存在多个同邮箱记录或同目标重复项，已默认跳过；可手动改为新增副本或单独指定覆盖目标",
                )
            }
        }
    }

    private fun findCandidates(
        item: SyncedEmailAccountItem,
        existing: List<ExistingAccountTargetRef>,
    ): List<ExistingAccountTargetRef> {
        val emailLow = item.email.trim().lowercase(Locale.US)
        if (emailLow.isEmpty()) return emptyList()
        val sameEmail = existing.filter { it.email.trim().lowercase(Locale.US) == emailLow }
        if (sameEmail.size <= 1) return sameEmail

        val prov = item.canonicalProvider
        val box = item.mailbox.trim().ifEmpty { "INBOX" }.uppercase(Locale.US)

        val exactProvBox = sameEmail.filter {
            it.provider == prov && it.mailbox.uppercase(Locale.US) == box
        }
        if (exactProvBox.size == 1) return exactProvBox
        if (exactProvBox.size > 1) return exactProvBox

        val exactProv = sameEmail.filter { it.provider == prov }
        if (exactProv.size == 1) return exactProv
        if (exactProv.size > 1) return exactProv

        return sameEmail
    }

    fun applyBatchConflictPolicy(
        entries: List<AccountSyncPreviewEntry>,
        overwriteSingleConflicts: Boolean,
    ): List<AccountSyncPreviewEntry> {
        return entries.map { entry ->
            val uniqueTargetId = entry.candidateTargets.firstOrNull()?.id
            if (entry.matchKind == AccountSyncMatchKind.CONFLICT_SINGLE && uniqueTargetId != null) {
                entry.copy(
                    selectedTargetId = uniqueTargetId,
                    decision = if (overwriteSingleConflicts) {
                        AccountSyncDecision.OVERWRITE_EXISTING
                    } else {
                        AccountSyncDecision.SKIP
                    },
                )
            } else {
                entry
            }
        }
    }

    fun buildCommitOperations(
        entries: List<AccountSyncPreviewEntry>,
    ): Result<List<AccountSyncCommitOp>> {
        val ops = mutableListOf<AccountSyncCommitOp>()
        val usedTargetIds = HashSet<String>()

        for (entry in entries) {
            when (entry.decision) {
                AccountSyncDecision.SKIP -> continue
                AccountSyncDecision.IMPORT_NEW -> {
                    if (!entry.canImportOrOverwrite) {
                        return Result.failure(IllegalArgumentException("账号 ${entry.incoming.email} 不支持直接导入"))
                    }
                    ops.add(AccountSyncCommitOp.AddNew(entry.incoming))
                }

                AccountSyncDecision.OVERWRITE_EXISTING -> {
                    if (!entry.canImportOrOverwrite) {
                        return Result.failure(IllegalArgumentException("账号 ${entry.incoming.email} 不支持直接覆盖导入"))
                    }
                    val target = entry.selectedTarget
                        ?: return Result.failure(IllegalArgumentException("请先为 ${entry.incoming.email} 选择要覆盖的目标账号"))
                    if (!usedTargetIds.add(target.id)) {
                        return Result.failure(IllegalArgumentException("多个同步项指向同一本机账号 (${target.email})，请调整冲突选项"))
                    }
                    ops.add(
                        AccountSyncCommitOp.OverwriteExisting(
                            targetId = target.id,
                            expectedVersion = target.version,
                            item = entry.incoming,
                        )
                    )
                }
            }
        }
        return Result.success(ops)
    }
}
