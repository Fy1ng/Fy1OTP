package com.fy1ng.fy1otp.imap

import com.fy1ng.fy1otp.core.LocalImapAuthType
import java.util.Locale

data class ImapProviderDomain(
    val suffix: String,
    val imapHost: String,
    val credentialUrl: String = "",
    val freeEmail: Boolean = false,
    val emailPlaceholder: String = "",
)

data class ImapServerNode(
    val label: String,
    val host: String,
)

data class SplitEmailResult(
    val localPart: String,
    val domainIdx: Int,
    val matched: Boolean,
)

data class ImapProviderPreset(
    val id: String,
    val displayName: String,
    val subtitle: String,
    val domains: List<ImapProviderDomain> = emptyList(),
    val imapNodes: List<ImapServerNode> = emptyList(),
    val imapHost: String = "",
    val imapPort: Int = 993,
    val useTls: Boolean = true,
    val defaultAuthType: LocalImapAuthType = LocalImapAuthType.PASSWORD,
    val supportedAuthTypes: List<LocalImapAuthType> = listOf(LocalImapAuthType.PASSWORD),
    val sendImapId: Boolean = false,
    val showImapIdOption: Boolean = false,
    val defaultMailbox: String = "INBOX",
    val emailPlaceholder: String = "例如 name@example.com",
    val passwordLabel: String = "客户端授权码 / 密码",
    val passwordPlaceholder: String = "请使用邮箱授权码或应用专用密码",
    val passwordHint: String = "请使用邮箱授权码或应用专用密码",
    val credentialLinkLabel: String = "",
    val credentialLinkUrl: String = "",
    val stripPasswordSpaces: Boolean = false,
) {
    val domainSuffixes: List<String>
        get() = domains.filterNot { it.freeEmail }.map { it.suffix.removePrefix("@") }

    fun effectiveImapHost(domainIdx: Int = 0): String {
        val domain = domains.getOrNull(domainIdx)
        return domain?.imapHost?.takeIf { it.isNotBlank() } ?: imapHost
    }

    fun effectiveCredentialUrl(domainIdx: Int = 0): String {
        val domain = domains.getOrNull(domainIdx)
        return domain?.credentialUrl?.takeIf { it.isNotBlank() } ?: credentialLinkUrl
    }

    fun effectiveEmailPlaceholder(domainIdx: Int = 0): String {
        val domain = domains.getOrNull(domainIdx)
        return domain?.emailPlaceholder?.takeIf { it.isNotBlank() } ?: emailPlaceholder
    }
}

object ImapProviderPresets {

    val QQ = ImapProviderPreset(
        id = "qq",
        displayName = "QQ 邮箱",
        subtitle = "@qq.com · @foxmail.com",
        domains = listOf(
            ImapProviderDomain(suffix = "@qq.com", imapHost = "imap.qq.com"),
            ImapProviderDomain(suffix = "@foxmail.com", imapHost = "imap.qq.com"),
            ImapProviderDomain(suffix = "@vip.qq.com", imapHost = "imap.qq.com"),
        ),
        imapHost = "imap.qq.com",
        passwordLabel = "QQ 邮箱 16 位授权码",
        passwordPlaceholder = "在 QQ 邮箱网页版 → 设置 → 账户中生成",
        passwordHint = "QQ 邮箱与 Foxmail 别名共用同一套 IMAP 服务，请填入网页端生成的 16 位授权码（非 QQ 密码）。若个别平台的验证码经常被误判进垃圾箱，可在 QQ 邮箱中点一次「这不是垃圾邮件」。",
        credentialLinkLabel = "打开 QQ 邮箱网页版",
        credentialLinkUrl = "https://mail.qq.com",
    )

    val NETEASE_163 = ImapProviderPreset(
        id = "163",
        displayName = "网易邮箱",
        subtitle = "163 · 126 · yeah.net",
        domains = listOf(
            ImapProviderDomain(suffix = "@163.com", imapHost = "imap.163.com", credentialUrl = "https://mail.163.com"),
            ImapProviderDomain(suffix = "@126.com", imapHost = "imap.126.com", credentialUrl = "https://mail.126.com"),
            ImapProviderDomain(suffix = "@yeah.net", imapHost = "imap.yeah.net", credentialUrl = "https://mail.yeah.net"),
        ),
        imapHost = "imap.163.com",
        sendImapId = true,
        showImapIdOption = true,
        passwordLabel = "网易邮箱客户端授权码",
        passwordPlaceholder = "在网易邮箱网页版开启 IMAP/SMTP 后获取",
        passwordHint = "切换后缀会自动联动对应的网易 IMAP 服务器，并默认开启 IMAP ID 兼容，避免 Unsafe Login 拦截。",
        credentialLinkLabel = "打开网易邮箱网页版",
        credentialLinkUrl = "https://mail.163.com",
    )

    val GMAIL = ImapProviderPreset(
        id = "gmail",
        displayName = "Gmail",
        subtitle = "@gmail.com",
        domains = listOf(
            ImapProviderDomain(suffix = "@gmail.com", imapHost = "imap.gmail.com"),
        ),
        imapHost = "imap.gmail.com",
        passwordLabel = "Google 16 位应用专用密码",
        passwordPlaceholder = "粘贴 16 位应用专用密码（含空格会自动清理）",
        passwordHint = "需先开启 Google 两步验证并生成 16 位应用专用密码；手机端直连仅支持应用专用密码，无需配置自建 OAuth 应用。",
        credentialLinkLabel = "前往获取应用专用密码",
        credentialLinkUrl = "https://myaccount.google.com/apppasswords",
        stripPasswordSpaces = true,
    )

    val OUTLOOK = ImapProviderPreset(
        id = "outlook",
        displayName = "Outlook 个人版",
        subtitle = "outlook · hotmail · live",
        domains = listOf(
            ImapProviderDomain(suffix = "@outlook.com", imapHost = "outlook.office365.com"),
            ImapProviderDomain(suffix = "@hotmail.com", imapHost = "outlook.office365.com"),
            ImapProviderDomain(suffix = "@live.com", imapHost = "outlook.office365.com"),
            ImapProviderDomain(suffix = "@msn.com", imapHost = "outlook.office365.com"),
        ),
        imapHost = "outlook.office365.com",
        defaultAuthType = LocalImapAuthType.OAUTH_MICROSOFT,
        supportedAuthTypes = listOf(LocalImapAuthType.OAUTH_MICROSOFT),
        passwordHint = "微软个人邮箱仅支持现代 OAuth2 登录，已内置公共应用 ID，填完前缀后直接走设备码一键授权即可。",
    )

    val M365_EDU = ImapProviderPreset(
        id = "m365_edu",
        displayName = "Microsoft 365 教育版",
        subtitle = "高校 / 企业微软托管邮箱",
        domains = emptyList(),
        imapHost = "outlook.office365.com",
        defaultAuthType = LocalImapAuthType.OAUTH_MICROSOFT,
        supportedAuthTypes = listOf(LocalImapAuthType.OAUTH_MICROSOFT),
        emailPlaceholder = "例如 student@university.edu.cn",
        passwordHint = "适用于学校或组织采用 Microsoft 365 托管的邮箱，直接使用微软设备码完成授权。",
    )

    val ICLOUD = ImapProviderPreset(
        id = "icloud",
        displayName = "iCloud 邮箱",
        subtitle = "icloud · me · mac.com",
        domains = listOf(
            ImapProviderDomain(suffix = "@icloud.com", imapHost = "imap.mail.me.com"),
            ImapProviderDomain(suffix = "@me.com", imapHost = "imap.mail.me.com"),
            ImapProviderDomain(suffix = "@mac.com", imapHost = "imap.mail.me.com"),
        ),
        imapHost = "imap.mail.me.com",
        passwordLabel = "Apple App 专用密码",
        passwordPlaceholder = "在 Apple 账户 → 登录与安全 → App 专用密码生成",
        passwordHint = "Apple ID 需先开启双重认证，然后在 account.apple.com 生成 16 位 App 专用密码（非 Apple ID 登录密码）。",
        credentialLinkLabel = "打开 Apple 账户安全页",
        credentialLinkUrl = "https://account.apple.com",
    )

    val ALIYUN = ImapProviderPreset(
        id = "aliyun",
        displayName = "阿里云邮箱",
        subtitle = "@aliyun.com · 企业邮箱",
        domains = listOf(
            ImapProviderDomain(
                suffix = "@aliyun.com",
                imapHost = "imap.aliyun.com",
                credentialUrl = "https://mail.aliyun.com",
            ),
            ImapProviderDomain(
                suffix = "企业自定义域名",
                imapHost = "imap.qiye.aliyun.com",
                credentialUrl = "https://qiye.aliyun.com",
                freeEmail = true,
                emailPlaceholder = "例如 name@yourcompany.com",
            ),
        ),
        imapHost = "imap.aliyun.com",
        passwordLabel = "阿里云邮箱三方客户端密码",
        passwordPlaceholder = "若开启了三方客户端安全密码请填安全密码",
        passwordHint = "个人邮箱自动连接 imap.aliyun.com；切换「企业自定义域名」自动连接 imap.qiye.aliyun.com，请确认网页版已开启 IMAP。",
        credentialLinkLabel = "打开阿里云邮箱网页版",
        credentialLinkUrl = "https://mail.aliyun.com",
    )

    val EXMAIL_QQ = ImapProviderPreset(
        id = "exmail_qq",
        displayName = "腾讯企业邮",
        subtitle = "企业微信 / 腾讯企业域名邮箱",
        domains = emptyList(),
        imapHost = "imap.exmail.qq.com",
        emailPlaceholder = "例如 name@company.com",
        passwordLabel = "腾讯企业邮客户端专用密码",
        passwordPlaceholder = "在设置 → 账户/微信绑定 → 客户端专用密码生成",
        passwordHint = "使用腾讯企业邮（企业微信邮箱）统一 SSL 服务器 imap.exmail.qq.com，开启安全登录后请填入客户端专用密码。",
        credentialLinkLabel = "打开腾讯企业邮网页版",
        credentialLinkUrl = "https://exmail.qq.com",
    )

    val QIYE_163 = ImapProviderPreset(
        id = "qiye_163",
        displayName = "网易企业邮箱",
        subtitle = "高校 / 企业网易托管域名邮箱",
        domains = emptyList(),
        imapNodes = listOf(
            ImapServerNode(label = "华东 / 杭州节点 (推荐)", host = "imaphz.qiye.163.com"),
            ImapServerNode(label = "华北节点", host = "imap.qiye.163.com"),
        ),
        imapHost = "imaphz.qiye.163.com",
        sendImapId = true,
        showImapIdOption = true,
        emailPlaceholder = "例如 name@whpu.edu.cn 或 name@company.com",
        passwordLabel = "网易企业邮箱客户端授权密码",
        passwordPlaceholder = "在设置 → 账号与安全 → 客户端设置中生成",
        passwordHint = "适用于企业或高校采用网易企业邮箱（灵犀）托管的域名邮箱，默认推荐华东/杭州节点（imaphz.qiye.163.com），也可切换华北节点。请先在网页端「设置 → 账号与安全 → 客户端设置」勾选「IMAP / SMTP 协议」并生成客户端授权密码。",
        credentialLinkLabel = "前往获取客户端授权密码",
        credentialLinkUrl = "https://mail.qiye.163.com/static/commonweb/authcode.html?p=qiye-authcode",
    )

    val FEISHU = ImapProviderPreset(
        id = "feishu",
        displayName = "飞书邮箱",
        subtitle = "飞书托管企业域名邮箱",
        domains = emptyList(),
        imapHost = "imap.feishu.cn",
        emailPlaceholder = "例如 name@company.com",
        passwordLabel = "飞书邮箱专用密码",
        passwordPlaceholder = "在飞书邮箱设置 → 三方邮箱客户端登录生成",
        passwordHint = "需先由管理员允许三方客户端接入，并在飞书邮箱设置中生成三方客户端专用密码。",
        credentialLinkLabel = "打开飞书邮箱网页版",
        credentialLinkUrl = "https://mail.feishu.cn",
    )

    val SINA = ImapProviderPreset(
        id = "sina",
        displayName = "新浪邮箱",
        subtitle = "sina.com · sina.cn",
        domains = listOf(
            ImapProviderDomain(suffix = "@sina.com", imapHost = "imap.sina.com"),
            ImapProviderDomain(suffix = "@sina.cn", imapHost = "imap.sina.com"),
            ImapProviderDomain(suffix = "@vip.sina.com", imapHost = "imap.vip.sina.com"),
        ),
        imapHost = "imap.sina.com",
        passwordLabel = "新浪邮箱授权码",
        passwordPlaceholder = "在新浪邮箱网页版 → 设置 → 客户端 pop/imap 开启获取",
        passwordHint = "请先在新浪邮箱网页端开启 IMAP4 服务并获取授权码，免费版与 VIP 版已自动匹配对应主机。",
        credentialLinkLabel = "打开新浪邮箱网页版",
        credentialLinkUrl = "https://mail.sina.com.cn",
    )

    val CARRIER = ImapProviderPreset(
        id = "carrier",
        displayName = "139 / 189 邮箱",
        subtitle = "中国移动 139 · 电信 189",
        domains = listOf(
            ImapProviderDomain(suffix = "@139.com", imapHost = "imap.139.com", credentialUrl = "https://mail.10086.cn"),
            ImapProviderDomain(suffix = "@189.cn", imapHost = "imap.189.cn", credentialUrl = "https://webmail30.189.cn"),
        ),
        imapHost = "imap.139.com",
        passwordLabel = "客户端授权码 / 密码",
        passwordPlaceholder = "在网页版邮箱设置开启 IMAP 并获取授权码",
        passwordHint = "切换 @139.com 与 @189.cn 会自动联动中国移动 / 中国电信官方 SSL IMAP 服务器。",
        credentialLinkLabel = "打开运营商邮箱网页版",
        credentialLinkUrl = "https://mail.10086.cn",
    )

    val YAHOO = ImapProviderPreset(
        id = "yahoo",
        displayName = "Yahoo Mail",
        subtitle = "@yahoo.com · @ymail.com",
        domains = listOf(
            ImapProviderDomain(suffix = "@yahoo.com", imapHost = "imap.mail.yahoo.com"),
            ImapProviderDomain(suffix = "@ymail.com", imapHost = "imap.mail.yahoo.com"),
        ),
        imapHost = "imap.mail.yahoo.com",
        passwordLabel = "Yahoo 应用专用密码",
        passwordPlaceholder = "在 Yahoo 账号安全设置中生成应用专用密码",
        passwordHint = "Yahoo 强制要求使用 16 位应用专用密码登录 IMAP（粘贴时会自动清理空格）。",
        credentialLinkLabel = "打开 Yahoo 账号安全页",
        credentialLinkUrl = "https://login.yahoo.com/account/security",
        stripPasswordSpaces = true,
    )

    val CUSTOM = ImapProviderPreset(
        id = "custom",
        displayName = "高校 / 自建邮箱",
        subtitle = "任意高校或自定义域名 IMAP",
        domains = emptyList(),
        imapHost = "",
        defaultAuthType = LocalImapAuthType.PASSWORD,
        supportedAuthTypes = listOf(LocalImapAuthType.PASSWORD, LocalImapAuthType.OAUTH_MICROSOFT),
        showImapIdOption = true,
        emailPlaceholder = "例如 student@whpu.edu.cn",
        passwordLabel = "邮箱密码 / 客户端授权码",
        passwordPlaceholder = "输入学校邮箱密码或专用客户端密码",
        passwordHint = "支持任意标准 IMAP 邮箱（自动兼容 GBK/GB18030 中文编码与老旧高校服务器轮询降级）。",
    )

    val primary: List<ImapProviderPreset> = listOf(
        QQ,
        NETEASE_163,
        GMAIL,
        OUTLOOK,
        ICLOUD,
        YAHOO,
    )

    val more: List<ImapProviderPreset> = listOf(
        M365_EDU,
        ALIYUN,
        EXMAIL_QQ,
        QIYE_163,
        FEISHU,
        SINA,
        CARRIER,
        CUSTOM,
    )

    val all: List<ImapProviderPreset> = primary + more

    private val providerIdAliases: Map<String, String> = mapOf(
        "126" to "163",
        "yeah" to "163",
        "139" to "carrier",
        "189" to "carrier",
        "tencent_exmail" to "exmail_qq",
        "qiye163" to "qiye_163",
        "netease_qiye" to "qiye_163",
        "163_qiye" to "qiye_163",
        "netease_exmail" to "qiye_163",
    )

    fun normalizeProviderId(id: String): String {
        val raw = id.trim().lowercase(Locale.US)
        val mapped = providerIdAliases[raw] ?: raw
        return all.firstOrNull { it.id == mapped }?.id ?: CUSTOM.id
    }

    fun byId(id: String): ImapProviderPreset {
        val canonical = normalizeProviderId(id)
        return all.firstOrNull { it.id == canonical } ?: CUSTOM
    }

    fun matchEmailDomain(email: String): Pair<ImapProviderPreset, Int>? {
        val trimmed = email.trim().lowercase(Locale.US)
        val atIdx = trimmed.indexOf('@')
        if (atIdx <= 0) return null
        val suffix = trimmed.substring(atIdx)
        for (preset in all) {
            val idx = preset.domains.indexOfFirst { !it.freeEmail && it.suffix.equals(suffix, ignoreCase = true) }
            if (idx >= 0) {
                return preset to idx
            }
        }
        return null
    }

    fun guessForEmail(email: String): ImapProviderPreset? = matchEmailDomain(email)?.first

    fun splitEmailForProvider(email: String, preset: ImapProviderPreset): SplitEmailResult {
        val trimmed = email.trim()
        if (preset.domains.isEmpty()) {
            return SplitEmailResult(localPart = trimmed, domainIdx = 0, matched = false)
        }
        val atIdx = trimmed.indexOf('@')
        if (atIdx > 0) {
            val local = trimmed.substring(0, atIdx)
            val dom = trimmed.substring(atIdx).lowercase(Locale.US)
            val exactIdx = preset.domains.indexOfFirst { !it.freeEmail && it.suffix.equals(dom, ignoreCase = true) }
            if (exactIdx >= 0) {
                return SplitEmailResult(localPart = local, domainIdx = exactIdx, matched = true)
            }
            val freeIdx = preset.domains.indexOfFirst { it.freeEmail }
            if (freeIdx >= 0) {
                val isPrefixOfFixedSuffix = preset.domains.any { d ->
                    !d.freeEmail && d.suffix.lowercase(Locale.US).startsWith(dom)
                }
                val hasCompletedCustomDomain =
                    dom.length > 3 && dom.contains('.') && !dom.endsWith('.') && !dom.startsWith("@.")
                if (!isPrefixOfFixedSuffix && hasCompletedCustomDomain) {
                    return SplitEmailResult(localPart = trimmed, domainIdx = freeIdx, matched = true)
                }
            }
        }
        return SplitEmailResult(localPart = trimmed, domainIdx = 0, matched = false)
    }

    fun assembleEmail(
        localInput: String,
        preset: ImapProviderPreset,
        domainIdx: Int,
        freeEmailMode: Boolean = false,
    ): String {
        val raw = localInput.trim()
        if (raw.isEmpty()) return ""
        val activeDomain = preset.domains.getOrNull(domainIdx)
        if (freeEmailMode || preset.domains.isEmpty() || activeDomain?.freeEmail == true) {
            return raw
        }
        if (raw.contains('@')) return raw
        val suffix = activeDomain?.suffix ?: preset.domains.first().suffix
        return raw + suffix
    }

    fun cleanPasswordForProvider(providerId: String, rawPassword: String): String {
        val preset = byId(providerId)
        return if (preset.stripPasswordSpaces) {
            rawPassword.replace(Regex("""\s+"""), "")
        } else {
            rawPassword
        }
    }

    /**
     * NetEase (163/126/yeah.net) requires RFC 2971 IMAP ID before SELECT/EXAMINE.
     */
    fun shouldSendImapId(host: String, explicitFlag: Boolean): Boolean {
        if (explicitFlag) return true
        val low = host.trim().lowercase(Locale.US)
        return low == "imap.163.com" || low.endsWith(".163.com") ||
            low == "imap.126.com" || low.endsWith(".126.com") ||
            low == "imap.yeah.net" || low.endsWith(".yeah.net")
    }

    /**
     * QQ Mail / Tencent Exmail suppress unilateral `* EXISTS` push notifications on `EXAMINE`
     * (read-only) sessions. Opening with `SELECT` while keeping logical read-only guards and
     * strict `BODY.PEEK[]` preserves 100% unread safety while allowing push & view updates.
     */
    fun preferSelectForPush(providerId: String, host: String): Boolean {
        val p = providerId.trim().lowercase(Locale.US)
        if (p == "qq" || p == "exmail_qq" || p == "tencent_exmail") return true
        val low = host.trim().lowercase(Locale.US)
        return low == "imap.qq.com" || low == "imap.exmail.qq.com" || low.endsWith(".qq.com")
    }
}
