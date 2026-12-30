package otp

import (
	"html"
	"regexp"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"

	xhtml "golang.org/x/net/html"
)

// ExtractInput carries raw SMS or Email fields for OTP extraction.
type ExtractInput struct {
	Channel       string // "sms" or "email"
	Sender        string // phone number or email address
	SenderName    string // optional email From display name
	Subject       string // email subject
	TextBody      string // plain text body or SMS body
	HTMLBody      string // optional HTML email body
	FallbackHints []string
}

// ExtractResult is the structured OTP extraction result.
type ExtractResult struct {
	Code             string
	Issuer           string
	DomainHints      []string
	Snippet          string
	TTLSeconds       int // 0 when no explicit validity duration was parsed
	Found            bool
	AutoMarkEligible bool // true only when unambiguous OTP verification context is confirmed
}

const (
	// Shared code token shape supporting:
	// - prefixed digits (G-581920, AD-123456)
	// - hyphenated alnum (A3B-9K2, HFJ-P95, ABCD-1234)
	// - space-separated digit groups (482 910, 1234 5678, 4 8 2 9 1 0)
	// - plain 4..8 digits (482910)
	// - 5..8 char mixed alphanumeric OTPs (filtered by isPlausibleOTP)
	directCodeGroup = `([A-Za-z]{1,2}-[0-9]{4,8}|[A-Za-z0-9]{3,4}-[A-Za-z0-9]{3,4}|[0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9](?:[ \t]+[0-9]){3,7}|[0-9]{4,8}|[A-Za-z0-9]{5,8})`
)

var (
	reWhitespace    = regexp.MustCompile(`[ \t\r\f\v]+`)
	reMultiNL       = regexp.MustCompile(`\n{2,}`)
	reOpacityCSS    = regexp.MustCompile(`(?i)(?:^|;)\s*opacity\s*:\s*([^;]+)`)
	reDisplayCSS    = regexp.MustCompile(`(?i)(?:^|;)\s*display\s*:\s*none(?:\s|!|;|$)`)
	reVisCSS        = regexp.MustCompile(`(?i)(?:^|;)\s*visibility\s*:\s*hidden(?:\s|!|;|$)`)
	reFontSizeCSS   = regexp.MustCompile(`(?i)(?:^|;)\s*font-size\s*:\s*([0-9]+(?:\.[0-9]+)?)\s*(px|pt|em|rem)\b`)
	reLetterSpaceCS = regexp.MustCompile(`(?i)(?:^|;)\s*letter-spacing\s*:\s*([0-9]+(?:\.[0-9]+)?)\s*(px|pt|em|rem)\b`)
	reRawHTMLTag    = regexp.MustCompile(`(?i)</?(?:html|head|body|div|p|span|a|table|tbody|tr|td|th|h[1-6]|br|style|script|img|meta)\b[^>]*>`)

	reSMSBracketCN = regexp.MustCompile(`【([^】]{1,24})】`)
	reSMSBracketEN = regexp.MustCompile(`^\s*\[([^\]]{1,24})\]`)

	// Unambiguous high-confidence OTP patterns (eligible for automatic mark-read).
	// Supports Simplified/Traditional Chinese, English, Japanese, Turkish, European, Korean,
	// markdown emphasis wrappers (*code*), and action-verb + generalized code phrasing.
	reStrongDirectPatterns = []*regexp.Regexp{
		regexp.MustCompile(`(?i)(?:验证码|校验码|动态码|安全码|确认码|授权码|登录码|登陆码|注册码|动态密码|一次性密码|一次性代码|验证代码|安全代码|确认代码|授权代码|登录代码|登陆代码|登入代码|双重登入代码|双重登录代码|临时验证码|临时登录代码|临时代码|注册代码|动态代码|动态口令|认证码|认证代码|身份验证码|双重验证码|短信码|口令|驗證碼|校驗碼|動態碼|安全碼|確認碼|授權碼|登入碼|註冊碼|動態密碼|一次性密碼|驗證代碼|安全代碼|確認代碼|授權代碼|登入代碼|雙重登入代碼|認證碼|確認用コード|確認コード|認証コード|セキュリティコード|ワンタイムパスコード|ワンタイムコード)\s*(?:(?:为|是|為|如下)\s*)?(?:[:：=]\s*)?[「【\["'（(*]?\s*` + directCodeGroup + `\b`),
		regexp.MustCompile(`(?:请)?(?:使用|输入|填入|填写|請使用|請輸入)(?:此|以下|下方|该|这[个组条])?(?:[0-9一二三四五六七八]\s*位)?(?:一次性|临时|动态|登录|登陆|登入|安全|验证|确认|授权|双重|身份)?(?:验证码|校验码|动态码|安全码|确认码|授权码|登录码|注册码|认证码|验证代码|安全代码|确认代码|授权代码|登录代码|登入代码|动态代码|一次性代码|代码|口令|驗證碼|確認碼|授權碼|驗證代碼|代碼)\s*(?:(?:为|是|為|如下)\s*)?(?:[:：=]\s*)[「【\["'（(*]?\s*` + directCodeGroup + `\b`),
		regexp.MustCompile(`(?:请)?(?:使用|输入|填入|請使用|請輸入)\s*([A-Za-z]{1,2}-[0-9]{4,8}|[A-Za-z0-9]{3,4}-[A-Za-z0-9]{3,4}|[0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9]{4,8})\s*(?:以|来|來)?(?:确认|验证|更改|登录|登入|登陆|设置|重设|重置|完成|绑定|激活|解绑|繼續|確認|驗證|登入)`),
		regexp.MustCompile(`(?i)\b(?:verification|verify|security|login|log[- ]?in|sign[- ]?in|signin|confirmation|confirm|authentication|authorization|authorisation|auth|one[- ]?time|onetime|access|account|identity|temporary|temp|single[- ]?use|email|sms|two[- ]?factor|two[- ]?step|2[- ]?step|mfa)\s+(?:code|pin|password|passcode|token|number)\s*(?:is\b\s*)?(?:[:：=]\s*)?[「【\["'(*]?\s*` + directCodeGroup + `\b`),
		regexp.MustCompile(`(?i)\b(?:2fa|otp|passcode)\s*(?:code|pin|password|token)?\s*(?:is\b\s*)?(?:[:：=]\s*)?[「【\["'(*]?\s*` + directCodeGroup + `\b`),
		regexp.MustCompile(`(?i)\b(?:use|enter|input|copy)\s+(?:this\s+|the\s+)?(?:following\s+)?(?:code|pin|passcode)\s+` + directCodeGroup + `\s+to\s+(?:log\s*in|sign\s*in|verify|confirm|continue|authenticate|complete|reset|access)\b`),
		regexp.MustCompile(`(?i)\b(?:confirm|verify)\s+(?:your\s+)?(?:payment|transaction|login|sign[- ]?in|identity|account|email|action)[^\n.]{0,60}?\b(?:using|with)\s+(?:the\s+|this\s+)?(?:code|pin)\s*[:：]?\s*` + directCodeGroup + `\b`),
		regexp.MustCompile(`(?i)(?:\b(?:pin\s+kod(?:unuz|u)?|doğrulama\s+kod(?:unuz|u)?|güvenlik\s+kod(?:unuz|u)?|giriş\s+kod(?:unuz|u)?|código\s+de\s+(?:verificación|seguridad|acceso|verificação|segurança)|code\s+de\s+(?:vérification|sécurité|connexion|confirmation)|bestätigungscode|sicherheitscode|verifizierungscode|einmalcode|einmalpasswort)\b|인증\s*번호|인증\s*코드|보안\s*코드|확인\s*코드)[^\n:：]{0,40}[:：]\s*[「【\["'（(*]?\s*` + directCodeGroup + `\b`),
		regexp.MustCompile(`(?i)\b([A-Za-z]{1,2}-[0-9]{4,8}|[0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9]{4,8})\s*(?:is your|is the)\s*(?:[a-z0-9-]+\s+){0,4}(?:(?:verification|security|login|log[- ]?in|sign[- ]?in|signin|confirmation|authentication|authorization|authorisation|auth|one[- ]?time|onetime|access|identity|temporary|single[- ]?use)\s+(?:code|pin|password|passcode|token)|otp(?:\s+code)?|passcode)\b`),
		regexp.MustCompile(`([A-Za-z]{1,2}-[0-9]{4,8}|[0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9]{4,8})\s*(?:是|为|為)(?:您|你)?(?:的)?(?:[^\n。，,.]{0,16}?)(?:验证码|校验码|动态码|安全码|确认码|授权码|登录码|注册码|动态密码|一次性密码|验证代码|安全代码|一次性代码|确认代码|授权代码|登录代码|認證碼|驗證碼|驗證代碼|授權碼)`),
	}

	// Generic display-only patterns (may match non-OTP codes; never auto-mark-read alone).
	reGenericDirectPatterns = []*regexp.Regexp{
		regexp.MustCompile(`(?i)\b(?:code|pin|pass|confirmation)\s*(?:is\b\s*)?(?:[:：=]\s*|\s+is\s+)([0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9]{4,8})\b`),
		regexp.MustCompile(`(?i)\b([0-9]{4,8})\s*(?:is your|is the)\s*(?:[a-z0-9-]+\s+){0,3}code\b`),
		regexp.MustCompile(`(?:代码|代碼|コード)\s*(?:(?:为|是|為|如下)\s*)?(?:[:：=]\s*)[「【\["'（(*]?\s*([0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9]{4,8})\b`),
	}

	// Candidate tokens for proximity scoring when code is detached from keyword (e.g. standalone styled card in HTML emails).
	reCandidateToken = regexp.MustCompile(`\b([A-Z]{1,2}-[0-9]{4,8}|[A-Z0-9]{3,4}-[A-Z0-9]{3,4}|[0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9](?:[ \t]+[0-9]){3,7}|[0-9]{4,8}|[A-Z0-9]{6,8})\b`)
	reNonOTPUnit     = regexp.MustCompile(`(?i)^\d+(?:min|mins|minute|minutes|sec|secs|second|seconds|hr|hrs|hour|hours|h|m|s|d|day|days|st|nd|rd|th|px|em|rem|pt|mb|kb|gb|tb|usd|cny|rmb|eur|gbp|jpy|inr|hkd|twd|fa|ds|g|k|w|x)$`)
	reDetachedYearID = regexp.MustCompile(`^[A-Za-z]{2,4}-(?:19[89]\d|20\d{2})$`)
	reURL            = regexp.MustCompile(`https?://[^\s<>"]+`)
	reEmailAddr      = regexp.MustCompile(`[a-zA-Z0-9._%+-]+@([a-zA-Z0-9.-]+\.[a-zA-Z]{2,})`)
	reHexColor       = regexp.MustCompile(`(?i)#[0-9a-f]{3,8}\b`)
	reDateLike       = regexp.MustCompile(`\b(?:19|20)\d{2}[-/.]\d{1,2}[-/.]\d{1,2}\b`)
	reYearRange      = regexp.MustCompile(`\b(?:19|20)\d{2}\s*[-–—]\s*(?:19|20)\d{2}\b`)
	reTimeLike       = regexp.MustCompile(`\b\d{1,2}:\d{2}(?::\d{2})?\b`)
	reIPv4           = regexp.MustCompile(`\b\d{1,3}(?:\.\d{1,3}){3}\b`)
	reIPv6           = regexp.MustCompile(`(?i)\b(?:[0-9a-f]{1,4}:){3,}[0-9a-f:]+\b`)
	reMaskedCard     = regexp.MustCompile(`\b\d{4,6}\*{4,8}\d{4}\b`)
	rePhoneCN        = regexp.MustCompile(`\b1[3-9]\d{9}\b`)
	rePhoneDashed    = regexp.MustCompile(`(?:\+?\d{1,3}[-.\s])?(?:\(\d{3}\)\s*\d{3}[-.\s]\d{4}|\d{3}[-.]\d{3}[-.]\d{4})\b`)
	rePhoneE164      = regexp.MustCompile(`\+\d{7,15}\b`)

	// Context cue purification patterns: mask non-OTP homonym phrases (card CSC/CVV, anti-phishing,
	// backup/recovery codes, software source code) without banning any characters inside actual OTP tokens.
	reContextHomonyms = []*regexp.Regexp{
		regexp.MustCompile(`(?i)(?:银行)?卡\s*安全(?:代码|码)(?:\s*[（(]\s*(?:CSC|CVV|CVC|CID)\s*[）)])?`),
		regexp.MustCompile(`(?i)安全(?:代码|码)\s*[（(]\s*(?:CSC|CVV|CVC|CID)\s*[）)]`),
		regexp.MustCompile(`(?i)\b(?:card|credit\s+card|debit\s+card)\s+security\s+(?:code|number)\b`),
		regexp.MustCompile(`(?i)\bsecurity\s+code\s*\(\s*(?:CSC|CVV|CVC|CID)\s*\)`),
		regexp.MustCompile(`(?i)(?:防钓鱼码|防釣魚碼|anti-?phishing\s+code)`),
		regexp.MustCompile(`(?i)(?:备用验证码|備用驗證碼|备份码|備份碼|恢复码|恢復碼|backup\s+(?:verification\s+)?codes?|recovery\s+codes?)`),
		regexp.MustCompile(`(?i)\byour\s+code\s+(?:stays|remains|works|runs|compiles|ships|lives|doesn'?t|will\s+continue)\b`),
		regexp.MustCompile(`(?i)\b(?:source|remote|vb|malicious|arbitrary)\s+code\b|远程代码执行|代码注入`),
	}

	// Non-OTP labeled identifiers masked before detached fallback & generic direct scanning.
	reNonOTPLabeledNumbers = []*regexp.Regexp{
		regexp.MustCompile(`(?i)\b(?:case|ticket|request|incident|complaint|support|registered|registration|company|order|invoice|tracking|policy|claim|patent|license|licence|permit|vat|tax|abn|acn|frn)\s*(?:\(\s*)?(?:number|no\.?|id|#)?\s*[:：#=]?\s*[A-Za-z0-9-]{4,16}\)?`),
		regexp.MustCompile(`(?:票据编号|工单编号|工单号|案件编号|案件号|订单编号|订单号|运单号|快递单号|注册号|注册编号|备案号|尾号(?:为|是)?)\s*(?:[（(][^）)\n]{1,12}[）)])?\s*[:：#=]?\s*[A-Za-z0-9-]{3,16}`),
		regexp.MustCompile(`(?i)\b(?:card\s+(?:ending\s+(?:in\s+)?|number\s+)?|ending\s+in\s+)[0-9]{4,8}\b`),
	}

	// Footer section boundaries for detached email fallback scanning.
	reFooterStartLine = regexp.MustCompile(`(?i)(?:^|\s)(?:copyright\s*(?:©|\(c\))?|©\s*\d{4}|\(c\)\s*\d{4}|版权所有|保留所有权利|all\s+rights\s+reserved|unsubscribe|manage\s+(?:email\s+|subscription\s+)?preferences|email\s+preferences|取消订阅|退订此邮件|why\s+(?:am\s+i|did\s+i)\s+receiv|为什么我会收到这封|you\s+(?:are\s+receiving|received)\s+this\s+(?:email|message)\s+because|您收到此(?:邮件|消息)是因为|我们向您发送这封电子邮件|金融行为监管局|电子货币法规|洗钱条例|法律披露|注册办公地址|registered\s+office|authorized\s+and\s+regulated\s+by)|^-{3,}\s*(?:original\s+message|aws\s+托管通知详情)|^prior\s+message$`)

	// Postal address line patterns (US/CA/UK/EU street + postal codes).
	reUSStateZip    = regexp.MustCompile(`\b(?:AL|AK|AZ|AR|CA|CO|CT|DE|FL|GA|HI|ID|IL|IN|IA|KS|KY|LA|ME|MD|MA|MI|MN|MS|MO|MT|NE|NV|NH|NJ|NM|NY|NC|ND|OH|OK|OR|PA|RI|SC|SD|TN|TX|UT|VT|VA|WA|WV|WI|WY|DC),?\s+\d{5}(?:-\d{4})?\b`)
	reCAPostal      = regexp.MustCompile(`\b[ABCEGHJ-NPRSTVXY]\d[ABCEGHJ-NPRSTV-Z][ -]?\d[ABCEGHJ-NPRSTV-Z]\d\b`)
	reUKPostal      = regexp.MustCompile(`\b[A-Z]{1,2}\d[A-Z\d]?\s+\d[A-Z]{2}\b`)
	reStreetWord    = regexp.MustCompile(`(?i)\b(?:street|st\.|avenue|ave\.|parkway|pkwy\.?|boulevard|blvd\.?|road|rd\.|drive|dr\.|lane|ln\.|suite|ste\.?|floor|bahnhofsplatz|straße|strasse|allee|rue)\b`)
	reGeoOrCorpWord = regexp.MustCompile(`(?i)\b(?:usa|united\s+states|canada|germany|deutschland|france|united\s+kingdom|london|toronto|ontario|san\s+francisco|new\s+york|austin|seattle|mountain\s+view|redwood\s+city|beverly\s+hills|spokane|california|gmbh|inc\.|llc|ltd\.|corp\.|pte\.)\b`)
	reEUPostalCity  = regexp.MustCompile(`\b\d{5}\s+[A-Za-zÀ-ÖØ-öø-ÿ]+,\s*(?:Germany|Deutschland|France|Italy|Spain|Netherlands|Austria|Switzerland)\b`)

	// Status-notification vs imperative-prompt gate for detached email fallback.
	reStatusNoticeCue = regexp.MustCompile(`(?i)(?:已开启|已启用|已关闭|已更改|已完成|验证完成|新登录|成功登录|安全提醒|账户被停用|已过期|即将过期|new\s+login|new\s+sign[- ]?in|has\s+been\s+(?:enabled|changed|updated|verified|activated)|two-step.*enabled|2fa.*enabled|security\s+alert|account\s+on\s+hold|password\s+reset\s+request)`)
	reImperativeCue   = regexp.MustCompile(`(?i)(?:请输入|请使用|输入此|输入以下|输入下方|使用此|使用以下|使用下方|验证码\s*[:：]|授权码|安全码\s*[:：]|验证代码\s*[:：]|双重登入代码|enter\s+(?:this|the)\s+(?:[a-z0-9-]+\s+){0,2}(?:code|pin)|use\s+(?:this|the)\s+(?:[a-z0-9-]+\s+){0,2}(?:code|pin)|(?:verification|security|login|sign[- ]?in|one[- ]?time)\s+code\s+below|copy\s+this\s+(?:one[- ]?time\s+)?code|expires?\s+in\s+\d+|valid\s+for\s+\d+|\d+\s*分钟内有效|有效期|pin\s+kod)`)

	rePromoDiscountCue = regexp.MustCompile(`(?i)\b\d{1,2}%\s*off\b|exclusive\s+discount`)
)

var zeroWidthReplacer = strings.NewReplacer(
	"\u200b", "",
	"\u200c", "",
	"\u200d", "",
	"\u2060", "",
	"\ufeff", "",
	"\u00ad", "",
	"\u034f", "",
	"\u00a0", " ",
)

var contextKeywords = []string{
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
	"verification", "verify", "security code", "security pin", "passcode", "one-time", "onetime", "otp", "2fa",
	"login code", "log in code", "log-in code", "sign-in code", "sign in code", "signin code",
	"confirmation code", "authentication code", "authorization code", "authorisation code", "auth code", "access code", "temporary code", "single-use code",
	"confirm your", "verify your", "your code", "enter this code", "enter the code", "use code", "use this code",
	"complete your sign", "to sign in", "two-step verification", "2-step verification", "two-factor",
}

// strongOTPKeywords identify authentic login/account-verification OTP messages for safe auto-mark-read.
var strongOTPKeywords = []string{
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
}

// nonOTPDisqualifiers catch promo, coupon, order, shipping, boarding, ZIP, and parcel pickup notices.
var nonOTPDisqualifiers = []string{
	"discount code", "promo code", "coupon code", "voucher code", "referral code", "gift code", "redeem code",
	"order code", "order number", "order confirmation", "booking confirmation", "reservation confirmation", "flight confirmation",
	"tracking number", "tracking pin", "pickup code", "locker pin", "delivery pin",
	"boarding pass", "zip code", "postal code", "area code",
	"优惠码", "折扣码", "兑换码", "礼品码", "取件码", "提货码", "快递单号", "运单号", "订单号", "促销", "满减", "邮编", "登机牌",
}

// genericBracketActionTags are subject prefix tags (e.g. Cloudflare "[需要操作]", "[确认]") that must not override real SenderName.
var genericBracketActionTags = map[string]bool{
	"确认": true, "需要操作": true, "重要提醒": true, "安全提醒": true, "安全动态": true,
	"提醒": true, "通知": true, "警告": true, "验证": true, "系統通知": true, "重要通知": true,
	"action required": true, "confirmation": true, "confirmed": true, "alert": true,
	"notice": true, "warning": true, "reminder": true, "important": true, "security": true,
}

var relaySubdomains = map[string]bool{
	"mail": true, "email": true, "noreply": true, "no-reply": true, "notify": true,
	"notification": true, "notifications": true, "account": true, "accounts": true,
	"auth": true, "login": true, "id": true, "sso": true, "em": true, "e": true,
	"m": true, "mg": true, "mailer": true, "msg": true, "news": true, "info": true,
	"support": true, "service": true, "alert": true, "alerts": true, "security": true,
	"send": true, "bounce": true, "post": true, "smtp": true, "transactional": true,
}

var htmlSkipSubtreeTags = map[string]bool{
	"style": true, "script": true, "head": true, "noscript": true, "template": true, "title": true, "svg": true,
}

var htmlBlockTags = map[string]bool{
	"br": true, "p": true, "div": true, "tr": true, "li": true,
	"h1": true, "h2": true, "h3": true, "h4": true, "h5": true, "h6": true,
	"table": true, "tbody": true, "thead": true, "tfoot": true,
	"section": true, "article": true, "header": true, "footer": true, "blockquote": true, "hr": true,
}

var htmlCellTags = map[string]bool{
	"td": true, "th": true,
}

func isHiddenHTMLElement(n *xhtml.Node) bool {
	if n == nil || n.Type != xhtml.ElementNode {
		return false
	}
	for _, attr := range n.Attr {
		key := strings.ToLower(strings.TrimSpace(attr.Key))
		val := strings.TrimSpace(attr.Val)
		switch key {
		case "hidden":
			return true
		case "aria-hidden":
			if strings.EqualFold(val, "true") {
				return true
			}
		case "style":
			if isHiddenInlineCSS(val) {
				return true
			}
		}
	}
	return false
}

// isHiddenInlineCSS accurately detects display:none, visibility:hidden, and exact zero opacity
// (0, 0.0, 0%) while NEVER misclassifying partial opacity like "opacity: 0.9" or "opacity: 0.85".
func isHiddenInlineCSS(style string) bool {
	if style == "" {
		return false
	}
	if reDisplayCSS.MatchString(style) || reVisCSS.MatchString(style) {
		return true
	}
	if m := reOpacityCSS.FindStringSubmatch(style); len(m) == 2 {
		val := strings.ToLower(strings.TrimSpace(strings.TrimSuffix(strings.TrimSpace(m[1]), "!important")))
		val = strings.TrimSpace(val)
		if val == "0" || val == "0%" || val == "0.0" || val == "0.00" || val == ".0" {
			return true
		}
	}
	return false
}

// isProminentHTMLElement detects large/emphasized/code display blocks commonly used to showcase OTP codes.
func isProminentHTMLElement(n *xhtml.Node) bool {
	if n == nil || n.Type != xhtml.ElementNode {
		return false
	}
	tag := strings.ToLower(n.Data)
	if tag == "code" || tag == "pre" || tag == "h1" || tag == "h2" || tag == "h3" {
		return true
	}
	for _, attr := range n.Attr {
		if !strings.EqualFold(strings.TrimSpace(attr.Key), "style") {
			continue
		}
		style := attr.Val
		if m := reFontSizeCSS.FindStringSubmatch(style); len(m) == 3 {
			v, err := strconv.ParseFloat(m[1], 64)
			if err == nil {
				unit := strings.ToLower(m[2])
				if (unit == "px" && v >= 20) || (unit == "pt" && v >= 15) || ((unit == "em" || unit == "rem") && v >= 1.25) {
					return true
				}
			}
		}
		if m := reLetterSpaceCS.FindStringSubmatch(style); len(m) == 3 {
			v, err := strconv.ParseFloat(m[1], 64)
			if err == nil && v >= 1.5 {
				return true
			}
		}
	}
	return false
}

func looksLikeRawHTML(s string) bool {
	if !strings.Contains(s, "<") || !strings.Contains(s, ">") {
		return false
	}
	return len(reRawHTMLTag.FindAllStringIndex(s, 2)) >= 2
}

// CleanHTML converts HTML email markup to readable plain text via the W3C HTML5 parser,
// safely dropping scripts, styles, and genuinely hidden elements (without void-tag swallow bugs),
// preserving cell/inline boundaries and stripping zero-width layout characters.
func CleanHTML(raw string) string {
	text, _ := cleanHTMLWithProminentTokens(raw)
	return text
}

func cleanHTMLWithProminentTokens(raw string) (string, map[string]struct{}) {
	if raw == "" {
		return "", nil
	}
	doc, err := xhtml.Parse(strings.NewReader(raw))
	if err != nil {
		s := zeroWidthReplacer.Replace(html.UnescapeString(raw))
		return strings.TrimSpace(reWhitespace.ReplaceAllString(s, " ")), nil
	}

	var buf strings.Builder
	buf.Grow(min(len(raw), 16*1024))
	prominent := map[string]struct{}{}

	writeSpaceIfNeeded := func() {
		if buf.Len() == 0 {
			return
		}
		last := buf.String()[buf.Len()-1]
		if last != ' ' && last != '\n' && last != '\t' {
			buf.WriteByte(' ')
		}
	}
	writeNewlineIfNeeded := func() {
		if buf.Len() == 0 {
			return
		}
		last := buf.String()[buf.Len()-1]
		if last != '\n' {
			buf.WriteByte('\n')
		}
	}

	recordProminentCandidate := func(chunk string) {
		c := strings.TrimSpace(reWhitespace.ReplaceAllString(zeroWidthReplacer.Replace(chunk), " "))
		if len(c) < 4 || len(c) > 20 || strings.Contains(c, "\n") {
			return
		}
		loc := reCandidateToken.FindStringSubmatchIndex(c)
		if loc != nil && loc[2] == 0 && loc[3] == len(c) {
			norm := strings.ToLower(normalizeExtractedCode(c))
			if norm != "" {
				prominent[norm] = struct{}{}
			}
		}
	}

	var walk func(n *xhtml.Node)
	walk = func(n *xhtml.Node) {
		switch n.Type {
		case xhtml.TextNode:
			txt := zeroWidthReplacer.Replace(n.Data)
			if strings.TrimSpace(txt) != "" {
				buf.WriteString(txt)
			}
		case xhtml.ElementNode:
			tag := strings.ToLower(n.Data)
			if htmlSkipSubtreeTags[tag] || isHiddenHTMLElement(n) {
				return
			}
			isProm := isProminentHTMLElement(n)
			if htmlBlockTags[tag] {
				writeNewlineIfNeeded()
			} else if htmlCellTags[tag] {
				writeSpaceIfNeeded()
			} else {
				writeSpaceIfNeeded()
			}
			startPos := buf.Len()
			for child := n.FirstChild; child != nil; child = child.NextSibling {
				walk(child)
			}
			if isProm && buf.Len() > startPos && buf.Len()-startPos <= 32 {
				recordProminentCandidate(buf.String()[startPos:])
			}
			if htmlBlockTags[tag] {
				writeNewlineIfNeeded()
			} else if htmlCellTags[tag] {
				writeSpaceIfNeeded()
			} else {
				writeSpaceIfNeeded()
			}
		default:
			for child := n.FirstChild; child != nil; child = child.NextSibling {
				walk(child)
			}
		}
	}
	walk(doc)

	s := zeroWidthReplacer.Replace(buf.String())
	s = reWhitespace.ReplaceAllString(s, " ")
	lines := strings.Split(s, "\n")
	for i := range lines {
		lines[i] = strings.TrimSpace(lines[i])
	}
	s = strings.Join(lines, "\n")
	s = reMultiNL.ReplaceAllString(s, "\n")
	s = collapseSingleDigitLines(s)
	return strings.TrimSpace(s), prominent
}

// collapseSingleDigitLines merges 4..8 consecutive single-digit lines (produced when HTML emails
// lay out each OTP digit in its own stacked <div> or <tr>) into one space-separated digit line.
func collapseSingleDigitLines(s string) string {
	lines := strings.Split(s, "\n")
	if len(lines) < 4 {
		return s
	}
	out := make([]string, 0, len(lines))
	for i := 0; i < len(lines); {
		if len(lines[i]) == 1 && lines[i][0] >= '0' && lines[i][0] <= '9' {
			j := i
			for j < len(lines) && len(lines[j]) == 1 && lines[j][0] >= '0' && lines[j][0] <= '9' {
				j++
			}
			runLen := j - i
			if runLen >= 4 && runLen <= 8 {
				out = append(out, strings.Join(lines[i:j], " "))
				i = j
				continue
			}
		}
		out = append(out, lines[i])
		i++
	}
	return strings.Join(out, "\n")
}

// Extract finds the highest-confidence OTP code, issuer, and domain hints.
// If plain text body yields no OTP and HTMLBody is present (e.g. multipart emails whose
// text/plain part only says "View in HTML"), falls back to CleanHTML(HTMLBody).
// Disqualifiers are evaluated across ALL representations (subject, plain, cleaned HTML)
// so a plain-text match never bypasses promo/order cues present in the HTML body.
func Extract(in ExtractInput) ExtractResult {
	plain := strings.TrimSpace(zeroWidthReplacer.Replace(in.TextBody))
	subject := strings.TrimSpace(zeroWidthReplacer.Replace(in.Subject))
	in.Subject = subject

	var prominentTokens map[string]struct{}
	if looksLikeRawHTML(plain) {
		var p map[string]struct{}
		plain, p = cleanHTMLWithProminentTokens(plain)
		prominentTokens = mergeTokenSets(prominentTokens, p)
	}

	cleanedHTML := ""
	if in.HTMLBody != "" {
		var p map[string]struct{}
		cleanedHTML, p = cleanHTMLWithProminentTokens(in.HTMLBody)
		prominentTokens = mergeTokenSets(prominentTokens, p)
	}
	allRepresentations := strings.Join(nonEmpty(subject, plain, cleanedHTML), "\n")

	if res := extractFromBody(in, plain, allRepresentations, prominentTokens); res.Found {
		return res
	}
	if cleanedHTML != "" && cleanedHTML != plain {
		if res := extractFromBody(in, cleanedHTML, allRepresentations, prominentTokens); res.Found {
			return res
		}
	}
	return ExtractResult{}
}

func mergeTokenSets(dst, src map[string]struct{}) map[string]struct{} {
	if len(src) == 0 {
		return dst
	}
	if dst == nil {
		dst = make(map[string]struct{}, len(src))
	}
	for k := range src {
		dst[k] = struct{}{}
	}
	return dst
}

func extractFromBody(in ExtractInput, plain, allRepresentations string, prominentTokens map[string]struct{}) ExtractResult {
	combined := strings.TrimSpace(strings.Join(nonEmpty(in.Subject, plain), "\n"))
	if combined == "" {
		return ExtractResult{}
	}
	isEmail := strings.EqualFold(in.Channel, "email")
	hasDisqualifier := hasNonOTPDisqualifier(allRepresentations)

	issuer, hints := ExtractIssuerAndDomains(in, combined)
	resolveTTL := func() int {
		if sec := ExtractTTLSeconds(combined); sec > 0 {
			return sec
		}
		if allRepresentations != combined {
			return ExtractTTLSeconds(allRepresentations)
		}
		return 0
	}

	// 1. Check subject first if it contains a clear direct match.
	if in.Subject != "" {
		if code, strong := matchDirect(in.Subject, isEmail); code != "" {
			if strong || !hasDisqualifier {
				return ExtractResult{
					Code:             code,
					Issuer:           issuer,
					DomainHints:      hints,
					Snippet:          makeSnippet(in.Subject, plain),
					TTLSeconds:       resolveTTL(),
					Found:            true,
					AutoMarkEligible: isAutoMarkEligible(allRepresentations, combined, code, strong, isEmail),
				}
			}
		}
	}

	// 2. Check full text with direct keyword-anchored patterns.
	if code, strong := matchDirect(combined, isEmail); code != "" {
		if strong || !hasDisqualifier {
			return ExtractResult{
				Code:             code,
				Issuer:           issuer,
				DomainHints:      hints,
				Snippet:          makeSnippet(in.Subject, plain),
				TTLSeconds:       resolveTTL(),
				Found:            true,
				AutoMarkEligible: isAutoMarkEligible(allRepresentations, combined, code, strong, isEmail),
			}
		}
	}

	// 3. Fallback: context-scored candidate search (requires genuine OTP context cues and no promo/order disqualifier).
	if hasDisqualifier {
		return ExtractResult{}
	}
	fallbackZone := stripFooterForFallback(combined, isEmail)
	purifiedZone := purifyContextText(fallbackZone)
	if !hasOTPContext(purifiedZone) {
		return ExtractResult{}
	}
	if code := scoreBestCandidate(fallbackZone, isEmail, prominentTokens); code != "" {
		return ExtractResult{
			Code:             code,
			Issuer:           issuer,
			DomainHints:      hints,
			Snippet:          makeSnippet(in.Subject, plain),
			TTLSeconds:       resolveTTL(),
			Found:            true,
			AutoMarkEligible: isAutoMarkEligible(allRepresentations, fallbackZone, code, false, isEmail),
		}
	}

	return ExtractResult{}
}

func normalizeExtractedCode(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return ""
	}
	// Collapse spaces inside digit-only grouped codes ("482 910" or "4 8 2 9 1 0" -> "482910").
	if strings.ContainsAny(trimmed, " \t") {
		compact := strings.Map(func(r rune) rune {
			if r == ' ' || r == '\t' {
				return -1
			}
			return r
		}, trimmed)
		if isAllDigits(compact) {
			return compact
		}
	}
	return trimmed
}

func hasCleanTokenBoundaries(text string, start, end int) bool {
	if start < 0 || end > len(text) || start >= end {
		return false
	}
	if start > 0 {
		r, _ := utf8.DecodeLastRuneInString(text[:start])
		switch r {
		case '$', '#', '+', '¥', '￥', '€', '£', '/':
			return false
		case '-', '_', '.':
			prevIdx := start - utf8.RuneLen(r)
			if prevIdx > 0 && isASCIIWordChar(text[prevIdx-1]) {
				return false
			}
		}
	}
	if end < len(text) {
		next := text[end]
		if (next == '-' || next == '/' || next == '_') && end+1 < len(text) && isASCIIWordChar(text[end+1]) {
			return false
		}
		if next == '.' && end+1 < len(text) && text[end+1] >= '0' && text[end+1] <= '9' {
			return false
		}
	}
	return true
}

func matchDirect(text string, isEmail bool) (string, bool) {
	sanitized := stripNoiseForExtraction(text)
	for _, re := range reStrongDirectPatterns {
		matches := re.FindAllStringSubmatchIndex(sanitized, -1)
		for _, loc := range matches {
			if len(loc) < 4 || loc[2] < 0 || loc[3] < 0 {
				continue
			}
			if !hasCleanTokenBoundaries(sanitized, loc[2], loc[3]) {
				continue
			}
			raw := sanitized[loc[2]:loc[3]]
			if isPlausibleOTP(raw, sanitized, true, false) {
				return normalizeExtractedCode(raw), true
			}
		}
	}
	// Generic direct patterns operate on footer-stripped, context-purified, non-OTP-label-stripped text
	// so card CSC / software code / support ticket numbers never trigger generic "code:" matches.
	genericText := stripNonOTPLabeledNumbers(purifyContextText(stripFooterForFallback(sanitized, isEmail)))
	for _, re := range reGenericDirectPatterns {
		matches := re.FindAllStringSubmatchIndex(genericText, -1)
		for _, loc := range matches {
			if len(loc) < 4 || loc[2] < 0 || loc[3] < 0 {
				continue
			}
			if !hasCleanTokenBoundaries(genericText, loc[2], loc[3]) {
				continue
			}
			if isPostalAddressLine(lineSpanAt(genericText, loc[2], loc[3])) {
				continue
			}
			raw := genericText[loc[2]:loc[3]]
			if isPlausibleOTP(raw, genericText, false, false) {
				return normalizeExtractedCode(raw), false
			}
		}
	}
	return "", false
}

func isAutoMarkEligible(allRepresentations, matchedText, code string, strongDirectMatch bool, isEmail bool) bool {
	if hasNonOTPDisqualifier(allRepresentations) {
		return false
	}
	if strongDirectMatch {
		return true
	}
	// Require a strong OTP keyword directly near the extracted candidate code (<= 160 bytes)
	// inside the purified main body (excluding footers and card-CSC / anti-phishing homonyms).
	cleanScope := purifyContextText(stripFooterForFallback(matchedText, isEmail))
	return hasStrongOTPKeywordNearCode(cleanScope, code, 160)
}

func isASCIIWordChar(b byte) bool {
	return (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9')
}

// keywordMatchAt enforces ASCII word boundaries on ASCII-starting/ending keywords
// so short tokens like "otp" or "2fa" never match inside unrelated words such as "footprint".
// Non-ASCII keywords (e.g. Chinese "验证码") match without space/word-boundary requirements.
func keywordMatchAt(lower, kw string, pos int) bool {
	if len(kw) == 0 || pos < 0 || pos+len(kw) > len(lower) {
		return false
	}
	if isASCIIWordChar(kw[0]) && pos > 0 && isASCIIWordChar(lower[pos-1]) {
		return false
	}
	end := pos + len(kw)
	if isASCIIWordChar(kw[len(kw)-1]) && end < len(lower) && isASCIIWordChar(lower[end]) {
		return false
	}
	return true
}

func containsKeyword(lower, kw string) bool {
	idx := 0
	for {
		pos := strings.Index(lower[idx:], kw)
		if pos < 0 {
			return false
		}
		abs := idx + pos
		if keywordMatchAt(lower, kw, abs) {
			return true
		}
		idx = abs + 1
	}
}

func hasStrongOTPKeywordNearCode(text, code string, maxDist int) bool {
	if code == "" {
		return false
	}
	sanitized := stripNoiseForExtraction(text)
	lower := strings.ToLower(sanitized)
	lowerCode := strings.ToLower(code)

	var codePositions []int
	search := 0
	for {
		pos := strings.Index(lower[search:], lowerCode)
		if pos < 0 {
			break
		}
		codePositions = append(codePositions, search+pos)
		search += pos + len(lowerCode)
	}
	if len(codePositions) == 0 {
		for _, loc := range reCandidateToken.FindAllStringSubmatchIndex(sanitized, -1) {
			if strings.EqualFold(normalizeExtractedCode(sanitized[loc[2]:loc[3]]), code) {
				codePositions = append(codePositions, loc[2])
			}
		}
	}
	if len(codePositions) == 0 {
		return false
	}

	for _, kw := range strongOTPKeywords {
		idx := 0
		for {
			pos := strings.Index(lower[idx:], kw)
			if pos < 0 {
				break
			}
			kwPos := idx + pos
			if !keywordMatchAt(lower, kw, kwPos) {
				idx = kwPos + 1
				continue
			}
			for _, cp := range codePositions {
				var d int
				if kwPos > cp {
					d = kwPos - cp
					if d > 80 || strings.Count(lower[cp:kwPos], "\n") > 1 {
						continue
					}
				} else {
					d = cp - kwPos
				}
				if d <= maxDist {
					return true
				}
			}
			idx = kwPos + len(kw)
		}
	}
	return false
}

func hasNonOTPDisqualifier(text string) bool {
	lower := strings.ToLower(text)
	for _, kw := range nonOTPDisqualifiers {
		if containsKeyword(lower, kw) {
			return true
		}
	}
	return rePromoDiscountCue.MatchString(text)
}

func purifyContextText(text string) string {
	s := text
	for _, re := range reContextHomonyms {
		s = re.ReplaceAllStringFunc(s, func(m string) string {
			return strings.Repeat(" ", len(m))
		})
	}
	return s
}

func stripNonOTPLabeledNumbers(text string) string {
	s := text
	for _, re := range reNonOTPLabeledNumbers {
		s = re.ReplaceAllStringFunc(s, func(m string) string {
			return strings.Repeat(" ", len(m))
		})
	}
	return s
}

func stripFooterForFallback(text string, isEmail bool) string {
	if !isEmail || !strings.Contains(text, "\n") {
		return text
	}
	lines := strings.Split(text, "\n")
	cut := len(lines)
	for i, ln := range lines {
		trimmed := strings.TrimSpace(ln)
		if trimmed == "" {
			continue
		}
		if reFooterStartLine.MatchString(trimmed) {
			cut = i
			break
		}
	}
	if cut == len(lines) {
		return text
	}
	return strings.Join(lines[:cut], "\n")
}

func isPostalAddressLine(line string) bool {
	trimmed := strings.TrimSpace(line)
	if trimmed == "" {
		return false
	}
	if reUSStateZip.MatchString(trimmed) || reCAPostal.MatchString(trimmed) || reUKPostal.MatchString(trimmed) || reEUPostalCity.MatchString(trimmed) {
		return true
	}
	if reStreetWord.MatchString(trimmed) && (reGeoOrCorpWord.MatchString(trimmed) || strings.Contains(trimmed, "•") || strings.Contains(trimmed, ",")) {
		return true
	}
	return false
}

func lineSpanAt(text string, start, end int) string {
	lo := strings.LastIndexByte(text[:start], '\n')
	if lo < 0 {
		lo = 0
	} else {
		lo++
	}
	hi := strings.IndexByte(text[end:], '\n')
	if hi < 0 {
		hi = len(text)
	} else {
		hi += end
	}
	return text[lo:hi]
}

func isStatusNotificationWithoutPrompt(text string) bool {
	if !reStatusNoticeCue.MatchString(text) {
		return false
	}
	return !reImperativeCue.MatchString(text)
}

func isStandaloneOnLine(text string, start, end int) bool {
	leftOK := start == 0
	for i := start - 1; i >= 0; i-- {
		c := text[i]
		if c == '\n' {
			leftOK = true
			break
		}
		if c != ' ' && c != '\t' && c != '\r' {
			break
		}
		if i == 0 {
			leftOK = true
		}
	}
	rightOK := end >= len(text)
	for i := end; i < len(text); i++ {
		c := text[i]
		if c == '\n' {
			rightOK = true
			break
		}
		if c != ' ' && c != '\t' && c != '\r' {
			break
		}
		if i == len(text)-1 {
			rightOK = true
		}
	}
	return leftOK && rightOK
}

func scoreBestCandidate(text string, isEmail bool, prominentTokens map[string]struct{}) string {
	cleaned := stripNonOTPLabeledNumbers(stripNoiseForExtraction(text))
	purified := purifyContextText(cleaned)

	if isEmail && isStatusNotificationWithoutPrompt(purified) {
		return ""
	}

	lower := strings.ToLower(purified)

	// Locate keyword positions for proximity scoring inside the purified main body.
	var kwPositions []int
	for _, kw := range contextKeywords {
		idx := 0
		for {
			pos := strings.Index(lower[idx:], kw)
			if pos < 0 {
				break
			}
			kwPos := idx + pos
			if !keywordMatchAt(lower, kw, kwPos) {
				idx = kwPos + 1
				continue
			}
			kwPositions = append(kwPositions, kwPos)
			idx = kwPos + len(kw)
		}
	}
	if len(kwPositions) == 0 {
		return ""
	}

	requireIsolation := isEmail && (strings.Contains(cleaned, "\n") || len(cleaned) > 180)
	locs := reCandidateToken.FindAllStringSubmatchIndex(cleaned, -1)
	bestCode := ""
	bestScore := -1000

	for _, loc := range locs {
		if !hasCleanTokenBoundaries(cleaned, loc[2], loc[3]) {
			continue
		}
		if isPostalAddressLine(lineSpanAt(cleaned, loc[2], loc[3])) {
			continue
		}

		rawToken := cleaned[loc[2]:loc[3]]
		token := normalizeExtractedCode(rawToken)
		standalone := isStandaloneOnLine(cleaned, loc[2], loc[3])
		_, prominent := prominentTokens[strings.ToLower(token)]
		isolated := standalone || prominent

		if requireIsolation && !isolated {
			continue
		}
		if !isPlausibleOTP(rawToken, cleaned, false, isolated) {
			continue
		}

		minDist := 1 << 20
		for _, kp := range kwPositions {
			if kp > loc[3] {
				// A keyword appearing AFTER a detached candidate only anchors it if immediate
				// (same line or immediate next line, <= 80 bytes), never several paragraphs later
				// (e.g. a forum digest stats row above an unrelated thread title).
				d := kp - loc[3]
				if isEmail && (d > 80 || strings.Count(purified[loc[3]:kp], "\n") > 1) {
					continue
				}
				if d < minDist {
					minDist = d
				}
				continue
			}
			d := loc[2] - kp
			if d < 0 {
				d = 0
			}
			if d < minDist {
				minDist = d
			}
		}
		if minDist > 600 {
			continue
		}

		score := 100 - minDist/8
		digitsOnly := isAllDigits(token)
		switch {
		case digitsOnly && len(token) == 6:
			score += 42
		case digitsOnly && len(token) == 4:
			score += 22
		case digitsOnly && (len(token) == 5 || len(token) == 7 || len(token) == 8):
			score += 20
		case strings.Contains(token, "-"):
			score += 28
		default:
			score += 18
		}
		if standalone {
			score += 22
		}
		if prominent {
			score += 35
		}
		if isLikelyYear(token) {
			score -= 80
		}
		if score > bestScore {
			bestScore = score
			bestCode = token
		}
	}

	if bestScore < 20 {
		return ""
	}
	return bestCode
}

func stripNoiseForExtraction(text string) string {
	s := zeroWidthReplacer.Replace(text)
	s = reURL.ReplaceAllString(s, " ")
	s = reHexColor.ReplaceAllString(s, " ")
	s = reDateLike.ReplaceAllString(s, " ")
	s = reYearRange.ReplaceAllString(s, " ")
	s = reTimeLike.ReplaceAllString(s, " ")
	s = reIPv6.ReplaceAllString(s, " ")
	s = reIPv4.ReplaceAllString(s, " ")
	s = reMaskedCard.ReplaceAllString(s, " ")
	s = rePhoneCN.ReplaceAllString(s, " ")
	s = rePhoneDashed.ReplaceAllString(s, " ")
	s = rePhoneE164.ReplaceAllString(s, " ")
	return s
}

func hasOTPContext(text string) bool {
	lower := strings.ToLower(text)
	for _, kw := range contextKeywords {
		if containsKeyword(lower, kw) {
			return true
		}
	}
	return false
}

func isPlausibleOTP(rawToken string, context string, strongAnchor bool, standaloneOrProminent bool) bool {
	token := normalizeExtractedCode(rawToken)
	if len(token) < 4 || len(token) > 12 {
		return false
	}
	if reNonOTPUnit.MatchString(token) {
		return false
	}
	if !strongAnchor && reDetachedYearID.MatchString(token) {
		return false
	}
	if isLikelyYear(token) &&
		!strings.Contains(strings.ToLower(context), "code is "+token) &&
		!strings.Contains(strings.ToLower(context), "code is: "+token) &&
		!strings.Contains(context, "验证码"+token) &&
		!strings.Contains(context, "验证代码"+token) {
		return false
	}

	digits := 0
	uppers := 0
	lowers := 0
	for _, r := range token {
		switch {
		case unicode.IsDigit(r):
			digits++
		case r >= 'A' && r <= 'Z':
			uppers++
		case r >= 'a' && r <= 'z':
			lowers++
		}
	}
	// Require at least one digit so pure words are never picked up.
	if digits == 0 {
		return false
	}
	// Unhyphenated alphanumeric tokens: guard against normal words / short units (e.g. "2FA", "v2", "5min").
	if (uppers > 0 || lowers > 0) && !strings.Contains(token, "-") {
		if len(token) < 5 || len(token) > 8 {
			return false
		}
		if strongAnchor {
			// Under a strong direct anchor ("verification code: a7k9m2"), require >= 2 digits or uppercase alnum.
			if digits < 2 && lowers > 0 {
				return false
			}
		} else if standaloneOrProminent && len(token) == 6 && lowers == 0 && uppers >= 1 && digits >= 1 {
			// Standalone or visually prominent 6-char uppercase alphanumeric OTP (e.g. "5GYEPP").
			return true
		} else {
			// Detached non-isolated candidate scoring requires strict uppercase alphanumeric with >= 2 digits.
			if lowers > 0 || digits < 2 || uppers < 1 || len(token) < 6 {
				return false
			}
		}
	}
	return true
}

func isAllDigits(s string) bool {
	if s == "" {
		return false
	}
	for _, r := range s {
		if r < '0' || r > '9' {
			return false
		}
	}
	return true
}

func isLikelyYear(token string) bool {
	if len(token) != 4 || !isAllDigits(token) {
		return false
	}
	return token >= "1990" && token <= "2035"
}

func isGenericBracketActionTag(tag string) bool {
	return genericBracketActionTags[strings.ToLower(strings.TrimSpace(tag))]
}

// ExtractIssuerAndDomains derives a human-readable issuer and normalized root domain hints.
func ExtractIssuerAndDomains(in ExtractInput, body string) (string, []string) {
	hintSet := map[string]struct{}{}
	addDomain := func(d string) {
		norm := NormalizeDomain(d)
		if norm != "" {
			hintSet[norm] = struct{}{}
		}
	}

	var issuer string
	// SMS / subject bracket signature e.g. 【Cloudflare】 or [GitHub], skipping generic action tags like [需要操作]/[确认].
	if m := reSMSBracketCN.FindStringSubmatch(body); len(m) == 2 {
		cand := strings.TrimSpace(m[1])
		if cand != "" && !isGenericBracketActionTag(cand) {
			issuer = cand
		}
	} else if m := reSMSBracketEN.FindStringSubmatch(body); len(m) == 2 {
		cand := strings.TrimSpace(m[1])
		if cand != "" && !isGenericBracketActionTag(cand) {
			issuer = cand
		}
	}

	// Email sender domain
	if m := reEmailAddr.FindStringSubmatch(in.Sender); len(m) == 2 {
		root := RootDomain(m[1])
		addDomain(root)
		if issuer == "" && in.SenderName != "" {
			issuer = strings.TrimSpace(strings.Trim(in.SenderName, `"'<>`))
		}
		if issuer == "" && root != "" {
			issuer = strings.Split(root, ".")[0]
		}
	}

	// Fallback explicit hints
	for _, h := range in.FallbackHints {
		addDomain(RootDomain(h))
	}

	// If issuer looks like a known domain name or brand token, keep clean issuer.
	if issuer == "" {
		issuer = strings.TrimSpace(in.SenderName)
	}
	if issuer == "" {
		issuer = strings.TrimSpace(in.Sender)
	}

	hints := make([]string, 0, len(hintSet))
	for k := range hintSet {
		hints = append(hints, k)
	}
	return issuer, hints
}

// NormalizeDomain trims scheme/port/whitespace and lowercases host.
func NormalizeDomain(raw string) string {
	s := strings.TrimSpace(strings.ToLower(raw))
	s = strings.TrimPrefix(s, "https://")
	s = strings.TrimPrefix(s, "http://")
	if idx := strings.IndexByte(s, '/'); idx >= 0 {
		s = s[:idx]
	}
	if idx := strings.IndexByte(s, ':'); idx >= 0 {
		s = s[:idx]
	}
	s = strings.TrimPrefix(s, "www.")
	s = strings.Trim(s, ".")
	return s
}

// RootDomain strips common mail/service relay subdomains while preserving compound TLDs like edu.cn / co.uk.
func RootDomain(host string) string {
	h := NormalizeDomain(host)
	if h == "" {
		return ""
	}
	parts := strings.Split(h, ".")
	if len(parts) <= 2 {
		return h
	}
	// Strip known relay prefixes on the left while preserving at least 2 (or 3 for edu.cn/com.cn/co.uk) labels.
	minLabels := 2
	last2 := parts[len(parts)-2] + "." + parts[len(parts)-1]
	switch last2 {
	case "edu.cn", "com.cn", "org.cn", "gov.cn", "net.cn", "co.uk", "ac.uk", "co.jp", "ne.jp", "com.hk", "com.tw":
		minLabels = 3
	}
	for len(parts) > minLabels && relaySubdomains[parts[0]] {
		parts = parts[1:]
	}
	if len(parts) > minLabels {
		parts = parts[len(parts)-minLabels:]
	}
	return strings.Join(parts, ".")
}

func makeSnippet(subject, plain string) string {
	base := strings.TrimSpace(plain)
	if base == "" {
		base = strings.TrimSpace(subject)
	}
	base = reWhitespace.ReplaceAllString(strings.ReplaceAll(base, "\n", " "), " ")
	runes := []rune(base)
	if len(runes) > 160 {
		return string(runes[:160]) + "..."
	}
	return base
}

func nonEmpty(items ...string) []string {
	out := make([]string, 0, len(items))
	for _, it := range items {
		if strings.TrimSpace(it) != "" {
			out = append(out, strings.TrimSpace(it))
		}
	}
	return out
}

// ValidateClientCode checks that a client-supplied redacted OTP code is syntactically safe.
func ValidateClientCode(code string) bool {
	code = strings.TrimSpace(code)
	if len(code) < 3 || len(code) > 16 {
		return false
	}
	hasAlnum := false
	for _, r := range code {
		if (r >= '0' && r <= '9') || (r >= 'A' && r <= 'Z') || (r >= 'a' && r <= 'z') {
			hasAlnum = true
			continue
		}
		if r == '-' || r == ' ' {
			continue
		}
		return false
	}
	return hasAlnum
}
