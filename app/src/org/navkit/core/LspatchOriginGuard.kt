package org.navkit.core

import android.content.pm.ApplicationInfo
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.FileReader
import java.io.RandomAccessFile
import java.lang.reflect.Array as ReflectArray
import java.util.zip.ZipFile

/**
 * Guards LSPatch's cached `origin/<crc>.apk` and process classloader cache against
 * overnight OS cache cleanup, multi-process extraction races, and OEM DexPreload
 * cache poisoning (Issue #72).
 *
 * Two failure modes observed on Android 14–16 (HyperOS / ColorOS):
 * 1. Truncated/0-byte/writable `cache/lspatch/origin/<crc>.apk`: LSPatch checks only
 *    `Files.exists()` and never validates size/ZIP/read-only mode. Meanwhile LSPatch
 *    already rewrites `mBoundApplication.appInfo.sourceDir` to `origin/<crc>.apk`
 *    before `onModuleLoaded`, so we resolve the real installed outer `/data/app/.../base.apk`
 *    via `/proc/self/maps` and `IPackageManager`, verify the target under a cross-process
 *    `FileChannel.lock()`, and atomically re-extract a `0444` read-only copy.
 * 2. OEM `ActivityThread [DexPreload]` poisoning `ApplicationLoaders.mLoaders`: when the
 *    OS cleaner deletes `origin/<crc>.apk` overnight, HyperOS's background DexPreload
 *    thread races ~100ms before LSPatch extracts `origin.apk` and inserts an EMPTY
 *    `PathClassLoader` (`dexElements.length == 0`) into `ApplicationLoaders.mLoaders`.
 *    Even after LSPatch extracts a valid `origin.apk`, `LoadedApk` reuses that poisoned
 *    empty loader and crashes with `ClassNotFoundException`. Running inside `onModuleLoaded`
 *    (before `LoadedApk` asks `ApplicationLoaders` for the host loader), we evict any
 *    empty or freshly-repaired `origin/` loader from `ApplicationLoaders.mLoaders`.
 */
object LspatchOriginGuard {

    private const val TAG = "NKCore"
    private const val ORIGIN_ENTRY = "assets/lspatch/origin.apk"
    private const val ORIGIN_MARKER = "/cache/lspatch/origin/"
    private const val LOCK_NAME = ".nk_origin.lock"

    @JvmStatic
    fun ensureValid(processName: String?, frameworkName: String?) {
        if (frameworkName == null || !frameworkName.contains("lspatch", ignoreCase = true)) return
        val start = SystemClock.elapsedRealtime()
        var targetPath: String? = null
        var repaired = false
        try {
            val info = currentAppInfo()
            val pkg = info?.packageName ?: processName?.substringBefore(':')
            val dataDir = resolveDataDir(info, pkg)
            val sourceApk = resolveOuterSourceApk(info, pkg)

            if (sourceApk != null && dataDir != null) {
                val originDir = File(File(File(dataDir, "cache"), "lspatch"), "origin")
                if (originDir.isDirectory || originDir.mkdirs()) {
                    ZipFile(sourceApk).use { outer ->
                        val entry = outer.getEntry(ORIGIN_ENTRY)
                        if (entry != null && entry.size > 0L && entry.crc >= 0L) {
                            val expectedSize = entry.size
                            val crc = entry.crc
                            val target = File(originDir, "$crc.apk")
                            targetPath = target.absolutePath

                            if (isHealthyApk(target, expectedSize)) {
                                ensureReadOnly(target)
                            } else {
                                val lockFile = File(originDir, LOCK_NAME)
                                RandomAccessFile(lockFile, "rw").use { raf ->
                                    raf.channel.lock().use {
                                        if (isHealthyApk(target, expectedSize)) {
                                            ensureReadOnly(target)
                                        } else {
                                            val existed = target.exists()
                                            val oldSize = if (existed) target.length() else -1L
                                            cleanupStale(originDir, target.name)
                                            val tmp = File(originDir, ".origin_${crc}_${Process.myPid()}.tmp")
                                            try {
                                                outer.getInputStream(entry).use { input ->
                                                    FileOutputStream(tmp).use { output ->
                                                        val buf = ByteArray(128 * 1024)
                                                        var total = 0L
                                                        while (true) {
                                                            val n = input.read(buf)
                                                            if (n <= 0) break
                                                            output.write(buf, 0, n)
                                                            total += n
                                                        }
                                                        output.flush()
                                                        try { output.fd.sync() } catch (_: Throwable) {}
                                                        if (total != expectedSize) {
                                                            throw IllegalStateException("short extract: $total != $expectedSize")
                                                        }
                                                    }
                                                }
                                                if (!isHealthyApk(tmp, expectedSize)) {
                                                    throw IllegalStateException("extracted origin failed zip verification")
                                                }
                                                ensureReadOnly(tmp)
                                                if (target.exists()) {
                                                    target.setWritable(true, true)
                                                    target.delete()
                                                }
                                                if (!tmp.renameTo(target)) {
                                                    throw IllegalStateException("atomic rename failed for ${target.name}")
                                                }
                                                ensureReadOnly(target)
                                                repaired = true
                                                Log.i(
                                                    TAG,
                                                    "event=lspatch_origin_repaired process=$processName file=${target.name}" +
                                                        " old_size=$oldSize size=$expectedSize ms=${SystemClock.elapsedRealtime() - start}"
                                                )
                                            } finally {
                                                if (tmp.exists()) {
                                                    tmp.setWritable(true, true)
                                                    tmp.delete()
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "event=lspatch_origin_guard_failed process=$processName err=${t.javaClass.simpleName}: ${t.message}")
        }

        // Always inspect ApplicationLoaders.mLoaders even if LSPatch itself just extracted origin.apk:
        // HyperOS/OEM DexPreload can cache an empty PathClassLoader before LSPatch runs.
        try {
            evictPoisonedOriginLoaders(processName, targetPath, repaired)
        } catch (t: Throwable) {
            Log.w(TAG, "event=lspatch_loader_evict_failed process=$processName err=${t.javaClass.simpleName}")
        }
    }

    /**
     * Resolve the real outer installed APK (`/data/app/.../base.apk`) containing `assets/lspatch/origin.apk`.
     * LSPatch overwrites `mBoundApplication.appInfo.sourceDir` with `cache/lspatch/origin/<crc>.apk`
     * before loading modules, so we must NOT blindly trust `info.sourceDir`.
     */
    private fun resolveOuterSourceApk(info: ApplicationInfo?, pkg: String?): File? {
        val candidates = ArrayList<String>(6)
        if (info != null) {
            if (!info.sourceDir.isNullOrEmpty() && !info.sourceDir.contains(ORIGIN_MARKER)) {
                candidates.add(info.sourceDir)
            }
            if (!info.publicSourceDir.isNullOrEmpty() && !info.publicSourceDir.contains(ORIGIN_MARKER)) {
                candidates.add(info.publicSourceDir)
            }
        }
        findOuterApkFromProcMaps(pkg)?.let { candidates.add(it) }
        findOuterApkFromPackageManager(pkg)?.let { candidates.add(it) }

        val seen = HashSet<String>()
        for (path in candidates) {
            if (!seen.add(path)) continue
            val f = File(path)
            if (!f.isFile || f.length() <= 0L) continue
            if (hasOriginEntry(f)) return f
        }
        return null
    }

    private fun hasOriginEntry(file: File): Boolean {
        return try {
            ZipFile(file).use { z -> z.getEntry(ORIGIN_ENTRY) != null }
        } catch (_: Throwable) {
            false
        }
    }

    private fun findOuterApkFromProcMaps(pkg: String?): String? {
        val marker = if (!pkg.isNullOrEmpty()) "/$pkg-" else null
        try {
            BufferedReader(FileReader("/proc/self/maps")).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    val idx = line.indexOf("/data/app/")
                    if (idx < 0) continue
                    val path = line.substring(idx).trim()
                    if (!path.endsWith("/base.apk")) continue
                    if (marker != null && !path.contains(marker)) continue
                    return path
                }
            }
        } catch (_: Throwable) {
        }
        return null
    }

    private fun findOuterApkFromPackageManager(pkg: String?): String? {
        if (pkg.isNullOrEmpty()) return null
        val userId = Process.myUid() / 100000
        try {
            val at = Class.forName("android.app.ActivityThread")
            val pm = at.getMethod("getPackageManager").invoke(null) ?: return null
            val pmCls = pm.javaClass
            val appInfo = try {
                pmCls.getMethod("getApplicationInfo", String::class.java, java.lang.Long.TYPE, Integer.TYPE)
                    .invoke(pm, pkg, 0L, userId)
            } catch (_: NoSuchMethodException) {
                pmCls.getMethod("getApplicationInfo", String::class.java, Integer.TYPE, Integer.TYPE)
                    .invoke(pm, pkg, 0, userId)
            }
            if (appInfo is ApplicationInfo && !appInfo.sourceDir.isNullOrEmpty()) {
                return appInfo.sourceDir
            }
        } catch (_: Throwable) {
        }
        return null
    }

    private fun evictPoisonedOriginLoaders(processName: String?, targetPath: String?, forceEvict: Boolean) {
        val alCls = Class.forName("android.app.ApplicationLoaders")
        val loadersObj = alCls.getMethod("getDefault").invoke(null) ?: return
        val mapField = alCls.getDeclaredField("mLoaders")
        mapField.isAccessible = true
        val loaders = mapField.get(loadersObj) as? MutableMap<*, *> ?: return

        val toRemove = ArrayList<Any>()
        val counts = HashMap<Any, Int>()
        synchronized(loaders) {
            for ((k, v) in loaders.entries) {
                val keyStr = k as? String ?: continue
                val matchesOrigin = keyStr.contains(ORIGIN_MARKER) ||
                    (targetPath != null && keyStr == targetPath)
                if (!matchesOrigin) continue
                val dexCount = countDexElements(v as? ClassLoader)
                if (forceEvict || dexCount == 0) {
                    toRemove.add(k)
                    counts[k] = dexCount
                }
            }
            for (k in toRemove) {
                loaders.remove(k)
            }
        }
        for (k in toRemove) {
            Log.i(
                TAG,
                "event=lspatch_poisoned_loader_evicted process=$processName key=$k" +
                    " dex_count=${counts[k]} repaired=$forceEvict"
            )
        }
    }

    /** Returns number of loaded dex elements in a BaseDexClassLoader, or -1 if unreadable. */
    private fun countDexElements(cl: ClassLoader?): Int {
        if (cl == null) return -1
        return try {
            val baseCls = Class.forName("dalvik.system.BaseDexClassLoader")
            if (!baseCls.isInstance(cl)) return -1
            val pathListField = baseCls.getDeclaredField("pathList")
            pathListField.isAccessible = true
            val pathList = pathListField.get(cl) ?: return 0
            val dexElementsField = pathList.javaClass.getDeclaredField("dexElements")
            dexElementsField.isAccessible = true
            val elements = dexElementsField.get(pathList) ?: return 0
            ReflectArray.getLength(elements)
        } catch (_: Throwable) {
            -1
        }
    }

    private fun isHealthyApk(file: File, expectedSize: Long): Boolean {
        if (!file.isFile || file.length() != expectedSize) return false
        return try {
            ZipFile(file).use { z ->
                z.getEntry("AndroidManifest.xml") != null && z.getEntry("classes.dex") != null
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun ensureReadOnly(file: File) {
        try {
            file.setReadable(true, false)
            file.setWritable(false, false)
        } catch (_: Throwable) {
        }
    }

    private fun cleanupStale(originDir: File, keepName: String) {
        val children = originDir.listFiles() ?: return
        for (child in children) {
            val name = child.name
            if (name == LOCK_NAME || name == keepName) continue
            if (!child.isFile) continue
            if (name.endsWith(".apk") || name.endsWith(".tmp")) {
                try {
                    child.setWritable(true, true)
                    child.delete()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun resolveDataDir(info: ApplicationInfo?, pkg: String?): String? {
        if (info != null && !info.dataDir.isNullOrEmpty()) return info.dataDir
        val p = pkg ?: return null
        val user = Process.myUid() / 100000
        return "/data/user/$user/$p"
    }

    private fun currentAppInfo(): ApplicationInfo? {
        try {
            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getMethod("currentActivityThread").invoke(null) ?: return null
            val boundField = at.getDeclaredField("mBoundApplication")
            boundField.isAccessible = true
            val bound = boundField.get(thread) ?: return null
            val appInfoField = bound.javaClass.getDeclaredField("appInfo")
            appInfoField.isAccessible = true
            val info = appInfoField.get(bound)
            if (info is ApplicationInfo) return info
        } catch (_: Throwable) {
        }
        return null
    }
}
