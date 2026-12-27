# Fy1OTP Architecture (v1 — Post Pre-Review)

## 1. Goal & Monorepo Layout

Fy1OTP is a cross-platform, self-hosted real-time OTP (SMS + Email) collector and autofill relay built to complement 1Password / Bitwarden.

```
Fy1OTP/
├── docs/                  # Architecture & frozen v1 cross-end protocol
├── server/                # Go 1.26 module (github.com/fy1ng/fy1otp)
│   ├── cmd/
│   │   ├── fy1otp-server/ # Pure headless CLI daemon (CGO_ENABLED=0, zero Wails/GUI imports)
│   │   └── fy1otp-desktop/# Wails v3.2.0 Desktop Tray GUI (Local Mode + Remote Mode)
│   └── internal/          # Core engine: config, crypto, otp, mail, oauth, hub, api, webui
├── web/                   # Shared Vite + React + TS management UI (embedded in Go)
├── extension/             # Phase 2: Chrome/Edge MV3 1Password-style inline autofill extension
└── android/               # Phase 3: Pure native Kotlin + Jetpack Compose SMS client
```

## 2. Security, Access Policy & Zero-OTP-Persistence

### 2.1 Host, Origin & Auth Matrix
- **Home LAN default (`sharedSecret == ""`)**: Zero mandatory login friction on trusted local/home networks.
- **DNS Rebinding & Drive-By Web Protection (always enforced)**:
  - **Host check**: Accept only loopback (`localhost`, `127.0.0.1`, `[::1]`), server's detected LAN interface IPs, or user-configured `allowedHosts` (matched ignoring port). Reject mismatched `Host` with `403`.
  - **Origin check**:
    - Empty `Origin` (native Android app, CLI, curl): allowed.
    - Exact `scheme://host[:port]` match against allowed loopback/LAN/configured origins, Wails WebView origins (`wails://wails.localhost`, `http://wails.localhost`, `https://wails.localhost`), or browser extension origins (`chrome-extension://...`, `moz-extension://...`).
    - Arbitrary third-party web origins (`https://evil.com`) are rejected with `403 Forbidden` on both REST and WebSocket `/ws`. Never emit `Access-Control-Allow-Origin: *`.
- **Optional `sharedSecret` mode (for Tailscale / reverse proxy / untrusted networks)**:
  - Native clients (Android / CLI / Extension) authenticate via `Authorization: Bearer <secret>` or `X-Fy1OTP-Token: <secret>`.
  - Browser Web UI authenticates via `POST /api/v1/auth/session` which sets an `HttpOnly; SameSite=Strict; Path=/` opaque session cookie (with `Secure` when behind HTTPS/TLS). Both browser REST calls and browser WebSocket `/ws` authenticate via this cookie — **long-lived `sharedSecret` is never placed in URL query strings**.
  - Rotating or clearing `sharedSecret` immediately invalidates all active browser sessions and closes existing WebSocket clients.
  - Unauthenticated `GET /api/v1/health` exposes only minimal `{status, version, authRequired}` (no LAN IPs, no secrets).
  - External/internet exposure requires TLS (`HTTPS`/`WSS`) via reverse proxy or Tailscale HTTPS.

### 2.2 Master Key & Encrypted Credential Store
- **Server config (`server.json`)** and **Desktop local preferences (`desktop.json`)** are strictly separated so multiple desktop clients connected to one headless server never interfere with each other's Local/Remote mode.
- Secrets (email passwords, app passwords, OAuth2 refresh/access tokens, `sharedSecret`, desktop `remoteToken`) are encrypted at rest with versioned AES-256-GCM envelopes (`{"v":1,"nonce":"...","ct":"..."}`).
- Master key priority:
  1. `FY1OTP_MASTER_KEY` environment variable (recommended for Docker / headless servers).
  2. `<dataDir>/master.key`: on Unix stored with `0700` dir / `0600` file permissions; on Windows protected at rest via DPAPI (`CryptProtectData` / `CryptUnprotectData`, zero CGO) scoped to the current Windows user.
- Atomic config persistence: write to temp file in same directory -> `Sync()` -> backup current file to `.bak` -> rename.
- **Fail-closed on key mismatch**: If an encrypted config cannot be decrypted due to missing or mismatched master key, the process refuses to overwrite existing config and returns an explicit diagnostic error.
- API responses **never** echo plaintext secrets (only boolean indicators like `hasSecret: true`).

### 2.3 Full-Stack Zero OTP Disk Persistence
- OTP codes, SMS bodies, and email snippets live **strictly in memory** inside a bounded store with strict TTL (default `300s`, allowed `60..900s`) and periodic reaper.
- **No OTP content in logs, config, caches, or SQLite**:
  - Structured logs never print OTP codes, SMS bodies, or email snippets.
  - All `/api/v1/otps*` and `/api/v1/ingest/*` HTTP responses set `Cache-Control: no-store`.
  - Phase 3 Android client uses in-memory retry (dropping queued SMS if process dies) rather than writing plaintext OTPs into persistent WorkManager SQLite databases.
  - OS-level boundaries (OS clipboard history when user clicks Copy, OS swap/crash dumps) are documented honestly as outside application control.

## 3. Multi-Account Email Listener Engine (`internal/mail`)

- **Single Connection Owner per Account**: Each enabled account runs one supervised goroutine owning its IMAP connection (serializing IDLE, `DONE`, `FETCH`, and `check-now` — zero concurrent commands on one socket).
- **Read-Only Access**: Opens `INBOX` with `EXAMINE` (`SelectOptions{ReadOnly: true}`) AND fetches message bodies exclusively with `BODY.PEEK[]` (`Peek: true`) so unread status is never modified during startup catch-up, IDLE push, or manual checks.
- **Monotonic Sync Cursor (Decoupled from `UIDNEXT`)**:
  - Tracks `(accountId, mailbox, uidValidity, lastProcessedUID)` plus an in-memory processed-UID set for the active `uidValidity` to safely handle non-contiguous UIDs and out-of-order `FETCH` responses.
  - Startup catch-up: inspects at most the newest 5 messages whose server `InternalDate` is within `min(120s, otpTtlSeconds)`, never replaying old inbox history.
  - `UIDVALIDITY` change: resets cursor cleanly and applies the same bounded time window.
- **Event-Driven IDLE + Fallback State Machine**:
  - States: `disabled` | `connecting` | `idle` | `polling` | `reconnecting` | `auth_error`.
  - Real-time wake: unilateral `EXISTS` notifications immediately break `IDLE` (`idleCmd.Close()` + `Wait()`) and fetch new UIDs within ~1 second.
  - 10-minute IDLE keepalive timer cleanly renews IDLE to survive NAT/ISP idle drops.
  - Servers without `IDLE` capability fall back to 5-second polling.
  - Global reconnect concurrency semaphore (max 4 concurrent dials) + jittered exponential backoff (`2s -> 60s`).
  - `auth_error` stops hammering invalid credentials until user updates account config or triggers manual test/reconnect.
- **Chinese & Edu Mail Compatibility**:
  - Automatic RFC 2971 IMAP `ID` command for `163.com` / `126.com` / `yeah.net` (configurable per account) to avoid `Unsafe Login`.
  - Full MIME decoding with charset readers for `UTF-8`, `GB2312`, `GBK`, `GB18030`, `Big5`, `ISO-8859-1`, `Windows-1252` on both headers and bodies.
  - Bounded parsing: skips binary attachments and caps read bytes per text/HTML part (512 KB) to prevent memory spikes.
  - Per-account or global HTTP `CONNECT` / `SOCKS5` proxy dialer executed prior to TLS handshake.
- **OAuth2 Provider Matrix**:
  - **Desktop / Loopback (`127.0.0.1`)**: Microsoft (Outlook.com / M365) and Google (Gmail) support PKCE Authorization Code flow on loopback callback with single-use `state` bound to `(flowId, provider, accountId, expiresAt)`.
  - **Headless / LAN Server**: Microsoft supports Device Code Flow natively over LAN/SSH; Gmail on LAN defaults to App Password (Google blocks Device Flow for Gmail IMAP scope and blocks non-loopback HTTP IP callbacks — UI explicitly informs the user before starting).
  - Singleflight per-account token refresh; preserves existing `refresh_token` if omitted in refresh response; checks account `version` before committing refreshed tokens so stale workers can never overwrite updated/deleted accounts.

## 4. Desktop GUI vs Headless Separation

- `cmd/fy1otp-server`: Zero Wails imports; builds with `CGO_ENABLED=0` for Linux amd64/arm64, Windows, macOS.
- `cmd/fy1otp-desktop`: Wails v3.2.0 native tray application:
  - **Local Mode**: Starts embedded core server on local port; closing window hides/minimizes to tray without stopping listeners.
  - **Remote Mode**: Starts NO local core server or mail workers; UI and tray connect directly to the configured remote `fy1otp-server`. If remote is offline, surfaces explicit disconnected state (never silently falls back to Local Mode).
  - Supports `--start-hidden` (tray-only boot) and `--window-title` (dev/test instance identification).
  - Graceful shutdown cancels all mail workers, forcefully closes active WebSocket clients, waits for clean termination, and purges in-memory OTPs.
