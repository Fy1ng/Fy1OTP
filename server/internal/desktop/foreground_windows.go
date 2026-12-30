//go:build windows

package desktop

import (
	"syscall"
	"unsafe"
)

const (
	gaRoot                  = 2
	gaRootOwner             = 3
	processQueryLimitedInfo = 0x1000
	hwndBottom              = uintptr(1)
	hwndTopMost             = ^uintptr(0) // -1
	swpNoSize               = 0x0001
	swpNoMove               = 0x0002
	swpNoZOrder             = 0x0004
	swpNoActivate           = 0x0010
	swpShowWindow           = 0x0040
	swpNoOwnerZOrder        = 0x0200
	monitorDefaultToPrimary = 1

	toastRaisePosFlags   = swpNoSize | swpNoActivate | swpShowWindow | swpNoOwnerZOrder
	toastRaiseZOnlyFlags = swpNoMove | swpNoSize | swpNoActivate | swpShowWindow | swpNoOwnerZOrder
)

// ToastWindowPos matches the Win32 tagWINDOWPOS ABI passed as LPARAM to WM_WINDOWPOSCHANGING.
type ToastWindowPos struct {
	Hwnd            uintptr
	HwndInsertAfter uintptr
	X               int32
	Y               int32
	Cx              int32
	Cy              int32
	Flags           uint32
}

type winRect struct {
	Left   int32
	Top    int32
	Right  int32
	Bottom int32
}

type winPoint struct {
	X int32
	Y int32
}

type monitorInfo struct {
	cbSize    uint32
	rcMonitor winRect
	rcWork    winRect
	dwFlags   uint32
}

var (
	user32FgDLL               = syscall.NewLazyDLL("user32.dll")
	kernel32FgDLL             = syscall.NewLazyDLL("kernel32.dll")
	procGetForegroundWindow   = user32FgDLL.NewProc("GetForegroundWindow")
	procIsIconic              = user32FgDLL.NewProc("IsIconic")
	procGetAncestor           = user32FgDLL.NewProc("GetAncestor")
	procGetWindowThreadProcID = user32FgDLL.NewProc("GetWindowThreadProcessId")
	procSetWindowPos          = user32FgDLL.NewProc("SetWindowPos")
	procGetWindowRect         = user32FgDLL.NewProc("GetWindowRect")
	procMonitorFromPoint      = user32FgDLL.NewProc("MonitorFromPoint")
	procGetMonitorInfoW       = user32FgDLL.NewProc("GetMonitorInfoW")
	procGetDpiForWindow       = user32FgDLL.NewProc("GetDpiForWindow")
	procOpenProcess           = kernel32FgDLL.NewProc("OpenProcess")
	procCloseHandle           = kernel32FgDLL.NewProc("CloseHandle")
	procQueryFullProcImgNameW = kernel32FgDLL.NewProc("QueryFullProcessImageNameW")

	// Test seam defaulting to user32 SetWindowPos so unit tests can assert exact flags on both branches.
	setWindowPosFn = func(hwnd, insertAfter uintptr, x, y, cx, cy int, flags uint32) {
		_, _, _ = procSetWindowPos.Call(
			hwnd,
			insertAfter,
			uintptr(x), uintptr(y),
			uintptr(cx), uintptr(cy),
			uintptr(flags),
		)
	}
)

// GuardToastWindowPosChanging neutralizes Wails's ShowInactive HWND_BOTTOM Z-order push on the
// floating toast window so its creation-time WS_EX_TOPMOST bit is never stripped.
func GuardToastWindowPosChanging(expectedHWND uintptr, wp *ToastWindowPos) bool {
	if expectedHWND == 0 || wp == nil || wp.Hwnd != expectedHWND {
		return false
	}
	if wp.HwndInsertAfter == hwndBottom && (wp.Flags&swpNoZOrder) == 0 {
		wp.Flags |= swpNoZOrder | swpNoOwnerZOrder
		return true
	}
	return false
}

// BlockToastBottomDemotion inspects a Windows WM_WINDOWPOSCHANGING LPARAM (*WINDOWPOS)
// for the floating toast window and blocks HWND_BOTTOM Z-order demotion in-place.
func BlockToastBottomDemotion(hwnd, lParam uintptr) bool {
	if hwnd == 0 || lParam == 0 {
		return false
	}
	// lParam is a kernel-provided non-Go pointer to a live Win32 WINDOWPOS struct on the WndProc stack.
	wp := (*ToastWindowPos)(*(*unsafe.Pointer)(unsafe.Pointer(&lParam)))
	return GuardToastWindowPosChanging(hwnd, wp)
}

// InspectForegroundWindow inspects the current OS foreground window (<0.1ms, non-blocking).
// mainHWND must be the live Fy1OTP main window HWND (or 0 when hidden/closed); two zero HWNDs NEVER match.
// Toast HWND is intentionally excluded from mainHWND so an active toast never suppresses subsequent OTPs.
func InspectForegroundWindow(mainHWND uintptr) ForegroundInfo {
	fg, _, _ := procGetForegroundWindow.Call()
	if fg == 0 {
		return ForegroundInfo{}
	}
	minimized := false
	if r, _, _ := procIsIconic.Call(fg); r != 0 {
		minimized = true
	}

	info := ForegroundInfo{
		HWND:      fg,
		Minimized: minimized,
	}

	if mainHWND != 0 {
		root, _, _ := procGetAncestor.Call(fg, gaRoot)
		rootOwner, _, _ := procGetAncestor.Call(fg, gaRootOwner)
		if fg == mainHWND || root == mainHWND || rootOwner == mainHWND {
			mainMin := false
			if r, _, _ := procIsIconic.Call(mainHWND); r != 0 {
				mainMin = true
			}
			info.IsMainWindow = !mainMin && !minimized
			return info
		}
	}

	var pid uint32
	_, _, _ = procGetWindowThreadProcID.Call(fg, uintptr(unsafe.Pointer(&pid)))
	if pid == 0 {
		return info
	}

	hProc, _, _ := procOpenProcess.Call(processQueryLimitedInfo, 0, uintptr(pid))
	if hProc == 0 {
		return info
	}
	defer func() {
		_, _, _ = procCloseHandle.Call(hProc)
	}()

	buf := make([]uint16, 512)
	size := uint32(len(buf))
	r, _, _ := procQueryFullProcImgNameW.Call(hProc, 0, uintptr(unsafe.Pointer(&buf[0])), uintptr(unsafe.Pointer(&size)))
	if r == 0 || size == 0 {
		return info
	}
	fullPath := syscall.UTF16ToString(buf[:size])
	info.ProcessName = fullPath
	fam, isBrowser := ClassifyBrowserExe(fullPath)
	info.BrowserFamily = fam
	info.IsBrowser = isBrowser
	return info
}

// PositionAndRaiseTopMostNoActivate positions hwnd at the bottom-right of the primary monitor's
// physical work area (matching hwnd's real DPI-scaled dimensions) and places it at HWND_TOPMOST
// in a single non-activating SetWindowPos call with SWP_NOOWNERZORDER so Windows does not reject
// topmost promotion via the UI thread's implicit IME/main-window ownership chain.
func PositionAndRaiseTopMostNoActivate(hwnd uintptr, marginDIP int) {
	if hwnd == 0 {
		return
	}
	var wRect winRect
	rWin, _, _ := procGetWindowRect.Call(hwnd, uintptr(unsafe.Pointer(&wRect)))
	hMon, _, _ := procMonitorFromPoint.Call(0, monitorDefaultToPrimary)
	var mi monitorInfo
	mi.cbSize = uint32(unsafe.Sizeof(mi))
	rMon := uintptr(0)
	if hMon != 0 {
		rMon, _, _ = procGetMonitorInfoW.Call(hMon, uintptr(unsafe.Pointer(&mi)))
	}
	if rWin != 0 && rMon != 0 {
		winW := int(wRect.Right - wRect.Left)
		winH := int(wRect.Bottom - wRect.Top)
		dpi := 96
		if procGetDpiForWindow.Find() == nil {
			if d, _, _ := procGetDpiForWindow.Call(hwnd); d >= 96 && d <= 480 {
				dpi = int(d)
			}
		}
		marginPx := (marginDIP*dpi + 48) / 96
		x, y := SafeToastWindowPos(
			int(mi.rcWork.Left),
			int(mi.rcWork.Top),
			int(mi.rcWork.Right-mi.rcWork.Left),
			int(mi.rcWork.Bottom-mi.rcWork.Top),
			winW,
			winH,
			marginPx,
		)
		setWindowPosFn(hwnd, hwndTopMost, x, y, 0, 0, toastRaisePosFlags)
		return
	}
	setWindowPosFn(hwnd, hwndTopMost, 0, 0, 0, 0, toastRaiseZOnlyFlags)
}
