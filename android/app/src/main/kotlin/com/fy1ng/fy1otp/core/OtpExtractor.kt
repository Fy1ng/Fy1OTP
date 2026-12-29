package com.fy1ng.fy1otp.core

data class OtpExtractResult(
    val found: Boolean,
    val outboundEligible: Boolean,
    val code: String = "",
    val issuer: String = "",
)

/**
 * 1:1 Kotlin port of server/internal/otp/extract.go for SMS verification codes,
 * including exact UTF-8 byte-offset distance scoring and strict outbound eligibility
 * gating so promo codes, parcel pickup codes, order numbers, ZIP codes, and personal
 * chat messages are NEVER transmitted off the device.
 */
object OtpExtractor {

    private val reSmsBracketCn = Regex("""【([^】]{1,24})】""")
    private val reSmsBracketEn = Regex("""^\s*\[([^\]]{1,24})]""")

    private val reStrongDirectPatterns = listOf(
        Regex(
            """(?i)(?:验证码|校验码|动态码|安全码|确认码|登录码|注册码|动态密码|一次性密码|口令)\s*(?:为|是|：|:|為)?\s*[「【\["']?\s*([A-Za-z0-9]{1,2}-[0-9]{4,6}|[0-9]{4,8}|[A-Z0-9]{3,4}-[A-Z0-9]{3,4})(?![A-Za-z0-9_])"""
        ),
        Regex(
            """(?i)(?<![A-Za-z0-9_])(?:verification|security|login|sign[- ]?in|confirmation|authentication|one[- ]?time)\s+(?:code|pin|password|token)\s*(?:is|:|：|=)?\s*[「【\["']?\s*([A-Z]-[0-9]{4,8}|[0-9]{4,8}|[A-Z0-9]{3,4}-[A-Z0-9]{3,4})(?![A-Za-z0-9_])"""
        ),
        Regex(
            """(?i)(?<![A-Za-z0-9_])(?:2fa|otp|passcode)\s*(?:code|pin|password|token)?\s*(?:is|:|：|=)?\s*[「【\["']?\s*([A-Z]-[0-9]{4,8}|[0-9]{4,8}|[A-Z0-9]{3,4}-[A-Z0-9]{3,4})(?![A-Za-z0-9_])"""
        ),
        Regex(
            """(?i)(?<![A-Za-z0-9_])([A-Z]-[0-9]{4,8}|[0-9]{4,8})\s*(?:is your|is the)\s*(?:[a-z0-9-]+\s+){0,3}(?:(?:verification|security|login|sign[- ]?in|confirmation|authentication|one[- ]?time)\s+(?:code|pin|password|passcode|token)|otp(?:\s+code)?|passcode)(?![A-Za-z0-9_])"""
        ),
    )

    private val reGenericDirectPatterns = listOf(
        Regex("""(?i)(?<![A-Za-z0-9_])(?:code|pin|pass|confirmation)\s*(?:is|:|：)\s*([0-9]{4,8})(?![A-Za-z0-9_])"""),
        Regex("""(?i)(?<![A-Za-z0-9_])([0-9]{4,8})\s*(?:is your|is the)\s*(?:[a-z0-9-]+\s+){0,3}code(?![A-Za-z0-9_])"""),
    )

    private val reCandidateToken = Regex(
        """(?<![A-Za-z0-9_])([A-Z]-[0-9]{5,6}|[0-9]{4,8}|[A-Z0-9]{3}-[A-Z0-9]{3}|[A-Z0-9]{4}-[A-Z0-9]{4})(?![A-Za-z0-9_])"""
    )
    private val reUrl = Regex("""https?://[^\s<>"]+""")
    private val reHexColor = Regex("""(?i)#[0-9a-f]{3,8}(?![A-Za-z0-9_])""")
    private val reDateLike = Regex("""(?<![0-9])(?:19|20)\d{2}[-/.]\d{1,2}[-/.]\d{1,2}(?![0-9])""")
    private val reTimeLike = Regex("""(?<![0-9])\d{1,2}:\d{2}(?::\d{2})?(?![0-9])""")
    private val rePhoneCn = Regex("""(?<![0-9])1[3-9]\d{9}(?![0-9])""")

    private val contextKeywords = listOf(
        "验证码", "校验码", "动态码", "安全码", "确认码", "登录码", "注册码", "一次性密码", "动态密码", "短信码",
        "verification", "verify", "security code", "passcode",
        "one-time code", "one-time password", "one-time passcode", "one-time pin", "one-time token",
        "onetime code", "onetime password", "onetime passcode", "onetime pin",
        "otp", "2fa",
        "login code", "sign-in code", "sign in code", "confirmation code", "authentication code",
        "confirm your", "your code", "enter this code", "use code", "auth code",
    )

    private val strongOtpKeywords = listOf(
        "验证码", "校验码", "动态码", "安全码", "确认码", "登录码", "注册码", "一次性密码", "动态密码", "短信码", "身份认证", "二次验证",
        "verification code", "verify your", "security code", "passcode",
        "one-time code", "one-time password", "one-time passcode", "one-time pin", "one-time token",
        "onetime code", "onetime password", "onetime passcode", "onetime pin",
        "2fa", "two-factor",
        "login code", "sign-in code", "sign in code", "confirmation code", "authentication code", "auth code", "otp",
    )

    private val nonOtpDisqualifiers = listOf(
        "discount code", "promo code", "coupon code", "voucher code", "referral code", "gift code", "redeem code",
        "order code", "order number", "order confirmation", "booking confirmation", "reservation confirmation", "flight confirmation",
        "tracking number", "tracking pin", "pickup code", "locker pin", "delivery pin",
        "boarding pass", "zip code", "postal code", "area code",
        "one-time payment", "one-time charge", "one-time fee", "one-time purchase",
        "payment of", "payment received", "amount debited", "amount credited", "debited from", "credited to",
        "优惠码", "折扣码", "兑换码", "礼品码", "取件码", "提货码", "快递单号", "运单号", "订单号", "促销", "满减", "邮编", "登机牌",
        "消费金额", "付款金额", "交易金额", "扣款", "到账", "账户余额",
    )

    private val reThreeOrMoreDigits = Regex("""\d{3,}""")
    private val issuerOtpPromptWords = listOf(
        "验证码", "校验码", "动态码", "安全码", "确认码", "登录码", "注册码", "口令", "动态密码",
        "verification", "passcode", "otp", "2fa", "code", "pin", "token", "password"
    )

    fun extractSms(sender: String, body: String): OtpExtractResult {
        val plain = body.trim()
        if (plain.isEmpty()) return OtpExtractResult(found = false, outboundEligible = false)

        val issuer = extractIssuer(sender, plain)

        val direct = matchDirect(plain)
        if (direct != null) {
            val (code, strong) = direct
            val eligible = isOutboundEligible(plain, plain, code, strong) && validateClientCode(code)
            return OtpExtractResult(
                found = true,
                outboundEligible = eligible,
                code = code,
                issuer = sanitizeIssuer(issuer, sender, code),
            )
        }

        if (!hasOtpContext(plain)) {
            return OtpExtractResult(found = false, outboundEligible = false)
        }
        val candidate = scoreBestCandidate(plain)
        if (candidate.isNotEmpty()) {
            val eligible = isOutboundEligible(plain, plain, candidate, strongDirectMatch = false) &&
                validateClientCode(candidate)
            return OtpExtractResult(
                found = true,
                outboundEligible = eligible,
                code = candidate,
                issuer = sanitizeIssuer(issuer, sender, candidate),
            )
        }

        return OtpExtractResult(found = false, outboundEligible = false)
    }

    fun extractIssuer(sender: String, body: String): String {
        reSmsBracketCn.find(body)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
            return it
        }
        reSmsBracketEn.find(body)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
            return it
        }
        return sender.trim()
    }

    fun validateClientCode(rawCode: String): Boolean {
        val code = rawCode.trim()
        if (code.length !in 3..16) return false
        var hasAlnum = false
        for (ch in code) {
            if (ch in '0'..'9' || ch in 'A'..'Z' || ch in 'a'..'z') {
                hasAlnum = true
                continue
            }
            if (ch == '-' || ch == ' ') {
                continue
            }
            return false
        }
        return hasAlnum
    }

    private fun isSafeBrandIssuer(candidate: String, extractedCode: String = ""): Boolean {
        val clean = candidate.trim()
        if (clean.isEmpty()) return false
        val collapsed = clean.filterNot {
            it.isWhitespace() || it == '-' || it == '.' || it == ':' || it == '_' || it == '/'
        }
        if (collapsed.isEmpty() || collapsed.all { it.isDigit() || it == '+' }) return false
        if (reThreeOrMoreDigits.containsMatchIn(clean) || reThreeOrMoreDigits.containsMatchIn(collapsed)) {
            return false
        }
        val collapsedCode = extractedCode.filterNot { it.isWhitespace() || it == '-' }
        if (extractedCode.isNotBlank() &&
            (clean.contains(extractedCode.trim(), ignoreCase = true) ||
                (collapsedCode.isNotEmpty() && collapsed.contains(collapsedCode, ignoreCase = true)))
        ) {
            return false
        }
        val low = clean.lowercase()
        if (issuerOtpPromptWords.any { kw -> containsKeyword(low, kw) }) {
            return false
        }
        return true
    }

    private fun sanitizeIssuer(rawIssuer: String, sender: String, extractedCode: String): String {
        val clean = rawIssuer.trim()
        if (clean.isNotEmpty() && clean != sender.trim() && isSafeBrandIssuer(clean, extractedCode)) {
            return clean
        }
        return ""
    }

    /**
     * Masks raw phone numbers and scrubs any bracketed OTP/code fragments for RAM-only UI diagnostics
     * so personal sender numbers and OTP codes are never exposed in logs or transient views.
     */
    fun maskDisplaySource(issuer: String, sender: String, extractedCode: String = ""): String {
        val cleanIssuer = issuer.trim()
        val cleanSender = sender.trim()
        if (cleanIssuer.isNotEmpty() &&
            cleanIssuer != cleanSender &&
            !cleanIssuer.all { it.isDigit() || it == '+' } &&
            isSafeBrandIssuer(cleanIssuer, extractedCode)
        ) {
            return cleanIssuer.take(24)
        }
        if (cleanSender.isEmpty()) return "未知来源"
        if (extractedCode.isNotBlank() && cleanSender.contains(extractedCode.trim(), ignoreCase = true)) {
            return "短信发送方"
        }
        if (cleanSender.length <= 4) {
            return if (reThreeOrMoreDigits.containsMatchIn(cleanSender)) "短信发送方" else cleanSender
        }
        val prefix = cleanSender.take(3)
        val suffix = cleanSender.takeLast(2)
        return if (reThreeOrMoreDigits.containsMatchIn(prefix)) {
            "${prefix.take(2)}****$suffix"
        } else {
            "$prefix****$suffix"
        }
    }

    private fun matchDirect(text: String): Pair<String, Boolean>? {
        val sanitized = stripNoiseForExtraction(text)
        for (re in reStrongDirectPatterns) {
            for (m in re.findAll(sanitized)) {
                val token = m.groupValues.getOrNull(1).orEmpty()
                if (isPlausibleOtp(token, sanitized)) {
                    return token to true
                }
            }
        }
        for (re in reGenericDirectPatterns) {
            for (m in re.findAll(sanitized)) {
                val token = m.groupValues.getOrNull(1).orEmpty()
                if (isPlausibleOtp(token, sanitized)) {
                    return token to false
                }
            }
        }
        return null
    }

    private fun isOutboundEligible(
        allRepresentations: String,
        matchedText: String,
        code: String,
        strongDirectMatch: Boolean,
    ): Boolean {
        if (hasNonOtpDisqualifier(allRepresentations)) {
            return false
        }
        if (strongDirectMatch) {
            return true
        }
        return hasStrongOtpKeywordNearCode(matchedText, code, maxByteDist = 140)
    }

    private fun hasNonOtpDisqualifier(text: String): Boolean {
        val lower = text.lowercase()
        return nonOtpDisqualifiers.any { kw -> containsKeyword(lower, kw) }
    }

    private fun hasOtpContext(text: String): Boolean {
        val lower = text.lowercase()
        return contextKeywords.any { kw -> containsKeyword(lower, kw) }
    }

    private fun hasStrongOtpKeywordNearCode(text: String, code: String, maxByteDist: Int): Boolean {
        if (code.isEmpty()) return false
        val sanitized = stripNoiseForExtraction(text)
        val lower = sanitized.lowercase()
        val lowerCode = code.lowercase()
        val byteOffsets = utf8ByteOffsets(lower)

        val codeBytePositions = mutableListOf<Int>()
        var searchIdx = 0
        while (true) {
            val pos = lower.indexOf(lowerCode, searchIdx)
            if (pos < 0) break
            codeBytePositions.add(byteOffsets[pos])
            searchIdx = pos + lowerCode.length
        }
        if (codeBytePositions.isEmpty()) return false

        for (kw in strongOtpKeywords) {
            var idx = 0
            while (true) {
                val pos = lower.indexOf(kw, idx)
                if (pos < 0) break
                if (!keywordMatchAt(lower, kw, pos)) {
                    idx = pos + 1
                    continue
                }
                val kwBytePos = byteOffsets[pos]
                for (cp in codeBytePositions) {
                    val dist = kotlin.math.abs(cp - kwBytePos)
                    if (dist <= maxByteDist) return true
                }
                idx = pos + kw.length
            }
        }
        return false
    }

    private fun scoreBestCandidate(text: String): String {
        val sanitized = stripNoiseForExtraction(text)
        val lower = sanitized.lowercase()
        val byteOffsets = utf8ByteOffsets(lower)

        val kwBytePositions = mutableListOf<Int>()
        for (kw in contextKeywords) {
            var idx = 0
            while (true) {
                val pos = lower.indexOf(kw, idx)
                if (pos < 0) break
                if (!keywordMatchAt(lower, kw, pos)) {
                    idx = pos + 1
                    continue
                }
                kwBytePositions.add(byteOffsets[pos])
                idx = pos + kw.length
            }
        }
        if (kwBytePositions.isEmpty()) return ""

        val sanitizedBytes = utf8ByteOffsets(sanitized)
        var bestCode = ""
        var bestScore = -1000

        for (m in reCandidateToken.findAll(sanitized)) {
            val group = m.groups[1] ?: continue
            val token = group.value
            if (!isPlausibleOtp(token, sanitized)) continue

            val startChar = group.range.first
            if (startChar > 0) {
                val prev = sanitized[startChar - 1]
                if (prev == '$' || prev == '#' || prev == '+' || prev == '/' || prev == '.' ||
                    prev == '¥' || prev == '￥' || prev == '€'
                ) {
                    continue
                }
            }
            if (startChar >= 2) {
                val prev2 = sanitized.substring(maxOf(0, startChar - 2), startChar)
                if (prev2.contains('¥') || prev2.contains('￥') || prev2.contains('€')) {
                    continue
                }
            }

            val tokenByteStart = sanitizedBytes[startChar]
            var minDist = 1 shl 20
            for (kp in kwBytePositions) {
                val d = kotlin.math.abs(tokenByteStart - kp)
                if (d < minDist) minDist = d
            }
            if (minDist > 260) continue

            var score = 100 - minDist / 3
            val digitsOnly = token.all { it in '0'..'9' }
            score += when {
                digitsOnly && token.length == 6 -> 40
                digitsOnly && token.length == 4 -> 20
                digitsOnly && (token.length == 5 || token.length == 7 || token.length == 8) -> 18
                token.contains('-') -> 28
                else -> 0
            }
            if (isLikelyYear(token)) {
                score -= 80
            }
            if (score > bestScore) {
                bestScore = score
                bestCode = token
            }
        }

        return if (bestScore < 20) "" else bestCode
    }

    private fun stripNoiseForExtraction(text: String): String {
        var s = reUrl.replace(text, " ")
        s = reHexColor.replace(s, " ")
        s = reDateLike.replace(s, " ")
        s = reTimeLike.replace(s, " ")
        s = rePhoneCn.replace(s, " ")
        return s
    }

    private fun isPlausibleOtp(rawToken: String, context: String): Boolean {
        val token = rawToken.trim()
        if (token.length !in 4..12) return false
        if (isLikelyYear(token) &&
            !context.lowercase().contains("code is $token") &&
            !context.contains("验证码$token")
        ) {
            return false
        }
        return token.any { it.isDigit() }
    }

    private fun isLikelyYear(token: String): Boolean {
        if (token.length != 4 || !token.all { it in '0'..'9' }) return false
        return token in "1990".."2035"
    }

    private fun isAsciiWordChar(ch: Char): Boolean {
        return ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'
    }

    private fun keywordMatchAt(lower: String, kw: String, pos: Int): Boolean {
        if (kw.isEmpty() || pos < 0 || pos + kw.length > lower.length) return false
        if (isAsciiWordChar(kw.first()) && pos > 0 && isAsciiWordChar(lower[pos - 1])) {
            return false
        }
        val end = pos + kw.length
        if (isAsciiWordChar(kw.last()) && end < lower.length && isAsciiWordChar(lower[end])) {
            return false
        }
        return true
    }

    private fun containsKeyword(lower: String, kw: String): Boolean {
        var idx = 0
        while (true) {
            val pos = lower.indexOf(kw, idx)
            if (pos < 0) return false
            if (keywordMatchAt(lower, kw, pos)) return true
            idx = pos + 1
        }
    }

    private fun utf8ByteOffsets(s: String): IntArray {
        val offsets = IntArray(s.length + 1)
        var bytes = 0
        var i = 0
        while (i < s.length) {
            offsets[i] = bytes
            val ch = s[i]
            if (ch.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) {
                offsets[i + 1] = bytes + 2
                bytes += 4
                i += 2
            } else {
                bytes += when {
                    ch.code <= 0x7F -> 1
                    ch.code <= 0x7FF -> 2
                    else -> 3
                }
                i += 1
            }
        }
        offsets[s.length] = bytes
        return offsets
    }
}
