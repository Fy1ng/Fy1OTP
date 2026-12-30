package desktop

import (
	"bytes"
	"encoding/xml"
	"errors"
	"fmt"
	"os"
	"strings"
)

// SupportsCustomToast reports whether this OS supports Fy1OTP's independent non-activating floating
// WebView toast window. Linux GTK4/Wayland lacks reliable non-activating show, top-frame IPC origin
// metadata, and panel-aware global positioning in Wails v3.2.0, so Linux degrades honestly to native
// redacted OS notifications.
func SupportsCustomToast(goos string) bool {
	return strings.ToLower(strings.TrimSpace(goos)) != "linux"
}

// SupportsCustomTitleBar reports whether Fy1OTP renders its custom right-aligned window control bar.
// macOS uses native top-left traffic lights (MacTitleBarHiddenInset) and Linux uses native GTK decorations.
func SupportsCustomTitleBar(goos string) bool {
	return strings.ToLower(strings.TrimSpace(goos)) == "windows"
}

// ClassifyMacBundleID classifies a macOS NSRunningApplication bundle identifier into Fy1OTP's
// normalized browser family token matched against loopback browser extension presence frames.
func ClassifyMacBundleID(bundleID string) (family string, isBrowser bool) {
	id := strings.ToLower(strings.TrimSpace(bundleID))
	if id == "" {
		return "", false
	}
	switch {
	case id == "com.google.chrome" || strings.HasPrefix(id, "com.google.chrome."):
		return "chrome", true
	case id == "com.microsoft.edgemac" || strings.HasPrefix(id, "com.microsoft.edgemac."):
		return "edge", true
	case id == "org.mozilla.firefox" || strings.HasPrefix(id, "org.mozilla.firefox") ||
		id == "org.mozilla.nightly" || id == "app.zen-browser.zen" ||
		id == "io.gitlab.librewolf-community.librewolf" || id == "one.ablaze.floorp":
		return "firefox", true
	case id == "com.brave.browser" || strings.HasPrefix(id, "com.brave.browser."):
		return "brave", true
	case id == "com.vivaldi.vivaldi" || strings.HasPrefix(id, "com.vivaldi.vivaldi."):
		return "vivaldi", true
	case id == "com.operasoftware.opera" || strings.HasPrefix(id, "com.operasoftware.opera"):
		return "opera", true
	case id == "company.thebrowser.browser" || id == "company.thebrowser.dia":
		return "arc", true
	case id == "org.chromium.chromium":
		return "chromium", true
	case id == "com.apple.safari" || id == "com.apple.safaritechnologypreview":
		return "safari", true
	default:
		return "", false
	}
}

// ParseXpropActiveWindowID extracts a non-zero X11 window hex ID from `xprop -root _NET_ACTIVE_WINDOW`.
func ParseXpropActiveWindowID(raw string) string {
	idx := strings.LastIndex(raw, "#")
	if idx < 0 {
		return ""
	}
	tail := strings.TrimSpace(raw[idx+1:])
	if comma := strings.IndexByte(tail, ','); comma >= 0 {
		tail = strings.TrimSpace(tail[:comma])
	}
	low := strings.ToLower(tail)
	if !strings.HasPrefix(low, "0x") || len(low) <= 2 || low == "0x0" {
		return ""
	}
	for _, r := range low[2:] {
		if !((r >= '0' && r <= '9') || (r >= 'a' && r <= 'f')) {
			return ""
		}
	}
	return low
}

// ClassifyLinuxWMClass classifies an X11 `xprop -id <wid> WM_CLASS` output line into a browser family.
func ClassifyLinuxWMClass(wmClassOutput string) (family string, isBrowser bool) {
	eq := strings.IndexByte(wmClassOutput, '=')
	if eq < 0 {
		return "", false
	}
	rawTokens := strings.Split(wmClassOutput[eq+1:], ",")
	for _, tok := range rawTokens {
		clean := strings.ToLower(strings.TrimSpace(strings.Trim(tok, " \t\r\n\"'")))
		if clean == "" {
			continue
		}
		switch {
		case clean == "google-chrome" || clean == "google-chrome-beta" || clean == "google-chrome-unstable":
			return "chrome", true
		case clean == "microsoft-edge" || clean == "microsoft-edge-beta" || clean == "microsoft-edge-dev":
			return "edge", true
		case clean == "firefox" || clean == "firefox-esr" || clean == "firefoxdeveloperedition" ||
			clean == "zen" || clean == "zen-alpha" || clean == "librewolf" || clean == "floorp":
			return "firefox", true
		case clean == "brave-browser" || clean == "brave-browser-beta":
			return "brave", true
		case clean == "vivaldi-stable" || clean == "vivaldi-snapshot" || clean == "vivaldi":
			return "vivaldi", true
		case clean == "opera" || clean == "opera-beta":
			return "opera", true
		case clean == "chromium" || clean == "chromium-browser":
			return "chromium", true
		}
	}
	return "", false
}

// FormatMacLaunchAgentPlist generates a valid, XML-escaped LaunchAgent plist for macOS autostart.
// Rejects ephemeral macOS App Translocation paths so autostart never breaks after reboot.
func FormatMacLaunchAgentPlist(execPath string) (string, error) {
	clean := strings.TrimSpace(execPath)
	if clean == "" {
		return "", errors.New("无法定位当前应用可执行文件路径")
	}
	if strings.Contains(clean, "/AppTranslocation/") {
		return "", errors.New("当前应用正在 macOS 隔离临时路径运行，请先将 Fy1OTP.app 拖入「应用程序」文件夹后再开启开机自启")
	}
	var escaped bytes.Buffer
	if err := xml.EscapeText(&escaped, []byte(clean)); err != nil {
		return "", fmt.Errorf("转义启动路径失败: %w", err)
	}
	return fmt.Sprintf(`<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>Label</key>
	<string>io.github.fy1ng.fy1otp.desktop</string>
	<key>ProgramArguments</key>
	<array>
		<string>%s</string>
		<string>--start-hidden</string>
	</array>
	<key>RunAtLoad</key>
	<true/>
</dict>
</plist>
`, escaped.String()), nil
}

// ResolveLinuxAutostartExec returns the stable executable path for Linux autostart,
// preferring $APPIMAGE over ephemeral /tmp/.mount_* FUSE mount paths.
func ResolveLinuxAutostartExec(exePath, appImageEnv string) string {
	if ai := strings.TrimSpace(appImageEnv); ai != "" {
		return ai
	}
	return strings.TrimSpace(exePath)
}

// FormatLinuxDesktopEntry generates a FreeDesktop Desktop Entry 1.4 compliant autostart file
// with proper Exec quoting and field-code escaping (`%` -> `%%`).
func FormatLinuxDesktopEntry(execPath string) (string, error) {
	clean := strings.TrimSpace(execPath)
	if clean == "" {
		return "", errors.New("无法定位当前应用可执行文件路径")
	}
	if strings.ContainsAny(clean, "\r\n") {
		return "", errors.New("应用路径包含非法换行符")
	}
	// Per FreeDesktop Desktop Entry Spec 1.4:
	// 1. Inside double-quoted Exec arguments, escape `\`, `"`, `$`, and `` ` `` with a backslash.
	// 2. Escape literal `%` as `%%` so desktop launchers do not interpret it as a field code.
	// 3. Because Desktop Entry string values also interpret `\` escape sequences before Exec splitting,
	//    every literal backslash in Exec becomes `\\` first, then quoted-arg special chars get escaped.
	var b strings.Builder
	for _, r := range clean {
		switch r {
		case '\\':
			b.WriteString(`\\\\`)
		case '"', '$', '`':
			b.WriteString(`\\`)
			b.WriteRune(r)
		case '%':
			b.WriteString(`%%`)
		default:
			b.WriteRune(r)
		}
	}
	return fmt.Sprintf(`[Desktop Entry]
Type=Application
Name=Fy1OTP
Comment=Real-time SMS & Email OTP collector and relay
Exec="%s" --start-hidden
Icon=io.github.fy1ng.fy1otp
Terminal=false
X-GNOME-Autostart-enabled=true
`, b.String()), nil
}

// removeAutostartFiles deletes each autostart file path, ignoring os.ErrNotExist and returning
// the first real filesystem error while still attempting to clean up remaining paths.
func removeAutostartFiles(paths ...string) error {
	var firstErr error
	for _, p := range paths {
		if strings.TrimSpace(p) == "" {
			continue
		}
		if err := os.Remove(p); err != nil && !errors.Is(err, os.ErrNotExist) {
			if firstErr == nil {
				firstErr = err
			}
		}
	}
	return firstErr
}
