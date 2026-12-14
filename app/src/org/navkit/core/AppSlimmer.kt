package org.navkit.core

import android.content.Context
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Locale

/**
 * Safe bloat cleaner ("应用瘦身") for map hosts (AMap / Baidu / Tencent).
 *
 * Cleans only disposable splash ad media, crash/ANR/telemetry logs, temporary `.apk` downloads,
 * and disposable image/HTTP cache folders. Never touches `shared_prefs`, `databases`, `code_cache`,
 * `baseline`, user account/login files, favorites, or offline map data.
 */
object AppSlimmer {

    private const val TAG = "NKSlim"
    const val K_SLIM_AUTO = "slim_auto"
    private const val SLIM_PREFS = "nk_slimmer"
    private const val K_LAST_CLEAN = "last_auto_ms"
    private const val AUTO_COOLDOWN_MS = 24L * 60L * 60L * 1000L

    class Result(
        @JvmField val bytes: Long,
        @JvmField val files: Int,
        @JvmField val error: String? = null
    )

    private val NEVER_TOUCH = arrayOf(
        "shared_prefs", "databases", "code_cache", "lib", "oat",
        "baseline", "vmap", "vmp", "offlinemap", "offline", "mapdata",
        "3dmodel", "navi", "route", "favorite", "fav", "account",
        "login", "token", "cookie", "content.db", "style_",
        "map_assets", "res", "ajx", "talos", "kuikly",
        "lspatch", "hebi", "location", "amaplocation", "offlinemap_lite"
    )

    private val SAFE_CACHE_DIRS = arrayOf(
        "amap_ad", "alimama", "splash", "splash_ad", "ad_cache", "ads",
        "bd_ad", "mobads", "gdt_cache", "pangle", "bytedance", "tt_ad", "ksad",
        "crash", "crashes", "tombstone", "tombstones", "anr", "anr_trace",
        "log", "logs", "xlog", "mars_xlog", "ut", "analytics", "telemetry",
        "apm", "beacon", "bugly", "image_manager_disk_cache", "glide",
        "fresco", "okhttp", "http_cache", "update_apk", "app_update",
        "patch_cache", "temp", "tmp"
    )

    private val SAFE_FILES_SUBDIRS = arrayOf(
        "logs", "log", "crash", "crashes", "tombstone", "tombstones",
        "anr", "xlog", "mars", "apm", "beacon", "bugly",
        "ad_cache", "splash_cache", "alimama", "mobads",
        "update_apk", "app_update"
    )

    private val SAFE_EXT_DIRS = arrayOf(
        "log", "logs", "crash", "crashes", "anr", "splash", "ad", "ads", "tmp",
        "autonavi/log", "BaiduMap/log", "BaiduMap/cache/splash", "BaiduMap/crash", "sosomap/log"
    )

    private val DISPOSABLE_EXTS = arrayOf(".tmp", ".log", ".crash", ".dmp", ".apk", ".xlog")

    @JvmStatic
    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 KB"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", Math.max(1.0, kb))
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    @JvmStatic
    fun scheduleAutoClean(ctx: Context?, enabled: Boolean) {
        if (ctx == null || !enabled) return
        val proc = try { android.app.Application.getProcessName() } catch (_: Throwable) { null }
        if (proc != null && proc.contains(":")) return
        val appCtx = ctx.applicationContext ?: ctx
        val now = System.currentTimeMillis()
        try {
            val sp = appCtx.getSharedPreferences(SLIM_PREFS, Context.MODE_PRIVATE)
            val last = sp.getLong(K_LAST_CLEAN, 0L)
            if (now - last < AUTO_COOLDOWN_MS) return
        } catch (_: Throwable) {
        }
        val t = Thread({
            try {
                Thread.sleep(15_000L)
                val res = cleanInProcess(appCtx)
                try {
                    appCtx.getSharedPreferences(SLIM_PREFS, Context.MODE_PRIVATE)
                        .edit().putLong(K_LAST_CLEAN, System.currentTimeMillis()).apply()
                } catch (_: Throwable) {
                }
                Log.i(TAG, "event=app_slimmer_auto pkg=${appCtx.packageName} freed=${res.bytes} files=${res.files}")
            } catch (_: Throwable) {
            }
        }, "nk-slim-auto")
        t.isDaemon = true
        t.start()
    }

    @JvmStatic
    fun cleanInProcess(ctx: Context?): Result {
        if (ctx == null) return Result(0L, 0, "上下文不可用")
        var totalBytes = 0L
        var totalFiles = 0

        fun add(pair: Pair<Long, Int>) {
            totalBytes += pair.first
            totalFiles += pair.second
        }

        val cache = try { ctx.cacheDir } catch (_: Throwable) { null }
        if (cache != null && cache.isDirectory) {
            for (name in SAFE_CACHE_DIRS) {
                val sub = File(cache, name)
                if (sub.exists() && !shouldPreserve(sub)) add(deleteRecursive(sub))
            }
            add(cleanDisposableFilesInDir(cache))
        }

        val files = try { ctx.filesDir } catch (_: Throwable) { null }
        if (files != null && files.isDirectory) {
            for (name in SAFE_FILES_SUBDIRS) {
                val sub = File(files, name)
                if (sub.exists() && !shouldPreserve(sub)) add(deleteRecursive(sub))
            }
        }

        val extCache = try { ctx.externalCacheDir } catch (_: Throwable) { null }
        if (extCache != null && extCache.isDirectory) {
            for (name in SAFE_CACHE_DIRS) {
                val sub = File(extCache, name)
                if (sub.exists() && !shouldPreserve(sub)) add(deleteRecursive(sub))
            }
            add(cleanDisposableFilesInDir(extCache))
        }

        val extFiles = try { ctx.getExternalFilesDir(null) } catch (_: Throwable) { null }
        if (extFiles != null && extFiles.isDirectory) {
            for (rel in SAFE_EXT_DIRS) {
                val sub = File(extFiles, rel)
                if (sub.exists() && !shouldPreserve(sub)) add(deleteRecursive(sub))
            }
        }

        Log.i(TAG, "event=app_slimmer_done mode=inproc pkg=${ctx.packageName} freed=$totalBytes files=$totalFiles")
        return Result(totalBytes, totalFiles, null)
    }

    /** Root cleanup for standalone module settings page. */
    @JvmStatic
    fun cleanViaRoot(pkg: String): Result {
        if (pkg.isEmpty() || !pkg.matches(Regex("[A-Za-z0-9_.]+"))) {
            return Result(0L, 0, "包名无效")
        }
        val cmd = buildRootScript(pkg)
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val out = StringBuilder()
            BufferedReader(InputStreamReader(proc.inputStream)).use { r ->
                var line = r.readLine()
                while (line != null) {
                    out.append(line).append('\n')
                    line = r.readLine()
                }
            }
            val code = proc.waitFor()
            if (code != 0) {
                Result(-1L, 0, "需要 root 权限才能跨应用清理（或请打开免 root 内置版悬浮窗执行）")
            } else {
                var bytes = 0L
                for (line in out.toString().lines()) {
                    if (line.startsWith("FREED=")) {
                        bytes = line.substring(6).trim().toLongOrNull() ?: 0L
                    }
                }
                Log.i(TAG, "event=app_slimmer_done mode=root pkg=$pkg freed=$bytes")
                Result(bytes, if (bytes > 0L) 1 else 0, null)
            }
        } catch (_: Throwable) {
            Result(-1L, 0, "未授予 root 权限，无法跨应用清理")
        }
    }

    private fun buildRootScript(pkg: String): String {
        val roots = listOf("/data/user/0/$pkg", "/data/data/$pkg", "/sdcard/Android/data/$pkg")
        val sb = StringBuilder()
        sb.append("BEFORE=0; ")
        val targets = ArrayList<String>()
        for (root in roots) {
            for (d in SAFE_CACHE_DIRS) targets.add("$root/cache/$d")
            for (d in SAFE_FILES_SUBDIRS) targets.add("$root/files/$d")
        }
        sb.append("for p in")
        for (t in targets) sb.append(" '").append(t).append('\'')
        sb.append("; do if [ -d \"\$p\" ]; then K=\$(du -sk \"\$p\" 2>/dev/null | awk '{print \$1+0}'); BEFORE=\$((BEFORE + K)); rm -rf \"\$p\"; fi; done; ")
        for (root in roots) {
            for (ext in DISPOSABLE_EXTS) {
                sb.append("for f in '").append(root).append("/cache/'*").append(ext)
                sb.append("; do if [ -f \"\$f\" ]; then K=\$(du -sk \"\$f\" 2>/dev/null | awk '{print \$1+0}'); BEFORE=\$((BEFORE + K)); rm -f \"\$f\"; fi; done; ")
            }
        }
        sb.append("echo \"FREED=\$((BEFORE * 1024))\"")
        return sb.toString()
    }

    private fun shouldPreserve(file: File): Boolean {
        val low = file.name.lowercase(Locale.ROOT)
        for (token in NEVER_TOUCH) {
            if (low == token || low.contains(token)) return true
        }
        return false
    }

    private fun cleanDisposableFilesInDir(dir: File): Pair<Long, Int> {
        var bytes = 0L
        var files = 0
        val children = dir.listFiles() ?: return Pair(0L, 0)
        for (c in children) {
            if (!c.isFile || shouldPreserve(c)) continue
            val low = c.name.lowercase(Locale.ROOT)
            if (DISPOSABLE_EXTS.any { low.endsWith(it) }) {
                val len = c.length()
                if (c.delete()) {
                    bytes += len
                    files++
                }
            }
        }
        return Pair(bytes, files)
    }

    private fun deleteRecursive(target: File): Pair<Long, Int> {
        if (shouldPreserve(target)) return Pair(0L, 0)
        var bytes = 0L
        var files = 0
        if (target.isDirectory) {
            val list = target.listFiles()
            if (list != null) {
                for (child in list) {
                    val sub = deleteRecursive(child)
                    bytes += sub.first
                    files += sub.second
                }
            }
        } else if (target.isFile) {
            val len = target.length()
            if (target.delete()) {
                return Pair(len, 1)
            }
            return Pair(0L, 0)
        }
        target.delete()
        return Pair(bytes, files)
    }
}
