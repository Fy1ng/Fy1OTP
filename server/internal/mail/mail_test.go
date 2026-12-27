package mail

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"fmt"
	"net"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"golang.org/x/text/encoding/simplifiedchinese"

	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/otp"
)

func TestParseEmailChineseGBKAndSkipsAttachment(t *testing.T) {
	// Encode Chinese subject & body in GBK to verify real GB18030/GBK decoding.
	enc := simplifiedchinese.GBK.NewEncoder()
	gbkSubj, err := enc.Bytes([]byte("校园统一认证登录验证码"))
	if err != nil {
		t.Fatalf("encode gbk subject: %v", err)
	}
	gbkBody, err := enc.Bytes([]byte("尊敬的同学，您的登录验证码为 654321，5分钟内有效。"))
	if err != nil {
		t.Fatalf("encode gbk body: %v", err)
	}

	b64Subj := base64.StdEncoding.EncodeToString(gbkSubj)
	b64Body := base64.StdEncoding.EncodeToString(gbkBody)
	bigAttachment := strings.Repeat("A", 1024*1024) // 1 MB attachment should be skipped

	raw := strings.Join([]string{
		"From: =?GBK?B?" + b64Subj + "?= <sso@mail.whpu.edu.cn>",
		"Subject: =?GBK?B?" + b64Subj + "?=",
		"MIME-Version: 1.0",
		`Content-Type: multipart/mixed; boundary="BOUND"`,
		"",
		"--BOUND",
		"Content-Type: text/plain; charset=gbk",
		"Content-Transfer-Encoding: base64",
		"",
		b64Body,
		"--BOUND",
		"Content-Type: application/octet-stream; name=report.bin",
		"Content-Disposition: attachment; filename=report.bin",
		"",
		bigAttachment,
		"--BOUND--",
		"",
	}, "\r\n")

	parsed, err := ParseEmail([]byte(raw))
	if err != nil {
		t.Fatalf("ParseEmail: %v", err)
	}
	if !strings.Contains(parsed.Subject, "验证码") {
		t.Fatalf("GBK subject not decoded: %q", parsed.Subject)
	}
	if !strings.Contains(parsed.TextBody, "654321") {
		t.Fatalf("GBK body not decoded: %q", parsed.TextBody)
	}
	if strings.Contains(parsed.TextBody, "AAAA") {
		t.Fatalf("attachment content leaked into text body")
	}

	ext := otp.Extract(otp.ExtractInput{
		Channel:    "email",
		Sender:     parsed.FromAddr,
		SenderName: parsed.FromName,
		Subject:    parsed.Subject,
		TextBody:   parsed.TextBody,
	})
	if !ext.Found || ext.Code != "654321" {
		t.Fatalf("expected code 654321, got %+v", ext)
	}
}

// fakeIMAPMsg represents one email inside our deterministic local TCP IMAP server.
type fakeIMAPMsg struct {
	uid          uint32
	internalDate time.Time
	raw          string
	seen         bool
}

type fakeIMAPServer struct {
	ln           net.Listener
	mu           sync.Mutex
	uidValidity  uint32
	msgs         []*fakeIMAPMsg
	usedExamine  bool
	usedSelectRW bool
	usedPeek     bool
	usedNonPeek  bool
	idleConn     net.Conn
}

func startFakeIMAPServer(t *testing.T, initial []*fakeIMAPMsg) *fakeIMAPServer {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen fake imap: %v", err)
	}
	srv := &fakeIMAPServer{
		ln:          ln,
		uidValidity: 1001,
		msgs:        initial,
	}
	go srv.acceptLoop()
	t.Cleanup(func() { _ = ln.Close() })
	return srv
}

func (s *fakeIMAPServer) port() int {
	return s.ln.Addr().(*net.TCPAddr).Port
}

func (s *fakeIMAPServer) pushNewMessage(msg *fakeIMAPMsg) {
	s.mu.Lock()
	s.msgs = append(s.msgs, msg)
	count := len(s.msgs)
	conn := s.idleConn
	s.mu.Unlock()
	if conn != nil {
		_, _ = fmt.Fprintf(conn, "* %d EXISTS\r\n", count)
	}
}

func (s *fakeIMAPServer) acceptLoop() {
	for {
		conn, err := s.ln.Accept()
		if err != nil {
			return
		}
		go s.handleConn(conn)
	}
}

func (s *fakeIMAPServer) handleConn(conn net.Conn) {
	defer conn.Close()
	_, _ = fmt.Fprint(conn, "* OK [CAPABILITY IMAP4rev1 IDLE ID] FakeIMAP Ready\r\n")
	br := bufio.NewReader(conn)
	inIdle := false
	idleTag := ""

	for {
		line, err := br.ReadString('\n')
		if err != nil {
			return
		}
		line = strings.TrimRight(line, "\r\n")
		if inIdle {
			if strings.EqualFold(strings.TrimSpace(line), "DONE") {
				s.mu.Lock()
				if s.idleConn == conn {
					s.idleConn = nil
				}
				s.mu.Unlock()
				inIdle = false
				_, _ = fmt.Fprintf(conn, "%s OK IDLE terminated\r\n", idleTag)
			}
			continue
		}

		parts := strings.SplitN(line, " ", 3)
		if len(parts) < 2 {
			continue
		}
		tag := parts[0]
		cmd := strings.ToUpper(parts[1])
		args := ""
		if len(parts) == 3 {
			args = parts[2]
		}

		switch cmd {
		case "CAPABILITY":
			_, _ = fmt.Fprint(conn, "* CAPABILITY IMAP4rev1 IDLE ID\r\n")
			_, _ = fmt.Fprintf(conn, "%s OK CAPABILITY completed\r\n", tag)
		case "LOGIN":
			_, _ = fmt.Fprintf(conn, "%s OK LOGIN completed\r\n", tag)
		case "ID":
			_, _ = fmt.Fprint(conn, "* ID (\"name\" \"FakeIMAP\")\r\n")
			_, _ = fmt.Fprintf(conn, "%s OK ID completed\r\n", tag)
		case "EXAMINE", "SELECT":
			s.mu.Lock()
			if cmd == "EXAMINE" {
				s.usedExamine = true
			} else {
				s.usedSelectRW = true
			}
			cnt := len(s.msgs)
			uv := s.uidValidity
			var nextUID uint32 = 1
			for _, m := range s.msgs {
				if m.uid >= nextUID {
					nextUID = m.uid + 1
				}
			}
			s.mu.Unlock()
			_, _ = fmt.Fprintf(conn, "* %d EXISTS\r\n", cnt)
			_, _ = fmt.Fprintf(conn, "* OK [UIDVALIDITY %d] UIDs valid\r\n", uv)
			_, _ = fmt.Fprintf(conn, "* OK [UIDNEXT %d] Predicted next UID\r\n", nextUID)
			if cmd == "EXAMINE" {
				_, _ = fmt.Fprintf(conn, "%s OK [READ-ONLY] EXAMINE completed\r\n", tag)
			} else {
				_, _ = fmt.Fprintf(conn, "%s OK [READ-WRITE] SELECT completed\r\n", tag)
			}
		case "IDLE":
			s.mu.Lock()
			s.idleConn = conn
			s.mu.Unlock()
			inIdle = true
			idleTag = tag
			_, _ = fmt.Fprint(conn, "+ idling\r\n")
		case "UID":
			// UID FETCH <set> (...)
			sub := strings.SplitN(args, " ", 3)
			if len(sub) >= 3 && strings.EqualFold(sub[0], "FETCH") {
				s.handleFetch(conn, tag, true, sub[1], sub[2])
			} else {
				_, _ = fmt.Fprintf(conn, "%s OK\r\n", tag)
			}
		case "FETCH":
			sub := strings.SplitN(args, " ", 2)
			if len(sub) == 2 {
				s.handleFetch(conn, tag, false, sub[0], sub[1])
			} else {
				_, _ = fmt.Fprintf(conn, "%s OK\r\n", tag)
			}
		case "LOGOUT":
			_, _ = fmt.Fprint(conn, "* BYE logging out\r\n")
			_, _ = fmt.Fprintf(conn, "%s OK LOGOUT completed\r\n", tag)
			return
		default:
			_, _ = fmt.Fprintf(conn, "%s OK\r\n", tag)
		}
	}
}

func (s *fakeIMAPServer) handleFetch(conn net.Conn, tag string, byUID bool, setStr, items string) {
	upper := strings.ToUpper(items)
	wantsBody := strings.Contains(upper, "BODY")
	isPeek := strings.Contains(upper, "BODY.PEEK")

	s.mu.Lock()
	if wantsBody {
		if isPeek {
			s.usedPeek = true
		} else {
			s.usedNonPeek = true
		}
	}
	// Copy matching messages in reverse order intentionally to verify out-of-order FETCH handling!
	type row struct {
		seq int
		msg *fakeIMAPMsg
	}
	var matched []row
	for idx, m := range s.msgs {
		num := uint32(idx + 1)
		if byUID {
			num = m.uid
		}
		if matchSet(setStr, num) {
			if wantsBody && !isPeek {
				m.seen = true
			}
			matched = append(matched, row{seq: idx + 1, msg: m})
		}
	}
	s.mu.Unlock()

	for i := len(matched) - 1; i >= 0; i-- {
		r := matched[i]
		var buf bytes.Buffer
		fmt.Fprintf(&buf, "* %d FETCH (UID %d", r.seq, r.msg.uid)
		if strings.Contains(upper, "INTERNALDATE") {
			fmt.Fprintf(&buf, " INTERNALDATE \"%s\"", r.msg.internalDate.UTC().Format("02-Jan-2006 15:04:05 +0000"))
		}
		if strings.Contains(upper, "RFC822.SIZE") {
			fmt.Fprintf(&buf, " RFC822.SIZE %d", len(r.msg.raw))
		}
		if wantsBody {
			fmt.Fprintf(&buf, " BODY[] {%d}\r\n%s", len(r.msg.raw), r.msg.raw)
		}
		buf.WriteString(")\r\n")
		_, _ = conn.Write(buf.Bytes())
	}
	_, _ = fmt.Fprintf(conn, "%s OK FETCH completed\r\n", tag)
}

func matchSet(setStr string, num uint32) bool {
	for _, part := range strings.Split(setStr, ",") {
		if strings.Contains(part, ":") {
			bounds := strings.SplitN(part, ":", 2)
			lo, _ := strconv.Atoi(bounds[0])
			hi := int(^uint32(0) >> 1)
			if bounds[1] != "*" {
				hi, _ = strconv.Atoi(bounds[1])
			}
			if int(num) >= lo && int(num) <= hi {
				return true
			}
		} else {
			n, _ := strconv.Atoi(part)
			if uint32(n) == num {
				return true
			}
		}
	}
	return false
}

func TestWorkerRealTimeIDLEAndReadOnlyGuarantee(t *testing.T) {
	now := time.Now().UTC()
	// Pre-populate one old email (2 hours old -> must NOT be replayed) and one non-contiguous UID gap.
	oldEmail := &fakeIMAPMsg{
		uid:          10,
		internalDate: now.Add(-2 * time.Hour),
		raw:          "From: Security <noreply@old.example.com>\r\nSubject: Old Code\r\n\r\nYour verification code is 111111.",
	}
	fakeSrv := startFakeIMAPServer(t, []*fakeIMAPMsg{oldEmail})

	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "test-master-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	_, err = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{
			{
				ID:       "acc_test",
				Version:  1,
				Name:     "Test Edu Mail",
				Email:    "student@whpu.edu.cn",
				IMAPHost: "127.0.0.1",
				IMAPPort: fakeSrv.port(),
				UseTLS:   false,
				AuthType: config.AuthPassword,
				Password: "secret",
				Mailbox:  "INBOX",
				Enabled:  true,
			},
		}
		return nil
	})
	if err != nil {
		t.Fatalf("Update config: %v", err)
	}

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()

	gotCh := make(chan otp.IngestRequest, 4)
	idleReady := make(chan struct{}, 1)
	mgr := NewManager(
		cfgStore,
		otpStore,
		nil,
		func(req otp.IngestRequest) {
			otpStore.Add(req)
			gotCh <- req
		},
		func(st AccountStatus) {
			if st.State == StateIdle {
				select {
				case idleReady <- struct{}{}:
				default:
				}
			}
		},
	)
	mgr.SyncFromConfig()
	defer mgr.Stop()

	select {
	case <-idleReady:
	case <-time.After(5 * time.Second):
		t.Fatalf("worker did not enter IDLE in time; status=%+v", mgr.StatusOf("acc_test"))
	}

	// Old email must NOT have triggered an OTP.
	if items, _ := otpStore.List("", true); len(items) != 0 {
		t.Fatalf("old email should not be replayed on startup, got %+v", items)
	}

	// Push a brand-new message with non-contiguous UID=42 while worker is in IDLE.
	fakeSrv.pushNewMessage(&fakeIMAPMsg{
		uid:          42,
		internalDate: time.Now().UTC(),
		raw:          "From: Cloudflare <no-reply@notify.cloudflare.com>\r\nSubject: Verify login\r\n\r\nYour verification code is 839201.",
	})

	select {
	case req := <-gotCh:
		if req.Code != "839201" || req.Issuer != "Cloudflare" {
			t.Fatalf("unexpected extracted OTP: %+v", req)
		}
	case <-time.After(5 * time.Second):
		t.Fatalf("IDLE real-time push timed out")
	}

	// Verify strict read-only invariants: EXAMINE used, SELECT RW never used, BODY.PEEK used, message stays unseen.
	fakeSrv.mu.Lock()
	usedExamine := fakeSrv.usedExamine
	usedSelectRW := fakeSrv.usedSelectRW
	usedPeek := fakeSrv.usedPeek
	usedNonPeek := fakeSrv.usedNonPeek
	var seenUID uint32
	for _, m := range fakeSrv.msgs {
		if m.seen {
			seenUID = m.uid
		}
	}
	fakeSrv.mu.Unlock()

	if !usedExamine || usedSelectRW {
		t.Fatalf("expected EXAMINE only (usedExamine=%v usedSelectRW=%v)", usedExamine, usedSelectRW)
	}
	if !usedPeek || usedNonPeek {
		t.Fatalf("expected BODY.PEEK only (usedPeek=%v usedNonPeek=%v)", usedPeek, usedNonPeek)
	}
	if seenUID != 0 {
		t.Fatalf("message UID=%d was marked Seen!", seenUID)
	}

	// Verify TestConnection helper against the same fake server.
	cfg := cfgStore.Get()
	msg, err := TestConnection(context.Background(), cfg.Accounts[0], "", nil, cfgStore)
	if err != nil || !strings.Contains(msg, "IDLE") {
		t.Fatalf("TestConnection failed: msg=%q err=%v", msg, err)
	}
}

func TestWorkerCancelsPromptlyWhenIMAPServerHangsDuringLogin(t *testing.T) {
	// Start a TCP listener that sends IMAP greeting banner then hangs forever on LOGIN.
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen hung imap: %v", err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = fmt.Fprint(conn, "* OK HungIMAP Ready\r\n")
				// Read LOGIN line and intentionally never reply until connection closes.
				buf := make([]byte, 256)
				for {
					if _, err := conn.Read(buf); err != nil {
						return
					}
				}
			}(c)
		}
	}()

	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "hung-test-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	_, _ = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{
			{
				ID:       "acc_hung",
				Version:  1,
				Name:     "Hung Server",
				Email:    "a@example.com",
				IMAPHost: "127.0.0.1",
				IMAPPort: ln.Addr().(*net.TCPAddr).Port,
				UseTLS:   false,
				AuthType: config.AuthPassword,
				Password: "pw",
				Enabled:  true,
			},
		}
		return nil
	})

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	mgr := NewManager(cfgStore, otpStore, nil, nil, nil)
	mgr.SyncFromConfig()

	// Wait briefly so worker dials and blocks inside LOGIN, then Stop() MUST finish promptly (<2s).
	time.Sleep(150 * time.Millisecond)
	stopped := make(chan struct{})
	go func() {
		mgr.Stop()
		close(stopped)
	}()
	select {
	case <-stopped:
	case <-time.After(2 * time.Second):
		t.Fatalf("mgr.Stop() hung while worker was blocked in IMAP LOGIN")
	}
}

func TestWaitsForServerGreetingBeforeSendingLogin(t *testing.T) {
	// Emulate QQ Mail's XMIMAP4Server: delays initial "* OK" greeting and silently drops
	// any command pipelined by the client before the greeting is transmitted.
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen strict imap: %v", err)
	}
	defer ln.Close()

	var mu sync.Mutex
	sawPremature := false

	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				// Drain and discard any premature bytes sent during the 80ms pre-greeting window.
				_ = conn.SetReadDeadline(time.Now().Add(80 * time.Millisecond))
				discard := make([]byte, 512)
				if n, _ := conn.Read(discard); n > 0 {
					mu.Lock()
					sawPremature = true
					mu.Unlock()
				}
				_ = conn.SetReadDeadline(time.Time{})

				_, _ = fmt.Fprint(conn, "* OK [CAPABILITY IMAP4 IMAP4rev1 ID AUTH=PLAIN AUTH=LOGIN] StrictQQMail Ready\r\n")
				br := bufio.NewReader(conn)
				for {
					line, err := br.ReadString('\n')
					if err != nil {
						return
					}
					line = strings.TrimRight(line, "\r\n")
					parts := strings.SplitN(line, " ", 3)
					if len(parts) < 2 {
						continue
					}
					tag, cmd := parts[0], strings.ToUpper(parts[1])
					switch cmd {
					case "LOGIN":
						_, _ = fmt.Fprintf(conn, "%s OK LOGIN completed\r\n", tag)
					case "CAPABILITY":
						_, _ = fmt.Fprint(conn, "* CAPABILITY IMAP4rev1 IDLE ID\r\n")
						_, _ = fmt.Fprintf(conn, "%s OK CAPABILITY completed\r\n", tag)
					case "EXAMINE":
						_, _ = fmt.Fprint(conn, "* 0 EXISTS\r\n* OK [UIDVALIDITY 1] ok\r\n")
						_, _ = fmt.Fprintf(conn, "%s OK [READ-ONLY] EXAMINE completed\r\n", tag)
					case "IDLE":
						_, _ = fmt.Fprint(conn, "+ idling\r\n")
						for {
							l2, err := br.ReadString('\n')
							if err != nil {
								return
							}
							if strings.EqualFold(strings.TrimSpace(l2), "DONE") {
								_, _ = fmt.Fprintf(conn, "%s OK IDLE terminated\r\n", tag)
								break
							}
						}
					case "LOGOUT":
						_, _ = fmt.Fprintf(conn, "%s OK LOGOUT\r\n", tag)
						return
					default:
						_, _ = fmt.Fprintf(conn, "%s OK\r\n", tag)
					}
				}
			}(c)
		}
	}()

	acc := config.EmailAccount{
		ID:       "acc_strict_qq",
		Version:  1,
		Name:     "Strict QQ",
		Email:    "123456@qq.com",
		IMAPHost: "127.0.0.1",
		IMAPPort: ln.Addr().(*net.TCPAddr).Port,
		UseTLS:   false,
		AuthType: config.AuthPassword,
		Password: "authcode16chars",
		Mailbox:  "INBOX",
		Enabled:  true,
	}

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	msg, err := TestConnection(ctx, acc, "", nil, nil)
	if err != nil {
		t.Fatalf("TestConnection failed against strict greeting server: %v", err)
	}
	if !strings.Contains(msg, "IDLE") {
		t.Fatalf("expected IDLE capability detected after LOGIN, got %q", msg)
	}

	// Also verify background Worker connects and enters IDLE without premature pipelining.
	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "strict-test-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	_, err = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{acc}
		return nil
	})
	if err != nil {
		t.Fatalf("Update config: %v", err)
	}
	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	idleReady := make(chan struct{}, 1)
	mgr := NewManager(cfgStore, otpStore, nil, nil, func(st AccountStatus) {
		if st.State == StateIdle {
			select {
			case idleReady <- struct{}{}:
			default:
			}
		}
	})
	mgr.SyncFromConfig()
	defer mgr.Stop()

	select {
	case <-idleReady:
	case <-time.After(2 * time.Second):
		t.Fatalf("worker failed to reach IDLE on strict greeting server; status=%+v", mgr.StatusOf(acc.ID))
	}

	mu.Lock()
	premature := sawPremature
	mu.Unlock()
	if premature {
		t.Fatalf("client sent IMAP bytes before receiving server greeting")
	}
}

func TestGreetingWaitRespectsContextCancel(t *testing.T) {
	// Blackhole TCP listener that accepts connection and never sends a greeting.
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen blackhole: %v", err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				buf := make([]byte, 64)
				for {
					if _, err := conn.Read(buf); err != nil {
						return
					}
				}
			}(c)
		}
	}()

	acc := config.EmailAccount{
		Email:    "a@qq.com",
		IMAPHost: "127.0.0.1",
		IMAPPort: ln.Addr().(*net.TCPAddr).Port,
		UseTLS:   false,
		AuthType: config.AuthPassword,
		Password: "pw",
	}

	ctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
	defer cancel()
	start := time.Now()
	_, err = TestConnection(ctx, acc, "", nil, nil)
	if err == nil {
		t.Fatalf("expected error from silent blackhole server")
	}
	if time.Since(start) > 1500*time.Millisecond {
		t.Fatalf("greeting wait did not abort promptly on context cancel: elapsed=%v", time.Since(start))
	}
}


