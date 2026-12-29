//go:build !windows

package desktop

import _ "embed"

//go:embed assets/chime_o3.wav
var chimeO3WAV []byte

// ChimeO3WAVBytes returns the embedded CC0 Zulip Chime PCM WAV bytes (read-only).
func ChimeO3WAVBytes() []byte {
	return chimeO3WAV
}

// PlayNotificationSound is a no-op stub on non-Windows targets.
func PlayNotificationSound() {}

// StopNotificationSound is a no-op stub on non-Windows targets.
func StopNotificationSound() {}
