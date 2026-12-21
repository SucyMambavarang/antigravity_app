# Architecture Overview

This document describes the end-to-end architecture, component boundaries, network protocols, and verification suites of **Antigravity Mobile**.

---

## 1. Design Principles

1. **100% Official Web UI & Cookie Compatibility**: Always renders `https://antigravity.google.com` in-place while preserving `applicationId = "com.google.antigravity.mobile"` and signing identity across upgrades.
2. **Zero-Reload Multi-Link Switching**: Traffic routing happens underneath WebView via a local loopback proxy (`ProxyController`) and a loopback WebSocket multiplexer—switching between USB, Wi-Fi LAN, Remote LAN, and Cloud never reloads the page or drops login sessions.
3. **Zero External Dependencies on PC**: The PC companion bridge (`pc_bridge/antigravity_local_bridge.py`) uses only the Python 3.10+ standard library.

---

## 2. End-to-End Request & Acceleration Flow

```mermaid
flowchart TB
    subgraph Android["Android Client (com.google.antigravity.mobile)"]
        WV["PersistentWebView\n(https://antigravity.google.com)"]
        JS["document_start Hook\n(TransparentHistoryAccelerator)"]
        MUX["LoopbackRelayServer\n127.0.0.1:&lt;ephemeralPort&gt;"]
        LSM["LinkStateMachine\n(USB -> wlan0 -> Remote LAN -> Cloud)"]
        OTA["OtaUpdateManager\n(LAN/USB :8765 -> GitHub Fallback)"]
        KA["KeepAliveService\n(Foreground specialUse + Wi-Fi Lock)"]
    end

    subgraph PC["PC Companion Bridge (0.0.0.0:8765 / UDP :8766)"]
        HTTP["ThreadedTCPServer\n(antigravity_local_bridge.py)"]
        LS_DISC["Daemon Discovery\n(~/.gemini/antigravity{,-insiders}/daemon/hub_*.json)"]
        CONV["Conversation Index\n(SQLite + JSONL, 2s TTL Cache)"]
        LS["Local language_server\n(127.0.0.1:&lt;lsPort&gt;)"]
    end

    WV --> JS
    JS -->|"ws://127.0.0.1:&lt;port&gt;/__agy_ls_mux\n(All /exa.language_server_pb.* RPCs)"| MUX
    WV -->|"HTTPS via ProxyController"| MUX
    LSM -->|"Selects active socket route"| MUX
    MUX -->|"USB adb reverse (127.0.0.1:8765)\nor wlan0 direct (PC_LAN_IP:8765)"| HTTP
    HTTP -->|"POST /api/ls/*\nPOST /api/conversation/new"| LS_DISC --> LS
    HTTP -->|"GET /api/conversations"| CONV
    HTTP -->|"GET /api/apk (0.3s LAN OTA)"| OTA
    MUX -.->|"Fallback when PC offline"| CLOUD["Google Cloud / WebRTC"]
```

---

## 3. Repository & Module Map

### Android Application (`app/src/main/kotlin/com/example/antigravity/`)

| Module | Responsibility |
| :--- | :--- |
| `MainActivity.kt` | Host activity, cold-start link pre-warming, three-finger/pill control panel, smart SPA back stack, `@JavascriptInterface` bridge (`__agyLocalRpc`), and lifecycle persistence. |
| `LocalChannelMultiplexer.kt` | `LinkStateMachine` (USB / Wi-Fi / Remote LAN / Cloud), `LoopbackRelayServer` (HTTP CONNECT proxy + RFC 6455 WebSocket LS multiplexer `/__agy_ls_mux`), and physical `wlan0` socket binding bypassing Android VPN TUN. |
| `LocalDiscoveryManager.kt` | UDP `:8766` beacon discovery, candidate IP ranking (RFC1918 & CGNAT aware), VPN-hijack detection, and `/24` parallel TCP sweep fallback. |
| `TransparentHistoryAccelerator.kt` | `document_start` JS injector hooking `window.MessageChannel` & `window.fetch`, single-WebSocket RPC framing, auto-reveal of `.loading-overlay` / `iframe.dimmed`, and cloud-to-LAN recovery reload. |
| `AccountSessionGuard.kt` | Canonical `/u/<idx>/` URL normalization, OAuth redirect protection, and intentional in-page account switching support. |
| `OtaUpdateManager.kt` | Checks PC bridge `/api/ping` & `/api/apk` (with SHA-256 verification) before falling back to GitHub Releases; triggers seamless in-place `ACTION_VIEW` install. |
| `PersistentWebView.kt` | Prevents Chromium visibility/pause throttling when backgrounded. |
| `KeepAliveService.kt` | Low-priority `specialUse` foreground service + `WIFI_MODE_FULL_LOW_LATENCY` lock. |
| `LinkStatusBadgeView.kt` | Floating pill HUD rendering live channel kind, RTT latency, active tunnels, and throughput. |
| `ImageUploadOptimizer.kt` | Background bitmap downscaling & JPEG recompression for fast photo/screenshot uploads. |
| `WebSubresourceCache.kt` | Safe immutable subresource caching for static font/script assets. |

### PC Companion Bridge (`pc_bridge/`)

| File | Responsibility |
| :--- | :--- |
| `antigravity_local_bridge.py` | Multi-threaded TCP HTTP/CONNECT proxy & API server (`0.0.0.0:8765`), UDP LAN discovery responder (`0.0.0.0:8766`), USB-only `adb reverse` watcher, local `language_server` Connect-RPC router, conversation index API, and streaming APK OTA server. |
| `start_local_bridge.bat` | Windows launcher helper. |
| `tests/test_bridge.py` | Comprehensive unittest suite covering proxy tunnels, half-close handling, RFC1918 bypass, conversation pagination/WAL concurrency, APK metadata caching, and local LS endpoints. |

---

## 4. Ports & Local Bridge API Contract

| Port / Endpoint | Protocol | Purpose |
| :--- | :--- | :--- |
| `TCP 0.0.0.0:8765` | HTTP/1.1 & CONNECT | Primary PC Bridge listener (API + transparent proxy). |
| `UDP 0.0.0.0:8766` | UDP Broadcast | Responds to `AGY_DISCOVER` beacons with ranked LAN IPs, bridge port, and latest `versionCode`. |
| `GET /api/ping` | HTTP JSON | Health check, upstream proxy status, live tunnel throughput, and `latestApk` metadata (`versionCode`, `sha256`). |
| `GET /api/apk` | HTTP Stream | Streams the latest built `app-debug.apk` for sub-second LAN/USB OTA updates. |
| `POST /api/ls/<rpc_path>` | Connect-RPC | Forwards unary & server-streaming `/exa.language_server_pb.*` requests to the active local `language_server` with CSRF token injection. |
| `POST /api/conversation/new` | HTTP JSON | Calls `StartCascade` on the active local `language_server` and returns `{ "ok": true, "cascadeId": "..." }`. |
| `GET /api/conversations` | HTTP JSON | Merges local SQLite summaries & JSONL transcripts with pagination, search (`?q=`), and 2s TTL caching. |
| `GET /api/conversation/<id>` | HTTP JSON | Backward-paginated transcript reader for a specific conversation ID. |
| `ws://127.0.0.1:<relayPort>/__agy_ls_mux` | WebSocket (On-Device) | Multiplexes concurrent WebView RPCs over one loopback socket to `LoopbackRelayServer`. |

---

## 5. Verification Suites

- **Android JVM Unit Tests** (`app/src/test/kotlin/com/example/antigravity/`):
  ```bash
  ./gradlew testDebugUnitTest
  ```
- **PC Bridge Unit Tests** (`pc_bridge/tests/test_bridge.py`):
  ```bash
  python -m unittest discover -s pc_bridge/tests -p "test_*.py" -v
  ```
- **CI Workflow** (`.github/workflows/android.yml`): Automatically builds `assembleDebug`, runs `testDebugUnitTest`, runs `pc_bridge` Python tests, and uploads the APK artifact on every push and pull request.
