package desktop

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/fy1ng/fy1otp/internal/api"
	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/otp"
)

func TestShouldNotifyMatrix(t *testing.T) {
	cases := []struct {
		name string
		in   NotifyPolicyInput
		want bool
	}{
		{
			name: "mode off always suppresses",
			in: NotifyPolicyInput{
				Mode:              config.NotifyModeOff,
				Trigger:           config.NotifyTriggerAlways,
				BypassSuppression: true,
			},
			want: false,
		},
		{
			name: "test preview bypasses main window suppression",
			in: NotifyPolicyInput{
				Mode:                 config.NotifyModeCustom,
				Trigger:              config.NotifyTriggerWhenNoOTPInput,
				BypassSuppression:    true,
				MainWindowForeground: true,
			},
			want: true,
		},
		{
			name: "main window foreground suppresses default",
			in: NotifyPolicyInput{
				Mode:                 config.NotifyModeCustom,
				Trigger:              config.NotifyTriggerWhenNoOTPInput,
				MainWindowForeground: true,
			},
			want: false,
		},
		{
			name: "main window foreground suppresses always trigger",
			in: NotifyPolicyInput{
				Mode:                 config.NotifyModeNative,
				Trigger:              config.NotifyTriggerAlways,
				MainWindowForeground: true,
			},
			want: false,
		},
		{
			name: "browser foreground with active OTP input suppresses default",
			in: NotifyPolicyInput{
				Mode:                     config.NotifyModeCustom,
				Trigger:                  config.NotifyTriggerWhenNoOTPInput,
				OSForegroundIsBrowser:    true,
				OSForegroundMinimized:    false,
				ExtensionReportsOtpFocus: true,
			},
			want: false,
		},
		{
			name: "browser foreground with active OTP input still notifies in always trigger",
			in: NotifyPolicyInput{
				Mode:                     config.NotifyModeCustom,
				Trigger:                  config.NotifyTriggerAlways,
				OSForegroundIsBrowser:    true,
				OSForegroundMinimized:    false,
				ExtensionReportsOtpFocus: true,
			},
			want: true,
		},
		{
			name: "browser foreground WITHOUT OTP input notifies",
			in: NotifyPolicyInput{
				Mode:                     config.NotifyModeCustom,
				Trigger:                  config.NotifyTriggerWhenNoOTPInput,
				OSForegroundIsBrowser:    true,
				OSForegroundMinimized:    false,
				ExtensionReportsOtpFocus: false,
			},
			want: true,
		},
		{
			name: "browser minimized notifies even if stale extension flag",
			in: NotifyPolicyInput{
				Mode:                     config.NotifyModeCustom,
				Trigger:                  config.NotifyTriggerWhenNoOTPInput,
				OSForegroundIsBrowser:    true,
				OSForegroundMinimized:    true,
				ExtensionReportsOtpFocus: true,
			},
			want: true,
		},
		{
			name: "non-browser app foreground notifies even if stale extension flag",
			in: NotifyPolicyInput{
				Mode:                     config.NotifyModeCustom,
				Trigger:                  config.NotifyTriggerWhenNoOTPInput,
				OSForegroundIsBrowser:    false,
				OSForegroundMinimized:    false,
				ExtensionReportsOtpFocus: true,
			},
			want: true,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got, reason := ShouldNotify(tc.in)
			if got != tc.want {
				t.Fatalf("ShouldNotify(%+v) = %v (%s), want %v", tc.in, got, reason, tc.want)
			}
		})
	}
}

func TestClassifyBrowserExe(t *testing.T) {
	if fam, ok := ClassifyBrowserExe(`C:\Program Files\Google\Chrome\Application\chrome.exe`); !ok || fam != "chrome" {
		t.Fatalf("expected chrome browser, got fam=%q ok=%v", fam, ok)
	}
	if fam, ok := ClassifyBrowserExe(`C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe`); !ok || fam != "edge" {
		t.Fatalf("expected edge browser, got fam=%q ok=%v", fam, ok)
	}
	if fam, ok := ClassifyBrowserExe(`C:\Users\Fy1ng\AppData\Local\Programs\Microsoft VS Code\Code.exe`); ok || fam != "" {
		t.Fatalf("expected non-browser for Code.exe, got fam=%q ok=%v", fam, ok)
	}
}

func TestNativeNotificationContentPrivacyInvariant(t *testing.T) {
	secret := "739204"
	entry := otp.Entry{
		ID:          "otp_1",
		Code:        secret,
		Channel:     "email",
		Issuer:      "EvilSender " + secret,
		SourceLabel: "Mailbox " + secret,
		Sender:      "noreply-" + secret + "@example.com",
	}

	title, body := NativeNotificationContent(entry, true)
	if strings.Contains(title, secret) || strings.Contains(body, secret) {
		t.Fatalf("privacy mode leaked OTP digits! title=%q body=%q", title, body)
	}
	if !strings.Contains(body, "邮箱验证码") {
		t.Fatalf("expected controlled email channel label in privacy body, got %q", body)
	}

	titlePlain, bodyPlain := NativeNotificationContent(entry, false)
	if !strings.Contains(bodyPlain, secret) || !strings.Contains(titlePlain, "EvilSender") {
		t.Fatalf("plaintext mode should include code and issuer, got title=%q body=%q", titlePlain, bodyPlain)
	}
}

func TestSafeToastWindowPosClamping(t *testing.T) {
	x, y := SafeToastWindowPos(0, 0, 1920, 1040, 368, 168, 16)
	if x != 1536 || y != 856 {
		t.Fatalf("unexpected 1080p bottom-right pos: (%d,%d)", x, y)
	}
	cx, cy := SafeToastWindowPos(100, 50, 300, 120, 368, 168, 16)
	if cx != 100 || cy != 50 {
		t.Fatalf("expected clamped workarea origin (100,50), got (%d,%d)", cx, cy)
	}
}

func TestEmbeddedChimeO3WAVValid(t *testing.T) {
	wav := ChimeO3WAVBytes()
	if len(wav) < 1024 {
		t.Fatalf("embedded O3 WAV too small: %d bytes", len(wav))
	}
	if string(wav[:4]) != "RIFF" || string(wav[8:12]) != "WAVE" {
		t.Fatalf("embedded O3 WAV missing RIFF/WAVE header")
	}
}

func TestLegacyDesktopPrefsUpgradePreservesPrivacyAndExplicitFalse(t *testing.T) {
	dir := t.TempDir()
	// Simulate pre-notification legacy desktop.json (missing all notify* fields).
	legacy := `{"version":1,"mode":"local","remoteUrl":"","startHidden":true,"autoStart":false}`
	if err := os.WriteFile(filepath.Join(dir, "desktop.json"), []byte(legacy), 0o600); err != nil {
		t.Fatalf("write legacy desktop.json: %v", err)
	}

	st, err := config.OpenDesktopPrefsStore(dir)
	if err != nil {
		t.Fatalf("open legacy prefs store: %v", err)
	}
	got := st.Get()
	if got.NotifyMode != config.NotifyModeCustom ||
		got.NotifyTrigger != config.NotifyTriggerWhenNoOTPInput ||
		got.NotifyDurationSec != 12 ||
		!got.NotifySound ||
		!got.NotifyHideCodeInNative ||
		!got.StartHidden {
		t.Fatalf("legacy upgrade did not preserve safe defaults: %+v", got)
	}

	// Explicitly disable sound, privacy shield, and set manual duration=0; reload must preserve false/0!
	if _, err := st.Update(func(p *config.DesktopPrefs) error {
		p.NotifySound = false
		p.NotifyHideCodeInNative = false
		p.NotifyDurationSec = 0
		p.NotifyMode = config.NotifyModeNative
		return nil
	}); err != nil {
		t.Fatalf("update prefs: %v", err)
	}

	st2, err := config.OpenDesktopPrefsStore(dir)
	if err != nil {
		t.Fatalf("re-open prefs store: %v", err)
	}
	got2 := st2.Get()
	if got2.NotifySound || got2.NotifyHideCodeInNative || got2.NotifyDurationSec != 0 || got2.NotifyMode != config.NotifyModeNative {
		t.Fatalf("explicit false/0 values were overwritten on reload: %+v", got2)
	}
}

func TestControllerLocalEpochMarkUsedAndBridgeNotifyPrefs(t *testing.T) {
	dir := t.TempDir()
	var (
		mu     sync.Mutex
		events []OTPEvent
	)
	// Use ephemeral port 0 so test never collides with live 18492 instance.
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("open server store: %v", err)
	}
	if _, err := cfgStore.Update(func(c *config.ServerConfig) error {
		c.ListenAddr = "127.0.0.1:0"
		return nil
	}); err != nil {
		t.Fatalf("set ephemeral listen addr: %v", err)
	}

	ctrl, err := NewControllerWithOptions(dir, nil, nil, ControllerOptions{
		SkipFirewallPrompt: true,
		OnOTPEvent: func(ev OTPEvent) {
			mu.Lock()
			events = append(events, ev)
			mu.Unlock()
		},
	})
	if err != nil {
		t.Fatalf("new controller: %v", err)
	}
	defer ctrl.Close()

	// Update notification prefs ONLY: must NOT bump targetEpoch (no server restart).
	epochBefore := ctrl.CurrentTargetEpoch()
	updateBody := `{"notifyMode":"native","notifyTrigger":"always","notifyDurationSec":20,"notifySound":false,"notifyHideCodeInNative":false}`
	req, _ := http.NewRequest(http.MethodPut, ctrl.BridgeURL()+"/_desktop/prefs", strings.NewReader(updateBody))
	req.Header.Set("Content-Type", "application/json")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("put prefs: %v", err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 updating notify prefs, got %d", resp.StatusCode)
	}
	if ctrl.CurrentTargetEpoch() != epochBefore {
		t.Fatalf("notification-only prefs update unexpectedly bumped targetEpoch")
	}

	// Test notify endpoint rejects cross-origin callers and forwards transient override WITHOUT mutating saved prefs.
	testCalled := false
	var gotOverride *TestNotifyPreviewPrefs
	ctrl.SetTestNotifyHandler(func(ov *TestNotifyPreviewPrefs) error {
		testCalled = true
		gotOverride = ov
		return nil
	})
	badReq, _ := http.NewRequest(http.MethodPost, ctrl.BridgeURL()+"/_desktop/notify/test", strings.NewReader(`{"notifyMode":"custom"}`))
	badReq.Header.Set("Origin", "https://evil.example")
	badResp, err := http.DefaultClient.Do(badReq)
	if err != nil {
		t.Fatalf("cross-origin test notify call: %v", err)
	}
	badResp.Body.Close()
	if badResp.StatusCode != http.StatusForbidden || testCalled {
		t.Fatalf("expected 403 for cross-origin test notify, got %d called=%v", badResp.StatusCode, testCalled)
	}

	goodReq, _ := http.NewRequest(http.MethodPost, ctrl.BridgeURL()+"/_desktop/notify/test", strings.NewReader(`{"notifyMode":"custom","notifySound":true}`))
	goodReq.Header.Set("Origin", ctrl.BridgeURL())
	goodResp, err := http.DefaultClient.Do(goodReq)
	if err != nil {
		t.Fatalf("same-origin test notify call: %v", err)
	}
	goodResp.Body.Close()
	if goodResp.StatusCode != http.StatusOK || !testCalled || gotOverride == nil || gotOverride.NotifyMode == nil || *gotOverride.NotifyMode != "custom" {
		t.Fatalf("expected 200 with transient override for same-origin test notify, got %d called=%v ov=%+v", goodResp.StatusCode, testCalled, gotOverride)
	}
	// Saved prefs MUST remain unchanged ("native", notifySound=false) after test preview!
	if p := ctrl.Prefs(); p.NotifyMode != config.NotifyModeNative || p.NotifySound {
		t.Fatalf("test preview must not mutate saved prefs, got %+v", p)
	}

	// Ingest OTP via local bridge, verify GetOTPByID exact lookup & epoch-guarded MarkOTPUsed.
	simPayload := `{"channel":"email","sender":"noreply@github.com","body":"Your GitHub code is 654321"}`
	simResp, err := http.Post(ctrl.BridgeURL()+"/api/v1/ingest/simulate", "application/json", strings.NewReader(simPayload))
	if err != nil {
		t.Fatalf("simulate otp: %v", err)
	}
	var simRes struct {
		Accepted bool      `json:"accepted"`
		OTP      otp.Entry `json:"otp"`
	}
	_ = json.NewDecoder(simResp.Body).Decode(&simRes)
	simResp.Body.Close()
	if !simRes.Accepted || simRes.OTP.ID == "" {
		t.Fatalf("simulate otp not accepted: %+v", simRes)
	}

	// Stale epoch MUST fail closed.
	if _, _, err := ctrl.GetOTPByID(context.Background(), epochBefore+99, simRes.OTP.ID); err == nil {
		t.Fatalf("expected GetOTPByID to reject stale epoch")
	}
	if _, err := ctrl.MarkOTPUsed(context.Background(), epochBefore+99, simRes.OTP.ID); err == nil {
		t.Fatalf("expected MarkOTPUsed to reject stale epoch")
	}

	// Unknown ID MUST NOT fall back to LatestOTP.
	if _, found, err := ctrl.GetOTPByID(context.Background(), epochBefore, "nonexistent_id"); err != nil || found {
		t.Fatalf("unknown ID must return found=false, got found=%v err=%v", found, err)
	}

	// Exact ID lookup & atomic MarkOTPUsed succeeds once, then idempotently returns changed=false.
	entry, found, err := ctrl.GetOTPByID(context.Background(), epochBefore, simRes.OTP.ID)
	if err != nil || !found || entry.Code != "654321" {
		t.Fatalf("GetOTPByID failed: found=%v err=%v entry=%+v", found, err, entry)
	}
	changed1, err := ctrl.MarkOTPUsed(context.Background(), epochBefore, simRes.OTP.ID)
	if err != nil || !changed1 {
		t.Fatalf("first MarkOTPUsed failed: changed=%v err=%v", changed1, err)
	}
	changed2, err := ctrl.MarkOTPUsed(context.Background(), epochBefore, simRes.OTP.ID)
	if err != nil || changed2 {
		t.Fatalf("second MarkOTPUsed should be idempotent changed=false, got changed=%v err=%v", changed2, err)
	}

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		mu.Lock()
		sawNew, sawUsed := false, false
		for _, ev := range events {
			if ev.Kind == OTPEventNew && ev.ID == simRes.OTP.ID {
				sawNew = true
			}
			if ev.Kind == OTPEventUsed && ev.ID == simRes.OTP.ID {
				sawUsed = true
			}
		}
		mu.Unlock()
		if sawNew && sawUsed {
			return
		}
		time.Sleep(15 * time.Millisecond)
	}
	t.Fatalf("did not receive ordered OTPEventNew + OTPEventUsed from local hub")
}

func TestControllerRemoteObserverBaselineDedupeAndLiveEvents(t *testing.T) {
	// Spin up a real remote Fy1OTP API server.
	remoteDir := t.TempDir()
	remoteCfgStore, err := config.OpenStore(remoteDir)
	if err != nil {
		t.Fatalf("open remote store: %v", err)
	}
	remoteCore := api.NewServer(remoteCfgStore, api.Options{DataDir: remoteDir})
	defer remoteCore.Close()
	remoteSrv := httptest.NewServer(remoteCore.Handler())
	defer remoteSrv.Close()

	// Seed an existing historical OTP on remote server BEFORE desktop connects.
	preBody := bytes.NewBufferString(`{"channel":"email","sender":"old@example.com","body":"Old verification code 111222"}`)
	preResp, err := http.Post(remoteSrv.URL+"/api/v1/ingest/simulate", "application/json", preBody)
	if err != nil {
		t.Fatalf("seed remote otp: %v", err)
	}
	var preRes struct {
		OTP otp.Entry `json:"otp"`
	}
	_ = json.NewDecoder(preResp.Body).Decode(&preRes)
	preResp.Body.Close()

	// Configure Desktop Controller directly into remote mode pointing at remoteSrv.
	deskDir := t.TempDir()
	prefsStore, err := config.OpenDesktopPrefsStore(deskDir)
	if err != nil {
		t.Fatalf("open desktop prefs: %v", err)
	}
	if _, err := prefsStore.Update(func(p *config.DesktopPrefs) error {
		p.Mode = "remote"
		p.RemoteURL = remoteSrv.URL
		return nil
	}); err != nil {
		t.Fatalf("set remote mode: %v", err)
	}

	var (
		mu     sync.Mutex
		events []OTPEvent
	)
	ctrl, err := NewControllerWithOptions(deskDir, nil, nil, ControllerOptions{
		SkipFirewallPrompt: true,
		OnOTPEvent: func(ev OTPEvent) {
			mu.Lock()
			events = append(events, ev)
			mu.Unlock()
		},
	})
	if err != nil {
		t.Fatalf("new remote desktop controller: %v", err)
	}
	defer ctrl.Close()

	// Wait briefly for remote WS snapshot handshake to establish baseline.
	time.Sleep(250 * time.Millisecond)

	// Historical snapshot OTP MUST NOT emit OTPEventNew!
	mu.Lock()
	for _, ev := range events {
		if ev.Kind == OTPEventNew && ev.ID == preRes.OTP.ID {
			mu.Unlock()
			t.Fatalf("historical snapshot OTP must not fire new notification on connect")
		}
	}
	mu.Unlock()

	// Push a brand-new live OTP on remote server -> remote observer must receive OTPEventNew!
	liveBody := bytes.NewBufferString(`{"channel":"email","sender":"live@github.com","body":"GitHub verification code 889900"}`)
	liveResp, err := http.Post(remoteSrv.URL+"/api/v1/ingest/simulate", "application/json", liveBody)
	if err != nil {
		t.Fatalf("ingest live remote otp: %v", err)
	}
	var liveRes struct {
		OTP otp.Entry `json:"otp"`
	}
	_ = json.NewDecoder(liveResp.Body).Decode(&liveRes)
	liveResp.Body.Close()

	deadline := time.Now().Add(3 * time.Second)
	gotLiveNew := false
	for time.Now().Before(deadline) {
		mu.Lock()
		for _, ev := range events {
			if ev.Kind == OTPEventNew && ev.ID == liveRes.OTP.ID && !ev.IsUpdate {
				gotLiveNew = true
			}
		}
		mu.Unlock()
		if gotLiveNew {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if !gotLiveNew {
		t.Fatalf("remote observer did not emit OTPEventNew for live remote OTP")
	}

	// Mark remote OTP used via Desktop Controller -> remote observer receives OTPEventUsed!
	changed, err := ctrl.MarkOTPUsed(context.Background(), ctrl.CurrentTargetEpoch(), liveRes.OTP.ID)
	if err != nil || !changed {
		t.Fatalf("remote MarkOTPUsed failed: changed=%v err=%v", changed, err)
	}

	deadline = time.Now().Add(3 * time.Second)
	gotLiveUsed := false
	for time.Now().Before(deadline) {
		mu.Lock()
		for _, ev := range events {
			if ev.Kind == OTPEventUsed && ev.ID == liveRes.OTP.ID {
				gotLiveUsed = true
			}
		}
		mu.Unlock()
		if gotLiveUsed {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if !gotLiveUsed {
		t.Fatalf("remote observer did not emit OTPEventUsed after MarkOTPUsed")
	}
}

func TestNormalizeNotifyDurationSecContinuousRange(t *testing.T) {
	cases := []struct {
		in   int
		want int
	}{
		{0, 0},
		{-1, config.DefaultNotifyDurationSec},
		{-100, config.DefaultNotifyDurationSec},
		{1, config.MinNotifyDurationSec},
		{2, config.MinNotifyDurationSec},
		{3, 3},
		{12, 12},
		{17, 17},
		{45, 45},
		{60, 60},
		{61, config.MaxNotifyDurationSec},
		{500, config.MaxNotifyDurationSec},
	}
	for _, tc := range cases {
		if got := config.NormalizeNotifyDurationSec(tc.in); got != tc.want {
			t.Fatalf("NormalizeNotifyDurationSec(%d) = %d, want %d", tc.in, got, tc.want)
		}
	}
}

func TestControllerCustomNotifyDurationValidationAndPersistence(t *testing.T) {
	dir := t.TempDir()
	cfgStore, err := config.OpenStore(dir)
	if err != nil {
		t.Fatalf("open server store: %v", err)
	}
	if _, err := cfgStore.Update(func(c *config.ServerConfig) error {
		c.ListenAddr = "127.0.0.1:0"
		return nil
	}); err != nil {
		t.Fatalf("set ephemeral listen addr: %v", err)
	}

	ctrl, err := NewControllerWithOptions(dir, nil, nil, ControllerOptions{SkipFirewallPrompt: true})
	if err != nil {
		t.Fatalf("new controller: %v", err)
	}
	defer ctrl.Close()

	epochBefore := ctrl.CurrentTargetEpoch()
	for _, validSec := range []int{3, 17, 60, 0, 25} {
		payload := bytes.NewBufferString(`{"notifyDurationSec":` + jsonInt(validSec) + `}`)
		req, _ := http.NewRequest(http.MethodPut, ctrl.BridgeURL()+"/_desktop/prefs", payload)
		req.Header.Set("Content-Type", "application/json")
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("put valid duration %d: %v", validSec, err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("expected 200 for valid duration %d, got %d", validSec, resp.StatusCode)
		}
		if got := ctrl.Prefs().NotifyDurationSec; got != validSec {
			t.Fatalf("controller prefs duration = %d, want %d", got, validSec)
		}
	}
	if ctrl.CurrentTargetEpoch() != epochBefore {
		t.Fatalf("duration-only prefs updates unexpectedly bumped targetEpoch")
	}

	// Verify persistence on disk after reload (last valid value was 25).
	reloaded, err := config.OpenDesktopPrefsStore(dir)
	if err != nil {
		t.Fatalf("reload desktop prefs store: %v", err)
	}
	if got := reloaded.Get().NotifyDurationSec; got != 25 {
		t.Fatalf("reloaded duration = %d, want 25", got)
	}

	// Out-of-range durations must be rejected with HTTP 400 and leave saved 25 untouched.
	for _, invalidSec := range []int{-5, -1, 1, 2, 61, 120} {
		payload := bytes.NewBufferString(`{"notifyDurationSec":` + jsonInt(invalidSec) + `}`)
		req, _ := http.NewRequest(http.MethodPut, ctrl.BridgeURL()+"/_desktop/prefs", payload)
		req.Header.Set("Content-Type", "application/json")
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("put invalid duration %d: %v", invalidSec, err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusBadRequest {
			t.Fatalf("expected 400 for invalid duration %d, got %d", invalidSec, resp.StatusCode)
		}
	}
	if got := ctrl.Prefs().NotifyDurationSec; got != 25 {
		t.Fatalf("saved duration changed after invalid updates: got %d, want 25", got)
	}
}

func jsonInt(v int) string {
	b, _ := json.Marshal(v)
	return string(b)
}
