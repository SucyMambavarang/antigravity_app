# Antigravity Mobile

**A lightweight Android WebView wrapper for the Google Antigravity web app.**  
**一个轻量级的 Google Antigravity 网页版 Android WebView 封装小工具。**

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Android](https://img.shields.io/badge/Android-7.0%2B%20(API%2024%2B)-3DDC84?logo=android&logoColor=white)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0.21-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Latest Release](https://img.shields.io/github/v/release/SucyMambavarang/antigravity_app?color=brightgreen)](https://github.com/SucyMambavarang/antigravity_app/releases)

[English](#-english) • [简体中文](#-简体中文)

---

## 🌐 English

### 📌 Overview
**Antigravity Mobile** is a simple, open-source Android WebView wrapper for accessing the **Google Antigravity** web interface on mobile devices.

Using Antigravity directly in a mobile browser comes with a few practical annoyances:
1. **Browser Chrome Takes Up Space**: Top address bars and bottom toolbars eat up a large share of vertical screen space when reading code or long conversations.
2. **Background Reloads**: Switching out to another app and coming back often triggers a browser tab reload and interrupts the active view.
3. **Multi-Account & File Upload Friction**: Switching Google accounts (`/u/0/`, `/u/1/`) or clearing session cookies is inconvenient, and basic WebView wrappers break `<input type="file">` uploads by default.

### ✨ Features
- **Full-Screen Without Browser Address Bar**: Removes browser address and navigation bars so the full viewport is dedicated to the web workspace.
- **Smart SPA Back Navigation & Anti-Mispress Exit**: Intercepts system back gestures (`OnBackPressedDispatcher` + key tracking) to close open SPA dialogs/menus/drawers first, navigate valid history (skipping intermediate OAuth login redirects), and require a double-back confirmation at root before moving to background via `moveTaskToBack(true)`.
- **Forever Background Persistence**: Combines a low-priority `specialUse` Foreground Service (`KeepAliveService`), `RENDERER_PRIORITY_IMPORTANT` (non-waived sandboxed renderer), `PersistentWebView` anti-hidden throttling, full `configChanges` retention, and 1-tap system battery optimization whitelist support to prevent background reloads.
- **Low-Latency Streaming & Fast Image Uploads**: Maintains a low-latency Wi-Fi lock (`WIFI_MODE_FULL_LOW_LATENCY`), 25s HTTP/2 & proxy NAT keep-alive heartbeats, instant network-switch socket warm-up, preconnect hints, off-main-thread cookie flushing, and automatic background compression for large screenshot/photo uploads (~20x faster over proxies).
- **Three-Finger Tap Control Panel**: Tap anywhere with 3 fingers (or long-press Back / press Menu) to view live RTT latency, toggle keep-alive / battery whitelist / image upload acceleration, flush stale sockets, switch Google accounts, or reset session cookies.
- **Cloud / Auto / Local Direct Tri-Mode & PC Bridge (`pc_bridge/`)**: Seamlessly switch between Google Cloud (`antigravity.google.com`), USB ADB Reverse (`127.0.0.1:8765`, `<1ms`), and LAN / WireGuard / Tailscale (`192.168.x.x:8765`, `10.x.x.x:8765`, `<3ms`) with 1-tap subnet auto-discovery—preserving all Cloud login cookies across mode switches and app upgrades.

### 📱 Quick Download
Download the latest pre-built `Antigravity-Mobile.apk` from the [Releases Page](https://github.com/SucyMambavarang/antigravity_app/releases).

### 🛠️ Building from Source
```bash
git clone https://github.com/SucyMambavarang/antigravity_app.git
cd antigravity_app
./gradlew assembleDebug
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`

---

## 🇨🇳 简体中文

### 📌 项目简介
**Antigravity Mobile** 是一个开源自用的 Google Antigravity 网页版 Android WebView 封装小工具，主要为了解决直接用手机浏览器访问时的几个实际痛点：
1. **浏览器地址栏占空间**：顶部地址栏和底部操作栏占掉不少纵向屏幕，手机上看代码和长对话比较局促。
2. **切后台容易刷新**：切出去回个消息再切回来，浏览器经常重新加载页面，打断正在看的会话。
3. **多账号切换与上传不便**：多谷歌账号路径（`/u/0/`、`/u/1/`）容易跳回默认账号，普通 WebView 封装也默认无法拉起系统相册/文件选择器。

### ✨ 主要功能
- **全屏无地址栏**：去掉手机浏览器顶部地址栏与底部操作栏，把完整屏幕空间留给网页工作区。
- **智能返回拦截与防误触退桌面**：接管 Android 手势/按键返回栈，优先关闭网页内弹窗/菜单/全屏层，再回退有效历史页（自动跳过谷歌 OAuth 登录中转页防掉线），在根页面需**连续两次返回**才退至后台（`moveTaskToBack(true)`），彻底解决滑一下直接退回桌面的问题。
- **后台永久常驻防刷新**：内置静默前台保活服务（`KeepAliveService`）+ 锁定渲染进程高优先级（`RENDERER_PRIORITY_IMPORTANT` 禁后台降级回收）+ `PersistentWebView` 防休眠节流 + 全量 `configChanges` 免重建 + 一键申请系统省电白名单，切后台不再动辄刷新重载。
- **低延迟流式传输与大图秒传优化**：持有 `WIFI_MODE_FULL_LOW_LATENCY` 低延迟网卡锁、25 秒轻量 HTTP/2 保活心跳（防止代理/NAT 半开死连接卡顿 30 秒）、切网自动预热连接池、异步刷盘 Cookie，并内置大图上传后台智能压缩（手机高清截图/照片体积直降 90%+，跨代理上传提速约 20 倍）。
- **三指轻点控制面板**：任意页面**三指轻点屏幕**（或长按返回键 / 菜单键）呼出控制面板，支持实时测速（RTT 毫秒延迟）、一键开关后台保活/省电白名单/图片上传加速、无损刷新连接池、切换谷歌账号及清除缓存重登。
- **云端 / 自动切流 / 本地极速直连三模架构（附配套电脑端桥接服务 `pc_bridge/`）**：支持 USB 数据线 `adb reverse` 极速通道（`<1ms`）、同 Wi-Fi 局域网与异地组网（`192.168.x` / `10.x`）并发自动扫描秒连、以及离线自动回退云端；本地与云端配置物理隔离，覆盖升级或来回切模式 **100% 保留原有谷歌账号登录态**。

### 📱 安装包下载
前往 GitHub 仓库的 [Releases 发行页](https://github.com/SucyMambavarang/antigravity_app/releases) 直接下载 `Antigravity-Mobile.apk`。

### 🛠️ 本地编译
```bash
# 克隆仓库
git clone https://github.com/SucyMambavarang/antigravity_app.git
cd antigravity_app

# 编译 Debug 安装包
./gradlew assembleDebug
# 或 Windows PowerShell:
.\gradlew.bat assembleDebug
```
编译产物位于：`app/build/outputs/apk/debug/app-debug.apk`

---

## 📄 License
This project is open-source under the [MIT License](LICENSE).
