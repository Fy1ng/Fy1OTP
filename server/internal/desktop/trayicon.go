package desktop

import _ "embed"

//go:embed assets/appicon-256.png
var appIconPNG []byte

//go:embed assets/tray-64.png
var trayIconPNG []byte

//go:embed assets/tray-template-64.png
var trayTemplateIconPNG []byte

// AppIconPNG returns the canonical 256x256 full-color Fy1OTP desktop app icon PNG.
func AppIconPNG() []byte {
	return appIconPNG
}

// TrayIconPNG returns the canonical 64x64 full-color Fy1OTP system tray icon PNG (Windows/Linux).
func TrayIconPNG() []byte {
	return trayIconPNG
}

// TrayTemplateIconPNG returns the monochrome template tray icon PNG (macOS menu bar).
func TrayTemplateIconPNG() []byte {
	return trayTemplateIconPNG
}
