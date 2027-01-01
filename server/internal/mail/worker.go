package mail

import (
	"context"
	"errors"
	"fmt"
	"io"
	"math/rand/v2"
	"net"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/emersion/go-imap/v2"
	"github.com/emersion/go-imap/v2/imapclient"

	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/oauth"
	"github.com/fy1ng/fy1otp/internal/otp"
)

const (
	pollFallbackInterval  = 5 * time.Second
	maxStartupCatchupMsgs = 5
	maxStartupCatchupDur  = 120 * time.Second
	inlineFastFetchBytes  = 128 * 1024  // 1-RTT incremental fetch cap (covers 99.9%+ OTP emails)
	maxFullFetchBytes     = 1024 * 1024 // >1 MiB uses partial BODY.PEEK[]<0.524288>
	maxProcessedUIDCache  = 512
)

// Package-level timing knobs (overridable in unit tests for deterministic fast verification).
var (
	imapSpamCheckInterval             = 10 * time.Second
	imapSpamDedicatedRefreshInterval  = 12 * time.Second
	imapUnreliableIdleRefreshInterval = 12 * time.Second
	imapIdleRenewInterval             = 3 * time.Minute
	imapHealthySessionThreshold = 30 * time.Second
	imapSilentReconnectMinDelay = 200 * time.Millisecond
	imapSilentReconnectJitter   = 250 * time.Millisecond
	imapSilentReconnectGrace    = 2500 * time.Millisecond
	imapInitialReconnectBackoff = 2 * time.Second
	imapMaxReconnectBackoff     = 60 * time.Second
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

// Worker owns the mail transport for a single account (primary INBOX goroutine + optional dedicated Spam IDLE goroutine).
type Worker struct {
	mgr     *Manager
	account config.EmailAccount

	tokenMu sync.Mutex // protects account AccessToken/RefreshToken/TokenExpiry across INBOX + dedicated Spam connections

	wakeCh              chan struct{}
	spamWakeCh          chan struct{}
	markReadCh          chan otp.MailRef
	spamMarkReadCh      chan otp.MailRef
	inboxExistsPending  atomic.Bool
	spamDedicatedActive atomic.Bool
	cancel              context.CancelFunc
	doneCh              chan struct{}

	sessionReadyAt time.Time
	onSessionReady func()

	cursor               cursorState
	selectedReadOnly     bool
	inboxSnapshotInit    bool
	inboxLastNumMsgs     uint32
	inboxLastUIDNext     imap.UID
	inboxLastUIDValidity uint32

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
		mgr:            mgr,
		account:        acc,
		wakeCh:         make(chan struct{}, 1),
		spamWakeCh:     make(chan struct{}, 1),
		markReadCh:     make(chan otp.MailRef, 32),
		spamMarkReadCh: make(chan otp.MailRef, 32),
		doneCh:         make(chan struct{}),
	}
}

func (w *Worker) enqueueMarkRead(ref otp.MailRef) bool {
	if w.spamDedicatedActive.Load() && ref.Transport == "imap" && ref.Mailbox != "" && !strings.EqualFold(ref.Mailbox, w.effectiveMailbox()) {
		select {
		case w.spamMarkReadCh <- ref:
			return true
		default:
			return false
		}
	}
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
	if w.spamDedicatedActive.Load() {
		select {
		case w.spamWakeCh <- struct{}{}:
		default:
		}
	}
}

func (w *Worker) markSessionHealthy() {
	if w.sessionReadyAt.IsZero() {
		w.sessionReadyAt = time.Now()
	}
	if w.onSessionReady != nil {
		w.onSessionReady()
	}
}

func (w *Worker) effectiveProxy() string {
	if strings.TrimSpace(w.account.ProxyURL) != "" {
		return strings.TrimSpace(w.account.ProxyURL)
	}
	return strings.TrimSpace(w.mgr.globalProxy())
}

func (w *Worker) run(ctx context.Context) {
	backoff := imapInitialReconnectBackoff
	silentReconnectInProgress := false
	consecutiveSilentReconnects := 0

	for {
		if ctx.Err() != nil {
			return
		}

		// Keep UI calm during a 1-shot silent fast reconnect; if reconnect stalls past
		// imapSilentReconnectGrace, honestly flip status to StateConnecting.
		var graceMu sync.Mutex
		graceActive := silentReconnectInProgress
		var graceTimer *time.Timer
		if !silentReconnectInProgress {
			w.mgr.setStatus(w.account.ID, StateConnecting, "", "")
		} else if imapSilentReconnectGrace > 0 {
			graceTimer = time.AfterFunc(imapSilentReconnectGrace, func() {
				graceMu.Lock()
				defer graceMu.Unlock()
				if graceActive && ctx.Err() == nil {
					graceActive = false
					w.mgr.setStatus(w.account.ID, StateConnecting, "", "")
				}
			})
		}
		stopGrace := func() {
			graceMu.Lock()
			graceActive = false
			if graceTimer != nil {
				graceTimer.Stop()
			}
			graceMu.Unlock()
		}

		w.sessionReadyAt = time.Time{}
		w.onSessionReady = stopGrace
		authErr, runErr := w.runSession(ctx)
		stopGrace()
		w.onSessionReady = nil
		if ctx.Err() != nil {
			return
		}

		wasEstablished := !w.sessionReadyAt.IsZero()
		healthyDur := time.Duration(0)
		if wasEstablished {
			healthyDur = time.Since(w.sessionReadyAt)
		}

		if authErr {
			silentReconnectInProgress = false
			consecutiveSilentReconnects = 0
			backoff = imapInitialReconnectBackoff
			// Halt reconnect storm until credentials are updated or manually retested.
			w.mgr.setStatus(w.account.ID, StateAuthError, "", runErr.Error())
			select {
			case <-ctx.Done():
				return
			case <-w.wakeCh:
				// User explicitly triggered check-now / retry.
				continue
			}
		}

		// Reset exponential backoff and silent-reconnect budget once a session stayed healthy,
		// so routine server/proxy idle recycles never accumulate into 60s stalls.
		if wasEstablished && healthyDur >= imapHealthySessionThreshold {
			backoff = imapInitialReconnectBackoff
			consecutiveSilentReconnects = 0
		}

		// One-shot silent fast reconnect when an established session gets a routine idle EOF/BYE/reset.
		if wasEstablished && isTransientIdleDisconnect(runErr) && consecutiveSilentReconnects == 0 {
			consecutiveSilentReconnects++
			silentReconnectInProgress = true

			wait := imapSilentReconnectMinDelay
			if imapSilentReconnectJitter > 0 {
				wait += time.Duration(rand.Int64N(int64(imapSilentReconnectJitter)))
			}
			timer := time.NewTimer(wait)
			select {
			case <-ctx.Done():
				timer.Stop()
				return
			case <-w.wakeCh:
				timer.Stop()
			case <-timer.C:
			}
			continue
		}

		silentReconnectInProgress = false
		msg := formatWorkerDisconnectError(runErr)
		w.mgr.setStatus(w.account.ID, StateReconnecting, "", msg)

		// Jittered exponential backoff.
		jitter := time.Duration(rand.IntN(1000)) * time.Millisecond
		wait := backoff + jitter
		if backoff < imapMaxReconnectBackoff {
			backoff *= 2
			if backoff > imapMaxReconnectBackoff {
				backoff = imapMaxReconnectBackoff
			}
		}

		timer := time.NewTimer(wait)
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-w.wakeCh:
			timer.Stop()
			backoff = imapInitialReconnectBackoff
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
	client, conn, stopWatch, isAuth, err := w.connectAndAuth(ctx, func() {
		w.inboxExistsPending.Store(true)
		w.triggerCheck()
	})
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
	wantRO := w.wantLogicalReadOnly()
	openRO := w.openMailboxReadOnly()
	sel, err := client.Select(mailbox, &imap.SelectOptions{ReadOnly: openRO}).Wait()
	if err != nil {
		return isIMAPAuthFailure(err), fmt.Errorf("select %s: %w", mailbox, err)
	}
	w.selectedReadOnly = wantRO || sel.ReadOnly
	w.inboxExistsPending.Store(false)

	// Only apply bounded startup catch-up on initial connect (or UIDVALIDITY change inside syncTargetMailbox).
	// Normal reconnects keep existing monotonic cursor and sync ALL valid messages received while offline.
	if err := w.syncTargetMailbox(ctx, client, sel, mailbox, &w.cursor, false, !w.cursor.initialized, w.selectedReadOnly, false); err != nil {
		return false, err
	}
	w.recordInboxSnapshot(sel)

	// Auto-discover Junk/Spam folder when global spam monitoring is enabled.
	// Prefer a dedicated 2nd IDLE connection so INBOX stays in uninterrupted real-time IDLE AND Junk is instant too;
	// automatically fall back to single-connection STATUS polling if the server rejects a 2nd connection.
	prevSpamMailbox := w.spamMailbox
	w.spamMailbox = ""
	var (
		spamCtx    context.Context
		cancelSpam context.CancelFunc
		spamDone   chan struct{}
	)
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
			supportsIdle := client.Caps().Has(imap.CapIdle) || client.Caps().Has(imap.CapIMAP4rev2)
			if supportsIdle {
				spamCtx, cancelSpam = context.WithCancel(ctx)
				spamDone = make(chan struct{})
				probeCh := make(chan bool, 1)
				go func(targetSpam string) {
					defer close(spamDone)
					w.runDedicatedSpamLoop(spamCtx, targetSpam, probeCh)
				}(w.spamMailbox)

				select {
				case dedicatedOK := <-probeCh:
					if !dedicatedOK {
						cancelSpam()
						<-spamDone
						cancelSpam = nil
						spamDone = nil
						// Seamless fallback to single-connection STATUS polling.
						if err := w.syncSpamMailbox(ctx, client, mailbox, !w.spamCursor.initialized, true); err != nil {
							return false, err
						}
					}
				case <-ctx.Done():
					cancelSpam()
					<-spamDone
					return false, ctx.Err()
				}
			} else {
				if err := w.syncSpamMailbox(ctx, client, mailbox, !w.spamCursor.initialized, true); err != nil {
					return false, err
				}
			}
		}
	} else if prevSpamMailbox != "" {
		w.spamCursor.reset(0)
		w.spamStatusInit = false
		w.spamLastUIDValidity = 0
		w.spamLastUIDNext = 0
		w.spamLastNumMsgs = 0
	}

	defer func() {
		w.spamDedicatedActive.Store(false)
		if cancelSpam != nil {
			cancelSpam()
			<-spamDone
		}
	}()

	if err := w.drainIMAPMarkRead(client, mailbox); err != nil {
		return false, err
	}

	supportsIdle := client.Caps().Has(imap.CapIdle) || client.Caps().Has(imap.CapIMAP4rev2)
	if supportsIdle {
		return false, w.idleLoop(ctx, client, mailbox)
	}

	w.markSessionHealthy()
	w.mgr.setStatus(w.account.ID, StatePolling, "polling", "")
	return false, w.pollLoop(ctx, client, mailbox)
}

func (w *Worker) connectAndAuth(ctx context.Context, onMailboxUpdate func()) (*imapclient.Client, net.Conn, chan struct{}, bool, error) {
	opts := &imapclient.Options{
		WordDecoder: WordDecoder(),
		UnilateralDataHandler: &imapclient.UnilateralDataHandler{
			Mailbox: func(data *imapclient.UnilateralDataMailbox) {
				if data != nil && data.NumMessages != nil && onMailboxUpdate != nil {
					onMailboxUpdate()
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
	w.tokenMu.Lock()
	curToken := w.account.AccessToken
	curExpiry := w.account.TokenExpiry
	curRefresh := w.account.RefreshToken
	w.tokenMu.Unlock()

	if !forceRefresh && curToken != "" && curExpiry > now+90 {
		return curToken, false, nil
	}
	if curRefresh == "" {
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
		curRefresh,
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
	w.tokenMu.Lock()
	w.account.AccessToken = res.AccessToken
	w.account.RefreshToken = res.RefreshToken
	w.account.TokenExpiry = res.ExpiresAt
	w.tokenMu.Unlock()
	return res.AccessToken, false, nil
}

func (w *Worker) shouldSendID() bool {
	if w.account.SendIMAPID {
		return true
	}
	h := strings.ToLower(w.account.IMAPHost)
	return strings.HasSuffix(h, ".163.com") || strings.HasSuffix(h, ".126.com") || strings.HasSuffix(h, ".yeah.net")
}

// preferSelectForPush returns true for mail servers (QQ Mail / Tencent Exmail) whose IMAP
// implementation suppresses unilateral `* EXISTS` push notifications on `EXAMINE` (read-only)
// sessions. Opening with `SELECT` while retaining logical read-only guards and strict
// `BODY.PEEK[]` keeps unread state 100% untouched while allowing server push and view refresh.
func (w *Worker) preferSelectForPush() bool {
	p := strings.ToLower(strings.TrimSpace(w.account.Provider))
	if p == "qq" || p == "exmail_qq" || p == "tencent_exmail" {
		return true
	}
	h := strings.ToLower(strings.TrimSpace(w.account.IMAPHost))
	return h == "imap.qq.com" || h == "imap.exmail.qq.com" || strings.HasSuffix(h, ".qq.com")
}

func (w *Worker) wantLogicalReadOnly() bool {
	return config.NormalizeMarkReadMode(w.account.MarkReadMode) == config.MarkReadOff
}

func (w *Worker) openMailboxReadOnly() bool {
	if !w.wantLogicalReadOnly() {
		return false
	}
	return !w.preferSelectForPush()
}

func (w *Worker) recordInboxSnapshot(sel *imap.SelectData) {
	if sel == nil {
		w.inboxSnapshotInit = false
		return
	}
	w.inboxSnapshotInit = true
	w.inboxLastUIDValidity = sel.UIDValidity
	w.inboxLastUIDNext = sel.UIDNext
	w.inboxLastNumMsgs = sel.NumMessages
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
	wantRO := w.wantLogicalReadOnly()
	openRO := w.openMailboxReadOnly()
	pSel, pErr := client.Select(primaryMailbox, &imap.SelectOptions{ReadOnly: openRO}).Wait()
	if pErr != nil {
		return fmt.Errorf("restore primary mailbox %s: %w", primaryMailbox, pErr)
	}
	if pSel != nil {
		w.selectedReadOnly = wantRO || pSel.ReadOnly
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

	wantRO := w.wantLogicalReadOnly()
	openRO := w.openMailboxReadOnly()
	sel, err := client.Select(w.spamMailbox, &imap.SelectOptions{ReadOnly: openRO}).Wait()
	if err != nil {
		// Do NOT commit new STATUS watermark; clear init so next poll retries cleanly even if STATUS stays unchanged.
		w.spamStatusInit = false
		if restoreErr := w.restorePrimaryMailbox(client, primaryMailbox); restoreErr != nil {
			return restoreErr
		}
		return nil
	}
	w.spamSelectedReadOnly = wantRO || sel.ReadOnly

	syncErr := w.syncTargetMailbox(ctx, client, sel, w.spamMailbox, &w.spamCursor, true, isStartup, w.spamSelectedReadOnly, false)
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

// runDedicatedSpamLoop maintains a dedicated 2nd IMAP IDLE connection on `spamMailbox` so:
// 1. Primary INBOX stays in uninterrupted pure IDLE;
// 2. Spam/Junk OTPs arrive with ~1s IDLE push when supported, plus a lightweight periodic
//    re-SELECT snapshot refresh fallback for servers (like QQ Mail) that skip Junk `* EXISTS`.
// The cursor lives on `w.spamCursor` so primary reconnects never discard Spam watermarks.
// If the initial probe fails (e.g. server restricts concurrent connections), signals `probeCh <- false`
// so the primary session falls back cleanly to single-connection STATUS polling.
func (w *Worker) runDedicatedSpamLoop(ctx context.Context, spamMailbox string, probeCh chan<- bool) {
	probed := false
	backoff := imapInitialReconnectBackoff

	for {
		if ctx.Err() != nil {
			if !probed {
				probeCh <- false
			}
			return
		}

		var readyAt time.Time
		err := w.runDedicatedSpamSession(ctx, spamMailbox, &w.spamCursor, func() {
			readyAt = time.Now()
			if !probed {
				probed = true
				w.spamDedicatedActive.Store(true)
				probeCh <- true
			}
		})
		if !probed {
			// Initial 2nd-connection attempt failed -> trigger seamless single-connection fallback.
			probed = true
			probeCh <- false
			return
		}
		if ctx.Err() != nil {
			return
		}
		if !readyAt.IsZero() && time.Since(readyAt) >= imapHealthySessionThreshold {
			backoff = imapInitialReconnectBackoff
		}
		_ = err
		timer := time.NewTimer(backoff)
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-w.spamWakeCh:
			timer.Stop()
			backoff = imapInitialReconnectBackoff
		case <-timer.C:
		}
		if backoff < 30*time.Second {
			backoff *= 2
		}
	}
}

func (w *Worker) runDedicatedSpamSession(
	ctx context.Context,
	spamMailbox string,
	spamCur *cursorState,
	onReady func(),
) error {
	if err := w.mgr.acquireDial(ctx); err != nil {
		return err
	}
	var existsPending atomic.Bool
	wakeCh := make(chan struct{}, 1)
	trigger := func() {
		select {
		case wakeCh <- struct{}{}:
		default:
		}
	}
	client, conn, stopWatch, _, err := w.connectAndAuth(ctx, func() {
		existsPending.Store(true)
		trigger()
	})
	w.mgr.releaseDial()
	if err != nil {
		return err
	}
	defer func() {
		close(stopWatch)
		_ = client.Close()
		_ = conn.Close()
	}()

	if !client.Caps().Has(imap.CapIdle) && !client.Caps().Has(imap.CapIMAP4rev2) {
		return errors.New("dedicated spam connection lacks IDLE capability")
	}

	wantRO := w.wantLogicalReadOnly()
	openRO := w.openMailboxReadOnly()
	sel, err := client.Select(spamMailbox, &imap.SelectOptions{ReadOnly: openRO}).Wait()
	if err != nil {
		return fmt.Errorf("select dedicated spam %s: %w", spamMailbox, err)
	}
	spamRO := wantRO || sel.ReadOnly
	existsPending.Store(false)

	if err := w.syncTargetMailbox(ctx, client, sel, spamMailbox, spamCur, true, !spamCur.initialized, spamRO, false); err != nil {
		return err
	}
	lastSnapshotInit := true
	lastUIDValidity := sel.UIDValidity
	lastUIDNext := sel.UIDNext
	lastNumMsgs := sel.NumMessages
	onReady()
	// Drain any stale manual wake that arrived before this session completed initial sync.
	select {
	case <-w.spamWakeCh:
	default:
	}

	refreshSpamView := func(forceFetch bool) error {
		reSel, err := client.Select(spamMailbox, &imap.SelectOptions{ReadOnly: w.openMailboxReadOnly()}).Wait()
		if err != nil {
			return fmt.Errorf("re-select dedicated spam %s: %w", spamMailbox, err)
		}
		spamRO = w.wantLogicalReadOnly() || reSel.ReadOnly
		unchanged := !forceFetch &&
			lastSnapshotInit &&
			spamCur.initialized &&
			reSel.UIDValidity != 0 &&
			reSel.UIDValidity == spamCur.uidValidity &&
			reSel.UIDValidity == lastUIDValidity &&
			reSel.UIDNext > 0 &&
			reSel.UIDNext == lastUIDNext &&
			reSel.NumMessages == lastNumMsgs &&
			reSel.UIDNext <= spamCur.lastProcessedUID+1
		if unchanged {
			return nil
		}
		if err := w.syncTargetMailbox(ctx, client, reSel, spamMailbox, spamCur, true, !spamCur.initialized, spamRO, false); err != nil {
			lastSnapshotInit = false
			return err
		}
		lastSnapshotInit = true
		lastUIDValidity = reSel.UIDValidity
		lastUIDNext = reSel.UIDNext
		lastNumMsgs = reSel.NumMessages
		return nil
	}

	drainSpamRead := func() {
		for {
			select {
			case ref := <-w.spamMarkReadCh:
				if ref.AccountID != w.account.ID || ref.AccountVersion != w.account.Version || ref.Transport != "imap" {
					continue
				}
				if config.NormalizeMarkReadMode(w.account.MarkReadMode) != config.MarkReadOnUsed {
					continue
				}
				w.markIMAPUIDReadOnSelected(client, spamMailbox, spamCur.uidValidity, spamRO, ref.Mailbox, ref.UIDValidity, imap.UID(ref.IMAPUID))
			default:
				return
			}
		}
	}

	for {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		drainSpamRead()

		if existsPending.Swap(false) {
			if err := w.syncSelectedFast(ctx, client, spamMailbox, spamCur, true, spamRO, true); err != nil {
				return err
			}
			lastSnapshotInit = false
			continue
		}
		select {
		case <-w.spamWakeCh:
			if err := refreshSpamView(true); err != nil {
				return err
			}
			continue
		default:
		}

		idleCmd, err := client.Idle()
		if err != nil {
			return fmt.Errorf("enter spam IDLE: %w", err)
		}
		idleDone := make(chan error, 1)
		go func() {
			idleDone <- idleCmd.Wait()
		}()

		waitDur := imapIdleRenewInterval
		if imapSpamDedicatedRefreshInterval > 0 && imapSpamDedicatedRefreshInterval < waitDur {
			waitDur = imapSpamDedicatedRefreshInterval
		}
		renewTimer := time.NewTimer(waitDur)
		wokeByMarkRead := false
		wokeByManual := false
		select {
		case <-ctx.Done():
			renewTimer.Stop()
			_ = idleCmd.Close()
			<-idleDone
			return ctx.Err()
		case waitErr := <-idleDone:
			renewTimer.Stop()
			if waitErr != nil {
				return fmt.Errorf("spam IDLE terminated: %w", waitErr)
			}
		case ref := <-w.spamMarkReadCh:
			wokeByMarkRead = true
			renewTimer.Stop()
			if err := idleCmd.Close(); err != nil {
				return fmt.Errorf("close spam IDLE on mark-read: %w", err)
			}
			if err := <-idleDone; err != nil {
				return fmt.Errorf("wait spam IDLE after mark-read: %w", err)
			}
			if ref.AccountID == w.account.ID && ref.AccountVersion == w.account.Version && ref.Transport == "imap" &&
				config.NormalizeMarkReadMode(w.account.MarkReadMode) == config.MarkReadOnUsed {
				w.markIMAPUIDReadOnSelected(client, spamMailbox, spamCur.uidValidity, spamRO, ref.Mailbox, ref.UIDValidity, imap.UID(ref.IMAPUID))
			}
		case <-wakeCh:
			renewTimer.Stop()
			if err := idleCmd.Close(); err != nil {
				return fmt.Errorf("close spam IDLE on wake: %w", err)
			}
			if err := <-idleDone; err != nil {
				return fmt.Errorf("wait spam IDLE after wake: %w", err)
			}
		case <-w.spamWakeCh:
			wokeByManual = true
			renewTimer.Stop()
			if err := idleCmd.Close(); err != nil {
				return fmt.Errorf("close spam IDLE on manual check: %w", err)
			}
			if err := <-idleDone; err != nil {
				return fmt.Errorf("wait spam IDLE after manual check: %w", err)
			}
		case <-renewTimer.C:
			if err := idleCmd.Close(); err != nil {
				return fmt.Errorf("close spam IDLE on renew: %w", err)
			}
			if err := <-idleDone; err != nil {
				return fmt.Errorf("wait spam IDLE after renew: %w", err)
			}
		}

		drainSpamRead()
		hasExists := existsPending.Swap(false)
		if wokeByMarkRead && !hasExists {
			continue
		}
		if hasExists {
			if err := w.syncSelectedFast(ctx, client, spamMailbox, spamCur, true, spamRO, true); err != nil {
				return err
			}
			lastSnapshotInit = false
			continue
		}
		if err := refreshSpamView(wokeByManual); err != nil {
			return err
		}
	}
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
			hasExists := w.inboxExistsPending.Swap(false)
			checkSpam := !w.spamDedicatedActive.Load() && !hasExists
			if hasExists {
				if err := w.syncPrimaryAfterIdle(ctx, client, mailbox, true, checkSpam); err != nil {
					return err
				}
			} else {
				if err := w.refreshAndSync(ctx, client, mailbox, checkSpam, true); err != nil {
					return err
				}
			}
			continue
		default:
		}

		idleCmd, err := client.Idle()
		if err != nil {
			return fmt.Errorf("enter IDLE: %w", err)
		}
		w.markSessionHealthy()
		w.mgr.setStatus(w.account.ID, StateIdle, "idle", "")

		idleDone := make(chan error, 1)
		go func() {
			idleDone <- idleCmd.Wait()
		}()

		waitDur := imapIdleRenewInterval
		checkSpamOnTimer := false
		// Only interrupt INBOX IDLE for single-connection spam polling when dedicated Spam IDLE is NOT active!
		if !w.spamDedicatedActive.Load() && w.spamMailbox != "" && w.mgr.monitorSpam() && imapSpamCheckInterval > 0 && imapSpamCheckInterval < waitDur {
			waitDur = imapSpamCheckInterval
			checkSpamOnTimer = true
		}
		// Providers with unreliable IDLE push (e.g. QQ Mail) also run a lightweight periodic view refresh.
		if w.preferSelectForPush() && imapUnreliableIdleRefreshInterval > 0 && imapUnreliableIdleRefreshInterval < waitDur {
			waitDur = imapUnreliableIdleRefreshInterval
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

		drainedRead, err := w.drainIMAPMarkReadCount(client, mailbox)
		if err != nil {
			return err
		}
		hasExists := w.inboxExistsPending.Swap(false)
		// If woken solely to mark an already-used OTP read (no EXISTS, not timer), re-enter IDLE immediately!
		if wokeByManual && drainedRead > 0 && !hasExists {
			continue
		}
		shouldCheckSpam := !w.spamDedicatedActive.Load() && ((wokeByManual && !hasExists) || (wokeByTimer && checkSpamOnTimer))
		if hasExists {
			if err := w.syncPrimaryAfterIdle(ctx, client, mailbox, true, shouldCheckSpam); err != nil {
				return err
			}
		} else {
			if err := w.refreshAndSync(ctx, client, mailbox, shouldCheckSpam, wokeByManual); err != nil {
				return err
			}
		}
		if err := w.drainIMAPMarkRead(client, mailbox); err != nil {
			return err
		}
	}
}

// syncPrimaryAfterIdle avoids redundant `SELECT INBOX` when INBOX is already selected and initialized,
// cutting incremental wake-to-OTP network round trips from 4 RTTs down to 2 RTTs (`DONE` + single `UID FETCH`).
func (w *Worker) syncPrimaryAfterIdle(ctx context.Context, client *imapclient.Client, mailbox string, fastInlineBody bool, checkSpam bool) error {
	if w.cursor.initialized && w.cursor.uidValidity != 0 {
		if err := w.syncSelectedFast(ctx, client, mailbox, &w.cursor, false, w.selectedReadOnly, fastInlineBody); err != nil {
			return err
		}
		w.inboxSnapshotInit = false
	} else {
		if err := w.refreshAndSync(ctx, client, mailbox, false, true); err != nil {
			return err
		}
	}
	if checkSpam && !w.spamDedicatedActive.Load() && w.spamMailbox != "" && w.mgr.monitorSpam() {
		if err := w.syncSpamMailbox(ctx, client, mailbox, false, false); err != nil {
			return err
		}
	}
	return nil
}

// syncSelectedFast syncs incremental messages directly on the ALREADY-SELECTED mailbox (zero redundant SELECT!).
// When `inlineBody` is true (triggered by unilateral `* N EXISTS`), fetches metadata + up to 128 KiB BODY.PEEK[]
// in ONE single `UID FETCH` round trip!
func (w *Worker) syncSelectedFast(
	ctx context.Context,
	client *imapclient.Client,
	targetMailbox string,
	cur *cursorState,
	isSpam bool,
	targetReadOnly bool,
	inlineBody bool,
) error {
	sel := &imap.SelectData{
		UIDValidity: cur.uidValidity,
		NumMessages: 1, // non-zero placeholder for incremental UID range fetch (lastProcessedUID+1:*)
		ReadOnly:    targetReadOnly,
	}
	return w.syncTargetMailbox(ctx, client, sel, targetMailbox, cur, isSpam, false, targetReadOnly, inlineBody)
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
			if err := w.refreshAndSync(ctx, client, mailbox, true, true); err != nil {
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
			if err := w.refreshAndSync(ctx, client, mailbox, checkSpam, false); err != nil {
				return err
			}
		}
	}
}

func (w *Worker) refreshAndSync(ctx context.Context, client *imapclient.Client, mailbox string, checkSpam bool, forceFetch bool) error {
	// Refresh mailbox snapshot using the same read-only/read-write strategy as initial selection.
	wantRO := w.wantLogicalReadOnly()
	openRO := w.openMailboxReadOnly()
	sel, err := client.Select(mailbox, &imap.SelectOptions{ReadOnly: openRO}).Wait()
	if err != nil {
		return fmt.Errorf("re-select %s: %w", mailbox, err)
	}
	w.selectedReadOnly = wantRO || sel.ReadOnly
	unchanged := !forceFetch &&
		w.inboxSnapshotInit &&
		w.cursor.initialized &&
		sel.UIDValidity != 0 &&
		sel.UIDValidity == w.cursor.uidValidity &&
		sel.UIDValidity == w.inboxLastUIDValidity &&
		sel.UIDNext > 0 &&
		sel.UIDNext == w.inboxLastUIDNext &&
		sel.NumMessages == w.inboxLastNumMsgs &&
		sel.UIDNext <= w.cursor.lastProcessedUID+1
	if unchanged {
		w.mgr.markSynced(w.account.ID)
	} else {
		if err := w.syncTargetMailbox(ctx, client, sel, mailbox, &w.cursor, false, !w.cursor.initialized, w.selectedReadOnly, false); err != nil {
			w.inboxSnapshotInit = false
			return err
		}
		w.recordInboxSnapshot(sel)
	}
	if checkSpam && !w.spamDedicatedActive.Load() && w.spamMailbox != "" && w.mgr.monitorSpam() {
		if err := w.syncSpamMailbox(ctx, client, mailbox, false, forceFetch); err != nil {
			return err
		}
	}
	return nil
}

func (w *Worker) drainIMAPMarkRead(client *imapclient.Client, primaryMailbox string) error {
	_, err := w.drainIMAPMarkReadCount(client, primaryMailbox)
	return err
}

func (w *Worker) drainIMAPMarkReadCount(client *imapclient.Client, primaryMailbox string) (int, error) {
	count := 0
	for {
		select {
		case ref := <-w.markReadCh:
			if ref.AccountID != w.account.ID || ref.AccountVersion != w.account.Version || ref.Transport != "imap" {
				continue
			}
			if config.NormalizeMarkReadMode(w.account.MarkReadMode) != config.MarkReadOnUsed {
				continue
			}
			count++
			if ref.Mailbox == primaryMailbox {
				w.markIMAPUIDReadOnSelected(client, primaryMailbox, w.cursor.uidValidity, w.selectedReadOnly, ref.Mailbox, ref.UIDValidity, imap.UID(ref.IMAPUID))
			} else if !w.spamDedicatedActive.Load() && w.spamMailbox != "" && ref.Mailbox == w.spamMailbox && ref.UIDValidity == w.spamCursor.uidValidity {
				if err := w.markIMAPSpamUIDRead(client, primaryMailbox, ref.UIDValidity, imap.UID(ref.IMAPUID)); err != nil {
					return count, err
				}
			}
		default:
			return count, nil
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
	inlineBody bool,
) error {
	if sel == nil {
		return nil
	}

	if cur.uidValidity != sel.UIDValidity {
		cur.reset(sel.UIDValidity)
		isStartup = true
		inlineBody = false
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
	// When `inlineBody` is true (incremental IDLE wakeup after `* N EXISTS`), fetch metadata AND up to
	// 128 KiB of BODY.PEEK[] in a single network round trip!
	var metaMsgs []*imapclient.FetchMessageBuffer
	var err error
	var inlineSection *imap.FetchItemBodySection
	metaOpts := &imap.FetchOptions{
		UID:          true,
		InternalDate: true,
		RFC822Size:   true,
	}
	if inlineBody && !isStartup && cur.initialized {
		inlineSection = &imap.FetchItemBodySection{
			Peek:    true,
			Partial: &imap.SectionPartial{Offset: 0, Size: inlineFastFetchBytes},
		}
		metaOpts.BodySection = []*imap.FetchItemBodySection{inlineSection}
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
	// On startup keep the tight catchup cap so historical inbox messages are never flooded;
	// during live delta sync allow up to MaxParsedTTLSeconds before parsing so emails with explicit
	// longer validity (e.g. "valid for 30 minutes") survive reconnects; Store.Add enforces exact effectiveTTL.
	catchupWindow := time.Duration(otp.MaxParsedTTLSeconds) * time.Second
	if isStartup {
		catchupWindow = ttl
		if catchupWindow > maxStartupCatchupDur {
			catchupWindow = maxStartupCatchupDur
		}
	}

	type freshItem struct {
		uid          imap.UID
		size         int64
		internalDate time.Time
		inlineRaw    []byte
	}
	var fresh []freshItem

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
		var raw []byte
		if inlineSection != nil {
			raw = m.FindBodySection(inlineSection)
			if len(raw) == 0 {
				raw = m.FindBodySection(&imap.FetchItemBodySection{Peek: true})
			}
		}
		fresh = append(fresh, freshItem{
			uid:          m.UID,
			size:         m.RFC822Size,
			internalDate: m.InternalDate,
			inlineRaw:    raw,
		})
	}

	for _, item := range fresh {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if len(item.inlineRaw) > 0 {
			found := w.ingestRawEmail(client, targetMailbox, cur.uidValidity, targetReadOnly, isSpam, item.uid, item.internalDate, item.inlineRaw)
			// Only fall back to a second larger fetch if message exceeded 128 KiB and OTP wasn't in the first 128 KiB.
			if !found && item.size > inlineFastFetchBytes {
				if err := w.fetchAndIngestOne(client, targetMailbox, cur.uidValidity, targetReadOnly, isSpam, item.uid, item.size, item.internalDate); err != nil {
					return err
				}
			}
			cur.markSeen(item.uid)
			continue
		}
		if err := w.fetchAndIngestOne(client, targetMailbox, cur.uidValidity, targetReadOnly, isSpam, item.uid, item.size, item.internalDate); err != nil {
			return err
		}
		cur.markSeen(item.uid)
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
	w.ingestRawEmail(client, mailbox, uidValidity, selectedReadOnly, isSpam, uid, internalDate, raw)
	return nil
}

func (w *Worker) ingestRawEmail(
	client *imapclient.Client,
	mailbox string,
	uidValidity uint32,
	selectedReadOnly bool,
	isSpam bool,
	uid imap.UID,
	internalDate time.Time,
	raw []byte,
) bool {
	parsed, err := ParseEmail(raw)
	if err != nil {
		return false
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
		return false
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
		TTLSeconds:      res.TTLSeconds,
		MailRef:         mailRef,
	})

	if addRes.Accepted && !addRes.Duplicate && res.AutoMarkEligible &&
		config.NormalizeMarkReadMode(w.account.MarkReadMode) == config.MarkReadOnExtract {
		w.markIMAPUIDReadOnSelected(client, mailbox, uidValidity, selectedReadOnly, mailbox, uidValidity, uid)
	}
	return true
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

func isTransientIdleDisconnect(err error) bool {
	if err == nil {
		return false
	}
	var imapErr *imap.Error
	if errors.As(err, &imapErr) {
		return imapErr.Type == imap.StatusResponseTypeBye
	}
	if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) || errors.Is(err, net.ErrClosed) {
		return true
	}
	low := strings.ToLower(err.Error())
	return strings.Contains(low, "eof") ||
		strings.Contains(low, "connection reset by peer") ||
		strings.Contains(low, "forcibly closed") ||
		strings.Contains(low, "broken pipe") ||
		strings.Contains(low, "use of closed network connection") ||
		strings.Contains(low, "bye")
}

func formatWorkerDisconnectError(err error) string {
	if err == nil {
		return ""
	}
	if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) {
		return "长连接被服务器或代理断开 (EOF), 正在自动重连"
	}
	low := strings.ToLower(err.Error())
	switch {
	case strings.Contains(low, "eof") || strings.Contains(low, "connection closed"):
		return "长连接被服务器或代理断开 (EOF), 正在自动重连"
	case strings.Contains(low, "connection reset") || strings.Contains(low, "forcibly closed") || strings.Contains(low, "broken pipe"):
		return "网络连接被重置, 正在自动重连"
	case strings.Contains(low, "i/o timeout") || strings.Contains(low, "deadline exceeded"):
		return "连接或响应超时, 正在自动重连"
	case strings.Contains(low, "no such host"):
		return "无法解析邮件服务器地址, 请检查网络或代理设置"
	default:
		return err.Error()
	}
}

// Keep unused import check satisfied cleanly.
var _ = sync.Mutex{}
