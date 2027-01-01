package org.navkit.core

import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Parent-first runtime bridge shared between the installed Bootstrap Shell and any active
 * child-first hot-update payload.
 *
 * <p>Holds active version/path telemetry, exposes the main-process health confirmation callback
 * that disarms the 2-crash rollback guard, and bridges POI mask providers from the child
 * payload into the parent-first JNI class [NativeLabelAssets].
 */
object PayloadHostBridge {

    const val ABI_EPOCH = 1

    @JvmField
    @Volatile
    var shellVersionCode: Int = Version.CODE

    @JvmField
    @Volatile
    var shellVersionName: String = Version.NAME

    @JvmField
    @Volatile
    var shellApkPath: String = ""

    @JvmField
    @Volatile
    var activePayloadVersionCode: Int = Version.CODE

    @JvmField
    @Volatile
    var activePayloadVersionName: String = Version.NAME

    @JvmField
    @Volatile
    var activePayloadApkPath: String = ""

    @JvmField
    @Volatile
    var activePayloadSha256: String = ""

    /** Either `"bundled"` or `"hot"`. */
    @JvmField
    @Volatile
    var activeSource: String = "bundled"

    @JvmField
    @Volatile
    var lastFallbackReason: String = ""

    @Volatile
    private var activeRootDir: File? = null

    private val healthMarked = AtomicBoolean(false)

    @Volatile
    private var amapMaskProvider: (() -> Int)? = null

    @Volatile
    private var baiduVisibleProvider: (() -> Boolean)? = null

    @JvmStatic
    fun isHotPayloadActive(): Boolean {
        return activeSource == "hot" && activePayloadApkPath.isNotEmpty()
    }

    @JvmStatic
    fun activeVersionLabel(): String {
        val shellLabel = formatVersion(shellVersionName, shellVersionCode)
        if (!isHotPayloadActive()) {
            return shellLabel
        }
        val payloadLabel = formatVersion(activePayloadVersionName, activePayloadVersionCode)
        return "$payloadLabel (热更 · 壳 $shellLabel)"
    }

    /**
     * Marks the current hot payload runtime healthy in the main process, clearing `boot.json`
     * so normal restarts never trip the 2-crash automatic rollback circuit breaker.
     */
    @JvmStatic
    fun markRuntimeHealthy() {
        val dir = activeRootDir ?: return
        if (!isHotPayloadActive()) return
        if (!healthMarked.compareAndSet(false, true)) return
        PayloadBootstrap.clearBootAttempt(dir)
    }

    @JvmStatic
    fun setNativeMaskProviders(amapMask: (() -> Int)?, baiduVisible: (() -> Boolean)?) {
        amapMaskProvider = amapMask
        baiduVisibleProvider = baiduVisible
    }

    @JvmStatic
    fun configureStyleMask(map: Int, hiddenMask: Int) {
        NativeLabelAssets.configureMask(map, hiddenMask)
    }

    @JvmStatic
    @JvmOverloads
    fun payloadRootDir(hostPkg: String, userId: Int = 0): File {
        return File("/data/user/$userId/$hostPkg/files/nk_payload")
    }

    @JvmStatic
    fun payloadRootDir(context: Context): File {
        return File(context.filesDir, "nk_payload")
    }

    @JvmStatic
    internal fun setActiveRootDir(dir: File?) {
        activeRootDir = dir
        healthMarked.set(false)
    }

    @JvmStatic
    internal fun resolveAmapPoiMask(): Int? {
        val provider = amapMaskProvider ?: return null
        return try {
            provider.invoke()
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    internal fun resolveBaiduPoiVisible(): Boolean? {
        val provider = baiduVisibleProvider ?: return null
        return try {
            provider.invoke()
        } catch (_: Throwable) {
            null
        }
    }

    private fun formatVersion(name: String, code: Int): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return "v$code"
        return if (trimmed.startsWith("v", ignoreCase = true)) trimmed else "v$trimmed"
    }
}
