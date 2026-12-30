#!/usr/bin/env bash
set -euo pipefail

# Deterministic verification script for Grok Build macOS Cloud Agents (macOS 26 Tahoe / Apple Silicon).
# Runs automated tests, verifies CGO_ENABLED=0 headless isolation, builds Fy1OTP.app, and validates
# runtime smoke behavior before Remote Desktop visual acceptance.

if [[ "$(uname -s)" != "Darwin" ]]; then
  echo "Error: verify-macos-cloud.sh must be run on macOS." >&2
  exit 1
fi

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

echo "==> [1/6] Web unit tests + production build"
(
  cd "${REPO_ROOT}/web"
  pnpm install --frozen-lockfile
  node --test tests/*.test.ts
  pnpm run build
)

echo "==> [2/6] Extension typecheck + Vitest + dual Chromium/Firefox build"
(
  cd "${REPO_ROOT}/extension"
  npm install
  npm run typecheck
  npm test
  npm run build
)

echo "==> [3/6] Go full race test suite (CGO_ENABLED=1 on macOS, including live NSPasteboard test)"
(
  cd "${REPO_ROOT}/server"
  CGO_ENABLED=1 FY1OTP_DARWIN_LIVE_CLIPBOARD_TEST=1 go test -race -count=1 ./...
)

echo "==> [4/6] Verify headless server builds cleanly with CGO_ENABLED=0 and zero Wails/GUI deps"
(
  cd "${REPO_ROOT}/server"
  DEPS_OUT="$(CGO_ENABLED=0 go list -deps ./cmd/fy1otp-server)"
  if printf '%s\n' "${DEPS_OUT}" | grep -E 'wailsapp/wails|internal/desktop'; then
    echo "FAIL: headless server dependency tree leaked GUI/Wails packages!" >&2
    exit 1
  fi
  CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /tmp/fy1otp-server-macos-smoke ./cmd/fy1otp-server
  /tmp/fy1otp-server-macos-smoke -version
  rm -f /tmp/fy1otp-server-macos-smoke
)

echo "==> [5/6] Package Fy1OTP.app (Info.plist lint + ad-hoc codesign + .icns + bundled chime_o3.wav)"
"${REPO_ROOT}/scripts/package-macos-app.sh" "${REPO_ROOT}/dist/macos"

echo "==> [6/6] Launch Fy1OTP.app in standard user session (WITHOUT --data-dir so native notifications & single-instance are active)"
APP_PATH="${REPO_ROOT}/dist/macos/Fy1OTP.app"
open -n "${APP_PATH}" --args -window-title "Fy1OTP [macOS 云机验收]"

echo "Waiting for local health endpoint on http://127.0.0.1:18492/api/v1/health..."
for _ in $(seq 1 30); do
  if curl -sf http://127.0.0.1:18492/api/v1/health >/dev/null 2>&1; then
    break
  fi
  sleep 0.5
done
curl -sf http://127.0.0.1:18492/api/v1/health
echo ""

cat <<'CHECKLIST'
========================================================================
macOS Remote Desktop Visual & Interactive Acceptance Checklist
========================================================================
1. Main Window & Native Titlebar:
   - Pure light UI (#F3F5F8 canvas / #FFFFFF cards), NO Windows right-side -/□/× buttons.
   - Native top-left traffic lights do NOT overlap the Fy1OTP brand logo.
   - Dragging the top 38px band moves the window smoothly.
2. Menu Bar Icon (StatusItem):
   - Monochrome template icon adapts cleanly to light/dark menu bar.
   - Left-clicking opens the menu (打开面板 / 复制最新验证码 / 彻底退出).
3. Non-Activating Floating Toast (test while Terminal or Chrome has focus):
   - Run (add `-H "Authorization: Bearer <secret>"` if access secret is enabled):
     curl -fsS -X POST http://127.0.0.1:18492/api/v1/ingest/sms -H 'Content-Type: application/json' -d '{"body":"【GitHub】您的验证码是 482916，5分钟内有效。","sender":"10690012345","deviceName":"iPhone"}' | grep -q '"accepted":true'
   - Or use `/api/v1/ingest/simulate` for a simulated test OTP.
   - Confirm toast appears at bottom-right above Dock/menu bar WITHOUT stealing keyboard focus.
   - Click 「复制」 on toast, then inspect pasteboard types via:
     osascript -e 'use framework "AppKit"' -e '((current application'\''s NSPasteboard'\''s generalPasteboard())'\''s types()) as list'
     Confirm `org.nspasteboard.ConcealedType` and `org.nspasteboard.TransientType` are present!
4. Native macOS Notification Mode:
   - Switch to 「macOS 原生通知」 in 设置, click 「发送测试通知」, grant macOS notification permission, verify redacted body + 「复制」/「已读」 actions.
5. Autostart Plist Check:
   - Copy Fy1OTP.app to /Applications first (avoid App Translocation), toggle 开机自启, and verify:
     plutil -lint ~/Library/LaunchAgents/io.github.fy1ng.fy1otp.desktop.plist
CHECKLIST
