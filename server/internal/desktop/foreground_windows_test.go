//go:build windows

package desktop

import (
	"testing"
	"unsafe"
)

func TestGuardToastWindowPosChanging(t *testing.T) {
	const toastHWND = uintptr(0x1311F5A)

	// 1. HWND_BOTTOM without SWP_NOZORDER must be blocked with SWP_NOZORDER | SWP_NOOWNERZORDER.
	wp := ToastWindowPos{
		Hwnd:            toastHWND,
		HwndInsertAfter: hwndBottom,
		Flags:           swpNoMove | swpNoSize | swpNoActivate,
	}
	if !GuardToastWindowPosChanging(toastHWND, &wp) {
		t.Fatalf("expected HWND_BOTTOM demotion to be intercepted")
	}
	if wp.Flags&(swpNoZOrder|swpNoOwnerZOrder) != (swpNoZOrder | swpNoOwnerZOrder) {
		t.Fatalf("expected SWP_NOZORDER|SWP_NOOWNERZORDER set, got flags=0x%X", wp.Flags)
	}

	// 2. Already carrying SWP_NOZORDER should be a no-op returning false.
	wpAlready := ToastWindowPos{
		Hwnd:            toastHWND,
		HwndInsertAfter: hwndBottom,
		Flags:           swpNoMove | swpNoSize | swpNoZOrder,
	}
	if GuardToastWindowPosChanging(toastHWND, &wpAlready) {
		t.Fatalf("expected SWP_NOZORDER event to be left alone")
	}

	// 3. HWND_TOPMOST raise must NOT be blocked.
	wpTop := ToastWindowPos{
		Hwnd:            toastHWND,
		HwndInsertAfter: hwndTopMost,
		Flags:           toastRaisePosFlags,
	}
	if GuardToastWindowPosChanging(toastHWND, &wpTop) {
		t.Fatalf("HWND_TOPMOST raise must never be intercepted")
	}
	if wpTop.Flags&swpNoZOrder != 0 {
		t.Fatalf("HWND_TOPMOST raise unexpectedly gained SWP_NOZORDER: 0x%X", wpTop.Flags)
	}

	// 4. Mismatched HWND, zero HWND, or nil struct must fail closed without mutation.
	wpOther := ToastWindowPos{
		Hwnd:            0x2001B52,
		HwndInsertAfter: hwndBottom,
		Flags:           swpNoMove | swpNoSize | swpNoActivate,
	}
	if GuardToastWindowPosChanging(toastHWND, &wpOther) || wpOther.Flags&swpNoZOrder != 0 {
		t.Fatalf("mismatched HWND must not be modified: flags=0x%X", wpOther.Flags)
	}
	if GuardToastWindowPosChanging(0, &wpOther) || GuardToastWindowPosChanging(toastHWND, nil) {
		t.Fatalf("zero HWND or nil WINDOWPOS must return false")
	}
}

func TestBlockToastBottomDemotionABIAndNullGuards(t *testing.T) {
	const toastHWND = uintptr(0x27B1FBC)

	if BlockToastBottomDemotion(0, 0) || BlockToastBottomDemotion(toastHWND, 0) {
		t.Fatalf("zero hwnd/lParam must return false safely")
	}

	wp := ToastWindowPos{
		Hwnd:            toastHWND,
		HwndInsertAfter: hwndBottom,
		Flags:           swpNoMove | swpNoSize | swpNoActivate,
	}
	if !BlockToastBottomDemotion(toastHWND, uintptr(unsafe.Pointer(&wp))) {
		t.Fatalf("expected BlockToastBottomDemotion to mutate WINDOWPOS via lParam")
	}
	if wp.Flags&(swpNoZOrder|swpNoOwnerZOrder) != (swpNoZOrder | swpNoOwnerZOrder) {
		t.Fatalf("unexpected flags after BlockToastBottomDemotion: 0x%X", wp.Flags)
	}
}

func TestPositionAndRaiseTopMostNoActivateIncludesNoOwnerZOrder(t *testing.T) {
	// Verify both positioned and fallback flag constants include SWP_NOOWNERZORDER + SWP_NOACTIVATE + SWP_SHOWWINDOW
	// and never include SWP_NOZORDER.
	for name, fl := range map[string]uint32{
		"positioned": toastRaisePosFlags,
		"fallback":   toastRaiseZOnlyFlags,
	} {
		want := uint32(swpNoSize | swpNoActivate | swpShowWindow | swpNoOwnerZOrder)
		if fl&want != want {
			t.Fatalf("%s flags=0x%X missing required bits from 0x%X", name, fl, want)
		}
		if fl&swpNoZOrder != 0 {
			t.Fatalf("%s flags=0x%X must not set SWP_NOZORDER", name, fl)
		}
	}

	// Verify runtime fallback path (invalid HWND -> GetWindowRect fails) calls setWindowPosFn with HWND_TOPMOST
	// and SWP_NOOWNERZORDER, and zero HWND makes zero calls.
	orig := setWindowPosFn
	t.Cleanup(func() { setWindowPosFn = orig })

	var calls int
	var gotHWND, gotAfter uintptr
	var gotFlags uint32
	setWindowPosFn = func(hwnd, insertAfter uintptr, x, y, cx, cy int, flags uint32) {
		calls++
		gotHWND = hwnd
		gotAfter = insertAfter
		gotFlags = flags
	}

	PositionAndRaiseTopMostNoActivate(0, 16)
	if calls != 0 {
		t.Fatalf("zero HWND must not invoke SetWindowPos, got %d calls", calls)
	}

	const fakeInvalidHWND = uintptr(0x1)
	PositionAndRaiseTopMostNoActivate(fakeInvalidHWND, 16)
	if calls != 1 {
		t.Fatalf("expected 1 SetWindowPos call, got %d", calls)
	}
	if gotHWND != fakeInvalidHWND || gotAfter != hwndTopMost {
		t.Fatalf("expected hwnd=0x%X insertAfter=HWND_TOPMOST, got hwnd=0x%X after=0x%X", fakeInvalidHWND, gotHWND, gotAfter)
	}
	if gotFlags&swpNoOwnerZOrder == 0 || gotFlags&swpNoActivate == 0 || gotFlags&swpShowWindow == 0 {
		t.Fatalf("fallback SetWindowPos missing SWP_NOOWNERZORDER/SWP_NOACTIVATE/SWP_SHOWWINDOW: 0x%X", gotFlags)
	}
}
