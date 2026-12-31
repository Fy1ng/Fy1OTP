package api

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"io/fs"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gorilla/websocket"

	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/discovery"
	"github.com/fy1ng/fy1otp/internal/hub"
	"github.com/fy1ng/fy1otp/internal/mail"
	"github.com/fy1ng/fy1otp/internal/oauth"
	"github.com/fy1ng/fy1otp/internal/otp"
)

const (
	AppVersion                 = "0.1.0"
	sessionCookieName          = "fy1otp_session"
	maxJSONBodyBytes           = 256 * 1024
	wsTicketTTL                = 30 * time.Second
	maxWSTickets               = 256
	defaultDeviceHeartbeatSec  = 45
	defaultDeviceOnlineTTL     = 150 * time.Second
	defaultDeviceSleepingTTL   = 4 * time.Hour
	defaultDeviceSweepInterval = 15 * time.Second
	deviceBroadcastMinGap      = 60 * time.Second
)

type devicePresenceState string

const (
	deviceStateOnline   devicePresenceState = "online"
	deviceStateSleeping devicePresenceState = "sleeping"
	deviceStatePaused   devicePresenceState = "paused"
	deviceStateOffline  devicePresenceState = "offline"
)

type devicePresenceEntry struct {
	State           devicePresenceState
	LastHeartbeatAt time.Time
	LastBroadcastAt time.Time
}

// PairedDeviceView merges persisted non-sensitive device metadata with live in-memory presence.
type PairedDeviceView struct {
	ID              string `json:"id"`
	Name            string `json:"name"`
	PairedAt        string `json:"pairedAt"`
	LastSeenAt      string `json:"lastSeenAt"`
	Status          string `json:"status"`
	LastHeartbeatAt string `json:"lastHeartbeatAt,omitempty"`
}

// PreparedListenChange represents a pre-bound TCP listener staged before config persistence:
//   - Commit starts serving HTTP & UDP discovery ONLY AFTER ServerConfig and auth settings have been committed.
//   - Rollback closes the staged listener and restores the prior listener (or marks unbound if recovery fails).
type PreparedListenChange struct {
	ActualBoundAddr string
	Commit          func()
	Rollback        func() error
}

// Options configures the core HTTP/WebSocket Server.
type Options struct {
	DataDir                    string
	EffectiveListenAddr        string   // actual runtime bind addr (overrides cfg.ListenAddr in /info & pairing)
	ExtraAllowedHosts          []string // operator-configured trusted hosts (e.g. Docker/NAS/reverse proxy)
	EnableWebUI                bool
	WebFS                      fs.FS // built frontend dist FS (optional)
	AllowLoopbackSyncEndpoints bool  // test-only override for loopback httptest sync sessions
	OnNewOTP                   func(entry otp.Entry)
	OnPrepareListenAddrChange  func(core *Server, prevAddr, nextAddr string) (*PreparedListenChange, error)
}

type pairingSession struct {
	PairID    string    `json:"pairId"`
	Token     string    `json:"pairingToken"`
	Endpoints []string  `json:"endpoints"`
	ExpiresAt time.Time `json:"expiresAt"`
	Used      bool      `json:"-"`
}

type wsTicket struct {
	ExpiresAt time.Time
	Epoch     uint64
}

// Server ties together Config, OTP Store, Email Manager, OAuth Manager, WebSocket Hub, and HTTP API.
type Server struct {
	opts     Options
	cfgStore *config.Store
	otpStore *otp.Store
	hub      *hub.Hub
	oauthMgr *oauth.Manager
	mailMgr  *mail.Manager

	lanScanner    *discovery.CoalescedScanner
	discoveryResp *discovery.Responder

	authEpoch  atomic.Uint64
	lanEpoch   atomic.Uint64
	settingsMu sync.Mutex

	mu                  sync.Mutex
	effectiveAddr       string
	listenUnbound       bool
	sessions            map[string]time.Time
	wsTickets           map[string]wsTicket
	pairings            map[string]*pairingSession
	accountSyncs        map[string]*accountSyncSession
	devicePresence      map[string]*devicePresenceEntry
	deviceOnlineTTL     time.Duration
	deviceSleepingTTL   time.Duration
	deviceSweepInterval time.Duration
	presenceStopCh      chan struct{}
	presenceStopOnce    sync.Once

	onNewOTP func(otp.Entry)
}

// NewServer builds and wires a complete Fy1OTP core server instance.
func NewServer(cfgStore *config.Store, opts Options) *Server {
	cfg := cfgStore.Get()
	otpStore := otp.NewStore(cfg.OTPTTLSeconds, nil)
	wsHub := hub.New()

	s := &Server{
		opts:                opts,
		cfgStore:            cfgStore,
		otpStore:            otpStore,
		hub:                 wsHub,
		lanScanner:          discovery.NewCoalescedScanner(discovery.ScanOptions{}),
		effectiveAddr:       strings.TrimSpace(opts.EffectiveListenAddr),
		sessions:            make(map[string]time.Time),
		wsTickets:           make(map[string]wsTicket),
		pairings:            make(map[string]*pairingSession),
		accountSyncs:        make(map[string]*accountSyncSession),
		devicePresence:      make(map[string]*devicePresenceEntry),
		deviceOnlineTTL:     defaultDeviceOnlineTTL,
		deviceSleepingTTL:   defaultDeviceSleepingTTL,
		deviceSweepInterval: defaultDeviceSweepInterval,
		presenceStopCh:      make(chan struct{}),
		onNewOTP:            opts.OnNewOTP,
	}

	s.oauthMgr = oauth.NewManager(func(accountID string, expectedVersion uint64, tok oauth.TokenResult) error {
		committed, err := s.cfgStore.UpdateAccountTokens(accountID, expectedVersion, tok.AccessToken, tok.RefreshToken, tok.ExpiresAt, true)
		if err != nil {
			return err
		}
		if !committed {
			return fmt.Errorf("账号在授权期间已被修改或删除, 请重新发起授权")
		}
		if s.mailMgr != nil {
			s.mailMgr.SyncFromConfig()
		}
		return nil
	})

	s.mailMgr = mail.NewManager(
		cfgStore,
		otpStore,
		s.oauthMgr,
		func(req otp.IngestRequest) otp.AddResult {
			return s.ingestAndBroadcast(req)
		},
		func(st mail.AccountStatus) {
			s.hub.Broadcast(hub.Event{
				Type: "account.status",
				Data: st,
			})
		},
	)

	go s.runPresenceSweeper()

	return s
}

// StartWorkers starts background email listeners for all enabled accounts.
func (s *Server) StartWorkers() {
	s.mailMgr.SyncFromConfig()
}

// SetEffectiveListenAddr updates the runtime bound listener address safely.
// When narrowing from LAN to loopback-only, increments lanEpoch and evicts non-loopback WebSockets.
func (s *Server) SetEffectiveListenAddr(addr string) {
	trimmed := strings.TrimSpace(addr)
	_, nonLoopback := discovery.IsNonLoopbackBoundAddrString(trimmed)

	s.mu.Lock()
	s.effectiveAddr = trimmed
	s.listenUnbound = false
	if !nonLoopback {
		s.lanEpoch.Add(1)
	}
	s.mu.Unlock()

	if !nonLoopback {
		s.hub.DisconnectNonLoopback()
	}
}

// SetListenUnbound marks the external TCP listener as currently down (e.g., if both target and fallback binds failed),
// stops passive UDP LAN discovery, and disconnects non-loopback WebSocket subscribers.
func (s *Server) SetListenUnbound() {
	s.mu.Lock()
	s.effectiveAddr = ""
	s.listenUnbound = true
	s.lanEpoch.Add(1)
	resp := s.discoveryResp
	s.discoveryResp = nil
	s.mu.Unlock()

	if resp != nil {
		resp.Close()
	}
	s.hub.DisconnectNonLoopback()
}

// StartLANDiscovery starts the passive UDP discovery responder ONLY if boundAddr
// is actually bound to a LAN interface (0.0.0.0 / :: / RFC1918 IP).
func (s *Server) StartLANDiscovery(boundAddr net.Addr) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.discoveryResp != nil {
		s.discoveryResp.Close()
		s.discoveryResp = nil
	}
	s.discoveryResp = discovery.StartResponderIfLAN(boundAddr, AppVersion, func() bool {
		cfg := s.cfgStore.Get()
		return cfg.AuthEnabled && cfg.SharedSecret != ""
	})
}

// Close shuts down email workers, OAuth pollers, discovery responder, presence sweeper, WebSocket connections, and wipes in-memory OTPs.
func (s *Server) Close() {
	s.presenceStopOnce.Do(func() {
		close(s.presenceStopCh)
	})
	s.mu.Lock()
	resp := s.discoveryResp
	s.discoveryResp = nil
	for id, sess := range s.accountSyncs {
		sess.zero()
		delete(s.accountSyncs, id)
	}
	s.mu.Unlock()
	if resp != nil {
		resp.Close()
	}
	s.oauthMgr.Cancel()
	s.mailMgr.Stop()
	s.hub.Close()
	s.otpStore.Close()
}

// LatestOTP returns the newest active unused OTP (used by Desktop Tray quick copy).
func (s *Server) LatestOTP() (otp.Entry, bool) {
	return s.otpStore.Latest()
}

// GetOTPByID returns an active (non-expired) OTP by exact ID (never falls back to latest).
func (s *Server) GetOTPByID(id string) (otp.Entry, bool) {
	return s.otpStore.Get(id)
}

// MarkOTPUsed atomically marks an OTP as used, broadcasts otp.used via Hub,
// and enqueues mail mark-read when configured (shared by HTTP API and Desktop host).
func (s *Server) MarkOTPUsed(id string) (entry otp.Entry, seq uint64, changed bool, found bool) {
	seq = s.hub.Publish(func() (hub.Event, bool) {
		entry, _, changed, found = s.otpStore.MarkUsed(id)
		if !found || !changed {
			return hub.Event{}, false
		}
		return hub.Event{
			Type: "otp.used",
			Data: map[string]any{"id": entry.ID, "usedAt": entry.UsedAt},
		}, true
	})
	if changed && entry.MailRef != nil && s.mailMgr != nil {
		s.mailMgr.EnqueueMarkRead(*entry.MailRef)
	}
	return entry, seq, changed, found
}

// HasLoopbackBrowserOtpFocus reports whether a verified loopback browser extension
// currently reports a focused browser window whose active tab contains an OTP input field.
func (s *Server) HasLoopbackBrowserOtpFocus(foregroundBrowserFamily string) bool {
	return s.hub.HasLoopbackBrowserOtpFocus(time.Now().UTC(), 50*time.Second, foregroundBrowserFamily)
}

// SubscribeEvents returns an in-process ordered channel of Hub events (otp.new/used/deleted/cleared).
func (s *Server) SubscribeEvents() (<-chan hub.Event, func()) {
	return s.hub.SubscribeLocal()
}

// TrayStatusSnapshot returns the current active unread OTP count, earliest unread expiry time,
// and whether any enabled mailbox worker is currently in a warning/error state.
func (s *Server) TrayStatusSnapshot(now time.Time) (unreadCount int, nextExpiry time.Time, hasWarning bool) {
	if s.otpStore != nil {
		items, _ := s.otpStore.List("", false)
		for _, item := range items {
			if item.UsedAt != nil {
				continue
			}
			if !item.ExpiresAt.IsZero() && !now.Before(item.ExpiresAt) {
				continue
			}
			unreadCount++
			if !item.ExpiresAt.IsZero() && (nextExpiry.IsZero() || item.ExpiresAt.Before(nextExpiry)) {
				nextExpiry = item.ExpiresAt
			}
		}
	}
	if s.cfgStore != nil && s.mailMgr != nil {
		cfg := s.cfgStore.Get()
		for _, acc := range cfg.Accounts {
			if !acc.Enabled {
				continue
			}
			st := s.mailMgr.StatusOf(acc.ID).State
			if st == mail.StateAuthError || st == mail.StateReconnecting {
				hasWarning = true
				break
			}
		}
	}
	return unreadCount, nextExpiry, hasWarning
}

// ConfigStore exposes the server config store.
func (s *Server) ConfigStore() *config.Store {
	return s.cfgStore
}

// Handler returns the complete http.Handler with Host/Origin protection, optional auth, REST API, WebSocket, and embedded Web UI.
func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()

	// Public endpoints
	mux.HandleFunc("GET /api/v1/health", s.handleHealth)
	mux.HandleFunc("POST /api/v1/auth/session", s.handleLoginSession)
	mux.HandleFunc("DELETE /api/v1/auth/session", s.handleLogoutSession)
	mux.HandleFunc("GET /api/v1/oauth/callback", s.handleOAuthCallback)
	mux.HandleFunc("POST /api/v1/pairing/claim", s.handlePairingClaim)
	mux.HandleFunc("POST /api/v1/accounts/sync/claim", s.handleClaimAccountSync)
	// Account sync control endpoints enforce their own stricter loopback/auth + non-extension gate.
	mux.HandleFunc("POST /api/v1/accounts/sync/session", s.handleCreateAccountSync)
	mux.HandleFunc("DELETE /api/v1/accounts/sync/session/{syncId}", s.handleCancelAccountSync)

	// Protected endpoints (zero-friction when AuthEnabled==false)
	// /api/v1/auth/ws-ticket binds auth validation and ticket minting to the same authEpoch atomically.
	mux.HandleFunc("POST /api/v1/auth/ws-ticket", s.handleCreateWSTicket)
	mux.Handle("GET /api/v1/info", s.requireAuth(http.HandlerFunc(s.handleInfo)))
	mux.Handle("GET /api/v1/otps", s.requireAuth(http.HandlerFunc(s.handleListOTPs)))
	mux.Handle("POST /api/v1/otps/{id}/used", s.requireAuth(http.HandlerFunc(s.handleMarkOTPUsed)))
	mux.Handle("DELETE /api/v1/otps/{id}", s.requireAuth(http.HandlerFunc(s.handleDeleteOTP)))
	mux.Handle("POST /api/v1/otps/clear", s.requireAuth(http.HandlerFunc(s.handleClearOTPs)))

	mux.Handle("POST /api/v1/ingest/sms", s.requireAuth(http.HandlerFunc(s.handleIngestSMS)))
	mux.Handle("POST /api/v1/ingest/simulate", s.requireAuth(http.HandlerFunc(s.handleSimulate)))

	mux.Handle("POST /api/v1/pairing/session", s.requireAuth(http.HandlerFunc(s.handleCreatePairing)))
	mux.Handle("GET /api/v1/devices", s.requireAuth(http.HandlerFunc(s.handleListDevices)))
	mux.Handle("POST /api/v1/devices/heartbeat", s.requireAuth(http.HandlerFunc(s.handleDeviceHeartbeat)))
	mux.Handle("DELETE /api/v1/devices/{id}", s.requireAuth(http.HandlerFunc(s.handleDeleteDevice)))
	mux.Handle("POST /api/v1/discovery/lan", s.requireAuth(http.HandlerFunc(s.handleDiscoverLAN)))

	mux.Handle("GET /api/v1/accounts", s.requireAuth(http.HandlerFunc(s.handleListAccounts)))
	mux.Handle("POST /api/v1/accounts", s.requireAuth(http.HandlerFunc(s.handleCreateAccount)))
	mux.Handle("PUT /api/v1/accounts/reorder", s.requireAuth(http.HandlerFunc(s.handleReorderAccounts)))
	mux.Handle("PUT /api/v1/accounts/{id}", s.requireAuth(http.HandlerFunc(s.handleUpdateAccount)))
	mux.Handle("DELETE /api/v1/accounts/{id}", s.requireAuth(http.HandlerFunc(s.handleDeleteAccount)))
	mux.Handle("POST /api/v1/accounts/check-now", s.requireAuth(http.HandlerFunc(s.handleCheckAllAccountsNow)))
	mux.Handle("POST /api/v1/accounts/{id}/test", s.requireAuth(http.HandlerFunc(s.handleTestAccount)))
	mux.Handle("POST /api/v1/accounts/{id}/check-now", s.requireAuth(http.HandlerFunc(s.handleCheckAccountNow)))

	mux.Handle("GET /api/v1/settings", s.requireAuth(http.HandlerFunc(s.handleGetSettings)))
	mux.Handle("PUT /api/v1/settings", s.requireAuth(http.HandlerFunc(s.handleUpdateSettings)))

	mux.Handle("GET /api/v1/oauth/providers", s.requireAuth(http.HandlerFunc(s.handleOAuthProviders)))
	mux.Handle("POST /api/v1/oauth/start", s.requireAuth(http.HandlerFunc(s.handleOAuthStart)))
	mux.Handle("GET /api/v1/oauth/status/{flowId}", s.requireAuth(http.HandlerFunc(s.handleOAuthStatus)))

	// /ws enforces epoch-bound ticket or standard auth directly before upgrade and hub registration.
	mux.HandleFunc("GET /ws", s.handleWebSocket)

	// Shared static Web UI
	if s.opts.EnableWebUI && s.opts.WebFS != nil {
		mux.Handle("/", spaHandler(s.opts.WebFS))
	} else {
		mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path == "/" {
				writeJSON(w, http.StatusOK, map[string]any{
					"service": "Fy1OTP Headless Server",
					"version": AppVersion,
					"webUI":   false,
				})
				return
			}
			http.NotFound(w, r)
		})
	}

	return s.securityMiddleware(mux)
}

func (s *Server) securityMiddleware(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasPrefix(r.URL.Path, "/api/") {
			w.Header().Set("Cache-Control", "no-store")
			w.Header().Set("X-Content-Type-Options", "nosniff")
		}

		// 1. Validate Host header to block DNS rebinding attacks.
		if !s.isAllowedHost(r.Host) {
			writeError(w, http.StatusForbidden, "untrusted Host header")
			return
		}

		// 2. Validate Origin header strictly to block drive-by websites from reading localhost/LAN OTPs.
		origin := strings.TrimSpace(r.Header.Get("Origin"))
		if origin != "" {
			if !s.isAllowedOrigin(origin) {
				writeError(w, http.StatusForbidden, "untrusted Origin header")
				return
			}
			w.Header().Set("Access-Control-Allow-Origin", origin)
			w.Header().Set("Access-Control-Allow-Credentials", "true")
			w.Header().Set("Access-Control-Allow-Headers", "Content-Type, Authorization, X-Fy1OTP-Token")
			w.Header().Set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS")
			w.Header().Set("Vary", "Origin")
		}

		if r.Method == http.MethodOptions {
			w.WriteHeader(http.StatusNoContent)
			return
		}

		next.ServeHTTP(w, r)
	})
}

func (s *Server) isAllowedHost(rawHost string) bool {
	host := stripPort(rawHost)
	if host == "" {
		return false
	}
	if isLoopbackHost(host) || host == "wails.localhost" {
		return true
	}
	if ip := net.ParseIP(host); ip != nil {
		for _, localIP := range detectLANIPs() {
			if localIP == host {
				return true
			}
		}
	}
	cfg := s.cfgStore.Get()
	for _, ah := range cfg.AllowedHosts {
		if strings.EqualFold(stripPort(ah), host) {
			return true
		}
	}
	for _, ah := range s.opts.ExtraAllowedHosts {
		if strings.EqualFold(stripPort(ah), host) {
			return true
		}
	}
	return false
}

func isExtensionOrigin(origin string) bool {
	low := strings.ToLower(strings.TrimSpace(origin))
	return strings.HasPrefix(low, "chrome-extension://") ||
		strings.HasPrefix(low, "moz-extension://") ||
		strings.HasPrefix(low, "safari-web-extension://")
}

func (s *Server) isAllowedOrigin(origin string) bool {
	low := strings.ToLower(origin)
	if isExtensionOrigin(low) || strings.HasPrefix(low, "wails://") {
		return true
	}
	u, err := url.Parse(origin)
	if err != nil {
		return false
	}
	if u.Scheme != "http" && u.Scheme != "https" {
		return false
	}
	return s.isAllowedHost(u.Host)
}

func (s *Server) requireAuth(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		cfg := s.cfgStore.Get()
		if !cfg.AuthEnabled || cfg.SharedSecret == "" {
			next.ServeHTTP(w, r)
			return
		}
		if s.checkRequestAuth(r, cfg.SharedSecret) {
			next.ServeHTTP(w, r)
			return
		}
		writeError(w, http.StatusUnauthorized, "authentication required")
	})
}

func (s *Server) checkRequestAuth(r *http.Request, secret string) bool {
	// 1. Authorization: Bearer <secret>
	if auth := strings.TrimSpace(r.Header.Get("Authorization")); strings.HasPrefix(auth, "Bearer ") {
		tok := strings.TrimSpace(strings.TrimPrefix(auth, "Bearer "))
		if constantEqual(tok, secret) {
			return true
		}
	}
	// 2. X-Fy1OTP-Token: <secret>
	if tok := strings.TrimSpace(r.Header.Get("X-Fy1OTP-Token")); tok != "" {
		if constantEqual(tok, secret) {
			return true
		}
	}
	// 3. HttpOnly session cookie (browser Web UI + browser WebSocket)
	if cookie, err := r.Cookie(sessionCookieName); err == nil && cookie.Value != "" {
		s.mu.Lock()
		exp, ok := s.sessions[cookie.Value]
		if ok && time.Now().After(exp) {
			delete(s.sessions, cookie.Value)
			ok = false
		}
		s.mu.Unlock()
		if ok {
			return true
		}
	}
	return false
}

func (s *Server) invalidateAllSessions() {
	s.mu.Lock()
	s.authEpoch.Add(1)
	clear(s.sessions)
	clear(s.wsTickets)
	s.mu.Unlock()
	s.hub.DisconnectAll()
}

func (s *Server) handleCreateWSTicket(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Pragma", "no-cache")

	// Capture authEpoch BEFORE reading config so a concurrent secret rotation is guaranteed to be detected.
	boundEpoch := s.authEpoch.Load()
	cfg := s.cfgStore.Get()
	if !cfg.AuthEnabled || cfg.SharedSecret == "" {
		writeJSON(w, http.StatusOK, map[string]any{
			"authRequired": false,
			"ticket":       "",
			"expiresIn":    0,
		})
		return
	}
	if !s.checkRequestAuth(r, cfg.SharedSecret) {
		writeError(w, http.StatusUnauthorized, "authentication required")
		return
	}

	ticket, ok := s.mintWSTicketForEpoch(boundEpoch)
	if !ok {
		writeError(w, http.StatusUnauthorized, "authentication state changed; please retry")
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"authRequired": true,
		"ticket":       ticket,
		"expiresIn":    int(wsTicketTTL.Seconds()),
	})
}

func (s *Server) mintWSTicketForEpoch(boundEpoch uint64) (string, bool) {
	now := time.Now()
	ticket := randomToken(32)

	s.mu.Lock()
	defer s.mu.Unlock()

	if s.authEpoch.Load() != boundEpoch {
		return "", false
	}

	for k, v := range s.wsTickets {
		if !now.Before(v.ExpiresAt) || v.Epoch != boundEpoch {
			delete(s.wsTickets, k)
		}
	}
	if len(s.wsTickets) >= maxWSTickets {
		var oldestKey string
		var oldestTime time.Time
		for k, v := range s.wsTickets {
			if oldestKey == "" || v.ExpiresAt.Before(oldestTime) {
				oldestKey = k
				oldestTime = v.ExpiresAt
			}
		}
		if oldestKey != "" {
			delete(s.wsTickets, oldestKey)
		}
	}
	s.wsTickets[ticket] = wsTicket{
		ExpiresAt: now.Add(wsTicketTTL),
		Epoch:     boundEpoch,
	}
	return ticket, true
}

func (s *Server) consumeWSTicket(raw string) (uint64, bool) {
	tok := strings.TrimSpace(raw)
	if tok == "" {
		return 0, false
	}
	now := time.Now()
	s.mu.Lock()
	defer s.mu.Unlock()
	t, ok := s.wsTickets[tok]
	if !ok {
		return 0, false
	}
	// Always consume single-use ticket on first lookup.
	delete(s.wsTickets, tok)
	curEpoch := s.authEpoch.Load()
	if !now.Before(t.ExpiresAt) || t.Epoch != curEpoch {
		return 0, false
	}
	return t.Epoch, true
}

func isWebSocketUpgrade(r *http.Request) bool {
	if !strings.EqualFold(strings.TrimSpace(r.Header.Get("Upgrade")), "websocket") {
		return false
	}
	for _, token := range strings.Split(r.Header.Get("Connection"), ",") {
		if strings.EqualFold(strings.TrimSpace(token), "upgrade") {
			return true
		}
	}
	return false
}

func (s *Server) handleHealth(w http.ResponseWriter, r *http.Request) {
	cfg := s.cfgStore.Get()
	writeJSON(w, http.StatusOK, map[string]any{
		"service":      discovery.ServiceID,
		"status":       "ok",
		"version":      AppVersion,
		"authRequired": cfg.AuthEnabled && cfg.SharedSecret != "",
	})
}

func (s *Server) handleDiscoverLAN(w http.ResponseWriter, r *http.Request) {
	// Strictly loopback-only caller enforcement: verify actual TCP peer IP and reject proxy-forwarded headers.
	if r.Header.Get("X-Forwarded-For") != "" || r.Header.Get("Forwarded") != "" {
		writeError(w, http.StatusForbidden, "LAN discovery is restricted to direct loopback callers")
		return
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = r.RemoteAddr
	}
	ip := net.ParseIP(strings.Trim(host, "[]"))
	if ip == nil || !ip.IsLoopback() {
		writeError(w, http.StatusForbidden, "LAN discovery is restricted to loopback callers")
		return
	}

	var scanReq struct {
		IncludeSubnetFallback bool `json:"includeSubnetFallback"`
	}
	if r.Body != nil {
		_ = json.NewDecoder(io.LimitReader(r.Body, 1024)).Decode(&scanReq)
	}

	items, err := s.lanScanner.ScanWithFallback(r.Context(), scanReq.IncludeSubnetFallback)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "LAN discovery failed: "+err.Error())
		return
	}
	if items == nil {
		items = []discovery.DiscoveredServer{}
	}
	via := "udp"
	for _, it := range items {
		if it.Source == "unicast" {
			via = "unicast"
			break
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"items": items,
		"via":   via,
	})
}

func (s *Server) handleLoginSession(w http.ResponseWriter, r *http.Request) {
	cfg := s.cfgStore.Get()
	if !cfg.AuthEnabled || cfg.SharedSecret == "" {
		writeJSON(w, http.StatusOK, map[string]any{"authenticated": true, "authRequired": false})
		return
	}
	var body struct {
		Secret string `json:"secret"`
	}
	if err := decodeJSON(r, &body); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	if !constantEqual(strings.TrimSpace(body.Secret), cfg.SharedSecret) {
		writeError(w, http.StatusUnauthorized, "invalid secret")
		return
	}

	sid := randomToken(32)
	exp := time.Now().Add(7 * 24 * time.Hour)
	s.mu.Lock()
	s.sessions[sid] = exp
	s.mu.Unlock()

	http.SetCookie(w, &http.Cookie{
		Name:     sessionCookieName,
		Value:    sid,
		Path:     "/",
		HttpOnly: true,
		SameSite: http.SameSiteStrictMode,
		Secure:   r.TLS != nil || strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "https"),
		Expires:  exp,
	})
	writeJSON(w, http.StatusOK, map[string]any{"authenticated": true})
}

func (s *Server) handleLogoutSession(w http.ResponseWriter, r *http.Request) {
	if c, err := r.Cookie(sessionCookieName); err == nil && c.Value != "" {
		s.mu.Lock()
		delete(s.sessions, c.Value)
		s.mu.Unlock()
	}
	http.SetCookie(w, &http.Cookie{
		Name:     sessionCookieName,
		Value:    "",
		Path:     "/",
		HttpOnly: true,
		SameSite: http.SameSiteStrictMode,
		MaxAge:   -1,
	})
	writeJSON(w, http.StatusOK, map[string]any{"authenticated": false})
}

func (s *Server) effectiveListenState(cfg config.ServerConfig) (addr string, unbound bool) {
	s.mu.Lock()
	eff := s.effectiveAddr
	unbound = s.listenUnbound
	s.mu.Unlock()
	if unbound {
		return "", true
	}
	if eff != "" {
		return eff, false
	}
	return strings.TrimSpace(cfg.ListenAddr), false
}

func (s *Server) isRuntimeLANAllowed() bool {
	cfg := s.cfgStore.Get()
	listen, unbound := s.effectiveListenState(cfg)
	if unbound {
		return false
	}
	_, nonLoopback := discovery.IsNonLoopbackBoundAddrString(listen)
	return nonLoopback
}

func (s *Server) handleInfo(w http.ResponseWriter, r *http.Request) {
	cfg := s.cfgStore.Get()
	listen, unbound := s.effectiveListenState(cfg)
	_, runtimeLAN := discovery.IsNonLoopbackBoundAddrString(listen)
	if unbound {
		runtimeLAN = false
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"version":       AppVersion,
		"listenAddr":    listen,
		"lanEnabled":    runtimeLAN,
		"lanEndpoints":  s.lanEndpoints(listen, unbound),
		"otpTtlSeconds": cfg.OTPTTLSeconds,
		"wsClients":     s.hub.ClientCount(),
	})
}

func (s *Server) handleListOTPs(w http.ResponseWriter, r *http.Request) {
	domain := r.URL.Query().Get("domain")
	includeUsed := r.URL.Query().Get("includeUsed") == "true"
	var (
		items   []otp.Entry
		snapSeq uint64
	)
	s.hub.ReadAtSeq(func(seq uint64) {
		items, _ = s.otpStore.List(domain, includeUsed)
		snapSeq = seq
	})
	writeJSON(w, http.StatusOK, map[string]any{
		"seq":   snapSeq,
		"items": items,
	})
}

func (s *Server) handleMarkOTPUsed(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	entry, seq, changed, found := s.MarkOTPUsed(id)
	if !found {
		writeError(w, http.StatusNotFound, "otp not found or expired")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"changed": changed,
		"seq":     seq,
		"otp":     entry,
	})
}

func (s *Server) handleDeleteOTP(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	var deleted bool
	seq := s.hub.Publish(func() (hub.Event, bool) {
		_, deleted = s.otpStore.Delete(id)
		if !deleted {
			return hub.Event{}, false
		}
		return hub.Event{
			Type: "otp.deleted",
			Data: map[string]any{"id": id},
		}, true
	})
	if !deleted {
		writeError(w, http.StatusNotFound, "otp not found")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"deleted": true, "seq": seq})
}

func (s *Server) handleClearOTPs(w http.ResponseWriter, r *http.Request) {
	seq := s.hub.Publish(func() (hub.Event, bool) {
		s.otpStore.Clear()
		return hub.Event{Type: "otp.cleared"}, true
	})
	writeJSON(w, http.StatusOK, map[string]any{"cleared": true, "seq": seq})
}

type smsIngestPayload struct {
	MessageID  string `json:"messageId"`
	DeviceID   string `json:"deviceId"`
	DeviceName string `json:"deviceName"`
	SimSlot    int    `json:"simSlot"`
	Sender     string `json:"sender"`
	Body       string `json:"body"`
	Code       string `json:"code"`
	Issuer     string `json:"issuer"`
	Redacted   bool   `json:"redacted"`
	AgeSeconds int    `json:"ageSeconds"`
	TTLSeconds int    `json:"ttlSeconds,omitempty"`
	ReceivedAt string `json:"receivedAt"`
}

func (s *Server) handleIngestSMS(w http.ResponseWriter, r *http.Request) {
	var p smsIngestPayload
	if err := decodeJSON(r, &p); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	s.processSMSIngest(w, p, false)
}

func (s *Server) handleSimulate(w http.ResponseWriter, r *http.Request) {
	var p struct {
		Channel    string `json:"channel"` // "sms" | "email"
		Sender     string `json:"sender"`
		SenderName string `json:"senderName"`
		Subject    string `json:"subject"`
		Body       string `json:"body"`
		DeviceName string `json:"deviceName"`
	}
	if err := decodeJSON(r, &p); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	ch := strings.ToLower(strings.TrimSpace(p.Channel))
	if ch == "" {
		ch = "sms"
	}
	if p.Body == "" {
		p.Body = "【Cloudflare】您的验证码是 482910，5分钟内有效，请勿泄露。"
	}
	if p.Sender == "" {
		if ch == "email" {
			p.Sender = "no-reply@notify.cloudflare.com"
			if p.Subject == "" {
				p.Subject = "Cloudflare Verification Code"
			}
		} else {
			p.Sender = "10690012345"
		}
	}

	res := otp.Extract(otp.ExtractInput{
		Channel:    ch,
		Sender:     p.Sender,
		SenderName: p.SenderName,
		Subject:    p.Subject,
		TextBody:   p.Body,
	})
	if !res.Found {
		writeJSON(w, http.StatusOK, map[string]any{"accepted": false, "reason": "no_otp_detected"})
		return
	}

	label := p.DeviceName
	if label == "" {
		if ch == "email" {
			label = "模拟邮件测试"
		} else {
			label = "模拟短信测试"
		}
	}

	addRes := s.ingestAndBroadcast(otp.IngestRequest{
		DedupeKey:   "sim:" + randomToken(8),
		Code:        res.Code,
		Channel:     ch,
		SourceLabel: label,
		Issuer:      res.Issuer,
		DomainHints: res.DomainHints,
		Sender:      p.Sender,
		Snippet:     res.Snippet,
		TTLSeconds:  res.TTLSeconds,
		Simulated:   true,
	})
	writeJSON(w, http.StatusOK, map[string]any{
		"accepted": addRes.Accepted,
		"seq":      addRes.Seq,
		"otp":      addRes.Entry,
	})
}

func (s *Server) processSMSIngest(w http.ResponseWriter, p smsIngestPayload, simulated bool) {
	if len(p.Sender) > 128 || len(p.Issuer) > 128 || len(p.DeviceName) > 128 || len(p.Body) > 4096 {
		writeError(w, http.StatusBadRequest, "field length exceeds limit")
		return
	}

	// Strict redacted contract: never accept plaintext body when redacted=true.
	if p.Redacted {
		if strings.TrimSpace(p.Body) != "" {
			writeError(w, http.StatusBadRequest, "redacted mode must not include non-empty body")
			return
		}
		if !otp.ValidateClientCode(p.Code) {
			writeError(w, http.StatusBadRequest, "redacted mode requires a valid code (3-16 ASCII alnum/hyphen chars)")
			return
		}
	}

	deviceID := strings.TrimSpace(p.DeviceID)
	if deviceID == "" {
		deviceID = "webhook"
	}
	var dedupeKey string
	if msgID := strings.TrimSpace(p.MessageID); msgID != "" {
		dedupeKey = "sms:" + deviceID + ":" + msgID
	} else {
		bucket := time.Now().Unix() / 120
		h := sha256.Sum256([]byte(fmt.Sprintf("%s|%s|%s|%s|%d", deviceID, p.Sender, p.Body, p.Code, bucket)))
		dedupeKey = "sms:" + deviceID + ":" + hex.EncodeToString(h[:8])
	}

	var srcTS *time.Time
	if p.ReceivedAt != "" {
		if t, err := time.Parse(time.RFC3339, p.ReceivedAt); err == nil {
			u := t.UTC()
			srcTS = &u
		}
	}

	code := strings.TrimSpace(p.Code)
	issuer := strings.TrimSpace(p.Issuer)
	var domainHints []string
	snippet := ""
	ttlSeconds := 0

	if !p.Redacted {
		ext := otp.Extract(otp.ExtractInput{
			Channel:  "sms",
			Sender:   p.Sender,
			TextBody: p.Body,
		})
		if ext.Found {
			code = ext.Code
			if issuer == "" {
				issuer = ext.Issuer
			}
			domainHints = ext.DomainHints
			snippet = ext.Snippet
			ttlSeconds = ext.TTLSeconds
		} else if !otp.ValidateClientCode(code) {
			writeJSON(w, http.StatusOK, map[string]any{"accepted": false, "reason": "no_otp_detected"})
			return
		}
		if ttlSeconds == 0 && p.TTLSeconds >= otp.MinParsedTTLSeconds {
			ttlSeconds = p.TTLSeconds
		}
	} else if p.TTLSeconds >= otp.MinParsedTTLSeconds {
		ttlSeconds = p.TTLSeconds
	}

	sourceLabel := strings.TrimSpace(p.DeviceName)
	if sourceLabel == "" {
		sourceLabel = "手机短信"
	}
	if p.SimSlot > 0 {
		sourceLabel = fmt.Sprintf("%s (SIM%d)", sourceLabel, p.SimSlot)
	}

	sourceDeviceID := ""
	if deviceID != "webhook" {
		sourceDeviceID = deviceID
	}

	res := s.ingestAndBroadcast(otp.IngestRequest{
		DedupeKey:       dedupeKey,
		Code:            code,
		Channel:         "sms",
		SourceLabel:     sourceLabel,
		SourceDeviceID:  sourceDeviceID,
		Issuer:          issuer,
		DomainHints:     domainHints,
		Sender:          p.Sender,
		Snippet:         snippet,
		Redacted:        p.Redacted,
		Simulated:       simulated,
		SourceTimestamp: srcTS,
		AgeSeconds:      p.AgeSeconds,
		TTLSeconds:      ttlSeconds,
	})
	if res.Accepted && deviceID != "webhook" && strings.TrimSpace(p.DeviceName) != "" {
		s.recordDeviceActivity(deviceID, strings.TrimSpace(p.DeviceName), false)
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"accepted":  res.Accepted,
		"duplicate": res.Duplicate,
		"reason":    res.Reason,
		"seq":       res.Seq,
		"otp":       res.Entry,
	})
}

func (s *Server) ingestAndBroadcast(req otp.IngestRequest) otp.AddResult {
	var res otp.AddResult
	seq := s.hub.Publish(func() (hub.Event, bool) {
		res = s.otpStore.Add(req)
		if res.Accepted && (!res.Duplicate || res.Upgraded) {
			return hub.Event{
				Type: "otp.new",
				Data: res.Entry,
			}, true
		}
		return hub.Event{}, false
	})
	res.Seq = seq
	if res.Accepted && !res.Duplicate && s.onNewOTP != nil {
		s.onNewOTP(res.Entry)
	}
	return res
}

func (s *Server) handleCreatePairing(w http.ResponseWriter, r *http.Request) {
	cfg := s.cfgStore.Get()
	listen, unbound := s.effectiveListenState(cfg)
	if unbound {
		writeError(w, http.StatusServiceUnavailable, "本地监听端口未就绪, 请在设置与模式中检查监听端口配置")
		return
	}
	endpoints := s.lanEndpoints(listen, false)
	if len(endpoints) == 0 {
		writeError(w, http.StatusServiceUnavailable, "当前无可用的监听地址, 请检查网络状态")
		return
	}
	pairID := "pair_" + randomToken(8)
	token := randomToken(16)
	ps := &pairingSession{
		PairID:    pairID,
		Token:     token,
		Endpoints: endpoints,
		ExpiresAt: time.Now().UTC().Add(5 * time.Minute),
	}

	s.mu.Lock()
	// GC expired pairing codes
	now := time.Now().UTC()
	for k, v := range s.pairings {
		if now.After(v.ExpiresAt) {
			delete(s.pairings, k)
		}
	}
	s.pairings[token] = ps
	s.mu.Unlock()

	qrPayload, _ := json.Marshal(map[string]any{
		"v":            1,
		"endpoints":    ps.Endpoints,
		"pairingToken": ps.Token,
		"authRequired": cfg.AuthEnabled && cfg.SharedSecret != "",
	})

	writeJSON(w, http.StatusOK, map[string]any{
		"pairId":       ps.PairID,
		"endpoints":    ps.Endpoints,
		"expiresAt":    ps.ExpiresAt,
		"qrPayload":    string(qrPayload),
		"authRequired": cfg.AuthEnabled && cfg.SharedSecret != "",
	})
}

func (s *Server) handlePairingClaim(w http.ResponseWriter, r *http.Request) {
	var body struct {
		PairingToken string `json:"pairingToken"`
		DeviceID     string `json:"deviceId"`
		DeviceName   string `json:"deviceName"`
	}
	if err := decodeJSON(r, &body); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}

	s.mu.Lock()
	ps, ok := s.pairings[body.PairingToken]
	if !ok || ps.Used || time.Now().UTC().After(ps.ExpiresAt) {
		s.mu.Unlock()
		writeError(w, http.StatusUnauthorized, "pairing token invalid or expired")
		return
	}
	ps.Used = true
	delete(s.pairings, body.PairingToken)
	s.mu.Unlock()

	devID := strings.TrimSpace(body.DeviceID)
	if len(devID) > 64 {
		devID = devID[:64]
	}
	if devID == "" {
		devID = "dev_" + randomToken(6)
	}
	devName := strings.TrimSpace(body.DeviceName)
	if len(devName) > 64 {
		devName = devName[:64]
	}
	if devName == "" {
		devName = "Android 手机"
	}
	pairedDev := s.recordDeviceActivity(devID, devName, true)
	s.hub.Publish(func() (hub.Event, bool) {
		return hub.Event{
			Type: "pairing.claimed",
			Data: map[string]any{
				"pairId": ps.PairID,
				"device": pairedDev,
			},
		}, true
	})

	cfg := s.cfgStore.Get()
	resp := map[string]any{
		"paired":       true,
		"serverName":   "Fy1OTP",
		"authRequired": cfg.AuthEnabled && cfg.SharedSecret != "",
	}
	// Only exchange token during the one-time claimed pairing handshake when auth is active.
	if cfg.AuthEnabled && cfg.SharedSecret != "" {
		resp["token"] = cfg.SharedSecret
	}
	writeJSON(w, http.StatusOK, resp)
}

const maxPairedDevices = 20

func (s *Server) runPresenceSweeper() {
	interval := s.deviceSweepInterval
	if interval <= 0 {
		interval = defaultDeviceSweepInterval
	}
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-s.presenceStopCh:
			return
		case now := <-ticker.C:
			s.sweepExpiredDevicePresence(now.UTC())
		}
	}
}

func (s *Server) sweepExpiredDevicePresence(now time.Time) {
	s.mu.Lock()
	var changedIDs []string
	for id, p := range s.devicePresence {
		if p == nil || (p.State != deviceStateOnline && p.State != deviceStateSleeping) {
			continue
		}
		next := s.effectivePresenceStateLocked(p, now)
		if next != p.State {
			p.State = next
			p.LastBroadcastAt = now
			changedIDs = append(changedIDs, id)
		}
	}
	s.mu.Unlock()

	if len(changedIDs) == 0 {
		return
	}

	cfg := s.cfgStore.Get()
	byID := make(map[string]config.PairedDevice, len(cfg.PairedDevices))
	for _, d := range cfg.PairedDevices {
		byID[d.ID] = d
	}
	for _, id := range changedIDs {
		dev, ok := byID[id]
		if !ok {
			continue
		}
		view := s.projectDevice(dev, now)
		s.hub.Publish(func() (hub.Event, bool) {
			return hub.Event{
				Type: "device.updated",
				Data: view,
			}, true
		})
	}
}

func (s *Server) effectivePresenceStateLocked(p *devicePresenceEntry, now time.Time) devicePresenceState {
	if p == nil {
		return deviceStateOffline
	}
	switch p.State {
	case deviceStatePaused:
		return deviceStatePaused
	case deviceStateOnline, deviceStateSleeping:
		onlineTTL := s.deviceOnlineTTL
		if onlineTTL <= 0 {
			onlineTTL = defaultDeviceOnlineTTL
		}
		if p.LastHeartbeatAt.IsZero() {
			return deviceStateOffline
		}
		elapsed := now.Sub(p.LastHeartbeatAt)
		if elapsed <= onlineTTL {
			return deviceStateOnline
		}
		sleepingTTL := s.deviceSleepingTTL
		if sleepingTTL <= 0 {
			sleepingTTL = defaultDeviceSleepingTTL
		}
		if sleepingTTL > onlineTTL && elapsed <= sleepingTTL {
			return deviceStateSleeping
		}
		return deviceStateOffline
	default:
		return deviceStateOffline
	}
}

// recordWebSocketDeviceActivity refreshes in-memory online presence from a verified native
// WebSocket ping/handshake without ever creating/resurrecting deleted devices or overriding paused state.
func (s *Server) recordWebSocketDeviceActivity(deviceID string, smsMonitoring bool) {
	cleanID := strings.TrimSpace(deviceID)
	if !smsMonitoring || cleanID == "" || len(cleanID) > 64 {
		return
	}
	cfg := s.cfgStore.Get()
	var existing config.PairedDevice
	found := false
	for _, d := range cfg.PairedDevices {
		if d.ID == cleanID {
			existing = d
			found = true
			break
		}
	}
	if !found {
		return
	}

	now := time.Now().UTC()
	s.mu.Lock()
	prev := s.devicePresence[cleanID]
	if prev != nil && prev.State == deviceStatePaused {
		s.mu.Unlock()
		return
	}
	prevEffective := s.effectivePresenceStateLocked(prev, now)
	var prevBroadcast time.Time
	if prev != nil {
		prevBroadcast = prev.LastBroadcastAt
	}
	shouldBroadcast := prevEffective != deviceStateOnline ||
		prevBroadcast.IsZero() ||
		now.Sub(prevBroadcast) >= deviceBroadcastMinGap
	nextBroadcast := prevBroadcast
	if shouldBroadcast {
		nextBroadcast = now
	}
	s.devicePresence[cleanID] = &devicePresenceEntry{
		State:           deviceStateOnline,
		LastHeartbeatAt: now,
		LastBroadcastAt: nextBroadcast,
	}
	view := s.projectDeviceLocked(existing, now)
	s.mu.Unlock()

	if shouldBroadcast {
		s.hub.Publish(func() (hub.Event, bool) {
			return hub.Event{
				Type: "device.updated",
				Data: view,
			}, true
		})
	}
}

func (s *Server) projectDeviceLocked(dev config.PairedDevice, now time.Time) PairedDeviceView {
	p := s.devicePresence[dev.ID]
	status := s.effectivePresenceStateLocked(p, now)
	lastSeen := dev.LastSeenAt
	lastHbISO := ""
	if p != nil && !p.LastHeartbeatAt.IsZero() {
		lastHbISO = p.LastHeartbeatAt.UTC().Format(time.RFC3339)
		prevTS, err := time.Parse(time.RFC3339, lastSeen)
		if err != nil || p.LastHeartbeatAt.After(prevTS) {
			lastSeen = lastHbISO
		}
	}
	return PairedDeviceView{
		ID:              dev.ID,
		Name:            dev.Name,
		PairedAt:        dev.PairedAt,
		LastSeenAt:      lastSeen,
		Status:          string(status),
		LastHeartbeatAt: lastHbISO,
	}
}

func (s *Server) projectDevice(dev config.PairedDevice, now time.Time) PairedDeviceView {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.projectDeviceLocked(dev, now)
}

func (s *Server) listDeviceViews(devices []config.PairedDevice) []PairedDeviceView {
	now := time.Now().UTC()
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]PairedDeviceView, 0, len(devices))
	for _, d := range devices {
		out = append(out, s.projectDeviceLocked(d, now))
	}
	return out
}

func (s *Server) recordDeviceActivity(deviceID, deviceName string, isPairing bool) PairedDeviceView {
	now := time.Now().UTC()
	nowISO := now.Format(time.RFC3339)
	cleanID := strings.TrimSpace(deviceID)
	if len(cleanID) > 64 {
		cleanID = cleanID[:64]
	}
	cleanName := strings.TrimSpace(deviceName)
	if len(cleanName) > 64 {
		cleanName = cleanName[:64]
	}
	if cleanName == "" {
		cleanName = "Android 手机"
	}

	var saved config.PairedDevice
	shouldPersist := true
	if !isPairing {
		// Avoid disk write amplification if an already-known device sends multiple SMS within 30s with unchanged name.
		cur := s.cfgStore.Get()
		for _, d := range cur.PairedDevices {
			if d.ID == cleanID {
				saved = d
				saved.LastSeenAt = nowISO
				if d.Name == cleanName {
					if prevTS, err := time.Parse(time.RFC3339, d.LastSeenAt); err == nil && now.Sub(prevTS) < 30*time.Second {
						shouldPersist = false
					}
				}
				break
			}
		}
	}

	if shouldPersist {
		_, err := s.cfgStore.Update(func(cfg *config.ServerConfig) error {
			existingPairedAt := nowISO
			filtered := make([]config.PairedDevice, 0, len(cfg.PairedDevices)+1)
			for _, d := range cfg.PairedDevices {
				if d.ID == cleanID {
					if d.PairedAt != "" && !isPairing {
						existingPairedAt = d.PairedAt
					}
					continue
				}
				filtered = append(filtered, d)
			}
			saved = config.PairedDevice{
				ID:         cleanID,
				Name:       cleanName,
				PairedAt:   existingPairedAt,
				LastSeenAt: nowISO,
			}
			updated := append([]config.PairedDevice{saved}, filtered...)
			if len(updated) > maxPairedDevices {
				updated = updated[:maxPairedDevices]
			}
			cfg.PairedDevices = updated
			return nil
		})
		if err != nil {
			saved = config.PairedDevice{
				ID:         cleanID,
				Name:       cleanName,
				PairedAt:   nowISO,
				LastSeenAt: nowISO,
			}
		}
	}

	s.mu.Lock()
	s.devicePresence[cleanID] = &devicePresenceEntry{
		State:           deviceStateOnline,
		LastHeartbeatAt: now,
		LastBroadcastAt: now,
	}
	view := s.projectDeviceLocked(saved, now)
	s.mu.Unlock()

	if !isPairing {
		s.hub.Publish(func() (hub.Event, bool) {
			return hub.Event{
				Type: "device.updated",
				Data: view,
			}, true
		})
	}
	return view
}

func (s *Server) handleDeviceHeartbeat(w http.ResponseWriter, r *http.Request) {
	var body struct {
		DeviceID   string `json:"deviceId"`
		DeviceName string `json:"deviceName"`
		Status     string `json:"status"`
	}
	if err := decodeJSON(r, &body); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}

	cleanID := strings.TrimSpace(body.DeviceID)
	if len(cleanID) > 64 {
		cleanID = cleanID[:64]
	}
	if cleanID == "" {
		writeError(w, http.StatusBadRequest, "missing deviceId")
		return
	}

	rawStatus := strings.ToLower(strings.TrimSpace(body.Status))
	if rawStatus == "" {
		rawStatus = string(deviceStateOnline)
	}
	switch rawStatus {
	case string(deviceStateOnline), string(deviceStatePaused), "unpaired":
	default:
		writeError(w, http.StatusBadRequest, "invalid status; expected online, paused, or unpaired")
		return
	}

	now := time.Now().UTC()
	if rawStatus == "unpaired" {
		s.mu.Lock()
		delete(s.devicePresence, cleanID)
		s.mu.Unlock()

		removed := false
		cur := s.cfgStore.Get()
		for _, d := range cur.PairedDevices {
			if d.ID == cleanID {
				removed = true
				break
			}
		}
		if removed {
			removed = false
			_, _ = s.cfgStore.Update(func(cfg *config.ServerConfig) error {
				next := make([]config.PairedDevice, 0, len(cfg.PairedDevices))
				for _, d := range cfg.PairedDevices {
					if d.ID == cleanID {
						removed = true
						continue
					}
					next = append(next, d)
				}
				cfg.PairedDevices = next
				return nil
			})
		}
		if removed {
			s.hub.Publish(func() (hub.Event, bool) {
				return hub.Event{
					Type: "device.removed",
					Data: map[string]any{"id": cleanID},
				}, true
			})
		}
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":      true,
			"status":  "unpaired",
			"removed": removed,
		})
		return
	}

	cleanName := strings.TrimSpace(body.DeviceName)
	if len(cleanName) > 64 {
		cleanName = cleanName[:64]
	}

	cur := s.cfgStore.Get()
	var existing config.PairedDevice
	found := false
	for _, d := range cur.PairedDevices {
		if d.ID == cleanID {
			existing = d
			found = true
			break
		}
	}

	if !found {
		if rawStatus == string(deviceStatePaused) {
			writeJSON(w, http.StatusOK, map[string]any{
				"ok":         true,
				"status":     rawStatus,
				"registered": false,
			})
			return
		}
		view := s.recordDeviceActivity(cleanID, cleanName, false)
		s.mu.Lock()
		ttlSec := int(s.deviceOnlineTTL.Seconds())
		s.mu.Unlock()
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":                   true,
			"status":               view.Status,
			"heartbeatIntervalSec": defaultDeviceHeartbeatSec,
			"onlineTimeoutSec":     ttlSec,
			"device":               view,
		})
		return
	}

	nameChanged := cleanName != "" && cleanName != existing.Name
	if nameChanged {
		_, err := s.cfgStore.Update(func(cfg *config.ServerConfig) error {
			for i := range cfg.PairedDevices {
				if cfg.PairedDevices[i].ID == cleanID {
					cfg.PairedDevices[i].Name = cleanName
					existing = cfg.PairedDevices[i]
					break
				}
			}
			return nil
		})
		if err == nil {
			existing.Name = cleanName
		}
	}

	nextState := deviceStateOnline
	if rawStatus == string(deviceStatePaused) {
		nextState = deviceStatePaused
	}

	s.mu.Lock()
	prev := s.devicePresence[cleanID]
	prevEffective := s.effectivePresenceStateLocked(prev, now)
	var lastBroadcast time.Time
	if prev != nil {
		lastBroadcast = prev.LastBroadcastAt
	}
	shouldBroadcast := prevEffective != nextState ||
		nameChanged ||
		lastBroadcast.IsZero() ||
		now.Sub(lastBroadcast) >= deviceBroadcastMinGap

	nextBroadcastAt := lastBroadcast
	if shouldBroadcast {
		nextBroadcastAt = now
	}
	s.devicePresence[cleanID] = &devicePresenceEntry{
		State:           nextState,
		LastHeartbeatAt: now,
		LastBroadcastAt: nextBroadcastAt,
	}
	view := s.projectDeviceLocked(existing, now)
	ttlSec := int(s.deviceOnlineTTL.Seconds())
	s.mu.Unlock()

	if shouldBroadcast {
		s.hub.Publish(func() (hub.Event, bool) {
			return hub.Event{
				Type: "device.updated",
				Data: view,
			}, true
		})
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"ok":                   true,
		"status":               view.Status,
		"heartbeatIntervalSec": defaultDeviceHeartbeatSec,
		"onlineTimeoutSec":     ttlSec,
		"device":               view,
	})
}

func (s *Server) handleListDevices(w http.ResponseWriter, r *http.Request) {
	cfg := s.cfgStore.Get()
	writeJSON(w, http.StatusOK, map[string]any{
		"devices": s.listDeviceViews(cfg.PairedDevices),
	})
}

func (s *Server) handleDeleteDevice(w http.ResponseWriter, r *http.Request) {
	id := strings.TrimSpace(r.PathValue("id"))
	if id == "" {
		writeError(w, http.StatusBadRequest, "missing device id")
		return
	}
	s.mu.Lock()
	delete(s.devicePresence, id)
	s.mu.Unlock()

	removed := false
	_, err := s.cfgStore.Update(func(cfg *config.ServerConfig) error {
		next := make([]config.PairedDevice, 0, len(cfg.PairedDevices))
		for _, d := range cfg.PairedDevices {
			if d.ID == id {
				removed = true
				continue
			}
			next = append(next, d)
		}
		cfg.PairedDevices = next
		return nil
	})
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	if !removed {
		writeError(w, http.StatusNotFound, "device not found")
		return
	}
	s.hub.Publish(func() (hub.Event, bool) {
		return hub.Event{
			Type: "device.removed",
			Data: map[string]any{"id": id},
		}, true
	})
	writeJSON(w, http.StatusOK, map[string]any{"deleted": true})
}

type accountWithStatus struct {
	config.PublicAccount
	Status mail.AccountStatus `json:"status"`
}

func (s *Server) handleListAccounts(w http.ResponseWriter, r *http.Request) {
	cfg := s.cfgStore.Get()
	out := make([]accountWithStatus, 0, len(cfg.Accounts))
	for _, a := range cfg.Accounts {
		out = append(out, accountWithStatus{
			PublicAccount: a.Public(),
			Status:        s.mailMgr.StatusOf(a.ID),
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{"accounts": out})
}

type accountUpsertPayload struct {
	Name                   string               `json:"name"`
	Provider               string               `json:"provider"`
	Email                  string               `json:"email"`
	IMAPHost               string               `json:"imapHost"`
	IMAPPort               int                  `json:"imapPort"`
	UseTLS                 *bool                `json:"useTls"`
	AuthType               config.AuthType      `json:"authType"`
	Password               string               `json:"password"`
	Mailbox                string               `json:"mailbox"`
	SendIMAPID             *bool                `json:"sendImapId"`
	ProxyURL               *string              `json:"proxyUrl"`
	OAuthClientID          *string              `json:"oauthClientId"`
	OAuthClientSecret      *string              `json:"oauthClientSecret"`
	ClearOAuthClientSecret bool                 `json:"clearOAuthClientSecret"`
	MarkReadMode           *config.MarkReadMode `json:"markReadMode"`
	Enabled                *bool                `json:"enabled"`
}

func (s *Server) handleCreateAccount(w http.ResponseWriter, r *http.Request) {
	var p accountUpsertPayload
	if err := decodeJSON(r, &p); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	authType := p.AuthType
	if authType == "" {
		authType = config.AuthPassword
	}
	imapHost := strings.TrimSpace(p.IMAPHost)
	port := p.IMAPPort
	if authType == config.AuthOAuthGoogle {
		if imapHost == "" {
			imapHost = "gmail.googleapis.com"
		}
		if port <= 0 {
			port = 443
		}
	}
	if strings.TrimSpace(p.Email) == "" || (authType != config.AuthOAuthGoogle && imapHost == "") {
		writeError(w, http.StatusBadRequest, "email and imapHost are required")
		return
	}

	useTLS := true
	if p.UseTLS != nil {
		useTLS = *p.UseTLS
	}
	enabled := true
	if p.Enabled != nil {
		enabled = *p.Enabled
	}
	if port <= 0 {
		port = 993
	}
	mailbox := strings.TrimSpace(p.Mailbox)
	if mailbox == "" {
		mailbox = "INBOX"
	}
	// Newly created OAuth accounts have no token yet; stay paused until OAuth completes
	// (which automatically enables the account) so the worker doesn't flash a spurious auth_error.
	if authType != config.AuthPassword {
		enabled = false
	}
	sendID := false
	if p.SendIMAPID != nil {
		sendID = *p.SendIMAPID
	}
	proxyURL := ""
	if p.ProxyURL != nil {
		proxyURL = strings.TrimSpace(*p.ProxyURL)
	}
	oauthCID := ""
	if authType != config.AuthPassword && p.OAuthClientID != nil {
		oauthCID = strings.TrimSpace(*p.OAuthClientID)
	}
	oauthSecret := ""
	// Strictly bind OAuthClientSecret to Google OAuth accounts only (never persist for Microsoft or Password).
	if authType == config.AuthOAuthGoogle && p.OAuthClientSecret != nil {
		oauthSecret = strings.TrimSpace(*p.OAuthClientSecret)
	}
	markRead := config.MarkReadOff
	if p.MarkReadMode != nil {
		markRead = config.NormalizeMarkReadMode(*p.MarkReadMode)
	}

	acc := config.EmailAccount{
		ID:                config.NewAccountID(),
		Version:           1,
		Name:              strings.TrimSpace(p.Name),
		Provider:          strings.TrimSpace(p.Provider),
		Email:             strings.TrimSpace(p.Email),
		IMAPHost:          imapHost,
		IMAPPort:          port,
		UseTLS:            useTLS,
		AuthType:          authType,
		Password:          p.Password,
		Mailbox:           mailbox,
		SendIMAPID:        sendID,
		ProxyURL:          proxyURL,
		OAuthClientID:     oauthCID,
		OAuthClientSecret: oauthSecret,
		MarkReadMode:      markRead,
		Enabled:           enabled,
		CreatedAt:         time.Now().UnixMilli(),
	}
	if acc.Name == "" {
		acc.Name = acc.Email
	}

	_, err := s.cfgStore.Update(func(cfg *config.ServerConfig) error {
		cfg.Accounts = append(cfg.Accounts, acc)
		return nil
	})
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}

	s.mailMgr.SyncFromConfig()
	writeJSON(w, http.StatusCreated, accountWithStatus{
		PublicAccount: acc.Public(),
		Status:        s.mailMgr.StatusOf(acc.ID),
	})
}

func (s *Server) handleUpdateAccount(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	var p accountUpsertPayload
	if err := decodeJSON(r, &p); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}

	var updated config.EmailAccount
	found := false
	_, err := s.cfgStore.Update(func(cfg *config.ServerConfig) error {
		for i := range cfg.Accounts {
			if cfg.Accounts[i].ID == id {
				found = true
				a := &cfg.Accounts[i]
				a.Version++
				identityChanged := false
				clientChanged := false
				if strings.TrimSpace(p.Name) != "" {
					a.Name = strings.TrimSpace(p.Name)
				}
				if strings.TrimSpace(p.Provider) != "" {
					a.Provider = strings.TrimSpace(p.Provider)
				}
				if em := strings.TrimSpace(p.Email); em != "" && !strings.EqualFold(em, a.Email) {
					a.Email = em
					identityChanged = true
				}
				if strings.TrimSpace(p.IMAPHost) != "" {
					a.IMAPHost = strings.TrimSpace(p.IMAPHost)
				}
				if p.IMAPPort > 0 {
					a.IMAPPort = p.IMAPPort
				}
				if p.UseTLS != nil {
					a.UseTLS = *p.UseTLS
				}
				if p.AuthType != "" && p.AuthType != a.AuthType {
					a.AuthType = p.AuthType
					identityChanged = true
					// Never carry over OAuth credentials across incompatible auth types.
					if p.OAuthClientID == nil {
						a.OAuthClientID = ""
					}
					if a.AuthType != config.AuthOAuthGoogle || p.OAuthClientSecret == nil {
						a.OAuthClientSecret = ""
					}
				}
				if a.AuthType == config.AuthOAuthGoogle && strings.TrimSpace(a.IMAPHost) == "" {
					a.IMAPHost = "gmail.googleapis.com"
				}
				if p.Password != "" {
					a.Password = p.Password
				}
				// Preserve configured mailbox/label on partial updates for all transports (including Gmail labels).
				if strings.TrimSpace(p.Mailbox) != "" {
					a.Mailbox = strings.TrimSpace(p.Mailbox)
				}
				if p.SendIMAPID != nil {
					a.SendIMAPID = *p.SendIMAPID
				}
				if p.ProxyURL != nil {
					a.ProxyURL = strings.TrimSpace(*p.ProxyURL)
				}
				if a.AuthType == config.AuthPassword {
					a.OAuthClientID = ""
					a.OAuthClientSecret = ""
				} else {
					if p.OAuthClientID != nil {
						newCID := strings.TrimSpace(*p.OAuthClientID)
						if newCID != a.OAuthClientID {
							a.OAuthClientID = newCID
							clientChanged = true
							identityChanged = true
						}
					}
					if a.AuthType != config.AuthOAuthGoogle {
						a.OAuthClientSecret = ""
					} else if p.ClearOAuthClientSecret {
						a.OAuthClientSecret = ""
						identityChanged = true
					} else if p.OAuthClientSecret != nil && strings.TrimSpace(*p.OAuthClientSecret) != "" {
						newSec := strings.TrimSpace(*p.OAuthClientSecret)
						if newSec != a.OAuthClientSecret {
							a.OAuthClientSecret = newSec
							identityChanged = true
						}
					} else if clientChanged {
						// Never retain a previous client's secret when OAuthClientID changed.
						a.OAuthClientSecret = ""
					}
				}
				if p.MarkReadMode != nil {
					a.MarkReadMode = config.NormalizeMarkReadMode(*p.MarkReadMode)
				}
				if identityChanged {
					a.AccessToken = ""
					a.RefreshToken = ""
					a.TokenExpiry = 0
					if a.AuthType != config.AuthPassword {
						a.Enabled = false
					}
				}
				if p.Enabled != nil {
					if identityChanged && a.AuthType != config.AuthPassword {
						// Require fresh OAuth before enabling after identity/client change.
						a.Enabled = false
					} else {
						a.Enabled = *p.Enabled
					}
				}
				updated = *a
				return nil
			}
		}
		return nil
	})
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	if !found {
		writeError(w, http.StatusNotFound, "account not found")
		return
	}

	s.mailMgr.SyncFromConfig()
	writeJSON(w, http.StatusOK, accountWithStatus{
		PublicAccount: updated.Public(),
		Status:        s.mailMgr.StatusOf(updated.ID),
	})
}

func (s *Server) handleReorderAccounts(w http.ResponseWriter, r *http.Request) {
	var body struct {
		IDs []string `json:"ids"`
	}
	if err := decodeJSON(r, &body); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	if len(body.IDs) == 0 {
		writeError(w, http.StatusBadRequest, "ids must not be empty")
		return
	}
	seen := make(map[string]struct{}, len(body.IDs))
	cleaned := make([]string, 0, len(body.IDs))
	for _, raw := range body.IDs {
		id := strings.TrimSpace(raw)
		if id == "" {
			writeError(w, http.StatusBadRequest, "ids must not contain empty values")
			return
		}
		if _, dup := seen[id]; dup {
			writeError(w, http.StatusBadRequest, "duplicate account id in reorder payload")
			return
		}
		seen[id] = struct{}{}
		cleaned = append(cleaned, id)
	}

	var unknownID string
	cfg, err := s.cfgStore.Update(func(cfg *config.ServerConfig) error {
		byID := make(map[string]config.EmailAccount, len(cfg.Accounts))
		for _, a := range cfg.Accounts {
			byID[a.ID] = a
		}
		reordered := make([]config.EmailAccount, 0, len(cfg.Accounts))
		placed := make(map[string]struct{}, len(cfg.Accounts))
		for _, id := range cleaned {
			acc, ok := byID[id]
			if !ok {
				unknownID = id
				return fmt.Errorf("unknown account id: %s", id)
			}
			reordered = append(reordered, acc)
			placed[id] = struct{}{}
		}
		// Preserve any concurrently added account not yet present in the client's reorder snapshot.
		for _, a := range cfg.Accounts {
			if _, ok := placed[a.ID]; !ok {
				reordered = append(reordered, a)
			}
		}
		cfg.Accounts = reordered
		return nil
	})
	if unknownID != "" {
		writeError(w, http.StatusBadRequest, "unknown account id: "+unknownID)
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}

	out := make([]accountWithStatus, 0, len(cfg.Accounts))
	for _, a := range cfg.Accounts {
		out = append(out, accountWithStatus{
			PublicAccount: a.Public(),
			Status:        s.mailMgr.StatusOf(a.ID),
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{"accounts": out})
}

func (s *Server) handleDeleteAccount(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	found := false
	_, err := s.cfgStore.Update(func(cfg *config.ServerConfig) error {
		for i := range cfg.Accounts {
			if cfg.Accounts[i].ID == id {
				found = true
				cfg.Accounts = append(cfg.Accounts[:i], cfg.Accounts[i+1:]...)
				return nil
			}
		}
		return nil
	})
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	if !found {
		writeError(w, http.StatusNotFound, "account not found")
		return
	}

	s.mailMgr.SyncFromConfig()
	writeJSON(w, http.StatusOK, map[string]any{"deleted": true})
}

func (s *Server) handleTestAccount(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	cfg := s.cfgStore.Get()
	var target *config.EmailAccount
	for i := range cfg.Accounts {
		if cfg.Accounts[i].ID == id {
			acc := cfg.Accounts[i]
			target = &acc
			break
		}
	}
	if target == nil {
		writeError(w, http.StatusNotFound, "account not found")
		return
	}

	msg, err := mail.TestConnection(r.Context(), *target, cfg.GlobalProxy, s.oauthMgr, s.cfgStore)
	if err != nil {
		writeJSON(w, http.StatusOK, map[string]any{"ok": false, "message": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "message": msg})
}

func (s *Server) handleCheckAccountNow(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	ok := s.mailMgr.CheckNow(id)
	writeJSON(w, http.StatusOK, map[string]any{"triggered": ok})
}

func (s *Server) handleCheckAllAccountsNow(w http.ResponseWriter, r *http.Request) {
	triggered := s.mailMgr.CheckAllNow()
	writeJSON(w, http.StatusOK, map[string]any{"triggered": triggered})
}

func (s *Server) handleGetSettings(w http.ResponseWriter, r *http.Request) {
	cfg := s.cfgStore.Get()
	writeJSON(w, http.StatusOK, config.PublicSettings{
		ListenAddr:    cfg.ListenAddr,
		LANEnabled:    cfg.LANEnabled,
		AllowedHosts:  cfg.AllowedHosts,
		OTPTTLSeconds: cfg.OTPTTLSeconds,
		GlobalProxy:   cfg.GlobalProxy,
		MonitorSpam:   cfg.EffectiveMonitorSpam(),
		AuthEnabled:   cfg.AuthEnabled,
		HasSecret:     cfg.SharedSecret != "",
	})
}

func validateListenAddrSyntax(raw string) error {
	s := strings.TrimSpace(raw)
	if s == "" {
		return fmt.Errorf("监听地址不能为空")
	}
	host, portStr, err := net.SplitHostPort(s)
	if err != nil {
		return fmt.Errorf("监听地址格式无效 (示例: 127.0.0.1:18492 或 0.0.0.0:18492)")
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port <= 0 || port > 65535 {
		return fmt.Errorf("监听端口超出有效范围 (1-65535)")
	}
	cleanHost := strings.ToLower(strings.Trim(host, "[]"))
	if cleanHost != "" && cleanHost != "localhost" && net.ParseIP(cleanHost) == nil {
		return fmt.Errorf("监听主机需为 IP 地址或 localhost (例如 127.0.0.1 或 0.0.0.0)")
	}
	return nil
}

func sameListenTarget(a, b string) bool {
	ha, pa, errA := net.SplitHostPort(strings.TrimSpace(a))
	hb, pb, errB := net.SplitHostPort(strings.TrimSpace(b))
	if errA != nil || errB != nil || pa != pb {
		return strings.EqualFold(strings.TrimSpace(a), strings.TrimSpace(b))
	}
	ca := strings.ToLower(strings.Trim(ha, "[]"))
	cb := strings.ToLower(strings.Trim(hb, "[]"))
	if ca == "localhost" {
		ca = "127.0.0.1"
	}
	if cb == "localhost" {
		cb = "127.0.0.1"
	}
	if (ca == "" || ca == "0.0.0.0" || ca == "::") && (cb == "" || cb == "0.0.0.0" || cb == "::") {
		return true
	}
	return ca == cb
}

func isLoopbackRemoteAddr(remoteAddr string) bool {
	s := strings.TrimSpace(remoteAddr)
	if s == "" {
		return true
	}
	host, _, err := net.SplitHostPort(s)
	if err != nil {
		host = s
	}
	clean := strings.ToLower(strings.Trim(host, "[]"))
	if clean == "localhost" {
		return true
	}
	ip := net.ParseIP(clean)
	return ip != nil && ip.IsLoopback()
}

func (s *Server) handleUpdateSettings(w http.ResponseWriter, r *http.Request) {
	var p struct {
		ListenAddr      *string  `json:"listenAddr"`
		LANEnabled      *bool    `json:"lanEnabled"`
		AllowedHosts    []string `json:"allowedHosts"`
		OTPTTLSeconds   *int     `json:"otpTtlSeconds"`
		GlobalProxy     *string  `json:"globalProxy"`
		MonitorSpam     *bool    `json:"monitorSpam"`
		AuthEnabled     *bool    `json:"authEnabled"`
		NewSharedSecret *string  `json:"newSharedSecret"`
		ClearSecret     bool     `json:"clearSecret"`
	}
	if err := decodeJSON(r, &p); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}

	s.settingsMu.Lock()
	defer s.settingsMu.Unlock()

	prevSnap := s.cfgStore.Get()
	nextListenAddr := prevSnap.ListenAddr
	nextLANEnabled := prevSnap.LANEnabled

	hasExplicitAddr := p.ListenAddr != nil && strings.TrimSpace(*p.ListenAddr) != ""
	if hasExplicitAddr {
		nextListenAddr = strings.TrimSpace(*p.ListenAddr)
		if err := validateListenAddrSyntax(nextListenAddr); err != nil {
			writeError(w, http.StatusBadRequest, err.Error())
			return
		}
		_, addrIsLAN := discovery.IsNonLoopbackBoundAddrString(nextListenAddr)
		if p.LANEnabled != nil && *p.LANEnabled != addrIsLAN {
			writeError(w, http.StatusBadRequest, "「允许局域网设备接入」开关与填写的监听地址不一致: 仅本机监听请用 127.0.0.1, 局域网监听请用 0.0.0.0 或内网网卡 IP")
			return
		}
		nextLANEnabled = addrIsLAN
	} else if p.LANEnabled != nil {
		nextLANEnabled = *p.LANEnabled
		port := portOf(nextListenAddr, config.DefaultPort)
		if nextLANEnabled {
			nextListenAddr = fmt.Sprintf("0.0.0.0:%d", port)
		} else {
			nextListenAddr = fmt.Sprintf("127.0.0.1:%d", port)
		}
	}

	// Pre-validate auth secret constraint BEFORE touching runtime listener so mixed PUTs are atomic.
	candidateSecret := prevSnap.SharedSecret
	candidateAuthEnabled := prevSnap.AuthEnabled
	if p.ClearSecret {
		candidateSecret = ""
		candidateAuthEnabled = false
	}
	if p.NewSharedSecret != nil && strings.TrimSpace(*p.NewSharedSecret) != "" {
		candidateSecret = strings.TrimSpace(*p.NewSharedSecret)
	}
	if p.AuthEnabled != nil {
		if *p.AuthEnabled && candidateSecret == "" {
			writeError(w, http.StatusBadRequest, "请先设置访问密钥再开启鉴权保护")
			return
		}
		candidateAuthEnabled = *p.AuthEnabled
	}
	if p.GlobalProxy != nil && strings.TrimSpace(*p.GlobalProxy) != "" {
		u, parseErr := url.Parse(strings.TrimSpace(*p.GlobalProxy))
		if parseErr != nil || u.Host == "" || (u.Scheme != "http" && u.Scheme != "https" && u.Scheme != "socks5" && u.Scheme != "socks5h") {
			writeError(w, http.StatusBadRequest, "全局代理地址格式无效 (支持 http:// 或 socks5://)")
			return
		}
	}

	curEffAddr, curUnbound := s.effectiveListenState(prevSnap)
	needsRebind := s.opts.OnPrepareListenAddrChange != nil &&
		(curUnbound || nextListenAddr != prevSnap.ListenAddr || (curEffAddr != "" && !sameListenTarget(curEffAddr, nextListenAddr)))

	// Phase 1: Pre-bind target TCP socket WITHOUT serving HTTP yet so new LAN sockets never execute
	// handlers against old auth settings and occupied target ports fail cleanly before config/firewall mutation.
	var prepared *PreparedListenChange
	if needsRebind {
		prevRuntimeTarget := curEffAddr
		if curUnbound {
			prevRuntimeTarget = ""
		} else if prevRuntimeTarget == "" {
			prevRuntimeTarget = prevSnap.ListenAddr
		}
		var prepErr error
		prepared, prepErr = s.opts.OnPrepareListenAddrChange(s, prevRuntimeTarget, nextListenAddr)
		if prepErr != nil {
			writeError(w, http.StatusBadRequest, prepErr.Error())
			return
		}
	}

	// Phase 2: Commit updated ServerConfig to encrypted disk store and invalidate old auth sessions BEFORE serving new listener.
	secretChanged := false
	mailConfigChanged := false
	updated, err := s.cfgStore.Update(func(cfg *config.ServerConfig) error {
		cfg.LANEnabled = nextLANEnabled
		cfg.ListenAddr = nextListenAddr
		if p.AllowedHosts != nil {
			cleaned := make([]string, 0, len(p.AllowedHosts))
			for _, h := range p.AllowedHosts {
				h = strings.TrimSpace(h)
				if h != "" {
					cleaned = append(cleaned, h)
				}
			}
			cfg.AllowedHosts = cleaned
		}
		if p.OTPTTLSeconds != nil {
			cfg.OTPTTLSeconds = *p.OTPTTLSeconds
		}
		if p.GlobalProxy != nil {
			if cfg.GlobalProxy != strings.TrimSpace(*p.GlobalProxy) {
				mailConfigChanged = true
				cfg.GlobalProxy = strings.TrimSpace(*p.GlobalProxy)
			}
		}
		if p.MonitorSpam != nil {
			prev := cfg.EffectiveMonitorSpam()
			v := *p.MonitorSpam
			cfg.MonitorSpam = &v
			if prev != v {
				mailConfigChanged = true
			}
		}
		if cfg.SharedSecret != candidateSecret || cfg.AuthEnabled != candidateAuthEnabled {
			secretChanged = true
		}
		cfg.SharedSecret = candidateSecret
		cfg.AuthEnabled = candidateAuthEnabled
		return nil
	})
	if err != nil {
		if prepared != nil && prepared.Rollback != nil {
			_ = prepared.Rollback()
		}
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}

	s.otpStore.SetTTLSeconds(updated.OTPTTLSeconds)
	if secretChanged {
		s.invalidateAllSessions()
	}

	// Phase 3: Activate pre-bound listener & UDP discovery (and post-commit firewall rule update).
	if prepared != nil && prepared.Commit != nil {
		prepared.Commit()
	}
	if mailConfigChanged {
		// Bump versions so active workers immediately pick up updated global proxy or spam monitoring toggle.
		_, _ = s.cfgStore.Update(func(c *config.ServerConfig) error {
			for i := range c.Accounts {
				c.Accounts[i].Version++
			}
			return nil
		})
		s.mailMgr.SyncFromConfig()
	}

	writeJSON(w, http.StatusOK, config.PublicSettings{
		ListenAddr:    updated.ListenAddr,
		LANEnabled:    updated.LANEnabled,
		AllowedHosts:  updated.AllowedHosts,
		OTPTTLSeconds: updated.OTPTTLSeconds,
		GlobalProxy:   updated.GlobalProxy,
		MonitorSpam:   updated.EffectiveMonitorSpam(),
		AuthEnabled:   updated.AuthEnabled,
		HasSecret:     updated.SharedSecret != "",
	})
}

func (s *Server) handleOAuthProviders(w http.ResponseWriter, r *http.Request) {
	isLoopback := isLoopbackHost(stripPort(r.Host))
	writeJSON(w, http.StatusOK, map[string]any{
		"isLoopback": isLoopback,
		"providers":  oauth.Capabilities(isLoopback),
	})
}

func (s *Server) handleOAuthStart(w http.ResponseWriter, r *http.Request) {
	var req oauth.StartRequest
	if err := decodeJSON(r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	cfg := s.cfgStore.Get()
	if req.AccountID != "" {
		found := false
		for _, a := range cfg.Accounts {
			if a.ID == req.AccountID {
				found = true
				expectedProvider := ""
				switch a.AuthType {
				case config.AuthOAuthGoogle:
					expectedProvider = oauth.ProviderGoogle
				case config.AuthOAuthMicrosoft:
					expectedProvider = oauth.ProviderMicrosoft
				}
				if expectedProvider == "" || !strings.EqualFold(strings.TrimSpace(req.Provider), expectedProvider) {
					writeError(w, http.StatusBadRequest, "账号认证方式与请求的 OAuth 提供商不匹配")
					return
				}
				req.AccountVersion = a.Version
				if strings.TrimSpace(req.ClientID) == "" && a.OAuthClientID != "" {
					req.ClientID = a.OAuthClientID
				}
				if expectedProvider == oauth.ProviderGoogle {
					if strings.TrimSpace(req.ClientSecret) == "" &&
						a.OAuthClientSecret != "" &&
						strings.TrimSpace(req.ClientID) == strings.TrimSpace(a.OAuthClientID) {
						req.ClientSecret = a.OAuthClientSecret
					}
				} else {
					req.ClientSecret = ""
				}
				if req.ProxyURL == "" && a.ProxyURL != "" {
					req.ProxyURL = a.ProxyURL
				}
				break
			}
		}
		if !found {
			writeError(w, http.StatusNotFound, "account not found")
			return
		}
	}
	if req.ProxyURL == "" {
		req.ProxyURL = cfg.GlobalProxy
	}
	if req.Mode == "" || req.Mode == "pkce_loopback" {
		if req.RedirectURI == "" {
			scheme := "http"
			if r.TLS != nil || strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "https") {
				scheme = "https"
			}
			req.RedirectURI = fmt.Sprintf("%s://%s/api/v1/oauth/callback", scheme, r.Host)
		}
	}
	status, err := s.oauthMgr.Start(r.Context(), req)
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, status)
}

func (s *Server) handleOAuthCallback(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	st, err := s.oauthMgr.HandleCallback(r.Context(), q.Get("state"), q.Get("code"), q.Get("error"))
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	if err != nil {
		w.WriteHeader(http.StatusBadRequest)
		_, _ = fmt.Fprintf(w, "<!doctype html><meta charset=utf-8><body style='font-family:system-ui;padding:32px'><h2>授权失败</h2><p>%s</p></body>", htmlEscape(err.Error()))
		return
	}
	if st.State == "completed" {
		_, _ = fmt.Fprint(w, "<!doctype html><meta charset=utf-8><body style='font-family:system-ui;padding:32px'><h2>授权成功</h2><p>可以关闭此页面并返回 Fy1OTP.</p></body>")
		return
	}
	w.WriteHeader(http.StatusBadRequest)
	_, _ = fmt.Fprintf(w, "<!doctype html><meta charset=utf-8><body style='font-family:system-ui;padding:32px'><h2>授权未完成</h2><p>%s</p></body>", htmlEscape(st.Error))
}

func (s *Server) handleOAuthStatus(w http.ResponseWriter, r *http.Request) {
	flowID := r.PathValue("flowId")
	st, err := s.oauthMgr.Status(flowID)
	if err != nil {
		writeError(w, http.StatusNotFound, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, st)
}

func (s *Server) handleWebSocket(w http.ResponseWriter, r *http.Request) {
	// Capture authEpoch and lanEpoch BEFORE reading config so concurrent secret rotation
	// or LAN-to-loopback narrowing is always detected atomically upon registration.
	boundEpoch := s.authEpoch.Load()
	boundLanEpoch := s.lanEpoch.Load()
	isLoopbackPeer := isLoopbackRemoteAddr(r.RemoteAddr)
	if !isLoopbackPeer && !s.isRuntimeLANAllowed() {
		writeError(w, http.StatusForbidden, "LAN access is disabled")
		return
	}
	cfg := s.cfgStore.Get()
	authRequired := cfg.AuthEnabled && cfg.SharedSecret != ""

	hasTicketParam := r.URL.Query().Has("ticket")

	if hasTicketParam {
		if !isWebSocketUpgrade(r) {
			writeError(w, http.StatusBadRequest, "websocket upgrade required for ticket authentication")
			return
		}
		if authRequired {
			ep, ok := s.consumeWSTicket(r.URL.Query().Get("ticket"))
			if !ok {
				writeError(w, http.StatusUnauthorized, "invalid or expired websocket ticket")
				return
			}
			boundEpoch = ep
		}
	} else if authRequired {
		if !s.checkRequestAuth(r, cfg.SharedSecret) {
			writeError(w, http.StatusUnauthorized, "authentication required")
			return
		}
	}

	upgrader := websocket.Upgrader{
		ReadBufferSize:  2048,
		WriteBufferSize: 4096,
		CheckOrigin: func(req *http.Request) bool {
			origin := strings.TrimSpace(req.Header.Get("Origin"))
			return origin == "" || s.isAllowedOrigin(origin)
		},
	}
	conn, err := upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}

	origin := strings.TrimSpace(r.Header.Get("Origin"))
	extOrigin := isExtensionOrigin(origin)
	nativeDeviceID := ""
	initialSmsMonitoring := false
	if origin == "" {
		if rawID := strings.TrimSpace(r.Header.Get("X-Fy1OTP-Device-Id")); rawID != "" && len(rawID) <= 64 {
			nativeDeviceID = rawID
			smsHdr := strings.TrimSpace(r.Header.Get("X-Fy1OTP-Sms-Monitoring"))
			initialSmsMonitoring = smsHdr == "1" || strings.EqualFold(smsHdr, "true")
		}
	}

	_, registered := s.hub.RegisterAndSnapshotWithOptions(
		conn,
		hub.ClientOptions{
			IsLoopback:        isLoopbackPeer,
			IsExtensionOrigin: extOrigin,
			OnPing: func(smsMonitoring *bool) {
				if nativeDeviceID == "" {
					return
				}
				monitoring := initialSmsMonitoring
				if smsMonitoring != nil {
					monitoring = *smsMonitoring
				}
				if monitoring {
					s.recordWebSocketDeviceActivity(nativeDeviceID, true)
				}
			},
		},
		func() bool {
			if s.authEpoch.Load() != boundEpoch {
				return false
			}
			if !isLoopbackPeer && (!s.isRuntimeLANAllowed() || s.lanEpoch.Load() != boundLanEpoch) {
				return false
			}
			return true
		},
		func(seq uint64) any {
			items, _ := s.otpStore.List("", true)
			return map[string]any{
				"otps":     items,
				"accounts": s.mailMgr.Statuses(),
				"devices":  s.listDeviceViews(s.cfgStore.Get().PairedDevices),
			}
		},
	)
	if registered && nativeDeviceID != "" && initialSmsMonitoring {
		s.recordWebSocketDeviceActivity(nativeDeviceID, true)
	}
}

func (s *Server) lanEndpoints(listenAddr string, unbound bool) []string {
	if unbound {
		return []string{}
	}
	port := portOf(listenAddr, config.DefaultPort)
	if host, _, err := net.SplitHostPort(strings.TrimSpace(listenAddr)); err == nil {
		cleanHost := strings.ToLower(strings.Trim(host, "[]"))
		if cleanHost == "localhost" {
			return []string{fmt.Sprintf("http://127.0.0.1:%d", port)}
		}
		if ip := net.ParseIP(cleanHost); ip != nil && !ip.IsUnspecified() {
			if ip.IsLoopback() {
				return []string{fmt.Sprintf("http://127.0.0.1:%d", port)}
			}
			if ip4 := ip.To4(); ip4 != nil {
				return []string{fmt.Sprintf("http://%s:%d", ip4.String(), port)}
			}
			return []string{fmt.Sprintf("http://[%s]:%d", ip.String(), port)}
		}
	}
	ips := detectPreferredLANIPs()
	out := make([]string, 0, len(ips)+1)
	for _, ip := range ips {
		out = append(out, fmt.Sprintf("http://%s:%d", ip, port))
	}
	if len(out) == 0 {
		out = append(out, fmt.Sprintf("http://127.0.0.1:%d", port))
	}
	return out
}

// detectPreferredLANIPs returns real physical LAN IPs (RFC1918) + Tailscale CGNAT (100.64.0.0/10),
// filtering out proxy TUN / WSL / Hyper-V / VMware virtual adapters so pairing QR codes stay clean.
func detectPreferredLANIPs() []string {
	primary := detectPrimaryOutboundIP()
	ifaces, err := net.Interfaces()
	if err != nil {
		if primary != "" {
			return []string{primary}
		}
		return nil
	}

	var lanIPs []string
	var tailscaleIPs []string
	seen := map[string]bool{}
	if primary != "" && isPrivateRFC1918(net.ParseIP(primary)) {
		lanIPs = append(lanIPs, primary)
		seen[primary] = true
	}

	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		if isVirtualInterfaceName(iface.Name) {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			ipNet, ok := a.(*net.IPNet)
			if !ok || ipNet.IP == nil {
				continue
			}
			ip4 := ipNet.IP.To4()
			if ip4 == nil || ip4.IsLinkLocalUnicast() || ip4.IsLoopback() {
				continue
			}
			ipStr := ip4.String()
			if seen[ipStr] {
				continue
			}
			if isPrivateRFC1918(ip4) {
				lanIPs = append(lanIPs, ipStr)
				seen[ipStr] = true
			} else if isCGNAT(ip4) {
				tailscaleIPs = append(tailscaleIPs, ipStr)
				seen[ipStr] = true
			}
		}
	}

	out := append(lanIPs, tailscaleIPs...)
	if len(out) > 3 {
		out = out[:3]
	}
	return out
}

func detectPrimaryOutboundIP() string {
	conn, err := net.DialTimeout("udp4", "223.5.5.5:80", 300*time.Millisecond)
	if err != nil {
		return ""
	}
	defer conn.Close()
	if ua, ok := conn.LocalAddr().(*net.UDPAddr); ok && ua.IP != nil {
		if ip4 := ua.IP.To4(); ip4 != nil && isPrivateRFC1918(ip4) {
			return ip4.String()
		}
	}
	return ""
}

func isVirtualInterfaceName(name string) bool {
	low := strings.ToLower(name)
	for _, kw := range []string{
		"wintun", "utun", "tun", "tap", "clash", "mihomo", "sing-box", "flclash",
		"vethernet", "wsl", "hyper-v", "vmware", "vmnet", "virtualbox", "vbox",
		"docker", "br-", "veth", "virbr", "npcap", "zerotier", "radmin", "hamachi",
	} {
		if strings.Contains(low, kw) {
			return true
		}
	}
	return false
}

func isPrivateRFC1918(ip net.IP) bool {
	ip4 := ip.To4()
	if ip4 == nil {
		return false
	}
	return ip4[0] == 10 ||
		(ip4[0] == 172 && ip4[1] >= 16 && ip4[1] <= 31) ||
		(ip4[0] == 192 && ip4[1] == 168)
}

func isCGNAT(ip net.IP) bool {
	ip4 := ip.To4()
	if ip4 == nil {
		return false
	}
	return ip4[0] == 100 && ip4[1] >= 64 && ip4[1] <= 127
}

func detectLANIPs() []string {
	ifaces, err := net.Interfaces()
	if err != nil {
		return nil
	}
	var out []string
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			ipNet, ok := a.(*net.IPNet)
			if !ok || ipNet.IP == nil {
				continue
			}
			ip4 := ipNet.IP.To4()
			if ip4 == nil || ip4.IsLinkLocalUnicast() || ip4.IsLoopback() {
				continue
			}
			out = append(out, ip4.String())
		}
	}
	return out
}

func spaHandler(webFS fs.FS) http.Handler {
	fileServer := http.FileServer(http.FS(webFS))
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		p := strings.TrimPrefix(r.URL.Path, "/")
		if p == "" {
			p = "index.html"
		}
		if f, err := webFS.Open(p); err == nil {
			_ = f.Close()
			fileServer.ServeHTTP(w, r)
			return
		}
		// SPA fallback to index.html for client-side routes.
		if idx, err := fs.ReadFile(webFS, "index.html"); err == nil {
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = w.Write(idx)
			return
		}
		http.NotFound(w, r)
	})
}

func decodeJSON(r *http.Request, dst any) error {
	dec := json.NewDecoder(io.LimitReader(r.Body, maxJSONBodyBytes))
	if err := dec.Decode(dst); err != nil {
		return fmt.Errorf("invalid JSON payload: %w", err)
	}
	return nil
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func writeError(w http.ResponseWriter, status int, msg string) {
	writeJSON(w, status, map[string]any{"error": msg})
}

func stripPort(hostport string) string {
	hostport = strings.TrimSpace(hostport)
	if hostport == "" {
		return ""
	}
	if h, _, err := net.SplitHostPort(hostport); err == nil {
		return strings.ToLower(strings.Trim(h, "[]"))
	}
	return strings.ToLower(strings.Trim(hostport, "[]"))
}

func portOf(addr string, fallback int) int {
	if _, p, err := net.SplitHostPort(addr); err == nil {
		if n, err := strconv.Atoi(p); err == nil && n > 0 {
			return n
		}
	}
	return fallback
}

func isLoopbackHost(host string) bool {
	return host == "localhost" || host == "127.0.0.1" || host == "::1"
}

func constantEqual(a, b string) bool {
	if len(a) != len(b) {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(a), []byte(b)) == 1
}

func randomToken(nBytes int) string {
	b := make([]byte, nBytes)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func htmlEscape(s string) string {
	repl := strings.NewReplacer("&", "&amp;", "<", "&lt;", ">", "&gt;", `"`, "&quot;")
	return repl.Replace(s)
}

// Keep context import used cleanly.
var _ = context.Background
