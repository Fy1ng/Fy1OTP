package com.fy1ng.fy1otp

import com.fy1ng.fy1otp.core.ClaimOutcome
import com.fy1ng.fy1otp.core.EndpointKind
import com.fy1ng.fy1otp.core.EndpointPolicy
import com.fy1ng.fy1otp.core.EndpointValidationResult
import com.fy1ng.fy1otp.core.Fy1OtpApiClient
import com.fy1ng.fy1otp.core.IngestOutcome
import com.fy1ng.fy1otp.core.LanDiscoveryScanner
import com.fy1ng.fy1otp.core.LanDiscoveryVia
import com.fy1ng.fy1otp.core.LanNetworkProvider
import com.fy1ng.fy1otp.core.PairedServerCredentials
import com.fy1ng.fy1otp.core.PhysicalIpv4Subnet
import com.fy1ng.fy1otp.core.PhysicalIpv6Prefix
import com.fy1ng.fy1otp.core.PhysicalLanCandidate
import com.fy1ng.fy1otp.core.SafePhysicalNetworkSocketFactory
import com.fy1ng.fy1otp.core.SmsIngestRequest
import com.fy1ng.fy1otp.core.computeIpv4Broadcast
import com.fy1ng.fy1otp.core.ipv4InSubnet
import com.fy1ng.fy1otp.core.ipv4ToInt
import com.fy1ng.fy1otp.core.parseIpv6UlaAddress
import com.fy1ng.fy1otp.core.selectPhysicalLanCandidate
import com.fy1ng.fy1otp.ui.DraftConnectionState
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

class EndpointPolicyAndApiTest {

    @Test
    fun enforcesPrivateHttpAndPublicHttpsBoundaries() {
        val lan = EndpointPolicy.validate("http://192.168.1.10:18492/")
        assertTrue(lan is EndpointValidationResult.Valid)
        assertEquals("http://192.168.1.10:18492", (lan as EndpointValidationResult.Valid).endpoint.origin)
        assertEquals(EndpointKind.PRIVATE_LAN_HTTP, lan.endpoint.kind)

        val cgnat = EndpointPolicy.validate("http://100.64.10.8:18492")
        assertTrue(cgnat is EndpointValidationResult.Valid)
        assertEquals(EndpointKind.TAILSCALE_CGNAT_HTTP, (cgnat as EndpointValidationResult.Valid).endpoint.kind)

        val loopback = EndpointPolicy.validate("http://127.0.0.1:18492")
        assertTrue(loopback is EndpointValidationResult.Valid)
        assertEquals(EndpointKind.LOOPBACK_HTTP, (loopback as EndpointValidationResult.Valid).endpoint.kind)

        val pubHttps = EndpointPolicy.validate("https://otp.fy1ng.com")
        assertTrue(pubHttps is EndpointValidationResult.Valid)
        assertEquals("https://otp.fy1ng.com", (pubHttps as EndpointValidationResult.Valid).endpoint.origin)

        assertTrue(EndpointPolicy.validate("http://otp.fy1ng.com:18492") is EndpointValidationResult.Invalid)
        assertTrue(EndpointPolicy.validate("http://8.8.8.8:18492") is EndpointValidationResult.Invalid)
        assertTrue(EndpointPolicy.validate("http://172.32.0.1:18492") is EndpointValidationResult.Invalid)
        assertTrue(EndpointPolicy.validate("http://100.128.0.1:18492") is EndpointValidationResult.Invalid)
        assertTrue(EndpointPolicy.validate("https://user:pass@otp.fy1ng.com") is EndpointValidationResult.Invalid)
        assertTrue(EndpointPolicy.validate("http://192.168.1.10:18492/api/v1/health") is EndpointValidationResult.Invalid)
    }

    @Test
    fun draftConnectionStateNeverLeaksBearerTokenAcrossOriginsWhenUnpairedOrPaired() {
        // 1. Unpaired: enter Server A + Token A, then edit URL to Server B -> token MUST clear!
        var draft = DraftConnectionState()
            .withUpdatedUrl("http://192.168.1.10:18492")
            .withUpdatedToken("secret_for_A")
        assertEquals("secret_for_A", draft.resolveEffectiveToken("http://192.168.1.10:18492", null))

        // Trailing slash on SAME origin keeps token
        draft = draft.withUpdatedUrl("http://192.168.1.10:18492/")
        assertEquals("secret_for_A", draft.bearerToken)

        // Switching to Server B wipes token immediately
        draft = draft.withUpdatedUrl("http://192.168.1.99:18492")
        assertEquals("", draft.bearerToken)
        assertEquals("", draft.resolveEffectiveToken("http://192.168.1.99:18492", null))

        // 2. Paired to Server A, user types a draft token for B, then selects LAN candidate C -> wipes draft token!
        val pairedA = PairedServerCredentials(
            origin = "http://192.168.1.10:18492",
            authRequired = true,
            bearerToken = "paired_secret_A",
        )
        var draftB = DraftConnectionState(url = "http://192.168.1.20:18492")
            .withUpdatedToken("draft_secret_B")
        draftB = draftB.withDiscoveredOrigin("http://192.168.1.30:18492")
        assertEquals("", draftB.bearerToken)
        assertEquals("", draftB.resolveEffectiveToken("http://192.168.1.30:18492", pairedA))
        // Saving A again with empty draft field preserves A's own paired token
        val backToA = draftB.withDiscoveredOrigin("http://192.168.1.10:18492")
        assertEquals("paired_secret_A", backToA.resolveEffectiveToken("http://192.168.1.10:18492", pairedA))
    }

    @Test
    fun rejectsNonAsciiOrControlCharsInBearerTokenGracefullyWithoutCrash() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val ep = (EndpointPolicy.validate("http://127.0.0.1:${server.port}") as EndpointValidationResult.Valid).endpoint
            val api = Fy1OtpApiClient()
            val badTokens = listOf("中文密钥123", "secret with space", "line1\nline2")
            for (bad in badTokens) {
                assertFalse(Fy1OtpApiClient.isValidHttpHeaderToken(bad))
                val res = api.verifyAuthAndFetchTtl(ep, bad)
                assertTrue("Expected failure for invalid header token '$bad'", res.isFailure)
            }
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun qrPairingProbesHealthFirstAndClaimsSingleWinningOriginOnlyOnce() = runTest {
        val claimCallsA = AtomicInteger(0)
        val claimCallsB = AtomicInteger(0)

        val serverA = MockWebServer()
        serverA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/v1/pairing/claim") claimCallsA.incrementAndGet()
                return MockResponse().setResponseCode(502)
            }
        }
        serverA.start()

        val serverB = MockWebServer()
        serverB.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/v1/health" -> MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"service":"fy1otp","status":"ok","version":"0.1.0","authRequired":true}""")
                "/api/v1/pairing/claim" -> {
                    claimCallsB.incrementAndGet()
                    MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"paired":true,"serverName":"Fy1OTP","authRequired":true,"token":"sec_live_token"}""")
                }
                "/api/v1/info" -> {
                    val auth = request.getHeader("Authorization")
                    if (auth == "Bearer sec_live_token") {
                        MockResponse().setResponseCode(200).setBody("""{"version":"0.1.0","otpTtlSeconds":240}""")
                    } else {
                        MockResponse().setResponseCode(401)
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        serverB.start()

        try {
            val urlA = "http://127.0.0.1:${serverA.port}"
            val urlB = "http://127.0.0.1:${serverB.port}"
            val qrJson = """{"v":1,"endpoints":["$urlA","$urlB"],"pairingToken":"pair_tok_once","authRequired":true}"""

            val api = Fy1OtpApiClient()
            val outcome = api.pairFromQrJson(qrJson, deviceId = "and-1", deviceName = "Pixel")

            assertTrue("Expected Success, got $outcome", outcome is ClaimOutcome.Success)
            val cred = (outcome as ClaimOutcome.Success).credentials
            assertEquals(urlB, cred.origin)
            assertEquals(240, cred.serverOtpTtlSeconds)
            assertEquals("sec_live_token", cred.tokenForOrigin(urlB))
            assertNull(cred.tokenForOrigin(urlA))

            assertEquals(0, claimCallsA.get())
            assertEquals(1, claimCallsB.get())
        } finally {
            serverA.shutdown()
            serverB.shutdown()
        }
    }

    @Test
    fun pairingTimeoutNeverReplaysSingleUseClaimAndRedirectsAreBlocked() = runTest {
        val claimAttempts = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/v1/health" -> MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"service":"fy1otp","status":"ok","version":"0.1.0","authRequired":false}""")
                "/api/v1/pairing/claim" -> {
                    claimAttempts.incrementAndGet()
                    MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                }
                "/api/v1/ingest/sms" -> MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", "http://evil.example.com/steal")
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()

        try {
            val fastBase = OkHttpClient.Builder()
                .connectTimeout(300, TimeUnit.MILLISECONDS)
                .readTimeout(350, TimeUnit.MILLISECONDS)
                .callTimeout(550, TimeUnit.MILLISECONDS)
                .build()
            val fastApi = Fy1OtpApiClient(baseClient = fastBase)
            val origin = "http://127.0.0.1:${server.port}"

            // 1. Actually invoke pairFromQrJson against NO_RESPONSE claim endpoint!
            val qrJson = """{"v":1,"endpoints":["$origin"],"pairingToken":"once_tok_99","authRequired":false}"""
            val pairOutcome = fastApi.pairFromQrJson(qrJson, deviceId = "d1", deviceName = "Phone")
            assertTrue("Expected UncertainTimeout, got $pairOutcome", pairOutcome is ClaimOutcome.UncertainTimeout)
            assertEquals("Single-use claim must NEVER be retried!", 1, claimAttempts.get())

            // 2. Verify 302 redirect block on ingestSms
            val cred = PairedServerCredentials(origin = origin, authRequired = true, bearerToken = "secret123")
            val redirectRes = fastApi.ingestSms(
                credentials = cred,
                payload = SmsIngestRequest(
                    messageId = "m1",
                    deviceId = "d1",
                    deviceName = "Phone",
                    simSlot = 1,
                    sender = "1069",
                    body = "",
                    code = "482910",
                    issuer = "CF",
                    redacted = true,
                    ageSeconds = 0,
                    receivedAt = "2026-12-29T00:00:00Z",
                ),
                epoch = 1L,
            )
            assertTrue(redirectRes is IngestOutcome.PermanentHttpError)
            assertEquals(302, (redirectRes as IngestOutcome.PermanentHttpError).httpCode)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun parsesHttp200BusinessReceiptsAccurately() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"accepted":true,"duplicate":false,"seq":10}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"accepted":true,"duplicate":true,"reason":"previously_deleted","seq":10}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"accepted":false,"reason":"expired","seq":10}"""))
        server.start()

        try {
            val origin = "http://127.0.0.1:${server.port}"
            val cred = PairedServerCredentials(origin = origin)
            val api = Fy1OtpApiClient()
            val sampleReq = SmsIngestRequest(
                messageId = "m1",
                deviceId = "d1",
                deviceName = "Phone",
                simSlot = 1,
                sender = "1069",
                body = "",
                code = "482910",
                issuer = "CF",
                redacted = true,
                ageSeconds = 0,
                receivedAt = "2026-12-29T00:00:00Z",
            )

            val first = api.ingestSms(cred, sampleReq, epoch = 1L)
            assertTrue(first is IngestOutcome.DeliveredNew)

            val second = api.ingestSms(cred, sampleReq, epoch = 1L)
            assertEquals(IngestOutcome.Deduplicated("previously_deleted"), second)

            val third = api.ingestSms(cred, sampleReq, epoch = 1L)
            assertEquals(IngestOutcome.RejectedByBusiness("expired"), third)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun bypassesGlobalSystemHttpProxyAndRecoversFromVpnBindSocketEperm() = runTest {
        // 1. Real trap proxy simulating Android VpnService.Builder.setHttpProxy(127.0.0.1:7890) in Global Mode.
        val trapProxyHits = AtomicInteger(0)
        val trapProxy = MockWebServer()
        trapProxy.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                trapProxyHits.incrementAndGet()
                return MockResponse().setResponseCode(502).setBody("hijacked by global proxy")
            }
        }
        trapProxy.start()

        // 2. Target Fy1OTP server bound on 127.0.0.1 (immune to host java.exe Public-profile firewall blocks),
        //    plus a deterministic LAN test SocketFactory mapping simulated LAN peer 192.168.88.10 -> 127.0.0.1.
        val targetServer = MockWebServer()
        targetServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/v1/health" -> MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"service":"fy1otp","status":"ok","version":"0.1.0","authRequired":true}""")
                "/api/v1/pairing/claim" -> MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"paired":true,"serverName":"Fy1OTP","authRequired":true,"token":"lan_direct_tok"}""")
                "/api/v1/info" -> MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"version":"0.1.0","otpTtlSeconds":300}""")
                "/api/v1/ingest/sms" -> MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"accepted":true,"duplicate":false,"seq":42}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        targetServer.start(InetAddress.getByName("127.0.0.1"), 0)

        // First verify SafePhysicalNetworkSocketFactory directly recovers from EPERM into a real platform Socket.
        val epermObserved = AtomicBoolean(false)
        val epermThrowingDelegate = object : SocketFactory() {
            override fun createSocket(): Socket = throw SocketException("Operation not permitted (EPERM)")
            override fun createSocket(host: String?, port: Int): Socket = throw SocketException("EPERM")
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
                throw SocketException("EPERM")
            override fun createSocket(host: InetAddress?, port: Int): Socket = throw SocketException("EPERM")
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
                throw SocketException("EPERM")
        }
        val safeSf = SafePhysicalNetworkSocketFactory(epermThrowingDelegate) { epermObserved.set(true) }
        safeSf.createSocket().use { fallbackSocket ->
            assertTrue(epermObserved.get())
            assertFalse(fallbackSocket.isConnected)
        }

        // Physical LAN SocketFactory routing simulated physical Wi-Fi peers (IPv4 RFC1918 + IPv6 ULA) -> loopback MockWebServer.
        val physicalBindings = AtomicInteger(0)
        val simulatedWifiSf = object : SocketFactory() {
            override fun createSocket(): Socket {
                physicalBindings.incrementAndGet()
                return object : Socket(Proxy.NO_PROXY) {
                    override fun connect(endpoint: SocketAddress?, timeout: Int) {
                        val isa = endpoint as InetSocketAddress
                        val hostNorm = isa.hostString.trim().removeSurrounding("[", "]").lowercase()
                        val mapped = if (hostNorm == "192.168.88.10" || hostNorm == "fd12:3456:789a:0:0:0:0:10" || hostNorm == "fd12:3456:789a::10") {
                            InetSocketAddress("127.0.0.1", isa.port)
                        } else {
                            isa
                        }
                        super.connect(mapped, timeout)
                    }
                }
            }
            override fun createSocket(host: String?, port: Int): Socket = createSocket().apply {
                connect(InetSocketAddress(host, port))
            }
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
                createSocket(host, port)
            override fun createSocket(host: InetAddress?, port: Int): Socket = createSocket().apply {
                connect(InetSocketAddress(host, port))
            }
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
                createSocket(address, port)
        }

        val wifiCandidates = listOf(
            PhysicalLanCandidate(
                handle = simulatedWifiSf,
                isEthernet = false,
                hasDefaultIpv4Route = true,
                subnets = listOf(PhysicalIpv4Subnet("192.168.88.50", 24, "192.168.88.255")),
                hasDefaultIpv6Route = true,
                ipv6UlaPrefixes = listOf(
                    PhysicalIpv6Prefix(
                        addressBytes = parseIpv6UlaAddress("fd12:3456:789a::1")!!.address,
                        prefixLength = 64,
                    )
                ),
            )
        )

        val testProvider = object : LanNetworkProvider {
            override fun selectPhysicalLanSocketFactory(targetHost: String): SocketFactory? =
                selectPhysicalLanCandidate(targetHost, wifiCandidates, hasActiveVpn = true)
            override fun openDiscoveryUdpSockets(): List<DatagramSocket> = emptyList()
            override fun activePhysicalIpv4Subnets(): List<PhysicalIpv4Subnet> = emptyList()
            override fun diagnoseLanReachabilityBlock(targetHost: String): String? =
                "VPN 接管了局域网路由诊断提示"
            override fun hasLocalSystemHttpProxy(): Boolean = true
        }

        // Base client configured with a mandatory ProxySelector routing EVERY URI to trapProxy!
        val globalProxySelector = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = listOf(
                Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", trapProxy.port))
            )
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        }
        val hijackedBase = OkHttpClient.Builder()
            .proxySelector(globalProxySelector)
            .build()

        try {
            val api = Fy1OtpApiClient(baseClient = hijackedBase, networkProvider = testProvider)
            val targetOrigin = "http://192.168.88.10:${targetServer.port}"
            val qr = """{"v":1,"endpoints":["$targetOrigin"],"pairingToken":"tok_direct_1","authRequired":true}"""

            val claim = api.pairFromQrJson(qr, deviceId = "iqoo", deviceName = "iQOO Neo7")
            assertTrue("Expected direct LAN claim success despite global proxy, got $claim", claim is ClaimOutcome.Success)
            val cred = (claim as ClaimOutcome.Success).credentials

            val ingest = api.ingestSms(
                credentials = cred,
                payload = SmsIngestRequest(
                    messageId = "m_lan_1",
                    deviceId = "iqoo",
                    deviceName = "iQOO Neo7",
                    simSlot = 1,
                    sender = "1069",
                    body = "",
                    code = "819204",
                    issuer = "GitHub",
                    redacted = true,
                    ageSeconds = 0,
                    receivedAt = "2026-12-29T00:00:00Z",
                ),
                epoch = 1L,
            )
            assertTrue("Expected DeliveredNew, got $ingest", ingest is IngestOutcome.DeliveredNew)
            assertEquals("ZERO requests may ever enter global HTTP proxy for LAN/loopback!", 0, trapProxyHits.get())
            assertEquals("Expected physical Wi-Fi SocketFactory connection to be pooled via Keep-Alive!", 1, physicalBindings.get())

            // Evicting connections on network transition must force the next request to open a fresh physical socket!
            api.evictAllConnections()
            val healthAfterEvict = api.checkHealth(
                (EndpointPolicy.validate(targetOrigin) as EndpointValidationResult.Valid).endpoint
            )
            assertTrue(healthAfterEvict.isSuccess)
            assertEquals(2, physicalBindings.get())

            // Verify private/CGNAT/loopback HTTPS targets ALSO bypass global system HTTP proxy on the very first attempt!
            val httpsPrivate = (EndpointPolicy.validate("https://192.168.88.10:${targetServer.port}") as EndpointValidationResult.Valid).endpoint
            val httpsCgnat = (EndpointPolicy.validate("https://100.64.10.8:1") as EndpointValidationResult.Valid).endpoint
            assertTrue(httpsPrivate.isPrivateLanHost && httpsPrivate.isLocalOrOverlayHost)
            assertTrue(!httpsCgnat.isPrivateLanHost && httpsCgnat.isLocalOrOverlayHost)
            // Plain HTTP targetServer won't complete TLS handshake, so checkHealth fails with SSL/EOF, NOT via trapProxy!
            val httpsRes = api.checkHealth(httpsPrivate, fastProbe = true)
            assertTrue(httpsRes.isFailure)
            assertEquals("Private HTTPS must NEVER touch global HTTP proxy!", 0, trapProxyHits.get())
            assertEquals("Private HTTPS must also bind physical LAN SocketFactory!", 3, physicalBindings.get())

            // CGNAT HTTPS first-hop must ALSO bypass global HTTP proxy while NOT binding physical Wi-Fi NIC (so Tailscale TUN works)!
            val cgnatHttpsRes = api.checkHealth(httpsCgnat, fastProbe = true)
            assertTrue(cgnatHttpsRes.isFailure)
            assertEquals("CGNAT HTTPS must NEVER touch global HTTP proxy!", 0, trapProxyHits.get())
            assertEquals("CGNAT HTTPS must NOT force physical Wi-Fi SocketFactory!", 3, physicalBindings.get())

            // IPv6 ULA HTTP & HTTPS first-hop must BOTH bypass global HTTP proxy AND bind matching physical IPv6 ULA network!
            val httpUla = (EndpointPolicy.validate("http://[fd12:3456:789a::10]:${targetServer.port}") as EndpointValidationResult.Valid).endpoint
            val httpsUla = (EndpointPolicy.validate("https://[fd12:3456:789a::10]:${targetServer.port}") as EndpointValidationResult.Valid).endpoint
            val ulaHttpRes = api.checkHealth(httpUla)
            assertTrue("Expected IPv6 ULA HTTP health probe to succeed via physical LAN SocketFactory, got $ulaHttpRes", ulaHttpRes.isSuccess)
            assertEquals("IPv6 ULA HTTP must NEVER touch global HTTP proxy!", 0, trapProxyHits.get())
            assertEquals("IPv6 ULA HTTP must bind physical LAN SocketFactory!", 4, physicalBindings.get())

            val ulaHttpsRes = api.checkHealth(httpsUla, fastProbe = true)
            assertTrue(ulaHttpsRes.isFailure)
            assertEquals("IPv6 ULA HTTPS must NEVER touch global HTTP proxy!", 0, trapProxyHits.get())
            assertEquals("IPv6 ULA HTTPS must bind physical LAN SocketFactory!", 5, physicalBindings.get())

            // Also verify epoch gate still blocks stale epoch calls on the direct LAN transport!
            api.cancelCallsBeforeEpoch(5L)
            val cancelled = api.ingestSms(
                credentials = cred,
                payload = SmsIngestRequest(
                    messageId = "m_stale",
                    deviceId = "iqoo",
                    deviceName = "iQOO Neo7",
                    simSlot = 1,
                    sender = "1069",
                    body = "",
                    code = "999999",
                    issuer = "GitHub",
                    redacted = true,
                    ageSeconds = 0,
                    receivedAt = "2026-12-29T00:00:00Z",
                ),
                epoch = 4L,
            )
            assertEquals(IngestOutcome.CancelledByLifecycle, cancelled)
        } finally {
            targetServer.shutdown()
            trapProxy.shutdown()
        }
    }

    @Test
    fun subnetCalculationsAndStage2UnicastFallbackWorkWhenUdpUnavailable() = runTest {
        val targetInt = ipv4ToInt("192.168.1.99")!!
        assertTrue(ipv4InSubnet(targetInt, "192.168.1.111", 24))
        assertFalse(ipv4InSubnet(targetInt, "192.168.2.111", 24))
        assertEquals("192.168.1.255", computeIpv4Broadcast("192.168.1.111", 24))

        val lanServer = MockWebServer()
        lanServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/v1/health" -> MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"service":"fy1otp","status":"ok","version":"0.1.0","authRequired":false}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        lanServer.start(InetAddress.getByName("127.0.0.1"), 0)

        try {
            // Virtualize a /24 subnet 192.168.77.0/24 where .42 maps to loopback lanServer and all other hosts refuse fast!
            val virtualSubnetSf = object : SocketFactory() {
                override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
                    override fun connect(endpoint: SocketAddress?, timeout: Int) {
                        val isa = endpoint as InetSocketAddress
                        if (isa.hostString == "192.168.77.42") {
                            super.connect(InetSocketAddress("127.0.0.1", isa.port), timeout)
                        } else {
                            throw java.net.ConnectException("host offline")
                        }
                    }
                }
                override fun createSocket(host: String?, port: Int): Socket = createSocket().apply {
                    connect(InetSocketAddress(host, port))
                }
                override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
                    createSocket(host, port)
                override fun createSocket(host: InetAddress?, port: Int): Socket = createSocket().apply {
                    connect(InetSocketAddress(host, port))
                }
                override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
                    createSocket(address, port)
            }

            val provider = object : LanNetworkProvider {
                override fun selectPhysicalLanSocketFactory(targetHost: String): SocketFactory = virtualSubnetSf
                override fun openDiscoveryUdpSockets(): List<DatagramSocket> = emptyList()
                override fun activePhysicalIpv4Subnets(): List<PhysicalIpv4Subnet> = listOf(
                    PhysicalIpv4Subnet(localIp = "192.168.77.100", prefixLength = 24, broadcastIp = "192.168.77.255")
                )
                override fun diagnoseLanReachabilityBlock(targetHost: String): String? = null
                override fun hasLocalSystemHttpProxy(): Boolean = false
            }

            val api = Fy1OtpApiClient(networkProvider = provider)
            val scanner = LanDiscoveryScanner(api, provider)

            // 1. Silent scan (includeSubnetFallback = false) with 0 UDP sockets must NOT trigger /24 port scan!
            val silentRes = scanner.scan(
                discoveryPort = 65500,
                fallbackHttpPort = lanServer.port,
                includeSubnetFallback = false,
                totalWindowMs = 50L,
            )
            assertTrue(silentRes.isFailure || silentRes.getOrNull().isNullOrEmpty())

            // 2. Manual scan (includeSubnetFallback = true) must discover 192.168.77.42 via Stage 2 /24 unicast!
            val manualRes = scanner.scan(
                discoveryPort = 65500,
                fallbackHttpPort = lanServer.port,
                includeSubnetFallback = true,
                totalWindowMs = 50L,
            )
            assertTrue("Expected Stage 2 unicast scan to succeed, got $manualRes", manualRes.isSuccess)
            val found = manualRes.getOrThrow()
            assertEquals(1, found.size)
            assertEquals("http://192.168.77.42:${lanServer.port}", found[0].endpoint.origin)
            assertEquals(LanDiscoveryVia.SUBNET_UNICAST, found[0].via)
        } finally {
            lanServer.shutdown()
        }
    }
}
