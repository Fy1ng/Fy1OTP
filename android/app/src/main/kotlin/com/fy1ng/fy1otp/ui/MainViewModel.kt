package com.fy1ng.fy1otp.ui

import android.app.Application
import android.content.Context
import android.os.PowerManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.fy1ng.fy1otp.AppContainer
import com.fy1ng.fy1otp.Fy1OtpApp
import com.fy1ng.fy1otp.alerts.LiveUpdateCapability
import com.fy1ng.fy1otp.alerts.LiveUpdateCapabilitySnapshot
import com.fy1ng.fy1otp.alerts.LiveUpdateSupportStatus
import com.fy1ng.fy1otp.alerts.OtpAlertSettings
import com.fy1ng.fy1otp.alerts.SensitiveClipboard
import com.fy1ng.fy1otp.core.AccountSyncClaimOutcome
import com.fy1ng.fy1otp.core.AppPreferences
import com.fy1ng.fy1otp.core.ClaimOutcome
import com.fy1ng.fy1otp.core.DiscoveredLanServer
import com.fy1ng.fy1otp.core.EndpointPolicy
import com.fy1ng.fy1otp.core.EndpointValidationResult
import com.fy1ng.fy1otp.core.IncomingOtp
import com.fy1ng.fy1otp.core.IngestOutcome
import com.fy1ng.fy1otp.core.LanDiscoveryVia
import com.fy1ng.fy1otp.core.LocalImapAccountConfig
import com.fy1ng.fy1otp.core.LocalImapAccountStatus
import com.fy1ng.fy1otp.core.LocalImapAuthType
import com.fy1ng.fy1otp.core.LocalImapCoexistenceMode
import com.fy1ng.fy1otp.core.OtpExtractor
import com.fy1ng.fy1otp.core.PairedServerCredentials
import com.fy1ng.fy1otp.core.RelayActivityItem
import com.fy1ng.fy1otp.core.RelayRuntimeState
import com.fy1ng.fy1otp.core.RomGuide
import com.fy1ng.fy1otp.core.RomTroubleshootingGuide
import com.fy1ng.fy1otp.core.RuntimeLifecyclePolicy
import com.fy1ng.fy1otp.core.ServerSyncConnectionState
import com.fy1ng.fy1otp.core.SmsIngestRequest
import com.fy1ng.fy1otp.imap.AccountSyncBundle
import com.fy1ng.fy1otp.imap.AccountSyncCommitResult
import com.fy1ng.fy1otp.imap.AccountSyncDecision
import com.fy1ng.fy1otp.imap.AccountSyncPlanner
import com.fy1ng.fy1otp.imap.AccountSyncPreviewEntry
import com.fy1ng.fy1otp.imap.CoexistenceStatus
import com.fy1ng.fy1otp.imap.DeviceCodePollOutcome
import com.fy1ng.fy1otp.imap.ImapProviderPreset
import com.fy1ng.fy1otp.imap.ImapProviderPresets
import com.fy1ng.fy1otp.imap.MicrosoftOAuthClient
import com.fy1ng.fy1otp.service.RelayForegroundService
import com.fy1ng.fy1otp.service.SmsNotificationListenerService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.SecureRandom
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

enum class NavTab(val label: String) {
    STATUS("监听状态"),
    EMAIL("邮箱监听"),
    ACTIVITY("转发动态"),
    SETTINGS("偏好设置"),
}

enum class BannerTone {
    INFO,
    SUCCESS,
    WARN,
    ERROR,
}

data class InlineNotice(
    val tone: BannerTone,
    val text: String,
)

data class SystemPermissionSnapshot(
    val receiveSmsGranted: Boolean = false,
    val notificationsGranted: Boolean = true,
    val ignoringBatteryOptimizations: Boolean = false,
    val notificationListenerGranted: Boolean = false,
)

/**
 * Pure origin-bound draft tracker for manual URL / Bearer token editing and LAN discovery selection.
 * Guarantees a manually typed draft token is bound strictly to the origin present when it was typed
 * and is wiped immediately if the URL changes to any different or invalid origin.
 */
data class DraftConnectionState(
    val url: String = "",
    val bearerToken: String = "",
    val tokenBoundOrigin: String? = null,
) {
    fun withUpdatedUrl(newUrl: String): DraftConnectionState {
        if (bearerToken.isEmpty()) {
            return copy(url = newUrl, tokenBoundOrigin = null)
        }
        val newOrigin = canonicalOriginOrNull(newUrl)
        return if (newOrigin != null && newOrigin == tokenBoundOrigin) {
            copy(url = newUrl)
        } else {
            copy(url = newUrl, bearerToken = "", tokenBoundOrigin = null)
        }
    }

    fun withUpdatedToken(newToken: String): DraftConnectionState {
        if (newToken.isEmpty()) {
            return copy(bearerToken = "", tokenBoundOrigin = null)
        }
        val bound = canonicalOriginOrNull(url) ?: "raw:${url.trim()}"
        return copy(bearerToken = newToken, tokenBoundOrigin = bound)
    }

    fun withDiscoveredOrigin(discoveredOrigin: String): DraftConnectionState {
        return if (bearerToken.isNotEmpty() && tokenBoundOrigin == discoveredOrigin) {
            copy(url = discoveredOrigin)
        } else {
            DraftConnectionState(url = discoveredOrigin, bearerToken = "", tokenBoundOrigin = null)
        }
    }

    fun resolveEffectiveToken(
        targetOrigin: String,
        pairedCredentials: PairedServerCredentials?,
    ): String {
        val trimmedDraft = bearerToken.trim()
        if (trimmedDraft.isNotEmpty()) {
            return if (tokenBoundOrigin == targetOrigin) trimmedDraft else ""
        }
        if (pairedCredentials != null && pairedCredentials.origin == targetOrigin) {
            return pairedCredentials.bearerToken
        }
        return ""
    }

    companion object {
        private fun canonicalOriginOrNull(rawUrl: String): String? =
            (EndpointPolicy.validate(rawUrl) as? EndpointValidationResult.Valid)?.endpoint?.origin
    }
}

/**
 * Pure RAM-only Microsoft OAuth2 Device Code authorization state inside the email wizard.
 */
data class MicrosoftOAuthFlowUiState(
    val requestingCode: Boolean = false,
    val polling: Boolean = false,
    val userCode: String = "",
    val verificationUri: String = "",
    val authorized: Boolean = false,
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAtWallMs: Long = 0L,
    val statusMessage: String = "",
    val errorMessage: String = "",
) {
    override fun toString(): String =
        "MicrosoftOAuthFlowUiState(requestingCode=$requestingCode, polling=$polling, " +
            "userCode=$userCode, verificationUri=$verificationUri, authorized=$authorized, " +
            "accessToken=***, refreshToken=***, expiresAtWallMs=$expiresAtWallMs, " +
            "statusMessage=$statusMessage, errorMessage=$errorMessage)"
}

/**
 * Pure RAM-only 2-step PC-style wizard state for adding or editing a local direct IMAP account.
 */
data class LocalImapEditorState(
    val step: Int = 1,
    val editingAccountId: String? = null,
    val providerId: String = ImapProviderPresets.QQ.id,
    val name: String = "",
    val localInput: String = "",
    val domainIdx: Int = 0,
    val freeEmailOverride: Boolean = false,
    val authType: LocalImapAuthType = LocalImapAuthType.PASSWORD,
    val oauthClientId: String = "",
    val hasExistingOAuthToken: Boolean = false,
    val oauthFlow: MicrosoftOAuthFlowUiState = MicrosoftOAuthFlowUiState(),
    val imapHost: String = ImapProviderPresets.QQ.imapHost,
    val imapPort: String = ImapProviderPresets.QQ.imapPort.toString(),
    val useTls: Boolean = true,
    val password: String = "",
    val hasExistingPassword: Boolean = false,
    val mailbox: String = "INBOX",
    val monitorSpam: Boolean = false,
    val sendImapId: Boolean = ImapProviderPresets.QQ.sendImapId,
    val markReadOnCopy: Boolean = false,
    val enabled: Boolean = true,
    val testing: Boolean = false,
    val saving: Boolean = false,
    val inlineStatus: InlineNotice? = null,
) {
    val preset: ImapProviderPreset
        get() = ImapProviderPresets.byId(providerId)

    val assembledEmail: String
        get() = ImapProviderPresets.assembleEmail(localInput, preset, domainIdx, freeEmailOverride)

    val email: String
        get() = assembledEmail

    val isOAuthAuthorized: Boolean
        get() = authType == LocalImapAuthType.OAUTH_MICROSOFT &&
            (oauthFlow.authorized || hasExistingOAuthToken)

    fun withProviderPreset(presetId: String): LocalImapEditorState {
        val nextPreset = ImapProviderPresets.byId(presetId)
        val nextHost = if (nextPreset.id == ImapProviderPresets.CUSTOM.id) {
            if (ImapProviderPresets.all.any { p ->
                    p.imapHost.equals(imapHost, ignoreCase = true) ||
                        p.domains.any { d -> d.imapHost.equals(imapHost, ignoreCase = true) }
                }
            ) {
                ""
            } else {
                imapHost
            }
        } else {
            nextPreset.effectiveImapHost(0)
        }
        return copy(
            step = 2,
            providerId = nextPreset.id,
            localInput = "",
            domainIdx = 0,
            freeEmailOverride = false,
            authType = nextPreset.defaultAuthType,
            oauthClientId = "",
            hasExistingOAuthToken = false,
            oauthFlow = MicrosoftOAuthFlowUiState(),
            imapHost = nextHost,
            imapPort = nextPreset.imapPort.toString(),
            useTls = nextPreset.useTls,
            password = "",
            hasExistingPassword = false,
            sendImapId = nextPreset.sendImapId,
            inlineStatus = null,
        )
    }

    fun backToProviderSelection(): LocalImapEditorState {
        if (editingAccountId != null) return this
        return copy(
            step = 1,
            oauthFlow = MicrosoftOAuthFlowUiState(),
            inlineStatus = null,
        )
    }

    fun withDomainSelected(nextDomainIdx: Int): LocalImapEditorState {
        val p = preset
        val safeIdx = nextDomainIdx.coerceIn(0, (p.domains.size - 1).coerceAtLeast(0))
        val targetDomain = p.domains.getOrNull(safeIdx)
        val nextHost = targetDomain?.imapHost?.takeIf { it.isNotBlank() } ?: p.imapHost
        var nextLocal = localInput
        if (targetDomain != null && !targetDomain.freeEmail) {
            val trimmed = localInput.trim()
            if (trimmed.contains('@')) {
                val beforeAt = trimmed.substringBefore('@').trim()
                if (beforeAt.isNotEmpty()) {
                    nextLocal = beforeAt
                }
            }
        }
        return copy(
            domainIdx = safeIdx,
            freeEmailOverride = false,
            localInput = nextLocal,
            imapHost = nextHost,
            sendImapId = ImapProviderPresets.shouldSendImapId(nextHost, p.sendImapId),
            inlineStatus = null,
        )
    }

    fun withAuthType(nextAuthType: LocalImapAuthType): LocalImapEditorState {
        if (nextAuthType == authType) return this
        return copy(
            authType = nextAuthType,
            oauthFlow = MicrosoftOAuthFlowUiState(),
            inlineStatus = null,
        )
    }

    fun withImapNodeSelected(host: String): LocalImapEditorState {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) return this
        return copy(
            imapHost = cleanHost,
            sendImapId = ImapProviderPresets.shouldSendImapId(cleanHost, preset.sendImapId),
            inlineStatus = null,
        )
    }

    fun withEmailUpdated(newEmail: String): LocalImapEditorState {
        val currentPreset = preset
        // 1. Auto-split when user pastes/types a full email matching a domain of the current provider
        //    (including Aliyun Enterprise freeEmail custom domain fallback).
        if (!freeEmailOverride && currentPreset.domains.isNotEmpty() && newEmail.contains('@')) {
            val parsed = ImapProviderPresets.splitEmailForProvider(newEmail, currentPreset)
            if (parsed.matched) {
                val targetDomain = currentPreset.domains.getOrNull(parsed.domainIdx)
                val nextHost = targetDomain?.imapHost?.takeIf { it.isNotBlank() } ?: currentPreset.imapHost
                return copy(
                    localInput = parsed.localPart,
                    domainIdx = parsed.domainIdx,
                    imapHost = nextHost,
                    sendImapId = ImapProviderPresets.shouldSendImapId(nextHost, currentPreset.sendImapId),
                    inlineStatus = null,
                )
            }
        }

        // 2. When adding a new account and user enters a full email belonging to another known provider,
        //    switch preset + domain automatically (keeps backwards compatibility with domain auto-detection).
        if (editingAccountId == null && newEmail.contains('@')) {
            val matchedOther = ImapProviderPresets.matchEmailDomain(newEmail)
            if (matchedOther != null && matchedOther.first.id != providerId) {
                val (otherPreset, otherDomainIdx) = matchedOther
                val split = ImapProviderPresets.splitEmailForProvider(newEmail, otherPreset)
                val nextHost = otherPreset.effectiveImapHost(otherDomainIdx)
                return copy(
                    step = 2,
                    providerId = otherPreset.id,
                    localInput = split.localPart,
                    domainIdx = otherDomainIdx,
                    freeEmailOverride = false,
                    authType = otherPreset.defaultAuthType,
                    oauthFlow = MicrosoftOAuthFlowUiState(),
                    imapHost = nextHost,
                    imapPort = otherPreset.imapPort.toString(),
                    useTls = otherPreset.useTls,
                    sendImapId = ImapProviderPresets.shouldSendImapId(nextHost, otherPreset.sendImapId),
                    inlineStatus = null,
                )
            }
        }

        return copy(localInput = newEmail, inlineStatus = null)
    }

    fun toConfigOrError(
        existingPassword: String = "",
        existingAccount: LocalImapAccountConfig? = null,
    ): Result<LocalImapAccountConfig> {
        val cleanEmail = assembledEmail.trim()
        val cleanHost = imapHost.trim()
        val parsedPort = imapPort.trim().toIntOrNull()
        val atPos = cleanEmail.indexOf('@')

        if (cleanEmail.isEmpty() || atPos <= 0 || atPos >= cleanEmail.lastIndex) {
            return Result.failure(IllegalArgumentException("请输入有效的邮箱地址或前缀"))
        }
        if (cleanHost.isEmpty()) {
            return Result.failure(IllegalArgumentException("请填写 IMAP 服务器地址"))
        }
        if (parsedPort == null || parsedPort !in 1..65535) {
            return Result.failure(IllegalArgumentException("IMAP 端口必须在 1-65535 之间"))
        }

        val currentPreset = preset
        val displayName = name.trim().ifEmpty { cleanEmail }

        if (authType == LocalImapAuthType.OAUTH_MICROSOFT) {
            val cleanClientId = oauthClientId.trim()
            val sameExistingOAuth = existingAccount != null &&
                existingAccount.authType == LocalImapAuthType.OAUTH_MICROSOFT &&
                existingAccount.email.equals(cleanEmail, ignoreCase = true) &&
                MicrosoftOAuthClient.effectiveClientId(existingAccount.oauthClientId) ==
                MicrosoftOAuthClient.effectiveClientId(cleanClientId)

            val accessTok: String
            val refreshTok: String
            val expiresAt: Long
            val effectiveEnabled: Boolean
            if (oauthFlow.authorized && oauthFlow.accessToken.isNotBlank()) {
                accessTok = oauthFlow.accessToken
                refreshTok = oauthFlow.refreshToken
                expiresAt = oauthFlow.expiresAtWallMs
                // If this account was previously disabled solely awaiting initial independent OAuth
                // (e.g., synced from PC), automatically enable it upon completing Device Code auth.
                effectiveEnabled = if (existingAccount != null && !existingAccount.hasOAuthCredentials && !enabled) {
                    true
                } else {
                    enabled
                }
            } else if (sameExistingOAuth && existingAccount!!.hasOAuthCredentials) {
                accessTok = existingAccount.oauthAccessToken
                refreshTok = existingAccount.oauthRefreshToken
                expiresAt = existingAccount.oauthTokenExpiresAtMs
                effectiveEnabled = enabled
            } else {
                return Result.failure(IllegalArgumentException("请先点击「获取微软设备码授权」完成登录授权"))
            }

            return Result.success(
                LocalImapAccountConfig(
                    id = editingAccountId.orEmpty(),
                    name = displayName,
                    provider = currentPreset.id,
                    email = cleanEmail,
                    imapHost = cleanHost,
                    imapPort = parsedPort,
                    useTls = useTls,
                    authType = LocalImapAuthType.OAUTH_MICROSOFT,
                    password = "",
                    oauthClientId = cleanClientId,
                    oauthAccessToken = accessTok,
                    oauthRefreshToken = refreshTok,
                    oauthTokenExpiresAtMs = expiresAt,
                    mailbox = mailbox.trim().ifEmpty { "INBOX" },
                    monitorSpam = monitorSpam,
                    sendImapId = ImapProviderPresets.shouldSendImapId(cleanHost, sendImapId),
                    markReadOnCopy = markReadOnCopy,
                    enabled = effectiveEnabled,
                )
            )
        }

        val fallbackPassword = existingPassword.ifEmpty {
            if (existingAccount?.authType == LocalImapAuthType.PASSWORD) existingAccount.password else ""
        }
        val effectivePassword = if (password.isNotEmpty()) {
            ImapProviderPresets.cleanPasswordForProvider(currentPreset.id, password)
        } else {
            fallbackPassword
        }
        if (effectivePassword.isEmpty()) {
            return Result.failure(IllegalArgumentException("请填写${currentPreset.passwordLabel}"))
        }

        return Result.success(
            LocalImapAccountConfig(
                id = editingAccountId.orEmpty(),
                name = displayName,
                provider = currentPreset.id,
                email = cleanEmail,
                imapHost = cleanHost,
                imapPort = parsedPort,
                useTls = useTls,
                authType = LocalImapAuthType.PASSWORD,
                password = effectivePassword,
                mailbox = mailbox.trim().ifEmpty { "INBOX" },
                monitorSpam = monitorSpam,
                sendImapId = ImapProviderPresets.shouldSendImapId(cleanHost, sendImapId),
                markReadOnCopy = markReadOnCopy,
                enabled = enabled,
            )
        )
    }

    companion object {
        fun fromExisting(account: LocalImapAccountConfig): LocalImapEditorState {
            val preset = ImapProviderPresets.byId(account.provider)
            val split = ImapProviderPresets.splitEmailForProvider(account.email, preset)
            val freeOverride = preset.domains.isNotEmpty() && !split.matched
            return LocalImapEditorState(
                step = 2,
                editingAccountId = account.id,
                providerId = preset.id,
                name = account.name,
                localInput = split.localPart,
                domainIdx = split.domainIdx,
                freeEmailOverride = freeOverride,
                authType = account.authType,
                oauthClientId = account.oauthClientId,
                hasExistingOAuthToken = account.authType == LocalImapAuthType.OAUTH_MICROSOFT &&
                    account.hasOAuthCredentials,
                imapHost = account.imapHost,
                imapPort = account.imapPort.toString(),
                useTls = account.useTls,
                password = "",
                hasExistingPassword = account.authType == LocalImapAuthType.PASSWORD &&
                    account.password.isNotEmpty(),
                mailbox = account.mailbox,
                monitorSpam = account.monitorSpam,
                sendImapId = account.sendImapId,
                markReadOnCopy = account.markReadOnCopy,
                enabled = account.enabled,
            )
        }
    }
}

/**
 * Pure in-memory UI state holder.
 * Deliberately avoids SavedStateHandle / Bundle serialization to uphold Zero-OTP-Disk-Persistence.
 */
data class MainUiState(
    val activeTab: NavTab = NavTab.STATUS,
    val preferences: AppPreferences = AppPreferences(),
    val pairedCredentials: PairedServerCredentials? = null,
    val keystoreError: String? = null,
    val runtimeState: RelayRuntimeState = RelayRuntimeState(),
    val recentActivity: List<RelayActivityItem> = emptyList(),
    val activeOtps: List<IncomingOtp> = emptyList(),
    val serverSyncState: ServerSyncConnectionState = ServerSyncConnectionState.DISCONNECTED,
    val localImapAccounts: List<LocalImapAccountConfig> = emptyList(),
    val localImapStatuses: Map<String, LocalImapAccountStatus> = emptyMap(),
    val localImapKeystoreError: String? = null,
    val coexistenceStatus: CoexistenceStatus = CoexistenceStatus(),
    val liveUpdateCapability: LiveUpdateCapabilitySnapshot = LiveUpdateCapabilitySnapshot(
        status = LiveUpdateSupportStatus.UNSUPPORTED_OS,
        summary = LiveUpdateCapability.MSG_UNSUPPORTED_OS,
        canOpenPromotionSettings = false,
    ),
    val canDrawOverlay: Boolean = false,
    val fgsChannelHidden: Boolean = false,
    val copiedOtpFeedbackId: String? = null,
    val permissions: SystemPermissionSnapshot = SystemPermissionSnapshot(),
    val romGuide: RomTroubleshootingGuide = RomGuide.detectForCurrentDevice(),
    val notice: InlineNotice? = null,
    val qrScannerOpen: Boolean = false,
    val pastePairDialogOpen: Boolean = false,
    val unpairConfirmOpen: Boolean = false,
    val pairingBusy: Boolean = false,
    val testConnectionBusy: Boolean = false,
    val refreshingAll: Boolean = false,
    val simulatePushBusy: Boolean = false,
    val lanScanBusy: Boolean = false,
    val lanDiscovered: List<DiscoveredLanServer> = emptyList(),
    val lanScanHint: String = "",
    val draft: DraftConnectionState = DraftConnectionState(),
    val manualSaveBusy: Boolean = false,
    val localImapEditor: LocalImapEditorState? = null,
    val deleteLocalImapConfirm: LocalImapAccountConfig? = null,
    val testingImapAccountId: String? = null,
    val accountSyncScannerOpen: Boolean = false,
    val accountSyncPasteDialogOpen: Boolean = false,
    val accountSyncBusy: Boolean = false,
    val accountSyncPreview: List<AccountSyncPreviewEntry>? = null,
    val accountSyncErrorNotice: InlineNotice? = null,
) {
    val draftServerUrl: String get() = draft.url
    val draftBearerToken: String get() = draft.bearerToken

    val keepAliveCompletedCount: Int
        get() = listOf(
            permissions.receiveSmsGranted,
            permissions.notificationsGranted,
            permissions.ignoringBatteryOptimizations,
            preferences.oemAutostartConfirmed,
            preferences.oemPowerUnrestrictedConfirmed,
            preferences.recentsLockConfirmed,
        ).count { it }

    val keepAliveTotalCount: Int get() = 6

    val isKeepAliveReady: Boolean
        get() = keepAliveCompletedCount == keepAliveTotalCount
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext: Context = application.applicationContext
    private val container: AppContainer? = Fy1OtpApp.containerOrNull(appContext)
    private val secureRandom = SecureRandom()

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private var lanScanJob: Job? = null
    private var deviceNameSyncJob: Job? = null
    private var copyFeedbackJob: Job? = null
    private var autoLanScannedOnce = false

    // Monotonic sequence & job handle ensuring Microsoft OAuth2 device-code polling is always
    // cancelled on dialog dismiss, step-back, provider/auth switch, or ViewModel teardown.
    private val oauthFlowSeq = AtomicLong(0L)
    private var oauthPollJob: Job? = null

    // One-time PC-to-Android encrypted account sync state (strictly RAM-only, cleared on finish/dismiss).
    private val accountSyncSeq = AtomicLong(0L)
    private var accountSyncJob: Job? = null
    private var accountSyncSourceBundle: AccountSyncBundle? = null

    // Monotonic version & commit lock serializing QR pairing, manual save, and unpair
    // so an in-flight pairing response can NEVER resurrect credentials after unpair!
    private val connectionOpVersion = AtomicLong(0L)
    private val connectionCommitMutex = Mutex()
    private var activeConnectionJob: Job? = null

    init {
        refreshPermissions()
        if (container != null) {
            val initialCred = container.credentialStore.credentials.value
            _uiState.update {
                it.copy(
                    preferences = container.credentialStore.preferences.value,
                    pairedCredentials = initialCred,
                    keystoreError = container.credentialStore.keystoreError.value,
                    activeOtps = container.incomingOtpHub.activeOtps.value,
                    serverSyncState = container.serverSyncClient.connectionState.value,
                    localImapAccounts = container.localImapStore.accounts.value,
                    localImapStatuses = container.localImapManager.statuses.value,
                    localImapKeystoreError = container.localImapStore.keystoreError.value,
                    coexistenceStatus = container.coexistenceController.status.value,
                    draft = DraftConnectionState(url = initialCred?.origin.orEmpty()),
                )
            }

            viewModelScope.launch {
                container.credentialStore.preferences.collectLatest { prefs ->
                    _uiState.update { it.copy(preferences = prefs) }
                }
            }
            viewModelScope.launch {
                container.credentialStore.credentials.collectLatest { cred ->
                    _uiState.update { prev ->
                        val nextDraft = if (prev.draft.url.isBlank() && cred != null) {
                            DraftConnectionState(url = cred.origin)
                        } else {
                            prev.draft
                        }
                        prev.copy(
                            pairedCredentials = cred,
                            draft = nextDraft,
                        )
                    }
                }
            }
            viewModelScope.launch {
                container.credentialStore.keystoreError.collectLatest { err ->
                    _uiState.update { it.copy(keystoreError = err) }
                }
            }
            viewModelScope.launch {
                container.relayEngine.runtimeState.collectLatest { rt ->
                    _uiState.update { it.copy(runtimeState = rt) }
                }
            }
            viewModelScope.launch {
                container.relayEngine.recentActivity.collectLatest { list ->
                    _uiState.update { it.copy(recentActivity = list) }
                }
            }
            viewModelScope.launch {
                container.incomingOtpHub.activeOtps.collectLatest { otps ->
                    _uiState.update { it.copy(activeOtps = otps) }
                }
            }
            viewModelScope.launch {
                container.serverSyncClient.connectionState.collectLatest { st ->
                    _uiState.update { it.copy(serverSyncState = st) }
                }
            }
            viewModelScope.launch {
                container.localImapStore.accounts.collectLatest { accounts ->
                    _uiState.update { it.copy(localImapAccounts = accounts) }
                }
            }
            viewModelScope.launch {
                container.localImapStore.keystoreError.collectLatest { err ->
                    _uiState.update { it.copy(localImapKeystoreError = err) }
                }
            }
            viewModelScope.launch {
                container.localImapManager.statuses.collectLatest { statuses ->
                    _uiState.update { it.copy(localImapStatuses = statuses) }
                }
            }
            viewModelScope.launch {
                container.coexistenceController.status.collectLatest { coex ->
                    _uiState.update { it.copy(coexistenceStatus = coex) }
                }
            }

            val prefs = container.credentialStore.preferences.value
            val hasValidServer = container.hasValidServerCredentials()
            val hasEnabledImap = container.hasEnabledLocalImapAccounts()
            if (RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(prefs, hasValidServer, hasEnabledImap)) {
                Fy1OtpApp.syncMonitoringRuntime(appContext)
            }
        }
    }

    fun refreshPermissions() {
        val pm = appContext.getSystemService(PowerManager::class.java)
        val ignoringBattery = try {
            pm?.isIgnoringBatteryOptimizations(appContext.packageName) ?: false
        } catch (_: Exception) {
            false
        }
        val listenerGranted = Fy1OtpApp.hasNotificationListenerAccess(appContext)
        val snap = SystemPermissionSnapshot(
            receiveSmsGranted = Fy1OtpApp.hasReceiveSmsPermission(appContext),
            notificationsGranted = Fy1OtpApp.hasNotificationPermission(appContext),
            ignoringBatteryOptimizations = ignoringBattery,
            notificationListenerGranted = listenerGranted,
        )
        val liveCap = LiveUpdateCapability.probe(appContext)
        val overlayGranted = LiveUpdateCapability.canDrawOverlay(appContext)
        val fgsHidden = RomGuide.isNotificationChannelHidden(appContext, RelayForegroundService.CHANNEL_ID)

        _uiState.update {
            it.copy(
                permissions = snap,
                liveUpdateCapability = liveCap,
                canDrawOverlay = overlayGranted,
                fgsChannelHidden = fgsHidden,
            )
        }
        val c = container
        if (c != null) {
            val prefs = c.credentialStore.preferences.value
            val cred = c.credentialStore.credentials.value
            if (prefs.monitoringEnabled &&
                prefs.notificationFallbackEnabled &&
                listenerGranted &&
                cred != null
            ) {
                SmsNotificationListenerService.requestRebindSafely(appContext)
            }
            if (RuntimeLifecyclePolicy.shouldSendSmsHeartbeat(prefs, c.hasValidServerCredentials()) &&
                Fy1OtpApp.hasAnyActiveCapturePermission(appContext, prefs)
            ) {
                c.reportDevicePresence("online", throttleMs = 10_000L)
            }
            c.relayEngine.refreshBaselineState()
        }
    }

    fun selectTab(tab: NavTab) {
        _uiState.update { it.copy(activeTab = tab) }
        if (tab == NavTab.SETTINGS && !autoLanScannedOnce && _uiState.value.pairedCredentials == null) {
            autoLanScannedOnce = true
            scanLanServers(silent = true)
        }
    }

    fun dismissNotice() {
        _uiState.update { it.copy(notice = null) }
    }

    fun openQrScanner(open: Boolean) {
        _uiState.update { it.copy(qrScannerOpen = open) }
    }

    fun openPastePairDialog(open: Boolean) {
        _uiState.update { it.copy(pastePairDialogOpen = open) }
    }

    fun openUnpairConfirm(open: Boolean) {
        _uiState.update { it.copy(unpairConfirmOpen = open) }
    }

    fun copyActiveOtp(otp: IncomingOtp) {
        val c = container ?: return
        val wrote = SensitiveClipboard.writeToClipboard(appContext, otp.code)
        if (!wrote) {
            _uiState.update {
                it.copy(notice = InlineNotice(BannerTone.ERROR, "无法写入剪贴板，请重试"))
            }
            return
        }
        val autoMark = c.credentialStore.preferences.value.copyAutoMarksRead
        c.handleOtpCopied(otp.id)

        copyFeedbackJob?.cancel()
        _uiState.update {
            it.copy(
                copiedOtpFeedbackId = otp.id,
                notice = if (autoMark) {
                    InlineNotice(BannerTone.SUCCESS, "已复制验证码并标记已读")
                } else {
                    it.notice
                },
            )
        }
        copyFeedbackJob = viewModelScope.launch {
            delay(1_600L)
            _uiState.update { prev ->
                if (prev.copiedOtpFeedbackId == otp.id) prev.copy(copiedOtpFeedbackId = null) else prev
            }
        }
    }

    fun markActiveOtpRead(otpId: String) {
        container?.handleOtpMarkedRead(otpId)
    }

    fun setMonitoringEnabled(enabled: Boolean, onNeedSmsPermission: () -> Unit) {
        val c = container ?: return
        refreshPermissions()

        if (enabled) {
            if (c.credentialStore.credentials.value == null) {
                _uiState.update {
                    it.copy(
                        activeTab = NavTab.SETTINGS,
                        notice = InlineNotice(BannerTone.INFO, "请先扫码或配置电脑/服务端地址, 再开启短信实时转发"),
                    )
                }
                return
            }
            val curPrefs = c.credentialStore.preferences.value
            if (!Fy1OtpApp.hasAnyActiveCapturePermission(appContext, curPrefs)) {
                onNeedSmsPermission()
                return
            }
            c.credentialStore.updatePreferences { it.copy(monitoringEnabled = true) }
            Fy1OtpApp.syncMonitoringRuntime(appContext)
            c.reportDevicePresence("online")
            verifyCurrentServerSilently()
        } else {
            c.credentialStore.updatePreferences { it.copy(monitoringEnabled = false) }
            Fy1OtpApp.syncMonitoringRuntime(appContext)
            c.reportDevicePresence("paused")
            viewModelScope.launch {
                c.relayEngine.cancelAndPurgeQueue()
            }
        }
    }

    fun onSmsPermissionResult(granted: Boolean) {
        refreshPermissions()
        val c = container ?: return
        if (granted) {
            if (c.credentialStore.credentials.value != null) {
                c.credentialStore.updatePreferences { it.copy(monitoringEnabled = true) }
                Fy1OtpApp.syncMonitoringRuntime(appContext)
                c.reportDevicePresence("online")
                _uiState.update {
                    it.copy(notice = InlineNotice(BannerTone.SUCCESS, "短信接收权限已就绪, 已开启实时监听"))
                }
            }
        } else {
            _uiState.update {
                it.copy(
                    notice = InlineNotice(
                        BannerTone.WARN,
                        "未授予短信接收权限. 若按钮在系统设置中呈灰色受限, 请在系统「应用详情 -> 右上角菜单」开启「允许受限制的设置」"
                    )
                )
            }
        }
    }

    fun pairWithQrPayload(rawQrText: String) {
        val c = container ?: return
        val opVersion = connectionOpVersion.incrementAndGet()
        activeConnectionJob?.cancel()

        _uiState.update {
            it.copy(
                qrScannerOpen = false,
                pastePairDialogOpen = false,
                pairingBusy = true,
                manualSaveBusy = false,
                notice = null,
            )
        }

        activeConnectionJob = viewModelScope.launch {
            val prefs = c.credentialStore.preferences.value
            val outcome = c.apiClient.pairFromQrJson(rawQrText, prefs.deviceId, prefs.deviceName)

            connectionCommitMutex.withLock {
                if (connectionOpVersion.get() != opVersion) return@withLock

                when (outcome) {
                    is ClaimOutcome.Success -> {
                        val prevOrigin = c.credentialStore.credentials.value?.origin
                        if (prevOrigin != null && prevOrigin != outcome.credentials.origin) {
                            c.relayEngine.cancelAndPurgeQueue()
                        }
                        val saved = c.credentialStore.savePairedServer(outcome.credentials)
                        if (saved.isFailure) {
                            _uiState.update {
                                it.copy(
                                    pairingBusy = false,
                                    notice = InlineNotice(
                                        BannerTone.ERROR,
                                        saved.exceptionOrNull()?.message ?: "保存加密配对凭据失败"
                                    ),
                                )
                            }
                            return@withLock
                        }

                        refreshPermissions()
                        val curPrefs = c.credentialStore.preferences.value
                        val captureReady = Fy1OtpApp.hasAnyActiveCapturePermission(appContext, curPrefs)
                        if (captureReady) {
                            c.credentialStore.updatePreferences { it.copy(monitoringEnabled = true) }
                            c.reportDevicePresence("online", explicitCredentials = outcome.credentials)
                        } else {
                            c.reportDevicePresence("paused", explicitCredentials = outcome.credentials)
                        }
                        // Sync runtimes regardless of SMS permission so reverse WS push starts immediately!
                        Fy1OtpApp.syncMonitoringRuntime(appContext)

                        _uiState.update {
                            it.copy(
                                pairingBusy = false,
                                activeTab = NavTab.STATUS,
                                draft = DraftConnectionState(url = outcome.credentials.origin),
                                notice = InlineNotice(
                                    BannerTone.SUCCESS,
                                    if (captureReady) {
                                        "配对成功 (${outcome.credentials.origin}, ${outcome.latencyMs}ms), 短信转发与双向同步已开启"
                                    } else {
                                        "已成功配对 ${outcome.credentials.origin}，已自动开启电脑端验证码推送；如需转发本机短信请授予短信权限"
                                    }
                                ),
                            )
                        }
                    }

                    is ClaimOutcome.UncertainTimeout -> {
                        _uiState.update {
                            it.copy(
                                pairingBusy = false,
                                notice = InlineNotice(BannerTone.WARN, outcome.message),
                            )
                        }
                    }

                    is ClaimOutcome.Rejected -> {
                        _uiState.update {
                            it.copy(
                                pairingBusy = false,
                                notice = InlineNotice(BannerTone.ERROR, outcome.message),
                            )
                        }
                    }
                }
            }
        }
    }

    fun updateDraftServerUrl(url: String) {
        autoLanScannedOnce = true
        _uiState.update { prev ->
            prev.copy(draft = prev.draft.withUpdatedUrl(url))
        }
    }

    fun updateDraftBearerToken(token: String) {
        _uiState.update { prev ->
            prev.copy(draft = prev.draft.withUpdatedToken(token))
        }
    }

    fun scanLanServers(silent: Boolean = false) {
        val c = container ?: return
        lanScanJob?.cancel()
        _uiState.update {
            it.copy(
                lanScanBusy = true,
                lanScanHint = if (silent) "" else "正在扫描局域网服务 (优先物理 Wi-Fi 广播, 无响应时自动单播快扫)…",
            )
        }

        lanScanJob = viewModelScope.launch {
            val result = c.lanScanner.scan(includeSubnetFallback = !silent)
            result.fold(
                onSuccess = { list ->
                    if (list.size == 1) {
                        val only = list.first()
                        applyDiscoveredCandidateToDraft(only)
                        val viaTag = if (only.via == LanDiscoveryVia.SUBNET_UNICAST) ", 子网直连探测" else ""
                        _uiState.update {
                            it.copy(
                                lanScanBusy = false,
                                lanDiscovered = list,
                                lanScanHint = "已发现并填入 ${only.endpoint.origin} (${only.latencyMs}ms$viaTag" +
                                    (if (only.authRequired) ", 需访问密钥或扫码配对)" else ", 免鉴权)"),
                            )
                        }
                    } else if (list.size > 1) {
                        _uiState.update {
                            it.copy(
                                lanScanBusy = false,
                                lanDiscovered = list,
                                lanScanHint = "发现 ${list.size} 台局域网服务, 请点击选择目标地址",
                            )
                        }
                    } else {
                        val vpnDiag = if (!silent) {
                            val sampleSubnetIp = c.networkProvider.activePhysicalIpv4Subnets().firstOrNull()?.localIp
                            sampleSubnetIp?.let { c.networkProvider.diagnoseLanReachabilityBlock(it) }
                        } else {
                            null
                        }
                        _uiState.update {
                            it.copy(
                                lanScanBusy = false,
                                lanDiscovered = emptyList(),
                                lanScanHint = if (silent) {
                                    ""
                                } else {
                                    vpnDiag ?: "未发现局域网服务. 请确认电脑端已开启「允许局域网设备接入」并放行防火墙, 且处于同一 Wi-Fi"
                                },
                            )
                        }
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            lanScanBusy = false,
                            lanDiscovered = emptyList(),
                            lanScanHint = if (silent) "" else (err.message ?: "局域网扫描未完成"),
                        )
                    }
                }
            )
        }
    }

    fun selectDiscoveredServer(item: DiscoveredLanServer) {
        applyDiscoveredCandidateToDraft(item)
    }

    private fun applyDiscoveredCandidateToDraft(item: DiscoveredLanServer) {
        _uiState.update { prev ->
            prev.copy(draft = prev.draft.withDiscoveredOrigin(item.endpoint.origin))
        }
    }

    fun saveManualConnection() {
        val c = container ?: return
        val currentDraft = _uiState.value.draft
        val endpoint = when (val check = EndpointPolicy.validate(currentDraft.url)) {
            is EndpointValidationResult.Valid -> check.endpoint
            is EndpointValidationResult.Invalid -> {
                _uiState.update { it.copy(notice = InlineNotice(BannerTone.ERROR, check.message)) }
                return
            }
        }

        val existingCred = c.credentialStore.credentials.value
        val effectiveToken = currentDraft.resolveEffectiveToken(endpoint.origin, existingCred)

        val opVersion = connectionOpVersion.incrementAndGet()
        activeConnectionJob?.cancel()
        _uiState.update { it.copy(manualSaveBusy = true, pairingBusy = false, notice = null) }

        activeConnectionJob = viewModelScope.launch {
            val health = c.apiClient.checkHealth(endpoint).getOrElse { err ->
                connectionCommitMutex.withLock {
                    if (connectionOpVersion.get() == opVersion) {
                        _uiState.update {
                            it.copy(
                                manualSaveBusy = false,
                                notice = InlineNotice(BannerTone.ERROR, err.message ?: "无法连接到该服务端地址"),
                            )
                        }
                    }
                }
                return@launch
            }

            if (health.authRequired && effectiveToken.isBlank()) {
                connectionCommitMutex.withLock {
                    if (connectionOpVersion.get() == opVersion) {
                        _uiState.update {
                            it.copy(
                                manualSaveBusy = false,
                                notice = InlineNotice(
                                    BannerTone.WARN,
                                    "该服务端已开启鉴权保护, 请填写访问密钥或直接使用上方「扫码配对」一键完成授权"
                                ),
                            )
                        }
                    }
                }
                return@launch
            }

            val ttl = c.apiClient.verifyAuthAndFetchTtl(
                endpoint,
                effectiveToken.takeIf { it.isNotBlank() }
            ).getOrElse { err ->
                connectionCommitMutex.withLock {
                    if (connectionOpVersion.get() == opVersion) {
                        _uiState.update {
                            it.copy(
                                manualSaveBusy = false,
                                notice = InlineNotice(BannerTone.ERROR, err.message ?: "鉴权校验失败"),
                            )
                        }
                    }
                }
                return@launch
            }

            connectionCommitMutex.withLock {
                if (connectionOpVersion.get() != opVersion) return@withLock

                val latestCred = c.credentialStore.credentials.value
                if (latestCred != null && latestCred.origin != endpoint.origin) {
                    c.relayEngine.cancelAndPurgeQueue()
                }

                val newCred = PairedServerCredentials(
                    origin = endpoint.origin,
                    authRequired = health.authRequired,
                    bearerToken = if (health.authRequired || effectiveToken.isNotBlank()) effectiveToken else "",
                    serverOtpTtlSeconds = ttl,
                    pairedAtEpochMs = System.currentTimeMillis(),
                )
                val saved = c.credentialStore.savePairedServer(newCred)
                if (saved.isFailure) {
                    _uiState.update {
                        it.copy(
                            manualSaveBusy = false,
                            notice = InlineNotice(
                                BannerTone.ERROR,
                                saved.exceptionOrNull()?.message ?: "写入加密配置失败"
                            ),
                        )
                    }
                    return@withLock
                }

                refreshPermissions()
                val curPrefs = c.credentialStore.preferences.value
                val monitoringActive = Fy1OtpApp.hasAnyActiveCapturePermission(appContext, curPrefs) && curPrefs.monitoringEnabled
                if (monitoringActive) {
                    c.reportDevicePresence("online", explicitCredentials = newCred)
                } else {
                    c.reportDevicePresence("paused", explicitCredentials = newCred)
                }
                Fy1OtpApp.syncMonitoringRuntime(appContext)

                _uiState.update {
                    it.copy(
                        manualSaveBusy = false,
                        draft = DraftConnectionState(url = endpoint.origin),
                        notice = InlineNotice(
                            BannerTone.SUCCESS,
                            "已连接并保存 ${endpoint.origin} (延迟 ${health.latencyMs}ms, 有效期 ${ttl}s)"
                        ),
                    )
                }
            }
        }
    }

    fun testCurrentConnection() {
        val c = container ?: return
        val cred = c.credentialStore.credentials.value ?: return
        if (_uiState.value.testConnectionBusy) return

        val endpoint = (EndpointPolicy.validate(cred.origin) as? EndpointValidationResult.Valid)?.endpoint ?: return
        _uiState.update { it.copy(testConnectionBusy = true, notice = null) }

        viewModelScope.launch {
            val health = c.apiClient.checkHealth(endpoint).getOrElse { err ->
                _uiState.update {
                    it.copy(
                        testConnectionBusy = false,
                        notice = InlineNotice(BannerTone.ERROR, err.message ?: "连接测试未通过"),
                    )
                }
                return@launch
            }
            val ttlRes = c.apiClient.verifyAuthAndFetchTtl(endpoint, cred.tokenForOrigin(endpoint.origin))
            ttlRes.fold(
                onSuccess = { ttl ->
                    c.credentialStore.updateServerOtpTtl(endpoint.origin, ttl)
                    c.relayEngine.refreshBaselineState()
                    if (RuntimeLifecyclePolicy.shouldRunReverseWs(c.credentialStore.preferences.value, true) &&
                        c.serverSyncClient.connectionState.value != ServerSyncConnectionState.CONNECTED
                    ) {
                        c.serverSyncClient.reconnectNow("manual_test")
                    }
                    _uiState.update {
                        it.copy(
                            testConnectionBusy = false,
                            notice = InlineNotice(
                                BannerTone.SUCCESS,
                                "连接正常 · ${endpoint.origin} (${health.latencyMs}ms, v${health.version})"
                            ),
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            testConnectionBusy = false,
                            notice = InlineNotice(BannerTone.ERROR, err.message ?: "鉴权测试失败"),
                        )
                    }
                }
            )
        }
    }

    fun sendConnectivityTestOtp() {
        val c = container ?: return
        val cred = c.credentialStore.credentials.value ?: run {
            _uiState.update {
                it.copy(notice = InlineNotice(BannerTone.WARN, "请先配对服务端后再发送联调测试码"))
            }
            return
        }
        if (_uiState.value.simulatePushBusy) return
        _uiState.update { it.copy(simulatePushBusy = true, notice = null) }

        viewModelScope.launch {
            val prefs = c.credentialStore.preferences.value
            val codeNum = 100000 + secureRandom.nextInt(900000)
            val sampleBody = "【Fy1OTP手机联调】您的验证码是 $codeNum，5分钟内有效。"
            val ext = OtpExtractor.extractSms("10690018492", sampleBody)
            val msgId = "test_" + System.currentTimeMillis()
            val req = SmsIngestRequest(
                messageId = msgId,
                deviceId = prefs.deviceId,
                deviceName = prefs.deviceName,
                simSlot = 1,
                sender = "10690018492",
                body = if (prefs.redactedMode) "" else sampleBody,
                code = ext.code,
                issuer = ext.issuer,
                redacted = prefs.redactedMode,
                ageSeconds = 0,
                ttlSeconds = ext.ttlSeconds,
                receivedAt = DateTimeFormatter.ISO_INSTANT.format(Instant.now()),
            )

            val outcome = c.apiClient.ingestSms(cred, req, epoch = 0L)
            val notice = when (outcome) {
                is IngestOutcome.DeliveredNew -> InlineNotice(
                    BannerTone.SUCCESS,
                    "联调测试码已送达电脑端 (${outcome.latencyMs}ms), 可在桌面端或浏览器扩展查看"
                )
                is IngestOutcome.Deduplicated -> InlineNotice(
                    BannerTone.INFO,
                    "测试请求已由服务端幂等去重"
                )
                is IngestOutcome.RejectedByBusiness -> InlineNotice(
                    BannerTone.WARN,
                    "服务端未接收测试码 (${outcome.reason})"
                )
                is IngestOutcome.PermanentHttpError -> InlineNotice(
                    BannerTone.ERROR,
                    outcome.message
                )
                is IngestOutcome.TransientFailure -> InlineNotice(
                    BannerTone.ERROR,
                    outcome.message
                )
                is IngestOutcome.CancelledByLifecycle -> InlineNotice(
                    BannerTone.INFO,
                    "测试请求已取消"
                )
            }
            _uiState.update {
                it.copy(
                    simulatePushBusy = false,
                    notice = notice,
                )
            }
        }
    }

    fun confirmUnpairServer() {
        val c = container ?: return
        // Immediately invalidate any in-flight QR pairing or manual connection job!
        connectionOpVersion.incrementAndGet()
        activeConnectionJob?.cancel()
        activeConnectionJob = null

        _uiState.update {
            it.copy(
                unpairConfirmOpen = false,
                pairingBusy = false,
                manualSaveBusy = false,
            )
        }

        viewModelScope.launch {
            connectionCommitMutex.withLock {
                val previousCred = c.credentialStore.credentials.value
                c.credentialStore.updatePreferences { it.copy(monitoringEnabled = false) }
                c.relayEngine.cancelAndPurgeQueue()
                c.credentialStore.clearPairedServer()
                c.serverSyncClient.syncDesiredState()
                c.incomingOtpHub.clearServerOtps()
                Fy1OtpApp.syncMonitoringRuntime(appContext)
                c.relayEngine.refreshBaselineState()
                if (previousCred != null) {
                    c.reportDevicePresence("unpaired", explicitCredentials = previousCred)
                }
                val standaloneImapActive = c.hasEnabledLocalImapAccounts() &&
                    c.credentialStore.preferences.value.localImapCoexistenceMode != LocalImapCoexistenceMode.SERVER_ONLY
                _uiState.update {
                    it.copy(
                        draft = DraftConnectionState(),
                        notice = InlineNotice(
                            BannerTone.INFO,
                            if (standaloneImapActive) {
                                "已解除服务端绑定并清空加密凭据；本机直连邮箱已切换为独立模式继续运行"
                            } else {
                                "已解除服务端绑定并清空内存队列与本地加密凭据"
                            },
                        ),
                    )
                }
            }
        }
    }

    fun clearRecentActivity() {
        container?.relayEngine?.clearActivityHistory()
    }

    fun setReversePushEnabled(enabled: Boolean) {
        val c = container ?: return
        c.credentialStore.updatePreferences { it.copy(reversePushEnabled = enabled) }
        Fy1OtpApp.syncMonitoringRuntime(appContext)
    }

    fun setAutoCopyEmailOtpToClipboard(enabled: Boolean) {
        container?.credentialStore?.updatePreferences {
            it.copy(autoCopyEmailOtpToClipboard = enabled)
        }
    }

    fun setLockScreenMaskCode(enabled: Boolean) {
        container?.credentialStore?.updatePreferences { it.copy(lockScreenMaskCode = enabled) }
    }

    fun setNativeLiveUpdatesEnabled(enabled: Boolean) {
        container?.credentialStore?.updatePreferences { it.copy(nativeLiveUpdatesEnabled = enabled) }
    }

    fun setFloatingIslandEnabled(enabled: Boolean) {
        val c = container ?: return
        c.credentialStore.updatePreferences { it.copy(floatingIslandEnabled = enabled) }
        val overlayGranted = LiveUpdateCapability.canDrawOverlay(appContext)
        _uiState.update { prev ->
            prev.copy(
                canDrawOverlay = overlayGranted,
                notice = if (enabled && !overlayGranted) {
                    InlineNotice(BannerTone.INFO, "请点击「授权悬浮窗」开启显示在其他应用上层权限后生效")
                } else {
                    prev.notice
                },
            )
        }
    }

    fun setFloatingIslandOffsetDp(offsetDp: Int) {
        val clamped = offsetDp.coerceIn(0, 48)
        container?.credentialStore?.updatePreferences { it.copy(floatingIslandOffsetDp = clamped) }
    }

    fun previewOtpAlert() {
        val c = container ?: return
        val prefs = c.credentialStore.preferences.value
        val settings = OtpAlertSettings.fromPreferences(prefs)
        val result = c.alertDispatcher.showPreviewAlert(settings)
        val msg = when {
            result.overlayShown -> "已弹出悬浮胶囊与状态栏预览提醒（点击胶囊可测试复制，不会标记已读）"
            prefs.floatingIslandEnabled && !LiveUpdateCapability.canDrawOverlay(appContext) ->
                "已发送状态栏预览提醒；如需同时预览顶部悬浮胶囊，请先点击「授权悬浮窗」"
            else -> "已发送预览验证码提醒，请在状态栏或通知栏查看效果"
        }
        _uiState.update {
            it.copy(notice = InlineNotice(BannerTone.INFO, msg))
        }
    }

    fun setExcludeFromRecents(enabled: Boolean) {
        container?.credentialStore?.updatePreferences { it.copy(excludeFromRecents = enabled) }
    }

    fun openFgsChannelSettings() {
        RelayForegroundService.ensureNotificationChannel(appContext)
        if (!RomGuide.openNotificationChannelSettings(appContext, RelayForegroundService.CHANNEL_ID)) {
            _uiState.update {
                it.copy(notice = InlineNotice(BannerTone.INFO, "请在系统应用通知设置中找到「验证码实时转发常驻状态」通道并关闭"))
            }
        }
    }

    fun setLocalImapCoexistenceMode(mode: LocalImapCoexistenceMode) {
        val c = container ?: return
        c.credentialStore.updatePreferences { it.copy(localImapCoexistenceMode = mode) }
        Fy1OtpApp.syncMonitoringRuntime(appContext)
    }

    fun openAddLocalImapDialog() {
        cancelActiveOAuthFlow()
        _uiState.update { it.copy(localImapEditor = LocalImapEditorState(step = 1)) }
    }

    fun openEditLocalImapDialog(account: LocalImapAccountConfig, startOAuthImmediately: Boolean = false) {
        cancelActiveOAuthFlow()
        _uiState.update { it.copy(localImapEditor = LocalImapEditorState.fromExisting(account)) }
        if (startOAuthImmediately && account.authType == LocalImapAuthType.OAUTH_MICROSOFT) {
            startMicrosoftOAuthDeviceCode()
        }
    }

    fun dismissLocalImapDialog() {
        cancelActiveOAuthFlow()
        _uiState.update { it.copy(localImapEditor = null) }
    }

    fun backToEmailProviderSelection() {
        cancelActiveOAuthFlow()
        _uiState.update { prev ->
            val ed = prev.localImapEditor ?: return@update prev
            prev.copy(localImapEditor = ed.backToProviderSelection())
        }
    }

    fun selectImapProviderPreset(presetId: String) {
        cancelActiveOAuthFlow()
        _uiState.update { prev ->
            val ed = prev.localImapEditor ?: return@update prev
            prev.copy(localImapEditor = ed.withProviderPreset(presetId))
        }
    }

    fun updateLocalImapEditor(transform: (LocalImapEditorState) -> LocalImapEditorState) {
        var shouldCancelOAuth = false
        _uiState.update { prev ->
            val ed = prev.localImapEditor ?: return@update prev
            val next = transform(ed)
            if (next.authType != ed.authType ||
                next.providerId != ed.providerId ||
                next.oauthClientId != ed.oauthClientId
            ) {
                shouldCancelOAuth = true
            }
            prev.copy(localImapEditor = next)
        }
        if (shouldCancelOAuth) {
            cancelActiveOAuthFlow()
        }
    }

    private fun cancelActiveOAuthFlow() {
        oauthFlowSeq.incrementAndGet()
        oauthPollJob?.cancel()
        oauthPollJob = null
    }

    fun startMicrosoftOAuthDeviceCode() {
        val c = container ?: return
        val editor = _uiState.value.localImapEditor ?: return
        if (editor.authType != LocalImapAuthType.OAUTH_MICROSOFT) return

        val assembled = editor.assembledEmail.trim()
        val atIdx = assembled.indexOf('@')
        if (assembled.isEmpty() || atIdx <= 0 || atIdx >= assembled.lastIndex) {
            _uiState.update { prev ->
                prev.copy(
                    localImapEditor = prev.localImapEditor?.copy(
                        inlineStatus = InlineNotice(BannerTone.ERROR, "请先填写完整的 Outlook / Microsoft 365 邮箱地址")
                    )
                )
            }
            return
        }

        val seq = oauthFlowSeq.incrementAndGet()
        oauthPollJob?.cancel()
        val clientId = editor.oauthClientId.trim()

        _uiState.update { prev ->
            val cur = prev.localImapEditor ?: return@update prev
            prev.copy(
                localImapEditor = cur.copy(
                    inlineStatus = null,
                    oauthFlow = MicrosoftOAuthFlowUiState(
                        requestingCode = true,
                        statusMessage = "正在向微软申请一次性设备码…",
                    ),
                )
            )
        }

        oauthPollJob = viewModelScope.launch {
            val dcRes = c.microsoftOAuthClient.startDeviceCode(clientId)
            if (oauthFlowSeq.get() != seq) return@launch

            val dc = dcRes.getOrElse { err ->
                _uiState.update { prev ->
                    val cur = prev.localImapEditor ?: return@update prev
                    prev.copy(
                        localImapEditor = cur.copy(
                            oauthFlow = MicrosoftOAuthFlowUiState(
                                errorMessage = err.message ?: "获取微软设备码失败，请检查网络后重试",
                            )
                        )
                    )
                }
                return@launch
            }

            _uiState.update { prev ->
                val cur = prev.localImapEditor ?: return@update prev
                prev.copy(
                    localImapEditor = cur.copy(
                        oauthFlow = MicrosoftOAuthFlowUiState(
                            requestingCode = false,
                            polling = true,
                            userCode = dc.userCode,
                            verificationUri = dc.verificationUri,
                            statusMessage = "请复制上方代码并在系统浏览器中完成微软账号登录授权…",
                        )
                    )
                )
            }

            var intervalSec = dc.intervalSec.coerceAtLeast(2)
            while (oauthFlowSeq.get() == seq) {
                val now = System.currentTimeMillis()
                if (now >= dc.expiresAtWallMs) {
                    _uiState.update { prev ->
                        val cur = prev.localImapEditor ?: return@update prev
                        prev.copy(
                            localImapEditor = cur.copy(
                                oauthFlow = cur.oauthFlow.copy(
                                    polling = false,
                                    statusMessage = "",
                                    errorMessage = "设备码已超时，请重新点击获取授权码",
                                )
                            )
                        )
                    }
                    return@launch
                }

                delay(intervalSec * 1_000L)
                if (oauthFlowSeq.get() != seq) return@launch

                when (val outcome = c.microsoftOAuthClient.pollDeviceCodeOnce(clientId, dc.deviceCode)) {
                    DeviceCodePollOutcome.Pending -> Unit
                    DeviceCodePollOutcome.SlowDown -> {
                        intervalSec = (intervalSec + 3).coerceAtMost(20)
                    }
                    is DeviceCodePollOutcome.Failed -> {
                        if (oauthFlowSeq.get() != seq) return@launch
                        _uiState.update { prev ->
                            val cur = prev.localImapEditor ?: return@update prev
                            prev.copy(
                                localImapEditor = cur.copy(
                                    oauthFlow = cur.oauthFlow.copy(
                                        polling = false,
                                        statusMessage = "",
                                        errorMessage = outcome.message,
                                    )
                                )
                            )
                        }
                        return@launch
                    }
                    is DeviceCodePollOutcome.Authorized -> {
                        if (oauthFlowSeq.get() != seq) return@launch
                        val tok = outcome.token
                        _uiState.update { prev ->
                            val cur = prev.localImapEditor ?: return@update prev
                            prev.copy(
                                localImapEditor = cur.copy(
                                    inlineStatus = null,
                                    oauthFlow = MicrosoftOAuthFlowUiState(
                                        authorized = true,
                                        accessToken = tok.accessToken,
                                        refreshToken = tok.refreshToken,
                                        expiresAtWallMs = tok.expiresAtWallMs,
                                        statusMessage = "微软 OAuth2 授权已完成，点击下方「保存并启用」立即监听",
                                    ),
                                )
                            )
                        }
                        return@launch
                    }
                }
            }
        }
    }

    fun testLocalImapDraftConnection() {
        val c = container ?: return
        val editor = _uiState.value.localImapEditor ?: return
        if (editor.testing || editor.saving) return

        val existingAccount = editor.editingAccountId?.let { c.localImapStore.getAccount(it) }
        val cfg = editor.toConfigOrError(
            existingPassword = existingAccount?.password.orEmpty(),
            existingAccount = existingAccount,
        ).getOrElse { err ->
            _uiState.update { prev ->
                prev.copy(
                    localImapEditor = prev.localImapEditor?.copy(
                        inlineStatus = InlineNotice(BannerTone.ERROR, err.message ?: "请检查输入项")
                    )
                )
            }
            return
        }

        _uiState.update { prev ->
            prev.copy(
                localImapEditor = prev.localImapEditor?.copy(
                    testing = true,
                    inlineStatus = InlineNotice(BannerTone.INFO, "正在连接 IMAP 服务器进行只读检测…"),
                )
            )
        }

        viewModelScope.launch {
            val res = c.localImapManager.testConnection(cfg)
            val feedback = res.fold(
                onSuccess = { msg -> InlineNotice(BannerTone.SUCCESS, msg) },
                onFailure = { err -> InlineNotice(BannerTone.ERROR, err.message ?: "连接测试失败") },
            )
            _uiState.update { prev ->
                val curEd = prev.localImapEditor ?: return@update prev
                prev.copy(localImapEditor = curEd.copy(testing = false, inlineStatus = feedback))
            }
        }
    }

    fun saveLocalImapDraft() {
        val c = container ?: return
        val editor = _uiState.value.localImapEditor ?: return
        if (editor.saving) return

        val existingAccount = editor.editingAccountId?.let { c.localImapStore.getAccount(it) }
        val cfg = editor.toConfigOrError(
            existingPassword = existingAccount?.password.orEmpty(),
            existingAccount = existingAccount,
        ).getOrElse { err ->
            _uiState.update { prev ->
                prev.copy(
                    localImapEditor = prev.localImapEditor?.copy(
                        inlineStatus = InlineNotice(BannerTone.ERROR, err.message ?: "请检查输入项")
                    )
                )
            }
            return
        }

        val saved = c.localImapStore.upsertAccount(cfg)
        saved.fold(
            onSuccess = { acc ->
                cancelActiveOAuthFlow()
                Fy1OtpApp.syncMonitoringRuntime(appContext)
                _uiState.update { prev ->
                    prev.copy(
                        localImapEditor = null,
                        notice = InlineNotice(
                            BannerTone.SUCCESS,
                            "已保存本机邮箱 ${acc.email}（凭据已存入硬件加密库）",
                        ),
                    )
                }
            },
            onFailure = { err ->
                _uiState.update { prev ->
                    prev.copy(
                        localImapEditor = prev.localImapEditor?.copy(
                            saving = false,
                            inlineStatus = InlineNotice(BannerTone.ERROR, err.message ?: "保存失败"),
                        )
                    )
                }
            }
        )
    }

    fun toggleLocalImapAccountEnabled(accountId: String, enabled: Boolean) {
        val c = container ?: return
        val res = c.localImapStore.updateAccount(accountId) { it.copy(enabled = enabled) }
        if (res.isFailure) {
            _uiState.update {
                it.copy(notice = InlineNotice(BannerTone.ERROR, res.exceptionOrNull()?.message ?: "更新邮箱状态失败"))
            }
            return
        }
        Fy1OtpApp.syncMonitoringRuntime(appContext)
    }

    fun testExistingLocalImapAccount(account: LocalImapAccountConfig) {
        val c = container ?: return
        if (_uiState.value.testingImapAccountId != null) return
        _uiState.update { it.copy(testingImapAccountId = account.id, notice = null) }
        viewModelScope.launch {
            val res = c.localImapManager.testConnection(account)
            val feedback = res.fold(
                onSuccess = { msg -> InlineNotice(BannerTone.SUCCESS, "${account.email}: $msg") },
                onFailure = { err -> InlineNotice(BannerTone.ERROR, "${account.email}: ${err.message ?: "连接失败"}") },
            )
            _uiState.update { it.copy(testingImapAccountId = null, notice = feedback) }
        }
    }

    fun retryLocalImapAccount(accountId: String) {
        container?.localImapManager?.checkNow(accountId)
    }

    fun refreshAllNow() {
        val c = container ?: return
        if (_uiState.value.refreshingAll) return
        _uiState.update { it.copy(refreshingAll = true, notice = null) }
        viewModelScope.launch {
            try {
                val localTriggered = c.localImapManager.checkAllNow()
                val cred = c.credentialStore.credentials.value
                var serverTriggered = 0
                var serverErr: String? = null
                if (cred != null && c.credentialStore.keystoreError.value == null) {
                    c.apiClient.checkAllAccountsNow(cred).fold(
                        onSuccess = { n -> serverTriggered = n },
                        onFailure = { err -> serverErr = err.message },
                    )
                    c.serverSyncClient.wakeAndVerifyConnection("manual_refresh")
                }

                val parts = mutableListOf<String>()
                if (localTriggered > 0) parts.add("本机 $localTriggered 个邮箱")
                if (serverTriggered > 0) parts.add("电脑端 $serverTriggered 个邮箱")

                val notice = when {
                    parts.isNotEmpty() && serverErr == null ->
                        InlineNotice(BannerTone.INFO, "已一键刷新: 唤醒 ${parts.joinToString(" · ")} 立即检查新邮件.")
                    parts.isNotEmpty() && serverErr != null ->
                        InlineNotice(BannerTone.WARN, "已唤醒 ${parts.joinToString(" · ")}; 电脑端同步刷新失败: $serverErr")
                    serverErr != null ->
                        InlineNotice(BannerTone.ERROR, "刷新电脑端失败: $serverErr")
                    cred != null ->
                        InlineNotice(BannerTone.INFO, "已一键刷新并校验电脑端同步连接.")
                    else ->
                        InlineNotice(BannerTone.INFO, "已刷新监听状态 (当前暂无已启用的邮箱监听).")
                }
                _uiState.update { it.copy(refreshingAll = false, notice = notice) }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        refreshingAll = false,
                        notice = InlineNotice(BannerTone.ERROR, e.message ?: "一键刷新失败"),
                    )
                }
            }
        }
    }

    fun requestDeleteLocalImapAccount(account: LocalImapAccountConfig?) {
        _uiState.update { it.copy(deleteLocalImapConfirm = account) }
    }

    fun confirmDeleteLocalImapAccount() {
        val c = container ?: return
        val target = _uiState.value.deleteLocalImapConfirm ?: return
        _uiState.update { it.copy(deleteLocalImapConfirm = null) }
        val res = c.localImapStore.deleteAccount(target.id)
        if (res.isSuccess) {
            Fy1OtpApp.syncMonitoringRuntime(appContext)
            _uiState.update {
                it.copy(notice = InlineNotice(BannerTone.INFO, "已删除本机邮箱 ${target.email}"))
            }
        } else {
            _uiState.update {
                it.copy(notice = InlineNotice(BannerTone.ERROR, res.exceptionOrNull()?.message ?: "删除失败"))
            }
        }
    }

    fun setRedactedMode(enabled: Boolean) {
        val c = container ?: return
        c.credentialStore.updatePreferences { it.copy(redactedMode = enabled) }
        if (enabled) {
            viewModelScope.launch {
                c.relayEngine.onRedactedModeChanged(true)
            }
        }
    }

    fun setScreenOffKeepaliveEnabled(enabled: Boolean) {
        val c = container ?: return
        c.credentialStore.updatePreferences { it.copy(screenOffKeepaliveEnabled = enabled) }
        Fy1OtpApp.syncMonitoringRuntime(appContext)
    }

    override fun onCleared() {
        cancelActiveOAuthFlow()
        accountSyncJob?.cancel()
        accountSyncSourceBundle = null
        super.onCleared()
    }

    fun setNotificationFallbackEnabled(enabled: Boolean) {
        val c = container ?: return
        val next = c.credentialStore.updatePreferences { it.copy(notificationFallbackEnabled = enabled) }
        refreshPermissions()
        val hasAccess = Fy1OtpApp.hasNotificationListenerAccess(appContext)
        if (!enabled) {
            c.relayEngine.clearNotificationRedactionAlert()
            if (next.monitoringEnabled && !Fy1OtpApp.hasReceiveSmsPermission(appContext)) {
                c.credentialStore.updatePreferences { it.copy(monitoringEnabled = false) }
                Fy1OtpApp.syncMonitoringRuntime(appContext)
            }
            return
        }
        if (hasAccess) {
            SmsNotificationListenerService.requestRebindSafely(appContext)
            if (c.credentialStore.credentials.value != null && next.monitoringEnabled) {
                Fy1OtpApp.syncMonitoringRuntime(appContext)
            }
            _uiState.update {
                it.copy(
                    notice = InlineNotice(
                        BannerTone.SUCCESS,
                        "已开启系统信息通知兜底 (仅读取系统信息应用通知, 自动去重)"
                    )
                )
            }
        } else {
            _uiState.update {
                it.copy(
                    notice = InlineNotice(
                        BannerTone.INFO,
                        "请点击「前往开启通知使用权」为 Fy1OTP 授权后即可生效"
                    )
                )
            }
        }
    }

    fun refreshNotificationListenerBinding() {
        refreshPermissions()
        val granted = Fy1OtpApp.hasNotificationListenerAccess(appContext)
        if (!granted) {
            _uiState.update {
                it.copy(notice = InlineNotice(BannerTone.WARN, "尚未授予系统通知使用权, 请先前往系统设置开启"))
            }
            return
        }
        val c = container
        c?.relayEngine?.clearNotificationRedactionAlert()
        // Run unbind -> delay -> finally { requestRebind } on process-scoped appScope (never viewModelScope!)
        // so exiting the UI mid-refresh can NEVER leave the listener stranded in mSnoozing.
        if (c != null) {
            c.appScope.launch {
                val rebound = SmsNotificationListenerService.forceRebindForTrustRefresh(appContext)
                _uiState.update {
                    it.copy(
                        notice = InlineNotice(
                            if (rebound) BannerTone.SUCCESS else BannerTone.INFO,
                            if (rebound) {
                                "已强制重置并重新绑定通知监听连接; 如已通过 Shizuku / ADB 授权, 请重发一条测试验证码验证"
                            } else {
                                "请重发一条验证码验证, 若仍被系统隐藏请重启手机后生效"
                            }
                        )
                    )
                }
            }
        }
    }

    fun dismissNotificationRedactionAlert() {
        container?.relayEngine?.clearNotificationRedactionAlert()
    }

    fun setOemAutostartConfirmed(confirmed: Boolean) {
        container?.credentialStore?.updatePreferences { it.copy(oemAutostartConfirmed = confirmed) }
    }

    fun setOemPowerUnrestrictedConfirmed(confirmed: Boolean) {
        container?.credentialStore?.updatePreferences { it.copy(oemPowerUnrestrictedConfirmed = confirmed) }
    }

    fun setRecentsLockConfirmed(confirmed: Boolean) {
        container?.credentialStore?.updatePreferences { it.copy(recentsLockConfirmed = confirmed) }
    }

    fun showInfoNotice(message: String) {
        _uiState.update { it.copy(notice = InlineNotice(BannerTone.INFO, message)) }
    }

    fun setDeviceName(name: String) {
        val c = container ?: return
        val clean = name.trim().take(48).ifEmpty { AppPreferences.defaultDeviceName() }
        c.credentialStore.updatePreferences { it.copy(deviceName = clean) }
        deviceNameSyncJob?.cancel()
        deviceNameSyncJob = viewModelScope.launch {
            delay(800L)
            val prefs = c.credentialStore.preferences.value
            if (c.credentialStore.credentials.value != null) {
                val st = if (prefs.monitoringEnabled && Fy1OtpApp.hasAnyActiveCapturePermission(appContext, prefs)) {
                    "online"
                } else {
                    "paused"
                }
                c.reportDevicePresence(st)
            }
        }
    }

    fun openAccountSyncScanner(open: Boolean) {
        _uiState.update {
            it.copy(
                accountSyncScannerOpen = open,
                accountSyncPasteDialogOpen = if (open) false else it.accountSyncPasteDialogOpen,
            )
        }
    }

    fun openAccountSyncPasteDialog(open: Boolean) {
        _uiState.update {
            it.copy(
                accountSyncPasteDialogOpen = open,
                accountSyncScannerOpen = if (open) false else it.accountSyncScannerOpen,
            )
        }
    }

    fun claimAccountSyncFromQr(rawQrText: String) {
        val c = container ?: return
        if (c.localImapStore.keystoreError.value != null) {
            _uiState.update {
                it.copy(
                    accountSyncScannerOpen = false,
                    accountSyncPasteDialogOpen = false,
                    notice = InlineNotice(
                        BannerTone.ERROR,
                        "本地邮箱加密存储当前异常，已中止扫码导入以防覆盖原有配置",
                    ),
                )
            }
            return
        }

        val seq = accountSyncSeq.incrementAndGet()
        accountSyncJob?.cancel()
        accountSyncSourceBundle = null

        _uiState.update {
            it.copy(
                accountSyncScannerOpen = false,
                accountSyncPasteDialogOpen = false,
                accountSyncBusy = true,
                accountSyncPreview = null,
                accountSyncErrorNotice = null,
                notice = null,
            )
        }

        accountSyncJob = viewModelScope.launch {
            val prefs = c.credentialStore.preferences.value
            val preferredOrigin = c.credentialStore.credentials.value?.origin
            val outcome = c.apiClient.claimAccountSyncFromQrJson(
                rawQrJson = rawQrText,
                deviceId = prefs.deviceId,
                deviceName = prefs.deviceName,
                preferredOrigin = preferredOrigin,
            )
            if (accountSyncSeq.get() != seq) return@launch

            when (outcome) {
                is AccountSyncClaimOutcome.Success -> {
                    val liveAccounts = c.localImapStore.accounts.value
                    val planned = AccountSyncPlanner.plan(outcome.bundle.accounts, liveAccounts)
                    accountSyncSourceBundle = outcome.bundle
                    _uiState.update {
                        it.copy(
                            accountSyncBusy = false,
                            accountSyncPreview = planned,
                            accountSyncErrorNotice = null,
                            activeTab = NavTab.EMAIL,
                        )
                    }
                }

                is AccountSyncClaimOutcome.UncertainTimeout -> {
                    _uiState.update {
                        it.copy(
                            accountSyncBusy = false,
                            notice = InlineNotice(BannerTone.WARN, outcome.message),
                        )
                    }
                }

                is AccountSyncClaimOutcome.Rejected -> {
                    _uiState.update {
                        it.copy(
                            accountSyncBusy = false,
                            notice = InlineNotice(BannerTone.ERROR, outcome.message),
                        )
                    }
                }
            }
        }
    }

    fun setAccountSyncEntryDecision(
        index: Int,
        decision: AccountSyncDecision,
        targetId: String?,
    ) {
        _uiState.update { prev ->
            val current = prev.accountSyncPreview ?: return@update prev
            val updated = current.map { entry ->
                if (entry.index != index) {
                    entry
                } else {
                    val resolvedTargetId = when (decision) {
                        AccountSyncDecision.OVERWRITE_EXISTING -> targetId ?: entry.selectedTargetId
                        AccountSyncDecision.SKIP -> entry.selectedTargetId
                        AccountSyncDecision.IMPORT_NEW -> null
                    }
                    entry.copy(
                        decision = decision,
                        selectedTargetId = resolvedTargetId,
                    )
                }
            }
            prev.copy(accountSyncPreview = updated, accountSyncErrorNotice = null)
        }
    }

    fun applyAccountSyncBatchConflicts(overwriteAll: Boolean) {
        _uiState.update { prev ->
            val current = prev.accountSyncPreview ?: return@update prev
            prev.copy(
                accountSyncPreview = AccountSyncPlanner.applyBatchConflictPolicy(current, overwriteAll),
                accountSyncErrorNotice = null,
            )
        }
    }

    fun confirmAccountSyncImport() {
        val c = container ?: return
        val entries = _uiState.value.accountSyncPreview ?: return
        val ops = AccountSyncPlanner.buildCommitOperations(entries).getOrElse { err ->
            _uiState.update {
                it.copy(
                    accountSyncErrorNotice = InlineNotice(
                        BannerTone.ERROR,
                        err.message ?: "请检查冲突项选择",
                    )
                )
            }
            return
        }
        if (ops.isEmpty()) {
            _uiState.update {
                it.copy(accountSyncErrorNotice = InlineNotice(BannerTone.WARN, "请至少选择 1 个要导入或覆盖的邮箱"))
            }
            return
        }

        when (val res = c.localImapStore.importSyncedAccounts(ops)) {
            is AccountSyncCommitResult.Committed -> {
                accountSyncSourceBundle = null
                Fy1OtpApp.syncMonitoringRuntime(appContext)
                val parts = mutableListOf<String>()
                if (res.addedCount > 0) parts.add("新增 ${res.addedCount} 个")
                if (res.updatedCount > 0) parts.add("覆盖更新 ${res.updatedCount} 个")
                val tail = buildString {
                    if (res.preservedOAuthCount > 0) {
                        append("（已保留 ${res.preservedOAuthCount} 个手机端微软授权）")
                    }
                    if (res.pendingOAuthCount > 0) {
                        append("，另有 ${res.pendingOAuthCount} 个微软邮箱请点「去设备码授权」后自动启用")
                    }
                }
                _uiState.update {
                    it.copy(
                        accountSyncPreview = null,
                        accountSyncErrorNotice = null,
                        notice = InlineNotice(
                            BannerTone.SUCCESS,
                            "同步导入完成：${parts.joinToString("、")}$tail",
                        ),
                    )
                }
            }

            is AccountSyncCommitResult.StalePreview -> {
                val bundle = accountSyncSourceBundle
                val replanned = bundle?.let {
                    AccountSyncPlanner.plan(it.accounts, c.localImapStore.accounts.value)
                }
                _uiState.update {
                    it.copy(
                        accountSyncPreview = replanned ?: it.accountSyncPreview,
                        accountSyncErrorNotice = InlineNotice(BannerTone.WARN, res.message),
                    )
                }
            }

            is AccountSyncCommitResult.KeystoreUnavailable -> {
                _uiState.update {
                    it.copy(accountSyncErrorNotice = InlineNotice(BannerTone.ERROR, res.message))
                }
            }

            is AccountSyncCommitResult.InvalidBatch -> {
                _uiState.update {
                    it.copy(accountSyncErrorNotice = InlineNotice(BannerTone.ERROR, res.message))
                }
            }

            is AccountSyncCommitResult.PersistFailed -> {
                _uiState.update {
                    it.copy(accountSyncErrorNotice = InlineNotice(BannerTone.ERROR, res.message))
                }
            }
        }
    }

    fun dismissAccountSyncImport() {
        accountSyncSeq.incrementAndGet()
        accountSyncJob?.cancel()
        accountSyncJob = null
        accountSyncSourceBundle = null
        _uiState.update {
            it.copy(
                accountSyncBusy = false,
                accountSyncPreview = null,
                accountSyncErrorNotice = null,
            )
        }
    }

    private fun verifyCurrentServerSilently() {
        val c = container ?: return
        val cred = c.credentialStore.credentials.value ?: return
        val endpoint = (EndpointPolicy.validate(cred.origin) as? EndpointValidationResult.Valid)?.endpoint ?: return
        viewModelScope.launch {
            c.apiClient.verifyAuthAndFetchTtl(endpoint, cred.tokenForOrigin(endpoint.origin))
                .onSuccess { ttl ->
                    c.credentialStore.updateServerOtpTtl(endpoint.origin, ttl)
                }
        }
    }
}
