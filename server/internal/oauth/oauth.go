package oauth

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

const (
	ProviderMicrosoft = "microsoft"
	ProviderGoogle    = "google"

	// DefaultMicrosoftClientID is Fy1OTP's built-in public multi-tenant + personal Microsoft client ID
	// (no secret required; supports Outlook.com personal and Microsoft 365 school/work accounts).
	DefaultMicrosoftClientID = "0c791fc4-831c-4fe7-9df9-3d5e6ea3e003"

	// Microsoft Outlook.com & M365 IMAP OAuth2 scopes
	MicrosoftIMAPScope = "offline_access https://outlook.office.com/IMAP.AccessAsUser.All"
	// Google Gmail REST API OAuth2 scope (supports reading messages and removing UNREAD label;
	// avoids full mail.google.com permanent-delete scope for Google OAuth verification compliance).
	GoogleGmailScope = "https://www.googleapis.com/auth/gmail.modify"
)

// Optional build-time injectable Google Desktop OAuth defaults (empty in source repository).
var (
	DefaultGoogleClientID     = ""
	DefaultGoogleClientSecret = ""

	// Package-level token endpoints (overridable in unit tests with local httptest servers).
	googleTokenURL    = "https://oauth2.googleapis.com/token"
	microsoftTokenURL = "https://login.microsoftonline.com/common/oauth2/v2.0/token"
)

// EffectiveClientCredentials resolves client ID and paired client secret without cross-pairing
// a user-provided custom client ID with a different built-in default secret.
func EffectiveClientCredentials(provider, customID, customSecret string) (clientID, clientSecret string) {
	id := strings.TrimSpace(customID)
	sec := strings.TrimSpace(customSecret)
	if id != "" {
		return id, sec
	}
	switch strings.ToLower(strings.TrimSpace(provider)) {
	case ProviderMicrosoft:
		return DefaultMicrosoftClientID, ""
	case ProviderGoogle:
		return strings.TrimSpace(DefaultGoogleClientID), strings.TrimSpace(DefaultGoogleClientSecret)
	default:
		return "", ""
	}
}

// EffectiveClientID returns customID if provided, otherwise falls back to the built-in public client ID.
func EffectiveClientID(provider, customID string) string {
	id, _ := EffectiveClientCredentials(provider, customID, "")
	return id
}

// ProviderCapabilities describes what OAuth flows are viable in the current deployment mode.
type ProviderCapabilities struct {
	Provider           string `json:"provider"`
	LoopbackPKCE       bool   `json:"loopbackPkce"`
	DeviceCodeFlow     bool   `json:"deviceCodeFlow"`
	HasDefaultClientID bool   `json:"hasDefaultClientId"`
	Recommended        string `json:"recommended"`
	Notice             string `json:"notice"`
}

// TokenResult represents an OAuth2 token response.
type TokenResult struct {
	AccessToken  string
	RefreshToken string
	ExpiresAt    int64
}

// FlowStatus describes an in-flight OAuth2 authorization flow.
type FlowStatus struct {
	FlowID          string `json:"flowId"`
	Provider        string `json:"provider"`
	Mode            string `json:"mode"` // "pkce_loopback" | "device_code"
	AccountID       string `json:"accountId"`
	State           string `json:"state"` // "pending" | "completed" | "failed" | "expired"
	AuthURL         string `json:"authUrl,omitempty"`
	UserCode        string `json:"userCode,omitempty"`
	VerificationURI string `json:"verificationUri,omitempty"`
	Error           string `json:"error,omitempty"`
	ExpiresAt       int64  `json:"expiresAt"`
}

type flowRecord struct {
	status         FlowStatus
	accountVersion uint64
	stateToken     string
	codeVerifier   string
	clientID       string
	clientSecret   string
	redirectURI    string
	deviceCode     string
	intervalSec    int
	proxyURL       string
	token          *TokenResult
	cancel         context.CancelFunc
}

type refreshFlight struct {
	done chan struct{}
	res  TokenResult
	err  error
}

// Manager coordinates OAuth2 interactive flows (PKCE loopback + Microsoft Device Code)
// and singleflight per-account token refreshes.
type Manager struct {
	mu       sync.Mutex
	flows    map[string]*flowRecord
	byState  map[string]string // stateToken -> flowId
	inflight map[string]*refreshFlight

	onComplete func(accountID string, expectedVersion uint64, token TokenResult) error
}

// NewManager creates an OAuth2 Manager.
func NewManager(onComplete func(accountID string, expectedVersion uint64, token TokenResult) error) *Manager {
	return &Manager{
		flows:      make(map[string]*flowRecord),
		byState:    make(map[string]string),
		inflight:   make(map[string]*refreshFlight),
		onComplete: onComplete,
	}
}

// Capabilities returns accurate, provider-specific OAuth guidance for loopback vs LAN/headless access.
func Capabilities(isLoopback bool) []ProviderCapabilities {
	ms := ProviderCapabilities{
		Provider:           ProviderMicrosoft,
		LoopbackPKCE:       isLoopback,
		DeviceCodeFlow:     true,
		HasDefaultClientID: DefaultMicrosoftClientID != "",
		Recommended:        "device_code",
		Notice:             "已内置微软公共应用 ID, 直接走设备码授权即可登录 Outlook 个人版与 M365 教育邮箱 (局域网和本机均可用).",
	}

	gg := ProviderCapabilities{
		Provider:           ProviderGoogle,
		LoopbackPKCE:       isLoopback,
		DeviceCodeFlow:     false,
		HasDefaultClientID: strings.TrimSpace(DefaultGoogleClientID) != "",
		Recommended:        "app_password",
		Notice:             "Google OAuth2 使用 Gmail REST API (gmail.modify 权限, 约 4 秒本机轻量轮询, 支持自动标已读), 仅支持本机桌面回调; 无头服务器推荐继续使用 Gmail 16 位应用专用密码.",
	}
	if isLoopback {
		gg.Recommended = "pkce_loopback"
	}
	return []ProviderCapabilities{ms, gg}
}

// StartRequest specifies parameters to launch an OAuth2 login flow.
type StartRequest struct {
	Provider       string `json:"provider"` // "microsoft" | "google"
	Mode           string `json:"mode"`     // "pkce_loopback" | "device_code"
	AccountID      string `json:"accountId"`
	AccountVersion uint64 `json:"-"` // bound server-side at flow start to prevent stale overwrite
	ClientID       string `json:"clientId"`
	ClientSecret   string `json:"clientSecret,omitempty"`
	RedirectURI    string `json:"redirectUri,omitempty"`
	ProxyURL       string `json:"proxyUrl,omitempty"`
	Tenant         string `json:"tenant,omitempty"` // default "common" for Microsoft
}

// Start launches a new PKCE loopback or Microsoft device-code flow.
func (m *Manager) Start(ctx context.Context, req StartRequest) (FlowStatus, error) {
	req.Provider = strings.ToLower(strings.TrimSpace(req.Provider))
	req.ClientID, req.ClientSecret = EffectiveClientCredentials(req.Provider, req.ClientID, req.ClientSecret)
	if req.ClientID == "" {
		return FlowStatus{}, errors.New("oauth clientId is required")
	}
	if req.Provider != ProviderMicrosoft && req.Provider != ProviderGoogle {
		return FlowStatus{}, fmt.Errorf("unsupported oauth provider: %s", req.Provider)
	}
	if req.Provider == ProviderGoogle && req.Mode == "device_code" {
		return FlowStatus{}, errors.New("Google does not support Device Code flow for Gmail scope; use loopback PKCE on desktop or an App Password on headless LAN")
	}

	m.gcExpiredLocked()

	flowID := randomHex(12)
	now := time.Now()

	switch req.Mode {
	case "device_code":
		return m.startMicrosoftDeviceCode(ctx, flowID, req, now)
	case "pkce_loopback", "":
		if req.RedirectURI == "" {
			return FlowStatus{}, errors.New("redirectUri is required for pkce_loopback flow")
		}
		if err := validateLoopbackRedirect(req.RedirectURI, req.Provider); err != nil {
			return FlowStatus{}, err
		}
		return m.startPKCELoopback(flowID, req, now)
	default:
		return FlowStatus{}, fmt.Errorf("unsupported oauth mode: %s", req.Mode)
	}
}

func validateLoopbackRedirect(rawURI, provider string) error {
	u, err := url.Parse(rawURI)
	if err != nil {
		return fmt.Errorf("invalid redirectUri: %w", err)
	}
	host := strings.ToLower(u.Hostname())
	isLoopback := host == "127.0.0.1" || host == "localhost" || host == "::1"
	if !isLoopback && u.Scheme != "https" {
		if provider == ProviderGoogle {
			return errors.New("Google OAuth requires localhost/127.0.0.1 loopback or HTTPS callback URL; for headless LAN use Gmail App Password")
		}
		return errors.New("non-loopback OAuth callback requires HTTPS; use device_code flow for Microsoft on LAN")
	}
	return nil
}

func (m *Manager) startPKCELoopback(flowID string, req StartRequest, now time.Time) (FlowStatus, error) {
	stateToken := randomHex(20)
	verifier := randomBase64URL(32)
	challengeSum := sha256.Sum256([]byte(verifier))
	challenge := base64.RawURLEncoding.EncodeToString(challengeSum[:])

	var authEndpoint, scope string
	if req.Provider == ProviderMicrosoft {
		tenant := strings.TrimSpace(req.Tenant)
		if tenant == "" {
			tenant = "common"
		}
		authEndpoint = fmt.Sprintf("https://login.microsoftonline.com/%s/oauth2/v2.0/authorize", tenant)
		scope = MicrosoftIMAPScope
	} else {
		authEndpoint = "https://accounts.google.com/o/oauth2/v2/auth"
		scope = GoogleGmailScope
	}

	params := url.Values{
		"client_id":             {req.ClientID},
		"response_type":         {"code"},
		"redirect_uri":          {req.RedirectURI},
		"scope":                 {scope},
		"state":                 {stateToken},
		"code_challenge":        {challenge},
		"code_challenge_method": {"S256"},
	}
	if req.Provider == ProviderGoogle {
		params.Set("access_type", "offline")
		params.Set("prompt", "consent")
	}

	exp := now.Add(5 * time.Minute).Unix()
	rec := &flowRecord{
		status: FlowStatus{
			FlowID:    flowID,
			Provider:  req.Provider,
			Mode:      "pkce_loopback",
			AccountID: req.AccountID,
			State:     "pending",
			AuthURL:   authEndpoint + "?" + params.Encode(),
			ExpiresAt: exp,
		},
		accountVersion: req.AccountVersion,
		stateToken:     stateToken,
		codeVerifier:   verifier,
		clientID:       req.ClientID,
		clientSecret:   req.ClientSecret,
		redirectURI:    req.RedirectURI,
		proxyURL:       req.ProxyURL,
	}

	m.mu.Lock()
	m.flows[flowID] = rec
	m.byState[stateToken] = flowID
	m.mu.Unlock()
	return rec.status, nil
}

func (m *Manager) startMicrosoftDeviceCode(parentCtx context.Context, flowID string, req StartRequest, now time.Time) (FlowStatus, error) {
	tenant := strings.TrimSpace(req.Tenant)
	if tenant == "" {
		tenant = "common"
	}
	endpoint := fmt.Sprintf("https://login.microsoftonline.com/%s/oauth2/v2.0/devicecode", tenant)
	form := url.Values{
		"client_id": {req.ClientID},
		"scope":     {MicrosoftIMAPScope},
	}

	client, err := newHTTPClient(req.ProxyURL, 20*time.Second)
	if err != nil {
		return FlowStatus{}, err
	}
	httpReq, err := http.NewRequestWithContext(parentCtx, http.MethodPost, endpoint, strings.NewReader(form.Encode()))
	if err != nil {
		return FlowStatus{}, err
	}
	httpReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	resp, err := client.Do(httpReq)
	if err != nil {
		return FlowStatus{}, fmt.Errorf("request microsoft device code: %w", err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	if resp.StatusCode != http.StatusOK {
		return FlowStatus{}, fmt.Errorf("microsoft device code error (%d): %s", resp.StatusCode, extractOAuthErr(body))
	}

	var dc struct {
		DeviceCode      string `json:"device_code"`
		UserCode        string `json:"user_code"`
		VerificationURI string `json:"verification_uri"`
		ExpiresIn       int    `json:"expires_in"`
		Interval        int    `json:"interval"`
	}
	if err := json.Unmarshal(body, &dc); err != nil || dc.DeviceCode == "" {
		return FlowStatus{}, errors.New("invalid device code response from Microsoft")
	}
	if dc.Interval < 2 {
		dc.Interval = 5
	}
	if dc.ExpiresIn <= 0 {
		dc.ExpiresIn = 900
	}

	pollCtx, cancel := context.WithTimeout(context.Background(), time.Duration(dc.ExpiresIn)*time.Second)
	rec := &flowRecord{
		status: FlowStatus{
			FlowID:          flowID,
			Provider:        ProviderMicrosoft,
			Mode:            "device_code",
			AccountID:       req.AccountID,
			State:           "pending",
			UserCode:        dc.UserCode,
			VerificationURI: dc.VerificationURI,
			AuthURL:         dc.VerificationURI,
			ExpiresAt:       now.Add(time.Duration(dc.ExpiresIn) * time.Second).Unix(),
		},
		accountVersion: req.AccountVersion,
		clientID:       req.ClientID,
		deviceCode:     dc.DeviceCode,
		intervalSec:    dc.Interval,
		proxyURL:       req.ProxyURL,
		cancel:         cancel,
	}

	m.mu.Lock()
	m.flows[flowID] = rec
	m.mu.Unlock()

	go m.pollMicrosoftDeviceCode(pollCtx, flowID, tenant)
	return rec.status, nil
}

func (m *Manager) pollMicrosoftDeviceCode(ctx context.Context, flowID, tenant string) {
	m.mu.Lock()
	rec, ok := m.flows[flowID]
	if !ok {
		m.mu.Unlock()
		return
	}
	clientID := rec.clientID
	deviceCode := rec.deviceCode
	interval := time.Duration(rec.intervalSec) * time.Second
	proxyURL := rec.proxyURL
	accountID := rec.status.AccountID
	m.mu.Unlock()

	client, err := newHTTPClient(proxyURL, 20*time.Second)
	if err != nil {
		m.failFlow(flowID, err.Error())
		return
	}
	tokenURL := fmt.Sprintf("https://login.microsoftonline.com/%s/oauth2/v2.0/token", tenant)

	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			m.failFlow(flowID, "authorization timed out")
			return
		case <-ticker.C:
			form := url.Values{
				"grant_type":  {"urn:ietf:params:oauth:grant-type:device_code"},
				"client_id":   {clientID},
				"device_code": {deviceCode},
			}
			req, _ := http.NewRequestWithContext(ctx, http.MethodPost, tokenURL, strings.NewReader(form.Encode()))
			req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
			resp, err := client.Do(req)
			if err != nil {
				continue
			}
			body, _ := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
			resp.Body.Close()

			if resp.StatusCode == http.StatusOK {
				tok, err := parseTokenResponse(body)
				if err != nil {
					m.failFlow(flowID, err.Error())
					return
				}
				m.completeFlow(flowID, accountID, tok)
				return
			}

			var errResp struct {
				Error string `json:"error"`
			}
			_ = json.Unmarshal(body, &errResp)
			switch errResp.Error {
			case "authorization_pending":
				continue
			case "slow_down":
				interval += 3 * time.Second
				ticker.Reset(interval)
			default:
				m.failFlow(flowID, extractOAuthErr(body))
				return
			}
		}
	}
}

// HandleCallback validates one-time state, exchanges authorization code via PKCE, and commits tokens.
func (m *Manager) HandleCallback(ctx context.Context, stateToken, code, errParam string) (FlowStatus, error) {
	m.mu.Lock()
	flowID, ok := m.byState[stateToken]
	if !ok {
		m.mu.Unlock()
		return FlowStatus{}, errors.New("invalid or already-consumed OAuth state")
	}
	// Single-use state consumption.
	delete(m.byState, stateToken)
	rec := m.flows[flowID]
	if rec == nil || time.Now().Unix() > rec.status.ExpiresAt {
		if rec != nil {
			rec.status.State = "expired"
		}
		m.mu.Unlock()
		return FlowStatus{}, errors.New("OAuth authorization flow expired")
	}
	provider := rec.status.Provider
	accountID := rec.status.AccountID
	clientID := rec.clientID
	clientSecret := rec.clientSecret
	verifier := rec.codeVerifier
	redirectURI := rec.redirectURI
	proxyURL := rec.proxyURL
	m.mu.Unlock()

	if errParam != "" {
		m.failFlow(flowID, errParam)
		return m.Status(flowID)
	}
	if code == "" {
		m.failFlow(flowID, "missing authorization code")
		return m.Status(flowID)
	}

	tokenURL := googleTokenURL
	if provider == ProviderMicrosoft {
		tokenURL = microsoftTokenURL
	}

	form := url.Values{
		"grant_type":    {"authorization_code"},
		"client_id":     {clientID},
		"code":          {code},
		"redirect_uri":  {redirectURI},
		"code_verifier": {verifier},
	}
	if provider != ProviderMicrosoft && clientSecret != "" {
		form.Set("client_secret", clientSecret)
	}

	client, err := newHTTPClient(proxyURL, 20*time.Second)
	if err != nil {
		m.failFlow(flowID, err.Error())
		return m.Status(flowID)
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, tokenURL, strings.NewReader(form.Encode()))
	if err != nil {
		m.failFlow(flowID, err.Error())
		return m.Status(flowID)
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	resp, err := client.Do(req)
	if err != nil {
		m.failFlow(flowID, err.Error())
		return m.Status(flowID)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	if resp.StatusCode != http.StatusOK {
		m.failFlow(flowID, extractOAuthErr(body))
		return m.Status(flowID)
	}
	tok, err := parseTokenResponse(body)
	if err != nil {
		m.failFlow(flowID, err.Error())
		return m.Status(flowID)
	}
	m.completeFlow(flowID, accountID, tok)
	return m.Status(flowID)
}

// RefreshSingleflight coalesces concurrent token refreshes for the same (accountID, accountVersion).
func (m *Manager) RefreshSingleflight(ctx context.Context, accountID string, accountVersion uint64, provider, clientID, clientSecret, refreshToken, proxyURL string) (TokenResult, error) {
	if refreshToken == "" {
		return TokenResult{}, errors.New("missing refresh token; please re-authorize account")
	}

	effID, effSecret := EffectiveClientCredentials(provider, clientID, clientSecret)
	if effID == "" {
		return TokenResult{}, errors.New("missing oauth clientId; please configure account credentials")
	}

	flightKey := fmt.Sprintf("%s:%d", accountID, accountVersion)
	m.mu.Lock()
	if f, exists := m.inflight[flightKey]; exists {
		m.mu.Unlock()
		select {
		case <-f.done:
			return f.res, f.err
		case <-ctx.Done():
			return TokenResult{}, ctx.Err()
		}
	}
	flight := &refreshFlight{done: make(chan struct{})}
	m.inflight[flightKey] = flight
	m.mu.Unlock()

	res, err := doRefresh(ctx, provider, effID, effSecret, refreshToken, proxyURL)
	// Preserve existing refresh token if provider omits a rotated one (RFC 6749).
	if err == nil && res.RefreshToken == "" {
		res.RefreshToken = refreshToken
	}

	flight.res = res
	flight.err = err
	close(flight.done)

	m.mu.Lock()
	delete(m.inflight, flightKey)
	m.mu.Unlock()
	return res, err
}

// IsAuthPermanentError distinguishes permanent OAuth grant revocation from transient network errors.
func IsAuthPermanentError(err error) bool {
	if err == nil {
		return false
	}
	s := strings.ToLower(err.Error())
	return strings.Contains(s, "invalid_grant") ||
		strings.Contains(s, "unauthorized_client") ||
		strings.Contains(s, "invalid_client") ||
		strings.Contains(s, "deleted_client") ||
		strings.Contains(s, "missing refresh token")
}

func doRefresh(ctx context.Context, provider, clientID, clientSecret, refreshToken, proxyURL string) (TokenResult, error) {
	tokenURL := googleTokenURL
	form := url.Values{
		"grant_type":    {"refresh_token"},
		"client_id":     {clientID},
		"refresh_token": {refreshToken},
	}
	if provider == ProviderMicrosoft {
		tokenURL = microsoftTokenURL
		form.Set("scope", MicrosoftIMAPScope)
	} else if strings.TrimSpace(clientSecret) != "" {
		form.Set("client_secret", strings.TrimSpace(clientSecret))
	}
	client, err := newHTTPClient(proxyURL, 20*time.Second)
	if err != nil {
		return TokenResult{}, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, tokenURL, strings.NewReader(form.Encode()))
	if err != nil {
		return TokenResult{}, err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	resp, err := client.Do(req)
	if err != nil {
		return TokenResult{}, err
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	if resp.StatusCode != http.StatusOK {
		return TokenResult{}, fmt.Errorf("oauth refresh failed (%d): %s", resp.StatusCode, extractOAuthErr(body))
	}
	return parseTokenResponse(body)
}

// Status returns the current status of a flow by ID.
func (m *Manager) Status(flowID string) (FlowStatus, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	rec, ok := m.flows[flowID]
	if !ok {
		return FlowStatus{}, errors.New("oauth flow not found")
	}
	if rec.status.State == "pending" && time.Now().Unix() > rec.status.ExpiresAt {
		rec.status.State = "expired"
	}
	return rec.status, nil
}

// Cancel cancels all active device-code polling goroutines on shutdown.
func (m *Manager) Cancel() {
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, rec := range m.flows {
		if rec.cancel != nil {
			rec.cancel()
		}
	}
}

func (m *Manager) completeFlow(flowID, accountID string, tok TokenResult) {
	m.mu.Lock()
	var expectedVer uint64
	if rec, ok := m.flows[flowID]; ok {
		expectedVer = rec.accountVersion
	}
	m.mu.Unlock()

	if m.onComplete != nil && accountID != "" {
		if err := m.onComplete(accountID, expectedVer, tok); err != nil {
			m.failFlow(flowID, err.Error())
			return
		}
	}
	m.mu.Lock()
	if rec, ok := m.flows[flowID]; ok {
		rec.token = &tok
		rec.status.State = "completed"
		rec.status.Error = ""
	}
	m.mu.Unlock()
}

func (m *Manager) failFlow(flowID, msg string) {
	m.mu.Lock()
	if rec, ok := m.flows[flowID]; ok && rec.status.State == "pending" {
		rec.status.State = "failed"
		rec.status.Error = msg
	}
	m.mu.Unlock()
}

func (m *Manager) gcExpiredLocked() {
	m.mu.Lock()
	defer m.mu.Unlock()
	now := time.Now().Unix()
	for id, rec := range m.flows {
		if now > rec.status.ExpiresAt+300 {
			if rec.cancel != nil {
				rec.cancel()
			}
			delete(m.byState, rec.stateToken)
			delete(m.flows, id)
		}
	}
}

func parseTokenResponse(body []byte) (TokenResult, error) {
	var raw struct {
		AccessToken  string `json:"access_token"`
		RefreshToken string `json:"refresh_token"`
		ExpiresIn    int64  `json:"expires_in"`
	}
	if err := json.Unmarshal(body, &raw); err != nil || raw.AccessToken == "" {
		return TokenResult{}, errors.New("OAuth token response missing access_token")
	}
	if raw.ExpiresIn <= 0 {
		raw.ExpiresIn = 3600
	}
	return TokenResult{
		AccessToken:  raw.AccessToken,
		RefreshToken: raw.RefreshToken,
		ExpiresAt:    time.Now().Add(time.Duration(raw.ExpiresIn) * time.Second).Unix(),
	}, nil
}

func extractOAuthErr(body []byte) string {
	var e struct {
		Error string `json:"error"`
		Desc  string `json:"error_description"`
	}
	if json.Unmarshal(body, &e) == nil && e.Error != "" {
		if e.Desc != "" {
			return e.Error + ": " + e.Desc
		}
		return e.Error
	}
	return strings.TrimSpace(string(body))
}

func newHTTPClient(proxyURL string, timeout time.Duration) (*http.Client, error) {
	tr := http.DefaultTransport.(*http.Transport).Clone()
	if strings.TrimSpace(proxyURL) != "" {
		u, err := url.Parse(strings.TrimSpace(proxyURL))
		if err != nil {
			return nil, fmt.Errorf("invalid proxy URL: %w", err)
		}
		tr.Proxy = http.ProxyURL(u)
	}
	return &http.Client{Transport: tr, Timeout: timeout}, nil
}

func randomHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func randomBase64URL(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b)
}
