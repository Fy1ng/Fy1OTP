package com.fy1ng.fy1otp.service

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.res.Resources
import android.os.Build
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.fy1ng.fy1otp.Fy1OtpApp
import com.fy1ng.fy1otp.core.NotificationMessageSlice
import com.fy1ng.fy1otp.core.NotificationRedactionKind
import com.fy1ng.fy1otp.core.OtpRelayEngine
import com.fy1ng.fy1otp.core.SmsCaptureSource
import com.fy1ng.fy1otp.core.SmsNotificationInspectResult
import com.fy1ng.fy1otp.core.SmsNotificationParser
import com.fy1ng.fy1otp.core.WakeLockHelper
import kotlinx.coroutines.delay
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Strictly opt-in fallback listener for system SMS/Messages notifications (designed for vivo OriginOS
 * Smart Messaging, 5G Messaging / RCS, and OEM SMS channels that bypass standard SMS_RECEIVED).
 *
 * Security & Lifecycle invariants:
 * - Kept manifest-enabled (never toggled via PackageManager and never calls requestUnbind() on pause,
 *   preventing OEM approval revocation or permanent mSnoozing deadlock).
 * - Immediately exits on first line when disabled, unpaired, or locked.
 * - Verifies exact SMS package allowlist BEFORE touching `notification.extras` (never inspects WeChat/Alipay/etc.).
 * - Extracts ONLY the single newest `MessagingStyle` message and enforces 120s freshness gate.
 * - Never writes notification contents to disk or logs.
 */
class SmsNotificationListenerService : NotificationListenerService() {

    private val seenLock = Any()
    private val seenNotifications = LinkedHashMap<String, Long>()
    private var cachedSystemRedactedText: String? = null
    private var resolvedSystemRedacted = false

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeInstance = WeakReference(this)
    }

    override fun onListenerDisconnected() {
        if (activeInstance?.get() === this) {
            activeInstance = null
        }
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (!Fy1OtpApp.isUserUnlocked(this)) return

        val container = Fy1OtpApp.containerOrNull(this) ?: return
        if (!container.relayEngine.isNotificationFallbackGateOpen()) return

        val notification = sbn.notification ?: return
        if (sbn.isOngoing ||
            (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        ) {
            return
        }

        // Strict exact package allowlist gate BEFORE accessing notification extras.
        val defaultSmsPkg = try {
            Telephony.Sms.getDefaultSmsPackage(this)
        } catch (_: Exception) {
            null
        }
        if (!SmsNotificationParser.isAllowedSmsPackage(
                packageName = sbn.packageName,
                defaultSmsPackage = defaultSmsPkg,
                ownPackageName = packageName,
            )
        ) {
            return
        }

        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()

        // Extract MessagingStyle messages ONLY from EXTRA_MESSAGES (ignoring EXTRA_HISTORIC_MESSAGES).
        val messagingSlices = extractMessagingSlices(notification, extras)

        val inspected = SmsNotificationParser.inspectNotificationPayload(
            title = title,
            text = text,
            bigText = bigText,
            subText = subText,
            messagingMessages = messagingSlices,
            postTimeMs = sbn.postTime,
            nowMs = System.currentTimeMillis(),
            systemRedactedResourceText = getSystemRedactedMessageText(),
        )

        when (inspected) {
            is SmsNotificationInspectResult.Ignored -> return
            is SmsNotificationInspectResult.AndroidSensitiveRedacted -> {
                container.relayEngine.reportNotificationRedacted(
                    kind = NotificationRedactionKind.ANDROID_SENSITIVE,
                    notificationKey = sbn.key ?: sbn.packageName,
                )
            }
            is SmsNotificationInspectResult.RomStarMaskedRedacted -> {
                container.relayEngine.reportNotificationRedacted(
                    kind = NotificationRedactionKind.ROM_STAR_MASKED,
                    notificationKey = sbn.key ?: sbn.packageName,
                )
            }
            is SmsNotificationInspectResult.CandidateMessage -> {
                val dedupeToken = "${sbn.key}|${inspected.messageTimestampMs}|${OtpRelayEngine.sha256Hex(inspected.body).take(16)}"
                if (isRecentlyProcessed(dedupeToken)) {
                    return
                }
                // Acquire bounded wake lock synchronously on the notification callback thread before dispatching.
                val wakeLease = WakeLockHelper.acquireBounded(this, "Fy1OTP:SmsNotifRelay", 15_000L)
                container.relayEngine.submitIncomingSms(
                    sender = inspected.senderTitle,
                    body = inspected.body,
                    simSlot = 0,
                    source = SmsCaptureSource.NOTIFICATION,
                    wakeLease = wakeLease,
                )
            }
        }
    }

    private fun extractMessagingSlices(
        notification: Notification,
        extras: android.os.Bundle,
    ): List<NotificationMessageSlice> {
        // 1. Official public AndroidX MessagingStyle extractor (reads EXTRA_MESSAGES only, not historicMessages).
        val styleMessages = try {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)?.messages
        } catch (_: Exception) {
            null
        }
        if (!styleMessages.isNullOrEmpty()) {
            return styleMessages.mapNotNull { msg ->
                val msgText = msg.text?.toString()?.trim().orEmpty()
                if (msgText.isEmpty()) return@mapNotNull null
                NotificationMessageSlice(
                    text = msgText,
                    timestampMs = msg.timestamp,
                    sender = msg.person?.name?.toString()?.trim().orEmpty(),
                )
            }
        }

        // 2. Fallback: direct Bundle inspection if OEM populates EXTRA_MESSAGES without template class.
        val rawArray = try {
            @Suppress("DEPRECATION")
            extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        } catch (_: Exception) {
            null
        } ?: return emptyList()

        return rawArray.mapNotNull { item ->
            val bundle = item as? android.os.Bundle ?: return@mapNotNull null
            val msgText = bundle.getCharSequence("text")?.toString()?.trim().orEmpty()
            if (msgText.isEmpty()) return@mapNotNull null
            val ts = bundle.getLong("time", 0L)
            val senderName = bundle.getCharSequence("sender")?.toString()?.trim().orEmpty()
            NotificationMessageSlice(
                text = msgText,
                timestampMs = ts,
                sender = senderName,
            )
        }
    }

    private fun getSystemRedactedMessageText(): String? {
        if (resolvedSystemRedacted) return cachedSystemRedactedText
        resolvedSystemRedacted = true
        cachedSystemRedactedText = try {
            val sysRes = Resources.getSystem()
            val id = sysRes.getIdentifier("redacted_notification_message", "string", "android")
            if (id != 0) sysRes.getString(id) else null
        } catch (_: Exception) {
            null
        }
        return cachedSystemRedactedText
    }

    private fun isRecentlyProcessed(token: String): Boolean {
        val now = System.currentTimeMillis()
        synchronized(seenLock) {
            val iter = seenNotifications.entries.iterator()
            while (iter.hasNext()) {
                val e = iter.next()
                if (now - e.value > 180_000L) iter.remove()
            }
            if (seenNotifications.containsKey(token)) {
                return true
            }
            seenNotifications[token] = now
            while (seenNotifications.size > 64) {
                val first = seenNotifications.keys.firstOrNull() ?: break
                seenNotifications.remove(first)
            }
            return false
        }
    }

    companion object {
        @Volatile
        private var activeInstance: WeakReference<SmsNotificationListenerService>? = null
        private val rebindInFlight = AtomicBoolean(false)

        fun componentName(context: Context): ComponentName =
            ComponentName(context.applicationContext, SmsNotificationListenerService::class.java)

        fun requestRebindSafely(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
            return try {
                requestRebind(componentName(context))
                true
            } catch (_: Exception) {
                false
            }
        }

        /**
         * Forces an actual unbind -> rebind cycle ONLY on explicit user refresh tap so Android 15/16
         * `NotificationManagerService.onServiceAdded` re-evaluates `mTrustedListenerUids` after
         * `cmd appops set ... RECEIVE_SENSITIVE_NOTIFICATIONS allow`.
         * Must run on process-scoped `appScope` (never cancellable UI scope) with `finally { requestRebind }`.
         */
        suspend fun forceRebindForTrustRefresh(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
            if (!rebindInFlight.compareAndSet(false, true)) return true
            val cn = componentName(context)
            var didUnbind = false
            return try {
                val inst = activeInstance?.get()
                if (inst != null) {
                    try {
                        inst.requestUnbind()
                        didUnbind = true
                    } catch (_: Exception) {
                    }
                }
                if (didUnbind) {
                    delay(250L)
                }
                true
            } finally {
                try {
                    requestRebind(cn)
                } catch (_: Exception) {
                } finally {
                    rebindInFlight.set(false)
                }
            }
        }
    }
}
