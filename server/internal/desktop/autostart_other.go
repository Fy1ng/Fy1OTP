//go:build !windows

package desktop

import (
	"fmt"
	"os"
	"path/filepath"
	"runtime"
)

// SetAutoStart manages autostart on Linux (XDG .desktop) and macOS (LaunchAgent plist).
func SetAutoStart(enabled bool) error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	home, err := os.UserHomeDir()
	if err != nil {
		return err
	}

	if runtime.GOOS == "darwin" {
		dir := filepath.Join(home, "Library", "LaunchAgents")
		p := filepath.Join(dir, "com.fy1ng.fy1otp.plist")
		if !enabled {
			_ = os.Remove(p)
			return nil
		}
		if err := os.MkdirAll(dir, 0o755); err != nil {
			return err
		}
		plist := fmt.Sprintf(`<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>Label</key><string>com.fy1ng.fy1otp</string>
<key>ProgramArguments</key><array><string>%s</string><string>--start-hidden</string></array>
<key>RunAtLoad</key><true/>
</dict></plist>
`, exe)
		return os.WriteFile(p, []byte(plist), 0o644)
	}

	// Linux XDG autostart
	dir := filepath.Join(home, ".config", "autostart")
	p := filepath.Join(dir, "fy1otp.desktop")
	if !enabled {
		_ = os.Remove(p)
		return nil
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	desktopEntry := fmt.Sprintf(`[Desktop Entry]
Type=Application
Name=Fy1OTP
Exec="%s" --start-hidden
X-GNOME-Autostart-enabled=true
`, exe)
	return os.WriteFile(p, []byte(desktopEntry), 0o644)
}

func GetAutoStart() bool {
	home, err := os.UserHomeDir()
	if err != nil {
		return false
	}
	if runtime.GOOS == "darwin" {
		_, err := os.Stat(filepath.Join(home, "Library", "LaunchAgents", "com.fy1ng.fy1otp.plist"))
		return err == nil
	}
	_, err = os.Stat(filepath.Join(home, ".config", "autostart", "fy1otp.desktop"))
	return err == nil
}
