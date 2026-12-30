#!/usr/bin/env bash
set -euo pipefail

# Deterministic verification script for Grok Build Ubuntu Linux Cloud Agents (Ubuntu 24.04+ / GTK4 + WebKitGTK 6.0).
# Runs automated tests, verifies CGO_ENABLED=0 headless isolation, builds Linux desktop package,
# and validates runtime behavior & honest Linux degradation (native notifications, no broken custom toast).

if [[ "$(uname -s)" != "Linux" ]]; then
  echo "Error: verify-linux-cloud.sh must be run on Linux." >&2
  exit 1
fi

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

echo "==> [1/6] Check GTK4 / WebKitGTK 6.0 toolchain"
pkg-config --modversion gtk4 webkitgtk-6.0

echo "==> [2/6] Web unit tests + production build"
(
  cd "${REPO_ROOT}/web"
  pnpm install --frozen-lockfile
  node --test tests/*.test.ts
  pnpm run build
)

echo "==> [3/6] Extension typecheck + Vitest + dual Chromium/Firefox build"
(
  cd "${REPO_ROOT}/extension"
  npm install
  npm run typecheck
  npm test
  npm run build
)

echo "==> [4/6] Go full race test suite (CGO_ENABLED=1 on Linux)"
(
  cd "${REPO_ROOT}/server"
  CGO_ENABLED=1 go test -race -count=1 ./...
)

echo "==> [5/6] Verify headless server builds cleanly with CGO_ENABLED=0 and zero Wails/GUI deps"
(
  cd "${REPO_ROOT}/server"
  DEPS_OUT="$(CGO_ENABLED=0 go list -deps ./cmd/fy1otp-server)"
  if printf '%s\n' "${DEPS_OUT}" | grep -E 'wailsapp/wails|internal/desktop'; then
    echo "FAIL: headless server dependency tree leaked GUI/Wails packages!" >&2
    exit 1
  fi
  CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /tmp/fy1otp-server-linux-smoke ./cmd/fy1otp-server
  /tmp/fy1otp-server-linux-smoke -version
  rm -f /tmp/fy1otp-server-linux-smoke
)

echo "==> [6/6] Package Linux desktop bundle + desktop entry"
"${REPO_ROOT}/scripts/package-linux-desktop.sh" "${REPO_ROOT}/dist/linux"

cat <<'CHECKLIST'
========================================================================
Linux Remote Desktop Visual & Interactive Acceptance Checklist
========================================================================
1. Install user desktop launcher & launch in graphical session (X11 or Wayland):
   dist/linux/fy1otp-desktop-*/install-user.sh
   ~/.local/bin/fy1otp-desktop -window-title "Fy1OTP [Linux 云机验收]" &
2. Main Window & Native Decorations:
   - Pure light UI inside standard GTK4 window frame; NO Windows custom titlebar controls.
   - Open 「设置」 -> 「桌面通知与提醒」: confirm 「自绘制悬浮通知」 is hidden/omitted cleanly,
     showing 「系统原生通知」 and 「关闭通知」 with the honest Linux hint.
3. Redacted Native D-Bus Notification & Audio:
   - Click 「发送测试通知」 and verify D-Bus desktop notification appears without plaintext OTP
     and chime plays cleanly at normal pitch/speed (pw-play / paplay / aplay).
4. Single-Instance Window Recovery (critical when GNOME lacks AppIndicator tray):
   - Close the main window (stays running in background), then launch `~/.local/bin/fy1otp-desktop`
     a second time and confirm the existing instance brings the main window back immediately.
5. Autostart Desktop Entry:
   - Toggle 开机自启 in 设置 and inspect `${XDG_CONFIG_HOME:-$HOME/.config}/autostart/io.github.fy1ng.fy1otp.desktop`.
CHECKLIST
