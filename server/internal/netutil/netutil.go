package netutil

import (
	"bufio"
	"context"
	"crypto/tls"
	"encoding/base64"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"

	"golang.org/x/net/proxy"
)

// IsPrivateRFC1918 reports whether ip is an IPv4 RFC1918 private address.
func IsPrivateRFC1918(ip net.IP) bool {
	v4 := ip.To4()
	if v4 == nil {
		return false
	}
	return v4[0] == 10 ||
		(v4[0] == 172 && v4[1] >= 16 && v4[1] <= 31) ||
		(v4[0] == 192 && v4[1] == 168)
}

// IsCGNAT reports whether ip is in 100.64.0.0/10 (used by Tailscale / carrier-grade NAT).
func IsCGNAT(ip net.IP) bool {
	v4 := ip.To4()
	if v4 == nil {
		return false
	}
	return v4[0] == 100 && v4[1] >= 64 && v4[1] <= 127
}

// IsIPv6ULA reports whether ip is an IPv6 Unique Local Address (fc00::/7).
func IsIPv6ULA(ip net.IP) bool {
	if ip == nil || ip.To4() != nil {
		return false
	}
	v16 := ip.To16()
	return v16 != nil && (v16[0]&0xfe) == 0xfc
}

// IsLocalOrPrivateIP reports whether ip is loopback, link-local, RFC1918, CGNAT (100.64/10), or IPv6 ULA.
func IsLocalOrPrivateIP(ip net.IP) bool {
	if ip == nil {
		return false
	}
	return ip.IsLoopback() ||
		ip.IsLinkLocalUnicast() ||
		IsPrivateRFC1918(ip) ||
		IsCGNAT(ip) ||
		IsIPv6ULA(ip)
}

// StripHostPort extracts the bare lowercase hostname or IP literal without brackets or port.
func StripHostPort(rawHost string) string {
	s := strings.TrimSpace(rawHost)
	if s == "" {
		return ""
	}
	if h, _, err := net.SplitHostPort(s); err == nil {
		return strings.ToLower(strings.Trim(h, "[]"))
	}
	return strings.ToLower(strings.Trim(s, "[]"))
}

// IsLocalOrPrivateHost reports whether rawHost is localhost, a .local mDNS name, or a private/loopback/CGNAT IP literal.
func IsLocalOrPrivateHost(rawHost string) bool {
	host := StripHostPort(rawHost)
	if host == "" {
		return false
	}
	if host == "localhost" || strings.HasSuffix(host, ".localhost") || strings.HasSuffix(host, ".local") {
		return true
	}
	if ip := net.ParseIP(host); ip != nil {
		return IsLocalOrPrivateIP(ip)
	}
	return false
}

// NewDirectTransport builds an http.Transport that strictly ignores all HTTP/SOCKS environment and OS proxies.
func NewDirectTransport() *http.Transport {
	tr := http.DefaultTransport.(*http.Transport).Clone()
	tr.Proxy = nil
	return tr
}

// NewRemoteClientTransport returns a proxy-immune direct Transport for local/LAN/CGNAT URLs,
// and an adaptive upstream Transport for public HTTPS URLs.
func NewRemoteClientTransport(targetURL string) *http.Transport {
	u, err := url.Parse(strings.TrimSpace(targetURL))
	if err != nil || IsLocalOrPrivateHost(u.Host) {
		return NewDirectTransport()
	}
	tr := http.DefaultTransport.(*http.Transport).Clone()
	tr.Proxy = nil
	tr.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
		return DialUpstreamTCP(ctx, addr, "", u.Scheme == "https")
	}
	return tr
}

// IsOverseasMailOrOAuthHost classifies well-known Google & Microsoft mail/OAuth endpoints
// that should prefer an active OS system proxy first when no manual proxy is configured.
func IsOverseasMailOrOAuthHost(rawHost string) bool {
	host := StripHostPort(rawHost)
	for _, suffix := range []string{
		"googleapis.com",
		"google.com",
		"gmail.com",
		"googleusercontent.com",
		"microsoftonline.com",
		"office365.com",
		"office.com",
		"outlook.com",
		"live.com",
		"hotmail.com",
		"yahoo.com",
		"ymail.com",
	} {
		if host == suffix || strings.HasSuffix(host, "."+suffix) {
			return true
		}
	}
	return false
}

// DetectSystemProxy inspects live environment variables (uncached) and OS user proxy settings
// for targetHost. Returns "" when no proxy is active, when targetHost is local/private, or when
// targetHost matches NO_PROXY / OS ProxyOverride rules.
func DetectSystemProxy(targetHost string) string {
	host := StripHostPort(targetHost)
	if host == "" || IsLocalOrPrivateHost(host) {
		return ""
	}

	// 1. Live environment check (uncached so runtime changes take effect immediately).
	noProxyEnv := firstNonEmptyEnv("NO_PROXY", "no_proxy")
	if matchesBypassList(host, noProxyEnv, ",") {
		return ""
	}
	for _, key := range []string{"HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy", "ALL_PROXY", "all_proxy"} {
		if raw := strings.TrimSpace(os.Getenv(key)); raw != "" {
			if normalized := normalizeDetectedProxyURL(raw); normalized != "" {
				return normalized
			}
		}
	}

	// 2. OS-native current-user system proxy (e.g. Windows WinINET/Internet Settings).
	return detectOSSystemProxy(host)
}

func firstNonEmptyEnv(keys ...string) string {
	for _, k := range keys {
		if v := strings.TrimSpace(os.Getenv(k)); v != "" {
			return v
		}
	}
	return ""
}

func normalizeDetectedProxyURL(raw string) string {
	s := strings.TrimSpace(raw)
	if s == "" {
		return ""
	}
	if !strings.Contains(s, "://") {
		s = "http://" + s
	}
	u, err := url.Parse(s)
	if err != nil || u.Host == "" {
		return ""
	}
	switch strings.ToLower(u.Scheme) {
	case "http", "https", "socks5", "socks5h":
		return u.String()
	case "socks":
		u.Scheme = "socks5"
		return u.String()
	default:
		return ""
	}
}

func matchesBypassList(host, rawList, sep string) bool {
	if strings.TrimSpace(rawList) == "" {
		return false
	}
	host = strings.ToLower(strings.TrimSpace(host))
	hostIP := net.ParseIP(host)

	for _, token := range strings.Split(rawList, sep) {
		pat := strings.ToLower(strings.TrimSpace(token))
		if pat == "" {
			continue
		}
		if pat == "*" {
			return true
		}
		if pat == "<local>" {
			if !strings.Contains(host, ".") && hostIP == nil {
				return true
			}
			continue
		}
		// Strip optional port on pattern if present (and not IPv6).
		if strings.Count(pat, ":") == 1 {
			if h, _, err := net.SplitHostPort(pat); err == nil {
				pat = h
			}
		}
		pat = strings.Trim(pat, "[]")
		if hostIP != nil && strings.Contains(pat, "/") {
			if _, cidr, err := net.ParseCIDR(pat); err == nil && cidr.Contains(hostIP) {
				return true
			}
		}
		if strings.Contains(pat, "*") {
			if wildcardMatch(pat, host) {
				return true
			}
			continue
		}
		if strings.HasPrefix(pat, ".") {
			suffix := strings.TrimPrefix(pat, ".")
			if host == suffix || strings.HasSuffix(host, "."+suffix) {
				return true
			}
			continue
		}
		if host == pat || strings.HasSuffix(host, "."+pat) {
			return true
		}
	}
	return false
}

func wildcardMatch(pattern, s string) bool {
	parts := strings.Split(pattern, "*")
	if len(parts) == 1 {
		return pattern == s
	}
	if !strings.HasPrefix(s, parts[0]) {
		return false
	}
	s = s[len(parts[0]):]
	for i := 1; i < len(parts)-1; i++ {
		if parts[i] == "" {
			continue
		}
		idx := strings.Index(s, parts[i])
		if idx < 0 {
			return false
		}
		s = s[idx+len(parts[i]):]
	}
	last := parts[len(parts)-1]
	return strings.HasSuffix(s, last)
}

// DialUpstreamTCP establishes a raw TCP connection to targetAddr for upstream mail/OAuth services:
//   - If explicitProxyURL != "": strictly dials ONLY through explicitProxyURL (zero direct fallback, preventing IP leaks).
//   - If explicitProxyURL == "" and !allowAutoProxy (e.g. cleartext IMAP): strictly dials direct (never leaks plaintext to auto-proxy).
//   - If explicitProxyURL == "" and allowAutoProxy: checks live OS system proxy; for overseas Google/Microsoft hosts
//     tries system proxy first then direct fallback on dial/CONNECT failure; for domestic/other hosts tries direct first
//     (bounded 6s dial timeout) then system proxy fallback on dial failure.
//
// Because fallback occurs strictly during raw TCP / proxy CONNECT establishment (before TLS handshake or HTTP/IMAP writes),
// TLS certificate errors never trigger fallback and HTTP POST / OAuth single-use codes are never replayed.
func DialUpstreamTCP(ctx context.Context, targetAddr, explicitProxyURL string, allowAutoProxy bool) (net.Conn, error) {
	explicit := strings.TrimSpace(explicitProxyURL)
	if explicit != "" {
		return dialSinglePath(ctx, targetAddr, explicit, 20*time.Second)
	}

	if !allowAutoProxy {
		return dialSinglePath(ctx, targetAddr, "", 20*time.Second)
	}

	host := StripHostPort(targetAddr)
	sysProxy := DetectSystemProxy(host)
	if sysProxy == "" {
		return dialSinglePath(ctx, targetAddr, "", 20*time.Second)
	}

	if IsOverseasMailOrOAuthHost(host) {
		conn, err := dialSinglePath(ctx, targetAddr, sysProxy, 10*time.Second)
		if err == nil || ctx.Err() != nil {
			return conn, err
		}
		return dialSinglePath(ctx, targetAddr, "", 15*time.Second)
	}

	// Domestic / custom mail hosts: try direct first (avoids overseas proxy port-993 blocks & geo-risk freezes),
	// then fall back to detected system proxy (supports corporate proxy-only networks).
	conn, err := dialSinglePath(ctx, targetAddr, "", 6*time.Second)
	if err == nil || ctx.Err() != nil {
		return conn, err
	}
	return dialSinglePath(ctx, targetAddr, sysProxy, 15*time.Second)
}

// NewUpstreamHTTPSClient constructs an *http.Client for HTTPS upstream APIs (Gmail REST, OAuth2)
// that honors explicitProxyURL strictly (returning an error immediately if malformed) and otherwise
// uses DialUpstreamTCP for pre-TLS OS system proxy adaptation without ever inheriting cached ProxyFromEnvironment.
func NewUpstreamHTTPSClient(explicitProxyURL string, timeout time.Duration) (*http.Client, error) {
	explicit := strings.TrimSpace(explicitProxyURL)
	if explicit != "" {
		if _, err := parseSupportedProxyURL(explicit); err != nil {
			return nil, err
		}
	}

	tr := http.DefaultTransport.(*http.Transport).Clone()
	tr.Proxy = nil
	tr.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
		// Safety guard: only allow auto-proxy when targeting standard TLS/HTTPS or when explicit proxy is configured;
		// IsLocalOrPrivateHost inside DetectSystemProxy also guarantees local httptest servers always dial direct.
		return DialUpstreamTCP(ctx, addr, explicit, true)
	}
	return &http.Client{
		Transport: tr,
		Timeout:   timeout,
	}, nil
}

func parseSupportedProxyURL(raw string) (*url.URL, error) {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || u.Host == "" {
		return nil, fmt.Errorf("invalid proxy URL %q", raw)
	}
	switch strings.ToLower(u.Scheme) {
	case "http", "https", "socks5", "socks5h":
		return u, nil
	default:
		return nil, fmt.Errorf("unsupported proxy scheme %q (use http:// or socks5://)", u.Scheme)
	}
}

func dialSinglePath(ctx context.Context, targetAddr, rawProxy string, dialTimeout time.Duration) (net.Conn, error) {
	if dialTimeout <= 0 {
		dialTimeout = 20 * time.Second
	}
	baseDialer := &net.Dialer{
		Timeout:   dialTimeout,
		KeepAlive: 30 * time.Second,
	}
	rawProxy = strings.TrimSpace(rawProxy)
	if rawProxy == "" {
		return baseDialer.DialContext(ctx, "tcp", targetAddr)
	}

	u, err := parseSupportedProxyURL(rawProxy)
	if err != nil {
		return nil, err
	}

	switch strings.ToLower(u.Scheme) {
	case "socks5", "socks5h":
		var auth *proxy.Auth
		if u.User != nil {
			pw, _ := u.User.Password()
			auth = &proxy.Auth{User: u.User.Username(), Password: pw}
		}
		d, err := proxy.SOCKS5("tcp", u.Host, auth, baseDialer)
		if err != nil {
			return nil, fmt.Errorf("create SOCKS5 dialer: %w", err)
		}
		if cd, ok := d.(proxy.ContextDialer); ok {
			return cd.DialContext(ctx, "tcp", targetAddr)
		}
		return d.Dial("tcp", targetAddr)

	case "http", "https":
		pConn, err := baseDialer.DialContext(ctx, "tcp", u.Host)
		if err != nil {
			return nil, fmt.Errorf("connect HTTP proxy %s: %w", u.Host, err)
		}
		if strings.EqualFold(u.Scheme, "https") {
			tConn := tls.Client(pConn, &tls.Config{ServerName: u.Hostname(), MinVersion: tls.VersionTLS12})
			if err := tConn.HandshakeContext(ctx); err != nil {
				_ = pConn.Close()
				return nil, fmt.Errorf("TLS handshake with proxy %s: %w", u.Host, err)
			}
			pConn = tConn
		}
		req := &http.Request{
			Method: http.MethodConnect,
			URL:    &url.URL{Opaque: targetAddr},
			Host:   targetAddr,
			Header: make(http.Header),
		}
		if u.User != nil {
			pw, _ := u.User.Password()
			cred := base64.StdEncoding.EncodeToString([]byte(u.User.Username() + ":" + pw))
			req.Header.Set("Proxy-Authorization", "Basic "+cred)
		}
		deadline := time.Now().Add(dialTimeout)
		if dl, ok := ctx.Deadline(); ok && dl.Before(deadline) {
			deadline = dl
		}
		_ = pConn.SetDeadline(deadline)
		if err := req.Write(pConn); err != nil {
			_ = pConn.Close()
			return nil, fmt.Errorf("write proxy CONNECT: %w", err)
		}
		br := bufio.NewReader(pConn)
		resp, err := http.ReadResponse(br, req)
		if err != nil {
			_ = pConn.Close()
			return nil, fmt.Errorf("read proxy CONNECT response: %w", err)
		}
		_ = resp.Body.Close()
		_ = pConn.SetDeadline(time.Time{})
		if resp.StatusCode != http.StatusOK {
			_ = pConn.Close()
			return nil, fmt.Errorf("proxy CONNECT rejected with status %s", resp.Status)
		}
		// Preserve any buffered bytes rarely coalesced after 200 OK headers ( normally 0 for CONNECT ).
		if br.Buffered() > 0 {
			return &bufferedConn{Conn: pConn, r: br}, nil
		}
		return pConn, nil

	default:
		return nil, fmt.Errorf("unsupported proxy scheme %q", u.Scheme)
	}
}

type bufferedConn struct {
	net.Conn
	r *bufio.Reader
}

func (c *bufferedConn) Read(p []byte) (int, error) {
	return c.r.Read(p)
}
