package com.fy1ng.fy1otp

import com.fy1ng.fy1otp.core.ClaimOutcome
import com.fy1ng.fy1otp.core.EndpointKind
import com.fy1ng.fy1otp.core.EndpointPolicy
import com.fy1ng.fy1otp.core.EndpointValidationResult
import com.fy1ng.fy1otp.core.Fy1OtpApiClient
import com.fy1ng.fy1otp.core.IngestOutcome
import com.fy1ng.fy1otp.core.PairedServerCredentials
import com.fy1ng.fy1otp.core.SmsIngestRequest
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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
}
