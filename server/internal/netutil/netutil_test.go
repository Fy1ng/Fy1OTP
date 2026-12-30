package netutil

import (
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func startTrapHTTPProxy(t *testing.T, allowConnect bool) (proxyURL string, hits *atomic.Int32) {
	t.Helper()
	var counter atomic.Int32
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen trap proxy: %v", err)
	}
	srv := &http.Server{
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			counter.Add(1)
			if r.Method == http.MethodConnect && allowConnect {
				targetConn, dialErr := net.DialTimeout("tcp", r.Host, 3*time.Second)
				if dialErr != nil {
					http.Error(w, dialErr.Error(), http.StatusBadGateway)
					return
				}
				hj, ok := w.(http.Hijacker)
				if !ok {
					targetConn.Close()
					http.Error(w, "hijack unsupported", http.StatusInternalServerError)
					return
				}
				clientConn, _, hjErr := hj.Hijack()
				if hjErr != nil {
					targetConn.Close()
					return
				}
				_, _ = clientConn.Write([]byte("HTTP/1.1 200 Connection Established\r\n\r\n"))
				go func() {
					defer targetConn.Close()
					defer clientConn.Close()
					_, _ = io.Copy(targetConn, clientConn)
				}()
				go func() {
					defer targetConn.Close()
					defer clientConn.Close()
					_, _ = io.Copy(clientConn, targetConn)
				}()
				return
			}
			http.Error(w, "blocked by trap proxy", http.StatusBadGateway)
		}),
	}
	go func() {
		_ = srv.Serve(ln)
	}()
	t.Cleanup(func() {
		_ = srv.Close()
		_ = ln.Close()
	})
	return "http://" + ln.Addr().String(), &counter
}

func TestLocalAndPrivateHostsBypassAllEnvProxies(t *testing.T) {
	trapURL, hits := startTrapHTTPProxy(t, false)
	t.Setenv("HTTP_PROXY", trapURL)
	t.Setenv("HTTPS_PROXY", trapURL)
	t.Setenv("ALL_PROXY", trapURL)
	t.Setenv("NO_PROXY", "")

	targetTS := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte("direct-ok"))
	}))
	defer targetTS.Close()

	for _, h := range []string{"127.0.0.1:18492", "localhost:18492", "192.168.1.99:18492", "10.0.0.5:18492", "172.16.5.4:18492", "100.77.144.102:18492", "[fd00::1]:18492", "pc.local:18492"} {
		if !IsLocalOrPrivateHost(h) {
			t.Fatalf("expected %s to be recognized as local/private", h)
		}
		if got := DetectSystemProxy(h); got != "" {
			t.Fatalf("DetectSystemProxy(%s) must be empty even under global env proxy, got %q", h, got)
		}
	}

	client := &http.Client{
		Transport: NewRemoteClientTransport(targetTS.URL),
		Timeout:   3 * time.Second,
	}
	resp, err := client.Get(targetTS.URL)
	if err != nil {
		t.Fatalf("direct transport GET failed under trap proxy env: %v", err)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK || string(body) != "direct-ok" {
		t.Fatalf("unexpected direct response: status=%d body=%q", resp.StatusCode, string(body))
	}
	if hits.Load() != 0 {
		t.Fatalf("expected 0 trap proxy hits for local/private target, got %d", hits.Load())
	}
}

func TestExplicitProxyNeverFallsBackToDirectAndCleartextNeverAutoProxies(t *testing.T) {
	var directAccepts atomic.Int32
	targetLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen target: %v", err)
	}
	defer targetLn.Close()
	go func() {
		for {
			c, acceptErr := targetLn.Accept()
			if acceptErr != nil {
				return
			}
			directAccepts.Add(1)
			_ = c.Close()
		}
	}()

	deadLn, _ := net.Listen("tcp", "127.0.0.1:0")
	deadProxyAddr := "http://" + deadLn.Addr().String()
	_ = deadLn.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	conn, err := DialUpstreamTCP(ctx, targetLn.Addr().String(), deadProxyAddr, true)
	if err == nil {
		_ = conn.Close()
		t.Fatalf("expected explicit dead proxy to fail closed, but connection succeeded")
	}
	if directAccepts.Load() != 0 {
		t.Fatalf("SECURITY VIOLATION: explicit proxy failure leaked %d direct connection(s)!", directAccepts.Load())
	}

	trapURL, proxyHits := startTrapHTTPProxy(t, true)
	t.Setenv("HTTPS_PROXY", trapURL)
	t.Setenv("HTTP_PROXY", trapURL)
	t.Setenv("NO_PROXY", "")

	c2, err := DialUpstreamTCP(ctx, targetLn.Addr().String(), "", false)
	if err != nil {
		t.Fatalf("cleartext direct dial failed: %v", err)
	}
	_ = c2.Close()
	if proxyHits.Load() != 0 {
		t.Fatalf("cleartext dial must never auto-route through detected system proxy, got %d proxy hits", proxyHits.Load())
	}
}

func TestBypassMatchingCrossPlatform(t *testing.T) {
	if !matchesBypassList("192.168.1.99", "localhost;192.168.*;10.*", ";") {
		t.Fatalf("expected wildcard 192.168.* to match 192.168.1.99")
	}
	if !matchesBypassList("imap.qq.com", ".qq.com,127.0.0.1", ",") {
		t.Fatalf("expected .qq.com to match imap.qq.com")
	}
	if !matchesBypassList("intranet", "<local>", ";") {
		t.Fatalf("expected <local> to match simple hostname")
	}
	if matchesBypassList("gmail.googleapis.com", "<local>;192.168.*;*.qq.com", ";") {
		t.Fatalf("gmail.googleapis.com must not match domestic/local bypass list")
	}
}

func TestIsOverseasMailOrOAuthHost(t *testing.T) {
	for _, h := range []string{"imap.gmail.com:993", "outlook.office365.com:993", "imap.mail.yahoo.com:993", "imap.ymail.com:993"} {
		if !IsOverseasMailOrOAuthHost(h) {
			t.Fatalf("expected %s to be classified as overseas mail/oauth host", h)
		}
	}
	for _, h := range []string{"imap.qq.com:993", "imap.163.com:993", "imap.mail.me.com:993", "imap.aliyun.com:993"} {
		if IsOverseasMailOrOAuthHost(h) {
			t.Fatalf("expected %s to stay direct-first (not overseas-proxy-first)", h)
		}
	}
}
