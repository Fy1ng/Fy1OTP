package com.fy1ng.fy1otp

import com.fy1ng.fy1otp.core.OtpExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtpExtractorTest {

    @Test
    fun extractsAuthenticChineseAndEnglishSmsOtpsIncludingOneTimePassword() {
        val cf = OtpExtractor.extractSms(
            sender = "10690012345",
            body = "【Cloudflare】您的验证码是 482910，5分钟内有效，请勿泄露给他人。"
        )
        assertTrue(cf.found)
        assertTrue(cf.outboundEligible)
        assertEquals("482910", cf.code)
        assertEquals("Cloudflare", cf.issuer)

        val otpPhrase = OtpExtractor.extractSms(
            sender = "+14155550100",
            body = "Your one-time password is 839201. Do not share this code."
        )
        assertTrue(otpPhrase.found)
        assertTrue(otpPhrase.outboundEligible)
        assertEquals("839201", otpPhrase.code)

        val google = OtpExtractor.extractSms(
            sender = "Google",
            body = "G-581920 is your Google verification code."
        )
        assertTrue(google.found)
        assertTrue(google.outboundEligible)
        assertTrue(google.code == "G-581920" || google.code == "581920")

        val hyphenated = OtpExtractor.extractSms(
            sender = "10698888",
            body = "【统一身份认证】您的登录验证码为：A3B-9K2，请在 10 分钟内完成验证。"
        )
        assertTrue(hyphenated.found)
        assertTrue(hyphenated.outboundEligible)
        assertEquals("A3B-9K2", hyphenated.code)
        assertEquals("统一身份认证", hyphenated.issuer)

        val linear = OtpExtractor.extractSms(
            sender = "+14155550199",
            body = "[Linear] Your login code is 492817. Do not share it with anyone."
        )
        assertTrue(linear.found)
        assertTrue(linear.outboundEligible)
        assertEquals("492817", linear.code)
        assertEquals("Linear", linear.issuer)
    }

    @Test
    fun blocksOneTimePaymentParcelPickupPromoOrderLockerZipBoardingAndFootprint() {
        val blockedSamples = listOf(
            "One-time payment of INR 4500 received.",
            "One-time fee of USD 1250 charged to your card ending 8899.",
            "482910 is your one-time discount.",
            "【银行通知】您的尾号 4829 账户完成一次性扣款，消费金额 3200 元。",
            "Use discount code: 482910 at checkout for 20% off.",
            "Your order code: 987654 has been shipped.",
            "【菜鸟驿站】您的快递取件码: 654321，请及时前往快递柜取件。",
            "Your door PIN: 4567 is active today.",
            "90210 is your ZIP code.",
            "Boarding pass: 482910. Gate B12 opens at 08:30.",
            "Order confirmation: 482910. Thank you for shopping with us.",
            "Your carbon footprint: 1234 kg this quarter.",
            "Thank you for paying \$1299 on 2026-12-28. Contact 13812345678 for help.",
            "In 2026 remember to enable 2FA verification on your accounts.",
            "Your code is 482910." + " Detailed terms and conditions text.".repeat(12) +
                " Enable 2FA verification code protection in account settings.",
            "您的代码: 482910。" + "详细活动说明与会员服务条款内容文本。".repeat(10) +
                "如需保护账户安全请开启二次验证功能。",
            "Your verification code is 739104. Enjoy 20% off with this promo code 739104 at checkout!",
            "【商城促销】您的活动验证码是 482910，凭此优惠码结算享受满减。",
        )

        for (sample in blockedSamples) {
            val res = OtpExtractor.extractSms("10690000", sample)
            assertFalse("Must block non-OTP outbound sample: $sample (got $res)", res.outboundEligible)
        }

        val payment = OtpExtractor.extractSms("BANK", "One-time payment of INR 4500 received.")
        assertFalse(payment.found)
        assertFalse(payment.outboundEligible)
    }

    @Test
    fun neverLeaksOtpCodeThroughBracketedIssuerOrShortSenderInMaskedSource() {
        val cnBracketCode = OtpExtractor.extractSms(
            sender = "10690012345",
            body = "【验证码: 618294】请勿向他人泄露您的登录验证码。"
        )
        assertTrue(cnBracketCode.found)
        assertTrue(cnBracketCode.outboundEligible)
        assertEquals("618294", cnBracketCode.code)
        assertEquals("", cnBracketCode.issuer)
        val maskedCn = OtpExtractor.maskDisplaySource(cnBracketCode.issuer, "10690012345", cnBracketCode.code)
        assertFalse("Masked source must not leak OTP: $maskedCn", maskedCn.contains("618294"))
        assertEquals("10****45", maskedCn)

        val enBracketCode = OtpExtractor.extractSms(
            sender = "95588",
            body = "[Code 739104] Enter this verification code to continue."
        )
        assertEquals("739104", enBracketCode.code)
        assertEquals("", enBracketCode.issuer)
        val maskedEn = OtpExtractor.maskDisplaySource(enBracketCode.issuer, "95588", enBracketCode.code)
        assertFalse(maskedEn.contains("739104"))

        val spacedBracketCode = OtpExtractor.extractSms(
            sender = "10690012345",
            body = "【12 34 56】验证码是123456，请勿泄露。"
        )
        assertEquals("123456", spacedBracketCode.code)
        assertEquals("", spacedBracketCode.issuer)
        val maskedSpaced = OtpExtractor.maskDisplaySource(spacedBracketCode.issuer, "10690012345", spacedBracketCode.code)
        assertFalse(maskedSpaced.contains("123456"))
        assertFalse(maskedSpaced.contains("12 34 56"))

        // Short numeric sender (<= 4 digits) must not echo raw digits
        assertEquals("短信发送方", OtpExtractor.maskDisplaySource("", "4829", "4829"))
        assertEquals("Cloudflare", OtpExtractor.maskDisplaySource("Cloudflare", "10690012345", "482910"))
        assertEquals("未知来源", OtpExtractor.maskDisplaySource("", "", ""))
    }

    @Test
    fun validatesClientCodeBoundaries() {
        assertTrue(OtpExtractor.validateClientCode("482910"))
        assertTrue(OtpExtractor.validateClientCode("A3B-9K2"))
        assertTrue(OtpExtractor.validateClientCode("123 456"))
        assertFalse(OtpExtractor.validateClientCode("12"))
        assertFalse(OtpExtractor.validateClientCode("---"))
        assertFalse(OtpExtractor.validateClientCode("12345678901234567"))
        assertFalse(OtpExtractor.validateClientCode("1234<script>"))
    }

    @Test
    fun extractsAdobeMultilingualSpacedAlnumAndBankPaymentVerificationSms() {
        val adobeEn = OtpExtractor.extractSms(
            sender = "Adobe",
            body = "Your verification code is: 006085. Use this code to sign in to Adobe."
        )
        assertTrue(adobeEn.found)
        assertTrue(adobeEn.outboundEligible)
        assertEquals("006085", adobeEn.code)

        val adobeCn = OtpExtractor.extractSms(
            sender = "10690001",
            body = "【Adobe】您的登录验证代码是：318 904，有效期 10 分钟。"
        )
        assertTrue(adobeCn.found)
        assertTrue(adobeCn.outboundEligible)
        assertEquals("318904", adobeCn.code)
        assertEquals("Adobe", adobeCn.issuer)

        val bank3ds = OtpExtractor.extractSms(
            sender = "95555",
            body = "【招商银行】您尾号8812的卡正在消费金额128.00元，验证码：654321，请勿向他人泄露。"
        )
        assertTrue(bank3ds.found)
        assertTrue("Authentic bank payment OTP must be outboundEligible", bank3ds.outboundEligible)
        assertEquals("654321", bank3ds.code)
        assertEquals("招商银行", bank3ds.issuer)

        val alipayPayOtp = OtpExtractor.extractSms(
            sender = "95188",
            body = "【支付宝】您正在进行付款扣款验证，校验码 482910，切勿泄露。"
        )
        assertTrue(alipayPayOtp.found)
        assertTrue(alipayPayOtp.outboundEligible)
        assertEquals("482910", alipayPayOtp.code)

        val alnumOtp = OtpExtractor.extractSms(
            sender = "Steam",
            body = "Your temporary access code is: K8M4P2. Valid for 10min."
        )
        assertTrue(alnumOtp.found)
        assertTrue(alnumOtp.outboundEligible)
        assertEquals("K8M4P2", alnumOtp.code)

        val tradCn = OtpExtractor.extractSms(
            sender = "+886900000000",
            body = "【Adobe】您的驗證代碼為：629401，請在 10 分鐘內完成驗證。"
        )
        assertTrue(tradCn.found)
        assertTrue(tradCn.outboundEligible)
        assertEquals("629401", tradCn.code)
    }
}
