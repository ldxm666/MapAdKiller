package org.navkit.core

import android.content.pm.ApplicationInfo
import android.os.Process
import android.system.Os
import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.util.Locale
import java.util.regex.Pattern

/**
 * Bootstrap shell resolver, W^X read-only enforcer, 2-crash rollback circuit breaker, and
 * Xposed lifecycle dispatcher for Non-Root embedded hot-update payloads.
 *
 * <p>Key guarantees:
 * <ul>
 *   <li>Root LSPosed mode (including {@code com.android.systemui}) bypasses this class completely.</li>
 *   <li>Utility subprocesses never load payload DEX files.</li>
 *   <li>Forwarded non-main subprocesses (e.g. Baidu {@code :SandBoxProcess}, AMap
 *       {@code :locationservice}) are strictly non-blocking and read-only: they never acquire
 *       file locks or mutate {@code boot.json} / {@code active.json} / {@code bad_payloads.json}.</li>
 *   <li>Any verification, W^X, ClassLoader, or runtime entry error silently falls back to the
 *       bundled factory shell code so the host map always remains bootable.</li>
 * </ul>
 */
object PayloadBootstrap {

    private const val TAG = "NKPayload"
    private const val ACTIVE_FILE = "active.json"
    private const val BOOT_FILE = "boot.json"
    private const val BAD_FILE = "bad_payloads.json"
    private const val ENTRY_CLASS = "org.navkit.core.PayloadRuntimeEntry"
    private const val MODE_0444 = 0x124
    private const val MAX_BAD_ENTRIES = 16

    const val MAX_BOOT_ATTEMPTS = 2

    data class ActiveSlot(
        val versionCode: Int,
        val versionName: String,
        val apkPath: String,
        val sha256: String,
        val minShellCode: Int,
        val prevApkPath: String = "",
        val prevVersionCode: Int = 0,
        val prevVersionName: String = "",
        val prevSha256: String = ""
    )

    @Volatile
    private var activeLoader: ClassLoader? = null

    @Volatile
    private var activeEntryClass: Class<*>? = null

    private val dispatchLock = Any()

    // ───────────────────────────────────────────── Slot & rollback state I/O

    @JvmStatic
    fun readActiveSlot(rootDir: File): ActiveSlot? {
        val file = File(rootDir, ACTIVE_FILE)
        if (!file.isFile || file.length() <= 0L) return null
        return try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val versionCode = json.optInt("versionCode", 0)
            val versionName = json.optString("versionName", "")
            val apkPath = json.optString("apkPath", "")
            val sha256 = json.optString("sha256", "")
            val minShellCode = json.optInt("minShellCode", 0)
            val prevApkPath = json.optString("prevApkPath", "")
            val prevVersionCode = json.optInt("prevVersionCode", 0)
            val prevVersionName = json.optString("prevVersionName", "")
            val prevSha256 = json.optString("prevSha256", "")
            if (versionCode <= 0 || apkPath.isBlank()) return null
            ActiveSlot(
                versionCode = versionCode,
                versionName = versionName,
                apkPath = apkPath,
                sha256 = sha256,
                minShellCode = minShellCode,
                prevApkPath = prevApkPath,
                prevVersionCode = prevVersionCode,
                prevVersionName = prevVersionName,
                prevSha256 = prevSha256
            )
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun writeActiveSlotAtomic(rootDir: File, slot: ActiveSlot): Boolean {
        val json = JSONObject()
        json.put("versionCode", slot.versionCode)
        json.put("versionName", slot.versionName)
        json.put("apkPath", slot.apkPath)
        json.put("sha256", slot.sha256)
        json.put("minShellCode", slot.minShellCode)
        json.put("prevApkPath", slot.prevApkPath)
        json.put("prevVersionCode", slot.prevVersionCode)
        json.put("prevVersionName", slot.prevVersionName)
        json.put("prevSha256", slot.prevSha256)
        return writeTextAtomic(rootDir, ACTIVE_FILE, json.toString())
    }

    @JvmStatic
    fun clearActiveSlot(rootDir: File): Boolean {
        val file = File(rootDir, ACTIVE_FILE)
        return try {
            !file.exists() || file.delete()
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    fun readBadPaths(rootDir: File): Set<String> {
        val file = File(rootDir, BAD_FILE)
        if (!file.isFile || file.length() <= 0L) return emptySet()
        return try {
            val raw = file.readText(Charsets.UTF_8).trim()
            val out = LinkedHashSet<String>()
            if (raw.startsWith("[")) {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val p = arr.optString(i, "")
                    if (p.isNotEmpty()) out.add(p)
                }
            } else if (raw.startsWith("{")) {
                val obj = JSONObject(raw)
                val arr = obj.optJSONArray("paths") ?: obj.optJSONArray("bad")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val p = arr.optString(i, "")
                        if (p.isNotEmpty()) out.add(p)
                    }
                }
            }
            out
        } catch (_: Throwable) {
            emptySet()
        }
    }

    @JvmStatic
    fun addBadPath(rootDir: File, apkPath: String): Boolean {
        if (apkPath.isBlank()) return false
        val paths = LinkedHashSet(readBadPaths(rootDir))
        paths.remove(apkPath)
        paths.add(apkPath)
        val trimmed = if (paths.size > MAX_BAD_ENTRIES) {
            paths.drop(paths.size - MAX_BAD_ENTRIES)
        } else {
            paths.toList()
        }
        val arr = JSONArray()
        for (p in trimmed) arr.put(p)
        return writeTextAtomic(rootDir, BAD_FILE, arr.toString())
    }

    @JvmStatic
    fun removeBadPath(rootDir: File, apkPath: String): Boolean {
        if (apkPath.isBlank()) return true
        val existing = readBadPaths(rootDir)
        if (!existing.contains(apkPath)) return true
        val arr = JSONArray()
        for (p in existing) {
            if (p != apkPath) arr.put(p)
        }
        return writeTextAtomic(rootDir, BAD_FILE, arr.toString())
    }

    /**
     * Main-process 2-crash rollback circuit breaker.
     *
     * <p>Increments {@code attempts} in {@code boot.json} for {@code slot.apkPath}. When
     * {@code attempts >= MAX_BOOT_ATTEMPTS}, quarantines {@code slot.apkPath} in
     * {@code bad_payloads.json}, clears {@code boot.json}, and reverts {@code active.json} to a
     * valid non-blacklisted {@code prev*} slot (returning it) or clears {@code active.json} and
     * returns {@code null} for bundled factory fallback.
     */
    @JvmStatic
    fun recordBootAttemptAndCheckRollback(rootDir: File, slot: ActiveSlot): ActiveSlot? {
        val prevAttempts = readBootAttempts(rootDir, slot.apkPath)
        val nextAttempts = prevAttempts + 1
        if (nextAttempts < MAX_BOOT_ATTEMPTS) {
            writeBootAttempt(rootDir, slot.apkPath, nextAttempts)
            return slot
        }

        // Quarantine failing payload and clear boot marker.
        addBadPath(rootDir, slot.apkPath)
        clearBootAttempt(rootDir)

        val bad = readBadPaths(rootDir)
        if (slot.prevApkPath.isNotBlank() &&
            slot.prevVersionCode > 0 &&
            slot.prevApkPath != slot.apkPath &&
            !bad.contains(slot.prevApkPath) &&
            File(slot.prevApkPath).isFile
        ) {
            val reverted = ActiveSlot(
                versionCode = slot.prevVersionCode,
                versionName = slot.prevVersionName,
                apkPath = slot.prevApkPath,
                sha256 = slot.prevSha256,
                minShellCode = 0,
                prevApkPath = "",
                prevVersionCode = 0,
                prevVersionName = "",
                prevSha256 = ""
            )
            writeActiveSlotAtomic(rootDir, reverted)
            return reverted
        }

        clearActiveSlot(rootDir)
        return null
    }

    @JvmStatic
    fun clearBootAttempt(rootDir: File) {
        try {
            val file = File(rootDir, BOOT_FILE)
            if (file.exists()) file.delete()
        } catch (_: Throwable) {
        }
    }

    /**
     * Enforces {@code 0444} read-only mode required by Android 14–16 Safer Dynamic Code Loading.
     */
    @JvmStatic
    fun ensureReadOnly0444(file: File): Boolean {
        if (!file.isFile) return false
        try {
            Os.chmod(file.absolutePath, MODE_0444)
            val mode = Os.stat(file.absolutePath).st_mode and 0x1ff
            if (mode == MODE_0444) return true
        } catch (_: Throwable) {
            // Fall back to java.io.File permissions (e.g. non-Android host JVM).
        }
        return try {
            file.setExecutable(false, false)
            file.setWritable(false, false)
            file.setReadable(true, false)
            file.isFile && file.canRead() && !file.canWrite()
        } catch (_: Throwable) {
            false
        }
    }

    // ───────────────────────────────────────────── Cold-start resolution

    @JvmStatic
    @JvmOverloads
    fun resolveForProcess(
        processName: String,
        shellCode: Int,
        shellName: String,
        shellApkPath: String,
        rootDirOverride: File? = null
    ): ClassLoader? {
        resetBridgeToBundled(shellCode, shellName, shellApkPath)
        if (processName.isBlank()) {
            PayloadHostBridge.lastFallbackReason = "empty_process"
            return null
        }

        val colon = processName.indexOf(':')
        val pkg = if (colon > 0) processName.substring(0, colon) else processName
        val isMainProcess = colon < 0

        if (!isMainProcess && isUtilitySubprocess(processName)) {
            PayloadHostBridge.lastFallbackReason = "utility_subprocess"
            return null
        }
        if (rootDirOverride == null && !EmbeddedSettingsPolicy.isHostPackage(pkg)) {
            return null
        }

        return try {
            val rootDir = rootDirOverride ?: resolvePayloadRootDir(pkg)
            val initialSlot = readActiveSlot(rootDir) ?: return null

            // Upgraded full shell APK always takes precedence over older/equal hot payload.
            if (initialSlot.versionCode <= shellCode) {
                PayloadHostBridge.lastFallbackReason = "shell_newer_or_equal"
                if (isMainProcess) {
                    clearActiveSlot(rootDir)
                    clearBootAttempt(rootDir)
                }
                return null
            }
            if (initialSlot.minShellCode > shellCode) {
                PayloadHostBridge.lastFallbackReason = "min_shell_not_met"
                return null
            }

            val badPaths = readBadPaths(rootDir)
            if (badPaths.contains(initialSlot.apkPath)) {
                PayloadHostBridge.lastFallbackReason = "blacklisted"
                return null
            }

            var candidate = initialSlot
            var fallbackNote = ""
            if (isMainProcess) {
                val checked = recordBootAttemptAndCheckRollback(rootDir, initialSlot)
                if (checked == null) {
                    PayloadHostBridge.lastFallbackReason = "rollback_to_bundled"
                    Log.w(TAG, "event=payload_rollback target=bundled failed_path=${initialSlot.apkPath}")
                    return null
                }
                if (checked.apkPath != initialSlot.apkPath) {
                    fallbackNote = "rolled_back_to_prev"
                    Log.w(
                        TAG,
                        "event=payload_rollback target=prev version=${checked.versionCode} path=${checked.apkPath}"
                    )
                    if (checked.versionCode <= shellCode || checked.minShellCode > shellCode) {
                        clearActiveSlot(rootDir)
                        PayloadHostBridge.lastFallbackReason = "rollback_prev_ineligible"
                        return null
                    }
                    // Arm attempt 1 on reverted slot so if prev also crashes it falls back to bundled.
                    writeBootAttempt(rootDir, checked.apkPath, 1)
                }
                candidate = checked
            }

            val apkFile = File(candidate.apkPath)
            if (!apkFile.isFile || apkFile.length() <= 0L) {
                PayloadHostBridge.lastFallbackReason = "apk_missing"
                return null
            }

            val actualSha = PayloadSignatureVerifier.computeFileSha256(apkFile)
            if (candidate.sha256.isNotEmpty() && !actualSha.equals(candidate.sha256, ignoreCase = true)) {
                PayloadHostBridge.lastFallbackReason = "sha256_mismatch"
                return null
            }

            val sig = PayloadSignatureVerifier.verifyApk(apkFile, PayloadSignatureVerifier.PINNED_CERT_SHA256)
            if (!sig.ok) {
                PayloadHostBridge.lastFallbackReason = "sig_invalid:${sig.reason}"
                Log.w(TAG, "event=payload_sig_rejected path=${apkFile.absolutePath} reason=${sig.reason}")
                return null
            }

            // Enforce Android 14-16 W^X read-only requirement before opening PathClassLoader.
            if (isMainProcess) {
                if (!ensureReadOnly0444(apkFile)) {
                    PayloadHostBridge.lastFallbackReason = "chmod_0444_failed"
                    return null
                }
            } else if (!isModeReadOnly(apkFile)) {
                // Non-main subprocess stays strictly read-only: refuse writable DEX rather than mutating fs.
                PayloadHostBridge.lastFallbackReason = "subprocess_writable_apk"
                return null
            }

            val parentLoader = PayloadBootstrap::class.java.classLoader
                ?: return null
            val childLoader = ChildFirstPayloadClassLoader(apkFile.absolutePath, parentLoader)
            val entryCls = childLoader.loadClass(ENTRY_CLASS)
            if (entryCls.classLoader !== childLoader) {
                PayloadHostBridge.lastFallbackReason = "entry_not_child_loaded"
                return null
            }

            PayloadHostBridge.activePayloadVersionCode = candidate.versionCode
            PayloadHostBridge.activePayloadVersionName = candidate.versionName
            PayloadHostBridge.activePayloadApkPath = apkFile.absolutePath
            PayloadHostBridge.activePayloadSha256 = candidate.sha256.ifEmpty { actualSha }
            PayloadHostBridge.activeSource = "hot"
            PayloadHostBridge.lastFallbackReason = fallbackNote
            PayloadHostBridge.setActiveRootDir(if (isMainProcess) rootDir else null)

            Log.i(
                TAG,
                "event=payload_loaded process=$processName version=${candidate.versionName}" +
                    " code=${candidate.versionCode} scheme=${sig.scheme} path=${apkFile.absolutePath}"
            )
            childLoader
        } catch (t: Throwable) {
            resetBridgeToBundled(shellCode, shellName, shellApkPath)
            PayloadHostBridge.lastFallbackReason = "error:${t.javaClass.simpleName}"
            Log.w(TAG, "event=payload_fallback process=$processName err=${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    // ───────────────────────────────────────────── Xposed lifecycle dispatch

    @JvmStatic
    fun dispatchOnModuleLoaded(
        module: XposedModule,
        param: XposedModuleInterface.ModuleLoadedParam
    ) {
        val shellApk = detectShellApkPath()
        PayloadHostBridge.shellApkPath = shellApk

        // Double-guard: Root LSPosed never loads hot payloads.
        if (!EmbeddedSettingsPolicy.integrated(module.frameworkName, null)) {
            PayloadRuntimeEntry.onModuleLoaded(module, param)
            return
        }

        val entryCls: Class<*>? = synchronized(dispatchLock) {
            val loader = resolveForProcess(
                processName = param.processName ?: "",
                shellCode = Version.CODE,
                shellName = Version.NAME,
                shellApkPath = shellApk
            )
            activeLoader = loader
            activeEntryClass = if (loader != null) {
                try {
                    loader.loadClass(ENTRY_CLASS)
                } catch (t: Throwable) {
                    Log.w(TAG, "event=payload_entry_load_failed err=${t.javaClass.simpleName}")
                    resetBridgeToBundled(Version.CODE, Version.NAME, shellApk)
                    PayloadHostBridge.lastFallbackReason = "entry_load_failed"
                    activeLoader = null
                    null
                }
            } else {
                null
            }
            activeEntryClass
        }

        if (entryCls != null) {
            try {
                entryCls.getMethod(
                    "onModuleLoaded",
                    XposedModule::class.java,
                    XposedModuleInterface.ModuleLoadedParam::class.java
                ).invoke(null, module, param)
                return
            } catch (t: Throwable) {
                Log.w(TAG, "event=payload_module_loaded_failed fallback=bundled", t)
                synchronized(dispatchLock) {
                    activeLoader = null
                    activeEntryClass = null
                }
                resetBridgeToBundled(Version.CODE, Version.NAME, shellApk)
                PayloadHostBridge.lastFallbackReason = "entry_module_loaded_failed"
            }
        }

        PayloadRuntimeEntry.onModuleLoaded(module, param)
    }

    @JvmStatic
    fun dispatchOnPackageReady(
        module: XposedModule,
        param: XposedModuleInterface.PackageReadyParam
    ) {
        if (!EmbeddedSettingsPolicy.integrated(module.frameworkName, null)) {
            PayloadRuntimeEntry.onPackageReady(module, param)
            return
        }

        val entryCls = activeEntryClass
        if (entryCls != null) {
            try {
                entryCls.getMethod(
                    "onPackageReady",
                    XposedModule::class.java,
                    XposedModuleInterface.PackageReadyParam::class.java
                ).invoke(null, module, param)
                return
            } catch (t: Throwable) {
                Log.e(TAG, "event=payload_package_ready_failed fallback=bundled", t)
                synchronized(dispatchLock) {
                    activeLoader = null
                    activeEntryClass = null
                }
                resetBridgeToBundled(Version.CODE, Version.NAME, PayloadHostBridge.shellApkPath)
                PayloadHostBridge.lastFallbackReason = "entry_package_ready_failed"
            }
        }

        PayloadRuntimeEntry.onPackageReady(module, param)
    }

    // ───────────────────────────────────────────── Internal helpers

    private fun resetBridgeToBundled(shellCode: Int, shellName: String, shellApkPath: String) {
        PayloadHostBridge.shellVersionCode = shellCode
        PayloadHostBridge.shellVersionName = shellName
        PayloadHostBridge.shellApkPath = shellApkPath
        PayloadHostBridge.activePayloadVersionCode = shellCode
        PayloadHostBridge.activePayloadVersionName = shellName
        PayloadHostBridge.activePayloadApkPath = ""
        PayloadHostBridge.activePayloadSha256 = ""
        PayloadHostBridge.activeSource = "bundled"
        PayloadHostBridge.lastFallbackReason = ""
        PayloadHostBridge.setActiveRootDir(null)
    }

    private fun readBootAttempts(rootDir: File, apkPath: String): Int {
        val file = File(rootDir, BOOT_FILE)
        if (!file.isFile || file.length() <= 0L) return 0
        return try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            if (json.optString("path", "") != apkPath) 0 else json.optInt("attempts", 0)
        } catch (_: Throwable) {
            0
        }
    }

    private fun writeBootAttempt(rootDir: File, apkPath: String, attempts: Int): Boolean {
        val json = JSONObject()
        json.put("path", apkPath)
        json.put("attempts", attempts)
        return writeTextAtomic(rootDir, BOOT_FILE, json.toString())
    }

    private fun writeTextAtomic(rootDir: File, fileName: String, content: String): Boolean {
        return try {
            if (!rootDir.isDirectory && !rootDir.mkdirs()) return false
            val target = File(rootDir, fileName)
            val tmp = File(rootDir, ".$fileName.${Process.myPid()}.${System.nanoTime()}.tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                    out.flush()
                    try {
                        out.fd.sync()
                    } catch (_: Throwable) {
                    }
                }
                if (tmp.renameTo(target)) return true
                if (target.exists()) target.delete()
                tmp.renameTo(target)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun isModeReadOnly(file: File): Boolean {
        try {
            val mode = Os.stat(file.absolutePath).st_mode and 0x1ff
            return (mode and 0x92) == 0 // no u/g/o write bits (0222)
        } catch (_: Throwable) {
        }
        return file.isFile && !file.canWrite()
    }

    private fun resolvePayloadRootDir(pkg: String): File {
        try {
            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getMethod("currentActivityThread").invoke(null)
            if (thread != null) {
                val boundField = at.getDeclaredField("mBoundApplication")
                boundField.isAccessible = true
                val bound = boundField.get(thread)
                if (bound != null) {
                    val infoField = bound.javaClass.getDeclaredField("appInfo")
                    infoField.isAccessible = true
                    val info = infoField.get(bound) as? ApplicationInfo
                    if (info != null && !info.dataDir.isNullOrEmpty()) {
                        return File(File(info.dataDir, "files"), "nk_payload")
                    }
                }
            }
        } catch (_: Throwable) {
        }
        val userId = try {
            Process.myUid() / 100000
        } catch (_: Throwable) {
            0
        }
        return PayloadHostBridge.payloadRootDir(pkg, userId)
    }

    private fun detectShellApkPath(): String {
        try {
            val description = "" + PayloadBootstrap::class.java.classLoader
            val m = Pattern.compile("module=([^,\\]]+\\.apk)").matcher(description)
            if (m.find()) {
                val hit = m.group(1)
                if (hit != null) {
                    val f = File(hit)
                    if (f.isFile) return f.absolutePath
                }
            }
        } catch (_: Throwable) {
        }
        try {
            val cs = PayloadBootstrap::class.java.protectionDomain?.codeSource
            val loc = cs?.location
            if (loc != null) {
                val path = URLDecoder.decode(loc.path, "UTF-8")
                if (path.endsWith(".apk") && File(path).isFile) return path
            }
        } catch (_: Throwable) {
        }
        try {
            val description = "" + PayloadBootstrap::class.java.classLoader
            val m = Pattern.compile("([^\\s\\[\\]\":]+\\.apk)").matcher(description)
            while (m.find()) {
                val path = m.group(1)
                if (path != null && File(path).isFile) return path
            }
        } catch (_: Throwable) {
        }
        return ""
    }

    private fun isUtilitySubprocess(process: String): Boolean {
        val colon = process.indexOf(':')
        if (colon < 0) return false
        val suffix = process.substring(colon + 1).lowercase(Locale.ROOT)
        return suffix == "pushservice" ||
            suffix.contains("crash") ||
            suffix.startsWith("lite") ||
            suffix.startsWith("download") ||
            suffix.startsWith("remote") ||
            suffix == "qqplayerprocess" ||
            suffix == "installerror" ||
            suffix.startsWith("bdservice")
    }
}
