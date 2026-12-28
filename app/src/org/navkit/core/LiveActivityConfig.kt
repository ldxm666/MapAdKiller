package org.navkit.core

import android.content.Context
import android.content.SharedPreferences
import io.github.libxposed.api.XposedModule
import io.github.libxposed.service.XposedService
import java.util.concurrent.ConcurrentHashMap

/**
 * Live Activity configuration, preference routing, throttling, and payload deduplication.
 *
 * <p>Zero vendor imports: all package/group routing uses literal constants so
 * {@code tools/build_variant.py} compiles cleanly across all slim variants.
 */
class LiveActivityConfig private constructor() {

    /**
     * Thread-safe throttle (>= [minIntervalMs]) and payload-hash deduplication gate.
     */
    class ThrottleGate @JvmOverloads constructor(
        private val minIntervalMs: Long = THROTTLE_MS
    ) {
        private data class Entry(val payloadHash: Int, val acceptedAtMs: Long)

        private val entries = ConcurrentHashMap<String, Entry>()

        fun shouldDeliver(key: String, payloadHash: Int, nowMs: Long): Boolean {
            val prev = entries[key]
            if (prev == null) {
                entries[key] = Entry(payloadHash, nowMs)
                return true
            }
            if (prev.payloadHash == payloadHash) {
                return false
            }
            val elapsed = nowMs - prev.acceptedAtMs
            if (elapsed in 0 until minIntervalMs) {
                return false
            }
            entries[key] = Entry(payloadHash, nowMs)
            return true
        }

        fun reset(key: String) {
            entries.remove(key)
        }

        fun clear() {
            entries.clear()
        }
    }

    companion object {
        const val K_LIVE_ACTIVITY_ENABLED = "live_activity_enabled"
        private const val K_MODULE_SENDER = "live_activity_module_sender"
        const val K_LIVE_ACTIVITY_PLATFORM = "live_activity_platform"

        const val PLATFORM_AUTO = 0
        const val PLATFORM_HYPEROS = 1
        const val PLATFORM_COLOROS = 2
        const val PLATFORM_ANDROID_NATIVE = 3
        const val PLATFORM_OFF = 4

        const val MIN_PLATFORM = PLATFORM_AUTO
        const val MAX_PLATFORM = PLATFORM_OFF
        const val DEFAULT_PLATFORM = PLATFORM_AUTO

        const val THROTTLE_MS = 400L

        const val GROUP_AMAP_REMOTE = "nk_amap_prefs"
        const val GROUP_AMAP_LOCAL = "nk_local_prefs"
        const val GROUP_BAIDU = "nk_bgeo_prefs"
        const val GROUP_TMAP = "nk_tgeo_prefs"

        @Volatile
        private var hostModule: XposedModule? = null

        @Volatile
        private var hostPkg: String? = null

        @Volatile
        private var hostEmbedded: Boolean = false

        @Volatile
        private var hostPrefs: SharedPreferences? = null

        @JvmStatic
        fun normalizePlatform(mode: Int): Int {
            return if (mode in MIN_PLATFORM..MAX_PLATFORM) mode else DEFAULT_PLATFORM
        }

        @JvmStatic
        fun platformLabel(mode: Int): String = when (normalizePlatform(mode)) {
            PLATFORM_AUTO -> "自动适配"
            PLATFORM_HYPEROS -> "小米 HyperOS 超级岛"
            PLATFORM_COLOROS -> "OPPO ColorOS 流体云"
            PLATFORM_ANDROID_NATIVE -> "Android 原生实况"
            PLATFORM_OFF -> "关闭"
            else -> "自动适配"
        }

        @JvmStatic
        fun prefGroupForPkg(pkg: String?, isEmbedded: Boolean): String? = when (pkg) {
            EmbeddedSettingsPolicy.AMAP -> if (isEmbedded) GROUP_AMAP_LOCAL else GROUP_AMAP_REMOTE
            EmbeddedSettingsPolicy.BAIDU -> GROUP_BAIDU
            EmbeddedSettingsPolicy.TENCENT -> GROUP_TMAP
            else -> null
        }

        @JvmStatic
        fun remoteGroupForPkg(pkg: String?): String? = when (pkg) {
            EmbeddedSettingsPolicy.AMAP -> GROUP_AMAP_REMOTE
            EmbeddedSettingsPolicy.BAIDU -> GROUP_BAIDU
            EmbeddedSettingsPolicy.TENCENT -> GROUP_TMAP
            else -> null
        }

        @JvmStatic
        fun allRemoteGroups(): Array<String> = arrayOf(GROUP_AMAP_REMOTE, GROUP_BAIDU, GROUP_TMAP)

        /**
         * Host-side binding invoked from [MainHook.onPackageReady] / [LiveActivityHook.install].
         * Reads from [XposedModule.getRemotePreferences] in module mode or
         * [Context.getSharedPreferences] in embedded mode (without depending on core.App.service()).
         */
        @JvmStatic
        fun attachHost(mod: XposedModule?, pkg: String?, isEmbedded: Boolean): SharedPreferences? {
            hostModule = mod
            hostPkg = pkg
            hostEmbedded = isEmbedded
            val group = prefGroupForPkg(pkg, isEmbedded) ?: return null
            val resolved: SharedPreferences? = if (isEmbedded) {
                HostPrefs.local(group)
            } else {
                try {
                    mod?.getRemotePreferences(group)
                } catch (_: Throwable) {
                    null
                }
            }
            if (resolved != null) {
                hostPrefs = resolved
            }
            return resolved
        }

        /**
         * Late-binding helper when host [Context] becomes available after [attachHost]
         * (common in embedded builds before Application creation).
         */
        @JvmStatic
        fun attachHostContext(context: Context?, pkg: String?, isEmbedded: Boolean): SharedPreferences? {
            if (context == null) return hostPrefs
            hostPkg = pkg ?: context.packageName
            hostEmbedded = isEmbedded
            if (!isEmbedded) return hostPrefs
            val group = prefGroupForPkg(hostPkg, true) ?: return null
            val prefs = try {
                context.getSharedPreferences(group, Context.MODE_PRIVATE)
            } catch (_: Throwable) {
                null
            }
            if (prefs != null) hostPrefs = prefs
            return prefs
        }

        @JvmStatic
        fun currentHostPrefs(): SharedPreferences? {
            val cached = hostPrefs
            if (cached != null) return cached
            val pkg = hostPkg ?: return null
            val group = prefGroupForPkg(pkg, hostEmbedded) ?: return null
            if (hostEmbedded) {
                val local = HostPrefs.local(group)
                if (local != null) {
                    hostPrefs = local
                    return local
                }
            } else {
                val mod = hostModule
                if (mod != null) {
                    try {
                        val rp: SharedPreferences? = mod.getRemotePreferences(group)
                        if (rp != null) {
                            hostPrefs = rp
                            return rp
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            return null
        }

        @JvmStatic
        fun isEnabled(): Boolean {
            val sp = currentHostPrefs()
            if (sp != null) {
                return try {
                    sp.getBoolean(K_LIVE_ACTIVITY_ENABLED, true)
                } catch (_: Throwable) {
                    true
                }
            }
            if (hostEmbedded) {
                val pkg = hostPkg
                val group = prefGroupForPkg(pkg, true)
                if (group != null) {
                    val early = HostPrefs.readEarlyLocal(group)
                    val v = early[K_LIVE_ACTIVITY_ENABLED]
                    if (v is Boolean) return v
                }
            }
            return true
        }

        @JvmStatic
        fun platformMode(): Int {
            val sp = currentHostPrefs()
            if (sp != null) {
                return readPlatformInt(sp)
            }
            if (hostEmbedded) {
                val group = prefGroupForPkg(hostPkg, true)
                if (group != null) {
                    val early = HostPrefs.readEarlyLocal(group)
                    val raw = early[K_LIVE_ACTIVITY_PLATFORM]
                    val parsed = coercePlatform(raw)
                    if (parsed != null) return parsed
                }
            }
            return DEFAULT_PLATFORM
        }

        @JvmStatic
        fun effectivePlatformMode(): Int {
            if (!isEnabled()) return PLATFORM_OFF
            return platformMode()
        }

        // ── Module UI / FloatingPanel Read & Write Helpers (for M4) ──────────────────────

        @JvmStatic
        fun readEnabled(pkg: String?): Boolean {
            val sp = resolveWritablePrefs(pkg)
            if (sp != null) {
                return try {
                    sp.getBoolean(K_LIVE_ACTIVITY_ENABLED, true)
                } catch (_: Throwable) {
                    true
                }
            }
            val svc: XposedService? = App.service()
            if (svc != null) {
                val groups = if (pkg != null) listOfNotNull(remoteGroupForPkg(pkg)) else allRemoteGroups().toList()
                for (g in groups) {
                    try {
                        val rp = svc.getRemotePreferences(g)
                        if (rp.contains(K_LIVE_ACTIVITY_ENABLED)) {
                            return rp.getBoolean(K_LIVE_ACTIVITY_ENABLED, true)
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            return true
        }

        @JvmStatic
        fun writeEnabled(pkg: String?, enabled: Boolean): Boolean {
            if (pkg != null) {
                return writeBoolToGroup(pkg, enabled)
            }
            return writeEnabledAll(enabled)
        }

        @JvmStatic
        fun writeEnabledAll(enabled: Boolean): Boolean {
            if (App.embedded()) {
                val host = HostPrefs.hostContext()?.packageName ?: App.app()?.packageName
                if (host != null) return writeBoolToGroup(host, enabled)
            }
            return writeBooleanAll(K_LIVE_ACTIVITY_ENABLED, enabled)
        }

        // The new sender is opt-in. An unavailable service must not enable forwarding.
        fun moduleSender(pkg: String? = null): Boolean = try {
            val prefs = if (hostPkg != null) currentHostPrefs() else
                App.service()?.getRemotePreferences(remoteGroupForPkg(pkg) ?: GROUP_AMAP_REMOTE)
            prefs?.getBoolean(K_MODULE_SENDER, false) == true
        } catch (_: Exception) { false }

        fun writeModuleSender(enabled: Boolean): Boolean =
            !App.embedded() && writeBooleanAll(K_MODULE_SENDER, enabled)

        /** The stored choice is dormant outside standalone Android 16+ native mode. */
        fun nativeSenderActive(): Boolean {
            if (android.os.Build.VERSION.SDK_INT < 36 || hostEmbedded || !moduleSender() || !isEnabled()) return false
            return when (val mode = platformMode()) {
                PLATFORM_ANDROID_NATIVE -> true
                PLATFORM_AUTO -> LiveActivityPlatform.resolveStrategy(HostPrefs.hostContext(), mode) ==
                    LiveActivityPlatform.Strategy.ANDROID_NATIVE
                else -> false
            }
        }

        private fun writeBooleanAll(key: String, enabled: Boolean): Boolean {
            val svc = App.service() ?: return false
            var anyOk = false
            for (group in allRemoteGroups()) {
                try {
                    if (svc.getRemotePreferences(group).edit().putBoolean(key, enabled).commit()) {
                        anyOk = true
                    }
                } catch (_: Throwable) {
                }
            }
            return anyOk
        }

        @JvmStatic
        fun readPlatform(pkg: String?): Int {
            val sp = resolveWritablePrefs(pkg)
            if (sp != null) {
                return readPlatformInt(sp)
            }
            val svc: XposedService? = App.service()
            if (svc != null) {
                val groups = if (pkg != null) listOfNotNull(remoteGroupForPkg(pkg)) else allRemoteGroups().toList()
                for (g in groups) {
                    try {
                        val rp = svc.getRemotePreferences(g)
                        if (rp.contains(K_LIVE_ACTIVITY_PLATFORM)) {
                            return readPlatformInt(rp)
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            return DEFAULT_PLATFORM
        }

        @JvmStatic
        fun writePlatform(pkg: String?, mode: Int): Boolean {
            val norm = normalizePlatform(mode)
            if (pkg != null) {
                return writeIntToGroup(pkg, norm)
            }
            return writePlatformAll(norm)
        }

        @JvmStatic
        fun writePlatformAll(mode: Int): Boolean {
            val norm = normalizePlatform(mode)
            if (App.embedded()) {
                val host = HostPrefs.hostContext()?.packageName ?: App.app()?.packageName
                if (host != null) return writeIntToGroup(host, norm)
            }
            val svc = App.service() ?: return false
            var anyOk = false
            for (group in allRemoteGroups()) {
                try {
                    if (svc.getRemotePreferences(group).edit().putInt(K_LIVE_ACTIVITY_PLATFORM, norm).commit()) {
                        anyOk = true
                    }
                } catch (_: Throwable) {
                }
            }
            return anyOk
        }

        private fun resolveWritablePrefs(pkg: String?): SharedPreferences? {
            if (App.embedded() || (pkg != null && EmbeddedSettingsPolicy.isHostPackage(pkg) && App.service() == null)) {
                val p = pkg ?: HostPrefs.hostContext()?.packageName ?: App.app()?.packageName
                val localGroup = prefGroupForPkg(p, true) ?: return null
                return HostPrefs.local(localGroup)
            }
            val svc = App.service() ?: return null
            val group = remoteGroupForPkg(pkg) ?: return null
            return try {
                svc.getRemotePreferences(group)
            } catch (_: Throwable) {
                null
            }
        }

        private fun writeBoolToGroup(pkg: String, value: Boolean): Boolean {
            if (App.embedded()) {
                val localGroup = prefGroupForPkg(pkg, true) ?: return false
                val local = HostPrefs.local(localGroup) ?: return false
                return try {
                    local.edit().putBoolean(K_LIVE_ACTIVITY_ENABLED, value).commit()
                } catch (_: Throwable) {
                    false
                }
            }
            val svc = App.service() ?: return false
            val remoteGroup = remoteGroupForPkg(pkg) ?: return false
            return try {
                svc.getRemotePreferences(remoteGroup).edit().putBoolean(K_LIVE_ACTIVITY_ENABLED, value).commit()
            } catch (_: Throwable) {
                false
            }
        }

        private fun writeIntToGroup(pkg: String, value: Int): Boolean {
            if (App.embedded()) {
                val localGroup = prefGroupForPkg(pkg, true) ?: return false
                val local = HostPrefs.local(localGroup) ?: return false
                return try {
                    local.edit().putInt(K_LIVE_ACTIVITY_PLATFORM, value).commit()
                } catch (_: Throwable) {
                    false
                }
            }
            val svc = App.service() ?: return false
            val remoteGroup = remoteGroupForPkg(pkg) ?: return false
            return try {
                svc.getRemotePreferences(remoteGroup).edit().putInt(K_LIVE_ACTIVITY_PLATFORM, value).commit()
            } catch (_: Throwable) {
                false
            }
        }

        @JvmStatic
        fun readPlatformInt(sp: SharedPreferences): Int {
            try {
                if (sp.contains(K_LIVE_ACTIVITY_PLATFORM)) {
                    val all = try { sp.all } catch (_: Throwable) { null }
                    if (all != null && all.containsKey(K_LIVE_ACTIVITY_PLATFORM)) {
                        coercePlatform(all[K_LIVE_ACTIVITY_PLATFORM])?.let { return it }
                    }
                    return normalizePlatform(sp.getInt(K_LIVE_ACTIVITY_PLATFORM, DEFAULT_PLATFORM))
                }
            } catch (_: Throwable) {
                try {
                    val s = sp.getString(K_LIVE_ACTIVITY_PLATFORM, null)
                    coercePlatform(s)?.let { return it }
                } catch (_: Throwable) {
                }
            }
            return DEFAULT_PLATFORM
        }

        private fun coercePlatform(raw: Any?): Int? = when (raw) {
            is Int -> normalizePlatform(raw)
            is Long -> normalizePlatform(raw.toInt())
            is Short -> normalizePlatform(raw.toInt())
            is Byte -> normalizePlatform(raw.toInt())
            is String -> raw.trim().toIntOrNull()?.let { normalizePlatform(it) }
            else -> null
        }
    }
}
