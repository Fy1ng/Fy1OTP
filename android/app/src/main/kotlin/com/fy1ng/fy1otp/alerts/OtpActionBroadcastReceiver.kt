package com.fy1ng.fy1otp.alerts

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference

/**
 * Runtime bridge implemented and registered by AppContainer at startup so alert components
 * (CopyOtpActivity, OtpActionBroadcastReceiver, FloatingIslandOverlayController) stay
 * cleanly decoupled from AppContainer internals and 100% unit-testable.
 */
interface OtpAlertActionDelegate {
    /** Fast synchronous RAM lookup for an active OTP code by otpId. Never reads disk. */
    fun resolveOtpCode(otpId: String): String?

    /**
     * B5 Process-kill RAM-miss recovery: queries paired server active OTPs
     * (`GET /api/v1/otps?includeUsed=false`) for matching unexpired, unused otpId.
     * Returns null if unpaired, expired, used, or unreachable.
     */
    suspend fun recoverOtpCodeFromServer(otpId: String): String?

    /**
     * Invoked ONLY after the OTP code has been written to the system clipboard.
     * Marks OTP used (per user preference) and dismisses alert surfaces.
     */
    suspend fun onOtpCopied(otpId: String)

    /**
     * Invoked when user taps "已读" on a notification without copying.
     * Marks OTP used and dismisses alert surfaces.
     */
    suspend fun onOtpMarkedRead(otpId: String)

    /**
     * Invoked on notification swipe-dismiss, floating capsule close/swipe-up,
     * or stale notification cleanup after process-kill recovery miss.
     * Dismisses local alert surfaces without marking used on server.
     */
    fun onOtpDismissedLocally(otpId: String)
}

/**
 * Optional lazy provider that Application may implement so components spawned after process
 * restart can still obtain the delegate even if registration happens lazily.
 */
interface OtpAlertActionDelegateProvider {
    fun provideOtpAlertActionDelegate(): OtpAlertActionDelegate?
}

object OtpAlertActionBridge {
    private val registered = AtomicReference<OtpAlertActionDelegate?>(null)

    fun register(delegate: OtpAlertActionDelegate?) {
        registered.set(delegate)
    }

    fun getOrNull(context: Context? = null): OtpAlertActionDelegate? {
        registered.get()?.let { return it }
        val appCtx = context?.applicationContext
        if (appCtx is OtpAlertActionDelegateProvider) {
            return try {
                appCtx.provideOtpAlertActionDelegate()?.also { resolved ->
                    registered.compareAndSet(null, resolved)
                }
            } catch (_: Throwable) {
                null
            }
        }
        return null
    }
}

/**
 * Handles non-UI notification actions ("已读" and notification swipe-dismiss) safely via
 * [OtpAlertActionDelegate]. Never reads or writes OTP codes on disk or in logs.
 */
class OtpActionBroadcastReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val otpId = intent.getStringExtra(EXTRA_OTP_ID)?.trim().orEmpty()
        if (otpId.isEmpty()) return
        val isPreview = intent.getBooleanExtra(EXTRA_IS_PREVIEW, false)
        val delegate = OtpAlertActionBridge.getOrNull(context)

        if (action == ACTION_MARK_READ && !isPreview && delegate != null) {
            val pendingResult = goAsync()
            receiverScope.launch {
                try {
                    withTimeoutOrNull(MARK_READ_TIMEOUT_MS) {
                        handleBroadcastAction(
                            action = action,
                            otpId = otpId,
                            isPreview = false,
                            delegate = delegate,
                            onLocalFallbackCancel = {
                                OtpAlertDispatcher.dismissPreviewOrActive(context, it)
                            },
                        )
                    }
                } finally {
                    pendingResult.finish()
                }
            }
            return
        }

        // Synchronous path for ACTION_DISMISSED, preview actions, or delegate-null cleanup.
        when (action) {
            ACTION_DISMISSED -> {
                if (isPreview) {
                    OtpAlertDispatcher.dismissPreviewOrActive(context, otpId)
                } else if (delegate != null) {
                    delegate.onOtpDismissedLocally(otpId)
                } else {
                    OtpAlertDispatcher.dismissPreviewOrActive(context, otpId)
                }
            }
            ACTION_MARK_READ -> {
                // Preview mode or delegate unavailable: dismiss locally, never mark server read.
                OtpAlertDispatcher.dismissPreviewOrActive(context, otpId)
            }
        }
    }

    companion object {
        const val ACTION_MARK_READ = "com.fy1ng.fy1otp.alerts.ACTION_MARK_READ"
        const val ACTION_DISMISSED = "com.fy1ng.fy1otp.alerts.ACTION_DISMISSED"
        const val EXTRA_OTP_ID = "extra_otp_id"
        const val EXTRA_IS_PREVIEW = "extra_is_preview"
        private const val MARK_READ_TIMEOUT_MS = 5_000L

        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun createMarkReadIntent(
            context: Context,
            otpId: String,
            isPreview: Boolean = false,
        ): Intent {
            return Intent(context.applicationContext, OtpActionBroadcastReceiver::class.java).apply {
                action = ACTION_MARK_READ
                putExtra(EXTRA_OTP_ID, otpId)
                if (isPreview) {
                    putExtra(EXTRA_IS_PREVIEW, true)
                }
            }
        }

        fun createDismissedIntent(
            context: Context,
            otpId: String,
            isPreview: Boolean = false,
        ): Intent {
            return Intent(context.applicationContext, OtpActionBroadcastReceiver::class.java).apply {
                action = ACTION_DISMISSED
                putExtra(EXTRA_OTP_ID, otpId)
                if (isPreview) {
                    putExtra(EXTRA_IS_PREVIEW, true)
                }
            }
        }

        internal suspend fun handleBroadcastAction(
            action: String?,
            otpId: String?,
            isPreview: Boolean,
            delegate: OtpAlertActionDelegate?,
            onLocalFallbackCancel: (String) -> Unit = {},
        ): Boolean {
            val id = otpId?.trim().orEmpty()
            if (id.isEmpty()) return false
            return when (action) {
                ACTION_MARK_READ -> {
                    if (isPreview) {
                        onLocalFallbackCancel(id)
                        true
                    } else if (delegate != null) {
                        delegate.onOtpMarkedRead(id)
                        true
                    } else {
                        onLocalFallbackCancel(id)
                        false
                    }
                }
                ACTION_DISMISSED -> {
                    if (isPreview) {
                        onLocalFallbackCancel(id)
                        true
                    } else if (delegate != null) {
                        delegate.onOtpDismissedLocally(id)
                        true
                    } else {
                        onLocalFallbackCancel(id)
                        true
                    }
                }
                else -> false
            }
        }
    }
}
