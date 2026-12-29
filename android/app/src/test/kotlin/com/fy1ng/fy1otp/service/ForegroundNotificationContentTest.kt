package com.fy1ng.fy1otp.service

import com.fy1ng.fy1otp.core.ConnectionHealthState
import com.fy1ng.fy1otp.core.RelayRuntimeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundNotificationContentTest {

    @Test
    fun healthyAndNullStatesStayMinimalistSingleLineWithoutEndpointOrReadyText() {
        val nullContent = formatForegroundNotificationContent(null)
        assertEquals("Fy1OTP 后台运行中", nullContent.title)
        assertNull(nullContent.body)

        val healthy = RelayRuntimeState(
            health = ConnectionHealthState.HEALTHY,
            statusSummary = "监听就绪 · http://192.168.1.99:18492",
            pendingQueueCount = 0,
            deliveredCountSession = 4,
        )
        val content = formatForegroundNotificationContent(healthy)
        assertEquals("Fy1OTP 后台运行中", content.title)
        assertNull(content.body)
        assertFalse(content.title.contains("192.168"))
        assertFalse(content.title.contains("http"))
        assertFalse(content.title.contains("监听就绪"))
    }

    @Test
    fun retryingAuthKeystoreAndFgsFaultsSurfaceActionableBodyWithoutLeakingRawSummary() {
        val retrying = RelayRuntimeState(
            health = ConnectionHealthState.DEGRADED_RETRYING,
            statusSummary = "连接 http://192.168.1.99:18492 超时 (待重试 2 条)",
            pendingQueueCount = 2,
        )
        val retryContent = formatForegroundNotificationContent(retrying)
        assertEquals("Fy1OTP 等待网络重发", retryContent.title)
        assertEquals("待重试 2 条, 网络恢复后自动补发", retryContent.body)
        assertFalse(retryContent.body!!.contains("192.168"))

        val retryingZeroQueue = retrying.copy(pendingQueueCount = 0)
        val retryZeroContent = formatForegroundNotificationContent(retryingZeroQueue)
        assertEquals("Fy1OTP 等待网络重发", retryZeroContent.title)
        assertEquals("连接暂时中断, 网络恢复后自动补发", retryZeroContent.body)

        val authErr = RelayRuntimeState(
            health = ConnectionHealthState.AUTH_ERROR,
            statusSummary = "HTTP 401 token rejected for http://192.168.1.99:18492",
        )
        val authContent = formatForegroundNotificationContent(authErr)
        assertEquals("Fy1OTP 连接鉴权失效", authContent.title)
        assertNotNull(authContent.body)
        assertTrue(authContent.body!!.contains("重新配对"))
        assertFalse(authContent.body!!.contains("192.168"))

        val keystoreErr = RelayRuntimeState(
            health = ConnectionHealthState.KEYSTORE_LOCKED_OR_ERROR,
            statusSummary = "Keystore locked",
        )
        val keystoreContent = formatForegroundNotificationContent(keystoreErr)
        assertEquals("Fy1OTP 监听受限", keystoreContent.title)
        assertNotNull(keystoreContent.body)
        assertTrue(keystoreContent.body!!.contains("密钥库"))

        val fgsNotice = RelayRuntimeState(
            health = ConnectionHealthState.HEALTHY,
            statusSummary = "监听就绪 · http://192.168.1.99:18492",
            fgsRestrictedNotice = "系统已回收后台常驻服务配额",
        )
        val fgsContent = formatForegroundNotificationContent(fgsNotice)
        assertEquals("Fy1OTP 后台运行受限", fgsContent.title)
        assertEquals("点击打开应用恢复常驻保活", fgsContent.body)
    }
}
