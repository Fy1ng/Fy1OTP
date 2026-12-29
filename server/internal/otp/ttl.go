package otp

import (
	"regexp"
	"strconv"
	"strings"
)

const (
	// MinParsedTTLSeconds rejects sub-30s cooldown/redirect noise (returns 0 -> falls back to default TTL).
	MinParsedTTLSeconds = 30
	// MaxParsedTTLSeconds is an anti-misparse sanity ceiling (24 hours) for explicitly parsed OTP validities.
	MaxParsedTTLSeconds = 86400
)

var (
	reTTLClauseSplit = regexp.MustCompile(`[。！？!?；;，,\r\n]+`)

	// Non-validity context words inside the same clause that indicate rate limits, resend cooldowns,
	// customer-support call windows, redirects, or membership/trial durations rather than OTP expiry.
	ttlDisqualifiers = []string{
		"最多", "上限", "次数", "次數", "限发", "限發", "限制",
		"重发", "重發", "重新获取", "重新獲取", "重新发送", "重新發送", "再次获取", "再次獲取",
		"客服", "致电", "致電", "拨打", "撥打", "冻结", "凍結", "挂失", "掛失",
		"会员", "會員", "体验", "體驗", "跳转", "跳轉",
		"resend", "re-send", "request another", "request a new", "requesting another", "requesting a new",
		"try again", "wait ", "maximum", "at most", "contact support", "call us", "freeze",
		"redirect", "membership", "trial",
	}

	// Compound duration: "1小时30分钟" / "1小时30分" / "1 hour 30 minutes" / "1 hour and 30 mins"
	reTTLCompoundCN = regexp.MustCompile(`(\d{1,2}|[一二两兩三四五六七八九十]+)\s*(?:个|個)?\s*(?:小时|小時|時|時間|hr|hrs|hour|hours)\s*(?:零|又)?\s*(\d{1,2}|[一二两兩三四五六七八九十]+)\s*(?:分钟|分鐘|分|min|mins|minute|minutes)`)
	reTTLCompoundEN = regexp.MustCompile(`(?i)\b(\d{1,2}|an|a|one|two|three)\s*(?:hours?|hrs?)\s*(?:and\s+)?(\d{1,2})\s*(?:minutes?|mins?)\b`)

	// CN / TW / JA strong validity-anchored patterns (suffix or prefix anchor).
	reTTLHalfHourCN = regexp.MustCompile(`(?:(?:有效期|有效时间|有效時間|有效期限|有効期限)\s*(?:(?:为|是|為|は)\s*)?(?:[:：]\s*)?半\s*(?:个|個)?\s*(?:小时|小時|時間)|半\s*(?:个|個)?\s*(?:小时|小時|時間)\s*(?:内|內|以内|以內|間)?\s*(?:有效|输入|輸入|使用|验证|驗證|完成|失效|过期|過期|有効|入力))`)

	reTTLPrefixCN = regexp.MustCompile(`(?:有效期|有效时间|有效時間|有效期限|有効期限)\s*(?:(?:为|是|為|は)\s*)?(?:[:：]\s*)?(\d{1,5}|[一二两兩三四五六七八九十]+)\s*(?:个|個)?\s*(小时|小時|時間|分钟|分鐘|分間|分|秒钟|秒鐘|秒)`)
	reTTLSuffixCN = regexp.MustCompile(`(\d{1,5}|[一二两兩三四五六七八九十]+)\s*(?:个|個)?\s*(小时|小時|時間|分钟|分鐘|分間|分|秒钟|秒鐘|秒)\s*(?:(?:内|內|以内|以內|間)\s*(?:有效|输入|輸入|使用|验证|驗證|完成|有効|入力)|(?:后|後)\s*(?:失效|过期|過期)|有效|有効)`)

	// English strong validity-anchored patterns.
	reTTLHalfHourEN = regexp.MustCompile(`(?i)\b(?:valid(?:\s+only)?\s+for|expires?\s+(?:in|after)|good\s+for|active\s+for|usable\s+for|within(?:\s+the\s+next)?)\s+(?:about\s+|approximately\s+)?half\s+(?:an\s+)?hour\b`)
	reTTLPrefixEN   = regexp.MustCompile(`(?i)\b(?:valid(?:\s+only)?\s+for|expires?\s+(?:in|after)|good\s+for|active\s+for|usable\s+for|within(?:\s+the\s+next)?)\s+(?:up\s+to\s+|about\s+|approximately\s+)?(\d{1,5}|an|a|one|two|three|five|ten|fifteen|twenty|thirty)\s*(hours?|hrs?|minutes?|mins?|seconds?|secs?)\b`)
	reTTLSuffixEN   = regexp.MustCompile(`(?i)\b(\d{1,5}|an|a|one|two|three|five|ten|fifteen|twenty|thirty)\s*(hours?|hrs?|minutes?|mins?|seconds?|secs?)\s+(?:validity|before\s+(?:it\s+|this\s+code\s+)?expir(?:es|ing))\b`)

	// Strong anchor check required when matching compound hour+minute durations.
	reTTLHasValidityAnchor = regexp.MustCompile(`(?i)(?:有效期|有效时间|有效時間|有效期限|有効期限|内有效|內有效|内输入|內輸入|内使用|內使用|内验证|內驗證|内完成|內完成|后失效|後失效|后过期|後過期|分間有効|時間有効|以内有効|valid(?:\s+only)?\s+for|expires?\s+(?:in|after)|good\s+for|active\s+for|usable\s+for|within(?:\s+the\s+next)?|validity|before\s+(?:it\s+|this\s+code\s+)?expir)`)
)

// ClampParsedTTL validates an explicitly parsed per-OTP validity duration.
// Sub-30s values are rejected (returns 0, false -> caller falls back to default TTL)
// so cooldown/redirect noise can never shorten an OTP's lifetime prematurely.
// Values above 24 hours are clamped to 86400s as an anti-misparse sanity guard.
func ClampParsedTTL(sec int) (int, bool) {
	if sec < MinParsedTTLSeconds {
		return 0, false
	}
	if sec > MaxParsedTTLSeconds {
		return MaxParsedTTLSeconds, true
	}
	return sec, true
}

// ExtractTTLSeconds parses an explicit OTP validity duration from SMS or email text.
// Returns 0 when no unambiguous validity duration is stated (or when parsed < 30s).
// Intentionally ignores day/week/month/year units and excludes rate-limit/resend/support clauses.
func ExtractTTLSeconds(text string) int {
	clean := normalizeTTLText(text)
	if clean == "" {
		return 0
	}

	clauses := reTTLClauseSplit.Split(clean, -1)
	for _, rawClause := range clauses {
		clause := strings.TrimSpace(rawClause)
		if clause == "" {
			continue
		}
		if hasTTLDisqualifier(clause) {
			continue
		}
		if sec := parseTTLFromClause(clause); sec > 0 {
			if clamped, ok := ClampParsedTTL(sec); ok {
				return clamped
			}
		}
	}
	return 0
}

func normalizeTTLText(text string) string {
	s := zeroWidthReplacer.Replace(text)
	if s == "" {
		return ""
	}
	var b strings.Builder
	b.Grow(len(s))
	for _, r := range s {
		if r >= '０' && r <= '９' {
			b.WriteRune('0' + (r - '０'))
		} else {
			b.WriteRune(r)
		}
	}
	return strings.TrimSpace(b.String())
}

func hasTTLDisqualifier(clause string) bool {
	lower := strings.ToLower(clause)
	for _, dq := range ttlDisqualifiers {
		if containsKeyword(lower, dq) {
			return true
		}
	}
	return false
}

func parseTTLFromClause(clause string) int {
	// 1. Compound "X小时Y分钟" / "X hour(s) Y minute(s)" (requires explicit validity anchor in same clause).
	if reTTLHasValidityAnchor.MatchString(clause) {
		if m := reTTLCompoundCN.FindStringSubmatch(clause); len(m) == 3 {
			h := parseNumberToken(m[1])
			mins := parseNumberToken(m[2])
			if h > 0 && mins >= 0 && mins < 60 {
				return h*3600 + mins*60
			}
		}
		if m := reTTLCompoundEN.FindStringSubmatch(clause); len(m) == 3 {
			h := parseNumberToken(m[1])
			mins := parseNumberToken(m[2])
			if h > 0 && mins >= 0 && mins < 60 {
				return h*3600 + mins*60
			}
		}
	}

	// 2. Half-hour expressions ("半小时内有效" / "有效期半小时" / "valid for half an hour").
	if reTTLHalfHourCN.MatchString(clause) || reTTLHalfHourEN.MatchString(clause) {
		return 1800
	}

	// 3. CN/TW/JA prefix & suffix validity anchors.
	if m := reTTLPrefixCN.FindStringSubmatch(clause); len(m) == 3 {
		if sec := durationToSeconds(parseNumberToken(m[1]), m[2]); sec >= MinParsedTTLSeconds {
			return sec
		}
	}
	if m := reTTLSuffixCN.FindStringSubmatch(clause); len(m) == 3 {
		if sec := durationToSeconds(parseNumberToken(m[1]), m[2]); sec >= MinParsedTTLSeconds {
			return sec
		}
	}

	// 4. English prefix & suffix validity anchors.
	if m := reTTLPrefixEN.FindStringSubmatch(clause); len(m) == 3 {
		if sec := durationToSeconds(parseNumberToken(m[1]), m[2]); sec >= MinParsedTTLSeconds {
			return sec
		}
	}
	if m := reTTLSuffixEN.FindStringSubmatch(clause); len(m) == 3 {
		if sec := durationToSeconds(parseNumberToken(m[1]), m[2]); sec >= MinParsedTTLSeconds {
			return sec
		}
	}

	return 0
}

func durationToSeconds(value int, rawUnit string) int {
	if value <= 0 {
		return 0
	}
	u := strings.ToLower(strings.TrimSpace(rawUnit))
	switch {
	case strings.HasPrefix(u, "小时") || strings.HasPrefix(u, "小時") || strings.HasPrefix(u, "時間") ||
		strings.HasPrefix(u, "hour") || strings.HasPrefix(u, "hr"):
		if value > 72 {
			return MaxParsedTTLSeconds + 1 // clamped by ClampParsedTTL
		}
		return value * 3600
	case strings.HasPrefix(u, "分") || strings.HasPrefix(u, "min"):
		if value > 2880 {
			return MaxParsedTTLSeconds + 1
		}
		return value * 60
	case strings.HasPrefix(u, "秒") || strings.HasPrefix(u, "sec"):
		return value
	default:
		return 0
	}
}

func parseNumberToken(raw string) int {
	s := strings.ToLower(strings.TrimSpace(raw))
	if s == "" {
		return 0
	}
	if n, err := strconv.Atoi(s); err == nil {
		return n
	}
	switch s {
	case "a", "an", "one":
		return 1
	case "two":
		return 2
	case "three":
		return 3
	case "five":
		return 5
	case "ten":
		return 10
	case "fifteen":
		return 15
	case "twenty":
		return 20
	case "thirty":
		return 30
	}
	return parseSimpleChineseInt(s)
}

func parseSimpleChineseInt(s string) int {
	digits := map[rune]int{
		'一': 1, '二': 2, '两': 2, '兩': 2, '三': 3, '四': 4,
		'五': 5, '六': 6, '七': 7, '八': 8, '九': 9,
	}
	runes := []rune(s)
	if len(runes) == 0 || len(runes) > 3 {
		return 0
	}
	if len(runes) == 1 {
		if runes[0] == '十' {
			return 10
		}
		return digits[runes[0]]
	}
	if len(runes) == 2 {
		if runes[0] == '十' {
			if d, ok := digits[runes[1]]; ok {
				return 10 + d
			}
			return 0
		}
		if runes[1] == '十' {
			if d, ok := digits[runes[0]]; ok {
				return d * 10
			}
			return 0
		}
		return 0
	}
	// len == 3: X十Y (e.g. 二十五, 四十五)
	if runes[1] == '十' {
		d1, ok1 := digits[runes[0]]
		d2, ok2 := digits[runes[2]]
		if ok1 && ok2 {
			return d1*10 + d2
		}
	}
	return 0
}
