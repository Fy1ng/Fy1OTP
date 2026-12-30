//go:build !windows

package desktop

import (
	"os"
	"path/filepath"
	"runtime"
	"strings"
)

const (
	macLaunchAgentFilename = "io.github.fy1ng.fy1otp.desktop.plist"
	macLegacyPlistFilename = "com.fy1ng.fy1otp.plist"
	linuxAutostartFilename = "io.github.fy1ng.fy1otp.desktop"
	linuxLegacyFilename    = "fy1otp.desktop"
)

func linuxAutostartDir(home string) string {
	if xdg := strings.TrimSpace(os.Getenv("XDG_CONFIG_HOME")); xdg != "" {
		return filepath.Join(xdg, "autostart")
	}
	return filepath.Join(home, ".config", "autostart")
}

// SetAutoStart manages autostart on Linux (XDG .desktop honoring XDG_CONFIG_HOME & APPIMAGE)
// and macOS (XML-escaped LaunchAgent plist rejecting App Translocation ephemeral paths).
func SetAutoStart(enabled bool) error {
	home, err := os.UserHomeDir()
	if err != nil {
		return err
	}

	if runtime.GOOS == "darwin" {
		dir := filepath.Join(home, "Library", "LaunchAgents")
		p := filepath.Join(dir, macLaunchAgentFilename)
		legacy := filepath.Join(dir, macLegacyPlistFilename)
		if !enabled {
			return removeAutostartFiles(p, legacy)
		}
		exe, err := os.Executable()
		if err != nil {
			return err
		}
		if resolved, err := filepath.EvalSymlinks(exe); err == nil {
			exe = resolved
		}
		plist, err := FormatMacLaunchAgentPlist(exe)
		if err != nil {
			return err
		}
		if err := os.MkdirAll(dir, 0o755); err != nil {
			return err
		}
		if err := removeAutostartFiles(legacy); err != nil {
			return err
		}
		return os.WriteFile(p, []byte(plist), 0o644)
	}

	// Linux XDG autostart
	dir := linuxAutostartDir(home)
	p := filepath.Join(dir, linuxAutostartFilename)
	legacy := filepath.Join(dir, linuxLegacyFilename)
	if !enabled {
		return removeAutostartFiles(p, legacy)
	}
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	target := ResolveLinuxAutostartExec(exe, os.Getenv("APPIMAGE"))
	desktopEntry, err := FormatLinuxDesktopEntry(target)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	if err := removeAutostartFiles(legacy); err != nil {
		return err
	}
	return os.WriteFile(p, []byte(desktopEntry), 0o644)
}

func GetAutoStart() bool {
	home, err := os.UserHomeDir()
	if err != nil {
		return false
	}
	if runtime.GOOS == "darwin" {
		if _, err := os.Stat(filepath.Join(home, "Library", "LaunchAgents", macLaunchAgentFilename)); err == nil {
			return true
		}
		_, err := os.Stat(filepath.Join(home, "Library", "LaunchAgents", macLegacyPlistFilename))
		return err == nil
	}
	dir := linuxAutostartDir(home)
	if _, err := os.Stat(filepath.Join(dir, linuxAutostartFilename)); err == nil {
		return true
	}
	_, err = os.Stat(filepath.Join(dir, linuxLegacyFilename))
	return err == nil
}
