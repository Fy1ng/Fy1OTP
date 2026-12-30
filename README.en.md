<p align="right">
  <a href="./README.md">简体中文</a> · <strong>English</strong>
</p>

<p align="center">
  <img src="./assets/readme/hero-en.png" width="100%" alt="Fy1OTP — Pure-local real-time SMS and email OTP relay with zero cloud relay, RAM-only storage, and inline browser autofill">
</p>

<p align="center">
  <a href="#how-it-works">How It Works</a> ·
  <a href="#live-console--surfaces">Live Console</a> ·
  <a href="#quick-start">Quick Start</a> ·
  <a href="#key-capabilities">Capabilities</a> ·
  <a href="#privacy--security">Privacy &amp; Security</a> ·
  <a href="#platform-support">Platforms</a>
</p>

**Fy1OTP** is a cross-platform, self-hosted real-time OTP relay built to complement **1Password / Bitwarden** with instant **SMS and email verification code** autofill. Everything runs strictly on your own devices or LAN with zero third-party cloud relays—codes live exclusively in RAM and expire automatically without ever touching disk.

---

## How It Works

When an SMS arrives on your phone or a verification email hits your inbox, Fy1OTP streams it over your local network into a RAM-only engine—delivering it straight to browser OTP inputs and desktop floating alerts, while reverse-pushing email OTPs back to your paired Android phone and automatically writing them to the clipboard for one-tap mobile keyboard paste.

<p align="center">
  <img src="./assets/readme/relay-flow-en.gif" width="100%" alt="Fy1OTP live end-to-end local relay demo: SMS 482916 flows through the RAM-only engine into browser inline autofill and desktop non-activating toast, while email OTP 739204 reverse-pushes to Android and auto-copies to clipboard for one-tap IME keyboard paste">
</p>

<sub>Static SVG version: <a href="./assets/readme/relay-flow-en.svg">relay-flow-en.svg</a></sub>

## Live Console &amp; Surfaces

### Real-Time OTP Dashboard

<p align="center">
  <img src="./assets/readme/screenshot-dashboard.png" width="100%" alt="Fy1OTP live OTP management console showing real-time verification codes, countdown timers, one-click copy, and mark-as-used actions">
</p>

### 13+ Built-In &amp; Custom IMAP Mail Providers

<p align="center">
  <img src="./assets/readme/showcase-mail-providers.png" width="100%" alt="Fy1OTP supported email providers modal showing QQ Mail, NetEase, Gmail, Outlook, iCloud, Yahoo, Microsoft 365 Education, Aliyun, Tencent Exmail, Lark, Sina, 139/189, and custom campus/self-hosted IMAP">
</p>

### Desktop QR Pairing &amp; Native Android Client

<p align="center">
  <img src="./assets/readme/showcase-mobile-pairing.png" width="100%" alt="Fy1OTP desktop pairing QR code overlapped by the offline Android QR scanner sheet alongside the native Android live OTP and relay status screen">
</p>

---

## Quick Start

### 1. Start the Core Engine (Choose One)

#### Option A: Docker / NAS Headless Server (Best for Multi-Device Sharing)

```bash
docker compose up -d --build
```

- On Linux servers or NAS hosts, enable `network_mode: host` in `docker-compose.yml` for automatic LAN IP detection and UDP `18493` LAN discovery.
- When running behind bridged port mapping, a reverse proxy, or Tailscale, set `FY1OTP_ALLOWED_HOSTS` (or `-allowed-hosts`) to your LAN IP / hostname and enable the access secret in **Settings**.

#### Option B: Desktop Tray App (Windows / macOS / Linux)

Ideal for single-machine daily use, supporting both **Local Mode** (embedded core engine) and **Remote Mode** (connect to your NAS / Docker instance).

<details>
<summary><strong>Build desktop apps (Windows / macOS / Linux) &amp; multi-arch release bundles from source</strong></summary>

1. **Build the shared Web UI (embedded in desktop &amp; headless binaries)**

```bash
cd web && pnpm install && pnpm run build
```

2. **Build for your desktop OS**
   - **Windows**:
     ```powershell
     cd server
     go build -ldflags="-H windowsgui -s -w" -o bin/fy1otp-desktop.exe ./cmd/fy1otp-desktop
     ```
   - **macOS** (Apple Silicon / Intel, run on macOS):
     ```bash
     ./scripts/package-macos-app.sh
     ```
     > Generates a locally ad-hoc signed `Fy1OTP.app` bundle. For unnotarized local builds, allow the app in **System Settings → Privacy &amp; Security** or run `xattr -dr com.apple.quarantine Fy1OTP.app`.
   - **Linux** (requires GTK4 &amp; WebKitGTK 6.0, e.g. Ubuntu 24.04+ / Debian 13+ / Fedora 40+):
     ```bash
     ./scripts/package-linux-desktop.sh
     ```
3. **Cross-compile all headless servers + Chromium/Firefox extension zips**
   - Windows: `.\scripts\build-release.ps1`
   - macOS / Linux: `./scripts/build-release.sh`

</details>

### 2. Load the Browser Extension (Chrome / Edge / Firefox)

```bash
cd extension && npm install && npm run build
```

- **Chrome / Edge**: Enable Developer Mode and load unpacked directory `extension/dist/`.
- **Firefox (140+)**: Load temporary add-on or package from `extension/dist-firefox/`.

### 3. Connect Mobile SMS &amp; Email Accounts

- **Direct Email**: Open **Mail Listeners → Add Mailbox** for a 2-step setup covering Gmail, Outlook, iCloud, Yahoo, QQ, NetEase, Lark, Aliyun, carrier, and custom IMAP mailboxes (OAuth2 supported for Gmail &amp; Outlook).
- **Android**: Install the native `android/` client and scan the QR code under **Phone Pairing**; optionally sync desktop email accounts to Android via one-time encrypted QR transfer.
- **iPhone (Zero-App)**: Open **Phone Pairing → iPhone Shortcuts** and follow the 4-step iOS Personal Automation guide to relay SMS OTPs directly over local LAN Webhook.

---

## Key Capabilities

- **Instant Multi-Source Aggregation**: Streams SMS (native Android app / iPhone Shortcuts) alongside 13+ mail providers via IMAP `IDLE` and OAuth2; mail listeners strictly use read-only `EXAMINE` + `BODY.PEEK[]` so unread message states are never altered.
- **Non-Intrusive Browser Autofill**: Displays a compact inline pill inside login verification inputs with domain anti-phishing checks, automatic mark-as-read on fill, and smart exclusion of API-key / secret / env-var inputs.
- **Non-Activating Desktop Alerts &amp; Private Clipboard**: Windows and macOS display floating alerts without stealing keyboard focus and write OS privacy markers (`ConcealedType` / clipboard history exclusion) on copy; Linux cleanly falls back to redacted native notifications; alerts auto-silence when the active browser tab already shows an OTP input.
- **Bidirectional Sync (Email OTPs Back to Phone &amp; IME Paste)**: Email verification codes collected on your PC/server reverse-push immediately to your paired Android phone and auto-copy to the system clipboard (enabled by default, toggleable in Settings) for one-tap paste right above your mobile keyboard, alongside notification/capsule backup and automatic local-IMAP failover when you leave your desk.

---

## Privacy &amp; Security

- **RAM-Only, Zero Disk Persistence**: Plaintext OTP codes, SMS bodies, and email snippets live strictly in bounded TTL memory and expire automatically—never written to logs, configs, caches, or SQLite.
- **Encrypted Credentials at Rest**: Email passwords, app passwords, OAuth2 tokens, and access secrets are encrypted with AES-256-GCM; Windows protects the master key via DPAPI and headless containers accept `FY1OTP_MASTER_KEY`.
- **DNS Rebinding &amp; Phishing Guards**: Strict `Host` and `Origin` allow-listing blocks drive-by web probing; spam-folder OTPs require explicit confirmation and exact domain matching.
- **Technical Reference**: See [Architecture](./docs/ARCHITECTURE.md) and [Cross-End Protocol](./docs/PROTOCOL.md) for full threat-model and wire-format specifications.

---

## Platform Support

| Surface | Platforms | Highlights |
| --- | --- | --- |
| **Desktop** | Windows 10/11 · macOS · Linux (GTK4) | Local &amp; Remote modes, system tray, private clipboard, smart alerts |
| **Headless Server** | Linux · macOS · Windows (`amd64` / `arm64`) · Docker | Single static Go binary, zero GUI deps, shared Web console |
| **Browser Extension** | Chrome · Edge · Firefox (140+) | MV3 dual build, inline autofill capsule, focus-aware silencing |
| **Mobile** | Android 8.0+ (Native) · iPhone (Shortcuts) | QR pairing, encrypted mail sync to Android, zero-app iOS relay |

---

## License &amp; Privacy

- **License**: Released under the [GNU General Public License v3.0 (GPL-3.0)](./LICENSE).
- **Privacy Policy**: Full data-handling disclosures for the browser extension and native clients are published in [PRIVACY.md](./PRIVACY.md).
