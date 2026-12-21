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
from datetime import datetime, timezone
import hashlib
import http.client
import ipaddress
import json
import os
import platform
import re
import shutil
import socket
import socketserver
import sqlite3
import subprocess
import sys
import threading
import time
import urllib.parse
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Set, Tuple

BRIDGE_VERSION = "2.0.0"
DEFAULT_PORT = 8765
DISCOVERY_UDP_PORT = 8766
SPLICE_BUFFER_SIZE = 262144  # 256 KB zero-bottleneck chunk size
APP_PACKAGE_ID = "com.google.antigravity.mobile"
INITIAL_TAIL_BYTES = 180 * 1024
OLDER_CHUNK_BYTES = 220 * 1024
_CGNAT_NET = ipaddress.IPv4Network("100.64.0.0/10")
_FAKE_IP_NET = ipaddress.IPv4Network("198.18.0.0/15")
_DOCKER_NET = ipaddress.IPv4Network("172.17.0.0/16")

_CACHED_UPSTREAM_PROXY: Tuple[float, Optional[Tuple[str, int]]] = (-999.0, None)
_PROXY_LOCK = threading.Lock()
_APK_META_CACHE: Tuple[Tuple[float, float], Dict[str, Any]] = ((0.0, 0.0), {})
_APK_META_LOCK = threading.Lock()
_CONV_SUMMARY_CACHE: Dict[Tuple[str, str], Tuple[int, int, Dict[str, Any]]] = {}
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
    env_root = os.environ.get("AGY_REPO_ROOT", "").strip()
    if env_root:
        return Path(env_root)
    return Path(__file__).resolve().parent.parent


def reset_runtime_caches_for_test() -> None:
    global _CACHED_UPSTREAM_PROXY, _APK_META_CACHE
    global _ACTIVE_TUNNELS, _TOTAL_BYTES, _LAST_SPEED_SAMPLE_TIME, _LAST_SPEED_SAMPLE_BYTES, _CURRENT_SPEED_BPS
    with _PROXY_LOCK:
        _CACHED_UPSTREAM_PROXY = (-999.0, None)
    with _APK_META_LOCK:
        _APK_META_CACHE = ((0.0, 0.0), {})
    with _CONV_CACHE_LOCK:
        _CONV_SUMMARY_CACHE.clear()
    with _STATS_LOCK:
        _ACTIVE_TUNNELS = 0
        _TOTAL_BYTES = 0
        _LAST_SPEED_SAMPLE_TIME = time.monotonic()
        _LAST_SPEED_SAMPLE_BYTES = 0
        _CURRENT_SPEED_BPS = 0


def get_local_apk_metadata() -> Dict[str, Any]:
    global _APK_META_CACHE
    repo_root = get_repo_root()
    apk_path = repo_root / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
    meta_json_path = repo_root / "app" / "build" / "outputs" / "apk" / "debug" / "output-metadata.json"

    if not apk_path.is_file():
        return {"available": False, "versionCode": 0, "versionName": "0.0.0"}

    mtime = apk_path.stat().st_mtime
    meta_mtime = meta_json_path.stat().st_mtime if meta_json_path.is_file() else 0.0
    apk_path_str = str(apk_path)
    cache_key = (mtime, meta_mtime)
    with _APK_META_LOCK:
        if (
            _APK_META_CACHE[0] == cache_key
            and _APK_META_CACHE[1].get("apkPath") == apk_path_str
            and int(_APK_META_CACHE[1].get("versionCode") or 0) > 0
        ):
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
        "apkPath": apk_path_str,
    }
    if version_code > 0:
        with _APK_META_LOCK:
            _APK_META_CACHE = (cache_key, info)
    return info


def _split_host_port(authority: str, default_port: int) -> Tuple[str, int]:
    raw = (authority or "").strip()
    if not raw:
        return "", -1
    if raw.startswith("["):
        end_bracket = raw.find("]")
        if end_bracket != -1:
            host = raw[1:end_bracket]
            rest = raw[end_bracket + 1:]
            if not rest:
                return (host, default_port) if host else ("", -1)
            if rest.startswith(":"):
                port_s = rest[1:]
                if port_s.isascii() and port_s.isdigit():
                    port_val = int(port_s)
                    if 1 <= port_val <= 65535:
                        return host, port_val
                return host, -1
            return "", -1
        return "", -1
    colon_count = raw.count(":")
    if colon_count == 1:
        host, port_s = raw.rsplit(":", 1)
        if not host:
            return "", -1
        if port_s.isascii() and port_s.isdigit():
            port_val = int(port_s)
            if 1 <= port_val <= 65535:
                return host, port_val
        return host, -1
    if colon_count > 1:
        return "", -1
    return raw, default_port


def is_private_or_local_host(host: str) -> bool:
    clean = (host or "").strip().strip("[]").rstrip(".").lower()
    if not clean:
        return False
    if clean == "localhost" or clean.endswith(".local"):
        return True
    try:
        addr = ipaddress.ip_address(clean)
    except ValueError:
        return False
    if addr.is_private or addr.is_loopback or addr.is_link_local:
        return True
    if addr.version == 4 and addr in _CGNAT_NET:
        return True
    return False


def _get_primary_route_ipv4() -> Optional[str]:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("223.5.5.5", 53))
            ip = s.getsockname()[0]
            if ip and not ip.startswith("127.") and not ip.startswith("169.254."):
                return ip
    except OSError:
        pass
    return None


def _get_windows_gateway_ips() -> Set[str]:
    gateway_ips: Set[str] = set()
    if os.name != "nt":
        return gateway_ips
    try:
        import winreg
        base_path = r"SYSTEM\CurrentControlSet\Services\Tcpip\Parameters\Interfaces"
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, base_path) as root_key:
            sub_count = winreg.QueryInfoKey(root_key)[0]
            for idx in range(sub_count):
                sub_name = winreg.EnumKey(root_key, idx)
                try:
                    with winreg.OpenKey(root_key, sub_name) as if_key:
                        gws: List[str] = []
                        for gw_val in ("DefaultGateway", "DhcpDefaultGateway"):
                            try:
                                val, _ = winreg.QueryValueEx(if_key, gw_val)
                                if isinstance(val, list):
                                    gws.extend(str(x).strip() for x in val if str(x).strip())
                                elif isinstance(val, str) and val.strip():
                                    gws.append(val.strip())
                            except OSError:
                                pass
                        if not any(g != "0.0.0.0" for g in gws):
                            continue
                        for ip_val in ("DhcpIPAddress", "IPAddress"):
                            try:
                                val, _ = winreg.QueryValueEx(if_key, ip_val)
                                if isinstance(val, list):
                                    for item in val:
                                        s = str(item).strip()
                                        if s and s != "0.0.0.0":
                                            gateway_ips.add(s)
                                elif isinstance(val, str) and val.strip() and val.strip() != "0.0.0.0":
                                    gateway_ips.add(val.strip())
                            except OSError:
                                pass
                except OSError:
                    continue
    except Exception:
        pass
    return gateway_ips


def _is_virtual_switch_ipv4(ip: str, addr: ipaddress.IPv4Address, gateway_ips: Set[str], primary_ip: Optional[str]) -> bool:
    if ip.startswith("192.168.200.") or ip.startswith("192.168.56."):
        return True
    if addr in _DOCKER_NET:
        return True
    # 172.16.0.0/12 are commonly WSL / Hyper-V switches unless backed by a default gateway or active route
    if ipaddress.IPv4Address("172.16.0.0") <= addr <= ipaddress.IPv4Address("172.31.255.255"):
        if ip not in gateway_ips and ip != primary_ip:
            return True
    return False


def _is_vpn_tun_ipv4(ip: str, addr: ipaddress.IPv4Address, gateway_ips: Set[str], primary_ip: Optional[str]) -> bool:
    if ip in gateway_ips or ip == primary_ip:
        return False
    if ip.startswith(("10.81.", "10.11.", "10.12.")):
        return True
    if ip.startswith("10.") or addr in _CGNAT_NET:
        return True
    return False


def filter_and_rank_ipv4_addresses(
    raw_ips: List[str],
    primary_ip: Optional[str] = None,
    gateway_ips: Optional[Set[str]] = None,
    include_vpn: bool = False,
) -> List[str]:
    gw_set = gateway_ips or set()
    unique_valid: List[Tuple[str, ipaddress.IPv4Address]] = []
    seen: Set[str] = set()
    for raw in raw_ips:
        ip = (raw or "").strip()
        if not ip or ip in seen:
            continue
        try:
            addr = ipaddress.ip_address(ip)
        except ValueError:
            continue
        if addr.version != 4:
            continue
        if addr.is_loopback or addr.is_unspecified or addr.is_link_local or addr.is_multicast or addr.is_reserved:
            continue
        if addr in _FAKE_IP_NET:
            continue
        seen.add(ip)
        unique_valid.append((ip, addr))

    physical_candidates: List[str] = []
    vpn_candidates: List[str] = []
    for ip, addr in unique_valid:
        if _is_virtual_switch_ipv4(ip, addr, gw_set, primary_ip):
            continue
        if _is_vpn_tun_ipv4(ip, addr, gw_set, primary_ip):
            vpn_candidates.append(ip)
        else:
            physical_candidates.append(ip)

    if physical_candidates:
        kept = physical_candidates + (vpn_candidates if include_vpn else [])
    else:
        kept = vpn_candidates

    def sort_key(ip: str) -> Tuple[int, str]:
        if primary_ip and ip == primary_ip:
            return (0, ip)
        if ip in gw_set and ip.startswith("192.168."):
            return (1, ip)
        if ip.startswith("192.168."):
            return (2, ip)
        if ip in gw_set:
            return (3, ip)
        return (4, ip)

    kept.sort(key=sort_key)
    return kept


def get_local_ipv4_addresses() -> List[str]:
    raw_ips: List[str] = []
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if ip:
                raw_ips.append(ip)
    except Exception:
        pass
    primary_ip = _get_primary_route_ipv4()
    gateway_ips = _get_windows_gateway_ips()
    return filter_and_rank_ipv4_addresses(raw_ips, primary_ip=primary_ip, gateway_ips=gateway_ips)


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
                        token = re.sub(r"^https?://", "", token, flags=re.IGNORECASE).strip("/")
                        if ":" in token:
                            h, p = token.rsplit(":", 1)
                            if p.isdigit() and 1 <= int(p) <= 65535 and _is_local_port_open(h, int(p)):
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


def _close_quietly(sock: Optional[socket.socket]) -> None:
    if sock is None:
        return
    try:
        sock.close()
    except OSError:
        pass


def configure_fast_socket(sock: socket.socket) -> None:
    try:
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 524288)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 524288)
        if hasattr(socket, "SIO_KEEPALIVE_VALS"):
            sock.ioctl(socket.SIO_KEEPALIVE_VALS, (1, 45000, 5000))
    except OSError:
        pass


def _pump_one_way(src: socket.socket, dst: socket.socket, err_event: Optional[threading.Event] = None) -> None:
    try:
        while True:
            data = src.recv(SPLICE_BUFFER_SIZE)
            if not data:
                break
            _record_bytes(len(data))
            dst.sendall(data)
    except OSError:
        if err_event is not None:
            err_event.set()
    finally:
        try:
            dst.shutdown(socket.SHUT_WR)
        except OSError:
            pass


def splice_full_duplex(sock_a: socket.socket, sock_b: socket.socket) -> None:
    """True full-duplex OS-threaded socket splice; waits for BOTH directions to finish cleanly."""
    for s in (sock_a, sock_b):
        try:
            s.settimeout(None)
        except OSError:
            pass
    _change_active_tunnels(1)
    hard_err = threading.Event()
    try:
        t = threading.Thread(target=_pump_one_way, args=(sock_a, sock_b, hard_err), daemon=True)
        t.start()
        _pump_one_way(sock_b, sock_a, hard_err)
        if hard_err.is_set():
            t.join(timeout=2.0)
            if t.is_alive():
                for s in (sock_a, sock_b):
                    try:
                        s.shutdown(socket.SHUT_RDWR)
                    except OSError:
                        pass
                    _close_quietly(s)
                t.join(timeout=1.0)
        else:
            t.join()
    finally:
        _change_active_tunnels(-1)
        _close_quietly(sock_a)
        _close_quietly(sock_b)


def _get_brain_dir(brain_dir: Optional[Path] = None) -> Path:
    if brain_dir is not None:
        return Path(brain_dir)
    env_dir = os.environ.get("AGY_BRAIN_DIR", "").strip()
    if env_dir:
        return Path(env_dir)
    return Path.home() / ".gemini" / "antigravity" / "brain"


def _get_summaries_db_path(db_path: Optional[Path] = None) -> Path:
    if db_path is not None:
        return Path(db_path)
    env_path = os.environ.get("AGY_CONV_DB_PATH", "").strip()
    if env_path:
        return Path(env_path)
    return Path.home() / ".gemini" / "antigravity" / "conversation_summaries.db"


def _open_conv_db_readonly(db_path: Path) -> Optional[sqlite3.Connection]:
    try:
        if not db_path.is_file():
            return None
        uri = db_path.resolve().as_uri() + "?mode=ro"
        conn = sqlite3.connect(uri, uri=True, timeout=2.0)
        conn.execute("PRAGMA query_only = ON")
        conn.execute("PRAGMA busy_timeout = 2000")
        conn.row_factory = sqlite3.Row
        return conn
    except (sqlite3.Error, OSError, ValueError):
        return None


def _parse_iso_to_epoch_ms(ts_str: Any) -> Tuple[int, str]:
    if ts_str is None or isinstance(ts_str, bool):
        return (0, "")
    if isinstance(ts_str, (int, float)):
        try:
            val = float(ts_str)
            if val <= 0:
                return (0, "")
            sec = val / 1000.0 if val >= 1_000_000_000_000 else val
            dt = datetime.fromtimestamp(sec, tz=timezone.utc)
            return (max(0, int(sec * 1000)), dt.isoformat())
        except (ValueError, OSError, OverflowError):
            return (0, "")
    raw = str(ts_str).strip()
    if not raw or raw.startswith("0001-01-01"):
        return (0, "")
    if re.fullmatch(r"\d+(?:\.\d+)?", raw):
        try:
            val = float(raw)
            if val <= 0:
                return (0, "")
            sec = val / 1000.0 if val >= 1_000_000_000_000 else val
            dt = datetime.fromtimestamp(sec, tz=timezone.utc)
            return (max(0, int(sec * 1000)), dt.isoformat())
        except (ValueError, OSError, OverflowError):
            return (0, "")
    norm = re.sub(r"\.(\d+)", lambda m: "." + m.group(1)[:6].ljust(6, "0"), raw)
    if " " in norm and "T" not in norm:
        norm = norm.replace(" ", "T", 1)
    if norm.endswith("Z"):
        norm = norm[:-1] + "+00:00"
    try:
        dt = datetime.fromisoformat(norm)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=timezone.utc)
        else:
            dt = dt.astimezone(timezone.utc)
        epoch_ms = int(dt.timestamp() * 1000)
        return (max(0, epoch_ms), dt.isoformat())
    except (ValueError, OSError, OverflowError):
        return (0, "")


_PREINVOCATION_HOOK_PREFIX = "The following system message was injected by a PreInvocation hook:"


def _epoch_ns_to_iso(mtime_ns: int) -> str:
    if mtime_ns <= 0:
        return ""
    try:
        dt = datetime.fromtimestamp(mtime_ns / 1_000_000_000.0, tz=timezone.utc)
        return dt.isoformat()
    except (OSError, OverflowError, ValueError):
        return ""


def _extract_clean_user_text(content: str) -> str:
    text = (content or "").strip()
    if not text:
        return ""
    if "<USER_REQUEST>" in text:
        return text.split("<USER_REQUEST>", 1)[1].split("</USER_REQUEST>", 1)[0].strip()
    if (
        text.startswith("<SYSTEM_MESSAGE>")
        or text.startswith("The following is a <SYSTEM_MESSAGE>")
        or text.startswith(_PREINVOCATION_HOOK_PREFIX)
    ):
        return ""
    return text


def _clean_preview_line(text: str, max_len: int = 72) -> str:
    cleaned = _extract_clean_user_text(text)
    if not cleaned:
        return ""
    for line in cleaned.splitlines():
        s = line.strip()
        if s.startswith(_PREINVOCATION_HOOK_PREFIX):
            s = s[len(_PREINVOCATION_HOOK_PREFIX):].strip()
        if not s or s.startswith("<SYSTEM_MESSAGE>") or s.startswith("The following is a <SYSTEM_MESSAGE>"):
            continue
        return s[:max_len]
    return ""


def _extract_system_message_summary(content: str, max_len: int = 72) -> str:
    raw = (content or "").strip()
    if not raw:
        return ""
    m = re.search(r"content=(.+)", raw, re.DOTALL)
    body = m.group(1).strip() if m else raw
    for line in body.splitlines():
        s = line.strip()
        if s.startswith(_PREINVOCATION_HOOK_PREFIX):
            s = s[len(_PREINVOCATION_HOOK_PREFIX):].strip()
        if not s:
            continue
        if s.startswith(("<SYSTEM_MESSAGE>", "</SYSTEM_MESSAGE>", "The following is a <SYSTEM_MESSAGE>", "[Message]")):
            continue
        if s.startswith(("MANDATORY ", "DO NOT ", "Workspace", "Working directory:")):
            continue
        return s[:max_len]
    return ""


def _summarize_transcript_fast(conv_id: str, transcript_path: str, mtime_ns: int, size_bytes: int) -> Dict[str, Any]:
    user_title = ""
    planner_title = ""
    system_summary = ""
    snippet = ""
    step_count = 0

    try:
        with open(transcript_path, "rb") as f:
            head_bytes = f.read(16384)
            head_lines = head_bytes.splitlines()
            for raw_line in head_lines:
                if not raw_line.strip():
                    continue
                try:
                    obj = json.loads(raw_line.decode("utf-8", errors="replace"))
                    stype = obj.get("type", "")
                    if stype in ("USER_INPUT", "PLANNER_RESPONSE"):
                        step_count += 1
                    if stype == "USER_INPUT" and not user_title:
                        txt = _extract_clean_user_text(obj.get("content") or "")
                        if txt:
                            first = txt.splitlines()[0].strip()
                            if first:
                                user_title = first[:72]
                                if not snippet:
                                    snippet = first[:120]
                    elif stype == "PLANNER_RESPONSE" and not planner_title:
                        txt = (obj.get("content") or "").strip()
                        if txt:
                            first = txt.splitlines()[0].strip()
                            if first:
                                planner_title = first[:72]
                    elif stype == "SYSTEM_MESSAGE" and not system_summary:
                        sys_txt = _extract_system_message_summary(obj.get("content") or "")
                        if sys_txt:
                            system_summary = sys_txt
                except Exception:
                    continue

            if size_bytes > 16384:
                f.seek(max(0, size_bytes - 24576))
                tail_lines = f.read(24576).splitlines()[1:]
                if step_count == 0:
                    step_count = max(1, len(tail_lines))
            else:
                tail_lines = head_lines

            for raw_line in reversed(tail_lines):
                if not raw_line.strip():
                    continue
                try:
                    obj = json.loads(raw_line.decode("utf-8", errors="replace"))
                    stype = obj.get("type", "")
                    if stype == "PLANNER_RESPONSE":
                        txt = (obj.get("content") or "").strip()
                        if txt:
                            snippet = txt.splitlines()[0].strip()[:120]
                            break
                    elif stype == "USER_INPUT":
                        txt = _extract_clean_user_text(obj.get("content") or "")
                        if txt:
                            snippet = txt.splitlines()[0].strip()[:120]
                            break
                except Exception:
                    continue
    except Exception:
        pass

    return {
        "id": conv_id,
        "userTitle": user_title,
        "plannerTitle": planner_title,
        "systemSummary": system_summary,
        "title": user_title or planner_title or conv_id[:8],
        "snippet": snippet,
        "stepCount": step_count,
        "updatedAt": int(mtime_ns // 1_000_000),
        "sizeKB": max(1, round(size_bytes / 1024)),
    }


def _get_cached_transcript_summary(
    brain_key: str,
    cid: str,
    t_path: str,
    mtime_ns: int,
    size_bytes: int,
) -> Dict[str, Any]:
    cache_key = (brain_key, cid)
    with _CONV_CACHE_LOCK:
        cached = _CONV_SUMMARY_CACHE.get(cache_key)
        if cached and cached[0] == mtime_ns and cached[1] == size_bytes:
            return cached[2]
    summary = _summarize_transcript_fast(cid, t_path, mtime_ns, size_bytes)
    with _CONV_CACHE_LOCK:
        _CONV_SUMMARY_CACHE[cache_key] = (mtime_ns, size_bytes, summary)
    return summary


def _resolve_conversation_title_and_snippet(
    cid: str,
    db_row: Optional[Dict[str, Any]],
    transcript_summary: Optional[Dict[str, Any]],
    db_title_by_id: Dict[str, str],
) -> Tuple[str, str]:
    db_title = _clean_preview_line((db_row or {}).get("title") or "", max_len=72)
    db_preview_raw = (db_row or {}).get("preview") or ""
    db_preview_line = _clean_preview_line(db_preview_raw, max_len=72)
    db_preview_snip = _clean_preview_line(db_preview_raw, max_len=120)

    user_title = (transcript_summary or {}).get("userTitle") or ""
    planner_title = (transcript_summary or {}).get("plannerTitle") or ""
    system_summary = (transcript_summary or {}).get("systemSummary") or ""
    tr_snippet = (transcript_summary or {}).get("snippet") or ""

    agent_name = ((db_row or {}).get("agent_name") or "").strip()
    parent_id = ((db_row or {}).get("parent_conversation_id") or "").strip()
    parent_title = db_title_by_id.get(parent_id, "")

    subagent_label = ""
    if agent_name and parent_title:
        subagent_label = f"[{agent_name}] {parent_title}"[:72]
    elif agent_name and system_summary:
        subagent_label = f"[{agent_name}] {system_summary}"[:72]
    elif parent_title and system_summary:
        subagent_label = f"{parent_title}: {system_summary}"[:72]
    elif system_summary:
        subagent_label = system_summary[:72]
    elif agent_name:
        subagent_label = f"[{agent_name}] {cid[:8]}"[:72]

    # 4-tier cascade: DB title -> DB preview -> Transcript clean USER_INPUT -> Subagent/System/Planner -> cid[:8]
    title = db_title or db_preview_line or user_title or subagent_label or planner_title or cid[:8]

    if db_preview_snip and db_preview_snip != title:
        snippet = db_preview_snip
    elif tr_snippet and tr_snippet != title:
        snippet = tr_snippet
    else:
        snippet = db_preview_snip or tr_snippet or system_summary[:120]

    return title, snippet


def _query_fts_matching_cids(conn: sqlite3.Connection, query_text: str) -> Set[str]:
    matched: Set[str] = set()
    tokens = [tok.strip() for tok in re.split(r"\s+", query_text) if tok.strip()]
    if not tokens:
        return matched
    safe_expr = " ".join('"' + tok.replace('"', '""') + '"' for tok in tokens[:6])
    try:
        rows = conn.execute(
            "SELECT DISTINCT conversation_id FROM conversations_fts WHERE conversations_fts MATCH ?",
            (safe_expr,),
        ).fetchall()
        for r in rows:
            cid = r[0]
            if cid:
                matched.add(str(cid))
    except sqlite3.Error:
        pass
    return matched


_CONV_LIST_CACHE_LOCK = threading.Lock()
_CONV_LIST_CACHE: Dict[Tuple[int, int, str, str, str], Tuple[float, Dict[str, Any]]] = {}
_CONV_LIST_CACHE_TTL_SEC = 2.0


def list_conversations_fast(
    limit: int = 50,
    offset: int = 0,
    query: str = "",
    brain_dir: Optional[Path] = None,
    db_path: Optional[Path] = None,
) -> Dict[str, Any]:
    t0 = time.perf_counter()
    resolved_brain = _get_brain_dir(brain_dir)
    brain_key = str(resolved_brain)
    resolved_db = _get_summaries_db_path(db_path)
    cache_key = (int(limit), int(offset), (query or "").strip().lower(), brain_key, str(resolved_db))
    now_mono = time.monotonic()
    with _CONV_LIST_CACHE_LOCK:
        cached = _CONV_LIST_CACHE.get(cache_key)
        if cached and (now_mono - cached[0]) < _CONV_LIST_CACHE_TTL_SEC:
            return cached[1]

    db_map: Dict[str, Dict[str, Any]] = {}
    fts_matched_cids: Set[str] = set()
    db_loaded = False
    q_norm = (query or "").strip().lower()

    conn = _open_conv_db_readonly(resolved_db)
    if conn is not None:
        try:
            rows = conn.execute(
                "SELECT conversation_id, title, preview, step_count, last_modified_time, "
                "status, source, agent_name, parent_conversation_id "
                "FROM conversation_summaries"
            ).fetchall()
            db_loaded = True
            for r in rows:
                cid = str(r["conversation_id"] or "").strip()
                if not cid:
                    continue
                db_map[cid] = {
                    "conversation_id": cid,
                    "title": str(r["title"] or ""),
                    "preview": str(r["preview"] or ""),
                    "step_count": int(r["step_count"] or 0),
                    "last_modified_time": r["last_modified_time"] if r["last_modified_time"] is not None else "",
                    "agent_name": str(r["agent_name"] or ""),
                    "parent_conversation_id": str(r["parent_conversation_id"] or ""),
                }
            if q_norm:
                fts_matched_cids = _query_fts_matching_cids(conn, q_norm)
        except sqlite3.Error:
            db_loaded = False
            db_map.clear()
        finally:
            try:
                conn.close()
            except sqlite3.Error:
                pass

    transcript_map: Dict[str, Tuple[int, int, str]] = {}
    if resolved_brain.is_dir():
        try:
            with os.scandir(str(resolved_brain)) as it:
                for entry in it:
                    if not entry.is_dir(follow_symlinks=False):
                        continue
                    t_path = os.path.join(entry.path, ".system_generated", "logs", "transcript.jsonl")
                    try:
                        st = os.stat(t_path)
                        if st.st_size > 0:
                            transcript_map[entry.name] = (st.st_mtime_ns, st.st_size, t_path)
                    except OSError:
                        continue
        except OSError:
            pass

    db_title_by_id: Dict[str, str] = {}
    for cid, drow in db_map.items():
        clean_t = _clean_preview_line(drow.get("title") or "", max_len=72) or _clean_preview_line(drow.get("preview") or "", max_len=72)
        if clean_t:
            db_title_by_id[cid] = clean_t

    all_cids = set(db_map.keys()) | set(transcript_map.keys())
    candidates: List[Tuple[int, str, str, Optional[Dict[str, Any]], Optional[Tuple[int, int, str]]]] = []

    for cid in all_cids:
        drow = db_map.get(cid)
        tinfo = transcript_map.get(cid)
        db_epoch_ms, db_iso = _parse_iso_to_epoch_ms((drow or {}).get("last_modified_time") or "")
        tr_epoch_ms = int(tinfo[0] // 1_000_000) if tinfo else 0
        if tr_epoch_ms >= db_epoch_ms and tr_epoch_ms > 0:
            sort_ms = tr_epoch_ms
            last_mod_iso = _epoch_ns_to_iso(tinfo[0]) if tinfo else db_iso
        else:
            sort_ms = db_epoch_ms
            last_mod_iso = db_iso or (_epoch_ns_to_iso(tinfo[0]) if tinfo else "")
        candidates.append((sort_ms, cid, last_mod_iso, drow, tinfo))

    candidates.sort(key=lambda item: (item[0], item[1]), reverse=True)

    clamped_offset = max(0, offset)
    clamped_limit = max(1, min(limit, 500))

    def _build_item(entry: Tuple[int, str, str, Optional[Dict[str, Any]], Optional[Tuple[int, int, str]]]) -> Dict[str, Any]:
        _sort_ms, cid, last_mod_iso, drow, tinfo = entry
        has_transcript = tinfo is not None
        tr_summary: Optional[Dict[str, Any]] = None
        if tinfo is not None:
            tr_summary = _get_cached_transcript_summary(brain_key, cid, tinfo[2], tinfo[0], tinfo[1])
        title, snippet = _resolve_conversation_title_and_snippet(cid, drow, tr_summary, db_title_by_id)
        if drow is not None and has_transcript:
            item_source = "db+jsonl"
        elif drow is not None:
            item_source = "db"
        else:
            item_source = "jsonl"

        step_count = int(drow["step_count"]) if drow is not None else int((tr_summary or {}).get("stepCount") or 0)
        return {
            "id": cid,
            "title": title,
            "snippet": snippet,
            "stepCount": step_count,
            "lastModifiedTime": last_mod_iso,
            "source": item_source,
            "hasTranscript": has_transcript,
        }

    if q_norm:
        matched_items: List[Dict[str, Any]] = []
        for entry in candidates:
            _sort_ms, cid, _last_mod_iso, drow, tinfo = entry
            item = _build_item(entry)
            preview_raw = ((drow or {}).get("preview") or "").lower()
            agent_raw = ((drow or {}).get("agent_name") or "").lower()
            if (
                q_norm in cid.lower()
                or q_norm in item["title"].lower()
                or q_norm in item["snippet"].lower()
                or q_norm in preview_raw
                or q_norm in agent_raw
                or cid in fts_matched_cids
            ):
                matched_items.append(item)
        total_conversations = len(matched_items)
        page_items = matched_items[clamped_offset : clamped_offset + clamped_limit]
    else:
        total_conversations = len(candidates)
        page_items = [_build_item(entry) for entry in candidates[clamped_offset : clamped_offset + clamped_limit]]

    res = {
        "ok": True,
        "totalConversations": total_conversations,
        "source": "db+jsonl" if db_loaded else "jsonl",
        "loadMs": round((time.perf_counter() - t0) * 1000, 1),
        "items": page_items,
    }
    with _CONV_LIST_CACHE_LOCK:
        if len(_CONV_LIST_CACHE) > 32:
            _CONV_LIST_CACHE.clear()
        _CONV_LIST_CACHE[cache_key] = (time.monotonic(), res)
    return res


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


def _lookup_conv_meta_db(conv_id: str, db_path: Optional[Path] = None) -> Tuple[Optional[Dict[str, Any]], Dict[str, str]]:
    resolved_db = _get_summaries_db_path(db_path)
    conn = _open_conv_db_readonly(resolved_db)
    if conn is None:
        return None, {}
    try:
        row = conn.execute(
            "SELECT conversation_id, title, preview, step_count, last_modified_time, agent_name, parent_conversation_id "
            "FROM conversation_summaries WHERE conversation_id = ?",
            (conv_id,),
        ).fetchone()
        if row is None:
            return None, {}
        drow = {
            "conversation_id": str(row["conversation_id"] or conv_id),
            "title": str(row["title"] or ""),
            "preview": str(row["preview"] or ""),
            "step_count": int(row["step_count"] or 0),
            "last_modified_time": row["last_modified_time"] if row["last_modified_time"] is not None else "",
            "agent_name": str(row["agent_name"] or ""),
            "parent_conversation_id": str(row["parent_conversation_id"] or ""),
        }
        title_map: Dict[str, str] = {}
        parent_id = drow["parent_conversation_id"].strip()
        if parent_id:
            prow = conn.execute(
                "SELECT title, preview FROM conversation_summaries WHERE conversation_id = ?",
                (parent_id,),
            ).fetchone()
            if prow is not None:
                pt = _clean_preview_line(prow["title"] or "", max_len=72) or _clean_preview_line(prow["preview"] or "", max_len=72)
                if pt:
                    title_map[parent_id] = pt
        return drow, title_map
    except sqlite3.Error:
        return None, {}
    finally:
        try:
            conn.close()
        except sqlite3.Error:
            pass


def read_conversation_window(
    conv_id: str,
    since_byte: Optional[int] = None,
    before_byte: Optional[int] = None,
    limit_bytes: Optional[int] = None,
    brain_dir: Optional[Path] = None,
    db_path: Optional[Path] = None,
) -> Dict[str, Any]:
    t0 = time.perf_counter()
    raw_id = (conv_id or "").strip()
    if (
        not raw_id
        or raw_id in (".", "..")
        or "\x00" in raw_id
        or ".." in raw_id
        or "/" in raw_id
        or "\\" in raw_id
        or raw_id != os.path.basename(raw_id)
    ):
        safe_bad = os.path.basename(raw_id.replace("\x00", "")) if raw_id else ""
        return {
            "ok": False,
            "id": safe_bad,
            "title": safe_bad[:8],
            "hasTranscript": False,
            "fileSizeKB": 0.0,
            "nextByte": 0,
            "olderEndByte": 0,
            "hasOlder": False,
            "loadMs": round((time.perf_counter() - t0) * 1000, 1),
            "steps": [],
        }

    safe_id = raw_id
    resolved_brain = _get_brain_dir(brain_dir)
    transcript = resolved_brain / safe_id / ".system_generated" / "logs" / "transcript.jsonl"
    drow, title_map = _lookup_conv_meta_db(safe_id, db_path=db_path)

    if not transcript.is_file():
        if drow is not None:
            resolved_title, _ = _resolve_conversation_title_and_snippet(safe_id, drow, None, title_map)
            return {
                "ok": True,
                "id": safe_id,
                "title": resolved_title,
                "hasTranscript": False,
                "fileSizeKB": 0.0,
                "nextByte": 0,
                "olderEndByte": 0,
                "hasOlder": False,
                "loadMs": round((time.perf_counter() - t0) * 1000, 1),
                "steps": [],
            }
        return {
            "ok": False,
            "id": safe_id,
            "title": safe_id[:8],
            "hasTranscript": False,
            "fileSizeKB": 0.0,
            "nextByte": 0,
            "olderEndByte": 0,
            "hasOlder": False,
            "loadMs": round((time.perf_counter() - t0) * 1000, 1),
            "steps": [],
        }

    st = transcript.stat()
    file_size = st.st_size
    file_size_kb = round(file_size / 1024.0, 1)
    tr_summary = _get_cached_transcript_summary(str(resolved_brain), safe_id, str(transcript), st.st_mtime_ns, file_size)
    resolved_title, _ = _resolve_conversation_title_and_snippet(safe_id, drow, tr_summary, title_map)

    if since_byte is not None:
        if since_byte >= file_size:
            return {
                "ok": True,
                "id": safe_id,
                "title": resolved_title,
                "hasTranscript": True,
                "fileSizeKB": file_size_kb,
                "nextByte": file_size,
                "olderEndByte": file_size,
                "hasOlder": False,
                "loadMs": round((time.perf_counter() - t0) * 1000, 1),
                "steps": [],
            }
        read_start = max(0, since_byte)
        with transcript.open("rb") as f:
            f.seek(read_start)
            chunk = f.read(file_size - read_start)
        return {
            "ok": True,
            "id": safe_id,
            "title": resolved_title,
            "hasTranscript": True,
            "fileSizeKB": file_size_kb,
            "nextByte": file_size,
            "olderEndByte": read_start,
            "hasOlder": read_start > 0,
            "loadMs": round((time.perf_counter() - t0) * 1000, 1),
            "steps": _parse_jsonl_chunk(chunk, drop_first_partial=False),
        }

    def _read_aligned_window(end_pos: int, window_bytes: int) -> Tuple[int, List[Dict[str, Any]]]:
        if end_pos <= 0:
            return 0, []
        max_oversized_scan = 16 * 1024 * 1024
        scan_step = 64 * 1024
        raw_start = max(0, end_pos - window_bytes)
        with transcript.open("rb") as f:
            f.seek(raw_start)
            chunk = f.read(end_pos - raw_start)
            if raw_start == 0:
                return 0, _parse_jsonl_chunk(chunk, drop_first_partial=False)

            nl_idx = chunk.find(b"\n")
            adjusted_start = raw_start + nl_idx + 1 if nl_idx != -1 else end_pos

            if nl_idx == -1 or adjusted_start >= end_pos:
                scan_limit = max(0, end_pos - max_oversized_scan)
                cursor = raw_start
                found_prev_nl: Optional[int] = None
                while cursor > scan_limit:
                    block_start = max(scan_limit, cursor - scan_step)
                    f.seek(block_start)
                    block = f.read(cursor - block_start)
                    prev_nl = block.rfind(b"\n")
                    if prev_nl != -1:
                        found_prev_nl = block_start + prev_nl + 1
                        break
                    cursor = block_start

                if found_prev_nl is not None:
                    adjusted_start = found_prev_nl
                    drop_partial = False
                elif cursor == 0:
                    adjusted_start = 0
                    drop_partial = False
                else:
                    adjusted_start = cursor
                    drop_partial = True

                f.seek(adjusted_start)
                full_chunk = f.read(end_pos - adjusted_start)
                return adjusted_start, _parse_jsonl_chunk(full_chunk, drop_first_partial=drop_partial)

            return adjusted_start, _parse_jsonl_chunk(chunk[nl_idx + 1:], drop_first_partial=False)

    if before_byte is not None:
        if before_byte <= 0:
            return {
                "ok": True,
                "id": safe_id,
                "title": resolved_title,
                "hasTranscript": True,
                "fileSizeKB": file_size_kb,
                "nextByte": file_size,
                "olderEndByte": 0,
                "hasOlder": False,
                "loadMs": round((time.perf_counter() - t0) * 1000, 1),
                "steps": [],
            }
        chunk_limit = max(128, min(limit_bytes, 2 * 1024 * 1024)) if limit_bytes is not None else OLDER_CHUNK_BYTES
        end_pos = min(before_byte, file_size)
        adjusted_start, steps = _read_aligned_window(end_pos, chunk_limit)
        return {
            "ok": True,
            "id": safe_id,
            "title": resolved_title,
            "hasTranscript": True,
            "fileSizeKB": file_size_kb,
            "nextByte": file_size,
            "olderEndByte": adjusted_start,
            "hasOlder": adjusted_start > 0,
            "loadMs": round((time.perf_counter() - t0) * 1000, 1),
            "steps": steps,
        }

    chunk_limit = max(128, min(limit_bytes, 2 * 1024 * 1024)) if limit_bytes is not None else INITIAL_TAIL_BYTES
    adjusted_start, steps = _read_aligned_window(file_size, chunk_limit)
    while not steps and adjusted_start > 0 and chunk_limit < 2 * 1024 * 1024:
        chunk_limit = min(max(chunk_limit * 4, 768 * 1024), 2 * 1024 * 1024)
        adjusted_start, steps = _read_aligned_window(file_size, chunk_limit)

    return {
        "ok": True,
        "id": safe_id,
        "title": resolved_title,
        "hasTranscript": True,
        "fileSizeKB": file_size_kb,
        "nextByte": file_size,
        "olderEndByte": adjusted_start,
        "hasOlder": adjusted_start > 0,
        "loadMs": round((time.perf_counter() - t0) * 1000, 1),
        "steps": steps,
    }


class ThreadedTCPServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True
    request_queue_size = 128


def create_http_server(host: str = "0.0.0.0", port: int = DEFAULT_PORT) -> ThreadedTCPServer:
    return ThreadedTCPServer((host, port), TunnelTCPHandler)


class TunnelTCPHandler(socketserver.BaseRequestHandler):
    http_port: int = DEFAULT_PORT

    def _resolved_http_port(self) -> int:
        srv = getattr(self, "server", None)
        addr = getattr(srv, "server_address", None)
        if isinstance(addr, tuple) and len(addr) >= 2 and isinstance(addr[1], int) and addr[1] > 0:
            return addr[1]
        return self.http_port

    def _send_json_response(self, method: str, data: Dict[str, Any], status_line: str = "200 OK") -> None:
        payload = json.dumps(data, ensure_ascii=False).encode("utf-8")
        headers = (
            f"HTTP/1.1 {status_line}\r\n"
            "Content-Type: application/json; charset=utf-8\r\n"
            f"Content-Length: {len(payload)}\r\n"
            "Cache-Control: no-store\r\n"
            "Access-Control-Allow-Origin: *\r\n"
            "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n"
            "Access-Control-Allow-Headers: Content-Type\r\n"
            "Connection: close\r\n\r\n"
        ).encode("latin-1")
        try:
            self.request.sendall(headers if method == "HEAD" else headers + payload)
        except OSError:
            pass

    def _send_cors_preflight(self) -> None:
        headers = (
            "HTTP/1.1 204 No Content\r\n"
            "Access-Control-Allow-Origin: *\r\n"
            "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n"
            "Access-Control-Allow-Headers: Content-Type\r\n"
            "Cache-Control: no-store\r\n"
            "Content-Length: 0\r\n"
            "Connection: close\r\n\r\n"
        ).encode("latin-1")
        try:
            self.request.sendall(headers)
        except OSError:
            pass

    @staticmethod
    def _parse_opt_int(qs: Dict[str, List[str]], key: str) -> Tuple[Optional[int], bool]:
        if key not in qs or not qs[key]:
            return None, True
        raw = qs[key][0].strip()
        if not raw:
            return None, True
        try:
            return int(raw), True
        except ValueError:
            return None, False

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

        if b"\r\n\r\n" not in header_buf:
            try:
                client.sendall(b"HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n")
            except OSError:
                pass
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
        if target.lower().startswith("http://"):
            without_scheme = target[7:]
            slash_pos = without_scheme.find("/")
            if slash_pos != -1:
                authority = without_scheme[:slash_pos]
                just_path = without_scheme[slash_pos:]
                target_host, target_port = _split_host_port(authority, 80)
                if (
                    is_private_or_local_host(target_host)
                    and target_port == self._resolved_http_port()
                    and just_path.startswith(
                        ("/api/ping", "/api/update", "/api/apk", "/api/conversations", "/api/conversation/", "/api/ls/")
                    )
                ):
                    local_path = just_path

        if method == "OPTIONS" and (local_path.startswith("/api/") or target.startswith("/")):
            self._send_cors_preflight()
            return

        # 0b. Direct Local LanguageServer Connect-RPC Relay (`POST /api/ls/<rpc_path>`)
        if method == "POST" and local_path.startswith("/api/ls/"):
            self._handle_local_ls_rpc(local_path[len("/api/ls/"):], header_buf)
            return

        # 0c. Create a new Antigravity conversation via the LS (`POST /api/conversation/new`)
        if method == "POST" and local_path.startswith("/api/conversation/new"):
            self._handle_conversation_new()
            return

        # 0. O(1) Direct Local Conversation Records API (`GET /api/conversations` & `GET /api/conversation/<id>`)
        if method in ("GET", "HEAD") and local_path.startswith("/api/conversations"):
            parsed_u = urllib.parse.urlparse(local_path)
            qs = urllib.parse.parse_qs(parsed_u.query)
            limit_val, ok_lim = self._parse_opt_int(qs, "limit")
            offset_val, ok_off = self._parse_opt_int(qs, "offset")
            if not ok_lim or not ok_off:
                self._send_json_response(method, {"ok": False, "error": "invalid query parameter"}, "400 Bad Request")
                return
            q_val = qs["q"][0] if "q" in qs and qs["q"] else ""
            res = list_conversations_fast(
                limit=limit_val if limit_val is not None else 50,
                offset=offset_val if offset_val is not None else 0,
                query=q_val,
            )
            self._send_json_response(method, res)
            return

        if method in ("GET", "HEAD") and local_path.startswith("/api/conversation/"):
            parsed_u = urllib.parse.urlparse(local_path)
            conv_id = urllib.parse.unquote(parsed_u.path.split("/api/conversation/", 1)[1])
            qs = urllib.parse.parse_qs(parsed_u.query)
            sb, ok_sb = self._parse_opt_int(qs, "sinceByte")
            bb, ok_bb = self._parse_opt_int(qs, "beforeByte")
            lb, ok_lb = self._parse_opt_int(qs, "limitBytes")
            if (
                not ok_sb
                or not ok_bb
                or not ok_lb
                or (sb is not None and sb < 0)
                or (bb is not None and bb < 0)
                or (lb is not None and lb <= 0)
            ):
                self._send_json_response(method, {"ok": False, "error": "invalid query parameter"}, "400 Bad Request")
                return
            res = read_conversation_window(conv_id, since_byte=sb, before_byte=bb, limit_bytes=lb)
            status_line = "200 OK" if res.get("ok") else "404 Not Found"
            self._send_json_response(method, res, status_line=status_line)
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
                    "port": self._resolved_http_port(),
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
            rem_host, rem_port = _split_host_port(target, 443)
            if not rem_host or not (1 <= rem_port <= 65535):
                try:
                    client.sendall(b"HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n")
                except OSError:
                    pass
                return
            is_private_dest = is_private_or_local_host(rem_host)

            if upstream_proxy and not is_private_dest:
                up_sock: Optional[socket.socket] = None
                up_ready = False
                try:
                    up_sock = socket.create_connection(upstream_proxy, timeout=6.0)
                    up_sock.settimeout(None)
                    configure_fast_socket(up_sock)
                    _record_bytes(len(header_buf))
                    up_sock.sendall(header_buf)
                    up_ready = True
                except OSError:
                    _close_quietly(up_sock)
                if up_ready and up_sock is not None:
                    splice_full_duplex(client, up_sock)
                    return

            rem_sock: Optional[socket.socket] = None
            established = False
            rem_ready = False
            try:
                rem_sock = socket.create_connection((rem_host, rem_port), timeout=8.0)
                rem_sock.settimeout(None)
                configure_fast_socket(rem_sock)
                header_end = header_buf.find(b"\r\n\r\n") + 4
                leftover = header_buf[header_end:]
                client.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
                established = True
                if leftover:
                    _record_bytes(len(leftover))
                    rem_sock.sendall(leftover)
                rem_ready = True
            except OSError:
                _close_quietly(rem_sock)
                if not established:
                    try:
                        client.sendall(b"HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n")
                    except OSError:
                        pass
                return
            if rem_ready and rem_sock is not None:
                splice_full_duplex(client, rem_sock)
            return

        # 4. Standard HTTP Proxy Request
        if target.lower().startswith("http://"):
            without_scheme = target[7:]
            slash_idx = without_scheme.find("/")
            authority = without_scheme if slash_idx == -1 else without_scheme[:slash_idx]
            path_part = "/" if slash_idx == -1 else without_scheme[slash_idx:]
            h, p = _split_host_port(authority, 80)
            if not h or not (1 <= p <= 65535):
                try:
                    client.sendall(b"HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n")
                except OSError:
                    pass
                return
            is_private_dest = is_private_or_local_host(h)

            if upstream_proxy and not is_private_dest:
                up_sock = None
                up_ready = False
                try:
                    up_sock = socket.create_connection(upstream_proxy, timeout=6.0)
                    up_sock.settimeout(None)
                    configure_fast_socket(up_sock)
                    _record_bytes(len(header_buf))
                    up_sock.sendall(header_buf)
                    up_ready = True
                except OSError:
                    _close_quietly(up_sock)
                if up_ready and up_sock is not None:
                    splice_full_duplex(client, up_sock)
                    return

            rem_sock = None
            rem_ready = False
            try:
                rem_sock = socket.create_connection((h, p), timeout=6.0)
                rem_sock.settimeout(None)
                configure_fast_socket(rem_sock)
                rewritten_first = f"{method} {path_part} HTTP/1.1".encode("latin-1")
                rem_sock.sendall(rewritten_first + header_buf[first_line_end:])
                rem_ready = True
            except OSError:
                _close_quietly(rem_sock)
                try:
                    client.sendall(b"HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n")
                except OSError:
                    pass
                return
            if rem_ready and rem_sock is not None:
                splice_full_duplex(client, rem_sock)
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


    @staticmethod
    def _discover_active_language_server() -> Optional[Tuple[int, str]]:
        hub_files = []
        for sub in ("antigravity", "antigravity-insiders"):
            daemon_dir = Path.home() / ".gemini" / sub / "daemon"
            if not daemon_dir.is_dir():
                continue
            try:
                hub_files.extend(daemon_dir.glob("hub_*.json"))
            except OSError:
                continue
        if not hub_files:
            return None
        hub_files.sort(key=lambda p: p.stat().st_mtime, reverse=True)
        for hub_file in hub_files[:12]:
            try:
                data = json.loads(hub_file.read_text(encoding="utf-8"))
                port = int(data.get("httpPort") or 0)
                csrf = str(data.get("csrfToken") or "")
                if port <= 0 or not csrf:
                    continue
                sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                sock.settimeout(0.25)
                try:
                    if sock.connect_ex(("127.0.0.1", port)) == 0:
                        return (port, csrf)
                finally:
                    sock.close()
            except Exception:
                continue
        return None

    def _handle_local_ls_rpc(self, rpc_path: str, header_buf: bytes) -> None:
        client = self.request
        sep_idx = header_buf.find(b"\r\n\r\n")
        raw_headers = header_buf[:sep_idx].decode("latin-1", errors="replace")
        body_prefix = header_buf[sep_idx + 4:]

        content_length = 0
        content_type = "application/proto"
        connect_ver = "1"
        for line in raw_headers.split("\r\n")[1:]:
            if ":" not in line:
                continue
            k, v = line.split(":", 1)
            kl = k.strip().lower()
            vv = v.strip()
            if kl == "content-length":
                try:
                    content_length = max(0, int(vv))
                except ValueError:
                    content_length = 0
            elif kl == "content-type" and vv:
                content_type = vv
            elif kl == "connect-protocol-version" and vv:
                connect_ver = vv

        if content_length > 16 * 1024 * 1024:
            self._send_json_response("POST", {"ok": False, "error": "payload_too_large"}, "413 Payload Too Large")
            return

        body_chunks = [body_prefix]
        received = len(body_prefix)
        while received < content_length:
            chunk = client.recv(min(65536, content_length - received))
            if not chunk:
                break
            body_chunks.append(chunk)
            received += len(chunk)
        body_bytes = b"".join(body_chunks)[:content_length] if content_length > 0 else b""

        ls_info = self._discover_active_language_server()
        if not ls_info:
            self._send_json_response("POST", {"ok": False, "error": "language_server_unavailable"}, "503 Service Unavailable")
            return
        ls_port, csrf_token = ls_info

        clean_rpc = "/" + rpc_path.lstrip("/")
        if ".." in clean_rpc:
            self._send_json_response("POST", {"ok": False, "error": "invalid_path"}, "400 Bad Request")
            return

        conn: Optional[http.client.HTTPConnection] = None
        try:
            is_stream = "connect+" in content_type.lower()
            conn = http.client.HTTPConnection("127.0.0.1", ls_port, timeout=None if is_stream else 30)
            req_headers = {
                "Content-Type": content_type,
                "Connect-Protocol-Version": connect_ver,
                "x-codeium-csrf-token": csrf_token,
            }
            conn.request("POST", clean_rpc, body=body_bytes, headers=req_headers)
            resp = conn.getresponse()
            resp_ct = resp.getheader("Content-Type") or content_type
            status_line = f"{resp.status} {resp.reason or 'OK'}"

            if not is_stream:
                resp_body = resp.read()
                hdr = (
                    f"HTTP/1.1 {status_line}\r\n"
                    f"Content-Type: {resp_ct}\r\n"
                    f"Content-Length: {len(resp_body)}\r\n"
                    "Access-Control-Allow-Origin: *\r\n"
                    "Cache-Control: no-store\r\n"
                    "Connection: close\r\n\r\n"
                ).encode("latin-1")
                client.sendall(hdr + resp_body)
            else:
                hdr = (
                    f"HTTP/1.1 {status_line}\r\n"
                    f"Content-Type: {resp_ct}\r\n"
                    "Transfer-Encoding: chunked\r\n"
                    "Access-Control-Allow-Origin: *\r\n"
                    "Cache-Control: no-store\r\n"
                    "Connection: close\r\n\r\n"
                ).encode("latin-1")
                client.sendall(hdr)
                while True:
                    chunk = resp.read1(16384) if hasattr(resp, "read1") else resp.read(16384)
                    if not chunk:
                        break
                    client.sendall(f"{len(chunk):x}\r\n".encode("ascii") + chunk + b"\r\n")
                client.sendall(b"0\r\n\r\n")
        except Exception:
            try:
                self._send_json_response("POST", {"ok": False, "error": "language_server_error"}, "502 Bad Gateway")
            except Exception:
                pass
        finally:
            if conn is not None:
                try:
                    conn.close()
                except Exception:
                    pass

    def _handle_conversation_new(self) -> None:
        """Create a fresh Antigravity conversation (cascade) and return its cascadeId."""
        ls_info = self._discover_active_language_server()
        if not ls_info:
            self._send_json_response("POST", {"ok": False, "error": "language_server_unavailable"}, "503 Service Unavailable")
            return
        ls_port, csrf_token = ls_info
        conn: Optional[http.client.HTTPConnection] = None
        try:
            conn = http.client.HTTPConnection("127.0.0.1", ls_port, timeout=30)
            payload = json.dumps({"source": "CORTEX_TRAJECTORY_SOURCE_SDK"}).encode("utf-8")
            req_headers = {
                "Content-Type": "application/json",
                "Connect-Protocol-Version": "1",
                "x-codeium-csrf-token": csrf_token,
            }
            conn.request(
                "POST",
                "/exa.language_server_pb.LanguageServerService/StartCascade",
                body=payload,
                headers=req_headers,
            )
            resp = conn.getresponse()
            raw = resp.read()
            try:
                data = json.loads(raw.decode("utf-8", errors="replace") or "{}")
            except ValueError:
                data = {}
            cascade_id = data.get("cascadeId") if isinstance(data, dict) else None
            if resp.status == 200 and cascade_id:
                self._send_json_response("POST", {"ok": True, "cascadeId": cascade_id}, "200 OK")
            else:
                detail = data if data else raw[:300].decode("utf-8", errors="replace")
                self._send_json_response(
                    "POST",
                    {"ok": False, "error": "start_cascade_failed", "status": resp.status, "detail": detail},
                    "502 Bad Gateway",
                )
        except Exception as exc:
            try:
                self._send_json_response("POST", {"ok": False, "error": "language_server_error", "detail": str(exc)}, "502 Bad Gateway")
            except Exception:
                pass
        finally:
            if conn is not None:
                try:
                    conn.close()
                except Exception:
                    pass


def start_udp_discovery_responder(
    http_port: int,
    stop_event: threading.Event,
    bind_host: str = "0.0.0.0",
    udp_port: int = DISCOVERY_UDP_PORT,
    ready_callback: Optional[Callable[[int], None]] = None,
) -> None:
    sock: Optional[socket.socket] = None
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind((bind_host, udp_port))
        sock.settimeout(0.5)
        actual_port = sock.getsockname()[1]
        if ready_callback is not None:
            ready_callback(actual_port)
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
        _close_quietly(sock)


def _is_emulator_serial(serial: str) -> bool:
    return serial.startswith("emulator-") or serial.startswith("127.0.0.1:")


def _parse_adb_devices(stdout: str) -> Set[str]:
    serials: Set[str] = set()
    for line in (stdout or "").splitlines()[1:]:
        parts = line.strip().split()
        if len(parts) >= 2 and parts[1] == "device":
            serials.add(parts[0])
    return serials


def _has_adb_reverse_rule(stdout: str, port: int) -> bool:
    return bool(re.search(rf"\btcp:{port}\s+tcp:{port}\b", stdout or ""))


def _ensure_adb_reverse(
    adb_bin: str,
    serial: str,
    port: int,
    creation_flags: int = 0,
    run_fn: Callable[..., Any] = subprocess.run,
) -> bool:
    if ":" in serial:
        return False
    rev_list = run_fn(
        [adb_bin, "-s", serial, "reverse", "--list"],
        capture_output=True,
        text=True,
        timeout=3,
        creationflags=creation_flags,
    )
    if rev_list.returncode == 0 and _has_adb_reverse_rule(rev_list.stdout or "", port):
        return True
    proc = run_fn(
        [adb_bin, "-s", serial, "reverse", f"tcp:{port}", f"tcp:{port}"],
        capture_output=True,
        text=True,
        timeout=3,
        creationflags=creation_flags,
    )
    return proc.returncode == 0



class AdbSyncState:
    def __init__(self) -> None:
        self.last_reverse_verified_at: Dict[str, float] = {}
        self.promoted_usb_serials: Set[str] = set()
        self.known_wifi_adb_targets: Set[str] = set()
        self.pushed_version_by_serial: Dict[str, int] = {}
        self.last_online_serials: Set[str] = set()


def run_adb_sync_step(
    adb_bin: str,
    port: int,
    state: AdbSyncState,
    run_fn: Callable[..., Any] = subprocess.run,
    creation_flags: int = 0,
    reverify_interval_sec: float = 6.0,
    now_fn: Callable[[], float] = time.monotonic,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> None:
    for wifi_target in list(state.known_wifi_adb_targets):
        if wifi_target in state.last_online_serials:
            continue
        try:
            run_fn(
                [adb_bin, "connect", wifi_target],
                capture_output=True,
                timeout=2,
                creationflags=creation_flags,
            )
        except (subprocess.SubprocessError, OSError):
            continue

    try:
        proc = run_fn(
            [adb_bin, "devices"],
            capture_output=True,
            text=True,
            timeout=3,
            creationflags=creation_flags,
        )
    except (subprocess.SubprocessError, OSError):
        return

    current_serials = _parse_adb_devices(proc.stdout or "")
    state.last_online_serials = set(current_serials)

    for stale_serial in list(state.last_reverse_verified_at.keys()):
        if stale_serial not in current_serials:
            del state.last_reverse_verified_at[stale_serial]

    for serial in sorted(current_serials):
        now = now_fn()
        last_ok = state.last_reverse_verified_at.get(serial)
        if last_ok is None or (now - last_ok) >= reverify_interval_sec:
            try:
                if _ensure_adb_reverse(adb_bin, serial, port, creation_flags=creation_flags, run_fn=run_fn):
                    state.last_reverse_verified_at[serial] = now
            except (subprocess.SubprocessError, OSError):
                continue

    for serial in sorted(current_serials):
        if _is_emulator_serial(serial) or ":" in serial or serial in state.promoted_usb_serials:
            continue
        try:
            ip_proc = run_fn(
                [adb_bin, "-s", serial, "shell", "ip -4 addr show wlan0"],
                capture_output=True,
                text=True,
                timeout=3,
                creationflags=creation_flags,
            )
            m = re.search(r"inet\s+(\d+\.\d+\.\d+\.\d+)/", ip_proc.stdout or "")
            if m:
                phone_ip = m.group(1)
                run_fn(
                    [adb_bin, "-s", serial, "tcpip", "5555"],
                    capture_output=True,
                    timeout=4,
                    creationflags=creation_flags,
                )
                sleep_fn(1.2)
                wifi_target = f"{phone_ip}:5555"
                state.known_wifi_adb_targets.add(wifi_target)
                run_fn(
                    [adb_bin, "connect", wifi_target],
                    capture_output=True,
                    timeout=4,
                    creationflags=creation_flags,
                )
            state.promoted_usb_serials.add(serial)
        except (subprocess.SubprocessError, OSError):
            continue

    apk_meta = get_local_apk_metadata()
    local_ver = int(apk_meta.get("versionCode") or 0)
    apk_path = apk_meta.get("apkPath") or ""
    if local_ver > 0 and os.path.isfile(apk_path):
        for serial in sorted(current_serials):
            if _is_emulator_serial(serial) or state.pushed_version_by_serial.get(serial) == local_ver:
                continue
            try:
                ver_proc = run_fn(
                    [adb_bin, "-s", serial, "shell", f"dumpsys package {APP_PACKAGE_ID}"],
                    capture_output=True,
                    text=True,
                    timeout=4,
                    creationflags=creation_flags,
                )
                vm = re.search(r"versionCode=(\d+)", ver_proc.stdout or "")
                installed_ver = int(vm.group(1)) if vm else 0
                if installed_ver < local_ver:
                    ins_proc = run_fn(
                        [adb_bin, "-s", serial, "install", "-r", apk_path],
                        capture_output=True,
                        text=True,
                        timeout=60,
                        creationflags=creation_flags,
                    )
                    if ins_proc.returncode == 0 and "Success" in (ins_proc.stdout or ""):
                        run_fn(
                            [adb_bin, "-s", serial, "shell", f"dumpsys deviceidle whitelist +{APP_PACKAGE_ID}"],
                            capture_output=True,
                            timeout=4,
                            creationflags=creation_flags,
                        )
                        state.pushed_version_by_serial[serial] = local_ver
                else:
                    state.pushed_version_by_serial[serial] = local_ver
            except (subprocess.SubprocessError, OSError):
                continue


def start_adb_sync_and_auto_ota_watcher(port: int, stop_event: threading.Event) -> None:
    adb_bin = shutil.which("adb") or shutil.which("adb.exe")
    if not adb_bin and os.path.isfile(r"D:\AndroidSdk\platform-tools\adb.exe"):
        adb_bin = r"D:\AndroidSdk\platform-tools\adb.exe"
    if not adb_bin:
        return

    creation_flags = subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0
    state = AdbSyncState()

    while not stop_event.is_set():
        try:
            run_adb_sync_step(
                adb_bin=adb_bin,
                port=port,
                state=state,
                creation_flags=creation_flags,
                reverify_interval_sec=6.0,
            )
        except Exception:
            pass
        stop_event.wait(3.0)


def main() -> None:
    parser = argparse.ArgumentParser(description="Antigravity PC Seamless Tunnel & Auto-OTA v2.0.0")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    args = parser.parse_args()

    TunnelTCPHandler.http_port = args.port

    stop_event = threading.Event()
    threading.Thread(target=start_adb_sync_and_auto_ota_watcher, args=(args.port, stop_event), daemon=True).start()
    threading.Thread(target=start_udp_discovery_responder, args=(args.port, stop_event), daemon=True).start()

    server = create_http_server(args.host, args.port)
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
