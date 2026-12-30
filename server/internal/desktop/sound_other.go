//go:build !windows && !darwin && !linux

package desktop

// PlayNotificationSound is a no-op stub on unsupported OS targets.
func PlayNotificationSound() {}

// StopNotificationSound is a no-op stub on unsupported OS targets.
func StopNotificationSound() {}
