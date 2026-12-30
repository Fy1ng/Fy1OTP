//go:build windows

package main

import (
	"testing"
	"unsafe"
)

type testWinWindowPos struct {
	Hwnd            uintptr
	HwndInsertAfter uintptr
	X               int32
	Y               int32
	Cx              int32
	Cy              int32
	Flags           uint32
}

func TestInterceptWndProcBlocksToastBottomDemotion(t *testing.T) {
	const (
		msgWindowPosChanging = 0x0046
		hwndBottom           = uintptr(1)
		hwndTopMost          = ^uintptr(0)
		swpNoSize            = 0x0001
		swpNoMove            = 0x0002
		swpNoZOrder          = 0x0004
		swpNoActivate        = 0x0010
		swpNoOwnerZOrder     = 0x0200
		toastHWND            = uintptr(0x1311F5A)
		mainHWND             = uintptr(0x2001B52)
	)

	mgr := &notifyManager{
		toastHWND:  toastHWND,
		sentNative: make(map[string]nativeToastRef),
	}

	// 1. Wails ShowInactive=true calls SetWindowPos(toast, HWND_BOTTOM, ..., SWP_NOMOVE|SWP_NOSIZE|SWP_NOACTIVATE).
	// InterceptWndProc MUST neutralize the Z-order demotion so WS_EX_TOPMOST is never stripped.
	wp := testWinWindowPos{
		Hwnd:            toastHWND,
		HwndInsertAfter: hwndBottom,
		Flags:           swpNoMove | swpNoSize | swpNoActivate,
	}
	ret, handled := mgr.InterceptWndProc(toastHWND, msgWindowPosChanging, 0, uintptr(unsafe.Pointer(&wp)))
	if ret != 0 || handled {
		t.Fatalf("expected WM_WINDOWPOSCHANGING pass-through (0, false), got (%d, %v)", ret, handled)
	}
	if wp.Flags&swpNoZOrder == 0 {
		t.Fatalf("expected SWP_NOZORDER to be added to block HWND_BOTTOM demotion, got flags=0x%X", wp.Flags)
	}
	if wp.Flags&swpNoOwnerZOrder == 0 {
		t.Fatalf("expected SWP_NOOWNERZORDER to be added alongside SWP_NOZORDER, got flags=0x%X", wp.Flags)
	}

	// 2. Positive control: raising toast to HWND_TOPMOST MUST NOT be blocked.
	wpTop := testWinWindowPos{
		Hwnd:            toastHWND,
		HwndInsertAfter: hwndTopMost,
		Flags:           swpNoSize | swpNoActivate | swpNoOwnerZOrder,
	}
	mgr.InterceptWndProc(toastHWND, msgWindowPosChanging, 0, uintptr(unsafe.Pointer(&wpTop)))
	if wpTop.Flags&swpNoZOrder != 0 {
		t.Fatalf("HWND_TOPMOST raise must not be blocked with SWP_NOZORDER, got flags=0x%X", wpTop.Flags)
	}

	// 3. Negative control: another window (mainWindow) receiving HWND_BOTTOM MUST NOT be altered.
	wpMain := testWinWindowPos{
		Hwnd:            mainHWND,
		HwndInsertAfter: hwndBottom,
		Flags:           swpNoMove | swpNoSize | swpNoActivate,
	}
	mgr.InterceptWndProc(mainHWND, msgWindowPosChanging, 0, uintptr(unsafe.Pointer(&wpMain)))
	if wpMain.Flags&swpNoZOrder != 0 {
		t.Fatalf("mainWindow WM_WINDOWPOSCHANGING must not be modified, got flags=0x%X", wpMain.Flags)
	}

	// 4. Null lParam or mismatched wp.Hwnd must be ignored safely without panic or mutation.
	mgr.InterceptWndProc(toastHWND, msgWindowPosChanging, 0, 0)
	wpMismatch := testWinWindowPos{
		Hwnd:            mainHWND,
		HwndInsertAfter: hwndBottom,
		Flags:           swpNoMove | swpNoSize | swpNoActivate,
	}
	mgr.InterceptWndProc(toastHWND, msgWindowPosChanging, 0, uintptr(unsafe.Pointer(&wpMismatch)))
	if wpMismatch.Flags&swpNoZOrder != 0 {
		t.Fatalf("mismatched WINDOWPOS.Hwnd must not be modified, got flags=0x%X", wpMismatch.Flags)
	}

	// 5. Existing WM_MOUSEACTIVATE guard must still return MA_NOACTIVATE for toastHWND only.
	if r, ok := mgr.InterceptWndProc(toastHWND, wmMouseActivate, 0, 0); !ok || r != maNoActivate {
		t.Fatalf("expected WM_MOUSEACTIVATE -> (MA_NOACTIVATE, true), got (%d, %v)", r, ok)
	}
	if r, ok := mgr.InterceptWndProc(mainHWND, wmMouseActivate, 0, 0); ok || r != 0 {
		t.Fatalf("mainHWND WM_MOUSEACTIVATE must not be intercepted, got (%d, %v)", r, ok)
	}
}
