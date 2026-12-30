//go:build darwin

package desktop

import (
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"sync"
	"time"
)

var (
	darwinSoundMu     sync.Mutex
	darwinSoundGen    uint64
	darwinSoundCancel context.CancelFunc
	darwinWavOnce     sync.Once
	darwinWavPath     string
)

// resolveDarwinChimePath prefers the static chime_o3.wav bundled inside Fy1OTP.app/Contents/Resources
// (zero temp files) and falls back to a static cache file in os.TempDir() only for bare dev binaries.
// The audio asset is a static CC0 chime containing zero OTP data.
func resolveDarwinChimePath() string {
	darwinWavOnce.Do(func() {
		if exe, err := os.Executable(); err == nil && exe != "" {
			if resolved, err := filepath.EvalSymlinks(exe); err == nil {
				exe = resolved
			}
			bundled := filepath.Join(filepath.Dir(exe), "..", "Resources", "chime_o3.wav")
			if st, err := os.Stat(bundled); err == nil && !st.IsDir() && st.Size() > 44 {
				darwinWavPath = bundled
				return
			}
		}
		tmpPath := filepath.Join(os.TempDir(), "fy1otp-chime-o3.wav")
		if err := os.WriteFile(tmpPath, chimeO3WAV, 0o600); err == nil {
			darwinWavPath = tmpPath
		}
	})
	return darwinWavPath
}

// PlayNotificationSound plays the embedded O3 chime asynchronously using macOS /usr/bin/afplay.
func PlayNotificationSound() {
	if len(chimeO3WAV) < 44 {
		return
	}
	wavPath := resolveDarwinChimePath()
	if wavPath == "" {
		return
	}

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)

	darwinSoundMu.Lock()
	if darwinSoundCancel != nil {
		darwinSoundCancel()
	}
	darwinSoundGen++
	gen := darwinSoundGen
	darwinSoundCancel = cancel
	darwinSoundMu.Unlock()

	go func() {
		defer func() {
			cancel()
			darwinSoundMu.Lock()
			if darwinSoundGen == gen {
				darwinSoundCancel = nil
			}
			darwinSoundMu.Unlock()
		}()
		cmd := exec.CommandContext(ctx, "/usr/bin/afplay", wavPath)
		_ = cmd.Run()
	}()
}

// StopNotificationSound cancels any active playback generation and kills /usr/bin/afplay cleanly.
func StopNotificationSound() {
	darwinSoundMu.Lock()
	darwinSoundGen++
	cancel := darwinSoundCancel
	darwinSoundCancel = nil
	darwinSoundMu.Unlock()
	if cancel != nil {
		cancel()
	}
}
