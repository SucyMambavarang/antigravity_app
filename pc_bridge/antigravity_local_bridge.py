#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Antigravity PC Seamless Transport Tunnel (v1.5.0)
- Raw low-latency TCP HTTP/HTTPS `CONNECT` tunnel on 0.0.0.0:8765 (`TCP_NODELAY`)
- Preserves 100% original `https://antigravity.google.com` UI on the mobile app
- Routes phone traffic over USB (`adb reverse`, <1ms) or Wi-Fi LAN (`192.168.x.x`, <3ms)
  through the PC's high-speed network / upstream proxy (auto-detects 7897/7890/system proxy)
- UDP Broadcast Responder on 0.0.0.0:8766 for <15ms zero-config Wi-Fi auto-discovery
- Fast 2.5s USB `adb reverse tcp:8765 tcp:8765` hot-plug watcher
"""

from __future__ import annotations

import argparse
import json
import os
import platform
import select
import shutil
import socket
import socketserver
import subprocess
import sys
import threading
import time
from typing import List, Optional, Tuple

BRIDGE_VERSION = "1.5.0"
DEFAULT_PORT = 8765
DISCOVERY_UDP_PORT = 8766
BUFFER_SIZE = 65536

_CACHED_UPSTREAM_PROXY: Tuple[float, Optional[Tuple[str, int]]] = (0.0, None)
_PROXY_LOCK = threading.Lock()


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
    """Auto-detects active local proxy on PC (cached for 8s for zero per-request overhead)."""
    global _CACHED_UPSTREAM_PROXY
    now = time.monotonic()
    with _PROXY_LOCK:
        if now - _CACHED_UPSTREAM_PROXY[0] < 8.0:
            return _CACHED_UPSTREAM_PROXY[1]

    detected: Optional[Tuple[str, int]] = None

    # 1. Explicit env override
    env_proxy = os.environ.get("AGY_UPSTREAM_PROXY", "").strip()
    if env_proxy:
        clean = env_proxy.replace("http://", "").replace("https://", "").strip("/")
        if ":" in clean:
            h, p = clean.rsplit(":", 1)
            if p.isdigit() and _is_local_port_open(h, int(p)):
                detected = (h, int(p))

    # 2. Windows Registry Internet Settings ProxyServer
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

    # 3. Common local proxy ports (Clash Verge / Mihomo 7897, Clash 7890, v2rayN 10809)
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

        # 1. Health & Discovery Ping (`GET /api/ping` or `HEAD /api/ping` or `/favicon.ico`)
        if method in ("GET", "HEAD") and (target.startswith("/api/ping") or target.startswith("/favicon.ico")):
            upstream = detect_pc_upstream_proxy()
            payload = json.dumps(
                {
                    "ok": True,
                    "service": "antigravity-local-bridge",
                    "version": BRIDGE_VERSION,
                    "hostname": platform.node(),
                    "port": self.http_port,
                    "upstreamProxy": f"{upstream[0]}:{upstream[1]}" if upstream else "direct",
                    "ips": get_local_ipv4_addresses(),
                }
            ).encode("utf-8")
            resp_headers = (
                "HTTP/1.1 200 OK\r\n"
                "Content-Type: application/json; charset=utf-8\r\n"
                f"Content-Length: {len(payload)}\r\n"
                "Cache-Control: no-store\r\n"
                "Access-Control-Allow-Origin: *\r\n"
                "Connection: close\r\n\r\n"
            ).encode("latin-1")
            try:
                client.sendall(resp_headers if method == "HEAD" else resp_headers + payload)
            except OSError:
                pass
            return

        client.settimeout(None)
        upstream_proxy = detect_pc_upstream_proxy()

        # 2. HTTPS `CONNECT host:port HTTP/1.1` Tunnel
        if method == "CONNECT":
            host_port = target
            if ":" in host_port:
                rem_host, rem_port_s = host_port.rsplit(":", 1)
                rem_port = int(rem_port_s) if rem_port_s.isdigit() else 443
            else:
                rem_host, rem_port = host_port, 443

            # If target is a private LAN IP, connect directly; else route via PC's high-speed upstream proxy if present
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

            # Direct fallback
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

        # 3. Standard HTTP Proxy Request (`GET http://host/path HTTP/1.1`)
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

        # Direct browser visit to http://192.168.8.101:8765/ -> redirect to official UI
        try:
            client.sendall(
                b"HTTP/1.1 302 Found\r\n"
                b"Location: https://antigravity.google.com/\r\n"
                b"Connection: close\r\n\r\n"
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
                    reply = json.dumps(
                        {
                            "service": "antigravity-local-bridge",
                            "version": BRIDGE_VERSION,
                            "hostname": platform.node(),
                            "port": http_port,
                            "ips": get_local_ipv4_addresses(),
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


def start_adb_reverse_watcher(port: int, stop_event: threading.Event) -> None:
    """Polls ADB every 2.5s so the instant a USB cable is plugged in, `adb reverse` binds automatically."""
    adb_bin = shutil.which("adb") or shutil.which("adb.exe")
    if not adb_bin and os.path.isfile(r"D:\AndroidSdk\platform-tools\adb.exe"):
        adb_bin = r"D:\AndroidSdk\platform-tools\adb.exe"
    if not adb_bin:
        return

    creation_flags = subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0
    forwarded_serials = set()

    while not stop_event.is_set():
        try:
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
                    # Only reverse real USB/wireless phones, skip local emulators if desired or include all safely
                    current_serials.add(parts[0])

            for serial in current_serials - forwarded_serials:
                subprocess.run(
                    [adb_bin, "-s", serial, "reverse", f"tcp:{port}", f"tcp:{port}"],
                    capture_output=True,
                    timeout=3,
                    creationflags=creation_flags,
                )
            forwarded_serials = current_serials
        except Exception:
            pass
        stop_event.wait(2.5)


def main() -> None:
    parser = argparse.ArgumentParser(description="Antigravity PC Seamless Transport Tunnel v1.5.0")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    args = parser.parse_args()

    TunnelTCPHandler.http_port = args.port

    stop_event = threading.Event()
    threading.Thread(target=start_adb_reverse_watcher, args=(args.port, stop_event), daemon=True).start()
    threading.Thread(target=start_udp_discovery_responder, args=(args.port, stop_event), daemon=True).start()

    server = ThreadedTCPServer((args.host, args.port), TunnelTCPHandler)
    ips = get_local_ipv4_addresses()
    up = detect_pc_upstream_proxy()

    print("=" * 64)
    print(f" Antigravity Seamless Transport Tunnel v{BRIDGE_VERSION} Active")
    print("=" * 64)
    print(f" [Upstream Fiber]     {up[0] + ':' + str(up[1]) if up else 'Direct'}")
    print(f" [USB Wired Tunnel]   127.0.0.1:{args.port} (auto hot-plug `adb reverse`)")
    for ip in ips:
        print(f" [Wi-Fi LAN Tunnel]   {ip}:{args.port}")
    print(f" [UDP Auto-Beacon]    0.0.0.0:{DISCOVERY_UDP_PORT}")
    print("=" * 64)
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
