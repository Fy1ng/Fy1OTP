//go:build darwin && cgo

package desktop

import (
	"os"
	"os/exec"
	"strings"
	"testing"
)

// TestDarwinCopySecretTextWritesConcealedAndTransientTypes mutates the real macOS pasteboard,
// so it runs only when explicitly opted in via FY1OTP_DARWIN_LIVE_CLIPBOARD_TEST=1.
func TestDarwinCopySecretTextWritesConcealedAndTransientTypes(t *testing.T) {
	if err := CopySecretText(""); err == nil {
		t.Fatalf("empty text must fail")
	}
	if os.Getenv("FY1OTP_DARWIN_LIVE_CLIPBOARD_TEST") != "1" {
		t.Skip("set FY1OTP_DARWIN_LIVE_CLIPBOARD_TEST=1 to exercise live macOS NSPasteboard write")
	}

	const probe = "FY1OTP-MAC-PROBE-482916"
	if err := CopySecretText(probe); err != nil {
		t.Fatalf("CopySecretText on macOS failed: %v", err)
	}

	out, err := exec.Command("/usr/bin/pbpaste").Output()
	if err != nil {
		t.Fatalf("pbpaste failed: %v", err)
	}
	if string(out) != probe {
		// Never log raw clipboard contents in case another process updated the clipboard concurrently.
		t.Fatalf("pbpaste text mismatch (got len=%d, want len=%d)", len(out), len(probe))
	}

	typesOut, err := exec.Command("/usr/bin/osascript",
		"-e", `use framework "AppKit"`,
		"-e", `((current application's NSPasteboard's generalPasteboard())'s types()) as list`,
	).Output()
	if err != nil {
		t.Fatalf("osascript NSPasteboard types failed: %v", err)
	}
	typesStr := string(typesOut)
	if !strings.Contains(typesStr, "org.nspasteboard.ConcealedType") {
		t.Fatalf("missing org.nspasteboard.ConcealedType in pasteboard types")
	}
	if !strings.Contains(typesStr, "org.nspasteboard.TransientType") {
		t.Fatalf("missing org.nspasteboard.TransientType in pasteboard types")
	}
}

func TestDarwinInspectForegroundWindowDoesNotDeadlockOrPanic(t *testing.T) {
	done := make(chan ForegroundInfo, 1)
	go func() {
		done <- InspectForegroundWindow(0)
	}()
	_ = <-done
}
