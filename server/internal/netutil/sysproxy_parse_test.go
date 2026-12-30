package netutil

import (
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestParseScutilProxyOutputAndBypass(t *testing.T) {
	raw := `
<dictionary> {
  ExceptionsList : <array> {
    0 : *.local
    1 : 169.254/16
    2 : *.corp.internal
    3 : 10.20.0.0/16
  }
  ExcludeSimpleHostnames : 1
  FTPPassive : 1
  HTTPEnable : 1
  HTTPPort : 7890
  HTTPProxy : 127.0.0.1
  HTTPSEnable : 1
  HTTPSPort : 7891
  HTTPSProxy : 127.0.0.1
  SOCKSEnable : 1
  SOCKSPort : 7892
  SOCKSProxy : ::1
}
`
	snap := parseScutilProxyOutput(raw)
	// HTTPSProxy takes priority and normalizes to HTTP CONNECT scheme (http://), not https://
	if got := resolveOSProxyForHost(snap, "imap.gmail.com"); got != "http://127.0.0.1:7891" {
		t.Fatalf("resolveOSProxyForHost(imap.gmail.com) = %q, want http://127.0.0.1:7891", got)
	}
	// ExcludeSimpleHostnames bypasses single-label intranet hostnames
	if got := resolveOSProxyForHost(snap, "mailhost"); got != "" {
		t.Fatalf("simple hostname should bypass proxy, got %q", got)
	}
	// ExceptionsList wildcard & CIDR respected
	if got := resolveOSProxyForHost(snap, "mail.corp.internal"); got != "" {
		t.Fatalf("wildcard exception should bypass proxy, got %q", got)
	}
	if got := resolveOSProxyForHost(snap, "10.20.1.5"); got != "" {
		t.Fatalf("private/CIDR host should bypass proxy, got %q", got)
	}

	// SOCKS-only with IPv6 literal + PAC enabled must use SOCKS5 and ignore PAC
	socksOnly := `
<dictionary> {
  ProxyAutoConfigEnable : 1
  ProxyAutoConfigURLString : http://127.0.0.1:8888/proxy.pac
  HTTPSEnable : 0
  HTTPEnable : 0
  SOCKSEnable : 1
  SOCKSPort : 1080
  SOCKSProxy : ::1
}
`
	snap2 := parseScutilProxyOutput(socksOnly)
	if got := resolveOSProxyForHost(snap2, "login.microsoftonline.com"); got != "socks5://[::1]:1080" {
		t.Fatalf("SOCKS5 IPv6 fallback = %q, want socks5://[::1]:1080", got)
	}

	// PAC-only must NOT be misclassified as a static proxy
	pacOnly := `
<dictionary> {
  ProxyAutoConfigEnable : 1
  ProxyAutoConfigURLString : http://127.0.0.1:8888/proxy.pac
  HTTPSEnable : 0
  HTTPEnable : 0
  SOCKSEnable : 0
}
`
	if got := resolveOSProxyForHost(parseScutilProxyOutput(pacOnly), "imap.gmail.com"); got != "" {
		t.Fatalf("PAC-only config should return empty static proxy, got %q", got)
	}

	// Conflicting __SCOPED__ per-interface dictionaries must NOT clobber root global proxy or ExceptionsList.
	scopedConflict := `
<dictionary> {
  ExceptionsList : <array> {
    0 : *.corp.local
  }
  HTTPEnable : 1
  HTTPPort : 7890
  HTTPProxy : 127.0.0.1
  __SCOPED__ : <dictionary> {
    en0 : <dictionary> {
      HTTPEnable : 0
      HTTPSEnable : 1
      HTTPSPort : 9999
      HTTPSProxy : 192.0.2.99
      ExceptionsList : <array> {
        0 : imap.gmail.com
      }
    }
  }
}
`
	snapScoped := parseScutilProxyOutput(scopedConflict)
	if got := resolveOSProxyForHost(snapScoped, "imap.gmail.com"); got != "http://127.0.0.1:7890" {
		t.Fatalf("__SCOPED__ must not override global proxy or root ExceptionsList: got %q", got)
	}
	if got := resolveOSProxyForHost(snapScoped, "box.corp.local"); got != "" {
		t.Fatalf("root ExceptionsList should still bypass, got %q", got)
	}

	// Scoped-only (no global proxy enabled) must return empty instead of leaking a single interface's proxy.
	scopedOnly := `
<dictionary> {
  __SCOPED__ : <dictionary> {
    utun4 : <dictionary> {
      HTTPSEnable : 1
      HTTPSPort : 8080
      HTTPSProxy : 10.10.0.1
    }
  }
}
`
	if got := resolveOSProxyForHost(parseScutilProxyOutput(scopedOnly), "imap.gmail.com"); got != "" {
		t.Fatalf("scoped-only proxy must not be treated as global proxy, got %q", got)
	}
}

func TestParseGnomeListRecursively(t *testing.T) {
	manual := `
org.gnome.system.proxy mode 'manual'
org.gnome.system.proxy ignore-hosts ['localhost', '127.0.0.0/8', '*.intranet.lan']
org.gnome.system.proxy.http host '127.0.0.1'
org.gnome.system.proxy.http port 7890
org.gnome.system.proxy.https host '127.0.0.1'
org.gnome.system.proxy.https port 7890
org.gnome.system.proxy.socks host ''
org.gnome.system.proxy.socks port 0
`
	snap := parseGnomeListRecursively(manual)
	if got := resolveOSProxyForHost(snap, "imap.gmail.com"); got != "http://127.0.0.1:7890" {
		t.Fatalf("GNOME manual proxy = %q, want http://127.0.0.1:7890", got)
	}
	if got := resolveOSProxyForHost(snap, "smtp.intranet.lan"); got != "" {
		t.Fatalf("GNOME ignore-hosts bypass failed, got %q", got)
	}

	// mode='none' must return empty even if old host/port strings linger in dconf
	disabled := `
org.gnome.system.proxy mode 'none'
org.gnome.system.proxy.https host '127.0.0.1'
org.gnome.system.proxy.https port 7890
`
	if got := resolveOSProxyForHost(parseGnomeListRecursively(disabled), "imap.gmail.com"); got != "" {
		t.Fatalf("GNOME mode=none should ignore stale host/port, got %q", got)
	}

	// mode='auto' (PAC) must not be treated as static proxy
	pac := `
org.gnome.system.proxy mode 'auto'
org.gnome.system.proxy autoconfig-url 'http://127.0.0.1/wpad.dat'
org.gnome.system.proxy.socks host '127.0.0.1'
org.gnome.system.proxy.socks port 1080
`
	if got := resolveOSProxyForHost(parseGnomeListRecursively(pac), "imap.gmail.com"); got != "" {
		t.Fatalf("GNOME mode=auto should return empty, got %q", got)
	}
}

func TestCachedOSProxyReaderCoalescesAndCachesFailures(t *testing.T) {
	now := time.Date(2026, 12, 30, 12, 0, 0, 0, time.UTC)
	cache := newCachedOSProxyReader(5 * time.Second)
	cache.now = func() time.Time { return now }

	var calls atomic.Int32
	started := make(chan struct{})
	release := make(chan struct{})

	const workers = 8
	var wg sync.WaitGroup
	results := make([]osProxySnapshot, workers)
	for i := 0; i < workers; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			results[idx] = cache.Get(func() osProxySnapshot {
				if calls.Add(1) == 1 {
					close(started)
					<-release
				}
				return osProxySnapshot{httpsProxy: "http://127.0.0.1:7890"}
			})
		}(i)
	}

	<-started
	time.Sleep(15 * time.Millisecond)
	close(release)
	wg.Wait()

	if got := calls.Load(); got != 1 {
		t.Fatalf("expected 1 coalesced fetch across %d concurrent callers, got %d", workers, got)
	}
	for i, r := range results {
		if r.httpsProxy != "http://127.0.0.1:7890" {
			t.Fatalf("worker %d got %+v", i, r)
		}
	}

	// Within TTL, cached snapshot (even empty on failure) avoids re-fetching
	now = now.Add(6 * time.Second)
	empty := cache.Get(func() osProxySnapshot {
		calls.Add(1)
		return osProxySnapshot{}
	})
	if empty.httpsProxy != "" || calls.Load() != 2 {
		t.Fatalf("expected refresh after TTL, calls=%d snap=%+v", calls.Load(), empty)
	}
	_ = cache.Get(func() osProxySnapshot {
		calls.Add(1)
		return osProxySnapshot{httpProxy: "should-not-run"}
	})
	if calls.Load() != 2 {
		t.Fatalf("empty/failed snapshot should remain cached within TTL, calls=%d", calls.Load())
	}
}
