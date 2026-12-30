package desktop

import (
	"encoding/xml"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestParseEmbeddedChimeO3WAV(t *testing.T) {
	info, err := parseWAVPCM(ChimeO3WAVBytes())
	if err != nil {
		t.Fatalf("parseWAVPCM(chimeO3WAV) failed: %v", err)
	}
	if info.SampleRate != 48000 || info.Channels != 1 || info.BitsPerSample != 16 {
		t.Fatalf("unexpected embedded WAV params: %+v", info)
	}
	if len(info.PCM) < 4096 {
		t.Fatalf("expected substantial PCM payload, got %d bytes", len(info.PCM))
	}
	if _, err := parseWAVPCM([]byte("NOT_A_WAV")); err == nil {
		t.Fatalf("expected invalid header error")
	}
}

func TestClassifyMacBundleID(t *testing.T) {
	cases := []struct {
		id      string
		family  string
		browser bool
	}{
		{"com.google.Chrome", "chrome", true},
		{"com.google.Chrome.canary", "chrome", true},
		{"com.microsoft.edgemac", "edge", true},
		{"org.mozilla.firefox", "firefox", true},
		{"org.mozilla.firefoxdeveloperedition", "firefox", true},
		{"app.zen-browser.zen", "firefox", true},
		{"com.brave.Browser", "brave", true},
		{"com.vivaldi.Vivaldi", "vivaldi", true},
		{"com.operasoftware.Opera", "opera", true},
		{"company.thebrowser.Browser", "arc", true},
		{"com.apple.Safari", "safari", true},
		{"com.apple.Terminal", "", false},
		{"", "", false},
	}
	for _, tc := range cases {
		fam, ok := ClassifyMacBundleID(tc.id)
		if fam != tc.family || ok != tc.browser {
			t.Fatalf("ClassifyMacBundleID(%q) = (%q, %v), want (%q, %v)", tc.id, fam, ok, tc.family, tc.browser)
		}
	}
}

func TestXpropParsers(t *testing.T) {
	if got := ParseXpropActiveWindowID("_NET_ACTIVE_WINDOW(WINDOW): window id # 0x3a00007\n"); got != "0x3a00007" {
		t.Fatalf("ParseXpropActiveWindowID = %q", got)
	}
	if got := ParseXpropActiveWindowID("_NET_ACTIVE_WINDOW(WINDOW): window id # 0x0\n"); got != "" {
		t.Fatalf("0x0 should be rejected, got %q", got)
	}
	if got := ParseXpropActiveWindowID("not found"); got != "" {
		t.Fatalf("invalid output should return empty, got %q", got)
	}

	wmCases := []struct {
		line    string
		family  string
		browser bool
	}{
		{`WM_CLASS(STRING) = "Navigator", "firefox"`, "firefox", true},
		{`WM_CLASS(STRING) = "google-chrome", "Google-chrome"`, "chrome", true},
		{`WM_CLASS(STRING) = "microsoft-edge", "Microsoft-edge"`, "edge", true},
		{`WM_CLASS(STRING) = "brave-browser", "Brave-browser"`, "brave", true},
		{`WM_CLASS(STRING) = "gnome-terminal-server", "Gnome-terminal"`, "", false},
	}
	for _, tc := range wmCases {
		fam, ok := ClassifyLinuxWMClass(tc.line)
		if fam != tc.family || ok != tc.browser {
			t.Fatalf("ClassifyLinuxWMClass(%q) = (%q, %v), want (%q, %v)", tc.line, fam, ok, tc.family, tc.browser)
		}
	}
}

func TestAutostartFormattersAndPlatformCapabilities(t *testing.T) {
	if !SupportsCustomToast("windows") || !SupportsCustomToast("darwin") || SupportsCustomToast("linux") {
		t.Fatalf("SupportsCustomToast contract mismatch")
	}
	if !SupportsCustomTitleBar("windows") || SupportsCustomTitleBar("darwin") || SupportsCustomTitleBar("linux") {
		t.Fatalf("SupportsCustomTitleBar contract mismatch")
	}

	// macOS plist rejects App Translocation ephemeral paths
	if _, err := FormatMacLaunchAgentPlist("/private/var/folders/xx/T/AppTranslocation/ABCD/d/Fy1OTP.app/Contents/MacOS/Fy1OTP"); err == nil {
		t.Fatalf("expected error for AppTranslocation path")
	}

	// macOS plist XML-escapes special characters and stays valid XML
	plist, err := FormatMacLaunchAgentPlist("/Applications/Fy1 & <OTP>.app/Contents/MacOS/Fy1OTP")
	if err != nil {
		t.Fatalf("FormatMacLaunchAgentPlist failed: %v", err)
	}
	if !strings.Contains(plist, "Fy1 &amp; &lt;OTP&gt;.app") {
		t.Fatalf("plist missing XML escaping:\n%s", plist)
	}
	var sink any
	if err := xml.Unmarshal([]byte(plist), &sink); err != nil {
		t.Fatalf("generated plist is not valid XML: %v", err)
	}

	// Linux AppImage resolution & FreeDesktop Exec escaping
	if got := ResolveLinuxAutostartExec("/tmp/.mount_Fy1OTP/usr/bin/fy1otp", "/home/u/Apps/Fy1OTP.AppImage"); got != "/home/u/Apps/Fy1OTP.AppImage" {
		t.Fatalf("ResolveLinuxAutostartExec = %q", got)
	}
	entry, err := FormatLinuxDesktopEntry(`/home/u/My Apps/Fy1%OTP$1 "v1"\bin`)
	if err != nil {
		t.Fatalf("FormatLinuxDesktopEntry failed: %v", err)
	}
	if !strings.Contains(entry, `Exec="/home/u/My Apps/Fy1%%OTP\\$1 \\"v1\\"\\\\bin" --start-hidden`) {
		t.Fatalf("unexpected desktop entry Exec line:\n%s", entry)
	}
}

func TestRemoveAutostartFiles(t *testing.T) {
	dir := t.TempDir()
	missing := filepath.Join(dir, "missing.plist")
	if err := removeAutostartFiles(missing, ""); err != nil {
		t.Fatalf("expected nil when removing missing file, got: %v", err)
	}

	primary := filepath.Join(dir, "primary.plist")
	if err := os.WriteFile(primary, []byte("ok"), 0o644); err != nil {
		t.Fatalf("write primary: %v", err)
	}
	if err := removeAutostartFiles(primary, missing); err != nil {
		t.Fatalf("expected nil removing existing primary + missing legacy, got: %v", err)
	}
	if _, err := os.Stat(primary); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expected primary removed, stat err = %v", err)
	}

	// Non-empty directory reliably fails os.Remove with a non-ErrNotExist error across OSes.
	unremovable := filepath.Join(dir, "blocked.plist")
	if err := os.Mkdir(unremovable, 0o755); err != nil {
		t.Fatalf("mkdir blocked: %v", err)
	}
	if err := os.WriteFile(filepath.Join(unremovable, "keep"), []byte("x"), 0o644); err != nil {
		t.Fatalf("write keep: %v", err)
	}
	legacy := filepath.Join(dir, "legacy.plist")
	if err := os.WriteFile(legacy, []byte("old"), 0o644); err != nil {
		t.Fatalf("write legacy: %v", err)
	}

	err := removeAutostartFiles(unremovable, legacy)
	if err == nil {
		t.Fatalf("expected non-nil error when autostart entry cannot be removed")
	}
	if errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expected non-ErrNotExist failure, got: %v", err)
	}
	if _, statErr := os.Stat(legacy); !errors.Is(statErr, os.ErrNotExist) {
		t.Fatalf("expected legacy file still cleaned up despite primary error, stat err = %v", statErr)
	}
}
