package mail

import (
	"context"
	"errors"
	"fmt"
	"math/rand/v2"
	"net"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/emersion/go-imap/v2"
	"github.com/emersion/go-imap/v2/imapclient"

	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/oauth"
	"github.com/fy1ng/fy1otp/internal/otp"
)

const (
	idleRenewInterval     = 10 * time.Minute
	pollFallbackInterval  = 5 * time.Second
	maxStartupCatchupMsgs = 5
	maxStartupCatchupDur  = 120 * time.Second
	maxFullFetchBytes     = 1024 * 1024 // >1 MiB uses partial BODY.PEEK[]<0.524288>
	maxProcessedUIDCache  = 512
)

// WorkerState describes the live connection state of one monitored email account.
type WorkerState string

const (
	StateDisabled     WorkerState = "disabled"
	StateConnecting   WorkerState = "connecting"
	StateIdle         WorkerState = "idle"
	StatePolling      WorkerState = "polling"
	StateReconnecting WorkerState = "reconnecting"
	StateAuthError    WorkerState = "auth_error"
)

// AccountStatus is the observable status snapshot broadcast to UI & WebSocket clients.
type AccountStatus struct {
	AccountID  string      `json:"accountId"`
	State      WorkerState `json:"state"`
	Mode       string      `json:"mode"` // "idle" | "polling" | ""
	LastError  string      `json:"lastError"`
	LastSyncAt *time.Time  `json:"lastSyncAt,omitempty"`
	UpdatedAt  time.Time   `json:"updatedAt"`
}

// cursorState isolates processed UIDs per (mailbox, UIDVALIDITY), decoupled from server UIDNEXT.
type cursorState struct {
	uidValidity      uint32
	lastProcessedUID imap.UID
	seenUIDs         map[imap.UID]struct{}
	initialized      bool
}

func (c *cursorState) reset(uidValidity uint32) {
	c.uidValidity = uidValidity
	c.lastProcessedUID = 0
	c.seenUIDs = make(map[imap.UID]struct{})
	c.initialized = false
}

func (c *cursorState) markSeen(uid imap.UID) {
	if c.seenUIDs == nil {
		c.seenUIDs = make(map[imap.UID]struct{})
	}
	c.seenUIDs[uid] = struct{}{}
	if uid > c.lastProcessedUID {
		c.lastProcessedUID = uid
	}
	if len(c.seenUIDs) > maxProcessedUIDCache {
		// Prune oldest UIDs safely below watermark.
		uids := make([]imap.UID, 0, len(c.seenUIDs))
		for u := range c.seenUIDs {
			uids = append(uids, u)
		}
		sort.Slice(uids, func(i, j int) bool { return uids[i] < uids[j] })
		for _, u := range uids[:len(uids)/2] {
			delete(c.seenUIDs, u)
		}
	}
}

func (c *cursorState) isSeen(uid imap.UID) bool {
	if c.seenUIDs == nil {
		return false
	}
	_, ok := c.seenUIDs[uid]
	return ok
}

// Worker owns the IMAP connection for a single account exclusively on one goroutine.
type Worker struct {
	mgr     *Manager
	account config.EmailAccount

	wakeCh chan struct{}
	cancel context.CancelFunc
	doneCh chan struct{}

	cursor cursorState
}

func newWorker(mgr *Manager, acc config.EmailAccount) *Worker {
	return &Worker{
		mgr:     mgr,
		account: acc,
		wakeCh:  make(chan struct{}, 1),
		doneCh:  make(chan struct{}),
	}
}

func (w *Worker) start(parent context.Context) {
	ctx, cancel := context.WithCancel(parent)
	w.cancel = cancel
	go func() {
		defer close(w.doneCh)
		w.run(ctx)
	}()
}

func (w *Worker) stop() {
	if w.cancel != nil {
		w.cancel()
	}
	<-w.doneCh
}

func (w *Worker) triggerCheck() {
	select {
	case w.wakeCh <- struct{}{}:
	default:
	}
}

func (w *Worker) effectiveProxy() string {
	if strings.TrimSpace(w.account.ProxyURL) != "" {
		return strings.TrimSpace(w.account.ProxyURL)
	}
	return strings.TrimSpace(w.mgr.globalProxy())
}

func (w *Worker) run(ctx context.Context) {
	backoff := 2 * time.Second
	const maxBackoff = 60 * time.Second

	for {
		if ctx.Err() != nil {
			return
		}

		w.mgr.setStatus(w.account.ID, StateConnecting, "", "")
		authErr, runErr := w.runSession(ctx)
		if ctx.Err() != nil {
			return
		}

		if authErr {
			// Halt reconnect storm until credentials are updated or manually retested.
			w.mgr.setStatus(w.account.ID, StateAuthError, "", runErr.Error())
			select {
			case <-ctx.Done():
				return
			case <-w.wakeCh:
				// User explicitly triggered check-now / retry.
				backoff = 2 * time.Second
				continue
			}
		}

		msg := ""
		if runErr != nil {
			msg = runErr.Error()
		}
		w.mgr.setStatus(w.account.ID, StateReconnecting, "", msg)

		// Jittered exponential backoff.
		jitter := time.Duration(rand.IntN(1000)) * time.Millisecond
		wait := backoff + jitter
		if backoff < maxBackoff {
			backoff *= 2
			if backoff > maxBackoff {
				backoff = maxBackoff
			}
		}

		timer := time.NewTimer(wait)
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-w.wakeCh:
			timer.Stop()
			backoff = 2 * time.Second
		case <-timer.C:
		}
	}
}

func (w *Worker) runSession(ctx context.Context) (isAuthError bool, err error) {
	// Acquire global dial semaphore so mass network recovery never stampedes.
	if err := w.mgr.acquireDial(ctx); err != nil {
		return false, err
	}
	client, conn, stopWatch, isAuth, err := w.connectAndAuth(ctx)
	w.mgr.releaseDial()
	if err != nil {
		return isAuth, err
	}
	defer func() {
		close(stopWatch)
		_ = client.Close()
		_ = conn.Close()
	}()

	mailbox := w.account.Mailbox
	if mailbox == "" {
		mailbox = "INBOX"
	}
	// Protocol-level read-only EXAMINE guarantees unread flags are never mutated.
	sel, err := client.Select(mailbox, &imap.SelectOptions{ReadOnly: true}).Wait()
	if err != nil {
		return isIMAPAuthFailure(err), fmt.Errorf("examine %s: %w", mailbox, err)
	}

	// Only apply bounded startup catch-up on initial connect (or UIDVALIDITY change inside syncMailbox).
	// Normal reconnects keep existing monotonic cursor and sync ALL valid messages received while offline.
	if err := w.syncMailbox(ctx, client, sel, !w.cursor.initialized); err != nil {
		return false, err
	}

	supportsIdle := client.Caps().Has(imap.CapIdle) || client.Caps().Has(imap.CapIMAP4rev2)
	if supportsIdle {
		return false, w.idleLoop(ctx, client, mailbox)
	}

	w.mgr.setStatus(w.account.ID, StatePolling, "polling", "")
	return false, w.pollLoop(ctx, client, mailbox)
}

func (w *Worker) connectAndAuth(ctx context.Context) (*imapclient.Client, net.Conn, chan struct{}, bool, error) {
	opts := &imapclient.Options{
		WordDecoder: WordDecoder(),
		UnilateralDataHandler: &imapclient.UnilateralDataHandler{
			Mailbox: func(data *imapclient.UnilateralDataMailbox) {
				if data != nil && data.NumMessages != nil {
					w.triggerCheck()
				}
			},
		},
	}

	authCtx, cancelAuth := context.WithTimeout(ctx, 25*time.Second)
	defer cancelAuth()

	client, conn, err := DialIMAP(authCtx, w.account.IMAPHost, w.account.IMAPPort, w.account.UseTLS, w.effectiveProxy(), opts)
	if err != nil {
		return nil, nil, nil, false, err
	}

	// Install cancellation watcher IMMEDIATELY after Dial so hung LOGIN/XOAUTH2/ID calls
	// abort cleanly when worker stops, switches mode, or hits auth timeout.
	stopWatch := make(chan struct{})
	authDone := make(chan struct{})
	go func() {
		select {
		case <-ctx.Done():
			_ = conn.SetDeadline(time.Now())
			_ = conn.Close()
		case <-authCtx.Done():
			// Only close on authCtx timeout if auth phase is still running.
			select {
			case <-authDone:
			default:
				_ = conn.SetDeadline(time.Now())
				_ = conn.Close()
			}
			// Keep listening for parent ctx cancellation for the rest of the session.
			select {
			case <-ctx.Done():
				_ = conn.SetDeadline(time.Now())
				_ = conn.Close()
			case <-stopWatch:
			}
		case <-stopWatch:
		}
	}()

	cleanupOnErr := func() {
		close(authDone)
		close(stopWatch)
		_ = client.Close()
		_ = conn.Close()
	}

	// Wait for the server's initial "* OK" greeting before issuing LOGIN/AUTHENTICATE;
	// strict servers such as QQ Mail (XMIMAP4Server) silently drop premature pipelined commands.
	if err := client.WaitGreeting(); err != nil {
		cleanupOnErr()
		if ctx.Err() != nil {
			return nil, nil, nil, false, ctx.Err()
		}
		return nil, nil, nil, false, fmt.Errorf("IMAP greeting failed: %w", err)
	}

	// Authenticate using password or OAuth2 XOAUTH2.
	switch w.account.AuthType {
	case config.AuthOAuthMicrosoft, config.AuthOAuthGoogle:
		tok, isAuthErr, err := w.ensureAccessToken(authCtx)
		if err != nil {
			cleanupOnErr()
			return nil, nil, nil, isAuthErr, err
		}
		if err := client.Authenticate(newXOAuth2Client(w.account.Email, tok)); err != nil {
			cleanupOnErr()
			if ctx.Err() != nil {
				return nil, nil, nil, false, ctx.Err()
			}
			return nil, nil, nil, isIMAPAuthFailure(err), fmt.Errorf("IMAP XOAUTH2 failed: %w", err)
		}
	default:
		if err := client.Login(w.account.Email, w.account.Password).Wait(); err != nil {
			cleanupOnErr()
			if ctx.Err() != nil {
				return nil, nil, nil, false, ctx.Err()
			}
			return nil, nil, nil, isIMAPAuthFailure(err), fmt.Errorf("IMAP login failed: %w", err)
		}
	}

	// Chinese NetEase (163/126/yeah.net) and some edu servers require RFC 2971 IMAP ID before SELECT/EXAMINE.
	if w.shouldSendID() && client.Caps().Has(imap.CapID) {
		_, _ = client.ID(&imap.IDData{
			Name:    "Fy1OTP",
			Version: "0.1.0",
			Vendor:  "Fy1ng",
		}).Wait()
	}

	close(authDone)
	return client, conn, stopWatch, false, nil
}

func (w *Worker) ensureAccessToken(ctx context.Context) (string, bool, error) {
	now := time.Now().Unix()
	if w.account.AccessToken != "" && w.account.TokenExpiry > now+90 {
		return w.account.AccessToken, false, nil
	}
	if w.account.RefreshToken == "" {
		return "", true, errors.New("OAuth token missing; please authorize this account")
	}
	provider := oauth.ProviderMicrosoft
	if w.account.AuthType == config.AuthOAuthGoogle {
		provider = oauth.ProviderGoogle
	}
	res, err := w.mgr.oauthMgr.RefreshSingleflight(
		ctx,
		w.account.ID,
		provider,
		w.account.OAuthClientID,
		w.account.RefreshToken,
		w.effectiveProxy(),
	)
	if err != nil {
		return "", oauth.IsAuthPermanentError(err), err
	}
	// Commit refreshed token with version guard so a stale worker never overwrites updated config.
	if _, err := w.mgr.cfgStore.UpdateAccountTokens(w.account.ID, w.account.Version, res.AccessToken, res.RefreshToken, res.ExpiresAt, false); err != nil {
		return "", false, err
	}
	w.account.AccessToken = res.AccessToken
	w.account.RefreshToken = res.RefreshToken
	w.account.TokenExpiry = res.ExpiresAt
	return res.AccessToken, false, nil
}

func (w *Worker) shouldSendID() bool {
	if w.account.SendIMAPID {
		return true
	}
	h := strings.ToLower(w.account.IMAPHost)
	return strings.HasSuffix(h, ".163.com") || strings.HasSuffix(h, ".126.com") || strings.HasSuffix(h, ".yeah.net")
}

func (w *Worker) idleLoop(ctx context.Context, client *imapclient.Client, mailbox string) error {
	for {
		if ctx.Err() != nil {
			return ctx.Err()
		}

		// Drain any already-queued wake signal by syncing before entering IDLE.
		select {
		case <-w.wakeCh:
			if err := w.refreshAndSync(ctx, client, mailbox); err != nil {
				return err
			}
			continue
		default:
		}

		idleCmd, err := client.Idle()
		if err != nil {
			return fmt.Errorf("enter IDLE: %w", err)
		}
		w.mgr.setStatus(w.account.ID, StateIdle, "idle", "")

		idleDone := make(chan error, 1)
		go func() {
			idleDone <- idleCmd.Wait()
		}()

		renewTimer := time.NewTimer(idleRenewInterval)
		var waitErr error
		select {
		case <-ctx.Done():
			renewTimer.Stop()
			_ = idleCmd.Close()
			<-idleDone
			return ctx.Err()
		case waitErr = <-idleDone:
			renewTimer.Stop()
			if waitErr != nil {
				return fmt.Errorf("IDLE terminated: %w", waitErr)
			}
		case <-w.wakeCh:
			renewTimer.Stop()
			if err := idleCmd.Close(); err != nil {
				return fmt.Errorf("close IDLE on wake: %w", err)
			}
			if err := <-idleDone; err != nil {
				return fmt.Errorf("wait IDLE after wake: %w", err)
			}
		case <-renewTimer.C:
			if err := idleCmd.Close(); err != nil {
				return fmt.Errorf("close IDLE on renew: %w", err)
			}
			if err := <-idleDone; err != nil {
				return fmt.Errorf("wait IDLE after renew: %w", err)
			}
		}

		if err := w.refreshAndSync(ctx, client, mailbox); err != nil {
			return err
		}
	}
}

func (w *Worker) pollLoop(ctx context.Context, client *imapclient.Client, mailbox string) error {
	ticker := time.NewTicker(pollFallbackInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-w.wakeCh:
			if err := w.refreshAndSync(ctx, client, mailbox); err != nil {
				return err
			}
		case <-ticker.C:
			if err := w.refreshAndSync(ctx, client, mailbox); err != nil {
				return err
			}
		}
	}
}

func (w *Worker) refreshAndSync(ctx context.Context, client *imapclient.Client, mailbox string) error {
	// Refresh mailbox state read-only to discover new UIDs cleanly.
	sel, err := client.Select(mailbox, &imap.SelectOptions{ReadOnly: true}).Wait()
	if err != nil {
		return fmt.Errorf("re-examine %s: %w", mailbox, err)
	}
	return w.syncMailbox(ctx, client, sel, false)
}

func (w *Worker) syncMailbox(ctx context.Context, client *imapclient.Client, sel *imap.SelectData, isStartup bool) error {
	if sel == nil {
		return nil
	}

	if w.cursor.uidValidity != sel.UIDValidity {
		w.cursor.reset(sel.UIDValidity)
		isStartup = true
	}

	if sel.NumMessages == 0 {
		w.cursor.initialized = true
		w.mgr.markSynced(w.account.ID)
		return nil
	}

	// Build bounded fetch set: on first startup/UIDVALIDITY reset inspect only the newest N messages;
	// on incremental sync fetch UIDs strictly greater than lastProcessedUID.
	var metaMsgs []*imapclient.FetchMessageBuffer
	var err error
	metaOpts := &imap.FetchOptions{
		UID:          true,
		InternalDate: true,
		RFC822Size:   true,
	}

	if isStartup || !w.cursor.initialized {
		startSeq := uint32(1)
		if sel.NumMessages > maxStartupCatchupMsgs {
			startSeq = sel.NumMessages - maxStartupCatchupMsgs + 1
		}
		var seqSet imap.SeqSet
		seqSet.AddRange(startSeq, sel.NumMessages)
		metaMsgs, err = client.Fetch(seqSet, metaOpts).Collect()
	} else {
		var uidSet imap.UIDSet
		uidSet.AddRange(w.cursor.lastProcessedUID+1, 0) // 0 means "*" (highest UID)
		metaMsgs, err = client.Fetch(uidSet, metaOpts).Collect()
	}
	if err != nil {
		return fmt.Errorf("fetch message metadata: %w", err)
	}

	// Sort deterministically by UID ascending regardless of out-of-order server FETCH responses.
	sort.Slice(metaMsgs, func(i, j int) bool { return metaMsgs[i].UID < metaMsgs[j].UID })

	now := time.Now()
	ttl := w.mgr.otpStore.TTL()
	catchupWindow := ttl
	if isStartup && catchupWindow > maxStartupCatchupDur {
		catchupWindow = maxStartupCatchupDur
	}

	var freshUIDs []imap.UID
	sizeByUID := make(map[imap.UID]int64, len(metaMsgs))
	dateByUID := make(map[imap.UID]time.Time, len(metaMsgs))

	for _, m := range metaMsgs {
		if m.UID == 0 {
			continue
		}
		if w.cursor.isSeen(m.UID) {
			continue
		}
		if !isStartup && m.UID <= w.cursor.lastProcessedUID {
			continue
		}
		// Always advance watermark past old messages without downloading their bodies.
		if !m.InternalDate.IsZero() && now.Sub(m.InternalDate) > catchupWindow {
			w.cursor.markSeen(m.UID)
			continue
		}
		freshUIDs = append(freshUIDs, m.UID)
		sizeByUID[m.UID] = m.RFC822Size
		dateByUID[m.UID] = m.InternalDate
	}

	for _, uid := range freshUIDs {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if err := w.fetchAndIngestOne(client, uid, sizeByUID[uid], dateByUID[uid]); err != nil {
			return err
		}
		w.cursor.markSeen(uid)
	}

	w.cursor.initialized = true
	w.mgr.markSynced(w.account.ID)
	return nil
}

func (w *Worker) fetchAndIngestOne(client *imapclient.Client, uid imap.UID, rfcSize int64, internalDate time.Time) error {
	section := &imap.FetchItemBodySection{
		Peek: true, // Never set \Seen flag
	}
	if rfcSize > maxFullFetchBytes {
		section.Partial = &imap.SectionPartial{Offset: 0, Size: MaxPartBytes}
	}
	fetchOpts := &imap.FetchOptions{
		UID:         true,
		BodySection: []*imap.FetchItemBodySection{section},
	}

	var uidSet imap.UIDSet
	uidSet.AddNum(uid)
	msgs, err := client.Fetch(uidSet, fetchOpts).Collect()
	if err != nil {
		return fmt.Errorf("fetch body uid=%d: %w", uid, err)
	}
	if len(msgs) == 0 {
		return nil
	}
	raw := msgs[0].FindBodySection(section)
	if len(raw) == 0 {
		return nil
	}

	parsed, err := ParseEmail(raw)
	if err != nil {
		return nil
	}

	res := otp.Extract(otp.ExtractInput{
		Channel:    "email",
		Sender:     parsed.FromAddr,
		SenderName: parsed.FromName,
		Subject:    parsed.Subject,
		TextBody:   parsed.TextBody,
		HTMLBody:   parsed.HTMLBody,
	})
	if !res.Found {
		return nil
	}

	ageSec := 0
	var srcTime *time.Time
	if !internalDate.IsZero() {
		t := internalDate.UTC()
		srcTime = &t
		if d := time.Since(internalDate); d > 0 {
			ageSec = int(d.Seconds())
		}
	}

	label := w.account.Name
	if label == "" {
		label = w.account.Email
	}
	dedupeKey := fmt.Sprintf("email:%s:%d:%d", w.account.ID, w.cursor.uidValidity, uid)

	w.mgr.onOTPIngested(otp.IngestRequest{
		DedupeKey:       dedupeKey,
		Code:            res.Code,
		Channel:         "email",
		SourceLabel:     label,
		Issuer:          res.Issuer,
		DomainHints:     res.DomainHints,
		Sender:          parsed.FromAddr,
		Snippet:         res.Snippet,
		Redacted:        false,
		SourceTimestamp: srcTime,
		AgeSeconds:      ageSec,
	})
	return nil
}

// TestConnection performs a one-shot read-only dial + auth + EXAMINE check for UI diagnostics.
func TestConnection(ctx context.Context, acc config.EmailAccount, globalProxy string, oauthMgr *oauth.Manager, cfgStore *config.Store) (string, error) {
	testCtx, cancel := context.WithTimeout(ctx, 25*time.Second)
	defer cancel()

	proxyURL := strings.TrimSpace(acc.ProxyURL)
	if proxyURL == "" {
		proxyURL = strings.TrimSpace(globalProxy)
	}

	client, conn, err := DialIMAP(testCtx, acc.IMAPHost, acc.IMAPPort, acc.UseTLS, proxyURL, &imapclient.Options{
		WordDecoder: WordDecoder(),
	})
	if err != nil {
		return "", err
	}
	stopTestWatch := make(chan struct{})
	go func() {
		select {
		case <-testCtx.Done():
			_ = conn.SetDeadline(time.Now())
			_ = conn.Close()
		case <-stopTestWatch:
		}
	}()
	defer func() {
		close(stopTestWatch)
		_ = client.Close()
		_ = conn.Close()
	}()

	if err := client.WaitGreeting(); err != nil {
		return "", fmt.Errorf("等待 IMAP 服务器问候响应失败: %w", err)
	}

	switch acc.AuthType {
	case config.AuthOAuthMicrosoft, config.AuthOAuthGoogle:
		tok := acc.AccessToken
		if (tok == "" || acc.TokenExpiry <= time.Now().Unix()+60) && acc.RefreshToken != "" && oauthMgr != nil {
			provider := oauth.ProviderMicrosoft
			if acc.AuthType == config.AuthOAuthGoogle {
				provider = oauth.ProviderGoogle
			}
			refreshed, err := oauthMgr.RefreshSingleflight(testCtx, acc.ID, provider, acc.OAuthClientID, acc.RefreshToken, proxyURL)
			if err != nil {
				return "", fmt.Errorf("OAuth refresh failed: %w", err)
			}
			tok = refreshed.AccessToken
			if cfgStore != nil && acc.ID != "" {
				_, _ = cfgStore.UpdateAccountTokens(acc.ID, acc.Version, refreshed.AccessToken, refreshed.RefreshToken, refreshed.ExpiresAt, false)
			}
		}
		if tok == "" {
			return "", errors.New("账号尚未完成 OAuth 授权, 请先点击授权按钮")
		}
		if err := client.Authenticate(newXOAuth2Client(acc.Email, tok)); err != nil {
			return "", fmt.Errorf("IMAP OAuth 认证失败: %w", err)
		}
	default:
		if err := client.Login(acc.Email, acc.Password).Wait(); err != nil {
			return "", fmt.Errorf("IMAP 登录失败: %w", err)
		}
	}

	h := strings.ToLower(acc.IMAPHost)
	if (acc.SendIMAPID || strings.HasSuffix(h, ".163.com") || strings.HasSuffix(h, ".126.com") || strings.HasSuffix(h, ".yeah.net")) && client.Caps().Has(imap.CapID) {
		_, _ = client.ID(&imap.IDData{Name: "Fy1OTP", Version: "0.1.0", Vendor: "Fy1ng"}).Wait()
	}

	mb := acc.Mailbox
	if mb == "" {
		mb = "INBOX"
	}
	sel, err := client.Select(mb, &imap.SelectOptions{ReadOnly: true}).Wait()
	if err != nil {
		return "", fmt.Errorf("只读打开收件箱失败: %w", err)
	}

	mode := "轮询模式 (5s)"
	if client.Caps().Has(imap.CapIdle) || client.Caps().Has(imap.CapIMAP4rev2) {
		mode = "实时推送 (IMAP IDLE)"
	}
	return fmt.Sprintf("连接成功 (%s, 收件箱共 %d 封邮件, 未修改任何已读状态)", mode, sel.NumMessages), nil
}

func isIMAPAuthFailure(err error) bool {
	if err == nil {
		return false
	}
	var imapErr *imap.Error
	if errors.As(err, &imapErr) {
		if imapErr.Code == imap.ResponseCodeAuthenticationFailed || imapErr.Code == imap.ResponseCodeAuthorizationFailed {
			return true
		}
	}
	s := strings.ToLower(err.Error())
	return strings.Contains(s, "authenticationfailed") ||
		strings.Contains(s, "authentication failed") ||
		strings.Contains(s, "invalid credentials") ||
		strings.Contains(s, "login failed") ||
		strings.Contains(s, "unsafe login") ||
		strings.Contains(s, "invalid_grant")
}

// Keep unused import check satisfied cleanly.
var _ = sync.Mutex{}
