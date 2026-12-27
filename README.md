# Fy1OTP

跨平台私有化实时短信与邮箱验证码中转工具 (配合 1Password / Bitwarden 补齐短信与邮箱一次性验证码自动填充能力).

## 仓库结构

- `docs/` — 架构说明 (`ARCHITECTURE.md`) 与跨端通信协议 (`PROTOCOL.md`)
- `server/` — Go 1.26 核心引擎、纯命令行无头后台 (`cmd/fy1otp-server`) 与 Wails v3.2.0 桌面托盘 GUI (`cmd/fy1otp-desktop`)
- `web/` — 共享 Web 管理面板 (桌面 GUI 与无头服务器 Web 后台共用同一套构建产物)
- `extension/` — Phase 2: Chrome / Edge 浏览器扩展 (1Password 式内联下拉框 + 可配置自动填充)
- `android/` — Phase 3: 纯原生 Kotlin + Jetpack Compose 短信采集端

## 构建与运行

### 1. 构建共享前端 (嵌入 Go 二进制)
```powershell
cd web
pnpm install
pnpm run build
```

### 2. 编译桌面端 GUI (Windows)
```powershell
cd server
go build -ldflags="-H windowsgui -s -w" -o bin/fy1otp-desktop.exe ./cmd/fy1otp-desktop
```

### 3. 编译纯命令行无头后台 (零图形依赖, 支持直接交叉编译到 Linux 服务器)
```powershell
cd server
$env:CGO_ENABLED="0"; $env:GOOS="linux"; $env:GOARCH="amd64"
go build -ldflags="-s -w" -o bin/fy1otp-server-linux-amd64 ./cmd/fy1otp-server
```

在 Linux 服务器 (如 Ubuntu) 上启动:
```bash
./fy1otp-server-linux-amd64 -lan -data-dir /var/lib/fy1otp
```
默认局域网免登录零摩擦; 如需外网或组网暴露, 可在管理页「设置与模式」开启访问密钥保护, 并配合反向代理或 Tailscale HTTPS 使用.
