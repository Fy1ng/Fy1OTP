//go:build linux

package desktop

import (
	"context"
	"os"
	"os/exec"
	"strings"
	"time"
)

func isGenuineX11Session() bool {
	sessionType := strings.ToLower(strings.TrimSpace(os.Getenv("XDG_SESSION_TYPE")))
	if sessionType == "wayland" {
		return false
	}
	if sessionType == "x11" {
		return strings.TrimSpace(os.Getenv("DISPLAY")) != ""
	}
	// If XDG_SESSION_TYPE is unset, only treat as X11 when DISPLAY is set and WAYLAND_DISPLAY is absent.
	return strings.TrimSpace(os.Getenv("DISPLAY")) != "" && strings.TrimSpace(os.Getenv("WAYLAND_DISPLAY")) == ""
}

// InspectForegroundWindow inspects the foreground X11 browser window with a strict 250ms shared timeout.
// On Wayland (which intentionally blocks global window snooping), returns empty immediately (0ms),
// relying on Wails main-window focus tracking for main-window suppression and failing open otherwise.
func InspectForegroundWindow(_ uintptr) ForegroundInfo {
	if !isGenuineX11Session() {
		return ForegroundInfo{}
	}
	xpropPath, err := exec.LookPath("xprop")
	if err != nil {
		return ForegroundInfo{}
	}

	ctx, cancel := context.WithTimeout(context.Background(), 250*time.Millisecond)
	defer cancel()

	rootOut, err := exec.CommandContext(ctx, xpropPath, "-root", "_NET_ACTIVE_WINDOW").Output()
	if err != nil {
		return ForegroundInfo{}
	}
	winID := ParseXpropActiveWindowID(string(rootOut))
	if winID == "" {
		return ForegroundInfo{}
	}

	clsOut, err := exec.CommandContext(ctx, xpropPath, "-id", winID, "WM_CLASS").Output()
	if err != nil {
		return ForegroundInfo{}
	}
	fam, isBrowser := ClassifyLinuxWMClass(string(clsOut))
	return ForegroundInfo{
		IsBrowser:     isBrowser,
		BrowserFamily: fam,
		ProcessName:   strings.TrimSpace(string(clsOut)),
	}
}

// PositionAndRaiseTopMostNoActivate is unused on Linux.
func PositionAndRaiseTopMostNoActivate(_ uintptr, _ int) {}

// BlockToastBottomDemotion is unused on Linux.
func BlockToastBottomDemotion(_, _ uintptr) bool { return false }
