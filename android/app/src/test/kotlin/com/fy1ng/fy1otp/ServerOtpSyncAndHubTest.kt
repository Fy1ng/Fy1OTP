package com.fy1ng.fy1otp

import com.fy1ng.fy1otp.core.AppPreferences
import com.fy1ng.fy1otp.core.CredentialStorageBackend
import com.fy1ng.fy1otp.core.CredentialStore
import com.fy1ng.fy1otp.core.EnvelopeCipher
import com.fy1ng.fy1otp.core.Fy1OtpApiClient
import com.fy1ng.fy1otp.core.IncomingOtp
import com.fy1ng.fy1otp.core.IncomingOtpAlertListener
import com.fy1ng.fy1otp.core.IncomingOtpHub
import com.fy1ng.fy1otp.core.IncomingOtpSource
import com.fy1ng.fy1otp.core.LocalImapAccountConfig
import com.fy1ng.fy1otp.core.LocalImapCoexistenceMode
import com.fy1ng.fy1otp.core.LocalImapMailRef
import com.fy1ng.fy1otp.core.MonotonicClock
import com.fy1ng.fy1otp.core.PairedServerCredentials
import com.fy1ng.fy1otp.core.RuntimeLifecyclePolicy
import com.fy1ng.fy1otp.core.ServerOtpDto
import com.fy1ng.fy1otp.core.ServerOtpSyncClient
import com.fy1ng.fy1otp.core.ServerSyncConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private class SyncFakeClock(
    @Volatile var elapsedMs: Long = 100_000L,
    @Volatile var wallMs: Long = 1_798_600_000_000L,
) : MonotonicClock {
    override fun elapsedRealtimeMs(): Long = elapsedMs
    override fun currentWallTimeMs(): Long = wallMs

    fun advanceMs(deltaMs: Long) {
        elapsedMs += deltaMs
        wallMs += deltaMs
    }

    fun jumpElapsedOnlyMs(deltaMs: Long) {
        elapsedMs += deltaMs
    }
}

private class SyncInMemoryStorage(
    var prefs: AppPreferences = AppPreferences(
        monitoringEnabled = false,
        reversePushEnabled = true,
        deviceId = "and-self-1",
        deviceName = "vivo X200",
    ),
) : CredentialStorageBackend {
    var encBytes: ByteArray? = null
    override fun loadPreferences(): AppPreferences = prefs
    override fun savePreferences(prefs: AppPreferences) {
        this.prefs = prefs
    }
    override fun readEncryptedFile(): ByteArray? = encBytes?.clone()
    override fun writeEncryptedFileAtomically(bytes: ByteArray) {
        encBytes = bytes.clone()
    }
    override fun deleteEncryptedFile() {
        encBytes = null
    }
}

private class SyncJvmCipher : EnvelopeCipher {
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

private class RecordingAlertListener : IncomingOtpAlertListener {
    val alerts = CopyOnWriteArrayList<IncomingOtp>()
    val dismissals = CopyOnWriteArrayList<String>()
    val removals = CopyOnWriteArrayList<String>()

    override fun onAlertCandidate(otp: IncomingOtp) {
        alerts.add(otp)
    }

    override fun onDismissOtpAlert(otpId: String) {
        dismissals.add(otpId)
    }

    override fun onOtpRemoved(otpId: String) {
        removals.add(otpId)
    }
}

class ServerOtpSyncAndHubTest {

    private fun iso(epochMs: Long): String =
        DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(epochMs))

    private fun waitUntil(timeoutMs: Long = 4_000L, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(15L)
        }
        assertTrue("condition not met within ${timeoutMs}ms", cond())
    }

    private fun makeOtp(
        id: String,
        code: String = "482910",
        channel: String = "email",
        issuer: String = "Cloudflare",
        sender: String = "no-reply@cloudflare.com",
        source: IncomingOtpSource = IncomingOtpSource.SERVER_WS,
        sourceDeviceId: String = "",
        simulated: Boolean = false,
        receivedAtWallMs: Long = 1_798_600_000_000L,
        expiresAtElapsedMs: Long = 400_000L,
        localImapRef: LocalImapMailRef? = null,
    ) = IncomingOtp(
        id = id,
        code = code,
        channel = channel,
        issuer = issuer,
        sourceLabel = if (source == IncomingOtpSource.LOCAL_IMAP) "QQ 邮箱" else "Gmail",
        sender = sender,
        snippet = "Your code is $code",
        simulated = simulated,
        fromSpam = false,
        sourceDeviceId = sourceDeviceId,
        source = source,
        receivedAtWallMs = receivedAtWallMs,
        expiresAtWallMs = receivedAtWallMs + 300_000L,
        expiresAtElapsedMs = expiresAtElapsedMs,
        localImapRef = localImapRef,
    )

    @Test
    fun runtimeLifecyclePolicyDecouplesFgsSmsHeartbeatAndReverseWsCleanly() {
        val defaultPrefs = AppPreferences()
        assertTrue(defaultPrefs.reversePushEnabled)
        assertTrue(defaultPrefs.nativeLiveUpdatesEnabled)
        assertFalse(defaultPrefs.floatingIslandEnabled)
        assertEquals(6, defaultPrefs.floatingIslandOffsetDp)
        assertTrue(defaultPrefs.copyAutoMarksRead)
        assertTrue(defaultPrefs.lockScreenMaskCode)
        assertFalse(defaultPrefs.excludeFromRecents)
        assertEquals(
            LocalImapCoexistenceMode.AUTO_PAUSE_WHEN_SERVER_CONNECTED,
            defaultPrefs.localImapCoexistenceMode,
        )

        // Paired + SMS monitoring OFF + Reverse Push ON -> keep FGS & WS, NO SMS heartbeat!
        val reverseOnly = defaultPrefs.copy(monitoringEnabled = false, reversePushEnabled = true)
        assertTrue(RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(reverseOnly, hasValidServerCred = true, hasEnabledLocalImap = false))
        assertFalse(RuntimeLifecyclePolicy.shouldSendSmsHeartbeat(reverseOnly, hasValidServerCred = true))
        assertTrue(RuntimeLifecyclePolicy.shouldRunReverseWs(reverseOnly, hasValidServerCred = true))

        // Paired + SMS monitoring ON + Reverse Push OFF -> keep FGS & SMS heartbeat, NO WS!
        val smsOnly = defaultPrefs.copy(monitoringEnabled = true, reversePushEnabled = false)
        assertTrue(RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(smsOnly, hasValidServerCred = true, hasEnabledLocalImap = false))
        assertTrue(RuntimeLifecyclePolicy.shouldSendSmsHeartbeat(smsOnly, hasValidServerCred = true))
        assertFalse(RuntimeLifecyclePolicy.shouldRunReverseWs(smsOnly, hasValidServerCred = true))

        // Paired + both OFF + no local IMAP -> FGS stops!
        val allOff = defaultPrefs.copy(monitoringEnabled = false, reversePushEnabled = false)
        assertFalse(RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(allOff, hasValidServerCred = true, hasEnabledLocalImap = false))

        // Unpaired + standalone Local IMAP enabled -> FGS stays alive unless SERVER_ONLY!
        assertTrue(RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(allOff, hasValidServerCred = false, hasEnabledLocalImap = true))
        assertFalse(RuntimeLifecyclePolicy.shouldSendSmsHeartbeat(smsOnly, hasValidServerCred = false))
        assertFalse(RuntimeLifecyclePolicy.shouldRunReverseWs(reverseOnly, hasValidServerCred = false))
        assertFalse(
            RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(
                allOff.copy(localImapCoexistenceMode = LocalImapCoexistenceMode.SERVER_ONLY),
                hasValidServerCred = false,
                hasEnabledLocalImap = true,
            )
        )
    }

    @Test
    fun modelsRedactSensitiveFieldsFromToString() {
        val otp = makeOtp(id = "otp_1", code = "918273", sender = "secret@bank.com")
        assertFalse(otp.toString().contains("918273"))
        assertFalse(otp.toString().contains("secret@bank.com"))

        val dto = ServerOtpDto(id = "otp_1", code = "918273", snippet = "code 918273", sender = "secret@bank.com")
        assertFalse(dto.toString().contains("918273"))

        val imapCfg = LocalImapAccountConfig(
            id = "acc_1",
            name = "QQ",
            provider = "qq",
            email = "u@qq.com",
            imapHost = "imap.qq.com",
            password = "super-secret-imap-pass",
        )
        assertFalse(imapCfg.toString().contains("super-secret-imap-pass"))
    }

    @Test
    fun apiClientMarkOtpUsedAndFetchActiveOtpsEnforceOriginAuthAndNoRedirect() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val origin = "http://127.0.0.1:${server.port}"
            val cred = PairedServerCredentials(
                origin = origin,
                authRequired = true,
                bearerToken = "api-secret-xyz",
            )
            val api = Fy1OtpApiClient()

            // 1. markOtpUsed: 200 changed=true, 200 changed=false, 404 -> false, 401 -> failure, 302 -> failure, path traversal -> failure
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"changed":true,"seq":4}"""))
            val m1 = api.markOtpUsed(cred, "otp_abc123")
            assertEquals(true, m1.getOrNull())
            val req1 = server.takeRequest()
            assertEquals("POST", req1.method)
            assertEquals("/api/v1/otps/otp_abc123/used", req1.path)
            assertEquals("Bearer api-secret-xyz", req1.getHeader("Authorization"))

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"changed":false,"seq":4}"""))
            assertEquals(false, api.markOtpUsed(cred, "otp_abc123").getOrNull())
            server.takeRequest()

            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"not found"}"""))
            assertEquals(false, api.markOtpUsed(cred, "otp_expired").getOrNull())
            server.takeRequest()

            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}"""))
            assertTrue(api.markOtpUsed(cred, "otp_abc123").isFailure)
            server.takeRequest()

            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://evil.example/"))
            assertTrue(api.markOtpUsed(cred, "otp_abc123").isFailure)
            server.takeRequest()

            assertTrue(api.markOtpUsed(cred, "../admin").isFailure)

            // 2. fetchActiveOtps: handles Go `"domainHints": null`, filters out usedAt != null, checks Bearer header
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{
                        "seq": 9,
                        "items": [
                            {"id":"otp_live","code":"123456","channel":"email","issuer":"GitHub","domainHints":null,"usedAt":null},
                            {"id":"otp_used","code":"654321","channel":"sms","issuer":"Bank","usedAt":"2026-12-30T01:00:00Z"}
                        ]
                    }"""
                )
            )
            val fetched = api.fetchActiveOtps(cred).getOrThrow()
            assertEquals(1, fetched.size)
            assertEquals("otp_live", fetched[0].id)
            assertEquals("123456", fetched[0].code)
            val reqFetch = server.takeRequest()
            assertEquals("GET", reqFetch.method)
            assertEquals("/api/v1/otps?includeUsed=false", reqFetch.path)
            assertEquals("Bearer api-secret-xyz", reqFetch.getHeader("Authorization"))

            // 3. openWebSocket rejects public cleartext HTTP origin
            val badWs = api.openWebSocket(
                PairedServerCredentials(origin = "http://example.com:18492"),
                object : WebSocketListener() {},
            )
            assertTrue(badWs.isFailure)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun hubFirstSnapshotFreshnessReconnectReconcileDismissMarkUsedAndReaper() {
        val clock = SyncFakeClock(elapsedMs = 100_000L, wallMs = 1_798_600_100_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val hub = IncomingOtpHub(clock = clock, scope = scope, enableBackgroundReaper = false)
        val listener = RecordingAlertListener()
        hub.addListener(listener)

        try {
            // 1. First snapshot: age=10s alerts, age=20s boundary alerts, age=20.001s stays silent!
            val fresh = makeOtp(
                id = "otp_fresh",
                code = "111222",
                receivedAtWallMs = clock.wallMs - 10_000L,
                expiresAtElapsedMs = clock.elapsedMs + 60_000L,
            )
            val boundary = makeOtp(
                id = "otp_edge",
                code = "333444",
                receivedAtWallMs = clock.wallMs - 20_000L,
                expiresAtElapsedMs = clock.elapsedMs + 60_000L,
            )
            val stale = makeOtp(
                id = "otp_old",
                code = "555666",
                receivedAtWallMs = clock.wallMs - 20_001L,
                expiresAtElapsedMs = clock.elapsedMs + 60_000L,
            )
            hub.applyServerSnapshot(listOf(fresh, boundary, stale), isFirstSnapshot = true, currentDeviceId = "and-self-1")

            assertEquals(3, hub.activeOtps.value.size)
            assertEquals(listOf("otp_fresh", "otp_edge"), listener.alerts.map { it.id })

            // Also add an independent Local IMAP OTP to verify server snapshot & clear NEVER drop it.
            val imapRef = LocalImapMailRef("acc1", 1L, "INBOX", 99L, 501L, autoMarkEligible = true)
            val localOtp = makeOtp(
                id = "imap_501",
                code = "777888",
                issuer = "Adobe",
                sender = "noreply@adobe.com",
                source = IncomingOtpSource.LOCAL_IMAP,
                receivedAtWallMs = clock.wallMs,
                expiresAtElapsedMs = clock.elapsedMs + 120_000L,
                localImapRef = imapRef,
            )
            hub.onLocalImapOtp(localOtp)
            assertEquals(4, hub.activeOtps.value.size)
            assertEquals(3, listener.alerts.size)

            // 2. dismissLocally suppresses re-alert without removing from activeOtps.
            hub.dismissLocally("otp_fresh")
            assertNotNull(hub.getActive("otp_fresh"))
            assertTrue(listener.dismissals.contains("otp_fresh"))

            // 3. Reconnect snapshot:
            //    - otp_edge vanished on server -> removed + dismissed!
            //    - otp_old & otp_fresh still present -> NOT re-alerted!
            //    - otp_missed is brand-new with age=45s -> MUST alert on reconnect snapshot!
            val missed = makeOtp(
                id = "otp_missed",
                code = "999000",
                issuer = "GitHub",
                receivedAtWallMs = clock.wallMs - 45_000L,
                expiresAtElapsedMs = clock.elapsedMs + 90_000L,
            )
            hub.applyServerSnapshot(listOf(fresh, stale, missed), isFirstSnapshot = false, currentDeviceId = "and-self-1")
            assertNull(hub.getActive("otp_edge"))
            assertTrue(listener.dismissals.contains("otp_edge"))
            assertTrue(listener.removals.contains("otp_edge"))
            assertNotNull(hub.getActive("imap_501"))
            assertEquals(listOf("otp_fresh", "otp_edge", "imap_501", "otp_missed"), listener.alerts.map { it.id })

            // 4. markUsedAndDismiss dispatches server or local IMAP mark-read and blocks resurrection!
            val serverMarked = CopyOnWriteArrayList<String>()
            val imapMarked = CopyOnWriteArrayList<LocalImapMailRef>()
            hub.markUsedAndDismiss(
                otpId = "otp_missed",
                syncRemote = true,
                onServerMarkUsed = { serverMarked.add(it) },
                onLocalImapMarkRead = { imapMarked.add(it) },
            )
            assertNull(hub.getActive("otp_missed"))
            assertEquals(listOf("otp_missed"), serverMarked)
            assertTrue(imapMarked.isEmpty())

            // Racing otp.new for already-used ID MUST be ignored!
            hub.onServerOtpNew(missed, currentDeviceId = "and-self-1")
            assertNull(hub.getActive("otp_missed"))
            assertEquals(4, listener.alerts.size)

            hub.markUsedAndDismiss(
                otpId = "imap_501",
                syncRemote = true,
                onServerMarkUsed = { serverMarked.add(it) },
                onLocalImapMarkRead = { imapMarked.add(it) },
            )
            assertNull(hub.getActive("imap_501"))
            assertEquals(listOf(imapRef), imapMarked)

            // 5. Monotonic reaper removes expired items cleanly.
            clock.advanceMs(60_001L)
            val reaped = hub.reapExpiredNow()
            assertTrue(reaped.containsAll(listOf("otp_fresh", "otp_old")))
            assertTrue(hub.activeOtps.value.isEmpty())
            assertTrue(listener.removals.contains("otp_fresh"))
            assertTrue(listener.dismissals.contains("otp_old"))
        } finally {
            hub.close()
            scope.cancel()
        }
    }

    @Test
    fun hubCrossSourceSemanticDedupe180sAndSmsSelfEchoSuppression() {
        val clock = SyncFakeClock(elapsedMs = 100_000L, wallMs = 1_798_600_100_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val hub = IncomingOtpHub(clock = clock, scope = scope, enableBackgroundReaper = false)
        val listener = RecordingAlertListener()
        hub.addListener(listener)

        try {
            // 1. WS delivers Cloudflare email OTP -> Local IMAP failover sees same email within 180s -> suppressed!
            val wsEmail = makeOtp(
                id = "srv_email_1",
                code = "482910",
                channel = "email",
                issuer = "Cloudflare",
                sender = "no-reply@notify.cloudflare.com",
                source = IncomingOtpSource.SERVER_WS,
                receivedAtWallMs = clock.wallMs,
                expiresAtElapsedMs = clock.elapsedMs + 300_000L,
            )
            hub.onServerOtpNew(wsEmail, currentDeviceId = "and-self-1")
            assertEquals(1, listener.alerts.size)

            clock.advanceMs(120_000L) // within 180s
            val imapDupe = makeOtp(
                id = "imap_email_1",
                code = "482-910",
                channel = "email",
                issuer = "",
                sender = "Cloudflare <no-reply@notify.cloudflare.com>",
                source = IncomingOtpSource.LOCAL_IMAP,
                receivedAtWallMs = clock.wallMs,
                expiresAtElapsedMs = clock.elapsedMs + 300_000L,
            )
            hub.onLocalImapOtp(imapDupe)
            assertEquals(1, listener.alerts.size)
            assertEquals(1, hub.activeOtps.value.size)

            // Past 180s window, same code is allowed again.
            clock.advanceMs(65_000L) // total 185s since WS email
            val imapLater = imapDupe.copy(
                id = "imap_email_2",
                receivedAtWallMs = clock.wallMs,
                expiresAtElapsedMs = clock.elapsedMs + 300_000L,
            )
            hub.onLocalImapOtp(imapLater)
            assertEquals(2, listener.alerts.size)

            // 2. SMS self-echo by sourceDeviceId == currentDeviceId (non-simulated) -> suppressed!
            val selfSmsById = makeOtp(
                id = "srv_sms_self_id",
                code = "112233",
                channel = "sms",
                issuer = "Bank",
                sender = "95588",
                sourceDeviceId = "and-self-1",
                simulated = false,
                receivedAtWallMs = clock.wallMs,
                expiresAtElapsedMs = clock.elapsedMs + 300_000L,
            )
            hub.onServerOtpNew(selfSmsById, currentDeviceId = "and-self-1")
            assertEquals(2, listener.alerts.size)
            assertNull(hub.getActive("srv_sms_self_id"))

            // 3. SMS self-echo by localSmsSent 45s cache (even if sourceDeviceId is empty) -> suppressed!
            hub.recordLocalSmsSent("445566", clock.elapsedMs)
            val selfSmsByCode = makeOtp(
                id = "srv_sms_self_code",
                code = "445566",
                channel = "sms",
                issuer = "Bank",
                sender = "95588",
                sourceDeviceId = "",
                simulated = false,
                receivedAtWallMs = clock.wallMs,
                expiresAtElapsedMs = clock.elapsedMs + 300_000L,
            )
            hub.onServerOtpNew(selfSmsByCode, currentDeviceId = "and-self-1")
            assertEquals(2, listener.alerts.size)
            assertNull(hub.getActive("srv_sms_self_code"))

            // 4. Simulated SMS MUST NEVER be suppressed even with same sourceDeviceId & code!
            val simulatedSms = selfSmsById.copy(id = "srv_sms_sim", simulated = true)
            hub.onServerOtpNew(simulatedSms, currentDeviceId = "and-self-1")
            assertEquals(3, listener.alerts.size)
            assertNotNull(hub.getActive("srv_sms_sim"))

            // 5. SMS from ANOTHER phone (sourceDeviceId != currentDeviceId) -> alerted!
            val otherPhoneSms = makeOtp(
                id = "srv_sms_other",
                code = "778899",
                channel = "sms",
                issuer = "GitHub",
                sender = "10690",
                sourceDeviceId = "and-other-2",
                simulated = false,
                receivedAtWallMs = clock.wallMs,
                expiresAtElapsedMs = clock.elapsedMs + 300_000L,
            )
            hub.onServerOtpNew(otherPhoneSms, currentDeviceId = "and-self-1")
            assertEquals(4, listener.alerts.size)
            assertNotNull(hub.getActive("srv_sms_other"))

            // 6. After 45s localSmsSent TTL expires, code is no longer suppressed.
            clock.advanceMs(46_000L)
            val afterEchoTtl = selfSmsByCode.copy(
                id = "srv_sms_after_45s",
                receivedAtWallMs = clock.wallMs,
                expiresAtElapsedMs = clock.elapsedMs + 300_000L,
            )
            hub.onServerOtpNew(afterEchoTtl, currentDeviceId = "and-self-1")
            assertEquals(5, listener.alerts.size)
        } finally {
            hub.close()
            scope.cancel()
        }
    }

    @Test
    fun syncClientBearerHeaderSnapshotLiveEventsSeqTrackingAndTeardown() {
        val server = MockWebServer()
        val clock = SyncFakeClock(elapsedMs = 100_000L, wallMs = 1_798_600_200_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storage = SyncInMemoryStorage()
        val store = CredentialStore(storage, SyncJvmCipher())
        val api = Fy1OtpApiClient()
        val hub = IncomingOtpHub(clock = clock, scope = scope, enableBackgroundReaper = false)
        val listener = RecordingAlertListener()
        hub.addListener(listener)

        val wsServerRef = AtomicReference<WebSocket?>(null)
        val wsOpenedLatch = CountDownLatch(1)
        val serverClosedLatch = CountDownLatch(1)

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    wsServerRef.set(webSocket)
                    wsOpenedLatch.countDown()
                    val nowIso = iso(clock.wallMs)
                    val freshRec = iso(clock.wallMs - 5_000L)
                    val oldRec = iso(clock.wallMs - 60_000L)
                    val expIso = iso(clock.wallMs + 300_000L)
                    webSocket.send(
                        """{
                            "type":"snapshot",
                            "seq":10,
                            "serverTime":"$nowIso",
                            "data":{
                                "otps":[
                                    {"id":"otp_s1","code":"100200","channel":"email","issuer":"GitHub","sender":"noreply@github.com","receivedAt":"$freshRec","expiresAt":"$expIso","usedAt":null},
                                    {"id":"otp_s2","code":"300400","channel":"email","issuer":"Adobe","sender":"noreply@adobe.com","receivedAt":"$oldRec","expiresAt":"$expIso","usedAt":null},
                                    {"id":"otp_s3_used","code":"500600","channel":"email","issuer":"Bank","sender":"b@bank.com","receivedAt":"$freshRec","expiresAt":"$expIso","usedAt":"$nowIso"}
                                ]
                            }
                        }"""
                    )
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    serverClosedLatch.countDown()
                }
            })
        )
        server.start()

        val client = ServerOtpSyncClient(
            credentialStore = store,
            apiClient = api,
            incomingOtpHub = hub,
            clock = clock,
            appScope = scope,
            pingIntervalMs = 60_000L,
            pongTimeoutMs = 10_000L,
            reconnectDelaysMs = longArrayOf(50L, 100L),
        )

        try {
            val origin = "http://127.0.0.1:${server.port}"
            store.savePairedServer(
                PairedServerCredentials(
                    origin = origin,
                    authRequired = true,
                    bearerToken = "ws-bearer-secret",
                    serverOtpTtlSeconds = 300,
                )
            )
            client.start()

            assertTrue(wsOpenedLatch.await(3, TimeUnit.SECONDS))
            val upgradeReq = server.takeRequest(2, TimeUnit.SECONDS)
            assertNotNull(upgradeReq)
            assertEquals("/ws", upgradeReq!!.path) // Strictly zero query token!
            assertEquals("Bearer ws-bearer-secret", upgradeReq.getHeader("Authorization"))

            waitUntil {
                client.connectionState.value == ServerSyncConnectionState.CONNECTED &&
                    hub.activeOtps.value.size == 2
            }
            assertNull(client.disconnectedSinceElapsedMs.value)
            assertNull(hub.getActive("otp_s3_used"))
            // Only fresh snapshot item alerted; old snapshot item stayed silent!
            assertEquals(listOf("otp_s1"), listener.alerts.map { it.id })

            val ws = wsServerRef.get()!!
            val nowIso = iso(clock.wallMs)
            val expIso = iso(clock.wallMs + 300_000L)

            // Non-OTP events seq=11, seq=12 MUST advance lastSeq cleanly without false gap reconnect!
            ws.send("""{"type":"device.updated","seq":11,"serverTime":"$nowIso","data":{"id":"and-self-1","status":"online"}}""")
            ws.send("""{"type":"account.status","seq":12,"serverTime":"$nowIso","data":{"accountId":"a1","state":"idle"}}""")
            // Live otp.new seq=13 -> alerts immediately!
            ws.send(
                """{"type":"otp.new","seq":13,"serverTime":"$nowIso","data":{"id":"otp_live_13","code":"889900","channel":"email","issuer":"Cloudflare","sender":"cf@cf.com","receivedAt":"$nowIso","expiresAt":"$expIso","usedAt":null}}"""
            )
            waitUntil { hub.getActive("otp_live_13") != null }
            assertEquals(listOf("otp_s1", "otp_live_13"), listener.alerts.map { it.id })

            // otp.new seq=14 with usedAt != null -> MUST be filtered out!
            ws.send(
                """{"type":"otp.new","seq":14,"serverTime":"$nowIso","data":{"id":"otp_used_14","code":"121212","channel":"email","issuer":"X","sender":"x@x.com","receivedAt":"$nowIso","expiresAt":"$expIso","usedAt":"$nowIso"}}"""
            )
            // otp.used seq=15 -> removes otp_live_13 & dismisses alert!
            ws.send("""{"type":"otp.used","seq":15,"serverTime":"$nowIso","data":{"id":"otp_live_13"}}""")
            waitUntil { hub.getActive("otp_live_13") == null }
            assertNull(hub.getActive("otp_used_14"))
            assertTrue(listener.dismissals.contains("otp_live_13"))
            assertEquals(1, server.requestCount) // Never disconnected during seq 11..15!

            // Add a Local IMAP OTP, then disable reversePushEnabled -> WS closes & server OTPs clear, Local IMAP preserved!
            hub.onLocalImapOtp(
                makeOtp(
                    id = "imap_keep",
                    code = "776655",
                    issuer = "Feishu",
                    source = IncomingOtpSource.LOCAL_IMAP,
                    receivedAtWallMs = clock.wallMs,
                    expiresAtElapsedMs = clock.elapsedMs + 300_000L,
                )
            )
            store.updatePreferences { it.copy(reversePushEnabled = false) }
            assertTrue(serverClosedLatch.await(3, TimeUnit.SECONDS))
            waitUntil {
                client.connectionState.value == ServerSyncConnectionState.DISCONNECTED &&
                    hub.activeOtps.value.map { it.id } == listOf("imap_keep")
            }
        } finally {
            client.stop()
            hub.close()
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun syncClientReconnectsAtomicallyOnSeqGapWithoutApplyingOutOfOrderEvent() {
        val server = MockWebServer()
        val clock = SyncFakeClock(elapsedMs = 100_000L, wallMs = 1_798_600_200_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = CredentialStore(SyncInMemoryStorage(), SyncJvmCipher())
        val hub = IncomingOtpHub(clock = clock, scope = scope, enableBackgroundReaper = false)
        val listener = RecordingAlertListener()
        hub.addListener(listener)

        val secondSnapSent = CountDownLatch(1)
        val nowIso = iso(clock.wallMs)
        val expIso = iso(clock.wallMs + 300_000L)

        // Session 1: snapshot seq=5, then gapped seq=7 (skipped 6!) -> client MUST drop & reconnect!
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"type":"snapshot","seq":5,"serverTime":"$nowIso","data":{"otps":[]}}""")
                    webSocket.send(
                        """{"type":"otp.new","seq":7,"serverTime":"$nowIso","data":{"id":"otp_gapped_should_not_apply_directly","code":"111111","channel":"email","issuer":"A","sender":"a@a.com","receivedAt":"$nowIso","expiresAt":"$expIso","usedAt":null}}"""
                    )
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            })
        )
        // Session 2: fresh atomic snapshot seq=7 containing the canonical state!
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(
                        """{"type":"snapshot","seq":7,"serverTime":"$nowIso","data":{"otps":[{"id":"otp_canonical","code":"222333","channel":"email","issuer":"GitHub","sender":"gh@gh.com","receivedAt":"$nowIso","expiresAt":"$expIso","usedAt":null}]}}"""
                    )
                    secondSnapSent.countDown()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            })
        )
        server.start()

        val client = ServerOtpSyncClient(
            credentialStore = store,
            apiClient = Fy1OtpApiClient(),
            incomingOtpHub = hub,
            clock = clock,
            appScope = scope,
            pingIntervalMs = 60_000L,
            pongTimeoutMs = 10_000L,
            reconnectDelaysMs = longArrayOf(30L, 60L),
        )

        try {
            store.savePairedServer(PairedServerCredentials(origin = "http://127.0.0.1:${server.port}"))
            client.start()

            assertTrue(secondSnapSent.await(4, TimeUnit.SECONDS))
            waitUntil { hub.getActive("otp_canonical") != null }
            assertNull(hub.getActive("otp_gapped_should_not_apply_directly"))
            assertEquals(listOf("otp_canonical"), listener.alerts.map { it.id })
            assertEquals(2, server.requestCount)
        } finally {
            client.stop()
            hub.close()
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun syncClientHeartbeatDozeSleepGapStaysConnectedAndPongTimeoutReconnects() {
        val server = MockWebServer()
        val clock = SyncFakeClock(elapsedMs = 100_000L, wallMs = 1_798_600_200_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = CredentialStore(SyncInMemoryStorage(), SyncJvmCipher())
        val hub = IncomingOtpHub(clock = clock, scope = scope, enableBackgroundReaper = false)

        val pingCountSession1 = AtomicInteger(0)
        val session2Opened = CountDownLatch(1)
        val nowIso = iso(clock.wallMs)

        // Session 1: replies pong to ping #1 (even after simulated 120s Doze elapsed jump),
        // then ignores ping #2 to simulate a half-open dead TCP socket!
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"type":"snapshot","seq":1,"serverTime":"$nowIso","data":{"otps":[]}}""")
                    // Simulate 120s Doze sleep jump BEFORE first ping fires!
                    clock.jumpElapsedOnlyMs(120_000L)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains(""""type":"ping"""")) {
                        val n = pingCountSession1.incrementAndGet()
                        if (n == 1) {
                            webSocket.send("""{"type":"pong","serverTime":"$nowIso"}""")
                        }
                        // n >= 2: intentionally silent -> triggers pongTimeoutMs reconnect!
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            })
        )
        // Session 2: healthy recovery after pong timeout
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"type":"snapshot","seq":1,"serverTime":"$nowIso","data":{"otps":[]}}""")
                    session2Opened.countDown()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            })
        )
        server.start()

        val client = ServerOtpSyncClient(
            credentialStore = store,
            apiClient = Fy1OtpApiClient(),
            incomingOtpHub = hub,
            clock = clock,
            appScope = scope,
            pingIntervalMs = 120L,
            pongTimeoutMs = 150L,
            reconnectDelaysMs = longArrayOf(30L, 60L),
        )

        try {
            store.savePairedServer(PairedServerCredentials(origin = "http://127.0.0.1:${server.port}"))
            client.start()

            // Wait for ping #1 pong reply -> MUST remain on session 1 despite 120s Doze jump!
            waitUntil { pingCountSession1.get() >= 1 && client.lastPongElapsedMs >= 220_000L }
            assertEquals(ServerSyncConnectionState.CONNECTED, client.connectionState.value)
            assertEquals(1, server.requestCount)

            // Ping #2 gets no pong -> client times out after 150ms and opens Session 2!
            assertTrue(session2Opened.await(4, TimeUnit.SECONDS))
            waitUntil { client.connectionState.value == ServerSyncConnectionState.CONNECTED }
            assertEquals(2, server.requestCount)
            assertEquals(2, pingCountSession1.get())
        } finally {
            client.stop()
            hub.close()
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun syncClientAuthErrorHaltsReconnectPersistsDisconnectedSinceAndProbesHealth() = runBlocking {
        val server = MockWebServer()
        val clock = SyncFakeClock(elapsedMs = 500_000L, wallMs = 1_798_600_200_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = CredentialStore(SyncInMemoryStorage(), SyncJvmCipher())
        val hub = IncomingOtpHub(clock = clock, scope = scope, enableBackgroundReaper = false)

        // 1. Initial WS upgrade -> 401 AUTH_ERROR
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"authentication required"}"""))
        // 2. probeServerReachable -> 200 valid Fy1OTP health
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"service":"fy1otp","status":"ok","version":"0.1.0","authRequired":true}""")
        )
        // 3. probeServerReachable -> 503 unreachable
        server.enqueue(MockResponse().setResponseCode(503))
        // 4. After saving updated token -> WS connects cleanly!
        val connectedAfterFix = CountDownLatch(1)
        val nowIso = iso(clock.wallMs)
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"type":"snapshot","seq":1,"serverTime":"$nowIso","data":{"otps":[]}}""")
                    connectedAfterFix.countDown()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            })
        )
        server.start()

        val client = ServerOtpSyncClient(
            credentialStore = store,
            apiClient = Fy1OtpApiClient(),
            incomingOtpHub = hub,
            clock = clock,
            appScope = scope,
            pingIntervalMs = 60_000L,
            pongTimeoutMs = 10_000L,
            reconnectDelaysMs = longArrayOf(30L, 60L),
        )

        try {
            val origin = "http://127.0.0.1:${server.port}"
            store.savePairedServer(
                PairedServerCredentials(origin = origin, authRequired = true, bearerToken = "bad-tok")
            )
            client.start()

            waitUntil { client.connectionState.value == ServerSyncConnectionState.AUTH_ERROR }
            val firstDiscSince = client.disconnectedSinceElapsedMs.value
            assertEquals(500_000L, firstDiscSince)
            // Must NOT spin-retry on 401!
            Thread.sleep(150L)
            assertEquals(1, server.requestCount)

            // probeServerReachable uses /api/v1/health cleanly.
            assertTrue(client.probeServerReachable())
            assertFalse(client.probeServerReachable())

            // Re-pairing with new token resumes WS and clears disconnectedSinceElapsedMs!
            store.savePairedServer(
                PairedServerCredentials(origin = origin, authRequired = true, bearerToken = "good-tok")
            )
            assertTrue(connectedAfterFix.await(4, TimeUnit.SECONDS))
            waitUntil {
                client.connectionState.value == ServerSyncConnectionState.CONNECTED &&
                    client.disconnectedSinceElapsedMs.value == null
            }

            // Unpairing clears server OTPs, disconnects WS, and resets disconnectedSinceElapsedMs to null!
            store.clearPairedServer()
            waitUntil {
                client.connectionState.value == ServerSyncConnectionState.DISCONNECTED &&
                    client.disconnectedSinceElapsedMs.value == null
            }
        } finally {
            client.stop()
            hub.close()
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun syncClientReconnectNowReplacesSocketImmediatelyAndLiveReaperExpiresOtps() {
        val server = MockWebServer()
        val clock = SyncFakeClock(elapsedMs = 100_000L, wallMs = 1_798_600_200_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = CredentialStore(SyncInMemoryStorage(), SyncJvmCipher())
        val hub = IncomingOtpHub(
            clock = clock,
            scope = scope,
            enableBackgroundReaper = true,
            reaperIntervalMs = 40L,
        )
        val listener = RecordingAlertListener()
        hub.addListener(listener)

        val session1Open = CountDownLatch(1)
        val session2Open = CountDownLatch(1)
        val nowIso = iso(clock.wallMs)
        val expIso = iso(clock.wallMs + 5_000L)

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"type":"snapshot","seq":1,"serverTime":"$nowIso","data":{"otps":[]}}""")
                    session1Open.countDown()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            })
        )
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(
                        """{"type":"snapshot","seq":2,"serverTime":"$nowIso","data":{"otps":[{"id":"otp_reconn","code":"616263","channel":"email","issuer":"GitHub","sender":"gh@gh.com","receivedAt":"$nowIso","expiresAt":"$expIso","usedAt":null}]}}"""
                    )
                    session2Open.countDown()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            })
        )
        server.start()

        val client = ServerOtpSyncClient(
            credentialStore = store,
            apiClient = Fy1OtpApiClient(),
            incomingOtpHub = hub,
            clock = clock,
            appScope = scope,
            pingIntervalMs = 60_000L,
            pongTimeoutMs = 10_000L,
            reconnectDelaysMs = longArrayOf(30_000L), // Long backoff proves reconnectNow bypasses backoff!
        )

        try {
            store.savePairedServer(PairedServerCredentials(origin = "http://127.0.0.1:${server.port}"))
            client.start()
            assertTrue(session1Open.await(3, TimeUnit.SECONDS))
            waitUntil { client.connectionState.value == ServerSyncConnectionState.CONNECTED }

            // Trigger network transition reconnectNow -> immediately replaces socket and delivers fresh snapshot!
            client.reconnectNow("network_available")
            assertTrue(session2Open.await(3, TimeUnit.SECONDS))
            waitUntil { hub.getActive("otp_reconn") != null }
            assertEquals(2, server.requestCount)

            // Advance monotonic clock past 5s TTL -> background reaper automatically evicts & notifies!
            clock.advanceMs(5_500L)
            waitUntil {
                hub.activeOtps.value.isEmpty() &&
                    listener.removals.contains("otp_reconn") &&
                    listener.dismissals.contains("otp_reconn")
            }
        } finally {
            client.stop()
            hub.close()
            scope.cancel()
            server.shutdown()
        }
    }
}
