package desktop

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"

	"github.com/fy1ng/fy1otp/internal/api"
	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/discovery"
	"github.com/fy1ng/fy1otp/internal/hub"
	"github.com/fy1ng/fy1otp/internal/netutil"
	"github.com/fy1ng/fy1otp/internal/otp"
)

// OTPEventKind classifies lifecycle events emitted to Desktop tray and notification managers.
type OTPEventKind string

const (
	OTPEventNew     OTPEventKind = "new"
	OTPEventUsed    OTPEventKind = "used"
	OTPEventDeleted OTPEventKind = "deleted"
	OTPEventCleared OTPEventKind = "cleared"
	OTPEventReset   OTPEventKind = "reset"
)

// OTPEvent carries an ordered OTP lifecycle event bound to a specific Controller targetEpoch.
type OTPEvent struct {
	Epoch    uint64
	Kind     OTPEventKind
	ID       string
	Entry    *otp.Entry
	IsUpdate bool // true when an existing OTP entry is enriched in-place (should refresh UI without replaying sound)
}

// ControllerOptions allows deterministic testing of firewall & lifecycle hooks without OS prompts.
type ControllerOptions struct {
	SkipFirewallPrompt          bool
	AutoPromptFirewallOnStartup bool // true ONLY on primary interactive GUI launch (not --start-hidden or unit tests)
	InspectFirewall             func(tcpPort int) FirewallStatus
	ElevateFirewall             func(tcpPort int) (FirewallStatus, error)
	OnOTPEvent                  func(OTPEvent)
}

// WindowControls exposes host desktop window actions (frameless custom titlebar) to the loopback bridge.
type WindowControls struct {
	Title          string
	Minimize       func()
	ToggleMaximize func() bool
	IsMaximized    func() bool
	Close          func()
}

// TestNotifyPreviewPrefs carries optional transient preview settings for POST /_desktop/notify/test
// without mutating persisted DesktopPrefs on disk.
type TestNotifyPreviewPrefs struct {
	NotifyMode        *string `json:"notifyMode,omitempty"`
	NotifyTrigger     *string `json:"notifyTrigger,omitempty"`
	NotifyDurationSec *int    `json:"notifyDurationSec,omitempty"`
	NotifySound       *bool   `json:"notifySound,omitempty"`
}

// Controller coordinates desktop Local vs Remote mode lifecycle and serves the
// loopback-only UI bridge so WebView JS never sees raw remoteToken or hits CORS issues.
type Controller struct {
	dataDir      string
	webFS        fs.FS
	prefsStore   *config.DesktopPrefsStore
	lanScanner   *discovery.CoalescedScanner
	onNewOTP      func(otp.Entry)
	onOTPEvent    func(OTPEvent)
	onTrayStatus  func(TrayStatus)
	onTestNotify  func(*TestNotifyPreviewPrefs) error
	openURL       func(string) error
	copySecret    func(string) error
	winCtrl       WindowControls
	opts          ControllerOptions

	modeMu                sync.Mutex // serializes mode/target transitions, start/stop, and listener hot-rebind commits
	mu                    sync.Mutex
	localCore             *api.Server
	localLn               net.Listener
	localHTTP             *http.Server
	localListen           string
	localErr              string
	localSubCancel        func()
	remoteObsCancel       context.CancelFunc
	remoteConnState       string // "" | "connecting" | "connected" | "disconnected"
	remoteActiveOTPs      map[string]time.Time
	remoteAccountWarnings map[string]bool
	trayStatus            TrayStatus
	trayExpiryTimer       *time.Timer
	firewallState         FirewallStatus
	firewallErr     string
	uacDeclined     bool
	nativeNotifyOK  bool
	nativeNotifyErr string
	remoteTr        *http.Transport
	remoteTrFor     string
	bridgeLn        net.Listener
	bridgeHTTP      *http.Server
	bridgeBaseURL   string
	proxyConns      map[*websocket.Conn]struct{}
	targetEpoch     uint64
	closed          bool
}

// NewController initializes DesktopPrefsStore and starts the loopback UI bridge.
func NewController(dataDir string, webFS fs.FS, onNewOTP func(otp.Entry)) (*Controller, error) {
	return NewControllerWithOptions(dataDir, webFS, onNewOTP, ControllerOptions{})
}

// NewControllerWithOptions initializes a Controller with custom firewall/test options.
func NewControllerWithOptions(dataDir string, webFS fs.FS, onNewOTP func(otp.Entry), opts ControllerOptions) (*Controller, error) {
	prefsStore, err := config.OpenDesktopPrefsStore(dataDir)
	if err != nil {
		return nil, err
	}
	if opts.InspectFirewall == nil {
		opts.InspectFirewall = InspectFirewallStatus
	}
	if opts.ElevateFirewall == nil {
		opts.ElevateFirewall = RequestFirewallRulesElevation
	}

	c := &Controller{
		dataDir:               dataDir,
		webFS:                 webFS,
		prefsStore:            prefsStore,
		lanScanner:            discovery.NewCoalescedScanner(discovery.ScanOptions{}),
		onNewOTP:              onNewOTP,
		onOTPEvent:            opts.OnOTPEvent,
		opts:                  opts,
		trayStatus:            TrayStatusOnline,
		remoteActiveOTPs:      make(map[string]time.Time),
		remoteAccountWarnings: make(map[string]bool),
		firewallState:         FirewallNotNeeded,
		nativeNotifyOK:        true,
		proxyConns:            make(map[*websocket.Conn]struct{}),
	}

	// Start loopback-only desktop bridge server on an ephemeral port.
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, fmt.Errorf("listen desktop bridge: %w", err)
	}
	c.bridgeLn = ln
	c.bridgeBaseURL = "http://" + ln.Addr().String()
	c.bridgeHTTP = &http.Server{
		Handler:           c.bridgeHandler(),
		ReadHeaderTimeout: 10 * time.Second,
	}
	go func() {
		_ = c.bridgeHTTP.Serve(ln)
	}()

	// Apply saved mode ("local" or "remote").
	c.modeMu.Lock()
	applyErr := c.applyCurrentModeLocked()
	c.modeMu.Unlock()
	if applyErr != nil {
		c.mu.Lock()
		c.localErr = applyErr.Error()
		c.mu.Unlock()
	}
	c.recomputeTrayStatus()
	return c, nil
}

// SetOpenURLHandler registers the native desktop browser opener (e.g. Wails app.Browser.OpenURL).
func (c *Controller) SetOpenURLHandler(fn func(string) error) {
	c.mu.Lock()
	c.openURL = fn
	c.mu.Unlock()
}

// SetCopySecretHandler registers the OS-native privacy-marked clipboard copy handler for desktop main UI.
func (c *Controller) SetCopySecretHandler(fn func(string) error) {
	c.mu.Lock()
	c.copySecret = fn
	c.mu.Unlock()
}

// SetWindowControls registers host desktop window actions for the custom frameless titlebar.
func (c *Controller) SetWindowControls(wc WindowControls) {
	c.mu.Lock()
	c.winCtrl = wc
	c.mu.Unlock()
}

// SetOTPEventHandler sets or updates the ordered OTP lifecycle event callback.
func (c *Controller) SetOTPEventHandler(fn func(OTPEvent)) {
	c.mu.Lock()
	c.onOTPEvent = fn
	c.mu.Unlock()
}

// SetTrayStatusHandler registers the callback fired whenever the computed system tray dot status changes.
func (c *Controller) SetTrayStatusHandler(fn func(TrayStatus)) {
	c.mu.Lock()
	c.onTrayStatus = fn
	cur := c.trayStatus
	c.mu.Unlock()
	if fn != nil {
		fn(cur)
	}
}

// CurrentTrayStatus returns the latest computed system tray status.
func (c *Controller) CurrentTrayStatus() TrayStatus {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.trayStatus
}

func (c *Controller) recomputeTrayStatus() {
	prefs := c.prefsStore.Get()
	now := time.Now().UTC()

	c.mu.Lock()
	if c.closed {
		if c.trayExpiryTimer != nil {
			c.trayExpiryTimer.Stop()
			c.trayExpiryTimer = nil
		}
		c.mu.Unlock()
		return
	}
	mode := prefs.Mode
	core := c.localCore
	localErr := c.localErr
	remoteState := c.remoteConnState
	var (
		nextStatus TrayStatus
		nextExpiry time.Time
	)
	if mode == "remote" {
		unread := 0
		for id, exp := range c.remoteActiveOTPs {
			if !exp.IsZero() && !now.Before(exp) {
				delete(c.remoteActiveOTPs, id)
				continue
			}
			unread++
			if !exp.IsZero() && (nextExpiry.IsZero() || exp.Before(nextExpiry)) {
				nextExpiry = exp
			}
		}
		hasWarn := remoteState == "connecting" || remoteState == ""
		if !hasWarn {
			for _, w := range c.remoteAccountWarnings {
				if w {
					hasWarn = true
					break
				}
			}
		}
		disconnected := remoteState == "disconnected" || strings.TrimSpace(prefs.RemoteURL) == ""
		nextStatus = ComputeTrayStatus(TrayStatusInput{
			Disconnected: disconnected,
			UnreadCount:  unread,
			HasWarning:   hasWarn,
		})
	} else {
		c.mu.Unlock()
		if core == nil || strings.TrimSpace(localErr) != "" {
			nextStatus = TrayStatusDisconnected
		} else {
			unread, exp, warn := core.TrayStatusSnapshot(now)
			nextExpiry = exp
			nextStatus = ComputeTrayStatus(TrayStatusInput{
				Disconnected: false,
				UnreadCount:  unread,
				HasWarning:   warn,
			})
		}
		c.mu.Lock()
		if c.closed {
			c.mu.Unlock()
			return
		}
	}

	if c.trayExpiryTimer != nil {
		c.trayExpiryTimer.Stop()
		c.trayExpiryTimer = nil
	}
	if !nextExpiry.IsZero() {
		delay := time.Until(nextExpiry) + 50*time.Millisecond
		if delay < 50*time.Millisecond {
			delay = 50 * time.Millisecond
		}
		c.trayExpiryTimer = time.AfterFunc(delay, func() {
			c.recomputeTrayStatus()
		})
	}

	changed := c.trayStatus != nextStatus
	c.trayStatus = nextStatus
	cb := c.onTrayStatus
	c.mu.Unlock()

	if changed && cb != nil {
		cb(nextStatus)
	}
}

// SetTestNotifyHandler registers the callback executed when the user clicks "发送测试通知" in Settings.
func (c *Controller) SetTestNotifyHandler(fn func(*TestNotifyPreviewPrefs) error) {
	c.mu.Lock()
	c.onTestNotify = fn
	c.mu.Unlock()
}

// SetNativeNotifyStatus records whether OS native Toast notifications initialized cleanly.
func (c *Controller) SetNativeNotifyStatus(available bool, errMsg string) {
	c.mu.Lock()
	c.nativeNotifyOK = available
	c.nativeNotifyErr = strings.TrimSpace(errMsg)
	c.mu.Unlock()
}

// CurrentTargetEpoch returns the monotonic target generation (bumped on every mode/target change or close).
func (c *Controller) CurrentTargetEpoch() uint64 {
	return c.currentTargetEpoch()
}

// HasLoopbackBrowserOtpFocus reports whether a verified local browser extension on this machine
// currently has browser focus AND an OTP input field on its active tab.
// In remote mode, returns false (fail-open to notify) because remote servers cannot attest local loopback browser focus.
func (c *Controller) HasLoopbackBrowserOtpFocus(foregroundBrowserFamily string) bool {
	if c.prefsStore.Get().Mode != "local" {
		return false
	}
	c.mu.Lock()
	core := c.localCore
	c.mu.Unlock()
	if core == nil {
		return false
	}
	return core.HasLoopbackBrowserOtpFocus(foregroundBrowserFamily)
}

func (c *Controller) emitOTPEvent(ev OTPEvent) {
	c.mu.Lock()
	fn := c.onOTPEvent
	c.mu.Unlock()
	if fn != nil {
		fn(ev)
	}
}

// BridgeURL returns the loopback HTTP URL the Wails WebView loads directly.
func (c *Controller) BridgeURL() string {
	return c.bridgeBaseURL
}

// Prefs returns current DesktopPrefs.
func (c *Controller) Prefs() config.DesktopPrefs {
	return c.prefsStore.Get()
}

// LatestOTP fetches the newest active unused OTP in either Local or Remote mode.
func (c *Controller) LatestOTP(ctx context.Context) (otp.Entry, bool, error) {
	prefs := c.prefsStore.Get()
	if prefs.Mode == "local" {
		c.mu.Lock()
		core := c.localCore
		c.mu.Unlock()
		if core == nil {
			return otp.Entry{}, false, errors.New("本地服务未启动")
		}
		e, ok := core.LatestOTP()
		return e, ok, nil
	}

	// Remote mode: query remote server directly with Bearer token, strictly bypassing HTTP proxies
	// for private/LAN/CGNAT targets and blocking redirects so tokens never leak off-origin.
	remoteBase := strings.TrimRight(strings.TrimSpace(prefs.RemoteURL), "/")
	if remoteBase == "" {
		return otp.Entry{}, false, errors.New("未配置远程服务器地址")
	}
	target := remoteBase + "/api/v1/otps?includeUsed=false"
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, target, nil)
	if err != nil {
		return otp.Entry{}, false, err
	}
	if prefs.RemoteToken != "" {
		req.Header.Set("Authorization", "Bearer "+prefs.RemoteToken)
	}
	tr := netutil.NewRemoteClientTransport(remoteBase)
	defer tr.CloseIdleConnections()
	client := &http.Client{
		Transport: tr,
		Timeout:   5 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	resp, err := client.Do(req)
	if err != nil {
		return otp.Entry{}, false, err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 && resp.StatusCode <= 399 {
		return otp.Entry{}, false, errors.New("远程服务器返回重定向响应, 已按安全策略拦截")
	}
	if resp.StatusCode != http.StatusOK {
		return otp.Entry{}, false, fmt.Errorf("远程服务器返回状态 %d", resp.StatusCode)
	}
	var payload struct {
		Items []otp.Entry `json:"items"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 256*1024)).Decode(&payload); err != nil {
		return otp.Entry{}, false, err
	}
	if len(payload.Items) == 0 {
		return otp.Entry{}, false, nil
	}
	return payload.Items[0], true, nil
}

// GetOTPByID retrieves a specific active (non-expired) OTP by exact ID, bound to expectedEpoch when > 0.
// Never falls back to LatestOTP so expired or old-target notification buttons can never copy the wrong code.
func (c *Controller) GetOTPByID(ctx context.Context, expectedEpoch uint64, id string) (otp.Entry, bool, error) {
	id = strings.TrimSpace(id)
	if id == "" {
		return otp.Entry{}, false, errors.New("empty otp id")
	}
	if expectedEpoch > 0 && c.currentTargetEpoch() != expectedEpoch {
		return otp.Entry{}, false, errors.New("目标服务已切换, 该通知已失效")
	}
	prefs := c.prefsStore.Get()
	if prefs.Mode == "local" {
		c.mu.Lock()
		core := c.localCore
		c.mu.Unlock()
		if core == nil {
			return otp.Entry{}, false, errors.New("本地服务未启动")
		}
		e, ok := core.GetOTPByID(id)
		return e, ok, nil
	}

	remoteBase := strings.TrimRight(strings.TrimSpace(prefs.RemoteURL), "/")
	if remoteBase == "" {
		return otp.Entry{}, false, errors.New("未配置远程服务器地址")
	}
	target := remoteBase + "/api/v1/otps?includeUsed=true"
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, target, nil)
	if err != nil {
		return otp.Entry{}, false, err
	}
	if prefs.RemoteToken != "" {
		req.Header.Set("Authorization", "Bearer "+prefs.RemoteToken)
	}
	tr := netutil.NewRemoteClientTransport(remoteBase)
	defer tr.CloseIdleConnections()
	client := &http.Client{
		Transport: tr,
		Timeout:   5 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	resp, err := client.Do(req)
	if err != nil {
		return otp.Entry{}, false, err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 && resp.StatusCode <= 399 {
		return otp.Entry{}, false, errors.New("远程服务器返回重定向响应, 已按安全策略拦截")
	}
	if resp.StatusCode != http.StatusOK {
		return otp.Entry{}, false, fmt.Errorf("远程服务器返回状态 %d", resp.StatusCode)
	}
	var payload struct {
		Items []otp.Entry `json:"items"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 512*1024)).Decode(&payload); err != nil {
		return otp.Entry{}, false, err
	}
	if expectedEpoch > 0 && c.currentTargetEpoch() != expectedEpoch {
		return otp.Entry{}, false, errors.New("目标服务已切换, 该通知已失效")
	}
	now := time.Now().UTC()
	for _, it := range payload.Items {
		if it.ID == id {
			if !it.ExpiresAt.IsZero() && !now.Before(it.ExpiresAt) {
				return otp.Entry{}, false, nil
			}
			return it, true, nil
		}
	}
	return otp.Entry{}, false, nil
}

// MarkOTPUsed marks an OTP as used in Local or Remote mode, strictly bound to expectedEpoch when > 0.
// In Local mode it uses Server.MarkOTPUsed so WS broadcast and email mark-read stay consistent.
func (c *Controller) MarkOTPUsed(ctx context.Context, expectedEpoch uint64, id string) (bool, error) {
	id = strings.TrimSpace(id)
	if id == "" {
		return false, errors.New("empty otp id")
	}
	if expectedEpoch > 0 && c.currentTargetEpoch() != expectedEpoch {
		return false, errors.New("目标服务已切换, 该操作已失效")
	}
	prefs := c.prefsStore.Get()
	if prefs.Mode == "local" {
		c.mu.Lock()
		core := c.localCore
		c.mu.Unlock()
		if core == nil {
			return false, errors.New("本地服务未启动")
		}
		_, _, changed, found := core.MarkOTPUsed(id)
		if !found {
			return false, nil
		}
		return changed, nil
	}

	remoteBase := strings.TrimRight(strings.TrimSpace(prefs.RemoteURL), "/")
	if remoteBase == "" {
		return false, errors.New("未配置远程服务器地址")
	}
	target := remoteBase + "/api/v1/otps/" + url.PathEscape(id) + "/used"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, target, nil)
	if err != nil {
		return false, err
	}
	if prefs.RemoteToken != "" {
		req.Header.Set("Authorization", "Bearer "+prefs.RemoteToken)
	}
	tr := netutil.NewRemoteClientTransport(remoteBase)
	defer tr.CloseIdleConnections()
	client := &http.Client{
		Transport: tr,
		Timeout:   5 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	resp, err := client.Do(req)
	if err != nil {
		return false, err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 && resp.StatusCode <= 399 {
		return false, errors.New("远程服务器返回重定向响应, 已按安全策略拦截")
	}
	if resp.StatusCode == http.StatusNotFound {
		return false, nil
	}
	if resp.StatusCode != http.StatusOK {
		return false, fmt.Errorf("远程服务器返回状态 %d", resp.StatusCode)
	}
	var payload struct {
		Changed bool `json:"changed"`
	}
	_ = json.NewDecoder(io.LimitReader(resp.Body, 64*1024)).Decode(&payload)
	return payload.Changed, nil
}

// Close shuts down local core/server (if running), proxied WS connections, and the loopback bridge cleanly.
// Releases modeMu BEFORE awaiting bridgeHTTP.Shutdown so an in-flight settings handler waiting on modeMu
// can never deadlock with Close().
func (c *Controller) Close() {
	c.modeMu.Lock()
	c.mu.Lock()
	c.closed = true
	if c.trayExpiryTimer != nil {
		c.trayExpiryTimer.Stop()
		c.trayExpiryTimer = nil
	}
	oldRemoteTr := c.remoteTr
	c.remoteTr = nil
	c.remoteTrFor = ""
	c.mu.Unlock()

	if oldRemoteTr != nil {
		oldRemoteTr.CloseIdleConnections()
	}
	c.stopRemoteObserverLocked()
	c.closeAllProxyWS()
	c.stopLocalLocked()
	c.modeMu.Unlock()
	c.emitOTPEvent(OTPEvent{Epoch: c.currentTargetEpoch(), Kind: OTPEventReset})

	if c.bridgeHTTP != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		_ = c.bridgeHTTP.Shutdown(ctx)
		cancel()
	}
}

func (c *Controller) currentTargetEpoch() uint64 {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.targetEpoch
}

func (c *Controller) registerProxyWS(conn *websocket.Conn, epoch uint64) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed || c.targetEpoch != epoch {
		return false
	}
	c.proxyConns[conn] = struct{}{}
	return true
}

func (c *Controller) unregisterProxyWS(conn *websocket.Conn) {
	c.mu.Lock()
	delete(c.proxyConns, conn)
	c.mu.Unlock()
}

func (c *Controller) closeAllProxyWS() {
	c.mu.Lock()
	c.targetEpoch++
	oldTr := c.remoteTr
	c.remoteTr = nil
	c.remoteTrFor = ""
	conns := make([]*websocket.Conn, 0, len(c.proxyConns))
	for conn := range c.proxyConns {
		conns = append(conns, conn)
		delete(c.proxyConns, conn)
	}
	c.mu.Unlock()
	if oldTr != nil {
		oldTr.CloseIdleConnections()
	}
	for _, conn := range conns {
		_ = conn.Close()
	}
}

func (c *Controller) remoteTransportFor(remoteURL string) *http.Transport {
	clean := strings.TrimRight(strings.TrimSpace(remoteURL), "/")
	c.mu.Lock()
	if c.remoteTr != nil && c.remoteTrFor == clean {
		tr := c.remoteTr
		c.mu.Unlock()
		return tr
	}
	old := c.remoteTr
	tr := netutil.NewRemoteClientTransport(clean)
	c.remoteTr = tr
	c.remoteTrFor = clean
	c.mu.Unlock()
	if old != nil {
		old.CloseIdleConnections()
	}
	return tr
}

func (c *Controller) applyCurrentModeLocked() error {
	prefs := c.prefsStore.Get()
	c.stopRemoteObserverLocked()
	c.closeAllProxyWS()
	epoch := c.currentTargetEpoch()
	c.emitOTPEvent(OTPEvent{Epoch: epoch, Kind: OTPEventReset})
	if prefs.Mode == "remote" {
		c.stopLocalLocked()
		c.mu.Lock()
		c.localErr = ""
		c.firewallState = FirewallNotNeeded
		c.firewallErr = ""
		c.remoteActiveOTPs = make(map[string]time.Time)
		c.remoteAccountWarnings = make(map[string]bool)
		if strings.TrimSpace(prefs.RemoteURL) == "" {
			c.remoteConnState = "disconnected"
		} else {
			c.remoteConnState = "connecting"
		}
		c.mu.Unlock()
		c.startRemoteObserverLocked(epoch, prefs.RemoteURL, prefs.RemoteToken)
		c.recomputeTrayStatus()
		return nil
	}
	err := c.startLocalLocked(epoch)
	if err != nil {
		c.mu.Lock()
		c.localErr = err.Error()
		c.mu.Unlock()
	}
	c.recomputeTrayStatus()
	return err
}

func buildRemoteWSURL(rawBase string) (string, *url.URL, error) {
	trimmed := strings.TrimRight(strings.TrimSpace(rawBase), "/")
	target, err := url.Parse(trimmed)
	if err != nil || target.Host == "" {
		return "", nil, errors.New("远程服务器地址无效")
	}
	wsScheme := "ws"
	if target.Scheme == "https" {
		wsScheme = "wss"
	}
	wsURL := *target
	wsURL.Scheme = wsScheme
	wsURL.Path = strings.TrimRight(target.Path, "/") + "/ws"
	wsURL.RawQuery = ""
	wsURL.Fragment = ""
	return wsURL.String(), target, nil
}

func (c *Controller) stopRemoteObserverLocked() {
	c.mu.Lock()
	cancel := c.remoteObsCancel
	c.remoteObsCancel = nil
	c.mu.Unlock()
	if cancel != nil {
		cancel()
	}
}

// startRemoteObserverLocked maintains a single background WebSocket subscription in Remote mode
// so tray tooltips and desktop notifications stay live even when the main window is closed or hidden.
func (c *Controller) startRemoteObserverLocked(epoch uint64, remoteURL, remoteToken string) {
	cleanURL := strings.TrimRight(strings.TrimSpace(remoteURL), "/")
	if cleanURL == "" {
		return
	}
	ctx, cancel := context.WithCancel(context.Background())
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		cancel()
		return
	}
	c.remoteObsCancel = cancel
	c.mu.Unlock()

	go c.runRemoteObserver(ctx, epoch, cleanURL, remoteToken)
}

func (c *Controller) runRemoteObserver(ctx context.Context, epoch uint64, remoteURL, remoteToken string) {
	wsURL, target, err := buildRemoteWSURL(remoteURL)
	if err != nil {
		return
	}
	seenIDs := make(map[string]struct{})
	activeRemoteIDs := make(map[string]struct{})
	backoff := 2 * time.Second
	const maxBackoff = 30 * time.Second
	consecutiveFails := 0

	for {
		if ctx.Err() != nil || c.currentTargetEpoch() != epoch {
			return
		}
		hdr := http.Header{}
		if remoteToken != "" {
			hdr.Set("Authorization", "Bearer "+remoteToken)
		}
		wsDialer := websocket.Dialer{
			HandshakeTimeout: 10 * time.Second,
			Proxy:            nil,
			NetDialContext: func(dCtx context.Context, network, addr string) (net.Conn, error) {
				if netutil.IsLocalOrPrivateHost(target.Host) {
					d := &net.Dialer{Timeout: 10 * time.Second, KeepAlive: 30 * time.Second}
					return d.DialContext(dCtx, network, addr)
				}
				return netutil.DialUpstreamTCP(dCtx, addr, "", target.Scheme == "https")
			},
		}
		conn, _, err := wsDialer.DialContext(ctx, wsURL, hdr)
		if err != nil {
			consecutiveFails++
			c.mu.Lock()
			if c.targetEpoch == epoch {
				if consecutiveFails >= 2 {
					c.remoteConnState = "disconnected"
				} else {
					c.remoteConnState = "connecting"
				}
			}
			c.mu.Unlock()
			c.recomputeTrayStatus()
			select {
			case <-ctx.Done():
				return
			case <-time.After(backoff):
				if backoff < maxBackoff {
					backoff *= 2
					if backoff > maxBackoff {
						backoff = maxBackoff
					}
				}
				continue
			}
		}

		consecutiveFails = 0
		backoff = 2 * time.Second
		c.mu.Lock()
		if c.targetEpoch == epoch {
			c.remoteConnState = "connected"
		}
		c.mu.Unlock()
		c.recomputeTrayStatus()
		stopConn := make(chan struct{})
		go func() {
			select {
			case <-ctx.Done():
				_ = conn.Close()
			case <-stopConn:
			}
		}()

		pingTicker := time.NewTicker(20 * time.Second)
		pingDone := make(chan struct{})
		go func() {
			defer pingTicker.Stop()
			for {
				select {
				case <-pingDone:
					return
				case <-ctx.Done():
					return
				case <-pingTicker.C:
					_ = conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
					if err := conn.WriteMessage(websocket.TextMessage, []byte(`{"type":"ping"}`)); err != nil {
						_ = conn.Close()
						return
					}
				}
			}
		}()

		for {
			_ = conn.SetReadDeadline(time.Now().Add(65 * time.Second))
			_, msg, rErr := conn.ReadMessage()
			if rErr != nil {
				break
			}
			if ctx.Err() != nil || c.currentTargetEpoch() != epoch {
				break
			}
			var env struct {
				Type string          `json:"type"`
				Data json.RawMessage `json:"data"`
			}
			if json.Unmarshal(msg, &env) != nil {
				continue
			}
			switch env.Type {
			case "snapshot":
				var snap struct {
					OTPs []otp.Entry `json:"otps"`
				}
				if json.Unmarshal(env.Data, &snap) == nil {
					nowUTC := time.Now().UTC()
					liveInSnap := make(map[string]struct{}, len(snap.OTPs))
					nextRemoteMap := make(map[string]time.Time, len(snap.OTPs))
					for _, it := range snap.OTPs {
						if it.ID == "" {
							continue
						}
						seenIDs[it.ID] = struct{}{}
						if it.UsedAt == nil && (it.ExpiresAt.IsZero() || nowUTC.Before(it.ExpiresAt)) {
							liveInSnap[it.ID] = struct{}{}
							nextRemoteMap[it.ID] = it.ExpiresAt
						}
					}
					for prevID := range activeRemoteIDs {
						if _, stillLive := liveInSnap[prevID]; !stillLive {
							c.emitOTPEvent(OTPEvent{Epoch: epoch, Kind: OTPEventUsed, ID: prevID})
						}
					}
					activeRemoteIDs = liveInSnap
					c.mu.Lock()
					if c.targetEpoch == epoch {
						c.remoteActiveOTPs = nextRemoteMap
					}
					c.mu.Unlock()
					c.recomputeTrayStatus()
				}
			case "account.status":
				var st struct {
					AccountID string `json:"accountId"`
					State     string `json:"state"`
				}
				if json.Unmarshal(env.Data, &st) == nil && st.AccountID != "" {
					c.mu.Lock()
					if c.targetEpoch == epoch {
						if st.State == "auth_error" || st.State == "reconnecting" {
							c.remoteAccountWarnings[st.AccountID] = true
						} else {
							delete(c.remoteAccountWarnings, st.AccountID)
						}
					}
					c.mu.Unlock()
					c.recomputeTrayStatus()
				}
			case "otp.new":
				var entry otp.Entry
				if json.Unmarshal(env.Data, &entry) == nil && entry.ID != "" {
					_, alreadySeen := seenIDs[entry.ID]
					seenIDs[entry.ID] = struct{}{}
					if entry.UsedAt == nil {
						activeRemoteIDs[entry.ID] = struct{}{}
					}
					if len(seenIDs) > 256 {
						seenIDs = map[string]struct{}{entry.ID: {}}
					}
					c.mu.Lock()
					if c.targetEpoch == epoch {
						if entry.UsedAt == nil {
							c.remoteActiveOTPs[entry.ID] = entry.ExpiresAt
						} else {
							delete(c.remoteActiveOTPs, entry.ID)
						}
					}
					c.mu.Unlock()
					c.recomputeTrayStatus()
					cp := entry
					c.emitOTPEvent(OTPEvent{
						Epoch:    epoch,
						Kind:     OTPEventNew,
						ID:       entry.ID,
						Entry:    &cp,
						IsUpdate: alreadySeen,
					})
				}
			case "otp.used":
				var d struct {
					ID string `json:"id"`
				}
				if json.Unmarshal(env.Data, &d) == nil && d.ID != "" {
					delete(activeRemoteIDs, d.ID)
					c.mu.Lock()
					if c.targetEpoch == epoch {
						delete(c.remoteActiveOTPs, d.ID)
					}
					c.mu.Unlock()
					c.recomputeTrayStatus()
					c.emitOTPEvent(OTPEvent{Epoch: epoch, Kind: OTPEventUsed, ID: d.ID})
				}
			case "otp.deleted":
				var d struct {
					ID string `json:"id"`
				}
				if json.Unmarshal(env.Data, &d) == nil && d.ID != "" {
					delete(activeRemoteIDs, d.ID)
					c.mu.Lock()
					if c.targetEpoch == epoch {
						delete(c.remoteActiveOTPs, d.ID)
					}
					c.mu.Unlock()
					c.recomputeTrayStatus()
					c.emitOTPEvent(OTPEvent{Epoch: epoch, Kind: OTPEventDeleted, ID: d.ID})
				}
			case "otp.cleared":
				seenIDs = make(map[string]struct{})
				activeRemoteIDs = make(map[string]struct{})
				c.mu.Lock()
				if c.targetEpoch == epoch {
					c.remoteActiveOTPs = make(map[string]time.Time)
				}
				c.mu.Unlock()
				c.recomputeTrayStatus()
				c.emitOTPEvent(OTPEvent{Epoch: epoch, Kind: OTPEventCleared})
			}
		}

		close(pingDone)
		close(stopConn)
		_ = conn.Close()

		c.mu.Lock()
		if c.targetEpoch == epoch {
			c.remoteConnState = "connecting"
		}
		c.mu.Unlock()
		c.recomputeTrayStatus()

		select {
		case <-ctx.Done():
			return
		case <-time.After(backoff):
		}
	}
}

func newCoreHTTPServer(core *api.Server) *http.Server {
	return &http.Server{
		Handler:           core.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
	}
}

func shutdownHTTPAsync(srv *http.Server) {
	if srv == nil {
		return
	}
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		_ = srv.Shutdown(ctx)
	}()
}

func (c *Controller) refreshFirewallStateLocked(boundAddr string) {
	port, isLAN := discovery.IsLANBoundAddrString(boundAddr)
	if !isLAN {
		c.firewallState = FirewallNotNeeded
		c.firewallErr = ""
		return
	}
	st := c.opts.InspectFirewall(port)
	if st == FirewallMissing && c.uacDeclined {
		c.firewallState = FirewallDeclined
		return
	}
	c.firewallState = st
	if st == FirewallOK || st == FirewallNotNeeded {
		c.firewallErr = ""
	}
}

func (c *Controller) startLocalLocked(epoch uint64) error {
	c.stopLocalLocked()

	cfgStore, err := config.OpenStore(c.dataDir)
	if err != nil {
		return err
	}
	cfg := cfgStore.Get()
	addr := strings.TrimSpace(cfg.ListenAddr)
	if addr == "" {
		addr = config.DefaultListenAddr
	}

	// Critical Windows Defender Firewall order: when starting interactively with LAN listening already enabled,
	// first probe loopback 127.0.0.1:<port> (no firewall dialog!) to verify the port isn't occupied by another app,
	// then ensure private-subnet firewall rules BEFORE binding 0.0.0.0:<port> so Windows does not pop its native
	// dialog (which defaults Public=unchecked and writes an overriding Action=Block rule on Public TUN profiles!).
	if port, isLAN := discovery.IsLANBoundAddrString(addr); isLAN && port > 0 && c.opts.AutoPromptFirewallOnStartup && !c.opts.SkipFirewallPrompt {
		if probeErr := probeExclusiveTCP("tcp4", fmt.Sprintf("127.0.0.1:%d", port)); probeErr == nil {
			st := c.opts.InspectFirewall(port)
			if st == FirewallMissing && !c.uacDeclined {
				newSt, fwErr := c.opts.ElevateFirewall(port)
				c.mu.Lock()
				if newSt == FirewallDeclined {
					c.uacDeclined = true
				}
				c.firewallState = newSt
				if fwErr != nil {
					c.firewallErr = fwErr.Error()
				}
				c.mu.Unlock()
			}
		}
	}

	if err := checkPortFreeForFreshBind(addr); err != nil {
		return fmt.Errorf("监听本地端口 %s 失败: %w", addr, err)
	}
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return fmt.Errorf("监听本地端口 %s 失败: %w", addr, err)
	}

	core := api.NewServer(cfgStore, api.Options{
		DataDir:                   c.dataDir,
		EffectiveListenAddr:       ln.Addr().String(),
		EnableWebUI:               true,
		WebFS:                     c.webFS,
		OnNewOTP:                  c.onNewOTP,
		OnPrepareListenAddrChange: c.prepareLocalListenerRebind,
	})

	httpSrv := newCoreHTTPServer(core)
	evCh, subCancel := core.SubscribeEvents()

	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		subCancel()
		_ = ln.Close()
		core.Close()
		return nil
	}
	c.localCore = core
	c.localLn = ln
	c.localHTTP = httpSrv
	c.localListen = ln.Addr().String()
	c.localErr = ""
	c.localSubCancel = subCancel
	// Read-only startup firewall inspection (never pops surprise UAC on boot autostart).
	c.refreshFirewallStateLocked(ln.Addr().String())
	c.mu.Unlock()

	go c.forwardLocalHubEvents(epoch, evCh)

	core.StartWorkers()
	core.StartLANDiscovery(ln.Addr())
	go func() {
		_ = httpSrv.Serve(ln)
	}()
	return nil
}

func (c *Controller) forwardLocalHubEvents(epoch uint64, ch <-chan hub.Event) {
	seenIDs := make(map[string]struct{})
	for ev := range ch {
		if c.currentTargetEpoch() != epoch {
			continue
		}
		switch ev.Type {
		case "account.status":
			c.recomputeTrayStatus()
		case "otp.new":
			if entry, ok := ev.Data.(otp.Entry); ok && entry.ID != "" {
				_, alreadySeen := seenIDs[entry.ID]
				seenIDs[entry.ID] = struct{}{}
				if len(seenIDs) > 256 {
					seenIDs = map[string]struct{}{entry.ID: {}}
				}
				c.recomputeTrayStatus()
				cp := entry
				c.emitOTPEvent(OTPEvent{
					Epoch:    epoch,
					Kind:     OTPEventNew,
					ID:       entry.ID,
					Entry:    &cp,
					IsUpdate: alreadySeen,
				})
			}
		case "otp.used":
			if m, ok := ev.Data.(map[string]any); ok {
				if id, _ := m["id"].(string); id != "" {
					c.recomputeTrayStatus()
					c.emitOTPEvent(OTPEvent{Epoch: epoch, Kind: OTPEventUsed, ID: id})
				}
			}
		case "otp.deleted":
			if m, ok := ev.Data.(map[string]any); ok {
				if id, _ := m["id"].(string); id != "" {
					c.recomputeTrayStatus()
					c.emitOTPEvent(OTPEvent{Epoch: epoch, Kind: OTPEventDeleted, ID: id})
				}
			}
		case "otp.cleared":
			seenIDs = make(map[string]struct{})
			c.recomputeTrayStatus()
			c.emitOTPEvent(OTPEvent{Epoch: epoch, Kind: OTPEventCleared})
		}
	}
}

func (c *Controller) stopLocalLocked() {
	c.mu.Lock()
	core := c.localCore
	ln := c.localLn
	httpSrv := c.localHTTP
	subCancel := c.localSubCancel
	c.localCore = nil
	c.localLn = nil
	c.localHTTP = nil
	c.localListen = ""
	c.localSubCancel = nil
	c.firewallState = FirewallNotNeeded
	c.firewallErr = ""
	c.mu.Unlock()

	if subCancel != nil {
		subCancel()
	}

	if ln != nil {
		_ = ln.Close()
	}
	if core != nil {
		core.Close()
	}
	if httpSrv != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		_ = httpSrv.Shutdown(ctx)
		cancel()
	}
}

func portFromListenAddr(addr string) int {
	_, p, err := net.SplitHostPort(strings.TrimSpace(addr))
	if err != nil {
		return 0
	}
	n, err := strconv.Atoi(p)
	if err != nil || n < 0 || n > 65535 {
		return 0
	}
	return n
}

func checkPortFreeForFreshBind(addr string) error {
	trimmed := strings.TrimSpace(addr)
	port := portFromListenAddr(trimmed)
	if port <= 0 {
		return nil
	}
	host, _, err := net.SplitHostPort(trimmed)
	if err != nil {
		return err
	}
	cleanHost := strings.ToLower(strings.Trim(host, "[]"))
	ip := net.ParseIP(cleanHost)
	coversIPv4Loopback := cleanHost == "" || cleanHost == "localhost" ||
		(ip != nil && (ip.IsUnspecified() || (ip.IsLoopback() && ip.To4() != nil)))
	if coversIPv4Loopback {
		if err := probeExclusiveTCP("tcp4", fmt.Sprintf("127.0.0.1:%d", port)); err != nil {
			return err
		}
	}
	if cleanHost != "127.0.0.1" {
		if err := probeExclusiveTCP("tcp", trimmed); err != nil {
			return err
		}
	}
	return nil
}

// prepareLocalListenerRebind implements two-phase listener hot-rebind:
//   - Phase 1 (Prepare): pre-binds the target TCP port WITHOUT serving HTTP yet (so new sockets never serve
//     under stale auth settings, and occupied ports fail before config or existing firewall rules are touched!).
//   - Phase 2 (Commit): called AFTER ServerConfig & auth epoch commit; swaps listeners, starts HTTP & UDP discovery,
//     and THEN runs one-time firewall elevation for the newly committed LAN port outside lifecycle locks.
//   - Phase 2b (Rollback): called if disk persistence fails; closes the staged listener and restores the prior binding.
func (c *Controller) prepareLocalListenerRebind(core *api.Server, prevAddr, nextAddr string) (*api.PreparedListenChange, error) {
	c.modeMu.Lock()

	c.mu.Lock()
	if c.closed || c.localCore != core {
		c.mu.Unlock()
		c.modeMu.Unlock()
		return nil, errors.New("桌面端运行模式已切换, 请刷新后重试")
	}
	oldLn := c.localLn
	oldHTTP := c.localHTTP
	oldBoundAddr := c.localListen
	c.mu.Unlock()

	oldPort := portFromListenAddr(oldBoundAddr)
	newPort := portFromListenAddr(nextAddr)
	samePort := oldLn != nil && oldPort > 0 && newPort == oldPort

	markUnbound := func(errMsg string) {
		c.mu.Lock()
		c.localLn = nil
		c.localHTTP = nil
		c.localListen = ""
		c.localErr = errMsg
		c.firewallState = FirewallNotNeeded
		c.mu.Unlock()
		core.SetListenUnbound()
	}

	restoreOld := func(restoreTarget string) (string, error) {
		if strings.TrimSpace(restoreTarget) == "" {
			markUnbound("本地监听未绑定")
			return "", nil
		}
		recLn, recErr := net.Listen("tcp", restoreTarget)
		if recErr != nil {
			errMsg := fmt.Sprintf("恢复原监听 %s 失败 (%s)", restoreTarget, friendlyNetErr(recErr))
			markUnbound(errMsg)
			return "", errors.New(errMsg)
		}
		recHTTP := newCoreHTTPServer(core)
		boundStr := recLn.Addr().String()
		c.mu.Lock()
		c.localLn = recLn
		c.localHTTP = recHTTP
		c.localListen = boundStr
		c.localErr = ""
		c.refreshFirewallStateLocked(boundStr)
		c.mu.Unlock()

		core.SetEffectiveListenAddr(boundStr)
		core.StartLANDiscovery(recLn.Addr())
		go func() {
			_ = recHTTP.Serve(recLn)
		}()
		return boundStr, nil
	}

	var stagedLn net.Listener
	if samePort {
		// Release old listening socket so same-port wildcard/loopback transition can bind immediately.
		// Accepted HTTP connections drain asynchronously; newLn does NOT serve HTTP until Commit()!
		_ = oldLn.Close()
		shutdownHTTPAsync(oldHTTP)

		ln, err := net.Listen("tcp", nextAddr)
		if err != nil {
			recTarget := oldBoundAddr
			if recTarget == "" {
				recTarget = prevAddr
			}
			recBound, recErr := restoreOld(recTarget)
			c.modeMu.Unlock()
			if recErr == nil && recBound != "" {
				return nil, fmt.Errorf("切换监听地址 %s 失败 (已恢复原监听 %s): %s", nextAddr, recBound, friendlyNetErr(err))
			}
			return nil, fmt.Errorf("监听地址 %s 绑定失败且原端口已被占用, 请更换其他端口 (%s)", nextAddr, friendlyNetErr(err))
		}
		stagedLn = ln
	} else {
		// Different port (or previously unbound): verify exclusive port availability and pre-bind stagedLn FIRST
		// while keeping oldLn & existing firewall rules untouched!
		if err := checkPortFreeForFreshBind(nextAddr); err != nil {
			c.modeMu.Unlock()
			return nil, fmt.Errorf("监听地址 %s 绑定失败 (%s)", nextAddr, friendlyNetErr(err))
		}
		ln, err := net.Listen("tcp", nextAddr)
		if err != nil {
			c.modeMu.Unlock()
			return nil, fmt.Errorf("监听地址 %s 绑定失败 (%s)", nextAddr, friendlyNetErr(err))
		}
		stagedLn = ln
	}

	boundStr := stagedLn.Addr().String()
	c.modeMu.Unlock()

	return &api.PreparedListenChange{
		ActualBoundAddr: boundStr,
		Commit: func() {
			c.modeMu.Lock()
			c.mu.Lock()
			if c.closed || c.localCore != core {
				c.mu.Unlock()
				c.modeMu.Unlock()
				_ = stagedLn.Close()
				return
			}
			if !samePort {
				if oldLn != nil {
					_ = oldLn.Close()
				}
				shutdownHTTPAsync(oldHTTP)
			}
			newHTTP := newCoreHTTPServer(core)
			c.localLn = stagedLn
			c.localHTTP = newHTTP
			c.localListen = boundStr
			c.localErr = ""
			c.refreshFirewallStateLocked(boundStr)
			alreadyDeclined := c.uacDeclined
			fwSnapshot := c.firewallState
			c.mu.Unlock()

			core.SetEffectiveListenAddr(boundStr)
			core.StartLANDiscovery(stagedLn.Addr())
			go func() {
				_ = newHTTP.Serve(stagedLn)
			}()
			c.modeMu.Unlock()

			// Post-commit Windows Firewall update (runs OUTSIDE modeMu/mu AFTER port bind & config commit succeeded,
			// guaranteeing a failed port change never deletes the previous working port's firewall rule!).
			if lanPort, isLAN := discovery.IsLANBoundAddrString(boundStr); isLAN && lanPort > 0 &&
				fwSnapshot == FirewallMissing && !alreadyDeclined && !c.opts.SkipFirewallPrompt {
				newSt, fwErr := c.opts.ElevateFirewall(lanPort)
				c.mu.Lock()
				if c.localCore == core && !c.closed {
					if newSt == FirewallDeclined {
						c.uacDeclined = true
					} else if newSt == FirewallOK {
						c.uacDeclined = false
					}
					c.firewallState = newSt
					if fwErr != nil {
						c.firewallErr = fwErr.Error()
					} else {
						c.firewallErr = ""
					}
				}
				c.mu.Unlock()
			}
		},
		Rollback: func() error {
			c.modeMu.Lock()
			defer c.modeMu.Unlock()

			_ = stagedLn.Close()
			c.mu.Lock()
			if c.closed || c.localCore != core {
				c.mu.Unlock()
				return nil
			}
			c.mu.Unlock()

			if !samePort {
				// oldLn was never closed in cross-port mode!
				return nil
			}
			_, recErr := restoreOld(oldBoundAddr)
			return recErr
		},
	}, nil
}

func (c *Controller) bridgeHandler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /_desktop/bootstrap", c.handleBootstrap)
	mux.HandleFunc("PUT /_desktop/prefs", c.handleUpdatePrefs)
	mux.HandleFunc("POST /_desktop/open-url", c.handleOpenURL)
	mux.HandleFunc("POST /_desktop/discover", c.handleDiscoverLAN)
	mux.HandleFunc("POST /_desktop/ensure-firewall", c.handleEnsureFirewall)
	mux.HandleFunc("POST /_desktop/window/minimize", c.handleWindowMinimize)
	mux.HandleFunc("POST /_desktop/window/toggle-maximize", c.handleWindowToggleMaximize)
	mux.HandleFunc("POST /_desktop/window/close", c.handleWindowClose)
	mux.HandleFunc("POST /_desktop/notify/test", c.handleTestNotify)
	mux.HandleFunc("POST /_desktop/clipboard/copy", c.handleCopySecret)
	mux.HandleFunc("/api/", c.handleProxyOrLocal)
	mux.HandleFunc("/ws", c.handleWSProxyOrLocal)
	mux.Handle("/", c.staticUIHandler())
	return mux
}

func (c *Controller) handleCopySecret(w http.ResponseWriter, r *http.Request) {
	if !verifyDirectLoopbackBridgeCaller(r) {
		writeBridgeErr(w, http.StatusForbidden, "desktop clipboard bridge requires direct loopback access")
		return
	}
	var body struct {
		Text string `json:"text"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 16*1024)).Decode(&body); err != nil {
		writeBridgeErr(w, http.StatusBadRequest, "invalid JSON")
		return
	}
	if body.Text == "" {
		writeBridgeErr(w, http.StatusBadRequest, "剪贴板内容不能为空")
		return
	}
	c.mu.Lock()
	fn := c.copySecret
	c.mu.Unlock()
	if fn == nil {
		writeBridgeErr(w, http.StatusServiceUnavailable, "桌面剪贴板通道未就绪")
		return
	}
	if err := fn(body.Text); err != nil {
		writeBridgeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(map[string]any{"ok": true})
}

func (c *Controller) handleWindowMinimize(w http.ResponseWriter, r *http.Request) {
	if !verifyDirectLoopbackBridgeCaller(r) {
		writeBridgeErr(w, http.StatusForbidden, "window controls require direct loopback access")
		return
	}
	c.mu.Lock()
	fn := c.winCtrl.Minimize
	c.mu.Unlock()
	if fn == nil {
		writeBridgeErr(w, http.StatusNotImplemented, "window controls unavailable")
		return
	}
	fn()
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(map[string]any{"ok": true})
}

func (c *Controller) handleWindowToggleMaximize(w http.ResponseWriter, r *http.Request) {
	if !verifyDirectLoopbackBridgeCaller(r) {
		writeBridgeErr(w, http.StatusForbidden, "window controls require direct loopback access")
		return
	}
	c.mu.Lock()
	fn := c.winCtrl.ToggleMaximize
	c.mu.Unlock()
	if fn == nil {
		writeBridgeErr(w, http.StatusNotImplemented, "window controls unavailable")
		return
	}
	maximized := fn()
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(map[string]any{"maximized": maximized})
}

func (c *Controller) handleWindowClose(w http.ResponseWriter, r *http.Request) {
	if !verifyDirectLoopbackBridgeCaller(r) {
		writeBridgeErr(w, http.StatusForbidden, "window controls require direct loopback access")
		return
	}
	c.mu.Lock()
	fn := c.winCtrl.Close
	c.mu.Unlock()
	if fn == nil {
		writeBridgeErr(w, http.StatusNotImplemented, "window controls unavailable")
		return
	}
	fn()
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(map[string]any{"ok": true})
}

func (c *Controller) handleTestNotify(w http.ResponseWriter, r *http.Request) {
	if !verifyDirectLoopbackBridgeCaller(r) || !c.verifyBridgeSameOrigin(r) {
		writeBridgeErr(w, http.StatusForbidden, "test notification requires direct same-origin desktop access")
		return
	}
	var override *TestNotifyPreviewPrefs
	if r.Body != nil {
		var parsed TestNotifyPreviewPrefs
		if err := json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&parsed); err == nil {
			override = &parsed
		}
	}
	c.mu.Lock()
	fn := c.onTestNotify
	c.mu.Unlock()
	if fn == nil {
		writeBridgeErr(w, http.StatusNotImplemented, "桌面通知服务未就绪")
		return
	}
	if err := fn(override); err != nil {
		writeBridgeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(map[string]any{"ok": true})
}

func (c *Controller) verifyBridgeSameOrigin(r *http.Request) bool {
	origin := strings.TrimSpace(r.Header.Get("Origin"))
	if origin == "" {
		return true
	}
	return strings.EqualFold(canonicalURLOrigin(origin), canonicalURLOrigin(c.bridgeBaseURL))
}

func verifyDirectLoopbackBridgeCaller(r *http.Request) bool {
	if r.Header.Get("X-Forwarded-For") != "" || r.Header.Get("Forwarded") != "" {
		return false
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = r.RemoteAddr
	}
	ip := net.ParseIP(strings.Trim(host, "[]"))
	return ip != nil && ip.IsLoopback()
}

func (c *Controller) handleEnsureFirewall(w http.ResponseWriter, r *http.Request) {
	if !verifyDirectLoopbackBridgeCaller(r) {
		writeBridgeErr(w, http.StatusForbidden, "firewall configuration requires direct loopback access")
		return
	}
	prefs := c.prefsStore.Get()
	if prefs.Mode != "local" {
		writeBridgeErr(w, http.StatusBadRequest, "仅本机运行模式需要配置本机防火墙")
		return
	}

	c.mu.Lock()
	boundAddr := c.localListen
	c.mu.Unlock()

	port, isLAN := discovery.IsLANBoundAddrString(boundAddr)
	if !isLAN || port <= 0 {
		writeBridgeErr(w, http.StatusBadRequest, "当前未开启局域网监听, 无需放行防火墙")
		return
	}

	st, err := c.opts.ElevateFirewall(port)
	c.mu.Lock()
	if st == FirewallDeclined {
		c.uacDeclined = true
	} else if st == FirewallOK {
		c.uacDeclined = false
	}
	c.firewallState = st
	if err != nil {
		c.firewallErr = err.Error()
	} else {
		c.firewallErr = ""
	}
	c.mu.Unlock()

	if err != nil {
		writeBridgeErr(w, http.StatusBadRequest, err.Error())
		return
	}
	c.handleBootstrap(w, r)
}

func (c *Controller) handleDiscoverLAN(w http.ResponseWriter, r *http.Request) {
	if !verifyDirectLoopbackBridgeCaller(r) {
		writeBridgeErr(w, http.StatusForbidden, "LAN discovery requires direct loopback access")
		return
	}

	var scanReq struct {
		IncludeSubnetFallback bool `json:"includeSubnetFallback"`
	}
	if r.Body != nil {
		_ = json.NewDecoder(io.LimitReader(r.Body, 1024)).Decode(&scanReq)
	}

	items, err := c.lanScanner.ScanWithFallback(r.Context(), scanReq.IncludeSubnetFallback)
	if err != nil {
		writeBridgeErr(w, http.StatusInternalServerError, "扫描局域网失败: "+err.Error())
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
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"items": items,
		"via":   via,
	})
}

func canonicalURLOrigin(raw string) string {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || u.Scheme == "" || u.Host == "" {
		return ""
	}
	return strings.ToLower(u.Scheme + "://" + u.Host)
}

func validateDesktopRemoteURL(raw string) error {
	parsed, err := url.Parse(raw)
	if err != nil || (parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.Host == "" {
		return errors.New("远程地址格式无效 (需要 http:// 或 https://)")
	}
	if parsed.User != nil {
		return errors.New("远程地址不得包含明文账号密码")
	}
	if parsed.Scheme == "http" {
		h := strings.ToLower(strings.Trim(parsed.Hostname(), "[]"))
		if h == "localhost" {
			return nil
		}
		ip := net.ParseIP(h)
		if ip == nil || (!ip.IsLoopback() && !netutil.IsPrivateRFC1918(ip) && !netutil.IsCGNAT(ip) && !netutil.IsIPv6ULA(ip)) {
			return errors.New("公网远程主机必须使用 https:// 加密连接 (仅本机、局域网或 Tailscale 组网私网 IP 允许 http://)")
		}
	}
	return nil
}

func (c *Controller) handleOpenURL(w http.ResponseWriter, r *http.Request) {
	var body struct {
		URL string `json:"url"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&body); err != nil {
		writeBridgeErr(w, http.StatusBadRequest, "invalid JSON")
		return
	}
	u, err := url.Parse(strings.TrimSpace(body.URL))
	if err != nil || u.Scheme != "https" || u.Host == "" {
		writeBridgeErr(w, http.StatusBadRequest, "only https URLs are allowed")
		return
	}
	c.mu.Lock()
	opener := c.openURL
	c.mu.Unlock()
	if opener == nil {
		writeBridgeErr(w, http.StatusNotImplemented, "browser opener unavailable")
		return
	}
	if err := opener(u.String()); err != nil {
		writeBridgeErr(w, http.StatusInternalServerError, err.Error())
		return
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(map[string]any{"opened": true})
}

func (c *Controller) handleBootstrap(w http.ResponseWriter, r *http.Request) {
	prefs := c.prefsStore.Get()
	prefs.AutoStart = GetAutoStart()
	c.mu.Lock()
	if prefs.Mode == "local" && c.localListen != "" {
		c.refreshFirewallStateLocked(c.localListen)
	}
	localListen := c.localListen
	localErr := c.localErr
	fwState := c.firewallState
	fwErr := c.firewallErr
	nativeOK := c.nativeNotifyOK
	nativeErr := c.nativeNotifyErr
	winCtrl := c.winCtrl
	c.mu.Unlock()

	winTitle := strings.TrimSpace(winCtrl.Title)
	if winTitle == "" {
		winTitle = "Fy1OTP"
	}
	winMaximized := false
	if winCtrl.IsMaximized != nil {
		winMaximized = winCtrl.IsMaximized()
	}
	customTitleBar := SupportsCustomTitleBar(runtime.GOOS) &&
		winCtrl.Minimize != nil && winCtrl.ToggleMaximize != nil && winCtrl.Close != nil
	customToastSupported := SupportsCustomToast(runtime.GOOS)
	pubPrefs := prefs.Public()
	if !customToastSupported && pubPrefs.NotifyMode == config.NotifyModeCustom {
		pubPrefs.NotifyMode = config.NotifyModeNative
	}

	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"isDesktop":             true,
		"platform":              runtime.GOOS,
		"version":               api.AppVersion,
		"prefs":                 pubPrefs,
		"localListen":           localListen,
		"localError":            localErr,
		"firewallStatus":        fwState,
		"firewallError":         fwErr,
		"nativeNotifyAvailable": nativeOK,
		"nativeNotifyError":     nativeErr,
		"customTitleBar":        customTitleBar,
		"customToastSupported":  customToastSupported,
		"windowTitle":           winTitle,
		"windowMaximized":       winMaximized,
	})
}

func (c *Controller) handleUpdatePrefs(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Mode                   *string `json:"mode"`
		RemoteURL              *string `json:"remoteUrl"`
		NewRemoteToken         *string `json:"newRemoteToken"`
		ClearRemoteToken       bool    `json:"clearRemoteToken"`
		StartHidden            *bool   `json:"startHidden"`
		AutoStart              *bool   `json:"autoStart"`
		NotifyMode             *string `json:"notifyMode"`
		NotifyTrigger          *string `json:"notifyTrigger"`
		NotifyDurationSec      *int    `json:"notifyDurationSec"`
		NotifySound            *bool   `json:"notifySound"`
		NotifyHideCodeInNative *bool   `json:"notifyHideCodeInNative"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 64*1024)).Decode(&body); err != nil {
		writeBridgeErr(w, http.StatusBadRequest, "invalid JSON")
		return
	}

	c.modeMu.Lock()
	defer c.modeMu.Unlock()

	prev := c.prefsStore.Get()
	updated, err := c.prefsStore.Update(func(p *config.DesktopPrefs) error {
		if body.Mode != nil {
			m := strings.TrimSpace(*body.Mode)
			if m != "local" && m != "remote" {
				return errors.New("模式只能为 local 或 remote")
			}
			p.Mode = m
		}
		prevOrigin := canonicalURLOrigin(p.RemoteURL)
		originChanged := false
		if body.RemoteURL != nil {
			u := strings.TrimRight(strings.TrimSpace(*body.RemoteURL), "/")
			if u != "" {
				if err := validateDesktopRemoteURL(u); err != nil {
					return err
				}
			}
			nextOrigin := canonicalURLOrigin(u)
			originChanged = prevOrigin != nextOrigin
			p.RemoteURL = u
		}
		if body.ClearRemoteToken || originChanged {
			// Security invariant: never carry old remote server's secret over to a different origin.
			p.RemoteToken = ""
		}
		if body.NewRemoteToken != nil && strings.TrimSpace(*body.NewRemoteToken) != "" {
			p.RemoteToken = strings.TrimSpace(*body.NewRemoteToken)
		}
		if body.StartHidden != nil {
			p.StartHidden = *body.StartHidden
		}
		if body.AutoStart != nil {
			p.AutoStart = *body.AutoStart
		}
		if body.NotifyMode != nil {
			m := strings.ToLower(strings.TrimSpace(*body.NotifyMode))
			if m != config.NotifyModeCustom && m != config.NotifyModeNative && m != config.NotifyModeOff {
				return errors.New("提醒方式无效，请重新选择")
			}
			if m == config.NotifyModeCustom && !SupportsCustomToast(runtime.GOOS) {
				return errors.New("当前系统暂不支持独立悬浮通知，请使用系统原生通知")
			}
			p.NotifyMode = m
		}
		if body.NotifyTrigger != nil {
			tr := strings.ToLower(strings.TrimSpace(*body.NotifyTrigger))
			if tr != config.NotifyTriggerWhenNoOTPInput && tr != config.NotifyTriggerAlways {
				return errors.New("触发时机无效")
			}
			p.NotifyTrigger = tr
		}
		if body.NotifyDurationSec != nil {
			sec := *body.NotifyDurationSec
			if sec != 0 && (sec < config.MinNotifyDurationSec || sec > config.MaxNotifyDurationSec) {
				return fmt.Errorf("停留时长需在 %d~%d 秒之间，或设为 0 (手动关闭)", config.MinNotifyDurationSec, config.MaxNotifyDurationSec)
			}
			p.NotifyDurationSec = sec
		}
		if body.NotifySound != nil {
			p.NotifySound = *body.NotifySound
		}
		if body.NotifyHideCodeInNative != nil {
			p.NotifyHideCodeInNative = *body.NotifyHideCodeInNative
		}
		return nil
	})
	if err != nil {
		writeBridgeErr(w, http.StatusBadRequest, err.Error())
		return
	}

	if body.AutoStart != nil {
		if err := SetAutoStart(*body.AutoStart); err != nil {
			actual := GetAutoStart()
			_, _ = c.prefsStore.Update(func(p *config.DesktopPrefs) error {
				p.AutoStart = actual
				return nil
			})
			writeBridgeErr(w, http.StatusBadRequest, fmt.Sprintf("设置开机自启失败: %v", err))
			return
		}
	}

	c.mu.Lock()
	localRunning := c.localCore != nil
	c.mu.Unlock()

	targetChanged := updated.Mode != prev.Mode ||
		updated.RemoteURL != prev.RemoteURL ||
		updated.RemoteToken != prev.RemoteToken
	needsLocalStart := updated.Mode == "local" && !localRunning
	needsLocalStop := updated.Mode == "remote" && localRunning

	if targetChanged || needsLocalStart || needsLocalStop {
		if err := c.applyCurrentModeLocked(); err != nil {
			c.mu.Lock()
			c.localErr = err.Error()
			c.mu.Unlock()
			writeBridgeErr(w, http.StatusInternalServerError, err.Error())
			return
		}
	}

	c.handleBootstrap(w, r)
}

func (c *Controller) handleProxyOrLocal(w http.ResponseWriter, r *http.Request) {
	prefs := c.prefsStore.Get()
	if prefs.Mode == "local" {
		c.mu.Lock()
		core := c.localCore
		localErr := c.localErr
		c.mu.Unlock()
		if core == nil {
			msg := "本地服务未运行"
			if strings.TrimSpace(localErr) != "" {
				msg += ": " + localErr
			}
			writeBridgeErr(w, http.StatusServiceUnavailable, msg)
			return
		}
		// Forward directly to embedded core handler, preserving exact bridge loopback Host:Port
		// so OAuth PKCE loopback callbacks hit the actual running desktop bridge port.
		r2 := r.Clone(r.Context())
		r2.Host = c.bridgeLn.Addr().String()
		r2.Header.Del("Origin")
		core.Handler().ServeHTTP(w, r2)
		return
	}

	// Remote mode: strict reverse proxy with server-side Bearer token injection, direct LAN proxy-bypass
	// transport, and zero redirect following; never falls back to local.
	if prefs.RemoteURL == "" {
		writeBridgeErr(w, http.StatusBadGateway, "远程模式尚未配置服务器地址")
		return
	}
	target, err := url.Parse(prefs.RemoteURL)
	if err != nil {
		writeBridgeErr(w, http.StatusBadGateway, "远程服务器地址无效")
		return
	}

	proxy := httputil.NewSingleHostReverseProxy(target)
	proxy.Transport = c.remoteTransportFor(prefs.RemoteURL)
	origDir := proxy.Director
	proxy.Director = func(req *http.Request) {
		origDir(req)
		req.Host = target.Host
		req.Header.Del("Origin")
		if prefs.RemoteToken != "" {
			req.Header.Set("Authorization", "Bearer "+prefs.RemoteToken)
		}
	}
	proxy.ModifyResponse = func(resp *http.Response) error {
		if resp.StatusCode >= 300 && resp.StatusCode <= 399 {
			_ = resp.Body.Close()
			return errors.New("远程服务器返回重定向响应, 已阻断凭据跳转")
		}
		return nil
	}
	proxy.ErrorHandler = func(rw http.ResponseWriter, req *http.Request, proxyErr error) {
		writeBridgeErr(rw, http.StatusBadGateway, fmt.Sprintf("无法连接到远程服务器 %s (%s)", prefs.RemoteURL, friendlyNetErr(proxyErr)))
	}
	proxy.ServeHTTP(w, r)
}

func (c *Controller) handleWSProxyOrLocal(w http.ResponseWriter, r *http.Request) {
	epoch := c.currentTargetEpoch()
	prefs := c.prefsStore.Get()
	if prefs.Mode == "local" {
		c.mu.Lock()
		core := c.localCore
		c.mu.Unlock()
		if core == nil {
			writeBridgeErr(w, http.StatusServiceUnavailable, "本地服务未运行")
			return
		}
		r2 := r.Clone(r.Context())
		r2.Host = "127.0.0.1"
		r2.Header.Del("Origin")
		core.Handler().ServeHTTP(w, r2)
		return
	}

	if prefs.RemoteURL == "" {
		writeBridgeErr(w, http.StatusBadGateway, "远程模式尚未配置服务器地址")
		return
	}
	remoteWSURL, target, err := buildRemoteWSURL(prefs.RemoteURL)
	if err != nil {
		writeBridgeErr(w, http.StatusBadGateway, err.Error())
		return
	}
	hdr := http.Header{}
	if prefs.RemoteToken != "" {
		hdr.Set("Authorization", "Bearer "+prefs.RemoteToken)
	}
	if cookie := r.Header.Get("Cookie"); cookie != "" {
		hdr.Set("Cookie", cookie)
	}

	wsDialer := websocket.Dialer{
		HandshakeTimeout: 10 * time.Second,
		Proxy:            nil,
		NetDialContext: func(dCtx context.Context, network, addr string) (net.Conn, error) {
			if netutil.IsLocalOrPrivateHost(target.Host) {
				d := &net.Dialer{Timeout: 10 * time.Second, KeepAlive: 30 * time.Second}
				return d.DialContext(dCtx, network, addr)
			}
			return netutil.DialUpstreamTCP(dCtx, addr, "", target.Scheme == "https")
		},
	}

	upstream, _, err := wsDialer.DialContext(r.Context(), remoteWSURL, hdr)
	if err != nil {
		writeBridgeErr(w, http.StatusBadGateway, fmt.Sprintf("远程 WebSocket 连接失败: %v", err))
		return
	}
	defer upstream.Close()
	if !c.registerProxyWS(upstream, epoch) {
		return
	}
	defer c.unregisterProxyWS(upstream)

	upgrader := websocket.Upgrader{
		CheckOrigin: func(req *http.Request) bool { return true },
	}
	downstream, err := upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	defer downstream.Close()
	if !c.registerProxyWS(downstream, epoch) {
		return
	}
	defer c.unregisterProxyWS(downstream)

	// Bidirectional WebSocket pump
	done := make(chan struct{}, 2)
	go func() {
		defer func() { done <- struct{}{} }()
		for {
			mt, msg, err := upstream.ReadMessage()
			if err != nil {
				return
			}
			if err := downstream.WriteMessage(mt, msg); err != nil {
				return
			}
		}
	}()
	go func() {
		defer func() { done <- struct{}{} }()
		for {
			mt, msg, err := downstream.ReadMessage()
			if err != nil {
				return
			}
			if err := upstream.WriteMessage(mt, msg); err != nil {
				return
			}
		}
	}()
	<-done
}

func (c *Controller) staticUIHandler() http.Handler {
	if c.webFS == nil {
		return http.NotFoundHandler()
	}
	fileServer := http.FileServer(http.FS(c.webFS))
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		p := strings.TrimPrefix(r.URL.Path, "/")
		if p == "" {
			p = "index.html"
		}
		if f, err := c.webFS.Open(p); err == nil {
			_ = f.Close()
			fileServer.ServeHTTP(w, r)
			return
		}
		if idx, err := fs.ReadFile(c.webFS, "index.html"); err == nil {
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = w.Write(idx)
			return
		}
		http.NotFound(w, r)
	})
}

func friendlyNetErr(err error) string {
	if err == nil {
		return "未知网络错误"
	}
	s := err.Error()
	low := strings.ToLower(s)
	switch {
	case strings.Contains(low, "only one usage of each socket address") || strings.Contains(low, "address already in use"):
		return "端口已被其他程序占用"
	case strings.Contains(low, "actively refused") || strings.Contains(low, "connection refused"):
		return "目标主机拒绝连接, 请确认服务已启动且监听局域网"
	case strings.Contains(low, "i/o timeout") || strings.Contains(low, "deadline exceeded") || strings.Contains(low, "timed out"):
		return "连接超时, 请检查网络或防火墙设置"
	case strings.Contains(low, "no such host"):
		return "域名或主机名无法解析"
	case strings.Contains(low, "network is unreachable") || strings.Contains(low, "no route to host"):
		return "目标网络不可达"
	default:
		return s
	}
}

func writeBridgeErr(w http.ResponseWriter, code int, msg string) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(map[string]any{"error": msg})
}
