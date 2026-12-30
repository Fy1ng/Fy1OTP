package main

import (
	"strings"
	"testing"
	"time"

	"github.com/wailsapp/wails/v3/pkg/application"
	"github.com/wailsapp/wails/v3/pkg/services/notifications"

	"github.com/fy1ng/fy1otp/internal/otp"
)

func TestIsTrustedToastOriginWindowsAndIframeGuard(t *testing.T) {
	bridge := "http://127.0.0.1:54321"
	// Windows Wails v3.2.0 populates Origin + TopOrigin and leaves IsMainFrame=false -> MUST ALLOW exact main frame.
	if !isTrustedToastOrigin(&application.OriginInfo{
		Origin:      "http://127.0.0.1:54321/?view=desktop-toast",
		TopOrigin:   "http://127.0.0.1:54321/?view=desktop-toast",
		IsMainFrame: false,
	}, bridge) {
		t.Fatalf("expected Windows main-frame Origin==TopOrigin to be trusted")
	}

	// Subframe with different Origin vs TopOrigin -> MUST REJECT.
	if isTrustedToastOrigin(&application.OriginInfo{
		Origin:      "http://127.0.0.1:54321/iframe.html",
		TopOrigin:   "http://127.0.0.1:54321/?view=desktop-toast",
		IsMainFrame: false,
	}, bridge) {
		t.Fatalf("subframe Origin!=TopOrigin must be rejected")
	}

	// Different host/port origin -> MUST REJECT.
	if isTrustedToastOrigin(&application.OriginInfo{
		Origin:      "https://evil.example/?view=desktop-toast",
		TopOrigin:   "https://evil.example/?view=desktop-toast",
		IsMainFrame: true,
	}, bridge) {
		t.Fatalf("foreign origin must be rejected")
	}
}

func TestFilterCOMActivationArgs(t *testing.T) {
	filtered, pure := filterCOMActivationArgs([]string{"fy1otp-desktop.exe", "-Embedding"})
	if !pure || len(filtered) != 1 {
		t.Fatalf("expected pure COM cold launch for -Embedding, got pure=%v filtered=%v", pure, filtered)
	}

	filtered2, pure2 := filterCOMActivationArgs([]string{"fy1otp-desktop.exe", "-start-hidden"})
	if pure2 || len(filtered2) != 2 {
		t.Fatalf("normal flags must not be treated as COM cold launch: pure=%v filtered=%v", pure2, filtered2)
	}

	filtered3, pure3 := filterCOMActivationArgs([]string{"fy1otp-desktop.exe", "/embedding", "-start-hidden"})
	if pure3 || len(filtered3) != 2 || filtered3[1] != "-start-hidden" {
		t.Fatalf("expected /embedding stripped while preserving real flags: pure=%v filtered=%v", pure3, filtered3)
	}
}

func TestHandleNativeResponseIgnoresUnknownAndStaleNotifID(t *testing.T) {
	opened := false
	mgr := &notifyManager{
		openMainWindow: func() { opened = true },
		sentNative:     make(map[string]nativeToastRef),
	}

	// Unknown notifID for copy/read must be ignored cleanly (no panic, no main window pop).
	mgr.handleNativeResponse(notifications.NotificationResult{
		Response: notifications.NotificationResponse{
			ID:               "stale_notif_from_previous_run",
			ActionIdentifier: nativeActionCopy,
		},
	})
	if opened {
		t.Fatalf("stale copy action must not open main window")
	}

	// Clicking notification body (default action) opens main window.
	mgr.handleNativeResponse(notifications.NotificationResult{
		Response: notifications.NotificationResponse{
			ID:               "any_notif",
			ActionIdentifier: notifications.DefaultActionIdentifier,
		},
	})
	if !opened {
		t.Fatalf("default body click should open main window")
	}
}

func TestTrayTooltipNeverExposesPlaintextOTPOrIssuer(t *testing.T) {
	var tip string
	mgr := &notifyManager{
		setTrayTooltip: func(s string) { tip = s },
		sentNative:     make(map[string]nativeToastRef),
	}
	defer mgr.Close()

	mgr.updateTrayTooltipForOTP(otp.Entry{
		ID:        "otp-1",
		Code:      "749201",
		Issuer:    "SecretBank",
		ExpiresAt: time.Now().UTC().Add(5 * time.Minute),
	})
	if tip == "" {
		t.Fatalf("expected non-empty tray tooltip")
	}
	if strings.Contains(tip, "749201") || strings.Contains(tip, "SecretBank") {
		t.Fatalf("tray tooltip must NEVER leak plaintext OTP or issuer (D-Bus/hover privacy): got %q", tip)
	}
}
