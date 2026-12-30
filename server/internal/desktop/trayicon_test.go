package desktop

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"image/png"
	"net/http"
	"runtime"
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

func TestTrayStatusIconsMultiDPIIcoFramesAndAntialiasing(t *testing.T) {
	wantSizes := []int{16, 20, 24, 28, 32, 36, 40, 48, 64}
	statuses := []TrayStatus{
		TrayStatusOnline,
		TrayStatusUnread,
		TrayStatusWarning,
		TrayStatusDisconnected,
	}

	for _, dark := range []bool{true, false} {
		for _, st := range statuses {
			ico := TrayStatusIconICO(st, dark)
			if len(ico) < 6+len(wantSizes)*16 {
				t.Fatalf("ico status=%s dark=%v too short: %d", st, dark, len(ico))
			}
			if string(ico[:4]) != "\x00\x00\x01\x00" {
				t.Fatalf("ico status=%s dark=%v invalid ICO signature: %x", st, dark, ico[:4])
			}
			count := int(binary.LittleEndian.Uint16(ico[4:6]))
			if count != len(wantSizes) {
				t.Fatalf("ico status=%s dark=%v frame count=%d, want %d", st, dark, count, len(wantSizes))
			}

			for i, wantSz := range wantSizes {
				ent := ico[6+i*16 : 6+(i+1)*16]
				w := int(ent[0])
				h := int(ent[1])
				size := binary.LittleEndian.Uint32(ent[8:12])
				off := binary.LittleEndian.Uint32(ent[12:16])
				if w != wantSz || h != wantSz {
					t.Fatalf("ico status=%s dark=%v frame[%d] dir=%dx%d, want %dx%d", st, dark, i, w, h, wantSz, wantSz)
				}
				if int(off+size) > len(ico) {
					t.Fatalf("ico status=%s dark=%v frame[%d] out of bounds", st, dark, i)
				}
				payload := ico[off : off+size]
				img, err := png.Decode(bytes.NewReader(payload))
				if err != nil {
					t.Fatalf("ico status=%s dark=%v frame[%d] invalid PNG: %v", st, dark, i, err)
				}
				if img.Bounds().Dx() != wantSz || img.Bounds().Dy() != wantSz {
					t.Fatalf("ico status=%s dark=%v frame[%d] png=%dx%d, want %dx%d", st, dark, i, img.Bounds().Dx(), img.Bounds().Dy(), wantSz, wantSz)
				}
				if wantSz == 24 {
					// Frameless corners + smooth anti-aliased edges on the native 150% DPI tray frame.
					for _, pt := range [][2]int{{0, 0}, {23, 0}, {0, 23}, {23, 23}} {
						_, _, _, a := img.At(pt[0], pt[1]).RGBA()
						if a != 0 {
							t.Fatalf("ico24 status=%s dark=%v corner (%d,%d) alpha=%d, want 0", st, dark, pt[0], pt[1], a)
						}
					}
					semiAlpha := 0
					for y := 0; y < 24; y++ {
						for x := 0; x < 24; x++ {
							_, _, _, a := img.At(x, y).RGBA()
							if a > 0 && a < 0xffff {
								semiAlpha++
							}
						}
					}
					if semiAlpha < 80 {
						t.Fatalf("ico24 status=%s dark=%v semi-transparent AA pixels=%d, want >= 80", st, dark, semiAlpha)
					}
				}
			}

			// Verify platform router returns ICO on Windows and PNG elsewhere.
			plat := TrayStatusIconForPlatform(st, dark)
			if runtime.GOOS == "windows" {
				if !bytes.Equal(plat, ico) {
					t.Fatalf("TrayStatusIconForPlatform(%s,%v) did not return ICO on Windows", st, dark)
				}
			} else if !bytes.Equal(plat, TrayStatusIconPNG(st, dark)) {
				t.Fatalf("TrayStatusIconForPlatform(%s,%v) did not return PNG on %s", st, dark, runtime.GOOS)
			}
		}
	}
}
