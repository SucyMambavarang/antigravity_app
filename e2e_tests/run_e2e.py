# -*- coding: utf-8 -*-
"""CLI runner for Antigravity Mobile Wrapper Opaque-Box E2E Suite (Tiers 1-4)."""

import argparse
import datetime
import json
import os
import sys
import time
import unittest
from pathlib import Path
from typing import Any, Dict, List, Optional

sys.dont_write_bytecode = True
os.environ["PYTHONDONTWRITEBYTECODE"] = "1"

# Ensure D:\antigravity_app is on sys.path even when executed directly
_E2E_DIR = Path(__file__).resolve().parent
_REPO_ROOT = _E2E_DIR.parent
if str(_REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(_REPO_ROOT))

from e2e_tests.harness import adb_probe, android_artifacts
from e2e_tests.harness.bridge_process import BridgeProcessFixture
from e2e_tests.harness.config import (
    APK_PATH,
    EXPECTED_KEYSTORE_SHA256_HEX,
    LIVE_BRIDGE_LAN_HOST,
    LIVE_BRIDGE_LOCAL_HOST,
    LIVE_BRIDGE_PORT,
    MODE_LIVE,
    MODE_OFFLINE,
    http_get_json,
    http_request,
)
from e2e_tests.harness.fixtures import SandboxedHomeFixture
from e2e_tests.harness.mock_upstream import MockCloudServer, MockUpstreamHttpProxy


def _iter_test_cases(suite: unittest.TestSuite):
    for item in suite:
        if isinstance(item, unittest.TestSuite):
            for sub in _iter_test_cases(item):
                yield sub
        else:
            yield item


def _get_test_metadata(case: unittest.TestCase) -> Dict[str, Any]:
    method_name = getattr(case, "_testMethodName", "")
    method = getattr(case, method_name, None) if method_name else None
    tier = getattr(method, "_e2e_tier", getattr(case.__class__, "_e2e_tier", 0))
    spec_id = getattr(method, "_spec_id", getattr(case.__class__, "_spec_id", ""))
    live_flag = bool(getattr(method, "_live_only", getattr(case.__class__, "_live_only", False)))
    return {
        "id": case.id(),
        "spec_id": spec_id,
        "tier": int(tier) if tier else 0,
        "live_only": live_flag,
    }


class JsonTrackingTestResult(unittest.TextTestResult):
    """Collects per-test status, timing, tier, and spec_id for --json-report."""

    def __init__(self, stream: Any, descriptions: bool, verbosity: int, mode: str) -> None:
        super().__init__(stream, descriptions, verbosity)
        self.mode = mode
        self._start_times: Dict[str, float] = {}
        self.records: List[Dict[str, Any]] = []

    def startTest(self, test: unittest.TestCase) -> None:
        self._start_times[test.id()] = time.perf_counter()
        super().startTest(test)

    def _record(self, test: unittest.TestCase, status: str, detail: str = "") -> None:
        meta = _get_test_metadata(test)
        t0 = self._start_times.get(test.id(), time.perf_counter())
        dur_ms = round((time.perf_counter() - t0) * 1000.0, 2)
        self.records.append({
            "id": meta["id"],
            "spec_id": meta["spec_id"],
            "tier": meta["tier"],
            "live_only": meta["live_only"],
            "mode": self.mode,
            "status": status,
            "duration_ms": dur_ms,
            "detail": detail,
        })

    def addSuccess(self, test: unittest.TestCase) -> None:
        super().addSuccess(test)
        self._record(test, "pass")

    def addFailure(self, test: unittest.TestCase, err: Any) -> None:
        super().addFailure(test, err)
        self._record(test, "fail", self._exc_info_to_string(err, test))

    def addError(self, test: unittest.TestCase, err: Any) -> None:
        super().addError(test, err)
        self._record(test, "error", self._exc_info_to_string(err, test))

    def addSkip(self, test: unittest.TestCase, reason: str) -> None:
        super().addSkip(test, reason)
        self._record(test, "skip", reason)


def run_live_device_preflight() -> Optional[str]:
    """Verify physical non-emulator ADB device AND live PC bridge are online."""
    try:
        physical = adb_probe.get_physical_devices()
    except Exception as exc:
        return f"ADB discovery failed: {exc}"

    if not physical:
        return (
            "No physical non-emulator ADB device online (excluded 127.0.0.1:* and emulator-*). "
            "Connect Meizu 20 Pro via USB or `adb connect 192.168.8.100:5555`."
        )

    bridge_ok = False
    for host in (LIVE_BRIDGE_LOCAL_HOST, LIVE_BRIDGE_LAN_HOST):
        try:
            st, _, data = http_get_json(f"http://{host}:{LIVE_BRIDGE_PORT}/api/ping", timeout=2.0)
            if st == 200 and isinstance(data, dict) and data.get("ok") is True:
                bridge_ok = True
                break
        except Exception:
            continue

    if not bridge_ok:
        return (
            f"Live PC bridge not reachable on {LIVE_BRIDGE_LOCAL_HOST}:{LIVE_BRIDGE_PORT} "
            f"or {LIVE_BRIDGE_LAN_HOST}:{LIVE_BRIDGE_PORT}."
        )
    return None


class HarnessSelfTest(unittest.TestCase):
    """Deterministic self-verification of E2E harness primitives (must exit 0)."""

    def test_self_01_fixtures_db_and_jsonl(self) -> None:
        with SandboxedHomeFixture() as home:
            ids = home.seed_standard_conversations()
            self.assertTrue(home.db_path.is_file())
            self.assertTrue((home.brain_dir / ids["normal_id"] / ".system_generated" / "logs" / "transcript.jsonl").is_file())
            tmp_root = home.root
        self.assertFalse(tmp_root.exists(), "Temp USERPROFILE was not cleaned up")

    def test_self_02_mock_cloud_and_upstream_proxy(self) -> None:
        with MockCloudServer(slow_delay_sec=0.05) as cloud:
            st302, hdr, _ = http_request(f"http://127.0.0.1:{cloud.port}/u/1/", follow_redirects=False)
            self.assertEqual(st302, 302)
            self.assertEqual(hdr.get("location"), "/")
            st200, _, _ = http_request(f"http://127.0.0.1:{cloud.port}/u/1", follow_redirects=False)
            self.assertEqual(st200, 200)
        with MockUpstreamHttpProxy() as proxy:
            self.assertGreater(proxy.port, 0)

    def test_self_03_bridge_process_start_ping_teardown(self) -> None:
        with SandboxedHomeFixture() as home:
            home.seed_standard_conversations()
            with BridgeProcessFixture(home) as bridge:
                self.assertTrue(bridge.is_running())
                st, _, ping = http_get_json(f"{bridge.base_url}/api/ping")
                self.assertEqual(st, 200)
                self.assertTrue(ping.get("ok"))
            self.assertFalse(bridge.is_running(), "Bridge subprocess remained alive after teardown")

    def test_self_04_android_artifacts_apk_and_keystore(self) -> None:
        self.assertTrue(APK_PATH.is_file())
        badging = android_artifacts.inspect_apk_badging(APK_PATH)
        self.assertEqual(badging["packageName"], "com.google.antigravity.mobile")
        self.assertGreaterEqual(badging["minSdkVersion"], 24)
        dex_hits = android_artifacts.apk_dex_contains_strings(
            APK_PATH, [b"com/example/antigravity/MainActivity"]
        )
        self.assertTrue(dex_hits.get(b"com/example/antigravity/MainActivity"))
        verified, sha, _ = android_artifacts.verify_apk_signing(APK_PATH)
        self.assertTrue(verified)
        self.assertEqual(sha, EXPECTED_KEYSTORE_SHA256_HEX)

    def test_self_05_adb_emulator_filter(self) -> None:
        sample = (
            "List of devices attached\n"
            "127.0.0.1:16384       device product:a model:m device:d\n"
            "emulator-5554          device product:sdk model:emu device:x86\n"
            "M20PRO998877           device product:meizu20pro model:meizu\n"
            "192.168.8.100:5555     offline product:meizu20pro\n"
        )
        parsed = adb_probe.parse_adb_devices_output(sample)
        physical = adb_probe.filter_physical_devices(parsed)
        self.assertEqual([d["serial"] for d in physical], ["M20PRO998877"])

    def test_self_06_json_report_writer(self) -> None:
        import io
        import tempfile

        dummy = unittest.FunctionTestCase(lambda: None)
        res = JsonTrackingTestResult(unittest.runner._WritelnDecorator(io.StringIO()), True, 0, "offline-harness")
        res.startTest(dummy)
        res.addSuccess(dummy)
        with tempfile.TemporaryDirectory(prefix="agy_e2e_json_") as td:
            out_path = Path(td) / "report.json"
            write_json_report(out_path, "offline-harness", "all", res, 12.34)
            data = json.loads(out_path.read_text(encoding="utf-8"))
            self.assertEqual(data["mode"], "offline-harness")
            self.assertEqual(data["summary"]["passed"], 1)
            self.assertEqual(len(data["tests"]), 1)

    def test_self_07_adb_webview_presence_rejects_stderr_false_positive(self) -> None:
        from unittest import mock

        fake_proc = type(
            "FakeCompletedProcess",
            (),
            {"returncode": 1, "stdout": "", "stderr": "ls: shared_prefs: No such file or directory\n"},
        )()
        with mock.patch.object(adb_probe, "_run_adb", return_value=fake_proc):
            res = adb_probe.check_webview_data_presence("MOCK_SERIAL")
        self.assertFalse(res["hasPrefs"])
        self.assertFalse(res["hasCookies"])


def build_filtered_suite(tier: str) -> unittest.TestSuite:
    loader = unittest.TestLoader()
    discovered = loader.discover(str(_E2E_DIR), pattern="test_tier*.py", top_level_dir=str(_REPO_ROOT))
    if tier == "all":
        return discovered
    target_tier = int(tier)
    filtered = unittest.TestSuite()
    for case in _iter_test_cases(discovered):
        meta = _get_test_metadata(case)
        if meta["tier"] == target_tier:
            filtered.addTest(case)
    return filtered


def write_json_report(
    report_path: Path,
    mode: str,
    tier: str,
    result: JsonTrackingTestResult,
    total_ms: float,
) -> None:
    report_path.parent.mkdir(parents=True, exist_ok=True)
    summary = {
        "total": result.testsRun,
        "passed": sum(1 for r in result.records if r["status"] == "pass"),
        "failed": len(result.failures),
        "errors": len(result.errors),
        "skipped": len(result.skipped),
        "duration_ms": round(total_ms, 2),
    }
    payload = {
        "timestamp": datetime.datetime.utcnow().strftime("%Y-%m-%dT%H:%M:%SZ"),
        "mode": mode,
        "tier": tier,
        "summary": summary,
        "tests": result.records,
    }
    report_path.write_text(json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8")


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Antigravity Mobile Opaque-Box E2E Runner (Tiers 1-4)")
    parser.add_argument("--mode", choices=[MODE_OFFLINE, MODE_LIVE], default=MODE_OFFLINE)
    parser.add_argument("--tier", choices=["1", "2", "3", "4", "all"], default="all")
    parser.add_argument("--json-report", default="", help="Optional path to write JSON test report")
    parser.add_argument("--with-gradle", action="store_true", help="Run cached gradlew.bat testDebugUnitTest gate")
    parser.add_argument("--self-test", action="store_true", help="Run harness self-verification tests")
    parser.add_argument("-v", "--verbose", action="store_true", help="Verbose unittest output")
    args = parser.parse_args(argv)

    os.environ["AGY_E2E_MODE"] = args.mode
    os.environ["AGY_E2E_LIVE"] = "1" if args.mode == MODE_LIVE else "0"
    os.environ["AGY_E2E_WITH_GRADLE"] = "1" if args.with_gradle else "0"

    if args.self_test:
        suite = unittest.defaultTestLoader.loadTestsFromTestCase(HarnessSelfTest)
        verbosity = 2
        captured: List[JsonTrackingTestResult] = []

        def make_result(stream: Any, descriptions: bool, verb: int) -> JsonTrackingTestResult:
            res = JsonTrackingTestResult(stream, descriptions, verb, "self-test")
            captured.append(res)
            return res

        runner = unittest.TextTestRunner(stream=sys.stderr, verbosity=verbosity, resultclass=make_result)
        t0 = time.perf_counter()
        result = runner.run(suite)
        if args.json_report and captured:
            write_json_report(Path(args.json_report), "self-test", "self-test", captured[0], (time.perf_counter() - t0) * 1000.0)
        return 0 if result.wasSuccessful() else 1

    if args.mode == MODE_LIVE:
        err = run_live_device_preflight()
        if err:
            print(f"[E2E LIVE PRE-FLIGHT FAILED] {err}", file=sys.stderr)
            return 2

    suite = build_filtered_suite(args.tier)
    verbosity = 2
    captured_main: List[JsonTrackingTestResult] = []

    def make_main_result(stream: Any, descriptions: bool, verb: int) -> JsonTrackingTestResult:
        res = JsonTrackingTestResult(stream, descriptions, verb, args.mode)
        captured_main.append(res)
        return res

    runner = unittest.TextTestRunner(stream=sys.stderr, verbosity=verbosity, resultclass=make_main_result)
    t0 = time.perf_counter()
    result = runner.run(suite)
    total_ms = (time.perf_counter() - t0) * 1000.0

    print(
        f"\n[E2E SUMMARY] mode={args.mode} tier={args.tier} "
        f"run={result.testsRun} failures={len(result.failures)} "
        f"errors={len(result.errors)} skipped={len(result.skipped)} "
        f"duration_ms={total_ms:.1f}"
    )

    if args.json_report and captured_main:
        write_json_report(Path(args.json_report), args.mode, args.tier, captured_main[0], total_ms)

    return 0 if result.wasSuccessful() else 1


if __name__ == "__main__":
    sys.exit(main())
