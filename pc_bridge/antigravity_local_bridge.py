#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Antigravity PC Seamless Transport Tunnel & Auto-Update Server (v1.6.0)
- Raw low-latency TCP HTTP/HTTPS `CONNECT` tunnel on 0.0.0.0:8765 (`TCP_NODELAY`)
- Instant LAN / USB OTA Update Server (`GET /api/update`, `GET /api/apk`)
- Automatic USB `adb reverse`, Wireless ADB (`tcpip 5555`) auto-promotion, and
  automatic silent `adb install -r` push whenever a newer local APK build appears
- UDP Broadcast Responder on 0.0.0.0:8766 for <15ms zero-config Wi-Fi auto-discovery
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import platform
import re
import select
import shutil
import socket
import socketserver
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

BRIDGE_VERSION = "1.6.0"
DEFAULT_PORT = 8765
DISCOVERY_UDP_PORT = 8766
BUFFER_SIZE = 65536
APP_PACKAGE_ID = "com.google.antigravity.mobile"

_CACHED_UPSTREAM_PROXY: Tuple[float, Optional[Tuple[str, int]]] = (0.0, None)
_PROXY_LOCK = threading.Lock()
_APK_META_CACHE: Tuple[float, Dict[str, Any]] = (0.0, {})
_APK_META_LOCK = threading.Lock()


def get_repo_root() -> Path:
    return Path(__file__).resolve().parent.parent


def get_local_apk_metadata() -> Dict[str, Any]:
    """Reads versionCode, versionName, size, and path of the latest built APK."""
    global _APK_META_CACHE
    repo_root = get_repo_root()
    apk_path = repo_root / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
    meta_json_path = repo_root / "app" / "build" / "outputs" / "apk" / "debug" / "output-metadata.json"

    if not apk_path.is_file():
        return {"available": False, "versionCode": 0, "versionName": "0.0.0"}

    mtime = apk_path.stat().st_mtime
    with _APK_META_LOCK:
        if _APK_META_CACHE[0] == mtime and _APK_META_CACHE[1]:
            return _APK_META_CACHE[1]

    version_code = 0
    version_name = "1.0.0"
    if meta_json_path.is_file():
        try:
            meta = json.loads(meta_json_path.read_text(encoding="utf-8", errors="replace"))
            elements = meta.get("elements") or []
            if elements:
                version_code = int(elements[0].get("versionCode") or 0)
                version_name = str(elements[0].get("versionName") or "1.0.0")
        except Exception:
            pass

    sha256_hex = ""
    try:
        h = hashlib.sha256()
        with apk_path.open("rb") as f:
            while True:
                chunk = f.read(131072)
                if not chunk:
                    break
                h.update(chunk)
        sha256_hex = h.hexdigest()
    except Exception:
        pass

    info = {
        "available": True,
        "versionCode": version_code,
        "versionName": version_name,
        "sizeBytes": apk_path.stat().st_size,
        "sha256": sha256_hex,
        "updatedAt": int(mtime * 1000),
        "apkPath": str(apk_path),
    }
    with _APK_META_LOCK:
        _APK_META_CACHE = (mtime, info)
    return info


def get_local_ipv4_addresses() -> List[str]:
    ips: List[str] = []
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith("127.") and not ip.startswith("169.254.") and ip not in ips:
                ips.append(ip)
    except Exception:
        pass

    def sort_key(ip: str) -> int:
        if ip.startswith("192.168.") and not ip.startswith("192.168.200."):
            return 0
        if ip.startswith("10.") or ip.startswith("100."):
            return 1
        return 2

    ips.sort(key=sort_key)
    return ips


def _is_local_port_open(host: str, port: int, timeout: float = 0.15) -> bool:
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


def detect_pc_upstream_proxy() -> Optional[Tuple[str, int]]:
    global _CACHED_UPSTREAM_PROXY
    now = time.monotonic()
    with _PROXY_LOCK:
        if now - _CACHED_UPSTREAM_PROXY[0] < 8.0:
            return _CACHED_UPSTREAM_PROXY[1]

    detected: Optional[Tuple[str, int]] = None
    env_proxy = os.environ.get("AGY_UPSTREAM_PROXY", "").strip()
    if env_proxy:
        clean = env_proxy.replace("http://", "").replace("https://", "").strip("/")
        if ":" in clean:
            h, p = clean.rsplit(":", 1)
            if p.isdigit() and _is_local_port_open(h, int(p)):
                detected = (h, int(p))

    if detected is None and os.name == "nt":
        try:
            import winreg
            with winreg.OpenKey(
                winreg.HKEY_CURRENT_USER,
                r"Software\Microsoft\Windows\CurrentVersion\Internet Settings",
            ) as key:
                enabled, _ = winreg.QueryValueEx(key, "ProxyEnable")
                if enabled:
                    server_str, _ = winreg.QueryValueEx(key, "ProxyServer")
                    if isinstance(server_str, str) and ":" in server_str:
                        token = server_str.split(";")[0].split("=")[-1].strip()
                        h, p = token.rsplit(":", 1)
                        if p.isdigit() and _is_local_port_open(h, int(p)):
                            detected = (h, int(p))
        except Exception:
            pass

    if detected is None:
        for port in (7897, 7890, 10809, 7891, 2080):
            if _is_local_port_open("127.0.0.1", port):
                detected = ("127.0.0.1", port)
                break

    with _PROXY_LOCK:
        _CACHED_UPSTREAM_PROXY = (now, detected)
    return detected


def set_nodelay(sock: socket.socket) -> None:
    try:
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
    except OSError:
        pass


def pipe_bidirectional(sock_a: socket.socket, sock_b: socket.socket) -> None:
    sockets = [sock_a, sock_b]
    try:
        while True:
            readable, _, exceptional = select.select(sockets, [], sockets, 60.0)
            if exceptional:
                break
            if not readable:
                continue
            for src in readable:
                dst = sock_b if src is sock_a else sock_a
                data = src.recv(BUFFER_SIZE)
                if not data:
                    return
                dst.sendall(data)
    except OSError:
        pass
    finally:
        for s in sockets:
            try:
                s.close()
            except OSError:
                pass


class ThreadedTCPServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True


class TunnelTCPHandler(socketserver.BaseRequestHandler):
    http_port: int = DEFAULT_PORT

    def _send_json_response(self, method: str, data: Dict[str, Any], status_line: str = "200 OK") -> None:
        payload = json.dumps(data, ensure_ascii=False).encode("utf-8")
        headers = (
            f"HTTP/1.1 {status_line}\r\n"
            "Content-Type: application/json; charset=utf-8\r\n"
            f"Content-Length: {len(payload)}\r\n"
            "Cache-Control: no-store\r\n"
            "Access-Control-Allow-Origin: *\r\n"
            "Connection: close\r\n\r\n"
        ).encode("latin-1")
        try:
            self.request.sendall(headers if method == "HEAD" else headers + payload)
        except OSError:
            pass

    def handle(self) -> None:
        client = self.request
        set_nodelay(client)
        client.settimeout(12.0)

        try:
            header_buf = b""
            while b"\r\n\r\n" not in header_buf and len(header_buf) < 32768:
                chunk = client.recv(8192)
                if not chunk:
                    return
                header_buf += chunk
        except OSError:
            return

        first_line_end = header_buf.find(b"\r\n")
        if first_line_end <= 0:
            return

        first_line = header_buf[:first_line_end].decode("latin-1", errors="replace")
        parts = first_line.split()
        if len(parts) < 2:
            return

        method = parts[0].upper()
        target = parts[1]

        # Normalize direct or proxy-form local bridge paths
        local_path = target
        if target.startswith("http://127.0.0.1:") or target.startswith("http://192.168.") or target.startswith("http://10."):
            slash_pos = target.find("/", 7)
            if slash_pos != -1:
                just_path = target[slash_pos:]
                if just_path.startswith(("/api/ping", "/api/update", "/api/apk")):
                    local_path = just_path

        # 1. Health & Version Ping (`GET /api/ping` or `/api/update`)
        if method in ("GET", "HEAD") and (
            local_path.startswith("/api/ping")
            or local_path.startswith("/api/update")
            or local_path.startswith("/favicon.ico")
        ):
            upstream = detect_pc_upstream_proxy()
            apk_meta = get_local_apk_metadata()
            self._send_json_response(
                method,
                {
                    "ok": True,
                    "service": "antigravity-local-bridge",
                    "version": BRIDGE_VERSION,
                    "hostname": platform.node(),
                    "port": self.http_port,
                    "upstreamProxy": f"{upstream[0]}:{upstream[1]}" if upstream else "direct",
                    "ips": get_local_ipv4_addresses(),
                    "latestApk": {
                        "available": apk_meta.get("available", False),
                        "versionCode": apk_meta.get("versionCode", 0),
                        "versionName": apk_meta.get("versionName", "0.0.0"),
                        "sizeBytes": apk_meta.get("sizeBytes", 0),
                        "sha256": apk_meta.get("sha256", ""),
                    },
                },
            )
            return

        # 2. High-Speed Local APK Stream (`GET /api/apk`)
        if method in ("GET", "HEAD") and local_path.startswith("/api/apk"):
            apk_meta = get_local_apk_metadata()
            apk_file = apk_meta.get("apkPath")
            if not apk_meta.get("available") or not apk_file or not os.path.isfile(apk_file):
                self._send_json_response(method, {"ok": False, "error": "APK not built"}, "404 Not Found")
                return
            size = os.path.getsize(apk_file)
            ver_name = apk_meta.get("versionName", "latest")
            headers = (
                "HTTP/1.1 200 OK\r\n"
                "Content-Type: application/vnd.android.package-archive\r\n"
                f"Content-Disposition: attachment; filename=\"Antigravity-Mobile-v{ver_name}.apk\"\r\n"
                f"Content-Length: {size}\r\n"
                "Cache-Control: no-store\r\n"
                "Connection: close\r\n\r\n"
            ).encode("latin-1")
            try:
                client.sendall(headers)
                if method != "HEAD":
                    with open(apk_file, "rb") as f:
                        while True:
                            buf = f.read(131072)
                            if not buf:
                                break
                            client.sendall(buf)
            except OSError:
                pass
            return

        client.settimeout(None)
        upstream_proxy = detect_pc_upstream_proxy()

        # 3. HTTPS `CONNECT host:port HTTP/1.1` Tunnel
        if method == "CONNECT":
            host_port = target
            if ":" in host_port:
                rem_host, rem_port_s = host_port.rsplit(":", 1)
                rem_port = int(rem_port_s) if rem_port_s.isdigit() else 443
            else:
                rem_host, rem_port = host_port, 443

            is_private_dest = rem_host.startswith(("127.", "192.168.", "10.")) or rem_host == "localhost"

            if upstream_proxy and not is_private_dest:
                try:
                    up_sock = socket.create_connection(upstream_proxy, timeout=6.0)
                    set_nodelay(up_sock)
                    up_sock.sendall(header_buf)
                    pipe_bidirectional(client, up_sock)
                    return
                except OSError:
                    pass

            try:
                rem_sock = socket.create_connection((rem_host, rem_port), timeout=8.0)
                set_nodelay(rem_sock)
                header_end = header_buf.find(b"\r\n\r\n") + 4
                leftover = header_buf[header_end:]
                client.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
                if leftover:
                    rem_sock.sendall(leftover)
                pipe_bidirectional(client, rem_sock)
            except OSError:
                try:
                    client.sendall(b"HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n")
                except OSError:
                    pass
            return

        # 4. Standard HTTP Proxy Request
        if target.startswith("http://"):
            if upstream_proxy:
                try:
                    up_sock = socket.create_connection(upstream_proxy, timeout=6.0)
                    set_nodelay(up_sock)
                    up_sock.sendall(header_buf)
                    pipe_bidirectional(client, up_sock)
                    return
                except OSError:
                    pass

            try:
                without_scheme = target[7:]
                slash_idx = without_scheme.find("/")
                authority = without_scheme if slash_idx == -1 else without_scheme[:slash_idx]
                path_part = "/" if slash_idx == -1 else without_scheme[slash_idx:]
                if ":" in authority:
                    h, p_s = authority.rsplit(":", 1)
                    p = int(p_s) if p_s.isdigit() else 80
                else:
                    h, p = authority, 80
                rem_sock = socket.create_connection((h, p), timeout=6.0)
                set_nodelay(rem_sock)
                rewritten_first = f"{method} {path_part} HTTP/1.1".encode("latin-1")
                rem_sock.sendall(rewritten_first + header_buf[first_line_end:])
                pipe_bidirectional(client, rem_sock)
            except OSError:
                pass
            return

        # If an older app version (e.g. v1.4.0) visits :8765/ directly, DO NOT redirect to bare
        # https://antigravity.google.com/ (which drops /u/N/ and bounces to primary account u/0!).
        # Instead offer 1-tap instant LAN OTA upgrade to v1.7.0+ while preserving history!
        upgrade_html = (
            "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            "<style>body{background:#0f172a;color:#f8fafc;font-family:sans-serif;display:flex;"
            "flex-direction:column;align-items:center;justify-content:center;height:100vh;margin:0;padding:24px;text-align:center}"
            "a.btn{background:#22c55e;color:#052e16;font-weight:700;padding:14px 24px;border-radius:10px;"
            "text-decoration:none;margin-top:18px;display:inline-block}"
            "button.back{background:#1e293b;color:#94a3b8;border:1px solid #334155;padding:10px 18px;"
            "border-radius:8px;margin-top:14px}</style></head><body>"
            "<h3>⚡ 本地高速隧道已升级为全自动无感模式</h3>"
            "<p style='color:#94a3b8;font-size:14px;line-height:1.6'>当前手机安装的还是旧版页面切换包。<br>"
            "请点下方按钮秒装最新版（100% 原版界面 + 锁死子账号不跳回主号 + 以后全自动推送更新）：</p>"
            "<a class='btn' href='/api/apk'>⬇️ 0.3秒覆盖安装最新版 APK</a>"
            "<button class='back' onclick='history.back()'>返回上一页</button>"
            "</body></html>"
        ).encode("utf-8")
        try:
            self.request.sendall(
                (
                    "HTTP/1.1 200 OK\r\n"
                    "Content-Type: text/html; charset=utf-8\r\n"
                    f"Content-Length: {len(upgrade_html)}\r\n"
                    "Cache-Control: no-store\r\n"
                    "Connection: close\r\n\r\n"
                ).encode("latin-1")
                + upgrade_html
            )
        except OSError:
            pass


def start_udp_discovery_responder(http_port: int, stop_event: threading.Event) -> None:
    sock: Optional[socket.socket] = None
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind(("0.0.0.0", DISCOVERY_UDP_PORT))
        sock.settimeout(1.5)
        while not stop_event.is_set():
            try:
                data, addr = sock.recvfrom(1024)
                if data and b"AGY_DISCOVER" in data:
                    apk_meta = get_local_apk_metadata()
                    reply = json.dumps(
                        {
                            "service": "antigravity-local-bridge",
                            "version": BRIDGE_VERSION,
                            "hostname": platform.node(),
                            "port": http_port,
                            "ips": get_local_ipv4_addresses(),
                            "latestVersionCode": apk_meta.get("versionCode", 0),
                        }
                    ).encode("utf-8")
                    sock.sendto(reply, addr)
            except socket.timeout:
                continue
            except OSError:
                continue
    except OSError:
        pass
    finally:
        if sock:
            try:
                sock.close()
            except OSError:
                pass


def _is_emulator_serial(serial: str) -> bool:
    if serial.startswith("emulator-"):
        return True
    if serial.startswith("127.0.0.1:"):
        return True
    return False


def start_adb_sync_and_auto_ota_watcher(port: int, stop_event: threading.Event) -> None:
    """
    1. Binds `adb reverse tcp:8765 tcp:8765` on USB/Wireless real phones every 2.5s.
    2. Promotes USB-connected phones to Wireless ADB (`tcpip 5555` + `adb connect <wlan_ip>:5555`)
       so future updates push silently over Wi-Fi even with no USB cable!
    3. Automatically runs `adb install -r app-debug.apk` whenever local `versionCode` > device `versionCode`.
    """
    adb_bin = shutil.which("adb") or shutil.which("adb.exe")
    if not adb_bin and os.path.isfile(r"D:\AndroidSdk\platform-tools\adb.exe"):
        adb_bin = r"D:\AndroidSdk\platform-tools\adb.exe"
    if not adb_bin:
        return

    creation_flags = subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0
    forwarded_serials = set()
    promoted_usb_serials = set()
    known_wifi_adb_targets = set()
    pushed_version_by_serial: Dict[str, int] = {}

    while not stop_event.is_set():
        try:
            # Periodically reconnect known Wi-Fi ADB phone IPs if offline
            for wifi_target in list(known_wifi_adb_targets):
                subprocess.run(
                    [adb_bin, "connect", wifi_target],
                    capture_output=True,
                    timeout=2,
                    creationflags=creation_flags,
                )

            proc = subprocess.run(
                [adb_bin, "devices"],
                capture_output=True,
                text=True,
                timeout=3,
                creationflags=creation_flags,
            )
            current_serials = set()
            for line in (proc.stdout or "").splitlines()[1:]:
                parts = line.strip().split()
                if len(parts) >= 2 and parts[1] == "device":
                    current_serials.add(parts[0])

            # 1. Auto `adb reverse`
            for serial in current_serials - forwarded_serials:
                subprocess.run(
                    [adb_bin, "-s", serial, "reverse", f"tcp:{port}", f"tcp:{port}"],
                    capture_output=True,
                    timeout=3,
                    creationflags=creation_flags,
                )
            forwarded_serials = current_serials

            # 2. Promote physical USB phone to Wireless ADB (`:5555`) for cable-free future pushes
            for serial in list(current_serials):
                if _is_emulator_serial(serial) or ":" in serial or serial in promoted_usb_serials:
                    continue
                ip_proc = subprocess.run(
                    [adb_bin, "-s", serial, "shell", "ip -4 addr show wlan0"],
                    capture_output=True,
                    text=True,
                    timeout=3,
                    creationflags=creation_flags,
                )
                m = re.search(r"inet\s+(\d+\.\d+\.\d+\.\d+)/", ip_proc.stdout or "")
                if m:
                    phone_ip = m.group(1)
                    subprocess.run(
                        [adb_bin, "-s", serial, "tcpip", "5555"],
                        capture_output=True,
                        timeout=4,
                        creationflags=creation_flags,
                    )
                    time.sleep(1.2)
                    wifi_target = f"{phone_ip}:5555"
                    known_wifi_adb_targets.add(wifi_target)
                    subprocess.run(
                        [adb_bin, "connect", wifi_target],
                        capture_output=True,
                        timeout=4,
                        creationflags=creation_flags,
                    )
                promoted_usb_serials.add(serial)

            # 3. Auto-push newer APK (`adb install -r`) to real connected phones (USB or Wi-Fi ADB)
            apk_meta = get_local_apk_metadata()
            local_ver = int(apk_meta.get("versionCode") or 0)
            apk_path = apk_meta.get("apkPath") or ""
            if local_ver > 0 and os.path.isfile(apk_path):
                for serial in list(current_serials):
                    if _is_emulator_serial(serial):
                        continue
                    if pushed_version_by_serial.get(serial) == local_ver:
                        continue

                    ver_proc = subprocess.run(
                        [adb_bin, "-s", serial, "shell", f"dumpsys package {APP_PACKAGE_ID}"],
                        capture_output=True,
                        text=True,
                        timeout=4,
                        creationflags=creation_flags,
                    )
                    vm = re.search(r"versionCode=(\d+)", ver_proc.stdout or "")
                    installed_ver = int(vm.group(1)) if vm else 0
                    if installed_ver < local_ver:
                        ins_proc = subprocess.run(
                            [adb_bin, "-s", serial, "install", "-r", apk_path],
                            capture_output=True,
                            text=True,
                            timeout=60,
                            creationflags=creation_flags,
                        )
                        if ins_proc.returncode == 0 and "Success" in (ins_proc.stdout or ""):
                            subprocess.run(
                                [adb_bin, "-s", serial, "shell", f"dumpsys deviceidle whitelist +{APP_PACKAGE_ID}"],
                                capture_output=True,
                                timeout=4,
                                creationflags=creation_flags,
                            )
                            pushed_version_by_serial[serial] = local_ver
                    else:
                        pushed_version_by_serial[serial] = local_ver
        except Exception:
            pass
        stop_event.wait(3.0)


def main() -> None:
    parser = argparse.ArgumentParser(description="Antigravity PC Seamless Tunnel & Auto-OTA v1.6.0")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    args = parser.parse_args()

    TunnelTCPHandler.http_port = args.port

    stop_event = threading.Event()
    threading.Thread(target=start_adb_sync_and_auto_ota_watcher, args=(args.port, stop_event), daemon=True).start()
    threading.Thread(target=start_udp_discovery_responder, args=(args.port, stop_event), daemon=True).start()

    server = ThreadedTCPServer((args.host, args.port), TunnelTCPHandler)
    ips = get_local_ipv4_addresses()
    up = detect_pc_upstream_proxy()
    apk_meta = get_local_apk_metadata()

    print("=" * 66)
    print(f" Antigravity Seamless Tunnel & Auto-OTA Server v{BRIDGE_VERSION}")
    print("=" * 66)
    print(f" [Upstream Fiber]     {up[0] + ':' + str(up[1]) if up else 'Direct'}")
    print(f" [Local OTA APK]      v{apk_meta.get('versionName')} (code {apk_meta.get('versionCode')})")
    print(f" [USB Wired Tunnel]   127.0.0.1:{args.port}")
    for ip in ips:
        print(f" [Wi-Fi LAN Tunnel]   {ip}:{args.port}  (OTA: http://{ip}:{args.port}/api/apk)")
    print("=" * 66)
    sys.stdout.flush()

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        stop_event.set()
        server.server_close()


if __name__ == "__main__":
    main()
