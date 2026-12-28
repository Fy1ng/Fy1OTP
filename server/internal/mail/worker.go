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

// Package-level spam check interval (overridable in unit tests).
var imapSpamCheckInterval = 10 * time.Second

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

// Worker owns the mail transport for a single account exclusively on one goroutine.
type Worker struct {
	mgr     *Manager
	account config.EmailAccount

	wakeCh     chan struct{}
	markReadCh chan otp.MailRef
	cancel     context.CancelFunc
	doneCh     chan struct{}

	cursor           cursorState
	selectedReadOnly bool

	spamMailbox          string
	spamCursor           cursorState
	spamSelectedReadOnly bool
	spamStatusInit       bool
	spamLastNumMsgs      uint32
	spamLastUIDNext      imap.UID
	spamLastUIDValidity  uint32

	gmailCursor gmailCursorState
}

func newWorker(mgr *Manager, acc config.EmailAccount) *Worker {
	return &Worker{
		mgr:        mgr,
		account:    acc,
		wakeCh:     make(chan struct{}, 1),
		markReadCh: make(chan otp.MailRef, 32),
		doneCh:     make(chan struct{}),
	}
}

func (w *Worker) enqueueMarkRead(ref otp.MailRef) bool {
	select {
	case w.markReadCh <- ref:
		w.triggerCheck()
		return true
	default:
		return false
	}
}

func (w *Worker) effectiveMailbox() string {
	if strings.TrimSpace(w.account.Mailbox) != "" {
		return strings.TrimSpace(w.account.Mailbox)
	}
	return "INBOX"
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
	if w.account.AuthType == config.AuthOAuthGoogle {
		return w.runGmailSession(ctx)
	}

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

	mailbox := w.effectiveMailbox()
	readOnly := config.NormalizeMarkReadMode(w.account.MarkReadMode) == config.MarkReadOff
	sel, err := client.Select(mailbox, &imap.SelectOptions{ReadOnly: readOnly}).Wait()
	if err != nil {
		return isIMAPAuthFailure(err), fmt.Errorf("select %s: %w", mailbox, err)
	}
	w.selectedReadOnly = readOnly || sel.ReadOnly

	// Only apply bounded startup catch-up on initial connect (or UIDVALIDITY change inside syncTargetMailbox).
	// Normal reconnects keep existing monotonic cursor and sync ALL valid messages received while offline.
	if err := w.syncTargetMailbox(ctx, client, sel, mailbox, &w.cursor, false, !w.cursor.initialized, w.selectedReadOnly); err != nil {
		return false, err
	}

	// Auto-discover Junk/Spam folder when global spam monitoring is enabled (single connection, zero extra dials).
	prevSpamMailbox := w.spamMailbox
	w.spamMailbox = ""
	if w.mgr.monitorSpam() {
		w.spamMailbox = w.discoverSpamMailbox(client, mailbox)
		if w.spamMailbox != prevSpamMailbox {
			w.spamCursor.reset(0)
			w.spamStatusInit = false
			w.spamLastUIDValidity = 0
			w.spamLastUIDNext = 0
			w.spamLastNumMsgs = 0
		}
		if w.spamMailbox != "" {
			if err := w.syncSpamMailbox(ctx, client, mailbox, !w.spamCursor.initialized, true); err != nil {
				return false, err
			}
		}
	} else if prevSpamMailbox != "" {
		w.spamCursor.reset(0)
		w.spamStatusInit = false
		w.spamLastUIDValidity = 0
		w.spamLastUIDNext = 0
		w.spamLastNumMsgs = 0
	}

	if err := w.drainIMAPMarkRead(client, mailbox); err != nil {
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
		tok, isAuthErr, err := w.ensureAccessToken(authCtx, false)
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

func (w *Worker) ensureAccessToken(ctx context.Context, forceRefresh bool) (string, bool, error) {
	now := time.Now().Unix()
	if !forceRefresh && w.account.AccessToken != "" && w.account.TokenExpiry > now+90 {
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
		w.account.Version,
		provider,
		w.account.OAuthClientID,
		w.account.OAuthClientSecret,
		w.account.RefreshToken,
		w.effectiveProxy(),
	)
	if err != nil {
		return "", oauth.IsAuthPermanentError(err), err
	}
	// Commit refreshed token with version guard so a stale worker never overwrites updated config.
	committed, err := w.mgr.cfgStore.UpdateAccountTokens(w.account.ID, w.account.Version, res.AccessToken, res.RefreshToken, res.ExpiresAt, false)
	if err != nil {
		return "", false, err
	}
	if !committed {
		return "", false, errors.New("account version superseded during token refresh")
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

func (w *Worker) discoverSpamMailbox(client *imapclient.Client, primaryMailbox string) string {
	listOpts := &imap.ListOptions{ReturnSpecialUse: true}
	boxes, err := client.List("", "*", listOpts).Collect()
	if err != nil {
		// Retry plain LIST if server rejected ReturnSpecialUse extension.
		boxes, err = client.List("", "*", nil).Collect()
		if err != nil {
			return ""
		}
	}

	// Pass 1: Prefer RFC 6154 \Junk special-use attribute (QQ, Outlook, M365, Gmail IMAP, Dovecot, etc.).
	for _, b := range boxes {
		if b == nil || b.Mailbox == "" || strings.EqualFold(b.Mailbox, primaryMailbox) {
			continue
		}
		if hasMailboxAttr(b.Attrs, imap.MailboxAttrNoSelect) {
			continue
		}
		if hasMailboxAttr(b.Attrs, imap.MailboxAttrJunk) {
			return b.Mailbox
		}
	}

	// Pass 2: Fallback common Junk/Spam folder names across Chinese and international providers.
	knownSpamNames := []string{
		"junk", "spam", "垃圾邮件", "垃圾箱", "junk e-mail", "junk email",
		"bulk mail", "[gmail]/spam", "inbox.junk", "inbox.spam", "inbox/junk", "inbox/spam",
	}
	for _, b := range boxes {
		if b == nil || b.Mailbox == "" || strings.EqualFold(b.Mailbox, primaryMailbox) {
			continue
		}
		if hasMailboxAttr(b.Attrs, imap.MailboxAttrNoSelect) {
			continue
		}
		low := strings.ToLower(strings.TrimSpace(b.Mailbox))
		for _, target := range knownSpamNames {
			if low == target || strings.HasSuffix(low, "/"+target) || strings.HasSuffix(low, "."+target) {
				return b.Mailbox
			}
		}
	}
	return ""
}

func hasMailboxAttr(attrs []imap.MailboxAttr, want imap.MailboxAttr) bool {
	for _, a := range attrs {
		if strings.EqualFold(string(a), string(want)) {
			return true
		}
	}
	return false
}

// restorePrimaryMailbox switches the single IMAP connection cleanly back to primaryMailbox
// and validates read-only & UIDVALIDITY state. Failure MUST propagate so the worker tears down
// and reconnects instead of running IDLE/STORE on the wrong or unselected mailbox.
func (w *Worker) restorePrimaryMailbox(client *imapclient.Client, primaryMailbox string) error {
	readOnly := config.NormalizeMarkReadMode(w.account.MarkReadMode) == config.MarkReadOff
	pSel, pErr := client.Select(primaryMailbox, &imap.SelectOptions{ReadOnly: readOnly}).Wait()
	if pErr != nil {
		return fmt.Errorf("restore primary mailbox %s: %w", primaryMailbox, pErr)
	}
	if pSel != nil {
		w.selectedReadOnly = readOnly || pSel.ReadOnly
		if w.cursor.initialized && pSel.UIDValidity != 0 && pSel.UIDValidity != w.cursor.uidValidity {
			w.triggerCheck()
		}
	}
	return nil
}

// syncSpamMailbox checks the discovered Junk/Spam mailbox using lightweight STATUS first
// (avoiding unnecessary SELECT switches while INBOX stays active), syncing only when changed or forced.
func (w *Worker) syncSpamMailbox(ctx context.Context, client *imapclient.Client, primaryMailbox string, isStartup, forceSelect bool) error {
	if w.spamMailbox == "" || !w.mgr.monitorSpam() {
		return nil
	}

	if !forceSelect && !isStartup && w.spamCursor.initialized {
		st, err := client.Status(w.spamMailbox, &imap.StatusOptions{
			NumMessages: true,
			UIDNext:     true,
			UIDValidity: true,
		}).Wait()
		if err == nil && st != nil {
			var numMsgs uint32
			if st.NumMessages != nil {
				numMsgs = *st.NumMessages
			}
			unchanged := w.spamStatusInit &&
				st.UIDValidity == w.spamLastUIDValidity &&
				st.UIDNext == w.spamLastUIDNext &&
				numMsgs == w.spamLastNumMsgs
			if unchanged {
				return nil
			}
		}
	}

	readOnly := config.NormalizeMarkReadMode(w.account.MarkReadMode) == config.MarkReadOff
	sel, err := client.Select(w.spamMailbox, &imap.SelectOptions{ReadOnly: readOnly}).Wait()
	if err != nil {
		// Do NOT commit new STATUS watermark; clear init so next poll retries cleanly even if STATUS stays unchanged.
		w.spamStatusInit = false
		if restoreErr := w.restorePrimaryMailbox(client, primaryMailbox); restoreErr != nil {
			return restoreErr
		}
		return nil
	}
	w.spamSelectedReadOnly = readOnly || sel.ReadOnly

	syncErr := w.syncTargetMailbox(ctx, client, sel, w.spamMailbox, &w.spamCursor, true, isStartup, w.spamSelectedReadOnly)
	if syncErr == nil {
		w.spamStatusInit = true
		w.spamLastUIDValidity = sel.UIDValidity
		w.spamLastUIDNext = sel.UIDNext
		w.spamLastNumMsgs = sel.NumMessages
	} else {
		w.spamStatusInit = false
	}

	// Always switch back to primary mailbox so IDLE resumes on INBOX cleanly.
	if restoreErr := w.restorePrimaryMailbox(client, primaryMailbox); restoreErr != nil {
		return restoreErr
	}
	return syncErr
}

func (w *Worker) idleLoop(ctx context.Context, client *imapclient.Client, mailbox string) error {
	for {
		if ctx.Err() != nil {
			return ctx.Err()
		}

		// Drain any already-queued wake signal or pending mark-read before entering IDLE.
		if err := w.drainIMAPMarkRead(client, mailbox); err != nil {
			return err
		}
		select {
		case <-w.wakeCh:
			if err := w.drainIMAPMarkRead(client, mailbox); err != nil {
				return err
			}
			if err := w.refreshAndSync(ctx, client, mailbox, true); err != nil {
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

		waitDur := idleRenewInterval
		checkSpamOnTimer := false
		if w.spamMailbox != "" && w.mgr.monitorSpam() && imapSpamCheckInterval > 0 && imapSpamCheckInterval < waitDur {
			waitDur = imapSpamCheckInterval
			checkSpamOnTimer = true
		}

		renewTimer := time.NewTimer(waitDur)
		var waitErr error
		wokeByTimer := false
		wokeByManual := false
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
			wokeByManual = true
			renewTimer.Stop()
			if err := idleCmd.Close(); err != nil {
				return fmt.Errorf("close IDLE on wake: %w", err)
			}
			if err := <-idleDone; err != nil {
				return fmt.Errorf("wait IDLE after wake: %w", err)
			}
		case <-renewTimer.C:
			wokeByTimer = true
			if err := idleCmd.Close(); err != nil {
				return fmt.Errorf("close IDLE on renew: %w", err)
			}
			if err := <-idleDone; err != nil {
				return fmt.Errorf("wait IDLE after renew: %w", err)
			}
		}

		if err := w.drainIMAPMarkRead(client, mailbox); err != nil {
			return err
		}
		shouldCheckSpam := wokeByManual || (wokeByTimer && checkSpamOnTimer)
		if err := w.refreshAndSync(ctx, client, mailbox, shouldCheckSpam); err != nil {
			return err
		}
		if err := w.drainIMAPMarkRead(client, mailbox); err != nil {
			return err
		}
	}
}

func (w *Worker) pollLoop(ctx context.Context, client *imapclient.Client, mailbox string) error {
	ticker := time.NewTicker(pollFallbackInterval)
	defer ticker.Stop()
	lastSpamCheck := time.Now()
	for {
		if err := w.drainIMAPMarkRead(client, mailbox); err != nil {
			return err
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-w.wakeCh:
			if err := w.drainIMAPMarkRead(client, mailbox); err != nil {
				return err
			}
			lastSpamCheck = time.Now()
			if err := w.refreshAndSync(ctx, client, mailbox, true); err != nil {
				return err
			}
		case <-ticker.C:
			if err := w.drainIMAPMarkRead(client, mailbox); err != nil {
				return err
			}
			checkSpam := w.spamMailbox != "" && time.Since(lastSpamCheck) >= imapSpamCheckInterval
			if checkSpam {
				lastSpamCheck = time.Now()
			}
			if err := w.refreshAndSync(ctx, client, mailbox, checkSpam); err != nil {
				return err
			}
		}
	}
}

func (w *Worker) refreshAndSync(ctx context.Context, client *imapclient.Client, mailbox string, checkSpam bool) error {
	// Refresh mailbox state using the same read-only/read-write mode as initial selection.
	readOnly := config.NormalizeMarkReadMode(w.account.MarkReadMode) == config.MarkReadOff
	sel, err := client.Select(mailbox, &imap.SelectOptions{ReadOnly: readOnly}).Wait()
	if err != nil {
		return fmt.Errorf("re-select %s: %w", mailbox, err)
	}
	w.selectedReadOnly = readOnly || sel.ReadOnly
	if err := w.syncTargetMailbox(ctx, client, sel, mailbox, &w.cursor, false, false, w.selectedReadOnly); err != nil {
		return err
	}
	if checkSpam && w.spamMailbox != "" && w.mgr.monitorSpam() {
		if err := w.syncSpamMailbox(ctx, client, mailbox, false, false); err != nil {
			return err
		}
	}
	return nil
}

func (w *Worker) drainIMAPMarkRead(client *imapclient.Client, primaryMailbox string) error {
	for {
		select {
		case ref := <-w.markReadCh:
			if ref.AccountID != w.account.ID || ref.AccountVersion != w.account.Version || ref.Transport != "imap" {
				continue
			}
			if config.NormalizeMarkReadMode(w.account.MarkReadMode) != config.MarkReadOnUsed {
				continue
			}
			if ref.Mailbox == primaryMailbox {
				w.markIMAPUIDReadOnSelected(client, primaryMailbox, w.cursor.uidValidity, w.selectedReadOnly, ref.Mailbox, ref.UIDValidity, imap.UID(ref.IMAPUID))
			} else if w.spamMailbox != "" && ref.Mailbox == w.spamMailbox && ref.UIDValidity == w.spamCursor.uidValidity {
				if err := w.markIMAPSpamUIDRead(client, primaryMailbox, ref.UIDValidity, imap.UID(ref.IMAPUID)); err != nil {
					return err
				}
			}
		default:
			return nil
		}
	}
}

func (w *Worker) markIMAPSpamUIDRead(client *imapclient.Client, primaryMailbox string, uidValidity uint32, uid imap.UID) error {
	if uid == 0 || uidValidity == 0 || w.spamMailbox == "" || w.spamSelectedReadOnly {
		return nil
	}
	if config.NormalizeMarkReadMode(w.account.MarkReadMode) == config.MarkReadOff {
		return nil
	}
	sel, err := client.Select(w.spamMailbox, &imap.SelectOptions{ReadOnly: false}).Wait()
	if err == nil && sel != nil && !sel.ReadOnly && sel.UIDValidity == uidValidity {
		_ = client.Store(
			imap.UIDSetNum(uid),
			&imap.StoreFlags{
				Op:     imap.StoreFlagsAdd,
				Silent: true,
				Flags:  []imap.Flag{imap.FlagSeen},
			},
			nil,
		).Close()
	}
	return w.restorePrimaryMailbox(client, primaryMailbox)
}

func (w *Worker) markIMAPUIDReadOnSelected(
	client *imapclient.Client,
	selectedMailbox string,
	selectedUIDValidity uint32,
	selectedReadOnly bool,
	targetMailbox string,
	uidValidity uint32,
	uid imap.UID,
) {
	if uid == 0 || uidValidity == 0 || selectedReadOnly {
		return
	}
	if config.NormalizeMarkReadMode(w.account.MarkReadMode) == config.MarkReadOff {
		return
	}
	if targetMailbox != selectedMailbox || selectedUIDValidity != uidValidity {
		return
	}
	_ = client.Store(
		imap.UIDSetNum(uid),
		&imap.StoreFlags{
			Op:     imap.StoreFlagsAdd,
			Silent: true,
			Flags:  []imap.Flag{imap.FlagSeen},
		},
		nil,
	).Close()
}

func (w *Worker) syncTargetMailbox(
	ctx context.Context,
	client *imapclient.Client,
	sel *imap.SelectData,
	targetMailbox string,
	cur *cursorState,
	isSpam bool,
	isStartup bool,
	targetReadOnly bool,
) error {
	if sel == nil {
		return nil
	}

	if cur.uidValidity != sel.UIDValidity {
		cur.reset(sel.UIDValidity)
		isStartup = true
	}

	if sel.NumMessages == 0 {
		cur.initialized = true
		if !isSpam {
			w.mgr.markSynced(w.account.ID)
		}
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

	if isStartup || !cur.initialized {
		startSeq := uint32(1)
		if sel.NumMessages > maxStartupCatchupMsgs {
			startSeq = sel.NumMessages - maxStartupCatchupMsgs + 1
		}
		var seqSet imap.SeqSet
		seqSet.AddRange(startSeq, sel.NumMessages)
		metaMsgs, err = client.Fetch(seqSet, metaOpts).Collect()
	} else {
		var uidSet imap.UIDSet
		uidSet.AddRange(cur.lastProcessedUID+1, 0) // 0 means "*" (highest UID)
		metaMsgs, err = client.Fetch(uidSet, metaOpts).Collect()
	}
	if err != nil {
		return fmt.Errorf("fetch message metadata (%s): %w", targetMailbox, err)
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
		if cur.isSeen(m.UID) {
			continue
		}
		if !isStartup && m.UID <= cur.lastProcessedUID {
			continue
		}
		// Always advance watermark past old messages without downloading their bodies.
		if !m.InternalDate.IsZero() && now.Sub(m.InternalDate) > catchupWindow {
			cur.markSeen(m.UID)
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
		if err := w.fetchAndIngestOne(client, targetMailbox, cur.uidValidity, targetReadOnly, isSpam, uid, sizeByUID[uid], dateByUID[uid]); err != nil {
			return err
		}
		cur.markSeen(uid)
	}

	cur.initialized = true
	if !isSpam {
		w.mgr.markSynced(w.account.ID)
	}
	return nil
}

func (w *Worker) fetchAndIngestOne(
	client *imapclient.Client,
	mailbox string,
	uidValidity uint32,
	selectedReadOnly bool,
	isSpam bool,
	uid imap.UID,
	rfcSize int64,
	internalDate time.Time,
) error {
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
	if isSpam {
		label = label + " · 垃圾箱"
	}
	dedupeKey := fmt.Sprintf("email:%s:%s:%d:%d", w.account.ID, mailbox, uidValidity, uid)
	var mailRef *otp.MailRef
	// Only attach MailRef for high-confidence OTP emails so neither on_extract nor on_used
	// can ever mark promotional/order/non-OTP emails as read.
	if res.AutoMarkEligible {
		mailRef = &otp.MailRef{
			AccountID:      w.account.ID,
			AccountVersion: w.account.Version,
			Transport:      "imap",
			Mailbox:        mailbox,
			UIDValidity:    uidValidity,
			IMAPUID:        uint32(uid),
		}
	}

	addRes := w.mgr.onOTPIngested(otp.IngestRequest{
		DedupeKey:       dedupeKey,
		Code:            res.Code,
		Channel:         "email",
		SourceLabel:     label,
		Issuer:          res.Issuer,
		DomainHints:     res.DomainHints,
		Sender:          parsed.FromAddr,
		Snippet:         res.Snippet,
		Redacted:        false,
		FromSpam:        isSpam,
		SourceTimestamp: srcTime,
		AgeSeconds:      ageSec,
		MailRef:         mailRef,
	})

	if addRes.Accepted && !addRes.Duplicate && res.AutoMarkEligible &&
		config.NormalizeMarkReadMode(w.account.MarkReadMode) == config.MarkReadOnExtract {
		w.markIMAPUIDReadOnSelected(client, mailbox, uidValidity, selectedReadOnly, mailbox, uidValidity, uid)
	}
	return nil
}

// TestConnection performs a one-shot read-only dial + auth + EXAMINE (or Gmail profile) check for UI diagnostics.
func TestConnection(ctx context.Context, acc config.EmailAccount, globalProxy string, oauthMgr *oauth.Manager, cfgStore *config.Store) (string, error) {
	testCtx, cancel := context.WithTimeout(ctx, 25*time.Second)
	defer cancel()

	proxyURL := strings.TrimSpace(acc.ProxyURL)
	if proxyURL == "" {
		proxyURL = strings.TrimSpace(globalProxy)
	}

	if acc.AuthType == config.AuthOAuthGoogle {
		return testGmailConnection(testCtx, acc, proxyURL, oauthMgr, cfgStore)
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
			refreshed, err := oauthMgr.RefreshSingleflight(testCtx, acc.ID, acc.Version, provider, acc.OAuthClientID, acc.OAuthClientSecret, acc.RefreshToken, proxyURL)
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
