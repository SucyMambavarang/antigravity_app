#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Antigravity PC Seamless Transport Tunnel & Auto-Update Server (v1.8.0)
- High-throughput dual-thread 256KB socket splicer (`TCP_NODELAY`) on 0.0.0.0:8765
- Real-time live traffic telemetry (`activeTunnels`, `totalBytes`, `speedBps`) in `/api/ping`
  so the phone badge proves 100% live local tunnel forwarding in real time
- Instant LAN / USB OTA Update Server (`GET /api/update`, `GET /api/apk`)
- Automatic USB `adb reverse`, Wireless ADB (`:5555`), and silent `adb install -r`
- UDP Broadcast Responder on 0.0.0.0:8766
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import platform
import re
import shutil
import socket
import socketserver
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

BRIDGE_VERSION = "1.9.0"
DEFAULT_PORT = 8765
DISCOVERY_UDP_PORT = 8766
SPLICE_BUFFER_SIZE = 262144  # 256 KB zero-bottleneck chunk size
APP_PACKAGE_ID = "com.google.antigravity.mobile"
INITIAL_TAIL_BYTES = 180 * 1024
OLDER_CHUNK_BYTES = 220 * 1024

_CACHED_UPSTREAM_PROXY: Tuple[float, Optional[Tuple[str, int]]] = (0.0, None)
_PROXY_LOCK = threading.Lock()
_APK_META_CACHE: Tuple[float, Dict[str, Any]] = (0.0, {})
_APK_META_LOCK = threading.Lock()
_CONV_SUMMARY_CACHE: Dict[str, Tuple[int, int, Dict[str, Any]]] = {}
_CONV_CACHE_LOCK = threading.Lock()

# Live tunnel telemetry counters
_STATS_LOCK = threading.Lock()
_ACTIVE_TUNNELS = 0
_TOTAL_BYTES = 0
_LAST_SPEED_SAMPLE_TIME = time.monotonic()
_LAST_SPEED_SAMPLE_BYTES = 0
_CURRENT_SPEED_BPS = 0


def _record_bytes(n: int) -> None:
    global _TOTAL_BYTES
    with _STATS_LOCK:
        _TOTAL_BYTES += n


def _change_active_tunnels(delta: int) -> None:
    global _ACTIVE_TUNNELS
    with _STATS_LOCK:
        _ACTIVE_TUNNELS = max(0, _ACTIVE_TUNNELS + delta)


def get_live_traffic_stats() -> Dict[str, int]:
    global _LAST_SPEED_SAMPLE_TIME, _LAST_SPEED_SAMPLE_BYTES, _CURRENT_SPEED_BPS
    now = time.monotonic()
    with _STATS_LOCK:
        dt = now - _LAST_SPEED_SAMPLE_TIME
        if dt >= 0.8:
            delta_b = _TOTAL_BYTES - _LAST_SPEED_SAMPLE_BYTES
            _CURRENT_SPEED_BPS = max(0, int(delta_b / dt))
            _LAST_SPEED_SAMPLE_TIME = now
            _LAST_SPEED_SAMPLE_BYTES = _TOTAL_BYTES
        return {
            "activeTunnels": _ACTIVE_TUNNELS,
            "totalBytes": _TOTAL_BYTES,
            "speedBps": _CURRENT_SPEED_BPS,
        }


def get_repo_root() -> Path:
    return Path(__file__).resolve().parent.parent


def get_local_apk_metadata() -> Dict[str, Any]:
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


def configure_fast_socket(sock: socket.socket) -> None:
    try:
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 524288)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 524288)
    except OSError:
        pass


def _pump_one_way(src: socket.socket, dst: socket.socket) -> None:
    try:
        while True:
            data = src.recv(SPLICE_BUFFER_SIZE)
            if not data:
                break
            _record_bytes(len(data))
            dst.sendall(data)
    except OSError:
        pass
    finally:
        try:
            dst.shutdown(socket.SHUT_WR)
        except OSError:
            pass


def splice_full_duplex(sock_a: socket.socket, sock_b: socket.socket) -> None:
    """True full-duplex OS-threaded socket splice; waits for BOTH directions to finish cleanly."""
    _change_active_tunnels(1)
    try:
        t = threading.Thread(target=_pump_one_way, args=(sock_a, sock_b), daemon=True)
        t.start()
        _pump_one_way(sock_b, sock_a)
        t.join()
    finally:
        _change_active_tunnels(-1)
        for s in (sock_a, sock_b):
            try:
                s.close()
            except OSError:
                pass


def _get_brain_dir() -> Path:
    return Path.home() / ".gemini" / "antigravity" / "brain"


def _extract_clean_user_text(content: str) -> str:
    if "<USER_REQUEST>" in content:
        return content.split("<USER_REQUEST>", 1)[1].split("</USER_REQUEST>", 1)[0].strip()
    if content.startswith("<SYSTEM_MESSAGE>"):
        return ""
    return content.strip()


def _summarize_transcript_fast(conv_id: str, transcript_path: str, mtime_ns: int, size_bytes: int) -> Dict[str, Any]:
    title = conv_id[:8]
    snippet = ""
    try:
        with open(transcript_path, "rb") as f:
            head_bytes = f.read(16384)
            for raw_line in head_bytes.splitlines():
                try:
                    obj = json.loads(raw_line.decode("utf-8", errors="replace"))
                    if obj.get("type") == "USER_INPUT":
                        txt = _extract_clean_user_text(obj.get("content") or "")
                        if txt:
                            first = txt.splitlines()[0].strip()
                            if first:
                                title = first[:56]
                                snippet = first[:84]
                                break
                except Exception:
                    continue

            if size_bytes > 16384:
                f.seek(max(0, size_bytes - 24576))
                tail_lines = f.read(24576).splitlines()[1:]
            else:
                tail_lines = head_bytes.splitlines()

            for raw_line in reversed(tail_lines):
                try:
                    obj = json.loads(raw_line.decode("utf-8", errors="replace"))
                    stype = obj.get("type", "")
                    if stype == "PLANNER_RESPONSE":
                        txt = (obj.get("content") or "").strip()
                        if txt:
                            snippet = txt.splitlines()[0].strip()[:84]
                            break
                    elif stype == "USER_INPUT":
                        txt = _extract_clean_user_text(obj.get("content") or "")
                        if txt:
                            snippet = txt.splitlines()[0].strip()[:84]
                            break
                except Exception:
                    continue
    except Exception:
        pass

    return {
        "id": conv_id,
        "title": title,
        "snippet": snippet,
        "updatedAt": int(mtime_ns // 1_000_000),
        "sizeKB": max(1, round(size_bytes / 1024)),
    }


def list_conversations_fast(limit: int = 50) -> Dict[str, Any]:
    t0 = time.perf_counter()
    brain_dir = str(_get_brain_dir())
    if not os.path.isdir(brain_dir):
        return {"ok": True, "loadMs": 0, "items": []}

    stat_entries: List[Tuple[int, int, str, str]] = []
    try:
        with os.scandir(brain_dir) as it:
            for entry in it:
                if not entry.is_dir(follow_symlinks=False):
                    continue
                t_path = os.path.join(entry.path, ".system_generated", "logs", "transcript.jsonl")
                try:
                    st = os.stat(t_path)
                    if st.st_size > 0:
                        stat_entries.append((st.st_mtime_ns, st.st_size, entry.name, t_path))
                except OSError:
                    continue
    except OSError:
        pass

    stat_entries.sort(key=lambda x: x[0], reverse=True)
    results: List[Dict[str, Any]] = []
    with _CONV_CACHE_LOCK:
        for mtime_ns, size_bytes, cid, t_path in stat_entries[:limit]:
            cached = _CONV_SUMMARY_CACHE.get(cid)
            if cached and cached[0] == mtime_ns and cached[1] == size_bytes:
                results.append(cached[2])
            else:
                summary = _summarize_transcript_fast(cid, t_path, mtime_ns, size_bytes)
                _CONV_SUMMARY_CACHE[cid] = (mtime_ns, size_bytes, summary)
                results.append(summary)

    return {
        "ok": True,
        "loadMs": round((time.perf_counter() - t0) * 1000, 1),
        "totalConversations": len(stat_entries),
        "items": results,
    }


def _parse_jsonl_chunk(raw_chunk: bytes, drop_first_partial: bool) -> List[Dict[str, Any]]:
    lines = raw_chunk.splitlines()
    if drop_first_partial and lines:
        lines = lines[1:]
    steps: List[Dict[str, Any]] = []
    for raw in lines:
        if not raw:
            continue
        try:
            obj = json.loads(raw.decode("utf-8", errors="replace"))
            stype = obj.get("type", "")
            if stype not in ("USER_INPUT", "PLANNER_RESPONSE"):
                continue
            content = (obj.get("content") or "").strip()
            if stype == "USER_INPUT":
                content = _extract_clean_user_text(content)
                if not content:
                    continue
            tools = [tc.get("name", "") for tc in (obj.get("tool_calls") or []) if isinstance(tc, dict) and tc.get("name")]
            if not content and not tools:
                continue
            steps.append({
                "type": stype,
                "content": content,
                "tools": tools,
                "createdAt": obj.get("created_at", ""),
            })
        except Exception:
            continue
    return steps


def read_conversation_window(conv_id: str, since_byte: Optional[int] = None, before_byte: Optional[int] = None) -> Dict[str, Any]:
    t0 = time.perf_counter()
    safe_id = os.path.basename(conv_id.strip())
    transcript = _get_brain_dir() / safe_id / ".system_generated" / "logs" / "transcript.jsonl"
    if not transcript.is_file():
        return {"ok": False, "id": safe_id, "nextByte": 0, "olderEndByte": 0, "hasOlder": False, "steps": []}

    file_size = transcript.stat().st_size
    if since_byte is not None:
        if since_byte >= file_size:
            return {"ok": True, "id": safe_id, "nextByte": file_size, "hasOlder": False, "loadMs": 0.1, "steps": []}
        read_start = max(0, since_byte)
        with transcript.open("rb") as f:
            f.seek(read_start)
            chunk = f.read(file_size - read_start)
        return {
            "ok": True,
            "id": safe_id,
            "nextByte": file_size,
            "hasOlder": False,
            "loadMs": round((time.perf_counter() - t0) * 1000, 1),
            "steps": _parse_jsonl_chunk(chunk, drop_first_partial=False),
        }

    if before_byte is not None and before_byte > 0:
        end_pos = min(before_byte, file_size)
        start_pos = max(0, end_pos - OLDER_CHUNK_BYTES)
        with transcript.open("rb") as f:
            f.seek(start_pos)
            chunk = f.read(end_pos - start_pos)
        return {
            "ok": True,
            "id": safe_id,
            "nextByte": file_size,
            "olderEndByte": start_pos,
            "hasOlder": start_pos > 0,
            "loadMs": round((time.perf_counter() - t0) * 1000, 1),
            "steps": _parse_jsonl_chunk(chunk, drop_first_partial=(start_pos > 0)),
        }

    start_pos = max(0, file_size - INITIAL_TAIL_BYTES)
    with transcript.open("rb") as f:
        f.seek(start_pos)
        chunk = f.read(file_size - start_pos)
    steps = _parse_jsonl_chunk(chunk, drop_first_partial=(start_pos > 0))
    if not steps and start_pos > 0:
        wider_start = max(0, file_size - 768 * 1024)
        with transcript.open("rb") as f:
            f.seek(wider_start)
            chunk = f.read(file_size - wider_start)
        steps = _parse_jsonl_chunk(chunk, drop_first_partial=(wider_start > 0))
        start_pos = wider_start

    return {
        "ok": True,
        "id": safe_id,
        "fileSizeKB": max(1, round(file_size / 1024)),
        "nextByte": file_size,
        "olderEndByte": start_pos,
        "hasOlder": start_pos > 0,
        "loadMs": round((time.perf_counter() - t0) * 1000, 1),
        "steps": steps,
    }


class ThreadedTCPServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True
    request_queue_size = 128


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
        configure_fast_socket(client)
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

        local_path = target
        if target.startswith(("http://127.0.0.1:", "http://192.168.", "http://10.")):
            slash_pos = target.find("/", 7)
            if slash_pos != -1:
                just_path = target[slash_pos:]
                if just_path.startswith(("/api/ping", "/api/update", "/api/apk", "/api/conversations", "/api/conversation/")):
                    local_path = just_path

        # 0. O(1) Direct Local Conversation Records API (`GET /api/conversations` & `GET /api/conversation/<id>`)
        if method in ("GET", "HEAD") and local_path.startswith("/api/conversations"):
            self._send_json_response(method, list_conversations_fast())
            return

        if method in ("GET", "HEAD") and local_path.startswith("/api/conversation/"):
            import urllib.parse
            parsed_u = urllib.parse.urlparse(local_path)
            conv_id = urllib.parse.unquote(parsed_u.path.split("/api/conversation/", 1)[1])
            qs = urllib.parse.parse_qs(parsed_u.query)
            sb = int(qs["sinceByte"][0]) if "sinceByte" in qs else None
            bb = int(qs["beforeByte"][0]) if "beforeByte" in qs else None
            self._send_json_response(method, read_conversation_window(conv_id, since_byte=sb, before_byte=bb))
            return

        # 1. Health, Live Traffic Proof & Version Ping (`GET /api/ping` or `/api/update`)
        if method in ("GET", "HEAD") and (
            local_path.startswith("/api/ping")
            or local_path.startswith("/api/update")
            or local_path.startswith("/favicon.ico")
        ):
            upstream = detect_pc_upstream_proxy()
            apk_meta = get_local_apk_metadata()
            traffic = get_live_traffic_stats()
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
                    "traffic": traffic,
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
                            buf = f.read(SPLICE_BUFFER_SIZE)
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
                    configure_fast_socket(up_sock)
                    _record_bytes(len(header_buf))
                    up_sock.sendall(header_buf)
                    splice_full_duplex(client, up_sock)
                    return
                except OSError:
                    pass

            try:
                rem_sock = socket.create_connection((rem_host, rem_port), timeout=8.0)
                configure_fast_socket(rem_sock)
                header_end = header_buf.find(b"\r\n\r\n") + 4
                leftover = header_buf[header_end:]
                client.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
                if leftover:
                    _record_bytes(len(leftover))
                    rem_sock.sendall(leftover)
                splice_full_duplex(client, rem_sock)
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
                    configure_fast_socket(up_sock)
                    _record_bytes(len(header_buf))
                    up_sock.sendall(header_buf)
                    splice_full_duplex(client, up_sock)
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
                configure_fast_socket(rem_sock)
                rewritten_first = f"{method} {path_part} HTTP/1.1".encode("latin-1")
                rem_sock.sendall(rewritten_first + header_buf[first_line_end:])
                splice_full_duplex(client, rem_sock)
            except OSError:
                pass
            return

        upgrade_html = (
            "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            "<style>body{background:#0f172a;color:#f8fafc;font-family:sans-serif;display:flex;"
            "flex-direction:column;align-items:center;justify-content:center;height:100vh;margin:0;padding:24px;text-align:center}"
            "a.btn{background:#22c55e;color:#052e16;font-weight:700;padding:14px 24px;border-radius:10px;"
            "text-decoration:none;margin-top:18px;display:inline-block}</style></head><body>"
            "<h3>⚡ 本地高速隧道运行正常</h3>"
            "<a class='btn' href='/api/apk'>⬇️ 点击覆盖安装最新版 APK</a>"
            "</body></html>"
        ).encode("utf-8")
        try:
            self.request.sendall(
                (
                    "HTTP/1.1 200 OK\r\n"
                    "Content-Type: text/html; charset=utf-8\r\n"
                    f"Content-Length: {len(upgrade_html)}\r\n"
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
    return serial.startswith("emulator-") or serial.startswith("127.0.0.1:")


def start_adb_sync_and_auto_ota_watcher(port: int, stop_event: threading.Event) -> None:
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

            for serial in current_serials - forwarded_serials:
                subprocess.run(
                    [adb_bin, "-s", serial, "reverse", f"tcp:{port}", f"tcp:{port}"],
                    capture_output=True,
                    timeout=3,
                    creationflags=creation_flags,
                )
            forwarded_serials = current_serials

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

            apk_meta = get_local_apk_metadata()
            local_ver = int(apk_meta.get("versionCode") or 0)
            apk_path = apk_meta.get("apkPath") or ""
            if local_ver > 0 and os.path.isfile(apk_path):
                for serial in list(current_serials):
                    if _is_emulator_serial(serial) or pushed_version_by_serial.get(serial) == local_ver:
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
    parser = argparse.ArgumentParser(description="Antigravity PC Seamless Tunnel & Auto-OTA v1.8.0")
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
        print(f" [Wi-Fi LAN Tunnel]   {ip}:{args.port}")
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
