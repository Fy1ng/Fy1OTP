//go:build darwin && cgo

package desktop

/*
#cgo CFLAGS: -x objective-c -fobjc-arc
#cgo LDFLAGS: -framework Cocoa

#import <Cocoa/Cocoa.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
	int pid;
	char *bundleID;
} fy1otpMacFrontApp;

static fy1otpMacFrontApp fy1otpInspectMacFrontApp(void) {
	__block fy1otpMacFrontApp res = {0, NULL};
	void (^work)(void) = ^{
		@autoreleasepool {
			NSRunningApplication *app = [[NSWorkspace sharedWorkspace] frontmostApplication];
			if (app == nil) {
				return;
			}
			res.pid = (int)[app processIdentifier];
			NSString *bid = [app bundleIdentifier];
			if (bid != nil) {
				const char *utf8 = [bid UTF8String];
				if (utf8 != NULL) {
					res.bundleID = strdup(utf8);
				}
			}
		}
	};
	if ([NSThread isMainThread] || NSApp == nil || ![NSApp isRunning]) {
		work();
	} else {
		dispatch_sync(dispatch_get_main_queue(), work);
	}
	return res;
}
*/
import "C"

import (
	"os"
	"unsafe"
)

// InspectForegroundWindow inspects macOS's frontmost application via NSWorkspace (zero Screen Recording
// or Accessibility TCC permissions required). IsOwnProcess indicates whether Fy1OTP itself is active;
// callers combine that with Wails main-window focus tracking to determine IsMainWindow accurately.
func InspectForegroundWindow(_ uintptr) ForegroundInfo {
	res := C.fy1otpInspectMacFrontApp()
	var bundleID string
	if res.bundleID != nil {
		bundleID = C.GoString(res.bundleID)
		C.free(unsafe.Pointer(res.bundleID))
	}

	info := ForegroundInfo{
		ProcessName: bundleID,
	}
	if int(res.pid) > 0 && int(res.pid) == os.Getpid() {
		info.IsOwnProcess = true
		return info
	}

	fam, isBrowser := ClassifyMacBundleID(bundleID)
	info.BrowserFamily = fam
	info.IsBrowser = isBrowser
	return info
}

// PositionAndRaiseTopMostNoActivate is unused on macOS (positioning uses Wails SetPosition + NonActivating NSPanel).
func PositionAndRaiseTopMostNoActivate(_ uintptr, _ int) {}

// BlockToastBottomDemotion is unused on macOS.
func BlockToastBottomDemotion(_, _ uintptr) bool { return false }
