package discovery

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/fy1ng/fy1otp/internal/netutil"
)

const (
	DefaultPort         = 18493
	DefaultHTTPPort     = 18492
	ServiceID           = "fy1otp"
	ProtocolVersion     = 1
	maxPacketBytes      = 256
	maxCandidates       = 16
	perIPCooldown       = 350 * time.Millisecond
	globalMaxPerSec     = 20
	defaultScanTime     = 800 * time.Millisecond
	healthVerifyTime    = 450 * time.Millisecond
	subnetProbeTimeout  = 350 * time.Millisecond
	subnetMaxInterfaces = 2
	subnetConcurrency   = 64
	coalesceCacheTTL    = 1500 * time.Millisecond
)

// DiscoveredServer describes a verified Fy1OTP server found on the local network.
type DiscoveredServer struct {
	URL          string `json:"url"`
	IP           string `json:"ip"`
	Port         int    `json:"port"`
	Version      string `json:"version"`
	AuthRequired bool   `json:"authRequired"`
	Source       string `json:"source"`
}

type discoverPacket struct {
	Op      string `json:"op"`
	Service string `json:"service"`
	V       int    `json:"v"`
	Nonce   string `json:"nonce"`
}

type announcePacket struct {
	Op           string `json:"op"`
	Service      string `json:"service"`
	V            int    `json:"v"`
	Nonce        string `json:"nonce"`
	Port         int    `json:"port"`
	Version      string `json:"version"`
	AuthRequired bool   `json:"authRequired"`
}

// IsPrivateRFC1918 reports whether ip is a private IPv4 RFC1918 address
// (10.0.0.0/8, 172.16.0.0/12, or 192.168.0.0/16).
func IsPrivateRFC1918(ip net.IP) bool {
	return netutil.IsPrivateRFC1918(ip)
}

// IsLANBoundAddr inspects an actual bound TCP listener address and returns the bound
// port and true ONLY when listening on unspecified (0.0.0.0 / ::) or an RFC1918 IPv4 address.
// Loopback-only and public IP bindings return (0, false).
func IsLANBoundAddr(addr net.Addr) (int, bool) {
	if addr == nil {
		return 0, false
	}
	if tcpAddr, ok := addr.(*net.TCPAddr); ok {
		if tcpAddr.Port <= 0 || tcpAddr.Port > 65535 {
			return 0, false
		}
		if tcpAddr.IP == nil || tcpAddr.IP.IsUnspecified() || IsPrivateRFC1918(tcpAddr.IP) {
			return tcpAddr.Port, true
		}
		return 0, false
	}
	return IsLANBoundAddrString(addr.String())
}

// IsLANBoundAddrString parses a "host:port" listen string and reports (port, true)
// when bound to wildcard (0.0.0.0 / :: / :port) or an RFC1918 private IPv4 address.
func IsLANBoundAddrString(raw string) (int, bool) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return 0, false
	}
	host, portStr, err := net.SplitHostPort(s)
	if err != nil {
		return 0, false
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port <= 0 || port > 65535 {
		return 0, false
	}
	host = strings.Trim(host, "[]")
	if host == "" {
		return port, true
	}
	ip := net.ParseIP(host)
	if ip == nil {
		return 0, false
	}
	if ip.IsUnspecified() || IsPrivateRFC1918(ip) {
		return port, true
	}
	return 0, false
}

// IsNonLoopbackBoundAddrString reports (port, true) when raw ("host:port") is bound to
// wildcard (0.0.0.0 / :: / :port) or any non-loopback IP (RFC1918, CGNAT 100.64/10, IPv6 ULA, etc.).
func IsNonLoopbackBoundAddrString(raw string) (int, bool) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return 0, false
	}
	host, portStr, err := net.SplitHostPort(s)
	if err != nil {
		return 0, false
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port <= 0 || port > 65535 {
		return 0, false
	}
	host = strings.ToLower(strings.Trim(host, "[]"))
	if host == "" {
		return port, true
	}
	if host == "localhost" {
		return 0, false
	}
	ip := net.ParseIP(host)
	if ip == nil || ip.IsLoopback() {
		return 0, false
	}
	return port, true
}

func isValidNonce(s string) bool {
	if len(s) < 8 || len(s) > 32 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if !((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_') {
			return false
		}
	}
	return true
}

func randomNonce() (string, error) {
	var b [8]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "", err
	}
	return hex.EncodeToString(b[:]), nil
}

// ResponderConfig configures a passive UDP LAN discovery responder.
type ResponderConfig struct {
	UDPAddr       string // defaults to ":18493"
	HTTPPort      int    // actual bound TCP port advertised to LAN clients
	Version       string
	AuthRequired  func() bool
	AllowLoopback bool // only true in unit tests
}

// Responder listens for validated Fy1OTP UDP discovery probes on RFC1918 networks
// and unicasts minimal metadata back to the requester.
type Responder struct {
	conn *net.UDPConn
	cfg  ResponderConfig

	stopOnce sync.Once
	wg       sync.WaitGroup

	rlMu          sync.Mutex
	lastByIP      map[string]time.Time
	windowStart   time.Time
	windowReplies int
}

// StartResponder binds the UDP discovery socket and begins responding to LAN probes.
func StartResponder(cfg ResponderConfig) (*Responder, error) {
	if cfg.HTTPPort <= 0 || cfg.HTTPPort > 65535 {
		return nil, fmt.Errorf("invalid HTTP port %d", cfg.HTTPPort)
	}
	udpAddrStr := strings.TrimSpace(cfg.UDPAddr)
	if udpAddrStr == "" {
		udpAddrStr = fmt.Sprintf(":%d", DefaultPort)
	}
	udpAddr, err := net.ResolveUDPAddr("udp4", udpAddrStr)
	if err != nil {
		return nil, err
	}
	conn, err := net.ListenUDP("udp4", udpAddr)
	if err != nil {
		return nil, err
	}

	r := &Responder{
		conn:        conn,
		cfg:         cfg,
		lastByIP:    make(map[string]time.Time),
		windowStart: time.Now(),
	}
	r.wg.Add(1)
	go r.serve()
	return r, nil
}

// StartResponderIfLAN starts the UDP responder ONLY when boundAddr is actually bound for LAN access.
// Returns nil if boundAddr is loopback-only. Port-busy errors are logged and degraded gracefully.
func StartResponderIfLAN(boundAddr net.Addr, version string, authRequired func() bool) *Responder {
	port, isLAN := IsLANBoundAddr(boundAddr)
	if !isLAN {
		return nil
	}
	resp, err := StartResponder(ResponderConfig{
		HTTPPort:     port,
		Version:      version,
		AuthRequired: authRequired,
	})
	if err != nil {
		log.Printf("[discovery] UDP responder on :%d unavailable (HTTP continues normally): %v", DefaultPort, err)
		return nil
	}
	return resp
}

// Addr returns the actual local UDP address bound by the responder.
func (r *Responder) Addr() *net.UDPAddr {
	if r == nil || r.conn == nil {
		return nil
	}
	if a, ok := r.conn.LocalAddr().(*net.UDPAddr); ok {
		return a
	}
	return nil
}

// Close shuts down the responder socket and waits for its goroutine to exit.
func (r *Responder) Close() {
	if r == nil {
		return
	}
	r.stopOnce.Do(func() {
		if r.conn != nil {
			_ = r.conn.Close()
		}
	})
	r.wg.Wait()
}

func (r *Responder) allowReply(srcIP string, now time.Time) bool {
	r.rlMu.Lock()
	defer r.rlMu.Unlock()

	if now.Sub(r.windowStart) >= time.Second {
		r.windowStart = now
		r.windowReplies = 0
	}
	if r.windowReplies >= globalMaxPerSec {
		return false
	}
	if prev, ok := r.lastByIP[srcIP]; ok && now.Sub(prev) < perIPCooldown {
		return false
	}
	if len(r.lastByIP) >= 256 {
		for k, ts := range r.lastByIP {
			if now.Sub(ts) > 5*time.Second {
				delete(r.lastByIP, k)
			}
		}
		if len(r.lastByIP) >= 256 {
			return false
		}
	}
	r.lastByIP[srcIP] = now
	r.windowReplies++
	return true
}

func (r *Responder) serve() {
	defer r.wg.Done()
	buf := make([]byte, maxPacketBytes+1)
	for {
		n, remote, err := r.conn.ReadFromUDP(buf)
		if err != nil {
			if errors.Is(err, net.ErrClosed) {
				return
			}
			continue
		}
		if remote == nil || n == 0 || n > maxPacketBytes {
			continue
		}
		v4 := remote.IP.To4()
		if v4 == nil {
			continue
		}
		if !IsPrivateRFC1918(v4) && !(r.cfg.AllowLoopback && v4.IsLoopback()) {
			continue
		}

		var req discoverPacket
		if err := json.Unmarshal(buf[:n], &req); err != nil {
			continue
		}
		if req.Op != "discover" || req.Service != ServiceID || req.V != ProtocolVersion || !isValidNonce(req.Nonce) {
			continue
		}
		if !r.allowReply(v4.String(), time.Now()) {
			continue
		}

		authReq := false
		if r.cfg.AuthRequired != nil {
			authReq = r.cfg.AuthRequired()
		}
		reply := announcePacket{
			Op:           "announce",
			Service:      ServiceID,
			V:            ProtocolVersion,
			Nonce:        req.Nonce,
			Port:         r.cfg.HTTPPort,
			Version:      r.cfg.Version,
			AuthRequired: authReq,
		}
		payload, err := json.Marshal(reply)
		if err != nil || len(payload) > maxPacketBytes {
			continue
		}
		_, _ = r.conn.WriteToUDP(payload, remote)
	}
}

// ScanOptions controls a single active LAN discovery scan.
type ScanOptions struct {
	DiscoveryPort        int
	FallbackHTTPPort     int
	EnableSubnetFallback bool // opt-in for explicit manual user scans; false on silent auto-scans
	Timeout              time.Duration
	Targets              []*net.UDPAddr // optional override for deterministic unit tests
	AllowLoopback        bool
	SkipVerify           bool // defaults to false (performs strict HTTP /api/v1/health verification)
}

type physicalLANBinding struct {
	localIP   net.IP
	broadcast net.IP
}

// ScanLAN broadcasts a validated discovery probe across physical RFC1918 interfaces
// (binding per-NIC local source IPs so metric-0 VPN/TUN virtual adapters cannot swallow broadcasts),
// verifies matching nonces and sender IPs via strict proxy-immune HTTP /api/v1/health,
// and optionally falls back to a bounded /24 unicast HTTP probe when EnableSubnetFallback is true.
func ScanLAN(ctx context.Context, opts ScanOptions) ([]DiscoveredServer, error) {
	port := opts.DiscoveryPort
	if port <= 0 {
		port = DefaultPort
	}
	timeout := opts.Timeout
	if timeout <= 0 {
		timeout = defaultScanTime
	}

	nonce, err := randomNonce()
	if err != nil {
		return nil, err
	}
	probeBytes, err := json.Marshal(discoverPacket{
		Op:      "discover",
		Service: ServiceID,
		V:       ProtocolVersion,
		Nonce:   nonce,
	})
	if err != nil {
		return nil, err
	}

	bindings := collectPhysicalLANBindings()
	targets := opts.Targets
	if len(targets) == 0 {
		targets = defaultBroadcastTargetsFromBindings(bindings, port)
	}

	var sockets []*net.UDPConn
	defer func() {
		for _, c := range sockets {
			_ = c.Close()
		}
	}()

	// Bind one UDP socket per physical RFC1918 source IP (defeating TUN default-route hijacking)
	// when running real LAN scans without explicit test target overrides.
	if len(opts.Targets) == 0 {
		for _, b := range bindings {
			if c, err := net.ListenUDP("udp4", &net.UDPAddr{IP: b.localIP, Port: 0}); err == nil {
				sockets = append(sockets, c)
			}
		}
	}
	if wildConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero, Port: 0}); err == nil {
		sockets = append(sockets, wildConn)
	}
	if len(sockets) == 0 {
		return nil, errors.New("unable to open UDP discovery socket")
	}

	deadline := time.Now().Add(timeout)
	if ctxDeadline, ok := ctx.Deadline(); ok && ctxDeadline.Before(deadline) {
		deadline = ctxDeadline
	}

	for _, s := range sockets {
		_ = s.SetReadDeadline(deadline)
	}
	stopWatch := context.AfterFunc(ctx, func() {
		now := time.Now()
		for _, s := range sockets {
			_ = s.SetReadDeadline(now)
		}
	})
	defer stopWatch()

	sendBurst := func() {
		for _, s := range sockets {
			for _, dst := range targets {
				if dst == nil {
					continue
				}
				_, _ = s.WriteToUDP(probeBytes, dst)
			}
		}
	}
	sendBurst()

	retryDelay := timeout / 3
	if retryDelay < 400*time.Millisecond && timeout > 500*time.Millisecond {
		retryDelay = 400 * time.Millisecond
	}
	retryTimer := time.AfterFunc(retryDelay, func() {
		if ctx.Err() == nil && time.Now().Before(deadline) {
			sendBurst()
		}
	})
	defer retryTimer.Stop()

	var foundMu sync.Mutex
	rawFound := make(map[string]DiscoveredServer)
	var readWG sync.WaitGroup
	for _, s := range sockets {
		readWG.Add(1)
		go func(conn *net.UDPConn) {
			defer readWG.Done()
			buf := make([]byte, maxPacketBytes+1)
			for {
				n, remote, err := conn.ReadFromUDP(buf)
				if err != nil {
					return
				}
				if remote == nil || n == 0 || n > maxPacketBytes {
					continue
				}
				v4 := remote.IP.To4()
				if v4 == nil {
					continue
				}
				if !IsPrivateRFC1918(v4) && !(opts.AllowLoopback && v4.IsLoopback()) {
					continue
				}
				var ann announcePacket
				if err := json.Unmarshal(buf[:n], &ann); err != nil {
					continue
				}
				if ann.Op != "announce" || ann.Service != ServiceID || ann.V != ProtocolVersion || ann.Nonce != nonce {
					continue
				}
				if ann.Port <= 0 || ann.Port > 65535 {
					continue
				}
				ipStr := v4.String()
				canonicalURL := fmt.Sprintf("http://%s:%d", ipStr, ann.Port)
				foundMu.Lock()
				if _, exists := rawFound[canonicalURL]; !exists && len(rawFound) < maxCandidates {
					rawFound[canonicalURL] = DiscoveredServer{
						URL:          canonicalURL,
						IP:           ipStr,
						Port:         ann.Port,
						Version:      strings.TrimSpace(ann.Version),
						AuthRequired: ann.AuthRequired,
						Source:       "udp",
					}
				}
				full := len(rawFound) >= maxCandidates
				foundMu.Unlock()
				if full {
					return
				}
			}
		}(s)
	}
	readWG.Wait()

	if ctx.Err() != nil {
		return nil, ctx.Err()
	}

	candidates := make([]DiscoveredServer, 0, len(rawFound))
	for _, s := range rawFound {
		candidates = append(candidates, s)
	}
	sort.Slice(candidates, func(i, j int) bool {
		return candidates[i].URL < candidates[j].URL
	})

	if opts.SkipVerify {
		return candidates, nil
	}

	var verified []DiscoveredServer
	if len(candidates) > 0 {
		var vmu sync.Mutex
		var wg sync.WaitGroup
		for _, cand := range candidates {
			wg.Add(1)
			go func(c DiscoveredServer) {
				defer wg.Done()
				if updated, ok := verifyHealthStrict(ctx, c, nil, healthVerifyTime); ok {
					vmu.Lock()
					verified = append(verified, updated)
					vmu.Unlock()
				}
			}(cand)
		}
		wg.Wait()
	}

	if len(verified) == 0 && opts.EnableSubnetFallback && len(opts.Targets) == 0 && ctx.Err() == nil {
		httpPort := opts.FallbackHTTPPort
		if httpPort <= 0 || httpPort > 65535 {
			httpPort = DefaultHTTPPort
		}
		verified = scanPhysicalSubnetsUnicast(ctx, bindings, httpPort)
	}

	if len(verified) == 0 && ctx.Err() != nil {
		return nil, ctx.Err()
	}

	sort.Slice(verified, func(i, j int) bool {
		return verified[i].URL < verified[j].URL
	})
	return verified, nil
}

func scanPhysicalSubnetsUnicast(ctx context.Context, bindings []physicalLANBinding, httpPort int) []DiscoveredServer {
	if len(bindings) == 0 {
		return nil
	}
	if len(bindings) > subnetMaxInterfaces {
		bindings = bindings[:subnetMaxInterfaces]
	}

	type probeJob struct {
		localIP  net.IP
		targetIP string
	}
	seenTargets := make(map[string]struct{})
	var jobs []probeJob
	for _, b := range bindings {
		v4 := b.localIP.To4()
		if v4 == nil {
			continue
		}
		selfStr := v4.String()
		seenTargets[selfStr] = struct{}{}
		prefix := fmt.Sprintf("%d.%d.%d.", v4[0], v4[1], v4[2])
		for host := 1; host <= 254; host++ {
			ipStr := prefix + strconv.Itoa(host)
			if _, seen := seenTargets[ipStr]; seen {
				continue
			}
			seenTargets[ipStr] = struct{}{}
			jobs = append(jobs, probeJob{localIP: v4, targetIP: ipStr})
		}
	}
	if len(jobs) == 0 {
		return nil
	}

	sem := make(chan struct{}, subnetConcurrency)
	var mu sync.Mutex
	var found []DiscoveredServer
	var wg sync.WaitGroup

	for _, job := range jobs {
		if ctx.Err() != nil {
			break
		}
		select {
		case sem <- struct{}{}:
		case <-ctx.Done():
			break
		}
		if ctx.Err() != nil {
			break
		}
		wg.Add(1)
		go func(j probeJob) {
			defer wg.Done()
			defer func() { <-sem }()

			mu.Lock()
			limitReached := len(found) >= maxCandidates
			mu.Unlock()
			if limitReached || ctx.Err() != nil {
				return
			}

			cand := DiscoveredServer{
				URL:    fmt.Sprintf("http://%s:%d", j.targetIP, httpPort),
				IP:     j.targetIP,
				Port:   httpPort,
				Source: "unicast",
			}
			if verified, ok := verifyHealthStrict(ctx, cand, j.localIP, subnetProbeTimeout); ok {
				mu.Lock()
				if len(found) < maxCandidates {
					found = append(found, verified)
				}
				mu.Unlock()
			}
		}(job)
	}
	wg.Wait()
	return found
}

func verifyHealthStrict(parentCtx context.Context, cand DiscoveredServer, bindLocalIP net.IP, timeout time.Duration) (DiscoveredServer, bool) {
	if timeout <= 0 {
		timeout = healthVerifyTime
	}
	ctx, cancel := context.WithTimeout(parentCtx, timeout)
	defer cancel()

	// Strictly bypass all HTTP/SOCKS proxies (Proxy: nil) and optionally bind physical NIC source IP first.
	tr := &http.Transport{
		Proxy:             nil,
		DisableKeepAlives: true,
		DialContext: func(dCtx context.Context, network, addr string) (net.Conn, error) {
			if bindLocalIP != nil {
				boundDialer := &net.Dialer{
					Timeout:   timeout,
					LocalAddr: &net.TCPAddr{IP: bindLocalIP, Port: 0},
				}
				if conn, err := boundDialer.DialContext(dCtx, network, addr); err == nil {
					return conn, nil
				}
				if dCtx.Err() != nil {
					return nil, dCtx.Err()
				}
			}
			d := &net.Dialer{Timeout: timeout}
			return d.DialContext(dCtx, network, addr)
		},
	}
	defer tr.CloseIdleConnections()

	client := &http.Client{
		Transport: tr,
		Timeout:   timeout,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, cand.URL+"/api/v1/health", nil)
	if err != nil {
		return DiscoveredServer{}, false
	}
	resp, err := client.Do(req)
	if err != nil {
		return DiscoveredServer{}, false
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return DiscoveredServer{}, false
	}

	var health struct {
		Service      string `json:"service"`
		Status       string `json:"status"`
		Version      string `json:"version"`
		AuthRequired bool   `json:"authRequired"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 4096)).Decode(&health); err != nil {
		return DiscoveredServer{}, false
	}
	if health.Service != ServiceID || health.Status != "ok" {
		return DiscoveredServer{}, false
	}
	if strings.TrimSpace(health.Version) != "" {
		cand.Version = strings.TrimSpace(health.Version)
	}
	cand.AuthRequired = health.AuthRequired
	return cand, true
}

func collectPhysicalLANBindings() []physicalLANBinding {
	var out []physicalLANBinding
	seenLocal := make(map[string]struct{})
	ifaces, err := net.Interfaces()
	if err != nil {
		return nil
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
			v4 := ipNet.IP.To4()
			if v4 == nil || !IsPrivateRFC1918(v4) || len(ipNet.Mask) != 4 {
				continue
			}
			key := v4.String()
			if _, ok := seenLocal[key]; ok {
				continue
			}
			seenLocal[key] = struct{}{}
			var bcast net.IP
			if iface.Flags&net.FlagBroadcast != 0 {
				bcast = make(net.IP, 4)
				for i := 0; i < 4; i++ {
					bcast[i] = v4[i] | ^ipNet.Mask[i]
				}
			}
			ipCopy := make(net.IP, 4)
			copy(ipCopy, v4)
			out = append(out, physicalLANBinding{localIP: ipCopy, broadcast: bcast})
		}
	}
	return out
}

func defaultBroadcastTargets(port int) []*net.UDPAddr {
	return defaultBroadcastTargetsFromBindings(collectPhysicalLANBindings(), port)
}

func defaultBroadcastTargetsFromBindings(bindings []physicalLANBinding, port int) []*net.UDPAddr {
	seen := make(map[string]struct{})
	var targets []*net.UDPAddr
	add := func(ip net.IP) {
		v4 := ip.To4()
		if v4 == nil {
			return
		}
		key := v4.String()
		if _, ok := seen[key]; ok {
			return
		}
		seen[key] = struct{}{}
		targets = append(targets, &net.UDPAddr{IP: v4, Port: port})
	}
	for _, b := range bindings {
		if b.broadcast != nil {
			add(b.broadcast)
		}
	}
	add(net.IPv4bcast)
	return targets
}

func isVirtualInterfaceName(name string) bool {
	low := strings.ToLower(name)
	for _, kw := range []string{
		"vethernet", "wsl", "hyper-v", "docker", "br-", "veth",
		"vmware", "vmnet", "virtualbox", "vbox", "meta", "mihomo",
		"clash", "flclash", "sing-box", "wintun", "utun", "tun", "tap",
		"wg", "tailscale", "zerotier", "loopback",
	} {
		if strings.Contains(low, kw) {
			return true
		}
	}
	return false
}

// CoalescedScanner shares one active scan across concurrent callers of the same mode
// and caches positive results briefly to prevent LAN broadcast amplification.
type CoalescedScanner struct {
	opts ScanOptions

	mu             sync.Mutex
	inFlight       chan struct{}
	inFlightSubnet bool
	lastAt         time.Time
	lastSubnet     bool
	lastItems      []DiscoveredServer
	lastErr        error
}

// NewCoalescedScanner creates a singleflight-protected LAN scanner.
func NewCoalescedScanner(opts ScanOptions) *CoalescedScanner {
	return &CoalescedScanner{opts: opts}
}

// Scan performs or joins a coalesced passive/UDP-only LAN scan (safe for silent background auto-scans).
func (s *CoalescedScanner) Scan(ctx context.Context) ([]DiscoveredServer, error) {
	return s.ScanWithFallback(ctx, s.opts.EnableSubnetFallback)
}

// ScanWithFallback performs a LAN scan, enabling the /24 unicast HTTP fallback when includeSubnetFallback is true.
func (s *CoalescedScanner) ScanWithFallback(ctx context.Context, includeSubnetFallback bool) ([]DiscoveredServer, error) {
	s.mu.Lock()
	if s.inFlight != nil && (!includeSubnetFallback || s.inFlightSubnet) {
		waitCh := s.inFlight
		s.mu.Unlock()
		select {
		case <-waitCh:
			s.mu.Lock()
			items := append([]DiscoveredServer(nil), s.lastItems...)
			err := s.lastErr
			s.mu.Unlock()
			return items, err
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	if !s.lastAt.IsZero() && time.Since(s.lastAt) < coalesceCacheTTL && s.lastErr == nil {
		// Never serve a cached empty UDP-only scan when an explicit manual /24 fallback scan is requested.
		if len(s.lastItems) > 0 || !includeSubnetFallback || s.lastSubnet {
			items := append([]DiscoveredServer(nil), s.lastItems...)
			s.mu.Unlock()
			return items, nil
		}
	}
	// If a UDP-only scan is currently in flight while a manual /24 scan arrives, wait for it first.
	if s.inFlight != nil {
		waitCh := s.inFlight
		s.mu.Unlock()
		select {
		case <-waitCh:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
		s.mu.Lock()
		if len(s.lastItems) > 0 && s.lastErr == nil {
			items := append([]DiscoveredServer(nil), s.lastItems...)
			s.mu.Unlock()
			return items, nil
		}
	}

	ch := make(chan struct{})
	s.inFlight = ch
	s.inFlightSubnet = includeSubnetFallback
	runOpts := s.opts
	runOpts.EnableSubnetFallback = includeSubnetFallback
	s.mu.Unlock()

	maxBudget := 2 * time.Second
	if includeSubnetFallback {
		maxBudget = 4500 * time.Millisecond
	}
	// Detach internal scan budget from individual caller cancellation so an internal budget timeout
	// preserves any servers already verified before the deadline, while still aborting if caller ctx cancels.
	scanCtx, cancel := context.WithTimeout(ctx, maxBudget)
	items, err := ScanLAN(scanCtx, runOpts)
	if errors.Is(err, context.DeadlineExceeded) && ctx.Err() == nil {
		err = nil
		if items == nil {
			items = []DiscoveredServer{}
		}
	}
	cancel()

	s.mu.Lock()
	s.lastAt = time.Now()
	s.lastSubnet = includeSubnetFallback
	s.lastItems = items
	s.lastErr = err
	s.inFlight = nil
	s.inFlightSubnet = false
	close(ch)
	out := append([]DiscoveredServer(nil), items...)
	s.mu.Unlock()

	if ctx.Err() != nil {
		return nil, ctx.Err()
	}
	return out, err
}
