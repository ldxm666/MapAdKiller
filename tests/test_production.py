"""Production DEX preparation invariants. These tests do not require an SDK or device."""
import importlib.util
import json
from pathlib import Path
import re
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "tools"))
import build_nonroot

spec = importlib.util.spec_from_file_location("production", HERE / "run-production.py")
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class ProductionInputsTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.work = Path(tmp.name)
        self.output = self.work / "output"
        module = self.work / "module.apk"
        with zipfile.ZipFile(module, "w") as archive:
            archive.writestr("classes.dex", b"production")
        outer = self.work / "base.apk"
        with zipfile.ZipFile(outer, "w") as archive:
            archive.write(module, runner.ENTRY)
        self.argv = ["run-production.py", "--PrepareOnly", "--BuildDirectory", tmp.name,
                     "--AndroidSdk", tmp.name, "--ModuleApk", str(module), "--OutputDirectory", str(self.output),
                     "--AmapApk", str(outer), "--AmapPlayDirectory", tmp.name,
                     "--BaiduApk", str(outer), "--TencentApk", str(outer)]
        groups = re.findall(r"'(org\.navkit\.[\w.]+Test)'", (HERE / "run-android.ps1").read_text("utf-8-sig"))
        self.tests = {"L" + name.replace(".", "/") + ";" for name in groups + ["org.navkit.core.RegressionHarness"]}
        self.production = {"Lorg/navkit/core/" + name + ";" for name in runner.NAVIGATION_CORE}

    def prepare(self):
        def compile_fixture(args, work):
            dex = work / "tests.dex"
            dex.write_bytes(b"tests")
            return dex

        with patch.object(sys, "argv", self.argv), patch.object(runner, "test_dex", compile_fixture), \
                patch.object(runner, "command", side_effect=AssertionError("Unexpected external command")), \
                patch.object(build_nonroot, "dex_definitions", {b"tests": self.tests, b"production": self.production}.__getitem__):
            runner.main()

    def test_five_inputs_without_device_or_pass_report(self):
        self.prepare()
        self.assertFalse((self.output / "production-regression.json").exists())
        with zipfile.ZipFile(next(self.output.glob("inputs-*/inputs.zip"))) as archive:
            manifest = json.loads(archive.read("manifest.json"))
            self.assertNotIn("allPassed", manifest)
            self.assertEqual(manifest["testDexSha256"], runner.sha(archive.read("tests.dex")))
            rows = manifest["variants"]
            self.assertEqual(set(rows), {"module", "amap-cn", "amap-play", "baidu", "tencent"})
            suite = []
            for name, row in rows.items():
                self.assertEqual(row["moduleSha256"], runner.sha(archive.read(name + ".apk")))
                self.assertEqual(row["dexSha256"], {"classes.dex": runner.sha(b"production")})
                self.assertIn("org.navkit.core.NavigationCardDataTest", row["groups"])
                self.assertIn("org.navkit.core.IslandRefactorTest", row["groups"])
                self.assertIn("org.navkit.core.PayloadHotUpdateTest", row["groups"])
                suite.extend(f"{name} {cls}\n" for cls in row["groups"])
            self.assertEqual(len(suite), len(set(suite)))
            self.assertEqual(archive.read("suite.txt"), "".join(suite).encode())
        self.assertNotIn("NavigationOverlay", runner.NAVIGATION_CORE)
        self.assertNotIn("NavigationHostWindow", runner.NAVIGATION_CORE)
        for required_cls in (
            "IslandCapability", "NativeIslandRemoteViews", "ColorOsFluidCloudAdapter",
            "PayloadSignatureVerifier", "ChildFirstPayloadClassLoader",
            "PayloadHostBridge", "PayloadBootstrap", "PayloadRuntimeEntry", "PayloadUpdater",
        ):
            self.assertIn(required_cls, runner.NAVIGATION_CORE)

    def test_payload_is_exported_only_for_embedded_runs(self):
        self.argv.extend(["--PayloadApk", str(self.work / "module.apk")])
        self.prepare()
        with zipfile.ZipFile(next(self.output.glob("inputs-*/inputs.zip"))) as archive:
            manifest = json.loads(archive.read("manifest.json"))
            digest = runner.sha(archive.read("payload.apk"))
            self.assertEqual(manifest["payload"]["moduleSha256"], digest)
            self.assertNotIn("payloadSha256", manifest["variants"]["module"])
            for name in ["amap-cn", "amap-play", "baidu", "tencent"]:
                self.assertEqual(manifest["variants"][name]["payloadSha256"], digest)
            self.assertEqual(len(archive.read("suite.txt").splitlines()), 115)

    def test_stale_navigation_or_shadowed_classes_are_rejected(self):
        self.production.remove("Lorg/navkit/core/NavigationCardData;")
        with self.assertRaisesRegex(RuntimeError, "Missing production navigation classes.*NavigationCardData"):
            self.prepare()
        self.production.add("Lorg/navkit/core/NavigationCardData;")
        self.tests.add("Lorg/navkit/core/NavigationCardData;")
        with self.assertRaisesRegex(RuntimeError, "shadows production classes"):
            self.prepare()
        self.assertFalse(list(self.output.iterdir()))

    def test_missing_test_harness_is_rejected(self):
        self.tests.remove("Lorg/navkit/core/RegressionHarness;")
        with self.assertRaisesRegex(RuntimeError, "Missing .*RegressionHarness"):
            self.prepare()
        self.assertFalse(list(self.output.iterdir()))
