package otp

import (
	"testing"
	"time"
)

func TestExtractTTLSecondsGoldenCases(t *testing.T) {
	cases := []struct {
		name string
		text string
		want int
	}{
		{
			name: "baidu 30 minutes CN",
			text: "【百度】验证码：599686（有效期30分钟）。您正在使用短信验证码登录功能，请勿泄露。",
			want: 1800,
		},
		{
			name: "china mobile 5min valid with 24h rate limit trap",
			text: "【中国移动】验证码 482910，5分钟内有效。同一号码24小时内最多发送10条。",
			want: 300,
		},
		{
			name: "bank 24h support call trap before 10min validity",
			text: "【XX银行】如非本人操作请于24小时内致电客服冻结。您的验证码 391024，有效期10分钟。",
			want: 600,
		},
		{
			name: "60s resend cooldown before 15min validity",
			text: "60秒后可重新获取，您的验证码 123456，15分钟内有效。",
			want: 900,
		},
		{
			name: "english within 60s request-another trap before 15min expiry",
			text: "You can request another code within 60 seconds. Your verification code is 123456, expires in 15 minutes.",
			want: 900,
		},
		{
			name: "cn 24h rate-limit clause with valid anchor before 10min expiry",
			text: "同一账号24小时内有效请求最多5次。您的验证码 391024，有效期10分钟。",
			want: 600,
		},
		{
			name: "english expires in an hour",
			text: "Your Adobe security code is 739205. This code expires in an hour.",
			want: 3600,
		},
		{
			name: "cn half hour",
			text: "【示例】验证码 881234，半小时内有效。",
			want: 1800,
		},
		{
			name: "en half an hour",
			text: "Verification code: 881234, valid for half an hour.",
			want: 1800,
		},
		{
			name: "compound cn 1h30m",
			text: "验证码 556677，有效期为1小时30分钟。",
			want: 5400,
		},
		{
			name: "compound en 1h30m",
			text: "Code 556677 is valid for 1 hour and 30 minutes.",
			want: 5400,
		},
		{
			name: "cn numerals five and ten minutes",
			text: "验证码 482910，十分钟内有效。",
			want: 600,
		},
		{
			name: "japanese 10 minutes",
			text: "確認用コード: 482910 (10分間有効)",
			want: 600,
		},
		{
			name: "ignore day unit membership promo",
			text: "赠送30天会员体验，验证码 482910，请勿转发。",
			want: 0,
		},
		{
			name: "ignore sub-30s redirect noise without clamping up to 30",
			text: "验证码 482910，10秒后自动跳转，有效期10秒。",
			want: 0,
		},
		{
			name: "clamp >24h sanity ceiling to 86400",
			text: "验证码 482910，有效期48小时。",
			want: 86400,
		},
		{
			name: "fullwidth digits 30 minutes",
			text: "【测试】验证码 112233，有效期３０分钟。",
			want: 1800,
		},
		{
			name: "this-sms-message 10 minutes with bare 条 character",
			text: "【银行】本条验证码 334455，10分钟内有效，请勿泄露。",
			want: 600,
		},
		{
			name: "double connector 有效期为：30分钟",
			text: "【政务】您的验证码 556688，有效期为：30分钟。",
			want: 1800,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got := ExtractTTLSeconds(tc.text)
			if got != tc.want {
				t.Fatalf("ExtractTTLSeconds(%q) = %d, want %d", tc.text, got, tc.want)
			}
		})
	}
}

func TestExtractPopulatesTTLFromBodyWhenCodeInSubject(t *testing.T) {
	res := Extract(ExtractInput{
		Channel:  "email",
		Sender:   "noreply@adobe.com",
		Subject:  "Your verification code is 739205",
		TextBody: "Please enter the code above. It expires in 30 minutes.",
	})
	if !res.Found || res.Code != "739205" {
		t.Fatalf("expected 739205, got %+v", res)
	}
	if res.TTLSeconds != 1800 {
		t.Fatalf("expected TTLSeconds=1800, got %d", res.TTLSeconds)
	}
}

func TestStoreDynamicTTLAndTombstoneDuration(t *testing.T) {
	now := time.Date(2026, 12, 29, 12, 0, 0, 0, time.UTC)
	st := NewStore(300, func() time.Time { return now })
	defer st.Close()

	// 1. 30-min OTP should live 30 minutes, not 5 minutes.
	res := st.Add(IngestRequest{
		DedupeKey:  "sms:dev1:msg1",
		Code:       "599686",
		Channel:    "sms",
		Issuer:     "百度",
		TTLSeconds: 1800,
	})
	if !res.Accepted {
		t.Fatalf("expected accepted, got %+v", res)
	}
	wantExp := now.Add(30 * time.Minute)
	if !res.Entry.ExpiresAt.Equal(wantExp) {
		t.Fatalf("ExpiresAt = %v, want %v", res.Entry.ExpiresAt, wantExp)
	}

	// 2. Delete at T+2m, then replay at T+15m -> must still hit tombstone (previously_deleted).
	now = now.Add(2 * time.Minute)
	if _, deleted := st.Delete(res.Entry.ID); !deleted {
		t.Fatalf("expected delete to succeed")
	}
	now = now.Add(13 * time.Minute) // T+15m (>10m minimum tombstone, <30m dynamic TTL)
	replay := st.Add(IngestRequest{
		DedupeKey:  "sms:dev1:msg1",
		Code:       "599686",
		Channel:    "sms",
		Issuer:     "百度",
		TTLSeconds: 1800,
	})
	if !replay.Duplicate || replay.Reason != "previously_deleted" {
		t.Fatalf("expected previously_deleted tombstone hit at T+15m, got %+v", replay)
	}

	// 3. 8-min-old 30m OTP accepted with ~22m remaining; 8-min-old default OTP rejected expired.
	oldLong := st.Add(IngestRequest{
		DedupeKey:  "email:acc:long",
		Code:       "618290",
		Channel:    "email",
		AgeSeconds: 480,
		TTLSeconds: 1800,
	})
	if !oldLong.Accepted {
		t.Fatalf("expected 8m-old 30m OTP accepted, got %+v", oldLong)
	}
	if diff := oldLong.Entry.ExpiresAt.Sub(now); diff != 22*time.Minute {
		t.Fatalf("expected 22m remaining, got %v", diff)
	}

	oldDefault := st.Add(IngestRequest{
		DedupeKey:  "email:acc:short",
		Code:       "777888",
		Channel:    "email",
		AgeSeconds: 480,
	})
	if oldDefault.Accepted || oldDefault.Reason != "expired" {
		t.Fatalf("expected 8m-old default OTP expired, got %+v", oldDefault)
	}
}

func TestStoreDualChannelEnrichmentMergeBidirectional(t *testing.T) {
	now := time.Date(2026, 12, 29, 12, 0, 0, 0, time.UTC)
	st := NewStore(300, func() time.Time { return now })
	defer st.Close()

	// Case A: Truncated notification arrives first (default 5m TTL, no issuer, no SIM, no domainHints)
	// -> Full SMS broadcast arrives 200ms later (30m TTL, issuer, SIM1, domainHints, full snippet).
	r1 := st.Add(IngestRequest{
		DedupeKey:   "sms:dev1:notif_1",
		Code:        "599686",
		Channel:     "sms",
		SourceLabel: "vivo V2231A",
		Issuer:      "",
		Snippet:     "验证码 599686",
	})
	if !r1.Accepted || r1.Duplicate {
		t.Fatalf("expected initial insert, got %+v", r1)
	}
	seq1 := r1.Seq

	now = now.Add(200 * time.Millisecond)
	r2 := st.Add(IngestRequest{
		DedupeKey:   "sms:dev1:bcast_1",
		Code:        "599686",
		Channel:     "sms",
		SourceLabel: "vivo V2231A (SIM1)",
		Issuer:      "百度",
		DomainHints: []string{"baidu.com"},
		Snippet:     "【百度】验证码：599686（有效期30分钟）",
		TTLSeconds:  1800,
	})
	if !r2.Accepted || !r2.Duplicate || !r2.Upgraded {
		t.Fatalf("expected Duplicate+Upgraded enrichment, got %+v", r2)
	}
	if r2.Seq <= seq1 {
		t.Fatalf("expected seq increment on upgrade: seq1=%d seq2=%d", seq1, r2.Seq)
	}
	if r2.Entry.ID != r1.Entry.ID {
		t.Fatalf("expected same entry ID, got %s vs %s", r2.Entry.ID, r1.Entry.ID)
	}
	if r2.Entry.Issuer != "百度" || r2.Entry.SourceLabel != "vivo V2231A (SIM1)" {
		t.Fatalf("expected enriched issuer/sourceLabel, got %+v", r2.Entry)
	}
	if len(r2.Entry.DomainHints) != 1 || r2.Entry.DomainHints[0] != "baidu.com" {
		t.Fatalf("expected enriched domainHints, got %v", r2.Entry.DomainHints)
	}
	if r2.Entry.ExpiresAt.Sub(now) != 30*time.Minute {
		t.Fatalf("expected upgraded 30m TTL, got %v", r2.Entry.ExpiresAt.Sub(now))
	}

	items, _ := st.List("", false)
	if len(items) != 1 {
		t.Fatalf("expected strictly 1 merged entry, got %d", len(items))
	}

	// Case B: Reverse order — subsequent truncated notification must NOT downgrade or bump seq.
	seq2 := r2.Seq
	now = now.Add(500 * time.Millisecond)
	r3 := st.Add(IngestRequest{
		DedupeKey:   "sms:dev1:notif_2",
		Code:        "599686",
		Channel:     "sms",
		SourceLabel: "vivo V2231A",
		Issuer:      "信息",
		Snippet:     "599686",
	})
	if !r3.Accepted || !r3.Duplicate || r3.Upgraded {
		t.Fatalf("expected non-upgrading duplicate on poorer notification, got %+v", r3)
	}
	if r3.Seq != seq2 {
		t.Fatalf("expected unchanged seq %d, got %d", seq2, r3.Seq)
	}
	if r3.Entry.Issuer != "百度" || r3.Entry.SourceLabel != "vivo V2231A (SIM1)" {
		t.Fatalf("rich fields downgraded unexpectedly: %+v", r3.Entry)
	}

	// Case C: Default 5m broadcast arrives at T0 -> same-TTL (0/default) duplicate arrives at T0+500ms:
	// MUST NOT extend ExpiresAt, MUST NOT set Upgraded=true, and MUST NOT bump seq!
	r4 := st.Add(IngestRequest{
		DedupeKey:   "sms:dev1:bcast_default_5m",
		Code:        "123987",
		Channel:     "sms",
		SourceLabel: "vivo V2231A (SIM1)",
		Issuer:      "GitHub",
		Snippet:     "Your GitHub code is 123987",
	})
	if !r4.Accepted || r4.Duplicate {
		t.Fatalf("expected initial 5m insert, got %+v", r4)
	}
	seq4 := r4.Seq
	exp4 := r4.Entry.ExpiresAt

	now = now.Add(500 * time.Millisecond)
	r5 := st.Add(IngestRequest{
		DedupeKey:   "sms:dev1:notif_default_5m",
		Code:        "123987",
		Channel:     "sms",
		SourceLabel: "vivo V2231A",
		Issuer:      "信息",
		Snippet:     "123987",
	})
	if !r5.Accepted || !r5.Duplicate || r5.Upgraded {
		t.Fatalf("same-TTL later duplicate must NOT upgrade, got %+v", r5)
	}
	if r5.Seq != seq4 {
		t.Fatalf("same-TTL later duplicate must NOT bump seq: want %d got %d", seq4, r5.Seq)
	}
	if !r5.Entry.ExpiresAt.Equal(exp4) {
		t.Fatalf("same-TTL later duplicate must NOT extend ExpiresAt: want %v got %v", exp4, r5.Entry.ExpiresAt)
	}
}
