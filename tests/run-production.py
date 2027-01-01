#!/usr/bin/env python3
"""Run a separate test-only DEX against the actual module and embedded production APKs.

Does not install apps, change map preferences, enable framework scopes or load native hooks.
The same Android test mains are used by run-android.ps1. Use --PrepareOnly with
--BuildDirectory to export inputs without connecting to a device. ADB scratch files
are owned by a unique invocation directory and removed after the run. With --PayloadApk,
each embedded shell verifies and loads the supplied update, leaving the standalone suite unchanged.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import uuid
import zipfile

ROOT = Path(__file__).resolve().parent.parent
PREFIX = "org.navkit."
ENTRY = "assets/lspatch/modules/org.navkit.geoassist.apk"
AMAP = ["geoassist." + name + "Test" for name in (
    "AmapData", "AmapTaxiData", "AmapTaxiSkin", "AmapNaviScale", "AmapCruise", "AmapNavigationModes",
    "CfgStore", "AmapPlaceData", "AmapTabLayout", "AmapConfigRefresh", "AmapStartup", "AmapPoiCategory", "AmapSplash", "AmapHomeGeometry", "AmapToolOrder", "AmapCardRules", "AmapMapWidget")]
BAIDU = ["bgeo." + name + "Test" for name in (
    "BaiduMineCards", "BaiduConfigRefresh", "BaiduCacheIdentity", "BaiduLabelStyle", "BaiduNavigationModes",
    "BaiduTabRouting", "BaiduHomeReselect", "BaiduPanelLayout", "BaiduCommute", "BaiduPayment")]
TMAP = ["tgeo." + name + "Test" for name in (
    "TmapStateRecovery", "TmapHomeBanner", "TmapAnnotations", "TmapPanelLayout", "TmapPoiCategory", "TmapLiveTelemetry")]
COMMON = ["core.NativeLibraryCacheTest", "core.NavigationCardDataTest", "core.IslandRefactorTest", "core.PayloadHotUpdateTest"]
NAVIGATION_CORE = {"NavigationCardData", "NavigationPresentation", "NavigationArtwork",
                   "NavigationSymbols", "NavigationTelemetryHub",
                   "IslandCapability", "NativeIslandRemoteViews", "ColorOsFluidCloudAdapter",
                   "PayloadSignatureVerifier", "ChildFirstPayloadClassLoader",
                   "PayloadHostBridge", "PayloadBootstrap", "PayloadRuntimeEntry", "PayloadUpdater"}


def sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def command(args: list[str], timeout: int = 180) -> subprocess.CompletedProcess:
    return subprocess.run(list(map(str, args)), capture_output=True, text=True,
                          encoding="utf-8", errors="replace", timeout=timeout)


def checked(args: list[str], timeout: int = 180) -> str:
    result = command(args, timeout)
    if result.returncode:
        raise RuntimeError(f"{Path(str(args[0])).name} exit {result.returncode}:\n"
                           + result.stdout[-4000:] + result.stderr[-4000:])
    return result.stdout


def run_suite(adb: list[str], classpath: str, groups: list[str], payload: str | None = None):
    """One ADB shell per APK. Each class still gets its own app_process and exit code."""
    if not groups or len(groups) != len(set(groups)):
        raise RuntimeError("Missing or duplicate regression classes")
    tag = "NK_" + uuid.uuid4().hex
    payload_arg = " " + shlex.quote(payload) if payload else ""
    script = f"""export CLASSPATH={shlex.quote(classpath)}
for cls in {shlex.join(groups)}; do
    printf '{tag} BEGIN %s\\n' "$cls"
    app_process / {PREFIX}core.RegressionHarness "$cls"{payload_arg} </dev/null 2>&1
    rc=$?
    printf '\\n{tag} END %s %s\\n' "$cls" "$rc"
    [ "$rc" -eq 0 ] || exit "$rc"
done"""
    try:
        result = command(adb + ["shell", script])
    except subprocess.TimeoutExpired as error:
        # TimeoutExpired keeps partial output as bytes, even with text=True.
        stdout = (error.stdout or b"").decode("utf-8", "replace")
        stderr = (error.stderr or b"").decode("utf-8", "replace")
        result = subprocess.CompletedProcess(error.cmd, 124, stdout, f"{stderr}\nADB suite timed out after {error.timeout}s")
    lines = iter(result.stdout.splitlines())
    for index, cls in enumerate(groups):
        first = next(lines, "")
        output = []
        code = None
        if first == f"{tag} BEGIN {cls}":
            for line in lines:
                if line.startswith(tag):
                    end = re.fullmatch(rf"{tag} END {re.escape(cls)} (\d+)", line)
                    if end:
                        code = int(end.group(1))
                    break
                output.append(line)
        else:
            output.append(first)
        markers = [line for line in output if line.startswith("REGRESSION_OK ")]
        if code is None:
            code = result.returncode or 1
            output.append(f"Missing or out-of-order batch boundary for {cls}")
        elif code == 0 and markers != ["REGRESSION_OK " + cls]:
            output.append(f"Expected one exact success marker for {cls}")
        elif code == 0 and index == len(groups) - 1:
            if result.returncode or any(lines):
                code = result.returncode or 1
                output.append("ADB failed or produced unexpected data after the final result")
        passed = code == 0 and markers == ["REGRESSION_OK " + cls]
        if not passed or index == len(groups) - 1:
            if result.stderr:
                output.append(result.stderr)
        yield {"class": cls, "exitCode": code, "passed": passed, "output": "\n".join(output)}
        if not passed:
            return


def test_dex(args, work: Path) -> Path:
    """Compile outside tests/build when a source build directory was supplied."""
    android = args.AndroidSdk / "platforms/android-34/android.jar"
    jars = ROOT / "tests/build"
    if args.BuildDirectory:
        jars = work
        classes = work / "classes"
        classes.mkdir()
        build = args.BuildDirectory / "build"
        libs = ROOT / "app/libs"
        dependencies = [android, build / "classes.jar", build / "stubs", libs / "service-classes.jar",
                        libs / "interface-102.0.0.jar", libs / "kotlin-stdlib-1.9.23.jar"]
        checked([args.Java.with_name("javac"), "-J-Duser.language=en", "-encoding", "UTF-8", "--release", "8",
                 "-classpath", os.pathsep.join(map(str, dependencies)), "-d", classes,
                 *sorted((ROOT / "tests").glob("*.java"))])
        for source, name in ((classes, "tests.jar"), (build / "stubs", "api-test.jar")):
            checked([args.Java.with_name("jar"), "-cf", jars / name, "-C", source, "."])
    dest = work / "dex"
    dest.mkdir()
    tools = args.AndroidSdk / "build-tools" / args.BuildToolsVersion
    checked([args.Java, "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8",
             "--min-api", "26", "--lib", android, "--output", dest, jars / "tests.jar", jars / "api-test.jar"])
    if len(list(dest.glob("classes*.dex"))) != 1:
        raise RuntimeError("Expected a single test-only DEX")
    return (dest / "classes.dex").rename(work / "tests.dex")


def prepare_inputs(args, work: Path):
    sys.path.insert(0, str(ROOT / "tools"))
    from build_nonroot import dex_definitions
    tests = test_dex(args, work)
    test_definitions = dex_definitions(tests.read_bytes())
    full_tests = re.findall(r"'(" + re.escape(PREFIX) + r"[\w.]+Test)'",
                            (ROOT / "tests/run-android.ps1").read_text(encoding="utf-8-sig"))
    variants = {"module": full_tests}
    shutil.copyfile(args.ModuleApk, work / "module.apk")
    inputs = [("amap-cn", args.AmapApk, AMAP), ("baidu", args.BaiduApk, BAIDU),
              ("tencent", args.TencentApk, TMAP)]
    if args.AmapPlayDirectory is not None:
        inputs.insert(1, ("amap-play", args.AmapPlayDirectory / "base.apk", AMAP))
    for name, apk, groups in inputs:
        with zipfile.ZipFile(apk) as archive:
            (work / (name + ".apk")).write_bytes(archive.read(ENTRY))
        variants[name] = [PREFIX + g for g in groups + COMMON]
    manifest = {"testDexSha256": sha(tests.read_bytes()), "variants": {}}
    def inspect_apk(name: str):
        path = work / (name + ".apk")
        with zipfile.ZipFile(path) as archive:
            bad = archive.testzip()
            if bad:
                raise RuntimeError(f"Invalid ZIP payload {name}: {bad}")
            dex, definitions = {}, set()
            for entry in sorted(archive.namelist()):
                if re.fullmatch(r"classes(?:\d+)?\.dex", entry):
                    data = archive.read(entry)
                    dex[entry] = sha(data)
                    definitions.update(dex_definitions(data))
            if not dex:
                raise RuntimeError(f"No production DEX in {name}")
            overlap = test_definitions & definitions
            if overlap:
                raise RuntimeError(f"Test DEX shadows production classes in {name}: {sorted(overlap)}")
            missing = sorted(cls for cls in NAVIGATION_CORE if f"Lorg/navkit/core/{cls};" not in definitions)
            if missing:
                raise RuntimeError(f"Missing production navigation classes in {name}: {missing}")
        return {"moduleSha256": sha(path.read_bytes()), "dexSha256": dex}

    if args.PayloadApk:
        shutil.copyfile(args.PayloadApk, work / "payload.apk")
        manifest["payload"] = inspect_apk("payload")
    for name, groups in variants.items():
        if not groups or len(groups) != len(set(groups)):
            raise RuntimeError(f"Missing or duplicate regression classes in {name}")
        for cls in [PREFIX + "core.RegressionHarness", *groups]:
            if "L" + cls.replace(".", "/") + ";" not in test_definitions:
                raise RuntimeError(f"Missing {cls} in test-only DEX")
        row = {**inspect_apk(name), "groups": groups}
        if args.PayloadApk and name != "module":
            row["payloadSha256"] = manifest["payload"]["moduleSha256"]
        manifest["variants"][name] = row
    rows = manifest["variants"]
    if "amap-play" in rows and rows["amap-play"]["dexSha256"] != rows["amap-cn"]["dexSha256"]:
        raise RuntimeError("Domestic and Play feature DEX differ")
    return manifest


def export_inputs(work: Path, manifest: dict, output: Path) -> None:
    """Export a snapshot for another runner. This is never a pass report."""
    target = Path(tempfile.mkdtemp(prefix="inputs-", dir=output))
    suite = [f"{name} {group}\n" for name, row in manifest["variants"].items() for group in row["groups"]]
    (target / "suite.txt").write_bytes("".join(suite).encode("utf-8"))
    (target / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    for file in ["tests.dex", *(name + ".apk" for name in manifest["variants"])]:
        shutil.copyfile(work / file, target / file)
    if "payload" in manifest:
        shutil.copyfile(work / "payload.apk", target / "payload.apk")
    files = sorted(target.iterdir())
    with zipfile.ZipFile(target / "inputs.zip", "w", zipfile.ZIP_DEFLATED) as bundle:
        for file in files:
            bundle.write(file, file.name)
    print(f"Prepared {len(suite)} groups in {target}. No device tests executed.")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ModuleApk", type=Path, required=True)
    parser.add_argument("--PayloadApk", type=Path, help="Test this signed hot update inside each embedded shell")
    parser.add_argument("--AmapApk", type=Path, required=True)
    parser.add_argument("--AmapPlayDirectory", type=Path, required=False, default=None)
    parser.add_argument("--BaiduApk", type=Path, required=True)
    parser.add_argument("--TencentApk", type=Path, required=True)
    parser.add_argument("--Adb", default="adb")
    parser.add_argument("--Serial")
    parser.add_argument("--PrepareOnly", action="store_true", help="Export test inputs without accessing a device")
    parser.add_argument("--BuildDirectory", type=Path, help="Recompile Java tests using this module build")
    java = Path(os.environ["JAVA_HOME"]) / "bin/java" if os.getenv("JAVA_HOME") else Path("java")
    parser.add_argument("--Java", type=Path, default=java)
    parser.add_argument("--AndroidSdk", type=Path, required=True)
    parser.add_argument("--BuildToolsVersion", default="35.0.0")
    parser.add_argument("--OutputDirectory", type=Path, default=ROOT / "tests/build/production")
    args = parser.parse_args()
    if not args.PrepareOnly and not args.Serial:
        parser.error("--Serial is required unless using --PrepareOnly")
    if args.PrepareOnly and not args.BuildDirectory:
        parser.error("--PrepareOnly requires --BuildDirectory for a fresh test-only DEX")
    args.OutputDirectory.mkdir(parents=True, exist_ok=True)
    if args.PrepareOnly:
        with tempfile.TemporaryDirectory(prefix="nk-production-") as tmp:
            work = Path(tmp)
            export_inputs(work, prepare_inputs(args, work), args.OutputDirectory)
        return 0
    report_path = args.OutputDirectory / "production-regression.json"
    report = {"serial": args.Serial, "variants": {}, "allPassed": False,
              "limitations": "Production DEX regression; not framework injection or vendor UI acceptance."}
    adb = [args.Adb, "-s", args.Serial]
    remote = "/data/local/tmp/nk-production-" + uuid.uuid4().hex[:12]
    remote_created = False
    remote_files: list[str] = []
    try:
        with tempfile.TemporaryDirectory(prefix="nk-production-") as tmp:
            work = Path(tmp)
            manifest = prepare_inputs(args, work)
            report["testDexSha256"] = manifest["testDexSha256"]
            checked(adb + ["get-state"])
            checked(adb + ["shell", "mkdir", remote])
            remote_created = True
            test_remote = remote + "/tests.dex"
            remote_files.append(test_remote)
            checked(adb + ["push", str(work / "tests.dex"), test_remote])
            payload_remote = None
            if "payload" in manifest:
                report["payload"] = manifest["payload"]
                payload_remote = remote + "/payload.apk"
                remote_files.append(payload_remote)
                checked(adb + ["push", str(work / "payload.apk"), payload_remote])
                checked(adb + ["shell", "chmod", "444", test_remote, payload_remote])
            for name, data in manifest["variants"].items():
                apk = work / (name + ".apk")
                groups = data["groups"]
                row = {"moduleSha256": data["moduleSha256"], "dexSha256": data["dexSha256"], "tests": []}
                if "payloadSha256" in data:
                    row["payloadSha256"] = data["payloadSha256"]
                report["variants"][name] = row
                apk_remote = remote + "/" + name + ".apk"
                remote_files.append(apk_remote)
                checked(adb + ["push", str(apk), apk_remote])
                print(f"Running {name}: {len(groups)} regressions", flush=True)
                update = payload_remote if "payloadSha256" in row else None
                for test in run_suite(adb, test_remote + ":" + apk_remote, groups, update):
                    row["tests"].append(test)
                    print(f"{name} {test['class'].rsplit('.', 1)[-1]} exit={test['exitCode']} "
                          + ("PASS" if test["passed"] else "FAIL"), flush=True)
                    report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
                    if not test["passed"]:
                        raise RuntimeError(f"{name} {test['class']} failed:\n" + test["output"][-6000:])
            if "amap-play" in report["variants"]:
                report["amapCnPlayDexIdentical"] = (report["variants"]["amap-cn"]["dexSha256"]
                                                     == report["variants"]["amap-play"]["dexSha256"])
                if not report["amapCnPlayDexIdentical"]:
                    raise RuntimeError("Domestic and Play feature DEX differ")
                print("PASS all production variants; CN/Play feature DEX identical", flush=True)
            else:
                print("PASS all production variants", flush=True)
            report["allPassed"] = True
    except Exception as error:
        report["error"] = str(error)
        print("FAIL " + str(error), flush=True)
        return 1
    finally:
        report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        if remote_created:
            cleanup = ("rm -f " + shlex.join(remote_files) + " && " if remote_files else "") + "rmdir " + remote
            try:
                checked(adb + ["shell", cleanup], timeout=15)
            except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
                print(f"Warning: could not clean {remote}: {error}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
