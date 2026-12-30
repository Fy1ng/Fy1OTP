package com.fy1ng.fy1otp.imap

data class ImapProviderPreset(
    val id: String,
    val displayName: String,
    val imapHost: String,
    val imapPort: Int = 993,
    val useTls: Boolean = true,
    val sendImapId: Boolean = false,
    val defaultMailbox: String = "INBOX",
    val passwordHint: String = "请使用邮箱授权码或应用专用密码",
    val domainSuffixes: List<String> = emptyList(),
)

object ImapProviderPresets {

    val QQ = ImapProviderPreset(
        id = "qq",
        displayName = "QQ 邮箱",
        imapHost = "imap.qq.com",
        imapPort = 993,
        useTls = true,
        sendImapId = false,
        passwordHint = "请在 QQ 邮箱网页版设置 -> 账户 -> 开启 IMAP/SMTP 服务获取 16 位授权码",
        domainSuffixes = listOf("qq.com", "foxmail.com"),
    )

    val NETEASE_163 = ImapProviderPreset(
        id = "163",
        displayName = "网易 163 邮箱",
        imapHost = "imap.163.com",
        imapPort = 993,
        useTls = true,
        sendImapId = true,
        passwordHint = "请在网易 163 邮箱网页版开启 IMAP/SMTP 服务并生成客户端授权密码",
        domainSuffixes = listOf("163.com"),
    )

    val NETEASE_126 = ImapProviderPreset(
        id = "126",
        displayName = "网易 126 邮箱",
        imapHost = "imap.126.com",
        imapPort = 993,
        useTls = true,
        sendImapId = true,
        passwordHint = "请在网易 126 邮箱网页版开启 IMAP/SMTP 服务并生成客户端授权密码",
        domainSuffixes = listOf("126.com", "yeah.net"),
    )

    val FEISHU = ImapProviderPreset(
        id = "feishu",
        displayName = "飞书邮箱",
        imapHost = "imap.feishu.cn",
        imapPort = 993,
        useTls = true,
        sendImapId = false,
        passwordHint = "请在飞书邮箱设置 -> 三方邮箱客户端登录获取专用密码",
        domainSuffixes = listOf("feishu.cn"),
    )

    val ALIYUN = ImapProviderPreset(
        id = "aliyun",
        displayName = "阿里企业邮箱",
        imapHost = "imap.qiye.aliyun.com",
        imapPort = 993,
        useTls = true,
        sendImapId = false,
        passwordHint = "请使用阿里企业邮箱三方客户端安全密码或账户密码",
        domainSuffixes = listOf("aliyun.com"),
    )

    val CUSTOM = ImapProviderPreset(
        id = "custom",
        displayName = "自定义 IMAP",
        imapHost = "",
        imapPort = 993,
        useTls = true,
        sendImapId = false,
        passwordHint = "请输入邮箱服务商提供的 IMAP 密码或应用专用密码",
    )

    val all: List<ImapProviderPreset> = listOf(
        QQ,
        NETEASE_163,
        NETEASE_126,
        FEISHU,
        ALIYUN,
        CUSTOM,
    )

    fun byId(id: String): ImapProviderPreset {
        val norm = id.trim().lowercase()
        return all.firstOrNull { it.id == norm } ?: CUSTOM
    }

    fun guessForEmail(email: String): ImapProviderPreset? {
        val domain = email.trim().lowercase().substringAfter('@', missingDelimiterValue = "")
        if (domain.isEmpty()) return null
        return all.firstOrNull { preset ->
            preset.domainSuffixes.any { suffix ->
                domain == suffix || domain.endsWith(".$suffix")
            }
        }
    }

    /**
     * NetEase (163/126/yeah.net) requires RFC 2971 IMAP ID before SELECT/EXAMINE.
     */
    fun shouldSendImapId(host: String, explicitFlag: Boolean): Boolean {
        if (explicitFlag) return true
        val low = host.trim().lowercase()
        return low == "imap.163.com" || low.endsWith(".163.com") ||
            low == "imap.126.com" || low.endsWith(".126.com") ||
            low == "imap.yeah.net" || low.endsWith(".yeah.net")
    }
}
