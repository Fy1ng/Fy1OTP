package otp

import (
	"html"
	"regexp"
	"strings"
	"unicode"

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
	// - hyphenated alnum (A3B-9K2, ABCD-1234)
	// - space-separated digit groups (482 910, 1234 5678, 4 8 2 9 1 0)
	// - plain 4..8 digits (482910)
	// - 5..8 char mixed alphanumeric OTPs (filtered by isPlausibleOTP)
	directCodeGroup = `([A-Za-z]{1,2}-[0-9]{4,8}|[A-Za-z0-9]{3,4}-[A-Za-z0-9]{3,4}|[0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9](?:[ \t]+[0-9]){3,7}|[0-9]{4,8}|[A-Za-z0-9]{5,8})`
)

var (
	reWhitespace = regexp.MustCompile(`[ \t\r\f\v]+`)
	reMultiNL    = regexp.MustCompile(`\n{2,}`)
	reOpacityCSS = regexp.MustCompile(`(?i)(?:^|;)\s*opacity\s*:\s*([^;]+)`)
	reDisplayCSS = regexp.MustCompile(`(?i)(?:^|;)\s*display\s*:\s*none(?:\s|!|;|$)`)
	reVisCSS     = regexp.MustCompile(`(?i)(?:^|;)\s*visibility\s*:\s*hidden(?:\s|!|;|$)`)

	reSMSBracketCN = regexp.MustCompile(`【([^】]{1,24})】`)
	reSMSBracketEN = regexp.MustCompile(`^\s*\[([^\]]{1,24})\]`)

	// Unambiguous high-confidence OTP patterns (eligible for automatic mark-read).
	// Supports Simplified/Traditional Chinese, English, Japanese, and multi-connector punctuation (e.g. "is:", "为：", ":\n\n").
	reStrongDirectPatterns = []*regexp.Regexp{
		regexp.MustCompile(`(?i)(?:验证码|校验码|动态码|安全码|确认码|登录码|注册码|动态密码|一次性密码|一次性代码|验证代码|安全代码|确认代码|登录代码|注册代码|动态代码|认证码|认证代码|身份验证码|双重验证码|短信码|口令|驗證碼|校驗碼|動態碼|安全碼|確認碼|登入碼|註冊碼|動態密碼|一次性密碼|驗證代碼|安全代碼|確認代碼|認證碼|確認用コード|確認コード|認証コード|セキュリティコード|ワンタイムパスコード|ワンタイムコード)\s*(?:(?:为|是|為)\s*)?(?:[:：=]\s*)?[「【\["'（(]?\s*` + directCodeGroup + `\b`),
		regexp.MustCompile(`(?i)\b(?:verification|verify|security|login|log[- ]?in|sign[- ]?in|signin|confirmation|confirm|authentication|auth|one[- ]?time|onetime|access|account|identity|temporary|temp|single[- ]?use|email|sms|two[- ]?factor|two[- ]?step|2[- ]?step|mfa)\s+(?:code|pin|password|passcode|token|number)\s*(?:is\b\s*)?(?:[:：=]\s*)?[「【\["'(]?\s*` + directCodeGroup + `\b`),
		regexp.MustCompile(`(?i)\b(?:2fa|otp|passcode)\s*(?:code|pin|password|token)?\s*(?:is\b\s*)?(?:[:：=]\s*)?[「【\["'(]?\s*` + directCodeGroup + `\b`),
		regexp.MustCompile(`(?i)\b([A-Za-z]{1,2}-[0-9]{4,8}|[0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9]{4,8})\s*(?:is your|is the)\s*(?:[a-z0-9-]+\s+){0,4}(?:(?:verification|security|login|log[- ]?in|sign[- ]?in|signin|confirmation|authentication|auth|one[- ]?time|onetime|access|identity|temporary|single[- ]?use)\s+(?:code|pin|password|passcode|token)|otp(?:\s+code)?|passcode)\b`),
		regexp.MustCompile(`([A-Za-z]{1,2}-[0-9]{4,8}|[0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9]{4,8})\s*(?:是|为|為)(?:您|你)?(?:的)?(?:[^\n。，,.]{0,16}?)(?:验证码|校验码|动态码|安全码|确认码|登录码|注册码|动态密码|一次性密码|验证代码|安全代码|一次性代码|确认代码|登录代码|認證碼|驗證碼|驗證代碼)`),
	}

	// Generic display-only patterns (may match non-OTP codes like promo/ZIP/boarding pass/order confirmation/locker PIN; never auto-mark-read alone).
	reGenericDirectPatterns = []*regexp.Regexp{
		regexp.MustCompile(`(?i)\b(?:code|pin|pass|confirmation)\s*(?:is\b\s*)?(?:[:：=]\s*|\s+is\s+)([0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9]{4,8})\b`),
		regexp.MustCompile(`(?i)\b([0-9]{4,8})\s*(?:is your|is the)\s*(?:[a-z0-9-]+\s+){0,3}code\b`),
		regexp.MustCompile(`(?:代码|代碼|コード)\s*(?:(?:为|是|為)\s*)?(?:[:：=]\s*)[「【\["'（(]?\s*([0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9]{4,8})\b`),
	}

	// Candidate tokens for proximity scoring when code is detached from keyword (e.g. standalone styled card in HTML emails).
	reCandidateToken = regexp.MustCompile(`\b([A-Z]{1,2}-[0-9]{4,8}|[A-Z0-9]{3,4}-[A-Z0-9]{3,4}|[0-9]{3,4}[ \t]+[0-9]{3,4}|[0-9](?:[ \t]+[0-9]){3,7}|[0-9]{4,8}|[A-Z0-9]{6,8})\b`)
	reNonOTPUnit     = regexp.MustCompile(`(?i)^\d+(?:min|mins|minute|minutes|sec|secs|second|seconds|hr|hrs|hour|hours|h|m|s|d|day|days|st|nd|rd|th|px|em|rem|pt|mb|kb|gb|tb|usd|cny|rmb|eur|gbp|jpy|inr|hkd|twd|fa|ds|g|k|w|x)$`)
	reURL            = regexp.MustCompile(`https?://[^\s<>"]+`)
	reEmailAddr      = regexp.MustCompile(`[a-zA-Z0-9._%+-]+@([a-zA-Z0-9.-]+\.[a-zA-Z]{2,})`)
	reHexColor       = regexp.MustCompile(`(?i)#[0-9a-f]{3,8}\b`)
	reDateLike       = regexp.MustCompile(`\b(?:19|20)\d{2}[-/.]\d{1,2}[-/.]\d{1,2}\b`)
	reTimeLike       = regexp.MustCompile(`\b\d{1,2}:\d{2}(?::\d{2})?\b`)
	rePhoneCN        = regexp.MustCompile(`\b1[3-9]\d{9}\b`)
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
	"验证码", "校验码", "动态码", "安全码", "确认码", "登录码", "注册码", "一次性密码", "动态密码", "短信码",
	"验证代码", "安全代码", "确认代码", "登录代码", "注册代码", "动态代码", "一次性代码", "认证码", "认证代码",
	"身份验证码", "双重验证码", "登录验证", "身份验证", "安全验证", "邮箱验证", "手机验证",
	"输入此代码", "输入以下代码", "使用此代码", "使用以下代码", "验证您的", "确认您的",
	// Traditional Chinese
	"驗證碼", "校驗碼", "動態碼", "安全碼", "確認碼", "登入碼", "註冊碼", "一次性密碼", "動態密碼",
	"驗證代碼", "安全代碼", "確認代碼", "一次性代碼", "認證碼", "身份驗證", "雙重驗證", "驗證您的",
	// Japanese
	"確認用コード", "確認コード", "認証コード", "セキュリティコード", "ワンタイムパスコード", "ワンタイムコード",
	// English
	"verification", "verify", "security code", "security pin", "passcode", "one-time", "onetime", "otp", "2fa",
	"login code", "log in code", "log-in code", "sign-in code", "sign in code", "signin code",
	"confirmation code", "authentication code", "auth code", "access code", "temporary code", "single-use code",
	"confirm your", "verify your", "your code", "enter this code", "enter the code", "use code", "use this code",
	"complete your sign", "to sign in", "two-step verification", "2-step verification", "two-factor",
}

// strongOTPKeywords identify authentic login/account-verification OTP messages for safe auto-mark-read.
var strongOTPKeywords = []string{
	// Simplified Chinese
	"验证码", "校验码", "动态码", "安全码", "确认码", "登录码", "注册码", "一次性密码", "动态密码", "短信码",
	"验证代码", "安全代码", "确认代码", "登录代码", "注册代码", "动态代码", "一次性代码", "认证码", "认证代码",
	"身份验证码", "双重验证码", "身份认证", "身份验证", "二次验证", "登录验证", "安全验证", "邮箱验证", "手机验证",
	// Traditional Chinese
	"驗證碼", "校驗碼", "動態碼", "安全碼", "確認碼", "登入碼", "註冊碼", "一次性密碼", "動態密碼",
	"驗證代碼", "安全代碼", "確認代碼", "一次性代碼", "認證碼", "身份驗證", "雙重驗證",
	// Japanese
	"確認用コード", "確認コード", "認証コード", "セキュリティコード", "ワンタイムパスコード", "ワンタイムコード",
	// English
	"verification code", "verify your", "security code", "security pin", "passcode",
	"one-time code", "one-time password", "one-time passcode", "one-time pin", "one-time token",
	"onetime code", "onetime password", "onetime passcode", "onetime pin",
	"2fa", "two-factor", "two-step verification", "2-step verification",
	"login code", "log-in code", "log in code", "sign-in code", "sign in code", "signin code",
	"confirmation code", "authentication code", "auth code", "access code", "temporary code", "single-use code",
	"confirm your email", "confirm your identity", "otp",
}

// nonOTPDisqualifiers catch promo, coupon, order, shipping, boarding, ZIP, and parcel pickup notices so auto-mark-read never touches them.
var nonOTPDisqualifiers = []string{
	"discount code", "promo code", "coupon code", "voucher code", "referral code", "gift code", "redeem code",
	"order code", "order number", "order confirmation", "booking confirmation", "reservation confirmation", "flight confirmation",
	"tracking number", "tracking pin", "pickup code", "locker pin", "delivery pin",
	"boarding pass", "zip code", "postal code", "area code",
	"优惠码", "折扣码", "兑换码", "礼品码", "取件码", "提货码", "快递单号", "运单号", "订单号", "促销", "满减", "邮编", "登机牌",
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

// CleanHTML converts HTML email markup to readable plain text via the W3C HTML5 parser,
// safely dropping scripts, styles, and genuinely hidden elements (without void-tag swallow bugs),
// preserving cell/inline boundaries and stripping zero-width layout characters.
func CleanHTML(raw string) string {
	if raw == "" {
		return ""
	}
	doc, err := xhtml.Parse(strings.NewReader(raw))
	if err != nil {
		// Rare fallback if parser fails: still strip zero-width chars and decode entities.
		s := zeroWidthReplacer.Replace(html.UnescapeString(raw))
		return strings.TrimSpace(reWhitespace.ReplaceAllString(s, " "))
	}

	var buf strings.Builder
	buf.Grow(min(len(raw), 16*1024))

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
			if htmlBlockTags[tag] {
				writeNewlineIfNeeded()
			} else if htmlCellTags[tag] {
				writeSpaceIfNeeded()
			} else {
				// Inline elements (<span>, <b>, <strong>): keep word/digit separation safe
				// (e.g. "is<span>739104</span>" -> "is 739104", "<span>4</span><span>8</span>" -> "4 8").
				writeSpaceIfNeeded()
			}
			for child := n.FirstChild; child != nil; child = child.NextSibling {
				walk(child)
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
	return strings.TrimSpace(s)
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
	cleanedHTML := ""
	if in.HTMLBody != "" {
		cleanedHTML = CleanHTML(in.HTMLBody)
	}
	allRepresentations := strings.Join(nonEmpty(subject, plain, cleanedHTML), "\n")

	if res := extractFromBody(in, plain, allRepresentations); res.Found {
		return res
	}
	if cleanedHTML != "" && cleanedHTML != plain {
		if res := extractFromBody(in, cleanedHTML, allRepresentations); res.Found {
			return res
		}
	}
	return ExtractResult{}
}

func extractFromBody(in ExtractInput, plain, allRepresentations string) ExtractResult {
	combined := strings.TrimSpace(strings.Join(nonEmpty(in.Subject, plain), "\n"))
	if combined == "" {
		return ExtractResult{}
	}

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
		if code, strong := matchDirect(in.Subject); code != "" {
			return ExtractResult{
				Code:             code,
				Issuer:           issuer,
				DomainHints:      hints,
				Snippet:          makeSnippet(in.Subject, plain),
				TTLSeconds:       resolveTTL(),
				Found:            true,
				AutoMarkEligible: isAutoMarkEligible(allRepresentations, in.Subject, code, strong),
			}
		}
	}

	// 2. Check full text with direct keyword-anchored patterns.
	if code, strong := matchDirect(combined); code != "" {
		return ExtractResult{
			Code:             code,
			Issuer:           issuer,
			DomainHints:      hints,
			Snippet:          makeSnippet(in.Subject, plain),
			TTLSeconds:       resolveTTL(),
			Found:            true,
			AutoMarkEligible: isAutoMarkEligible(allRepresentations, combined, code, strong),
		}
	}

	// 3. Fallback: context-scored candidate search (requires OTP context cues).
	if !hasOTPContext(combined) {
		return ExtractResult{}
	}
	if code := scoreBestCandidate(combined); code != "" {
		return ExtractResult{
			Code:             code,
			Issuer:           issuer,
			DomainHints:      hints,
			Snippet:          makeSnippet(in.Subject, plain),
			TTLSeconds:       resolveTTL(),
			Found:            true,
			AutoMarkEligible: isAutoMarkEligible(allRepresentations, combined, code, false),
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

func matchDirect(text string) (string, bool) {
	sanitized := stripNoiseForExtraction(text)
	for _, re := range reStrongDirectPatterns {
		matches := re.FindAllStringSubmatch(sanitized, -1)
		for _, m := range matches {
			if len(m) >= 2 && isPlausibleOTP(m[1], sanitized, true) {
				return normalizeExtractedCode(m[1]), true
			}
		}
	}
	for _, re := range reGenericDirectPatterns {
		matches := re.FindAllStringSubmatch(sanitized, -1)
		for _, m := range matches {
			if len(m) >= 2 && isPlausibleOTP(m[1], sanitized, false) {
				return normalizeExtractedCode(m[1]), false
			}
		}
	}
	return "", false
}

func isAutoMarkEligible(allRepresentations, matchedText, code string, strongDirectMatch bool) bool {
	if hasNonOTPDisqualifier(allRepresentations) {
		return false
	}
	if strongDirectMatch {
		return true
	}
	// Require a strong OTP keyword directly near the extracted candidate code (<= 160 bytes)
	// so unrelated footer notices ("Enable 2FA...") cannot elevate a non-OTP number.
	return hasStrongOTPKeywordNearCode(matchedText, code, 160)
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
	// If code was normalized from a spaced form ("482 910" or "4 8 2 9 1 0"), also locate its raw candidate match.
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
				d := cp - kwPos
				if d < 0 {
					d = -d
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
	return false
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

func scoreBestCandidate(text string) string {
	sanitized := stripNoiseForExtraction(text)
	lower := strings.ToLower(sanitized)

	// Locate keyword positions for proximity scoring.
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

	locs := reCandidateToken.FindAllStringSubmatchIndex(sanitized, -1)
	bestCode := ""
	bestScore := -1000

	for _, loc := range locs {
		rawToken := sanitized[loc[2]:loc[3]]
		if !isPlausibleOTP(rawToken, sanitized, false) {
			continue
		}
		// Reject tokens preceded immediately by currency or # or part of phone/order IDs.
		if loc[2] > 0 {
			prev := sanitized[loc[2]-1]
			if prev == '$' || prev == '#' || prev == '+' || prev == '/' || prev == '.' {
				continue
			}
		}
		if loc[2] >= 3 {
			prev3 := sanitized[loc[2]-3 : loc[2]]
			if strings.Contains(prev3, "¥") || strings.Contains(prev3, "￥") || strings.Contains(prev3, "€") {
				continue
			}
		}

		minDist := 1 << 20
		for _, kp := range kwPositions {
			d := loc[2] - kp
			if d < 0 {
				d = -d
			}
			if d < minDist {
				minDist = d
			}
		}
		if minDist > 600 {
			continue
		}

		token := normalizeExtractedCode(rawToken)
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
			// Uppercase mixed alphanumeric (e.g. A7K9M2)
			score += 18
		}
		if isStandaloneOnLine(sanitized, loc[2], loc[3]) {
			score += 18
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
	s = reTimeLike.ReplaceAllString(s, " ")
	s = rePhoneCN.ReplaceAllString(s, " ")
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

func isPlausibleOTP(rawToken string, context string, strongAnchor bool) bool {
	token := normalizeExtractedCode(rawToken)
	if len(token) < 4 || len(token) > 12 {
		return false
	}
	if reNonOTPUnit.MatchString(token) {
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
		} else {
			// Detached candidate scoring requires strict uppercase alphanumeric with >= 2 digits and >= 1 uppercase letter.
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
	// SMS bracket signature e.g. 【Cloudflare】 or [GitHub]
	if m := reSMSBracketCN.FindStringSubmatch(body); len(m) == 2 {
		issuer = strings.TrimSpace(m[1])
	} else if m := reSMSBracketEN.FindStringSubmatch(body); len(m) == 2 {
		issuer = strings.TrimSpace(m[1])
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
