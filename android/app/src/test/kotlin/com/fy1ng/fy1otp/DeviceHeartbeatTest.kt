package com.fy1ng.fy1otp

import com.fy1ng.fy1otp.core.Fy1OtpApiClient
import com.fy1ng.fy1otp.core.PairedServerCredentials
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DeviceHeartbeatTest {

    private lateinit var server: MockWebServer
    private lateinit var client: Fy1OtpApiClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = Fy1OtpApiClient()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun sendsOnlinePausedAndUnpairedHeartbeatsWithOriginBoundBearerToken() = runTest {
        val origin = server.url("/").toString().trimEnd('/')
        val cred = PairedServerCredentials(
            origin = origin,
            authRequired = true,
            bearerToken = "hb-secret-123",
        )

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"status":"online"}"""))
        val okOnline = client.sendDeviceHeartbeat(cred, "and-dev1", "vivo X200", "online")
        assertTrue(okOnline)
        val req1 = server.takeRequest()
        assertEquals("POST", req1.method)
        assertEquals("/api/v1/devices/heartbeat", req1.path)
        assertEquals("Bearer hb-secret-123", req1.getHeader("Authorization"))
        val body1 = req1.body.readUtf8()
        assertTrue(body1.contains(""""deviceId":"and-dev1""""))
        assertTrue(body1.contains(""""deviceName":"vivo X200""""))
        assertTrue(body1.contains(""""status":"online""""))

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"status":"paused"}"""))
        assertTrue(client.sendDeviceHeartbeat(cred, "and-dev1", "vivo X200", "paused"))
        val req2 = server.takeRequest()
        assertTrue(req2.body.readUtf8().contains(""""status":"paused""""))

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"status":"unpaired"}"""))
        assertTrue(client.sendDeviceHeartbeat(cred, "and-dev1", "vivo X200", "unpaired"))
        val req3 = server.takeRequest()
        assertTrue(req3.body.readUtf8().contains(""""status":"unpaired""""))
    }

    @Test
    fun rejectsEmptyDeviceIdRedirectOrUnauthorizedCleanly() = runTest {
        val origin = server.url("/").toString().trimEnd('/')
        val cred = PairedServerCredentials(origin = origin, authRequired = false, bearerToken = "")

        assertFalse(client.sendDeviceHeartbeat(cred, "   ", "vivo", "online"))
        assertEquals(0, server.requestCount)

        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://evil.example/"))
        assertFalse(client.sendDeviceHeartbeat(cred, "and-dev1", "vivo", "online"))
        val redirectReq = server.takeRequest()
        assertNull(redirectReq.getHeader("Authorization"))

        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}"""))
        assertFalse(client.sendDeviceHeartbeat(cred, "and-dev1", "vivo", "online"))
    }
}
