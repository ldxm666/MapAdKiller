#!/usr/bin/env python3
"""Build the universal signed Non-Root Hot-Update Payload APK (`Mapadkiller-payload-v<ver>.apk`).

Compiles ALL three map adapters (`org.navkit.geoassist`, `org.navkit.bgeo`, `org.navkit.tgeo`)
plus shared `org.navkit.core` + `Floating*` + `PayloadRuntimeEntry` + `res/raw/default_config.json`
and drawables, while EXCLUDING standalone-only components (`MainActivity`, `EmbeddedSettings`,
`Pager`, `Backdrop`, `SettingsTile`, `DesktopAlias`), ALL 5 Root SystemUI hook files, and ALL
native `.so` libraries (native libs stay in the installed bootstrap shell APK).

Because `ChildFirstPayloadClassLoader` delegates `kotlin.*` and `io.github.libxposed.*`
parent-first to the bootstrap shell APK, those jars are passed to `d8` as `--lib` (never
re-dexed), keeping the universal signed payload compact (~1–2 MB) so one artifact updates
all 4 Non-Root embedded hosts (Amap CN, Amap Play, Baidu, Tencent) without reinstalling.

Usage:
  python tools/build_payload.py --Java D:/JDK/bin/java.exe --Javac D:/JDK/bin/javac.exe \\
      --Jar D:/JDK/bin/jar.exe --AndroidSdk C:/AndroidSDK --BuildToolsVersion 35.0.0
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import sys
import tempfile
import zipfile
from pathlib import Path

from build_nonroot import dex_definitions
from build_variant import (
    APP,
    NONROOT_BANNED_CORE,
    ROOT,
    SHARED_STUBS,
    STUB_DIR,
    drop_component,
    find_source,
    kotlin_toolchain,
    resolve_ks_secret,
    run,
    sdk_build_tools,
    sha256,
    tool,
)

OFFICIAL_CERT_SHA256 = "d22c658646a73aa151b19577b2e6e7ae8b981bb0ddca77ddc719648fe50dd51f"
ABI_EPOCH = 1

PAYLOAD_DROP_CORE = {
    "MainActivity.kt",
    "EmbeddedSettings.kt",
    "Pager.kt",
    "Backdrop.kt",
    "SystemUiCrashGuard.kt",
    "SystemUiDexHelper.kt",
    "HyperOsSystemUiHook.kt",
    "ColorOsFluidCloudHook.kt",
    "SystemUiIslandHook.kt",
    "NavigationOverlay.kt",
    "NavigationHostWindow.kt",
}

PAYLOAD_DROP_AMAP = {
    "SettingsTile.kt",
    "CaptureReportReceiver.kt",
}

PAYLOAD_REQUIRED_DESCRIPTORS = (
    b"Lorg/navkit/core/PayloadRuntimeEntry;",
    b"Lorg/navkit/core/PayloadUpdater;",
    b"Lorg/navkit/core/FloatingPanel;",
    b"Lorg/navkit/core/FloatingHooks;",
    b"Lorg/navkit/core/IslandCapability;",
    b"Lorg/navkit/core/HyperIslandPayload;",
    b"Lorg/navkit/core/LiveUpdateCompat;",
    b"Lorg/navkit/core/NativeIslandRemoteViews;",
    b"Lorg/navkit/core/ColorOsFluidCloudAdapter;",
    b"Lorg/navkit/geoassist/AmapHooks;",
    b"Lorg/navkit/bgeo/BaiduHooks;",
    b"Lorg/navkit/tgeo/TmapAds;",
)

PAYLOAD_SCOPE_PACKAGES = (
    "com.autonavi.minimap",
    "com.baidu.BaiduMap",
    "com.tencent.map",
)


def read_default_version() -> tuple[str, int]:
    version_src = APP / "src/org/navkit/core"
    version_path = next(
        (p for p in (version_src / "Version.kt", version_src / "Version.java") if p.exists()),
        version_src / "Version.kt",
    )
    text = version_path.read_text(encoding="utf-8")
    name = re.search(r'NAME\s*=\s*"([^"]+)"', text).group(1)
    code = int(re.search(r'CODE\s*=\s*(\d+)', text).group(1))
    return name, code


def dex_order(p: Path) -> tuple[int, str]:
    m = re.fullmatch(r"classes(\d*)\.dex", p.name)
    return (int(m.group(1)) if m and m.group(1) else 1, p.name)


# Local imports have no server manifest. Bind compatibility data to the signed APK itself.
PAYLOAD_INFO = "META-INF/xposed/payload.json"


def payload_info(version_name: str, version_code: int, min_shell_code: int) -> dict:
    return {
        "package": "org.navkit.geoassist",
        "versionName": version_name,
        "versionCode": version_code,
        "abiEpoch": ABI_EPOCH,
        "minShellCode": min_shell_code,
    }


def stage_payload_sources(dest: Path, version_name: str, version_code: int, min_shell_code: int) -> dict:
    """Copy app/ into dest, prune Root/standalone files, drop native libs, and rewrite metadata."""
    shutil.copytree(
        APP,
        dest,
        dirs_exist_ok=True,
        ignore=shutil.ignore_patterns("build", "dist", "debug.keystore"),
    )

    src = dest / "src"
    removed = []
    stubbed = []

    for folder, names in (
        ("org/navkit/core", PAYLOAD_DROP_CORE),
        ("org/navkit/geoassist", PAYLOAD_DROP_AMAP),
    ):
        for name in sorted(names):
            f = find_source(src / folder, name)
            if f is not None:
                removed.append(f.relative_to(src).as_posix())
                f.unlink()

    # Keep no-op stubs for MainActivity / EmbeddedSettings referenced by shared classes.
    for rel in SHARED_STUBS:
        f = src / rel
        twin = f.with_suffix(".kt")
        if twin.exists():
            removed.append(twin.relative_to(src).as_posix())
            twin.unlink()
        f.parent.mkdir(parents=True, exist_ok=True)
        f.write_text((STUB_DIR / rel).read_text(encoding="utf-8"), encoding="utf-8")
        stubbed.append(rel)

    # Update Version.kt inside the staged payload copy when overrides are supplied.
    ver_file = find_source(src / "org/navkit/core", "Version.kt")
    if ver_file is not None:
        vtext = ver_file.read_text(encoding="utf-8")
        vtext = re.sub(r'(NAME\s*=\s*")[^"]+(")', rf"\g<1>{version_name}\2", vtext)
        vtext = re.sub(r'(CODE\s*=\s*)\d+', rf"\g<1>{version_code}", vtext)
        ver_file.write_text(vtext, encoding="utf-8")

    # Remove all native libraries from the staged libs/ tree (shell APK owns all .so files).
    for abi_dir in ("arm64-v8a", "armeabi-v7a", "x86", "x86_64"):
        d = dest / "libs" / abi_dir
        if d.is_dir():
            shutil.rmtree(d)

    # Narrow scope.list strictly to the 3 map packages (never com.android.systemui).
    scope_file = dest / "META-INF" / "xposed" / "scope.list"
    scope_file.write_bytes(("\n".join(PAYLOAD_SCOPE_PACKAGES) + "\n").encode("utf-8"))

    # Payload APK contains no native libraries; remove native_init.list from payload metadata.
    native_init = dest / "META-INF" / "xposed" / "native_init.list"
    if native_init.exists():
        native_init.unlink()

    (dest / PAYLOAD_INFO).write_bytes(
        json.dumps(payload_info(version_name, version_code, min_shell_code)).encode("utf-8")
    )

    # Rewrite module.prop with exact payload version.
    prop_path = dest / "META-INF" / "xposed" / "module.prop"
    if prop_path.exists():
        prop_lines = []
        for line in prop_path.read_text(encoding="utf-8").splitlines():
            if line.startswith("version="):
                line = f"version={version_name}"
            elif line.startswith("versionCode="):
                line = f"versionCode={version_code}"
            elif line.startswith("description="):
                line = "description=Mapadkiller universal non-root hot-update payload."
            prop_lines.append(line)
        prop_path.write_bytes(("\n".join(prop_lines) + "\n").encode("utf-8"))

    # Rewrite AndroidManifest.xml: update version + drop standalone/exported app components.
    manifest_path = dest / "AndroidManifest.xml"
    mtext = manifest_path.read_text(encoding="utf-8")
    mtext = re.sub(r'android:versionCode="\d+"', f'android:versionCode="{version_code}"', mtext)
    mtext = re.sub(r'android:versionName="[^"]*"', f'android:versionName="{version_name}"', mtext)
    mtext = mtext.replace('android:label="Mapadkiller"', 'android:label="Mapadkiller Payload"')

    drops = (
        ("activity-alias", ".DesktopAlias"),
        ("service", "org.navkit.geoassist.SettingsTile"),
        ("receiver", "org.navkit.geoassist.CaptureReportReceiver"),
        ("receiver", "org.navkit.bgeo.ReportReceiver"),
        ("receiver", "org.navkit.tgeo.ReportReceiver"),
    )
    for tag, name in drops:
        mtext, ok = drop_component(mtext, tag, name)
        if not ok:
            raise ValueError(f"payload manifest rewrite: <{tag} {name}> not found")
    if "SYSTEM_ALERT_WINDOW" in mtext:
        raise ValueError("payload manifest must not declare SYSTEM_ALERT_WINDOW")
    manifest_path.write_text(mtext, encoding="utf-8")

    return {"removed": sorted(removed), "stubbed": sorted(stubbed)}


def compile_and_sign_payload(
    staged: Path,
    out_apk: Path,
    java: Path,
    javac: Path,
    jar: Path,
    sdk: Path,
    build_tools: Path,
    module_keystore: Path,
    module_password_env: str,
) -> dict:
    aj = sdk / "platforms" / "android-34" / "android.jar"
    if not aj.exists():
        raise ValueError(f"android.jar not found: {aj}")

    libs = staged / "libs"
    build = staged / "build"
    for sub in ("stubs", "classes", "dex", "out"):
        (build / sub).mkdir(parents=True, exist_ok=True)

    # 1) Compile compile-only stubs (never packaged)
    stub_java = sorted(str(p) for p in (staged / "stub-src").rglob("*.java"))
    if stub_java:
        run([javac, "-encoding", "UTF-8", "-nowarn",
             "-source", "8", "-target", "8", "-bootclasspath", aj,
             "-d", build / "stubs", *stub_java])

    # 2) Compile Kotlin + Java payload sources
    stdlib = libs / "kotlin-stdlib-1.9.23.jar"
    api_jar = libs / "api-102.0.0.jar"
    service_jar = libs / "service-classes.jar"
    iface_jar = libs / "interface-102.0.0.jar"
    for req_jar in (stdlib, api_jar, service_jar, iface_jar):
        if not req_jar.exists():
            raise ValueError(f"required dependency missing: {req_jar}")

    kt_src = sorted(str(p) for p in (staged / "src").rglob("*.kt"))
    java_src = sorted(str(p) for p in (staged / "src").rglob("*.java"))
    cp = os.pathsep.join([str(aj), str(api_jar), str(service_jar), str(iface_jar), str(stdlib)])

    if kt_src:
        _, kotlin_cp = kotlin_toolchain()
        run([java, "-cp", kotlin_cp, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
             "-no-stdlib", "-no-reflect", "-nowarn", "-jvm-target", "1.8",
             "-classpath", cp, "-d", build / "classes", *kt_src, *java_src])
    if java_src:
        run([javac, "-encoding", "UTF-8", "-nowarn", "--release", "8",
             "-classpath", cp + os.pathsep + str(build / "classes"),
             "-d", build / "classes", *java_src])

    # 3) Dex ONLY org.navkit.* classes (kotlin-stdlib & libxposed live parent-first in shell APK)
    run([jar, "-cf", build / "classes.jar", "-C", build / "classes", "."])
    run([tool(build_tools, "d8"), "--min-api", "26",
         "--lib", aj, "--lib", api_jar, "--lib", service_jar, "--lib", iface_jar, "--lib", stdlib,
         "--output", build / "dex", build / "classes.jar"])

    # 4) Resources + manifest
    run([tool(build_tools, "aapt2"), "compile", "--dir", staged / "res", "-o", build / "res.zip"])
    run([tool(build_tools, "aapt2"), "link", "-o", build / "out" / "payload.apk",
         "--manifest", staged / "AndroidManifest.xml", "-I", aj,
         "--min-sdk-version", "26", "--target-sdk-version", "34", build / "res.zip"])

    # 5) Pack classes*.dex + META-INF/xposed/* (strictly ZERO .so files)
    dex_files = sorted((build / "dex").glob("classes*.dex"), key=dex_order)
    if not dex_files:
        raise ValueError("d8 produced no classes*.dex for payload")
    dex_names = [p.name for p in dex_files]
    expected_dex = ["classes.dex"] + [f"classes{i}.dex" for i in range(2, len(dex_names) + 1)]
    if dex_names != expected_dex:
        raise ValueError(f"unexpected dex set from d8: {dex_names}")

    with zipfile.ZipFile(build / "out" / "payload.apk", "a", zipfile.ZIP_DEFLATED) as z:
        for dex in dex_files:
            z.write(dex, dex.name)
        for meta in sorted((staged / "META-INF").rglob("*")):
            if meta.is_file():
                z.write(meta, meta.relative_to(staged).as_posix())

    # 6) 16KB zipalign + v1/v2/v3 sign with official release keystore (never print credentials!)
    run([tool(build_tools, "zipalign"), "-P", "16", "-f", "4",
         build / "out" / "payload.apk", build / "out" / "payload-aligned.apk"])
    run([tool(build_tools, "zipalign"), "-c", "-P", "16", "4", build / "out" / "payload-aligned.apk"])

    ks = module_keystore.resolve()
    if not ks.exists():
        raise ValueError(f"module keystore missing: {ks}")
    resolve_ks_secret(module_password_env)

    out_apk.parent.mkdir(parents=True, exist_ok=True)
    run([tool(build_tools, "apksigner"), "sign",
         "--ks", ks,
         "--ks-pass", f"env:{module_password_env}",
         "--key-pass", f"env:{module_password_env}",
         "--min-sdk-version", "21",
         "--alignment-preserved", "--lib-page-alignment", "16384",
         "--v1-signing-enabled", "true",
         "--v2-signing-enabled", "true",
         "--v3-signing-enabled", "true",
         "--out", out_apk,
         build / "out" / "payload-aligned.apk"])

    return {"dexNames": dex_names}


def verify_payload(
    apk: Path,
    build_tools: Path,
    expected_version_name: str,
    expected_version_code: int,
    min_shell_code: int,
    download_url: str,
    notes: str,
) -> dict:
    """Built-in static verifier for the signed universal payload APK."""
    verify_out = run([
        tool(build_tools, "apksigner"), "verify", "--verbose",
        "--min-sdk-version", "21", "--print-certs", apk,
    ])
    for scheme in ("v1", "v2", "v3"):
        if not re.search(rf"Verified using {scheme} scheme[^\n]*: true", verify_out):
            raise ValueError(f"payload APK missing verified {scheme} signature")

    cert_match = re.search(r"Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]{64})", verify_out)
    if not cert_match:
        raise ValueError("unable to read Signer #1 certificate SHA-256 from apksigner")
    cert_sha256 = cert_match.group(1).lower()
    if cert_sha256 != OFFICIAL_CERT_SHA256:
        raise ValueError(f"payload signing cert mismatch: got {cert_sha256}, expected {OFFICIAL_CERT_SHA256}")

    run([tool(build_tools, "zipalign"), "-c", "-P", "16", "4", apk])

    badging_out = run([tool(build_tools, "aapt2"), "dump", "badging", apk])
    m = re.search(r"^package: name='([^']+)' versionCode='([^']+)' versionName='([^']*)'", badging_out, re.M)
    if not m:
        raise ValueError("unable to parse payload APK badging")
    pkg, vcode, vname = m.group(1), int(m.group(2)), m.group(3)
    if pkg != "org.navkit.geoassist":
        raise ValueError(f"unexpected payload package: {pkg}")
    if vcode != expected_version_code or vname != expected_version_name:
        raise ValueError(
            f"payload version mismatch: got {vname}/{vcode}, expected {expected_version_name}/{expected_version_code}"
        )

    perms_out = run([tool(build_tools, "aapt2"), "dump", "permissions", apk])
    if "android.permission.SYSTEM_ALERT_WINDOW" in perms_out:
        raise ValueError("payload APK must NEVER declare SYSTEM_ALERT_WINDOW")

    with zipfile.ZipFile(apk) as z:
        names = z.namelist()
        if names.count(PAYLOAD_INFO) != 1 or json.loads(z.read(PAYLOAD_INFO)) != payload_info(vname, vcode, min_shell_code):
            raise ValueError("signed offline payload metadata mismatch")
        so_entries = [n for n in names if n.endswith(".so")]
        if so_entries:
            raise ValueError(f"payload APK must contain ZERO .so files, found: {so_entries}")

        scope_lines = [
            s.strip() for s in z.read("META-INF/xposed/scope.list").decode("utf-8").splitlines()
            if s.strip() and not s.lstrip().startswith("#")
        ]
        if "com.android.systemui" in scope_lines:
            raise ValueError("payload scope.list must NEVER include com.android.systemui")

        dex_entries = sorted((n for n in names if re.fullmatch(r"classes\d*\.dex", n)),
                             key=lambda n: dex_order(Path(n)))
        if not dex_entries:
            raise ValueError("payload APK has no classes*.dex")
        dex_bytes = sum(z.getinfo(n).file_size for n in dex_entries)
        defined_classes = set()
        for n in dex_entries:
            defined_classes.update(dex_definitions(z.read(n)))

    missing_req = [r.decode() for r in PAYLOAD_REQUIRED_DESCRIPTORS if r.decode() not in defined_classes]
    if missing_req:
        raise ValueError(f"payload DEX missing required descriptors: {missing_req}")

    found_banned = [b.decode() for b in NONROOT_BANNED_CORE if b.decode() in defined_classes]
    if found_banned:
        raise ValueError(f"payload DEX contains banned Root/overlay descriptors: {found_banned}")

    file_size = apk.stat().st_size
    file_sha256 = sha256(apk)
    url = download_url or f"https://github.com/OWNER/REPO/releases/download/v{vname}/{apk.name}"

    return {
        "file": apk.name,
        "path": str(apk),
        "package": pkg,
        "versionName": vname,
        "versionCode": vcode,
        "size": file_size,
        "sha256": file_sha256,
        "certSha256": cert_sha256,
        "abiEpoch": ABI_EPOCH,
        "minShellCode": min_shell_code,
        "scope": scope_lines,
        "dexEntries": dex_entries,
        "dexBytes": dex_bytes,
        "nativeEntries": [],
        "staticVerificationPassed": True,
        "versionJsonSnippet": {
            "payload": {
                "versionCode": vcode,
                "versionName": vname,
                "minShellCode": min_shell_code,
                "abiEpoch": ABI_EPOCH,
                "url": url,
                "sha256": file_sha256,
                "bytes": file_size,
                "notes": notes or f"Hot-update payload v{vname}",
            }
        },
    }


def main() -> int:
    default_name, default_code = read_default_version()
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--Version", default=default_name, help=f"payload versionName (default: {default_name})")
    ap.add_argument("--VersionCode", type=int, default=default_code,
                    help=f"payload versionCode (default: {default_code})")
    ap.add_argument("--MinShellCode", type=int, default=default_code,
                    help=f"minimum compatible bootstrap shell versionCode (default: {default_code})")
    ap.add_argument("--OutputDirectory", type=Path, default=ROOT / "output")
    ap.add_argument("--ArtifactName", default=None,
                    help="override output filename (default: Mapadkiller-payload-v<Version>.apk)")
    ap.add_argument("--OutputReport", type=Path, default=None,
                    help="verification JSON path (default: output/payload-verification-<Version>.json)")
    ap.add_argument("--DownloadUrl", default="", help="URL to embed in versionJsonSnippet")
    ap.add_argument("--Notes", default="", help="release notes to embed in versionJsonSnippet")
    ap.add_argument("--Java", type=Path, default=Path(r"D:\JDK\bin\java.exe"))
    ap.add_argument("--Javac", type=Path, default=Path(r"D:\JDK\bin\javac.exe"))
    ap.add_argument("--Jar", type=Path, default=Path(r"D:\JDK\bin\jar.exe"))
    ap.add_argument("--AndroidSdk", type=Path,
                    default=next(
                        (p for p in (
                            Path(os.environ["ANDROID_SDK_ROOT"]) if os.environ.get("ANDROID_SDK_ROOT") else None,
                            Path(os.environ["ANDROID_HOME"]) if os.environ.get("ANDROID_HOME") else None,
                            Path(r"C:\AndroidSDK"),
                            Path(os.environ.get("LOCALAPPDATA", "")) / "Android" / "Sdk",
                        ) if p is not None and p.is_dir()),
                        Path(r"C:\AndroidSDK"),
                    ))
    ap.add_argument("--BuildToolsVersion", default="35.0.0")
    ap.add_argument("--ModuleKeystore", type=Path, default=ROOT / ".keys" / "module-release.jks")
    ap.add_argument("--ModulePasswordEnv", default="NAVKIT_MOD_KS_PASS")
    ap.add_argument("--KeepWork", action="store_true")
    args = ap.parse_args()

    if not args.Java.exists():
        args.Java = Path(shutil.which("java") or "java")
        args.Javac = Path(shutil.which("javac") or "javac")
        args.Jar = Path(shutil.which("jar") or "jar")

    sdk = args.AndroidSdk.resolve(strict=True)
    build_tools = sdk_build_tools(sdk, args.BuildToolsVersion)
    out_dir = args.OutputDirectory.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    artifact_name = args.ArtifactName or f"Mapadkiller-payload-v{args.Version}.apk"
    out_apk = out_dir / artifact_name
    report_path = (args.OutputReport or (out_dir / f"payload-verification-{args.Version}.json")).resolve()

    work = Path(tempfile.mkdtemp(prefix="nk-payload-", dir=out_dir if args.KeepWork else None))
    try:
        staged = work / "app"
        print(f"payload    : {artifact_name}")
        print(f"version    : {args.Version} ({args.VersionCode}), minShellCode={args.MinShellCode}, abiEpoch={ABI_EPOCH}")
        print(f"build-tools: {build_tools.name}\n")

        print("== 1/3 stage payload sources (zero SystemUI hooks, zero .so) ==")
        plan = stage_payload_sources(staged, args.Version, args.VersionCode, args.MinShellCode)
        print(f"  removed {len(plan['removed'])} files, stubbed {len(plan['stubbed'])} files")

        print("\n== 2/3 compile + d8 + aapt2 + zipalign + v1/v2/v3 sign ==")
        compile_and_sign_payload(
            staged,
            out_apk,
            args.Java,
            args.Javac,
            args.Jar,
            sdk,
            build_tools,
            args.ModuleKeystore,
            args.ModulePasswordEnv,
        )

        print("\n== 3/3 static verify + emit report ==")
        report = verify_payload(
            out_apk,
            build_tools,
            args.Version,
            args.VersionCode,
            args.MinShellCode,
            args.DownloadUrl,
            args.Notes,
        )
        report_path.parent.mkdir(parents=True, exist_ok=True)
        report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(f"  {report['file']}  {report['size']:,} B  dex {report['dexBytes']:,} B ({report['dexEntries']})")
        print(f"  sha256 {report['sha256']}")
        print(f"  cert   {report['certSha256']}")
        print(f"  report {report_path}")
    finally:
        if not args.KeepWork:
            shutil.rmtree(work, ignore_errors=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
