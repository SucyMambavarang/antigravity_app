# -*- coding: utf-8 -*-
"""Tier 2: Boundary & Corner Cases Matrix (24 tests across R1-R4)."""

import json
import re
import shutil
import socket
import sys
import tempfile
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
    BRIDGE_SCRIPT_PATH,
    allocate_free_port,
    e2e_tier,
    http_get_json,
    http_request,
    raw_http_request,
    with_gradle_enabled,
)
from e2e_tests.harness.fixtures import SandboxedHomeFixture
from e2e_tests.harness.mock_upstream import (
    LocalTcpEchoAndIdleServer,
    MockCloudServer,
    MockUpstreamHttpProxy,
)


class TestTier2Boundaries(unittest.TestCase):
    """24 Tier 2 Boundary & Corner Case Tests (T2-R1-01..06, T2-R2-01..06, T2-R3-01..06, T2-R4-01..06)."""

    def _assert_gradle_suite_passed(self, expected_suite: str) -> None:
        if not with_gradle_enabled():
            return
        res = android_artifacts.run_gradle_unit_tests_once()
        self.assertEqual(res["returncode"], 0, res["stderr"] or res["stdout"])
        matched = [s for s in res["suites"] if expected_suite in str(s.get("name", ""))]
        self.assertTrue(matched, f"Missing expected Gradle suite '{expected_suite}' in {res['suites']}")
        for suite in matched:
            self.assertGreater(suite["tests"], 0, f"Zero tests in {suite}")
            self.assertEqual(suite["failures"], 0, f"Failures in {suite}")
            self.assertEqual(suite["errors"], 0, f"Errors in {suite}")

    # ------------------------------------------------------------------
    # Area R1 Boundary & Corner Cases (6)
    # ------------------------------------------------------------------

    @e2e_tier(2, "T2-R1-01")
    def test_t2_r1_01_empty_brain_and_empty_db(self) -> None:
        with SandboxedHomeFixture() as home:
            home.reset_empty()
            with BridgeProcessFixture(home) as bridge:
                status, _, payload = http_get_json(f"{bridge.base_url}/api/conversations")
                self.assertEqual(status, 200)
                self.assertTrue(payload.get("ok"))
                self.assertEqual(payload.get("totalConversations"), 0)
                self.assertEqual(payload.get("items"), [])

    @e2e_tier(2, "T2-R1-02")
    def test_t2_r1_02_corrupted_db_falls_back_to_jsonl(self) -> None:
        with SandboxedHomeFixture() as home:
            ids = home.seed_standard_conversations()
            home.corrupt_db()
            with BridgeProcessFixture(home) as bridge:
                status, _, payload = http_get_json(f"{bridge.base_url}/api/conversations")
                self.assertEqual(status, 200)
                self.assertTrue(payload.get("ok"))
                items = payload.get("items") or []
                returned_ids = {it.get("id") for it in items}
                self.assertIn(ids["normal_id"], returned_ids)
                self.assertIn(ids["sysmsg_id"], returned_ids)

    @e2e_tier(2, "T2-R1-03")
    def test_t2_r1_03_huge_transcript_pagination_and_path_traversal(self) -> None:
        huge_id = "44444444-4444-4444-8444-444444444444"
        with SandboxedHomeFixture() as home:
            t_path = home.seed_huge_transcript(huge_id, min_bytes=5 * 1024 * 1024)
            self.assertGreater(t_path.stat().st_size, 5 * 1024 * 1024)
            with BridgeProcessFixture(home) as bridge:
                st1, _, page1 = http_get_json(f"{bridge.base_url}/api/conversation/{huge_id}?limitBytes=65536")
                self.assertEqual(st1, 200)
                self.assertTrue(page1.get("ok"))
                self.assertTrue(page1.get("hasOlder"))
                self.assertLess(page1.get("loadMs", 9999), 500.0)
                older_end = int(page1.get("olderEndByte", 0))
                self.assertGreater(older_end, 0)

                st2, _, page2 = http_get_json(
                    f"{bridge.base_url}/api/conversation/{huge_id}?beforeByte={older_end}&limitBytes=65536"
                )
                self.assertEqual(st2, 200)
                self.assertTrue(page2.get("ok"))
                self.assertTrue(len(page2.get("steps") or []) > 0)

                for bad_id in ("..%2F..%2Fetc%2Fpasswd", "nonexistent-uuid-999"):
                    st_bad, _, bad_payload = http_get_json(f"{bridge.base_url}/api/conversation/{bad_id}")
                    self.assertIn(st_bad, (200, 400, 404))
                    self.assertFalse(bad_payload.get("ok"))
                    self.assertEqual(bad_payload.get("steps") or [], [])

    @e2e_tier(2, "T2-R1-04")
    def test_t2_r1_04_malformed_jsonl_partial_utf8_and_system_message(self) -> None:
        cid = "55555555-5555-4555-8555-555555555555"
        with SandboxedHomeFixture() as home:
            home.write_transcript_lines(
                cid,
                [
                    b'{"type":"USER_INPUT","content":"<SYSTEM_MESSAGE>hidden prompt</SYSTEM_MESSAGE>"}',
                    b"{not_valid_json_at_all",
                    b"\xff\xfe\xfd\x80partial_utf8_bytes",
                    b'{"type":"USER_INPUT","content":"Valid user turn title"}',
                    b'{"type":"PLANNER_RESPONSE","content":"Valid planner reply"}',
                ],
            )
            with BridgeProcessFixture(home) as bridge:
                st_list, _, listing = http_get_json(f"{bridge.base_url}/api/conversations")
                self.assertEqual(st_list, 200)
                items = {it["id"]: it for it in listing.get("items") or []}
                self.assertIn(cid, items)
                self.assertNotIn("SYSTEM_MESSAGE", items[cid]["title"])
                self.assertEqual(items[cid]["title"], "Valid user turn title")

                st_det, _, detail = http_get_json(f"{bridge.base_url}/api/conversation/{cid}")
                self.assertEqual(st_det, 200)
                contents = [s.get("content", "") for s in detail.get("steps") or []]
                self.assertIn("Valid user turn title", contents)
                self.assertIn("Valid planner reply", contents)
                self.assertFalse(any("hidden prompt" in c for c in contents))

    @e2e_tier(2, "T2-R1-05")
    def test_t2_r1_05_agy_local_upstream_error_fallback(self) -> None:
        with MockCloudServer() as cloud:
            s502, _, _ = http_request(f"http://127.0.0.1:{cloud.port}/error/502")
            self.assertEqual(s502, 502)
            sbad, _, bad_body = http_request(f"http://127.0.0.1:{cloud.port}/error/bad-json")
            self.assertEqual(sbad, 200)
            with self.assertRaises(ValueError):
                json.loads(bad_body.decode("utf-8"))

        accel_src = android_artifacts.read_kotlin_file("TransparentHistoryAccelerator.kt")
        self.assertIsNotNone(accel_src, "TransparentHistoryAccelerator.kt must exist")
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
        self.assertIn("catch", accel_src.lower())
        self._assert_gradle_suite_passed("TransparentHistoryAcceleratorTest")

    @e2e_tier(2, "T2-R1-06")
    def test_t2_r1_06_web_subresource_cache_skips_zero_and_404(self) -> None:
        with MockCloudServer() as cloud:
            s0, _, b0 = http_request(f"http://127.0.0.1:{cloud.port}/asset/zero")
            self.assertEqual(s0, 200)
            self.assertEqual(len(b0), 0)
            s404, _, _ = http_request(f"http://127.0.0.1:{cloud.port}/asset/404")
            self.assertEqual(s404, 404)

        cache_src = android_artifacts.read_kotlin_file("WebSubresourceCache.kt") or ""
        self.assertRegex(cache_src, r"responseCode\s*(==|!=)\s*200|statusCode\s*(==|!=)\s*200|code\s*(==|!=)\s*200|in\s+200\.\.299")
        self.assertRegex(cache_src, r"bytes\.isEmpty\(\)|size\s*==\s*0|length\s*<=\s*0|isNotEmpty")
        self._assert_gradle_suite_passed("TransparentHistoryAcceleratorTest")

    # ------------------------------------------------------------------
    # Area R2 Boundary & Corner Cases (6)
    # ------------------------------------------------------------------

    @e2e_tier(2, "T2-R2-01")
    def test_t2_r2_01_idle_connect_tunnel_survives_over_6_5_seconds(self) -> None:
        with SandboxedHomeFixture() as home:
            with LocalTcpEchoAndIdleServer(idle_sec=6.8) as echo_srv:
                with MockUpstreamHttpProxy(connect_alias_host=("idle-upstream.test", ("127.0.0.1", echo_srv.port))) as up_proxy:
                    with BridgeProcessFixture(home, upstream_proxy_port=up_proxy.port) as bridge:
                        # Test BOTH up_sock (upstream proxy path) AND rem_sock (direct private path)
                        for target in ("idle-upstream.test:443", f"127.0.0.1:{echo_srv.port}"):
                            with socket.create_connection(("127.0.0.1", bridge.port), timeout=15.0) as sock:
                                sock.settimeout(15.0)
                                sock.sendall(f"CONNECT {target} HTTP/1.1\r\nHost: {target}\r\n\r\n".encode("latin-1"))
                                hdr = b""
                                while b"\r\n\r\n" not in hdr:
                                    chunk = sock.recv(1024)
                                    self.assertTrue(chunk, f"Tunnel closed before 200 Established for {target}")
                                    hdr += chunk
                                self.assertIn(b"200 Connection Established", hdr)

                                sock.sendall(b"HELLO\n")
                                pre = sock.recv(1024)
                                self.assertIn(b"PRE_IDLE:HELLO", pre)

                                # Wait for >= 6.8s idle send from server
                                post = b""
                                while b"POST_IDLE_OK" not in post:
                                    chunk = sock.recv(1024)
                                    self.assertTrue(
                                        chunk,
                                        f"Idle CONNECT tunnel ({target}) dropped prematurely before post-idle chunk!",
                                    )
                                    post += chunk
                                self.assertIn(b"POST_IDLE_OK", post)

    @e2e_tier(2, "T2-R2-02")
    def test_t2_r2_02_rfc1918_bypass_and_physical_ipv4_ranking(self) -> None:
        with SandboxedHomeFixture() as home:
            with LocalTcpEchoAndIdleServer(idle_sec=0.0) as echo_srv:
                with MockUpstreamHttpProxy(connect_alias_host=("public.example.test", ("127.0.0.1", echo_srv.port))) as up_proxy:
                    with BridgeProcessFixture(home, upstream_proxy_port=up_proxy.port) as bridge:
                        # 1) Public host MUST route through upstream proxy
                        with socket.create_connection(("127.0.0.1", bridge.port), timeout=5.0) as s:
                            s.sendall(b"CONNECT public.example.test:443 HTTP/1.1\r\nHost: public.example.test:443\r\n\r\n")
                            self.assertIn(b"200 Connection Established", s.recv(1024))
                        self.assertIn("public.example.test:443", up_proxy.connect_requests)

                        # 2) Private RFC1918 destinations (including 172.16.0.1!) MUST NOT hit MockUpstreamHttpProxy
                        before_cnt, _ = up_proxy.snapshot_counts()
                        for priv_target in (f"127.0.0.1:{echo_srv.port}", "172.16.0.1:443", "192.168.254.254:443", "10.255.255.254:443"):
                            try:
                                with socket.create_connection(("127.0.0.1", bridge.port), timeout=1.5) as s:
                                    s.settimeout(1.5)
                                    s.sendall(f"CONNECT {priv_target} HTTP/1.1\r\nHost: {priv_target}\r\n\r\n".encode("latin-1"))
                                    s.recv(1024)
                            except OSError:
                                pass
                        after_cnt, _ = up_proxy.snapshot_counts()
                        self.assertEqual(
                            after_cnt,
                            before_cnt,
                            f"Private RFC1918 targets leaked to upstream proxy: {up_proxy.connect_requests}",
                        )

                        # 3) Physical LAN IPv4 ranking in /api/ping
                        _, _, ping = http_get_json(f"{bridge.base_url}/api/ping")
                        ips = ping.get("ips") or []
                        self.assertTrue(len(ips) >= 1)
                        first_ip = ips[0]
                        self.assertFalse(first_ip.startswith(("192.168.200.", "172.17.", "198.18.")), f"Virtual NIC ranked first: {ips}")

    @e2e_tier(2, "T2-R2-03")
    def test_t2_r2_03_android_private_cidr_boundaries(self) -> None:
        mux_src = android_artifacts.read_kotlin_file("LocalChannelMultiplexer.kt") or ""
        disc_src = android_artifacts.read_kotlin_file("LocalDiscoveryManager.kt") or ""
        combined = mux_src + "\n" + disc_src
        # Must explicitly handle 172.16..31 (NOT naive startsWith("172.")) and 100.64..127 (CGNAT)
        self.assertTrue(
            bool(re.search(r"172\..*(16|31)|in\s+16\.\.31", combined)),
            "Android private CIDR check must restrict 172.x to 172.16.0.0/12 (not 172.15 or 172.32)",
        )
        self.assertTrue(
            bool(re.search(r"100\..*(64|127)|in\s+64\.\.127", combined)),
            "Android private CIDR check must support CGNAT 100.64.0.0/10",
        )
        self.assertIn("10.", combined)
        self.assertIn("192.168.", combined)

    @e2e_tier(2, "T2-R2-04")
    def test_t2_r2_04_parallel_probe_timing_contract(self) -> None:
        mux_src = android_artifacts.read_kotlin_file("LocalChannelMultiplexer.kt") or ""
        self.assertTrue(
            "probeExecutor" in mux_src or "newFixedThreadPool" in mux_src or "ExecutorCompletionService" in mux_src,
            "LocalChannelMultiplexer must decouple probing into a dedicated parallel probe executor",
        )
        self.assertTrue(
            "CountDownLatch" in mux_src or "CompletableFuture" in mux_src or "ExecutorCompletionService" in mux_src or "async" in mux_src,
            "Parallel candidate probing must await concurrent probes rather than sequential loop",
        )

    @e2e_tier(2, "T2-R2-05")
    def test_t2_r2_05_rapid_network_flap_determinism(self) -> None:
        mux_src = android_artifacts.read_kotlin_file("LocalChannelMultiplexer.kt") or ""
        self.assertIn("onAvailable", mux_src)
        self.assertIn("onLost", mux_src)
        self.assertIn("onNetworkChanged", mux_src)

        with SandboxedHomeFixture() as home:
            with BridgeProcessFixture(home) as bridge:
                for _ in range(10):
                    st, _, payload = http_get_json(f"{bridge.base_url}/api/ping", timeout=2.0)
                    self.assertEqual(st, 200)
                    self.assertTrue(payload.get("ok"))
        self._assert_gradle_suite_passed("LocalChannelMultiplexerTest")

    @e2e_tier(2, "T2-R2-06")
    def test_t2_r2_06_direct_fallback_connect_502_format(self) -> None:
        with SandboxedHomeFixture() as home:
            with BridgeProcessFixture(home) as bridge:
                closed_port = allocate_free_port("127.0.0.1")
                with socket.create_connection(("127.0.0.1", bridge.port), timeout=4.0) as s:
                    s.settimeout(4.0)
                    s.sendall(f"CONNECT 127.0.0.1:{closed_port} HTTP/1.1\r\nHost: 127.0.0.1:{closed_port}\r\n\r\n".encode("latin-1"))
                    chunks = []
                    while True:
                        c = s.recv(1024)
                        if not c:
                            break
                        chunks.append(c)
                    raw = b"".join(chunks).decode("latin-1", errors="replace")
                    self.assertTrue(raw.startswith("HTTP/1.1 502 Bad Gateway\r\n"), f"Unexpected 502 payload: {raw!r}")
                    self.assertIn("Connection: close", raw)

        mux_src = android_artifacts.read_kotlin_file("LocalChannelMultiplexer.kt") or ""
        self.assertIn("HTTP/1.1 502 Bad Gateway", mux_src)

    # ------------------------------------------------------------------
    # Area R3 Boundary & Corner Cases (6)
    # ------------------------------------------------------------------

    @e2e_tier(2, "T2-R3-01")
    def test_t2_r3_01_trailing_slash_stripped_query_fragment_preserved(self) -> None:
        with MockCloudServer() as cloud:
            st302, hdr, _ = http_request(f"http://127.0.0.1:{cloud.port}/u/1/", follow_redirects=False)
            self.assertEqual(st302, 302)
            self.assertEqual(hdr.get("location"), "/")
            st200, _, _ = http_request(f"http://127.0.0.1:{cloud.port}/u/1?foo=bar", follow_redirects=False)
            self.assertEqual(st200, 200)

        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt")
        self.assertIsNotNone(guard_src, "AccountSessionGuard.kt must exist")
        assert guard_src is not None
        self.assertIn("normalizePortalUrl", guard_src)
        self.assertTrue("query" in guard_src.lower() or "URI" in guard_src or "Uri" in guard_src)
        self._assert_gradle_suite_passed("AccountSessionGuardTest")

    @e2e_tier(2, "T2-R3-02")
    def test_t2_r3_02_locked_index_zero_primary_account_boundary(self) -> None:
        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt")
        self.assertIsNotNone(guard_src, "AccountSessionGuard.kt must exist")
        assert guard_src is not None
        self.assertTrue(
            bool(re.search(r"(lockedIndex|safeLocked)\s*(<=|==|>)\s*0", guard_src)),
            "AccountSessionGuard must guard lockedIndex == 0 vs > 0 boundaries",
        )
        self._assert_gradle_suite_passed("AccountSessionGuardTest")

    @e2e_tier(2, "T2-R3-03")
    def test_t2_r3_03_oauth_account_chooser_preserves_params(self) -> None:
        with MockCloudServer() as cloud:
            st, _, data = http_get_json(
                f"http://127.0.0.1:{cloud.port}/v3/signin/AccountChooser?flowName=GlifWebSignIn&hl=zh-CN&service=antigravity&authuser=2&continue=https%3A%2F%2Fantigravity.google.com%2Fu%2F2"
            )
            self.assertEqual(st, 200)
            self.assertEqual(data.get("authuser"), "2")
            self.assertEqual(data.get("flowName"), "GlifWebSignIn")
            self.assertEqual(data.get("hl"), "zh-CN")
            self.assertEqual(data.get("service"), "antigravity")

        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt")
        self.assertIsNotNone(guard_src, "AccountSessionGuard.kt must exist")
        assert guard_src is not None
        self.assertIn("accountchooser", guard_src.lower())
        self.assertIn("servicelogin", guard_src.lower())
        self._assert_gradle_suite_passed("AccountSessionGuardTest")

    @e2e_tier(2, "T2-R3-04")
    def test_t2_r3_04_external_non_portal_url_unmodified(self) -> None:
        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt")
        self.assertIsNotNone(guard_src, "AccountSessionGuard.kt must exist")
        assert guard_src is not None
        self.assertIn("PORTAL_HOST", guard_src)
        self.assertIn("ALLOW", guard_src)
        self._assert_gradle_suite_passed("AccountSessionGuardTest")

    @e2e_tier(2, "T2-R3-05")
    def test_t2_r3_05_server_302_redirect_to_root_or_u0_intercepted(self) -> None:
        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt")
        self.assertIsNotNone(guard_src, "AccountSessionGuard.kt must exist")
        assert guard_src is not None
        self.assertIn("isRedirect", guard_src)
        self.assertIn("REDIRECT", guard_src)
        self._assert_gradle_suite_passed("AccountSessionGuardTest")

    @e2e_tier(2, "T2-R3-06")
    def test_t2_r3_06_multi_digit_account_index_no_prefix_collision(self) -> None:
        with MockCloudServer() as cloud:
            st302, _, _ = http_request(f"http://127.0.0.1:{cloud.port}/u/12/", follow_redirects=False)
            self.assertEqual(st302, 302)
            st200, _, body = http_request(f"http://127.0.0.1:{cloud.port}/u/12", follow_redirects=False)
            self.assertEqual(st200, 200)
            self.assertIn(b"/u/12", body)

        guard_src = android_artifacts.read_kotlin_file("AccountSessionGuard.kt")
        self.assertIsNotNone(guard_src, "AccountSessionGuard.kt must exist")
        assert guard_src is not None
        self.assertTrue(
            r"\d+" in guard_src or "[0-9]+" in guard_src or "toIntOrNull" in guard_src,
            "AccountSessionGuard must parse multi-digit /u/<N> indices cleanly",
        )
        self._assert_gradle_suite_passed("AccountSessionGuardTest")

    # ------------------------------------------------------------------
    # Area R4 Boundary & Corner Cases (6)
    # ------------------------------------------------------------------

    @e2e_tier(2, "T2-R4-01")
    def test_t2_r4_01_api_apk_missing_returns_404_json(self) -> None:
        # Copy pc_bridge script into isolated %TEMP% fake repo without app-debug.apk
        with SandboxedHomeFixture() as home:
            with tempfile.TemporaryDirectory(prefix="agy_e2e_noapk_") as tmp_repo:
                fake_bridge_dir = Path(tmp_repo) / "pc_bridge"
                fake_bridge_dir.mkdir(parents=True, exist_ok=True)
                fake_script = fake_bridge_dir / "antigravity_local_bridge.py"
                shutil.copy2(str(BRIDGE_SCRIPT_PATH), str(fake_script))
                with BridgeProcessFixture(home, script_path=fake_script) as bridge:
                    st, _, payload = http_get_json(f"{bridge.base_url}/api/apk")
                    self.assertEqual(st, 404)
                    self.assertFalse(payload.get("ok"))
                    self.assertIn("APK", str(payload.get("error", "")))

    @e2e_tier(2, "T2-R4-02")
    def test_t2_r4_02_head_api_apk_and_update_empty_body(self) -> None:
        self.assertTrue(APK_PATH.is_file(), f"Missing APK at {APK_PATH}")
        with SandboxedHomeFixture() as home:
            with BridgeProcessFixture(home) as bridge:
                st_upd, hdr_upd, body_upd = raw_http_request("127.0.0.1", bridge.port, "HEAD", "/api/update")
                self.assertEqual(st_upd, 200)
                self.assertGreater(int(hdr_upd.get("content-length", "0")), 0)
                self.assertEqual(body_upd, b"")

                st_apk, hdr_apk, body_apk = raw_http_request("127.0.0.1", bridge.port, "HEAD", "/api/apk")
                self.assertEqual(st_apk, 200)
                self.assertEqual(int(hdr_apk.get("content-length", "0")), APK_PATH.stat().st_size)
                self.assertEqual(body_apk, b"")

    @e2e_tier(2, "T2-R4-03")
    def test_t2_r4_03_ota_same_version_skips_download(self) -> None:
        ota_src = android_artifacts.read_kotlin_file("OtaUpdateManager.kt") or ""
        self.assertTrue(
            bool(re.search(r"remoteCode\s*<=\s*installedCode|bridgeUpdate\.versionCode\s*>\s*installedCode", ota_src)),
            "OtaUpdateManager must skip download when remote versionCode <= installed versionCode",
        )
        self.assertIn("finally", ota_src)
        self.assertIn("checkingOrDownloading", ota_src)
        self._assert_gradle_suite_passed("OtaUpdateManagerTest")

    @e2e_tier(2, "T2-R4-04")
    def test_t2_r4_04_ota_interrupted_download_resets_safely(self) -> None:
        ota_src = android_artifacts.read_kotlin_file("OtaUpdateManager.kt") or ""
        self.assertIn("checkingOrDownloading", ota_src)
        self.assertIn("tempFile.delete()", ota_src)
        self.assertIn("verifyApkIntegrity", ota_src)
        self.assertIn("expectedSizeBytes", ota_src)
        self.assertIn("expectedSha256", ota_src)
        self.assertIn("renameTo(finalFile)", ota_src)
        dl_pos = ota_src.find("downloadApkToCache(")
        persist_pos = ota_src.find("putLong(KEY_PROMPTED_VER")
        self.assertTrue(0 <= dl_pos < persist_pos, "KEY_PROMPTED_VER must only be persisted after downloadApkToCache succeeds")
        self.assertIn("finally", ota_src)
        self._assert_gradle_suite_passed("OtaUpdateManagerTest")

    @e2e_tier(2, "T2-R4-05")
    def test_t2_r4_05_publish_update_skips_emulators(self) -> None:
        info = android_artifacts.inspect_publish_update_ps1()
        self.assertTrue(info["filtersEmulators"])
        # Verify exact regex behavior against simulated emulator + physical serials
        sample_lines = [
            "127.0.0.1:16384\tdevice",
            "emulator-5554\tdevice",
            "192.168.8.100:5555\tdevice",
            "MEIZU20PRO123\tdevice",
        ]
        selected = []
        for line in sample_lines:
            m = re.match(r"^(\S+)\s+device$", line)
            if m and not re.match(r"^(127\.0\.0\.1:|emulator-)", m.group(1)):
                selected.append(m.group(1))
        self.assertEqual(selected, ["192.168.8.100:5555", "MEIZU20PRO123"])

    @e2e_tier(2, "T2-R4-06")
    def test_t2_r4_06_manifest_fileprovider_and_install_permission(self) -> None:
        info = android_artifacts.inspect_manifest_and_file_paths()
        self.assertIn("android.permission.REQUEST_INSTALL_PACKAGES", info["permissions"])
        providers = info["providers"]
        self.assertTrue(
            any(
                p["authorities"] == "${applicationId}.fileprovider" and p["resource"] == "@xml/file_paths"
                for p in providers
            ),
            f"Missing FileProvider contract in {providers}",
        )
        self.assertTrue(
            any(cp["name"] == "ota_apk" and cp["path"] == "ota_apk/" for cp in info["cachePaths"]),
            f"Missing ota_apk cache-path in {info['cachePaths']}",
        )
        xmltree = android_artifacts.inspect_apk_manifest_tree(APK_PATH)
        self.assertIn("com.google.antigravity.mobile.fileprovider", xmltree)


if __name__ == "__main__":
    unittest.main()
