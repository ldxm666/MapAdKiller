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


class PackagingTest(unittest.TestCase):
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
        sdk = Path(os.environ.get("ANDROID_SDK_ROOT")
                   or os.environ.get("ANDROID_HOME")
                   or Path(os.environ.get("LOCALAPPDATA", "")) / "Android" / "Sdk")
        bt = sdk / "build-tools" / "35.0.0"
        apksigner_jar = bt / "lib" / "apksigner.jar"
        zipalign_bin = bt / ("zipalign.exe" if os.name == "nt" else "zipalign")
        if not (ks.is_file() and env_file.is_file() and apksigner_jar.is_file() and zipalign_bin.is_file()):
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
            java_bin = Path(shutil.which("java") or "java")
            manifest = (
                '<?xml version="1.0" encoding="utf-8"?>'
                '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
                'package="com.example.compattest" android:versionCode="1" android:versionName="1.0">'
                '<uses-sdk android:minSdkVersion="28" android:targetSdkVersion="35"/>'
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
                mfile.write_text(manifest, encoding="utf-8")
                (res_dir / "values").mkdir(parents=True)
                (res_dir / "values" / "strings.xml").write_text(
                    '<resources><string name="app_name">Compat</string></resources>', encoding="utf-8")
                subprocess.run([str(bt / ("aapt2.exe" if os.name == "nt" else "aapt2")),
                                "compile", "--dir", str(res_dir), "-o", str(res_zip)], check=True)
                subprocess.run([str(bt / ("aapt2.exe" if os.name == "nt" else "aapt2")),
                                "link", "-o", str(raw_apk), "--manifest", str(mfile),
                                "-I", str(sdk / "platforms" / "android-35" / "android.jar"),
                                str(res_zip)], check=True)
                with zipfile.ZipFile(raw_apk, "a") as zf:
                    zf.writestr(ORIGIN, b"origin-bytes" * 64, compress_type=zipfile.ZIP_STORED)
                    zf.writestr("lib/arm64-v8a/libdummy.so", b"\x7fELF" + b"\x00" * 4096,
                                compress_type=zipfile.ZIP_STORED)
                subprocess.run([str(java_bin), "-jar", str(apksigner_jar), "sign",
                                "--ks", str(ks), "--ks-pass", "env:NAVKIT_HOST_KS_PASS",
                                "--key-pass", "env:NAVKIT_HOST_KS_PASS",
                                "--v2-signing-enabled", "true", "--v3-signing-enabled", "false",
                                "--out", str(signed_src), str(raw_apk)], check=True)
                report = repack(signed_src, out_apk, java=java_bin, apksigner=apksigner_jar,
                                keystore=ks, password_env="NAVKIT_HOST_KS_PASS", zipalign=zipalign_bin)
                self.assertTrue(report["standardZip"])
                self.assertTrue(report["pageAligned16k"])
                self.assertEqual(report["zipWarnings"], 0)
                self.assertEqual(payloads(out_apk, standard=True), payloads(signed_src, standard=False))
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


if __name__ == "__main__": unittest.main()
