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
	ln                     net.Listener
	mu                     sync.Mutex
	uidValidity            uint32
	msgs                   []*fakeIMAPMsg
	enableJunk             bool
	junkUIDValidity        uint32
	junkMsgs               []*fakeIMAPMsg
	junkStoredSeenUIDs     []uint32
	failNextJunkSelects    int
	failNextInboxSelects   int
	failInboxAfterJunkFail bool
	maxActiveConns         int
	activeConns            int
	connCount              int
	inboxSelectCount       int
	inboxFetchCount        int
	usedExamine            bool
	usedSelectRW           bool
	usedPeek               bool
	usedNonPeek            bool
	serverForceReadOnly    bool
	suppressPushOnExamine  bool
	staleViewUntilReselect bool
	storedSeenUIDs         []uint32
	idleConn               net.Conn
	idleConnReadOnly       bool
	junkIdleConn           net.Conn
	junkIdleConnReadOnly   bool
	dropNextConns          int
	greetingDelay          time.Duration
}

func (s *fakeIMAPServer) dropIdleConn() bool {
	s.mu.Lock()
	conn := s.idleConn
	s.mu.Unlock()
	if conn == nil {
		return false
	}
	_ = conn.Close()
	return true
}

func (s *fakeIMAPServer) addMessageSilently(msg *fakeIMAPMsg) {
	s.mu.Lock()
	s.msgs = append(s.msgs, msg)
	s.mu.Unlock()
}

func (s *fakeIMAPServer) addJunkMessageSilently(msg *fakeIMAPMsg) {
	s.mu.Lock()
	s.junkMsgs = append(s.junkMsgs, msg)
	s.mu.Unlock()
}

func startFakeIMAPServer(t *testing.T, initial []*fakeIMAPMsg) *fakeIMAPServer {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen fake imap: %v", err)
	}
	srv := &fakeIMAPServer{
		ln:              ln,
		uidValidity:     1001,
		junkUIDValidity: 2002,
		msgs:            initial,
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
	suppress := s.suppressPushOnExamine && s.idleConnReadOnly
	s.mu.Unlock()
	if conn != nil && !suppress {
		_, _ = fmt.Fprintf(conn, "* %d EXISTS\r\n", count)
	}
}

func (s *fakeIMAPServer) pushJunkMessage(msg *fakeIMAPMsg) {
	s.mu.Lock()
	s.junkMsgs = append(s.junkMsgs, msg)
	count := len(s.junkMsgs)
	conn := s.junkIdleConn
	suppress := s.suppressPushOnExamine && s.junkIdleConnReadOnly
	s.mu.Unlock()
	if conn != nil && !suppress {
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
	defer func() {
		s.mu.Lock()
		s.activeConns--
		if s.idleConn == conn {
			s.idleConn = nil
		}
		if s.junkIdleConn == conn {
			s.junkIdleConn = nil
		}
		s.mu.Unlock()
		_ = conn.Close()
	}()
	s.mu.Lock()
	if s.maxActiveConns > 0 && s.activeConns >= s.maxActiveConns {
		s.activeConns++
		s.mu.Unlock()
		_, _ = fmt.Fprint(conn, "* BYE too many concurrent connections\r\n")
		return
	}
	s.activeConns++
	s.connCount++
	dropNow := false
	if s.dropNextConns > 0 {
		s.dropNextConns--
		dropNow = true
	}
	delay := s.greetingDelay
	s.mu.Unlock()
	if delay > 0 {
		time.Sleep(delay)
	}
	if dropNow {
		return
	}
	_, _ = fmt.Fprint(conn, "* OK [CAPABILITY IMAP4rev1 IDLE ID SPECIAL-USE] FakeIMAP Ready\r\n")
	br := bufio.NewReader(conn)
	inIdle := false
	idleTag := ""
	selectedJunk := false
	selectedReadOnly := false
	visibleCount := -1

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
				if s.junkIdleConn == conn {
					s.junkIdleConn = nil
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
		case "LIST":
			s.mu.Lock()
			hasJunk := s.enableJunk
			s.mu.Unlock()
			_, _ = fmt.Fprint(conn, "* LIST () \"/\" \"INBOX\"\r\n")
			if hasJunk {
				_, _ = fmt.Fprint(conn, "* LIST (\\Junk) \"/\" \"Junk\"\r\n")
			}
			_, _ = fmt.Fprintf(conn, "%s OK LIST completed\r\n", tag)
		case "STATUS":
			s.mu.Lock()
			isJunk := strings.Contains(strings.ToLower(args), "junk")
			list := s.msgs
			uv := s.uidValidity
			if isJunk {
				list = s.junkMsgs
				uv = s.junkUIDValidity
			}
			cnt := len(list)
			var nextUID uint32 = 1
			for _, m := range list {
				if m.uid >= nextUID {
					nextUID = m.uid + 1
				}
			}
			s.mu.Unlock()
			mbName := "INBOX"
			if isJunk {
				mbName = "Junk"
			}
			_, _ = fmt.Fprintf(conn, "* STATUS \"%s\" (MESSAGES %d UIDNEXT %d UIDVALIDITY %d)\r\n", mbName, cnt, nextUID, uv)
			_, _ = fmt.Fprintf(conn, "%s OK STATUS completed\r\n", tag)
		case "EXAMINE", "SELECT":
			s.mu.Lock()
			wantJunk := strings.Contains(strings.ToLower(args), "junk")
			if wantJunk && s.failNextJunkSelects > 0 {
				s.failNextJunkSelects--
				if s.failInboxAfterJunkFail {
					s.failInboxAfterJunkFail = false
					s.failNextInboxSelects++
				}
				s.mu.Unlock()
				_, _ = fmt.Fprintf(conn, "%s NO temporary junk select failure\r\n", tag)
				continue
			}
			if !wantJunk && s.failNextInboxSelects > 0 {
				s.failNextInboxSelects--
				s.mu.Unlock()
				_, _ = fmt.Fprintf(conn, "%s NO temporary inbox select failure\r\n", tag)
				continue
			}
			selectedJunk = wantJunk
			selectedReadOnly = cmd == "EXAMINE"
			if !selectedJunk {
				s.inboxSelectCount++
			}
			if cmd == "EXAMINE" {
				s.usedExamine = true
			} else {
				s.usedSelectRW = true
			}
			list := s.msgs
			uv := s.uidValidity
			if selectedJunk {
				list = s.junkMsgs
				uv = s.junkUIDValidity
			}
			cnt := len(list)
			visibleCount = cnt
			var nextUID uint32 = 1
			for _, m := range list {
				if m.uid >= nextUID {
					nextUID = m.uid + 1
				}
			}
			s.mu.Unlock()
			_, _ = fmt.Fprintf(conn, "* %d EXISTS\r\n", cnt)
			_, _ = fmt.Fprintf(conn, "* OK [UIDVALIDITY %d] UIDs valid\r\n", uv)
			_, _ = fmt.Fprintf(conn, "* OK [UIDNEXT %d] Predicted next UID\r\n", nextUID)
			s.mu.Lock()
			forceRO := s.serverForceReadOnly
			s.mu.Unlock()
			if cmd == "EXAMINE" || forceRO {
				_, _ = fmt.Fprintf(conn, "%s OK [READ-ONLY] %s completed\r\n", tag, cmd)
			} else {
				_, _ = fmt.Fprintf(conn, "%s OK [READ-WRITE] SELECT completed\r\n", tag)
			}
		case "IDLE":
			s.mu.Lock()
			if selectedJunk {
				s.junkIdleConn = conn
				s.junkIdleConnReadOnly = selectedReadOnly
			} else {
				s.idleConn = conn
				s.idleConnReadOnly = selectedReadOnly
			}
			s.mu.Unlock()
			inIdle = true
			idleTag = tag
			_, _ = fmt.Fprint(conn, "+ idling\r\n")
		case "UID":
			// UID FETCH <set> (...) or UID STORE <set> +FLAGS.SILENT (\Seen)
			sub := strings.SplitN(args, " ", 3)
			if len(sub) >= 3 && strings.EqualFold(sub[0], "FETCH") {
				s.handleFetch(conn, tag, true, sub[1], sub[2], selectedJunk, visibleCount)
			} else if len(sub) >= 3 && strings.EqualFold(sub[0], "STORE") {
				s.handleUIDStore(conn, tag, sub[1], sub[2], selectedJunk)
			} else {
				_, _ = fmt.Fprintf(conn, "%s OK\r\n", tag)
			}
		case "FETCH":
			sub := strings.SplitN(args, " ", 2)
			if len(sub) == 2 {
				s.handleFetch(conn, tag, false, sub[0], sub[1], selectedJunk, visibleCount)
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

func (s *fakeIMAPServer) handleFetch(conn net.Conn, tag string, byUID bool, setStr, items string, isJunk bool, visibleCount int) {
	upper := strings.ToUpper(items)
	wantsBody := strings.Contains(upper, "BODY")
	isPeek := strings.Contains(upper, "BODY.PEEK")

	s.mu.Lock()
	if !isJunk {
		s.inboxFetchCount++
	}
	if wantsBody {
		if isPeek {
			s.usedPeek = true
		} else {
			s.usedNonPeek = true
		}
	}
	srcMsgs := s.msgs
	if isJunk {
		srcMsgs = s.junkMsgs
	}
	if s.staleViewUntilReselect && visibleCount >= 0 && visibleCount < len(srcMsgs) {
		srcMsgs = srcMsgs[:visibleCount]
	}
	// Copy matching messages in reverse order intentionally to verify out-of-order FETCH handling!
	type row struct {
		seq int
		msg *fakeIMAPMsg
	}
	var matched []row
	for idx, m := range srcMsgs {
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
			rawBody := r.msg.raw
			if strings.Contains(upper, "<0.") {
				fmt.Fprintf(&buf, " BODY[]<0> {%d}\r\n%s", len(rawBody), rawBody)
			} else {
				fmt.Fprintf(&buf, " BODY[] {%d}\r\n%s", len(rawBody), rawBody)
			}
		}
		buf.WriteString(")\r\n")
		_, _ = conn.Write(buf.Bytes())
	}
	_, _ = fmt.Fprintf(conn, "%s OK FETCH completed\r\n", tag)
}

func (s *fakeIMAPServer) handleUIDStore(conn net.Conn, tag, setStr, args string, isJunk bool) {
	upper := strings.ToUpper(args)
	if strings.Contains(upper, "\\SEEN") {
		s.mu.Lock()
		srcMsgs := s.msgs
		if isJunk {
			srcMsgs = s.junkMsgs
		}
		for _, m := range srcMsgs {
			if matchSet(setStr, m.uid) {
				m.seen = true
				if isJunk {
					s.junkStoredSeenUIDs = append(s.junkStoredSeenUIDs, m.uid)
				} else {
					s.storedSeenUIDs = append(s.storedSeenUIDs, m.uid)
				}
			}
		}
		s.mu.Unlock()
	}
	_, _ = fmt.Fprintf(conn, "%s OK STORE completed\r\n", tag)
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
		func(req otp.IngestRequest) otp.AddResult {
			res := otpStore.Add(req)
			gotCh <- req
			return res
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

func TestIMAPMarkReadModesAndNonOTPSafety(t *testing.T) {
	t.Run("on_extract marks ONLY authentic OTP UID and keeps promo & normal emails unseen", func(t *testing.T) {
		fakeSrv := startFakeIMAPServer(t, nil)
		dir := t.TempDir()
		t.Setenv("FY1OTP_MASTER_KEY", "mr-extract-key")
		cfgStore, err := config.OpenStore(dir)
		if err != nil {
			t.Fatalf("OpenStore: %v", err)
		}
		_, err = cfgStore.Update(func(c *config.ServerConfig) error {
			c.Accounts = []config.EmailAccount{{
				ID:           "acc_mr_ext",
				Version:      1,
				Name:         "QQ Test",
				Email:        "u@qq.com",
				IMAPHost:     "127.0.0.1",
				IMAPPort:     fakeSrv.port(),
				UseTLS:       false,
				AuthType:     config.AuthPassword,
				Password:     "pw",
				Mailbox:      "INBOX",
				MarkReadMode: config.MarkReadOnExtract,
				Enabled:      true,
			}}
			return nil
		})
		if err != nil {
			t.Fatalf("Update: %v", err)
		}

		otpStore := otp.NewStore(300, nil)
		defer otpStore.Close()
		idleReady := make(chan struct{}, 1)
		gotCh := make(chan otp.Entry, 4)
		mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
			res := otpStore.Add(req)
			if res.Accepted && !res.Duplicate {
				gotCh <- res.Entry
			}
			return res
		}, func(st AccountStatus) {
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
		case <-time.After(3 * time.Second):
			t.Fatalf("did not enter IDLE")
		}

		now := time.Now().UTC()
		// UID 101: ordinary email (no code)
		fakeSrv.pushNewMessage(&fakeIMAPMsg{
			uid:          101,
			internalDate: now,
			raw:          "From: Boss <boss@company.com>\r\nSubject: Weekly update\r\n\r\nLet's meet tomorrow.",
		})
		// UID 102: promotional discount email (display-only, NOT AutoMarkEligible)
		fakeSrv.pushNewMessage(&fakeIMAPMsg{
			uid:          102,
			internalDate: now,
			raw:          "From: Deals <deals@shop.example.com>\r\nSubject: Weekend Sale\r\n\r\nUse discount code: 482910 at checkout.",
		})
		// UID 103: authentic OTP email
		fakeSrv.pushNewMessage(&fakeIMAPMsg{
			uid:          103,
			internalDate: now,
			raw:          "From: GitHub <noreply@github.com>\r\nSubject: Verify device\r\n\r\nYour verification code is 739104.",
		})

		// Wait until UID 103 OTP arrives (promo 102 may also arrive first).
		deadline := time.After(4 * time.Second)
		got103 := false
		for !got103 {
			select {
			case e := <-gotCh:
				if e.Code == "739104" {
					got103 = true
				}
			case <-deadline:
				t.Fatalf("timed out waiting for OTP 739104")
			}
		}
		time.Sleep(150 * time.Millisecond)

		fakeSrv.mu.Lock()
		defer fakeSrv.mu.Unlock()
		if !fakeSrv.usedSelectRW || !fakeSrv.usedPeek || fakeSrv.usedNonPeek {
			t.Fatalf("expected SELECT RW + BODY.PEEK only: selectRW=%v peek=%v nonPeek=%v",
				fakeSrv.usedSelectRW, fakeSrv.usedPeek, fakeSrv.usedNonPeek)
		}
		if len(fakeSrv.storedSeenUIDs) != 1 || fakeSrv.storedSeenUIDs[0] != 103 {
			t.Fatalf("expected ONLY UID 103 marked seen, got %v", fakeSrv.storedSeenUIDs)
		}
		for _, m := range fakeSrv.msgs {
			if m.uid == 103 && !m.seen {
				t.Fatalf("UID 103 should be seen")
			}
			if m.uid != 103 && m.seen {
				t.Fatalf("non-OTP UID %d was wrongly marked seen!", m.uid)
			}
		}
	})

	t.Run("on_used waits for matching AccountVersion EnqueueMarkRead and wakes IDLE", func(t *testing.T) {
		fakeSrv := startFakeIMAPServer(t, nil)
		dir := t.TempDir()
		t.Setenv("FY1OTP_MASTER_KEY", "mr-used-key")
		cfgStore, err := config.OpenStore(dir)
		if err != nil {
			t.Fatalf("OpenStore: %v", err)
		}
		_, err = cfgStore.Update(func(c *config.ServerConfig) error {
			c.Accounts = []config.EmailAccount{{
				ID:           "acc_mr_used",
				Version:      2,
				Name:         "Outlook Test",
				Email:        "u@outlook.com",
				IMAPHost:     "127.0.0.1",
				IMAPPort:     fakeSrv.port(),
				UseTLS:       false,
				AuthType:     config.AuthPassword,
				Password:     "pw",
				Mailbox:      "INBOX",
				MarkReadMode: config.MarkReadOnUsed,
				Enabled:      true,
			}}
			return nil
		})
		if err != nil {
			t.Fatalf("Update: %v", err)
		}

		otpStore := otp.NewStore(300, nil)
		defer otpStore.Close()
		idleReady := make(chan struct{}, 1)
		gotCh := make(chan otp.Entry, 4)
		mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
			res := otpStore.Add(req)
			if res.Accepted && !res.Duplicate {
				gotCh <- res.Entry
			}
			return res
		}, func(st AccountStatus) {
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
		case <-time.After(3 * time.Second):
			t.Fatalf("did not enter IDLE")
		}

		now := time.Now().UTC()
		// UID 204: promotional / order confirmation emails (not AutoMarkEligible -> must NOT get MailRef in on_used mode!)
		fakeSrv.pushNewMessage(&fakeIMAPMsg{
			uid:          204,
			internalDate: now,
			raw:          "From: Orders <orders@shop.example.com>\r\nSubject: Receipt\r\n\r\nOrder confirmation: 482910. Thank you for shopping.",
		})
		// UID 205: authentic OTP email
		fakeSrv.pushNewMessage(&fakeIMAPMsg{
			uid:          205,
			internalDate: now,
			raw:          "From: Cloudflare <no-reply@cloudflare.com>\r\nSubject: Verify\r\n\r\nYour verification code is 551199.",
		})

		var entry otp.Entry
		var promoEntry *otp.Entry
		deadlineWait := time.After(3 * time.Second)
		for entry.Code == "" {
			select {
			case e := <-gotCh:
				if e.Code == "482910" {
					cp := e
					promoEntry = &cp
				}
				if e.Code == "551199" {
					entry = e
				}
			case <-deadlineWait:
				t.Fatalf("timed out waiting for OTP")
			}
		}
		if promoEntry != nil && promoEntry.MailRef != nil {
			t.Fatalf("non-AutoMarkEligible promo email MUST NOT carry MailRef in on_used mode: %+v", promoEntry.MailRef)
		}
		if entry.MailRef == nil || entry.MailRef.IMAPUID != 205 || entry.MailRef.AccountVersion != 2 {
			t.Fatalf("unexpected MailRef: %+v", entry.MailRef)
		}

		// Must remain unseen BEFORE mark-used!
		time.Sleep(150 * time.Millisecond)
		fakeSrv.mu.Lock()
		beforeCount := len(fakeSrv.storedSeenUIDs)
		fakeSrv.mu.Unlock()
		if beforeCount != 0 {
			t.Fatalf("expected 0 STORE before MarkUsed, got %d", beforeCount)
		}

		// Stale version EnqueueMarkRead must be rejected!
		staleRef := *entry.MailRef
		staleRef.AccountVersion = 1
		if mgr.EnqueueMarkRead(staleRef) {
			t.Fatalf("stale AccountVersion should have been rejected")
		}

		// Valid EnqueueMarkRead wakes IDLE and marks UID 205 seen.
		if !mgr.EnqueueMarkRead(*entry.MailRef) {
			t.Fatalf("expected EnqueueMarkRead to accept valid ref")
		}
		deadline := time.Now().Add(3 * time.Second)
		for time.Now().Before(deadline) {
			fakeSrv.mu.Lock()
			done := len(fakeSrv.storedSeenUIDs) == 1 && fakeSrv.storedSeenUIDs[0] == 205
			fakeSrv.mu.Unlock()
			if done {
				return
			}
			time.Sleep(30 * time.Millisecond)
		}
		t.Fatalf("timed out waiting for UID 205 to be marked seen after EnqueueMarkRead")
	})

	t.Run("server read-only downgrade extracts OTP without issuing STORE", func(t *testing.T) {
		fakeSrv := startFakeIMAPServer(t, nil)
		fakeSrv.serverForceReadOnly = true
		dir := t.TempDir()
		t.Setenv("FY1OTP_MASTER_KEY", "mr-ro-key")
		cfgStore, _ := config.OpenStore(dir)
		_, _ = cfgStore.Update(func(c *config.ServerConfig) error {
			c.Accounts = []config.EmailAccount{{
				ID:           "acc_mr_ro",
				Version:      1,
				Name:         "RO Server",
				Email:        "u@edu.cn",
				IMAPHost:     "127.0.0.1",
				IMAPPort:     fakeSrv.port(),
				UseTLS:       false,
				AuthType:     config.AuthPassword,
				Password:     "pw",
				Mailbox:      "INBOX",
				MarkReadMode: config.MarkReadOnExtract,
				Enabled:      true,
			}}
			return nil
		})
		otpStore := otp.NewStore(300, nil)
		defer otpStore.Close()
		idleReady := make(chan struct{}, 1)
		gotCh := make(chan otp.Entry, 2)
		mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
			res := otpStore.Add(req)
			if res.Accepted && !res.Duplicate {
				gotCh <- res.Entry
			}
			return res
		}, func(st AccountStatus) {
			if st.State == StateIdle {
				select {
				case idleReady <- struct{}{}:
				default:
				}
			}
		})
		mgr.SyncFromConfig()
		defer mgr.Stop()

		<-idleReady
		fakeSrv.pushNewMessage(&fakeIMAPMsg{
			uid:          301,
			internalDate: time.Now().UTC(),
			raw:          "From: SSO <sso@edu.cn>\r\nSubject: 登录验证码\r\n\r\n您的验证码是 908172。",
		})
		select {
		case e := <-gotCh:
			if e.Code != "908172" {
				t.Fatalf("unexpected code: %q", e.Code)
			}
		case <-time.After(3 * time.Second):
			t.Fatalf("timed out waiting for OTP")
		}
		time.Sleep(120 * time.Millisecond)
		fakeSrv.mu.Lock()
		nStored := len(fakeSrv.storedSeenUIDs)
		fakeSrv.mu.Unlock()
		if nStored != 0 {
			t.Fatalf("expected 0 STORE when server downgraded mailbox to READ-ONLY, got %d", nStored)
		}
	})
}

func TestIMAPGlobalSpamDiscoverySyncAndMarkRead(t *testing.T) {
	origInterval := imapSpamCheckInterval
	imapSpamCheckInterval = 80 * time.Millisecond
	t.Cleanup(func() { imapSpamCheckInterval = origInterval })

	fakeSrv := startFakeIMAPServer(t, nil)
	fakeSrv.enableJunk = true

	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "imap-spam-test-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	_, err = cfgStore.Update(func(c *config.ServerConfig) error {
		// MonitorSpam defaults to true when nil!
		c.Accounts = []config.EmailAccount{{
			ID:           "acc_spam",
			Version:      1,
			Name:         "QQ Mail",
			Email:        "u@qq.com",
			IMAPHost:     "127.0.0.1",
			IMAPPort:     fakeSrv.port(),
			UseTLS:       false,
			AuthType:     config.AuthPassword,
			Password:     "pw",
			Mailbox:      "INBOX",
			MarkReadMode: config.MarkReadOnUsed,
			Enabled:      true,
		}}
		return nil
	})
	if err != nil {
		t.Fatalf("Update: %v", err)
	}

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	idleReady := make(chan struct{}, 1)
	gotCh := make(chan otp.Entry, 4)
	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		res := otpStore.Add(req)
		if res.Accepted && !res.Duplicate {
			gotCh <- res.Entry
		}
		return res
	}, func(st AccountStatus) {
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
	case <-time.After(3 * time.Second):
		t.Fatalf("worker did not reach IDLE")
	}

	// Push an OTP directly into the Junk mailbox (not INBOX).
	fakeSrv.pushJunkMessage(&fakeIMAPMsg{
		uid:          501,
		internalDate: time.Now().UTC(),
		raw:          "From: Gitee <noreply@gitee.com>\r\nSubject: 登录验证码\r\n\r\n您的验证码是 718293，5分钟内有效。",
	})

	var entry otp.Entry
	select {
	case entry = <-gotCh:
	case <-time.After(3 * time.Second):
		t.Fatalf("timed out waiting for OTP from Junk mailbox")
	}
	if entry.Code != "718293" || !entry.FromSpam || !strings.Contains(entry.SourceLabel, "垃圾箱") {
		t.Fatalf("unexpected spam OTP entry: %+v", entry)
	}
	if entry.MailRef == nil || entry.MailRef.Mailbox != "Junk" || entry.MailRef.IMAPUID != 501 {
		t.Fatalf("unexpected spam MailRef: %+v", entry.MailRef)
	}

	// Trigger on_used mark-read -> must mark UID 501 seen inside Junk without touching INBOX!
	if !mgr.EnqueueMarkRead(*entry.MailRef) {
		t.Fatalf("EnqueueMarkRead rejected spam MailRef")
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		fakeSrv.mu.Lock()
		ok := len(fakeSrv.junkStoredSeenUIDs) == 1 && fakeSrv.junkStoredSeenUIDs[0] == 501
		fakeSrv.mu.Unlock()
		if ok {
			return
		}
		time.Sleep(30 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for Junk UID 501 to be marked seen")
}

func TestIMAPSpamTransientSelectFailureRetriesAndExtracts(t *testing.T) {
	origInterval := imapSpamCheckInterval
	imapSpamCheckInterval = 60 * time.Millisecond
	t.Cleanup(func() { imapSpamCheckInterval = origInterval })

	fakeSrv := startFakeIMAPServer(t, nil)
	fakeSrv.mu.Lock()
	fakeSrv.enableJunk = true
	// Simulate a strict IMAP server that allows only 1 concurrent connection -> exercises single-connection fallback!
	fakeSrv.maxActiveConns = 1
	fakeSrv.mu.Unlock()

	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "imap-spam-retry-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	_, err = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{{
			ID:       "acc_spam_retry",
			Version:  1,
			Name:     "QQ Retry",
			Email:    "u@qq.com",
			IMAPHost: "127.0.0.1",
			IMAPPort: fakeSrv.port(),
			UseTLS:   false,
			AuthType: config.AuthPassword,
			Password: "pw",
			Mailbox:  "INBOX",
			Enabled:  true,
		}}
		return nil
	})
	if err != nil {
		t.Fatalf("Update: %v", err)
	}

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	idleReady := make(chan struct{}, 1)
	gotCh := make(chan otp.Entry, 4)
	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		res := otpStore.Add(req)
		if res.Accepted && !res.Duplicate {
			gotCh <- res.Entry
		}
		return res
	}, func(st AccountStatus) {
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
	case <-time.After(3 * time.Second):
		t.Fatalf("worker did not reach IDLE")
	}

	// Inject transient failure for the FIRST incremental SELECT Junk, then push a Junk OTP.
	// STATUS never changes again after this push; the next poll MUST still retry SELECT and extract it once!
	fakeSrv.mu.Lock()
	fakeSrv.failNextJunkSelects = 1
	fakeSrv.mu.Unlock()
	fakeSrv.pushJunkMessage(&fakeIMAPMsg{
		uid:          601,
		internalDate: time.Now().UTC(),
		raw:          "From: Gitee <noreply@gitee.com>\r\nSubject: 登录验证码\r\n\r\n您的验证码是 824619，5分钟内有效。",
	})

	select {
	case e := <-gotCh:
		if e.Code != "824619" || !e.FromSpam {
			t.Fatalf("unexpected extracted OTP after transient Junk SELECT failure: %+v", e)
		}
	case <-time.After(3 * time.Second):
		t.Fatalf("timed out: Junk OTP was permanently missed after transient SELECT failure")
	}

	// Ensure no duplicate ingestion on subsequent polls.
	select {
	case dup := <-gotCh:
		t.Fatalf("unexpected duplicate Junk OTP ingested: %+v", dup)
	case <-time.After(220 * time.Millisecond):
	}
}

func TestIMAPRestorePrimaryFailurePropagatesAndReconnects(t *testing.T) {
	origInterval := imapSpamCheckInterval
	imapSpamCheckInterval = 60 * time.Millisecond
	t.Cleanup(func() { imapSpamCheckInterval = origInterval })

	t.Run("restore primary failure after Junk SELECT failure exits session and reconnects", func(t *testing.T) {
		fakeSrv := startFakeIMAPServer(t, nil)
		fakeSrv.mu.Lock()
		fakeSrv.enableJunk = true
		fakeSrv.maxActiveConns = 1
		fakeSrv.mu.Unlock()

		dir := t.TempDir()
		t.Setenv("FY1OTP_MASTER_KEY", "imap-restore-1")
		cfgStore, _ := config.OpenStore(dir)
		_, _ = cfgStore.Update(func(c *config.ServerConfig) error {
			c.Accounts = []config.EmailAccount{{
				ID:       "acc_restore_1",
				Version:  1,
				Name:     "Restore Test 1",
				Email:    "u@qq.com",
				IMAPHost: "127.0.0.1",
				IMAPPort: fakeSrv.port(),
				UseTLS:   false,
				AuthType: config.AuthPassword,
				Password: "pw",
				Mailbox:  "INBOX",
				Enabled:  true,
			}}
			return nil
		})
		otpStore := otp.NewStore(300, nil)
		defer otpStore.Close()
		idleReady := make(chan struct{}, 4)
		mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
			return otpStore.Add(req)
		}, func(st AccountStatus) {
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
		case <-time.After(3 * time.Second):
			t.Fatalf("worker did not reach initial IDLE")
		}

		// Record connection count, arm Junk SELECT failure + immediate subsequent INBOX restore failure,
		// push a Junk message so the next spam check triggers SELECT Junk -> fails -> restore INBOX -> fails,
		// and verify the real background worker exits the broken session and reconnects cleanly!
		fakeSrv.mu.Lock()
		beforeConns := fakeSrv.connCount
		fakeSrv.failNextJunkSelects = 1
		fakeSrv.failInboxAfterJunkFail = true
		fakeSrv.mu.Unlock()
		fakeSrv.pushJunkMessage(&fakeIMAPMsg{
			uid:          651,
			internalDate: time.Now().UTC(),
			raw:          "From: Gitee <noreply@gitee.com>\r\nSubject: 登录验证码\r\n\r\n您的验证码是 271828，5分钟内有效。",
		})

		deadline := time.Now().Add(4 * time.Second)
		for time.Now().Before(deadline) {
			fakeSrv.mu.Lock()
			reconnected := fakeSrv.connCount > beforeConns
			fakeSrv.mu.Unlock()
			if reconnected {
				return
			}
			time.Sleep(40 * time.Millisecond)
		}
		fakeSrv.mu.Lock()
		afterConns := fakeSrv.connCount
		fakeSrv.mu.Unlock()
		t.Fatalf("expected worker to tear down and reconnect after restore failure following Junk SELECT failure (before=%d after=%d)", beforeConns, afterConns)
	})

	t.Run("restore primary failure after on_used Junk mark-read exits session and reconnects", func(t *testing.T) {
		fakeSrv := startFakeIMAPServer(t, nil)
		fakeSrv.mu.Lock()
		fakeSrv.enableJunk = true
		fakeSrv.maxActiveConns = 1
		fakeSrv.mu.Unlock()

		dir := t.TempDir()
		t.Setenv("FY1OTP_MASTER_KEY", "imap-restore-2")
		cfgStore, _ := config.OpenStore(dir)
		_, _ = cfgStore.Update(func(c *config.ServerConfig) error {
			c.Accounts = []config.EmailAccount{{
				ID:           "acc_restore_2",
				Version:      1,
				Name:         "Restore Test 2",
				Email:        "u@qq.com",
				IMAPHost:     "127.0.0.1",
				IMAPPort:     fakeSrv.port(),
				UseTLS:       false,
				AuthType:     config.AuthPassword,
				Password:     "pw",
				Mailbox:      "INBOX",
				MarkReadMode: config.MarkReadOnUsed,
				Enabled:      true,
			}}
			return nil
		})
		otpStore := otp.NewStore(300, nil)
		defer otpStore.Close()
		idleReady := make(chan struct{}, 4)
		gotCh := make(chan otp.Entry, 4)
		mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
			res := otpStore.Add(req)
			if res.Accepted && !res.Duplicate {
				gotCh <- res.Entry
			}
			return res
		}, func(st AccountStatus) {
			if st.State == StateIdle {
				select {
				case idleReady <- struct{}{}:
				default:
				}
			}
		})
		mgr.SyncFromConfig()
		defer mgr.Stop()

		<-idleReady
		fakeSrv.pushJunkMessage(&fakeIMAPMsg{
			uid:          701,
			internalDate: time.Now().UTC(),
			raw:          "From: Gitee <noreply@gitee.com>\r\nSubject: 登录验证码\r\n\r\n您的验证码是 314159，5分钟内有效。",
		})

		var entry otp.Entry
		select {
		case entry = <-gotCh:
		case <-time.After(3 * time.Second):
			t.Fatalf("timed out waiting for Junk OTP")
		}

		// Record current connection count, fail next INBOX SELECT (triggered when restoring primary after Junk mark-read!),
		// then enqueue on_used mark-read and verify worker exits broken session and reconnects (connCount increases)!
		fakeSrv.mu.Lock()
		beforeConns := fakeSrv.connCount
		fakeSrv.failNextInboxSelects = 1
		fakeSrv.mu.Unlock()

		if !mgr.EnqueueMarkRead(*entry.MailRef) {
			t.Fatalf("EnqueueMarkRead rejected")
		}

		deadline := time.Now().Add(4 * time.Second)
		for time.Now().Before(deadline) {
			fakeSrv.mu.Lock()
			reconnected := fakeSrv.connCount > beforeConns
			fakeSrv.mu.Unlock()
			if reconnected {
				return
			}
			time.Sleep(40 * time.Millisecond)
		}
		fakeSrv.mu.Lock()
		afterConns := fakeSrv.connCount
		fakeSrv.mu.Unlock()
		t.Fatalf("expected worker to tear down and reconnect after primary restore failure (before=%d after=%d)", beforeConns, afterConns)
	})
}

func TestIMAPFastSingleFetchInboxAndDedicatedJunkIDLE(t *testing.T) {
	fakeSrv := startFakeIMAPServer(t, nil)
	fakeSrv.enableJunk = true

	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "imap-fast-idle-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	_, err = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{{
			ID:       "acc_fast",
			Version:  1,
			Name:     "Outlook Fast",
			Email:    "u@outlook.com",
			IMAPHost: "127.0.0.1",
			IMAPPort: fakeSrv.port(),
			UseTLS:   false,
			AuthType: config.AuthPassword,
			Password: "pw",
			Mailbox:  "INBOX",
			Enabled:  true,
		}}
		return nil
	})
	if err != nil {
		t.Fatalf("Update: %v", err)
	}

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	idleReady := make(chan struct{}, 2)
	gotCh := make(chan otp.Entry, 4)
	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		res := otpStore.Add(req)
		if res.Accepted && !res.Duplicate {
			gotCh <- res.Entry
		}
		return res
	}, func(st AccountStatus) {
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
	case <-time.After(3 * time.Second):
		t.Fatalf("worker did not reach IDLE")
	}

	// Wait briefly until dedicated Junk IDLE connection is also idling.
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		fakeSrv.mu.Lock()
		bothIdle := fakeSrv.idleConn != nil && fakeSrv.junkIdleConn != nil
		fakeSrv.mu.Unlock()
		if bothIdle {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}

	fakeSrv.mu.Lock()
	selBefore := fakeSrv.inboxSelectCount
	fetchBefore := fakeSrv.inboxFetchCount
	junkReady := fakeSrv.junkIdleConn != nil
	fakeSrv.mu.Unlock()
	if !junkReady {
		t.Fatalf("expected dedicated Junk IDLE connection to be active")
	}

	// 1. Push INBOX OTP via unilateral * EXISTS -> MUST take 0 extra SELECTs and ONLY 1 UID FETCH!
	fakeSrv.pushNewMessage(&fakeIMAPMsg{
		uid:          801,
		internalDate: time.Now().UTC(),
		raw:          "From: Cloudflare <no-reply@cloudflare.com>\r\nSubject: Verification code\r\n\r\nYour verification code is 135792.",
	})
	select {
	case e := <-gotCh:
		if e.Code != "135792" || e.FromSpam {
			t.Fatalf("unexpected INBOX OTP: %+v", e)
		}
	case <-time.After(2 * time.Second):
		t.Fatalf("timed out waiting for fast INBOX OTP")
	}

	fakeSrv.mu.Lock()
	selAfter := fakeSrv.inboxSelectCount
	fetchAfter := fakeSrv.inboxFetchCount
	fakeSrv.mu.Unlock()
	if selAfter != selBefore {
		t.Fatalf("expected 0 redundant SELECT INBOX on IDLE wake, got %d extra", selAfter-selBefore)
	}
	if fetchAfter-fetchBefore != 1 {
		t.Fatalf("expected 1 combined UID FETCH on IDLE wake, got %d fetches", fetchAfter-fetchBefore)
	}

	// 2. Push Junk OTP -> dedicated Junk IDLE delivers immediately without touching INBOX SELECT!
	fakeSrv.pushJunkMessage(&fakeIMAPMsg{
		uid:          901,
		internalDate: time.Now().UTC(),
		raw:          "From: Gitee <noreply@gitee.com>\r\nSubject: 登录验证码\r\n\r\n您的验证码是 246801。",
	})
	select {
	case e := <-gotCh:
		if e.Code != "246801" || !e.FromSpam || !strings.Contains(e.SourceLabel, "垃圾箱") {
			t.Fatalf("unexpected dedicated Junk IDLE OTP: %+v", e)
		}
	case <-time.After(2 * time.Second):
		t.Fatalf("timed out waiting for instant dedicated Junk IDLE OTP")
	}
}

func TestIMAPCheckNowWakesDedicatedJunkIDLE(t *testing.T) {
	fakeSrv := startFakeIMAPServer(t, nil)
	fakeSrv.enableJunk = true

	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "imap-checknow-junk-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	_, err = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{{
			ID:       "acc_junk_wake",
			Version:  1,
			Name:     "Junk Wake Test",
			Email:    "u@qq.com",
			IMAPHost: "127.0.0.1",
			IMAPPort: fakeSrv.port(),
			UseTLS:   false,
			AuthType: config.AuthPassword,
			Password: "pw",
			Mailbox:  "INBOX",
			Enabled:  true,
		}}
		return nil
	})
	if err != nil {
		t.Fatalf("Update: %v", err)
	}

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	gotCh := make(chan otp.Entry, 4)
	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		res := otpStore.Add(req)
		if res.Accepted && !res.Duplicate {
			gotCh <- res.Entry
		}
		return res
	}, nil)
	mgr.SyncFromConfig()
	defer mgr.Stop()

	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		fakeSrv.mu.Lock()
		ready := fakeSrv.idleConn != nil && fakeSrv.junkIdleConn != nil
		fakeSrv.mu.Unlock()
		if ready {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}

	// Deliver OTP to Junk WITHOUT unilateral * EXISTS; manual CheckNow must wake Junk IDLE too.
	fakeSrv.addJunkMessageSilently(&fakeIMAPMsg{
		uid:          910,
		internalDate: time.Now().UTC(),
		raw:          "From: GitHub <noreply@github.com>\r\nSubject: Verification code\r\n\r\nYour verification code is 778899.",
	})
	if !mgr.CheckNow("acc_junk_wake") {
		t.Fatalf("CheckNow returned false")
	}

	select {
	case e := <-gotCh:
		if e.Code != "778899" || !e.FromSpam {
			t.Fatalf("unexpected Junk OTP on manual wake: %+v", e)
		}
	case <-time.After(1500 * time.Millisecond):
		t.Fatalf("CheckNow failed to wake dedicated Junk IDLE connection")
	}
}

func TestIMAPRoutineIdleEOFSilentFastReconnect(t *testing.T) {
	fakeSrv := startFakeIMAPServer(t, nil)

	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "imap-eof-silent-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	_, err = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{{
			ID:       "acc_eof",
			Version:  1,
			Name:     "EOF Test",
			Email:    "u@qq.com",
			IMAPHost: "127.0.0.1",
			IMAPPort: fakeSrv.port(),
			UseTLS:   false,
			AuthType: config.AuthPassword,
			Password: "pw",
			Mailbox:  "INBOX",
			Enabled:  true,
		}}
		return nil
	})
	if err != nil {
		t.Fatalf("Update: %v", err)
	}

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	var (
		stMu     sync.Mutex
		statuses []AccountStatus
	)
	idleCh := make(chan struct{}, 8)
	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		return otpStore.Add(req)
	}, func(st AccountStatus) {
		stMu.Lock()
		statuses = append(statuses, st)
		stMu.Unlock()
		if st.State == StateIdle {
			select {
			case idleCh <- struct{}{}:
			default:
			}
		}
	})
	mgr.SyncFromConfig()
	defer mgr.Stop()

	select {
	case <-idleCh:
	case <-time.After(3 * time.Second):
		t.Fatalf("worker did not reach initial IDLE")
	}

	// Clear recorded statuses after initial connect, then drop the IDLE TCP socket (EOF).
	stMu.Lock()
	statuses = nil
	stMu.Unlock()

	if !fakeSrv.dropIdleConn() {
		t.Fatalf("expected active idleConn to drop")
	}

	select {
	case <-idleCh:
	case <-time.After(1500 * time.Millisecond):
		t.Fatalf("worker did not silently fast-reconnect after routine IDLE EOF within 1.5s")
	}

	stMu.Lock()
	snap := append([]AccountStatus(nil), statuses...)
	stMu.Unlock()
	for _, st := range snap {
		if st.State == StateReconnecting || st.LastError != "" {
			t.Fatalf("expected silent fast reconnect on first routine IDLE EOF, but saw state=%s err=%q", st.State, st.LastError)
		}
	}
}

func TestIMAPBackoffResetAndConsecutiveFailureHonesty(t *testing.T) {
	oldHealthy := imapHealthySessionThreshold
	oldMin := imapSilentReconnectMinDelay
	oldJitter := imapSilentReconnectJitter
	oldGrace := imapSilentReconnectGrace
	oldInitBackoff := imapInitialReconnectBackoff
	oldMaxBackoff := imapMaxReconnectBackoff
	imapHealthySessionThreshold = 80 * time.Millisecond
	imapSilentReconnectMinDelay = 15 * time.Millisecond
	imapSilentReconnectJitter = 10 * time.Millisecond
	imapSilentReconnectGrace = 120 * time.Millisecond
	imapInitialReconnectBackoff = 60 * time.Millisecond
	imapMaxReconnectBackoff = 400 * time.Millisecond
	t.Cleanup(func() {
		imapHealthySessionThreshold = oldHealthy
		imapSilentReconnectMinDelay = oldMin
		imapSilentReconnectJitter = oldJitter
		imapSilentReconnectGrace = oldGrace
		imapInitialReconnectBackoff = oldInitBackoff
		imapMaxReconnectBackoff = oldMaxBackoff
	})

	fakeSrv := startFakeIMAPServer(t, nil)
	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "imap-backoff-honesty-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	_, err = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{{
			ID:       "acc_backoff",
			Version:  1,
			Name:     "Backoff Test",
			Email:    "u@qq.com",
			IMAPHost: "127.0.0.1",
			IMAPPort: fakeSrv.port(),
			UseTLS:   false,
			AuthType: config.AuthPassword,
			Password: "pw",
			Mailbox:  "INBOX",
			Enabled:  true,
		}}
		return nil
	})
	if err != nil {
		t.Fatalf("Update: %v", err)
	}

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	var (
		stMu     sync.Mutex
		statuses []AccountStatus
	)
	idleCh := make(chan struct{}, 16)
	reconnCh := make(chan AccountStatus, 16)
	connCh := make(chan AccountStatus, 16)
	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		return otpStore.Add(req)
	}, func(st AccountStatus) {
		stMu.Lock()
		statuses = append(statuses, st)
		stMu.Unlock()
		switch st.State {
		case StateIdle:
			select {
			case idleCh <- struct{}{}:
			default:
			}
		case StateReconnecting:
			select {
			case reconnCh <- st:
			default:
			}
		case StateConnecting:
			select {
			case connCh <- st:
			default:
			}
		}
	})
	mgr.SyncFromConfig()
	defer mgr.Stop()

	waitForFakeIdleConn := func(label string) {
		t.Helper()
		dl := time.Now().Add(2 * time.Second)
		for time.Now().Before(dl) {
			fakeSrv.mu.Lock()
			ok := fakeSrv.idleConn != nil
			fakeSrv.mu.Unlock()
			if ok {
				return
			}
			time.Sleep(10 * time.Millisecond)
		}
		t.Fatalf("%s: timed out waiting for fakeSrv.idleConn", label)
	}

	waitForFakeIdleConn("initial IDLE")

	// 1. Repeat 3 consecutive healthy-session EOF cycles: backoff and silent budget MUST reset each time.
	for cycle := 1; cycle <= 3; cycle++ {
		time.Sleep(100 * time.Millisecond) // > imapHealthySessionThreshold (80ms)
		stMu.Lock()
		statuses = nil
		stMu.Unlock()
		fakeSrv.mu.Lock()
		connsBefore := fakeSrv.connCount
		fakeSrv.mu.Unlock()

		start := time.Now()
		if !fakeSrv.dropIdleConn() {
			t.Fatalf("cycle %d: expected active idleConn", cycle)
		}
		dl := time.Now().Add(1 * time.Second)
		for time.Now().Before(dl) {
			fakeSrv.mu.Lock()
			reconnected := fakeSrv.connCount > connsBefore && fakeSrv.idleConn != nil
			fakeSrv.mu.Unlock()
			if reconnected {
				break
			}
			time.Sleep(10 * time.Millisecond)
		}
		fakeSrv.mu.Lock()
		ok := fakeSrv.connCount > connsBefore && fakeSrv.idleConn != nil
		fakeSrv.mu.Unlock()
		if !ok {
			t.Fatalf("cycle %d: silent reconnect did not recover promptly", cycle)
		}
		if elapsed := time.Since(start); elapsed > 500*time.Millisecond {
			t.Fatalf("cycle %d: reconnect took %v (backoff likely escalated instead of resetting)", cycle, elapsed)
		}
		stMu.Lock()
		snap := append([]AccountStatus(nil), statuses...)
		stMu.Unlock()
		for _, st := range snap {
			if st.State == StateReconnecting || st.LastError != "" {
				t.Fatalf("cycle %d: unexpected visible error on healthy-session EOF: %+v", cycle, st)
			}
		}
	}

	// 2. When immediate silent reconnect fails (server drops next connection before greeting),
	// worker MUST honestly surface StateReconnecting with readable Chinese EOF message.
	time.Sleep(100 * time.Millisecond)
	fakeSrv.mu.Lock()
	fakeSrv.dropNextConns = 1
	fakeSrv.mu.Unlock()
	if !fakeSrv.dropIdleConn() {
		t.Fatalf("expected active idleConn before failure test")
	}
	select {
	case st := <-reconnCh:
		if !strings.Contains(st.LastError, "EOF") || !strings.Contains(st.LastError, "重连") {
			t.Fatalf("expected readable Chinese EOF disconnect message, got %q", st.LastError)
		}
	case <-time.After(2 * time.Second):
		t.Fatalf("expected StateReconnecting when silent reconnect failed")
	}

	// Wait until worker recovers to IDLE again.
	waitForFakeIdleConn("recover after outage")

	// 3. When silent reconnect stalls longer than imapSilentReconnectGrace (120ms),
	// worker MUST honestly transition to StateConnecting instead of pretending to stay IDLE.
	time.Sleep(100 * time.Millisecond)
	// Drain connCh before arming greeting delay.
	for len(connCh) > 0 {
		<-connCh
	}
	fakeSrv.mu.Lock()
	fakeSrv.greetingDelay = 250 * time.Millisecond
	fakeSrv.mu.Unlock()
	if !fakeSrv.dropIdleConn() {
		t.Fatalf("expected active idleConn before grace timeout test")
	}
	select {
	case st := <-connCh:
		if st.State != StateConnecting {
			t.Fatalf("expected StateConnecting after grace timeout, got %s", st.State)
		}
	case <-time.After(1 * time.Second):
		t.Fatalf("expected honest StateConnecting transition when silent reconnect stalled")
	}
	fakeSrv.mu.Lock()
	fakeSrv.greetingDelay = 0
	fakeSrv.mu.Unlock()
}

func TestIMAPCheckAllNowWakesAllEnabledOnly(t *testing.T) {
	srv1 := startFakeIMAPServer(t, nil)
	srv1.enableJunk = true
	srv2 := startFakeIMAPServer(t, nil)

	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "imap-checkall-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	_, err = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{
			{
				ID:       "acc_all_1",
				Version:  1,
				Name:     "Account 1",
				Email:    "a1@qq.com",
				IMAPHost: "127.0.0.1",
				IMAPPort: srv1.port(),
				UseTLS:   false,
				AuthType: config.AuthPassword,
				Password: "pw",
				Mailbox:  "INBOX",
				Enabled:  true,
			},
			{
				ID:       "acc_all_2",
				Version:  1,
				Name:     "Account 2",
				Email:    "a2@163.com",
				IMAPHost: "127.0.0.1",
				IMAPPort: srv2.port(),
				UseTLS:   false,
				AuthType: config.AuthPassword,
				Password: "pw",
				Mailbox:  "INBOX",
				Enabled:  true,
			},
			{
				ID:       "acc_all_disabled",
				Version:  1,
				Name:     "Disabled Account",
				Email:    "off@qq.com",
				IMAPHost: "127.0.0.1",
				IMAPPort: srv2.port(),
				UseTLS:   false,
				AuthType: config.AuthPassword,
				Password: "pw",
				Mailbox:  "INBOX",
				Enabled:  false,
			},
		}
		return nil
	})
	if err != nil {
		t.Fatalf("Update: %v", err)
	}

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	gotCh := make(chan otp.Entry, 8)
	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		res := otpStore.Add(req)
		if res.Accepted && !res.Duplicate {
			gotCh <- res.Entry
		}
		return res
	}, nil)
	mgr.SyncFromConfig()
	defer mgr.Stop()

	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		srv1.mu.Lock()
		r1 := srv1.idleConn != nil && srv1.junkIdleConn != nil
		srv1.mu.Unlock()
		srv2.mu.Lock()
		r2 := srv2.idleConn != nil
		srv2.mu.Unlock()
		if r1 && r2 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}

	// Add messages silently (no * EXISTS) to srv1 Junk AND srv2 INBOX.
	srv1.addJunkMessageSilently(&fakeIMAPMsg{
		uid:          101,
		internalDate: time.Now().UTC(),
		raw:          "From: Steam <noreply@steampowered.com>\r\nSubject: Steam code\r\n\r\nYour verification code is 112233.",
	})
	srv2.addMessageSilently(&fakeIMAPMsg{
		uid:          201,
		internalDate: time.Now().UTC(),
		raw:          "From: OpenAI <noreply@openai.com>\r\nSubject: Login code\r\n\r\nYour verification code is 445566.",
	})

	triggered := mgr.CheckAllNow()
	if triggered != 2 {
		t.Fatalf("expected CheckAllNow to trigger 2 enabled workers, got %d", triggered)
	}

	seen := map[string]bool{}
	timeout := time.After(2 * time.Second)
	for len(seen) < 2 {
		select {
		case e := <-gotCh:
			seen[e.Code] = true
		case <-timeout:
			t.Fatalf("timed out waiting for both CheckAllNow OTPs, got=%v", seen)
		}
	}
	if !seen["112233"] || !seen["445566"] {
		t.Fatalf("missing expected OTPs, got=%v", seen)
	}
}

func TestIMAPQQMailUsesSelectPreservesUnreadAndRefreshesStaleJunkView(t *testing.T) {
	origSpamRefresh := imapSpamDedicatedRefreshInterval
	origUnreliableRefresh := imapUnreliableIdleRefreshInterval
	imapSpamDedicatedRefreshInterval = 80 * time.Millisecond
	imapUnreliableIdleRefreshInterval = 80 * time.Millisecond
	t.Cleanup(func() {
		imapSpamDedicatedRefreshInterval = origSpamRefresh
		imapUnreliableIdleRefreshInterval = origUnreliableRefresh
	})

	fakeSrv := startFakeIMAPServer(t, nil)
	fakeSrv.mu.Lock()
	fakeSrv.enableJunk = true
	fakeSrv.suppressPushOnExamine = true
	fakeSrv.staleViewUntilReselect = true
	fakeSrv.mu.Unlock()

	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "imap-qq-stale-junk-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	_, err = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{{
			ID:           "acc_qq_junk",
			Version:      1,
			Name:         "QQ Mail",
			Provider:     "qq",
			Email:        "1971775285@qq.com",
			IMAPHost:     "127.0.0.1",
			IMAPPort:     fakeSrv.port(),
			UseTLS:       false,
			AuthType:     config.AuthPassword,
			Password:     "pw",
			Mailbox:      "INBOX",
			MarkReadMode: config.MarkReadOff,
			Enabled:      true,
		}}
		return nil
	})
	if err != nil {
		t.Fatalf("Update: %v", err)
	}

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	gotCh := make(chan otp.Entry, 8)
	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		res := otpStore.Add(req)
		if res.Accepted && !res.Duplicate {
			gotCh <- res.Entry
		}
		return res
	}, nil)
	mgr.SyncFromConfig()
	defer mgr.Stop()

	dl := time.Now().Add(3 * time.Second)
	for time.Now().Before(dl) {
		fakeSrv.mu.Lock()
		ready := fakeSrv.idleConn != nil && fakeSrv.junkIdleConn != nil
		fakeSrv.mu.Unlock()
		if ready {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}

	// 1. Verify QQ Mail opened with SELECT (not EXAMINE) so server-side push is not suppressed.
	fakeSrv.mu.Lock()
	usedExamine := fakeSrv.usedExamine
	usedSelectRW := fakeSrv.usedSelectRW
	fakeSrv.mu.Unlock()
	if usedExamine || !usedSelectRW {
		t.Fatalf("expected QQ Mail to open with SELECT instead of EXAMINE (usedExamine=%v usedSelectRW=%v)", usedExamine, usedSelectRW)
	}

	// 2. Deliver Junk OTP silently (no * EXISTS, stale view until re-SELECT) -> must be picked up automatically!
	fakeSrv.addJunkMessageSilently(&fakeIMAPMsg{
		uid:          199,
		internalDate: time.Now().UTC(),
		raw:          "From: 方舟Ai <arcabox@dalao666.xyz>\r\nSubject: [方舟Ai] 邮箱验证码\r\n\r\n您的验证码是：793285，15 分钟后失效。",
	})
	// 3. Deliver INBOX OTP silently too (no * EXISTS, stale view until re-SELECT) -> must also be picked up automatically!
	fakeSrv.addMessageSilently(&fakeIMAPMsg{
		uid:          305,
		internalDate: time.Now().UTC(),
		raw:          "From: GitHub <noreply@github.com>\r\nSubject: Verify\r\n\r\nYour verification code is 642810.",
	})

	seen := map[string]otp.Entry{}
	timeout := time.After(2 * time.Second)
	for len(seen) < 2 {
		select {
		case e := <-gotCh:
			seen[e.Code] = e
		case <-timeout:
			t.Fatalf("timed out waiting for silent QQ Junk & INBOX OTPs (stale view), got=%v", seen)
		}
	}
	if !seen["793285"].FromSpam {
		t.Fatalf("expected 793285 to be flagged FromSpam, got %+v", seen["793285"])
	}
	if seen["642810"].FromSpam {
		t.Fatalf("expected 642810 to come from INBOX, got %+v", seen["642810"])
	}

	// 4. Verify strict unread safety despite opening with SELECT: BODY.PEEK only, 0 STORE, 0 seen messages!
	fakeSrv.mu.Lock()
	defer fakeSrv.mu.Unlock()
	if !fakeSrv.usedPeek || fakeSrv.usedNonPeek {
		t.Fatalf("expected BODY.PEEK only (usedPeek=%v usedNonPeek=%v)", fakeSrv.usedPeek, fakeSrv.usedNonPeek)
	}
	if len(fakeSrv.storedSeenUIDs) != 0 || len(fakeSrv.junkStoredSeenUIDs) != 0 {
		t.Fatalf("MarkReadOff must NEVER issue UID STORE \\Seen (inbox=%v junk=%v)", fakeSrv.storedSeenUIDs, fakeSrv.junkStoredSeenUIDs)
	}
	for _, m := range append(append([]*fakeIMAPMsg(nil), fakeSrv.msgs...), fakeSrv.junkMsgs...) {
		if m.seen {
			t.Fatalf("message UID=%d was marked seen under MarkReadOff!", m.uid)
		}
	}
}

func TestIMAPDedicatedJunkCursorSurvivesPrimaryReconnect(t *testing.T) {
	origMin := imapSilentReconnectMinDelay
	origJitter := imapSilentReconnectJitter
	imapSilentReconnectMinDelay = 15 * time.Millisecond
	imapSilentReconnectJitter = 5 * time.Millisecond
	t.Cleanup(func() {
		imapSilentReconnectMinDelay = origMin
		imapSilentReconnectJitter = origJitter
	})

	now := time.Now().UTC()
	fakeSrv := startFakeIMAPServer(t, nil)
	fakeSrv.mu.Lock()
	fakeSrv.enableJunk = true
	fakeSrv.junkMsgs = []*fakeIMAPMsg{
		{
			uid:          198,
			internalDate: now.Add(-2 * time.Hour),
			raw:          "From: Old <old@example.com>\r\nSubject: Old\r\n\r\nYour verification code is 111111.",
		},
	}
	fakeSrv.mu.Unlock()

	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "imap-junk-cursor-reconnect-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	_, err = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{{
			ID:       "acc_junk_cursor",
			Version:  1,
			Name:     "QQ Cursor Test",
			Provider: "qq",
			Email:    "u@qq.com",
			IMAPHost: "127.0.0.1",
			IMAPPort: fakeSrv.port(),
			UseTLS:   false,
			AuthType: config.AuthPassword,
			Password: "pw",
			Mailbox:  "INBOX",
			Enabled:  true,
		}}
		return nil
	})
	if err != nil {
		t.Fatalf("Update: %v", err)
	}

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	gotCh := make(chan otp.Entry, 4)
	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		res := otpStore.Add(req)
		if res.Accepted && !res.Duplicate {
			gotCh <- res.Entry
		}
		return res
	}, nil)
	mgr.SyncFromConfig()
	defer mgr.Stop()

	dl := time.Now().Add(3 * time.Second)
	for time.Now().Before(dl) {
		fakeSrv.mu.Lock()
		ready := fakeSrv.idleConn != nil && fakeSrv.junkIdleConn != nil
		fakeSrv.mu.Unlock()
		if ready {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}

	// Add a 4-minute-old Junk OTP with 15-minute validity (>2min startup catchup cap, still valid!).
	// Then drop the primary INBOX connection so the dedicated Junk loop restarts.
	// Because spamCursor MUST survive primary reconnect, the restarted Junk loop runs incremental
	// sync (isStartup=false) instead of truncating at maxStartupCatchupDur (2 min) and MUST extract 793285!
	fakeSrv.addJunkMessageSilently(&fakeIMAPMsg{
		uid:          199,
		internalDate: time.Now().UTC().Add(-4 * time.Minute),
		raw:          "From: 方舟Ai <arcabox@dalao666.xyz>\r\nSubject: [方舟Ai] 邮箱验证码\r\n\r\n您的验证码是：793285，15 分钟后失效。",
	})
	if !fakeSrv.dropIdleConn() {
		t.Fatalf("expected active primary idleConn")
	}

	select {
	case e := <-gotCh:
		if e.Code != "793285" || !e.FromSpam {
			t.Fatalf("unexpected OTP after reconnect: %+v", e)
		}
	case <-time.After(2 * time.Second):
		t.Fatalf("dedicated Junk cursor was lost on primary reconnect and skipped 4-minute-old valid OTP")
	}
}

func TestIMAPManualCheckRefreshesStaleSelectedView(t *testing.T) {
	fakeSrv := startFakeIMAPServer(t, nil)
	fakeSrv.mu.Lock()
	fakeSrv.enableJunk = true
	fakeSrv.staleViewUntilReselect = true
	fakeSrv.mu.Unlock()

	dir := t.TempDir()
	t.Setenv("FY1OTP_MASTER_KEY", "imap-manual-stale-key")
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	_, err = cfgStore.Update(func(c *config.ServerConfig) error {
		c.Accounts = []config.EmailAccount{{
			ID:       "acc_manual_stale",
			Version:  1,
			Name:     "Manual Stale Test",
			Email:    "u@example.com",
			IMAPHost: "127.0.0.1",
			IMAPPort: fakeSrv.port(),
			UseTLS:   false,
			AuthType: config.AuthPassword,
			Password: "pw",
			Mailbox:  "INBOX",
			Enabled:  true,
		}}
		return nil
	})
	if err != nil {
		t.Fatalf("Update: %v", err)
	}

	otpStore := otp.NewStore(300, nil)
	defer otpStore.Close()
	gotCh := make(chan otp.Entry, 4)
	mgr := NewManager(cfgStore, otpStore, nil, func(req otp.IngestRequest) otp.AddResult {
		res := otpStore.Add(req)
		if res.Accepted && !res.Duplicate {
			gotCh <- res.Entry
		}
		return res
	}, nil)
	mgr.SyncFromConfig()
	defer mgr.Stop()

	dl := time.Now().Add(3 * time.Second)
	for time.Now().Before(dl) {
		fakeSrv.mu.Lock()
		ready := fakeSrv.idleConn != nil && fakeSrv.junkIdleConn != nil
		fakeSrv.mu.Unlock()
		if ready {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}

	fakeSrv.addMessageSilently(&fakeIMAPMsg{
		uid:          401,
		internalDate: time.Now().UTC(),
		raw:          "From: Stripe <auth@stripe.com>\r\nSubject: Login\r\n\r\nYour verification code is 515253.",
	})
	fakeSrv.addJunkMessageSilently(&fakeIMAPMsg{
		uid:          402,
		internalDate: time.Now().UTC(),
		raw:          "From: Gitee <noreply@gitee.com>\r\nSubject: 登录验证码\r\n\r\n您的验证码是 616263，5分钟内有效。",
	})

	if !mgr.CheckNow("acc_manual_stale") {
		t.Fatalf("CheckNow returned false")
	}

	seen := map[string]bool{}
	timeout := time.After(2 * time.Second)
	for len(seen) < 2 {
		select {
		case e := <-gotCh:
			seen[e.Code] = true
		case <-timeout:
			t.Fatalf("CheckNow did not refresh stale selected mailbox views, got=%v", seen)
		}
	}
	if !seen["515253"] || !seen["616263"] {
		t.Fatalf("missing expected OTPs on manual stale-view check, got=%v", seen)
	}
}



