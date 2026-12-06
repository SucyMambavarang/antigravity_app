# -*- coding: utf-8 -*-
"""Opaque-box Android APK, Manifest, Keystore, Kotlin source contract & optional Gradle helpers."""

import hashlib
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

sys.dont_write_bytecode = True

from e2e_tests.harness.config import (
    APK_METADATA_PATH,
    APK_PATH,
    BUILD_GRADLE_PATH,
    FILE_PATHS_XML,
    GRADLE_HOME,
    GRADLEW_PATH,
    KOTLIN_SRC_ROOT,
    KOTLIN_TEST_ROOT,
    MANIFEST_PATH,
    PUBLISH_SCRIPT_PATH,
    REPO_ROOT,
    find_aapt2,
    find_apksigner,
    find_debug_keystore,
    find_keytool,
)

_GRADLE_RESULT_CACHE: Optional[Dict[str, Any]] = None


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(131072)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def inspect_apk_badging(apk_path: Path = APK_PATH) -> Dict[str, Any]:
    aapt2 = find_aapt2()
    if aapt2 is None:
        raise FileNotFoundError("aapt2.exe not found under D:\\AndroidSdk\\build-tools")
    if not apk_path.is_file():
        raise FileNotFoundError(f"APK not found: {apk_path}")
    proc = subprocess.run(
        [str(aapt2), "dump", "badging", str(apk_path)],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=20,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"aapt2 dump badging failed: {proc.stderr}")
    out = proc.stdout or ""
    pkg_m = re.search(r"package:\s+name='([^']+)'\s+versionCode='(\d+)'\s+versionName='([^']+)'", out)
    min_sdk_m = re.search(r"minSdkVersion:'(\d+)'", out) or re.search(r"(?:min)?[Ss]dkVersion:'(\d+)'", out)
    target_sdk_m = re.search(r"targetSdkVersion:'(\d+)'", out)
    perms = re.findall(r"uses-permission:\s+name='([^']+)'", out)
    return {
        "packageName": pkg_m.group(1) if pkg_m else "",
        "versionCode": int(pkg_m.group(2)) if pkg_m else 0,
        "versionName": pkg_m.group(3) if pkg_m else "",
        "minSdkVersion": int(min_sdk_m.group(1)) if min_sdk_m else 0,
        "targetSdkVersion": int(target_sdk_m.group(1)) if target_sdk_m else 0,
        "permissions": perms,
        "raw": out,
    }


def inspect_apk_manifest_tree(apk_path: Path = APK_PATH) -> str:
    aapt2 = find_aapt2()
    if aapt2 is None:
        raise FileNotFoundError("aapt2.exe not found")
    proc = subprocess.run(
        [str(aapt2), "dump", "xmltree", str(apk_path), "--file", "AndroidManifest.xml"],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=20,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"aapt2 dump xmltree failed: {proc.stderr}")
    return proc.stdout or ""


def verify_apk_signing(apk_path: Path = APK_PATH) -> Tuple[bool, str, str]:
    apksigner = find_apksigner()
    if apksigner is None:
        raise FileNotFoundError("apksigner.bat not found under D:\\AndroidSdk\\build-tools")
    if not apk_path.is_file():
        raise FileNotFoundError(f"APK not found: {apk_path}")
    proc = subprocess.run(
        ["cmd.exe", "/c", str(apksigner), "verify", "--print-certs", "--verbose", str(apk_path)],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=30,
    )
    combined = (proc.stdout or "") + "\n" + (proc.stderr or "")
    m = re.search(r"Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]{64})", combined)
    sha256_hex = m.group(1).lower() if m else ""
    return proc.returncode == 0, sha256_hex, combined


def get_keystore_sha256(keystore_path: Optional[Path] = None) -> str:
    ks = keystore_path or find_debug_keystore()
    keytool = find_keytool()
    if ks is None or not ks.is_file():
        raise FileNotFoundError("debug.keystore not found")
    if keytool is None:
        raise FileNotFoundError("keytool not found")
    proc = subprocess.run(
        [
            str(keytool),
            "-list",
            "-v",
            "-keystore",
            str(ks),
            "-alias",
            "androiddebugkey",
            "-storepass",
            "android",
            "-keypass",
            "android",
        ],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=20,
    )
    combined = (proc.stdout or "") + "\n" + (proc.stderr or "")
    m = re.search(r"SHA256:\s*([0-9A-Fa-f:]{95})", combined)
    if not m:
        raise RuntimeError(f"Unable to parse SHA256 from keytool output:\n{combined}")
    return m.group(1).upper()


def apk_dex_contains_strings(apk_path: Path, needles: List[bytes]) -> Dict[bytes, bool]:
    found = {n: False for n in needles}
    with zipfile.ZipFile(str(apk_path), "r") as zf:
        for name in zf.namelist():
            if name.startswith("classes") and name.endswith(".dex"):
                data = zf.read(name)
                for n in needles:
                    if n in data:
                        found[n] = True
    return found


def read_all_kotlin_sources(root: Path = KOTLIN_SRC_ROOT) -> Dict[str, str]:
    files: Dict[str, str] = {}
    if not root.is_dir():
        return files
    for p in sorted(root.rglob("*.kt")):
        rel = str(p.relative_to(root)).replace("\\", "/")
        files[rel] = p.read_text(encoding="utf-8", errors="replace")
    return files


def read_kotlin_file(rel_name: str, root: Path = KOTLIN_SRC_ROOT) -> Optional[str]:
    target = root / rel_name
    if not target.is_file():
        return None
    return target.read_text(encoding="utf-8", errors="replace")


def read_all_kotlin_tests(root: Path = KOTLIN_TEST_ROOT) -> Dict[str, str]:
    return read_all_kotlin_sources(root)


def inspect_manifest_and_file_paths() -> Dict[str, Any]:
    ns = "{http://schemas.android.com/apk/res/android}"
    tree = ET.parse(str(MANIFEST_PATH))
    root = tree.getroot()
    permissions = [el.attrib.get(f"{ns}name", "") for el in root.findall("uses-permission")]
    app_el = root.find("application")
    providers = []
    services = []
    if app_el is not None:
        for prov in app_el.findall("provider"):
            meta_res = ""
            for md in prov.findall("meta-data"):
                if md.attrib.get(f"{ns}name") == "android.support.FILE_PROVIDER_PATHS":
                    meta_res = md.attrib.get(f"{ns}resource", "")
            providers.append({
                "name": prov.attrib.get(f"{ns}name", ""),
                "authorities": prov.attrib.get(f"{ns}authorities", ""),
                "resource": meta_res,
            })
        for svc in app_el.findall("service"):
            services.append(svc.attrib.get(f"{ns}name", ""))

    fp_tree = ET.parse(str(FILE_PATHS_XML))
    fp_root = fp_tree.getroot()
    cache_paths = [
        {"name": el.attrib.get("name", ""), "path": el.attrib.get("path", "")}
        for el in fp_root.findall("cache-path")
    ]
    return {
        "permissions": permissions,
        "providers": providers,
        "services": services,
        "cachePaths": cache_paths,
        "usesCleartextTraffic": app_el.attrib.get(f"{ns}usesCleartextTraffic", "") if app_el is not None else "",
    }


def inspect_publish_update_ps1(path: Path = PUBLISH_SCRIPT_PATH) -> Dict[str, Any]:
    text = path.read_text(encoding="utf-8", errors="replace")
    return {
        "raw": text,
        "incrementsVersionCode": bool(re.search(r"\$nextCode\s*=\s*\[int\]\$Matches\[1\]\s*\+\s*1", text)),
        "updatesVersionName": "versionName =" in text,
        "setsGradleHome": r'GRADLE_USER_HOME = "D:\.gradle"' in text,
        "runsAssembleAndTest": "assembleDebug testDebugUnitTest" in text,
        "usesInstallReplace": "install -r" in text,
        "usesUninstall": bool(re.search(r"\badb\b.*\buninstall\b", text, re.IGNORECASE)),
        "filtersEmulators": ("127\\.0\\.0\\.1:" in text and "emulator-" in text),
        "createsGhRelease": "gh release create" in text,
    }


def read_build_gradle_metadata() -> Dict[str, Any]:
    text = BUILD_GRADLE_PATH.read_text(encoding="utf-8", errors="replace")
    app_id_m = re.search(r'applicationId\s*=\s*"([^"]+)"', text)
    vc_m = re.search(r"versionCode\s*=\s*(\d+)", text)
    vn_m = re.search(r'versionName\s*=\s*"([^"]+)"', text)
    meta_json = {}
    if APK_METADATA_PATH.is_file():
        import json
        meta_json = json.loads(APK_METADATA_PATH.read_text(encoding="utf-8", errors="replace"))
    return {
        "applicationId": app_id_m.group(1) if app_id_m else "",
        "versionCode": int(vc_m.group(1)) if vc_m else 0,
        "versionName": vn_m.group(1) if vn_m else "",
        "outputMetadata": meta_json,
    }


def run_gradle_unit_tests_once(force: bool = False) -> Dict[str, Any]:
    """Run `./gradlew.bat testDebugUnitTest --console=plain` ONCE per run (never assembleDebug)."""
    global _GRADLE_RESULT_CACHE
    if _GRADLE_RESULT_CACHE is not None and not force:
        return _GRADLE_RESULT_CACHE

    env = os.environ.copy()
    env["GRADLE_USER_HOME"] = str(GRADLE_HOME)
    env.setdefault(
        "GRADLE_OPTS",
        "-Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=7897 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7897",
    )
    proc = subprocess.run(
        ["cmd.exe", "/c", str(GRADLEW_PATH), "testDebugUnitTest", "--console=plain"],
        cwd=str(REPO_ROOT),
        env=env,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=300,
    )

    xml_dir = REPO_ROOT / "app" / "build" / "test-results" / "testDebugUnitTest"
    test_suites: List[Dict[str, Any]] = []
    if xml_dir.is_dir():
        for xml_file in sorted(xml_dir.glob("TEST-*.xml")):
            try:
                root = ET.parse(str(xml_file)).getroot()
                test_suites.append({
                    "name": root.attrib.get("name", xml_file.stem),
                    "tests": int(root.attrib.get("tests", "0")),
                    "failures": int(root.attrib.get("failures", "0")),
                    "errors": int(root.attrib.get("errors", "0")),
                    "skipped": int(root.attrib.get("skipped", "0")),
                })
            except Exception:
                continue

    result = {
        "returncode": proc.returncode,
        "stdout": proc.stdout or "",
        "stderr": proc.stderr or "",
        "suites": test_suites,
    }
    _GRADLE_RESULT_CACHE = result
    return result
