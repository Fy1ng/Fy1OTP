package otp

import (
	"sync"
	"testing"
	"time"
)

func TestExtractCNAndENAndHTMLAndFalsePositives(t *testing.T) {
	cases := []struct {
		name       string
		in         ExtractInput
		wantFound  bool
		wantCode   string
		wantIssuer string
		wantHint   string
	}{
		{
			name: "Chinese SMS bracket signature",
			in: ExtractInput{
				Channel:  "sms",
				Sender:   "10690012345",
				TextBody: "【Cloudflare】您的验证码是 482910，5分钟内有效，请勿泄露给他人。",
			},
			wantFound:  true,
			wantCode:   "482910",
			wantIssuer: "Cloudflare",
		},
		{
			name: "English GitHub HTML email with style/hex noise",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "noreply@mail.github.com",
				SenderName: "GitHub",
				Subject:    "[GitHub] Please verify your device",
				HTMLBody:   `<html><head><style>.btn{color:#123456;font-size:14px;}</style></head><body><div style="display:none">999999</div><p>Your verification code is <strong>739104</strong>. Copyright 2026.</p></body></html>`,
			},
			wantFound:  true,
			wantCode:   "739104",
			wantIssuer: "GitHub",
			wantHint:   "github.com",
		},
		{
			name: "Google G-prefix code",
			in: ExtractInput{
				Channel:  "sms",
				Sender:   "Google",
				TextBody: "G-581920 is your Google verification code.",
			},
			wantFound: true,
			wantCode:  "581920", // or G-581920 depending on match
		},
		{
			name: "Hyphenated alphanumeric code",
			in: ExtractInput{
				Channel:  "email",
				Sender:   "auth@accounts.example.edu.cn",
				Subject:  "校园统一身份认证动态口令",
				TextBody: "您的登录验证码为：A3B-9K2，请在 10 分钟内完成验证。",
			},
			wantFound: true,
			wantCode:  "A3B-9K2",
			wantHint:  "example.edu.cn",
		},
		{
			name: "Multipart text placeholder falls back to HTML body",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "security@notify.linear.app",
				SenderName: "Linear",
				Subject:    "Sign in to Linear",
				TextBody:   "Please view this email in an HTML-capable email client.",
				HTMLBody:   `<html><body><p>Your login code is <b>492817</b>.</p></body></html>`,
			},
			wantFound:  true,
			wantCode:   "492817",
			wantIssuer: "Linear",
		},
		{
			name: "False positive: order receipt with year and price (no OTP context)",
			in: ExtractInput{
				Channel:  "email",
				Sender:   "billing@shop.example.com",
				Subject:  "Your 2026 invoice",
				TextBody: "Thank you for paying $1299 on 2026-12-28. Contact 13812345678 for help.",
			},
			wantFound: false,
		},
		{
			name: "False positive: OTP keyword with only year 2026",
			in: ExtractInput{
				Channel:  "email",
				Sender:   "news@example.com",
				Subject:  "2FA security tips for 2026",
				TextBody: "In 2026 remember to enable verification on your accounts.",
			},
			wantFound: false,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			res := Extract(tc.in)
			if res.Found != tc.wantFound {
				t.Fatalf("Found=%v want %v (res=%+v)", res.Found, tc.wantFound, res)
			}
			if !tc.wantFound {
				return
			}
			if tc.name == "Google G-prefix code" {
				if res.Code != "G-581920" && res.Code != "581920" {
					t.Fatalf("unexpected Google code: %q", res.Code)
				}
			} else if res.Code != tc.wantCode {
				t.Fatalf("Code=%q want %q", res.Code, tc.wantCode)
			}
			if tc.wantIssuer != "" && res.Issuer != tc.wantIssuer {
				t.Fatalf("Issuer=%q want %q", res.Issuer, tc.wantIssuer)
			}
			if tc.wantHint != "" {
				foundHint := false
				for _, h := range res.DomainHints {
					if h == tc.wantHint {
						foundHint = true
					}
				}
				if !foundHint {
					t.Fatalf("expected hint %q in %v", tc.wantHint, res.DomainHints)
				}
			}
		})
	}
}

func TestStoreTTLTombstoneClockSkewAndAtomicMarkUsed(t *testing.T) {
	now := time.Date(2026, 12, 28, 5, 0, 0, 0, time.UTC)
	var clockMu sync.Mutex
	clock := func() time.Time {
		clockMu.Lock()
		defer clockMu.Unlock()
		return now
	}
	advance := func(d time.Duration) {
		clockMu.Lock()
		now = now.Add(d)
		clockMu.Unlock()
	}

	st := NewStore(300, clock)
	defer st.Close()

	// 1. Expired monotonic age must be rejected.
	expiredRes := st.Add(IngestRequest{
		DedupeKey:  "sms:dev1:old",
		Code:       "111111",
		Channel:    "sms",
		AgeSeconds: 300,
	})
	if expiredRes.Accepted || expiredRes.Reason != "expired" {
		t.Fatalf("expected expired reject, got %+v", expiredRes)
	}

	// 2. Normal ingest with 60s age expires in 240s, never > TTL.
	res := st.Add(IngestRequest{
		DedupeKey:   "sms:dev1:m1",
		Code:        "482910",
		Channel:     "sms",
		Issuer:      "Cloudflare",
		DomainHints: []string{"cloudflare.com"},
		Snippet:     "secret body",
		Redacted:    true, // redacted must clear snippet
		AgeSeconds:  60,
	})
	if !res.Accepted || res.Duplicate {
		t.Fatalf("expected fresh accept, got %+v", res)
	}
	if res.Entry.Snippet != "" {
		t.Fatalf("redacted entry must have empty snippet, got %q", res.Entry.Snippet)
	}
	if !res.Entry.ExpiresAt.Equal(now.Add(240 * time.Second)) {
		t.Fatalf("unexpected expiresAt: %v", res.Entry.ExpiresAt)
	}

	// 3. Duplicate dedupeKey returns duplicate=true and does NOT extend expiresAt.
	advance(30 * time.Second)
	dup := st.Add(IngestRequest{
		DedupeKey: "sms:dev1:m1",
		Code:      "482910",
		Channel:   "sms",
	})
	if !dup.Accepted || !dup.Duplicate || dup.Entry.ID != res.Entry.ID {
		t.Fatalf("expected idempotent duplicate, got %+v", dup)
	}
	if !dup.Entry.ExpiresAt.Equal(res.Entry.ExpiresAt) {
		t.Fatalf("retry must not extend TTL: got %v want %v", dup.Entry.ExpiresAt, res.Entry.ExpiresAt)
	}

	// 4. Domain matching ranks matching domain high.
	_ = st.Add(IngestRequest{
		DedupeKey:   "email:acc1:1:10",
		Code:        "999888",
		Channel:     "email",
		Issuer:      "GitHub",
		DomainHints: []string{"github.com"},
	})
	list, _ := st.List("dash.cloudflare.com", false)
	if len(list) != 2 || list[0].Code != "482910" || list[0].MatchConfidence != "high" {
		t.Fatalf("expected Cloudflare ranked first with high confidence, got %+v", list)
	}
	if list[1].MatchConfidence != "none" {
		t.Fatalf("expected GitHub matchConfidence=none, got %q", list[1].MatchConfidence)
	}

	// 5. Concurrent MarkUsed: exactly one goroutine gets changed=true.
	const callers = 8
	var wg sync.WaitGroup
	changedCount := 0
	var cm sync.Mutex
	for i := 0; i < callers; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, _, changed, found := st.MarkUsed(res.Entry.ID)
			if !found {
				t.Errorf("expected found=true")
			}
			if changed {
				cm.Lock()
				changedCount++
				cm.Unlock()
			}
		}()
	}
	wg.Wait()
	if changedCount != 1 {
		t.Fatalf("expected exactly 1 atomic MarkUsed transition, got %d", changedCount)
	}

	// 6. Semantic merge (B within 30s with distinct dedupeKey) records tombstone for B too,
	//    so deleting A suppresses later retries of BOTH A and B without resurrection.
	mergeB := st.Add(IngestRequest{
		DedupeKey: "sms:dev1:m1-dup-channel",
		Code:      "482910",
		Channel:   "sms",
		Issuer:    "Cloudflare",
	})
	if !mergeB.Duplicate || mergeB.Entry.ID != res.Entry.ID {
		t.Fatalf("expected semantic merge into A, got %+v", mergeB)
	}
	if _, ok := st.Delete(res.Entry.ID); !ok {
		t.Fatalf("expected delete ok")
	}
	retryDeleted := st.Add(IngestRequest{
		DedupeKey: "sms:dev1:m1",
		Code:      "482910",
		Channel:   "sms",
	})
	if !retryDeleted.Duplicate || retryDeleted.Reason != "previously_deleted" {
		t.Fatalf("expected tombstone suppression for A, got %+v", retryDeleted)
	}
	retryB := st.Add(IngestRequest{
		DedupeKey: "sms:dev1:m1-dup-channel",
		Code:      "482910",
		Channel:   "sms",
		Issuer:    "Cloudflare",
	})
	if !retryB.Duplicate || retryB.Reason != "previously_deleted" {
		t.Fatalf("expected tombstone suppression for semantically merged B, got %+v", retryB)
	}
	remaining, _ := st.List("", true)
	for _, it := range remaining {
		if it.ID == res.Entry.ID {
			t.Fatalf("deleted entry was resurrected!")
		}
	}

	// 7. Boundary expiry: now == expiresAt MUST expire (now >= expiresAt).
	advance(270 * time.Second) // total 300s since second item added at t+30s -> now=t+300s, second expires at t+330s
	advance(30 * time.Second)  // now == t+330s == second.ExpiresAt
	afterExp, _ := st.List("", true)
	if len(afterExp) != 0 {
		t.Fatalf("expected 0 items at exact expiry boundary, got %+v", afterExp)
	}
}
