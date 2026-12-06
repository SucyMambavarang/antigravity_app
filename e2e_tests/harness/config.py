# -*- coding: utf-8 -*-
"""Mode resolution, decorators, toolchain discovery, and proxy-bypass HTTP helpers."""

import functools
import http.client
import json
import os
import shutil
import socket
import sys
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple

sys.dont_write_bytecode = True

REPO_ROOT = Path(__file__).resolve().parent.parent.parent
APP_PACKAGE_ID = "com.google.antigravity.mobile"
KOTLIN_SRC_ROOT = REPO_ROOT / "app" / "src" / "main" / "kotlin" / "com" / "example" / "antigravity"
KOTLIN_TEST_ROOT = REPO_ROOT / "app" / "src" / "test" / "kotlin" / "com" / "example" / "antigravity"
MANIFEST_PATH = REPO_ROOT / "app" / "src" / "main" / "AndroidManifest.xml"
FILE_PATHS_XML = REPO_ROOT / "app" / "src" / "main" / "res" / "xml" / "file_paths.xml"
BUILD_GRADLE_PATH = REPO_ROOT / "app" / "build.gradle.kts"
PUBLISH_SCRIPT_PATH = REPO_ROOT / "publish_update.ps1"
APK_PATH = REPO_ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
APK_METADATA_PATH = REPO_ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "output-metadata.json"
BRIDGE_SCRIPT_PATH = REPO_ROOT / "pc_bridge" / "antigravity_local_bridge.py"
GRADLEW_PATH = REPO_ROOT / "gradlew.bat"
GRADLE_HOME = Path(r"D:\.gradle")

EXPECTED_KEYSTORE_SHA256 = (
    "1D:F9:9B:D5:4A:90:59:94:90:03:A1:8B:2A:8D:A7:E5:"
    "18:B2:CF:87:F7:8D:C3:1D:7C:D5:C8:78:17:9A:F9:57"
)
EXPECTED_KEYSTORE_SHA256_HEX = EXPECTED_KEYSTORE_SHA256.replace(":", "").lower()

def _detect_live_bridge_lan_host() -> str:
    env_host = os.environ.get("AGY_BRIDGE_LAN_HOST", "").strip()
    if env_host:
        return env_host
    try:
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        with opener.open("http://127.0.0.1:8765/api/ping", timeout=0.6) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            for ip in data.get("ips") or []:
                if isinstance(ip, str) and ip.startswith("192.168.") and not ip.startswith("192.168.200."):
                    return ip
    except Exception:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip.startswith("192.168.") and not ip.startswith("192.168.200."):
                return ip
    except Exception:
        pass
    return "192.168.8.101"


LIVE_BRIDGE_LAN_HOST = _detect_live_bridge_lan_host()
LIVE_BRIDGE_LOCAL_HOST = "127.0.0.1"
LIVE_BRIDGE_PORT = 8765
LIVE_UDP_PORT = 8766
LIVE_DEVICE_IP = "192.168.8.100"

MODE_OFFLINE = "offline-harness"
MODE_LIVE = "live-device"


def get_e2e_mode() -> str:
    env_mode = os.environ.get("AGY_E2E_MODE", "").strip().lower()
    if env_mode == MODE_LIVE or os.environ.get("AGY_E2E_LIVE", "").strip() == "1":
        return MODE_LIVE
    return MODE_OFFLINE


def is_live_mode() -> bool:
    return get_e2e_mode() == MODE_LIVE


def with_gradle_enabled() -> bool:
    return os.environ.get("AGY_E2E_WITH_GRADLE", "").strip() == "1"


def e2e_tier(tier: int, spec_id: str = "") -> Callable[[Any], Any]:
    """Attach tier and spec_id metadata to a TestCase class or test method."""

    def decorator(obj: Any) -> Any:
        setattr(obj, "_e2e_tier", int(tier))
        if spec_id:
            setattr(obj, "_spec_id", spec_id)
        return obj

    return decorator


def live_only(reason: str = "Requires --mode live-device and connected physical Android device") -> Callable[[Any], Any]:
    """Mark a test as live-device-only; skips cleanly in offline-harness mode."""

    def decorator(fn: Callable[..., Any]) -> Callable[..., Any]:
        @functools.wraps(fn)
        def wrapper(*args: Any, **kwargs: Any) -> Any:
            if not is_live_mode():
                raise unittest.SkipTest(reason)
            return fn(*args, **kwargs)

        setattr(wrapper, "_live_only", True)
        if hasattr(fn, "_e2e_tier"):
            setattr(wrapper, "_e2e_tier", getattr(fn, "_e2e_tier"))
        if hasattr(fn, "_spec_id"):
            setattr(wrapper, "_spec_id", getattr(fn, "_spec_id"))
        return wrapper

    return decorator


def allocate_free_port(host: str = "127.0.0.1") -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind((host, 0))
        return int(s.getsockname()[1])


def allocate_free_udp_port(host: str = "127.0.0.1") -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind((host, 0))
        return int(s.getsockname()[1])


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req: Any, fp: Any, code: int, msg: str, headers: Any, newurl: str) -> Any:
        return None


def http_request(
    url: str,
    method: str = "GET",
    headers: Optional[Dict[str, str]] = None,
    data: Optional[bytes] = None,
    timeout: float = 5.0,
    follow_redirects: bool = True,
) -> Tuple[int, Dict[str, str], bytes]:
    """HTTP request that ALWAYS bypasses host/Windows proxy settings."""
    handlers: List[Any] = [urllib.request.ProxyHandler({})]
    if not follow_redirects:
        handlers.append(_NoRedirectHandler())
    opener = urllib.request.build_opener(*handlers)
    req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        with opener.open(req, timeout=timeout) as resp:
            resp_headers = {k.lower(): v for k, v in resp.headers.items()}
            body = b"" if method == "HEAD" else resp.read()
            return int(resp.status), resp_headers, body
    except urllib.error.HTTPError as exc:
        resp_headers = {k.lower(): v for k, v in exc.headers.items()} if exc.headers else {}
        body = b"" if method == "HEAD" else exc.read()
        return int(exc.code), resp_headers, body


def http_get_json(url: str, timeout: float = 5.0) -> Tuple[int, Dict[str, str], Any]:
    status, headers, body = http_request(url, method="GET", timeout=timeout)
    parsed = json.loads(body.decode("utf-8")) if body else None
    return status, headers, parsed


def raw_http_request(
    host: str,
    port: int,
    method: str,
    path: str,
    headers: Optional[Dict[str, str]] = None,
    timeout: float = 5.0,
) -> Tuple[int, Dict[str, str], bytes]:
    conn = http.client.HTTPConnection(host, port, timeout=timeout)
    try:
        conn.request(method, path, headers=headers or {})
        resp = conn.getresponse()
        resp_headers = {k.lower(): v for k, v in resp.getheaders()}
        body = b"" if method == "HEAD" else resp.read()
        return int(resp.status), resp_headers, body
    finally:
        conn.close()


def _find_build_tool(filename: str) -> Optional[Path]:
    sdk_bt = Path(r"D:\AndroidSdk\build-tools")
    if sdk_bt.is_dir():
        versions = sorted([p for p in sdk_bt.iterdir() if p.is_dir()], key=lambda p: p.name, reverse=True)
        for vdir in versions:
            candidate = vdir / filename
            if candidate.is_file():
                return candidate
    found = shutil.which(filename)
    return Path(found) if found else None


def find_adb() -> Optional[Path]:
    explicit = Path(r"D:\AndroidSdk\platform-tools\adb.exe")
    if explicit.is_file():
        return explicit
    found = shutil.which("adb") or shutil.which("adb.exe")
    return Path(found) if found else None


def find_aapt2() -> Optional[Path]:
    return _find_build_tool("aapt2.exe")


def find_apksigner() -> Optional[Path]:
    return _find_build_tool("apksigner.bat")


def find_keytool() -> Optional[Path]:
    found = shutil.which("keytool") or shutil.which("keytool.exe")
    if found:
        return Path(found)
    for candidate in (
        Path(r"C:\Program Files\Java\jdk-17\bin\keytool.exe"),
        Path(r"C:\Program Files\Eclipse Adoptium\jdk-17\bin\keytool.exe"),
    ):
        if candidate.is_file():
            return candidate
    return None


def find_debug_keystore() -> Optional[Path]:
    candidates = [
        Path.home() / ".android" / "debug.keystore",
        Path(r"C:\Users\张生\.android\debug.keystore"),
    ]
    for p in candidates:
        if p.is_file():
            return p
    return None
