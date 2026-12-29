package com.fy1ng.fy1otp

import com.fy1ng.fy1otp.core.AppPreferences
import com.fy1ng.fy1otp.core.CredentialStorageBackend
import com.fy1ng.fy1otp.core.CredentialStore
import com.fy1ng.fy1otp.core.EnvelopeCipher
import com.fy1ng.fy1otp.core.Fy1OtpApiClient
import com.fy1ng.fy1otp.core.IngestOutcome
import com.fy1ng.fy1otp.core.MonotonicClock
import com.fy1ng.fy1otp.core.OtpRelayEngine
import com.fy1ng.fy1otp.core.PairedServerCredentials
import com.fy1ng.fy1otp.core.SmsIngestRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private class FakeMonotonicClock(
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

private class InMemoryStorageBackend : CredentialStorageBackend {
    var prefs: AppPreferences = AppPreferences(
        monitoringEnabled = true,
        deviceId = "and-test01",
        deviceName = "iQOO Neo 7",
    )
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

private class JvmAesGcmEnvelopeCipher : EnvelopeCipher {
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply {
        init(256, SecureRandom())
    }.generateKey()

    override fun encrypt(plaintext: ByteArray): Pair<ByteArray, ByteArray> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.iv to cipher.doFinal(plaintext)
    }

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return cipher.doFinal(ciphertext)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class OtpRelayEngineTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun deliversNormalAndRedactedOtpsWhileBlockingNonOtpAndBracketedCodeLeaks() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"accepted":true,"duplicate":false,"seq":1}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"accepted":true,"duplicate":false,"seq":2}"""))
        server.start()

        try {
            val origin = "http://127.0.0.1:${server.port}"
            val backend = InMemoryStorageBackend()
            val store = CredentialStore(backend, JvmAesGcmEnvelopeCipher())
            store.savePairedServer(
                PairedServerCredentials(
                    origin = origin,
                    authRequired = true,
                    bearerToken = "tok_secret_99",
                    serverOtpTtlSeconds = 300,
                )
            )
            val clock = FakeMonotonicClock()
            val engine = OtpRelayEngine(
                credentialStore = store,
                apiClient = Fy1OtpApiClient(),
                clock = clock,
                externalScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()),
            )

            // 1. Parcel pickup, promo, & one-time payment SMS must NOT trigger any HTTP request
            engine.handleIncomingSms(
                sender = "10690099",
                body = "【菜鸟驿站】您的快递取件码: 654321，请及时取件。",
                simSlot = 1,
            )
            engine.handleIncomingSms(
                sender = "10690088",
                body = "One-time payment of INR 4500 received.",
                simSlot = 2,
            )
            assertEquals(0, server.requestCount)

            // 2. Bracketed OTP SMS (`【验证码: 482910】`) must deliver OTP while NEVER leaking code into recentActivity!
            engine.handleIncomingSms(
                sender = "10690012345",
                body = "【验证码: 482910】请勿向他人泄露您的登录验证码。",
                simSlot = 1,
            )
            assertEquals(1, server.requestCount)
            val req1 = server.takeRequest()
            assertEquals("Bearer tok_secret_99", req1.getHeader("Authorization"))
            val parsed1 = json.decodeFromString(SmsIngestRequest.serializer(), req1.body.readUtf8())
            assertFalse(parsed1.redacted)
            assertEquals("482910", parsed1.code)
            assertEquals("", parsed1.issuer)

            // 3. Switch to Redacted Mode: body MUST be empty
            store.updatePreferences { it.copy(redactedMode = true) }
            engine.handleIncomingSms(
                sender = "10690012345",
                body = "【GitHub】您的登录验证码为 739104，请勿泄露。",
                simSlot = 2,
            )
            assertEquals(2, server.requestCount)
            val req2 = server.takeRequest()
            val parsed2 = json.decodeFromString(SmsIngestRequest.serializer(), req2.body.readUtf8())
            assertTrue(parsed2.redacted)
            assertEquals("", parsed2.body)
            assertEquals("739104", parsed2.code)
            assertEquals("GitHub", parsed2.issuer)

            // 4. Activity log must never contain OTP codes
            for (act in engine.recentActivity.value) {
                assertFalse(act.detail.contains("482910"))
                assertFalse(act.detail.contains("739104"))
                assertFalse(act.maskedSource.contains("482910"))
                assertFalse(act.maskedSource.contains("739104"))
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun upgradesAlreadyQueuedPlaintextItemsWhenRedactedModeEnabledOffline() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"accepted":true,"duplicate":false,"seq":1}"""))
        server.start()

        try {
            val origin = "http://127.0.0.1:${server.port}"
            val backend = InMemoryStorageBackend()
            val store = CredentialStore(backend, JvmAesGcmEnvelopeCipher())
            store.savePairedServer(PairedServerCredentials(origin = origin, serverOtpTtlSeconds = 300))
            val clock = FakeMonotonicClock()
            val engine = OtpRelayEngine(
                credentialStore = store,
                apiClient = Fy1OtpApiClient(),
                clock = clock,
                externalScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()),
                retryDelaysMs = longArrayOf(30_000L),
            )

            // Queued while redactedMode == false during 503 outage
            engine.handleIncomingSms(
                sender = "10690001",
                body = "【Cloudflare】您的验证码是 519204，5分钟内有效。",
                simSlot = 1,
            )
            val initialAttempt = json.decodeFromString(SmsIngestRequest.serializer(), server.takeRequest().body.readUtf8())
            assertFalse(initialAttempt.redacted)
            assertTrue(initialAttempt.body.isNotEmpty())
            assertEquals(1, engine.runtimeState.value.pendingQueueCount)

            // User enables Redacted Mode while item is queued in RAM!
            store.updatePreferences { it.copy(redactedMode = true) }
            engine.onRedactedModeChanged(true)

            // Even if user toggles Redacted Mode back off later, wiped body stays redacted!
            store.updatePreferences { it.copy(redactedMode = false) }

            clock.advanceSeconds(35)
            engine.onNetworkAvailable()
            assertEquals(2, server.requestCount)
            val retryAttempt = json.decodeFromString(SmsIngestRequest.serializer(), server.takeRequest().body.readUtf8())
            assertTrue("Queued item must be upgraded to redacted=true!", retryAttempt.redacted)
            assertEquals("Queued plaintext body must be wiped!", "", retryAttempt.body)
            assertEquals("519204", retryAttempt.code)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun broadcastWaitTimeoutDoesNotOrphanSlowFirstAttemptAndPreEpochGateBlocksCancelledCalls() = runTest {
        val server = MockWebServer()
        // Slow 450ms first response returning 503, followed by 200 on retry
        server.enqueue(
            MockResponse()
                .setBodyDelay(450, TimeUnit.MILLISECONDS)
                .setHeadersDelay(450, TimeUnit.MILLISECONDS)
                .setResponseCode(503)
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"accepted":true,"duplicate":false,"seq":9}"""))
        server.start()

        val realScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val origin = "http://127.0.0.1:${server.port}"
            val backend = InMemoryStorageBackend()
            val store = CredentialStore(backend, JvmAesGcmEnvelopeCipher())
            store.savePairedServer(PairedServerCredentials(origin = origin, serverOtpTtlSeconds = 300))
            val clock = FakeMonotonicClock()
            val api = Fy1OtpApiClient()
            val engine = OtpRelayEngine(
                credentialStore = store,
                apiClient = api,
                clock = clock,
                externalScope = realScope,
                retryDelaysMs = longArrayOf(30_000L),
            )

            // Simulate SmsBroadcastReceiver timing out at 100ms while first HTTP call takes 450ms
            val deferred = engine.submitIncomingSms(
                sender = "10690077",
                body = "【Linear】您的验证码是 847291，请勿泄露。",
                simSlot = 1,
            )
            val waited = withTimeoutOrNull(100L) { deferred.await() }
            assertNull("Simulated broadcast window should time out before 450ms HTTP finishes", waited)

            // Wait for engine's own appScope job to complete the 450ms 503 attempt
            deferred.await()
            assertEquals("Item must remain tracked for retry instead of orphaned!", 1, engine.runtimeState.value.pendingQueueCount)

            // Advance clock & flush -> must deliver cleanly!
            clock.advanceSeconds(35)
            engine.onNetworkAvailable()
            assertEquals(0, engine.runtimeState.value.pendingQueueCount)
            assertEquals(1, engine.runtimeState.value.deliveredCountSession)

            // Pre-epoch gate test (B3): cancelling epoch 5 immediately blocks any call tagged with epoch <= 4
            // BEFORE reaching the network!
            val countBefore = server.requestCount
            api.cancelCallsBeforeEpoch(5L)
            val blockedOutcome = api.ingestSms(
                credentials = store.credentials.value!!,
                payload = SmsIngestRequest(
                    messageId = "stale",
                    deviceId = "d1",
                    deviceName = "Phone",
                    simSlot = 1,
                    sender = "1069",
                    body = "secret",
                    code = "111222",
                    issuer = "CF",
                    redacted = false,
                    ageSeconds = 0,
                    receivedAt = "2026-12-29T00:00:00Z",
                ),
                epoch = 4L,
            )
            assertEquals(IngestOutcome.CancelledByLifecycle, blockedOutcome)
            assertEquals("Pre-epoch call must never touch network!", countBefore, server.requestCount)

            // Pre-registration redactionEpoch gate test (B7): unredacted snapshot built at redactionEpoch=0
            // MUST be blocked before touching network once advanceRedactionEpochAndCancelUnredacted(1) runs!
            api.advanceRedactionEpochAndCancelUnredacted(1L)
            val stalePlaintextOutcome = api.ingestSms(
                credentials = store.credentials.value!!,
                payload = SmsIngestRequest(
                    messageId = "stale-plain",
                    deviceId = "d1",
                    deviceName = "Phone",
                    simSlot = 1,
                    sender = "1069",
                    body = "plaintext must never leak",
                    code = "333444",
                    issuer = "CF",
                    redacted = false,
                    ageSeconds = 0,
                    receivedAt = "2026-12-29T00:00:00Z",
                ),
                epoch = 5L,
                redactionEpoch = 0L,
            )
            assertEquals(IngestOutcome.CancelledByLifecycle, stalePlaintextOutcome)
            assertEquals("Stale unredacted snapshot must never touch network!", countBefore, server.requestCount)
        } finally {
            realScope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun submitBeforeServerSwitchNeverForwardsPreSwitchSmsToNewServer() = runTest {
        val serverA = MockWebServer()
        val serverB = MockWebServer()
        serverA.start()
        serverB.start()

        val pausedDispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
        val pausedScope = CoroutineScope(SupervisorJob() + pausedDispatcher)
        try {
            val originA = "http://127.0.0.1:${serverA.port}"
            val originB = "http://127.0.0.1:${serverB.port}"
            val backend = InMemoryStorageBackend()
            val store = CredentialStore(backend, JvmAesGcmEnvelopeCipher())
            store.savePairedServer(PairedServerCredentials(origin = originA, bearerToken = "tokA"))
            val engine = OtpRelayEngine(
                credentialStore = store,
                apiClient = Fy1OtpApiClient(),
                clock = FakeMonotonicClock(),
                externalScope = pausedScope,
            )

            // Submit SMS while paired to Server A, BEFORE pausedDispatcher runs the background coroutine
            val submitted = engine.submitIncomingSms(
                sender = "10690001",
                body = "【Cloudflare】您的验证码是 618294，5分钟内有效。",
                simSlot = 1,
            )

            // Immediately switch paired server to Server B (bumping epoch & changing origin)
            engine.cancelAndPurgeQueue()
            store.savePairedServer(PairedServerCredentials(origin = originB, bearerToken = "tokB"))

            // Now let pausedDispatcher execute the queued coroutine -> MUST drop without hitting A or B!
            testScheduler.advanceUntilIdle()
            submitted.await()
            assertEquals(0, serverA.requestCount)
            assertEquals(0, serverB.requestCount)
        } finally {
            pausedScope.cancel()
            serverA.shutdown()
            serverB.shutdown()
        }
    }

    @Test
    fun retriesTransientFailuresWithMonotonicAgeAndPurgesImmediatelyOnStopOrExpiry() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"accepted":true,"duplicate":false,"seq":5}"""))
        server.enqueue(MockResponse().setResponseCode(503))
        server.start()

        try {
            val origin = "http://127.0.0.1:${server.port}"
            val backend = InMemoryStorageBackend()
            val store = CredentialStore(backend, JvmAesGcmEnvelopeCipher())
            store.savePairedServer(PairedServerCredentials(origin = origin, serverOtpTtlSeconds = 180))
            val clock = FakeMonotonicClock()
            val engine = OtpRelayEngine(
                credentialStore = store,
                apiClient = Fy1OtpApiClient(),
                clock = clock,
                externalScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()),
                retryDelaysMs = longArrayOf(30_000L),
            )

            engine.handleIncomingSms(
                sender = "10690001",
                body = "【Linear】您的验证码是 519204，请尽快输入。",
                simSlot = 1,
            )
            assertEquals(1, server.requestCount)
            server.takeRequest()
            assertEquals(1, engine.runtimeState.value.pendingQueueCount)

            clock.advanceSeconds(42)
            engine.onNetworkAvailable()
            assertEquals(2, server.requestCount)
            val retryReq = json.decodeFromString(SmsIngestRequest.serializer(), server.takeRequest().body.readUtf8())
            assertEquals(42, retryReq.ageSeconds)
            assertEquals(0, engine.runtimeState.value.pendingQueueCount)
            assertEquals(1, engine.runtimeState.value.deliveredCountSession)

            engine.handleIncomingSms(
                sender = "10690002",
                body = "【Cloudflare】您的验证码是 827364，5分钟内有效。",
                simSlot = 1,
            )
            assertEquals(3, server.requestCount)
            assertEquals(1, engine.runtimeState.value.pendingQueueCount)

            store.updatePreferences { it.copy(monitoringEnabled = false) }
            engine.cancelAndPurgeQueue()
            assertEquals(0, engine.runtimeState.value.pendingQueueCount)

            engine.handleIncomingSms(
                sender = "10690003",
                body = "【GitHub】您的验证码是 192837，5分钟内有效。",
                simSlot = 1,
            )
            assertEquals(3, server.requestCount)

            store.updatePreferences { it.copy(monitoringEnabled = true) }
            clock.advanceSeconds(35)
            engine.onNetworkAvailable()
            engine.drainQueueNow()
            assertEquals(0, engine.runtimeState.value.pendingQueueCount)
            assertEquals(3, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun deduplicatesAcrossTwoMinuteBucketBoundaryEvictsOnTtlAndFailsClosedOnKeystoreTamper() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"accepted":true,"duplicate":false,"seq":1}"""))
        server.enqueue(MockResponse().setResponseCode(503))
        server.start()

        try {
            val origin = "http://127.0.0.1:${server.port}"
            val backend = InMemoryStorageBackend()
            val cipher = JvmAesGcmEnvelopeCipher()
            val store = CredentialStore(backend, cipher)
            store.savePairedServer(PairedServerCredentials(origin = origin, serverOtpTtlSeconds = 300))

            val clock = FakeMonotonicClock(elapsedMs = 5_000L, wallMs = 119_900L)
            val engine = OtpRelayEngine(
                credentialStore = store,
                apiClient = Fy1OtpApiClient(
                    baseClient = OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).build()
                ),
                clock = clock,
                externalScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()),
                retryDelaysMs = longArrayOf(30_000L),
            )

            val smsText = "【Cloudflare】您的验证码是 391048，5分钟内有效。"
            engine.handleIncomingSms("10691234", smsText, simSlot = 1)
            assertEquals(1, server.requestCount)

            clock.elapsedMs += 300L
            clock.wallMs = 120_200L
            engine.handleIncomingSms("10691234", smsText, simSlot = 1)
            assertEquals(1, server.requestCount)

            clock.advanceSeconds(500)
            engine.handleIncomingSms(
                sender = "10695555",
                body = "【GitHub】您的验证码是 901283。",
                simSlot = 1,
            )
            assertEquals(2, server.requestCount)
            assertEquals(1, engine.runtimeState.value.pendingQueueCount)
            clock.advanceSeconds(305)
            engine.drainQueueNow()
            assertEquals(2, server.requestCount)
            assertEquals(0, engine.runtimeState.value.pendingQueueCount)

            val originalEnc = backend.encBytes!!.clone()
            backend.encBytes = """{"v":1,"iv":"AAAA","ct":"BBBB"}""".encodeToByteArray()
            store.reload()
            assertNull(store.credentials.value)
            assertNotNull(store.keystoreError.value)
            assertFalse(engine.isActiveGateOpen())
            assertTrue(originalEnc.isNotEmpty())
        } finally {
            server.shutdown()
        }
    }
}
