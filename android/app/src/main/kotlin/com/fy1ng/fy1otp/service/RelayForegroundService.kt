package com.fy1ng.fy1otp.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.fy1ng.fy1otp.Fy1OtpApp
import com.fy1ng.fy1otp.MainActivity
import com.fy1ng.fy1otp.R
import com.fy1ng.fy1otp.core.ConnectionHealthState
import com.fy1ng.fy1otp.core.RelayRuntimeState
import com.fy1ng.fy1otp.core.RuntimeLifecyclePolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class ForegroundNotificationContent(
    val title: String,
    val body: String?,
)

/**
 * Formats the persistent foreground notification using the minimalist quiet style:
 * - Healthy/idle runtime shows only a clean single-line title (no status summary, no IP/port, no OTP).
 * - Secondary body text appears only for genuine actionable faults (retrying queue, auth error, keystore lock, FGS restriction).
 */
internal fun formatForegroundNotificationContent(
    state: RelayRuntimeState?,
): ForegroundNotificationContent {
    if (state == null) {
        return ForegroundNotificationContent(
            title = "Fy1OTP 后台运行中",
            body = null,
        )
    }
    return when {
        state.health == ConnectionHealthState.KEYSTORE_LOCKED_OR_ERROR ->
            ForegroundNotificationContent(
                title = "Fy1OTP 监听受限",
                body = "系统密钥库需解锁或重新配对, 点击处理",
            )

        state.health == ConnectionHealthState.AUTH_ERROR ->
            ForegroundNotificationContent(
                title = "Fy1OTP 连接鉴权失效",
                body = "请打开应用重新配对或更新访问凭据",
            )

        state.health == ConnectionHealthState.DEGRADED_RETRYING || state.pendingQueueCount > 0 ->
            ForegroundNotificationContent(
                title = "Fy1OTP 等待网络重发",
                body = if (state.pendingQueueCount > 0) {
                    "待重试 ${state.pendingQueueCount} 条, 网络恢复后自动补发"
                } else {
                    "连接暂时中断, 网络恢复后自动补发"
                },
            )

        !state.fgsRestrictedNotice.isNullOrBlank() ->
            ForegroundNotificationContent(
                title = "Fy1OTP 后台运行受限",
                body = "点击打开应用恢复常驻保活",
            )

        else ->
            ForegroundNotificationContent(
                title = "Fy1OTP 后台运行中",
                body = null,
            )
    }
}

/**
 * Low-noise foreground keepalive service using Android 14/15/16 `remoteMessaging` type.
 * - Calls `startForeground()` synchronously on the first lines of `onStartCommand()` (zero blocking I/O).
 * - Stays alive whenever ANY enabled pillar needs keep-alive (SMS forwarding, reverse WS push,
 *   or standalone/active local direct IMAP) via [RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive].
 * - Deliberately does NOT stop itself in `onTaskRemoved()` because ColorOS 16 fires `onTaskRemoved()`
 *   when `setExcludeFromRecents(true)` hides the task card from Recents.
 * - Never places OTP codes or SMS text inside system notifications.
 */
class RelayForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateCollectorJob: Job? = null
    private var heartbeatJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel(this)

        // Always fulfill Android's 5-second startForeground() contract immediately using live in-memory state
        // (minimalist quiet style: clean single-line title when healthy, never exposing LAN IP/port or OTPs).
        val container = Fy1OtpApp.containerOrNull(this)
        val initialContent = formatForegroundNotificationContent(container?.relayEngine?.runtimeState?.value)

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildStatusNotification(initialContent),
                fgsType
            )
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (container == null) {
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_PAUSE_MONITORING) {
            container.pauseAllMonitoringFromNotification()
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }

        val prefs = container.credentialStore.preferences.value
        val hasValidServer = container.hasValidServerCredentials()
        val hasEnabledLocalImap = container.hasEnabledLocalImapAccounts()
        if (!RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(
                prefs = prefs,
                hasValidServerCred = hasValidServer,
                hasEnabledLocalImap = hasEnabledLocalImap,
            )
        ) {
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }

        // Idempotently start/reconcile reverse WS + local IMAP coexistence on boot or START_STICKY recovery.
        container.syncBackgroundRuntimes(startFgsIfNeeded = false)

        if (stateCollectorJob == null) {
            stateCollectorJob = serviceScope.launch {
                container.relayEngine.runtimeState
                    .map { formatForegroundNotificationContent(it) }
                    .distinctUntilChanged()
                    .collectLatest { content ->
                        val nm = getSystemService(NotificationManager::class.java)
                        nm?.notify(NOTIFICATION_ID, buildStatusNotification(content))
                    }
            }
        } else {
            // Re-sync live status immediately on repeat startForegroundService() calls.
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(
                NOTIFICATION_ID,
                buildStatusNotification(
                    formatForegroundNotificationContent(container.relayEngine.runtimeState.value)
                )
            )
        }

        if (heartbeatJob?.isActive != true) {
            heartbeatJob = serviceScope.launch(Dispatchers.IO) {
                while (isActive) {
                    val curPrefs = container.credentialStore.preferences.value
                    val curCred = container.credentialStore.credentials.value
                    val curValid = curCred != null && container.credentialStore.keystoreError.value == null
                    if (RuntimeLifecyclePolicy.shouldSendSmsHeartbeat(curPrefs, curValid) && curCred != null) {
                        container.apiClient.sendDeviceHeartbeat(
                            credentials = curCred,
                            deviceId = curPrefs.deviceId,
                            deviceName = curPrefs.deviceName,
                            status = "online",
                        )
                    }
                    delay(HEARTBEAT_INTERVAL_MS)
                }
            }
        }

        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val container = Fy1OtpApp.containerOrNull(this)
        container?.relayEngine?.setForegroundServiceRestrictionNotice(
            "系统已回收后台常驻服务配额, 打开应用即可重新激活保活"
        )
        stopForegroundAndSelf()
    }

    override fun onDestroy() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        stateCollectorJob?.cancel()
        stateCollectorJob = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun stopForegroundAndSelf() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun buildStatusNotification(content: ForegroundNotificationContent): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseIntent = Intent(this, RelayForegroundService::class.java).apply {
            action = ACTION_PAUSE_MONITORING
        }
        val pausePending = PendingIntent.getService(
            this,
            101,
            pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_fy1otp)
            .setContentTitle(content.title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPending)
            .addAction(0, "暂停监听", pausePending)
        if (!content.body.isNullOrBlank()) {
            builder.setContentText(content.body)
        }
        return builder.build()
    }

    companion object {
        const val CHANNEL_ID = "fy1otp_relay_fgs"
        const val NOTIFICATION_ID = 18492
        const val ACTION_PAUSE_MONITORING = "com.fy1ng.fy1otp.action.PAUSE_MONITORING"
        const val HEARTBEAT_INTERVAL_MS = 45_000L

        fun ensureNotificationChannel(context: Context) {
            val nm = context.applicationContext.getSystemService(NotificationManager::class.java) ?: return
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "验证码实时转发常驻状态",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持 Fy1OTP 在后台实时运行 (静音无打扰)"
                setShowBadge(false)
                enableVibration(false)
                enableLights(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)
        }
    }
}
