#!/usr/bin/env bash
set -euo pipefail

if [[ "$(uname -s)" != "Darwin" ]]; then
  echo "Error: package-macos-app.sh must be run on macOS." >&2
  exit 1
fi

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RAW_OUT_DIR="${1:-${REPO_ROOT}/dist/macos}"
mkdir -p "${RAW_OUT_DIR}"
OUT_DIR="$(cd "${RAW_OUT_DIR}" && pwd)"
APP_NAME="Fy1OTP"
BUNDLE_ID="io.github.fy1ng.fy1otp.desktop"

VERSION="$(sed -n 's/.*AppVersion[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' "${REPO_ROOT}/server/internal/api/server.go" | head -n 1)"
if [[ -z "${VERSION}" ]]; then
  echo "Failed to detect AppVersion from server/internal/api/server.go" >&2
  exit 1
fi

ARCH="$(uname -m)"
echo "==> Packaging ${APP_NAME}.app v${VERSION} (macOS ${ARCH}, CGO_ENABLED=1) into ${OUT_DIR}"

echo "==> [1/5] Building shared Web UI..."
(
  cd "${REPO_ROOT}/web"
  if command -v pnpm >/dev/null 2>&1; then
    pnpm install --frozen-lockfile
    pnpm run build
  else
    npm install
    npm run build
  fi
)

APP_DIR="${OUT_DIR}/${APP_NAME}.app"
CONTENTS_DIR="${APP_DIR}/Contents"
MACOS_DIR="${CONTENTS_DIR}/MacOS"
RESOURCES_DIR="${CONTENTS_DIR}/Resources"

rm -rf "${APP_DIR}"
mkdir -p "${MACOS_DIR}" "${RESOURCES_DIR}"

echo "==> [2/5] Compiling Fy1OTP desktop binary (CGO_ENABLED=1, standard Wails AppKit backend)..."
(
  cd "${REPO_ROOT}/server"
  CGO_ENABLED=1 go build -trimpath -ldflags="-s -w" -o "${MACOS_DIR}/${APP_NAME}" ./cmd/fy1otp-desktop
)
if [[ ! -x "${MACOS_DIR}/${APP_NAME}" ]]; then
  echo "Error: compiled binary missing at ${MACOS_DIR}/${APP_NAME}" >&2
  exit 1
fi

echo "==> [3/5] Generating macOS .icns icon and copying static audio resource..."
SRC_PNG="${REPO_ROOT}/assets/brand/exports/icon-512.png"
if [[ ! -f "${SRC_PNG}" ]]; then
  SRC_PNG="${REPO_ROOT}/server/internal/desktop/assets/appicon-256.png"
fi

ICONSET_DIR="$(mktemp -d)/Fy1OTP.iconset"
mkdir -p "${ICONSET_DIR}"
for sz in 16 32 128 256 512; do
  sips -z "${sz}" "${sz}" "${SRC_PNG}" --out "${ICONSET_DIR}/icon_${sz}x${sz}.png" >/dev/null
  dbl=$((sz * 2))
  if [[ "${dbl}" -le 512 ]]; then
    sips -z "${dbl}" "${dbl}" "${SRC_PNG}" --out "${ICONSET_DIR}/icon_${sz}x${sz}@2x.png" >/dev/null
  fi
done
iconutil -c icns "${ICONSET_DIR}" -o "${RESOURCES_DIR}/Fy1OTP.icns"
rm -rf "$(dirname "${ICONSET_DIR}")"

cp "${REPO_ROOT}/server/internal/desktop/assets/chime_o3.wav" "${RESOURCES_DIR}/chime_o3.wav"

echo "==> [4/5] Writing and validating Info.plist..."
cat > "${CONTENTS_DIR}/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>CFBundleDevelopmentRegion</key>
	<string>zh_CN</string>
	<key>CFBundleDisplayName</key>
	<string>${APP_NAME}</string>
	<key>CFBundleExecutable</key>
	<string>${APP_NAME}</string>
	<key>CFBundleIconFile</key>
	<string>Fy1OTP.icns</string>
	<key>CFBundleIdentifier</key>
	<string>${BUNDLE_ID}</string>
	<key>CFBundleInfoDictionaryVersion</key>
	<string>6.0</string>
	<key>CFBundleName</key>
	<string>${APP_NAME}</string>
	<key>CFBundlePackageType</key>
	<string>APPL</string>
	<key>CFBundleShortVersionString</key>
	<string>${VERSION}</string>
	<key>CFBundleVersion</key>
	<string>${VERSION}</string>
	<key>LSMinimumSystemVersion</key>
	<string>13.0</string>
	<key>LSUIElement</key>
	<false/>
	<key>NSHighResolutionCapable</key>
	<true/>
	<key>NSAppTransportSecurity</key>
	<dict>
		<key>NSAllowsLocalNetworking</key>
		<true/>
	</dict>
</dict>
</plist>
EOF
plutil -lint "${CONTENTS_DIR}/Info.plist"

echo "==> [5/5] Applying ad-hoc code signature (after all resources are finalized)..."
codesign --force --sign - "${APP_DIR}"
codesign --verify --deep --strict --verbose=2 "${APP_DIR}"

ZIP_OUT="${OUT_DIR}/fy1otp-desktop-v${VERSION}-macos-${ARCH}.zip"
rm -f "${ZIP_OUT}"
ditto -c -k --sequesterRsrc --keepParent "${APP_DIR}" "${ZIP_OUT}"

echo "==> Done:"
echo "    App Bundle: ${APP_DIR}"
echo "    Archive:    ${ZIP_OUT}"
echo "Note: Ad-hoc signing enables local UNUserNotificationCenter testing, but is NOT Apple Developer ID notarization."
echo "      End users downloading from GitHub without notarization must allow the app in System Settings -> Privacy & Security or run: xattr -dr com.apple.quarantine Fy1OTP.app"
