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
)

const (
	DefaultPort     = 18493
	ServiceID       = "fy1otp"
	ProtocolVersion = 1

	maxPacketBytes   = 256
	maxCandidates    = 16
	perIPCooldown    = 350 * time.Millisecond
	globalMaxPerSec  = 20
	defaultScanTime  = 800 * time.Millisecond
	healthVerifyTime = 450 * time.Millisecond
	coalesceCacheTTL = 1500 * time.Millisecond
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
	v4 := ip.To4()
	if v4 == nil {
		return false
	}
	return v4[0] == 10 ||
		(v4[0] == 172 && v4[1] >= 16 && v4[1] <= 31) ||
		(v4[0] == 192 && v4[1] == 168)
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
	host, portStr, err := net.SplitHostPort(addr.String())
	if err != nil {
		return 0, false
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port <= 0 || port > 65535 {
		return 0, false
	}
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
// Returns (nil, nil) if boundAddr is loopback-only. Port-busy errors are logged and degraded gracefully.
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

// ScanOptions controls a single active LAN UDP discovery burst.
type ScanOptions struct {
	DiscoveryPort int
	Timeout       time.Duration
	Targets       []*net.UDPAddr // optional override for deterministic unit tests
	AllowLoopback bool
	SkipVerify    bool // defaults to false (performs strict HTTP /api/v1/health verification)
}

// ScanLAN broadcasts a validated discovery probe to active RFC1918 interfaces,
// verifies matching nonces and sender IPs, and confirms each server via HTTP /api/v1/health.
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

	targets := opts.Targets
	if len(targets) == 0 {
		targets = defaultBroadcastTargets(port)
	}

	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero, Port: 0})
	if err != nil {
		return nil, err
	}
	defer conn.Close()

	// Unblock ReadFromUDP promptly when ctx cancels.
	stopWatch := context.AfterFunc(ctx, func() {
		_ = conn.SetReadDeadline(time.Now())
	})
	defer stopWatch()

	// Send initial burst and one staggered retry to handle occasional UDP loss.
	sendBurst := func() {
		for _, dst := range targets {
			if dst == nil {
				continue
			}
			_, _ = conn.WriteToUDP(probeBytes, dst)
		}
	}
	sendBurst()

	deadline := time.Now().Add(timeout)
	if ctxDeadline, ok := ctx.Deadline(); ok && ctxDeadline.Before(deadline) {
		deadline = ctxDeadline
	}
	retryTimer := time.AfterFunc(timeout/3, func() {
		if ctx.Err() == nil && time.Now().Before(deadline) {
			sendBurst()
		}
	})
	defer retryTimer.Stop()

	_ = conn.SetReadDeadline(deadline)

	rawFound := make(map[string]DiscoveredServer)
	buf := make([]byte, maxPacketBytes+1)
	for {
		n, remote, err := conn.ReadFromUDP(buf)
		if err != nil {
			break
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
		if _, exists := rawFound[canonicalURL]; exists {
			continue
		}
		if len(rawFound) >= maxCandidates {
			break
		}
		rawFound[canonicalURL] = DiscoveredServer{
			URL:          canonicalURL,
			IP:           ipStr,
			Port:         ann.Port,
			Version:      strings.TrimSpace(ann.Version),
			AuthRequired: ann.AuthRequired,
			Source:       "udp",
		}
	}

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

	if opts.SkipVerify || len(candidates) == 0 {
		return candidates, nil
	}

	// Cross-verify each UDP candidate via strict unauthenticated non-redirecting HTTP /api/v1/health.
	verified := make([]DiscoveredServer, 0, len(candidates))
	var vmu sync.Mutex
	var wg sync.WaitGroup
	for _, cand := range candidates {
		wg.Add(1)
		go func(c DiscoveredServer) {
			defer wg.Done()
			if updated, ok := verifyHealthStrict(ctx, c); ok {
				vmu.Lock()
				verified = append(verified, updated)
				vmu.Unlock()
			}
		}(cand)
	}
	wg.Wait()

	sort.Slice(verified, func(i, j int) bool {
		return verified[i].URL < verified[j].URL
	})
	return verified, nil
}

func verifyHealthStrict(parentCtx context.Context, cand DiscoveredServer) (DiscoveredServer, bool) {
	ctx, cancel := context.WithTimeout(parentCtx, healthVerifyTime)
	defer cancel()

	client := &http.Client{
		Timeout: healthVerifyTime,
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

func defaultBroadcastTargets(port int) []*net.UDPAddr {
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

	if ifaces, err := net.Interfaces(); err == nil {
		for _, iface := range ifaces {
			if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
				continue
			}
			if iface.Flags&net.FlagBroadcast == 0 {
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
				if !ok {
					continue
				}
				v4 := ipNet.IP.To4()
				if v4 == nil || !IsPrivateRFC1918(v4) || len(ipNet.Mask) != 4 {
					continue
				}
				bcast := make(net.IP, 4)
				for i := 0; i < 4; i++ {
					bcast[i] = v4[i] | ^ipNet.Mask[i]
				}
				add(bcast)
			}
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
		"clash", "sing-box", "utun", "tun", "tap", "wg", "tailscale",
		"zerotier", "loopback",
	} {
		if strings.Contains(low, kw) {
			return true
		}
	}
	return false
}

// CoalescedScanner shares one active UDP scan across concurrent callers and caches
// results briefly to prevent LAN broadcast amplification.
type CoalescedScanner struct {
	opts ScanOptions

	mu        sync.Mutex
	inFlight  chan struct{}
	lastAt    time.Time
	lastItems []DiscoveredServer
	lastErr   error
}

// NewCoalescedScanner creates a singleflight-protected LAN scanner.
func NewCoalescedScanner(opts ScanOptions) *CoalescedScanner {
	return &CoalescedScanner{opts: opts}
}

// Scan performs or joins a coalesced LAN UDP scan.
func (s *CoalescedScanner) Scan(ctx context.Context) ([]DiscoveredServer, error) {
	s.mu.Lock()
	if s.inFlight != nil {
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
		items := append([]DiscoveredServer(nil), s.lastItems...)
		s.mu.Unlock()
		return items, nil
	}
	ch := make(chan struct{})
	s.inFlight = ch
	s.mu.Unlock()

	scanCtx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	items, err := ScanLAN(scanCtx, s.opts)
	cancel()

	s.mu.Lock()
	s.lastAt = time.Now()
	s.lastItems = items
	s.lastErr = err
	s.inFlight = nil
	close(ch)
	out := append([]DiscoveredServer(nil), items...)
	s.mu.Unlock()

	if ctx.Err() != nil {
		return nil, ctx.Err()
	}
	return out, err
}
