<p align="right">
  <strong>简体中文</strong> · <a href="./README.en.md">English</a>
</p>

<p align="center">
  <img src="./assets/readme/hero-zh.png" width="100%" alt="Fy1OTP — 纯本地实时短信与邮箱验证码中转工具，零云端中转、验证码仅驻留内存绝不落盘，支持桌面端与浏览器内联自动填充">
</p>

<p align="center">
  <a href="#工作原理">工作原理</a> ·
  <a href="#界面一览">界面一览</a> ·
  <a href="#快速开始">快速开始</a> ·
  <a href="#核心能力">核心能力</a> ·
  <a href="#隐私与安全边界">隐私与安全</a> ·
  <a href="#平台支持">平台支持</a>
</p>

**Fy1OTP** 是一款跨平台私有化实时验证码接力工具，专为 **1Password / Bitwarden** 等密码管理器用户补齐**短信与邮箱一次性验证码 (OTP)** 的自动填充最后一公里。全链路纯本地运行、零第三方云端中转，验证码仅驻留内存并在到期后自动销毁，绝不落盘。

---

## 工作原理

手机收到短信或邮箱收到验证邮件后，Fy1OTP 在毫秒级内通过局域网或自托管服务送入本机内存引擎，同步直达浏览器登录输入框与桌面悬浮提醒；同时还会将邮箱验证码实时反向推送回已配对的手机端，默认自动写入剪贴板，直接在输入法键盘上方一键粘贴。

<p align="center">
  <img src="./assets/readme/relay-flow-zh.gif" width="100%" alt="Fy1OTP 端到端实时接力演示：短信 482916 经本机内存引擎直达浏览器内联自动填充与桌面不抢焦点悬浮窗；邮箱验证码 739204 经局域网反向推送回手机端并自动写入剪贴板，在输入法剪贴板条一键粘贴">
</p>

<sub>静态矢量版本：<a href="./assets/readme/relay-flow-zh.svg">relay-flow-zh.svg</a></sub>

## 界面一览

### 实时验证码管理台

<p align="center">
  <img src="./assets/readme/screenshot-dashboard.png" width="100%" alt="Fy1OTP 实时验证码管理台界面：纯浅色高对比卡片展示来源、验证码、倒计时、一键复制与标记已用操作">
</p>

### 13+ 主流与高校 / 自建邮箱直连

<p align="center">
  <img src="./assets/readme/showcase-mail-providers.png" width="100%" alt="Fy1OTP 支持的邮箱服务商实拍：覆盖 QQ 邮箱、网易邮箱、Gmail、Outlook、iCloud、Yahoo、Microsoft 365 教育版、阿里云、腾讯企业邮、飞书、新浪、139/189 以及任意高校与自建 IMAP 邮箱">
</p>

### 桌面端扫码配对与原生 Android 客户端

<p align="center">
  <img src="./assets/readme/showcase-mobile-pairing.png" width="100%" alt="Fy1OTP 桌面端手机配对二维码、Android 端离线扫码窗口叠加覆盖以及配对后的 Android 原生实时验证码与监听状态界面">
</p>

---

## 快速开始

### 1. 启动核心服务（任选其一）

#### 方式 A：Docker / NAS 一键部署无头服务（推荐多设备共享）

```bash
docker compose up -d --build
```

- 在 Linux 服务器或 NAS 上，建议在 `docker-compose.yml` 中启用 `network_mode: host`，以自动感知宿主机局域网 IP 与 UDP `18493` 局域网发现。
- 若通过桥接端口映射、反向代理或 Tailscale 访问，请设置环境变量 `FY1OTP_ALLOWED_HOSTS`（或 `-allowed-hosts`）为宿主机局域网 IP / 域名，并在管理台「设置」中开启访问密钥保护。

#### 方式 B：桌面托盘应用（Windows / macOS / Linux）

适合个人单机开箱即用，支持**本机模式**（内嵌核心引擎）与**远端模式**（直连你的 NAS / Docker 服务）。

<details>
<summary><strong>从源码构建桌面端（Windows / macOS / Linux）与全平台发行包</strong></summary>

1. **构建共享前端（桌面端与无头服务共用）**

```bash
cd web && pnpm install && pnpm run build
```

2. **编译对应系统的桌面端**
   - **Windows**:
     ```powershell
     cd server
     go build -ldflags="-H windowsgui -s -w" -o bin/fy1otp-desktop.exe ./cmd/fy1otp-desktop
     ```
   - **macOS**（Apple Silicon / Intel，需在 macOS 下执行）：
     ```bash
     ./scripts/package-macos-app.sh
     ```
     > 打包脚本会自动生成 `Fy1OTP.app` 与本地自签名包。未公证构建首次打开时，请在「系统设置 -> 隐私与安全性」中放行，或执行 `xattr -dr com.apple.quarantine Fy1OTP.app`。
   - **Linux**（需 GTK4 与 WebKitGTK 6.0，如 Ubuntu 24.04+ / Debian 13+ / Fedora 40+）：
     ```bash
     ./scripts/package-linux-desktop.sh
     ```
3. **一键交叉编译全平台无头服务与双浏览器扩展**
   - Windows: `.\scripts\build-release.ps1`
   - macOS / Linux: `./scripts/build-release.sh`

</details>

### 2. 安装浏览器扩展（Chrome / Edge / Firefox）

```bash
cd extension && npm install && npm run build
```

- **Chrome / Edge**: 打开扩展管理页，开启开发者模式并加载已解压目录 `extension/dist/`。
- **Firefox (140+)**: 加载临时附加组件或打包安装 `extension/dist-firefox/`。

### 3. 接入手机短信与直连邮箱

- **邮箱监听**: 打开管理台「邮箱监听 -> 添加邮箱」，2 步完成 QQ、网易、Gmail、Outlook、iCloud、Yahoo、飞书、阿里、运营商或自建 IMAP 邮箱配置（Gmail / Outlook 支持 OAuth2 授权）。
- **Android 手机**: 安装 `android/` 原生客户端，在电脑端「手机配对」扫码一键绑定；也可将电脑端邮箱配置通过一次性加密二维码同步到手机直连。
- **iPhone（无需安装 App）**: 在电脑端「手机配对 -> iPhone 快捷指令接入」按 4 步配置 iOS 个人自动化，收到短信验证码时通过纯本地 Webhook 实时推送至本机。

---

## 核心能力

- **毫秒级多源聚合**：同时采集手机短信（Android 原生监听 / iPhone 快捷指令）与 13+ 国内外及高校/自建邮箱；邮箱全程采用只读 `EXAMINE` + `BODY.PEEK[]`，绝不修改原始邮件未读状态。
- **无打扰浏览器自动填充**：聚焦网页验证码输入框即呈现轻量内联下拉胶囊，支持域名防钓鱼校验、一键填入即标记已读，并主动排除环境变量、API 密钥等误用验证码属性的普通密码框。
- **桌面端不抢焦点提醒与隐私剪贴板**：Windows / macOS 提供不抢键盘焦点的独立悬浮提醒窗，复制验证码时自动写入系统隐私剪贴板标记以屏蔽剪贴板历史；Linux 自动降级为脱敏原生通知；当浏览器当前页已存在验证码输入框时自动静默不重复打扰。
- **双向实时同步（邮箱验证码回推手机与输入法粘贴）**：电脑端收到邮箱验证码后，通过局域网双向连接实时回推至已配对的 Android 客户端，默认自动写入手机剪贴板供输入法键盘上方一键粘贴（可在设置中关闭），同时保留通知/悬浮胶囊备份；外出脱离电脑时手机也可自动接管本机直连邮箱。

---

## 隐私与安全边界

- **全链路纯内存，绝不落盘**：验证码明文、短信正文与邮件摘要仅驻留有界 TTL 内存（到期自动销毁），不写入日志、配置、缓存或本地数据库。
- **静态凭据强加密**：邮箱密码、授权码、OAuth2 令牌与访问密钥均采用 AES-256-GCM 静态加密存储；Windows 下主密钥受本机 DPAPI 保护，无头容器支持 `FY1OTP_MASTER_KEY` 注入。
- **默认防重绑定与防钓鱼**：服务端强制校验 `Host` 与 `Origin`，拦截任意第三方网页跨域探测；从垃圾邮件文件夹提取的验证码强制二次确认并校验目标域名。
- **完整设计文档**：深入协议细节与安全模型请参阅 [架构说明](./docs/ARCHITECTURE.md) 与 [跨端通信协议](./docs/PROTOCOL.md)。

---

## 平台支持

| 端侧 | 支持平台 | 核心特性 |
| --- | --- | --- |
| **桌面端** | Windows 10/11 · macOS · Linux (GTK4) | 本机/远端双模式、托盘常驻、隐私剪贴板、悬浮/原生提醒 |
| **无头服务** | Linux · macOS · Windows (`amd64` / `arm64`) · Docker | 单文件纯 Go 运行、零桌面依赖、共享 Web 管理台 |
| **浏览器扩展** | Chrome · Edge · Firefox (140+) | MV3 架构、内联自动填充胶囊、前台感知防重复弹窗 |
| **移动端** | Android 8.0+ (原生) · iPhone (快捷指令) | 扫码一键配对、Android 邮箱加密同步、iPhone 零 App 接入 |

---

## 开源协议与隐私政策

- **开源协议**：本项目采用 [GNU General Public License v3.0 (GPL-3.0)](./LICENSE) 开源。
- **隐私政策**：浏览器扩展与全端数据处理说明请参阅 [PRIVACY.md](./PRIVACY.md)。
