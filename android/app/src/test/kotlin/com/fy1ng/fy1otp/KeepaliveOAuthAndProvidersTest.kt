package com.fy1ng.fy1otp

import com.fy1ng.fy1otp.core.AppPreferences
import com.fy1ng.fy1otp.core.CredentialStorageBackend
import com.fy1ng.fy1otp.core.CredentialStore
import com.fy1ng.fy1otp.core.EnvelopeCipher
import com.fy1ng.fy1otp.core.Fy1OtpApiClient
import com.fy1ng.fy1otp.core.ImapWorkerState
import com.fy1ng.fy1otp.core.IncomingOtpHub
import com.fy1ng.fy1otp.core.LocalImapAccountConfig
import com.fy1ng.fy1otp.core.LocalImapAuthType
import com.fy1ng.fy1otp.core.LocalImapMailRef
import com.fy1ng.fy1otp.core.MonotonicClock
import com.fy1ng.fy1otp.core.OtpRelayEngine
import com.fy1ng.fy1otp.core.PairedServerCredentials
import com.fy1ng.fy1otp.core.ServerOtpSyncClient
import com.fy1ng.fy1otp.core.ServerSyncConnectionState
import com.fy1ng.fy1otp.core.SmsCaptureSource
import com.fy1ng.fy1otp.core.WakeLease
import com.fy1ng.fy1otp.imap.DeviceCodePollOutcome
import com.fy1ng.fy1otp.imap.DirectImapClient
import com.fy1ng.fy1otp.imap.ImapAuthException
import com.fy1ng.fy1otp.imap.ImapProviderPresets
import com.fy1ng.fy1otp.imap.LocalImapAccountStore
import com.fy1ng.fy1otp.imap.LocalImapManager
import com.fy1ng.fy1otp.imap.LocalImapStorageBackend
import com.fy1ng.fy1otp.imap.LocalImapWorkerTuning
import com.fy1ng.fy1otp.imap.MicrosoftOAuthClient
import com.fy1ng.fy1otp.imap.MicrosoftOAuthPermanentException
import com.fy1ng.fy1otp.ui.LocalImapEditorState
import com.fy1ng.fy1otp.ui.MicrosoftOAuthFlowUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private class TestClock(
    @Volatile var elapsedMs: Long = 100_000L,
    @Volatile var wallMs: Long = 1_800_000_000_000L,
) : MonotonicClock {
    override fun elapsedRealtimeMs(): Long = elapsedMs
    override fun currentWallTimeMs(): Long = wallMs
}

private class MemCredBackend : CredentialStorageBackend {
    private var creds: ByteArray? = null
    private var prefs: AppPreferences = AppPreferences()

    override fun loadPreferences(): AppPreferences = prefs
    override fun savePreferences(prefs: AppPreferences) {
        this.prefs = prefs
    }

    override fun readEncryptedFile(): ByteArray? = creds?.clone()
    override fun writeEncryptedFileAtomically(bytes: ByteArray) {
        creds = bytes.clone()
    }

    override fun deleteEncryptedFile() {
        creds = null
    }
}

private class MemImapBackend : LocalImapStorageBackend {
    @Volatile
    var bytes: ByteArray? = null

    override fun readEncryptedFile(): ByteArray? = bytes?.clone()
    override fun writeEncryptedFileAtomically(bytes: ByteArray) {
        this.bytes = bytes.clone()
    }

    override fun deleteEncryptedFile() {
        bytes = null
    }
}

private class TestGcmCipher : EnvelopeCipher {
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

/**
 * Real loopback TCP IMAP server supporting SASL XOAUTH2 (both SASL-IR single-step and
 * 2-step continuation, plus error challenge `+ <b64>` -> empty `\r\n` ack -> tagged NO).
 */
private class LoopbackXoauth2ImapServer(
    val advertiseCapabilityInGreeting: Boolean = true,
    val advertiseSaslIr: Boolean = true,
    val sendErrorChallengeBeforeNo: Boolean = true,
    val acceptTokens: MutableSet<String> = HashSet(),
) : Closeable {
    private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val port: Int = serverSocket.localPort
    val receivedAuthLines = CopyOnWriteArrayList<String>()
    val receivedTokens = CopyOnWriteArrayList<String>()
    val errorAcksReceived = AtomicInteger(0)
    val storedSeenUids = CopyOnWriteArrayList<Long>()
    val connectionCount = AtomicInteger(0)
    private val activeSockets = CopyOnWriteArrayList<Socket>()

    @Volatile
    private var running = true

    private val acceptThread = Thread({
        while (running) {
            val sock = try {
                serverSocket.accept()
            } catch (_: Exception) {
                break
            }
            activeSockets.add(sock)
            connectionCount.incrementAndGet()
            Thread({ handleConn(sock) }, "xoauth2-imap-${sock.port}").apply {
                isDaemon = true
                start()
            }
        }
    }, "xoauth2-imap-accept").apply {
        isDaemon = true
        start()
    }

    private fun handleConn(sock: Socket) {
        try {
            val input = BufferedInputStream(sock.getInputStream())
            val output = BufferedOutputStream(sock.getOutputStream())

            fun send(s: String) {
                synchronized(output) {
                    output.write(s.toByteArray(StandardCharsets.ISO_8859_1))
                    output.flush()
                }
            }

            if (advertiseCapabilityInGreeting) {
                val saslIr = if (advertiseSaslIr) " SASL-IR" else ""
                send("* OK [CAPABILITY IMAP4rev1 AUTH=XOAUTH2$saslIr] ExchangeMock Ready\r\n")
            } else {
                send("* OK ExchangeMock Ready\r\n")
            }

            var inIdle = false
            var idleTag = ""

            while (running && !sock.isClosed) {
                val line = readLine(input) ?: return
                if (inIdle) {
                    if (line.trim().equals("DONE", ignoreCase = true)) {
                        inIdle = false
                        send("$idleTag OK IDLE completed\r\n")
                    }
                    continue
                }

                val sp1 = line.indexOf(' ')
                if (sp1 <= 0) continue
                val tag = line.substring(0, sp1)
                val rest = line.substring(sp1 + 1)
                val sp2 = rest.indexOf(' ')
                val cmd = (if (sp2 < 0) rest else rest.substring(0, sp2)).uppercase(Locale.US)
                val args = if (sp2 < 0) "" else rest.substring(sp2 + 1)

                when (cmd) {
                    "CAPABILITY" -> {
                        val saslIr = if (advertiseSaslIr) " SASL-IR" else ""
                        send("* CAPABILITY IMAP4rev1 AUTH=XOAUTH2$saslIr IDLE\r\n")
                        send("$tag OK CAPABILITY completed\r\n")
                    }

                    "AUTHENTICATE" -> {
                        receivedAuthLines.add(line)
                        val parts = args.split(' ', limit = 2)
                        val b64Payload = if (parts.size == 2 && parts[1].isNotBlank()) {
                            parts[1].trim()
                        } else {
                            send("+ \r\n")
                            readLine(input)?.trim().orEmpty()
                        }
                        val decoded = runCatching {
                            String(Base64.getDecoder().decode(b64Payload), StandardCharsets.UTF_8)
                        }.getOrDefault("")
                        val bearer = Regex("""auth=Bearer ([^\u0001]+)""").find(decoded)?.groupValues?.getOrNull(1).orEmpty()
                        receivedTokens.add(bearer)

                        val ok = synchronized(acceptTokens) { bearer in acceptTokens }
                        if (ok) {
                            send("$tag OK AUTHENTICATE completed.\r\n")
                        } else {
                            if (sendErrorChallengeBeforeNo) {
                                val errJson = """{"status":"401","schemes":"Bearer"}"""
                                val errB64 = Base64.getEncoder().encodeToString(errJson.toByteArray(StandardCharsets.UTF_8))
                                send("+ $errB64\r\n")
                                val ack = readLine(input)
                                if (ack != null && ack.isEmpty()) {
                                    errorAcksReceived.incrementAndGet()
                                }
                            }
                            send("$tag NO AUTHENTICATE failed.\r\n")
                        }
                    }

                    "EXAMINE", "SELECT" -> {
                        send("* 0 EXISTS\r\n")
                        send("* OK [UIDVALIDITY 7777] UIDs valid\r\n")
                        send("* OK [UIDNEXT 1] Predicted next UID\r\n")
                        if (cmd == "EXAMINE") {
                            send("$tag OK [READ-ONLY] EXAMINE completed\r\n")
                        } else {
                            send("$tag OK [READ-WRITE] SELECT completed\r\n")
                        }
                    }

                    "UID" -> {
                        val parts = args.split(' ', limit = 3)
                        if (parts.size == 3 && parts[0].equals("STORE", ignoreCase = true)) {
                            parts[1].toLongOrNull()?.let { storedSeenUids.add(it) }
                        }
                        send("$tag OK UID completed\r\n")
                    }

                    "IDLE" -> {
                        inIdle = true
                        idleTag = tag
                        send("+ idling\r\n")
                    }

                    "LOGOUT" -> {
                        send("* BYE logging out\r\n")
                        send("$tag OK LOGOUT completed\r\n")
                        return
                    }

                    else -> send("$tag OK\r\n")
                }
            }
        } catch (_: Exception) {
        } finally {
            activeSockets.remove(sock)
            runCatching { sock.close() }
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        var any = false
        while (true) {
            val b = input.read()
            if (b < 0) return if (any) String(buf.toByteArray(), StandardCharsets.ISO_8859_1) else null
            any = true
            if (b == '\n'.code) break
            buf.write(b)
        }
        val arr = buf.toByteArray()
        val len = if (arr.isNotEmpty() && arr[arr.lastIndex] == '\r'.code.toByte()) arr.size - 1 else arr.size
        return String(arr, 0, len, StandardCharsets.ISO_8859_1)
    }

    override fun close() {
        running = false
        runCatching { serverSocket.close() }
        for (s in activeSockets.toList()) runCatching { s.close() }
        runCatching { acceptThread.join(1_000) }
    }
}

private suspend fun awaitCond(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (predicate()) return
        delay(20L)
    }
    assertTrue("Timed out after ${timeoutMs}ms waiting for condition", predicate())
}

class KeepaliveOAuthAndProvidersTest {

    @Test
    fun wakeLeaseHeldAcrossSmsTransientRetryReleasedOnDeliveryAndCappedOnOutage() = runBlocking {
        val clock = TestClock()
        val credStore = CredentialStore(MemCredBackend(), TestGcmCipher())
        val server = MockWebServer()
        val attempts = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = attempts.incrementAndGet()
                return if (n == 1) {
                    MockResponse().setResponseCode(503).setBody("temporary outage")
                } else {
                    MockResponse().setResponseCode(200)
                        .setBody("""{"accepted":true,"deduplicated":false,"id":"otp-wake-1"}""")
                }
            }
        }
        server.start()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val origin = server.url("/").toString().trimEnd('/')
            credStore.savePairedServer(
                PairedServerCredentials(
                    origin = origin,
                    authRequired = false,
                    bearerToken = "",
                    serverOtpTtlSeconds = 300,
                )
            ).getOrThrow()
            credStore.updatePreferences { it.copy(monitoringEnabled = true) }

            val engine = OtpRelayEngine(
                credentialStore = credStore,
                apiClient = Fy1OtpApiClient(),
                clock = clock,
                externalScope = scope,
                retryDelaysMs = longArrayOf(220L, 400L),
                maxSmsWakeLeaseMs = 5_000L,
            )

            // 1. Non-OTP SMS releases WakeLease immediately.
            val nonOtpReleases = AtomicInteger(0)
            engine.handleIncomingSms(
                sender = "13800138000",
                body = "今晚一起吃饭吗？",
                simSlot = 1,
                source = SmsCaptureSource.BROADCAST,
                wakeLease = WakeLease { nonOtpReleases.incrementAndGet() },
            )
            assertEquals("Non-OTP SMS must release WakeLease immediately", 1, nonOtpReleases.get())

            // 2. OTP SMS holds WakeLease across 1st transient failure until 2nd attempt delivers!
            val otpReleases = AtomicInteger(0)
            engine.handleIncomingSms(
                sender = "1069001",
                body = "【Cloudflare】您的验证码是 482910，5分钟内有效。",
                simSlot = 1,
                source = SmsCaptureSource.BROADCAST,
                wakeLease = WakeLease { otpReleases.incrementAndGet() },
            )
            assertEquals("First attempt failed transiently; WakeLease MUST still be held for retry", 0, otpReleases.get())
            assertEquals(1, attempts.get())

            // Advance fake clock past 220ms retry delay while wake timer runs
            delay(250L)
            clock.elapsedMs += 300L
            engine.drainQueueNow()
            awaitCond { attempts.get() >= 2 && otpReleases.get() == 1 }
            assertEquals("WakeLease must be released exactly once on successful retry delivery", 1, otpReleases.get())

            // 3. Persistent outage releases WakeLease cleanly at bounded maxSmsWakeLeaseMs cap!
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(503).setBody("still down")
            }
            val cappedEngine = OtpRelayEngine(
                credentialStore = credStore,
                apiClient = Fy1OtpApiClient(),
                clock = clock,
                externalScope = scope,
                retryDelaysMs = longArrayOf(60_000L),
                maxSmsWakeLeaseMs = 150L,
            )
            val capReleases = AtomicInteger(0)
            cappedEngine.handleIncomingSms(
                sender = "1069002",
                body = "【GitHub】验证码 918273，10分钟内有效。",
                simSlot = 1,
                wakeLease = WakeLease { capReleases.incrementAndGet() },
            )
            awaitCond(timeoutMs = 2_000L) { capReleases.get() == 1 }
            assertEquals("Bounded wake cap must release lease once", 1, capReleases.get())
            cappedEngine.cancelAndPurgeQueue()
        } finally {
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun directImapXoauth2HandlesSaslIrTwoStepLongTokenAndErrorChallengeCleanly() {
        val longJwtToken = "eyJhbGciOiJSUzI1NiJ9." + "A".repeat(1400) + ".sig_secret_tail_999"

        // Case 1: SASL-IR single-step with >1.4KB JWT (must contain ZERO base64 line wraps!)
        LoopbackXoauth2ImapServer(
            advertiseCapabilityInGreeting = true,
            advertiseSaslIr = true,
            acceptTokens = hashSetOf(longJwtToken),
        ).use { srv ->
            DirectImapClient.connect("127.0.0.1", srv.port, useTls = false).use { client ->
                client.awaitGreeting()
                client.authenticateXoauth2("student@outlook.com", longJwtToken)
                assertEquals(listOf(longJwtToken), srv.receivedTokens.toList())
                assertTrue(
                    "SASL-IR must send initial response on single line",
                    srv.receivedAuthLines.first().contains("AUTHENTICATE XOAUTH2 ") &&
                        !srv.receivedAuthLines.first().contains("\n"),
                )
            }
        }

        // Case 2: Greeting without CAPABILITY and server WITHOUT SASL-IR -> auto CAPABILITY + 2-step `+ ` continuation
        LoopbackXoauth2ImapServer(
            advertiseCapabilityInGreeting = false,
            advertiseSaslIr = false,
            acceptTokens = hashSetOf("token-2step"),
        ).use { srv ->
            DirectImapClient.connect("127.0.0.1", srv.port, useTls = false).use { client ->
                client.awaitGreeting()
                client.authenticateXoauth2("u@school.edu.cn", "token-2step")
                assertEquals(listOf("token-2step"), srv.receivedTokens.toList())
                assertTrue(
                    "Non-SASL-IR must send bare AUTHENTICATE XOAUTH2 first",
                    srv.receivedAuthLines.first().endsWith("AUTHENTICATE XOAUTH2"),
                )
            }
        }

        // Case 3: Server rejects token with `+ <error-b64>` -> client sends single `\r\n` ack -> tagged `NO AUTHENTICATE failed.`
        LoopbackXoauth2ImapServer(
            advertiseCapabilityInGreeting = true,
            advertiseSaslIr = true,
            sendErrorChallengeBeforeNo = true,
            acceptTokens = hashSetOf("different-valid-token"),
        ).use { srv ->
            DirectImapClient.connect("127.0.0.1", srv.port, useTls = false, commandTimeoutMs = 3_000).use { client ->
                client.awaitGreeting()
                var caught: ImapAuthException? = null
                try {
                    client.authenticateXoauth2("u@outlook.com", longJwtToken)
                } catch (e: ImapAuthException) {
                    caught = e
                }
                assertNotNull("Rejected XOAUTH2 must throw ImapAuthException promptly", caught)
                assertEquals("Client must send exactly one empty CRLF ack after + error challenge", 1, srv.errorAcksReceived.get())
                assertFalse(
                    "Exception message must NEVER leak access token",
                    caught!!.message.orEmpty().contains(longJwtToken),
                )
            }
        }
    }

    @Test
    fun microsoftOAuthClientDeviceCodePollingAndSilentRefreshWithoutVersionBump() = runBlocking {
        val clock = TestClock(wallMs = 1_800_000_000_000L)
        val devicePollStep = AtomicInteger(0)
        val refreshCalls = AtomicInteger(0)
        val refreshMode = AtomicReference("rotate_omit_refresh")

        val oauthServer = MockWebServer()
        oauthServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/devicecode") {
                    return MockResponse().setResponseCode(200).setBody(
                        """{"device_code":"dev-code-1","user_code":"ABCD-1234","verification_uri":"https://microsoft.com/devicelogin","expires_in":900,"interval":2}"""
                    )
                }
                val bodyStr = request.body.readUtf8()
                val params = bodyStr.split('&').mapNotNull { kv ->
                    val parts = kv.split('=', limit = 2)
                    if (parts.size == 2) {
                        URLDecoder.decode(parts[0], "UTF-8") to URLDecoder.decode(parts[1], "UTF-8")
                    } else null
                }.toMap()

                val grant = params["grant_type"].orEmpty()
                return if (grant == "urn:ietf:params:oauth:grant-type:device_code") {
                    when (devicePollStep.incrementAndGet()) {
                        1 -> MockResponse().setResponseCode(400).setBody("""{"error":"authorization_pending"}""")
                        2 -> MockResponse().setResponseCode(400).setBody("""{"error":"slow_down"}""")
                        else -> MockResponse().setResponseCode(200)
                            .setBody("""{"access_token":"tok-initial","refresh_token":"ref-initial","expires_in":3600}""")
                    }
                } else {
                    val n = refreshCalls.incrementAndGet()
                    when (refreshMode.get()) {
                        "rotate_omit_refresh" -> MockResponse().setResponseCode(200)
                            .setBody("""{"access_token":"tok-refreshed-$n","expires_in":3600}""")
                        "rotate_new_refresh" -> MockResponse().setResponseCode(200)
                            .setBody("""{"access_token":"tok-refreshed-$n","refresh_token":"ref-rotated-$n","expires_in":3600}""")
                        else -> MockResponse().setResponseCode(400)
                            .setBody("""{"error":"invalid_grant","error_description":"AADSTS70000 revoked"}""")
                    }
                }
            }
        }
        oauthServer.start()

        val imapServer = LoopbackXoauth2ImapServer(
            advertiseCapabilityInGreeting = true,
            advertiseSaslIr = true,
            acceptTokens = hashSetOf("tok-refreshed-1"),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        try {
            val baseUrl = oauthServer.url("/").toString().trimEnd('/')
            val oauthClient = MicrosoftOAuthClient(baseUrl = baseUrl, clock = clock)

            // 1. Device code start + poll sequence (pending -> slow_down -> authorized)
            val dc = oauthClient.startDeviceCode().getOrThrow()
            assertEquals("ABCD-1234", dc.userCode)
            assertEquals("https://microsoft.com/devicelogin", dc.verificationUri)
            assertEquals(DeviceCodePollOutcome.Pending, oauthClient.pollDeviceCodeOnce("", dc.deviceCode))
            assertEquals(DeviceCodePollOutcome.SlowDown, oauthClient.pollDeviceCodeOnce("", dc.deviceCode))
            val authOut = oauthClient.pollDeviceCodeOnce("", dc.deviceCode)
            assertTrue(authOut is DeviceCodePollOutcome.Authorized)
            val tok = (authOut as DeviceCodePollOutcome.Authorized).token
            assertEquals("tok-initial", tok.accessToken)
            assertEquals("ref-initial", tok.refreshToken)

            // 2. Store persistence with empty password + secret redaction in toString()
            val backend = MemImapBackend()
            val store = LocalImapAccountStore(backend, TestGcmCipher())
            val saved = store.upsertAccount(
                LocalImapAccountConfig(
                    id = "acc-ms-1",
                    name = "Outlook",
                    provider = "outlook",
                    email = "user@outlook.com",
                    imapHost = "127.0.0.1",
                    imapPort = imapServer.port,
                    useTls = false,
                    authType = LocalImapAuthType.OAUTH_MICROSOFT,
                    password = "",
                    oauthAccessToken = "tok-expired-old",
                    oauthRefreshToken = "ref-initial",
                    oauthTokenExpiresAtMs = clock.wallMs - 10_000L, // Already expired -> must trigger silent refresh!
                    markReadOnCopy = true,
                    enabled = true,
                )
            ).getOrThrow()
            assertEquals(1L, saved.version)
            assertFalse("toString must never leak accessToken", saved.toString().contains("tok-expired-old"))
            assertFalse("toString must never leak refreshToken", saved.toString().contains("ref-initial"))

            // 3. LocalImapManager silently refreshes expired token WITHOUT bumping account.version!
            val manager = LocalImapManager(
                accountStore = store,
                onOtpExtracted = {},
                scope = scope,
                clock = clock,
                oauthClient = oauthClient,
                tuning = LocalImapWorkerTuning(initialBackoffMs = 50L, backoffJitterMaxMs = 0L),
                startPaused = false,
            )
            try {
                awaitCond { manager.statusOf(saved.id).state == ImapWorkerState.IDLE }
                assertEquals(1, refreshCalls.get())
                val storedAfterRefresh = store.getAccount(saved.id)!!
                assertEquals("Silent refresh must NOT bump account.version", 1L, storedAfterRefresh.version)
                assertEquals("tok-refreshed-1", storedAfterRefresh.oauthAccessToken)
                assertEquals("Existing refresh token must be preserved when omitted", "ref-initial", storedAfterRefresh.oauthRefreshToken)

                // Verify mark-read with original version=1 still works without version mismatch!
                val enqueued = manager.enqueueMarkRead(
                    LocalImapMailRef(
                        accountId = saved.id,
                        accountVersion = 1L,
                        mailbox = "INBOX",
                        uidValidity = 7777L,
                        uid = 42L,
                        autoMarkEligible = true,
                    )
                )
                assertTrue("enqueueMarkRead must succeed because silent refresh kept version=1", enqueued)
                awaitCond { 42L in imapServer.storedSeenUids }

                // 4. Test 1x forced refresh on XOAUTH2 auth rejection when server expects rotated token
                refreshMode.set("rotate_new_refresh")
                synchronized(imapServer.acceptTokens) {
                    imapServer.acceptTokens.clear()
                    imapServer.acceptTokens.add("tok-refreshed-2")
                }
                // Force reconnect; stored token "tok-refreshed-1" is rejected once -> manager forces refresh -> gets "tok-refreshed-2" -> IDLE!
                manager.onNetworkTopologyChanged()
                awaitCond {
                    store.getAccount(saved.id)?.oauthAccessToken == "tok-refreshed-2" &&
                        manager.statusOf(saved.id).state == ImapWorkerState.IDLE
                }
                assertEquals("Rotated refresh token must be persisted", "ref-rotated-2", store.getAccount(saved.id)?.oauthRefreshToken)
                assertEquals("Forced refresh must STILL keep version=1", 1L, store.getAccount(saved.id)?.version)

                // 5. Permanent invalid_grant enters AUTH_ERROR cleanly
                refreshMode.set("invalid_grant")
                synchronized(imapServer.acceptTokens) { imapServer.acceptTokens.clear() }
                manager.onNetworkTopologyChanged()
                awaitCond { manager.statusOf(saved.id).state == ImapWorkerState.AUTH_ERROR }

                // Verify MicrosoftOAuthClient distinguishes permanent error type
                val permRes = oauthClient.refreshAccessToken("", "ref-rotated-2")
                assertTrue(permRes.exceptionOrNull() is MicrosoftOAuthPermanentException)
            } finally {
                manager.stopAndJoin()
            }
        } finally {
            scope.cancel()
            imapServer.close()
            oauthServer.shutdown()
        }
    }

    @Test
    fun unifiedFourteenProvidersLegacyMigrationAndEditorStateWorkEndToEnd() {
        // 1. Canonical 14 providers match PC IDs & exact primary/more split
        assertEquals(
            listOf("qq", "163", "gmail", "outlook", "icloud", "yahoo"),
            ImapProviderPresets.primary.map { it.id },
        )
        assertEquals(
            listOf("m365_edu", "aliyun", "exmail_qq", "qiye_163", "feishu", "sina", "carrier", "custom"),
            ImapProviderPresets.more.map { it.id },
        )
        assertEquals(
            listOf(
                "qq", "163", "gmail", "outlook", "icloud", "yahoo",
                "m365_edu", "aliyun", "exmail_qq", "qiye_163", "feishu", "sina", "carrier", "custom",
            ),
            ImapProviderPresets.all.map { it.id },
        )

        // 2. Alias normalization
        assertEquals("163", ImapProviderPresets.normalizeProviderId("126"))
        assertEquals("163", ImapProviderPresets.normalizeProviderId("yeah"))
        assertEquals("carrier", ImapProviderPresets.normalizeProviderId("139"))
        assertEquals("carrier", ImapProviderPresets.normalizeProviderId("189"))
        assertEquals("exmail_qq", ImapProviderPresets.normalizeProviderId("tencent_exmail"))
        assertEquals("qiye_163", ImapProviderPresets.normalizeProviderId("qiye163"))
        assertEquals("qiye_163", ImapProviderPresets.normalizeProviderId("netease_qiye"))
        assertEquals("qiye_163", ImapProviderPresets.normalizeProviderId("163_qiye"))
        assertEquals("qiye_163", ImapProviderPresets.normalizeProviderId("netease_exmail"))

        // 3. Legacy stored provider "126" migrates to "163" while keeping imap.126.com & sendImapId
        val backend = MemImapBackend()
        val cipher = TestGcmCipher()
        val store = LocalImapAccountStore(backend, cipher)
        val legacy126 = store.upsertAccount(
            LocalImapAccountConfig(
                id = "legacy-126",
                name = "网易 126",
                provider = "126",
                email = "alice@126.com",
                imapHost = "imap.126.com",
                imapPort = 993,
                password = "secret",
            )
        ).getOrThrow()
        assertEquals("163", legacy126.provider)
        assertEquals("imap.126.com", legacy126.imapHost)
        assertTrue(legacy126.sendImapId)

        // 4. Aliyun personal vs enterprise custom domain split + partial typing guard + clean switch-back
        val aliStart = LocalImapEditorState().withProviderPreset("aliyun")
        assertEquals("imap.aliyun.com", aliStart.imapHost)
        // Typing 'bob@' -> 'bob@al' -> 'bob@aliyun.co' must NEVER prematurely jump to enterprise!
        for (partial in listOf("bob@", "bob@al", "bob@aliyun.co", "bob@acme.")) {
            val mid = aliStart.withEmailUpdated(partial)
            assertEquals("Partial '$partial' must stay on personal domainIdx=0", 0, mid.domainIdx)
            assertEquals("Partial '$partial' must keep imap.aliyun.com", "imap.aliyun.com", mid.imapHost)
        }
        val aliPersonal = aliStart.withEmailUpdated("bob@aliyun.com")
        assertEquals("bob", aliPersonal.localInput)
        assertEquals(0, aliPersonal.domainIdx)
        assertEquals("bob@aliyun.com", aliPersonal.assembledEmail)
        assertEquals("imap.aliyun.com", aliPersonal.imapHost)

        val aliCorp = aliStart.withEmailUpdated("ceo@mycompany.cn")
        assertEquals("ceo@mycompany.cn", aliCorp.localInput)
        assertEquals(1, aliCorp.domainIdx)
        assertEquals("ceo@mycompany.cn", aliCorp.assembledEmail)
        assertEquals("imap.qiye.aliyun.com", aliCorp.imapHost)

        // Switching explicitly back from enterprise to @aliyun.com must strip '@mycompany.cn' cleanly!
        val aliBackToPersonal = aliCorp.withDomainSelected(0)
        assertEquals("ceo", aliBackToPersonal.localInput)
        assertEquals(0, aliBackToPersonal.domainIdx)
        assertEquals("ceo@aliyun.com", aliBackToPersonal.assembledEmail)
        assertEquals("imap.aliyun.com", aliBackToPersonal.imapHost)

        // 5. Carrier 139 / 189 domain switch + Gmail 4-group app password space stripping
        val carEditor = LocalImapEditorState().withProviderPreset("carrier").withDomainSelected(1)
        assertEquals("imap.189.cn", carEditor.imapHost)
        assertEquals("13800@189.cn", carEditor.withEmailUpdated("13800").assembledEmail)

        val gmailCfg = LocalImapEditorState()
            .withProviderPreset("gmail")
            .withEmailUpdated("fyingwork")
            .copy(password = "abcd efgh ijkl mnop")
            .toConfigOrError()
            .getOrThrow()
        assertEquals("fyingwork@gmail.com", gmailCfg.email)
        assertEquals("abcdefghijklmnop", gmailCfg.password)

        // 6. Outlook OAuth editor requires authorization before save, then builds empty-password OAuth config
        val outlookEd = LocalImapEditorState()
            .withProviderPreset("outlook")
            .withEmailUpdated("dev@hotmail.com")
        assertEquals("dev", outlookEd.localInput)
        assertEquals(1, outlookEd.domainIdx)
        assertEquals(LocalImapAuthType.OAUTH_MICROSOFT, outlookEd.authType)
        assertTrue("Unauthorized Outlook draft must fail validation", outlookEd.toConfigOrError().isFailure)

        val outlookAuthorized = outlookEd.copy(
            oauthFlow = MicrosoftOAuthFlowUiState(
                authorized = true,
                accessToken = "acc-tok",
                refreshToken = "ref-tok",
                expiresAtWallMs = 1_900_000_000_000L,
            )
        ).toConfigOrError().getOrThrow()
        assertEquals("dev@hotmail.com", outlookAuthorized.email)
        assertEquals(LocalImapAuthType.OAUTH_MICROSOFT, outlookAuthorized.authType)
        assertEquals("", outlookAuthorized.password)
        assertEquals("acc-tok", outlookAuthorized.oauthAccessToken)

        // 7. NetEase Enterprise Mail (qiye_163): HZ default node, North China switch, free edu/corp domain & IMAP ID
        val qiyeStart = LocalImapEditorState().withProviderPreset("qiye_163")
        assertEquals("imaphz.qiye.163.com", qiyeStart.imapHost)
        assertTrue(qiyeStart.sendImapId)
        assertEquals(
            listOf("imaphz.qiye.163.com", "imap.qiye.163.com"),
            qiyeStart.preset.imapNodes.map { it.host },
        )
        val qiyeHzCfg = qiyeStart
            .withEmailUpdated("student@whpu.edu.cn")
            .copy(password = "auth-code-163")
            .toConfigOrError()
            .getOrThrow()
        assertEquals("qiye_163", qiyeHzCfg.provider)
        assertEquals("student@whpu.edu.cn", qiyeHzCfg.email)
        assertEquals("imaphz.qiye.163.com", qiyeHzCfg.imapHost)
        assertTrue(qiyeHzCfg.sendImapId)

        val qiyeNorthCfg = qiyeStart
            .withEmailUpdated("ops@company.cn")
            .withImapNodeSelected("imap.qiye.163.com")
            .copy(password = "auth-code-bj")
            .toConfigOrError()
            .getOrThrow()
        assertEquals("imap.qiye.163.com", qiyeNorthCfg.imapHost)
        assertTrue(qiyeNorthCfg.sendImapId)
        val qiyeReloaded = LocalImapEditorState.fromExisting(qiyeNorthCfg)
        assertEquals("qiye_163", qiyeReloaded.providerId)
        assertEquals("ops@company.cn", qiyeReloaded.localInput)
        assertEquals("imap.qiye.163.com", qiyeReloaded.imapHost)
        assertEquals("ref-tok", outlookAuthorized.oauthRefreshToken)
    }

    @Test
    fun concurrentWakeProbesDoNotKillWebSocketHeartbeatLoop() = runBlocking {
        val clock = TestClock()
        val credStore = CredentialStore(MemCredBackend(), TestGcmCipher())
        val wsServer = MockWebServer()
        val openCount = AtomicInteger(0)
        val pingCount = AtomicInteger(0)
        val serverSockets = CopyOnWriteArrayList<WebSocket>()

        wsServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path?.startsWith("/ws") == true) {
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSockets.add(webSocket)
                            openCount.incrementAndGet()
                            webSocket.send("""{"type":"snapshot","seq":1,"data":{"otps":[]}}""")
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            if (text.contains("\"ping\"")) {
                                pingCount.incrementAndGet()
                                // Delay pong slightly so concurrent wakeAndVerifyConnection overlaps in-flight ping!
                                Thread {
                                    Thread.sleep(90L)
                                    webSocket.send("""{"type":"pong"}""")
                                }.start()
                            }
                        }
                    })
                }
                return MockResponse().setResponseCode(200).setBody("{}")
            }
        }
        wsServer.start()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val hub = IncomingOtpHub(clock = clock, scope = scope, enableBackgroundReaper = false)
        try {
            val origin = wsServer.url("/").toString().trimEnd('/')
            credStore.savePairedServer(
                PairedServerCredentials(
                    origin = origin,
                    authRequired = false,
                    bearerToken = "",
                    serverOtpTtlSeconds = 300,
                )
            ).getOrThrow()
            credStore.updatePreferences { it.copy(monitoringEnabled = true, reversePushEnabled = true) }

            val syncClient = ServerOtpSyncClient(
                credentialStore = credStore,
                apiClient = Fy1OtpApiClient(),
                incomingOtpHub = hub,
                clock = clock,
                appScope = scope,
                pingIntervalMs = 180L,
                pongTimeoutMs = 2_000L,
            )
            try {
                syncClient.start()
                awaitCond { syncClient.connectionState.value == ServerSyncConnectionState.CONNECTED }

                // Wait for the first periodic heartbeat ping to enter its 90ms pong-await window,
                // then fire 3 concurrent wakeAndVerifyConnection calls right on top of it!
                awaitCond { pingCount.get() >= 1 }
                val wakeJobs = (1..3).map { idx ->
                    async { syncClient.wakeAndVerifyConnection("concurrent_wake_$idx") }
                }
                wakeJobs.awaitAll()

                // Heartbeat loop MUST remain alive on the SAME WS session and emit multiple subsequent pings!
                val pingsAfterWake = pingCount.get()
                awaitCond(timeoutMs = 3_000L) { pingCount.get() >= pingsAfterWake + 2 }
                assertEquals("Connection must stay open without spurious reconnect", 1, openCount.get())
                assertEquals(ServerSyncConnectionState.CONNECTED, syncClient.connectionState.value)
            } finally {
                syncClient.stop()
            }
        } finally {
            serverSockets.forEach { runCatching { it.cancel() } }
            hub.close()
            scope.cancel()
            wsServer.shutdown()
        }
    }

    @Test
    fun wakeProbeReconnectsHalfOpenSocketWithinBudgetAndCancelledProbeNeverLeaksWaiter() = runBlocking {
        val clock = TestClock()
        val credStore = CredentialStore(MemCredBackend(), TestGcmCipher())
        val wsServer = MockWebServer()
        val openCount = AtomicInteger(0)
        val pingCount = AtomicInteger(0)
        val dropAllPingsOnFirstSocket = AtomicInteger(1) // 1 = drop pings on conn #1 (silent half-open NAT dead socket)
        val serverSockets = CopyOnWriteArrayList<WebSocket>()

        wsServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path?.startsWith("/ws") == true) {
                    val connNum = openCount.incrementAndGet()
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSockets.add(webSocket)
                            webSocket.send("""{"type":"snapshot","seq":1,"data":{"otps":[]}}""")
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            if (text.contains("\"ping\"")) {
                                val n = pingCount.incrementAndGet()
                                val shouldDrop = (connNum == 1 && dropAllPingsOnFirstSocket.get() == 1) ||
                                    (connNum == 2 && n == 2) // drop only 1st ping on conn #2 to test cancelled wake cleanup!
                                if (!shouldDrop) {
                                    webSocket.send("""{"type":"pong"}""")
                                }
                            }
                        }
                    })
                }
                return MockResponse().setResponseCode(200).setBody("{}")
            }
        }
        wsServer.start()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val hub = IncomingOtpHub(clock = clock, scope = scope, enableBackgroundReaper = false)
        try {
            val origin = wsServer.url("/").toString().trimEnd('/')
            credStore.savePairedServer(
                PairedServerCredentials(
                    origin = origin,
                    authRequired = false,
                    bearerToken = "",
                    serverOtpTtlSeconds = 300,
                )
            ).getOrThrow()
            credStore.updatePreferences { it.copy(monitoringEnabled = true, reversePushEnabled = true) }

            // Deliberately keep pongTimeoutMs huge (10s) while wakePongTimeoutMs is short (250ms)
            // so this test FAILS immediately if wakeAndVerifyConnection mistakenly uses pongTimeoutMs!
            val syncClient = ServerOtpSyncClient(
                credentialStore = credStore,
                apiClient = Fy1OtpApiClient(),
                incomingOtpHub = hub,
                clock = clock,
                appScope = scope,
                pingIntervalMs = 350L,
                pongTimeoutMs = 10_000L,
                wakePongTimeoutMs = 250L,
            )
            try {
                syncClient.start()
                awaitCond { syncClient.connectionState.value == ServerSyncConnectionState.CONNECTED && openCount.get() == 1 }

                // 1. Half-open dead socket: wake probe inside 2s outer budget MUST time out at ~250ms
                //    and trigger forceReconnectSession -> opens conn #2 cleanly!
                val completedWithinBudget = withTimeoutOrNull(2_000L) {
                    syncClient.wakeAndVerifyConnection("screen_on_half_open")
                    true
                } ?: false
                assertTrue("Wake probe must finish well inside BroadcastReceiver budget", completedWithinBudget)
                awaitCond(timeoutMs = 2_000L) { openCount.get() == 2 && syncClient.connectionState.value == ServerSyncConnectionState.CONNECTED }

                // 2. Caller-cancelled wake probe on conn #2 (server drops 1st ping on conn #2):
                //    cancel wake probe after 60ms -> appScope cleanup expires waiter at 250ms ->
                //    subsequent heartbeatJob ping STILL fires & gets pong on SAME conn #2!
                val wakeJob = launch {
                    syncClient.wakeAndVerifyConnection("cancelled_early")
                }
                delay(60L)
                wakeJob.cancel()

                // Wait for appScope timeout cleanup (250ms) + next heartbeatJob pings (350ms each)
                val baselinePings = pingCount.get()
                awaitCond(timeoutMs = 2_500L) { pingCount.get() >= baselinePings + 2 }
                assertEquals("Conn #2 must stay healthy after cancelled wake probe", 2, openCount.get())
                assertEquals(ServerSyncConnectionState.CONNECTED, syncClient.connectionState.value)
            } finally {
                syncClient.stop()
            }
        } finally {
            serverSockets.forEach { runCatching { it.cancel() } }
            hub.close()
            scope.cancel()
            wsServer.shutdown()
        }
    }
}
