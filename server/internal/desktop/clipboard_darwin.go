//go:build darwin && cgo

package desktop

/*
#cgo CFLAGS: -x objective-c -fobjc-arc
#cgo LDFLAGS: -framework Cocoa

#import <Cocoa/Cocoa.h>
#include <stdlib.h>

static int fy1otpCopySecretMac(const char *utf8Text) {
	if (utf8Text == NULL || utf8Text[0] == '\0') {
		return 0;
	}
	__block int ok = 0;
	NSString *text = [NSString stringWithUTF8String:utf8Text];
	if (text == nil) {
		return 0;
	}
	void (^work)(void) = ^{
		@autoreleasepool {
			NSPasteboard *pb = [NSPasteboard generalPasteboard];
			if (pb == nil) {
				ok = 0;
				return;
			}
			// Prevent Universal Clipboard (Handoff / iCloud) from broadcasting OTP to other Apple devices.
			[pb prepareForNewContentsWithOptions:NSPasteboardContentsCurrentHostOnly];

			NSPasteboardItem *item = [[NSPasteboardItem alloc] init];
			BOOL wroteString = [item setString:text forType:NSPasteboardTypeString];
			// Standard nspasteboard.org markers respected by Maccy, Raycast, Alfred, Paste, 1Password, etc.
			// Require ALL THREE representations to succeed before publishing OTP to the general pasteboard.
			BOOL wroteConcealed = [item setData:[NSData data] forType:@"org.nspasteboard.ConcealedType"];
			BOOL wroteTransient = [item setData:[NSData data] forType:@"org.nspasteboard.TransientType"];

			if (wroteString && wroteConcealed && wroteTransient && [pb writeObjects:@[item]]) {
				ok = 1;
			} else {
				ok = 0;
			}
		}
	};

	if ([NSThread isMainThread] || NSApp == nil || ![NSApp isRunning]) {
		work();
	} else {
		dispatch_sync(dispatch_get_main_queue(), work);
	}
	return ok;
}
*/
import "C"

import (
	"errors"
	"unsafe"
)

// CopySecretText writes text to the macOS general pasteboard with CurrentHostOnly (disabling
// Universal Clipboard handoff) plus org.nspasteboard.ConcealedType and org.nspasteboard.TransientType.
func CopySecretText(text string) error {
	if text == "" {
		return errors.New("empty clipboard text")
	}
	cText := C.CString(text)
	defer C.free(unsafe.Pointer(cText))
	if C.fy1otpCopySecretMac(cText) == 0 {
		return errors.New("无法写入 macOS 系统剪贴板")
	}
	return nil
}
