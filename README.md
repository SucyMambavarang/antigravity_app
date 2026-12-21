# Antigravity Mobile

**A high-speed, persistent Android client & local LAN/USB acceleration bridge for Google Antigravity Remote.**  
**专为 Google Antigravity 打造的极速持久化 Android 客户端与局域网 / USB 无感加速桥接套件。**

[![Android CI](https://github.com/SucyMambavarang/antigravity_app/actions/workflows/android.yml/badge.svg)](https://github.com/SucyMambavarang/antigravity_app/actions/workflows/android.yml)
[![Latest Release](https://img.shields.io/github/v/release/SucyMambavarang/antigravity_app?color=brightgreen)](https://github.com/SucyMambavarang/antigravity_app/releases)
[![Android](https://img.shields.io/badge/Android-7.0%2B%20(API%2024%2B)-3DDC84?logo=android&logoColor=white)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.3.20-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![PC Bridge](https://img.shields.io/badge/PC%20Bridge-Python%203.10%2B%20Zero--Deps-3776AB?logo=python&logoColor=white)](pc_bridge/antigravity_local_bridge.py)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

[English](#-english) • [简体中文](#-简体中文) • [Architecture](ARCHITECTURE.md) • [Changelog](CHANGELOG.md) • [Contributing](CONTRIBUTING.md)

---

## 🌐 English

### 📌 Overview

**Antigravity Mobile** wraps the official Google Antigravity web workspace (`https://antigravity.google.com`) in a full-screen, session-persistent Android shell paired with a zero-dependency Python PC bridge (`pc_bridge/`).

It solves four major mobile workflow bottlenecks while keeping **100% of the official web UI and Google login cookies intact**:

1. **Instant Local LAN / USB Acceleration**: Automatically discovers your PC over USB (`adb reverse`), physical Wi-Fi LAN (`wlan0`, bypassing Android VPN TUN interfaces), or remote mesh networks, multiplexing all Language Server RPCs over a single loopback WebSocket to eliminate WebRTC stalls and browser connection-pool starvation.
2. **Zero-Reload Background Persistence**: Keeps WebView and active agent sessions alive across app switches using a `specialUse` foreground service, non-waived renderer priority, and anti-throttle hooks.
3. **Mobile-Native Ergonomics**: Smart SPA back navigation (closes dialogs before stepping history, double-back to minimize), in-page Google multi-account switching (`/u/<idx>/`), and background image compression for fast uploads.
4. **Built-In Automatic OTA**: Pulls new APK builds over LAN/USB in `< 0.4s` via the PC bridge, with automatic fallback to GitHub Releases when away from your desk.

### ✨ Key Features

- **Seamless Tri-Link Multiplexer (`LocalChannelMultiplexer`)**: Automatically switches between **USB Wired (`127.0.0.1:8765`)**, **Physical Wi-Fi LAN (`wlan0 -> PC_IP:8765`)**, **Remote LAN (`10.x` / `100.64.x`)**, and **Cloud Direct** with zero page reloads. Cold-start pre-warming probes LAN/USB before the first `loadUrl`, with UDP broadcast (`:8766`) and `/24` TCP sweep fallbacks.
- **Single-Socket WebSocket RPC Multiplexing (`TransparentHistoryAccelerator`)**: Hooks `window.MessageChannel` at `document_start` and multiplexes all `/exa.language_server_pb.*` unary and Connect-stream RPCs over one `ws://127.0.0.1:<relayPort>/__agy_ls_mux` connection—avoiding Chromium's 6-connection-per-origin limit and auto-revealing the workspace overlay as soon as local RPCs respond.
- **Zero-Dependency PC Bridge (`pc_bridge/antigravity_local_bridge.py`)**:
  - Dynamically discovers active `language_server` instances (`~/.gemini/antigravity/daemon` and `~/.gemini/antigravity-insiders/daemon`) and proxies Connect-RPC unary/streaming calls (`POST /api/ls/*`) and new cascade creation (`POST /api/conversation/new`).
  - Fast local conversation index (`GET /api/conversations` with 2-second TTL cache) and live throughput/tunnel telemetry (`GET /api/ping`).
  - Serves local APK metadata & streaming downloads (`GET /api/apk`) and responds to UDP LAN discovery beacons (`:8766`).
- **In-Page Multi-Account Support (`AccountSessionGuard`)**: Preserves canonical `/u/<idx>/` session paths while allowing intentional in-page Google account switching without bouncing back to `/u/0/`.
- **Smart Back Navigation & Three-Finger Control Panel**: Intercepts Android back gestures to close modals first, skips OAuth bounce pages, and requires double-back at root. Tap anywhere with **3 fingers** (or tap the status pill) to inspect live RTT/throughput, switch accounts, configure LAN bridge hints, toggle keep-alive/image compression, or trigger manual OTA checks.

### 🏗️ Architecture at a Glance

```mermaid
flowchart LR
    UI["Original WebView UI\nhttps://antigravity.google.com"] -->|MessageChannel Hook| MUX["ws://127.0.0.1:&lt;port&gt;/__agy_ls_mux\n(LoopbackRelayServer)"]
    MUX -->|USB 127.0.0.1:8765\nor Wi-Fi wlan0 Direct| BRIDGE["PC Bridge :8765\nantigravity_local_bridge.py"]
    BRIDGE -->|POST /api/ls/*\nPOST /api/conversation/new| LS["Local language_server\n(hub_*.json Auto-Discovery)"]
    BRIDGE -->|HTTPS CONNECT\nvia Local Proxy / Direct| CLOUD["Google Cloud"]
    MUX -.->|Away from PC\nSeamless Fallback| CLOUD
```

See [ARCHITECTURE.md](ARCHITECTURE.md) for the full component map, port matrix, and data-flow breakdown.

### 📱 Quick Start

#### 1. Install Android APK
Download the latest `Antigravity-Mobile.apk` from the [Releases Page](https://github.com/SucyMambavarang/antigravity_app/releases).

#### 2. Start PC Local Bridge (Optional, Recommended for Instant LAN/USB Speed)
Requires Python 3.10+ (standard library only, zero `pip install`):

```bash
python pc_bridge/antigravity_local_bridge.py --port 8765
```

- **Same Wi-Fi**: The Android app auto-discovers your PC over UDP `:8766` (or `/24` subnet sweep) and switches to `无线 XXms` automatically.
- **USB Cable**: With USB debugging enabled, the bridge automatically maintains `adb reverse tcp:8765 tcp:8765` for `< 1ms` wired tunneling.

### 🛠️ Building & Testing from Source

```bash
git clone https://github.com/SucyMambavarang/antigravity_app.git
cd antigravity_app

# Build debug APK & run Android JVM unit tests (requires JDK 17)
./gradlew assembleDebug testDebugUnitTest

# Run PC Bridge unit tests (Python 3.10+)
python -m unittest discover -s pc_bridge/tests -p "test_*.py" -v
```

Output APK: `app/build/outputs/apk/debug/app-debug.apk`

---

## 🇨🇳 简体中文

### 📌 项目简介

**Antigravity Mobile** 是一款面向 Google Antigravity 远程工作区的轻量级开源 Android 客户端与配套电脑端无依赖桥接套件（`pc_bridge/`）。在 **100% 保留原版网页界面与原有 Google 登录态** 的前提下，彻底解决手机端日常使用的四大痛点：

1. **局域网 / USB 毫秒级秒开**：同 Wi-Fi 或 USB 环境下自动发现电脑端桥接服务，将全部 Language Server RPC 复用至单条回环 WebSocket 通道直达本机 `language_server`，彻底摆脱公网 WebRTC 卡死与 Chromium 同源 6 连接池饿死问题。
2. **后台永久常驻不刷新**：结合静默前台保活服务（`KeepAliveService`）、高优先级渲染进程锁定（`RENDERER_PRIORITY_IMPORTANT`）、`PersistentWebView` 防后台节流与系统省电白名单，切回桌面或回复消息不再重载页面。
3. **原生级移动交互体验**：智能 SPA 返回栈（先关弹窗再退历史、根页面双击防误触退后台）、支持页内直接切换 Google 多账号（`/u/<idx>/`）、大图上传后台智能压缩提速约 20 倍。
4. **零外网依赖全自动 OTA**：同局域网/USB 下 `< 0.4s` 自动从电脑桥接拉取新包弹出无损覆盖安装，外出时自动兜底检查 GitHub Releases。

### ✨ 核心能力

- **三模无感多路选路（`LocalChannelMultiplexer`）**：按 `USB 有线 (127.0.0.1:8765)` → `物理 Wi-Fi 网卡直连 (wlan0 → PC_IP:8765，绕过手机 VPN TUN)` → `异地组网 (10.x / 100.64.x)` → `云端直连` 自动切换，冷启动前置并发预热探测，支持 UDP `:8766` 自动发现与 `/24` 并发子网扫网兜底，离线零刷新回退云端。
- **单路 WebSocket RPC 多路复用（`TransparentHistoryAccelerator`）**：在 `document_start` 阶段拦截 `MessageChannel`，通过 `ws://127.0.0.1:<relayPort>/__agy_ls_mux` 并发透传全部 Unary 与 Connect-Stream 流式订阅，并在本地 RPC 就绪后自动解除外层「Connecting to instance...」遮罩。
- **零依赖电脑桥接服务（`pc_bridge/antigravity_local_bridge.py`）**：
  - 同时兼容发现 `antigravity` 与 `antigravity-insiders` 活跃 `language_server` 进程，毫秒级透传 `/api/ls/*` 与 `/api/conversation/new`（创建新对话）。
  - 提供带 2 秒缓存的本地对话记录查询（`/api/conversations`）、实时流量监控（`/api/ping`）及局域网高速热更（`/api/apk`）。
- **页内多账号切换（`AccountSessionGuard`）**：规范化保留 `/u/<idx>/` 登录态，同时放行页内主动切换 Google 账号，不强制弹回默认账号。
- **三指轻点 / 胶囊控制面板**：点击右上角状态胶囊或任意页面**三指轻点**即可查看实时延迟与吞吐、切换账号、手动指定桥接地址、开关后台保活/图片压缩或立即检查更新。

### 🚀 快速上手

1. **下载安装手机端**：前往 [Releases 发行页](https://github.com/SucyMambavarang/antigravity_app/releases) 下载最新 `Antigravity-Mobile.apk`。
2. **启动电脑端桥接（可选，强烈推荐）**：需 Python 3.10+（纯标准库，无需安装任何依赖）：
   ```powershell
   python pc_bridge/antigravity_local_bridge.py --port 8765
   ```
   - 手机与电脑连在同一 Wi-Fi 下，打开 App 即可自动发现并显示绿色 `无线 XXms` 胶囊；
   - 插上 USB 数据线并开启 USB 调试后，桥接会自动维护 `adb reverse tcp:8765 tcp:8765`，进入 `< 1ms` 有线直连模式。

### 🛠️ 源码编译与测试

```powershell
git clone https://github.com/SucyMambavarang/antigravity_app.git
cd antigravity_app

# 编译 Debug APK 并运行全部 Android 单元测试（需 JDK 17）
.\gradlew.bat assembleDebug testDebugUnitTest

# 运行电脑端桥接单元测试（Python 3.10+）
python -m unittest discover -s pc_bridge\tests -p "test_*.py" -v
```

编译产物位于：`app/build/outputs/apk/debug/app-debug.apk`

---

## 📚 Documentation & Links

- [ARCHITECTURE.md](ARCHITECTURE.md) — System architecture, module breakdown, and HTTP/WebSocket endpoint specification
- [CHANGELOG.md](CHANGELOG.md) — Version history and release notes
- [CONTRIBUTING.md](CONTRIBUTING.md) — Contribution workflow, coding conventions, and security guidelines

## 📄 License

This project is open-source under the [MIT License](LICENSE).
