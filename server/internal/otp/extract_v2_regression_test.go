package otp

import "testing"

func TestExtractV2RealWorldMissedAndWrongCodeRegressions(t *testing.T) {
	cases := []struct {
		name         string
		in           ExtractInput
		wantCode     string
		wantAutoMark bool
		wantIssuer   string
	}{
		{
			name: "Mozilla CN authorization code 授权码",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "accounts@firefox.com",
				SenderName: "Mozilla",
				Subject:    "输入 637826 更改您的账户",
				TextBody: "是您在更改账户信息吗？\n\n请确认此更改，以确保账户安全：\n\nWindows 10 上的 Edge\nUnited States, CA, San Jose（估计）\n星期三, 2026年12月30日\n13:56:01 (PST)\n\n如若是，请使用此授权码：\n\n637826\n\n5 分钟内有效。\n\n如非本人操作，请立即更改密码：\nhttps://accounts.firefox.com/settings/change_password\n\nMozilla. 1875 Mission Street, Suite 103, San Francisco, CA 94103",
			},
			wantCode:     "637826",
			wantAutoMark: true,
			wantIssuer:   "Mozilla",
		},
		{
			name: "Mozilla CN authorization code without code in subject",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "accounts@firefox.com",
				SenderName: "Mozilla",
				Subject:    "请确认此账户更改",
				TextBody: "是您在更改账户信息吗？\n\n如若是，请使用此授权码：\n\n637826\n\n5 分钟内有效。\n\nMozilla. 1875 Mission Street, Suite 103, San Francisco, CA 94103",
			},
			wantCode:     "637826",
			wantAutoMark: true,
			wantIssuer:   "Mozilla",
		},
		{
			name: "OyunFOR Turkish PIN code",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "noreply@oyunfor.com",
				SenderName: "OyunFOR.com",
				Subject:    "OyunFOR.com Hesap Güvenliği",
				HTMLBody:   `<html><body><p>OyunFOR Hesap Güvenliği</p><p>Yeni cihaz için pin kodunuz aşağıda belirtilmiştir:</p><p style="font-size:24px;font-weight:bold;">5165</p><p>Eğer siz değilseniz hemen bizimle iletişime geçiniz.</p></body></html>`,
			},
			wantCode:     "5165",
			wantAutoMark: true,
		},
		{
			name: "Northwest Registered Agent 1-digit 6-char alnum OTP vs US phone number",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "support@northwestregisteredagent.com",
				SenderName: "Northwest Registered Agent LLC",
				Subject:    "Your Verification Code — Expires in 15 Minutes",
				HTMLBody:   `<html><body><p>Hi User,</p><p>Use the verification code below to complete your action for Northwest Registered Agent LLC.</p><div style="font-size:26px;letter-spacing:4px;font-weight:bold;">5GYEPP</div><p>This code will expire in 15 minutes. If you didn't request this code, you can ignore this email.</p><p>Questions? Reply to this email or call us at 509-768-2249.</p><p>Spokane, WA 99201</p></body></html>`,
			},
			wantCode:     "5GYEPP",
			wantAutoMark: true,
		},
		{
			name: "Epic Games CN 双重登入代码 auto-mark eligible",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "noreply@acct-auth.epicgames.com",
				SenderName: "Epic Games",
				Subject:    "你的双重登入代码",
				HTMLBody:   `<html><body><p>你的双重登入代码：</p><p style="font-size:28px;">371371</p><p>请使用以上代码完成登陆。</p></body></html>`,
			},
			wantCode:     "371371",
			wantAutoMark: true,
		},
		{
			name: "Meta EN Use code to log in auto-mark eligible",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "notification@email.meta.com",
				SenderName: "Meta",
				Subject:    "Use code 525944 to log in",
				TextBody:   "Hi User, You can log into your Meta Account by entering the following code.",
			},
			wantCode:     "525944",
			wantAutoMark: true,
		},
		{
			name: "Bybit 3DS payment confirmation using the code",
			in: ExtractInput{
				Channel:  "email",
				Sender:   "no-reply@card.bybit.eu",
				Subject:  "Google",
				TextBody: "Please confirm your payment of JPY0 to Google using the code 059470\nCopyright © 2026 Bybit.eu. All rights reserved.",
			},
			wantCode:     "059470",
			wantAutoMark: true,
		},
		{
			name: "Skygo CN with disclaimer BEFORE standalone code",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "no-replay@mail.gpt-app.net",
				SenderName: "Skygo",
				Subject:    "Skygo邮箱验证码",
				TextBody:   "Skygo\n邮箱验证码\n请使用以下验证码完成验证，有效期 5 分钟。如非本人操作，请忽略此邮件。\n281494\n如果您没有请求此验证码，无需进行任何操作。",
			},
			wantCode:     "281494",
			wantAutoMark: true,
		},
		{
			name: "Agent Router markdown-starred lowercase hex OTP",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "account@agentrouter.org",
				SenderName: "Agent Router",
				Subject:    "Agent Router邮箱验证邮件",
				TextBody:   "您好，你正在进行Agent Router邮箱验证。\n\n您的验证码为: *e9a1ef*\n\n验证码 10 分钟内有效，如果不是本人操作，请忽略。",
			},
			wantCode:     "e9a1ef",
			wantAutoMark: true,
		},
		{
			name: "Cloudflare action bracket tag does not override brand issuer",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "noreply@notify.cloudflare.com",
				SenderName: "Cloudflare",
				Subject:    "[需要操作] 登录验证码",
				TextBody:   "您的登录验证码是：482910，10分钟内有效。",
			},
			wantCode:     "482910",
			wantAutoMark: true,
			wantIssuer:   "Cloudflare",
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			res := Extract(tc.in)
			if !res.Found {
				t.Fatalf("expected Found=true, got %+v", res)
			}
			if res.Code != tc.wantCode {
				t.Fatalf("Code=%q want %q (res=%+v)", res.Code, tc.wantCode, res)
			}
			if res.AutoMarkEligible != tc.wantAutoMark {
				t.Fatalf("AutoMarkEligible=%v want %v", res.AutoMarkEligible, tc.wantAutoMark)
			}
			if tc.wantIssuer != "" && res.Issuer != tc.wantIssuer {
				t.Fatalf("Issuer=%q want %q", res.Issuer, tc.wantIssuer)
			}
		})
	}
}

func TestExtractV2HyphenatedCodeNeverBlockedByPrefixCollision(t *testing.T) {
	// Genuine XXX-XXX codes whose random letters happen to spell CVE/AVD/CSC/CVV/CVC MUST succeed!
	cases := []struct {
		name     string
		text     string
		wantCode string
	}{
		{"CVE prefix direct", "Your verification code is: CVE-492", "CVE-492"},
		{"AVD prefix direct", "您的验证码为：AVD-7K2，5分钟内有效。", "AVD-7K2"},
		{"CSC prefix direct", "Your login code is CSC-819.", "CSC-819"},
		{"CVV prefix standalone", "Please enter the verification code below:\n\nCVV-3P5\n\nExpires in 10 minutes.", "CVV-3P5"},
		{"CVC prefix standalone", "请使用以下授权码完成验证：\n\nCVC-904\n\n5分钟内有效。", "CVC-904"},
		{"CVE-2026 under direct anchor", "Your verification code is: CVE-2026", "CVE-2026"},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			res := Extract(ExtractInput{
				Channel:  "email",
				Sender:   "noreply@example.com",
				Subject:  "Verification code",
				TextBody: tc.text,
			})
			if !res.Found || res.Code != tc.wantCode {
				t.Fatalf("expected Found=true Code=%q, got %+v", tc.wantCode, res)
			}
		})
	}
}

func TestExtractV2RealWorldFalsePositivesBlocked(t *testing.T) {
	cases := []struct {
		name string
		in   ExtractInput
	}{
		{
			name: "Mozilla 2FA enabled status email with street 1875 and ZIP 94103",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "accounts@firefox.com",
				SenderName: "Mozilla",
				Subject:    "两步验证已开启",
				TextBody:   "您已开启两步验证\n现在起，每次登录时都会要求您输入身份验证应用上的安全码。您已同时将备用验证码添加为恢复方式。\n\n如非本人操作，请立即更改密码。\n\nMozilla. 1875 Mission Street, Suite 103, San Francisco, CA 94103\nMozilla 账户隐私声明",
			},
		},
		{
			name: "Google security alert with 1600 Amphitheatre Parkway",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "no-reply@accounts.google.com",
				SenderName: "Google",
				Subject:    "安全提醒",
				TextBody:   "您的账号启用了两步验证功能\n我们向您发送这封电子邮件，目的是让您了解关于您的 Google 账号和服务的重大变化。\n© 2026 Google LLC, 1600 Amphitheatre Parkway, Mountain View, CA 94043, USA",
			},
		},
		{
			name: "SpaceXSI Grok new login alert with TX 78701 and enable two-factor",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "noreply@x.ai",
				SenderName: "SpaceXSI",
				Subject:    "New login to your Grok Account",
				HTMLBody:   `<html><body><p>We've noticed a new login to your Grok Account.</p><p>IP address: 2603:9008:ff80:3:c914:ec92:405b:e27d</p><p>If you notice any suspicious activity on your account, please change your password and enable two-factor authentication.</p><p>SpaceXSI Team</p><p>© 2026 SpaceX Super Intelligence LLC</p><p>800 W Cesar Chavez St., Austin, TX 78701, USA</p></body></html>`,
			},
		},
		{
			name: "Cloudflare email verification link with CA 94107",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "noreply@notify.cloudflare.com",
				SenderName: "Cloudflare",
				Subject:    "[需要操作] 验证您的电子邮件地址",
				TextBody:   "如果这是您本人的操作，请在下方验证您的电子邮件地址。\n为什么我会收到此电子邮件？\nCopyright © 2026 Cloudflare, Inc.\n101 Townsend Street, San Francisco, CA 94107",
			},
		},
		{
			name: "PayPal expired card 7726 with 卡安全代码(CSC)",
			in: ExtractInput{
				Channel:  "email",
				Sender:   "service@intl.paypal.com",
				Subject:  "向PayPal更新已过期的卡",
				HTMLBody: `<html><body><p>您尾号为7726的卡已过期。</p><p>如需继续在PayPal中使用此卡，请尽快更新您的卡有效期限和卡安全代码（CSC）。</p><p>版权所有© 1999-2026 PayPal。</p></body></html>`,
			},
		},
		{
			name: "Aliyun monthly security report with AVD-2026-1968828",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "system@notice.aliyun.com",
				SenderName: "阿里云计算",
				Subject:    "安全态势报告-2026 年 11 月",
				HTMLBody:   `<html><body><p>补丁部署后关注应用兼容性验证。</p><p>Vite 开发服务器远程代码执行漏洞（AVD-2026-1968828）</p></body></html>`,
			},
		},
		{
			name: "Wise plain-text email containing raw HTML class a-7728",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "noreply@info.wise.com",
				SenderName: "Wise",
				Subject:    "更快捷的手机失窃举报方式",
				TextBody:   "设置专属安全码\n<a href=\"\" class=\"a msohide a-7728\">举报丢失</a>",
				HTMLBody:   `<html><body><p>设置专属安全码，该代码将显示在所有 Wise 官方邮件中。</p><p>一旦手机被盗，窃贼可能会利用您的短信及安全验证码。</p></body></html>`,
			},
		},
		{
			name: "OpenRouter newsletter with your code stays the same and NY 10016",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "welcome@openrouter.ai",
				SenderName: "OpenRouter Team",
				Subject:    "New models on OpenRouter this week",
				TextBody:   "One API key reaches all of them, and your code stays the same when you swap the model slug.\nqwen/qwen3.8-max-0902\n\n169 Madison Avenue, New York, NY 10016\nManage preferences",
			},
		},
		{
			name: "AWS account hold with ZIP+4 98109-5210",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "fraud-prevention@aws.com",
				SenderName: "Amazon Web Services",
				Subject:    "AWS Account on Hold: Response Required",
				TextBody:   "Please verify your account details.\nAmazon Web Services, Inc., 410 Terry Ave. North, Seattle, WA 98109-5210.",
			},
		},
		{
			name: "Kraken Support ticket number 22913483 and 22632791",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "support@kraken.com",
				SenderName: "Kraken Support",
				Subject:    "[Kraken Support] Re: Sign-in troubleshooting & Account security",
				TextBody:   "Your request (number 22913483) is currently marked in our system as Pending while we verify your identity.\n支持票据编号（如适用）： 22632791",
			},
		},
		{
			name: "OpenAI privacy case number 18886608",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "support@openai.com",
				SenderName: "Support",
				Subject:    "Data Access Request - Deactivated ChatGPT Account",
				TextBody:   "Case Number: 18886608\n\nEnter your email address when prompted to verify your identity and download a copy of your data.",
			},
		},
		{
			name: "Krak 2FA changed with FCA regulatory FRN 1010381",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "noreply@kraken.com",
				SenderName: "Krak",
				Subject:    "您已更改Krak的双重验证方法",
				TextBody:   "您账户新增的双重验证方法现已激活。\n\nPayward Services Limited 已获得英国金融行为监管局的授权，可以根据 2011 年《电子货币法规》开展电子货币活动（FRN：1010381）。",
			},
		},
		{
			name: "TeamViewer password reset link with German postal 73033",
			in: ExtractInput{
				Channel:  "email",
				Sender:   "service-noreply@teamviewer.com",
				Subject:  "Password reset request",
				HTMLBody: `<html><body><p>We received a request to reset your password. If you didn't try to sign in, ignore this email.</p><p>TeamViewer Germany GmbH, Bahnhofsplatz 2, 73033 Göppingen, Germany</p><p>Copyright © 2026 TeamViewer Germany GmbH</p></body></html>`,
			},
		},
		{
			name: "1Password verification link with Canadian street 4711",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "hello@1password.com",
				SenderName: "1Password",
				Subject:    "提醒：验证你的 1Password 帐户",
				TextBody:   "请确认您的电子邮件地址。\nhttps://my.1password.com/sign-up/TOKEN\n\n4711 Yonge St. 10th Floor • Toronto • Ontario • M2N 6K8 • Canada",
			},
		},
		{
			name: "Jetpac eSIM marketing discount code ETERNA20",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "no-reply@jetpacglobal.com",
				SenderName: "Jetpac",
				Subject:    "Your lifetime-free travel eSIM is ready",
				HTMLBody:   `<html><body><p>Top up &amp; get 20% off</p><p>ETERNA20 Copy</p><p>Don't miss out on this exclusive discount</p><p>Use Code: ETERNA20</p></body></html>`,
			},
		},
		{
			name: "Discourse forum digest stats 166 217 above unrelated thread mentioning 授权码",
			in: ExtractInput{
				Channel:    "email",
				Sender:     "support@steamtools.net",
				SenderName: "3A社区",
				Subject:    "[3A社区] 总结",
				HTMLBody:   `<html><body><p>3A社区</p><p>自从您上次访问以来</p><table><tr><td>166</td><td>217</td></tr><tr><td>新话题</td><td>新用户</td></tr></table><p>热门话题</p><p>日常交流</p><p>10 月 27 日</p><p>不好意思各位 授权码不在论坛送了 不是不想送 是不让送</p></body></html>`,
			},
		},
		{
			name: "Short SMS three-segment hyphenated reference must not slice prefix ABC-123",
			in: ExtractInput{
				Channel:  "sms",
				Sender:   "10690000",
				TextBody: "【系统通知】安全验证工单参考编号 ABC-123-4567 已受理。",
			},
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			res := Extract(tc.in)
			if res.Found || res.AutoMarkEligible {
				t.Fatalf("expected Found=false AutoMarkEligible=false for %s, got %+v", tc.name, res)
			}
		})
	}
}
