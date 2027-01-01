package org.navkit.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Clean-room crash and bootloop protection for SystemUI process hooks.
 *
 * - Persists process start timestamps in device-protected storage (with in-memory fallback).
 * - Trips SAFE_MODE when >= 3 consecutive crashes happen within 120 seconds.
 * - Clears the crash counter after 60 seconds of stable uptime.
 * - Auto-disables any individual hook tag after >= 5 runtime exceptions.
 */
object SystemUiCrashGuard {

    private const val TAG = "NKCoreSysUiGuard"
    private const val GUARD_FILE_NAME = "nk_sysui_guard.json"
    private const val FALLBACK_CACHE_PATH = "/data/user_de/0/com.android.systemui/cache/$GUARD_FILE_NAME"
    private const val CRASH_WINDOW_MS = 120_000L
    private const val CRASH_THRESHOLD = 3
    private const val STABLE_UPTIME_MS = 60_000L
    private const val HOOK_ERROR_THRESHOLD = 5

    private val fileLock = Any()
    private val installed = AtomicBoolean(false)
    private val safeModeFlag = AtomicBoolean(false)
    private val stabilityScheduled = AtomicBoolean(false)
    private val stableCleared = AtomicBoolean(false)
    private val uncaughtInstalled = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var memCount: Int = 0

    @Volatile
    private var memLastStartMs: Long = 0L

    private val hookErrors = ConcurrentHashMap<String, AtomicInteger>()
    private val disabledHooks: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    fun isSafeMode(ctx: Context? = null): Boolean {
        if (safeModeFlag.get()) return true
        if (ctx != null && appContext == null) {
            appContext = runCatching { ctx.applicationContext ?: ctx }.getOrNull()
        }
        if (!installed.get()) {
            val state = readState(ctx ?: appContext)
            if (state != null) {
                val now = System.currentTimeMillis()
                val withinWindow = now >= state.lastStartMs && (now - state.lastStartMs) <= CRASH_WINDOW_MS
                if (state.safeMode || (withinWindow && state.count >= CRASH_THRESHOLD)) {
                    safeModeFlag.set(true)
                    return true
                }
            }
        }
        return safeModeFlag.get()
    }

    fun install(ctx: Context?) {
        if (ctx != null) {
            appContext = runCatching { ctx.applicationContext ?: ctx }.getOrNull()
        }

        if (installed.compareAndSet(false, true)) {
            val now = System.currentTimeMillis()
            synchronized(fileLock) {
                val prev = readState(appContext)
                val prevCount = prev?.count ?: memCount
                val prevStart = prev?.lastStartMs ?: memLastStartMs
                val withinWindow = prevStart > 0L && now >= prevStart && (now - prevStart) <= CRASH_WINDOW_MS

                val nextCount = if (withinWindow) prevCount + 1 else 1
                val tripSafeMode = (prev?.safeMode == true && withinWindow) || nextCount >= CRASH_THRESHOLD

                memCount = nextCount
                memLastStartMs = now
                if (tripSafeMode) {
                    safeModeFlag.set(true)
                    writeState(appContext, GuardState(nextCount, now, true))
                    Log.w(TAG, "SAFE_MODE entered: consecutive starts=$nextCount within ${CRASH_WINDOW_MS / 1000}s")
                    return
                } else {
                    writeState(appContext, GuardState(nextCount, now, false))
                }
            }
            installUncaughtHandler()
        }

        if (!safeModeFlag.get()) {
            scheduleStabilityReset()
        }
    }

    fun isHookDisabled(tag: String): Boolean {
        return safeModeFlag.get() || disabledHooks.contains(tag)
    }

    fun recordHookError(tag: String, t: Throwable) {
        val count = hookErrors.computeIfAbsent(tag) { AtomicInteger(0) }.incrementAndGet()
        if (count >= HOOK_ERROR_THRESHOLD) {
            if (disabledHooks.add(tag)) {
                Log.w(TAG, "Disabling SystemUI hook '$tag' after $count errors: ${t.javaClass.simpleName}: ${t.message}")
            }
        } else {
            Log.w(TAG, "Hook error #$count in '$tag': ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    inline fun <T> runSafe(tag: String, fallback: T, block: () -> T): T {
        if (isSafeMode() || isHookDisabled(tag)) return fallback
        return try {
            block()
        } catch (t: Throwable) {
            recordHookError(tag, t)
            fallback
        }
    }

    fun statusSummary(): String {
        val disabled = disabledHooks.size
        return "safeMode=${safeModeFlag.get()} starts=$memCount disabledHooks=$disabled"
    }

    private fun installUncaughtHandler() {
        if (!uncaughtInstalled.compareAndSet(false, true)) return
        runCatching {
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching {
                    if (stableCleared.get()) {
                        val now = System.currentTimeMillis()
                        synchronized(fileLock) {
                            val prev = readState(appContext)
                            val prevStart = prev?.lastStartMs ?: memLastStartMs
                            val withinWindow = prevStart > 0L && now >= prevStart && (now - prevStart) <= CRASH_WINDOW_MS
                            val nextCount = if (withinWindow) (prev?.count ?: memCount) + 1 else 1
                            val trip = nextCount >= CRASH_THRESHOLD
                            memCount = nextCount
                            memLastStartMs = now
                            if (trip) safeModeFlag.set(true)
                            writeState(appContext, GuardState(nextCount, now, trip))
                        }
                    }
                }
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    private fun scheduleStabilityReset() {
        val looper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return
        if (!stabilityScheduled.compareAndSet(false, true)) return
        runCatching {
            Handler(looper).postDelayed({
                if (safeModeFlag.get()) return@postDelayed
                stableCleared.set(true)
                synchronized(fileLock) {
                    memCount = 0
                    memLastStartMs = System.currentTimeMillis()
                    writeState(appContext, GuardState(0, memLastStartMs, false))
                }
                Log.i(TAG, "SystemUI stable for ${STABLE_UPTIME_MS / 1000}s; crash counter reset")
            }, STABLE_UPTIME_MS)
        }.onFailure {
            stabilityScheduled.set(false)
        }
    }

    private data class GuardState(
        val count: Int,
        val lastStartMs: Long,
        val safeMode: Boolean,
    )

    private fun resolveGuardFile(ctx: Context?): File? {
        if (ctx != null) {
            runCatching {
                val dpCtx = ctx.createDeviceProtectedStorageContext()
                val dir = dpCtx?.cacheDir
                if (dir != null && (dir.isDirectory || dir.mkdirs())) {
                    return File(dir, GUARD_FILE_NAME)
                }
            }
            runCatching {
                val dir = ctx.cacheDir
                if (dir != null && (dir.isDirectory || dir.mkdirs())) {
                    return File(dir, GUARD_FILE_NAME)
                }
            }
        }
        return runCatching {
            val fallback = File(FALLBACK_CACHE_PATH)
            val parent = fallback.parentFile
            if (parent != null && (parent.isDirectory || parent.mkdirs())) fallback else null
        }.getOrNull()
    }

    private fun readState(ctx: Context?): GuardState? {
        return runCatching {
            val file = resolveGuardFile(ctx) ?: return null
            if (!file.isFile || !file.canRead()) return null
            val raw = file.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) return null
            val json = JSONObject(raw)
            GuardState(
                count = json.optInt("count", 0),
                lastStartMs = json.optLong("lastStartMs", 0L),
                safeMode = json.optBoolean("safeMode", false),
            )
        }.getOrNull()
    }

    private fun writeState(ctx: Context?, state: GuardState) {
        runCatching {
            val file = resolveGuardFile(ctx) ?: return
            val json = JSONObject()
                .put("count", state.count)
                .put("lastStartMs", state.lastStartMs)
                .put("safeMode", state.safeMode)
            val tmp = File(file.parentFile, "$GUARD_FILE_NAME.tmp")
            tmp.writeText(json.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(json.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}
