package otp

import (
	"html"
	"regexp"
	"strings"
	"unicode"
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
	Code        string
	Issuer      string
	DomainHints []string
	Snippet     string
	Found       bool
}

var (
	reStyleScript = regexp.MustCompile(`(?is)<(style|script|head|noscript)[^>]*>.*?</(style|script|head|noscript)>`)
	reHTMLComment = regexp.MustCompile(`(?s)<!--.*?-->`)
	reHTMLHidden  = regexp.MustCompile(`(?is)<[^>]+style\s*=\s*["'][^"']*(?:display\s*:\s*none|visibility\s*:\s*hidden|opacity\s*:\s*0(?:\D|$))[^"']*["'][^>]*>.*?</[^>]+>`)
	reHTMLBreak   = regexp.MustCompile(`(?i)</?(?:br|p|div|tr|li|h[1-6]|td|th)[^>]*>`)
	reHTMLTag     = regexp.MustCompile(`(?s)<[^>]+>`)
	reWhitespace  = regexp.MustCompile(`[ \t\r\f\v]+`)
	reMultiNL     = regexp.MustCompile(`\n{2,}`)

	reSMSBracketCN = regexp.MustCompile(`【([^】]{1,24})】`)
	reSMSBracketEN = regexp.MustCompile(`^\s*\[([^\]]{1,24})\]`)

	// Explicit high-confidence patterns: keyword closely followed/preceded by code.
	reDirectPatterns = []*regexp.Regexp{
		regexp.MustCompile(`(?i)(?:验证码|校验码|动态码|安全码|确认码|登录码|注册码|动态密码|一次性密码|口令)\s*(?:为|是|：|:|為)?\s*[「【\["']?\s*([A-Za-z0-9]{1,2}-[0-9]{4,6}|[0-9]{4,8}|[A-Z0-9]{3,4}-[A-Z0-9]{3,4})\b`),
		regexp.MustCompile(`(?i)(?:verification|security|login|sign[- ]?in|confirmation|authentication|one[- ]?time|2fa|otp|pass)\s*(?:code|pin|password|token)?\s*(?:is|:|：|=)?\s*[「【\["']?\s*([A-Z]-[0-9]{4,8}|[0-9]{4,8}|[A-Z0-9]{3,4}-[A-Z0-9]{3,4})\b`),
		regexp.MustCompile(`(?i)\b([0-9]{4,8})\s*(?:is your|is the)\s*(?:[a-z0-9-]+\s+){0,3}(?:verification|security|login|confirmation|one[- ]?time|otp|passcode|code)`),
		regexp.MustCompile(`(?i)(?:code|pin|otp)\s*(?:is|:|：)\s*([0-9]{4,8})\b`),
	}

	reCandidateToken = regexp.MustCompile(`\b([A-Z]-[0-9]{5,6}|[0-9]{4,8}|[A-Z0-9]{3}-[A-Z0-9]{3}|[A-Z0-9]{4}-[A-Z0-9]{4})\b`)
	reURL            = regexp.MustCompile(`https?://[^\s<>"]+`)
	reEmailAddr      = regexp.MustCompile(`[a-zA-Z0-9._%+-]+@([a-zA-Z0-9.-]+\.[a-zA-Z]{2,})`)
	reHexColor       = regexp.MustCompile(`(?i)#[0-9a-f]{3,8}\b`)
	reDateLike       = regexp.MustCompile(`\b(?:19|20)\d{2}[-/.]\d{1,2}[-/.]\d{1,2}\b`)
	reTimeLike       = regexp.MustCompile(`\b\d{1,2}:\d{2}(?::\d{2})?\b`)
	rePhoneCN        = regexp.MustCompile(`\b1[3-9]\d{9}\b`)
)

var contextKeywords = []string{
	"验证码", "校验码", "动态码", "安全码", "确认码", "登录码", "注册码", "一次性密码", "动态密码", "短信码",
	"verification", "verify", "security code", "passcode", "one-time", "onetime", "otp", "2fa",
	"login code", "sign-in code", "sign in code", "confirmation code", "authentication code",
	"confirm your", "your code", "enter this code", "use code", "auth code",
}

var relaySubdomains = map[string]bool{
	"mail": true, "email": true, "noreply": true, "no-reply": true, "notify": true,
	"notification": true, "notifications": true, "account": true, "accounts": true,
	"auth": true, "login": true, "id": true, "sso": true, "em": true, "e": true,
	"m": true, "mg": true, "mailer": true, "msg": true, "news": true, "info": true,
	"support": true, "service": true, "alert": true, "alerts": true, "security": true,
	"send": true, "bounce": true, "post": true, "smtp": true, "transactional": true,
}

// CleanHTML converts HTML email markup to readable plain text while stripping scripts,
// styles, hidden elements, and decoding HTML entities.
func CleanHTML(raw string) string {
	if raw == "" {
		return ""
	}
	s := reStyleScript.ReplaceAllString(raw, " ")
	s = reHTMLComment.ReplaceAllString(s, " ")
	s = reHTMLHidden.ReplaceAllString(s, " ")
	s = reHTMLBreak.ReplaceAllString(s, "\n")
	s = reHTMLTag.ReplaceAllString(s, " ")
	s = html.UnescapeString(s)
	s = strings.ReplaceAll(s, "\u00a0", " ")
	s = reWhitespace.ReplaceAllString(s, " ")
	s = reMultiNL.ReplaceAllString(s, "\n")
	return strings.TrimSpace(s)
}

// Extract finds the highest-confidence OTP code, issuer, and domain hints.
// If plain text body yields no OTP and HTMLBody is present (e.g. multipart emails whose
// text/plain part only says "View in HTML"), falls back to CleanHTML(HTMLBody).
func Extract(in ExtractInput) ExtractResult {
	plain := strings.TrimSpace(in.TextBody)
	if res := extractFromBody(in, plain); res.Found {
		return res
	}
	if in.HTMLBody != "" {
		cleaned := CleanHTML(in.HTMLBody)
		if cleaned != "" && cleaned != plain {
			if res := extractFromBody(in, cleaned); res.Found {
				return res
			}
		}
	}
	return ExtractResult{}
}

func extractFromBody(in ExtractInput, plain string) ExtractResult {
	combined := strings.TrimSpace(strings.Join(nonEmpty(in.Subject, plain), "\n"))
	if combined == "" {
		return ExtractResult{}
	}

	issuer, hints := ExtractIssuerAndDomains(in, combined)

	// 1. Check subject first if it contains a clear direct match.
	if in.Subject != "" {
		if code := matchDirect(in.Subject); code != "" {
			return ExtractResult{
				Code:        code,
				Issuer:      issuer,
				DomainHints: hints,
				Snippet:     makeSnippet(in.Subject, plain),
				Found:       true,
			}
		}
	}

	// 2. Check full text with direct keyword-anchored patterns.
	if code := matchDirect(combined); code != "" {
		return ExtractResult{
			Code:        code,
			Issuer:      issuer,
			DomainHints: hints,
			Snippet:     makeSnippet(in.Subject, plain),
			Found:       true,
		}
	}

	// 3. Fallback: context-scored candidate search (requires OTP context cues).
	if !hasOTPContext(combined) {
		return ExtractResult{}
	}
	if code := scoreBestCandidate(combined); code != "" {
		return ExtractResult{
			Code:        code,
			Issuer:      issuer,
			DomainHints: hints,
			Snippet:     makeSnippet(in.Subject, plain),
			Found:       true,
		}
	}

	return ExtractResult{}
}

func matchDirect(text string) string {
	sanitized := stripNoiseForExtraction(text)
	for _, re := range reDirectPatterns {
		matches := re.FindAllStringSubmatch(sanitized, -1)
		for _, m := range matches {
			if len(m) >= 2 && isPlausibleOTP(m[1], sanitized) {
				return m[1]
			}
		}
	}
	return ""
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
			kwPositions = append(kwPositions, idx+pos)
			idx += pos + len(kw)
		}
	}
	if len(kwPositions) == 0 {
		return ""
	}

	locs := reCandidateToken.FindAllStringSubmatchIndex(sanitized, -1)
	bestCode := ""
	bestScore := -1000

	for _, loc := range locs {
		token := sanitized[loc[2]:loc[3]]
		if !isPlausibleOTP(token, sanitized) {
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
		if minDist > 260 {
			continue
		}

		score := 100 - minDist/3
		digitsOnly := isAllDigits(token)
		switch {
		case digitsOnly && len(token) == 6:
			score += 40
		case digitsOnly && len(token) == 4:
			score += 20
		case digitsOnly && (len(token) == 5 || len(token) == 7 || len(token) == 8):
			score += 18
		case strings.Contains(token, "-"):
			score += 28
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
	s := reURL.ReplaceAllString(text, " ")
	s = reHexColor.ReplaceAllString(s, " ")
	s = reDateLike.ReplaceAllString(s, " ")
	s = reTimeLike.ReplaceAllString(s, " ")
	s = rePhoneCN.ReplaceAllString(s, " ")
	return s
}

func hasOTPContext(text string) bool {
	lower := strings.ToLower(text)
	for _, kw := range contextKeywords {
		if strings.Contains(lower, kw) {
			return true
		}
	}
	return false
}

func isPlausibleOTP(token string, context string) bool {
	token = strings.TrimSpace(token)
	if len(token) < 4 || len(token) > 12 {
		return false
	}
	if isLikelyYear(token) && !strings.Contains(strings.ToLower(context), "code is "+token) && !strings.Contains(context, "验证码"+token) {
		return false
	}
	// Require at least one digit so pure words aren't picked up.
	hasDigit := false
	for _, r := range token {
		if unicode.IsDigit(r) {
			hasDigit = true
			break
		}
	}
	return hasDigit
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
