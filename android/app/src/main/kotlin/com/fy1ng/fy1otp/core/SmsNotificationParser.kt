package com.fy1ng.fy1otp.core

data class NotificationMessageSlice(
    val text: String,
    val timestampMs: Long,
    val sender: String = "",
)

sealed interface SmsNotificationInspectResult {
    data class CandidateMessage(
        val senderTitle: String,
        val body: String,
        val messageTimestampMs: Long,
    ) : SmsNotificationInspectResult

    data object AndroidSensitiveRedacted : SmsNotificationInspectResult
    data object RomStarMaskedRedacted : SmsNotificationInspectResult
    data object Ignored : SmsNotificationInspectResult
}

/**
 * Pure, deterministic parser and privacy gate for the opt-in system SMS notification fallback.
 * - Strictly enforces exact package-name equality against known OEM/default SMS packages (never substring match).
 * - Extracts ONLY the latest single message from `MessagingStyle` `EXTRA_MESSAGES` (never concatenating stale unread items).
 * - Rejects notifications older than 120 seconds so rebinds never replay stale status-bar messages.
 * - Distinguishes Android 15+ system sensitive redaction from OEM Messages `****` star masking.
 */
object SmsNotificationParser {

    const val MAX_NOTIFICATION_AGE_MS = 120_000L

    private val curatedSmsPackages = setOf(
        "com.android.mms",
        "com.android.mms.service",
        "com.vivo.mms",
        "com.iqoo.mms",
        "com.miui.smsextra",
        "com.oplus.mms",
        "com.coloros.mms",
        "com.huawei.message",
        "com.hihonor.mms",
        "com.google.android.apps.messaging",
        "com.android.messaging",
        "com.samsung.android.messaging",
    )

    private val knownAndroidRedactedPlaceholders = setOf(
        "sensitive notification content hidden",
        "已隐藏敏感通知内容",
        "敏感通知内容已隐藏",
        "系统已隐藏含有私密信息的通知内容",
        "系統已隱藏含有私密資訊的通知內容",
        "已隱藏敏感通知內容",
        "プライベートな通知内容は表示されません",
        "contents hidden",
        "hidden sensitive notification",
    )

    private val reStarMaskedCode = Regex("""(?:\*{3,}|•{3,}|●{3,}|×{3,})""")
    private val reOtpHintForMasked = Regex(
        """(?i)(?:验证码|校验码|动态码|安全码|确认码|登录码|一次性密码|验证代码|驗證碼|確認用コード|verification\s+code|security\s+code|one[- ]?time|passcode|\botp\b)"""
    )

    /**
     * Exact package allowlist check performed BEFORE reading any notification extras.
     * Guarantees zero access to non-SMS apps (WeChat, Alipay, Telegram, banking, email, etc.).
     */
    fun isAllowedSmsPackage(
        packageName: String?,
        defaultSmsPackage: String?,
        ownPackageName: String = "com.fy1ng.fy1otp",
    ): Boolean {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == ownPackageName) return false
        val defPkg = defaultSmsPackage?.trim().orEmpty()
        if (defPkg.isNotEmpty() && defPkg != ownPackageName && pkg == defPkg) {
            return true
        }
        return curatedSmsPackages.contains(pkg)
    }

    fun inspectNotificationPayload(
        title: String?,
        text: String?,
        bigText: String?,
        subText: String?,
        messagingMessages: List<NotificationMessageSlice>,
        postTimeMs: Long,
        nowMs: Long,
        systemRedactedResourceText: String? = null,
    ): SmsNotificationInspectResult {
        val cleanTitle = title?.trim().orEmpty()
        val cleanText = text?.trim().orEmpty()
        val cleanBigText = bigText?.trim().orEmpty()
        val cleanSubText = subText?.trim().orEmpty()

        // 1. Detect Android 15+ system sensitive notification redaction first (respecting 120s postTime freshness).
        if (isAndroidSensitiveRedacted(cleanText, systemRedactedResourceText) ||
            isAndroidSensitiveRedacted(cleanBigText, systemRedactedResourceText)
        ) {
            if (postTimeMs > 0L && nowMs - postTimeMs > MAX_NOTIFICATION_AGE_MS) {
                return SmsNotificationInspectResult.Ignored
            }
            return SmsNotificationInspectResult.AndroidSensitiveRedacted
        }

        // 2. When MessagingStyle EXTRA_MESSAGES is present, pick ONLY the single newest message
        // (max timestamp, tie-breaking to last element) and NEVER fall back to aggregated bigText.
        val resolvedSender: String
        val resolvedBody: String
        val resolvedTimestampMs: Long

        if (messagingMessages.isNotEmpty()) {
            val latest = pickLatestMessagingSlice(messagingMessages)
                ?: return SmsNotificationInspectResult.Ignored
            resolvedBody = latest.text.trim()
            resolvedSender = latest.sender.trim().ifEmpty { cleanTitle }
            resolvedTimestampMs = if (latest.timestampMs > 0L) latest.timestampMs else postTimeMs
        } else {
            resolvedBody = when {
                cleanBigText.isNotEmpty() -> cleanBigText
                cleanText.isNotEmpty() -> cleanText
                else -> cleanSubText
            }
            resolvedSender = cleanTitle
            resolvedTimestampMs = postTimeMs
        }

        if (resolvedBody.isEmpty()) {
            return SmsNotificationInspectResult.Ignored
        }

        // 3. Re-check Android 15+ redaction on the resolved MessagingStyle body too (checking postTimeMs freshness).
        if (isAndroidSensitiveRedacted(resolvedBody, systemRedactedResourceText)) {
            if (postTimeMs > 0L && nowMs - postTimeMs > MAX_NOTIFICATION_AGE_MS) {
                return SmsNotificationInspectResult.Ignored
            }
            return SmsNotificationInspectResult.AndroidSensitiveRedacted
        }

        // 4. Freshness gate: drop stale status-bar notifications (> 120s old) so rebinds never replay history.
        if (resolvedTimestampMs > 0L && nowMs - resolvedTimestampMs > MAX_NOTIFICATION_AGE_MS) {
            return SmsNotificationInspectResult.Ignored
        }

        // 5. Distinguish OEM Messages privacy star-masking ("验证码: ******") from valid plaintext OTPs.
        val extracted = OtpExtractor.extractSms(
            sender = resolvedSender,
            body = resolvedBody,
            allowSenderAsIssuer = true,
        )
        if ((!extracted.found || !extracted.outboundEligible) &&
            isRomStarMaskedOtp(resolvedBody)
        ) {
            return SmsNotificationInspectResult.RomStarMaskedRedacted
        }

        return SmsNotificationInspectResult.CandidateMessage(
            senderTitle = resolvedSender,
            body = resolvedBody,
            messageTimestampMs = if (resolvedTimestampMs > 0L) resolvedTimestampMs else nowMs,
        )
    }

    private fun pickLatestMessagingSlice(
        messages: List<NotificationMessageSlice>,
    ): NotificationMessageSlice? {
        var best: NotificationMessageSlice? = null
        for (msg in messages) {
            if (msg.text.isBlank()) continue
            if (best == null || msg.timestampMs >= best.timestampMs) {
                best = msg
            }
        }
        return best
    }

    private fun isAndroidSensitiveRedacted(
        candidate: String,
        systemResourceText: String?,
    ): Boolean {
        val norm = normalizePlaceholder(candidate)
        if (norm.isEmpty()) return false
        val sysNorm = systemResourceText?.let { normalizePlaceholder(it) }.orEmpty()
        if (sysNorm.isNotEmpty() && norm == sysNorm) {
            return true
        }
        if (knownAndroidRedactedPlaceholders.contains(norm)) {
            return true
        }
        return norm.contains("sensitive notification content hidden") ||
            norm.contains("已隐藏敏感通知内容") ||
            norm.contains("敏感通知内容已隐藏") ||
            norm.contains("已隱藏敏感通知內容")
    }

    private fun normalizePlaceholder(raw: String): String =
        raw.trim()
            .trimEnd('.', '。', '!', '！')
            .lowercase()

    private fun isRomStarMaskedOtp(body: String): Boolean {
        return reOtpHintForMasked.containsMatchIn(body) && reStarMaskedCode.containsMatchIn(body)
    }
}
