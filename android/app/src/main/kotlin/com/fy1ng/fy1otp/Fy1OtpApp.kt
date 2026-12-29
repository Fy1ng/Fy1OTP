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
import android.os.UserManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.fy1ng.fy1otp.core.AndroidFileStorageBackend
import com.fy1ng.fy1otp.core.AndroidLanNetworkProvider
import com.fy1ng.fy1otp.core.AppPreferences
import com.fy1ng.fy1otp.core.CredentialStore
import com.fy1ng.fy1otp.core.Fy1OtpApiClient
import com.fy1ng.fy1otp.core.LanDiscoveryScanner
import com.fy1ng.fy1otp.core.OtpRelayEngine
import com.fy1ng.fy1otp.core.PairedServerCredentials
import com.fy1ng.fy1otp.service.RelayForegroundService
import com.fy1ng.fy1otp.service.SmsBroadcastReceiver
import com.fy1ng.fy1otp.service.SmsNotificationListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

class AppContainer(appContext: Context) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val networkProvider = AndroidLanNetworkProvider(appContext)
    val apiClient = Fy1OtpApiClient(networkProvider = networkProvider)
    val lanScanner = LanDiscoveryScanner(apiClient, networkProvider)
    val credentialStore = CredentialStore(
        backend = AndroidFileStorageBackend(appContext),
    )
    val relayEngine = OtpRelayEngine(
        credentialStore = credentialStore,
        apiClient = apiClient,
        isUserUnlockedProvider = { Fy1OtpApp.isUserUnlocked(appContext) },
        externalScope = appScope,
    )
    private val lastOnlineHeartbeatMs = AtomicLong(0L)

    init {
        registerConnectivityFlush(appContext)
    }

    fun reportDevicePresence(
        status: String,
        explicitCredentials: PairedServerCredentials? = null,
        throttleMs: Long = 0L,
    ) {
        val cred = explicitCredentials ?: credentialStore.credentials.value ?: return
        val prefs = credentialStore.preferences.value
        if (prefs.deviceId.isBlank()) return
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

    private fun registerConnectivityFlush(context: Context) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        // Watch all physical & VPN network transitions (including pure offline LAN Wi-Fi without WAN Internet)
        // so stale pooled sockets are evicted immediately and queued SMS OTPs flush as soon as LAN comes up.
        val req = NetworkRequest.Builder().build()
        try {
            cm.registerNetworkCallback(
                req,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        apiClient.evictAllConnections()
                        appScope.launch {
                            relayEngine.onNetworkAvailable()
                        }
                        val prefs = credentialStore.preferences.value
                        if (prefs.monitoringEnabled && credentialStore.credentials.value != null) {
                            reportDevicePresence("online", throttleMs = 5_000L)
                        }
                    }

                    override fun onLost(network: Network) {
                        apiClient.evictAllConnections()
                    }
                }
            )
        } catch (_: Exception) {
            // Ignore if restricted on stripped ROMs; timer retry loop still runs.
        }
    }
}

class Fy1OtpApp : Application() {

    private val lock = Any()
    @Volatile
    private var containerInstance: AppContainer? = null

    override fun onCreate() {
        super.onCreate()
        if (isUserUnlocked(this)) {
            val c = getOrInitContainer()
            if (c != null) {
                syncReceiverComponentState(this, enabled = c.credentialStore.preferences.value.monitoringEnabled)
            }
        }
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
         * Synchronizes static receiver state and ForegroundService lifecycle safely without crashing
         * if Android 12+ background start restrictions block FGS launch.
         */
        fun syncMonitoringRuntime(context: Context, wantActive: Boolean) {
            val appCtx = context.applicationContext
            val container = containerOrNull(appCtx)
            val prefs = container?.credentialStore?.preferences?.value
            syncReceiverComponentState(appCtx, enabled = wantActive && hasReceiveSmsPermission(appCtx))

            if (!wantActive) {
                try {
                    appCtx.stopService(Intent(appCtx, RelayForegroundService::class.java))
                } catch (_: Exception) {
                }
                container?.relayEngine?.setForegroundServiceRestrictionNotice(null)
                container?.relayEngine?.refreshBaselineState()
                return
            }

            if (container == null || container.credentialStore.credentials.value == null) {
                return
            }

            // Re-sync NotificationListenerService binding if opt-in fallback is enabled & authorized.
            if (prefs?.notificationFallbackEnabled == true && hasNotificationListenerAccess(appCtx)) {
                SmsNotificationListenerService.requestRebindSafely(appCtx)
            }

            val intent = Intent(appCtx, RelayForegroundService::class.java)
            try {
                ContextCompat.startForegroundService(appCtx, intent)
                container.relayEngine.setForegroundServiceRestrictionNotice(null)
            } catch (e: Exception) {
                val isBgBlocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is ForegroundServiceStartNotAllowedException
                val msg = if (isBgBlocked) {
                    "系统限制了后台拉起常驻服务, 广播监听仍生效; 打开应用界面即可恢复常驻通知保活"
                } else {
                    "常驻保活服务启动受限, 请检查通知与后台运行权限"
                }
                container.relayEngine.setForegroundServiceRestrictionNotice(msg)
            }
            container.relayEngine.refreshBaselineState()
        }
    }
}
