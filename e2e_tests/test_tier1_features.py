# -*- coding: utf-8 -*-
"""Tier 1: Feature Coverage Matrix (24 tests across R1-R4)."""

import hashlib
import json
import os
import re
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
    e2e_tier,
    http_get_json,
    http_request,
    is_live_mode,
    with_gradle_enabled,
)
from e2e_tests.harness.fixtures import SandboxedHomeFixture
from e2e_tests.harness.mock_upstream import MockCloudServer


_FALLBACK_CLOUD_REGEX = (
    r'(?:"fallback"\s*:\s*"cloud"|\\"fallback\\"\s*:\s*\\"cloud\\"|'
    r'put\(\s*"fallback"\s*,\s*"cloud"\s*\)|'
    r'Pair\(\s*"fallback"\s*,\s*"cloud"\s*\)|'
    r'"fallback"\s+to\s+"cloud")'
)


def _has_local_virtual_prefix(accel_src: str, guard_src: str) -> bool:
    if "/__agy_local/" in accel_src:
        return True
    return "LOCAL_VIRTUAL_PREFIX" in accel_src and "/__agy_local/" in guard_src


def _send_connect_expect_status(proxy_host: str, proxy_port: int, target: str, timeout: float = 4.0) -> str:
    with socket.create_connection((proxy_host, proxy_port), timeout=timeout) as s:
        s.settimeout(timeout)
        req = f"CONNECT {target} HTTP/1.1\r\nHost: {target}\r\n\r\n".encode("latin-1")
        s.sendall(req)
        resp = b""
        while b"\r\n\r\n" not in resp and len(resp) < 4096:
            chunk = s.recv(1024)
            if not chunk:
                break
            resp += chunk
        return resp.decode("latin-1", errors="replace")


class TestTier1Features(unittest.TestCase):
    """24 Tier 1 Feature Verification Tests (T1-R1-01..06, T1-R2-01..07, T1-R3-01..06, T1-R4-01..05)."""

    # ------------------------------------------------------------------
    # Area R1: Original WebView UI & Transparent Local Acceleration (6)
    # ------------------------------------------------------------------

    @e2e_tier(1, "T1-R1-01")
    def test_t1_r1_01_local_records_dialog_removed_original_ui(self) -> None:
        dialog_file = KOTLIN_SRC_ROOT / "LocalRecordsDialog.kt"
        self.assertFalse(
            dialog_file.exists(),
            "LocalRecordsDialog.kt must be deleted in v2.0.0 (R1/F14)",
        )
        sources = android_artifacts.read_all_kotlin_sources()
        refs = [name for name, src in sources.items() if "LocalRecordsDialog" in src]
        self.assertEqual(refs, [], f"Found forbidden LocalRecordsDialog references in: {refs}")

        main_act = sources.get("MainActivity.kt", "")
        self.assertIn("antigravity.google.com", main_act, "MainActivity.kt must load original antigravity.google.com UI")
        if is_live_mode():
            devices = adb_probe.get_physical_devices()
            self.assertTrue(devices, "No physical ADB device in live-device mode")
            xml_dump = adb_probe.dump_ui_xml(devices[0]["serial"])
            self.assertNotIn("LocalRecordsDialog", xml_dump)

    @e2e_tier(1, "T1-R1-02")
    def test_t1_r1_02_bridge_conversations_unified_db_and_jsonl(self) -> None:
        with SandboxedHomeFixture() as home:
            ids = home.seed_standard_conversations()
            with BridgeProcessFixture(home) as bridge:
                status, headers, payload = http_get_json(f"{bridge.base_url}/api/conversations?limit=20&offset=0")
                self.assertEqual(status, 200)
                self.assertIn("application/json", headers.get("content-type", ""))
                self.assertEqual(headers.get("access-control-allow-origin"), "*")
                self.assertEqual(headers.get("cache-control"), "no-store")
                self.assertTrue(payload.get("ok"))
                self.assertGreaterEqual(payload.get("totalConversations", 0), 3)
                self.assertIn("db", str(payload.get("source", "")).lower(), "Unified /api/conversations must report db+jsonl source")
                self.assertIsInstance(payload.get("loadMs"), (int, float))

                items = payload.get("items") or []
                by_id = {item.get("id"): item for item in items}
                for cid in (ids["normal_id"], ids["sysmsg_id"], ids["db_only_id"]):
                    self.assertIn(cid, by_id, f"Missing conversation {cid} in unified DB+JSONL listing")
                    item = by_id[cid]
                    for field in ("id", "title", "snippet", "stepCount", "lastModifiedTime", "source", "hasTranscript"):
                        self.assertIn(field, item, f"Missing field '{field}' in conversation item")

                sys_item = by_id[ids["sysmsg_id"]]
                self.assertEqual(
                    sys_item["title"],
                    "Subagent Audit Summary",
                    "DB title must override <SYSTEM_MESSAGE> / 8-char fallback",
                )
                self.assertNotIn("<SYSTEM_MESSAGE>", sys_item["title"])
                self.assertFalse(by_id[ids["db_only_id"]]["hasTranscript"])
                self.assertTrue(by_id[ids["normal_id"]]["hasTranscript"])

    @e2e_tier(1, "T1-R1-03")
    def test_t1_r1_03_bridge_conversation_detail_steps(self) -> None:
        with SandboxedHomeFixture() as home:
            ids = home.seed_standard_conversations()
            with BridgeProcessFixture(home) as bridge:
                cid = ids["normal_id"]
                status, _, payload = http_get_json(f"{bridge.base_url}/api/conversation/{cid}?limitBytes=65536")
                self.assertEqual(status, 200)
                self.assertTrue(payload.get("ok"))
                self.assertEqual(payload.get("id"), cid)
                self.assertIn("title", payload)
                for field in ("fileSizeKB", "nextByte", "olderEndByte", "hasOlder", "loadMs", "steps"):
                    self.assertIn(field, payload, f"Missing '{field}' in /api/conversation/<id> response")
                steps = payload.get("steps") or []
                step_types = [s.get("type") for s in steps]
                self.assertIn("USER_INPUT", step_types)
                self.assertIn("PLANNER_RESPONSE", step_types)

    @e2e_tier(1, "T1-R1-04")
    def test_t1_r1_04_same_origin_agy_local_intercept_contract(self) -> None:
        accel_src = android_artifacts.read_kotlin_file("TransparentHistoryAccelerator.kt")
        self.assertIsNotNone(accel_src, "TransparentHistoryAccelerator.kt must exist for F15/F16")
        assert accel_src is not None
        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt") or ""
        self.assertTrue(
            _has_local_virtual_prefix(accel_src, guard_src),
            "TransparentHistoryAccelerator.kt must route /__agy_local/ or AccountSessionGuard.LOCAL_VIRTUAL_PREFIX",
        )
        self.assertIn("openBridgeHttpConnection", accel_src)
        self.assertIn("application/json", accel_src)

        main_src = android_artifacts.read_kotlin_file("MainActivity.kt") or ""
        self.assertIn("shouldInterceptRequest", main_src)
        self.assertIn("TransparentHistoryAccelerator", main_src)

        if with_gradle_enabled():
            res = android_artifacts.run_gradle_unit_tests_once()
            self.assertEqual(res["returncode"], 0, res["stderr"] or res["stdout"])

    @e2e_tier(1, "T1-R1-05")
    def test_t1_r1_05_same_origin_agy_local_disconnected_503_fallback(self) -> None:
        accel_src = android_artifacts.read_kotlin_file("TransparentHistoryAccelerator.kt")
        self.assertIsNotNone(accel_src, "TransparentHistoryAccelerator.kt must exist for disconnected 503 fallback")
        assert accel_src is not None
        mux_src = android_artifacts.read_kotlin_file("LocalChannelMultiplexer.kt") or ""
        combined_fallback = accel_src + "\n" + mux_src
        self.assertIn("503", combined_fallback)
        self.assertRegex(combined_fallback, _FALLBACK_CLOUD_REGEX)

        # Also verify real bridge closed-port fail-fast latency
        with SandboxedHomeFixture() as home:
            with BridgeProcessFixture(home) as bridge:
                dead_url = f"{bridge.base_url}/api/ping"
            t0 = time.monotonic()
            with self.assertRaises(Exception):
                http_get_json(dead_url, timeout=1.5)
            self.assertLess(time.monotonic() - t0, 2.5)

    @e2e_tier(1, "T1-R1-06")
    def test_t1_r1_06_trusted_types_compliant_js_and_cloud_fallback(self) -> None:
        accel_src = android_artifacts.read_kotlin_file("TransparentHistoryAccelerator.kt")
        self.assertIsNotNone(accel_src, "TransparentHistoryAccelerator.kt must exist for F16")
        assert accel_src is not None
        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt") or ""
        self.assertTrue(
            "__agy_local" in accel_src or ("LOCAL_VIRTUAL_PREFIX" in accel_src and "__agy_local" in guard_src),
            "TransparentHistoryAccelerator.kt must reference __agy_local or LOCAL_VIRTUAL_PREFIX",
        )
        self.assertIn("fetch", accel_src.lower())

        main_src = android_artifacts.read_kotlin_file("MainActivity.kt") or ""
        self.assertIn("evaluateJavascript", main_src)

        # TrustedTypes / CSP safety audit across injected JS sources
        for name in ("TransparentHistoryAccelerator.kt", "AccountSessionGuard.kt"):
            src = android_artifacts.read_kotlin_file(name) or ""
            self.assertNotRegex(src, r"\.innerHTML\s*=", f"{name} must not assign .innerHTML (TrustedTypes CSP)")
            self.assertNotRegex(src, r"document\.write\s*\(", f"{name} must not call document.write (TrustedTypes CSP)")
            self.assertNotRegex(src, r"<script[\s>]", f"{name} must not inject raw <script> tags (TrustedTypes CSP)")

    # ------------------------------------------------------------------
    # Area R2: Reliable Auto-Connect & Top-Right Status Badge (7)
    # ------------------------------------------------------------------

    @e2e_tier(1, "T1-R2-01")
    def test_t1_r2_01_udp_discovery_beacon_and_physical_ip_ranking(self) -> None:
        with SandboxedHomeFixture() as home:
            with BridgeProcessFixture(home) as bridge:
                target_udp = bridge.udp_port
                if not bridge.supports_udp_flag:
                    # Probe whether AGY_UDP_PORT env worked or fallback to 8766 if free
                    probe_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                    probe_sock.settimeout(0.6)
                    try:
                        probe_sock.sendto(b"AGY_DISCOVER", ("127.0.0.1", target_udp))
                        data, _ = probe_sock.recvfrom(4096)
                        reply = json.loads(data.decode("utf-8"))
                    except (socket.timeout, ConnectionResetError, OSError):
                        # Check if 8766 is free
                        test_bind = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                        try:
                            test_bind.bind(("0.0.0.0", 8766))
                            test_bind.close()
                            target_udp = 8766
                            probe_sock.sendto(b"AGY_DISCOVER", ("127.0.0.1", 8766))
                            data, _ = probe_sock.recvfrom(4096)
                            reply = json.loads(data.decode("utf-8"))
                        except OSError:
                            test_bind.close()
                            self.skipTest("UDP 8766 bound by external live bridge and --udp-port/AGY_UDP_PORT not supported")
                            return
                    finally:
                        probe_sock.close()
                else:
                    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                    sock.settimeout(0.5)
                    t0 = time.monotonic()
                    try:
                        sock.sendto(b"AGY_DISCOVER", ("127.0.0.1", target_udp))
                        data, _ = sock.recvfrom(4096)
                        elapsed_ms = (time.monotonic() - t0) * 1000.0
                        self.assertLess(elapsed_ms, 500.0)
                        reply = json.loads(data.decode("utf-8"))
                    finally:
                        sock.close()

                self.assertEqual(reply.get("port"), bridge.port)
                self.assertIsInstance(reply.get("ips"), list)
                self.assertTrue(len(reply["ips"]) >= 1)
                self.assertIsInstance(reply.get("latestVersionCode"), int)
                self.assertTrue(reply.get("version"))

    @e2e_tier(1, "T1-R2-02")
    def test_t1_r2_02_bridge_api_ping_schema(self) -> None:
        with SandboxedHomeFixture() as home:
            with BridgeProcessFixture(home) as bridge:
                status, headers, payload = http_get_json(f"{bridge.base_url}/api/ping")
                self.assertEqual(status, 200)
                self.assertEqual(headers.get("access-control-allow-origin"), "*")
                self.assertEqual(headers.get("cache-control"), "no-store")
                self.assertTrue(payload.get("ok"))
                self.assertEqual(payload.get("version"), "2.0.0")
                self.assertEqual(payload.get("port"), bridge.port)
                self.assertIn("upstreamProxy", payload)
                self.assertIsInstance(payload.get("ips"), list)
                traffic = payload.get("traffic") or {}
                for k in ("activeTunnels", "totalBytes", "speedBps"):
                    self.assertIn(k, traffic)
                latest = payload.get("latestApk") or {}
                for k in ("available", "versionCode", "versionName", "sizeBytes", "sha256"):
                    self.assertIn(k, latest)

    @e2e_tier(1, "T1-R2-03")
    def test_t1_r2_03_adb_reverse_reverification_on_seen_serial(self) -> None:
        with SandboxedHomeFixture() as home:
            state_file = home.root / "adb_state.json"
            state_file.write_text(json.dumps({"reverse_calls": 0, "reverse_active": False}), encoding="utf-8")
            fake_adb_py = f"""
import json, sys
from pathlib import Path
STATE = Path(r"{state_file}")
args = sys.argv[1:]
st = json.loads(STATE.read_text(encoding="utf-8"))
if args == ["devices"]:
    print("List of devices attached")
    print("MEIZU_MOCK_001\\tdevice")
elif "-s" in args and "reverse" in args and "--list" in args:
    # Always report reverse lost so bridge MUST re-verify even on seen serial!
    print("")
elif "-s" in args and "reverse" in args:
    st["reverse_calls"] = st.get("reverse_calls", 0) + 1
    STATE.write_text(json.dumps(st), encoding="utf-8")
elif "-s" in args and "dumpsys" in args and "package" in " ".join(args):
    print("versionCode=99999")
"""
            home.create_mock_adb_executable(fake_adb_py)
            with BridgeProcessFixture(home, enable_adb_watcher=True, prepend_bin_path=True):
                deadline = time.monotonic() + 10.0
                calls = 0
                while time.monotonic() < deadline:
                    st = json.loads(state_file.read_text(encoding="utf-8"))
                    calls = int(st.get("reverse_calls", 0))
                    if calls >= 2:
                        break
                    time.sleep(0.3)
                self.assertGreaterEqual(
                    calls,
                    2,
                    f"Bridge must re-verify and re-execute `adb reverse` on subsequent cycles when mapping drops (got {calls} calls)",
                )

    @e2e_tier(1, "T1-R2-04")
    def test_t1_r2_04_multiplexer_start_async_and_wired_probe(self) -> None:
        mux_src = android_artifacts.read_kotlin_file("LocalChannelMultiplexer.kt") or ""
        for sym in (
            "enum class LinkKind",
            "WIRED",
            "WIRELESS",
            "REMOTE_LAN",
            "CLOUD",
            "OFFLINE",
            "data class LinkSnapshot",
            "fun startAsync",
            "linkStateFlow",
            "fun refreshLinkStateSync",
            "fun onNetworkChanged",
            "fun openBridgeHttpConnection",
            "setProxyOverride",
        ):
            self.assertIn(sym, mux_src, f"LocalChannelMultiplexer.kt missing contract symbol: {sym}")

        if with_gradle_enabled():
            res = android_artifacts.run_gradle_unit_tests_once()
            self.assertEqual(res["returncode"], 0, res["stderr"] or res["stdout"])

    @e2e_tier(1, "T1-R2-05")
    def test_t1_r2_05_vpn_tun_bypass_wlan0_binding(self) -> None:
        disc_src = android_artifacts.read_kotlin_file("LocalDiscoveryManager.kt") or ""
        mux_src = android_artifacts.read_kotlin_file("LocalChannelMultiplexer.kt") or ""
        ota_src = android_artifacts.read_kotlin_file("OtaUpdateManager.kt") or ""

        combined_net = disc_src + "\n" + mux_src
        self.assertIn("NET_CAPABILITY_NOT_VPN", combined_net)
        self.assertIn("TRANSPORT_WIFI", combined_net)
        self.assertTrue("bindSocket" in mux_src or "socketFactory" in mux_src, "Multiplexer must bind private sockets to wifiNet")
        self.assertTrue(
            "Proxy.NO_PROXY" in ota_src or "wifiNet" in ota_src,
            "OtaUpdateManager must bypass proxy/VPN when talking to LAN bridge",
        )

    @e2e_tier(1, "T1-R2-06")
    def test_t1_r2_06_link_failover_and_502_bad_gateway(self) -> None:
        # 1) Real bridge CONNECT to closed port -> 502 Bad Gateway
        with SandboxedHomeFixture() as home:
            with BridgeProcessFixture(home) as bridge:
                from e2e_tests.harness.config import allocate_free_port
                closed_port = allocate_free_port("127.0.0.1")
                resp = _send_connect_expect_status("127.0.0.1", bridge.port, f"127.0.0.1:{closed_port}")
                self.assertIn("502 Bad Gateway", resp)

        # 2) Android Multiplexer contract check
        mux_src = android_artifacts.read_kotlin_file("LocalChannelMultiplexer.kt") or ""
        self.assertIn("502 Bad Gateway", mux_src, "Android loopback relay must return HTTP/1.1 502 Bad Gateway on direct fallback failure")
        self.assertIn("registerDefaultNetworkCallback", mux_src)
        self.assertIn("TRANSPORT_WIFI", mux_src)

    @e2e_tier(1, "T1-R2-07")
    def test_t1_r2_07_top_right_link_status_badge_contract(self) -> None:
        badge_src = android_artifacts.read_kotlin_file("LinkStatusBadgeView.kt")
        self.assertIsNotNone(badge_src, "LinkStatusBadgeView.kt must exist for F9")
        assert badge_src is not None
        for sym in ("fun render", "LinkSnapshot", "setOnBadgeClickListener", "setBadgeVisible"):
            self.assertIn(sym, badge_src)
        for kind in ("WIRED", "WIRELESS", "REMOTE_LAN", "CLOUD", "OFFLINE"):
            self.assertIn(kind, badge_src)

        main_src = android_artifacts.read_kotlin_file("MainActivity.kt") or ""
        self.assertIn("LinkStatusBadgeView", main_src)
        combined_badge = badge_src + "\n" + main_src
        self.assertIn("Gravity.TOP", combined_badge)
        self.assertIn("Gravity.END", combined_badge)

    # ------------------------------------------------------------------
    # Area R3: Persistent /u/N Account Lock (6)
    # ------------------------------------------------------------------

    @e2e_tier(1, "T1-R3-01")
    def test_t1_r3_01_account_session_guard_no_trailing_slash(self) -> None:
        with MockCloudServer() as cloud:
            s_slash, h_slash, _ = http_request(
                f"http://127.0.0.1:{cloud.port}/u/1/", follow_redirects=False
            )
            self.assertEqual(s_slash, 302)
            self.assertEqual(h_slash.get("location"), "/")

            s_ok, _, body_ok = http_request(f"http://127.0.0.1:{cloud.port}/u/1", follow_redirects=False)
            self.assertEqual(s_ok, 200)
            self.assertIn(b"/u/1", body_ok)

        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt")
        self.assertIsNotNone(guard_src, "AccountSessionGuard.kt must exist for M3")
        assert guard_src is not None
        self.assertIn("PORTAL_HOST", guard_src)
        self.assertIn("antigravity.google.com", guard_src)
        self.assertIn("fun buildAccountPortalUrl", guard_src)
        self.assertRegex(guard_src, r'https://(?:\$\{?PORTAL_HOST\}?|antigravity\.google\.com)/u/\$\{?\w+\}?"')
        self.assertNotIn("https://antigravity.google.com/u/$index/", guard_src)
        self.assertNotIn("https://$PORTAL_HOST/u/$safeIndex/", guard_src)

        main_src = android_artifacts.read_kotlin_file("MainActivity.kt") or ""
        self.assertNotIn("https://antigravity.google.com/u/$index/", main_src)
        self.assertNotIn("https://antigravity.google.com/u/$accountIndex/", main_src)

    @e2e_tier(1, "T1-R3-02")
    def test_t1_r3_02_normalize_portal_url_contract(self) -> None:
        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt")
        self.assertIsNotNone(guard_src, "AccountSessionGuard.kt must exist")
        assert guard_src is not None
        self.assertIn("fun normalizePortalUrl", guard_src)
        if with_gradle_enabled():
            res = android_artifacts.run_gradle_unit_tests_once()
            self.assertEqual(res["returncode"], 0, res["stderr"] or res["stdout"])

    @e2e_tier(1, "T1-R3-03")
    def test_t1_r3_03_evaluate_navigation_redirect_lock(self) -> None:
        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt")
        self.assertIsNotNone(guard_src, "AccountSessionGuard.kt must exist")
        assert guard_src is not None
        self.assertIn("fun evaluateNavigation", guard_src)
        self.assertIn("NavDecision", guard_src)
        main_src = android_artifacts.read_kotlin_file("MainActivity.kt") or ""
        self.assertIn("evaluateNavigation", main_src)

    @e2e_tier(1, "T1-R3-04")
    def test_t1_r3_04_rewrite_auth_redirect_url_contract(self) -> None:
        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt")
        self.assertIsNotNone(guard_src, "AccountSessionGuard.kt must exist")
        assert guard_src is not None
        self.assertIn("fun rewriteAuthRedirectUrl", guard_src)
        self.assertIn("authuser", guard_src)
        self.assertIn("continue", guard_src)

    @e2e_tier(1, "T1-R3-05")
    def test_t1_r3_05_sanitize_restored_url_contract(self) -> None:
        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt")
        self.assertIsNotNone(guard_src, "AccountSessionGuard.kt must exist")
        assert guard_src is not None
        self.assertIn("fun sanitizeRestoredUrl", guard_src)
        main_src = android_artifacts.read_kotlin_file("MainActivity.kt") or ""
        self.assertIn("sanitizeRestoredUrl", main_src)

    @e2e_tier(1, "T1-R3-06")
    def test_t1_r3_06_session_lock_js_trusted_types_safe(self) -> None:
        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt")
        self.assertIsNotNone(guard_src, "AccountSessionGuard.kt must exist")
        assert guard_src is not None
        self.assertIn("fun buildSessionLockJs", guard_src)
        self.assertIn("agy.oauth.last_session_index", guard_src)
        self.assertIn("pushState", guard_src)
        self.assertIn("replaceState", guard_src)
        self.assertNotRegex(guard_src, r"\.innerHTML\s*=")

    # ------------------------------------------------------------------
    # Area R4: Login-Preserving Build & Automated Push Update (5)
    # ------------------------------------------------------------------

    @e2e_tier(1, "T1-R4-01")
    def test_t1_r4_01_apk_package_and_keystore_signing(self) -> None:
        gradle_meta = android_artifacts.read_build_gradle_metadata()
        self.assertEqual(gradle_meta["applicationId"], APP_PACKAGE_ID)

        self.assertTrue(APK_PATH.is_file(), f"Missing APK at {APK_PATH}")
        badging = android_artifacts.inspect_apk_badging(APK_PATH)
        self.assertEqual(badging["packageName"], APP_PACKAGE_ID)

        verified, apk_sha256, raw_out = android_artifacts.verify_apk_signing(APK_PATH)
        self.assertTrue(verified, f"apksigner failed:\n{raw_out}")
        self.assertEqual(apk_sha256, EXPECTED_KEYSTORE_SHA256_HEX)

        ks_sha256 = android_artifacts.get_keystore_sha256().replace(":", "").lower()
        self.assertEqual(ks_sha256, EXPECTED_KEYSTORE_SHA256_HEX)

    @e2e_tier(1, "T1-R4-02")
    def test_t1_r4_02_bridge_ota_update_and_apk_stream(self) -> None:
        self.assertTrue(APK_PATH.is_file(), f"Missing APK at {APK_PATH}")
        disk_sha = android_artifacts.sha256_file(APK_PATH)
        disk_size = APK_PATH.stat().st_size

        with SandboxedHomeFixture() as home:
            with BridgeProcessFixture(home) as bridge:
                st_upd, _, upd = http_get_json(f"{bridge.base_url}/api/update")
                self.assertEqual(st_upd, 200)
                latest = upd.get("latestApk") or {}
                self.assertTrue(latest.get("available"))
                self.assertGreater(latest.get("versionCode", 0), 0)
                self.assertEqual(latest.get("sha256"), disk_sha)
                self.assertEqual(latest.get("sizeBytes"), disk_size)

                st_apk, hdr_apk, body_apk = http_request(f"{bridge.base_url}/api/apk", timeout=15.0)
                self.assertEqual(st_apk, 200)
                self.assertIn("application/vnd.android.package-archive", hdr_apk.get("content-type", ""))
                self.assertEqual(int(hdr_apk.get("content-length", "0")), disk_size)
                self.assertEqual(len(body_apk), disk_size)
                self.assertEqual(hashlib.sha256(body_apk).hexdigest(), disk_sha)

    @e2e_tier(1, "T1-R4-03")
    def test_t1_r4_03_build_gate_and_gradle_contract(self) -> None:
        gradle_meta = android_artifacts.read_build_gradle_metadata()
        self.assertEqual(gradle_meta["applicationId"], APP_PACKAGE_ID)
        self.assertTrue(APK_PATH.is_file(), "app-debug.apk must exist")
        if with_gradle_enabled():
            res = android_artifacts.run_gradle_unit_tests_once()
            self.assertEqual(res["returncode"], 0, f"Gradle testDebugUnitTest failed:\n{res['stdout']}\n{res['stderr']}")
            self.assertTrue(len(res["suites"]) >= 1, "Expected JUnit XML suites after testDebugUnitTest")
            suite_names = [str(s.get("name", "")) for s in res["suites"]]
            for expected_suite in (
                "AccountSessionGuardTest",
                "LocalChannelMultiplexerTest",
                "LocalDiscoveryManagerTest",
                "TransparentHistoryAcceleratorTest",
                "MainScreenViewModelTest",
                "OtaUpdateManagerTest",
                "KeepAliveServiceTest",
                "ImageUploadOptimizerTest",
                "LinkStatusBadgeViewTest",
            ):
                self.assertTrue(
                    any(expected_suite in name for name in suite_names),
                    f"Missing expected Gradle test suite '{expected_suite}' in {suite_names}",
                )
            for suite in res["suites"]:
                self.assertEqual(suite["failures"], 0, f"Failures in {suite}")
                self.assertEqual(suite["errors"], 0, f"Errors in {suite}")

    @e2e_tier(1, "T1-R4-04")
    def test_t1_r4_04_publish_update_ps1_contract(self) -> None:
        info = android_artifacts.inspect_publish_update_ps1()
        self.assertTrue(info["incrementsVersionCode"])
        self.assertTrue(info["updatesVersionName"])
        self.assertTrue(info["setsGradleHome"])
        self.assertTrue(info["runsAssembleAndTest"])
        self.assertTrue(info["usesInstallReplace"])
        self.assertFalse(info["usesUninstall"], "publish_update.ps1 must NEVER run adb uninstall")
        self.assertTrue(info["filtersEmulators"])
        self.assertTrue(info["createsGhRelease"])

    @e2e_tier(1, "T1-R4-05")
    def test_t1_r4_05_ota_update_manager_and_fileprovider(self) -> None:
        ota_src = android_artifacts.read_kotlin_file("OtaUpdateManager.kt") or ""
        self.assertIn("/api/update", ota_src)
        self.assertIn("/api/apk", ota_src)
        self.assertIn("ota_apk", ota_src)
        self.assertIn(".fileprovider", ota_src)
        self.assertIn("ACTION_VIEW", ota_src)
        self.assertIn("!activity.isFinishing && !activity.isDestroyed", ota_src)
        self.assertNotIn("clearAllData", ota_src)
        self.assertNotIn("removeAllCookies", ota_src)
        self.assertTrue(
            "Proxy.NO_PROXY" in ota_src or "wifiNet" in ota_src,
            "OtaUpdateManager must bypass proxy/VPN when polling LAN bridge",
        )


if __name__ == "__main__":
    unittest.main()
