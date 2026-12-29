//go:build windows

package desktop

import (
	"errors"
	"fmt"
	"runtime"
	"sync"
	"syscall"
	"time"
	"unicode/utf16"
	"unsafe"
)

const (
	cfUnicodeText = 13
	gmemMoveable  = 0x0002
	hwndMessage   = ^uintptr(2) // HWND_MESSAGE = (HWND)-3
)

var (
	user32ClipDLL               = syscall.NewLazyDLL("user32.dll")
	kernel32ClipDLL             = syscall.NewLazyDLL("kernel32.dll")
	procOpenClipboard           = user32ClipDLL.NewProc("OpenClipboard")
	procCloseClipboard          = user32ClipDLL.NewProc("CloseClipboard")
	procEmptyClipboard          = user32ClipDLL.NewProc("EmptyClipboard")
	procSetClipboardData        = user32ClipDLL.NewProc("SetClipboardData")
	procRegisterClipboardFormat = user32ClipDLL.NewProc("RegisterClipboardFormatW")
	procCreateWindowExW         = user32ClipDLL.NewProc("CreateWindowExW")
	procDestroyWindow           = user32ClipDLL.NewProc("DestroyWindow")
	procGlobalAlloc             = kernel32ClipDLL.NewProc("GlobalAlloc")
	procGlobalLock              = kernel32ClipDLL.NewProc("GlobalLock")
	procGlobalUnlock            = kernel32ClipDLL.NewProc("GlobalUnlock")
	procGlobalFree              = kernel32ClipDLL.NewProc("GlobalFree")

	clipFormatsOnce sync.Once
	fmtExcludeMon   uintptr
	fmtCanHistory   uintptr
	fmtCanCloud     uintptr
)

func initClipboardPrivacyFormats() {
	clipFormatsOnce.Do(func() {
		register := func(name string) uintptr {
			p, err := syscall.UTF16PtrFromString(name)
			if err != nil {
				return 0
			}
			id, _, _ := procRegisterClipboardFormat.Call(uintptr(unsafe.Pointer(p)))
			return id
		}
		fmtExcludeMon = register("ExcludeClipboardContentFromMonitorProcessing")
		fmtCanHistory = register("CanIncludeInClipboardHistory")
		fmtCanCloud = register("CanUploadToCloudClipboard")
	})
}

func setGlobalBytes(format uintptr, data []byte) error {
	if format == 0 || len(data) == 0 {
		return nil
	}
	hMem, _, err := procGlobalAlloc.Call(gmemMoveable, uintptr(len(data)))
	if hMem == 0 {
		return fmt.Errorf("GlobalAlloc failed: %w", err)
	}
	ptr, _, err := procGlobalLock.Call(hMem)
	if ptr == 0 {
		_, _, _ = procGlobalFree.Call(hMem)
		return fmt.Errorf("GlobalLock failed: %w", err)
	}
	dst := unsafe.Slice((*byte)(unsafe.Pointer(ptr)), len(data))
	copy(dst, data)
	_, _, _ = procGlobalUnlock.Call(hMem)

	r, _, err := procSetClipboardData.Call(format, hMem)
	if r == 0 {
		_, _, _ = procGlobalFree.Call(hMem)
		return fmt.Errorf("SetClipboardData(%d) failed: %w", format, err)
	}
	return nil
}

// CopySecretText writes text to the Windows clipboard while marking the entry excluded from
// Windows Clipboard History (Win+V), Cloud Sync, and third-party clipboard monitor processing.
// Locks the calling OS thread and uses a dedicated HWND_MESSAGE owner window so OpenClipboard +
// EmptyClipboard + SetClipboardData satisfies Microsoft's documented ownership contract.
// Returns an explicit error if the clipboard is locked/unavailable so callers never mark an OTP used on failure.
func CopySecretText(text string) error {
	if text == "" {
		return errors.New("empty clipboard text")
	}
	initClipboardPrivacyFormats()

	runtime.LockOSThread()
	defer runtime.UnlockOSThread()

	className, _ := syscall.UTF16PtrFromString("STATIC")
	emptyTitle, _ := syscall.UTF16PtrFromString("")
	ownerHWND, _, _ := procCreateWindowExW.Call(
		0,
		uintptr(unsafe.Pointer(className)),
		uintptr(unsafe.Pointer(emptyTitle)),
		0,
		0, 0, 0, 0,
		hwndMessage,
		0, 0, 0,
	)
	if ownerHWND != 0 {
		defer func() {
			_, _, _ = procDestroyWindow.Call(ownerHWND)
		}()
	}

	opened := false
	for i := 0; i < 6; i++ {
		r, _, _ := procOpenClipboard.Call(ownerHWND)
		if r != 0 {
			opened = true
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if !opened {
		return errors.New("无法打开系统剪贴板 (可能正被其他应用占用)")
	}
	defer func() {
		_, _, _ = procCloseClipboard.Call()
	}()

	if r, _, err := procEmptyClipboard.Call(); r == 0 {
		return fmt.Errorf("EmptyClipboard failed: %w", err)
	}

	u16 := utf16.Encode([]rune(text))
	u16 = append(u16, 0)
	textBytes := make([]byte, len(u16)*2)
	for i, v := range u16 {
		textBytes[i*2] = byte(v)
		textBytes[i*2+1] = byte(v >> 8)
	}
	if err := setGlobalBytes(cfUnicodeText, textBytes); err != nil {
		return err
	}

	// Best-effort privacy markers (DWORD 0 = disallow history/cloud/monitoring).
	zeroDword := []byte{0, 0, 0, 0}
	_ = setGlobalBytes(fmtExcludeMon, zeroDword)
	_ = setGlobalBytes(fmtCanHistory, zeroDword)
	_ = setGlobalBytes(fmtCanCloud, zeroDword)
	return nil
}
