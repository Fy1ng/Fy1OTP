//go:build !windows

package desktop

// InspectForegroundWindow returns an empty stub on non-Windows targets (fail-open to notify).
func InspectForegroundWindow(mainHWND uintptr) ForegroundInfo {
	return ForegroundInfo{}
}

// PositionAndRaiseTopMostNoActivate is a no-op stub on non-Windows targets.
func PositionAndRaiseTopMostNoActivate(hwnd uintptr, marginDIP int) {}
