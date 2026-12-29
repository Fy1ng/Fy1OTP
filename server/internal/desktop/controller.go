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
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"

	"github.com/fy1ng/fy1otp/internal/api"
	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/discovery"
	"github.com/fy1ng/fy1otp/internal/netutil"
	"github.com/fy1ng/fy1otp/internal/otp"
)

// ControllerOptions allows deterministic testing of firewall & lifecycle hooks without OS prompts.
type ControllerOptions struct {
	SkipFirewallPrompt          bool
	AutoPromptFirewallOnStartup bool // true ONLY on primary interactive GUI launch (not --start-hidden or unit tests)
	InspectFirewall             func(tcpPort int) FirewallStatus
	ElevateFirewall             func(tcpPort int) (FirewallStatus, error)
}

// WindowControls exposes host desktop window actions (frameless custom titlebar) to the loopback bridge.
type WindowControls struct {
	Title          string
	Minimize       func()
	ToggleMaximize func() bool
	IsMaximized    func() bool
	Close          func()
}

// Controller coordinates desktop Local vs Remote mode lifecycle and serves the
// loopback-only UI bridge so WebView JS never sees raw remoteToken or hits CORS issues.
type Controller struct {
	dataDir    string
	webFS      fs.FS
	prefsStore *config.DesktopPrefsStore
	lanScanner *discovery.CoalescedScanner
	onNewOTP   func(otp.Entry)
	openURL    func(string) error
	winCtrl    WindowControls
	opts       ControllerOptions

	modeMu        sync.Mutex // serializes mode/target transitions, start/stop, and listener hot-rebind commits
	mu            sync.Mutex
	localCore     *api.Server
	localLn       net.Listener
	localHTTP     *http.Server
	localListen   string
	localErr      string
	firewallState FirewallStatus
	firewallErr   string
	uacDeclined   bool
	remoteTr      *http.Transport
	remoteTrFor   string
	bridgeLn      net.Listener
	bridgeHTTP    *http.Server
	bridgeBaseURL string
	proxyConns    map[*websocket.Conn]struct{}
	targetEpoch   uint64
	closed        bool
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
		dataDir:       dataDir,
		webFS:         webFS,
		prefsStore:    prefsStore,
		lanScanner:    discovery.NewCoalescedScanner(discovery.ScanOptions{}),
		onNewOTP:      onNewOTP,
		opts:          opts,
		firewallState: FirewallNotNeeded,
		proxyConns:    make(map[*websocket.Conn]struct{}),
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
	return c, nil
}

// SetOpenURLHandler registers the native desktop browser opener (e.g. Wails app.Browser.OpenURL).
func (c *Controller) SetOpenURLHandler(fn func(string) error) {
	c.mu.Lock()
	c.openURL = fn
	c.mu.Unlock()
}

// SetWindowControls registers host desktop window actions for the custom frameless titlebar.
func (c *Controller) SetWindowControls(wc WindowControls) {
	c.mu.Lock()
	c.winCtrl = wc
	c.mu.Unlock()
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

// Close shuts down local core/server (if running), proxied WS connections, and the loopback bridge cleanly.
// Releases modeMu BEFORE awaiting bridgeHTTP.Shutdown so an in-flight settings handler waiting on modeMu
// can never deadlock with Close().
func (c *Controller) Close() {
	c.modeMu.Lock()
	c.mu.Lock()
	c.closed = true
	oldRemoteTr := c.remoteTr
	c.remoteTr = nil
	c.remoteTrFor = ""
	c.mu.Unlock()

	if oldRemoteTr != nil {
		oldRemoteTr.CloseIdleConnections()
	}
	c.closeAllProxyWS()
	c.stopLocalLocked()
	c.modeMu.Unlock()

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
	c.closeAllProxyWS()
	if prefs.Mode == "remote" {
		c.stopLocalLocked()
		c.mu.Lock()
		c.localErr = ""
		c.firewallState = FirewallNotNeeded
		c.firewallErr = ""
		c.mu.Unlock()
		return nil
	}
	return c.startLocalLocked()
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

func (c *Controller) startLocalLocked() error {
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

	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		_ = ln.Close()
		core.Close()
		return nil
	}
	c.localCore = core
	c.localLn = ln
	c.localHTTP = httpSrv
	c.localListen = ln.Addr().String()
	c.localErr = ""
	// Read-only startup firewall inspection (never pops surprise UAC on boot autostart).
	c.refreshFirewallStateLocked(ln.Addr().String())
	c.mu.Unlock()

	core.StartWorkers()
	core.StartLANDiscovery(ln.Addr())
	go func() {
		_ = httpSrv.Serve(ln)
	}()
	return nil
}

func (c *Controller) stopLocalLocked() {
	c.mu.Lock()
	core := c.localCore
	ln := c.localLn
	httpSrv := c.localHTTP
	c.localCore = nil
	c.localLn = nil
	c.localHTTP = nil
	c.localListen = ""
	c.firewallState = FirewallNotNeeded
	c.firewallErr = ""
	c.mu.Unlock()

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
	mux.HandleFunc("/api/", c.handleProxyOrLocal)
	mux.HandleFunc("/ws", c.handleWSProxyOrLocal)
	mux.Handle("/", c.staticUIHandler())
	return mux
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
	customTitleBar := winCtrl.Minimize != nil && winCtrl.ToggleMaximize != nil && winCtrl.Close != nil

	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"isDesktop":       true,
		"version":         api.AppVersion,
		"prefs":           prefs.Public(),
		"localListen":     localListen,
		"localError":      localErr,
		"firewallStatus":  fwState,
		"firewallError":   fwErr,
		"customTitleBar":  customTitleBar,
		"windowTitle":     winTitle,
		"windowMaximized": winMaximized,
	})
}

func (c *Controller) handleUpdatePrefs(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Mode             *string `json:"mode"`
		RemoteURL        *string `json:"remoteUrl"`
		NewRemoteToken   *string `json:"newRemoteToken"`
		ClearRemoteToken bool    `json:"clearRemoteToken"`
		StartHidden      *bool   `json:"startHidden"`
		AutoStart        *bool   `json:"autoStart"`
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
		return nil
	})
	if err != nil {
		writeBridgeErr(w, http.StatusBadRequest, err.Error())
		return
	}

	if body.AutoStart != nil {
		_ = SetAutoStart(*body.AutoStart)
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
	target, err := url.Parse(prefs.RemoteURL)
	if err != nil {
		writeBridgeErr(w, http.StatusBadGateway, "远程服务器地址无效")
		return
	}
	wsScheme := "ws"
	if target.Scheme == "https" {
		wsScheme = "wss"
	}
	remoteWSURL := fmt.Sprintf("%s://%s/ws", wsScheme, target.Host)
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
