package desktop

import "errors"

// ErrNativePrivacyClipboardUnsupported is returned on platforms where Fy1OTP has no OS-native
// privacy-marked clipboard writer (e.g., Linux X11/Wayland where no universal concealment hint exists).
var ErrNativePrivacyClipboardUnsupported = errors.New("native privacy clipboard unsupported on this OS")
