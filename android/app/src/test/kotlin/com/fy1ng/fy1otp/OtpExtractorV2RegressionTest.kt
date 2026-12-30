package com.fy1ng.fy1otp

import com.fy1ng.fy1otp.core.OtpExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtpExtractorV2RegressionTest {

    @Test
    fun extractsMozillaAuthCodeTurkishPinNorthwestAlnumAndNeverBlocksPrefixCollisions() {
        val mozilla = OtpExtractor.extractEmail(
            sender = "accounts@firefox.com",
            senderName = "Mozilla",
            subject = "输入 637826 更改您的账户",
            textBody = "是您在更改账户信息吗？\n\n如若是，请使用此授权码：\n\n637826\n\n5 分钟内有效。\n\nMozilla. 1875 Mission Street, Suite 103, San Francisco, CA 94103",
        )
        assertTrue("Mozilla 授权码 must be found", mozilla.found)
        assertEquals("637826", mozilla.code)
        assertTrue("Mozilla 授权码 must be autoMarkEligible", mozilla.autoMarkEligible)
        assertEquals("Mozilla", mozilla.issuer)

        val mozillaBodyOnly = OtpExtractor.extractEmail(
            sender = "accounts@firefox.com",
            senderName = "Mozilla",
            subject = "请确认此账户更改",
            textBody = "是您在更改账户信息吗？\n\n如若是，请使用此授权码：\n\n637826\n\n5 分钟内有效。\n\nMozilla. 1875 Mission Street, Suite 103, San Francisco, CA 94103",
        )
        assertTrue("Mozilla body-only 授权码 must be found", mozillaBodyOnly.found)
        assertEquals("637826", mozillaBodyOnly.code)
        assertTrue(mozillaBodyOnly.autoMarkEligible)

        val oyunfor = OtpExtractor.extractEmail(
            sender = "noreply@oyunfor.com",
            senderName = "OyunFOR.com",
            subject = "OyunFOR.com Hesap Güvenliği",
            htmlBody = "<html><body><p>Yeni cihaz için pin kodunuz aşağıda belirtilmiştir:</p><p style=\"font-size:24px;font-weight:bold;\">5165</p></body></html>",
        )
        assertTrue("Turkish pin kodunuz must be found", oyunfor.found)
        assertEquals("5165", oyunfor.code)
        assertTrue(oyunfor.autoMarkEligible)

        val northwest = OtpExtractor.extractEmail(
            sender = "support@northwestregisteredagent.com",
            senderName = "Northwest Registered Agent LLC",
            subject = "Your Verification Code — Expires in 15 Minutes",
            htmlBody = "<html><body><p>Use the verification code below to complete your action.</p><div style=\"font-size:26px;font-weight:bold;\">5GYEPP</div><p>This code will expire in 15 minutes.</p><p>Call us at 509-768-2249.</p></body></html>",
        )
        assertTrue("Northwest 5GYEPP must be found", northwest.found)
        assertEquals("5GYEPP", northwest.code)
        assertTrue(northwest.autoMarkEligible)

        // Genuine XXX-XXX OTPs whose letters collide with CVE/AVD/CSC/CVV/CVC must NEVER be blocked!
        val collisionSamples = listOf(
            "Your verification code is: CVE-492" to "CVE-492",
            "您的验证码为：AVD-7K2，5分钟内有效。" to "AVD-7K2",
            "Your login code is CSC-819." to "CSC-819",
            "Enter the verification code below:\n\nCVV-3P5\n\nExpires in 10 minutes." to "CVV-3P5",
            "请使用以下授权码完成验证：\n\nCVC-904\n\n5分钟内有效。" to "CVC-904",
        )
        for ((body, want) in collisionSamples) {
            val res = OtpExtractor.extractEmail(
                sender = "noreply@example.com",
                subject = "Verification code",
                textBody = body,
            )
            assertTrue("Expected collision code $want to be found: $res", res.found)
            assertEquals(want, res.code)
        }

        // SMS authorization code also works
        val smsAuth = OtpExtractor.extractSms(
            sender = "10690012345",
            body = "【某服务】请使用此授权码：637826 完成身份确认，5分钟内有效。",
        )
        assertTrue(smsAuth.found)
        assertTrue(smsAuth.outboundEligible)
        assertEquals("637826", smsAuth.code)

        val cfHtml = """
            <html><body>
                <div style="display:none"><p>111111</div>
                <p>您的登录验证码如下（10分钟内有效）：</p>
                <div>4</div><div>8</div><div>2</div><div>9</div><div>1</div><div>0</div>
            </body></html>
        """.trimIndent()
        val cfCleaned = OtpExtractor.cleanHtml(cfHtml)
        assertTrue("cleanHtml must preserve newlines between block elements", cfCleaned.contains("\n4 8 2 9 1 0"))
        val cfRes = OtpExtractor.extractEmail(
            sender = "no-reply@notify.mail.cloudflare.com",
            senderName = "",
            subject = "安全验证",
            textBody = "Please view this email in an HTML-capable client.",
            htmlBody = cfHtml,
        )
        assertTrue(cfRes.found)
        assertEquals("482910", cfRes.code)

        // Short SMS with 3-segment hyphenated reference must not slice ABC-123
        val smsThreeSeg = OtpExtractor.extractSms(
            sender = "10690000",
            body = "【系统通知】安全验证工单参考编号 ABC-123-4567 已受理。",
        )
        assertFalse(smsThreeSeg.found)
    }

    @Test
    fun blocksFooterAddressesPayPalCscAliyunAvdSupportTicketsWiseRawHtmlAndJetpacPromo() {
        val falsePositives = listOf(
            OtpExtractor.extractEmail(
                sender = "accounts@firefox.com",
                senderName = "Mozilla",
                subject = "两步验证已开启",
                textBody = "您已开启两步验证\n每次登录时都会要求您输入身份验证应用上的安全码。您已同时将备用验证码添加为恢复方式。\nMozilla. 1875 Mission Street, Suite 103, San Francisco, CA 94103",
            ),
            OtpExtractor.extractEmail(
                sender = "no-reply@accounts.google.com",
                senderName = "Google",
                subject = "安全提醒",
                textBody = "您的账号启用了两步验证功能\n© 2026 Google LLC, 1600 Amphitheatre Parkway, Mountain View, CA 94043, USA",
            ),
            OtpExtractor.extractEmail(
                sender = "noreply@x.ai",
                senderName = "SpaceXSI",
                subject = "New login to your Grok Account",
                htmlBody = "<html><body><p>We've noticed a new login. Please change your password and enable two-factor authentication.</p><p>© 2026 SpaceX Super Intelligence LLC</p><p>800 W Cesar Chavez St., Austin, TX 78701, USA</p></body></html>",
            ),
            OtpExtractor.extractEmail(
                sender = "service@intl.paypal.com",
                subject = "向PayPal更新已过期的卡",
                htmlBody = "<html><body><p>您尾号为7726的卡已过期。请尽快更新您的卡有效期限和卡安全代码（CSC）。</p></body></html>",
            ),
            OtpExtractor.extractEmail(
                sender = "system@notice.aliyun.com",
                senderName = "阿里云计算",
                subject = "安全态势报告-2026 年 11 月",
                htmlBody = "<html><body><p>补丁部署后关注应用兼容性验证。</p><p>Vite 远程代码执行漏洞（AVD-2026-1968828）</p></body></html>",
            ),
            OtpExtractor.extractEmail(
                sender = "noreply@info.wise.com",
                senderName = "Wise",
                subject = "更快捷的手机失窃举报方式",
                textBody = "设置专属安全码\n<a href=\"\" class=\"a msohide a-7728\">举报丢失</a>",
            ),
            OtpExtractor.extractEmail(
                sender = "welcome@openrouter.ai",
                senderName = "OpenRouter Team",
                subject = "New models on OpenRouter this week",
                textBody = "One API key reaches all of them, and your code stays the same.\nqwen/qwen3.8-max-0902\n169 Madison Avenue, New York, NY 10016\nManage preferences",
            ),
            OtpExtractor.extractEmail(
                sender = "support@kraken.com",
                senderName = "Kraken Support",
                subject = "[Kraken Support] Re: Sign-in troubleshooting & Account security",
                textBody = "Your request (number 22913483) is Pending while we verify your identity.",
            ),
            OtpExtractor.extractEmail(
                sender = "no-reply@jetpacglobal.com",
                senderName = "Jetpac",
                subject = "Your lifetime-free travel eSIM is ready",
                htmlBody = "<html><body><p>Top up &amp; get 20% off</p><p>ETERNA20 Copy</p><p>Don't miss out on this exclusive discount</p><p>Use Code: ETERNA20</p></body></html>",
            ),
            OtpExtractor.extractEmail(
                sender = "support@steamtools.net",
                senderName = "3A社区",
                subject = "[3A社区] 总结",
                htmlBody = "<html><body><p>3A社区</p><p>自从您上次访问以来</p><table><tr><td>166</td><td>217</td></tr><tr><td>新话题</td><td>新用户</td></tr></table><p>热门话题</p><p>日常交流</p><p>10 月 27 日</p><p>不好意思各位 授权码不在论坛送了 不是不想送 是不让送</p></body></html>",
            ),
        )

        for ((idx, res) in falsePositives.withIndex()) {
            assertFalse("False positive #$idx must NOT extract: $res", res.found)
            assertFalse("False positive #$idx must NOT autoMark: $res", res.autoMarkEligible)
        }
    }
}
