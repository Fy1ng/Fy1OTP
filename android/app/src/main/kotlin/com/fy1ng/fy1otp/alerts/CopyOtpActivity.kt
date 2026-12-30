package com.fy1ng.fy1otp.alerts

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure + Android helper for sensitive OTP clipboard writes.
 * Marks ClipDescription extras with `android.content.extra.IS_SENSITIVE = true` so Android 13+
 * masks clipboard previews and prevents cleartext OTP leakage in clipboard history popups.
 */
object SensitiveClipboard {

    const val CLIP_LABEL = "Fy1OTP 验证码"
    const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

    data class SensitiveClipSpec(
        val label: String,
        val text: String,
        val booleanExtras: Map<String, Boolean>,
    )

    fun buildSpec(code: String, markSensitive: Boolean = true): SensitiveClipSpec {
        return SensitiveClipSpec(
            label = CLIP_LABEL,
            text = code,
            booleanExtras = if (markSensitive) mapOf(EXTRA_IS_SENSITIVE to true) else emptyMap(),
        )
    }

    fun writeToClipboard(
        context: Context,
        code: String,
        markSensitive: Boolean = true,
    ): Boolean {
        val trimmed = code.trim()
        if (trimmed.isEmpty()) return false
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return false
        val spec = buildSpec(trimmed, markSensitive = markSensitive)
        val clip = ClipData.newPlainText(spec.label, spec.text)
        if (spec.booleanExtras.isNotEmpty()) {
            val extras = PersistableBundle()
            for ((key, value) in spec.booleanExtras) {
                extras.putBoolean(key, value)
            }
            clip.description.extras = extras
        }
        return try {
            cm.setPrimaryClip(clip)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Android 13+ (API 33+) already shows a native masked clipboard confirmation banner,
     * so we only display a brief Toast on API < 33 to avoid duplicate popups.
     */
    fun shouldShowCopyToast(sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        return sdkInt < Build.VERSION_CODES.TIRAMISU
    }
}

sealed class CopyOtpOutcome {
    data class Copied(
        val code: String,
        val fromPreview: Boolean,
        val recoveredFromServer: Boolean,
    ) : CopyOtpOutcome()

    data class StaleOrExpired(val otpId: String) : CopyOtpOutcome()

    data object InvalidRequest : CopyOtpOutcome()
}

/**
 * Pure coroutine executor for CopyOtpActivity covering:
 * 1. Settings preview self-test (copies preview code, dismisses local preview, never marks server read)
 * 2. Fast in-RAM OTP lookup
 * 3. B5 Process-kill RAM-miss recovery via paired server (bounded 2.5s timeout); if unrecoverable,
 *    NEVER fakes success or marks used — cancels stale notification and reports honestly.
 */
class CopyOtpExecutor(
    private val recoveryTimeoutMs: Long = DEFAULT_RECOVERY_TIMEOUT_MS,
    private val postCopyScope: CoroutineScope? = null,
) {
    private suspend fun dispatchPostCopy(delegate: OtpAlertActionDelegate?, otpId: String) {
        if (delegate == null) return
        if (postCopyScope != null) {
            postCopyScope.launch {
                try {
                    delegate.onOtpCopied(otpId)
                } catch (_: Throwable) {
                }
            }
        } else {
            try {
                delegate.onOtpCopied(otpId)
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun execute(
        otpId: String?,
        isPreview: Boolean,
        previewCode: String?,
        delegate: OtpAlertActionDelegate?,
        writeClipboard: (String) -> Boolean,
        onStaleDismissFallback: (String) -> Unit = {},
    ): CopyOtpOutcome {
        if (isPreview) {
            val code = previewCode?.trim().orEmpty()
            if (code.isEmpty()) return CopyOtpOutcome.InvalidRequest
            val wrote = try {
                writeClipboard(code)
            } catch (_: Throwable) {
                false
            }
            if (!wrote) return CopyOtpOutcome.InvalidRequest
            val previewId = otpId?.trim().orEmpty()
            if (previewId.isNotEmpty()) {
                try {
                    onStaleDismissFallback(previewId)
                } catch (_: Throwable) {
                }
            }
            return CopyOtpOutcome.Copied(
                code = code,
                fromPreview = true,
                recoveredFromServer = false,
            )
        }

        val normalizedId = otpId?.trim().orEmpty()
        if (normalizedId.isEmpty()) return CopyOtpOutcome.InvalidRequest

        // 1. Fast RAM lookup
        val ramCode = try {
            delegate?.resolveOtpCode(normalizedId)?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
        if (ramCode != null) {
            val wrote = try {
                writeClipboard(ramCode)
            } catch (_: Throwable) {
                false
            }
            if (!wrote) return CopyOtpOutcome.InvalidRequest
            dispatchPostCopy(delegate, normalizedId)
            return CopyOtpOutcome.Copied(
                code = ramCode,
                fromPreview = false,
                recoveredFromServer = false,
            )
        }

        // 2. B5 Process-kill RAM-miss recovery with strict 2.5s timeout
        val recoveredCode = if (delegate != null) {
            try {
                withTimeoutOrNull(recoveryTimeoutMs) {
                    delegate.recoverOtpCodeFromServer(normalizedId)
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                }
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }

        if (recoveredCode != null) {
            val wrote = try {
                writeClipboard(recoveredCode)
            } catch (_: Throwable) {
                false
            }
            if (!wrote) return CopyOtpOutcome.InvalidRequest
            dispatchPostCopy(delegate, normalizedId)
            return CopyOtpOutcome.Copied(
                code = recoveredCode,
                fromPreview = false,
                recoveredFromServer = true,
            )
        }

        // 3. Unrecoverable: NEVER fake success or mark used! Cancel stale alert cleanly.
        try {
            if (delegate != null) {
                delegate.onOtpDismissedLocally(normalizedId)
            } else {
                onStaleDismissFallback(normalizedId)
            }
        } catch (_: Throwable) {
            try {
                onStaleDismissFallback(normalizedId)
            } catch (_: Throwable) {
            }
        }
        return CopyOtpOutcome.StaleOrExpired(normalizedId)
    }

    companion object {
        const val DEFAULT_RECOVERY_TIMEOUT_MS = 2_500L
    }
}

/**
 * Translucent, zero-animation foreground trampoline Activity so clipboard writes ALWAYS hold
 * real window focus even on strict Chinese OEM ROMs (HyperOS / OriginOS / ColorOS) and Android 10+.
 *
 * Security invariant: real OTP PendingIntents carry ONLY [EXTRA_OTP_ID] — NEVER the OTP code.
 * [EXTRA_PREVIEW_CODE] is accepted ONLY when [EXTRA_IS_PREVIEW] == true for Settings self-test preview.
 */
class CopyOtpActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val copyTriggered = AtomicBoolean(false)
    private val executor = CopyOtpExecutor(postCopyScope = postCopyActionScope)

    private var otpId: String? = null
    private var isPreview: Boolean = false
    private var previewCode: String? = null

    private val focusFallbackRunnable = Runnable {
        triggerCopyIfNeeded()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransitionAnimations()

        otpId = intent?.getStringExtra(EXTRA_OTP_ID)
        isPreview = intent?.getBooleanExtra(EXTRA_IS_PREVIEW, false) == true
        previewCode = if (isPreview) intent?.getStringExtra(EXTRA_PREVIEW_CODE) else null

        // Wait for real foreground window focus; 150ms fallback guards quirky OEM window managers.
        mainHandler.postDelayed(focusFallbackRunnable, FOCUS_FALLBACK_DELAY_MS)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            triggerCopyIfNeeded()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(focusFallbackRunnable)
        activityScope.cancel()
        super.onDestroy()
    }

    private fun triggerCopyIfNeeded() {
        if (!copyTriggered.compareAndSet(false, true)) return
        mainHandler.removeCallbacks(focusFallbackRunnable)

        val appCtx = applicationContext
        val delegate = OtpAlertActionBridge.getOrNull(appCtx)
        activityScope.launch {
            val outcome = executor.execute(
                otpId = otpId,
                isPreview = isPreview,
                previewCode = previewCode,
                delegate = delegate,
                writeClipboard = { code -> SensitiveClipboard.writeToClipboard(appCtx, code) },
                onStaleDismissFallback = { id ->
                    OtpAlertDispatcher.dismissPreviewOrActive(appCtx, id)
                },
            )
            when (outcome) {
                is CopyOtpOutcome.Copied -> {
                    if (SensitiveClipboard.shouldShowCopyToast()) {
                        Toast.makeText(appCtx, COPIED_TOAST_MESSAGE, Toast.LENGTH_SHORT).show()
                    }
                }
                is CopyOtpOutcome.StaleOrExpired -> {
                    Toast.makeText(appCtx, STALE_OTP_TOAST_MESSAGE, Toast.LENGTH_SHORT).show()
                }
                CopyOtpOutcome.InvalidRequest -> Unit
            }
            finishWithoutAnimation()
        }
    }

    @Suppress("DEPRECATION")
    private fun disableTransitionAnimations() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            overridePendingTransition(0, 0)
        }
    }

    @Suppress("DEPRECATION")
    private fun finishWithoutAnimation() {
        finish()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        const val EXTRA_OTP_ID = OtpActionBroadcastReceiver.EXTRA_OTP_ID
        const val EXTRA_IS_PREVIEW = OtpActionBroadcastReceiver.EXTRA_IS_PREVIEW
        const val EXTRA_PREVIEW_CODE = "extra_preview_code"

        const val COPIED_TOAST_MESSAGE = "已复制验证码"
        const val STALE_OTP_TOAST_MESSAGE = "验证码已过期或后台已重启，请打开应用查看"

        private const val FOCUS_FALLBACK_DELAY_MS = 150L
        private val postCopyActionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * Builds the trampoline launch Intent.
         * Enforces the hard invariant: NEVER places an OTP code into Intent extras unless
         * [isPreview] is explicitly true (Settings self-test preview).
         */
        fun createIntent(
            context: Context,
            otpId: String,
            isPreview: Boolean = false,
            previewCode: String? = null,
        ): Intent {
            return Intent(context.applicationContext, CopyOtpActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
                putExtra(EXTRA_OTP_ID, otpId)
                if (isPreview) {
                    putExtra(EXTRA_IS_PREVIEW, true)
                    if (!previewCode.isNullOrBlank()) {
                        putExtra(EXTRA_PREVIEW_CODE, previewCode.trim())
                    }
                }
            }
        }
    }
}
