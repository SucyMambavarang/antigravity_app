# -*- coding: utf-8 -*-
"""Physical ADB discovery (strictly excluding 127.0.0.1:* & emulator-*) and device probes."""

import re
import subprocess
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional

sys.dont_write_bytecode = True

from e2e_tests.harness.config import APP_PACKAGE_ID, find_adb


def is_emulator_serial(serial: str) -> bool:
    return serial.startswith("127.0.0.1:") or serial.startswith("emulator-")


def parse_adb_devices_output(stdout_text: str) -> List[Dict[str, str]]:
    devices: List[Dict[str, str]] = []
    lines = (stdout_text or "").splitlines()
    for line in lines[1:]:
        stripped = line.strip()
        if not stripped:
            continue
        parts = stripped.split()
        if len(parts) < 2:
            continue
        serial = parts[0]
        state = parts[1]
        extras = " ".join(parts[2:])
        devices.append({
            "serial": serial,
            "state": state,
            "extras": extras,
            "is_emulator": "1" if is_emulator_serial(serial) else "0",
        })
    return devices


def filter_physical_devices(devices: List[Dict[str, str]]) -> List[Dict[str, str]]:
    return [
        d for d in devices
        if d.get("state") == "device" and not is_emulator_serial(d.get("serial", ""))
    ]


def _run_adb(args: List[str], adb_path: Optional[Path] = None, timeout: float = 8.0) -> subprocess.CompletedProcess:
    adb = adb_path or find_adb()
    if adb is None:
        raise FileNotFoundError("adb.exe not found")
    creation_flags = subprocess.CREATE_NO_WINDOW if sys.platform == "win32" else 0
    return subprocess.run(
        [str(adb)] + args,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
        creationflags=creation_flags,
    )


def list_adb_devices(adb_path: Optional[Path] = None) -> List[Dict[str, str]]:
    proc = _run_adb(["devices", "-l"], adb_path=adb_path, timeout=5.0)
    return parse_adb_devices_output(proc.stdout or "")


def get_physical_devices(adb_path: Optional[Path] = None) -> List[Dict[str, str]]:
    return filter_physical_devices(list_adb_devices(adb_path=adb_path))


def list_adb_reverse(serial: str, adb_path: Optional[Path] = None) -> List[str]:
    proc = _run_adb(["-s", serial, "reverse", "--list"], adb_path=adb_path, timeout=5.0)
    return [line.strip() for line in (proc.stdout or "").splitlines() if line.strip()]


def dumpsys_package(serial: str, package_id: str = APP_PACKAGE_ID, adb_path: Optional[Path] = None) -> Dict[str, Any]:
    proc = _run_adb(["-s", serial, "shell", f"dumpsys package {package_id}"], adb_path=adb_path, timeout=8.0)
    out = proc.stdout or ""
    vc_m = re.search(r"versionCode=(\d+)", out)
    vn_m = re.search(r"versionName=([^\s]+)", out)
    installed = ("Package [" + package_id + "]") in out or bool(vc_m)
    return {
        "installed": installed,
        "versionCode": int(vc_m.group(1)) if vc_m else 0,
        "versionName": vn_m.group(1) if vn_m else "",
        "raw": out,
    }


def dump_ui_xml(serial: str, adb_path: Optional[Path] = None) -> str:
    proc = _run_adb(["-s", serial, "exec-out", "uiautomator", "dump", "/dev/tty"], adb_path=adb_path, timeout=12.0)
    out = proc.stdout or ""
    if "<?xml" in out or "<hierarchy" in out:
        return out
    _run_adb(["-s", serial, "shell", "uiautomator dump /sdcard/agy_e2e_dump.xml"], adb_path=adb_path, timeout=12.0)
    cat_proc = _run_adb(["-s", serial, "shell", "cat /sdcard/agy_e2e_dump.xml"], adb_path=adb_path, timeout=6.0)
    _run_adb(["-s", serial, "shell", "rm -f /sdcard/agy_e2e_dump.xml"], adb_path=adb_path, timeout=4.0)
    return cat_proc.stdout or ""


def read_logcat(serial: str, lines: int = 400, adb_path: Optional[Path] = None) -> str:
    proc = _run_adb(["-s", serial, "logcat", "-d", "-t", str(lines)], adb_path=adb_path, timeout=8.0)
    return proc.stdout or ""


def check_webview_data_presence(
    serial: str, package_id: str = APP_PACKAGE_ID, adb_path: Optional[Path] = None
) -> Dict[str, Any]:
    proc = _run_adb(
        ["-s", serial, "shell", f"run-as {package_id} ls -la app_webview/Default shared_prefs"],
        adb_path=adb_path,
        timeout=6.0,
    )
    stdout_text = proc.stdout or ""
    stderr_text = proc.stderr or ""
    raw = stdout_text + ("\n" + stderr_text if stderr_text else "")
    error_markers = ("No such file", "Permission denied", "not debuggable", "is unknown")
    valid_lines = [
        line for line in stdout_text.splitlines()
        if line.strip() and not any(marker in line for marker in error_markers)
    ]
    valid_stdout = "\n".join(valid_lines)
    ok = proc.returncode == 0
    return {
        "returncode": proc.returncode,
        "hasCookies": ok and ("Cookies" in valid_stdout),
        "hasPrefs": ok and ("antigravity_prefs.xml" in valid_stdout or "shared_prefs" in valid_stdout),
        "raw": raw,
    }
