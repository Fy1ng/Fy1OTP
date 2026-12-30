package desktop

import (
	_ "embed"
	"runtime"
)

// TrayStatus represents the semantic status dot color on the frameless system tray icon (Scheme A).
type TrayStatus string

const (
	TrayStatusOnline       TrayStatus = "online"
	TrayStatusUnread       TrayStatus = "unread"
	TrayStatusWarning      TrayStatus = "warning"
	TrayStatusDisconnected TrayStatus = "disconnected"
)

// TrayStatusInput summarizes live desktop runtime signals used to choose the tray dot color.
type TrayStatusInput struct {
	Disconnected bool
	UnreadCount  int
	HasWarning   bool
}

// ComputeTrayStatus resolves the canonical Scheme A tray dot priority:
// disconnected (red) > unread OTP (warm orange) > warning/reconnecting (amber) > online (brand sky blue).
func ComputeTrayStatus(in TrayStatusInput) TrayStatus {
	if in.Disconnected {
		return TrayStatusDisconnected
	}
	if in.UnreadCount > 0 {
		return TrayStatusUnread
	}
	if in.HasWarning {
		return TrayStatusWarning
	}
	return TrayStatusOnline
}

//go:embed assets/appicon-256.png
var appIconPNG []byte

//go:embed assets/tray-64.png
var trayIconPNG []byte

//go:embed assets/tray-template-64.png
var trayTemplateIconPNG []byte

//go:embed assets/tray-dark-online.png
var trayDarkOnlinePNG []byte

//go:embed assets/tray-dark-unread.png
var trayDarkUnreadPNG []byte

//go:embed assets/tray-dark-warning.png
var trayDarkWarningPNG []byte

//go:embed assets/tray-dark-disconnected.png
var trayDarkDisconnectedPNG []byte

//go:embed assets/tray-light-online.png
var trayLightOnlinePNG []byte

//go:embed assets/tray-light-unread.png
var trayLightUnreadPNG []byte

//go:embed assets/tray-light-warning.png
var trayLightWarningPNG []byte

//go:embed assets/tray-light-disconnected.png
var trayLightDisconnectedPNG []byte

//go:embed assets/tray-dark-online.ico
var trayDarkOnlineICO []byte

//go:embed assets/tray-dark-unread.ico
var trayDarkUnreadICO []byte

//go:embed assets/tray-dark-warning.ico
var trayDarkWarningICO []byte

//go:embed assets/tray-dark-disconnected.ico
var trayDarkDisconnectedICO []byte

//go:embed assets/tray-light-online.ico
var trayLightOnlineICO []byte

//go:embed assets/tray-light-unread.ico
var trayLightUnreadICO []byte

//go:embed assets/tray-light-warning.ico
var trayLightWarningICO []byte

//go:embed assets/tray-light-disconnected.ico
var trayLightDisconnectedICO []byte

// AppIconPNG returns the canonical 256x256 full-color Fy1OTP desktop app icon PNG.
func AppIconPNG() []byte {
	return appIconPNG
}

// TrayIconPNG returns the canonical 64x64 frameless Fy1OTP system tray icon PNG (default dark-taskbar online).
func TrayIconPNG() []byte {
	return trayIconPNG
}

// TrayTemplateIconPNG returns the monochrome template tray icon PNG (macOS menu bar).
func TrayTemplateIconPNG() []byte {
	return trayTemplateIconPNG
}

// TrayStatusIconPNG returns the 64x64 frameless system tray icon PNG matching the given live status
// and OS taskbar polarity (darkTaskbar=true uses crisp white bars; false uses deep charcoal bars).
func TrayStatusIconPNG(status TrayStatus, darkTaskbar bool) []byte {
	if darkTaskbar {
		switch status {
		case TrayStatusUnread:
			return trayDarkUnreadPNG
		case TrayStatusWarning:
			return trayDarkWarningPNG
		case TrayStatusDisconnected:
			return trayDarkDisconnectedPNG
		default:
			return trayDarkOnlinePNG
		}
	}
	switch status {
	case TrayStatusUnread:
		return trayLightUnreadPNG
	case TrayStatusWarning:
		return trayLightWarningPNG
	case TrayStatusDisconnected:
		return trayLightDisconnectedPNG
	default:
		return trayLightOnlinePNG
	}
}

// TrayStatusIconICO returns a multi-DPI frameless ICO (16/20/24/28/32/36/40/48/64px native frames)
// so Windows picks an exact 1:1 SM_CXSMICON frame without nearest-neighbor GDI downscaling.
func TrayStatusIconICO(status TrayStatus, darkTaskbar bool) []byte {
	if darkTaskbar {
		switch status {
		case TrayStatusUnread:
			return trayDarkUnreadICO
		case TrayStatusWarning:
			return trayDarkWarningICO
		case TrayStatusDisconnected:
			return trayDarkDisconnectedICO
		default:
			return trayDarkOnlineICO
		}
	}
	switch status {
	case TrayStatusUnread:
		return trayLightUnreadICO
	case TrayStatusWarning:
		return trayLightWarningICO
	case TrayStatusDisconnected:
		return trayLightDisconnectedICO
	default:
		return trayLightOnlineICO
	}
}

// TrayStatusIconForPlatform returns the multi-DPI ICO on Windows (avoiding GDI nearest-neighbor scaling)
// and the 64x64 PNG on non-Windows platforms.
func TrayStatusIconForPlatform(status TrayStatus, darkTaskbar bool) []byte {
	if runtime.GOOS == "windows" {
		return TrayStatusIconICO(status, darkTaskbar)
	}
	return TrayStatusIconPNG(status, darkTaskbar)
}
