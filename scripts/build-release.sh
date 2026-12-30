#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="${1:-${REPO_ROOT}/dist/release}"

VERSION="$(sed -n 's/.*AppVersion[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' "${REPO_ROOT}/server/internal/api/server.go" | head -n 1)"
if [[ -z "${VERSION}" ]]; then
  echo "Failed to detect AppVersion from server/internal/api/server.go" >&2
  exit 1
fi

echo "==> Building Fy1OTP v${VERSION} cross-platform headless & extension release into ${OUT_DIR}"
rm -rf "${OUT_DIR}"
mkdir -p "${OUT_DIR}"

echo "==> [1/3] Building shared Web management UI..."
(
  cd "${REPO_ROOT}/web"
  if command -v pnpm >/dev/null 2>&1; then
    pnpm run build
  else
    npm run build
  fi
)

echo "==> [2/3] Cross-compiling fy1otp-server (CGO_ENABLED=0)..."
TARGETS=(
  "linux amd64"
  "linux arm64"
  "darwin amd64"
  "darwin arm64"
  "windows amd64"
  "windows arm64"
)

(
  cd "${REPO_ROOT}/server"
  for entry in "${TARGETS[@]}"; do
    read -r goos goarch <<< "${entry}"
    ext=""
    if [[ "${goos}" == "windows" ]]; then
      ext=".exe"
    fi
    out_name="fy1otp-server-v${VERSION}-${goos}-${goarch}${ext}"
    echo "    -> ${out_name}"
    CGO_ENABLED=0 GOOS="${goos}" GOARCH="${goarch}" \
      go build -trimpath -ldflags="-s -w" -o "${OUT_DIR}/${out_name}" ./cmd/fy1otp-server
  done
)

echo "==> [3/3] Building & zipping Chromium + Firefox extensions..."
(
  cd "${REPO_ROOT}/extension"
  npm run build
)

if command -v zip >/dev/null 2>&1; then
  (cd "${REPO_ROOT}/extension/dist" && zip -qr "${OUT_DIR}/fy1otp-extension-chromium-v${VERSION}.zip" .)
  (cd "${REPO_ROOT}/extension/dist-firefox" && zip -qr "${OUT_DIR}/fy1otp-extension-firefox-v${VERSION}.zip" .)
else
  echo "Warning: 'zip' command not found; skipping extension zip archives." >&2
fi

(
  cd "${OUT_DIR}"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum fy1otp-* > SHA256SUMS.txt
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 fy1otp-* > SHA256SUMS.txt
  fi
)

echo "==> Release artifacts ready in ${OUT_DIR}:"
ls -lh "${OUT_DIR}"
