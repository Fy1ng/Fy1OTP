//go:build linux

package desktop

import (
	"bytes"
	"context"
	"os/exec"
	"strconv"
	"sync"
	"time"
)

var (
	linuxSoundMu     sync.Mutex
	linuxSoundGen    uint64
	linuxSoundCancel context.CancelFunc
)

// PlayNotificationSound plays the embedded O3 chime asynchronously on Linux via PipeWire, PulseAudio,
// or ALSA stdin streams (zero temp files). Stopping cancels the entire active playback generation so
// subsequent fallback players never fire after StopNotificationSound().
func PlayNotificationSound() {
	if len(chimeO3WAV) < 44 {
		return
	}

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)

	linuxSoundMu.Lock()
	if linuxSoundCancel != nil {
		linuxSoundCancel()
	}
	linuxSoundGen++
	gen := linuxSoundGen
	linuxSoundCancel = cancel
	linuxSoundMu.Unlock()

	go func() {
		defer func() {
			cancel()
			linuxSoundMu.Lock()
			if linuxSoundGen == gen {
				linuxSoundCancel = nil
			}
			linuxSoundMu.Unlock()
		}()

		isCanceled := func() bool {
			if ctx.Err() != nil {
				return true
			}
			linuxSoundMu.Lock()
			stale := linuxSoundGen != gen
			linuxSoundMu.Unlock()
			return stale
		}

		// 1. PipeWire pw-play: feed raw PCM extracted from RIFF data chunk with explicit format flags
		//    (PipeWire 1.0.x does not accept `--raw`; stdin `-` uses explicit rate/channels/format).
		if pwPlay, err := exec.LookPath("pw-play"); err == nil && !isCanceled() {
			if wav, parseErr := parseWAVPCM(chimeO3WAV); parseErr == nil && wav.BitsPerSample == 16 {
				cmd := exec.CommandContext(ctx, pwPlay,
					"--rate="+strconv.Itoa(wav.SampleRate),
					"--channels="+strconv.Itoa(wav.Channels),
					"--format=s16",
					"-",
				)
				cmd.Stdin = bytes.NewReader(wav.PCM)
				if err := cmd.Run(); err == nil || isCanceled() {
					return
				}
			}
		}

		// 2. PulseAudio paplay: reads full WAV from stdin when no filename argument is passed.
		if paplay, err := exec.LookPath("paplay"); err == nil && !isCanceled() {
			cmd := exec.CommandContext(ctx, paplay)
			cmd.Stdin = bytes.NewReader(chimeO3WAV)
			if err := cmd.Run(); err == nil || isCanceled() {
				return
			}
		}

		// 3. ALSA aplay: `-t wav -` explicitly decodes WAV from stdin.
		if aplay, err := exec.LookPath("aplay"); err == nil && !isCanceled() {
			cmd := exec.CommandContext(ctx, aplay, "-q", "-t", "wav", "-")
			cmd.Stdin = bytes.NewReader(chimeO3WAV)
			_ = cmd.Run()
		}
	}()
}

// StopNotificationSound cancels the active Linux playback generation and terminates any running player.
func StopNotificationSound() {
	linuxSoundMu.Lock()
	linuxSoundGen++
	cancel := linuxSoundCancel
	linuxSoundCancel = nil
	linuxSoundMu.Unlock()
	if cancel != nil {
		cancel()
	}
}
