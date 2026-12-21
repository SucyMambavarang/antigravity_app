# Changelog

All notable changes to **Antigravity Mobile** (`SucyMambavarang/antigravity_app`) are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

---

## [2.1.3] - 2026-12-21

### Fixed
- **New-Generation Remote Control SPA Local Acceleration (`ProxyCommand` / `StreamProxyCommand`)**: Google upgraded `antigravity.google.com/u/<idx>/remote/...` to a main-frame SPA that no longer renders inside the `antigravity.static.usercontent.goog` iframe or uses `MessageChannel`. Added `XMLHttpRequest.prototype` interception in `TransparentHistoryAccelerator` to parse JSPB `ProxyCommand` (unary) and `StreamProxyCommand` (server-streaming) calls targeting `/exa.language_server_pb.*` and route them over the existing single loopback WebSocket (`ws://127.0.0.1:<relayPort>/__agy_ls_mux`), eliminating `The instance is unreachable` / `tunnel session closed` stalls.
- **Empty JSON Unary Safety**: Automatically sends `{}` (`e30=`) when an intercepted unary JSON RPC carries a zero-length payload so `language_server` does not return HTTP 400.

---

## [2.1.2] - 2026-12-21

### Added
- **PC Bridge (`POST /api/conversation/new`)**: Added endpoint to create a new Antigravity conversation cascade directly through the local `language_server` (`StartCascade`) and return its `cascadeId`.
- **Insiders Build Support**: Extended `_discover_active_language_server()` in `pc_bridge/antigravity_local_bridge.py` to automatically discover active `hub_*.json` descriptors across both `~/.gemini/antigravity/daemon` and `~/.gemini/antigravity-insiders/daemon`.
- **Standardized Documentation & CI**:
  - Refreshed bilingual `README.md` (with architecture diagram, PC bridge quick-start, and updated Kotlin 2.3.20 / AGP 9.0.1 toolchain badges).
  - Added `CHANGELOG.md` and `ARCHITECTURE.md`.
  - Updated `CONTRIBUTING.md` with accurate repository URLs and Python bridge test instructions.
  - Upgraded `.github/workflows/android.yml` to run both Android JVM unit tests (`testDebugUnitTest`) and PC Bridge Python unit tests (`pc_bridge/tests`) on every push and PR.

### Fixed
- **Bridge Test Coverage**: Added unit tests for `POST /api/conversation/new` (success and unavailable LS handling) and multi-daemon (`antigravity` + `antigravity-insiders`) discovery.

---

## [2.1.1] - 2026-12-21

### Added
- **In-Page Account Switching**: Allowed intentional in-page Google account switching (`/u/<idx>/`) in `AccountSessionGuard` and `MainActivity` without forcing a bounce back to the previously locked slot.
- **2-Second Bridge Conversation Cache**: Added short-lived TTL caching in `pc_bridge/antigravity_local_bridge.py` for `/api/conversations` queries to reduce redundant SQLite/JSONL reads under rapid polling.

---

## [2.1.0] - 2026-12-10

### Added
- **Cold-Start Local Link Pre-Warming**: Concurrently probes USB/LAN bridges in `MainActivity.onCreate` (bounded at 280ms) prior to dispatching the initial `WebView.loadUrl`, enabling instant first-frame LAN routing.
- **Live Document-Start Bridge Queries**: Added `@JavascriptInterface` `isBridgeConnected()` and `getRelayPort()` methods on `__agyLocalRpc` so `document_start` scripts always read live connection state instead of stale startup literals.
- **`/24` Subnet Sweep Fallback**: Added rate-limited parallel TCP `/24` discovery in `LocalDiscoveryManager` & `LinkStateMachine` when routers block UDP `:8766` broadcasts or the PC's DHCP IP changes, while filtering out the phone's own Wi-Fi IP.
- **Cloud-to-LAN Stuck-Loading Recovery**: Automatically performs a single cooldown-guarded reload when transitioning from `CLOUD` to local bridge while the page is stuck on the loading overlay, and shortened cloud-mode probe interval to `1.2s`.

### Fixed
- **PC Bridge OTA Metadata Cache Race**: Keyed `get_local_apk_metadata()` cache by both APK and `output-metadata.json` mtimes and skipped caching `versionCode == 0` so fresh Gradle builds are served immediately.

---

## [2.0.9] - 2026-12-08

### Added
- **Loopback WebSocket RPC Multiplexer (`ws://127.0.0.1:<relayPort>/__agy_ls_mux`)**: Added RFC 6455 WebSocket multiplexing in `LoopbackRelayServer` and `TransparentHistoryAccelerator` to carry all unary and Connect-stream `/exa.language_server_pb.*` RPCs over a single persistent socket, eliminating Chromium's 6-connection-per-origin starvation.
- **Workspace Auto-Reveal**: Automatically clears `.loading-overlay` and `iframe.dimmed` once local bridge RPCs succeed, bypassing WebRTC ICE stalls on LAN/proxied networks.

---

## [2.0.4] - [2.0.8] - 2026-12-07

### Added
- **Direct Local `language_server` RPC Forwarding (`POST /api/ls/*`)**: Routed Remote Control LanguageServerService calls directly through the PC bridge to the local `language_server` instance with automatic CSRF token injection.
- **Document-Start Hook Injection**: Moved accelerator injection to `WebViewCompat.addDocumentStartJavaScript` for zero-race `MessageChannel` interception.

### Fixed
- **Wireless ADB Direct Wi-Fi Routing**: Skipped `adb reverse` on wireless `ip:port` ADB serials so wireless debugging does not bottleneck LAN traffic through `adbd`.
- **Streaming Stability**: Cleared post-header `soTimeout` on long-lived streaming sockets, stripped conflicting `Transfer-Encoding`/`Content-Length` headers from decoded `WebResourceResponse` streams, replaced quadratic chunk concatenation with zero-copy Connect-stream pass-through, and prevented double Connect envelope wrapping.

---

## [2.0.0] - [2.0.1] - 2026-12-06

### Added
- **Seamless Tri-Link Architecture (`LocalChannelMultiplexer` + `LoopbackRelayServer`)**: Zero-reload switching across USB Wired, physical `wlan0` Wi-Fi (bypassing Android VPN TUN), Remote LAN, and Cloud Direct via `ProxyController`.
- **Transparent History Acceleration & Native Local Records Viewer**: Instant local SQLite + JSONL conversation access via `pc_bridge/` with zero-cookie-loss guarantees.
- **Automatic OTA Self-Updater (`OtaUpdateManager`)**: Instant LAN/USB APK updates (`:8765/api/apk`) with GitHub Releases fallback and `publish_update.ps1` release automation.
- **Comprehensive Test Suites**: Added unit test suites covering Android link state machine, discovery ranking, account session guard, OTA updater, image compression, and Python PC bridge hardening.

### Fixed
- Preserved canonical trailing slash on `/u/<idx>/` portal root to prevent blank `<router-outlet>` renders.
- Fixed full-duplex socket half-close (`SHUT_WR`) propagation and 320ms jitter disconnects in the PC bridge tunnel.
