package desktop

import (
	"path/filepath"
	"strings"

	"github.com/fy1ng/fy1otp/internal/config"
	"github.com/fy1ng/fy1otp/internal/otp"
)

// ForegroundInfo summarizes the current OS foreground window for notification suppression decisions.
type ForegroundInfo struct {
	HWND          uintptr
	IsMainWindow  bool
	IsOwnProcess  bool
	IsBrowser     bool
	BrowserFamily string
	Minimized     bool
	ProcessName   string
}

// ClassifyBrowserExe classifies an executable name (or path) into a normalized browser family.
func ClassifyBrowserExe(rawPathOrName string) (family string, isBrowser bool) {
	base := strings.ToLower(strings.TrimSpace(filepath.Base(strings.ReplaceAll(rawPathOrName, "\\", "/"))))
	switch base {
	case "chrome.exe", "google chrome", "chrome":
		return "chrome", true
	case "msedge.exe", "microsoft edge", "msedge":
		return "edge", true
	case "brave.exe", "brave":
		return "brave", true
	case "firefox.exe", "firefox", "zen.exe", "floorp.exe", "librewolf.exe":
		return "firefox", true
	case "vivaldi.exe", "vivaldi":
		return "vivaldi", true
	case "opera.exe", "opera_gx.exe", "opera":
		return "opera", true
	case "arc.exe", "arc":
		return "arc", true
	case "chromium.exe", "chromium":
		return "chromium", true
	case "360chrome.exe", "360chromex.exe", "qqbrowser.exe", "centbrowser.exe", "thorium.exe", "ungoogled-chromium.exe":
		return "", true
	default:
		return "", false
	}
}

// NotifyPolicyInput captures all signals needed to decide whether to display a desktop OTP alert.
type NotifyPolicyInput struct {
	Mode                     string
	Trigger                  string
	BypassSuppression        bool
	MainWindowForeground     bool
	OSForegroundIsBrowser    bool
	OSForegroundMinimized    bool
	ExtensionReportsOtpFocus bool
}

// ShouldNotify evaluates whether a desktop OTP alert (and its sound) should fire.
// Contract:
//   - Mode == "off" ALWAYS suppresses (even if BypassSuppression is false; test preview uses explicit mode check).
//   - Main window foreground (and not minimized) ALWAYS suppresses live OTP alerts.
//   - Trigger == "when_no_otp_input" suppresses ONLY when OS confirms a non-minimized foreground browser
//     AND a verified loopback browser extension reports focused + active tab has an OTP input field.
//   - Trigger == "always" notifies whenever the Fy1OTP main window is not foreground.
func ShouldNotify(in NotifyPolicyInput) (notify bool, reason string) {
	mode := config.NormalizeNotifyMode(in.Mode)
	if mode == config.NotifyModeOff {
		return false, "notify_off"
	}
	if in.BypassSuppression {
		return true, "test_preview"
	}
	if in.MainWindowForeground {
		return false, "main_window_foreground"
	}
	trigger := config.NormalizeNotifyTrigger(in.Trigger)
	if trigger == config.NotifyTriggerAlways {
		return true, "always_notify"
	}
	if in.OSForegroundIsBrowser && !in.OSForegroundMinimized && in.ExtensionReportsOtpFocus {
		return false, "browser_otp_field_active"
	}
	return true, "notify_allowed"
}

// NativeNotificationContent builds Windows native Toast title & body.
// Privacy invariant (B01): when hideCode is true, NO untrusted strings (Issuer, SourceLabel, Sender, Code)
// may enter ANY toast field because Windows persists toast XML and action arguments in wpndatabase.db.
func NativeNotificationContent(entry otp.Entry, hideCode bool) (title string, body string) {
	channelLabel := "验证码"
	switch strings.ToLower(strings.TrimSpace(entry.Channel)) {
	case "email":
		channelLabel = "邮箱验证码"
	case "sms":
		channelLabel = "短信验证码"
	}
	if hideCode {
		return "Fy1OTP · 收到新验证码", "来源: " + channelLabel + " · 点击下方「复制」直接写入剪贴板并标已读"
	}
	issuer := strings.TrimSpace(entry.Issuer)
	if issuer == "" {
		issuer = channelLabel
	}
	if len([]rune(issuer)) > 40 {
		issuer = string([]rune(issuer)[:40])
	}
	return "Fy1OTP · " + issuer, "验证码: " + strings.TrimSpace(entry.Code) + " · 点击「复制」自动标已读"
}

// SafeToastWindowPos computes bottom-right DIP coordinates inside the primary monitor WorkArea,
// clamped so small screens never push the toast off-screen.
func SafeToastWindowPos(workAreaX, workAreaY, workAreaW, workAreaH, toastW, toastH, margin int) (x, y int) {
	if margin < 0 {
		margin = 0
	}
	x = workAreaX + workAreaW - toastW - margin
	y = workAreaY + workAreaH - toastH - margin
	if x < workAreaX+margin {
		x = workAreaX
	}
	if y < workAreaY+margin {
		y = workAreaY
	}
	return x, y
}
