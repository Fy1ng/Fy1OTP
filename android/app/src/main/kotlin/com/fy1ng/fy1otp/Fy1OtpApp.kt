package com.fy1ng.fy1otp

import android.Manifest
import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.fy1ng.fy1otp.alerts.CopyOtpExecutor
import com.fy1ng.fy1otp.alerts.OtpAlertActionBridge
import com.fy1ng.fy1otp.alerts.OtpAlertActionDelegate
import com.fy1ng.fy1otp.alerts.OtpAlertActionDelegateProvider
import com.fy1ng.fy1otp.alerts.OtpAlertDispatcher
import com.fy1ng.fy1otp.alerts.OtpAlertSettings
import com.fy1ng.fy1otp.core.AndroidFileStorageBackend
import com.fy1ng.fy1otp.core.AndroidLanNetworkProvider
import com.fy1ng.fy1otp.core.AppPreferences
import com.fy1ng.fy1otp.core.CredentialStore
import com.fy1ng.fy1otp.core.Fy1OtpApiClient
import com.fy1ng.fy1otp.core.IncomingOtp
import com.fy1ng.fy1otp.core.IncomingOtpAlertListener
import com.fy1ng.fy1otp.core.IncomingOtpHub
import com.fy1ng.fy1otp.core.IncomingOtpSource
import com.fy1ng.fy1otp.core.LanDiscoveryScanner
import com.fy1ng.fy1otp.core.LocalImapCoexistenceMode
import com.fy1ng.fy1otp.core.LocalImapMailRef
import com.fy1ng.fy1otp.core.OtpRelayEngine
import com.fy1ng.fy1otp.core.PairedServerCredentials
import com.fy1ng.fy1otp.core.RuntimeLifecyclePolicy
import com.fy1ng.fy1otp.core.ServerOtpSyncClient
import com.fy1ng.fy1otp.imap.AndroidLocalImapFileBackend
import com.fy1ng.fy1otp.imap.LocalImapAccountStore
import com.fy1ng.fy1otp.imap.LocalImapCoexistenceController
import com.fy1ng.fy1otp.imap.LocalImapManager
import com.fy1ng.fy1otp.imap.MicrosoftOAuthClient
import com.fy1ng.fy1otp.service.RelayForegroundService
import com.fy1ng.fy1otp.service.SmsBroadcastReceiver
import com.fy1ng.fy1otp.service.SmsNotificationListenerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

internal suspend fun markOtpReadAndAwait(
    otpId: String,
    incomingOtpHub: IncomingOtpHub,
    syncRemote: Boolean,
    markServerUsed: suspend (String) -> Unit,
    enqueueLocalImapMarkRead: (LocalImapMailRef) -> Unit,
) {
    val cleanId = otpId.trim()
    if (cleanId.isEmpty()) return
    val existing = incomingOtpHub.getActive(cleanId)
    incomingOtpHub.markUsedAndDismiss(cleanId, syncRemote = false)
    if (!syncRemote) return

    when {
        existing?.source == IncomingOtpSource.LOCAL_IMAP -> {
            existing.localImapRef?.let { ref ->
                runCatching { enqueueLocalImapMarkRead(ref) }
            }
        }
        existing?.source == IncomingOtpSource.SERVER_WS ||
            (existing == null && !cleanId.startsWith("imap:")) -> {
            runCatching { markServerUsed(cleanId) }
        }
    }
}

internal class ActiveNetworkChangeTracker<T>(
    initialActive: T?,
    initialActiveIsVpn: Boolean = false,
) {
    private val lock = Any()
    private var lastActive: T? = initialActive
    private val activeVpnNetworks = LinkedHashSet<T>().apply {
        if (initialActiveIsVpn && initialActive != null) {
            add(initialActive)
        }
    }

    fun onAvailable(network: T, currentActive: T?, isVpn: Boolean): Boolean = synchronized(lock) {
        val addedNewVpn = if (isVpn) activeVpnNetworks.add(network) else false
        val activeChanged = currentActive != null && currentActive != lastActive
        if (activeChanged) {
            lastActive = currentActive
        }
        addedNewVpn || activeChanged
    }

    fun onLost(network: T, currentActive: T?): Boolean = synchronized(lock) {
        val removedVpn = activeVpnNetworks.remove(network)
        val lostWasActive = lastActive != null && network == lastActive
        val activeChanged = currentActive != lastActive
        if (lostWasActive || activeChanged) {
            lastActive = currentActive
        }
        removedVpn || lostWasActive || activeChanged
    }
}

class AppContainer(context: Context) {
    private val appContext: Context = context.applicationContext
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val networkProvider = AndroidLanNetworkProvider(appContext)
    val apiClient = Fy1OtpApiClient(networkProvider = networkProvider)
    val lanScanner = LanDiscoveryScanner(apiClient, networkProvider)
    val credentialStore = CredentialStore(
        backend = AndroidFileStorageBackend(appContext),
    )

    val incomingOtpHub = IncomingOtpHub(scope = appScope)
    val localImapStore = LocalImapAccountStore(
        backend = AndroidLocalImapFileBackend(appContext),
    )
    val microsoftOAuthClient = MicrosoftOAuthClient()
    val alertDispatcher = OtpAlertDispatcher(appContext)

    val relayEngine = OtpRelayEngine(
        credentialStore = credentialStore,
        apiClient = apiClient,
        isUserUnlockedProvider = { Fy1OtpApp.isUserUnlocked(appContext) },
        externalScope = appScope,
        onLocalSmsCodeCaptured = { code ->
            incomingOtpHub.recordLocalSmsSent(code)
        },
    )

    val serverSyncClient = ServerOtpSyncClient(
        credentialStore = credentialStore,
        apiClient = apiClient,
        incomingOtpHub = incomingOtpHub,
        appScope = appScope,
        hasSmsCapturePermissionProvider = {
            Fy1OtpApp.hasAnyActiveCapturePermission(appContext, credentialStore.preferences.value)
        },
    )

    val localImapManager = LocalImapManager(
        accountStore = localImapStore,
        onOtpExtracted = { otp -> incomingOtpHub.onLocalImapOtp(otp) },
        scope = appScope,
        oauthClient = microsoftOAuthClient,
        startPaused = true,
    )

    private val coexistenceModeFlow: StateFlow<LocalImapCoexistenceMode> =
        credentialStore.preferences
            .map { it.localImapCoexistenceMode }
            .stateIn(
                scope = appScope,
                started = SharingStarted.Eagerly,
                initialValue = credentialStore.preferences.value.localImapCoexistenceMode,
            )

    private val hasPairedServerFlow: StateFlow<Boolean> =
        combine(
            credentialStore.preferences,
            credentialStore.credentials,
            credentialStore.keystoreError,
        ) { prefs, cred, err ->
            RuntimeLifecyclePolicy.shouldRunReverseWs(prefs, cred != null && err == null)
        }.stateIn(
            scope = appScope,
            started = SharingStarted.Eagerly,
            initialValue = RuntimeLifecyclePolicy.shouldRunReverseWs(
                credentialStore.preferences.value,
                credentialStore.credentials.value != null &&
                    credentialStore.keystoreError.value == null,
            ),
        )

    private val hasEnabledLocalImapFlow: StateFlow<Boolean> =
        localImapStore.accounts
            .map { list -> list.any { it.enabled } }
            .stateIn(
                scope = appScope,
                started = SharingStarted.Eagerly,
                initialValue = localImapStore.accounts.value.any { it.enabled },
            )

    val coexistenceController = LocalImapCoexistenceController(
        localImapManager = localImapManager,
        coexistenceModeFlow = coexistenceModeFlow,
        hasPairedServerFlow = hasPairedServerFlow,
        serverConnectionStateFlow = serverSyncClient.connectionState,
        serverDisconnectedSinceElapsedMsFlow = serverSyncClient.disconnectedSinceElapsedMs,
        probeServerReachable = { serverSyncClient.probeServerReachable() },
        scope = appScope,
        hasEnabledLocalImapFlow = hasEnabledLocalImapFlow,
        autoStart = false,
    )

    @Volatile
    private var backgroundRuntimesActive: Boolean = false

    val alertActionDelegate: OtpAlertActionDelegate = object : OtpAlertActionDelegate {
        override fun resolveOtpCode(otpId: String): String? {
            return incomingOtpHub.getActive(otpId)?.code
        }

        override suspend fun recoverOtpCodeFromServer(otpId: String): String? {
            val cred = credentialStore.credentials.value ?: return null
            if (credentialStore.keystoreError.value != null) return null
            val active = withTimeoutOrNull(CopyOtpExecutor.DEFAULT_RECOVERY_TIMEOUT_MS) {
                apiClient.fetchActiveOtps(cred).getOrNull()
            } ?: return null
            return active.firstOrNull {
                it.id == otpId && it.usedAt == null && it.code.isNotBlank()
            }?.code
        }

        override suspend fun onOtpCopied(otpId: String) {
            handleOtpCopiedAndAwait(otpId)
        }

        override suspend fun onOtpMarkedRead(otpId: String) {
            handleOtpMarkedReadAndAwait(otpId)
        }

        override fun onOtpDismissedLocally(otpId: String) {
            incomingOtpHub.dismissLocally(otpId)
            alertDispatcher.dismiss(otpId)
        }
    }

    private val lastOnlineHeartbeatMs = AtomicLong(0L)
    private val lastWakeTickElapsedMs = AtomicLong(0L)

    init {
        incomingOtpHub.addListener(object : IncomingOtpAlertListener {
            override fun onAlertCandidate(otp: IncomingOtp) {
                val settings = OtpAlertSettings.fromPreferences(credentialStore.preferences.value)
                alertDispatcher.dispatch(otp = otp, settings = settings)
            }

            override fun onDismissOtpAlert(otpId: String) {
                alertDispatcher.dismiss(otpId)
            }

            override fun onOtpRemoved(otpId: String) {
                alertDispatcher.dismiss(otpId)
            }
        })
        OtpAlertActionBridge.register(alertActionDelegate)
        registerConnectivityFlush(appContext)
    }

    fun hasValidServerCredentials(): Boolean {
        return credentialStore.credentials.value != null &&
            credentialStore.keystoreError.value == null
    }

    fun hasEnabledLocalImapAccounts(): Boolean {
        return localImapStore.accounts.value.any { it.enabled }
    }

    suspend fun handleOtpCopiedAndAwait(otpId: String) {
        val prefs = credentialStore.preferences.value
        if (prefs.copyAutoMarksRead) {
            handleOtpMarkedReadAndAwait(otpId)
        } else {
            incomingOtpHub.dismissLocally(otpId)
            alertDispatcher.dismiss(otpId)
        }
    }

    suspend fun handleOtpMarkedReadAndAwait(otpId: String) {
        val validCred = credentialStore.credentials.value?.takeIf {
            credentialStore.keystoreError.value == null
        }
        markOtpReadAndAwait(
            otpId = otpId,
            incomingOtpHub = incomingOtpHub,
            syncRemote = true,
            markServerUsed = { id ->
                if (validCred != null) {
                    apiClient.markOtpUsed(validCred, id)
                }
            },
            enqueueLocalImapMarkRead = { ref ->
                localImapManager.enqueueMarkRead(ref)
            },
        )
    }

    fun handleOtpCopied(otpId: String) {
        appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            handleOtpCopiedAndAwait(otpId)
        }
    }

    fun handleOtpMarkedRead(otpId: String) {
        appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            handleOtpMarkedReadAndAwait(otpId)
        }
    }

    /**
     * Synchronizes SMS receiver component state, reverse WebSocket push, local IMAP coexistence,
     * and ForegroundService keep-alive according to [RuntimeLifecyclePolicy].
     */
    fun syncBackgroundRuntimes(startFgsIfNeeded: Boolean = true) {
        val prefs = credentialStore.preferences.value
        val hasValidServer = hasValidServerCredentials()
        val hasEnabledLocalImap = hasEnabledLocalImapAccounts()

        val smsReceiverEnabled = hasValidServer &&
            prefs.monitoringEnabled &&
            Fy1OtpApp.hasReceiveSmsPermission(appContext)
        Fy1OtpApp.syncReceiverComponentState(appContext, enabled = smsReceiverEnabled)

        val shouldKeepFgs = RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(
            prefs = prefs,
            hasValidServerCred = hasValidServer,
            hasEnabledLocalImap = hasEnabledLocalImap,
        )

        if (!shouldKeepFgs) {
            backgroundRuntimesActive = false
            coexistenceController.stop()
            localImapManager.setPausedByServer(true)
            serverSyncClient.syncDesiredState()
            try {
                appContext.stopService(Intent(appContext, RelayForegroundService::class.java))
            } catch (_: Exception) {
            }
            relayEngine.setForegroundServiceRestrictionNotice(null)
            relayEngine.refreshBaselineState()
            return
        }

        backgroundRuntimesActive = true

        if (RuntimeLifecyclePolicy.shouldRunReverseWs(prefs, hasValidServer)) {
            serverSyncClient.start()
        } else {
            serverSyncClient.syncDesiredState()
        }

        coexistenceController.start()
        appScope.launch {
            coexistenceController.evaluateNow()
        }

        if (hasValidServer &&
            prefs.monitoringEnabled &&
            prefs.notificationFallbackEnabled &&
            Fy1OtpApp.hasNotificationListenerAccess(appContext)
        ) {
            SmsNotificationListenerService.requestRebindSafely(appContext)
        }

        if (startFgsIfNeeded) {
            val intent = Intent(appContext, RelayForegroundService::class.java)
            try {
                ContextCompat.startForegroundService(appContext, intent)
                relayEngine.setForegroundServiceRestrictionNotice(null)
            } catch (e: Exception) {
                val isBgBlocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is ForegroundServiceStartNotAllowedException
                val msg = if (isBgBlocked) {
                    "系统限制了后台拉起常驻服务, 打开应用界面即可恢复常驻通知保活"
                } else {
                    "常驻保活服务启动受限, 请检查通知与后台运行权限"
                }
                relayEngine.setForegroundServiceRestrictionNotice(msg)
            }
        }
        relayEngine.refreshBaselineState()
    }

    /**
     * Triggered from the persistent foreground notification's "暂停监听" action:
     * pauses SMS monitoring, reverse WS push, and temporarily disables active local IMAP accounts
     * WITHOUT deleting any saved server credentials or IMAP account configs.
     */
    fun pauseAllMonitoringFromNotification() {
        backgroundRuntimesActive = false
        val hadServer = hasValidServerCredentials()
        credentialStore.updatePreferences {
            it.copy(
                monitoringEnabled = false,
                reversePushEnabled = false,
            )
        }
        Fy1OtpApp.syncReceiverComponentState(appContext, enabled = false)
        if (hadServer) {
            reportDevicePresence("paused")
        }
        coexistenceController.stop()
        localImapManager.setPausedByServer(true)
        serverSyncClient.syncDesiredState()
        incomingOtpHub.clearServerOtps()

        val enabledImap = localImapStore.accounts.value.filter { it.enabled }
        for (acc in enabledImap) {
            localImapStore.updateAccount(acc.id) { it.copy(enabled = false) }
        }
        appScope.launch {
            relayEngine.cancelAndPurgeQueue()
            localImapManager.reconcileNow()
        }
        relayEngine.setForegroundServiceRestrictionNotice(null)
        relayEngine.refreshBaselineState()
    }

    fun reportDevicePresence(
        status: String,
        explicitCredentials: PairedServerCredentials? = null,
        throttleMs: Long = 0L,
    ) {
        val cred = explicitCredentials ?: credentialStore.credentials.value ?: return
        val prefs = credentialStore.preferences.value
        if (prefs.deviceId.isBlank()) return
        if (status == "online" && !Fy1OtpApp.hasAnyActiveCapturePermission(appContext, prefs)) {
            return
        }
        if (status == "online" && throttleMs > 0L) {
            val now = System.currentTimeMillis()
            val prev = lastOnlineHeartbeatMs.get()
            if (now - prev < throttleMs) return
            if (!lastOnlineHeartbeatMs.compareAndSet(prev, now)) return
        } else if (status == "online") {
            lastOnlineHeartbeatMs.set(System.currentTimeMillis())
        }
        appScope.launch {
            apiClient.sendDeviceHeartbeat(
                credentials = cred,
                deviceId = prefs.deviceId,
                deviceName = prefs.deviceName,
                status = status,
            )
        }
    }

    /**
     * Triggered synchronously under a short WakeLease when the device wakes (screen on, unlock,
     * Doze exit) or on an opt-in Tier 2 keepalive alarm tick.
     * Immediately verifies/reconnects reverse WS, refreshes SMS presence heartbeat, flushes
     * pending SMS retries, and wakes active standalone local IMAP workers.
     */
    suspend fun onDeviceWakeOrKeepaliveTick(reason: String) {
        if (!backgroundRuntimesActive) return
        // Coalesce bursty wake broadcasts (DOZE_EXIT + SCREEN_ON + USER_PRESENT within 200ms)
        // into one clean wake check while letting scheduled Tier 2 alarms run normally.
        val nowEl = SystemClock.elapsedRealtime()
        val prevEl = lastWakeTickElapsedMs.get()
        if (prevEl > 0L && nowEl - prevEl < 1_500L) return
        if (!lastWakeTickElapsedMs.compareAndSet(prevEl, nowEl)) return

        val prefs = credentialStore.preferences.value
        val hasValidServer = hasValidServerCredentials()
        val cred = credentialStore.credentials.value
        val smsPermissionActive = Fy1OtpApp.hasAnyActiveCapturePermission(appContext, prefs)

        // Execute recovery tasks concurrently so one slow/half-open network path never starves
        // the remaining recovery steps inside BroadcastReceiver's bounded goAsync() budget!
        coroutineScope {
            launch {
                try {
                    relayEngine.onNetworkAvailable()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
            if (hasValidServer && cred != null) {
                if (RuntimeLifecyclePolicy.shouldRunReverseWs(prefs, true)) {
                    launch {
                        try {
                            serverSyncClient.wakeAndVerifyConnection(reason)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }
                }
                if (RuntimeLifecyclePolicy.shouldSendSmsHeartbeat(prefs, true) && smsPermissionActive) {
                    launch {
                        try {
                            apiClient.sendDeviceHeartbeat(
                                credentials = cred,
                                deviceId = prefs.deviceId,
                                deviceName = prefs.deviceName,
                                status = "online",
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            if (coexistenceController.status.value.localImapActive) {
                launch {
                    try {
                        localImapManager.checkAllNow()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun registerConnectivityFlush(context: Context) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        // Watch physical & VPN/Tailscale transitions (including offline LAN Wi-Fi without WAN Internet)
        // by explicitly removing NET_CAPABILITY_NOT_VPN so VPN attach/detach events are delivered.
        val req = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val initialActive = runCatching { cm.activeNetwork }.getOrNull()
        val initialIsVpn = initialActive != null &&
            runCatching {
                cm.getNetworkCapabilities(initialActive)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }.getOrDefault(false)
        val networkTracker = ActiveNetworkChangeTracker(
            initialActive = initialActive,
            initialActiveIsVpn = initialIsVpn,
        )
        try {
            cm.registerNetworkCallback(
                req,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        apiClient.evictAllConnections()
                        appScope.launch {
                            relayEngine.onNetworkAvailable()
                        }
                        val currentActive = runCatching { cm.activeNetwork }.getOrNull()
                        val isVpn = runCatching {
                            cm.getNetworkCapabilities(network)
                                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                        }.getOrDefault(false)
                        val topologyChanged = networkTracker.onAvailable(
                            network = network,
                            currentActive = currentActive,
                            isVpn = isVpn,
                        )
                        if (backgroundRuntimesActive && topologyChanged) {
                            serverSyncClient.reconnectNow("network_change")
                            coexistenceController.onNetworkTopologyChanged()
                            val prefs = credentialStore.preferences.value
                            if (RuntimeLifecyclePolicy.shouldSendSmsHeartbeat(prefs, hasValidServerCredentials()) &&
                                Fy1OtpApp.hasAnyActiveCapturePermission(appContext, prefs)
                            ) {
                                reportDevicePresence("online", throttleMs = 5_000L)
                            }
                        }
                    }

                    override fun onLost(network: Network) {
                        apiClient.evictAllConnections()
                        val currentActive = runCatching { cm.activeNetwork }.getOrNull()
                        val topologyChanged = networkTracker.onLost(
                            network = network,
                            currentActive = currentActive,
                        )
                        if (backgroundRuntimesActive && topologyChanged) {
                            serverSyncClient.reconnectNow("network_change")
                            coexistenceController.onNetworkTopologyChanged()
                        }
                    }
                }
            )
        } catch (_: Exception) {
            // Ignore if restricted on stripped ROMs; timer retry loops still run.
        }
    }
}

class Fy1OtpApp : Application(), OtpAlertActionDelegateProvider {

    private val lock = Any()
    @Volatile
    private var containerInstance: AppContainer? = null

    override fun onCreate() {
        super.onCreate()
        if (isUserUnlocked(this)) {
            val c = getOrInitContainer()
            if (c != null) {
                val hasValidServer = c.hasValidServerCredentials()
                val prefs = c.credentialStore.preferences.value
                syncReceiverComponentState(
                    this,
                    enabled = hasValidServer && prefs.monitoringEnabled && hasReceiveSmsPermission(this),
                )
            }
        }
    }

    override fun provideOtpAlertActionDelegate(): OtpAlertActionDelegate? {
        return getOrInitContainer()?.alertActionDelegate
    }

    fun getOrInitContainer(): AppContainer? {
        if (!isUserUnlocked(this)) return null
        containerInstance?.let { return it }
        return synchronized(lock) {
            if (!isUserUnlocked(this)) return@synchronized null
            containerInstance ?: AppContainer(this).also { containerInstance = it }
        }
    }

    companion object {
        fun isUserUnlocked(context: Context): Boolean {
            val um = context.getSystemService(UserManager::class.java)
            return um?.isUserUnlocked ?: true
        }

        fun containerOrNull(context: Context): AppContainer? {
            val app = context.applicationContext as? Fy1OtpApp ?: return null
            return app.getOrInitContainer()
        }

        fun hasReceiveSmsPermission(context: Context): Boolean {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECEIVE_SMS
            ) == PackageManager.PERMISSION_GRANTED
        }

        fun hasNotificationPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }

        fun hasNotificationListenerAccess(context: Context): Boolean {
            val component = SmsNotificationListenerService.componentName(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                try {
                    val nm = context.getSystemService(NotificationManager::class.java)
                    if (nm != null) {
                        return nm.isNotificationListenerAccessGranted(component)
                    }
                } catch (_: Exception) {
                }
            }
            return try {
                val flat = Settings.Secure.getString(
                    context.contentResolver,
                    "enabled_notification_listeners"
                ).orEmpty()
                flat.split(':').any { token ->
                    ComponentName.unflattenFromString(token) == component
                }
            } catch (_: Exception) {
                false
            }
        }

        fun hasAnyActiveCapturePermission(context: Context, prefs: AppPreferences): Boolean {
            if (hasReceiveSmsPermission(context)) return true
            return prefs.notificationFallbackEnabled && hasNotificationListenerAccess(context)
        }

        fun syncReceiverComponentState(context: Context, enabled: Boolean) {
            try {
                val component = ComponentName(context, SmsBroadcastReceiver::class.java)
                val newState = if (enabled) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                } else {
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                }
                context.packageManager.setComponentEnabledSetting(
                    component,
                    newState,
                    PackageManager.DONT_KILL_APP
                )
            } catch (_: Exception) {
                // OtpRelayEngine enforces the unified software gate regardless.
            }
        }

        /**
         * Synchronizes SMS receiver component, reverse WebSocket push, local IMAP coexistence,
         * and ForegroundService lifecycle according to [RuntimeLifecyclePolicy].
         */
        fun syncMonitoringRuntime(context: Context) {
            val appCtx = context.applicationContext
            val container = containerOrNull(appCtx)
            if (container == null) {
                syncReceiverComponentState(appCtx, enabled = false)
                return
            }
            container.syncBackgroundRuntimes(startFgsIfNeeded = true)
        }
    }
}
