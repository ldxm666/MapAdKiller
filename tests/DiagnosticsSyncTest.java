package org.navkit.core;

import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;
import org.navkit.geoassist.CaptureLog;

/** Unit tests for Milestone M4: Diagnostic log export, DefaultConfig revision sync, and Live Activity backup. */
public final class DiagnosticsSyncTest {
    private static int checks;

    private static void check(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError(msg);
    }

    private static Context obtainSystemContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread == null) thread = at.getMethod("systemMain").invoke(null);
            if (thread != null) return (Context) at.getMethod("getSystemContext").invoke(thread);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String readUtf8(File file) throws Exception {
        byte[] buf = new byte[(int) file.length()];
        try (FileInputStream in = new FileInputStream(file)) {
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r <= 0) break;
                off += r;
            }
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        }
    }

    private static File resolvePublishedFile(String pathResult, File fallbackRoot) {
        if (pathResult == null) return null;
        final String displayPrefix = "内部存储/Download/Mapadkiller/";
        if (pathResult.startsWith(displayPrefix)) {
            String fileName = pathResult.substring(displayPrefix.length());
            return new File("/sdcard/Download/Mapadkiller", fileName);
        }
        return new File(pathResult);
    }

    private static void deleteRecursive(File target) {
        if (target == null || !target.exists()) return;
        File[] children = target.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursive(child);
        }
        target.delete();
    }

    private static final class MemoryStore implements ConfigBackup.Store {
        final Map<String, Map<String, Object>> groups = new LinkedHashMap<>();

        @Override
        public Map<String, Object> read(String group) {
            if (!groups.containsKey(group)) groups.put(group, new LinkedHashMap<String, Object>());
            return new LinkedHashMap<>(groups.get(group));
        }

        @Override
        public boolean write(String group, Map<String, ? extends Object> values) {
            read(group);
            for (Map.Entry<String, ? extends Object> e : values.entrySet()) {
                if (e.getValue() == null) groups.get(group).remove(e.getKey());
                else groups.get(group).put(e.getKey(), e.getValue());
            }
            return true;
        }

        void put(String group, String key, Object value) {
            read(group);
            groups.get(group).put(key, value);
        }
    }

    private static void testDiagnosticOrderingAndExport(Context sysCtx) throws Exception {
        CaptureLog.note(Log.INFO, "NKApp", "cfg_r key=test_sync_event value=true");
        String header = "[1. 环境与框架状态]\nmodule=2.4.2 (24200)\n\n"
            + "[2. 宿主地图安装与签名诊断]\ncom.autonavi.minimap: v17.06.0.2020\n\n"
            + "[3. 当前配置摘要]\nservice_bound=true";
        String hostLogcat = "12-27 05:30:00.123  1000  1001 I NKGeo   : event=host_mode pkg=com.autonavi.minimap";

        String formatted = CaptureLog.buildDiagnosticsText(header, hostLogcat, 400);
        int i1 = formatted.indexOf("[1. 环境与框架状态]");
        int i2 = formatted.indexOf("[2. 宿主地图安装与签名诊断]");
        int i3 = formatted.indexOf("[3. 当前配置摘要]");
        int i4 = formatted.indexOf("[4. 宿主及框架日志 (Logcat)]");
        int iLog = formatted.indexOf("event=host_mode");
        int i5 = formatted.indexOf("[5. 模块进程最近事件 (CaptureLog)]");
        int iCfg = formatted.indexOf("cfg_r key=test_sync_event");

        check(i1 >= 0 && i2 > i1 && i3 > i2 && i4 > i3 && iLog > i4 && i5 > iLog && iCfg > i5,
            "diagnostic sections ordered strictly 1 < 2 < 3 < 4(logcat) < 5(CaptureLog)");

        File tempDir = new File("/data/local/tmp/nk-diag-test-" + System.nanoTime());
        tempDir.mkdirs();
        Context baseCtx = sysCtx != null ? sysCtx : new ContextWrapper(null);
        Context testCtx = new ContextWrapper(baseCtx) {
            @Override
            public String getPackageName() {
                return "org.navkit.geoassist";
            }

            @Override
            public Context getApplicationContext() {
                return this;
            }

            @Override
            public ContentResolver getContentResolver() {
                return null;
            }

            @Override
            public File getExternalFilesDir(String type) {
                return null;
            }

            @Override
            public File getFilesDir() {
                return tempDir;
            }
        };

        File diagOut = null;
        File recentOut = null;
        try {
            String diagPath = CaptureLog.dumpDiagnostics(testCtx, header, hostLogcat);
            check(diagPath != null && diagPath.contains("Mapadkiller_diag_") && diagPath.endsWith(".txt"),
                "dumpDiagnostics produces Mapadkiller_diag_*.txt path: " + diagPath);
            diagOut = resolvePublishedFile(diagPath, tempDir);
            if (diagOut != null && diagOut.isFile()) {
                String diskText = readUtf8(diagOut);
                check(diskText.contains("[1. 环境与框架状态]")
                        && diskText.contains("[4. 宿主及框架日志 (Logcat)]")
                        && diskText.contains("event=host_mode")
                        && diskText.indexOf("[4. 宿主及框架日志 (Logcat)]") < diskText.indexOf("[5. 模块进程最近事件 (CaptureLog)]"),
                    "exported diagnostics file preserves full 5-section ordering");
            }

            String recentPath = CaptureLog.dumpRecent(testCtx);
            check(recentPath != null && recentPath.contains("nk_last10m_") && recentPath.endsWith(".txt"),
                "CaptureLog.dumpRecent backward compatibility preserved: " + recentPath);
            recentOut = resolvePublishedFile(recentPath, tempDir);
            if (recentOut != null && recentOut.isFile()) {
                String recentDisk = readUtf8(recentOut);
                check(recentDisk.contains("===== Mapadkiller 抓包：最近 10 分钟 ====="),
                    "dumpRecent writes legacy header cleanly");
            }

            String logcatOut = CaptureLog.fetchHostLogcat(50);
            check(logcatOut != null, "fetchHostLogcat returns non-null string safely");
        } finally {
            if (diagOut != null && diagOut.exists()) diagOut.delete();
            if (recentOut != null && recentOut.exists()) recentOut.delete();
            deleteRecursive(tempDir);
        }
    }

    private static void testDefaultsRevisionSync() {
        long rev0 = App.defaultsRevision();
        DefaultConfig.applyOnce();
        long rev1 = App.defaultsRevision();
        check(rev1 > rev0, "App.defaultsRevision increments after DefaultConfig.applyOnce() completes");
        DefaultConfig.applyOnce();
        long rev2 = App.defaultsRevision();
        check(rev2 > rev1, "App.defaultsRevision increments deterministically on subsequent completions");
    }

    private static void testLiveActivityBackupRoundTrip() throws Exception {
        check(ConfigBackup.INT_KEYS.contains(LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM),
            "ConfigBackup.INT_KEYS includes live_activity_platform");
        check(ConfigBackup.isNumericKey(LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM),
            "live_activity_platform recognized as numeric key");

        Map<String, Set<String>> schema = new LinkedHashMap<>();
        schema.put(ConfigBackup.AMAP, new LinkedHashSet<>(Arrays.asList(
            LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED, LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM)));
        schema.put(ConfigBackup.BAIDU, new LinkedHashSet<>(Arrays.asList(
            LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED, LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM)));
        schema.put(ConfigBackup.TMAP, new LinkedHashSet<>(Arrays.asList(
            LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED, LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM)));

        for (int mode = LiveActivityConfig.MIN_PLATFORM; mode <= LiveActivityConfig.MAX_PLATFORM; mode++) {
            boolean enabled = (mode % 2 == 0);
            MemoryStore orig = new MemoryStore();
            orig.put(ConfigBackup.AMAP, LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED, enabled);
            orig.put(ConfigBackup.AMAP, LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM, mode);
            orig.put(ConfigBackup.BAIDU, LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED, !enabled);
            orig.put(ConfigBackup.BAIDU, LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM, (mode + 1) % 5);
            orig.put(ConfigBackup.TMAP, LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED, true);
            orig.put(ConfigBackup.TMAP, LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM, mode);

            JSONObject exported = ConfigBackup.encode(orig, schema, "diagnostics-test");
            MemoryStore restored = new MemoryStore();
            int count = ConfigBackup.apply(restored, ConfigBackup.decode(new JSONObject(exported.toString()), schema));
            check(count == 6, "all 6 live activity backup entries restored for mode=" + mode);
            check(Boolean.valueOf(enabled).equals(restored.read(ConfigBackup.AMAP).get(LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED)),
                "AMAP live_activity_enabled round trips for mode=" + mode);
            check(Integer.valueOf(mode).equals(restored.read(ConfigBackup.AMAP).get(LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM)),
                "AMAP live_activity_platform int round trips for mode=" + mode);
            check(Boolean.valueOf(!enabled).equals(restored.read(ConfigBackup.BAIDU).get(LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED)),
                "BAIDU live_activity_enabled round trips independently");
            check(Integer.valueOf((mode + 1) % 5).equals(restored.read(ConfigBackup.BAIDU).get(LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM)),
                "BAIDU live_activity_platform round trips independently");
            check(Integer.valueOf(mode).equals(restored.read(ConfigBackup.TMAP).get(LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM)),
                "TMAP live_activity_platform round trips for mode=" + mode);
        }

        // Stringified int value coerces to Integer cleanly; non-numeric throws
        JSONObject stringMode = new JSONObject().put("_ver", 2).put("groups", new JSONObject().put(
            ConfigBackup.AMAP, new JSONObject()
                .put(LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED, false)
                .put(LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM, "3")));
        MemoryStore strTarget = new MemoryStore();
        ConfigBackup.apply(strTarget, ConfigBackup.decode(stringMode, schema));
        check(Integer.valueOf(3).equals(strTarget.read(ConfigBackup.AMAP).get(LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM)),
            "stringified live_activity_platform coerces to Integer 3");
        check(Boolean.FALSE.equals(strTarget.read(ConfigBackup.AMAP).get(LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED)),
            "explicit false live_activity_enabled preserved");

        boolean rejected = false;
        try {
            ConfigBackup.decode(new JSONObject().put(LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM, "invalid"), schema);
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        check(rejected, "malformed non-numeric live_activity_platform rejected");
    }

    private static final class FakeMediaProvider extends ContentProvider {
        final File backingFile;
        final boolean rejectWtMode;
        final boolean failOpenAlways;
        final boolean failUpdate;
        final List<ContentValues> insertedValues = new ArrayList<>();
        final List<String> openModes = new ArrayList<>();
        final List<ContentValues> updatedValues = new ArrayList<>();
        final List<Uri> deletedUris = new ArrayList<>();
        final Uri fakeUri = Uri.parse("content://media/external/downloads/9001");

        FakeMediaProvider(File backingFile, boolean rejectWtMode, boolean failOpenAlways, boolean failUpdate) {
            this.backingFile = backingFile;
            this.rejectWtMode = rejectWtMode;
            this.failOpenAlways = failOpenAlways;
            this.failUpdate = failUpdate;
        }

        @Override public boolean onCreate() { return true; }
        @Override public Cursor query(Uri u, String[] p, String s, String[] sa, String so) { return null; }
        @Override public String getType(Uri u) { return "text/plain"; }
        @Override public Uri insert(Uri u, ContentValues v) {
            insertedValues.add(v != null ? new ContentValues(v) : new ContentValues());
            return fakeUri;
        }
        @Override public int delete(Uri u, String s, String[] sa) {
            deletedUris.add(u);
            return 1;
        }
        @Override public int update(Uri u, ContentValues v, String s, String[] sa) {
            updatedValues.add(v != null ? new ContentValues(v) : new ContentValues());
            return failUpdate ? 0 : 1;
        }
        @Override
        public ParcelFileDescriptor openFile(Uri u, String mode) throws FileNotFoundException {
            openModes.add(mode);
            if (failOpenAlways) throw new FileNotFoundException("simulated open failure");
            if (rejectWtMode && "wt".equals(mode)) throw new FileNotFoundException("wt unsupported");
            return ParcelFileDescriptor.open(
                backingFile,
                ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_TRUNCATE
            );
        }
    }

    private static Context contextWithResolver(Context baseCtx, final ContentResolver resolver, final File extDir, final File filesDir) {
        return new ContextWrapper(baseCtx) {
            @Override public String getPackageName() { return "org.navkit.geoassist"; }
            @Override public Context getApplicationContext() { return this; }
            @Override public ContentResolver getContentResolver() { return resolver; }
            @Override public File getExternalFilesDir(String type) { return extDir; }
            @Override public File getFilesDir() { return filesDir; }
        };
    }

    private static void testPublishCleanupAndFallbacks(Context sysCtx) throws Exception {
        File tempDir = new File("/data/local/tmp/nk-publish-test-" + System.nanoTime());
        tempDir.mkdirs();
        Context baseCtx = sysCtx != null ? sysCtx : new ContextWrapper(null);
        List<File> cleanupFiles = new ArrayList<>();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                // 1. MediaStore "wt" fallback -> "w" write + IS_PENDING=1->0 + null lastPublishError
                File msOut = new File(tempDir, "ms_wt_fallback.txt");
                FakeMediaProvider okProvider = new FakeMediaProvider(msOut, true, false, false);
                ProviderInfo pi = new ProviderInfo();
                pi.authority = "media";
                okProvider.attachInfo(baseCtx, pi);
                ContentResolver wrappedOk = ContentResolver.wrap(okProvider);
                Context msCtx = contextWithResolver(baseCtx, wrappedOk, null, tempDir);

                String resPath = CaptureLog.INSTANCE.publish(msCtx, "Mapadkiller_diag_wt_test.txt", "diag-payload-wt");
                check("内部存储/Download/Mapadkiller/Mapadkiller_diag_wt_test.txt".equals(resPath),
                    "MediaStore wt fallback succeeds: " + resPath);
                check(CaptureLog.lastPublishError() == null, "lastPublishError cleared on MediaStore success");
                check(okProvider.openModes.contains("wt") && okProvider.openModes.contains("w"),
                    "openOutputStream tried wt then fell back to default write mode: " + okProvider.openModes);
                check(okProvider.insertedValues.size() == 1
                        && Integer.valueOf(1).equals(okProvider.insertedValues.get(0).getAsInteger(MediaStore.MediaColumns.IS_PENDING)),
                    "MediaStore insert sets IS_PENDING=1");
                check(okProvider.updatedValues.size() == 1
                        && Integer.valueOf(0).equals(okProvider.updatedValues.get(0).getAsInteger(MediaStore.MediaColumns.IS_PENDING)),
                    "MediaStore update clears IS_PENDING=0");
                check(okProvider.deletedUris.isEmpty(), "successful MediaStore row not deleted");
                check("diag-payload-wt".equals(readUtf8(msOut)), "MediaStore fallback wrote exact UTF-8 payload");

                // 2. MediaStore IS_PENDING update failure -> deletes dangling Uri and falls back cleanly
                File msFailOut = new File(tempDir, "ms_fail_backing.txt");
                FakeMediaProvider failUpdateProvider = new FakeMediaProvider(msFailOut, false, false, true);
                failUpdateProvider.attachInfo(baseCtx, pi);
                File extDir = new File(tempDir, "ext");
                File filesDir = new File(tempDir, "files");
                Context failCtx = contextWithResolver(baseCtx, ContentResolver.wrap(failUpdateProvider), extDir, filesDir);

                String fallbackPath = CaptureLog.INSTANCE.publish(failCtx, "Mapadkiller_diag_cleanup_test.txt", "diag-fallback-body");
                check(fallbackPath != null, "fallback publish succeeds when MediaStore update fails");
                check(CaptureLog.lastPublishError() == null, "lastPublishError cleared after fallback succeeds");
                check(failUpdateProvider.deletedUris.size() == 1
                        && failUpdateProvider.fakeUri.equals(failUpdateProvider.deletedUris.get(0)),
                    "dangling MediaStore Uri deleted on IS_PENDING update failure");
                File diskFallback = resolvePublishedFile(fallbackPath, filesDir);
                if (diskFallback != null) {
                    cleanupFiles.add(diskFallback);
                    check(diskFallback.isFile() && "diag-fallback-body".equals(readUtf8(diskFallback)),
                        "fallback file contains exact diagnostic content");
                }
            }

            // 3. Total failure with null Context records non-empty lastPublishError (when direct path not writable or tested explicitly)
            String nullRes = CaptureLog.INSTANCE.publish(null, "Mapadkiller_diag_null_test.txt", "body");
            if (nullRes == null) {
                String err = CaptureLog.lastPublishError();
                check(err != null && !err.isEmpty() && err.contains("files:null_dir"),
                    "failed publish records descriptive lastPublishError: " + err);
            } else {
                File f = resolvePublishedFile(nullRes, tempDir);
                if (f != null) cleanupFiles.add(f);
            }

            // 4. dumpDiagnostics 5-section output integrity and cleared lastPublishError
            File diagFilesDir = new File(tempDir, "diag_files");
            diagFilesDir.mkdirs();
            Context diagCtx = contextWithResolver(baseCtx, null, null, diagFilesDir);
            String hdr = "[1. 环境与框架状态]\nmodule=2.4.2\n\n[2. 宿主地图安装与签名诊断]\nbaidu:22.3.0\n\n[3. 当前配置摘要]\nlive=true";
            String log = "12-27 06:00:00.000  1000  1000 I NKLive  : event=live_activity_enhanced mode=METRO stage=RIDING_TRANSIT";
            String diagPath = CaptureLog.dumpDiagnostics(diagCtx, hdr, log);
            check(diagPath != null && diagPath.contains("Mapadkiller_diag_") && diagPath.endsWith(".txt"),
                "dumpDiagnostics produces Mapadkiller_diag_*.txt");
            check(CaptureLog.lastPublishError() == null, "lastPublishError is null after dumpDiagnostics success");
            File diagFile = resolvePublishedFile(diagPath, diagFilesDir);
            if (diagFile != null) {
                cleanupFiles.add(diagFile);
                String text = readUtf8(diagFile);
                check(text.contains("[1. 环境与框架状态]")
                        && text.contains("[2. 宿主地图安装与签名诊断]")
                        && text.contains("[3. 当前配置摘要]")
                        && text.contains("[4. 宿主及框架日志 (Logcat)]")
                        && text.contains("[5. 模块进程最近事件 (CaptureLog)]")
                        && text.contains("===== 报告结束 ====="),
                    "dumpDiagnostics output contains all 5 sections and footer");
            }
        } finally {
            for (File f : cleanupFiles) {
                if (f != null && f.exists()) f.delete();
            }
            deleteRecursive(tempDir);
        }
    }

    public static void main(String[] args) throws Exception {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        Context sysCtx = obtainSystemContext();
        testDiagnosticOrderingAndExport(sysCtx);
        testDefaultsRevisionSync();
        testLiveActivityBackupRoundTrip();
        testPublishCleanupAndFallbacks(sysCtx);
        System.out.println("PASS DiagnosticsSyncTest checks=" + checks);
    }
}
