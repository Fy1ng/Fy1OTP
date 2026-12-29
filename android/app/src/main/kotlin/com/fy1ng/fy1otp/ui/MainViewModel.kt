package com.fy1ng.fy1otp.ui

import android.app.Application
import android.content.Context
import android.os.PowerManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.fy1ng.fy1otp.AppContainer
import com.fy1ng.fy1otp.Fy1OtpApp
import com.fy1ng.fy1otp.core.AppPreferences
import com.fy1ng.fy1otp.core.ClaimOutcome
import com.fy1ng.fy1otp.core.DiscoveredLanServer
import com.fy1ng.fy1otp.core.EndpointPolicy
import com.fy1ng.fy1otp.core.EndpointValidationResult
import com.fy1ng.fy1otp.core.IngestOutcome
import com.fy1ng.fy1otp.core.LanDiscoveryVia
import com.fy1ng.fy1otp.core.OtpExtractor
import com.fy1ng.fy1otp.core.PairedServerCredentials
import com.fy1ng.fy1otp.core.RelayActivityItem
import com.fy1ng.fy1otp.core.RelayRuntimeState
import com.fy1ng.fy1otp.core.RomGuide
import com.fy1ng.fy1otp.core.RomTroubleshootingGuide
import com.fy1ng.fy1otp.core.SmsIngestRequest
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
    val permissions: SystemPermissionSnapshot = SystemPermissionSnapshot(),
    val romGuide: RomTroubleshootingGuide = RomGuide.detectForCurrentDevice(),
    val notice: InlineNotice? = null,
    val qrScannerOpen: Boolean = false,
    val pastePairDialogOpen: Boolean = false,
    val unpairConfirmOpen: Boolean = false,
    val pairingBusy: Boolean = false,
    val testConnectionBusy: Boolean = false,
    val simulatePushBusy: Boolean = false,
    val lanScanBusy: Boolean = false,
    val lanDiscovered: List<DiscoveredLanServer> = emptyList(),
    val lanScanHint: String = "",
    val draft: DraftConnectionState = DraftConnectionState(),
    val manualSaveBusy: Boolean = false,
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
    private var autoLanScannedOnce = false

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

            val prefs = container.credentialStore.preferences.value
            if (prefs.monitoringEnabled && initialCred != null && Fy1OtpApp.hasAnyActiveCapturePermission(appContext, prefs)) {
                Fy1OtpApp.syncMonitoringRuntime(appContext, wantActive = true)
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
        _uiState.update { it.copy(permissions = snap) }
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
            if (prefs.monitoringEnabled && cred != null && Fy1OtpApp.hasAnyActiveCapturePermission(appContext, prefs)) {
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
            Fy1OtpApp.syncMonitoringRuntime(appContext, wantActive = true)
            c.reportDevicePresence("online")
            verifyCurrentServerSilently()
        } else {
            c.credentialStore.updatePreferences { it.copy(monitoringEnabled = false) }
            Fy1OtpApp.syncMonitoringRuntime(appContext, wantActive = false)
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
                Fy1OtpApp.syncMonitoringRuntime(appContext, wantActive = true)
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
                            Fy1OtpApp.syncMonitoringRuntime(appContext, wantActive = true)
                            c.reportDevicePresence("online", explicitCredentials = outcome.credentials)
                        } else {
                            c.relayEngine.refreshBaselineState()
                            c.reportDevicePresence("paused", explicitCredentials = outcome.credentials)
                        }

                        _uiState.update {
                            it.copy(
                                pairingBusy = false,
                                activeTab = NavTab.STATUS,
                                draft = DraftConnectionState(url = outcome.credentials.origin),
                                notice = InlineNotice(
                                    BannerTone.SUCCESS,
                                    if (captureReady) {
                                        "配对成功 (${outcome.credentials.origin}, ${outcome.latencyMs}ms), 短信实时转发已开启"
                                    } else {
                                        "已成功配对 ${outcome.credentials.origin}, 请继续授予短信接收权限以启动监听"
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
                    Fy1OtpApp.syncMonitoringRuntime(appContext, wantActive = true)
                    c.reportDevicePresence("online", explicitCredentials = newCred)
                } else {
                    c.relayEngine.refreshBaselineState()
                    c.reportDevicePresence("paused", explicitCredentials = newCred)
                }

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
                Fy1OtpApp.syncMonitoringRuntime(appContext, wantActive = false)
                c.relayEngine.cancelAndPurgeQueue()
                c.credentialStore.clearPairedServer()
                c.relayEngine.refreshBaselineState()
                if (previousCred != null) {
                    c.reportDevicePresence("unpaired", explicitCredentials = previousCred)
                }
                _uiState.update {
                    it.copy(
                        draft = DraftConnectionState(),
                        notice = InlineNotice(BannerTone.INFO, "已解除服务端绑定并清空内存队列与本地加密凭据"),
                    )
                }
            }
        }
    }

    fun clearRecentActivity() {
        container?.relayEngine?.clearActivityHistory()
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

    fun setAutoStartOnBoot(enabled: Boolean) {
        container?.credentialStore?.updatePreferences { it.copy(autoStartOnBoot = enabled) }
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
                Fy1OtpApp.syncMonitoringRuntime(appContext, wantActive = false)
            }
            return
        }
        if (hasAccess) {
            SmsNotificationListenerService.requestRebindSafely(appContext)
            if (c.credentialStore.credentials.value != null && next.monitoringEnabled) {
                Fy1OtpApp.syncMonitoringRuntime(appContext, wantActive = true)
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
