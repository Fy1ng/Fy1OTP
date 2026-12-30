//go:build !windows && !(darwin && cgo) && !linux

package desktop

// InspectForegroundWindow returns an empty stub on unsupported targets (fail-open to notify).
func InspectForegroundWindow(_ uintptr) ForegroundInfo {
	return ForegroundInfo{}
}

// PositionAndRaiseTopMostNoActivate is a no-op stub on non-Windows targets.
func PositionAndRaiseTopMostNoActivate(_ uintptr, _ int) {}

// BlockToastBottomDemotion is a no-op stub on non-Windows targets.
func BlockToastBottomDemotion(_, _ uintptr) bool { return false }
