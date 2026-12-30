# Fy1OTP Privacy Policy / 隐私政策

Last updated / 更新日期：2026-12-31

---

## English

### 1. Overview

**Fy1OTP** (including the Fy1OTP Browser Extension for Microsoft Edge, Google Chrome, and Mozilla Firefox, the Fy1OTP Desktop App, the Headless Server, and the Android Client) is a **pure-local, self-hosted, open-source** verification code (OTP) relay tool.

- **Zero developer servers**: Fy1OTP operates no central developer cloud, analytics backend, ad network, or telemetry endpoint.
- **Zero OTP disk persistence**: Verification codes, SMS contents, and email snippets live strictly in bounded-TTL memory (RAM) and expire automatically without being written to disk, logs, or external databases.
- **Zero data sale or sharing**: Fy1OTP never collects, sells, rents, or transfers any user data to the developer or any third party.

### 2. What Data the Browser Extension Accesses and Why

To autofill one-time verification codes into login forms, the Fy1OTP browser extension accesses only the minimum data necessary, strictly on your own device and your own configured local or self-hosted Fy1OTP server:

- **Active tab hostname & OTP input detection (`http://*/*`, `https://*/*`, `tabs`)**: Inspects page form attributes locally in the browser to identify verification code fields, avoid false positives on regular password or API-key inputs, rank domain-matched OTP candidates, and report anonymous focus presence (`hasOtpField`) exclusively to your local loopback server (`127.0.0.1` / `localhost`) so desktop notifications stay silent when you are already looking at an OTP box. Browsing history and unrelated page contents are never recorded or transmitted.
- **Local / self-hosted OTP sync (`http://127.0.0.1/*`, `http://localhost/*`, and optional user-granted remote host)**: Connects via WebSocket/HTTP strictly to the local loopback address or the self-hosted server URL explicitly configured and authorized by you.
- **Extension settings & session secret (`storage`)**: Stores non-secret preferences (server URL, autofill mode, disabled sites) locally in browser extension storage. If your server enables an access secret, the browser extension holds it exclusively in browser session memory (`storage.session`) and clears it when the browser closes.
- **Clipboard writing (`clipboardWrite`, `offscreen`)**: Used only when you explicitly enable optional auto-copy or click to copy a verification code. Fy1OTP never reads your clipboard.
- **Background keepalive & context menu (`alarms`, `contextMenus`)**: Keeps the local WebSocket connection healthy and provides the right-click manual fill entry.

### 3. Desktop, Headless Server & Android App

- **Email IMAP / OAuth2 credentials**: Stored locally on your own device using AES-256-GCM encryption (protected by OS key storage such as Windows DPAPI or Android Keystore). Mail connections talk directly to your email provider using read-only `EXAMINE` and `BODY.PEEK[]`.
- **SMS & reverse-push relay**: Transmitted directly between your own phone and your own local/LAN/self-hosted Fy1OTP service—never routed through any developer-controlled server.
- **Android auto-clipboard**: When enabled (on by default, toggleable in Android Settings), incoming email OTPs are written locally to the Android clipboard so your keyboard suggestion bar can offer one-tap paste.

### 4. User Control & Opt-Out

You retain full control over all permissions and data handling:
- Disable autofill per site or globally, switch between dropdown confirmation and zero-confirm mode, or turn off optional auto-copy at any time in extension settings.
- Revoke optional remote host permissions or uninstall the extension to immediately stop all local processing and clear stored extension preferences.

### 5. Open Source & Contact

Fy1OTP is open source under the GNU General Public License v3.0 ([LICENSE](./LICENSE)). You can inspect all source code or report privacy/security questions at:
https://github.com/Fy1ng/Fy1OTP/issues

---

## 简体中文

### 1. 总览

**Fy1OTP**（包含适用于 Microsoft Edge、Google Chrome 与 Mozilla Firefox 的浏览器扩展、桌面端应用、无头服务与 Android 客户端）是一款**纯本地、可私有化部署的开源**验证码实时接力工具。

- **零开发者云端与遥测**：Fy1OTP 不运行任何开发者中心服务器，不包含统计埋点、广告 SDK 或数据上报逻辑。
- **验证码仅驻留内存、绝不落盘**：验证码明文、短信原文与邮件摘要仅存在于有界有效期的内存中，到期或标为已读后自动销毁，绝不写入磁盘、日志或外部数据库。
- **零第三方共享与出售**：Fy1OTP 不会向开发者或任何第三方收集、出售、出租或共享任何用户数据。

### 2. 浏览器扩展访问的数据与用途

为在登录表单中完成一次性验证码自动填充，浏览器扩展仅在本机及你明确配置/授权的自有服务端范围内申请最小必要权限：

- **当前标签页域名与验证码框识别（`http://*/*`、`https://*/*`、`tabs`）**：仅在浏览器本地识别网页验证码输入框、排除普通密码/密钥字段、对候选验证码做域名防钓鱼匹配；仅当连接本机回环地址（`127.0.0.1` / `localhost`）时向本机桌面端同步「当前页是否存在验证码框」的状态，用于避免桌面弹窗重复打扰。绝不记录或上传浏览历史及其他无关网页内容。
- **本地/自托管服务通信（`http://127.0.0.1/*`、`http://localhost/*` 及用户手动授权的远端地址）**：仅与本机地址或你主动填写并授予站点权限的私有化服务通信。
- **扩展偏好与会话密钥（`storage`）**：仅在本地保存非敏感偏好项（服务地址、填充模式、站点停用清单）；若服务端启用访问密钥，密钥仅保存在本次浏览器会话内存中，关闭浏览器即自动销毁。
- **剪贴板写入（`clipboardWrite`、`offscreen`）**：仅在你主动开启自动复制或点击复制验证码时写入剪贴板，绝不读取剪贴板内容。
- **后台保活与右键菜单（`alarms`、`contextMenus`）**：用于维持本机实时连接及提供右键手动填入入口。

### 3. 桌面端、无头服务与 Android 端

- **邮箱凭据加密**：邮箱密码、授权码与 OAuth2 令牌均通过 AES-256-GCM 加密保存在你自己的设备上（依托系统密钥保护如 Windows DPAPI / Android Keystore），直接以只读模式（`EXAMINE` + `BODY.PEEK[]`）连接你的邮箱服务商。
- **短信与反向推送**：仅在你自己的手机与本地局域网/自托管服务之间点对点传输，不经过任何第三方中转服务器。
- **Android 端剪贴板写入**：开启「收到邮箱验证码自动写入剪贴板」（默认开启，可随时在设置中关闭）时，仅在手机本地将收到的邮箱验证码写入系统剪贴板，便于输入法剪贴板条一键粘贴。

### 4. 用户控制与退出

你对全部功能与权限拥有完全控制权：
- 可在扩展设置中随时按站点停用、切换「下拉确认 / 零确认」模式或关闭自动复制；
- 可在浏览器扩展管理页撤销可选主机权限或直接卸载扩展，即可立即停止全部本地处理并清除本地扩展配置。

### 5. 开源审计与联系方式

Fy1OTP 基于 GNU General Public License v3.0（[LICENSE](./LICENSE)）开源，完整源码公开可审计。如有隐私或安全问题，请通过以下地址反馈：
https://github.com/Fy1ng/Fy1OTP/issues
