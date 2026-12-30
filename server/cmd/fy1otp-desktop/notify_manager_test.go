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

type fakeNamedWindow struct {
	application.Window
	name string
}

func (f fakeNamedWindow) Name() string { return f.name }

func TestHandleRawMessageCapturesReadyBeforeToastWinAssigned(t *testing.T) {
	bridge := "http://127.0.0.1:54321"
	mgr := &notifyManager{
		bridgeOrigin: bridge,
		sentNative:   make(map[string]nativeToastRef),
	}

	trustedOrigin := &application.OriginInfo{
		Origin:      bridge + "/?view=desktop-toast",
		TopOrigin:   bridge + "/?view=desktop-toast",
		IsMainFrame: false,
	}

	// Untrusted window name must NEVER mark toastReady even when toastWin is nil.
	mgr.HandleRawMessage(fakeNamedWindow{name: "main"}, "fy1otp:toast:ready", trustedOrigin)
	if mgr.toastReady {
		t.Fatalf("non-toast window must not set toastReady")
	}

	// Untrusted foreign origin on otp-toast must NEVER mark toastReady.
	mgr.HandleRawMessage(fakeNamedWindow{name: "otp-toast"}, "fy1otp:toast:ready", &application.OriginInfo{
		Origin:      "https://evil.example/?view=desktop-toast",
		TopOrigin:   "https://evil.example/?view=desktop-toast",
		IsMainFrame: true,
	})
	if mgr.toastReady {
		t.Fatalf("foreign origin must not set toastReady")
	}

	// Cold-start race: WebView2 sends "fy1otp:toast:ready" from "otp-toast" while ensureToastWindow()
	// is still returning from NewWithOptions() (m.toastWin == nil). Must latch toastReady=true!
	mgr.HandleRawMessage(fakeNamedWindow{name: "otp-toast"}, "fy1otp:toast:ready", trustedOrigin)
	if !mgr.toastReady {
		t.Fatalf("ready signal from otp-toast before toastWin assignment was dropped (causes sound-only, never-showing toast)")
	}
}

func TestHandleRawMessageDropsForeignOrEarlyActions(t *testing.T) {
	bridge := "http://127.0.0.1:54321"
	mgr := &notifyManager{
		bridgeOrigin: bridge,
		activeToast: &activeToastState{
			version: 1,
			entry:   otp.Entry{ID: "otp-1"},
		},
		sentNative: make(map[string]nativeToastRef),
	}
	trustedOrigin := &application.OriginInfo{
		Origin:      bridge + "/?view=desktop-toast",
		TopOrigin:   bridge + "/?view=desktop-toast",
		IsMainFrame: false,
	}

	// Actions before toastWin is mounted must be ignored cleanly without dismissing activeToast.
	mgr.HandleRawMessage(fakeNamedWindow{name: "otp-toast"}, `fy1otp:toast:action:{"action":"close","version":1,"id":"otp-1"}`, trustedOrigin)
	if mgr.activeToast == nil {
		t.Fatalf("action before toastWin mount should be ignored")
	}
}

func TestClaimToastPresentationSoundOnceAndStaleGuard(t *testing.T) {
	tw := &application.WebviewWindow{}
	now := time.Now().UTC()
	st := &activeToastState{
		version:   3,
		epoch:     1,
		entry:     otp.Entry{ID: "otp-3", Code: "384920", ExpiresAt: now.Add(2 * time.Minute)},
		playSound: true,
	}
	mgr := &notifyManager{
		toastWin:    tw,
		toastReady:  true,
		activeToast: st,
		sentNative:  make(map[string]nativeToastRef),
	}

	// 1. First presentation claims active state and plays chime once.
	live1, ok1, sound1 := mgr.claimToastPresentation(tw, *st)
	if !ok1 || !sound1 || live1.entry.Code != "384920" {
		t.Fatalf("first presentation should succeed with sound=true, got ok=%v sound=%v code=%q", ok1, sound1, live1.entry.Code)
	}

	// 2. Idempotent cold-start re-presentation (e.g. WebViewNavigationCompleted) succeeds WITHOUT replaying sound.
	live2, ok2, sound2 := mgr.claimToastPresentation(tw, *st)
	if !ok2 || sound2 || live2.entry.Code != "384920" {
		t.Fatalf("second re-presentation must succeed with sound=false, got ok=%v sound=%v", ok2, sound2)
	}

	// 3. Stale version or epoch must be rejected with zero sound.
	staleSnap := *st
	staleSnap.version = 2
	if _, ok, sound := mgr.claimToastPresentation(tw, staleSnap); ok || sound {
		t.Fatalf("stale version must be rejected, got ok=%v sound=%v", ok, sound)
	}

	// 4. Expired non-test entry must be rejected with zero sound.
	expSt := &activeToastState{
		version:   4,
		epoch:     1,
		entry:     otp.Entry{ID: "otp-4", Code: "112233", ExpiresAt: now.Add(-1 * time.Second)},
		playSound: true,
	}
	mgr.activeToast = expSt
	if _, ok, sound := mgr.claimToastPresentation(tw, *expSt); ok || sound {
		t.Fatalf("expired non-test toast must not present or play sound, got ok=%v sound=%v", ok, sound)
	}

	// 5. Muted preference must present cleanly with sound=false.
	mutedSt := &activeToastState{
		version:   5,
		epoch:     1,
		entry:     otp.Entry{ID: "otp-5", Code: "998877", ExpiresAt: now.Add(2 * time.Minute)},
		playSound: false,
	}
	mgr.activeToast = mutedSt
	if _, ok, sound := mgr.claimToastPresentation(tw, *mutedSt); !ok || sound {
		t.Fatalf("muted toast should present with sound=false, got ok=%v sound=%v", ok, sound)
	}
}

func TestHandleToastNavigationCompletedRePresentsOnceOnly(t *testing.T) {
	tw := &application.WebviewWindow{}
	now := time.Now().UTC()
	presentCount := 0
	var lastSnap activeToastState
	mgr := &notifyManager{
		toastWin:   tw,
		toastReady: true,
		activeToast: &activeToastState{
			version:   7,
			epoch:     2,
			entry:     otp.Entry{ID: "otp-7", Code: "556677", ExpiresAt: now.Add(2 * time.Minute)},
			playSound: true,
		},
		sentNative: make(map[string]nativeToastRef),
		presentFn: func(w *application.WebviewWindow, snap activeToastState) {
			presentCount++
			lastSnap = snap
		},
	}

	mgr.handleToastNavigationCompleted()
	if presentCount != 1 || lastSnap.version != 7 {
		t.Fatalf("expected initial WebViewNavigationCompleted to trigger 1 re-present, got count=%d ver=%d", presentCount, lastSnap.version)
	}

	// Subsequent navigation events must NOT re-trigger presentation.
	mgr.handleToastNavigationCompleted()
	if presentCount != 1 {
		t.Fatalf("expected toastNavDone latch to prevent duplicate re-present, got count=%d", presentCount)
	}
}


