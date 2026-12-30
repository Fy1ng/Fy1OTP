package com.fy1ng.fy1otp

import android.content.ClipDescription
import android.provider.Settings
import com.fy1ng.fy1otp.alerts.AlertDeliveryTier
import com.fy1ng.fy1otp.alerts.CopyOtpActivity
import com.fy1ng.fy1otp.alerts.CopyOtpExecutor
import com.fy1ng.fy1otp.alerts.CopyOtpOutcome
import com.fy1ng.fy1otp.alerts.FloatingIslandOverlayController
import com.fy1ng.fy1otp.alerts.LiveUpdateCapability
import com.fy1ng.fy1otp.alerts.LiveUpdateSupportStatus
import com.fy1ng.fy1otp.alerts.OtpActionBroadcastReceiver
import com.fy1ng.fy1otp.alerts.OtpAlertActionDelegate
import com.fy1ng.fy1otp.alerts.OtpAlertDecisionEngine
import com.fy1ng.fy1otp.alerts.OtpAlertDispatcher
import com.fy1ng.fy1otp.alerts.OtpAlertSettings
import com.fy1ng.fy1otp.alerts.OtpAutoClipboardCoordinator
import com.fy1ng.fy1otp.alerts.OtpNotificationSlotPool
import com.fy1ng.fy1otp.alerts.SensitiveClipboard
import com.fy1ng.fy1otp.alerts.decideTier1ShortCriticalText
import com.fy1ng.fy1otp.core.AppPreferences
import com.fy1ng.fy1otp.core.IncomingOtp
import com.fy1ng.fy1otp.core.IncomingOtpSource
import com.fy1ng.fy1otp.core.RomGuide
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OtpAlertEngineTest {

    private fun sampleOtp(
        id: String = "otp-1",
        code: String = "482910",
        issuer: String = "GitHub",
        sourceLabel: String = "邮箱",
        channel: String = "email",
    ): IncomingOtp {
        return IncomingOtp(
            id = id,
            code = code,
            channel = channel,
            issuer = issuer,
            sourceLabel = sourceLabel,
            sender = "noreply@github.com",
            snippet = "Your verification code is $code",
            simulated = false,
            fromSpam = false,
            sourceDeviceId = "",
            source = IncomingOtpSource.SERVER_WS,
            receivedAtWallMs = 1_700_000_000_000L,
            expiresAtWallMs = 1_700_000_300_000L,
            expiresAtElapsedMs = 300_000L,
            localImapRef = null,
        )
    }

    // -------------------------------------------------------------------------
    // 1. shortCriticalText decision (6-digit vs 7-digit vs 8-digit no truncation!)
    // -------------------------------------------------------------------------

    @Test
    fun shortCriticalTextShowsUpToSevenCharsAndNeverTruncatesEightDigitCodes() {
        assertEquals("482910", decideTier1ShortCriticalText("482910"))
        assertEquals("1234", decideTier1ShortCriticalText("1234"))
        assertEquals("1234567", decideTier1ShortCriticalText("1234567"))
        // 8-digit code MUST NEVER be truncated to a wrong 7-digit prefix!
        val eightDigitResult = decideTier1ShortCriticalText("12345678")
        assertEquals("验证码", eightDigitResult)
        assertFalse(eightDigitResult!!.contains("1234567"))
        assertEquals("验证码", decideTier1ShortCriticalText("ABCD-1234"))
        assertEquals("482910", decideTier1ShortCriticalText("  482910  "))
        assertNull(decideTier1ShortCriticalText(""))
        assertNull(decideTier1ShortCriticalText("   "))
    }

    // -------------------------------------------------------------------------
    // 2. Dynamic LiveUpdateCapability probing (zero hardcoded OEM promises)
    // -------------------------------------------------------------------------

    @Test
    fun liveUpdateCapabilityProbesAllFourStatesDynamically() {
        var permissionChecked = false
        val belowAndroid16 = LiveUpdateCapability.evaluate(
            sdkInt = 35,
            isPermissionDeclaredBySystem = {
                permissionChecked = true
                true
            },
            canPostPromotedNotifications = { true },
        )
        assertEquals(LiveUpdateSupportStatus.UNSUPPORTED_OS, belowAndroid16.status)
        assertEquals(LiveUpdateCapability.MSG_UNSUPPORTED_OS, belowAndroid16.summary)
        assertFalse(belowAndroid16.canOpenPromotionSettings)
        assertFalse("Should short-circuit below API 36", permissionChecked)

        val romNotExposed = LiveUpdateCapability.evaluate(
            sdkInt = 36,
            isPermissionDeclaredBySystem = { false },
            canPostPromotedNotifications = { true },
        )
        assertEquals(LiveUpdateSupportStatus.ROM_NOT_EXPOSED, romNotExposed.status)
        assertEquals(LiveUpdateCapability.MSG_ROM_NOT_EXPOSED, romNotExposed.summary)
        assertFalse(romNotExposed.canOpenPromotionSettings)

        val disabledByUser = LiveUpdateCapability.evaluate(
            sdkInt = 36,
            isPermissionDeclaredBySystem = { true },
            canPostPromotedNotifications = { false },
        )
        assertEquals(LiveUpdateSupportStatus.DISABLED_BY_USER, disabledByUser.status)
        assertTrue(disabledByUser.canOpenPromotionSettings)

        val enabled = LiveUpdateCapability.evaluate(
            sdkInt = 36,
            isPermissionDeclaredBySystem = { true },
            canPostPromotedNotifications = { true },
        )
        assertEquals(LiveUpdateSupportStatus.ENABLED, enabled.status)
        assertTrue(enabled.canOpenPromotionSettings)
    }

    // -------------------------------------------------------------------------
    // 3. B3 hasPromotableCharacteristics()==false non-ongoing fallback & B4 rule
    // -------------------------------------------------------------------------

    @Test
    fun tier1PromotesWhenCharacteristicsPassAndFallsBackToNonOngoingTier2WhenFalse() {
        val otp6 = sampleOtp(code = "482910", issuer = "Cloudflare")
        val settings = OtpAlertSettings(
            nativeLiveUpdatesEnabled = true,
            floatingIslandEnabled = false,
            lockScreenMaskCode = true,
        )

        val promoted = OtpAlertDecisionEngine.resolveNotificationPlan(
            otp = otp6,
            settings = settings,
            sdkInt = 36,
            canPostPromotedNotifications = true,
            tier1HasPromotableCharacteristics = { true },
            overlayShown = false,
        )
        assertEquals(AlertDeliveryTier.TIER1_LIVE_UPDATE, promoted.tier)
        assertTrue(promoted.ongoing)
        assertFalse(promoted.autoCancel)
        assertTrue(promoted.requestPromotedOngoing)
        assertEquals("482910", promoted.shortCriticalText)
        assertFalse(promoted.fellBackFromUnpromotableTier1)
        assertTrue(promoted.lockScreenPrivate)
        assertFalse(
            "Lock-screen publicVersion MUST NEVER contain the OTP code",
            promoted.publicTitle.contains(otp6.code) || promoted.publicText.contains(otp6.code),
        )

        // CRITICAL B3: hasPromotableCharacteristics() == false -> MUST rebuild as dismissible Tier 2!
        val fallback = OtpAlertDecisionEngine.resolveNotificationPlan(
            otp = otp6,
            settings = settings,
            sdkInt = 36,
            canPostPromotedNotifications = true,
            tier1HasPromotableCharacteristics = { false },
            overlayShown = false,
        )
        assertEquals(AlertDeliveryTier.TIER2_STANDARD_HEADS_UP, fallback.tier)
        assertFalse("B3 fallback MUST NOT stay ongoing", fallback.ongoing)
        assertTrue("B3 fallback MUST be auto-cancel dismissible", fallback.autoCancel)
        assertFalse("B3 fallback MUST strip promotion flag", fallback.requestPromotedOngoing)
        assertNull("B3 fallback MUST strip shortCriticalText", fallback.shortCriticalText)
        assertTrue(fallback.fellBackFromUnpromotableTier1)
        assertFalse("Without overlay, Tier 2 must remain non-silent heads-up", fallback.silent)

        // 8-digit Tier 1 uses "验证码" instead of truncating
        val otp8 = sampleOtp(code = "87654321", issuer = "Bank")
        val promoted8 = OtpAlertDecisionEngine.resolveNotificationPlan(
            otp = otp8,
            settings = settings,
            sdkInt = 36,
            canPostPromotedNotifications = true,
            tier1HasPromotableCharacteristics = { true },
            overlayShown = false,
        )
        assertEquals("验证码", promoted8.shortCriticalText)
        assertEquals("Bank · 87654321", promoted8.contentTitle)
    }

    @Test
    fun b4RuleStillPostsBackupNotificationWhenFloatingIslandOverlayIsShown() {
        val otp = sampleOtp(code = "519204")
        val settings = OtpAlertSettings(
            nativeLiveUpdatesEnabled = false,
            floatingIslandEnabled = true,
            lockScreenMaskCode = false,
        )

        val withOverlay = OtpAlertDecisionEngine.resolveNotificationPlan(
            otp = otp,
            settings = settings,
            sdkInt = 35,
            canPostPromotedNotifications = false,
            tier1HasPromotableCharacteristics = { false },
            overlayShown = true,
        )
        assertEquals(AlertDeliveryTier.TIER2_STANDARD_HEADS_UP, withOverlay.tier)
        assertFalse(withOverlay.ongoing)
        assertTrue(withOverlay.autoCancel)
        assertTrue(
            "When Tier 3 capsule is visible, Tier 2 shade backup may stay silent to avoid double banner",
            withOverlay.silent,
        )
        assertFalse(withOverlay.lockScreenPrivate)

        val withoutOverlay = OtpAlertDecisionEngine.resolveNotificationPlan(
            otp = otp,
            settings = settings,
            sdkInt = 35,
            canPostPromotedNotifications = false,
            tier1HasPromotableCharacteristics = { false },
            overlayShown = false,
        )
        assertFalse("Without overlay, Tier 2 must alert loudly as heads-up", withoutOverlay.silent)
    }

    // -------------------------------------------------------------------------
    // 4. 3-slot notification ID pool (24001..24003) & LRU eviction
    // -------------------------------------------------------------------------

    @Test
    fun slotPoolAllocatesDistinctSlotsForConcurrentOtpsAndEvictsLruAboveThree() {
        val pool = OtpNotificationSlotPool()

        val s1 = pool.allocate("otp-a")
        val s2 = pool.allocate("otp-b")
        val s3 = pool.allocate("otp-c")

        assertEquals(24001, s1.notificationId)
        assertNull(s1.evictedOtpId)
        assertEquals(24002, s2.notificationId)
        assertNull(s2.evictedOtpId)
        assertEquals(24003, s3.notificationId)
        assertNull(s3.evictedOtpId)
        assertEquals(3, pool.activeCount())

        // Touch otp-a again -> reuses 24001 and promotes otp-a to MRU, so otp-b becomes LRU
        val refreshA = pool.allocate("otp-a")
        assertEquals(24001, refreshA.notificationId)
        assertNull(refreshA.evictedOtpId)

        // 4th concurrent OTP evicts LRU (otp-b at 24002), leaving otp-c and otp-a intact
        val s4 = pool.allocate("otp-d")
        assertEquals(24002, s4.notificationId)
        assertEquals("otp-b", s4.evictedOtpId)
        assertNull(pool.notificationIdFor("otp-b"))
        assertEquals(24001, pool.notificationIdFor("otp-a"))
        assertEquals(24003, pool.notificationIdFor("otp-c"))
        assertEquals(24002, pool.notificationIdFor("otp-d"))

        // Distinct PendingIntent request codes across all 3 slots prevent EXTRA_OTP_ID overwrite
        val allReqCodes = OtpNotificationSlotPool.DEFAULT_SLOT_IDS.flatMap { slot ->
            listOf(
                OtpAlertDispatcher.copyRequestCode(slot),
                OtpAlertDispatcher.markReadRequestCode(slot),
                OtpAlertDispatcher.deleteRequestCode(slot),
            )
        }
        assertEquals("All 9 PendingIntent request codes must be unique", 9, allReqCodes.toSet().size)

        // Release frees exact slot for immediate reuse without eviction
        assertEquals(24003, pool.release("otp-c"))
        assertNull(pool.release("otp-c"))
        val s5 = pool.allocate("otp-e")
        assertEquals(24003, s5.notificationId)
        assertNull(s5.evictedOtpId)

        val allReleased = pool.releaseAll()
        assertEquals(setOf(24001, 24002, 24003), allReleased.toSet())
        assertEquals(0, pool.activeCount())
    }

    // -------------------------------------------------------------------------
    // 5. Sensitive clipboard ClipDescription extras & Toast SDK gating
    // -------------------------------------------------------------------------

    @Test
    fun sensitiveClipboardSpecMarksAndroidExtraIsSensitiveAndGatesToastByApi33() {
        val spec = SensitiveClipboard.buildSpec("639184")
        assertEquals("Fy1OTP 验证码", spec.label)
        assertEquals("639184", spec.text)
        assertEquals(true, spec.booleanExtras["android.content.extra.IS_SENSITIVE"])
        assertEquals(true, spec.booleanExtras[ClipDescription.EXTRA_IS_SENSITIVE])

        // Auto-clipboard mode omits EXTRA_IS_SENSITIVE so Android 13+ IME suggestion bars display plaintext
        val plaintextSpec = SensitiveClipboard.buildSpec("739204", markSensitive = false)
        assertEquals("Fy1OTP 验证码", plaintextSpec.label)
        assertEquals("739204", plaintextSpec.text)
        assertTrue(
            "Plaintext auto-copy spec MUST NOT attach EXTRA_IS_SENSITIVE",
            plaintextSpec.booleanExtras.isEmpty(),
        )

        assertTrue(SensitiveClipboard.shouldShowCopyToast(sdkInt = 26))
        assertTrue(SensitiveClipboard.shouldShowCopyToast(sdkInt = 32))
        assertFalse(SensitiveClipboard.shouldShowCopyToast(sdkInt = 33))
        assertFalse(SensitiveClipboard.shouldShowCopyToast(sdkInt = 36))
    }

    @Test
    fun autoClipboardCoordinatorHandlesEmailSourcesToggleDedupeBoundariesAndExceptions() {
        // Default preference is ON
        assertTrue(AppPreferences().autoCopyEmailOtpToClipboard)
        assertTrue(OtpAlertSettings.fromPreferences(AppPreferences()).autoCopyEmailOtpToClipboard)

        val coordinator = OtpAutoClipboardCoordinator(maxTrackedIds = 2)
        val written = mutableListOf<Pair<String, Boolean>>()
        val enabledSettings = OtpAlertSettings(autoCopyEmailOtpToClipboard = true)
        val disabledSettings = OtpAlertSettings(autoCopyEmailOtpToClipboard = false)

        // 1. Reverse-pushed email OTP -> writes trimmed plaintext with markSensitive = false
        val serverEmail = sampleOtp(id = "srv-email-1", code = "  739204  ", channel = "email")
        assertTrue(
            coordinator.tryAutoCopy(serverEmail, enabledSettings, isPreview = false) { code, sensitive ->
                written += code to sensitive
                true
            }
        )
        assertEquals(listOf("739204" to false), written)

        // 2. Duplicate replay of same otp.id -> ignored, never writes twice
        assertFalse(
            coordinator.tryAutoCopy(serverEmail, enabledSettings, isPreview = false) { code, sensitive ->
                written += code to sensitive
                true
            }
        )
        assertEquals(1, written.size)

        // 3. Standalone Local IMAP email OTP -> also auto-copied in plaintext
        val localImapOtp = sampleOtp(id = "imap-1", code = "519204", channel = "email")
            .copy(source = IncomingOtpSource.LOCAL_IMAP)
        assertTrue(
            coordinator.tryAutoCopy(localImapOtp, enabledSettings, isPreview = false) { code, sensitive ->
                written += code to sensitive
                true
            }
        )
        assertEquals(listOf("739204" to false, "519204" to false), written)

        // 4. Toggle OFF -> never writes clipboard
        val toggledOffOtp = sampleOtp(id = "srv-email-off", code = "112233", channel = "email")
        assertFalse(
            coordinator.tryAutoCopy(toggledOffOtp, disabledSettings, isPreview = false) { code, sensitive ->
                written += code to sensitive
                true
            }
        )
        assertEquals(2, written.size)

        // 5. Preview alert -> never overwrites user's clipboard
        val previewOtp = sampleOtp(id = "preview-1", code = "482910", channel = "email")
        assertFalse(
            coordinator.tryAutoCopy(previewOtp, enabledSettings, isPreview = true) { code, sensitive ->
                written += code to sensitive
                true
            }
        )
        assertEquals(2, written.size)

        // 6. SMS OTP from server -> skipped (Android/IME handles native SMS natively)
        val smsOtp = sampleOtp(id = "srv-sms-1", code = "888999", channel = "sms")
        assertFalse(
            coordinator.tryAutoCopy(smsOtp, enabledSettings, isPreview = false) { code, sensitive ->
                written += code to sensitive
                true
            }
        )
        assertEquals(2, written.size)

        // 7. Blank ID or blank code boundary -> skipped safely
        val blankCode = sampleOtp(id = "srv-blank", code = "   ", channel = "email")
        val blankId = sampleOtp(id = "  ", code = "123456", channel = "email")
        assertFalse(
            coordinator.tryAutoCopy(blankCode, enabledSettings, isPreview = false) { code, sensitive ->
                written += code to sensitive
                true
            }
        )
        assertFalse(
            coordinator.tryAutoCopy(blankId, enabledSettings, isPreview = false) { code, sensitive ->
                written += code to sensitive
                true
            }
        )
        assertEquals(2, written.size)

        // 8. OEM SecurityException on background clipboard write -> swallowed cleanly, returns false
        val deniedOtp = sampleOtp(id = "srv-denied", code = "654321", channel = "email")
        assertFalse(
            coordinator.tryAutoCopy(deniedOtp, enabledSettings, isPreview = false) { _, _ ->
                throw SecurityException("OEM denied background clipboard write")
            }
        )
        // Denied ID stays tracked so reconnect replay does not spam failures
        var retryAttempted = false
        assertFalse(
            coordinator.tryAutoCopy(deniedOtp, enabledSettings, isPreview = false) { _, _ ->
                retryAttempted = true
                true
            }
        )
        assertFalse(retryAttempted)

        // 9. Bounded tracking map (maxTrackedIds = 2): inserting srv-denied evicted srv-email-1 cleanly
        assertTrue(
            coordinator.tryAutoCopy(serverEmail, enabledSettings, isPreview = false) { code, sensitive ->
                written += code to sensitive
                true
            }
        )
        assertEquals(3, written.size)
    }

    // -------------------------------------------------------------------------
    // 6. RomGuide promotion & overlay settings Intent chains
    // -------------------------------------------------------------------------

    @Test
    fun romGuidePromotedNotificationAndOverlayIntentChainsFollowExactFallbackOrder() {
        val pkg = "com.fy1ng.fy1otp"

        val promoSpecs = RomGuide.buildPromotedNotificationIntentSpecs(pkg)
        assertEquals(3, promoSpecs.size)
        assertEquals(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS, promoSpecs[0].action)
        assertEquals(pkg, promoSpecs[0].stringExtras[Settings.EXTRA_APP_PACKAGE])

        assertEquals("android.settings.MANAGE_APP_PROMOTED_NOTIFICATIONS", promoSpecs[1].action)
        assertEquals("package:$pkg", promoSpecs[1].dataUri)
        assertEquals(pkg, promoSpecs[1].stringExtras[Settings.EXTRA_APP_PACKAGE])

        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, promoSpecs[2].action)
        assertEquals(pkg, promoSpecs[2].stringExtras[Settings.EXTRA_APP_PACKAGE])

        val overlaySpecs = RomGuide.buildOverlayPermissionIntentSpecs(pkg)
        assertEquals(2, overlaySpecs.size)
        assertEquals(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, overlaySpecs[0].action)
        assertEquals("package:$pkg", overlaySpecs[0].dataUri)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, overlaySpecs[1].action)
        assertEquals("package:$pkg", overlaySpecs[1].dataUri)
    }

    // -------------------------------------------------------------------------
    // 7. B4 Floating Island safe Y placement & countdown formatting
    // -------------------------------------------------------------------------

    @Test
    fun floatingIslandSafePlacementRespectsCutoutStatusBarAndClampsUserOffset() {
        // Cutout deeper than status bar -> uses cutout top + clamped userOffset
        val yCutout = FloatingIslandOverlayController.computeSafeOverlayY(
            statusBarHeightPx = 84,
            cutoutSafeTopPx = 112,
            userOffsetDp = 6,
            density = 3.0f,
        )
        assertEquals(112 + 18, yCutout)

        // Negative offset clamps to 0dp (never enters cutout/status bar!)
        val yMin = FloatingIslandOverlayController.computeSafeOverlayY(
            statusBarHeightPx = 90,
            cutoutSafeTopPx = 70,
            userOffsetDp = -20,
            density = 2.0f,
        )
        assertEquals(90, yMin)

        // Excessive offset clamps to 48dp
        val yMax = FloatingIslandOverlayController.computeSafeOverlayY(
            statusBarHeightPx = 80,
            cutoutSafeTopPx = 80,
            userOffsetDp = 200,
            density = 2.0f,
        )
        assertEquals(80 + 96, yMax)

        assertEquals("00:00", FloatingIslandOverlayController.formatCountdownMmSs(0L))
        assertEquals("00:01", FloatingIslandOverlayController.formatCountdownMmSs(1L))
        assertEquals("00:30", FloatingIslandOverlayController.formatCountdownMmSs(30_000L))
        assertEquals("05:00", FloatingIslandOverlayController.formatCountdownMmSs(300_000L))
    }

    // -------------------------------------------------------------------------
    // 8. B5 Process-kill RAM-miss recovery & BroadcastReceiver actions
    // -------------------------------------------------------------------------

    private class FakeAlertDelegate(
        private val ramCodes: Map<String, String> = emptyMap(),
        private val serverRecovery: suspend (String) -> String? = { null },
    ) : OtpAlertActionDelegate {
        val copiedIds = mutableListOf<String>()
        val markedReadIds = mutableListOf<String>()
        val dismissedLocalIds = mutableListOf<String>()
        var recoveryCalls = 0

        override fun resolveOtpCode(otpId: String): String? = ramCodes[otpId]

        override suspend fun recoverOtpCodeFromServer(otpId: String): String? {
            recoveryCalls++
            return serverRecovery(otpId)
        }

        override suspend fun onOtpCopied(otpId: String) {
            copiedIds += otpId
        }

        override suspend fun onOtpMarkedRead(otpId: String) {
            markedReadIds += otpId
        }

        override fun onOtpDismissedLocally(otpId: String) {
            dismissedLocalIds += otpId
        }
    }

    @Test
    fun copyOtpExecutorFastRamHitSkipsServerRecoveryAndMarksCopied() = runTest {
        val delegate = FakeAlertDelegate(ramCodes = mapOf("otp-ram" to "741852"))
        val clipboard = mutableListOf<String>()
        val executor = CopyOtpExecutor(recoveryTimeoutMs = 2_500L)

        val outcome = executor.execute(
            otpId = "otp-ram",
            isPreview = false,
            previewCode = null,
            delegate = delegate,
            writeClipboard = { clipboard += it; true },
        )

        assertEquals(
            CopyOtpOutcome.Copied(code = "741852", fromPreview = false, recoveredFromServer = false),
            outcome,
        )
        assertEquals(listOf("741852"), clipboard)
        assertEquals(listOf("otp-ram"), delegate.copiedIds)
        assertEquals(0, delegate.recoveryCalls)
        assertTrue(delegate.dismissedLocalIds.isEmpty())
    }

    @Test
    fun copyOtpExecutorProcessKillRamMissRecoversFromServerAndMarksCopied() = runTest {
        val delegate = FakeAlertDelegate(
            ramCodes = emptyMap(),
            serverRecovery = { id -> if (id == "otp-killed") "903412" else null },
        )
        val clipboard = mutableListOf<String>()
        val executor = CopyOtpExecutor(recoveryTimeoutMs = 2_500L)

        val outcome = executor.execute(
            otpId = "otp-killed",
            isPreview = false,
            previewCode = null,
            delegate = delegate,
            writeClipboard = { clipboard += it; true },
        )

        assertEquals(
            CopyOtpOutcome.Copied(code = "903412", fromPreview = false, recoveredFromServer = true),
            outcome,
        )
        assertEquals(listOf("903412"), clipboard)
        assertEquals(listOf("otp-killed"), delegate.copiedIds)
        assertEquals(1, delegate.recoveryCalls)
    }

    @Test
    fun copyOtpExecutorProcessKillMissNeverFakesSuccessOrMarksUsedWhenServerReturnsNullOrTimesOut() = runTest {
        // Case A: server returns null (expired or already used)
        val missDelegate = FakeAlertDelegate(
            ramCodes = emptyMap(),
            serverRecovery = { null },
        )
        val clipboardA = mutableListOf<String>()
        val executor = CopyOtpExecutor(recoveryTimeoutMs = 2_500L)

        val missOutcome = executor.execute(
            otpId = "otp-stale",
            isPreview = false,
            previewCode = null,
            delegate = missDelegate,
            writeClipboard = { clipboardA += it; true },
        )

        assertEquals(CopyOtpOutcome.StaleOrExpired("otp-stale"), missOutcome)
        assertTrue("MUST NOT write anything to clipboard on miss", clipboardA.isEmpty())
        assertTrue("MUST NOT mark used on miss", missDelegate.copiedIds.isEmpty())
        assertEquals(listOf("otp-stale"), missDelegate.dismissedLocalIds)

        // Case B: server hangs beyond 2.5s timeout
        val slowDelegate = FakeAlertDelegate(
            ramCodes = emptyMap(),
            serverRecovery = {
                delay(10_000L)
                "999999"
            },
        )
        val clipboardB = mutableListOf<String>()
        val timeoutOutcome = executor.execute(
            otpId = "otp-timeout",
            isPreview = false,
            previewCode = null,
            delegate = slowDelegate,
            writeClipboard = { clipboardB += it; true },
        )

        assertEquals(CopyOtpOutcome.StaleOrExpired("otp-timeout"), timeoutOutcome)
        assertTrue(clipboardB.isEmpty())
        assertTrue(slowDelegate.copiedIds.isEmpty())
        assertEquals(listOf("otp-timeout"), slowDelegate.dismissedLocalIds)

        // Case C: delegate null (e.g. keystore locked after process kill) -> invokes local fallback cancel
        val fallbackCancelled = mutableListOf<String>()
        val nullDelegateOutcome = executor.execute(
            otpId = "otp-null-delegate",
            isPreview = false,
            previewCode = null,
            delegate = null,
            writeClipboard = { true },
            onStaleDismissFallback = { fallbackCancelled += it },
        )
        assertEquals(CopyOtpOutcome.StaleOrExpired("otp-null-delegate"), nullDelegateOutcome)
        assertEquals(listOf("otp-null-delegate"), fallbackCancelled)
        assertEquals("验证码已过期或后台已重启，请打开应用查看", CopyOtpActivity.STALE_OTP_TOAST_MESSAGE)
    }

    @Test
    fun copyOtpExecutorPreviewModeCopiesLocallyWithoutCallingServerMarkRead() = runTest {
        val delegate = FakeAlertDelegate()
        val clipboard = mutableListOf<String>()
        val dismissedPreviews = mutableListOf<String>()
        val executor = CopyOtpExecutor()

        val outcome = executor.execute(
            otpId = "preview-123",
            isPreview = true,
            previewCode = "482910",
            delegate = delegate,
            writeClipboard = { clipboard += it; true },
            onStaleDismissFallback = { dismissedPreviews += it },
        )

        assertEquals(
            CopyOtpOutcome.Copied(code = "482910", fromPreview = true, recoveredFromServer = false),
            outcome,
        )
        assertEquals(listOf("482910"), clipboard)
        assertEquals(listOf("preview-123"), dismissedPreviews)
        assertTrue("Preview MUST NEVER call onOtpCopied / server mark-read", delegate.copiedIds.isEmpty())
        assertEquals(0, delegate.recoveryCalls)
    }

    @Test
    fun broadcastReceiverActionsRouteMarkReadAndDismissedAndProtectPreview() = runTest {
        val delegate = FakeAlertDelegate()
        val localCancelled = mutableListOf<String>()

        assertTrue(
            OtpActionBroadcastReceiver.handleBroadcastAction(
                action = OtpActionBroadcastReceiver.ACTION_MARK_READ,
                otpId = "otp-real-1",
                isPreview = false,
                delegate = delegate,
                onLocalFallbackCancel = { localCancelled += it },
            )
        )
        assertEquals(listOf("otp-real-1"), delegate.markedReadIds)

        assertTrue(
            OtpActionBroadcastReceiver.handleBroadcastAction(
                action = OtpActionBroadcastReceiver.ACTION_DISMISSED,
                otpId = "otp-real-2",
                isPreview = false,
                delegate = delegate,
                onLocalFallbackCancel = { localCancelled += it },
            )
        )
        assertEquals(listOf("otp-real-2"), delegate.dismissedLocalIds)
        assertEquals(listOf("otp-real-1"), delegate.markedReadIds)

        // Preview mark-read must NEVER invoke delegate.onOtpMarkedRead
        assertTrue(
            OtpActionBroadcastReceiver.handleBroadcastAction(
                action = OtpActionBroadcastReceiver.ACTION_MARK_READ,
                otpId = "preview-99",
                isPreview = true,
                delegate = delegate,
                onLocalFallbackCancel = { localCancelled += it },
            )
        )
        assertEquals(listOf("otp-real-1"), delegate.markedReadIds)
        assertEquals(listOf("preview-99"), localCancelled)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun copyOtpExecutorPostCopyScopeReturnsImmediatelyWithoutBlockingForegroundActivity() = runTest {
        val networkGate = CompletableDeferred<Unit>()
        val copiedIds = mutableListOf<String>()
        val slowPostCopyDelegate = object : OtpAlertActionDelegate {
            override fun resolveOtpCode(otpId: String): String? = "552819"
            override suspend fun recoverOtpCodeFromServer(otpId: String): String? = null
            override suspend fun onOtpCopied(otpId: String) {
                networkGate.await()
                copiedIds += otpId
            }
            override suspend fun onOtpMarkedRead(otpId: String) = Unit
            override fun onOtpDismissedLocally(otpId: String) = Unit
        }
        val clipboard = mutableListOf<String>()
        val executor = CopyOtpExecutor(postCopyScope = this)

        val outcome = executor.execute(
            otpId = "otp-fast-finish",
            isPreview = false,
            previewCode = null,
            delegate = slowPostCopyDelegate,
            writeClipboard = { clipboard += it; true },
        )

        // execute() MUST return immediately so CopyOtpActivity can finish() without blocking touches!
        assertEquals(
            CopyOtpOutcome.Copied(code = "552819", fromPreview = false, recoveredFromServer = false),
            outcome,
        )
        assertEquals(listOf("552819"), clipboard)
        assertTrue("Network mark-read still pending in background scope", copiedIds.isEmpty())

        networkGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("otp-fast-finish"), copiedIds)
    }

    @Test
    fun alertSettingsMapsDirectlyFromAppPreferences() {
        val prefs = AppPreferences(
            nativeLiveUpdatesEnabled = false,
            floatingIslandEnabled = true,
            floatingIslandOffsetDp = 18,
            lockScreenMaskCode = false,
            copyAutoMarksRead = false,
            autoCopyEmailOtpToClipboard = false,
        )
        val settings = OtpAlertSettings.fromPreferences(prefs)
        assertFalse(settings.nativeLiveUpdatesEnabled)
        assertTrue(settings.floatingIslandEnabled)
        assertEquals(18, settings.floatingIslandOffsetDp)
        assertFalse(settings.lockScreenMaskCode)
        assertFalse(settings.copyAutoMarksRead)
        assertFalse(settings.autoCopyEmailOtpToClipboard)
    }

    @Test
    fun notificationContentTextReflectsCopyAutoMarksReadInBothTier1AndTier2() {
        val otp = sampleOtp(code = "482910", issuer = "GitHub", sourceLabel = "邮箱")

        val tier1AutoMark = OtpAlertDecisionEngine.resolveNotificationPlan(
            otp = otp,
            settings = OtpAlertSettings(nativeLiveUpdatesEnabled = true, copyAutoMarksRead = true),
            sdkInt = 36,
            canPostPromotedNotifications = true,
            tier1HasPromotableCharacteristics = { true },
            overlayShown = false,
        )
        assertEquals("来自 邮箱 · 点击复制并标已读", tier1AutoMark.contentText)

        val tier1NoAutoMark = OtpAlertDecisionEngine.resolveNotificationPlan(
            otp = otp,
            settings = OtpAlertSettings(nativeLiveUpdatesEnabled = true, copyAutoMarksRead = false),
            sdkInt = 36,
            canPostPromotedNotifications = true,
            tier1HasPromotableCharacteristics = { true },
            overlayShown = false,
        )
        assertEquals("来自 邮箱 · 点击复制验证码", tier1NoAutoMark.contentText)

        val tier2NoAutoMark = OtpAlertDecisionEngine.resolveNotificationPlan(
            otp = otp,
            settings = OtpAlertSettings(nativeLiveUpdatesEnabled = false, copyAutoMarksRead = false),
            sdkInt = 35,
            canPostPromotedNotifications = false,
            tier1HasPromotableCharacteristics = { false },
            overlayShown = false,
        )
        assertEquals("来自 邮箱 · 点击复制验证码", tier2NoAutoMark.contentText)

        val previewPlan = OtpAlertDecisionEngine.resolveNotificationPlan(
            otp = otp,
            settings = OtpAlertSettings(copyAutoMarksRead = true),
            sdkInt = 35,
            canPostPromotedNotifications = false,
            tier1HasPromotableCharacteristics = { false },
            overlayShown = false,
            isPreview = true,
        )
        assertEquals("来自 邮箱 · 预览效果（点击仅复制，不标记已读）", previewPlan.contentText)
    }

    @Test
    fun floatingIslandCapsuleTapDoesNotFlashCopiedWhenRealActivityLaunchThrows() {
        // Real OTP: startActivity throws -> MUST return false (no false "已复制" flash, never calls preview write)
        var previewFallbackCalled = false
        val failedReal = FloatingIslandOverlayController.executeCapsuleTapCopyAction(
            launchCopyActivity = { throw SecurityException("background activity launch blocked") },
            isPreview = false,
            previewDirectClipboardWrite = {
                previewFallbackCalled = true
                true
            },
        )
        assertFalse(failedReal)
        assertFalse(previewFallbackCalled)

        // Real OTP: startActivity succeeds -> returns true
        val okReal = FloatingIslandOverlayController.executeCapsuleTapCopyAction(
            launchCopyActivity = { },
            isPreview = false,
            previewDirectClipboardWrite = { false },
        )
        assertTrue(okReal)

        // Preview OTP: startActivity throws -> falls back to direct preview clipboard write
        val okPreviewFallback = FloatingIslandOverlayController.executeCapsuleTapCopyAction(
            launchCopyActivity = { throw IllegalStateException("preview launch blocked") },
            isPreview = true,
            previewDirectClipboardWrite = { true },
        )
        assertTrue(okPreviewFallback)

        val failedPreviewFallback = FloatingIslandOverlayController.executeCapsuleTapCopyAction(
            launchCopyActivity = { throw IllegalStateException("preview launch blocked") },
            isPreview = true,
            previewDirectClipboardWrite = { false },
        )
        assertFalse(failedPreviewFallback)
    }
}
