//go:build windows

package netutil

import (
	"strings"

	"golang.org/x/sys/windows/registry"
)

const internetSettingsRegPath = `Software\Microsoft\Windows\CurrentVersion\Internet Settings`

// Optional test hook allowing deterministic unit testing without modifying live HKCU registry.
var windowsProxyReaderOverride func() (enabled bool, proxyServer string, proxyOverride string)

func detectOSSystemProxy(host string) string {
	enabled, proxyServer, proxyOverride := readWindowsInternetSettingsProxy()
	if !enabled || strings.TrimSpace(proxyServer) == "" {
		return ""
	}
	if matchesBypassList(host, proxyOverride, ";") {
		return ""
	}
	return parseWindowsProxyServerString(proxyServer)
}

func readWindowsInternetSettingsProxy() (bool, string, string) {
	if windowsProxyReaderOverride != nil {
		return windowsProxyReaderOverride()
	}
	k, err := registry.OpenKey(registry.CURRENT_USER, internetSettingsRegPath, registry.QUERY_VALUE)
	if err != nil {
		return false, "", ""
	}
	defer k.Close()

	en, _, err := k.GetIntegerValue("ProxyEnable")
	if err != nil || en == 0 {
		return false, "", ""
	}
	server, _, _ := k.GetStringValue("ProxyServer")
	override, _, _ := k.GetStringValue("ProxyOverride")
	return true, server, override
}

// parseWindowsProxyServerString parses WinINET ProxyServer formats:
//   - "127.0.0.1:7890"
//   - "http://127.0.0.1:7890"
//   - "http=127.0.0.1:7890;https=127.0.0.1:7890;socks=127.0.0.1:7891"
func parseWindowsProxyServerString(raw string) string {
	s := strings.TrimSpace(raw)
	if s == "" {
		return ""
	}
	if !strings.Contains(s, "=") {
		return normalizeDetectedProxyURL(s)
	}

	var httpsCand, httpCand, socksCand string
	for _, part := range strings.Split(s, ";") {
		kv := strings.SplitN(strings.TrimSpace(part), "=", 2)
		if len(kv) != 2 {
			continue
		}
		k := strings.ToLower(strings.TrimSpace(kv[0]))
		v := strings.TrimSpace(kv[1])
		if v == "" {
			continue
		}
		switch k {
		case "https":
			httpsCand = normalizeDetectedProxyURL(v)
		case "http":
			httpCand = normalizeDetectedProxyURL(v)
		case "socks", "socks5":
			if !strings.Contains(v, "://") {
				v = "socks5://" + v
			}
			socksCand = normalizeDetectedProxyURL(v)
		}
	}
	if httpsCand != "" {
		return httpsCand
	}
	if httpCand != "" {
		return httpCand
	}
	return socksCand
}
