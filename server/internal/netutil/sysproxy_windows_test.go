//go:build windows

package netutil

import "testing"

func TestWindowsRegistrySystemProxyParsingAndOverride(t *testing.T) {
	orig := windowsProxyReaderOverride
	t.Cleanup(func() { windowsProxyReaderOverride = orig })

	t.Setenv("HTTP_PROXY", "")
	t.Setenv("HTTPS_PROXY", "")
	t.Setenv("ALL_PROXY", "")
	t.Setenv("NO_PROXY", "")

	windowsProxyReaderOverride = func() (bool, string, string) {
		return true, "http=127.0.0.1:7890;https=127.0.0.1:7891;socks=127.0.0.1:7892", "localhost;192.168.*;*qq.com"
	}
	if got := DetectSystemProxy("gmail.googleapis.com:443"); got != "http://127.0.0.1:7891" {
		t.Fatalf("expected Windows https proxy http://127.0.0.1:7891, got %q", got)
	}
	if got := DetectSystemProxy("imap.qq.com:993"); got != "" {
		t.Fatalf("expected ProxyOverride *qq.com to bypass system proxy, got %q", got)
	}
	if got := DetectSystemProxy("192.168.1.99:18492"); got != "" {
		t.Fatalf("expected private LAN IP to bypass system proxy, got %q", got)
	}
}
