package desktop

import (
	"bytes"
	"context"
	"encoding/json"
	"image/png"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/fy1ng/fy1otp/internal/config"
)

func TestEmbeddedBrandIconsDecodeWithExpectedDimensions(t *testing.T) {
	cases := []struct {
		name string
		data []byte
		want int
	}{
		{name: "AppIconPNG", data: AppIconPNG(), want: 256},
		{name: "TrayIconPNG", data: TrayIconPNG(), want: 64},
		{name: "TrayTemplateIconPNG", data: TrayTemplateIconPNG(), want: 64},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if len(tc.data) == 0 {
				t.Fatalf("%s returned empty bytes", tc.name)
			}
			cfg, err := png.DecodeConfig(bytes.NewReader(tc.data))
			if err != nil {
				t.Fatalf("%s invalid PNG: %v", tc.name, err)
			}
			if cfg.Width != tc.want || cfg.Height != tc.want {
				t.Fatalf("%s dimensions = %dx%d, want %dx%d", tc.name, cfg.Width, cfg.Height, tc.want, tc.want)
			}
		})
	}
}

func TestTrayStatusIconsFrameless64x64AndDistinctColors(t *testing.T) {
	statuses := []TrayStatus{
		TrayStatusOnline,
		TrayStatusUnread,
		TrayStatusWarning,
		TrayStatusDisconnected,
	}

	for _, dark := range []bool{true, false} {
		seenDotColors := make(map[[3]uint8]TrayStatus)
		for _, st := range statuses {
			raw := TrayStatusIconPNG(st, dark)
			img, err := png.Decode(bytes.NewReader(raw))
			if err != nil {
				t.Fatalf("decode tray status=%s dark=%v failed: %v", st, dark, err)
			}
			b := img.Bounds()
			if b.Dx() != 64 || b.Dy() != 64 {
				t.Fatalf("tray status=%s dark=%v size=%dx%d, want 64x64", st, dark, b.Dx(), b.Dy())
			}
			// Frameless invariant: all four outer corners must be fully transparent.
			for _, pt := range [][2]int{{0, 0}, {63, 0}, {0, 63}, {63, 63}} {
				_, _, _, a := img.At(pt[0], pt[1]).RGBA()
				if a != 0 {
					t.Fatalf("tray status=%s dark=%v corner (%d,%d) alpha=%d, want 0 (frameless)", st, dark, pt[0], pt[1], a)
				}
			}
			// Sample center of the status dot (in 64x64: x ~= 50, y ~= 48).
			r, g, bl, a := img.At(50, 48).RGBA()
			if a < 0x8000 {
				t.Fatalf("tray status=%s dark=%v dot pixel (50,48) unexpectedly transparent: a=%d", st, dark, a)
			}
			rgb := [3]uint8{uint8(r >> 8), uint8(g >> 8), uint8(bl >> 8)}
			if prev, dup := seenDotColors[rgb]; dup {
				t.Fatalf("dark=%v status %s shares identical dot RGB %v with %s", dark, st, rgb, prev)
			}
			seenDotColors[rgb] = st
		}
	}
}

func TestComputeTrayStatusPriorityMatrix(t *testing.T) {
	cases := []struct {
		name string
		in   TrayStatusInput
		want TrayStatus
	}{
		{name: "idle online", in: TrayStatusInput{}, want: TrayStatusOnline},
		{name: "warning when idle", in: TrayStatusInput{HasWarning: true}, want: TrayStatusWarning},
		{name: "unread beats warning", in: TrayStatusInput{UnreadCount: 2, HasWarning: true}, want: TrayStatusUnread},
		{name: "disconnected beats unread and warning", in: TrayStatusInput{Disconnected: true, UnreadCount: 3, HasWarning: true}, want: TrayStatusDisconnected},
		{name: "negative unread treated as zero", in: TrayStatusInput{UnreadCount: -1}, want: TrayStatusOnline},
	}
	for _, tc := range cases {
		if got := ComputeTrayStatus(tc.in); got != tc.want {
			t.Fatalf("%s: ComputeTrayStatus(%+v) = %q, want %q", tc.name, tc.in, got, tc.want)
		}
	}
}

func TestControllerLiveTrayStatusTransitionsAndMarkRead(t *testing.T) {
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

	var (
		mu      sync.Mutex
		history []TrayStatus
	)
	ctrl.SetTrayStatusHandler(func(st TrayStatus) {
		mu.Lock()
		history = append(history, st)
		mu.Unlock()
	})
	if got := ctrl.CurrentTrayStatus(); got != TrayStatusOnline {
		t.Fatalf("initial tray status = %q, want %q", got, TrayStatusOnline)
	}

	// Ingest a live SMS OTP -> tray status must transition to TrayStatusUnread.
	ingestBody := `{"deviceId":"d1","deviceName":"Phone","sender":"106900","body":"【GitHub】验证码 612904，5分钟内有效"}`
	req, _ := http.NewRequest(http.MethodPost, ctrl.BridgeURL()+"/api/v1/ingest/sms", strings.NewReader(ingestBody))
	req.Header.Set("Content-Type", "application/json")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("ingest sms: %v", err)
	}
	var ingestRes struct {
		OTP struct {
			ID string `json:"id"`
		} `json:"otp"`
	}
	_ = json.NewDecoder(resp.Body).Decode(&ingestRes)
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK || ingestRes.OTP.ID == "" {
		t.Fatalf("unexpected ingest status=%d id=%q", resp.StatusCode, ingestRes.OTP.ID)
	}

	waitForStatus := func(want TrayStatus) {
		t.Helper()
		deadline := time.Now().Add(2 * time.Second)
		for time.Now().Before(deadline) {
			if ctrl.CurrentTrayStatus() == want {
				return
			}
			time.Sleep(15 * time.Millisecond)
		}
		t.Fatalf("timed out waiting for tray status %q, got %q", want, ctrl.CurrentTrayStatus())
	}

	waitForStatus(TrayStatusUnread)

	// Marking the OTP used must immediately return tray status to TrayStatusOnline.
	changed, err := ctrl.MarkOTPUsed(context.Background(), ctrl.CurrentTargetEpoch(), ingestRes.OTP.ID)
	if err != nil || !changed {
		t.Fatalf("MarkOTPUsed failed: changed=%v err=%v", changed, err)
	}
	waitForStatus(TrayStatusOnline)

	mu.Lock()
	defer mu.Unlock()
	if len(history) < 3 {
		t.Fatalf("expected at least 3 tray status callbacks (online -> unread -> online), got %v", history)
	}
}
