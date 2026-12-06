# -*- coding: utf-8 -*-
"""Windows-safe isolated subprocess launcher for real pc_bridge/antigravity_local_bridge.py."""

import os
import subprocess
import sys
import tempfile
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

sys.dont_write_bytecode = True

from e2e_tests.harness.config import (
    BRIDGE_SCRIPT_PATH,
    allocate_free_port,
    allocate_free_udp_port,
    http_get_json,
)
from e2e_tests.harness.fixtures import SandboxedHomeFixture

_HELP_CACHE: Dict[str, str] = {}


def inspect_bridge_cli_capabilities(script_path: Path = BRIDGE_SCRIPT_PATH) -> Tuple[bool, bool]:
    key = str(script_path)
    if key not in _HELP_CACHE:
        proc = subprocess.run(
            [sys.executable, "-B", str(script_path), "--help"],
            capture_output=True,
            text=True,
            timeout=5,
        )
        _HELP_CACHE[key] = (proc.stdout or "") + "\n" + (proc.stderr or "")
    help_text = _HELP_CACHE[key]
    return ("--udp-port" in help_text, "--no-adb-watcher" in help_text)


class BridgeProcessFixture:
    """Launches real antigravity_local_bridge.py on ephemeral loopback ports with isolated USERPROFILE."""

    def __init__(
        self,
        home_fixture: SandboxedHomeFixture,
        upstream_proxy_port: Optional[int] = None,
        script_path: Optional[Path] = None,
        enable_adb_watcher: bool = False,
        prepend_bin_path: bool = False,
        udp_port: Optional[int] = None,
    ) -> None:
        self.home_fixture = home_fixture
        self.upstream_proxy_port = upstream_proxy_port
        self.script_path = script_path or BRIDGE_SCRIPT_PATH
        self.enable_adb_watcher = enable_adb_watcher
        self.prepend_bin_path = prepend_bin_path
        self.port: int = 0
        self.udp_port: int = udp_port or 0
        self.supports_udp_flag: bool = False
        self.supports_no_adb_flag: bool = False
        self._log_tmp = tempfile.TemporaryDirectory(prefix="agy_e2e_blog_")
        self.log_path = Path(self._log_tmp.name) / "bridge.log"
        self._log_fh: Optional[Any] = None
        self.proc: Optional[subprocess.Popen] = None

    @property
    def base_url(self) -> str:
        return f"http://127.0.0.1:{self.port}"

    def start(self, ready_timeout: float = 7.0) -> "BridgeProcessFixture":
        self.port = allocate_free_port("127.0.0.1")
        self.supports_udp_flag, self.supports_no_adb_flag = inspect_bridge_cli_capabilities(self.script_path)
        if self.udp_port == 0:
            self.udp_port = allocate_free_udp_port("127.0.0.1")

        cmd: List[str] = [
            sys.executable,
            "-B",
            str(self.script_path),
            "--host",
            "127.0.0.1",
            "--port",
            str(self.port),
        ]
        if self.supports_udp_flag:
            cmd.extend(["--udp-port", str(self.udp_port)])
        if self.supports_no_adb_flag and not self.enable_adb_watcher:
            cmd.append("--no-adb-watcher")

        effective_prepend_bin = self.prepend_bin_path
        if not self.enable_adb_watcher and not self.prepend_bin_path:
            noop_adb = self.home_fixture.bin_dir / "adb.bat"
            if not noop_adb.exists():
                noop_adb.write_text(
                    '@echo off\r\nif "%1"=="devices" echo List of devices attached\r\nexit /b 0\r\n',
                    encoding="ascii",
                )
            effective_prepend_bin = True

        env = self.home_fixture.env_vars(prepend_bin_path=effective_prepend_bin)
        env["AGY_UDP_PORT"] = str(self.udp_port)
        if not self.enable_adb_watcher:
            env["AGY_DISABLE_ADB_WATCHER"] = "1"
        else:
            env.pop("AGY_DISABLE_ADB_WATCHER", None)

        if self.upstream_proxy_port is not None:
            env["AGY_UPSTREAM_PROXY"] = f"127.0.0.1:{self.upstream_proxy_port}"
        else:
            env.pop("AGY_UPSTREAM_PROXY", None)

        self._log_fh = self.log_path.open("wb")
        creation_flags = subprocess.CREATE_NEW_PROCESS_GROUP if os.name == "nt" else 0
        self.proc = subprocess.Popen(
            cmd,
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=self._log_fh,
            stderr=subprocess.STDOUT,
            creationflags=creation_flags,
        )

        deadline = time.monotonic() + ready_timeout
        last_err: Optional[str] = None
        while time.monotonic() < deadline:
            if self.proc.poll() is not None:
                log_tail = self.read_log()
                raise RuntimeError(
                    f"Bridge exited prematurely with code {self.proc.returncode}:\n{log_tail}"
                )
            try:
                status, _, payload = http_get_json(f"{self.base_url}/api/ping", timeout=1.0)
                if status == 200 and isinstance(payload, dict) and payload.get("ok") is True:
                    return self
            except Exception as exc:
                last_err = str(exc)
            time.sleep(0.1)

        log_tail = self.read_log()
        self.stop()
        raise TimeoutError(
            f"Bridge on port {self.port} did not become ready within {ready_timeout}s ({last_err}):\n{log_tail}"
        )

    def read_log(self) -> str:
        if self.log_path.is_file():
            return self.log_path.read_text(encoding="utf-8", errors="replace")
        return ""

    def is_running(self) -> bool:
        return self.proc is not None and self.proc.poll() is None

    def kill_abruptly(self) -> None:
        if self.proc is None:
            return
        if self.proc.poll() is None:
            if os.name == "nt":
                subprocess.run(
                    ["taskkill", "/F", "/T", "/PID", str(self.proc.pid)],
                    capture_output=True,
                    creationflags=subprocess.CREATE_NO_WINDOW,
                )
            else:
                self.proc.kill()
            try:
                self.proc.wait(timeout=3.0)
            except subprocess.TimeoutExpired:
                pass

    def stop(self) -> None:
        try:
            if self.proc is not None and self.proc.poll() is None:
                if os.name == "nt":
                    self.kill_abruptly()
                else:
                    self.proc.terminate()
                    try:
                        self.proc.wait(timeout=3.0)
                    except subprocess.TimeoutExpired:
                        self.kill_abruptly()
        finally:
            if self._log_fh is not None:
                try:
                    self._log_fh.close()
                except Exception:
                    pass
                self._log_fh = None
            try:
                self._log_tmp.cleanup()
            except Exception:
                pass

    def __enter__(self) -> "BridgeProcessFixture":
        return self.start()

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.stop()
