#!/usr/bin/env bash
set -euo pipefail

if [[ "$(uname -s)" != "Linux" ]]; then
  echo "Error: package-linux-desktop.sh must be run on Linux." >&2
  exit 1
fi

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RAW_OUT_DIR="${1:-${REPO_ROOT}/dist/linux}"
mkdir -p "${RAW_OUT_DIR}"
OUT_DIR="$(cd "${RAW_OUT_DIR}" && pwd)"
APP_ID="io.github.fy1ng.fy1otp"

if ! command -v pkg-config >/dev/null 2>&1 || ! pkg-config --exists gtk4 webkitgtk-6.0; then
  echo "Error: GTK4 and WebKitGTK 6.0 development headers are required for Wails v3 on Linux." >&2
  echo "On Ubuntu 24.04+ / Debian 13+: sudo apt-get update && sudo apt-get install -y build-essential pkg-config libgtk-4-dev libwebkitgtk-6.0-dev" >&2
  echo "On Fedora 40+:                sudo dnf install -y gcc pkgconf-pkg-config gtk4-devel webkitgtk6.0-devel" >&2
  exit 1
fi

VERSION="$(sed -n 's/.*AppVersion[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' "${REPO_ROOT}/server/internal/api/server.go" | head -n 1)"
if [[ -z "${VERSION}" ]]; then
  echo "Failed to detect AppVersion from server/internal/api/server.go" >&2
  exit 1
fi

ARCH="$(uname -m)"
case "${ARCH}" in
  x86_64)  GO_ARCH="amd64" ;;
  aarch64) GO_ARCH="arm64" ;;
  *)       GO_ARCH="${ARCH}" ;;
esac

STAGE_DIR="${OUT_DIR}/fy1otp-desktop-v${VERSION}-linux-${GO_ARCH}"
rm -rf "${STAGE_DIR}"
mkdir -p "${STAGE_DIR}/bin" "${STAGE_DIR}/share/applications" "${STAGE_DIR}/share/icons/hicolor/256x256/apps"

echo "==> [1/3] Building shared Web UI..."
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

echo "==> [2/3] Compiling fy1otp-desktop (GTK4 + WebKitGTK 6.0, CGO_ENABLED=1)..."
(
  cd "${REPO_ROOT}/server"
  CGO_ENABLED=1 go build -trimpath -ldflags="-s -w" -o "${STAGE_DIR}/bin/fy1otp-desktop" ./cmd/fy1otp-desktop
)
if [[ ! -x "${STAGE_DIR}/bin/fy1otp-desktop" ]]; then
  echo "Error: compiled binary missing at ${STAGE_DIR}/bin/fy1otp-desktop" >&2
  exit 1
fi

echo "==> [3/3] Staging FreeDesktop launcher, icon, and user install helper..."
cp "${REPO_ROOT}/server/internal/desktop/assets/appicon-256.png" \
   "${STAGE_DIR}/share/icons/hicolor/256x256/apps/${APP_ID}.png"

cat > "${STAGE_DIR}/share/applications/${APP_ID}.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=Fy1OTP
Comment=Real-time SMS & Email OTP collector and relay
Exec=fy1otp-desktop
Icon=${APP_ID}
Categories=Utility;Network;
Terminal=false
StartupNotify=true
StartupWMClass=${APP_ID}
EOF

cat > "${STAGE_DIR}/install-user.sh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
SELF_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PREFIX="${HOME}/.local"
mkdir -p "${PREFIX}/bin" "${PREFIX}/share/applications" "${PREFIX}/share/icons/hicolor/256x256/apps"
install -m 0755 "${SELF_DIR}/bin/fy1otp-desktop" "${PREFIX}/bin/fy1otp-desktop"
install -m 0644 "${SELF_DIR}/share/icons/hicolor/256x256/apps/io.github.fy1ng.fy1otp.png" \
  "${PREFIX}/share/icons/hicolor/256x256/apps/io.github.fy1ng.fy1otp.png"
sed "s|^Exec=.*|Exec=\"${PREFIX}/bin/fy1otp-desktop\"|" \
  "${SELF_DIR}/share/applications/io.github.fy1ng.fy1otp.desktop" \
  > "${PREFIX}/share/applications/io.github.fy1ng.fy1otp.desktop"
command -v update-desktop-database >/dev/null 2>&1 && update-desktop-database "${PREFIX}/share/applications" || true
echo "Installed Fy1OTP to ${PREFIX}/bin/fy1otp-desktop"
EOF
chmod +x "${STAGE_DIR}/install-user.sh"

TAR_OUT="${OUT_DIR}/fy1otp-desktop-v${VERSION}-linux-${GO_ARCH}.tar.gz"
rm -f "${TAR_OUT}"
tar -C "${OUT_DIR}" -czf "${TAR_OUT}" "$(basename "${STAGE_DIR}")"

echo "==> Done:"
echo "    Staged Dir: ${STAGE_DIR}"
echo "    Archive:    ${TAR_OUT}"
