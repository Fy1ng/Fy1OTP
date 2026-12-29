package com.fy1ng.fy1otp.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.fy1ng.fy1otp.Fy1OtpApp
import com.fy1ng.fy1otp.MainActivity
import com.fy1ng.fy1otp.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Low-noise foreground keepalive service using Android 14/15/16 `remoteMessaging` type.
 * Calls startForeground() synchronously on the first lines of onStartCommand() (zero blocking I/O)
 * and never places OTP codes or SMS text inside system notifications.
 */
class RelayForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateCollectorJob: Job? = null
    private var heartbeatJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel()

        // Always fulfill Android's 5-second startForeground() contract immediately using live in-memory status
        // (never overwriting an already-ready notification with a stale "initializing" placeholder on repeat starts).
        val container = Fy1OtpApp.containerOrNull(this)
        val initialText = container?.relayEngine?.runtimeState?.value?.statusSummary
            ?.takeIf { it.isNotBlank() }
            ?: "短信验证码实时监听就绪"

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildStatusNotification(initialText),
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
            container.credentialStore.updatePreferences { it.copy(monitoringEnabled = false) }
            Fy1OtpApp.syncReceiverComponentState(this, enabled = false)
            container.reportDevicePresence("paused")
            container.appScope.launch {
                container.relayEngine.cancelAndPurgeQueue()
            }
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }

        val prefs = container.credentialStore.preferences.value
        val cred = container.credentialStore.credentials.value
        if (!prefs.monitoringEnabled || cred == null || container.credentialStore.keystoreError.value != null) {
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }

        if (stateCollectorJob == null) {
            stateCollectorJob = serviceScope.launch {
                container.relayEngine.runtimeState.collectLatest { state ->
                    val nm = getSystemService(NotificationManager::class.java)
                    nm?.notify(NOTIFICATION_ID, buildStatusNotification(state.statusSummary))
                }
            }
        } else {
            // Re-sync live status immediately on repeat startForegroundService() calls.
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(
                NOTIFICATION_ID,
                buildStatusNotification(container.relayEngine.runtimeState.value.statusSummary)
            )
        }

        if (heartbeatJob?.isActive != true) {
            heartbeatJob = serviceScope.launch(Dispatchers.IO) {
                while (isActive) {
                    val curPrefs = container.credentialStore.preferences.value
                    val curCred = container.credentialStore.credentials.value
                    if (curPrefs.monitoringEnabled &&
                        curCred != null &&
                        container.credentialStore.keystoreError.value == null
                    ) {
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

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "验证码实时转发常驻状态",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持 Fy1OTP 在后台实时捕获并推送短信验证码 (静音无打扰)"
            setShowBadge(false)
            enableVibration(false)
            enableLights(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildStatusNotification(statusText: String): Notification {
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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_fy1otp)
            .setContentTitle("Fy1OTP 短信监听运行中")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPending)
            .addAction(0, "暂停监听", pausePending)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "fy1otp_relay_fgs"
        const val NOTIFICATION_ID = 18492
        const val ACTION_PAUSE_MONITORING = "com.fy1ng.fy1otp.action.PAUSE_MONITORING"
        const val HEARTBEAT_INTERVAL_MS = 45_000L
    }
}
