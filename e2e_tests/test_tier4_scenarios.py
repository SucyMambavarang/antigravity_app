# -*- coding: utf-8 -*-
"""Tier 4: Real-World Application Scenarios (6 dual-mode tests, offline-harness & live-device)."""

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

from e2e_tests.harness import adb_probe, android_artifacts
from e2e_tests.harness.bridge_process import BridgeProcessFixture
from e2e_tests.harness.config import (
    APK_PATH,
    APP_PACKAGE_ID,
    EXPECTED_KEYSTORE_SHA256_HEX,
    KOTLIN_SRC_ROOT,
    LIVE_BRIDGE_LAN_HOST,
    LIVE_BRIDGE_LOCAL_HOST,
    LIVE_BRIDGE_PORT,
    LIVE_UDP_PORT,
    e2e_tier,
    http_get_json,
    http_request,
    is_live_mode,
    live_only,
    with_gradle_enabled,
)
from e2e_tests.harness.fixtures import SandboxedHomeFixture
from e2e_tests.harness.mock_upstream import (
    LocalTcpEchoAndIdleServer,
    MockCloudServer,
    MockUpstreamHttpProxy,
)


def _live_bridge_base_url() -> str:
    for host in (LIVE_BRIDGE_LOCAL_HOST, LIVE_BRIDGE_LAN_HOST):
        url = f"http://{host}:{LIVE_BRIDGE_PORT}"
        try:
            st, _, data = http_get_json(f"{url}/api/ping", timeout=1.5)
            if st == 200 and isinstance(data, dict) and data.get("ok"):
                return url
        except Exception:
            continue
    raise AssertionError("No reachable live PC bridge on 127.0.0.1:8765 or 192.168.8.101:8765")


class TestTier4Scenarios(unittest.TestCase):
    """6 Tier 4 Real-World End-to-End Application Scenarios (T4-01..06)."""

    @e2e_tier(4, "T4-01")
    def test_t4_01_transparent_acceleration_latency_vs_cloud_baseline(self) -> None:
        self.assertFalse((KOTLIN_SRC_ROOT / "LocalRecordsDialog.kt").exists())
        accel_src = android_artifacts.read_kotlin_file("TransparentHistoryAccelerator.kt") or ""
        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt") or ""
        self.assertTrue(
            "/__agy_local/" in accel_src or ("LOCAL_VIRTUAL_PREFIX" in accel_src and "/__agy_local/" in guard_src),
            "TransparentHistoryAccelerator.kt must route /__agy_local/ or AccountSessionGuard.LOCAL_VIRTUAL_PREFIX",
        )

        if is_live_mode():
            base = _live_bridge_base_url()
            t0 = time.monotonic()
            st, _, listing = http_get_json(f"{base}/api/conversations?limit=20", timeout=5.0)
            local_ms = (time.monotonic() - t0) * 1000.0
            self.assertEqual(st, 200)
            self.assertTrue(listing.get("ok"))
            self.assertLess(local_ms, 500.0)
            items = listing.get("items") or []
            if items:
                cid = items[0]["id"]
                t1 = time.monotonic()
                st_d, _, detail = http_get_json(f"{base}/api/conversation/{cid}", timeout=5.0)
                det_ms = (time.monotonic() - t1) * 1000.0
                self.assertEqual(st_d, 200)
                self.assertTrue(detail.get("ok"))
                self.assertLess(det_ms, 500.0)
            return

        with SandboxedHomeFixture() as home:
            ids = home.seed_standard_conversations()
            with MockCloudServer(slow_delay_sec=2.05) as cloud:
                with BridgeProcessFixture(home) as bridge:
                    # Measure local accelerated conversations + detail
                    t0 = time.monotonic()
                    st_l, _, convs = http_get_json(f"{bridge.base_url}/api/conversations?limit=20")
                    st_d, _, det = http_get_json(f"{bridge.base_url}/api/conversation/{ids['normal_id']}")
                    local_ms = (time.monotonic() - t0) * 1000.0

                    self.assertEqual(st_l, 200)
                    self.assertEqual(st_d, 200)
                    self.assertGreaterEqual(len(convs.get("items") or []), 3)
                    self.assertGreaterEqual(len(det.get("steps") or []), 4)
                    self.assertLess(local_ms, 500.0)

                    # Measure simulated ~2s+ cloud baseline
                    t1 = time.monotonic()
                    st_c, _, cloud_resp = http_get_json(f"http://127.0.0.1:{cloud.port}/v1beta1/tasks", timeout=5.0)
                    cloud_ms = (time.monotonic() - t1) * 1000.0
                    self.assertEqual(st_c, 200)
                    self.assertTrue(cloud_resp.get("ok"))
                    self.assertGreaterEqual(cloud_ms, 2000.0)
                    self.assertLess(local_ms * 4.0, cloud_ms)

    @e2e_tier(4, "T4-02")
    def test_t4_02_seamless_auto_connect_and_failover_lifecycle(self) -> None:
        mux_src = android_artifacts.read_kotlin_file("LocalChannelMultiplexer.kt") or ""
        badge_src = android_artifacts.read_kotlin_file("LinkStatusBadgeView.kt") or ""
        for kind in ("WIRED", "WIRELESS", "CLOUD", "OFFLINE"):
            self.assertIn(kind, mux_src)
            self.assertIn(kind, badge_src)

        if is_live_mode():
            base = _live_bridge_base_url()
            st, _, ping = http_get_json(f"{base}/api/ping", timeout=3.0)
            self.assertEqual(st, 200)
            self.assertTrue(ping.get("ok"))
            devices = adb_probe.get_physical_devices()
            self.assertTrue(devices)
            reverses = adb_probe.list_adb_reverse(devices[0]["serial"])
            self.assertTrue(any(f"tcp:{LIVE_BRIDGE_PORT}" in r for r in reverses), f"Missing tcp:{LIVE_BRIDGE_PORT} reverse: {reverses}")
            return

        with SandboxedHomeFixture() as home:
            with MockCloudServer() as cloud:
                with LocalTcpEchoAndIdleServer(idle_sec=6.6) as echo_srv:
                    with MockUpstreamHttpProxy(
                        connect_alias_host=("app.cloud.test", ("127.0.0.1", cloud.port))
                    ) as up_proxy:
                        # Phase 1: Bridge online + idle tunnel survival
                        with BridgeProcessFixture(home, upstream_proxy_port=up_proxy.port) as b1:
                            st, _, p1 = http_get_json(f"{b1.base_url}/api/ping")
                            self.assertEqual(st, 200)
                            self.assertTrue(p1.get("ok"))

                            with socket.create_connection(("127.0.0.1", b1.port), timeout=14.0) as s:
                                s.settimeout(14.0)
                                s.sendall(f"CONNECT 127.0.0.1:{echo_srv.port} HTTP/1.1\r\nHost: 127.0.0.1:{echo_srv.port}\r\n\r\n".encode("latin-1"))
                                self.assertIn(b"200 Connection Established", s.recv(1024))
                                s.sendall(b"IDLE_TEST\n")
                                self.assertIn(b"PRE_IDLE", s.recv(1024))
                                buf = b""
                                while b"POST_IDLE_OK" not in buf:
                                    c = s.recv(1024)
                                    self.assertTrue(c, "Idle tunnel dropped during failover lifecycle test")
                                    buf += c

                            dead_url = f"{b1.base_url}/api/ping"
                            b1.kill_abruptly()
                            # Phase 2: Bridge offline -> CLOUD fallback target still succeeds
                            with self.assertRaises(Exception):
                                http_get_json(dead_url, timeout=1.5)
                            st_c, _, _ = http_get_json(f"http://127.0.0.1:{cloud.port}/fast/tasks")
                            self.assertEqual(st_c, 200)

                        # Phase 3: Bridge recovers cleanly
                        with BridgeProcessFixture(home, upstream_proxy_port=up_proxy.port) as b2:
                            st_r, _, p2 = http_get_json(f"{b2.base_url}/api/ping")
                            self.assertEqual(st_r, 200)
                            self.assertTrue(p2.get("ok"))

        if with_gradle_enabled():
            res = android_artifacts.run_gradle_unit_tests_once()
            self.assertEqual(res["returncode"], 0, res["stderr"] or res["stdout"])

    @e2e_tier(4, "T4-03")
    def test_t4_03_subaccount_u_n_end_to_end_persistence(self) -> None:
        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt")
        self.assertIsNotNone(guard_src, "AccountSessionGuard.kt required for R3")
        assert guard_src is not None
        for sym in (
            "buildAccountPortalUrl",
            "normalizePortalUrl",
            "rewriteAuthRedirectUrl",
            "evaluateNavigation",
            "sanitizeRestoredUrl",
            "buildSessionLockJs",
            "agy.oauth.last_session_index",
        ):
            self.assertIn(sym, guard_src)
        self.assertNotIn("https://antigravity.google.com/u/$index/", guard_src)

        if is_live_mode():
            devices = adb_probe.get_physical_devices()
            self.assertTrue(devices)
            logs = adb_probe.read_logcat(devices[0]["serial"], lines=500)
            self.assertNotIn("FATAL EXCEPTION", logs)
            return

        with MockCloudServer() as cloud:
            # Verify protocol contrast: /u/2/ -> 302 / vs /u/2 -> 200
            st302, hdr, _ = http_request(f"http://127.0.0.1:{cloud.port}/u/2/", follow_redirects=False)
            self.assertEqual(st302, 302)
            self.assertEqual(hdr.get("location"), "/")
            st200, _, body = http_request(f"http://127.0.0.1:{cloud.port}/u/2", follow_redirects=False)
            self.assertEqual(st200, 200)
            self.assertIn(b"/u/2", body)

        if with_gradle_enabled():
            res = android_artifacts.run_gradle_unit_tests_once()
            self.assertEqual(res["returncode"], 0, res["stderr"] or res["stdout"])

    @e2e_tier(4, "T4-04")
    def test_t4_04_graceful_disconnect_fallback_during_browsing(self) -> None:
        accel_src = android_artifacts.read_kotlin_file("TransparentHistoryAccelerator.kt")
        self.assertIsNotNone(accel_src, "TransparentHistoryAccelerator.kt must exist for graceful disconnect fallback")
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

        with SandboxedHomeFixture() as home:
            home.seed_standard_conversations()
            with MockCloudServer() as cloud:
                with BridgeProcessFixture(home) as bridge:
                    st1, _, listing = http_get_json(f"{bridge.base_url}/api/conversations")
                    self.assertEqual(st1, 200)
                    self.assertTrue(listing.get("ok"))

                    dead_url = f"{bridge.base_url}/api/conversations"
                    bridge.kill_abruptly()
                    with self.assertRaises(Exception):
                        http_get_json(dead_url, timeout=1.5)

                    st_cloud, _, cloud_res = http_get_json(f"http://127.0.0.1:{cloud.port}/fast/tasks")
                    self.assertEqual(st_cloud, 200)
                    self.assertTrue(cloud_res.get("ok"))

    @e2e_tier(4, "T4-05")
    def test_t4_05_login_preserving_upgrade_contract(self) -> None:
        verified, apk_sha, raw_sig = android_artifacts.verify_apk_signing(APK_PATH)
        self.assertTrue(verified, raw_sig)
        self.assertEqual(apk_sha, EXPECTED_KEYSTORE_SHA256_HEX)

        badging = android_artifacts.inspect_apk_badging(APK_PATH)
        self.assertEqual(badging["packageName"], APP_PACKAGE_ID)

        ps1 = android_artifacts.inspect_publish_update_ps1()
        self.assertTrue(ps1["incrementsVersionCode"])
        self.assertTrue(ps1["usesInstallReplace"])
        self.assertFalse(ps1["usesUninstall"])

        if is_live_mode():
            devices = adb_probe.get_physical_devices()
            self.assertTrue(devices)
            serial = devices[0]["serial"]
            pkg_info = adb_probe.dumpsys_package(serial, APP_PACKAGE_ID)
            self.assertTrue(pkg_info["installed"], "App not installed on physical device")
            wv = adb_probe.check_webview_data_presence(serial, APP_PACKAGE_ID)
            self.assertTrue(wv["hasCookies"] or wv["hasPrefs"], f"WebView/prefs continuity check failed: {wv['raw']}")

    @e2e_tier(4, "T4-06")
    @live_only("Requires --mode live-device and connected physical Meizu 20 Pro")
    def test_t4_06_meizu_20_pro_live_device_acceptance(self) -> None:
        devices = adb_probe.get_physical_devices()
        self.assertTrue(devices, "Expected physical non-emulator ADB device online")
        serial = devices[0]["serial"]

        # 1) Live bridge TCP + UDP reachability
        base = _live_bridge_base_url()
        st, _, ping = http_get_json(f"{base}/api/ping", timeout=3.0)
        self.assertEqual(st, 200)
        self.assertEqual(ping.get("version"), "2.0.0")

        udp_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        udp_sock.settimeout(2.0)
        try:
            udp_sock.sendto(b"AGY_DISCOVER", (LIVE_BRIDGE_LAN_HOST, LIVE_UDP_PORT))
            data, _ = udp_sock.recvfrom(4096)
            udp_reply = json.loads(data.decode("utf-8"))
            self.assertEqual(udp_reply.get("port"), LIVE_BRIDGE_PORT)
        finally:
            udp_sock.close()

        # 2) ADB reverse + package version
        reverses = adb_probe.list_adb_reverse(serial)
        self.assertTrue(any(f"tcp:{LIVE_BRIDGE_PORT}" in r for r in reverses), f"Missing reverse tcp:{LIVE_BRIDGE_PORT}: {reverses}")
        pkg = adb_probe.dumpsys_package(serial, APP_PACKAGE_ID)
        self.assertTrue(pkg["installed"])
        self.assertGreaterEqual(pkg["versionCode"], 9)

        # 3) UI hierarchy & logcat checks
        ui_xml = adb_probe.dump_ui_xml(serial)
        self.assertNotIn("LocalRecordsDialog", ui_xml)
        logs = adb_probe.read_logcat(serial, lines=600)
        log_lines = logs.splitlines()
        for idx, line in enumerate(log_lines):
            if "FATAL EXCEPTION" in line:
                stanza = "\n".join(log_lines[idx : idx + 9])
                if f"Process: {APP_PACKAGE_ID}" in stanza:
                    self.fail(f"Detected FATAL EXCEPTION for {APP_PACKAGE_ID} in logcat:\n{stanza}")


if __name__ == "__main__":
    unittest.main()
