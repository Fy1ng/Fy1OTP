package com.fy1ng.fy1otp.alerts

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.fy1ng.fy1otp.R
import com.fy1ng.fy1otp.core.AppPreferences
import com.fy1ng.fy1otp.core.IncomingOtp
import com.fy1ng.fy1otp.core.IncomingOtpSource

/**
 * User alert preferences subset consumed by [OtpAlertDispatcher].
 * Decouples the alert engine from persistence details.
 */
data class OtpAlertSettings(
    val nativeLiveUpdatesEnabled: Boolean = true,
    val floatingIslandEnabled: Boolean = false,
    val floatingIslandOffsetDp: Int = FloatingIslandOverlayController.DEFAULT_USER_OFFSET_DP,
    val lockScreenMaskCode: Boolean = true,
    val copyAutoMarksRead: Boolean = true,
    val autoCopyEmailOtpToClipboard: Boolean = true,
) {
    companion object {
        fun fromPreferences(prefs: AppPreferences): OtpAlertSettings {
            return OtpAlertSettings(
                nativeLiveUpdatesEnabled = prefs.nativeLiveUpdatesEnabled,
                floatingIslandEnabled = prefs.floatingIslandEnabled,
                floatingIslandOffsetDp = prefs.floatingIslandOffsetDp,
                lockScreenMaskCode = prefs.lockScreenMaskCode,
                copyAutoMarksRead = prefs.copyAutoMarksRead,
                autoCopyEmailOtpToClipboard = prefs.autoCopyEmailOtpToClipboard,
            )
        }
    }
}

enum class AlertDeliveryTier {
    TIER1_LIVE_UPDATE,
    TIER2_STANDARD_HEADS_UP,
}

data class AlertDispatchResult(
    val otpId: String,
    val notificationId: Int,
    val notificationTier: AlertDeliveryTier,
    val fellBackFromUnpromotableTier1: Boolean,
    val overlayShown: Boolean,
    val evictedOtpId: String? = null,
    val autoCopiedToClipboard: Boolean = false,
)

/**
 * Thread-safe, strictly RAM-only coordinator for auto-writing incoming email OTPs to Android's
 * system clipboard so mobile IME keyboard suggestion bars can display the code for one-tap paste.
 *
 * Invariants:
 * - Enabled only when [OtpAlertSettings.autoCopyEmailOtpToClipboard] is true.
 * - Skips preview alerts, blank IDs/codes, and SMS OTPs (Android/IME handles native SMS natively).
 * - Deduplicates per `otp.id` in a bounded RAM cache so reconnect replays never overwrite clipboard twice.
 * - Writes with `markSensitive = false` (omitting `EXTRA_IS_SENSITIVE`) so Android 13+ keyboard bars
 *   show plaintext OTP digits instead of masking them with dots.
 * - Exception-safe: OEM background clipboard denials return `false` cleanly without crashing or blocking alerts.
 */
internal class OtpAutoClipboardCoordinator(
    private val maxTrackedIds: Int = MAX_TRACKED_IDS,
) {
    private val lock = Any()
    private val copiedIds = LinkedHashMap<String, Boolean>(maxTrackedIds + 1, 0.75f, false)

    fun isEligible(
        otp: IncomingOtp,
        settings: OtpAlertSettings,
        isPreview: Boolean,
    ): Boolean {
        if (isPreview) return false
        if (!settings.autoCopyEmailOtpToClipboard) return false
        if (otp.id.isBlank() || otp.code.trim().isEmpty()) return false
        return otp.channel.equals("email", ignoreCase = true) ||
            otp.source == IncomingOtpSource.LOCAL_IMAP
    }

    fun tryAutoCopy(
        otp: IncomingOtp,
        settings: OtpAlertSettings,
        isPreview: Boolean,
        writeClipboard: (code: String, markSensitive: Boolean) -> Boolean,
    ): Boolean {
        if (!isEligible(otp, settings, isPreview)) return false
        val normalizedId = otp.id.trim()
        val cleanCode = otp.code.trim()
        val reserved = synchronized(lock) {
            if (copiedIds.containsKey(normalizedId)) {
                false
            } else {
                copiedIds[normalizedId] = true
                while (copiedIds.size > maxTrackedIds) {
                    val oldest = copiedIds.keys.firstOrNull() ?: break
                    copiedIds.remove(oldest)
                }
                true
            }
        }
        if (!reserved) return false
        return try {
            writeClipboard(cleanCode, false)
        } catch (_: Throwable) {
            false
        }
    }

    fun clear() {
        synchronized(lock) {
            copiedIds.clear()
        }
    }

    companion object {
        const val MAX_TRACKED_IDS = 128
    }
}

data class SlotAllocation(
    val notificationId: Int,
    val evictedOtpId: String? = null,
)

/**
 * Bounded notification ID pool (default 3 concurrent slots: 24001..24003) with strict LRU eviction
 * so back-to-back OTPs never overwrite each other's slot or PendingIntent extras.
 */
class OtpNotificationSlotPool(
    private val slotIds: List<Int> = DEFAULT_SLOT_IDS,
) {
    init {
        require(slotIds.isNotEmpty()) { "slotIds must not be empty" }
    }

    private val lock = Any()
    private val otpToSlot = LinkedHashMap<String, Int>(slotIds.size + 1, 0.75f, true)
    private val slotToOtp = HashMap<Int, String>(slotIds.size + 1)

    fun allocate(otpId: String): SlotAllocation = synchronized(lock) {
        otpToSlot[otpId]?.let { existing ->
            return SlotAllocation(notificationId = existing, evictedOtpId = null)
        }
        val freeSlot = slotIds.firstOrNull { it !in slotToOtp }
        if (freeSlot != null) {
            otpToSlot[otpId] = freeSlot
            slotToOtp[freeSlot] = otpId
            return SlotAllocation(notificationId = freeSlot, evictedOtpId = null)
        }
        val lru = otpToSlot.entries.first()
        val evictedId = lru.key
        val reusedSlot = lru.value
        otpToSlot.remove(evictedId)
        otpToSlot[otpId] = reusedSlot
        slotToOtp[reusedSlot] = otpId
        SlotAllocation(notificationId = reusedSlot, evictedOtpId = evictedId)
    }

    fun notificationIdFor(otpId: String): Int? = synchronized(lock) {
        slotToOtp.entries.firstOrNull { it.value == otpId }?.key
    }

    fun release(otpId: String): Int? = synchronized(lock) {
        val slot = otpToSlot.remove(otpId) ?: return null
        if (slotToOtp[slot] == otpId) {
            slotToOtp.remove(slot)
        }
        slot
    }

    fun releaseAll(): List<Int> = synchronized(lock) {
        val ids = slotToOtp.keys.toList()
        otpToSlot.clear()
        slotToOtp.clear()
        ids
    }

    fun activeCount(): Int = synchronized(lock) { otpToSlot.size }

    fun snapshot(): Map<String, Int> = synchronized(lock) { otpToSlot.toMap() }

    companion object {
        val DEFAULT_SLOT_IDS: List<Int> = listOf(24001, 24002, 24003)
    }
}

/**
 * Pure testable descriptor representing the final resolved notification parameters so JVM tests
 * can assert Tier 1 promotion, B3 unpromotable non-ongoing fallback, B4 Tier 3 + shade backup,
 * and lock-screen redaction without relying on Android framework stubs.
 */
data class ResolvedNotificationPlan(
    val tier: AlertDeliveryTier,
    val ongoing: Boolean,
    val autoCancel: Boolean,
    val requestPromotedOngoing: Boolean,
    val shortCriticalText: String?,
    val silent: Boolean,
    val fellBackFromUnpromotableTier1: Boolean,
    val lockScreenPrivate: Boolean,
    val publicTitle: String,
    val publicText: String,
    val contentTitle: String,
    val contentText: String,
)

/**
 * Pure decision helper for Android 16 Live Updates `setShortCriticalText`:
 * - Codes with length <= 7 fit status-bar island chips cleanly -> return exact code.
 * - Codes with length > 7 -> return "验证码" (NEVER truncate an 8-digit code into a wrong prefix!).
 * - Blank codes -> null.
 */
fun decideTier1ShortCriticalText(code: String): String? {
    val trimmed = code.trim()
    if (trimmed.isEmpty()) return null
    return if (trimmed.length <= 7) trimmed else "验证码"
}

/**
 * Pure B3 + B4 orchestration resolver tested directly on JVM.
 */
internal object OtpAlertDecisionEngine {

    const val PUBLIC_REDACTED_TITLE = "Fy1OTP 收到新验证码"
    const val PUBLIC_REDACTED_TEXT = "解锁后查看或复制"

    fun formatDisplayIssuer(otp: IncomingOtp): String {
        return otp.issuer.trim()
            .ifEmpty { otp.sourceLabel.trim() }
            .ifEmpty { "Fy1OTP" }
    }

    fun formatSourceDescription(otp: IncomingOtp, displayIssuer: String): String {
        val explicit = otp.sourceLabel.trim()
        if (explicit.isNotEmpty() && !explicit.equals(displayIssuer, ignoreCase = true)) {
            return explicit
        }
        return when {
            otp.channel.equals("email", ignoreCase = true) -> "邮箱"
            otp.channel.equals("sms", ignoreCase = true) -> "短信"
            otp.source == IncomingOtpSource.LOCAL_IMAP -> "本地邮箱"
            else -> "Fy1OTP"
        }
    }

    fun formatContentText(
        sourceDesc: String,
        copyAutoMarksRead: Boolean,
        isPreview: Boolean,
    ): String {
        return when {
            isPreview -> "来自 $sourceDesc · 预览效果（点击仅复制，不标记已读）"
            copyAutoMarksRead -> "来自 $sourceDesc · 点击复制并标已读"
            else -> "来自 $sourceDesc · 点击复制验证码"
        }
    }

    fun resolveNotificationPlan(
        otp: IncomingOtp,
        settings: OtpAlertSettings,
        sdkInt: Int,
        canPostPromotedNotifications: Boolean,
        tier1HasPromotableCharacteristics: () -> Boolean,
        overlayShown: Boolean,
        isPreview: Boolean = false,
    ): ResolvedNotificationPlan {
        val displayIssuer = formatDisplayIssuer(otp)
        val sourceDesc = formatSourceDescription(otp, displayIssuer)
        val contentTitle = "$displayIssuer · ${otp.code}"
        val contentText = formatContentText(
            sourceDesc = sourceDesc,
            copyAutoMarksRead = settings.copyAutoMarksRead,
            isPreview = isPreview,
        )

        val canAttemptTier1 = sdkInt >= LiveUpdateCapability.ANDROID_16_API_LEVEL &&
            settings.nativeLiveUpdatesEnabled &&
            canPostPromotedNotifications

        if (canAttemptTier1) {
            val promotable = try {
                tier1HasPromotableCharacteristics()
            } catch (_: Throwable) {
                false
            }
            if (promotable) {
                return ResolvedNotificationPlan(
                    tier = AlertDeliveryTier.TIER1_LIVE_UPDATE,
                    ongoing = true,
                    autoCancel = false,
                    requestPromotedOngoing = true,
                    shortCriticalText = decideTier1ShortCriticalText(otp.code),
                    silent = false,
                    fellBackFromUnpromotableTier1 = false,
                    lockScreenPrivate = settings.lockScreenMaskCode,
                    publicTitle = PUBLIC_REDACTED_TITLE,
                    publicText = PUBLIC_REDACTED_TEXT,
                    contentTitle = contentTitle,
                    contentText = contentText,
                )
            }
            // CRITICAL B3 FALLBACK: unpromotable candidate MUST rebuild as non-ongoing Tier 2!
            return ResolvedNotificationPlan(
                tier = AlertDeliveryTier.TIER2_STANDARD_HEADS_UP,
                ongoing = false,
                autoCancel = true,
                requestPromotedOngoing = false,
                shortCriticalText = null,
                silent = overlayShown,
                fellBackFromUnpromotableTier1 = true,
                lockScreenPrivate = settings.lockScreenMaskCode,
                publicTitle = PUBLIC_REDACTED_TITLE,
                publicText = PUBLIC_REDACTED_TEXT,
                contentTitle = contentTitle,
                contentText = contentText,
            )
        }

        // Tier 2 standard heads-up notification (also posted as B4 shade backup when Tier 3 is active)
        return ResolvedNotificationPlan(
            tier = AlertDeliveryTier.TIER2_STANDARD_HEADS_UP,
            ongoing = false,
            autoCancel = true,
            requestPromotedOngoing = false,
            shortCriticalText = null,
            silent = overlayShown,
            fellBackFromUnpromotableTier1 = false,
            lockScreenPrivate = settings.lockScreenMaskCode,
            publicTitle = PUBLIC_REDACTED_TITLE,
            publicText = PUBLIC_REDACTED_TEXT,
            contentTitle = contentTitle,
            contentText = contentText,
        )
    }
}

/**
 * Orchestrates all 3 OTP alert tiers cleanly:
 * - Tier 1: Android 16+ Native Live Updates (Promoted Ongoing Notification) with B3 auto-fallback
 * - Tier 2: Universal IMPORTANCE_HIGH Heads-Up Notification on dedicated `fy1otp_otp_alerts` channel
 * - Tier 3: Optional opt-in Top-Notch Floating Island Overlay with B4 mandatory notification backup
 */
class OtpAlertDispatcher(
    context: Context,
    private val slotPool: OtpNotificationSlotPool = OtpNotificationSlotPool(),
    overlayController: FloatingIslandOverlayController? = null,
    private val wallClockProvider: () -> Long = { System.currentTimeMillis() },
    private val elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val appContext = context.applicationContext
    private val autoClipboardCoordinator = OtpAutoClipboardCoordinator()
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        latestDispatcher = java.lang.ref.WeakReference(this)
    }

    val overlayController: FloatingIslandOverlayController = overlayController
        ?: FloatingIslandOverlayController(
            context = appContext,
            onUserDismissed = { otpId, isPreview ->
                if (isPreview) {
                    dismiss(otpId)
                } else {
                    val delegate = OtpAlertActionBridge.getOrNull(appContext)
                    if (delegate != null) {
                        delegate.onOtpDismissedLocally(otpId)
                    } else {
                        dismiss(otpId)
                    }
                }
            },
            elapsedRealtimeProvider = elapsedRealtimeProvider,
        )

    fun ensureChannel() {
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_OTP_ALERTS) != null) return
        val channel = NotificationChannel(
            CHANNEL_OTP_ALERTS,
            "验证码实时提醒",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "实时弹出收到的短信或邮箱验证码（支持一键复制与通知置顶）"
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            setShowBadge(true)
        }
        nm.createNotificationChannel(channel)
    }

    fun dispatch(
        otp: IncomingOtp,
        settings: OtpAlertSettings,
        isPreview: Boolean = false,
    ): AlertDispatchResult {
        ensureChannel()

        val allocation = slotPool.allocate(otp.id)
        val slotId = allocation.notificationId
        val remainingMs = (otp.expiresAtElapsedMs - elapsedRealtimeProvider()).coerceAtLeast(1_000L)

        // Auto-write incoming email OTPs to system clipboard (plaintext, without EXTRA_IS_SENSITIVE)
        // so Android IME keyboard suggestion bars can offer immediate one-tap paste.
        val autoCopiedToClipboard = autoClipboardCoordinator.tryAutoCopy(
            otp = otp,
            settings = settings,
            isPreview = isPreview,
            writeClipboard = { code, markSensitive ->
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    SensitiveClipboard.writeToClipboard(appContext, code, markSensitive = markSensitive)
                } else {
                    mainHandler.post {
                        SensitiveClipboard.writeToClipboard(appContext, code, markSensitive = markSensitive)
                    }
                }
            },
        )

        // Tier 3: Opt-in Floating Island Capsule (if enabled & overlay permission granted)
        val shouldShowOverlay = settings.floatingIslandEnabled &&
            LiveUpdateCapability.canDrawOverlay(appContext)

        var overlayShown = false
        if (shouldShowOverlay) {
            overlayShown = overlayController.show(
                otp = otp,
                userOffsetDp = settings.floatingIslandOffsetDp,
                isPreview = isPreview,
                onAttachFailed = {
                    // If overlay attach fails mid-flight (e.g. permission revoked), ensure user
                    // gets a non-silent Tier 2 heads-up notification immediately.
                    postTier2BackupNotification(
                        otp = otp,
                        slotId = slotId,
                        remainingMs = remainingMs,
                        settings = settings,
                        silent = false,
                        isPreview = isPreview,
                    )
                },
            )
        }

        // B4 RULE: ALWAYS post Tier 1 or Tier 2 notification even when Tier 3 overlay is active,
        // so banking/payment apps calling setHideOverlayWindows(true) never lock users out!
        val nm = appContext.getSystemService(NotificationManager::class.java)
        val canPromote = Build.VERSION.SDK_INT >= LiveUpdateCapability.ANDROID_16_API_LEVEL &&
            settings.nativeLiveUpdatesEnabled &&
            try {
                nm?.canPostPromotedNotifications() == true
            } catch (_: Throwable) {
                false
            }

        var tier1Candidate: Notification? = null
        val plan = OtpAlertDecisionEngine.resolveNotificationPlan(
            otp = otp,
            settings = settings,
            sdkInt = Build.VERSION.SDK_INT,
            canPostPromotedNotifications = canPromote,
            tier1HasPromotableCharacteristics = {
                if (Build.VERSION.SDK_INT >= LiveUpdateCapability.ANDROID_16_API_LEVEL) {
                    val built = buildTier1LiveUpdateNotification(
                        otp = otp,
                        slotId = slotId,
                        remainingMs = remainingMs,
                        settings = settings,
                        isPreview = isPreview,
                    )
                    tier1Candidate = built
                    built.hasPromotableCharacteristics()
                } else {
                    false
                }
            },
            overlayShown = overlayShown,
            isPreview = isPreview,
        )

        val finalNotification = if (
            plan.tier == AlertDeliveryTier.TIER1_LIVE_UPDATE && tier1Candidate != null
        ) {
            tier1Candidate!!
        } else {
            // B3 fallback or standard Tier 2: freshly built non-ongoing dismissible notification
            buildTier2Notification(
                otp = otp,
                slotId = slotId,
                remainingMs = remainingMs,
                plan = plan,
                isPreview = isPreview,
            )
        }

        try {
            nm?.notify(slotId, finalNotification)
        } catch (_: Throwable) {
            // Notification permission revoked or restricted; overlay (if any) still functions.
        }

        return AlertDispatchResult(
            otpId = otp.id,
            notificationId = slotId,
            notificationTier = plan.tier,
            fellBackFromUnpromotableTier1 = plan.fellBackFromUnpromotableTier1,
            overlayShown = overlayShown,
            evictedOtpId = allocation.evictedOtpId,
            autoCopiedToClipboard = autoCopiedToClipboard,
        )
    }

    /**
     * Triggers a harmless synthetic preview OTP for Settings "预览悬浮胶囊/提醒效果" button.
     * Never persists to disk and never invokes server mark-read.
     */
    fun showPreviewAlert(
        settings: OtpAlertSettings,
        previewCode: String = DEFAULT_PREVIEW_CODE,
        issuer: String = DEFAULT_PREVIEW_ISSUER,
        ttlSeconds: Int = DEFAULT_PREVIEW_TTL_SECONDS,
    ): AlertDispatchResult {
        val clampedTtlMs = ttlSeconds.coerceIn(10, 120) * 1_000L
        val nowWall = wallClockProvider()
        val nowElapsed = elapsedRealtimeProvider()
        val previewOtp = IncomingOtp(
            id = "preview-$nowElapsed",
            code = previewCode.trim().ifEmpty { DEFAULT_PREVIEW_CODE },
            channel = "email",
            issuer = issuer.trim().ifEmpty { DEFAULT_PREVIEW_ISSUER },
            sourceLabel = "效果预览",
            sender = "",
            snippet = "",
            simulated = true,
            fromSpam = false,
            sourceDeviceId = "",
            source = IncomingOtpSource.SERVER_WS,
            receivedAtWallMs = nowWall,
            expiresAtWallMs = nowWall + clampedTtlMs,
            expiresAtElapsedMs = nowElapsed + clampedTtlMs,
            localImapRef = null,
        )
        return dispatch(otp = previewOtp, settings = settings, isPreview = true)
    }

    fun dismiss(otpId: String) {
        val id = otpId.trim()
        if (id.isEmpty()) return

        overlayController.dismiss(id)

        val nm = appContext.getSystemService(NotificationManager::class.java)
        val releasedSlot = slotPool.release(id)
        if (releasedSlot != null) {
            try {
                nm?.cancel(releasedSlot)
            } catch (_: Throwable) {
            }
        } else {
            // Process-kill fallback: scan active notifications in our slot range by opaque EXTRA_OTP_ID.
            cancelActiveNotificationByOtpId(appContext, id)
        }
    }

    fun dismissAll() {
        overlayController.dismissAll()
        slotPool.releaseAll()
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
        for (slotId in OtpNotificationSlotPool.DEFAULT_SLOT_IDS) {
            try {
                nm.cancel(slotId)
            } catch (_: Throwable) {
            }
        }
    }

    fun activeNotificationCount(): Int = slotPool.activeCount()

    private fun postTier2BackupNotification(
        otp: IncomingOtp,
        slotId: Int,
        remainingMs: Long,
        settings: OtpAlertSettings,
        silent: Boolean,
        isPreview: Boolean,
    ) {
        val plan = OtpAlertDecisionEngine.resolveNotificationPlan(
            otp = otp,
            settings = settings,
            sdkInt = 0, // force Tier 2
            canPostPromotedNotifications = false,
            tier1HasPromotableCharacteristics = { false },
            overlayShown = silent,
            isPreview = isPreview,
        )
        val notification = buildTier2Notification(
            otp = otp,
            slotId = slotId,
            remainingMs = remainingMs,
            plan = plan,
            isPreview = isPreview,
        )
        try {
            appContext.getSystemService(NotificationManager::class.java)?.notify(slotId, notification)
        } catch (_: Throwable) {
        }
    }

    @RequiresApi(LiveUpdateCapability.ANDROID_16_API_LEVEL)
    private fun buildTier1LiveUpdateNotification(
        otp: IncomingOtp,
        slotId: Int,
        remainingMs: Long,
        settings: OtpAlertSettings,
        isPreview: Boolean,
    ): Notification {
        val displayIssuer = OtpAlertDecisionEngine.formatDisplayIssuer(otp)
        val sourceDesc = OtpAlertDecisionEngine.formatSourceDescription(otp, displayIssuer)
        val contentTitle = "$displayIssuer · ${otp.code}"
        val contentText = OtpAlertDecisionEngine.formatContentText(
            sourceDesc = sourceDesc,
            copyAutoMarksRead = settings.copyAutoMarksRead,
            isPreview = isPreview,
        )

        val copyPending = buildCopyPendingIntent(otp, slotId, isPreview)
        val markReadPending = buildMarkReadPendingIntent(otp.id, slotId, isPreview)
        val deletePending = buildDeletePendingIntent(otp.id, slotId, isPreview)
        val publicVersion = buildSanitizedPublicNotification()

        val extras = Bundle().apply {
            putBoolean(LiveUpdateCapability.EXTRA_REQUEST_PROMOTED_ONGOING, true)
            putString(OtpActionBroadcastReceiver.EXTRA_OTP_ID, otp.id)
        }

        val builder = Notification.Builder(appContext, CHANNEL_OTP_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_fy1otp)
            .setContentTitle(contentTitle)
            .setContentText(contentText)
            .setOngoing(true)
            .setColorized(false)
            .addExtras(extras)
            .setWhen(otp.expiresAtWallMs)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setTimeoutAfter(remainingMs.coerceAtLeast(1_000L))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(
                if (settings.lockScreenMaskCode) {
                    Notification.VISIBILITY_PRIVATE
                } else {
                    Notification.VISIBILITY_PUBLIC
                }
            )
            .setPublicVersion(publicVersion)
            .setContentIntent(copyPending)
            .addAction(Notification.Action.Builder(null, "复制验证码", copyPending).build())
            .addAction(Notification.Action.Builder(null, "已读", markReadPending).build())
            .setDeleteIntent(deletePending)

        decideTier1ShortCriticalText(otp.code)?.let { shortText ->
            builder.setShortCriticalText(shortText)
        }

        return builder.build()
    }

    private fun buildTier2Notification(
        otp: IncomingOtp,
        slotId: Int,
        remainingMs: Long,
        plan: ResolvedNotificationPlan,
        isPreview: Boolean,
    ): Notification {
        val copyPending = buildCopyPendingIntent(otp, slotId, isPreview)
        val markReadPending = buildMarkReadPendingIntent(otp.id, slotId, isPreview)
        val deletePending = buildDeletePendingIntent(otp.id, slotId, isPreview)
        val publicVersion = buildSanitizedPublicNotification()

        val extras = Bundle().apply {
            putString(OtpActionBroadcastReceiver.EXTRA_OTP_ID, otp.id)
        }

        return NotificationCompat.Builder(appContext, CHANNEL_OTP_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_fy1otp)
            .setContentTitle(plan.contentTitle)
            .setContentText(plan.contentText)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setOngoing(false)
            .setAutoCancel(true)
            .setSilent(plan.silent)
            .setWhen(otp.expiresAtWallMs)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setTimeoutAfter(remainingMs.coerceAtLeast(1_000L))
            .setVisibility(
                if (plan.lockScreenPrivate) {
                    NotificationCompat.VISIBILITY_PRIVATE
                } else {
                    NotificationCompat.VISIBILITY_PUBLIC
                }
            )
            .setPublicVersion(publicVersion)
            .addExtras(extras)
            .setContentIntent(copyPending)
            .addAction(0, "复制验证码", copyPending)
            .addAction(0, "已读", markReadPending)
            .setDeleteIntent(deletePending)
            .build()
    }

    /**
     * Lock-screen redacted publicVersion notification:
     * NEVER contains OTP code, NEVER sets shortCriticalText or promoted ongoing flags.
     */
    private fun buildSanitizedPublicNotification(): Notification {
        return Notification.Builder(appContext, CHANNEL_OTP_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_fy1otp)
            .setContentTitle(OtpAlertDecisionEngine.PUBLIC_REDACTED_TITLE)
            .setContentText(OtpAlertDecisionEngine.PUBLIC_REDACTED_TEXT)
            .setOngoing(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
    }

    private fun buildCopyPendingIntent(
        otp: IncomingOtp,
        slotId: Int,
        isPreview: Boolean,
    ): PendingIntent {
        val intent = CopyOtpActivity.createIntent(
            context = appContext,
            otpId = otp.id,
            isPreview = isPreview,
            previewCode = if (isPreview) otp.code else null,
        )
        return PendingIntent.getActivity(
            appContext,
            copyRequestCode(slotId),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildMarkReadPendingIntent(
        otpId: String,
        slotId: Int,
        isPreview: Boolean,
    ): PendingIntent {
        val intent = OtpActionBroadcastReceiver.createMarkReadIntent(
            context = appContext,
            otpId = otpId,
            isPreview = isPreview,
        )
        return PendingIntent.getBroadcast(
            appContext,
            markReadRequestCode(slotId),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildDeletePendingIntent(
        otpId: String,
        slotId: Int,
        isPreview: Boolean,
    ): PendingIntent {
        val intent = OtpActionBroadcastReceiver.createDismissedIntent(
            context = appContext,
            otpId = otpId,
            isPreview = isPreview,
        )
        return PendingIntent.getBroadcast(
            appContext,
            deleteRequestCode(slotId),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val CHANNEL_OTP_ALERTS = "fy1otp_otp_alerts"
        const val DEFAULT_PREVIEW_CODE = "482910"
        const val DEFAULT_PREVIEW_ISSUER = "Fy1OTP 预览"
        const val DEFAULT_PREVIEW_TTL_SECONDS = 30

        internal fun copyRequestCode(slotId: Int): Int = slotId * 10 + 1
        internal fun markReadRequestCode(slotId: Int): Int = slotId * 10 + 2
        internal fun deleteRequestCode(slotId: Int): Int = slotId * 10 + 3

        /**
         * Dismisses both the floating capsule (if any) and the notification slot for [otpId].
         * Works for synthetic preview alerts as well as after process kill when RAM slot map was reset.
         */
        @Volatile
        private var latestDispatcher: java.lang.ref.WeakReference<OtpAlertDispatcher>? = null

        fun dismissPreviewOrActive(context: Context, otpId: String) {
            val id = otpId.trim()
            if (id.isEmpty()) return
            latestDispatcher?.get()?.dismiss(id)
            cancelActiveNotificationByOtpId(context, id)
        }

        fun cancelActiveNotificationByOtpId(context: Context, otpId: String) {
            val id = otpId.trim()
            if (id.isEmpty()) return
            val nm = context.applicationContext.getSystemService(NotificationManager::class.java)
                ?: return
            val validSlots = OtpNotificationSlotPool.DEFAULT_SLOT_IDS.toSet()
            try {
                val active = nm.activeNotifications ?: return
                for (sbn in active) {
                    if (sbn.id in validSlots) {
                        val storedId = sbn.notification?.extras
                            ?.getString(OtpActionBroadcastReceiver.EXTRA_OTP_ID)
                        if (storedId == id) {
                            nm.cancel(sbn.id)
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }
}
