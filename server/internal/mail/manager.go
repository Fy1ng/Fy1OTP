package mail

import (
	"context"
	"sync"
	"time"

	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/oauth"
	"github.com/fy1ng/fy1otp/internal/otp"
)

const maxConcurrentDials = 4

// Manager supervises all per-account IMAP workers, synchronizing hot reloads cleanly.
type Manager struct {
	syncMu   sync.Mutex // serializes SyncFromConfig & Stop so concurrent updates never resurrect deleted workers
	mu       sync.Mutex // guards statuses & workers map reads without blocking worker callbacks during w.stop()
	parent   context.Context
	cfgStore *config.Store
	otpStore *otp.Store
	oauthMgr *oauth.Manager

	onOTP    func(otp.IngestRequest) otp.AddResult
	onStatus func(AccountStatus)

	dialSem  chan struct{}
	workers  map[string]*Worker
	statuses map[string]AccountStatus
	stopped  bool
}

// NewManager creates a mail worker supervisor.
func NewManager(
	cfgStore *config.Store,
	otpStore *otp.Store,
	oauthMgr *oauth.Manager,
	onOTP func(otp.IngestRequest) otp.AddResult,
	onStatus func(AccountStatus),
) *Manager {
	return &Manager{
		parent:   context.Background(),
		cfgStore: cfgStore,
		otpStore: otpStore,
		oauthMgr: oauthMgr,
		onOTP:    onOTP,
		onStatus: onStatus,
		dialSem:  make(chan struct{}, maxConcurrentDials),
		workers:  make(map[string]*Worker),
		statuses: make(map[string]AccountStatus),
	}
}

// SyncFromConfig reconciles running workers against current ServerConfig,
// serialized by syncMu so concurrent updates/deletes/Stop never resurrect removed workers.
func (m *Manager) SyncFromConfig() {
	m.syncMu.Lock()
	defer m.syncMu.Unlock()

	cfg := m.cfgStore.Get()

	m.mu.Lock()
	if m.stopped {
		m.mu.Unlock()
		return
	}

	desired := make(map[string]config.EmailAccount, len(cfg.Accounts))
	for _, acc := range cfg.Accounts {
		desired[acc.ID] = acc
	}

	var toStop []*Worker
	for id, w := range m.workers {
		acc, ok := desired[id]
		if !ok || !acc.Enabled || acc.Version != w.account.Version {
			toStop = append(toStop, w)
			delete(m.workers, id)
		}
	}
	// Prune status entries for deleted accounts.
	for id := range m.statuses {
		if _, ok := desired[id]; !ok {
			delete(m.statuses, id)
		}
	}
	m.mu.Unlock()

	// Wait for old workers outside m.mu so worker callbacks calling setStatus never deadlock.
	for _, w := range toStop {
		w.stop()
	}

	m.mu.Lock()
	if m.stopped {
		m.mu.Unlock()
		return
	}
	for _, acc := range cfg.Accounts {
		if !acc.Enabled {
			m.statuses[acc.ID] = AccountStatus{
				AccountID: acc.ID,
				State:     StateDisabled,
				UpdatedAt: time.Now().UTC(),
			}
			continue
		}
		if _, running := m.workers[acc.ID]; !running {
			w := newWorker(m, acc)
			m.workers[acc.ID] = w
			w.start(m.parent)
		}
	}
	m.mu.Unlock()
}

// CheckNow wakes a specific account's worker immediately.
func (m *Manager) CheckNow(accountID string) bool {
	m.mu.Lock()
	w, ok := m.workers[accountID]
	m.mu.Unlock()
	if !ok {
		return false
	}
	w.triggerCheck()
	return true
}

// CheckAllNow wakes every running (enabled) email worker immediately,
// including primary INBOX, dedicated Spam IDLE, and workers waiting in backoff/auth retry.
func (m *Manager) CheckAllNow() int {
	m.mu.Lock()
	list := make([]*Worker, 0, len(m.workers))
	for _, w := range m.workers {
		list = append(list, w)
	}
	m.mu.Unlock()
	for _, w := range list {
		w.triggerCheck()
	}
	return len(list)
}

// EnqueueMarkRead schedules a generation-checked, non-blocking mark-read for an OTP email
// when the account is configured for MarkReadOnUsed. Never blocks HTTP/Hub callers.
func (m *Manager) EnqueueMarkRead(ref otp.MailRef) bool {
	if ref.AccountID == "" {
		return false
	}
	m.mu.Lock()
	w, ok := m.workers[ref.AccountID]
	m.mu.Unlock()
	if !ok {
		return false
	}
	if w.account.Version != ref.AccountVersion {
		return false
	}
	if config.NormalizeMarkReadMode(w.account.MarkReadMode) != config.MarkReadOnUsed {
		return false
	}
	expectedTransport := "imap"
	if w.account.AuthType == config.AuthOAuthGoogle {
		expectedTransport = "gmail_rest"
	}
	if ref.Transport != expectedTransport {
		return false
	}
	return w.enqueueMarkRead(ref)
}

// Statuses returns a snapshot of all account statuses.
func (m *Manager) Statuses() []AccountStatus {
	m.mu.Lock()
	defer m.mu.Unlock()
	out := make([]AccountStatus, 0, len(m.statuses))
	for _, st := range m.statuses {
		out = append(out, st)
	}
	return out
}

// StatusOf returns one account's current status.
func (m *Manager) StatusOf(accountID string) AccountStatus {
	m.mu.Lock()
	defer m.mu.Unlock()
	if st, ok := m.statuses[accountID]; ok {
		return st
	}
	return AccountStatus{AccountID: accountID, State: StateDisabled, UpdatedAt: time.Now().UTC()}
}

// Stop cancels and awaits every active email worker cleanly.
func (m *Manager) Stop() {
	m.syncMu.Lock()
	defer m.syncMu.Unlock()

	m.mu.Lock()
	m.stopped = true
	workers := make([]*Worker, 0, len(m.workers))
	for id, w := range m.workers {
		workers = append(workers, w)
		delete(m.workers, id)
	}
	m.mu.Unlock()

	for _, w := range workers {
		w.stop()
	}
}

func (m *Manager) globalProxy() string {
	return m.cfgStore.Get().GlobalProxy
}

func (m *Manager) monitorSpam() bool {
	return m.cfgStore.Get().EffectiveMonitorSpam()
}

func (m *Manager) acquireDial(ctx context.Context) error {
	select {
	case m.dialSem <- struct{}{}:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (m *Manager) releaseDial() {
	select {
	case <-m.dialSem:
	default:
	}
}

func (m *Manager) setStatus(accountID string, state WorkerState, mode, errMsg string) {
	now := time.Now().UTC()
	m.mu.Lock()
	prev := m.statuses[accountID]
	st := AccountStatus{
		AccountID:  accountID,
		State:      state,
		Mode:       mode,
		LastError:  errMsg,
		LastSyncAt: prev.LastSyncAt,
		UpdatedAt:  now,
	}
	m.statuses[accountID] = st
	cb := m.onStatus
	m.mu.Unlock()

	if cb != nil {
		cb(st)
	}
}

func (m *Manager) markSynced(accountID string) {
	now := time.Now().UTC()
	m.mu.Lock()
	st := m.statuses[accountID]
	st.AccountID = accountID
	st.LastSyncAt = &now
	st.UpdatedAt = now
	m.statuses[accountID] = st
	cb := m.onStatus
	m.mu.Unlock()

	if cb != nil {
		cb(st)
	}
}

func (m *Manager) onOTPIngested(req otp.IngestRequest) otp.AddResult {
	if m.onOTP != nil {
		return m.onOTP(req)
	}
	return otp.AddResult{}
}
