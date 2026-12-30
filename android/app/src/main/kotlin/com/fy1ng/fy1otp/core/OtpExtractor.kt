package com.fy1ng.fy1otp.core

data class OtpExtractResult(
    val found: Boolean,
    val outboundEligible: Boolean,
    val code: String = "",
    val issuer: String = "",
    val ttlSeconds: Int? = null,
)

data class EmailOtpExtractResult(
    val found: Boolean,
    val code: String = "",
    val issuer: String = "",
    val snippet: String = "",
    val ttlSeconds: Int? = null,
    val autoMarkEligible: Boolean = false,
)

/**
 * 1:1 Kotlin port of server/internal/otp/extract.go for SMS verification codes,
 * with widened multilingual/punctuation/spaced/alphanumeric detection and bank-payment OTP
 * support while still blocking pure promo codes, parcel pickup codes, order numbers,
 * ZIP codes, non-OTP balance/debit notices, and personal chat messages from leaving the phone.
 */
object OtpExtractor {

    private const val DIRECT_CODE_GROUP =
        """([A-Za-z]{1,2}-[0-9]{4,8}|[A-Za-z0-9]{3,4}-[A-Za-z0-9]{3,4}|[0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9](?:[ \t]+[0-9]){3,7}|[0-9]{4,8}|[A-Za-z0-9]{5,8})"""

    private val reSmsBracketCn = Regex("""【([^】]{1,24})】""")
    private val reSmsBracketEn = Regex("""^\s*\[([^\]]{1,24})]""")

    private val reStrongDirectPatterns = listOf(
        Regex(
            """(?i)(?:验证码|校验码|动态码|安全码|确认码|授权码|登录码|登陆码|注册码|动态密码|一次性密码|一次性代码|验证代码|安全代码|确认代码|授权代码|登录代码|登陆代码|登入代码|双重登入代码|双重登录代码|临时验证码|临时登录代码|临时代码|注册代码|动态代码|动态口令|认证码|认证代码|身份验证码|双重验证码|短信码|口令|驗證碼|校驗碼|動態碼|安全碼|確認碼|授權碼|登入碼|註冊碼|動態密碼|一次性密碼|驗證代碼|安全代碼|確認代碼|授權代碼|登入代碼|雙重登入代碼|認證碼|確認用コード|確認コード|認証コード|セキュリティコード|ワンタイムパスコード|ワンタイムコード)\s*(?:(?:为|是|為|如下)\s*)?(?:[:：=]\s*)?[「【\["'（(*]?\s*$DIRECT_CODE_GROUP(?![A-Za-z0-9_])"""
        ),
        Regex(
            """(?:请)?(?:使用|输入|填入|填写|請使用|請輸入)(?:此|以下|下方|该|这[个组条])?(?:[0-9一二三四五六七八]\s*位)?(?:一次性|临时|动态|登录|登陆|登入|安全|验证|确认|授权|双重|身份)?(?:验证码|校验码|动态码|安全码|确认码|授权码|登录码|注册码|认证码|验证代码|安全代码|确认代码|授权代码|登录代码|登入代码|动态代码|一次性代码|代码|口令|驗證碼|確認碼|授權碼|驗證代碼|代碼)\s*(?:(?:为|是|為|如下)\s*)?(?:[:：=]\s*)[「【\["'（(*]?\s*$DIRECT_CODE_GROUP(?![A-Za-z0-9_])"""
        ),
        Regex(
            """(?:请)?(?:使用|输入|填入|請使用|請輸入)\s*([A-Za-z]{1,2}-[0-9]{4,8}|[A-Za-z0-9]{3,4}-[A-Za-z0-9]{3,4}|[0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9]{4,8})\s*(?:以|来|來)?(?:确认|验证|更改|登录|登入|登陆|设置|重设|重置|完成|绑定|激活|解绑|繼續|確認|驗證|登入)"""
        ),
        Regex(
            """(?i)(?<![A-Za-z0-9_])(?:verification|verify|security|login|log[- ]?in|sign[- ]?in|signin|confirmation|confirm|authentication|authorization|authorisation|auth|one[- ]?time|onetime|access|account|identity|temporary|temp|single[- ]?use|email|sms|two[- ]?factor|two[- ]?step|2[- ]?step|mfa)\s+(?:code|pin|password|passcode|token|number)\s*(?:is(?![A-Za-z0-9_])\s*)?(?:[:：=]\s*)?[「【\["'(*]?\s*$DIRECT_CODE_GROUP(?![A-Za-z0-9_])"""
        ),
        Regex(
            """(?i)(?<![A-Za-z0-9_])(?:2fa|otp|passcode)\s*(?:code|pin|password|token)?\s*(?:is(?![A-Za-z0-9_])\s*)?(?:[:：=]\s*)?[「【\["'(*]?\s*$DIRECT_CODE_GROUP(?![A-Za-z0-9_])"""
        ),
        Regex(
            """(?i)(?<![A-Za-z0-9_])(?:use|enter|input|copy)\s+(?:this\s+|the\s+)?(?:following\s+)?(?:code|pin|passcode)\s+$DIRECT_CODE_GROUP\s+to\s+(?:log\s*in|sign\s*in|verify|confirm|continue|authenticate|complete|reset|access)(?![A-Za-z0-9_])"""
        ),
        Regex(
            """(?i)(?<![A-Za-z0-9_])(?:confirm|verify)\s+(?:your\s+)?(?:payment|transaction|login|sign[- ]?in|identity|account|email|action)[^\n.]{0,60}?(?<![A-Za-z0-9_])(?:using|with)\s+(?:the\s+|this\s+)?(?:code|pin)\s*[:：]?\s*$DIRECT_CODE_GROUP(?![A-Za-z0-9_])"""
        ),
        Regex(
            """(?i)(?:(?<![A-Za-z0-9_])(?:pin\s+kod(?:unuz|u)?|doğrulama\s+kod(?:unuz|u)?|güvenlik\s+kod(?:unuz|u)?|giriş\s+kod(?:unuz|u)?|código\s+de\s+(?:verificación|seguridad|acceso|verificação|segurança)|code\s+de\s+(?:vérification|sécurité|connexion|confirmation)|bestätigungscode|sicherheitscode|verifizierungscode|einmalcode|einmalpasswort)(?![A-Za-z0-9_])|인증\s*번호|인증\s*코드|보안\s*코드|확인\s*코드)[^\n:：]{0,40}[:：]\s*[「【\["'（(*]?\s*$DIRECT_CODE_GROUP(?![A-Za-z0-9_])"""
        ),
        Regex(
            """(?i)(?<![A-Za-z0-9_])([A-Za-z]{1,2}-[0-9]{4,8}|[0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9]{4,8})\s*(?:is your|is the)\s*(?:[a-z0-9-]+\s+){0,4}(?:(?:verification|security|login|log[- ]?in|sign[- ]?in|signin|confirmation|authentication|authorization|authorisation|auth|one[- ]?time|onetime|access|identity|temporary|single[- ]?use)\s+(?:code|pin|password|passcode|token)|otp(?:\s+code)?|passcode)(?![A-Za-z0-9_])"""
        ),
        Regex(
            """([A-Za-z]{1,2}-[0-9]{4,8}|[0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9]{4,8})\s*(?:是|为|為)(?:您|你)?(?:的)?(?:[^\n。，,.]{0,16}?)(?:验证码|校验码|动态码|安全码|确认码|授权码|登录码|注册码|动态密码|一次性密码|验证代码|安全代码|一次性代码|确认代码|授权代码|登录代码|認證碼|驗證碼|驗證代碼|授權碼)"""
        ),
    )

    private val reGenericDirectPatterns = listOf(
        Regex("""(?i)(?<![A-Za-z0-9_])(?:code|pin|pass|confirmation)\s*(?:is(?![A-Za-z0-9_])\s*)?(?:[:：=]\s*|\s+is\s+)([0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9]{4,8})(?![A-Za-z0-9_])"""),
        Regex("""(?i)(?<![A-Za-z0-9_])([0-9]{4,8})\s*(?:is your|is the)\s*(?:[a-z0-9-]+\s+){0,3}code(?![A-Za-z0-9_])"""),
        Regex("""(?:代码|代碼|コード)\s*(?:(?:为|是|為|如下)\s*)?(?:[:：=]\s*)[「【\["'（(*]?\s*([0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9]{4,8})(?![A-Za-z0-9_])"""),
    )

    private val reCandidateToken = Regex(
        """(?<![A-Za-z0-9_])([A-Z]{1,2}-[0-9]{4,8}|[A-Z0-9]{3,4}-[A-Z0-9]{3,4}|[0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9](?:[ \t]+[0-9]){3,7}|[0-9]{4,8}|[A-Z0-9]{6,8})(?![A-Za-z0-9_])"""
    )
    private val reNonOtpUnit = Regex(
        """(?i)^\d+(?:min|mins|minute|minutes|sec|secs|second|seconds|hr|hrs|hour|hours|h|m|s|d|day|days|st|nd|rd|th|px|em|rem|pt|mb|kb|gb|tb|usd|cny|rmb|eur|gbp|jpy|inr|hkd|twd|fa|ds|g|k|w|x)$"""
    )
    private val reDetachedYearId = Regex("""^[A-Za-z]{2,4}-(?:19[89]\d|20\d{2})$""")
    private val reUrl = Regex("""https?://[^\s<>"]+""")
    private val reHexColor = Regex("""(?i)#[0-9a-f]{3,8}(?![A-Za-z0-9_])""")
    private val reDateLike = Regex("""(?<![0-9])(?:19|20)\d{2}[-/.]\d{1,2}[-/.]\d{1,2}(?![0-9])""")
    private val reYearRange = Regex("""(?<![0-9])(?:19|20)\d{2}\s*[-–—]\s*(?:19|20)\d{2}(?![0-9])""")
    private val reTimeLike = Regex("""(?<![0-9])\d{1,2}:\d{2}(?::\d{2})?(?![0-9])""")
    private val reIpv4 = Regex("""(?<![0-9])\d{1,3}(?:\.\d{1,3}){3}(?![0-9])""")
    private val reIpv6 = Regex("""(?i)(?<![A-Za-z0-9])(?:[0-9a-f]{1,4}:){3,}[0-9a-f:]+(?![A-Za-z0-9])""")
    private val reMaskedCard = Regex("""(?<![0-9])\d{4,6}\*{4,8}\d{4}(?![0-9])""")
    private val rePhoneCn = Regex("""(?<![0-9])1[3-9]\d{9}(?![0-9])""")
    private val rePhoneDashed = Regex("""(?:\+?\d{1,3}[-.\s])?(?:\(\d{3}\)\s*\d{3}[-.\s]\d{4}|\d{3}[-.]\d{3}[-.]\d{4})(?![0-9])""")
    private val rePhoneE164 = Regex("""\+\d{7,15}(?![0-9])""")
    private val reZeroWidth = Regex("""[\u200B\u200C\u200D\u2060\uFEFF\u00AD\u034F]""")
    private val reWhitespace = Regex("""[ \t\r\f\u000B]+""")
    private val reMultiNewline = Regex("""\n{2,}""")
    private val reOpacityCss = Regex("""(?i)(?:^|;)\s*opacity\s*:\s*([^;]+)""")
    private val reDisplayCss = Regex("""(?i)(?:^|;)\s*display\s*:\s*none(?:\s|!|;|$)""")
    private val reVisibilityCss = Regex("""(?i)(?:^|;)\s*visibility\s*:\s*hidden(?:\s|!|;|$)""")
    private val reFontSizeCss = Regex("""(?i)(?:^|;)\s*font-size\s*:\s*([0-9]+(?:\.[0-9]+)?)\s*(px|pt|em|rem)(?![A-Za-z0-9_])""")
    private val reLetterSpaceCss = Regex("""(?i)(?:^|;)\s*letter-spacing\s*:\s*([0-9]+(?:\.[0-9]+)?)\s*(px|pt|em|rem)(?![A-Za-z0-9_])""")
    private val reRawHtmlTag = Regex("""(?i)</?(?:html|head|body|div|p|span|a|table|tbody|tr|td|th|h[1-6]|br|style|script|img|meta)\b[^>]*>""")
    private val reEmailAddr = Regex("""[a-zA-Z0-9._%+-]+@([a-zA-Z0-9.-]+\.[a-zA-Z]{2,})""")
    private val reHtmlEntity = Regex("""&(#x[0-9a-fA-F]{1,6}|#[0-9]{1,7}|[A-Za-z][A-Za-z0-9]{1,15});""")

    private val reContextHomonyms = listOf(
        Regex("""(?i)(?:银行)?卡\s*安全(?:代码|码)(?:\s*[（(]\s*(?:CSC|CVV|CVC|CID)\s*[）)])?"""),
        Regex("""(?i)安全(?:代码|码)\s*[（(]\s*(?:CSC|CVV|CVC|CID)\s*[）)]"""),
        Regex("""(?i)\b(?:card|credit\s+card|debit\s+card)\s+security\s+(?:code|number)\b"""),
        Regex("""(?i)\bsecurity\s+code\s*\(\s*(?:CSC|CVV|CVC|CID)\s*\)"""),
        Regex("""(?i)(?:防钓鱼码|防釣魚碼|anti-?phishing\s+code)"""),
        Regex("""(?i)(?:备用验证码|備用驗證碼|备份码|備份碼|恢复码|恢復碼|backup\s+(?:verification\s+)?codes?|recovery\s+codes?)"""),
        Regex("""(?i)\byour\s+code\s+(?:stays|remains|works|runs|compiles|ships|lives|doesn'?t|will\s+continue)\b"""),
        Regex("""(?i)\b(?:source|remote|vb|malicious|arbitrary)\s+code\b|远程代码执行|代码注入"""),
    )

    private val reNonOtpLabeledNumbers = listOf(
        Regex("""(?i)\b(?:case|ticket|request|incident|complaint|support|registered|registration|company|order|invoice|tracking|policy|claim|patent|license|licence|permit|vat|tax|abn|acn|frn)\s*(?:\(\s*)?(?:number|no\.?|id|#)?\s*[:：#=]?\s*[A-Za-z0-9-]{4,16}\)?"""),
        Regex("""(?:票据编号|工单编号|工单号|案件编号|案件号|订单编号|订单号|运单号|快递单号|注册号|注册编号|备案号|尾号(?:为|是)?)\s*(?:[（(][^）)\n]{1,12}[）)])?\s*[:：#=]?\s*[A-Za-z0-9-]{3,16}"""),
        Regex("""(?i)\b(?:card\s+(?:ending\s+(?:in\s+)?|number\s+)?|ending\s+in\s+)[0-9]{4,8}\b"""),
    )

    private val reFooterStartLine = Regex(
        """(?i)(?:^|\s)(?:copyright\s*(?:©|\(c\))?|©\s*\d{4}|\(c\)\s*\d{4}|版权所有|保留所有权利|all\s+rights\s+reserved|unsubscribe|manage\s+(?:email\s+|subscription\s+)?preferences|email\s+preferences|取消订阅|退订此邮件|why\s+(?:am\s+i|did\s+i)\s+receiv|为什么我会收到这封|you\s+(?:are\s+receiving|received)\s+this\s+(?:email|message)\s+because|您收到此(?:邮件|消息)是因为|我们向您发送这封电子邮件|金融行为监管局|电子货币法规|洗钱条例|法律披露|注册办公地址|registered\s+office|authorized\s+and\s+regulated\s+by)|^-{3,}\s*(?:original\s+message|aws\s+托管通知详情)|^prior\s+message$"""
    )

    private val reUsStateZip = Regex("""\b(?:AL|AK|AZ|AR|CA|CO|CT|DE|FL|GA|HI|ID|IL|IN|IA|KS|KY|LA|ME|MD|MA|MI|MN|MS|MO|MT|NE|NV|NH|NJ|NM|NY|NC|ND|OH|OK|OR|PA|RI|SC|SD|TN|TX|UT|VT|VA|WA|WV|WI|WY|DC),?\s+\d{5}(?:-\d{4})?\b""")
    private val reCaPostal = Regex("""\b[ABCEGHJ-NPRSTVXY]\d[ABCEGHJ-NPRSTV-Z][ -]?\d[ABCEGHJ-NPRSTV-Z]\d\b""")
    private val reUkPostal = Regex("""\b[A-Z]{1,2}\d[A-Z\d]?\s+\d[A-Z]{2}\b""")
    private val reStreetWord = Regex("""(?i)\b(?:street|st\.|avenue|ave\.|parkway|pkwy\.?|boulevard|blvd\.?|road|rd\.|drive|dr\.|lane|ln\.|suite|ste\.?|floor|bahnhofsplatz|straße|strasse|allee|rue)\b""")
    private val reGeoOrCorpWord = Regex("""(?i)\b(?:usa|united\s+states|canada|germany|deutschland|france|united\s+kingdom|london|toronto|ontario|san\s+francisco|new\s+york|austin|seattle|mountain\s+view|redwood\s+city|beverly\s+hills|spokane|california|gmbh|inc\.|llc|ltd\.|corp\.|pte\.)\b""")
    private val reEuPostalCity = Regex("""\b\d{5}\s+[A-Za-zÀ-ÖØ-öø-ÿ]+,\s*(?:Germany|Deutschland|France|Italy|Spain|Netherlands|Austria|Switzerland)\b""")

    private val reStatusNoticeCue = Regex("""(?i)(?:已开启|已启用|已关闭|已更改|已完成|验证完成|新登录|成功登录|安全提醒|账户被停用|已过期|即将过期|new\s+login|new\s+sign[- ]?in|has\s+been\s+(?:enabled|changed|updated|verified|activated)|two-step.*enabled|2fa.*enabled|security\s+alert|account\s+on\s+hold|password\s+reset\s+request)""")
    private val reImperativeCue = Regex("""(?i)(?:请输入|请使用|输入此|输入以下|输入下方|使用此|使用以下|使用下方|验证码\s*[:：]|授权码|安全码\s*[:：]|验证代码\s*[:：]|双重登入代码|enter\s+(?:this|the)\s+(?:[a-z0-9-]+\s+){0,2}(?:code|pin)|use\s+(?:this|the)\s+(?:[a-z0-9-]+\s+){0,2}(?:code|pin)|(?:verification|security|login|sign[- ]?in|one[- ]?time)\s+code\s+below|copy\s+this\s+(?:one[- ]?time\s+)?code|expires?\s+in\s+\d+|valid\s+for\s+\d+|\d+\s*分钟内有效|有效期|pin\s+kod)""")
    private val rePromoDiscountCue = Regex("""(?i)\b\d{1,2}%\s*off\b|exclusive\s+discount""")

    private val genericBracketActionTags = setOf(
        "确认", "需要操作", "重要提醒", "安全提醒", "安全动态",
        "提醒", "通知", "警告", "验证", "系統通知", "重要通知",
        "action required", "confirmation", "confirmed", "alert",
        "notice", "warning", "reminder", "important", "security",
    )

    private val relaySubdomains = setOf(
        "mail", "email", "noreply", "no-reply", "notify",
        "notification", "notifications", "account", "accounts",
        "auth", "login", "id", "sso", "em", "e",
        "m", "mg", "mailer", "msg", "news", "info",
        "support", "service", "alert", "alerts", "security",
        "send", "bounce", "post", "smtp", "transactional",
    )

    private val compoundTlds = setOf(
        "edu.cn", "com.cn", "org.cn", "gov.cn", "net.cn",
        "co.uk", "ac.uk", "co.jp", "ne.jp", "com.hk", "com.tw",
    )

    private val htmlSkipSubtreeTags = setOf(
        "style", "script", "head", "noscript", "template", "title", "svg",
    )

    private val htmlRawTextSkipTags = setOf("style", "script")

    private val htmlVoidTags = setOf(
        "area", "base", "br", "col", "embed", "hr", "img",
        "input", "link", "meta", "param", "source", "track", "wbr",
    )

    private val htmlBlockTags = setOf(
        "br", "p", "div", "tr", "li",
        "h1", "h2", "h3", "h4", "h5", "h6",
        "table", "tbody", "thead", "tfoot",
        "section", "article", "header", "footer", "blockquote", "hr",
    )

    private val htmlCellTags = setOf("td", "th")

    private val htmlNamedEntities = mapOf(
        "nbsp" to " ",
        "amp" to "&",
        "lt" to "<",
        "gt" to ">",
        "quot" to "\"",
        "apos" to "'",
        "ensp" to " ",
        "emsp" to " ",
        "thinsp" to " ",
        "ndash" to "-",
        "mdash" to "-",
        "zwnj" to "\u200C",
        "zwj" to "\u200D",
        "shy" to "\u00AD",
        "copy" to "©",
        "reg" to "®",
        "trade" to "™",
        "hellip" to "...",
        "bull" to "•",
        "middot" to "·",
        "lsquo" to "'",
        "rsquo" to "'",
        "ldquo" to "\"",
        "rdquo" to "\"",
        "laquo" to "«",
        "raquo" to "»",
    )

    private val contextKeywords = listOf(
        // Simplified Chinese
        "验证码", "校验码", "动态码", "安全码", "确认码", "授权码", "登录码", "登陆码", "注册码", "一次性密码", "动态密码", "动态口令", "短信码",
        "验证代码", "安全代码", "确认代码", "授权代码", "登录代码", "登陆代码", "登入代码", "双重登入代码", "双重登录代码",
        "临时验证码", "临时登录代码", "临时代码", "注册代码", "动态代码", "一次性代码", "认证码", "认证代码",
        "身份验证码", "双重验证码", "登录验证", "身份验证", "安全验证", "邮箱验证", "手机验证",
        "输入此代码", "输入以下代码", "使用此代码", "使用以下代码", "验证您的", "确认您的",
        // Traditional Chinese
        "驗證碼", "校驗碼", "動態碼", "安全碼", "確認碼", "授權碼", "登入碼", "註冊碼", "一次性密碼", "動態密碼",
        "驗證代碼", "安全代碼", "確認代碼", "授權代碼", "登入代碼", "雙重登入代碼", "一次性代碼", "認證碼", "身份驗證", "雙重驗證", "驗證您的",
        // Japanese
        "確認用コード", "確認コード", "認証コード", "セキュリティコード", "ワンタイムパスコード", "ワンタイムコード",
        // Korean
        "인증번호", "인증 번호", "인증코드", "인증 코드", "보안코드", "보안 코드",
        // Turkish / European
        "pin kodunuz", "pin kodu", "doğrulama kodu", "güvenlik kodu", "código de verificación", "code de vérification", "bestätigungscode", "sicherheitscode",
        // English
        "verification", "verify", "security code", "security pin", "passcode",
        "one-time code", "one-time password", "one-time passcode", "one-time pin", "one-time token",
        "onetime code", "onetime password", "onetime passcode", "onetime pin",
        "otp", "2fa", "two-factor", "two-step verification", "2-step verification",
        "login code", "log-in code", "log in code", "sign-in code", "sign in code", "signin code",
        "confirmation code", "authentication code", "authorization code", "authorisation code", "auth code", "access code", "temporary code", "single-use code",
        "confirm your", "verify your", "your code", "enter this code", "enter the code", "use code", "use this code",
        "complete your sign", "to sign in",
    )

    private val strongOtpKeywords = listOf(
        // Simplified Chinese
        "验证码", "校验码", "动态码", "安全码", "确认码", "授权码", "登录码", "登陆码", "注册码", "一次性密码", "动态密码", "动态口令", "短信码",
        "验证代码", "安全代码", "确认代码", "授权代码", "登录代码", "登陆代码", "登入代码", "双重登入代码", "双重登录代码",
        "临时验证码", "临时登录代码", "临时代码", "注册代码", "动态代码", "一次性代码", "认证码", "认证代码",
        "身份验证码", "双重验证码", "身份认证", "身份验证", "二次验证", "登录验证", "安全验证", "邮箱验证", "手机验证",
        // Traditional Chinese
        "驗證碼", "校驗碼", "動態碼", "安全碼", "確認碼", "授權碼", "登入碼", "註冊碼", "一次性密碼", "動態密碼",
        "驗證代碼", "安全代碼", "確認代碼", "授權代碼", "登入代碼", "雙重登入代碼", "一次性代碼", "認證碼", "身份驗證", "雙重驗證",
        // Japanese
        "確認用コード", "確認コード", "認証コード", "セキュリティコード", "ワンタイムパスコード", "ワンタイムコード",
        // Korean
        "인증번호", "인증 번호", "인증코드", "인증 코드", "보안코드", "보안 코드",
        // Turkish / European
        "pin kodunuz", "pin kodu", "doğrulama kodu", "güvenlik kodu", "código de verificación", "code de vérification", "bestätigungscode", "sicherheitscode",
        // English
        "verification code", "verify your", "security code", "security pin", "passcode",
        "one-time code", "one-time password", "one-time passcode", "one-time pin", "one-time token",
        "onetime code", "onetime password", "onetime passcode", "onetime pin",
        "2fa", "two-factor", "two-step verification", "2-step verification",
        "login code", "log-in code", "log in code", "sign-in code", "sign in code", "signin code",
        "confirmation code", "authentication code", "authorization code", "authorisation code", "auth code", "access code", "temporary code", "single-use code",
        "confirm your email", "confirm your identity", "otp",
    )

    // Hard disqualifiers (promo, parcel, boarding, ZIP, order-confirmation) that never represent login/payment OTPs.
    private val hardNonOtpDisqualifiers = listOf(
        "discount code", "promo code", "coupon code", "voucher code", "referral code", "gift code", "redeem code",
        "order code", "order number", "order confirmation", "booking confirmation", "reservation confirmation", "flight confirmation",
        "tracking number", "tracking pin", "pickup code", "locker pin", "delivery pin",
        "boarding pass", "zip code", "postal code", "area code",
        "优惠码", "折扣码", "兑换码", "礼品码", "取件码", "提货码", "快递单号", "运单号", "订单号", "促销", "满减", "邮编", "登机牌",
    )

    // Soft financial-notice cues: block non-OTP bank/debit receipts, but NEVER block genuine 3DS / payment OTPs
    // that carry an explicit strong OTP match (e.g. "消费金额128元，验证码：654321").
    private val softFinancialNoticeCues = listOf(
        "one-time payment", "one-time charge", "one-time fee", "one-time purchase",
        "payment of", "payment received", "amount debited", "amount credited", "debited from", "credited to",
        "消费金额", "付款金额", "交易金额", "扣款", "到账", "账户余额",
    )

    private val reThreeOrMoreDigits = Regex("""\d{3,}""")
    private val issuerOtpPromptWords = listOf(
        "验证码", "校验码", "动态码", "安全码", "确认码", "登录码", "注册码", "口令", "动态密码",
        "验证代码", "安全代码", "确认代码", "一次性代码", "認證碼", "驗證碼", "驗證代碼",
        "verification", "passcode", "otp", "2fa", "code", "pin", "token", "password"
    )
    private val genericSmsTitles = setOf(
        "信息", "短信", "短消息", "验证消息", "验证码", "服务信息", "服务通知",
        "系统信息", "通知信息", "手机短信", "messages", "messaging", "sms", "message", "verification"
    )

    const val MIN_PARSED_TTL_SECONDS = 30
    const val MAX_PARSED_TTL_SECONDS = 86400

    private val reTtlClauseSplit = Regex("""[。！？!?；;，,\r\n]+""")
    private val ttlDisqualifiers = listOf(
        "最多", "上限", "次数", "次數", "限发", "限發", "限制",
        "重发", "重發", "重新获取", "重新獲取", "重新发送", "重新發送", "再次获取", "再次獲取",
        "客服", "致电", "致電", "拨打", "撥打", "冻结", "凍結", "挂失", "掛失",
        "会员", "會員", "体验", "體驗", "跳转", "跳轉",
        "resend", "re-send", "request another", "request a new", "requesting another", "requesting a new",
        "try again", "wait ", "maximum", "at most", "contact support", "call us", "freeze",
        "redirect", "membership", "trial"
    )
    private val reTtlCompoundCn = Regex(
        """(\d{1,2}|[一二两兩三四五六七八九十]+)\s*(?:个|個)?\s*(?:小时|小時|時|時間|hr|hrs|hour|hours)\s*(?:零|又)?\s*(\d{1,2}|[一二两兩三四五六七八九十]+)\s*(?:分钟|分鐘|分|min|mins|minute|minutes)"""
    )
    private val reTtlCompoundEn = Regex(
        """(?i)\b(\d{1,2}|an|a|one|two|three)\s*(?:hours?|hrs?)\s*(?:and\s+)?(\d{1,2})\s*(?:minutes?|mins?)\b"""
    )
    private val reTtlHalfHourCn = Regex(
        """(?:(?:有效期|有效时间|有效時間|有效期限|有効期限)\s*(?:(?:为|是|為|は)\s*)?(?:[:：]\s*)?半\s*(?:个|個)?\s*(?:小时|小時|時間)|半\s*(?:个|個)?\s*(?:小时|小時|時間)\s*(?:内|內|以内|以內|間)?\s*(?:有效|输入|輸入|使用|验证|驗證|完成|失效|过期|過期|有効|入力))"""
    )
    private val reTtlPrefixCn = Regex(
        """(?:有效期|有效时间|有效時間|有效期限|有効期限)\s*(?:(?:为|是|為|は)\s*)?(?:[:：]\s*)?(\d{1,5}|[一二两兩三四五六七八九十]+)\s*(?:个|個)?\s*(小时|小時|時間|分钟|分鐘|分間|分|秒钟|秒鐘|秒)"""
    )
    private val reTtlSuffixCn = Regex(
        """(\d{1,5}|[一二两兩三四五六七八九十]+)\s*(?:个|個)?\s*(小时|小時|時間|分钟|分鐘|分間|分|秒钟|秒鐘|秒)\s*(?:(?:内|內|以内|以內|間)\s*(?:有效|输入|輸入|使用|验证|驗證|完成|有効|入力)|(?:后|後)\s*(?:失效|过期|過期)|有效|有効)"""
    )
    private val reTtlHalfHourEn = Regex(
        """(?i)\b(?:valid(?:\s+only)?\s+for|expires?\s+(?:in|after)|good\s+for|active\s+for|usable\s+for|within(?:\s+the\s+next)?)\s+(?:about\s+|approximately\s+)?half\s+(?:an\s+)?hour\b"""
    )
    private val reTtlPrefixEn = Regex(
        """(?i)\b(?:valid(?:\s+only)?\s+for|expires?\s+(?:in|after)|good\s+for|active\s+for|usable\s+for|within(?:\s+the\s+next)?)\s+(?:up\s+to\s+|about\s+|approximately\s+)?(\d{1,5}|an|a|one|two|three|five|ten|fifteen|twenty|thirty)\s*(hours?|hrs?|minutes?|mins?|seconds?|secs?)\b"""
    )
    private val reTtlSuffixEn = Regex(
        """(?i)\b(\d{1,5}|an|a|one|two|three|five|ten|fifteen|twenty|thirty)\s*(hours?|hrs?|minutes?|mins?|seconds?|secs?)\s+(?:validity|before\s+(?:it\s+|this\s+code\s+)?expir(?:es|ing))\b"""
    )
    private val reTtlHasValidityAnchor = Regex(
        """(?i)(?:有效期|有效时间|有效時間|有效期限|有効期限|内有效|內有效|内输入|內輸入|内使用|內使用|内验证|內驗證|内完成|內完成|后失效|後失效|后过期|後過期|分間有効|時間有効|以内有効|valid(?:\s+only)?\s+for|expires?\s+(?:in|after)|good\s+for|active\s+for|usable\s+for|within(?:\s+the\s+next)?|validity|before\s+(?:it\s+|this\s+code\s+)?expir)"""
    )

    fun extractSms(
        sender: String,
        body: String,
        allowSenderAsIssuer: Boolean = false,
    ): OtpExtractResult {
        val plain = cleanInvisibleChars(body).trim()
        if (plain.isEmpty()) return OtpExtractResult(found = false, outboundEligible = false)

        val issuer = extractIssuer(sender, plain)
        val parsedTtl = extractTtlSeconds(plain)

        val direct = matchDirect(plain, isEmail = false)
        if (direct != null) {
            val (code, strong) = direct
            val eligible = isOutboundEligible(plain, plain, code, strong) && validateClientCode(code)
            return OtpExtractResult(
                found = true,
                outboundEligible = eligible,
                code = code,
                issuer = sanitizeIssuer(issuer, sender, code, allowSenderAsIssuer),
                ttlSeconds = parsedTtl,
            )
        }

        val purifiedSms = purifyContextText(plain)
        if (!hasOtpContext(purifiedSms)) {
            return OtpExtractResult(found = false, outboundEligible = false)
        }
        val candidate = scoreBestCandidate(plain, isEmail = false, prominentTokens = emptySet())
        if (candidate.isNotEmpty()) {
            val eligible = isOutboundEligible(plain, plain, candidate, strongDirectMatch = false) &&
                validateClientCode(candidate)
            return OtpExtractResult(
                found = true,
                outboundEligible = eligible,
                code = candidate,
                issuer = sanitizeIssuer(issuer, sender, candidate, allowSenderAsIssuer),
                ttlSeconds = parsedTtl,
            )
        }

        return OtpExtractResult(found = false, outboundEligible = false)
    }

    private fun looksLikeRawHtml(s: String): Boolean {
        if (!s.contains('<') || !s.contains('>')) return false
        return reRawHtmlTag.findAll(s).take(2).count() >= 2
    }

    private fun isProminentHtmlTag(tag: String, attrs: Map<String, String>): Boolean {
        if (tag == "code" || tag == "pre" || tag == "h1" || tag == "h2" || tag == "h3") return true
        val style = attrs["style"] ?: return false
        reFontSizeCss.find(style)?.let { m ->
            val v = m.groupValues[1].toDoubleOrNull()
            val u = m.groupValues[2].lowercase()
            if (v != null && ((u == "px" && v >= 20.0) || (u == "pt" && v >= 15.0) || ((u == "em" || u == "rem") && v >= 1.25))) {
                return true
            }
        }
        reLetterSpaceCss.find(style)?.let { m ->
            val v = m.groupValues[1].toDoubleOrNull()
            if (v != null && v >= 1.5) return true
        }
        return false
    }

    fun cleanHtml(raw: String): String = cleanHtmlWithProminentTokens(raw).first

    private fun cleanHtmlWithProminentTokens(raw: String): Pair<String, Set<String>> {
        if (raw.isEmpty()) return "" to emptySet()

        val out = StringBuilder(minOf(raw.length, 16 * 1024))
        val prominent = HashSet<String>()
        val len = raw.length

        fun writeSpaceIfNeeded() {
            if (out.isEmpty()) return
            val last = out[out.length - 1]
            if (last != ' ' && last != '\n' && last != '\t') {
                out.append(' ')
            }
        }

        fun writeNewlineIfNeeded() {
            if (out.isEmpty()) return
            if (out[out.length - 1] != '\n') {
                out.append('\n')
            }
        }

        fun recordProminent(chunk: String) {
            val c = reWhitespace.replace(cleanInvisibleChars(chunk), " ").trim()
            if (c.length !in 4..20 || c.contains('\n')) return
            val m = reCandidateToken.find(c) ?: return
            val g = m.groups[1] ?: return
            if (g.range.first == 0 && g.range.last + 1 == c.length) {
                val norm = normalizeExtractedCode(c).lowercase()
                if (norm.isNotEmpty()) prominent.add(norm)
            }
        }

        // Stack of open non-void tags: (tagName, isHiddenOrSkippedSubtree, prominentStartPos or -1)
        val openStack = ArrayList<Triple<String, Boolean, Int>>(16)
        var hiddenDepth = 0
        var i = 0

        while (i < len) {
            val lt = raw.indexOf('<', i)
            if (lt < 0) {
                if (hiddenDepth == 0) {
                    val decoded = cleanInvisibleChars(decodeHtmlEntities(raw.substring(i)))
                    if (decoded.isNotBlank()) out.append(decoded)
                }
                break
            }

            if (lt > i && hiddenDepth == 0) {
                val decoded = cleanInvisibleChars(decodeHtmlEntities(raw.substring(i, lt)))
                if (decoded.isNotBlank()) out.append(decoded)
            }

            if (raw.startsWith("<!--", lt)) {
                val endComment = raw.indexOf("-->", lt + 4)
                i = if (endComment < 0) len else endComment + 3
                continue
            }

            if (raw.startsWith("<![CDATA[", lt)) {
                val endCdata = raw.indexOf("]]>", lt + 9)
                if (hiddenDepth == 0) {
                    val chunk = if (endCdata < 0) raw.substring(lt + 9) else raw.substring(lt + 9, endCdata)
                    val cleaned = cleanInvisibleChars(chunk)
                    if (cleaned.isNotBlank()) out.append(cleaned)
                }
                i = if (endCdata < 0) len else endCdata + 3
                continue
            }

            if (lt + 1 < len && (raw[lt + 1] == '!' || raw[lt + 1] == '?')) {
                val gt = raw.indexOf('>', lt + 2)
                i = if (gt < 0) len else gt + 1
                continue
            }

            val parsedTag = parseHtmlTag(raw, lt)
            if (parsedTag == null) {
                if (hiddenDepth == 0) out.append('<')
                i = lt + 1
                continue
            }

            i = parsedTag.nextIndex
            val tag = parsedTag.name

            if (parsedTag.isClosing) {
                var matchIdx = -1
                for (idx in openStack.lastIndex downTo 0) {
                    if (openStack[idx].first == tag) {
                        matchIdx = idx
                        break
                    }
                }
                if (matchIdx >= 0) {
                    while (openStack.size > matchIdx) {
                        val (_, wasHidden, promStart) = openStack.removeAt(openStack.lastIndex)
                        if (wasHidden) {
                            hiddenDepth = (hiddenDepth - 1).coerceAtLeast(0)
                        } else if (hiddenDepth == 0 && promStart >= 0 && out.length > promStart && out.length - promStart <= 32) {
                            recordProminent(out.substring(promStart))
                        }
                    }
                }
                if (hiddenDepth == 0) {
                    when {
                        tag in htmlBlockTags -> writeNewlineIfNeeded()
                        tag in htmlCellTags -> writeSpaceIfNeeded()
                        else -> writeSpaceIfNeeded()
                    }
                }
                continue
            }

            if (tag in htmlRawTextSkipTags) {
                if (!parsedTag.selfClosing) {
                    i = skipRawTextElement(raw, i, tag)
                }
                continue
            }

            val isHiddenElement = (tag in htmlSkipSubtreeTags) || isHiddenHtmlAttrs(parsedTag.attrs)
            val isVoidOrSelfClosing = parsedTag.selfClosing || (tag in htmlVoidTags)

            if (hiddenDepth == 0 && !isHiddenElement) {
                when {
                    tag in htmlBlockTags -> writeNewlineIfNeeded()
                    tag in htmlCellTags -> writeSpaceIfNeeded()
                    else -> writeSpaceIfNeeded()
                }
            }

            val promStart = if (hiddenDepth == 0 && !isHiddenElement && isProminentHtmlTag(tag, parsedTag.attrs)) {
                out.length
            } else {
                -1
            }

            if (!isVoidOrSelfClosing) {
                openStack.add(Triple(tag, isHiddenElement, promStart))
                if (isHiddenElement) {
                    hiddenDepth++
                }
            } else if (hiddenDepth == 0 && !isHiddenElement && tag in htmlBlockTags) {
                writeNewlineIfNeeded()
            }
        }

        var s = cleanInvisibleChars(out.toString())
        s = reWhitespace.replace(s, " ")
        s = s.split('\n').joinToString("\n") { it.trim() }
        s = reMultiNewline.replace(s, "\n")
        s = collapseSingleDigitLines(s)
        return s.trim() to prominent
    }

    fun extractEmail(
        sender: String,
        senderName: String = "",
        subject: String = "",
        textBody: String = "",
        htmlBody: String = "",
    ): EmailOtpExtractResult {
        var plain = cleanInvisibleChars(textBody).trim()
        val cleanSubject = cleanInvisibleChars(subject).trim()
        val prominentTokens = HashSet<String>()
        if (looksLikeRawHtml(plain)) {
            val (cleaned, prom) = cleanHtmlWithProminentTokens(plain)
            plain = cleaned
            prominentTokens.addAll(prom)
        }
        val cleanedHtml = if (htmlBody.isNotBlank()) {
            val (cleaned, prom) = cleanHtmlWithProminentTokens(htmlBody)
            prominentTokens.addAll(prom)
            cleaned
        } else {
            ""
        }
        val allRepresentations = listOf(cleanSubject, plain, cleanedHtml)
            .filter { it.isNotEmpty() }
            .joinToString("\n")

        val fromPlain = extractEmailFromBody(
            sender = sender,
            senderName = senderName,
            subject = cleanSubject,
            body = plain,
            allRepresentations = allRepresentations,
            prominentTokens = prominentTokens,
        )
        if (fromPlain.found) return fromPlain

        if (cleanedHtml.isNotEmpty() && cleanedHtml != plain) {
            val fromHtml = extractEmailFromBody(
                sender = sender,
                senderName = senderName,
                subject = cleanSubject,
                body = cleanedHtml,
                allRepresentations = allRepresentations,
                prominentTokens = prominentTokens,
            )
            if (fromHtml.found) return fromHtml
        }
        return EmailOtpExtractResult(found = false)
    }

    private fun extractEmailFromBody(
        sender: String,
        senderName: String,
        subject: String,
        body: String,
        allRepresentations: String,
        prominentTokens: Set<String>,
    ): EmailOtpExtractResult {
        val combined = listOf(subject, body).filter { it.isNotEmpty() }.joinToString("\n").trim()
        if (combined.isEmpty()) return EmailOtpExtractResult(found = false)
        val hasDisqualifier = hasHardNonOtpDisqualifier(allRepresentations)

        fun resolveTtl(): Int? {
            return extractTtlSeconds(combined)
                ?: if (allRepresentations != combined) extractTtlSeconds(allRepresentations) else null
        }

        // 1. Check subject first if it contains a clear direct match.
        if (subject.isNotEmpty()) {
            matchDirect(subject, isEmail = true)?.let { (code, strong) ->
                if ((strong || !hasDisqualifier) && validateClientCode(code)) {
                    return EmailOtpExtractResult(
                        found = true,
                        code = code,
                        issuer = extractEmailIssuer(sender, senderName, combined, code),
                        snippet = makeSnippet(subject, body),
                        ttlSeconds = resolveTtl(),
                        autoMarkEligible = isAutoMarkEligible(allRepresentations, combined, code, strong),
                    )
                }
            }
        }

        // 2. Check combined text with direct keyword-anchored patterns.
        matchDirect(combined, isEmail = true)?.let { (code, strong) ->
            if ((strong || !hasDisqualifier) && validateClientCode(code)) {
                return EmailOtpExtractResult(
                    found = true,
                    code = code,
                    issuer = extractEmailIssuer(sender, senderName, combined, code),
                    snippet = makeSnippet(subject, body),
                    ttlSeconds = resolveTtl(),
                    autoMarkEligible = isAutoMarkEligible(allRepresentations, combined, code, strong),
                )
            }
        }

        // 3. Fallback: context-scored candidate search (requires genuine OTP context cues and no promo/order disqualifier).
        if (hasDisqualifier) return EmailOtpExtractResult(found = false)
        val fallbackZone = stripFooterForFallback(combined, isEmail = true)
        val purifiedZone = purifyContextText(fallbackZone)
        if (!hasOtpContext(purifiedZone)) return EmailOtpExtractResult(found = false)
        val candidate = scoreBestCandidate(fallbackZone, isEmail = true, prominentTokens = prominentTokens)
        if (candidate.isNotEmpty() && validateClientCode(candidate)) {
            return EmailOtpExtractResult(
                found = true,
                code = candidate,
                issuer = extractEmailIssuer(sender, senderName, combined, candidate),
                snippet = makeSnippet(subject, body),
                ttlSeconds = resolveTtl(),
                autoMarkEligible = isAutoMarkEligible(allRepresentations, fallbackZone, candidate, strongDirectMatch = false),
            )
        }
        return EmailOtpExtractResult(found = false)
    }

    private fun isAutoMarkEligible(
        allRepresentations: String,
        matchedText: String,
        code: String,
        strongDirectMatch: Boolean,
    ): Boolean {
        if (hasHardNonOtpDisqualifier(allRepresentations)) {
            return false
        }
        if (strongDirectMatch) {
            return true
        }
        val cleanScope = purifyContextText(stripFooterForFallback(matchedText, isEmail = true))
        return hasStrongOtpKeywordNearCode(cleanScope, code, maxByteDist = 160)
    }

    private fun extractEmailIssuer(
        sender: String,
        senderName: String,
        combined: String,
        extractedCode: String,
    ): String {
        val cleanName = senderName.trim().trim('"', '\'', '<', '>').trim()

        // 1. Bracketed brand tag in subject/body (e.g. 【Cloudflare】 or [GitHub]),
        // guarded so bracketed OTP codes and generic action tags ([需要操作]/[确认]) never override brand.
        reSmsBracketCn.find(combined)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf { it.isNotEmpty() && !isGenericBracketActionTag(it) && isSafeBrandIssuer(it, extractedCode) }
            ?.let { return it }
        reSmsBracketENMatch(combined)
            ?.takeIf { it.isNotEmpty() && !isGenericBracketActionTag(it) && isSafeBrandIssuer(it, extractedCode) }
            ?.let { return it }

        // 2. Clean email display name.
        if (cleanName.isNotEmpty() && !containsCodeLeak(cleanName, extractedCode)) {
            return cleanName
        }

        // 3. Sender email root domain (skipping relay subdomains like mail., notify., noreply.).
        reEmailAddr.find(sender)?.groupValues?.getOrNull(1)?.let { host ->
            val root = rootDomain(host)
            if (root.isNotEmpty()) {
                return root.substringBefore('.')
            }
        }

        return sender.trim().takeIf { !containsCodeLeak(it, extractedCode) }.orEmpty()
    }

    private fun isGenericBracketActionTag(tag: String): Boolean =
        genericBracketActionTags.contains(tag.trim().lowercase())

    private fun reSmsBracketENMatch(text: String): String? =
        reSmsBracketEn.find(text)?.groupValues?.getOrNull(1)?.trim()

    private fun containsCodeLeak(candidate: String, extractedCode: String): Boolean {
        val cleanCode = extractedCode.trim()
        if (cleanCode.isEmpty()) return false
        if (candidate.contains(cleanCode, ignoreCase = true)) return true
        val collapsedCode = cleanCode.filterNot { it.isWhitespace() || it == '-' }
        if (collapsedCode.isEmpty()) return false
        val collapsedCandidate = candidate.filterNot { it.isWhitespace() || it == '-' }
        return collapsedCandidate.contains(collapsedCode, ignoreCase = true)
    }

    internal fun normalizeDomain(raw: String): String {
        var s = raw.trim().lowercase()
        s = s.removePrefix("https://").removePrefix("http://")
        val slash = s.indexOf('/')
        if (slash >= 0) s = s.substring(0, slash)
        val colon = s.indexOf(':')
        if (colon >= 0) s = s.substring(0, colon)
        s = s.removePrefix("www.").trim('.')
        return s
    }

    internal fun rootDomain(host: String): String {
        val h = normalizeDomain(host)
        if (h.isEmpty()) return ""
        var parts = h.split('.').filter { it.isNotEmpty() }
        if (parts.size <= 2) return parts.joinToString(".")
        val last2 = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
        val minLabels = if (last2 in compoundTlds) 3 else 2
        while (parts.size > minLabels && parts.first() in relaySubdomains) {
            parts = parts.drop(1)
        }
        if (parts.size > minLabels) {
            parts = parts.takeLast(minLabels)
        }
        return parts.joinToString(".")
    }

    private fun makeSnippet(subject: String, plain: String): String {
        val base = plain.trim().ifEmpty { subject.trim() }
        val collapsed = reWhitespace.replace(base.replace('\n', ' '), " ").trim()
        return if (collapsed.length > 160) collapsed.take(160) + "..." else collapsed
    }

    private data class ParsedHtmlTag(
        val name: String,
        val isClosing: Boolean,
        val selfClosing: Boolean,
        val attrs: Map<String, String>,
        val nextIndex: Int,
    )

    private fun parseHtmlTag(html: String, ltIndex: Int): ParsedHtmlTag? {
        val len = html.length
        var p = ltIndex + 1
        if (p >= len) return null
        val isClosing = html[p] == '/'
        if (isClosing) p++
        while (p < len && html[p].isWhitespace()) p++
        val nameStart = p
        while (p < len && (html[p].isLetterOrDigit() || html[p] == '-' || html[p] == ':' || html[p] == '_')) {
            p++
        }
        if (p == nameStart) return null
        val name = html.substring(nameStart, p).lowercase()

        val attrs = HashMap<String, String>(4)
        var selfClosing = false
        while (p < len) {
            while (p < len && html[p].isWhitespace()) p++
            if (p >= len) return null
            if (html[p] == '>') {
                return ParsedHtmlTag(name, isClosing, selfClosing, attrs, p + 1)
            }
            if (html[p] == '/' && p + 1 < len && html[p + 1] == '>') {
                selfClosing = true
                return ParsedHtmlTag(name, isClosing, selfClosing, attrs, p + 2)
            }
            if (html[p] == '/') {
                p++
                continue
            }
            val attrStart = p
            while (p < len && !html[p].isWhitespace() && html[p] != '=' && html[p] != '>' && html[p] != '/') {
                p++
            }
            if (p == attrStart) {
                p++
                continue
            }
            val attrName = html.substring(attrStart, p).lowercase()
            while (p < len && html[p].isWhitespace()) p++
            var attrVal = ""
            if (p < len && html[p] == '=') {
                p++
                while (p < len && html[p].isWhitespace()) p++
                if (p < len && (html[p] == '"' || html[p] == '\'')) {
                    val quote = html[p++]
                    val valStart = p
                    val closeQuote = html.indexOf(quote, p)
                    if (closeQuote < 0) {
                        attrVal = html.substring(valStart)
                        p = len
                    } else {
                        attrVal = html.substring(valStart, closeQuote)
                        p = closeQuote + 1
                    }
                } else {
                    val valStart = p
                    while (p < len && !html[p].isWhitespace() && html[p] != '>') {
                        p++
                    }
                    attrVal = html.substring(valStart, p)
                }
            }
            if (!isClosing) {
                attrs[attrName] = decodeHtmlEntities(attrVal)
            }
        }
        return null
    }

    private fun skipRawTextElement(html: String, startIndex: Int, tagName: String): Int {
        val len = html.length
        val needle = "</$tagName"
        var p = startIndex
        while (p < len) {
            val idx = html.indexOf(needle, p, ignoreCase = true)
            if (idx < 0) return len
            val after = idx + needle.length
            if (after >= len) return len
            val c = html[after]
            if (c == '>' || c.isWhitespace() || c == '/') {
                val gt = html.indexOf('>', after)
                return if (gt < 0) len else gt + 1
            }
            p = after
        }
        return len
    }

    private fun isHiddenHtmlAttrs(attrs: Map<String, String>): Boolean {
        if (attrs.isEmpty()) return false
        if (attrs.containsKey("hidden")) return true
        val ariaHidden = attrs["aria-hidden"]?.trim()
        if (ariaHidden != null && ariaHidden.equals("true", ignoreCase = true)) return true
        val style = attrs["style"]
        if (!style.isNullOrBlank() && isHiddenInlineCss(style)) return true
        return false
    }

    private fun isHiddenInlineCss(style: String): Boolean {
        if (reDisplayCss.containsMatchIn(style) || reVisibilityCss.containsMatchIn(style)) {
            return true
        }
        val m = reOpacityCss.find(style) ?: return false
        val value = m.groupValues[1]
            .trim()
            .lowercase()
            .removeSuffix("!important")
            .trim()
        return value == "0" || value == "0%" || value == "0.0" || value == "0.00" || value == ".0"
    }

    private fun decodeHtmlEntities(text: String): String {
        if (!text.contains('&')) return text
        return reHtmlEntity.replace(text) { match ->
            val token = match.groupValues[1]
            when {
                token.startsWith("#x", ignoreCase = true) -> {
                    val cp = token.substring(2).toIntOrNull(16)
                    if (cp != null && cp in 1..0x10FFFF && Character.isValidCodePoint(cp)) {
                        String(Character.toChars(cp))
                    } else {
                        match.value
                    }
                }
                token.startsWith("#") -> {
                    val cp = token.substring(1).toIntOrNull(10)
                    if (cp != null && cp in 1..0x10FFFF && Character.isValidCodePoint(cp)) {
                        String(Character.toChars(cp))
                    } else {
                        match.value
                    }
                }
                else -> htmlNamedEntities[token.lowercase()] ?: match.value
            }
        }
    }

    private fun collapseSingleDigitLines(text: String): String {
        val lines = text.split('\n')
        if (lines.size < 4) return text
        val out = ArrayList<String>(lines.size)
        var i = 0
        while (i < lines.size) {
            if (lines[i].length == 1 && lines[i][0] in '0'..'9') {
                var j = i
                while (j < lines.size && lines[j].length == 1 && lines[j][0] in '0'..'9') {
                    j++
                }
                val runLen = j - i
                if (runLen in 4..8) {
                    out.add(lines.subList(i, j).joinToString(" "))
                    i = j
                    continue
                }
            }
            out.add(lines[i])
            i++
        }
        return out.joinToString("\n")
    }

    /**
     * Parses an explicit OTP validity duration from SMS text (1:1 port of server/internal/otp/ttl.go).
     * Returns null when no unambiguous duration is found or when < 30s (never clamps sub-30s up to 30s).
     */
    fun extractTtlSeconds(text: String): Int? {
        val clean = normalizeTtlText(text)
        if (clean.isEmpty()) return null

        for (rawClause in reTtlClauseSplit.split(clean)) {
            val clause = rawClause.trim()
            if (clause.isEmpty() || hasTtlDisqualifier(clause)) continue
            val sec = parseTtlFromClause(clause)
            if (sec >= MIN_PARSED_TTL_SECONDS) {
                return sec.coerceAtMost(MAX_PARSED_TTL_SECONDS)
            }
        }
        return null
    }

    private fun normalizeTtlText(text: String): String {
        val stripped = cleanInvisibleChars(text)
        if (stripped.isEmpty()) return ""
        val sb = StringBuilder(stripped.length)
        for (ch in stripped) {
            if (ch in '０'..'９') {
                sb.append(('0'.code + (ch.code - '０'.code)).toChar())
            } else {
                sb.append(ch)
            }
        }
        return sb.toString().trim()
    }

    private fun hasTtlDisqualifier(clause: String): Boolean {
        val lower = clause.lowercase()
        return ttlDisqualifiers.any { kw -> containsKeyword(lower, kw) }
    }

    private fun parseTtlFromClause(clause: String): Int {
        if (reTtlHasValidityAnchor.containsMatchIn(clause)) {
            reTtlCompoundCn.find(clause)?.let { m ->
                val h = parseNumberToken(m.groupValues[1])
                val mins = parseNumberToken(m.groupValues[2])
                if (h > 0 && mins in 0..59) return h * 3600 + mins * 60
            }
            reTtlCompoundEn.find(clause)?.let { m ->
                val h = parseNumberToken(m.groupValues[1])
                val mins = parseNumberToken(m.groupValues[2])
                if (h > 0 && mins in 0..59) return h * 3600 + mins * 60
            }
        }
        if (reTtlHalfHourCn.containsMatchIn(clause) || reTtlHalfHourEn.containsMatchIn(clause)) {
            return 1800
        }
        reTtlPrefixCn.find(clause)?.let { m ->
            val sec = durationToSeconds(parseNumberToken(m.groupValues[1]), m.groupValues[2])
            if (sec >= MIN_PARSED_TTL_SECONDS) return sec
        }
        reTtlSuffixCn.find(clause)?.let { m ->
            val sec = durationToSeconds(parseNumberToken(m.groupValues[1]), m.groupValues[2])
            if (sec >= MIN_PARSED_TTL_SECONDS) return sec
        }
        reTtlPrefixEn.find(clause)?.let { m ->
            val sec = durationToSeconds(parseNumberToken(m.groupValues[1]), m.groupValues[2])
            if (sec >= MIN_PARSED_TTL_SECONDS) return sec
        }
        reTtlSuffixEn.find(clause)?.let { m ->
            val sec = durationToSeconds(parseNumberToken(m.groupValues[1]), m.groupValues[2])
            if (sec >= MIN_PARSED_TTL_SECONDS) return sec
        }
        return 0
    }

    private fun durationToSeconds(value: Int, rawUnit: String): Int {
        if (value <= 0) return 0
        val u = rawUnit.trim().lowercase()
        return when {
            u.startsWith("小时") || u.startsWith("小時") || u.startsWith("時間") ||
                u.startsWith("hour") || u.startsWith("hr") ->
                if (value > 72) MAX_PARSED_TTL_SECONDS + 1 else value * 3600
            u.startsWith("分") || u.startsWith("min") ->
                if (value > 2880) MAX_PARSED_TTL_SECONDS + 1 else value * 60
            u.startsWith("秒") || u.startsWith("sec") -> value
            else -> 0
        }
    }

    private fun parseNumberToken(raw: String): Int {
        val s = raw.trim().lowercase()
        if (s.isEmpty()) return 0
        s.toIntOrNull()?.let { return it }
        return when (s) {
            "a", "an", "one" -> 1
            "two" -> 2
            "three" -> 3
            "five" -> 5
            "ten" -> 10
            "fifteen" -> 15
            "twenty" -> 20
            "thirty" -> 30
            else -> parseSimpleChineseInt(s)
        }
    }

    private fun parseSimpleChineseInt(s: String): Int {
        val digits = mapOf(
            '一' to 1, '二' to 2, '两' to 2, '兩' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
        )
        if (s.isEmpty() || s.length > 3) return 0
        if (s.length == 1) {
            return if (s[0] == '十') 10 else digits[s[0]] ?: 0
        }
        if (s.length == 2) {
            if (s[0] == '十') return digits[s[1]]?.let { 10 + it } ?: 0
            if (s[1] == '十') return digits[s[0]]?.let { it * 10 } ?: 0
            return 0
        }
        if (s[1] == '十') {
            val d1 = digits[s[0]] ?: return 0
            val d2 = digits[s[2]] ?: return 0
            return d1 * 10 + d2
        }
        return 0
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

    private fun sanitizeIssuer(
        rawIssuer: String,
        sender: String,
        extractedCode: String,
        allowSenderAsIssuer: Boolean = false,
    ): String {
        val clean = rawIssuer.trim()
        if (clean.isEmpty()) return ""
        if (genericSmsTitles.contains(clean.lowercase())) return ""
        if ((allowSenderAsIssuer || clean != sender.trim()) && isSafeBrandIssuer(clean, extractedCode)) {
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

    private fun cleanInvisibleChars(text: String): String =
        reZeroWidth.replace(text, "").replace('\u00A0', ' ')

    private fun normalizeExtractedCode(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.contains(' ') || trimmed.contains('\t')) {
            val compact = trimmed.filterNot { it == ' ' || it == '\t' }
            if (compact.isNotEmpty() && compact.all { it in '0'..'9' }) {
                return compact
            }
        }
        return trimmed
    }

    private fun hasCleanTokenBoundaries(text: String, start: Int, end: Int): Boolean {
        if (start < 0 || end > text.length || start >= end) return false
        if (start > 0) {
            when (val prev = text[start - 1]) {
                '$', '#', '+', '¥', '￥', '€', '£', '/' -> return false
                '-', '_', '.' -> {
                    if (start >= 2 && isAsciiWordChar(text[start - 2])) {
                        return false
                    }
                }
            }
        }
        if (end < text.length) {
            val next = text[end]
            if ((next == '-' || next == '/' || next == '_') && end + 1 < text.length && isAsciiWordChar(text[end + 1])) {
                return false
            }
            if (next == '.' && end + 1 < text.length && text[end + 1] in '0'..'9') {
                return false
            }
        }
        return true
    }

    private fun matchDirect(text: String, isEmail: Boolean): Pair<String, Boolean>? {
        val sanitized = stripNoiseForExtraction(text)
        for (re in reStrongDirectPatterns) {
            for (m in re.findAll(sanitized)) {
                val g = m.groups[1] ?: continue
                if (!hasCleanTokenBoundaries(sanitized, g.range.first, g.range.last + 1)) continue
                val token = g.value
                if (isPlausibleOtp(token, sanitized, strongAnchor = true, standaloneOrProminent = false)) {
                    return normalizeExtractedCode(token) to true
                }
            }
        }
        val genericText = stripNonOtpLabeledNumbers(purifyContextText(stripFooterForFallback(sanitized, isEmail)))
        for (re in reGenericDirectPatterns) {
            for (m in re.findAll(genericText)) {
                val g = m.groups[1] ?: continue
                if (!hasCleanTokenBoundaries(genericText, g.range.first, g.range.last + 1)) continue
                if (isPostalAddressLine(lineSpanAt(genericText, g.range.first, g.range.last + 1))) continue
                val token = g.value
                if (isPlausibleOtp(token, genericText, strongAnchor = false, standaloneOrProminent = false)) {
                    return normalizeExtractedCode(token) to false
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
        if (hasHardNonOtpDisqualifier(allRepresentations)) {
            return false
        }
        if (strongDirectMatch) {
            return true
        }
        val purified = purifyContextText(matchedText)
        val nearStrong = hasStrongOtpKeywordNearCode(purified, code, maxByteDist = 160)
        if (!nearStrong) {
            return false
        }
        // If message has soft financial-notice cues (e.g. debit/balance receipt) without a direct strong match,
        // require the strong OTP keyword to be closely anchored (<= 90 bytes) to avoid mistaking card tail digits for OTP.
        if (hasSoftFinancialNoticeCue(allRepresentations)) {
            return hasStrongOtpKeywordNearCode(purified, code, maxByteDist = 90)
        }
        return true
    }

    private fun hasHardNonOtpDisqualifier(text: String): Boolean {
        val lower = text.lowercase()
        if (hardNonOtpDisqualifiers.any { kw -> containsKeyword(lower, kw) }) {
            return true
        }
        return rePromoDiscountCue.containsMatchIn(text)
    }

    private fun purifyContextText(text: String): String {
        var s = text
        for (re in reContextHomonyms) {
            s = re.replace(s) { m -> " ".repeat(m.value.length) }
        }
        return s
    }

    private fun stripNonOtpLabeledNumbers(text: String): String {
        var s = text
        for (re in reNonOtpLabeledNumbers) {
            s = re.replace(s) { m -> " ".repeat(m.value.length) }
        }
        return s
    }

    private fun stripFooterForFallback(text: String, isEmail: Boolean): String {
        if (!isEmail || !text.contains('\n')) return text
        val lines = text.split('\n')
        var cut = lines.size
        for (idx in lines.indices) {
            val trimmed = lines[idx].trim()
            if (trimmed.isEmpty()) continue
            if (reFooterStartLine.containsMatchIn(trimmed)) {
                cut = idx
                break
            }
        }
        return if (cut == lines.size) text else lines.subList(0, cut).joinToString("\n")
    }

    private fun isPostalAddressLine(line: String): Boolean {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return false
        if (reUsStateZip.containsMatchIn(trimmed) || reCaPostal.containsMatchIn(trimmed) ||
            reUkPostal.containsMatchIn(trimmed) || reEuPostalCity.containsMatchIn(trimmed)
        ) {
            return true
        }
        if (reStreetWord.containsMatchIn(trimmed) &&
            (reGeoOrCorpWord.containsMatchIn(trimmed) || trimmed.contains('•') || trimmed.contains(','))
        ) {
            return true
        }
        return false
    }

    private fun lineSpanAt(text: String, start: Int, end: Int): String {
        val lo = text.lastIndexOf('\n', (start - 1).coerceAtLeast(0)).let { if (it < 0 || start == 0) 0 else it + 1 }
        val hi = text.indexOf('\n', end).let { if (it < 0) text.length else it }
        return text.substring(lo, hi)
    }

    private fun isStatusNotificationWithoutPrompt(text: String): Boolean {
        if (!reStatusNoticeCue.containsMatchIn(text)) return false
        return !reImperativeCue.containsMatchIn(text)
    }

    private fun hasSoftFinancialNoticeCue(text: String): Boolean {
        val lower = text.lowercase()
        return softFinancialNoticeCues.any { kw -> containsKeyword(lower, kw) }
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

        val codePositions = mutableListOf<Pair<Int, Int>>() // (charIdx, byteIdx)
        var searchIdx = 0
        while (true) {
            val pos = lower.indexOf(lowerCode, searchIdx)
            if (pos < 0) break
            codePositions.add(pos to byteOffsets[pos])
            searchIdx = pos + lowerCode.length
        }
        if (codePositions.isEmpty()) {
            val sanitizedBytes = utf8ByteOffsets(sanitized)
            for (m in reCandidateToken.findAll(sanitized)) {
                val g = m.groups[1] ?: continue
                if (normalizeExtractedCode(g.value).equals(code, ignoreCase = true)) {
                    codePositions.add(g.range.first to sanitizedBytes[g.range.first])
                }
            }
        }
        if (codePositions.isEmpty()) return false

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
                for ((codeCharPos, codeBytePos) in codePositions) {
                    val dist = if (kwBytePos > codeBytePos) {
                        val d = kwBytePos - codeBytePos
                        if (d > 80 || countNewlines(lower, codeCharPos, pos) > 1) {
                            continue
                        }
                        d
                    } else {
                        codeBytePos - kwBytePos
                    }
                    if (dist <= maxByteDist) return true
                }
                idx = pos + kw.length
            }
        }
        return false
    }

    private fun scoreBestCandidate(text: String, isEmail: Boolean, prominentTokens: Set<String>): String {
        val cleaned = stripNonOtpLabeledNumbers(stripNoiseForExtraction(text))
        val purified = purifyContextText(cleaned)
        if (isEmail && isStatusNotificationWithoutPrompt(purified)) return ""

        val lower = purified.lowercase()
        val byteOffsets = utf8ByteOffsets(lower)

        val kwPositions = mutableListOf<Pair<Int, Int>>() // (charIdx, byteIdx)
        for (kw in contextKeywords) {
            var idx = 0
            while (true) {
                val pos = lower.indexOf(kw, idx)
                if (pos < 0) break
                if (!keywordMatchAt(lower, kw, pos)) {
                    idx = pos + 1
                    continue
                }
                kwPositions.add(pos to byteOffsets[pos])
                idx = pos + kw.length
            }
        }
        if (kwPositions.isEmpty()) return ""

        val requireIsolation = isEmail && (cleaned.contains('\n') || cleaned.length > 180)
        val cleanedBytes = utf8ByteOffsets(cleaned)
        var bestCode = ""
        var bestScore = -1000

        for (m in reCandidateToken.findAll(cleaned)) {
            val group = m.groups[1] ?: continue
            val startChar = group.range.first
            val endChar = group.range.last + 1
            if (!hasCleanTokenBoundaries(cleaned, startChar, endChar)) continue
            if (isPostalAddressLine(lineSpanAt(cleaned, startChar, endChar))) continue

            val rawToken = group.value
            val token = normalizeExtractedCode(rawToken)
            val standalone = isStandaloneOnLine(cleaned, startChar, endChar)
            val prominent = prominentTokens.contains(token.lowercase())
            val isolated = standalone || prominent

            if (requireIsolation && !isolated) continue
            if (!isPlausibleOtp(rawToken, cleaned, strongAnchor = false, standaloneOrProminent = isolated)) continue

            val tokenByteStart = cleanedBytes[startChar]
            val tokenByteEnd = cleanedBytes[endChar]
            var minDist = 1 shl 20
            for ((kpChar, kpByte) in kwPositions) {
                if (kpByte > tokenByteEnd) {
                    val d = kpByte - tokenByteEnd
                    if (isEmail && (d > 80 || countNewlines(purified, endChar, kpChar) > 1)) {
                        continue
                    }
                    if (d < minDist) minDist = d
                    continue
                }
                val d = (tokenByteStart - kpByte).coerceAtLeast(0)
                if (d < minDist) minDist = d
            }
            if (minDist > 600) continue

            var score = 100 - minDist / 8
            val digitsOnly = token.all { it in '0'..'9' }
            score += when {
                digitsOnly && token.length == 6 -> 42
                digitsOnly && token.length == 4 -> 22
                digitsOnly && (token.length == 5 || token.length == 7 || token.length == 8) -> 20
                token.contains('-') -> 28
                else -> 18
            }
            if (standalone) {
                score += 22
            }
            if (prominent) {
                score += 35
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
        var s = cleanInvisibleChars(text)
        s = reUrl.replace(s, " ")
        s = reHexColor.replace(s, " ")
        s = reDateLike.replace(s, " ")
        s = reYearRange.replace(s, " ")
        s = reTimeLike.replace(s, " ")
        s = reIpv6.replace(s, " ")
        s = reIpv4.replace(s, " ")
        s = reMaskedCard.replace(s, " ")
        s = rePhoneCn.replace(s, " ")
        s = rePhoneDashed.replace(s, " ")
        s = rePhoneE164.replace(s, " ")
        return s
    }

    private fun isPlausibleOtp(
        rawToken: String,
        context: String,
        strongAnchor: Boolean,
        standaloneOrProminent: Boolean,
    ): Boolean {
        val token = normalizeExtractedCode(rawToken)
        if (token.length !in 4..12) return false
        if (reNonOtpUnit.matches(token)) return false
        if (!strongAnchor && reDetachedYearId.matches(token)) return false
        if (isLikelyYear(token) &&
            !context.lowercase().contains("code is $token") &&
            !context.lowercase().contains("code is: $token") &&
            !context.contains("验证码$token") &&
            !context.contains("验证代码$token")
        ) {
            return false
        }

        var digits = 0
        var uppers = 0
        var lowers = 0
        for (ch in token) {
            when {
                ch in '0'..'9' -> digits++
                ch in 'A'..'Z' -> uppers++
                ch in 'a'..'z' -> lowers++
            }
        }
        if (digits == 0) return false
        if ((uppers > 0 || lowers > 0) && !token.contains('-')) {
            if (token.length !in 5..8) return false
            if (strongAnchor) {
                if (digits < 2 && lowers > 0) return false
            } else if (standaloneOrProminent && token.length == 6 && lowers == 0 && uppers >= 1 && digits >= 1) {
                return true
            } else {
                if (lowers > 0 || digits < 2 || uppers < 1 || token.length < 6) return false
            }
        }
        return true
    }

    private fun isStandaloneOnLine(text: String, start: Int, end: Int): Boolean {
        var leftOk = start == 0
        var i = start - 1
        while (i >= 0) {
            val c = text[i]
            if (c == '\n') {
                leftOk = true
                break
            }
            if (c != ' ' && c != '\t' && c != '\r') {
                break
            }
            if (i == 0) leftOk = true
            i--
        }
        var rightOk = end >= text.length
        var j = end
        while (j < text.length) {
            val c = text[j]
            if (c == '\n') {
                rightOk = true
                break
            }
            if (c != ' ' && c != '\t' && c != '\r') {
                break
            }
            if (j == text.length - 1) rightOk = true
            j++
        }
        return leftOk && rightOk
    }

    private fun countNewlines(text: String, start: Int, end: Int): Int {
        val lo = start.coerceIn(0, text.length)
        val hi = end.coerceIn(lo, text.length)
        var count = 0
        for (i in lo until hi) {
            if (text[i] == '\n') count++
        }
        return count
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
