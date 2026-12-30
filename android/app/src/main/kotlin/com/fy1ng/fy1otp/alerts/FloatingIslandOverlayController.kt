package com.fy1ng.fy1otp.alerts

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import com.fy1ng.fy1otp.core.IncomingOtp
import kotlin.math.abs

/**
 * Tier 3 opt-in top-notch floating island capsule rendered with lightweight native Android Views
 * (zero Compose inside background service, zero private vendor whitelists).
 *
 * Implements L2 Pre-Review B4 contracts:
 * - Single cached WindowContext bound to DEFAULT_DISPLAY on API 30+/31+
 * - Safe placement cleanly below `statusBars() | displayCutout()` + clamped userOffsetDp (0..48dp)
 * - Window flags: TYPE_APPLICATION_OVERLAY, FLAG_SECURE | FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL
 * - Tapping capsule delegates clipboard write to [CopyOtpActivity] for guaranteed foreground focus
 */
class FloatingIslandOverlayController(
    context: Context,
    private val onUserDismissed: (otpId: String, isPreview: Boolean) -> Unit = { _, _ -> },
    private val elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()

    // B4: Create and reuse ONE WindowContext for overlay lifecycle
    @Volatile
    private var cachedWindowContext: Context? = null

    private var activeView: View? = null
    private var activeOtpId: String? = null
    private var activeIsPreview: Boolean = false
    private var activeExpiresAtElapsedMs: Long = 0L
    private var activeCountdownView: TextView? = null
    private var activeActionPillView: TextView? = null
    private var tapHandled: Boolean = false
    private var copyFeedbackInFlight: Boolean = false

    private val countdownTickRunnable = object : Runnable {
        override fun run() {
            val otpId = activeOtpId ?: return
            val remainingMs = activeExpiresAtElapsedMs - elapsedRealtimeProvider()
            if (remainingMs <= 0L) {
                removeActiveViewImmediate(notifyUserDismiss = false)
                return
            }
            activeCountdownView?.text = formatCountdownMmSs(remainingMs)
            mainHandler.postDelayed(this, COUNTDOWN_INTERVAL_MS)
        }
    }

    /**
     * Attempts to show the floating island capsule for [otp].
     * Returns true if overlay permission is currently granted and display was scheduled/attached;
     * invokes [onAttachFailed] if WindowManager.addView fails (e.g. permission revoked mid-flight).
     */
    fun show(
        otp: IncomingOtp,
        userOffsetDp: Int = DEFAULT_USER_OFFSET_DP,
        isPreview: Boolean = false,
        onAttachFailed: (() -> Unit)? = null,
    ): Boolean {
        if (!canDrawOverlaysSafely()) {
            return false
        }
        runOnMain {
            showOnMain(
                otp = otp,
                userOffsetDp = userOffsetDp,
                isPreview = isPreview,
                onAttachFailed = onAttachFailed,
            )
        }
        return true
    }

    fun dismiss(otpId: String) {
        val targetId = otpId.trim()
        if (targetId.isEmpty()) return
        runOnMain {
            if (activeOtpId == targetId && !copyFeedbackInFlight) {
                removeActiveViewImmediate(notifyUserDismiss = false)
            }
        }
    }

    fun dismissAll() {
        runOnMain {
            removeActiveViewImmediate(notifyUserDismiss = false)
        }
    }

    fun isShowing(otpId: String? = null): Boolean {
        return synchronized(stateLock) {
            if (activeView == null) {
                false
            } else if (otpId == null) {
                true
            } else {
                activeOtpId == otpId
            }
        }
    }

    private fun canDrawOverlaysSafely(): Boolean {
        return try {
            Settings.canDrawOverlays(appContext)
        } catch (_: Throwable) {
            false
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    /**
     * B4 WindowContext helper:
     * - API 31+: appContext.createWindowContext(display, TYPE_APPLICATION_OVERLAY, null)
     * - API 30:  appContext.createDisplayContext(display).createWindowContext(TYPE_APPLICATION_OVERLAY, null)
     * - API 26-29: appContext
     */
    private fun getOrCreateOverlayWindowContext(): Context {
        cachedWindowContext?.let { return it }
        return synchronized(stateLock) {
            cachedWindowContext?.let { return@synchronized it }
            val created = try {
                val dm = appContext.getSystemService(DisplayManager::class.java)
                val defaultDisplay = dm?.getDisplay(Display.DEFAULT_DISPLAY)
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && defaultDisplay != null -> {
                        appContext.createWindowContext(
                            defaultDisplay,
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                            null,
                        )
                    }
                    Build.VERSION.SDK_INT == Build.VERSION_CODES.R && defaultDisplay != null -> {
                        appContext.createDisplayContext(defaultDisplay).createWindowContext(
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                            null,
                        )
                    }
                    else -> appContext
                }
            } catch (_: Throwable) {
                appContext
            }
            cachedWindowContext = created
            created
        }
    }

    private fun resolveOverlayWindowManager(windowCtx: Context): WindowManager? {
        return windowCtx.getSystemService(WindowManager::class.java)
            ?: appContext.getSystemService(WindowManager::class.java)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOnMain(
        otp: IncomingOtp,
        userOffsetDp: Int,
        isPreview: Boolean,
        onAttachFailed: (() -> Unit)?,
    ) {
        if (!canDrawOverlaysSafely()) {
            onAttachFailed?.invoke()
            return
        }

        // Remove any previous capsule cleanly before attaching the new one.
        removeActiveViewImmediate(notifyUserDismiss = false)

        val windowCtx = getOrCreateOverlayWindowContext()
        val wm = resolveOverlayWindowManager(windowCtx)
        if (wm == null) {
            onAttachFailed?.invoke()
            return
        }

        val density = windowCtx.resources.displayMetrics.density.coerceAtLeast(1f)
        val safeTopY = computeRuntimeSafeTopY(windowCtx, wm, userOffsetDp, density)

        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_SECURE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = safeTopY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // We explicitly place `y` below statusBars() | displayCutout(), so disable
                // automatic status-bar inset double-shifting.
                fitInsetsTypes = 0
            }
            title = "Fy1OTP Island"
        }

        val built = buildCapsuleView(windowCtx, otp, isPreview, density)
        val capsuleRoot = built.root

        try {
            wm.addView(capsuleRoot, layoutParams)
        } catch (_: Throwable) {
            onAttachFailed?.invoke()
            return
        }

        synchronized(stateLock) {
            activeView = capsuleRoot
            activeOtpId = otp.id
            activeIsPreview = isPreview
            activeExpiresAtElapsedMs = otp.expiresAtElapsedMs
            activeCountdownView = built.countdownView
            activeActionPillView = built.actionPillView
            tapHandled = false
            copyFeedbackInFlight = false
        }

        // Subtle entrance slide + fade
        capsuleRoot.alpha = 0f
        capsuleRoot.translationY = -dpToPx(14f, density).toFloat()
        capsuleRoot.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(ENTRANCE_ANIM_MS)
            .setInterpolator(DecelerateInterpolator())
            .start()

        // Start live 1s countdown on main looper
        mainHandler.removeCallbacks(countdownTickRunnable)
        val initialRemainingMs = (otp.expiresAtElapsedMs - elapsedRealtimeProvider()).coerceAtLeast(0L)
        built.countdownView.text = formatCountdownMmSs(initialRemainingMs)
        if (initialRemainingMs > 0L) {
            mainHandler.postDelayed(countdownTickRunnable, COUNTDOWN_INTERVAL_MS)
        } else {
            removeActiveViewImmediate(notifyUserDismiss = false)
        }
    }

    private data class BuiltCapsuleViews(
        val root: LinearLayout,
        val countdownView: TextView,
        val actionPillView: TextView,
    )

    @SuppressLint("ClickableViewAccessibility")
    private fun buildCapsuleView(
        ctx: Context,
        otp: IncomingOtp,
        isPreview: Boolean,
        density: Float,
    ): BuiltCapsuleViews {
        val displayIssuer = otp.issuer.trim()
            .ifEmpty { otp.sourceLabel.trim() }
            .ifEmpty { "Fy1OTP" }

        val capsuleBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(24f, density).toFloat()
            setColor(COLOR_CAPSULE_BG)
            setStroke(dpToPx(1f, density), COLOR_CAPSULE_BORDER)
        }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = capsuleBg
            elevation = dpToPx(10f, density).toFloat()
            setPadding(
                dpToPx(14f, density),
                dpToPx(8f, density),
                dpToPx(6f, density),
                dpToPx(8f, density),
            )
            minimumHeight = dpToPx(48f, density)
            isClickable = true
            isFocusable = false
            contentDescription = "$displayIssuer 验证码 ${otp.code}，点击复制"
        }

        // Brand accent dot (#38BDF8 matching Fy1OTP squircle logo)
        val accentDot = View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(COLOR_ACCENT_DOT)
            }
            layoutParams = LinearLayout.LayoutParams(
                dpToPx(8f, density),
                dpToPx(8f, density),
            ).apply {
                marginEnd = dpToPx(10f, density)
            }
        }
        root.addView(accentDot)

        // Middle column: [Issuer · mm:ss] on top, bold monospace OTP code below
        val textColumn = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dpToPx(10f, density)
            }
        }

        val metaRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val issuerView = TextView(ctx).apply {
            text = displayIssuer
            setTextColor(COLOR_ISSUER_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dpToPx(124f, density)
        }
        metaRow.addView(issuerView)

        val dotSeparator = TextView(ctx).apply {
            text = " · "
            setTextColor(COLOR_SEPARATOR_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
        }
        metaRow.addView(dotSeparator)

        val countdownView = TextView(ctx).apply {
            text = formatCountdownMmSs(
                (otp.expiresAtElapsedMs - elapsedRealtimeProvider()).coerceAtLeast(0L)
            )
            setTextColor(COLOR_ACCENT_DOT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            maxLines = 1
        }
        metaRow.addView(countdownView)
        textColumn.addView(metaRow)

        val codeView = TextView(ctx).apply {
            text = otp.code
            setTextColor(COLOR_CODE_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            letterSpacing = 0.08f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dpToPx(188f, density)
        }
        textColumn.addView(codeView)
        root.addView(textColumn)

        // Compact copy pill ("复制" -> flashes green "已复制" on tap)
        val actionPillView = TextView(ctx).apply {
            text = "复制"
            setTextColor(COLOR_COPY_PILL_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpToPx(12f, density).toFloat()
                setColor(COLOR_COPY_PILL_BG)
            }
            setPadding(
                dpToPx(9f, density),
                dpToPx(4f, density),
                dpToPx(9f, density),
                dpToPx(4f, density),
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dpToPx(2f, density)
            }
        }
        root.addView(actionPillView)

        // 36dp close "×" button (dismiss without copying or marking read)
        val closeButton = TextView(ctx).apply {
            text = "×"
            setTextColor(COLOR_CLOSE_ICON)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            contentDescription = "关闭验证码悬浮胶囊"
            isClickable = true
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(
                dpToPx(36f, density),
                dpToPx(36f, density),
            )
            setOnClickListener {
                if (tapHandled) return@setOnClickListener
                tapHandled = true
                animateDismissAndRemove(notifyUserDismiss = true)
            }
        }
        root.addView(closeButton)

        // Body gesture detector: single tap copies via CopyOtpActivity; upward swipe dismisses.
        val touchSlop = try {
            ViewConfiguration.get(ctx).scaledTouchSlop
        } catch (_: Throwable) {
            dpToPx(8f, density)
        }
        val swipeDismissThresholdPx = dpToPx(SWIPE_UP_DISMISS_DP, density).toFloat()
        var downY = 0f
        var downX = 0f
        var dragging = false

        root.setOnTouchListener { view, event ->
            if (tapHandled) return@setOnTouchListener true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - downY
                    val dx = event.rawX - downX
                    if (!dragging && (abs(dy) > touchSlop || abs(dx) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging && dy < 0f) {
                        // Track upward swipe smoothly
                        view.translationY = dy.coerceAtLeast(-swipeDismissThresholdPx * 1.5f)
                        view.alpha = (1f + dy / (swipeDismissThresholdPx * 2.2f)).coerceIn(0.35f, 1f)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dy = event.rawY - downY
                    if (dragging && dy <= -swipeDismissThresholdPx) {
                        tapHandled = true
                        animateDismissAndRemove(notifyUserDismiss = true)
                    } else if (!dragging) {
                        tapHandled = true
                        onCapsuleTapped(otp, isPreview, density)
                    } else {
                        // Spring back cleanly
                        view.animate()
                            .translationY(0f)
                            .alpha(1f)
                            .setDuration(140L)
                            .start()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.animate()
                        .translationY(0f)
                        .alpha(1f)
                        .setDuration(120L)
                        .start()
                    true
                }
                else -> false
            }
        }

        return BuiltCapsuleViews(
            root = root,
            countdownView = countdownView,
            actionPillView = actionPillView,
        )
    }

    private fun onCapsuleTapped(
        otp: IncomingOtp,
        isPreview: Boolean,
        density: Float,
    ) {
        // Launch CopyOtpActivity so clipboard write ALWAYS holds real foreground window focus
        // (even on strict HyperOS / OriginOS background clipboard restrictions).
        val launchedOrCopied = executeCapsuleTapCopyAction(
            launchCopyActivity = {
                val copyIntent = CopyOtpActivity.createIntent(
                    context = appContext,
                    otpId = otp.id,
                    isPreview = isPreview,
                    previewCode = if (isPreview) otp.code else null,
                )
                appContext.startActivity(copyIntent)
            },
            isPreview = isPreview,
            previewDirectClipboardWrite = {
                SensitiveClipboard.writeToClipboard(appContext, otp.code)
            },
        )

        if (!launchedOrCopied) {
            // Honest state: never flash "已复制" if neither trampoline launch nor preview fallback succeeded.
            tapHandled = false
            copyFeedbackInFlight = false
            return
        }

        copyFeedbackInFlight = true
        mainHandler.removeCallbacks(countdownTickRunnable)

        // Flash brief "已复制" pill feedback (~450ms) then smoothly dismiss.
        activeActionPillView?.apply {
            text = "已复制"
            setTextColor(COLOR_COPIED_PILL_FG)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpToPx(12f, density).toFloat()
                setColor(COLOR_COPIED_PILL_BG)
            }
        }

        val targetOtpId = otp.id
        mainHandler.postDelayed({
            if (activeOtpId == targetOtpId) {
                animateDismissAndRemove(notifyUserDismiss = false)
            }
        }, COPIED_FEEDBACK_HOLD_MS)
    }

    private fun animateDismissAndRemove(notifyUserDismiss: Boolean) {
        mainHandler.removeCallbacks(countdownTickRunnable)
        val view = activeView
        if (view == null) {
            removeActiveViewImmediate(notifyUserDismiss = notifyUserDismiss)
            return
        }
        val density = view.resources.displayMetrics.density.coerceAtLeast(1f)
        val capturedOtpId = activeOtpId
        val capturedPreview = activeIsPreview
        view.animate()
            .alpha(0f)
            .translationY(-dpToPx(18f, density).toFloat())
            .setDuration(DISMISS_ANIM_MS)
            .withEndAction {
                if (activeView === view) {
                    removeActiveViewImmediate(notifyUserDismiss = false)
                }
                if (notifyUserDismiss && !capturedOtpId.isNullOrBlank()) {
                    try {
                        onUserDismissed(capturedOtpId, capturedPreview)
                    } catch (_: Throwable) {
                    }
                }
            }
            .start()
    }

    private fun removeActiveViewImmediate(notifyUserDismiss: Boolean) {
        mainHandler.removeCallbacks(countdownTickRunnable)
        val viewToRemove: View?
        val dismissedOtpId: String?
        val dismissedPreview: Boolean
        synchronized(stateLock) {
            viewToRemove = activeView
            dismissedOtpId = activeOtpId
            dismissedPreview = activeIsPreview
            activeView = null
            activeOtpId = null
            activeIsPreview = false
            activeExpiresAtElapsedMs = 0L
            activeCountdownView = null
            activeActionPillView = null
            tapHandled = false
            copyFeedbackInFlight = false
        }
        if (viewToRemove != null) {
            try {
                viewToRemove.animate().cancel()
            } catch (_: Throwable) {
            }
            val wm = resolveOverlayWindowManager(cachedWindowContext ?: appContext)
            try {
                wm?.removeViewImmediate(viewToRemove)
            } catch (_: Throwable) {
                // View may already be detached or overlay permission revoked mid-flight.
            }
        }
        if (notifyUserDismiss && !dismissedOtpId.isNullOrBlank()) {
            try {
                onUserDismissed(dismissedOtpId, dismissedPreview)
            } catch (_: Throwable) {
            }
        }
    }

    private fun computeRuntimeSafeTopY(
        windowCtx: Context,
        wm: WindowManager,
        userOffsetDp: Int,
        density: Float,
    ): Int {
        val resStatusBarHeight = readStatusBarHeightPx(windowCtx, density)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insetTop = try {
                val insets = wm.maximumWindowMetrics.windowInsets
                insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()
                ).top
            } catch (_: Throwable) {
                0
            }
            computeSafeOverlayY(
                statusBarHeightPx = maxOf(resStatusBarHeight, insetTop),
                cutoutSafeTopPx = insetTop,
                userOffsetDp = userOffsetDp,
                density = density,
            )
        } else {
            val cutoutTop = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val dm = appContext.getSystemService(DisplayManager::class.java)
                    dm?.getDisplay(Display.DEFAULT_DISPLAY)?.cutout?.safeInsetTop ?: 0
                } catch (_: Throwable) {
                    0
                }
            } else {
                0
            }
            computeSafeOverlayY(
                statusBarHeightPx = resStatusBarHeight,
                cutoutSafeTopPx = cutoutTop,
                userOffsetDp = userOffsetDp,
                density = density,
            )
        }
    }

    @SuppressLint("InternalInsetResource", "DiscouragedApi")
    private fun readStatusBarHeightPx(ctx: Context, density: Float): Int {
        return try {
            val resId = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (resId > 0) {
                ctx.resources.getDimensionPixelSize(resId)
            } else {
                dpToPx(24f, density)
            }
        } catch (_: Throwable) {
            dpToPx(24f, density)
        }
    }

    private fun dpToPx(dp: Float, density: Float): Int {
        return (dp * density + 0.5f).toInt()
    }

    companion object {
        const val MIN_USER_OFFSET_DP = 0
        const val MAX_USER_OFFSET_DP = 48
        const val DEFAULT_USER_OFFSET_DP = 6

        private const val COUNTDOWN_INTERVAL_MS = 1_000L
        private const val ENTRANCE_ANIM_MS = 180L
        private const val DISMISS_ANIM_MS = 170L
        private const val COPIED_FEEDBACK_HOLD_MS = 450L
        private const val SWIPE_UP_DISMISS_DP = 24f

        private val COLOR_CAPSULE_BG = Color.parseColor("#0D1017")
        private val COLOR_CAPSULE_BORDER = Color.parseColor("#334155")
        private val COLOR_ACCENT_DOT = Color.parseColor("#38BDF8")
        private val COLOR_CODE_TEXT = Color.parseColor("#FFFFFF")
        private val COLOR_ISSUER_TEXT = Color.parseColor("#CBD5E1")
        private val COLOR_SEPARATOR_TEXT = Color.parseColor("#64748B")
        private val COLOR_COPY_PILL_BG = Color.parseColor("#1E293B")
        private val COLOR_COPY_PILL_FG = Color.parseColor("#E0F2FE")
        private val COLOR_COPIED_PILL_BG = Color.parseColor("#15803D")
        private val COLOR_COPIED_PILL_FG = Color.parseColor("#FFFFFF")
        private val COLOR_CLOSE_ICON = Color.parseColor("#94A3B8")

        /**
         * Pure testable placement calculation:
         * places the capsule cleanly below `max(statusBarHeight, cutoutSafeTop)` plus userOffsetDp
         * clamped strictly to `0..48dp`, so it never overlaps punch-hole cameras or TYPE_STATUS_BAR.
         */
        fun computeSafeOverlayY(
            statusBarHeightPx: Int,
            cutoutSafeTopPx: Int,
            userOffsetDp: Int,
            density: Float,
        ): Int {
            val safeDensity = if (density > 0f) density else 1f
            val clampedOffsetDp = userOffsetDp.coerceIn(MIN_USER_OFFSET_DP, MAX_USER_OFFSET_DP)
            val userOffsetPx = (clampedOffsetDp * safeDensity + 0.5f).toInt().coerceAtLeast(0)
            val systemTopPx = maxOf(
                statusBarHeightPx.coerceAtLeast(0),
                cutoutSafeTopPx.coerceAtLeast(0),
            )
            return systemTopPx + userOffsetPx
        }

        /**
         * Pure testable capsule-tap dispatch helper: returns true ONLY when trampoline launch
         * succeeded or preview direct clipboard fallback returned true — preventing false "已复制"
         * feedback if startActivity throws on a real OTP.
         */
        internal fun executeCapsuleTapCopyAction(
            launchCopyActivity: () -> Unit,
            isPreview: Boolean,
            previewDirectClipboardWrite: () -> Boolean,
        ): Boolean {
            return try {
                launchCopyActivity()
                true
            } catch (_: Throwable) {
                if (isPreview) {
                    try {
                        previewDirectClipboardWrite()
                    } catch (_: Throwable) {
                        false
                    }
                } else {
                    false
                }
            }
        }

        /** Formats remaining milliseconds cleanly as tabular `mm:ss`. */
        fun formatCountdownMmSs(remainingMs: Long): String {
            val totalSeconds = ((remainingMs.coerceAtLeast(0L) + 999L) / 1_000L).toInt()
            val minutes = totalSeconds / 60
            val seconds = totalSeconds % 60
            return "%02d:%02d".format(minutes, seconds)
        }
    }
}
