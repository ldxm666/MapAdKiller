package org.navkit.core;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.navkit.core.PayloadBootstrap.ActiveSlot;
import org.navkit.core.PayloadSignatureVerifier.VerifyResult;
import org.navkit.core.PayloadUpdater.PayloadRelease;
import org.navkit.core.PayloadUpdater.StageResult;

/**
 * Unit tests for Wave 4 Non-Root Bootstrap Shell + Dynamic Payload Hot-Update:
 * - ChildFirstPayloadClassLoader parent-first bridge vs child-first payload routing
 * - PayloadSignatureVerifier pinned cert, corrupt/unsigned rejection, and live v2/v3 APK tamper test
 * - PayloadBootstrap active.json atomic round-trip, 0444 W^X hardening, 2-crash rollback, factory precedence
 * - PayloadUpdater eligibility checks, rollbackToFactory, rollbackToPrevious, statusSummary
 * - UpdateChecker backwards-compatible version.json parsing with & without optional "payload" block
 */
public final class PayloadHotUpdateTest {
    private static int checks;

    private static void check(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError(msg);
    }

    private static Context obtainSystemContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread == null) {
                thread = at.getMethod("systemMain").invoke(null);
            }
            if (thread != null) {
                return (Context) at.getMethod("getSystemContext").invoke(thread);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static File makeTempDir(String prefix) {
        String basePath = System.getProperty("java.io.tmpdir");
        File base = (basePath != null && !basePath.isEmpty()) ? new File(basePath) : new File("/data/local/tmp");
        if (!base.isDirectory() || !base.canWrite()) {
            base = new File("/data/local/tmp");
        }
        File dir = new File(base, prefix + "_" + System.nanoTime());
        check(dir.mkdirs(), "create temp dir: " + dir.getAbsolutePath());
        return dir;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursive(child);
            }
        }
        try {
            f.setWritable(true, false);
        } catch (Throwable ignored) {
        }
        f.delete();
    }

    private static void writeBytes(File f, byte[] data) throws Exception {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
            fos.flush();
        }
    }

    private static void writeUnsignedZip(File f, String entryName, byte[] entryData) throws Exception {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(f))) {
            zos.putNextEntry(new ZipEntry(entryName));
            zos.write(entryData);
            zos.closeEntry();
        }
    }

    private static void testChildFirstClassLoaderRules() {
        String[] mustBeParent = new String[] {
            "java.lang.String",
            "javax.crypto.Mac",
            "sun.misc.Unsafe",
            "dalvik.system.PathClassLoader",
            "android.app.Notification",
            "androidx.core.app.NotificationCompat",
            "org.json.JSONObject",
            "org.xml.sax.SAXException",
            "org.w3c.dom.Document",
            "org.apache.http.HttpEntity",
            "kotlin.Unit",
            "kotlinx.coroutines.Job",
            "io.github.libxposed.api.XposedModule",
            "org.lsposed.lspd.HookBridge",
            "org.matrix.lspatch.Loader",
            "org.navkit.core.MainHook",
            "org.navkit.core.MainHook$Companion",
            "org.navkit.core.LspatchOriginGuard",
            "org.navkit.core.EmbeddedSettingsPolicy",
            "org.navkit.core.NativeLabelAssets",
            "org.navkit.core.NativeLabelAssets$Companion",
            "org.navkit.core.NativeLibraryCache",
            "org.navkit.core.PayloadBootstrap",
            "org.navkit.core.PayloadBootstrap$ActiveSlot",
            "org.navkit.core.ChildFirstPayloadClassLoader",
            "org.navkit.core.PayloadSignatureVerifier",
            "org.navkit.core.PayloadSignatureVerifier$VerifyResult",
            "org.navkit.core.PayloadHostBridge"
        };
        for (String name : mustBeParent) {
            check(ChildFirstPayloadClassLoader.isParentFirst(name),
                "bridge/platform class MUST be parent-first: " + name);
        }

        String[] mustBeChild = new String[] {
            "org.navkit.core.PayloadRuntimeEntry",
            "org.navkit.core.PayloadUpdater",
            "org.navkit.core.LiveActivityHook",
            "org.navkit.core.IslandCapability",
            "org.navkit.core.HyperIslandPayload",
            "org.navkit.core.ColorOsFluidCloudAdapter",
            "org.navkit.core.FloatingPanel",
            "org.navkit.core.UpdateChecker",
            "org.navkit.core.NavigationCardData",
            "org.navkit.geoassist.AmapHooks",
            "org.navkit.bgeo.BaiduHooks",
            "org.navkit.tgeo.TmapAds"
        };
        for (String name : mustBeChild) {
            check(!ChildFirstPayloadClassLoader.isParentFirst(name),
                "hot-updatable payload class MUST be child-first: " + name);
        }
    }

    private static void testSignatureVerifierAndTamperRejection() throws Exception {
        check("d22c658646a73aa151b19577b2e6e7ae8b981bb0ddca77ddc719648fe50dd51f"
                .equals(PayloadSignatureVerifier.PINNED_CERT_SHA256),
            "pinned release cert SHA-256 matches official module-release.jks");

        File tmp = makeTempDir("nk_sig_test");
        try {
            // Nonexistent file rejected
            VerifyResult missing = PayloadSignatureVerifier.verifyApk(new File(tmp, "absent.apk"));
            check(!missing.getOk(), "missing APK rejected");

            // Corrupt non-ZIP file rejected
            File corrupt = new File(tmp, "corrupt.apk");
            writeBytes(corrupt, "not-a-valid-zip-file".getBytes(StandardCharsets.UTF_8));
            check(!PayloadSignatureVerifier.verifyApk(corrupt).getOk(), "corrupt file rejected");
            String sha = PayloadSignatureVerifier.computeFileSha256(corrupt);
            check(sha != null && sha.length() == 64, "computeFileSha256 produces 64-char hex: " + sha);

            // Unsigned ZIP rejected by both v2/v3 verifier and DEX sanity check
            File unsignedZip = new File(tmp, "unsigned.apk");
            writeUnsignedZip(unsignedZip, "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
            check(!PayloadSignatureVerifier.verifyApk(unsignedZip).getOk(), "unsigned ZIP rejected");
            check(!PayloadSignatureVerifier.verifyPayloadDexSanity(unsignedZip).getOk(),
                "ZIP without classes.dex rejected by DEX sanity check");

            // Real signed APK verification & tamper rejection if available on device
            File realPayload = new File(System.getProperty("nk.test.payload", "/data/local/tmp/nk-test-payload.apk"));
            if (realPayload.isFile() && realPayload.canRead()) {
                VerifyResult realOk = PayloadSignatureVerifier.verifyApk(realPayload);
                check(realOk.getOk(), "real signed payload passes v2/v3 verification: " + realOk.getReason());
                VerifyResult dexOk = PayloadSignatureVerifier.verifyPayloadDexSanity(realPayload);
                check(dexOk.getOk(), "real signed payload passes DEX sanity: " + dexOk.getReason());

                // Signed offline imports require compatibility metadata and a newer version.
                try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(realPayload)) {
                    ZipEntry info = zip.getEntry("META-INF/xposed/payload.json");
                    if (info != null) {
                        File dest = new File(tmp, "imports");
                        org.json.JSONObject meta = new org.json.JSONObject(new java.io.BufferedReader(
                            new java.io.InputStreamReader(zip.getInputStream(info), StandardCharsets.UTF_8)).readLine());
                        int version = meta.getInt("versionCode");
                        int min = meta.getInt("minShellCode");
                        int oldShell = PayloadHostBridge.shellVersionCode;
                        int oldActive = PayloadHostBridge.activePayloadVersionCode;
                        try {
                            PayloadHostBridge.shellVersionCode = min - 1;
                            PayloadHostBridge.activePayloadVersionCode = min - 1;
                            try (FileInputStream in = new FileInputStream(realPayload)) {
                                check(!PayloadUpdater.importLocal(dest, in).ok, "reject unsupported shell");
                            }
                            if (version > min) {
                                PayloadHostBridge.shellVersionCode = min;
                                PayloadHostBridge.activePayloadVersionCode = min;
                                try (FileInputStream in = new FileInputStream(realPayload)) {
                                    StageResult staged = PayloadUpdater.importLocal(dest, in);
                                    check(staged.ok && staged.needsRestart && staged.versionCode == version,
                                        "offline import uses signed metadata: " + staged.message);
                                }
                                ActiveSlot slot = PayloadBootstrap.readActiveSlot(dest);
                                check(slot != null && slot.getVersionCode() == version && slot.getMinShellCode() == min,
                                    "offline import writes exact active slot");
                                try (FileInputStream in = new FileInputStream(realPayload)) {
                                    check(!PayloadUpdater.importLocal(dest, in).needsRestart, "reject duplicate stage");
                                }
                                PayloadHostBridge.activePayloadVersionCode = version;
                                try (FileInputStream in = new FileInputStream(realPayload)) {
                                    check(!PayloadUpdater.importLocal(dest, in).ok, "reject already active version");
                                }
                                check(slot.getSha256().equals(PayloadBootstrap.readActiveSlot(dest).getSha256()),
                                    "rejected import leaves selected slot intact");
                            }
                        } finally {
                            PayloadHostBridge.shellVersionCode = oldShell;
                            PayloadHostBridge.activePayloadVersionCode = oldActive;
                        }
                    }
                }

                // Flip 1 byte inside the APK content -> MUST fail signature/Merkle check
                File tampered = new File(tmp, "tampered.apk");
                byte[] copy = readAllBytes(realPayload);
                int flipIdx = Math.min(64, copy.length / 4);
                copy[flipIdx] ^= 0x01;
                writeBytes(tampered, copy);
                VerifyResult bad = PayloadSignatureVerifier.verifyApk(tampered);
                check(!bad.getOk(), "1-byte tampered payload MUST fail v2/v3 signature verification");
            } else {
                // Fallback: verify against installed module APK if present on device
                Context sysCtx = obtainSystemContext();
                if (sysCtx != null) {
                    try {
                        String srcDir = sysCtx.getPackageManager()
                            .getApplicationInfo("org.navkit.geoassist", 0).sourceDir;
                        File installed = srcDir != null ? new File(srcDir) : null;
                        if (installed != null && installed.isFile() && installed.canRead()) {
                            VerifyResult modOk = PayloadSignatureVerifier.verifyApk(installed);
                            check(modOk.getOk(), "installed module APK passes v2/v3 verification: " + modOk.getReason());

                            File tampered = new File(tmp, "tampered_mod.apk");
                            byte[] copy = readAllBytes(installed);
                            int flipIdx = Math.min(128, copy.length / 4);
                            copy[flipIdx] ^= 0x01;
                            writeBytes(tampered, copy);
                            check(!PayloadSignatureVerifier.verifyApk(tampered).getOk(),
                                "1-byte tampered installed APK MUST fail v2/v3 verification");
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } finally {
            deleteRecursive(tmp);
        }
    }

    private static byte[] readAllBytes(File f) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream((int) f.length());
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = raf.read(buf)) > 0) bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static void testBootstrapSlotAndRollbackGuard() throws Exception {
        File root = makeTempDir("nk_boot_test");
        try {
            File prevApk = new File(root, "slots/v24401_prev/payload.apk");
            File curApk = new File(root, "slots/v24402_curr/payload.apk");
            writeBytes(prevApk, "prev-payload-stub".getBytes(StandardCharsets.UTF_8));
            writeBytes(curApk, "curr-payload-stub".getBytes(StandardCharsets.UTF_8));

            // 1. Read-only 0444 W^X hardening (use Os.stat mode rather than File.canWrite() because
            //    root/shell uid=0 always reports canWrite()==true regardless of 0444 POSIX bits!)
            check(PayloadBootstrap.ensureReadOnly0444(curApk), "ensureReadOnly0444 succeeds");
            try {
                int modeBits = android.system.Os.stat(curApk.getAbsolutePath()).st_mode & 0777;
                check((modeBits & 0222) == 0 && (modeBits & 0444) == 0444,
                    "payload APK POSIX mode is strictly read-only 0444, got 0" + Integer.toOctalString(modeBits));
            } catch (Throwable nonAndroidHost) {
                check(!curApk.canWrite() && curApk.canRead(), "payload APK is read-only");
            }

            // 2. active.json atomic write & round-trip
            String prevSha = PayloadSignatureVerifier.computeFileSha256(prevApk);
            String curSha = PayloadSignatureVerifier.computeFileSha256(curApk);
            ActiveSlot slot = new ActiveSlot(
                24402, "2.4.4-hot2", curApk.getAbsolutePath(), curSha, 24400,
                prevApk.getAbsolutePath(), 24401, "2.4.4-hot1", prevSha
            );
            check(PayloadBootstrap.writeActiveSlotAtomic(root, slot), "writeActiveSlotAtomic succeeds");
            ActiveSlot loaded = PayloadBootstrap.readActiveSlot(root);
            check(loaded != null &&
                loaded.getVersionCode() == 24402 &&
                "2.4.4-hot2".equals(loaded.getVersionName()) &&
                curApk.getAbsolutePath().equals(loaded.getApkPath()) &&
                curSha.equals(loaded.getSha256()) &&
                loaded.getMinShellCode() == 24400 &&
                prevApk.getAbsolutePath().equals(loaded.getPrevApkPath()) &&
                loaded.getPrevVersionCode() == 24401,
                "active.json round-trip preserves all fields");

            // 3. Healthy boot resets attempt counter so repeated normal restarts never trigger rollback
            ActiveSlot attempt1 = PayloadBootstrap.recordBootAttemptAndCheckRollback(root, loaded);
            check(attempt1 != null && attempt1.getVersionCode() == 24402,
                "1st boot attempt allowed");
            PayloadBootstrap.clearBootAttempt(root);
            ActiveSlot attempt1Again = PayloadBootstrap.recordBootAttemptAndCheckRollback(root, loaded);
            check(attempt1Again != null && attempt1Again.getVersionCode() == 24402,
                "clearBootAttempt resets counter cleanly");

            // 4. 2nd consecutive un-cleared crash trips circuit breaker, quarantines bad path, reverts to prev
            ActiveSlot reverted = PayloadBootstrap.recordBootAttemptAndCheckRollback(root, loaded);
            check(reverted != null && reverted.getVersionCode() == 24401 &&
                prevApk.getAbsolutePath().equals(reverted.getApkPath()),
                "2nd crash auto-reverts to previous slot v24401");
            Set<String> badPaths = PayloadBootstrap.readBadPaths(root);
            check(badPaths.contains(curApk.getAbsolutePath()),
                "crashing payload path quarantined in bad_payloads.json");
            ActiveSlot persistedAfterRevert = PayloadBootstrap.readActiveSlot(root);
            check(persistedAfterRevert != null && persistedAfterRevert.getVersionCode() == 24401,
                "active.json updated to previous slot after rollback");

            // 5. If previous slot also crashes twice (no further prev), reverts to null (bundled factory)
            PayloadBootstrap.clearBootAttempt(root);
            check(PayloadBootstrap.recordBootAttemptAndCheckRollback(root, persistedAfterRevert) != null,
                "reverted slot 1st attempt allowed");
            ActiveSlot factoryFallback = PayloadBootstrap.recordBootAttemptAndCheckRollback(root, persistedAfterRevert);
            check(factoryFallback == null, "2nd crash with no prev reverts to bundled factory (null)");
            check(PayloadBootstrap.readActiveSlot(root) == null,
                "active.json cleared on factory fallback");

            // 6. Factory shell precedence: when shellCode >= staged versionCode, resolveForProcess returns null
            ActiveSlot olderSlot = new ActiveSlot(
                24400, "2.4.4", curApk.getAbsolutePath(), curSha, 24400, "", 0, "", ""
            );
            PayloadBootstrap.writeActiveSlotAtomic(root, olderSlot);
            ClassLoader cl = PayloadBootstrap.resolveForProcess(
                EmbeddedSettingsPolicy.AMAP, 24400, "2.4.4", "", root);
            check(cl == null, "shellCode >= payload versionCode uses bundled factory code");
        } finally {
            deleteRecursive(root);
        }
    }

    private static void testPayloadUpdaterEligibilityAndRollback() throws Exception {
        String validSha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String validUrl = "http://47.109.49.93/mc/Mapadkiller-payload-v2.4.5.apk";

        PayloadRelease okRel = new PayloadRelease(
            24500, "2.4.5", 24400, PayloadHostBridge.ABI_EPOCH, validUrl, validSha, 2_000_000L, "热修复"
        );
        check(PayloadUpdater.isEligible(okRel, 24400, 24400, PayloadHostBridge.ABI_EPOCH),
            "valid newer payload release is eligible");
        check(!PayloadUpdater.isEligible(okRel, 24400, 24500, PayloadHostBridge.ABI_EPOCH),
            "already-active payload version is not eligible");
        check(!PayloadUpdater.isEligible(okRel, 24500, 24500, PayloadHostBridge.ABI_EPOCH),
            "shell already at payload version is not eligible");

        PayloadRelease tooNewMinShell = new PayloadRelease(
            24500, "2.4.5", 24500, PayloadHostBridge.ABI_EPOCH, validUrl, validSha, 2_000_000L, ""
        );
        check(!PayloadUpdater.isEligible(tooNewMinShell, 24400, 24400, PayloadHostBridge.ABI_EPOCH),
            "shellCode < minShellCode rejected (forces full APK upgrade)");

        PayloadRelease wrongAbi = new PayloadRelease(
            24500, "2.4.5", 24400, PayloadHostBridge.ABI_EPOCH + 1, validUrl, validSha, 2_000_000L, ""
        );
        check(!PayloadUpdater.isEligible(wrongAbi, 24400, 24400, PayloadHostBridge.ABI_EPOCH),
            "mismatched abiEpoch rejected");

        PayloadRelease badUrl = new PayloadRelease(
            24500, "2.4.5", 24400, PayloadHostBridge.ABI_EPOCH, "https://evil.example/a.apk", validSha, 1024L, ""
        );
        check(!PayloadUpdater.isEligible(badUrl, 24400, 24400, PayloadHostBridge.ABI_EPOCH),
            "non-allowlisted URL rejected");

        PayloadRelease badSha = new PayloadRelease(
            24500, "2.4.5", 24400, PayloadHostBridge.ABI_EPOCH, validUrl, "deadbeef", 1024L, ""
        );
        check(!PayloadUpdater.isEligible(badSha, 24400, 24400, PayloadHostBridge.ABI_EPOCH),
            "malformed SHA-256 rejected");

        File root = makeTempDir("nk_updater_test");
        try {
            File dummyUnsigned = new File(root, "unsigned.apk");
            writeUnsignedZip(dummyUnsigned, "classes.dex", "not-dex".getBytes(StandardCharsets.UTF_8));
            StageResult rejected = PayloadUpdater.stageLocalApk(
                root, dummyUnsigned, 24500, "2.4.5", "", 24400, 24400, PayloadSignatureVerifier.PINNED_CERT_SHA256);
            check(!rejected.ok && !rejected.needsRestart,
                "stageLocalApk rejects unsigned payload: " + rejected.message);

            try (FileInputStream in = new FileInputStream(dummyUnsigned)) {
                StageResult invalid = PayloadUpdater.importLocal(root, in);
                check(!invalid.ok && !invalid.needsRestart, "unsigned offline update never restarts");
            }
            check(!PayloadUpdater.importLocal(root, new ByteArrayInputStream(new byte[0])).ok, "empty stream rejected");
            check(PayloadBootstrap.readActiveSlot(root) == null, "invalid imports never activate a slot");
            check(root.listFiles((dir, name) -> name.startsWith("import-")).length == 0, "import temp files removed");

            // Rollback helpers clear active slot cleanly
            ActiveSlot dummySlot = new ActiveSlot(
                24500, "2.4.5", dummyUnsigned.getAbsolutePath(), validSha, 24400, "", 0, "", ""
            );
            PayloadBootstrap.writeActiveSlotAtomic(root, dummySlot);
            check(PayloadUpdater.statusSummary(root).contains("staged=v2.4.5"),
                "statusSummary reports staged version: " + PayloadUpdater.statusSummary(root));
            check(PayloadUpdater.rollbackToFactory(root), "rollbackToFactory succeeds");
            check(PayloadBootstrap.readActiveSlot(root) == null, "rollbackToFactory clears active.json");

            // rollbackToPrevious with missing prev falls back cleanly to factory
            PayloadBootstrap.writeActiveSlotAtomic(root, dummySlot);
            check(PayloadUpdater.rollbackToPrevious(root), "rollbackToPrevious falls back to factory when no prev");
            check(PayloadBootstrap.readActiveSlot(root) == null, "active.json cleared when no prev exists");
        } finally {
            deleteRecursive(root);
        }
    }

    private static void testUpdateCheckerPayloadParsing() {
        // 1. Legacy version.json without "payload" stays 100% compatible (payload == null)
        String legacyJson = "{"
            + "\"versionCode\":24500,"
            + "\"versionName\":\"2.4.5\","
            + "\"notes\":\"常规更新\","
            + "\"apkUrl\":\"http://47.109.49.93/mc/Mapadkiller-lsp-v2.4.5.apk\","
            + "\"apkUrlEmbedded\":{\"com.autonavi.minimap\":\"http://47.109.49.93/mc/amap.apk\"},"
            + "\"sig\":\"abc\""
            + "}";
        UpdateChecker.Release legacy = UpdateChecker.parseManifest(legacyJson);
        check(legacy != null && legacy.code == 24500 && "2.4.5".equals(legacy.name) && legacy.payload == null,
            "legacy version.json without payload parses with payload=null");

        // 2. Extended version.json with optional "payload" block
        String sha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String withPayloadJson = "{"
            + "\"versionCode\":24500,"
            + "\"versionName\":\"2.4.5\","
            + "\"notes\":\"灵动岛热更新\","
            + "\"apkUrl\":\"http://47.109.49.93/mc/Mapadkiller-lsp-v2.4.5.apk\","
            + "\"sig\":\"abc\","
            + "\"payload\":{"
            + "  \"versionCode\":24500,"
            + "  \"versionName\":\"2.4.5\","
            + "  \"minShellCode\":24400,"
            + "  \"abiEpoch\":1,"
            + "  \"url\":\"https://ldxm666.icu/mc/Mapadkiller-payload-v2.4.5.apk\","
            + "  \"sha256\":\"" + sha + "\","
            + "  \"bytes\":1850000,"
            + "  \"notes\":\"免重装热更\""
            + "}}";
        UpdateChecker.Release ext = UpdateChecker.parseManifest(withPayloadJson);
        check(ext != null && ext.payload != null, "version.json with payload parses payload object");
        PayloadRelease pl = ext.payload;
        check(pl.versionCode == 24500 &&
            "2.4.5".equals(pl.versionName) &&
            pl.minShellCode == 24400 &&
            pl.abiEpoch == 1 &&
            "https://ldxm666.icu/mc/Mapadkiller-payload-v2.4.5.apk".equals(pl.url) &&
            sha.equals(pl.sha256) &&
            pl.bytes == 1850000L &&
            "免重装热更".equals(pl.notes),
            "parsed payload fields match manifest");
        check(PayloadUpdater.isEligible(pl, 24400, 24400, 1),
            "parsed payload release passes eligibility check");
    }

    public static void main(String[] args) throws Exception {
        testChildFirstClassLoaderRules();
        testSignatureVerifierAndTamperRejection();
        testBootstrapSlotAndRollbackGuard();
        testPayloadUpdaterEligibilityAndRollback();
        testUpdateCheckerPayloadParsing();
        System.out.println("PASS PayloadHotUpdateTest checks=" + checks);
    }
}
