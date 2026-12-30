# Fy1OTP

跨平台私有化实时短信与邮箱验证码中转工具 (配合 1Password / Bitwarden 补齐短信与邮箱一次性验证码自动填充能力). 全链路纯本地运行、零云端中转、验证码仅驻留内存绝不落盘.

## 仓库结构

- `docs/` — 架构说明 (`ARCHITECTURE.md`) 与跨端通信协议 (`PROTOCOL.md`)
- `server/` — Go 1.26 核心引擎、纯命令行无头后台 (`cmd/fy1otp-server`) 与 Wails v3.2.0 桌面托盘 GUI (`cmd/fy1otp-desktop`)
- `web/` — 共享 Web 管理面板 (桌面 GUI 与无头服务器 Web 后台共用同一套构建产物)
- `extension/` — Chrome / Edge / Firefox 双端 MV3 浏览器扩展 (1Password 风格内联下拉框 + 可配置自动填充)
- `android/` — 纯原生 Kotlin + Jetpack Compose 短信采集与直连邮箱客户端
- `scripts/` — 跨平台无头服务与双浏览器扩展一键打包脚本

## 快速构建与部署

### 1. 构建共享前端 (嵌入 Go 二进制)
```powershell
cd web
pnpm install
pnpm run build
```

### 2. 编译桌面端 GUI (Windows / macOS / Linux)
- **Windows**:
```powershell
cd server
go build -ldflags="-H windowsgui -s -w" -o bin/fy1otp-desktop.exe ./cmd/fy1otp-desktop
```
- **macOS (Apple Silicon / Intel, 需在 macOS 环境下执行 `CGO_ENABLED=1`)**:
```bash
./scripts/package-macos-app.sh
```
  > 打包脚本会自动构建前端、`Fy1OTP.icns`、内置提示音与 `Info.plist`, 并执行本地 ad-hoc 签名以支持本机系统通知. 若未做 Apple Developer ID 公证, 首次打开需在「系统设置 -> 隐私与安全性」放行或执行 `xattr -dr com.apple.quarantine Fy1OTP.app`.
- **Linux (需 GTK4 与 WebKitGTK 6.0, 如 Ubuntu 24.04+ / Debian 13+ / Fedora 40+)**:
```bash
./scripts/package-linux-desktop.sh
```
  > Linux 桌面端使用原生窗口边框与脱敏系统通知 (不启用独立悬浮窗, 避免 Wayland/GTK4 抢焦点与定位异常); 在无托盘宿主的 GNOME 环境中, 再次启动应用即可通过单实例机制唤回主窗口.

- **云机自动化验收 (Grok Build macOS / Ubuntu VM)**:
  - macOS: `./scripts/verify-macos-cloud.sh`
  - Linux: `./scripts/verify-linux-cloud.sh`

### 3. 一键交叉编译全平台无头服务与双浏览器扩展
支持一次性产出 `linux` / `darwin` / `windows` (`amd64` + `arm64`) 无头服务二进制、Chromium 与 Firefox 扩展发布包及 `SHA256SUMS.txt`:
```powershell
.\scripts\build-release.ps1
```
Linux / macOS 下可执行:
```bash
./scripts/build-release.sh
```

### 4. Docker / NAS 部署无头服务
```bash
docker compose up -d --build
```
- Linux 服务器 / NAS 建议在 `docker-compose.yml` 中启用 `network_mode: host`, 以便自动感知宿主机局域网 IP 与 UDP `18493` 局域网发现.
- 若使用桥接端口映射 (`18492:18492`) 或反向代理 / Tailscale 访问, 请通过环境变量 `FY1OTP_ALLOWED_HOSTS` (或启动参数 `-allowed-hosts`) 填写宿主机局域网 IP 或域名.
- 如需外网暴露, 请在管理页「设置与模式」开启访问密钥保护, 并配合反向代理或 Tailscale HTTPS 使用.

### 5. 浏览器扩展 (Chrome / Edge / Firefox)
```powershell
cd extension
npm install
npm run build
```
- Chrome / Edge: 加载已解压扩展目录 `extension/dist/`
- Firefox (140+): 加载临时附加组件或打包安装 `extension/dist-firefox/`

### 6. 移动端接入
- **Android**: 安装原生 APK, 在电脑端「手机配对」扫码完成一键绑定; 也支持扫码将电脑端邮箱配置加密同步到手机直连.
- **iPhone (无需安装 App)**: 在电脑端「手机配对 -> iPhone 快捷指令接入」按 4 步配置 iOS 系统「快捷指令」个人自动化, 收到短信验证码时自动通过纯本地 Webhook 推送到本机.
