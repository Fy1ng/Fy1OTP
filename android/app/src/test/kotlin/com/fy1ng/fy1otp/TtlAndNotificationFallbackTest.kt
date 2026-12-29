package com.fy1ng.fy1otp

import com.fy1ng.fy1otp.core.AppPreferences
import com.fy1ng.fy1otp.core.CredentialStorageBackend
import com.fy1ng.fy1otp.core.CredentialStore
import com.fy1ng.fy1otp.core.EnvelopeCipher
import com.fy1ng.fy1otp.core.Fy1OtpApiClient
import com.fy1ng.fy1otp.core.MonotonicClock
import com.fy1ng.fy1otp.core.NotificationMessageSlice
import com.fy1ng.fy1otp.core.NotificationRedactionKind
import com.fy1ng.fy1otp.core.OtpExtractor
import com.fy1ng.fy1otp.core.OtpRelayEngine
import com.fy1ng.fy1otp.core.PairedServerCredentials
import com.fy1ng.fy1otp.core.RelayEventStatus
import com.fy1ng.fy1otp.core.RomGuide
import com.fy1ng.fy1otp.core.SmsCaptureSource
import com.fy1ng.fy1otp.core.SmsIngestRequest
import com.fy1ng.fy1otp.core.SmsNotificationInspectResult
import com.fy1ng.fy1otp.core.SmsNotificationParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private class TestClock2(
    @Volatile var elapsedMs: Long = 10_000L,
    @Volatile var wallMs: Long = 1_798_500_000_000L,
) : MonotonicClock {
    override fun elapsedRealtimeMs(): Long = elapsedMs
    override fun currentWallTimeMs(): Long = wallMs
    fun advanceSeconds(sec: Long) {
        elapsedMs += sec * 1_000L
        wallMs += sec * 1_000L
    }
}

private class TestMemBackend2(
    var prefs: AppPreferences = AppPreferences(
        monitoringEnabled = true,
        notificationFallbackEnabled = true,
        deviceId = "and-notif01",
        deviceName = "vivo V2231A",
    )
) : CredentialStorageBackend {
    var enc: ByteArray? = null
    override fun loadPreferences(): AppPreferences = prefs
    override fun savePreferences(prefs: AppPreferences) {
        this.prefs = prefs
    }
    override fun readEncryptedFile(): ByteArray? = enc?.clone()
    override fun writeEncryptedFileAtomically(bytes: ByteArray) {
        enc = bytes.clone()
    }
    override fun deleteEncryptedFile() {
        enc = null
    }
}

private class TestCipher2 : EnvelopeCipher {
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply {
        init(256, SecureRandom())
    }.generateKey()

    override fun encrypt(plaintext: ByteArray): Pair<ByteArray, ByteArray> {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key)
        return c.iv to c.doFinal(plaintext)
    }

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return c.doFinal(ciphertext)
    }
}

class TtlAndNotificationFallbackTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun goldenTtlExtractionMatchesServerContract() {
        assertEquals(1800, OtpExtractor.extractTtlSeconds("【百度】验证码：599686（有效期30分钟）。"))
        assertEquals(300, OtpExtractor.extractTtlSeconds("【中国移动】验证码 482910，5分钟内有效。同一号码24小时内最多发送10条。"))
        assertEquals(600, OtpExtractor.extractTtlSeconds("【XX银行】如非本人操作请于24小时内致电客服冻结。您的验证码 391024，有效期10分钟。"))
        assertEquals(900, OtpExtractor.extractTtlSeconds("60秒后可重新获取，您的验证码 123456，15分钟内有效。"))
        assertEquals(900, OtpExtractor.extractTtlSeconds("You can request another code within 60 seconds. Your verification code is 123456, expires in 15 minutes."))
        assertEquals(600, OtpExtractor.extractTtlSeconds("同一账号24小时内有效请求最多5次。您的验证码 391024，有效期10分钟。"))
        assertEquals(3600, OtpExtractor.extractTtlSeconds("Your Adobe security code is 739205. This code expires in an hour."))
        assertEquals(1800, OtpExtractor.extractTtlSeconds("【示例】验证码 881234，半小时内有效。"))
        assertEquals(1800, OtpExtractor.extractTtlSeconds("Verification code: 881234, valid for half an hour."))
        assertEquals(5400, OtpExtractor.extractTtlSeconds("验证码 556677，有效期为1小时30分钟。"))
        assertEquals(5400, OtpExtractor.extractTtlSeconds("Code 556677 is valid for 1 hour and 30 minutes."))
        assertEquals(600, OtpExtractor.extractTtlSeconds("验证码 482910，十分钟内有效。"))
        assertEquals(600, OtpExtractor.extractTtlSeconds("確認用コード: 482910 (10分間有効)"))
        assertNull(OtpExtractor.extractTtlSeconds("赠送30天会员体验，验证码 482910，请勿转发。"))
        assertNull(OtpExtractor.extractTtlSeconds("验证码 482910，10秒后自动跳转，有效期10秒。"))
        assertEquals(86400, OtpExtractor.extractTtlSeconds("验证码 482910，有效期48小时。"))
        assertEquals(1800, OtpExtractor.extractTtlSeconds("【测试】验证码 112233，有效期３０分钟。"))
        assertEquals(600, OtpExtractor.extractTtlSeconds("【银行】本条验证码 334455，10分钟内有效，请勿泄露。"))
        assertEquals(1800, OtpExtractor.extractTtlSeconds("【政务】您的验证码 556688，有效期为：30分钟。"))

        // Notification-sourced brand title is preserved as issuer when allowSenderAsIssuer=true,
        // while generic titles like "信息" are rejected.
        val notifBrand = OtpExtractor.extractSms("Cloudflare", "Your verification code is 482910", allowSenderAsIssuer = true)
        assertTrue(notifBrand.found && notifBrand.outboundEligible)
        assertEquals("Cloudflare", notifBrand.issuer)

        val notifGeneric = OtpExtractor.extractSms("信息", "验证码 482910", allowSenderAsIssuer = true)
        assertTrue(notifGeneric.found && notifGeneric.outboundEligible)
        assertEquals("", notifGeneric.issuer)
    }

    @Test
    fun smsNotificationParserEnforcesStrictPackageAllowlist() {
        // Non-SMS chat/payment apps MUST be rejected strictly before touching extras.
        assertFalse(SmsNotificationParser.isAllowedSmsPackage("com.tencent.mm", "com.android.mms"))
        assertFalse(SmsNotificationParser.isAllowedSmsPackage("com.eg.android.AlipayGphone", "com.android.mms"))
        assertFalse(SmsNotificationParser.isAllowedSmsPackage("org.telegram.messenger", "com.android.mms"))
        assertFalse(SmsNotificationParser.isAllowedSmsPackage("com.fy1ng.fy1otp", "com.android.mms"))

        // Curated OEM SMS packages + dynamic default SMS app MUST be allowed.
        for (pkg in listOf(
            "com.android.mms",
            "com.android.mms.service",
            "com.vivo.mms",
            "com.miui.smsextra",
            "com.oplus.mms",
            "com.coloros.mms",
            "com.huawei.message",
            "com.hihonor.mms",
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
        )) {
            assertTrue("expected allowed SMS package $pkg", SmsNotificationParser.isAllowedSmsPackage(pkg, null))
        }
        assertTrue(SmsNotificationParser.isAllowedSmsPackage("com.custom.smsapp", "com.custom.smsapp"))
    }

    @Test
    fun smsNotificationParserExtractsOnlyLatestMessagingStyleMessageAndDetectsRedaction() {
        val now = 1_798_500_000_000L

        // Case 1: EXTRA_MESSAGES has old OTP at index 0 (-10m) and new OTP at index 1 (-2s) -> ONLY latest!
        val resLatest = SmsNotificationParser.inspectNotificationPayload(
            title = "百度",
            text = "2条新消息",
            bigText = "【百度】验证码: 111111\n【百度】验证码: 222222",
            subText = null,
            messagingMessages = listOf(
                NotificationMessageSlice("【百度】验证码: 111111", now - 600_000L),
                NotificationMessageSlice("【百度】验证码: 222222（有效期30分钟）", now - 2_000L),
            ),
            postTimeMs = now - 2_000L,
            nowMs = now,
        )
        assertTrue(resLatest is SmsNotificationInspectResult.CandidateMessage)
        val cand = resLatest as SmsNotificationInspectResult.CandidateMessage
        val ext = OtpExtractor.extractSms(cand.senderTitle, cand.body, allowSenderAsIssuer = true)
        assertEquals("222222", ext.code)
        assertEquals(1800, ext.ttlSeconds)

        // Case 2: Old OTP (-10m) followed by non-OTP login notice (-1s) -> MUST NOT extract old OTP 111111!
        val resNonOtpLatest = SmsNotificationParser.inspectNotificationPayload(
            title = "百度",
            text = "您已登录成功",
            bigText = "【百度】验证码: 111111\n您已登录成功",
            subText = null,
            messagingMessages = listOf(
                NotificationMessageSlice("【百度】验证码: 111111", now - 600_000L),
                NotificationMessageSlice("您已登录成功，如非本人操作请修改密码", now - 1_000L),
            ),
            postTimeMs = now - 1_000L,
            nowMs = now,
        )
        assertTrue(resNonOtpLatest is SmsNotificationInspectResult.CandidateMessage)
        val extNon = OtpExtractor.extractSms(
            (resNonOtpLatest as SmsNotificationInspectResult.CandidateMessage).senderTitle,
            resNonOtpLatest.body,
            allowSenderAsIssuer = true,
        )
        assertFalse("must not re-extract stale OTP from older MessagingStyle entry", extNon.found)

        // Case 3: Stale status-bar notification (> 120s old) is ignored.
        val resStale = SmsNotificationParser.inspectNotificationPayload(
            title = "百度",
            text = "【百度】验证码: 599686",
            bigText = null,
            subText = null,
            messagingMessages = emptyList(),
            postTimeMs = now - 180_000L,
            nowMs = now,
        )
        assertTrue(resStale is SmsNotificationInspectResult.Ignored)

        // Case 4: Android 15+ sensitive redaction (both built-in Chinese/English and dynamic system resource).
        val resRedactedEn = SmsNotificationParser.inspectNotificationPayload(
            title = "Messages",
            text = "Sensitive notification content hidden",
            bigText = null,
            subText = null,
            messagingMessages = emptyList(),
            postTimeMs = now - 1_000L,
            nowMs = now,
        )
        assertTrue(resRedactedEn is SmsNotificationInspectResult.AndroidSensitiveRedacted)

        val resRedactedRes = SmsNotificationParser.inspectNotificationPayload(
            title = "信息",
            text = "系統已隱藏自訂私密內容",
            bigText = null,
            subText = null,
            messagingMessages = emptyList(),
            postTimeMs = now - 1_000L,
            nowMs = now,
            systemRedactedResourceText = "系統已隱藏自訂私密內容",
        )
        assertTrue(resRedactedRes is SmsNotificationInspectResult.AndroidSensitiveRedacted)

        // Case 4b: Stale Android 15+ redacted notification (> 120s old postTime) MUST be ignored (no false alert).
        val resStaleRedacted = SmsNotificationParser.inspectNotificationPayload(
            title = "Messages",
            text = "Sensitive notification content hidden",
            bigText = null,
            subText = null,
            messagingMessages = emptyList(),
            postTimeMs = now - 180_000L,
            nowMs = now,
        )
        assertTrue(resStaleRedacted is SmsNotificationInspectResult.Ignored)

        // Case 5: OEM Messages privacy star-masking ("验证码: ******") is classified distinctly.
        val resStarMasked = SmsNotificationParser.inspectNotificationPayload(
            title = "百度",
            text = "【百度】验证码: ******，请勿泄露",
            bigText = null,
            subText = null,
            messagingMessages = emptyList(),
            postTimeMs = now - 1_000L,
            nowMs = now,
        )
        assertTrue(resStarMasked is SmsNotificationInspectResult.RomStarMaskedRedacted)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun dualChannelCoordinationAndDynamicOfflineRetentionWorkEndToEnd() = runTest {
        val server = MockWebServer()
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val clock = TestClock2()
            val backend = TestMemBackend2()
            val store = CredentialStore(backend, TestCipher2())
            val origin = "http://127.0.0.1:${server.port}"
            store.savePairedServer(
                PairedServerCredentials(
                    origin = origin,
                    authRequired = false,
                    serverOtpTtlSeconds = 300,
                )
            )
            val apiClient = Fy1OtpApiClient(
                OkHttpClient.Builder()
                    .connectTimeout(2, TimeUnit.SECONDS)
                    .readTimeout(2, TimeUnit.SECONDS)
                    .build()
            )
            val engine = OtpRelayEngine(
                credentialStore = store,
                apiClient = apiClient,
                clock = clock,
                externalScope = scope,
                retryDelaysMs = longArrayOf(50L, 100L),
            )

            // 1. BROADCAST first -> NOTIFICATION second (same code 599686) -> strictly 1 HTTP POST!
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"accepted":true,"duplicate":false,"seq":1}"""))
            engine.handleIncomingSms(
                sender = "10683481197",
                body = "【百度】验证码：599686（有效期30分钟）",
                simSlot = 1,
                source = SmsCaptureSource.BROADCAST,
            )
            clock.advanceSeconds(1)
            engine.handleIncomingSms(
                sender = "百度",
                body = "验证码 599686",
                simSlot = 0,
                source = SmsCaptureSource.NOTIFICATION,
            )
            assertEquals(1, server.requestCount)
            val firstBody = json.decodeFromString(SmsIngestRequest.serializer(), server.takeRequest().body.readUtf8())
            assertEquals("599686", firstBody.code)
            assertEquals(1800, firstBody.ttlSeconds)

            // 2. NOTIFICATION first -> BROADCAST second (same code 739205) -> BOTH sent so server enriches!
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"accepted":true,"duplicate":false,"seq":2}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"accepted":true,"duplicate":true,"seq":3}"""))
            engine.handleIncomingSms(
                sender = "Adobe",
                body = "验证码 739205",
                simSlot = 0,
                source = SmsCaptureSource.NOTIFICATION,
            )
            clock.advanceSeconds(1)
            engine.handleIncomingSms(
                sender = "1069001122",
                body = "【Adobe】安全代码 739205，有效期30分钟",
                simSlot = 1,
                source = SmsCaptureSource.BROADCAST,
            )
            assertEquals(3, server.requestCount)
            val notifReq = json.decodeFromString(SmsIngestRequest.serializer(), server.takeRequest().body.readUtf8())
            val bcastReq = json.decodeFromString(SmsIngestRequest.serializer(), server.takeRequest().body.readUtf8())
            assertEquals("Adobe", notifReq.issuer)
            assertNull(notifReq.ttlSeconds)
            assertEquals(1800, bcastReq.ttlSeconds)
            assertEquals(1, bcastReq.simSlot)

            // 3. Long-TTL offline retention in Redacted Mode: 15-min SMS survives 360s offline (> 300s default!)
            store.updatePreferences { it.copy(redactedMode = true) }
            server.enqueue(MockResponse().setResponseCode(503)) // initial failure
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"accepted":true,"duplicate":false,"seq":4}"""))
            engine.handleIncomingSms(
                sender = "1069009999",
                body = "【银行】验证码 884422，15分钟内有效。",
                simSlot = 1,
                source = SmsCaptureSource.BROADCAST,
            )
            server.takeRequest() // consume 503 attempt
            clock.advanceSeconds(360) // 6 minutes offline (> default 300s, < 900s parsed TTL)
            engine.drainQueueNow()
            val retryReq = json.decodeFromString(SmsIngestRequest.serializer(), server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
            assertTrue(retryReq.redacted)
            assertEquals("", retryReq.body)
            assertEquals("884422", retryReq.code)
            assertEquals(900, retryReq.ttlSeconds)
            assertEquals(360, retryReq.ageSeconds)

            // 4. Sensitive redaction alert sets runtime state and clears once a notification OTP delivers.
            engine.reportNotificationRedacted(NotificationRedactionKind.ANDROID_SENSITIVE, "0|com.android.mms|1")
            assertEquals(NotificationRedactionKind.ANDROID_SENSITIVE, engine.runtimeState.value.notificationRedactionAlert)
            assertEquals(RelayEventStatus.REJECTED, engine.recentActivity.value.first().status)

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"accepted":true,"duplicate":false,"seq":5}"""))
            engine.handleIncomingSms(
                sender = "GitHub",
                body = "Verification code: 334455",
                simSlot = 0,
                source = SmsCaptureSource.NOTIFICATION,
            )
            assertNull(engine.runtimeState.value.notificationRedactionAlert)
        } finally {
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun romGuideBuildsExactShizukuAndAdbUnlockCommandsAndVivoSmartMessagingTip() {
        val (shizuku, adb) = RomGuide.buildSensitiveNotificationUnlockCommands("com.fy1ng.fy1otp", userId = 0)
        assertEquals("cmd appops set --user 0 com.fy1ng.fy1otp RECEIVE_SENSITIVE_NOTIFICATIONS allow", shizuku)
        assertEquals("adb shell cmd appops set --user 0 com.fy1ng.fy1otp RECEIVE_SENSITIVE_NOTIFICATIONS allow", adb)

        val vivo = RomGuide.detectForCurrentDevice(manufacturer = "vivo", brand = "vivo", sdkInt = 35)
        assertTrue(vivo.smsTips.any { it.contains("智慧信息服务") && it.contains("免费网络信息") })
        assertTrue(vivo.smsTips.any { it.contains("系统信息通知兜底") })
    }
}
