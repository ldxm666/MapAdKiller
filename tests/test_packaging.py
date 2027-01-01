import io
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
from repack_install_compat import ORIGIN, align_descriptor_flags, payloads, repack
from module_prune import source_path, MODULE_DROP, KEEP_GUARD
import build_variant


class PackagingTest(unittest.TestCase):
    def test_embedded_revision_updates_only_copied_version(self):
        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "Version.kt"
            src = build_variant.APP / "src/org/navkit/core/Version.kt"
            original = src.read_bytes()
            dest.write_bytes(original)
            build_variant.rewrite_embedded_version(dest, "2.4.4-r1", 24409)
            updated = dest.read_text(encoding="utf-8")
            for field in ("NAME", "LABEL"):
                self.assertIn(f'const val {field} = "2.4.4-r1"', updated)
            self.assertIn("const val CODE = 24409", updated)
            self.assertEqual(src.read_bytes(), original)
            for name, code in (('2"bad', 1), ("2", 0), ("2", 2100000001)):
                with self.assertRaises(ValueError):
                    build_variant.rewrite_embedded_version(dest, name, code)
            dest.write_text(updated.replace("const val LABEL", "const val TITLE"), encoding="utf-8")
            with self.assertRaises(ValueError):
                build_variant.rewrite_embedded_version(dest, "2.4.4-r2", 24410)

    def test_baidu_descriptor_mismatch_keeps_payload(self):
        class Stream(io.BytesIO):
            def seekable(self): return False
            def seek(self, *args): raise io.UnsupportedOperation()
        memory = Stream()
        with zipfile.ZipFile(memory, "w", zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("lib/arm64-v8a/native.so", b"payload" * 100)
        data = bytearray(memory.getvalue())
        central = data.index(b"PK\x01\x02")
        flags = struct.unpack_from("<H", data, central + 8)[0]
        self.assertTrue(flags & 8)
        struct.pack_into("<H", data, central + 8, flags & ~8)
        with tempfile.TemporaryDirectory() as tmp:
            source, output = Path(tmp) / "source.apk", Path(tmp) / "fixed.apk"
            source.write_bytes(data)
            before = payloads(source, standard=False)
            self.assertEqual(align_descriptor_flags(source, output), 1)
            self.assertEqual(source.read_bytes(), data)
            self.assertEqual(before, payloads(output, standard=True))
            with zipfile.ZipFile(output) as archive:
                self.assertEqual(archive.infolist()[0].flag_bits & 8, 8)

    def test_standard_archive_is_not_rewritten(self):
        with tempfile.TemporaryDirectory() as tmp:
            source, output = Path(tmp) / "source.apk", Path(tmp) / "unused.apk"
            with zipfile.ZipFile(source, "w") as archive: archive.writestr("a", b"ok")
            self.assertEqual(align_descriptor_flags(source, output), 0)
            self.assertFalse(output.exists())

    def test_kotlin_pruning_resolves_real_sources_and_keeps_shared_slider(self):
        root = Path(__file__).resolve().parents[1] / "app/src/org/navkit"
        for relative in KEEP_GUARD:
            self.assertTrue(Path(source_path(root, relative)).is_file(), relative)
        self.assertNotIn("core/GlassSlider.java", MODULE_DROP)
        self.assertIn("tgeo/TmapEntry.java", MODULE_DROP)

    def test_repack_normalizes_zip_aligns_16k_and_signs_v1_v2_v3(self):
        root = Path(__file__).resolve().parents[1]
        env_file = root / ".keys" / "local.env"
        ks = root / ".keys" / "host-embed.jks"
        sdk = next(
            (p for p in (
                Path(os.environ["ANDROID_SDK_ROOT"]) if os.environ.get("ANDROID_SDK_ROOT") else None,
                Path(os.environ["ANDROID_HOME"]) if os.environ.get("ANDROID_HOME") else None,
                Path(os.environ.get("LOCALAPPDATA", "")) / "Android" / "Sdk",
                Path(r"C:\AndroidSDK"),
            ) if p is not None and (p / "build-tools" / "35.0.0").is_dir()),
            Path(os.environ.get("LOCALAPPDATA", "")) / "Android" / "Sdk",
        )
        bt = sdk / "build-tools" / "35.0.0"
        platform_jar = next(
            (p for p in (
                sdk / "platforms" / "android-35" / "android.jar",
                sdk / "platforms" / "android-34" / "android.jar",
            ) if p.is_file()),
            None,
        )
        apksigner_jar = bt / "lib" / "apksigner.jar"
        zipalign_bin = bt / ("zipalign.exe" if os.name == "nt" else "zipalign")
        if not (ks.is_file() and env_file.is_file() and apksigner_jar.is_file() and zipalign_bin.is_file() and platform_jar):
            self.skipTest("local signing environment or build-tools 35.0.0 missing")
        password = None
        for line in env_file.read_text(encoding="utf-8").splitlines():
            if line.startswith("NAVKIT_HOST_KS_PASS="):
                password = line.split("=", 1)[1].strip()
                break
        if not password:
            self.skipTest("NAVKIT_HOST_KS_PASS missing in .keys/local.env")
        old_pass = os.environ.get("NAVKIT_HOST_KS_PASS")
        os.environ["NAVKIT_HOST_KS_PASS"] = password
        try:
            java_bin = next(
                (p for p in (Path(r"D:\JDK\bin\java.exe"), Path(shutil.which("java") or "java")) if p.is_file()),
                Path(shutil.which("java") or "java"),
            )
            manifest = (
                '<?xml version="1.0" encoding="utf-8"?>'
                '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
                'package="com.example.compattest" android:versionCode="1" android:versionName="1.0">'
                '<uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34"/>'
                '<application/></manifest>'
            )
            with tempfile.TemporaryDirectory() as tmp:
                tdir = Path(tmp)
                mfile = tdir / "AndroidManifest.xml"
                res_dir = tdir / "res"
                res_zip = tdir / "res.zip"
                raw_apk = tdir / "raw.apk"
                signed_src = tdir / "src.apk"
                out_apk = tdir / "out.apk"
                out_full_apk = tdir / "out-full.apk"
                mfile.write_text(manifest, encoding="utf-8")
                (res_dir / "values").mkdir(parents=True)
                (res_dir / "values" / "strings.xml").write_text(
                    '<resources><string name="app_name">Compat</string></resources>', encoding="utf-8")
                subprocess.run([str(bt / ("aapt2.exe" if os.name == "nt" else "aapt2")),
                                "compile", "--dir", str(res_dir), "-o", str(res_zip)], check=True)
                subprocess.run([str(bt / ("aapt2.exe" if os.name == "nt" else "aapt2")),
                                "link", "-o", str(raw_apk), "--manifest", str(mfile),
                                "-I", str(platform_jar),
                                str(res_zip)], check=True)
                origin_buf = io.BytesIO()
                with zipfile.ZipFile(origin_buf, "w") as oz:
                    oz.writestr("assets/host_dup.bin", b"A" * 8192, compress_type=zipfile.ZIP_STORED)
                    oz.writestr("lib/arm64-v8a/libdummy.so", b"\x7fELF" + b"\x00" * 4096,
                                compress_type=zipfile.ZIP_STORED)
                with zipfile.ZipFile(raw_apk, "a") as zf:
                    zf.writestr(ORIGIN, origin_buf.getvalue(), compress_type=zipfile.ZIP_STORED)
                    zf.writestr("assets/host_dup.bin", b"A" * 8192, compress_type=zipfile.ZIP_STORED)
                    zf.writestr("assets/lspatch/config.json", b'{"useManager":false}', compress_type=zipfile.ZIP_DEFLATED)
                    zf.writestr("assets/lspatch/so/arm64-v8a/liblspatch.so", b"\x7fELF" + b"\x00" * 4096,
                                compress_type=zipfile.ZIP_DEFLATED)
                    zf.writestr("lib/arm64-v8a/libdummy.so", b"\x7fELF" + b"\x00" * 4096,
                                compress_type=zipfile.ZIP_STORED)
                    zf.writestr("lib/arm64-v8a/libdeflated.so", b"\x7fELF" + b"\x00" * 4096,
                                compress_type=zipfile.ZIP_DEFLATED)
                subprocess.run([str(java_bin), "-jar", str(apksigner_jar), "sign",
                                "--ks", str(ks), "--ks-pass", "env:NAVKIT_HOST_KS_PASS",
                                "--key-pass", "env:NAVKIT_HOST_KS_PASS",
                                "--v2-signing-enabled", "true", "--v3-signing-enabled", "false",
                                "--out", str(signed_src), str(raw_apk)], check=True)
                # 1) Default slim_outer=True prunes duplicate outer host assets, deflates origin.apk,
                # keeps assets/lspatch/so/*.so & originally-stored .so STORED, and preserves deflated host .so
                report = repack(signed_src, out_apk, java=java_bin, apksigner=apksigner_jar,
                                keystore=ks, password_env="NAVKIT_HOST_KS_PASS", zipalign=zipalign_bin)
                self.assertTrue(report["standardZip"])
                self.assertTrue(report["pageAligned16k"])
                self.assertEqual(report["zipWarnings"], 0)
                self.assertEqual(report["prunedOuterAssets"], 1)
                self.assertTrue(report["originCompressed"])
                with zipfile.ZipFile(out_apk) as oz:
                    self.assertEqual(oz.getinfo("assets/lspatch/so/arm64-v8a/liblspatch.so").compress_type, zipfile.ZIP_STORED)
                    self.assertEqual(oz.getinfo("lib/arm64-v8a/libdummy.so").compress_type, zipfile.ZIP_STORED)
                    self.assertEqual(oz.getinfo("lib/arm64-v8a/libdeflated.so").compress_type, zipfile.ZIP_DEFLATED)
                src_payloads = payloads(signed_src, standard=False)
                out_payloads = payloads(out_apk, standard=True)
                self.assertNotIn("assets/host_dup.bin", out_payloads)
                self.assertEqual(out_payloads[ORIGIN], src_payloads[ORIGIN])
                self.assertEqual(out_payloads["assets/lspatch/config.json"], src_payloads["assets/lspatch/config.json"])
                self.assertEqual(out_payloads["lib/arm64-v8a/libdummy.so"], src_payloads["lib/arm64-v8a/libdummy.so"])
                # 2) Opt-out slim_outer=False retains every outer entry verbatim
                report_full = repack(signed_src, out_full_apk, java=java_bin, apksigner=apksigner_jar,
                                     keystore=ks, password_env="NAVKIT_HOST_KS_PASS", zipalign=zipalign_bin,
                                     slim_outer=False)
                self.assertEqual(report_full["prunedOuterAssets"], 0)
                self.assertEqual(payloads(out_full_apk, standard=True), src_payloads)
                split_apk = tdir / "split.apk"
                with self.assertRaisesRegex(ValueError, "signed like the base"):
                    repack(signed_src, split_apk, java=java_bin, apksigner=apksigner_jar,
                           keystore=ks, zipalign=zipalign_bin, split_signer=["0" * 64])
                split = repack(signed_src, split_apk, java=java_bin, apksigner=apksigner_jar,
                               keystore=ks, zipalign=zipalign_bin, split_signer=report["signerSha256"])
                self.assertEqual(split["prunedOuterAssets"], 0)
                self.assertEqual(payloads(split_apk, standard=True), src_payloads)
                verify_proc = subprocess.run(
                    [str(java_bin), "-jar", str(apksigner_jar), "verify",
                     "--verbose", "--min-sdk-version", "21", "--print-certs", str(out_apk)],
                    capture_output=True, text=True, encoding="utf-8", check=True)
                combined = verify_proc.stdout + verify_proc.stderr
                self.assertNotIn("WARNING:", combined)
                for scheme in ("v1", "v2", "v3"):
                    self.assertRegex(combined, rf"Verified using {scheme} scheme[^\n]*: true")
        finally:
            if old_pass is None:
                os.environ.pop("NAVKIT_HOST_KS_PASS", None)
            else:
                os.environ["NAVKIT_HOST_KS_PASS"] = old_pass

    def test_live_activity_core_has_zero_vendor_imports(self):
        core_dir = Path(__file__).resolve().parents[1] / "app/src/org/navkit/core"
        live_core_files = (
            "NavigationTelemetryHub.kt",
            "NavigationNotificationParser.kt",
            "HyperIslandPayload.kt",
            "LiveUpdateCompat.kt",
            "LiveActivityHook.kt",
            "LiveActivityPublisher.kt",
            "LiveActivityConfig.kt",
            "LiveActivityPlatform.kt",
            "IslandCapability.kt",
            "NativeIslandRemoteViews.kt",
            "ColorOsFluidCloudAdapter.kt",
            "PayloadSignatureVerifier.kt",
            "ChildFirstPayloadClassLoader.kt",
            "PayloadHostBridge.kt",
            "PayloadBootstrap.kt",
            "PayloadUpdater.kt",
        )
        forbidden_imports = re.compile(
            r"^\s*import\s+(?:org\.navkit\.(?:geoassist|bgeo|tgeo)|com\.(?:autonavi|baidu|tencent))\b",
            re.MULTILINE,
        )
        forbidden_refs = re.compile(
            r"\borg\.navkit\.(?:geoassist|bgeo|tgeo)\b|"
            r"\b(?:FloatingPanel|FloatingBall|FloatingController|FloatingHooks|AvatarBadge|"
            r"AmapMineEntry|BaiduMineEntry|TmapEntry|NavigationOverlay|NavigationHostWindow)\b"
        )
        for name in live_core_files:
            path = core_dir / name
            self.assertTrue(path.is_file(), f"missing Live Activity core file: {name}")
            text = path.read_text(encoding="utf-8")
            self.assertIsNone(forbidden_imports.search(text), f"vendor import in {name}")
            code_only = re.sub(r"/\*.*?\*/", "", text, flags=re.DOTALL)
            code_only = re.sub(r"//[^\n]*", "", code_only)
            code_no_strings = re.sub(r'"(?:\\.|[^"\\])*"', '""', code_only)
            self.assertIsNone(forbidden_refs.search(code_no_strings), f"vendor or pruned UI reference in {name}")

        # Also check no unexpected vendor imports across org.navkit.core.* outside known guarded boundaries
        allowed_vendor_import_files = {
            "AmapPanel.kt", "BaiduPanel.kt", "TmapPanel.kt", "MainActivity.kt",
            "FloatingPanel.kt", "PayloadRuntimeEntry.kt",
        }
        for path in sorted(core_dir.glob("*")):
            if not path.is_file() or path.suffix not in (".kt", ".java"):
                continue
            if path.name in allowed_vendor_import_files:
                continue
            text = path.read_text(encoding="utf-8")
            self.assertIsNone(forbidden_imports.search(text), f"unexpected vendor import in {path.name}")

    def test_build_variant_required_banned_integrity(self):
        root = Path(__file__).resolve().parents[1]
        app_src = root / "app/src"
        stubs_dir = root / "tools/variant-stubs"
        floating_req = set(build_variant.FLOATING_REQUIRED)
        self.assertIn(b"Lorg/navkit/core/LiveActivityHook;", floating_req)
        self.assertIn(b"Lorg/navkit/core/LiveActivityPublisher;", floating_req)
        self.assertIn(b"Lorg/navkit/core/NavigationTelemetryHub;", floating_req)
        self.assertIn(b"Lorg/navkit/core/IslandCapability;", floating_req)
        self.assertIn(b"Lorg/navkit/core/NativeIslandRemoteViews;", floating_req)
        self.assertIn(b"Lorg/navkit/core/ColorOsFluidCloudAdapter;", floating_req)
        self.assertIn(b"Lorg/navkit/core/PayloadSignatureVerifier;", floating_req)
        self.assertIn(b"Lorg/navkit/core/ChildFirstPayloadClassLoader;", floating_req)
        self.assertIn(b"Lorg/navkit/core/PayloadHostBridge;", floating_req)
        self.assertIn(b"Lorg/navkit/core/PayloadBootstrap;", floating_req)
        self.assertIn(b"Lorg/navkit/core/PayloadRuntimeEntry;", floating_req)
        self.assertIn(b"Lorg/navkit/core/PayloadUpdater;", floating_req)
        self.assertIn(b"Lorg/navkit/geoassist/AmapLiveTelemetry;", build_variant.TARGETS["amap"]["required"])
        self.assertIn(b"Lorg/navkit/bgeo/BaiduLiveTelemetry;", build_variant.TARGETS["baidu"]["required"])
        self.assertIn(b"Lorg/navkit/bgeo/BaiduMapEgl;", build_variant.TARGETS["baidu"]["required"])
        self.assertIn(b"Lorg/navkit/tgeo/TmapLiveTelemetry;", build_variant.TARGETS["tmap"]["required"])

        # Deleted overlay sources must not exist, and all 5 SystemUI root hooks + overlay descriptors must be banned
        core_dir = app_src / "org/navkit/core"
        self.assertFalse((core_dir / "NavigationOverlay.kt").exists(), "NavigationOverlay.kt must remain deleted")
        self.assertFalse((core_dir / "NavigationHostWindow.kt").exists(), "NavigationHostWindow.kt must remain deleted")
        expected_nonroot_banned = {
            b"Lorg/navkit/core/SystemUiCrashGuard;",
            b"Lorg/navkit/core/SystemUiDexHelper;",
            b"Lorg/navkit/core/HyperOsSystemUiHook;",
            b"Lorg/navkit/core/ColorOsFluidCloudHook;",
            b"Lorg/navkit/core/SystemUiIslandHook;",
            b"Lorg/navkit/core/NavigationOverlay;",
            b"Lorg/navkit/core/NavigationHostWindow;",
        }

        for target_name, cfg in build_variant.TARGETS.items():
            req = set(cfg["required"])
            banned = set(cfg["banned"])
            self.assertTrue(floating_req.issubset(req), f"{target_name} missing FLOATING_REQUIRED entries")
            self.assertTrue(expected_nonroot_banned.issubset(banned),
                            f"{target_name} missing SystemUI/overlay banned descriptors: {expected_nonroot_banned - banned}")
            overlap = req & banned
            self.assertFalse(overlap, f"{target_name} required/banned overlap: {overlap}")

            for desc in sorted(req):
                if not desc.startswith(b"Lorg/navkit/"):
                    continue
                rel_stem = desc[1:-1].decode("utf-8")
                has_src = any((app_src / f"{rel_stem}{ext}").is_file() for ext in (".kt", ".java"))
                has_stub = any((stubs_dir / f"{rel_stem}{ext}").is_file() for ext in (".kt", ".java"))
                self.assertTrue(has_src or has_stub, f"{target_name} required descriptor {desc!r} has no source or stub")


if __name__ == "__main__": unittest.main()
