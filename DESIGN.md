---
name: "Fy1OTP"
surface: "desktop-app | extension | android-app"
polarity: "dual-mode"
tokenSource: "web/src/styles.css"
---

# DESIGN.md — Fy1OTP

> Single-page design contract for coding agents. Numeric color/spacing tokens live in
> `tokenSource` (`web/src/styles.css` and mirrored in `extension/src/{popup,options,content}`).

## 1. Brand Assets Registry (Mandatory — Never Fabricate)

- **Primary Logo / App Icon**: `assets/brand/logo.svg` (`瞬达折光` — continuous squircle, obsidian `#1E2330 -> #0D1017`, two chamfered white bars, sky-cyan `#38BDF8` signal dot, zero outer frame)
- **Vector Mark (Monochrome / Two-Tone)**: `assets/brand/logo-mark.svg`
- **Exported Desktop & Extension Icons**: `assets/brand/exports/fy1otp.ico`, `assets/brand/exports/icon-{16,32,48,64,128,256,512}.png`, `assets/brand/exports/tray-template-64.png`, `web/public/favicon.svg`
- **Android Adaptive & Status Icons**: `android/app/src/main/res/drawable/ic_launcher_{background,foreground,monochrome}.xml`, `android/app/src/main/res/drawable/ic_stat_fy1otp.xml`, `android/app/src/main/kotlin/com/fy1ng/fy1otp/ui/theme/Theme.kt` (`Fy1OtpBrandLogo`)
- **External Platform Icons**: `web/src/components/ProviderLogos.tsx` (verified multi-color brand marks for QQ Mail, NetEase 163, Gmail, Outlook, Microsoft 365, and Custom/Campus Mail without outer frames)
- **Media Rule**: Render real screenshots raw. Never add fake browser/monitor headers, fake traffic lights, fake status dots, or captions repeating what is already visible inside the image.

## 2. Audience, Core Task & Scope

- **Who & Core Job**: 1Password / Bitwarden power users who want real-time SMS and email verification codes streamed privately from phone and mailboxes into desktop and browser inputs without cloud relays or disk persistence.
- **Information Depth**: Four focused desktop tabs (`实时验证码`, `邮箱监听`, `手机配对与测试`, `设置与模式`), three browser extension surfaces (toolbar popup, auto-saving options page, and non-intrusive inline input trigger/dropdown), and three native Android Compose tabs (`监听状态`, `服务端配对`, `偏好设置`) plus an offline CameraX QR pairing sheet.
- **Primary Action**: Copy or autofill the active verification code in one click (or zero-confirm when domain-verified), and add/authorize email listeners via the 2-step provider wizard.

## 3. Visual Architecture & Copy Tone

- **Reference Anchor**: `Linear` precision desktop/extension utility craft.
- **Surface & Color Roles**:
  - Dual-mode (`跟随系统` default + manual `浅色` / `深色` override) synchronized without FOUC.
  - Light mode pairs cool slate ground (`#F3F5F8`) and crisp white hairline cards with obsidian primary CTAs (`#121620`) and deep sky-cyan active accents (`#0369A1` / `#0284C7`).
  - Dark mode pairs deep obsidian ground (`#0B0E14`) and graphite cards (`#121620` / `#171C28`) with hairline borders (`#222938`) and luminous sky-cyan primary CTAs (`#38BDF8` with `#090D14` ink).
  - Semantic status colors (healthy green, warning amber, error red) are reserved strictly for live WebSocket, IMAP/OAuth worker, and spam-folder states.
- **Chinese Copy & Typography**:
  - Headlines: short, literal, solid-color Chinese headings; zero gradient text, zero dashed prototype boxes.
  - Body & hints: comfortable Chinese line-height (`1.55–1.65`), direct user-facing Chinese error/status messages (no raw English Winsock or HTTP `not found` strings).
  - Changing numbers, OTP codes, TTL countdowns, and badge counts: `font-variant-numeric: tabular-nums`; steady font-weight on navigation tabs so labels never jitter.

## 4. Optional Interaction & Motion Plan

- **Tool Client Motion Rule**: Keep high-frequency actions (mode toggle, site pause, copy, autofill, auto-save) instant and silent without noisy confirmation toasts; subtle `120ms` color/border feedback only, honoring `prefers-reduced-motion: reduce`.

## 5. Honest State Contracts

- **Core Flow States**: Show real WebSocket (`正在连接…` / `实时连接正常` / `连接已断开 (自动重连中)`), IMAP IDLE / Gmail API worker states, OAuth device-code progress, and LAN UDP/HTTP discovery status honestly; never fake optimistic connection success.
- **Empty & Security Boundaries**: Empty states use solid hairline surfaces with direct next-step actions; QR codes preserve a crisp white quiet-zone container in dark mode for reliable camera scanning; spam OTPs require explicit confirmation before zero-confirm autofill and always enforce strict domain matching.

## 6. Explicit Non-Goals & Acceptance Gate

- **Do NOT add**: Outer frames around brand/provider icons, gradient text, neon glows, dashed placeholder cards, manual Save buttons in extension options, or OTP autofill triggers on Fy1OTP's own management console / numeric TTL settings fields.
- **Acceptance Targets**: Wails Desktop WebView & browser console (`1040×700` and `<780px` narrow layout) + Chromium MV3 extension (`popup`, `options`, and Shadow DOM content overlay) + Pure Native Android Jetpack Compose client (`minSdk 26`, `targetSdk 35`) in both Light and Dark themes.
- **Ship Checklist**: 0 runtime errors, 0 broken assets, 0 horizontal overflow, WCAG AA contrast verified across both polarities, core states exercised in real headless Chromium runtime.
