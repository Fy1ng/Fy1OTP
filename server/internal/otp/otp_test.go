package otp

import (
	"strings"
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

	// 6. Real email messages with the same code from distinct mailboxes/messages must NOT semantically merge,
	//    preserving independent MailRef per email, while SMS semantic merge remains intact.
	mailA := st.Add(IngestRequest{
		DedupeKey: "email:acc1:INBOX:10:1",
		Code:      "777888",
		Channel:   "email",
		Issuer:    "Cloudflare",
		MailRef:   &MailRef{AccountID: "acc1", AccountVersion: 1, Transport: "imap", Mailbox: "INBOX", UIDValidity: 10, IMAPUID: 1},
	})
	mailB := st.Add(IngestRequest{
		DedupeKey: "email:acc2:INBOX:20:2",
		Code:      "777888",
		Channel:   "email",
		Issuer:    "Cloudflare",
		MailRef:   &MailRef{AccountID: "acc2", AccountVersion: 1, Transport: "imap", Mailbox: "INBOX", UIDValidity: 20, IMAPUID: 2},
	})
	if !mailA.Accepted || mailA.Duplicate || !mailB.Accepted || mailB.Duplicate || mailA.Entry.ID == mailB.Entry.ID {
		t.Fatalf("distinct real emails must not collapse: A=%+v B=%+v", mailA, mailB)
	}
	if mailA.Entry.MailRef == nil || mailB.Entry.MailRef == nil || mailA.Entry.MailRef.AccountID == mailB.Entry.MailRef.AccountID {
		t.Fatalf("expected independent MailRef on each email entry")
	}

	// 7. Semantic merge (SMS B within 30s with distinct dedupeKey) records tombstone for B too,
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

	// 8. Boundary expiry: now == expiresAt MUST expire (now >= expiresAt).
	advance(270 * time.Second) // total 300s since second item added at t+30s -> now=t+300s, second expires at t+330s
	advance(30 * time.Second)  // now == t+330s == second.ExpiresAt
	afterExp, _ := st.List("", true)
	if len(afterExp) != 0 {
		t.Fatalf("expected 0 items at exact expiry boundary, got %+v", afterExp)
	}
}

func TestAutoMarkEligibleRejectsNonOTPCodes(t *testing.T) {
	negatives := []ExtractInput{
		{
			Channel:  "email",
			Sender:   "deals@store.example.com",
			Subject:  "Weekend sale!",
			TextBody: "Use discount code: 482910 at checkout for 20% off.",
		},
		{
			Channel:  "email",
			Sender:   "orders@shop.example.com",
			Subject:  "Order confirmation",
			TextBody: "Your order code: 987654 has been shipped.",
		},
		{
			Channel:  "email",
			Sender:   "delivery@locker.example.com",
			Subject:  "包裹已入柜",
			TextBody: "您的快递取件码: 654321，请及时前往快递柜取件。",
		},
		{
			Channel:  "email",
			Sender:   "info@gym.example.com",
			Subject:  "Locker info",
			TextBody: "Your door PIN: 4567 is active today.",
		},
		{
			Channel:  "email",
			Sender:   "address@usps.example.com",
			Subject:  "Address update",
			TextBody: "90210 is your ZIP code.",
		},
		{
			Channel:  "email",
			Sender:   "checkin@airline.example.com",
			Subject:  "Flight Check-in",
			TextBody: "Boarding pass: 482910. Gate B12 opens at 08:30.",
		},
		{
			Channel:  "email",
			Sender:   "deals@store.example.com",
			Subject:  "Special offer",
			TextBody: "Your verification code is 739104.",
			HTMLBody: `<p>Enjoy 20% off with this <b>promo code</b> 739104 at checkout!</p>`,
		},
		{
			Channel:  "email",
			Sender:   "orders@shop.example.com",
			Subject:  "Receipt",
			TextBody: "Order confirmation: 482910. Thank you for shopping with us.",
		},
		{
			Channel:  "email",
			Sender:   "travel@hotel.example.com",
			Subject:  "Stay summary",
			TextBody: "Hotel confirmation: 519204 for check-in Friday.",
		},
		{
			Channel:  "email",
			Sender:   "report@eco.example.com",
			Subject:  "Monthly climate report",
			TextBody: "Your carbon footprint: 1234 kg this quarter.",
		},
		{
			Channel:  "email",
			Sender:   "notify@service.example.com",
			Subject:  "Ticket confirmation",
			TextBody: "Your code is 482910." + strings.Repeat(" Detailed terms and conditions text.", 12) + " Enable 2FA verification code protection in account settings.",
		},
	}
	for _, in := range negatives {
		res := Extract(in)
		if res.AutoMarkEligible {
			t.Fatalf("non-OTP message must NOT be AutoMarkEligible: subject=%q res=%+v", in.Subject, res)
		}
	}

	// Ensure "footprint" (which contains substring "otp") is not even extracted as a candidate OTP.
	fp := Extract(ExtractInput{
		Channel:  "email",
		Sender:   "report@eco.example.com",
		Subject:  "Monthly climate report",
		TextBody: "Your carbon footprint: 1234 kg this quarter.",
	})
	if fp.Found || fp.AutoMarkEligible {
		t.Fatalf("carbon footprint must NOT extract or auto-mark: %+v", fp)
	}

	positives := []ExtractInput{
		{
			Channel:  "email",
			Sender:   "noreply@github.com",
			Subject:  "[GitHub] Please verify your device",
			TextBody: "Your verification code is 739104.",
		},
		{
			Channel:  "email",
			Sender:   "security@cloudflare.com",
			Subject:  "登录验证码",
			TextBody: "您的验证码是 482910，5分钟内有效。",
		},
	}
	for _, in := range positives {
		res := Extract(in)
		if !res.Found || !res.AutoMarkEligible {
			t.Fatalf("authentic OTP message must be Found && AutoMarkEligible: subject=%q res=%+v", in.Subject, res)
		}
	}
}

func TestExtractAdobeAndWidenedMultilingualHTMLAndSpacedOTPs(t *testing.T) {
	cases := []struct {
		name         string
		in           ExtractInput
		wantCode     string
		wantAutoMark bool
		wantHint     string
	}{
		{
			name: "Adobe EN email with tracking pixel img style=display:none and is: colon",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "message@adobe.com",
				SenderName: "Adobe",
				Subject:    "Verification code",
				HTMLBody: `<html><body>
					<img src="https://t.adobe.com/open.gif" width="1" height="1" style="display:none;" />
					<div style="opacity: 0.95;">
						<p>Your verification code is:</p>
						<p style="font-size:28px;font-weight:bold;">006085</p>
						<p>Use this code to finish signing in.</p>
					</div>
					<footer>Adobe Systems Software Ireland Limited. Registered number: 344992</footer>
				</body></html>`,
			},
			wantCode:     "006085",
			wantAutoMark: true,
			wantHint:     "adobe.com",
		},
		{
			name: "Adobe CN email using 验证代码 with zero-width joiners and distant styled card",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "message@adobe.com",
				SenderName: "Adobe",
				Subject:    "请验证您的身份",
				HTMLBody: `<html><body>
					<div style="display:none;max-height:0;">999999</div>
					<p>您好，我们检测到您正在登录 Adobe 账户，为了保护您的账户安全，请在登录页面输入下方 6 位一次性验证代码（有效期 10 分钟，请勿分享给他人）：</p>
					<table><tr><td>7&#8203;4</td><td>8&zwnj;2</td><td>91</td></tr></table>
					<p>您的验证代码是：</p>
					<div>318 904</div>
				</body></html>`,
			},
			wantCode:     "318904",
			wantAutoMark: true,
			wantHint:     "adobe.com",
		},
		{
			name: "Adobe JP email using 確認用コード with footer registration number",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "message@adobe.com",
				SenderName: "Adobe",
				Subject:    "Adobe 確認用コード",
				TextBody:   "確認用コード：\n\n006085\n\nこの確認用コードを使用して、ログインを完了してください。\n登録番号：344992",
			},
			wantCode:     "006085",
			wantAutoMark: true,
			wantHint:     "adobe.com",
		},
		{
			name: "Traditional Chinese verification code",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "account-noreply@adobe.com",
				SenderName: "Adobe",
				Subject:    "驗證您的電子郵件地址",
				TextBody:   "您的驗證代碼為：629401，請在 10 分鐘內完成登入。",
			},
			wantCode:     "629401",
			wantAutoMark: true,
			wantHint:     "adobe.com",
		},
		{
			name: "HTML per-digit table cells (td per digit)",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "noreply@auth.example.com",
				SenderName: "Example",
				Subject:    "Verify your identity",
				HTMLBody:   `<html><body><p>Enter this code to sign in:</p><table><tr><td>4</td><td>8</td><td>2</td><td>9</td><td>1</td><td>0</td></tr></table></body></html>`,
			},
			wantCode:     "482910",
			wantAutoMark: true,
		},
		{
			name: "HTML stacked single-digit divs",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "noreply@auth.example.com",
				SenderName: "Example",
				Subject:    "安全验证",
				HTMLBody:   `<html><body><p>请使用以下一次性代码完成身份验证</p><div>5</div><div>1</div><div>9</div><div>3</div><div>0</div><div>7</div></body></html>`,
			},
			wantCode:     "519307",
			wantAutoMark: true,
		},
		{
			name: "Uppercase alphanumeric 6-char OTP under strong anchor",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "security@steam.example.com",
				SenderName: "Steam",
				Subject:    "Steam Guard",
				TextBody:   "Your temporary access code is: K8M4P2. Valid for 10min.",
			},
			wantCode:     "K8M4P2",
			wantAutoMark: true,
		},
		{
			name: "Verbose Chinese HTML email with >300 UTF-8 bytes between keyword and standalone code",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "noreply@service.example.com",
				SenderName: "Service",
				Subject:    "账户安全验证",
				TextBody: "您好！系统检测到您正尝试从新的浏览器或设备登录您的账户，为确保您的账号和数据安全，请核对本次登录请求是否为您本人操作，并在验证页面输入下方一次性动态安全代码完成确认（本代码十分钟内有效，切勿泄露给任何人）：\n\n849203\n\n若非本人操作请尽快修改密码。",
			},
			wantCode:     "849203",
			wantAutoMark: true,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			res := Extract(tc.in)
			if !res.Found {
				t.Fatalf("expected Found=true for %s, got %+v", tc.name, res)
			}
			if res.Code != tc.wantCode {
				t.Fatalf("Code=%q want %q (res=%+v)", res.Code, tc.wantCode, res)
			}
			if res.AutoMarkEligible != tc.wantAutoMark {
				t.Fatalf("AutoMarkEligible=%v want %v", res.AutoMarkEligible, tc.wantAutoMark)
			}
			if tc.wantHint != "" {
				hit := false
				for _, h := range res.DomainHints {
					if h == tc.wantHint {
						hit = true
					}
				}
				if !hit {
					t.Fatalf("expected hint %q in %v", tc.wantHint, res.DomainHints)
				}
			}
		})
	}
}
