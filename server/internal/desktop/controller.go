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
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"

	"github.com/fy1ng/fy1otp/internal/api"
	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/discovery"
	"github.com/fy1ng/fy1otp/internal/otp"
)

// Controller coordinates desktop Local vs Remote mode lifecycle and serves the
// loopback-only UI bridge so WebView JS never sees raw remoteToken or hits CORS issues.
type Controller struct {
	dataDir    string
	webFS      fs.FS
	prefsStore *config.DesktopPrefsStore
	lanScanner *discovery.CoalescedScanner
	onNewOTP   func(otp.Entry)
	openURL    func(string) error

	modeMu        sync.Mutex // serializes mode/target transitions and start/stop reconciliation
	mu            sync.Mutex
	localCore     *api.Server
	localHTTP     *http.Server
	localListen   string
	localErr      string
	bridgeLn      net.Listener
	bridgeHTTP    *http.Server
	bridgeBaseURL string
	proxyConns    map[*websocket.Conn]struct{}
	targetEpoch   uint64
	closed        bool
}

// NewController initializes DesktopPrefsStore and starts the loopback UI bridge.
func NewController(dataDir string, webFS fs.FS, onNewOTP func(otp.Entry)) (*Controller, error) {
	prefsStore, err := config.OpenDesktopPrefsStore(dataDir)
	if err != nil {
		return nil, err
	}
	c := &Controller{
		dataDir:    dataDir,
		webFS:      webFS,
		prefsStore: prefsStore,
		lanScanner: discovery.NewCoalescedScanner(discovery.ScanOptions{}),
		onNewOTP:   onNewOTP,
		proxyConns: make(map[*websocket.Conn]struct{}),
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
	if err := c.applyCurrentMode(); err != nil {
		c.mu.Lock()
		c.localErr = err.Error()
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

	// Remote mode: query remote server directly with Bearer token.
	if strings.TrimSpace(prefs.RemoteURL) == "" {
		return otp.Entry{}, false, errors.New("未配置远程服务器地址")
	}
	target := strings.TrimRight(strings.TrimSpace(prefs.RemoteURL), "/") + "/api/v1/otps?includeUsed=false"
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, target, nil)
	if err != nil {
		return otp.Entry{}, false, err
	}
	if prefs.RemoteToken != "" {
		req.Header.Set("Authorization", "Bearer "+prefs.RemoteToken)
	}
	client := &http.Client{Timeout: 5 * time.Second}
	resp, err := client.Do(req)
	if err != nil {
		return otp.Entry{}, false, err
	}
	defer resp.Body.Close()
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
func (c *Controller) Close() {
	c.modeMu.Lock()
	defer c.modeMu.Unlock()

	c.mu.Lock()
	c.closed = true
	c.mu.Unlock()

	c.closeAllProxyWS()
	c.stopLocalLocked()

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
	conns := make([]*websocket.Conn, 0, len(c.proxyConns))
	for conn := range c.proxyConns {
		conns = append(conns, conn)
		delete(c.proxyConns, conn)
	}
	c.mu.Unlock()
	for _, conn := range conns {
		_ = conn.Close()
	}
}

func (c *Controller) applyCurrentMode() error {
	prefs := c.prefsStore.Get()
	c.closeAllProxyWS()
	if prefs.Mode == "remote" {
		c.stopLocalLocked()
		c.mu.Lock()
		c.localErr = ""
		c.mu.Unlock()
		return nil
	}
	return c.startLocal()
}

func (c *Controller) startLocal() error {
	c.stopLocalLocked()

	cfgStore, err := config.OpenStore(c.dataDir)
	if err != nil {
		return err
	}
	cfg := cfgStore.Get()
	addr := cfg.ListenAddr
	if addr == "" {
		addr = config.DefaultListenAddr
	}

	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return fmt.Errorf("监听本地端口 %s 失败: %w", addr, err)
	}

	core := api.NewServer(cfgStore, api.Options{
		DataDir:             c.dataDir,
		EffectiveListenAddr: ln.Addr().String(),
		EnableWebUI:         true,
		WebFS:               c.webFS,
		OnNewOTP:            c.onNewOTP,
	})

	httpSrv := &http.Server{
		Handler:           core.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
	}

	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		_ = ln.Close()
		core.Close()
		return nil
	}
	c.localCore = core
	c.localHTTP = httpSrv
	c.localListen = ln.Addr().String()
	c.localErr = ""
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
	httpSrv := c.localHTTP
	c.localCore = nil
	c.localHTTP = nil
	c.localListen = ""
	c.mu.Unlock()

	if core != nil {
		core.Close()
	}
	if httpSrv != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		_ = httpSrv.Shutdown(ctx)
		cancel()
	}
}

func (c *Controller) bridgeHandler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /_desktop/bootstrap", c.handleBootstrap)
	mux.HandleFunc("PUT /_desktop/prefs", c.handleUpdatePrefs)
	mux.HandleFunc("POST /_desktop/open-url", c.handleOpenURL)
	mux.HandleFunc("POST /_desktop/discover", c.handleDiscoverLAN)
	mux.HandleFunc("/api/", c.handleProxyOrLocal)
	mux.HandleFunc("/ws", c.handleWSProxyOrLocal)
	mux.Handle("/", c.staticUIHandler())
	return mux
}

func (c *Controller) handleDiscoverLAN(w http.ResponseWriter, r *http.Request) {
	if r.Header.Get("X-Forwarded-For") != "" || r.Header.Get("Forwarded") != "" {
		writeBridgeErr(w, http.StatusForbidden, "LAN discovery requires direct loopback access")
		return
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = r.RemoteAddr
	}
	ip := net.ParseIP(strings.Trim(host, "[]"))
	if ip == nil || !ip.IsLoopback() {
		writeBridgeErr(w, http.StatusForbidden, "LAN discovery requires loopback access")
		return
	}

	items, err := c.lanScanner.Scan(r.Context())
	if err != nil {
		writeBridgeErr(w, http.StatusInternalServerError, "扫描局域网失败: "+err.Error())
		return
	}
	if items == nil {
		items = []discovery.DiscoveredServer{}
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"items": items,
		"via":   "udp",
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
		if ip == nil || (!ip.IsLoopback() && !discovery.IsPrivateRFC1918(ip)) {
			return errors.New("公网远程主机必须使用 https:// 加密连接 (仅本机或局域网私网 IP 允许 http://)")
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
	localListen := c.localListen
	localErr := c.localErr
	c.mu.Unlock()

	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"isDesktop":   true,
		"version":     api.AppVersion,
		"prefs":       prefs.Public(),
		"localListen": localListen,
		"localError":  localErr,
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
		if err := c.applyCurrentMode(); err != nil {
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

	// Remote mode: strict reverse proxy with server-side Bearer token injection; never falls back to local.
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
	origDir := proxy.Director
	proxy.Director = func(req *http.Request) {
		origDir(req)
		req.Host = target.Host
		req.Header.Del("Origin")
		if prefs.RemoteToken != "" {
			req.Header.Set("Authorization", "Bearer "+prefs.RemoteToken)
		}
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
	upstream, _, err := websocket.DefaultDialer.DialContext(r.Context(), remoteWSURL, hdr)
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
