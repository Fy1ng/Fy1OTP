//go:build windows

package desktop

import (
	_ "embed"
	"runtime"
	"sync"
	"syscall"
	"unsafe"
)

//go:embed assets/chime_o3.wav
var chimeO3WAV []byte

const (
	sndAsync     = 0x0001
	sndNoDefault = 0x0002
	sndMemory    = 0x0004
)

var (
	winmmDLL      = syscall.NewLazyDLL("winmm.dll")
	procPlaySound = winmmDLL.NewProc("PlaySoundW")

	chimeMu     sync.Mutex
	chimePinned bool
	chimePinner runtime.Pinner
	chimePtr    uintptr
)

// ChimeO3WAVBytes returns the embedded CC0 Zulip Chime PCM WAV bytes (read-only).
func ChimeO3WAVBytes() []byte {
	return chimeO3WAV
}

// PlayNotificationSound plays the embedded O3 (Zulip Chime) 16-bit PCM WAV asynchronously from memory.
// Uses runtime.Pinner so the buffer address stays permanently pinned while winmm plays asynchronously.
func PlayNotificationSound() {
	if len(chimeO3WAV) < 44 {
		return
	}
	chimeMu.Lock()
	if !chimePinned {
		chimePinner.Pin(&chimeO3WAV[0])
		chimePtr = uintptr(unsafe.Pointer(&chimeO3WAV[0]))
		chimePinned = true
	}
	ptr := chimePtr
	chimeMu.Unlock()

	_, _, _ = procPlaySound.Call(ptr, 0, uintptr(sndMemory|sndAsync|sndNoDefault))
}

// StopNotificationSound stops any active async chime playback and unpins memory on shutdown.
func StopNotificationSound() {
	_, _, _ = procPlaySound.Call(0, 0, 0)
	chimeMu.Lock()
	if chimePinned {
		chimePinner.Unpin()
		chimePinned = false
		chimePtr = 0
	}
	chimeMu.Unlock()
}
