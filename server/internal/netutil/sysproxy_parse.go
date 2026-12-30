package netutil

import (
	"net"
	"strconv"
	"strings"
	"sync"
	"time"
)

type osProxySnapshot struct {
	httpProxy              string
	httpsProxy             string
	socksProxy             string
	bypassList             string
	bypassSep              string
	excludeSimpleHostnames bool
}

type cachedOSProxyReader struct {
	ttl time.Duration
	now func() time.Time

	mu        sync.Mutex
	inFlight  bool
	waitCh    chan struct{}
	hasCached bool
	cachedAt  time.Time
	cached    osProxySnapshot
}

func newCachedOSProxyReader(ttl time.Duration) *cachedOSProxyReader {
	return &cachedOSProxyReader{
		ttl: ttl,
		now: time.Now,
	}
}

// Get returns a recently cached OS proxy snapshot (including cached empty/failed probes),
// coalescing concurrent refreshes so bursts of upstream dials never spawn subprocess storms.
func (c *cachedOSProxyReader) Get(fetch func() osProxySnapshot) osProxySnapshot {
	for {
		c.mu.Lock()
		if c.hasCached && c.now().Sub(c.cachedAt) < c.ttl {
			snap := c.cached
			c.mu.Unlock()
			return snap
		}
		if c.inFlight {
			ch := c.waitCh
			c.mu.Unlock()
			<-ch
			continue
		}
		c.inFlight = true
		ch := make(chan struct{})
		c.waitCh = ch
		c.mu.Unlock()

		snap := fetch()

		c.mu.Lock()
		c.cached = snap
		c.cachedAt = c.now()
		c.hasCached = true
		c.inFlight = false
		c.waitCh = nil
		close(ch)
		c.mu.Unlock()
		return snap
	}
}

// resolveOSProxyForHost evaluates target host bypass rules against a raw OS proxy snapshot.
func resolveOSProxyForHost(snap osProxySnapshot, host string) string {
	h := StripHostPort(host)
	if h == "" || IsLocalOrPrivateHost(h) {
		return ""
	}
	if snap.excludeSimpleHostnames && !strings.Contains(h, ".") && net.ParseIP(h) == nil {
		return ""
	}
	if snap.bypassList != "" {
		sep := snap.bypassSep
		if sep == "" {
			sep = ","
		}
		if matchesBypassList(h, snap.bypassList, sep) {
			return ""
		}
	}
	if snap.httpsProxy != "" {
		return snap.httpsProxy
	}
	if snap.httpProxy != "" {
		return snap.httpProxy
	}
	return snap.socksProxy
}

func formatProxyHostPort(scheme, rawHost, rawPort string) string {
	h := strings.TrimSpace(strings.Trim(rawHost, "'\"[]"))
	if h == "" {
		return ""
	}
	p, err := strconv.Atoi(strings.TrimSpace(rawPort))
	if err != nil || p <= 0 || p > 65535 {
		return ""
	}
	return normalizeDetectedProxyURL(scheme + "://" + net.JoinHostPort(h, strconv.Itoa(p)))
}

// parseScutilProxyOutput parses macOS `scutil --proxy` output into a raw osProxySnapshot.
// Strictly reads ONLY the root dictionary (depth == 1) and its direct ExceptionsList array (depth == 2),
// ignoring nested per-interface `__SCOPED__` dictionaries so VPN/secondary interfaces never clobber global config.
// Note: macOS HTTPSProxy/HTTPSPort is an HTTP CONNECT proxy for HTTPS traffic (not a TLS proxy),
// so it normalizes to `http://host:port`. PAC-only settings (ProxyAutoConfigEnable) are ignored
// rather than misclassified as static proxies.
func parseScutilProxyOutput(raw string) osProxySnapshot {
	var (
		httpEnable, httpsEnable, socksEnable bool
		httpHost, httpPort                   string
		httpsHost, httpsPort                 string
		socksHost, socksPort                 string
		excludeSimple                        bool
		exceptions                           []string
		depth                                int
		inRootExceptions                     bool
	)

	for _, rawLine := range strings.Split(raw, "\n") {
		line := strings.TrimSpace(rawLine)
		if line == "" {
			continue
		}

		opens := strings.Count(line, "{")
		closes := strings.Count(line, "}")

		if inRootExceptions {
			if depth == 2 && closes > 0 && opens == 0 {
				inRootExceptions = false
				depth -= closes
				if depth < 0 {
					depth = 0
				}
				continue
			}
			if depth == 2 {
				if idx := strings.Index(line, ":"); idx >= 0 {
					val := strings.TrimSpace(line[idx+1:])
					if val != "" {
						exceptions = append(exceptions, val)
					}
				}
			}
			depth += opens - closes
			if depth < 2 {
				inRootExceptions = false
			}
			if depth < 0 {
				depth = 0
			}
			continue
		}

		if depth == 1 && opens == 0 && closes == 0 {
			if idx := strings.Index(line, ":"); idx >= 0 {
				key := strings.TrimSpace(line[:idx])
				val := strings.TrimSpace(line[idx+1:])
				switch key {
				case "ExcludeSimpleHostnames":
					excludeSimple = val == "1"
				case "HTTPEnable":
					httpEnable = val == "1"
				case "HTTPProxy":
					httpHost = val
				case "HTTPPort":
					httpPort = val
				case "HTTPSEnable":
					httpsEnable = val == "1"
				case "HTTPSProxy":
					httpsHost = val
				case "HTTPSPort":
					httpsPort = val
				case "SOCKSEnable":
					socksEnable = val == "1"
				case "SOCKSProxy":
					socksHost = val
				case "SOCKSPort":
					socksPort = val
				}
			}
			continue
		}

		if depth == 1 && opens > 0 && closes == 0 {
			if idx := strings.Index(line, ":"); idx >= 0 {
				key := strings.TrimSpace(line[:idx])
				if key == "ExceptionsList" {
					inRootExceptions = true
				}
			}
		}

		depth += opens - closes
		if depth < 0 {
			depth = 0
		}
	}

	snap := osProxySnapshot{
		bypassList:             strings.Join(exceptions, ","),
		bypassSep:              ",",
		excludeSimpleHostnames: excludeSimple,
	}
	if httpsEnable {
		snap.httpsProxy = formatProxyHostPort("http", httpsHost, httpsPort)
	}
	if httpEnable {
		snap.httpProxy = formatProxyHostPort("http", httpHost, httpPort)
	}
	if socksEnable {
		snap.socksProxy = formatProxyHostPort("socks5", socksHost, socksPort)
	}
	return snap
}

// parseGnomeListRecursively parses the single-command output of:
// `gsettings list-recursively org.gnome.system.proxy`
// into a raw osProxySnapshot. Only mode='manual' produces static proxy endpoints.
func parseGnomeListRecursively(raw string) osProxySnapshot {
	var (
		mode                 string
		httpsHost, httpsPort string
		httpHost, httpPort   string
		socksHost, socksPort string
		ignoreHostsRaw       string
	)

	for _, rawLine := range strings.Split(raw, "\n") {
		line := strings.TrimSpace(rawLine)
		if line == "" {
			continue
		}
		// Format: "<schema> <key> <gvariant value...>"
		fields := strings.SplitN(line, " ", 3)
		if len(fields) < 3 {
			continue
		}
		schema, key, val := fields[0], fields[1], strings.TrimSpace(fields[2])
		switch schema {
		case "org.gnome.system.proxy":
			switch key {
			case "mode":
				mode = unquoteGVariantString(val)
			case "ignore-hosts":
				ignoreHostsRaw = val
			}
		case "org.gnome.system.proxy.https":
			switch key {
			case "host":
				httpsHost = unquoteGVariantString(val)
			case "port":
				httpsPort = val
			}
		case "org.gnome.system.proxy.http":
			switch key {
			case "host":
				httpHost = unquoteGVariantString(val)
			case "port":
				httpPort = val
			}
		case "org.gnome.system.proxy.socks":
			switch key {
			case "host":
				socksHost = unquoteGVariantString(val)
			case "port":
				socksPort = val
			}
		}
	}

	if !strings.EqualFold(mode, "manual") {
		return osProxySnapshot{}
	}

	return osProxySnapshot{
		httpsProxy: formatProxyHostPort("http", httpsHost, httpsPort),
		httpProxy:  formatProxyHostPort("http", httpHost, httpPort),
		socksProxy: formatProxyHostPort("socks5", socksHost, socksPort),
		bypassList: strings.Join(parseGVariantStringArray(ignoreHostsRaw), ","),
		bypassSep:  ",",
	}
}

func unquoteGVariantString(raw string) string {
	s := strings.TrimSpace(raw)
	if len(s) >= 2 && ((s[0] == '\'' && s[len(s)-1] == '\'') || (s[0] == '"' && s[len(s)-1] == '"')) {
		s = s[1 : len(s)-1]
	}
	return strings.TrimSpace(s)
}

func parseGVariantStringArray(raw string) []string {
	s := strings.TrimSpace(raw)
	if idx := strings.IndexByte(s, '['); idx >= 0 {
		s = s[idx+1:]
	}
	if idx := strings.LastIndexByte(s, ']'); idx >= 0 {
		s = s[:idx]
	}
	s = strings.TrimSpace(s)
	if s == "" {
		return nil
	}
	var out []string
	for _, part := range strings.Split(s, ",") {
		if item := unquoteGVariantString(part); item != "" {
			out = append(out, item)
		}
	}
	return out
}
