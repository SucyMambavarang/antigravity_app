# -*- coding: utf-8 -*-
"""Tier 3: Cross-Feature Pairwise Interaction Matrix (8 tests)."""

import concurrent.futures
import json
import socket
import sys
import time
import unittest
from pathlib import Path

sys.dont_write_bytecode = True
_REPO_ROOT = str(Path(__file__).resolve().parent.parent)
if _REPO_ROOT not in sys.path:
    sys.path.insert(0, _REPO_ROOT)

from e2e_tests.harness import android_artifacts
from e2e_tests.harness.bridge_process import BridgeProcessFixture
from e2e_tests.harness.config import (
    APK_PATH,
    EXPECTED_KEYSTORE_SHA256_HEX,
    KOTLIN_SRC_ROOT,
    e2e_tier,
    http_get_json,
    http_request,
    with_gradle_enabled,
)
from e2e_tests.harness.fixtures import SandboxedHomeFixture
from e2e_tests.harness.mock_upstream import (
    LocalTcpEchoAndIdleServer,
    MockCloudServer,
    MockUpstreamHttpProxy,
)


class TestTier3Pairwise(unittest.TestCase):
    """8 Tier 3 Cross-Feature Pairwise Interaction Tests (T3-01..08)."""

    @e2e_tier(3, "T3-01")
    def test_t3_01_link_switch_preserves_u_n_lock(self) -> None:
        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt")
        badge_src = android_artifacts.read_kotlin_file("LinkStatusBadgeView.kt")
        mux_src = android_artifacts.read_kotlin_file("LocalChannelMultiplexer.kt") or ""
        main_src = android_artifacts.read_kotlin_file("MainActivity.kt") or ""

        self.assertIsNotNone(guard_src, "AccountSessionGuard.kt required for R3")
        self.assertIsNotNone(badge_src, "LinkStatusBadgeView.kt required for R2")
        assert guard_src is not None
        self.assertIn("agy.oauth.last_session_index", guard_src)
        self.assertIn("linkStateFlow", mux_src)
        self.assertIn("LinkStatusBadgeView", main_src)
        self.assertIn("AccountSessionGuard", main_src)
        if with_gradle_enabled():
            res = android_artifacts.run_gradle_unit_tests_once()
            self.assertEqual(res["returncode"], 0, res["stderr"] or res["stdout"])

    @e2e_tier(3, "T3-02")
    def test_t3_02_local_history_then_bridge_kill_mid_load_fallback(self) -> None:
        with SandboxedHomeFixture() as home:
            ids = home.seed_standard_conversations()
            with MockCloudServer(slow_delay_sec=0.1) as cloud:
                with BridgeProcessFixture(home) as bridge:
                    # 1) Conversations list loads fast from local bridge
                    t0 = time.monotonic()
                    st, _, listing = http_get_json(f"{bridge.base_url}/api/conversations")
                    self.assertEqual(st, 200)
                    self.assertLess((time.monotonic() - t0) * 1000.0, 500.0)
                    self.assertTrue(listing.get("ok"))

                    # 2) Kill bridge abruptly right before opening detail
                    dead_detail_url = f"{bridge.base_url}/api/conversation/{ids['normal_id']}"
                    bridge.kill_abruptly()
                    self.assertFalse(bridge.is_running())

                    with self.assertRaises(Exception):
                        http_get_json(dead_detail_url, timeout=1.5)

                    # 3) Cloud remains reachable & Android accelerator contract defines 503 fallback
                    st_c, _, cloud_data = http_get_json(f"http://127.0.0.1:{cloud.port}/fast/tasks")
                    self.assertEqual(st_c, 200)
                    self.assertTrue(cloud_data.get("ok"))

        accel_src = android_artifacts.read_kotlin_file("TransparentHistoryAccelerator.kt")
        self.assertIsNotNone(accel_src, "TransparentHistoryAccelerator.kt must exist for 503 fallback")
        assert accel_src is not None
        mux_src = android_artifacts.read_kotlin_file("LocalChannelMultiplexer.kt") or ""
        combined_fallback = accel_src + "\n" + mux_src
        self.assertIn("503", combined_fallback)
        self.assertRegex(
            combined_fallback,
            r'(?:"fallback"\s*:\s*"cloud"|\\"fallback\\"\s*:\s*\\"cloud\\"|'
            r'put\(\s*"fallback"\s*,\s*"cloud"\s*\)|'
            r'Pair\(\s*"fallback"\s*,\s*"cloud"\s*\)|'
            r'"fallback"\s+to\s+"cloud")',
        )

    @e2e_tier(3, "T3-03")
    def test_t3_03_vpn_active_wireless_bypass_and_local_accel(self) -> None:
        mux_src = android_artifacts.read_kotlin_file("LocalChannelMultiplexer.kt") or ""
        disc_src = android_artifacts.read_kotlin_file("LocalDiscoveryManager.kt") or ""
        accel_src = android_artifacts.read_kotlin_file("TransparentHistoryAccelerator.kt") or ""
        badge_src = android_artifacts.read_kotlin_file("LinkStatusBadgeView.kt") or ""

        self.assertIn("NET_CAPABILITY_NOT_VPN", disc_src + "\n" + mux_src)
        self.assertTrue("bindSocket" in mux_src or "socketFactory" in mux_src)
        self.assertIn("openBridgeHttpConnection", mux_src)
        self.assertIn("openBridgeHttpConnection", accel_src)
        self.assertIn("WIRELESS", badge_src)
        if with_gradle_enabled():
            res = android_artifacts.run_gradle_unit_tests_once()
            self.assertEqual(res["returncode"], 0, res["stderr"] or res["stdout"])

    @e2e_tier(3, "T3-04")
    def test_t3_04_accelerated_history_with_subaccount_u_n_spa(self) -> None:
        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt") or ""
        accel_src = android_artifacts.read_kotlin_file("TransparentHistoryAccelerator.kt") or ""

        self.assertIn("pushState", guard_src)
        self.assertIn("replaceState", guard_src)
        self.assertTrue(
            "/__agy_local/" in accel_src or ("LOCAL_VIRTUAL_PREFIX" in accel_src and "/__agy_local/" in guard_src),
            "TransparentHistoryAccelerator.kt must route /__agy_local/ or AccountSessionGuard.LOCAL_VIRTUAL_PREFIX",
        )
        self.assertNotIn("/u/$index/", guard_src)

        with MockCloudServer() as cloud:
            st_ok, _, body = http_request(f"http://127.0.0.1:{cloud.port}/u/1", follow_redirects=False)
            self.assertEqual(st_ok, 200)
            self.assertIn(b"/u/1", body)
        if with_gradle_enabled():
            res = android_artifacts.run_gradle_unit_tests_once()
            self.assertEqual(res["returncode"], 0, res["stderr"] or res["stdout"])

    @e2e_tier(3, "T3-05")
    def test_t3_05_idle_sse_stream_with_concurrent_private_cidr_bypass(self) -> None:
        with SandboxedHomeFixture() as home:
            with MockCloudServer(sse_idle_sec=6.8) as cloud:
                with LocalTcpEchoAndIdleServer(idle_sec=0.0) as echo_srv:
                    with MockUpstreamHttpProxy(
                        connect_alias_host=("sse.cloud.test", ("127.0.0.1", cloud.port))
                    ) as up_proxy:
                        with BridgeProcessFixture(home, upstream_proxy_port=up_proxy.port) as bridge:
                            def run_idle_sse() -> bytes:
                                with socket.create_connection(("127.0.0.1", bridge.port), timeout=15.0) as s:
                                    s.settimeout(15.0)
                                    s.sendall(b"CONNECT sse.cloud.test:443 HTTP/1.1\r\nHost: sse.cloud.test:443\r\n\r\n")
                                    hdr = b""
                                    while b"\r\n\r\n" not in hdr:
                                        hdr += s.recv(1024)
                                    s.sendall(b"GET /sse/idle HTTP/1.1\r\nHost: sse.cloud.test\r\nConnection: close\r\n\r\n")
                                    chunks = []
                                    while True:
                                        c = s.recv(4096)
                                        if not c:
                                            break
                                        chunks.append(c)
                                    return b"".join(chunks)

                            with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                                sse_fut = pool.submit(run_idle_sse)
                                time.sleep(1.5)
                                before_cnt, _ = up_proxy.snapshot_counts()
                                # Concurrent private CIDR probes during active idle SSE stream
                                with socket.create_connection(("127.0.0.1", bridge.port), timeout=4.0) as ps:
                                    ps.sendall(
                                        f"CONNECT 127.0.0.1:{echo_srv.port} HTTP/1.1\r\nHost: 127.0.0.1:{echo_srv.port}\r\n\r\n".encode("latin-1")
                                    )
                                    self.assertIn(b"200 Connection Established", ps.recv(1024))
                                try:
                                    with socket.create_connection(("127.0.0.1", bridge.port), timeout=1.5) as ps2:
                                        ps2.settimeout(1.5)
                                        ps2.sendall(b"CONNECT 172.16.10.5:443 HTTP/1.1\r\nHost: 172.16.10.5:443\r\n\r\n")
                                        ps2.recv(1024)
                                except OSError:
                                    pass
                                after_cnt, _ = up_proxy.snapshot_counts()
                                self.assertEqual(after_cnt, before_cnt, "Private CIDR probes leaked to upstream proxy!")

                                sse_raw = sse_fut.result(timeout=15.0)
                                self.assertIn(b"event: done", sse_raw)
                                self.assertIn(b'"survived"', sse_raw)

    @e2e_tier(3, "T3-06")
    def test_t3_06_ota_upgrade_preserves_cookies_and_u_n_lock(self) -> None:
        ps1 = android_artifacts.inspect_publish_update_ps1()
        self.assertTrue(ps1["usesInstallReplace"])
        self.assertFalse(ps1["usesUninstall"])

        verified, apk_sha, _ = android_artifacts.verify_apk_signing(APK_PATH)
        self.assertTrue(verified)
        self.assertEqual(apk_sha, EXPECTED_KEYSTORE_SHA256_HEX)

        main_src = android_artifacts.read_kotlin_file("MainActivity.kt") or ""
        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt") or ""
        self.assertIn("CookieManager", main_src)
        self.assertIn("splashOverlay?.animate()?.cancel()", main_src)
        self.assertIn("if (isFinishing || isDestroyed) return", main_src)
        self.assertIn("sanitizeRestoredUrl", guard_src)

    @e2e_tier(3, "T3-07")
    def test_t3_07_no_local_records_dialog_with_coexisting_ota(self) -> None:
        self.assertFalse((KOTLIN_SRC_ROOT / "LocalRecordsDialog.kt").exists())
        with SandboxedHomeFixture() as home:
            home.seed_standard_conversations()
            with BridgeProcessFixture(home) as bridge:
                with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
                    f_conv = pool.submit(http_get_json, f"{bridge.base_url}/api/conversations", 5.0)
                    f_upd = pool.submit(http_get_json, f"{bridge.base_url}/api/update", 5.0)
                    f_apk = pool.submit(http_request, f"{bridge.base_url}/api/apk", "HEAD", None, None, 5.0)
                    st1, _, conv = f_conv.result()
                    st2, _, upd = f_upd.result()
                    st3, _, _ = f_apk.result()
                    self.assertEqual(st1, 200)
                    self.assertTrue(conv.get("ok"))
                    self.assertEqual(st2, 200)
                    self.assertTrue(upd.get("ok"))
                    self.assertEqual(st3, 200)

    @e2e_tier(3, "T3-08")
    def test_t3_08_adb_reverse_reverify_during_publish_update_cycle(self) -> None:
        ps1 = android_artifacts.inspect_publish_update_ps1()
        self.assertTrue(ps1["usesInstallReplace"])
        self.assertTrue(ps1["filtersEmulators"])
        self.assertIn("MainActivity", ps1["raw"])

        with SandboxedHomeFixture() as home:
            state_file = home.root / "adb_reverify.json"
            state_file.write_text(json.dumps({"reverse_calls": 0}), encoding="utf-8")
            fake_adb_py = f"""
import json, sys
from pathlib import Path
STATE = Path(r"{state_file}")
args = sys.argv[1:]
st = json.loads(STATE.read_text(encoding="utf-8"))
if args == ["devices"]:
    print("List of devices attached")
    print("MEIZU20PRO\\tdevice")
elif "-s" in args and "reverse" in args and "--list" in args:
    print("")
elif "-s" in args and "reverse" in args:
    st["reverse_calls"] = st.get("reverse_calls", 0) + 1
    STATE.write_text(json.dumps(st), encoding="utf-8")
elif "-s" in args and "dumpsys" in args:
    print("versionCode=99999")
"""
            home.create_mock_adb_executable(fake_adb_py)
            with BridgeProcessFixture(home, enable_adb_watcher=True, prepend_bin_path=True):
                deadline = time.monotonic() + 12.0
                calls = 0
                while time.monotonic() < deadline:
                    calls = int(json.loads(state_file.read_text(encoding="utf-8")).get("reverse_calls", 0))
                    if calls >= 2:
                        break
                    time.sleep(0.3)
                self.assertGreaterEqual(calls, 2)


if __name__ == "__main__":
    unittest.main()
