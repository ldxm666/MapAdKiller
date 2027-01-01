package org.navkit.core

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import java.util.Locale

/**
 * Unified ROM, runtime, and Root SystemUI hook capability detector for native island rendering.
 *
 * <p>Compiles cleanly on {@code compileSdk = 34}: all Android 16 (API 36+) APIs use reflection.
 * Zero vendor map imports so all slim non-root variants compile cleanly.
 */
object IslandCapability {

    enum class Vendor {
        HYPEROS,
        COLOROS,
        SAMSUNG,
        ORIGINOS,
        FLYME,
        AOSP_OTHER
    }

    enum class RenderRoute {
        HYPEROS_CUSTOM_RV,
        HYPEROS_TEMPLATE_V2,
        COLOROS_ROOT_FLUID_CLOUD,
        ANDROID_LIVE_UPDATE,
        NATIVE_CUSTOM_REMOTE_VIEWS,
        STANDARD_RICH_NOTIFICATION
    }

    data class Snapshot @JvmOverloads constructor(
        @JvmField val vendor: Vendor,
        @JvmField val apiLevel: Int,
        @JvmField val isEmbedded: Boolean,
        @JvmField val hyperFocusProtocol: Int,
        @JvmField val hyperIslandFeature: Boolean,
        @JvmField val isInternationalBuild: Boolean,
        @JvmField val hyperCanShowFocus: Boolean,
        @JvmField val hyperSystemUiHookActive: Boolean,
        @JvmField val hyperCustomFocusUnlocked: Boolean,
        @JvmField val hyperXmsUnlocked: Boolean,
        @JvmField val colorOsVersion: Int,
        @JvmField val colorOsSystemUiHookActive: Boolean,
        @JvmField val colorOsCustomViewReady: Boolean,
        @JvmField val canPostPromoted: Boolean,
        @JvmField val preferredRoute: RenderRoute
    ) {
        fun summaryText(): String = buildString {
            append("route=").append(preferredRoute.name)
            append(" vendor=").append(vendor.name)
            append(" api=").append(apiLevel)
            append(" embedded=").append(isEmbedded)
            if (vendor == Vendor.HYPEROS) {
                append(" proto=").append(hyperFocusProtocol)
                append(" island=").append(hyperIslandFeature)
                append(" intl=").append(isInternationalBuild)
                append(" canFocus=").append(hyperCanShowFocus)
                append(" hook=").append(hyperSystemUiHookActive)
                append(" customRv=").append(hyperCustomFocusUnlocked)
                append(" xms=").append(hyperXmsUnlocked)
            }
            if (vendor == Vendor.COLOROS) {
                append(" coloros=").append(colorOsVersion)
                append(" hook=").append(colorOsSystemUiHookActive)
                append(" customView=").append(colorOsCustomViewReady)
            }
            append(" promoted=").append(canPostPromoted)
        }
    }

    private data class HookProbeCache(
        val hyperActive: Boolean = false,
        val hyperCustomFocus: Boolean = false,
        val hyperXms: Boolean = false,
        val colorOsActive: Boolean = false,
        val colorOsCustomViewReady: Boolean = false,
        val safeMode: Boolean = false,
        val summary: String = "",
        val updatedAtMs: Long = 0L
    )

    const val ACTION_HOOK_PING = "org.navkit.geoassist.ISLAND_HOOK_PING"
    const val ACTION_HOOK_PONG = "org.navkit.geoassist.ISLAND_HOOK_PONG"
    const val METHOD_ISLAND_PROBE = "nk_island_probe"

    private const val URI_MIUI_PUBLIC = "content://miui.statusbar.notification.public"
    private const val URI_STATUSBAR_NOTIF = "content://statusbar.notification"
    private const val SYNC_PROBE_TTL_MS = 5_000L
    private const val PING_MIN_INTERVAL_MS = 5_000L

    @Volatile
    private var hookCache = HookProbeCache()

    @Volatile
    private var lastSyncProbeAtMs = 0L

    @Volatile
    private var lastPingAtMs = 0L

    @Volatile
    private var pongRegistered = false

    private val pongReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null || intent.action != ACTION_HOOK_PONG) return
            val extras = intent.extras ?: return
            updateHookProbeFromBundle(extras)
        }
    }

    /** Deterministic fallback ladder resolving the highest-fidelity native rendering route. */
    @JvmStatic
    @JvmOverloads
    fun resolveRoute(snapshot: Snapshot, hostAuthorizedHyperOs: Boolean = false): RenderRoute {
        if (snapshot.vendor == Vendor.HYPEROS && !snapshot.isEmbedded &&
            (snapshot.hyperCustomFocusUnlocked || snapshot.isInternationalBuild) &&
            snapshot.hyperFocusProtocol >= 2
        ) {
            return RenderRoute.HYPEROS_CUSTOM_RV
        }
        if (snapshot.vendor == Vendor.HYPEROS &&
            ((!snapshot.isEmbedded && snapshot.hyperXmsUnlocked) || snapshot.isInternationalBuild || hostAuthorizedHyperOs) &&
            snapshot.hyperFocusProtocol >= 1
        ) {
            return RenderRoute.HYPEROS_TEMPLATE_V2
        }
        if (snapshot.isEmbedded) {
            val auto = LiveActivityConfig.PLATFORM_AUTO
            val strategy = LiveActivityPlatform.resolveStrategyForEnv(
                auto, snapshot.vendor == Vendor.HYPEROS, snapshot.hyperFocusProtocol,
                snapshot.hyperIslandFeature, snapshot.vendor == Vendor.COLOROS,
                snapshot.canPostPromoted, snapshot.apiLevel, true, snapshot.isInternationalBuild
            )
            return LiveActivityPlatform.embeddedRoute(strategy, snapshot.apiLevel, auto)
                ?: RenderRoute.STANDARD_RICH_NOTIFICATION
        }
        if (snapshot.vendor == Vendor.COLOROS && !snapshot.isEmbedded &&
            snapshot.colorOsSystemUiHookActive
        ) {
            return RenderRoute.COLOROS_ROOT_FLUID_CLOUD
        }
        if (snapshot.apiLevel >= 36 && snapshot.canPostPromoted) {
            return RenderRoute.ANDROID_LIVE_UPDATE
        }
        if (snapshot.apiLevel >= 36 && snapshot.vendor == Vendor.HYPEROS && snapshot.hyperIslandFeature) {
            return RenderRoute.ANDROID_LIVE_UPDATE
        }
        if (snapshot.apiLevel in 26..35 && !snapshot.isEmbedded) {
            return RenderRoute.NATIVE_CUSTOM_REMOTE_VIEWS
        }
        return RenderRoute.STANDARD_RICH_NOTIFICATION
    }

    /** Deterministic environment builder for unit tests without device framework calls. */
    @JvmStatic
    @JvmOverloads
    fun probeForEnv(
        vendor: Vendor,
        apiLevel: Int,
        isEmbedded: Boolean = false,
        hyperFocusProtocol: Int = 0,
        hyperIslandFeature: Boolean = false,
        isInternationalBuild: Boolean = false,
        hyperCanShowFocus: Boolean = false,
        hyperSystemUiHookActive: Boolean = false,
        hyperCustomFocusUnlocked: Boolean = false,
        hyperXmsUnlocked: Boolean = false,
        colorOsVersion: Int = 0,
        colorOsSystemUiHookActive: Boolean = false,
        colorOsCustomViewReady: Boolean = false,
        canPostPromoted: Boolean = false,
        hostAuthorizedHyperOs: Boolean = false
    ): Snapshot {
        val raw = Snapshot(
            vendor = vendor,
            apiLevel = apiLevel,
            isEmbedded = isEmbedded,
            hyperFocusProtocol = hyperFocusProtocol,
            hyperIslandFeature = hyperIslandFeature,
            isInternationalBuild = isInternationalBuild,
            hyperCanShowFocus = hyperCanShowFocus,
            hyperSystemUiHookActive = hyperSystemUiHookActive,
            hyperCustomFocusUnlocked = hyperCustomFocusUnlocked,
            hyperXmsUnlocked = hyperXmsUnlocked,
            colorOsVersion = colorOsVersion,
            colorOsSystemUiHookActive = colorOsSystemUiHookActive,
            colorOsCustomViewReady = colorOsCustomViewReady,
            canPostPromoted = canPostPromoted,
            preferredRoute = RenderRoute.STANDARD_RICH_NOTIFICATION
        )
        return raw.copy(preferredRoute = resolveRoute(raw, hostAuthorizedHyperOs))
    }

    /** Live runtime probe combining ROM props, SystemUI provider/broadcast hook state, and API 36 promotion. */
    @JvmStatic
    @JvmOverloads
    fun probe(
        context: Context?,
        targetPkg: String? = null,
        isEmbedded: Boolean = HostPrefs.embedded() || EmbeddedSettingsPolicy.integrated(null, context),
        hostAuthorizedHyperOs: Boolean = false
    ): Snapshot {
        val vendor = detectVendor()
        val apiLevel = Build.VERSION.SDK_INT
        val hyperProto = if (vendor == Vendor.HYPEROS) readHyperFocusProtocol(context) else 0
        val hyperIsland = if (vendor == Vendor.HYPEROS) isHyperIslandFeatureEnabled() else false
        val intl = if (vendor == Vendor.HYPEROS) isInternationalHyperOs() else false
        val canShowFocus = if (vendor == Vendor.HYPEROS) queryCanShowFocus(context, targetPkg) else false
        val colorOsVer = if (vendor == Vendor.COLOROS) readColorOsVersion() else 0
        val canPromoted = canPostPromotedNotifications(context)

        if (!isEmbedded && context != null) {
            if (vendor == Vendor.HYPEROS) {
                refreshHyperOsSyncProbe(context)
            }
            if (vendor == Vendor.COLOROS || (vendor == Vendor.HYPEROS && !hookCache.hyperActive)) {
                registerPongReceiver(context)
                sendHookPing(context)
            }
        }

        val cached = hookCache
        val hyperHookActive = !isEmbedded && !cached.safeMode && cached.hyperActive
        val hyperCustom = hyperHookActive && cached.hyperCustomFocus
        val hyperXms = hyperHookActive && cached.hyperXms
        val colorOsHookActive = !isEmbedded && !cached.safeMode && cached.colorOsActive
        val colorOsCustom = colorOsHookActive && cached.colorOsCustomViewReady

        return probeForEnv(
            vendor = vendor,
            apiLevel = apiLevel,
            isEmbedded = isEmbedded,
            hyperFocusProtocol = hyperProto,
            hyperIslandFeature = hyperIsland,
            isInternationalBuild = intl,
            hyperCanShowFocus = canShowFocus,
            hyperSystemUiHookActive = hyperHookActive,
            hyperCustomFocusUnlocked = hyperCustom,
            hyperXmsUnlocked = hyperXms,
            colorOsVersion = colorOsVer,
            colorOsSystemUiHookActive = colorOsHookActive,
            colorOsCustomViewReady = colorOsCustom,
            canPostPromoted = canPromoted,
            hostAuthorizedHyperOs = hostAuthorizedHyperOs
        )
    }

    /** Update cached SystemUI hook probe state (invoked by pong receiver or tests). */
    @JvmStatic
    @JvmOverloads
    fun updateHookProbe(
        vendor: String,
        active: Boolean,
        customFocus: Boolean = false,
        passXms: Boolean = false,
        colorOsCustomViewReady: Boolean = false,
        safeMode: Boolean = false,
        summary: String = ""
    ) {
        val now = SystemClock.uptimeMillis()
        val lower = vendor.trim().lowercase(Locale.ROOT)
        val effectiveActive = active && !safeMode
        val prev = hookCache
        hookCache = when {
            lower.contains("hyper") || lower.contains("miui") || lower.contains("xiaomi") -> prev.copy(
                hyperActive = effectiveActive,
                hyperCustomFocus = effectiveActive && customFocus,
                hyperXms = effectiveActive && passXms,
                safeMode = safeMode,
                summary = summary.ifBlank { prev.summary },
                updatedAtMs = now
            )
            lower.contains("color") || lower.contains("oplus") || lower.contains("oppo") -> prev.copy(
                colorOsActive = effectiveActive,
                colorOsCustomViewReady = effectiveActive && colorOsCustomViewReady,
                safeMode = safeMode,
                summary = summary.ifBlank { prev.summary },
                updatedAtMs = now
            )
            else -> prev.copy(
                safeMode = safeMode,
                summary = summary.ifBlank { prev.summary },
                updatedAtMs = now
            )
        }
    }

    /** Parse hook probe response extras from either synchronous provider call or async pong broadcast. */
    @JvmStatic
    fun updateHookProbeFromBundle(extras: Bundle?) {
        if (extras == null) return
        val vendor = extras.getString("vendor").orEmpty()
        val active = extras.getBoolean("active", false) || extras.getBoolean("fluidCloud", false)
        val customFocus = extras.getBoolean("customFocus", false)
        val passXms = extras.getBoolean("passXms", false)
        val colorCustom = extras.getBoolean("customViewReady", false)
        val safeMode = extras.getBoolean("safeMode", false)
        val summary = extras.getString("summary").orEmpty()
        updateHookProbe(
            vendor = vendor,
            active = active,
            customFocus = customFocus,
            passXms = passXms,
            colorOsCustomViewReady = colorCustom,
            safeMode = safeMode,
            summary = summary
        )
    }

    /** Register dynamic receiver for SystemUI hook pong responses (idempotent). */
    @JvmStatic
    fun registerPongReceiver(context: Context?) {
        if (context == null || pongRegistered) return
        synchronized(this) {
            if (pongRegistered) return
            val app = context.applicationContext ?: context
            runCatching {
                val filter = IntentFilter(ACTION_HOOK_PONG)
                if (Build.VERSION.SDK_INT >= 33) {
                    app.registerReceiver(pongReceiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    app.registerReceiver(pongReceiver, filter)
                }
                pongRegistered = true
            }
        }
    }

    /** Send throttled async probe broadcast to SystemUI hook (used for ColorOS & HyperOS backup). */
    @JvmStatic
    @JvmOverloads
    fun sendHookPing(context: Context?, force: Boolean = false) {
        if (context == null) return
        val now = SystemClock.uptimeMillis()
        if (!force && lastPingAtMs > 0L && (now - lastPingAtMs) in 0L until PING_MIN_INTERVAL_MS) return
        lastPingAtMs = now
        val app = context.applicationContext ?: context
        runCatching {
            val intent = Intent(ACTION_HOOK_PING).setPackage("com.android.systemui")
            app.sendBroadcast(intent)
        }
    }

    /** Force next [probe] to re-query SystemUI providers immediately. */
    @JvmStatic
    fun invalidateCache() {
        lastSyncProbeAtMs = 0L
        lastPingAtMs = 0L
    }

    /** Reset all cached hook state (for unit tests). */
    @JvmStatic
    fun resetForTest() {
        hookCache = HookProbeCache()
        lastSyncProbeAtMs = 0L
        lastPingAtMs = 0L
    }

    /** Synchronous HyperOS SystemUI probe: query public provider FIRST (per HyperOS 3 permission model). */
    private fun refreshHyperOsSyncProbe(context: Context) {
        val now = SystemClock.uptimeMillis()
        if (lastSyncProbeAtMs > 0L && (now - lastSyncProbeAtMs) in 0L until SYNC_PROBE_TTL_MS) return
        lastSyncProbeAtMs = now
        val cr = context.contentResolver ?: return
        val uris = arrayOf(URI_MIUI_PUBLIC, URI_STATUSBAR_NOTIF)
        for (uri in uris) {
            val res = runCatching {
                cr.call(Uri.parse(uri), METHOD_ISLAND_PROBE, null, Bundle())
            }.getOrNull()
            if (res != null && (res.containsKey("active") || res.containsKey("customFocus") || res.containsKey("safeMode"))) {
                if (!res.containsKey("vendor")) res.putString("vendor", "hyperos")
                updateHookProbeFromBundle(res)
                return
            }
        }
    }

    @JvmStatic
    fun detectVendor(): Vendor = detectVendorForEnv(
        manufacturer = Build.MANUFACTURER,
        brand = Build.BRAND,
        miOsVersion = sysProp("ro.mi.os.version.name"),
        miuiVersion = sysProp("ro.miui.ui.version.name"),
        hyperOsProp = sysProp("ro.build.version.hyperos"),
        islandFeature = isHyperIslandFeatureEnabled(),
        oplusRom = sysProp("ro.build.version.oplusrom").ifEmpty { sysProp("ro.build.version.opporom") },
        oplusVersion = sysProp("ro.oplus.version").ifEmpty { sysProp("ro.build.version.realmeui") },
        vivoVersion = sysProp("ro.vivo.os.version"),
        displayId = Build.DISPLAY
    )

    @JvmStatic
    @JvmOverloads
    fun detectVendorForEnv(
        manufacturer: String?,
        brand: String?,
        miOsVersion: String = "",
        miuiVersion: String = "",
        hyperOsProp: String = "",
        islandFeature: Boolean = false,
        oplusRom: String = "",
        oplusVersion: String = "",
        vivoVersion: String = "",
        displayId: String? = ""
    ): Vendor {
        val mfg = manufacturer.orEmpty().lowercase(Locale.ROOT)
        val br = brand.orEmpty().lowercase(Locale.ROOT)
        if (mfg.contains("xiaomi") || mfg.contains("redmi") || mfg.contains("poco") || mfg.contains("blackshark") ||
            br.contains("xiaomi") || br.contains("redmi") || br.contains("poco") ||
            miOsVersion.isNotEmpty() || miuiVersion.isNotEmpty() || hyperOsProp.isNotEmpty() || islandFeature
        ) {
            return Vendor.HYPEROS
        }
        if (mfg.contains("oppo") || mfg.contains("oneplus") || mfg.contains("realme") ||
            br.contains("oppo") || br.contains("oneplus") || br.contains("realme") ||
            oplusRom.isNotEmpty() || oplusVersion.isNotEmpty()
        ) {
            return Vendor.COLOROS
        }
        if (mfg.contains("samsung") || br.contains("samsung")) {
            return Vendor.SAMSUNG
        }
        if (mfg.contains("vivo") || mfg.contains("iqoo") || br.contains("vivo") || br.contains("iqoo") ||
            vivoVersion.isNotEmpty()
        ) {
            return Vendor.ORIGINOS
        }
        if (mfg.contains("meizu") || br.contains("meizu") ||
            displayId.orEmpty().lowercase(Locale.ROOT).contains("flyme")
        ) {
            return Vendor.FLYME
        }
        return Vendor.AOSP_OTHER
    }

    @JvmStatic
    fun parseColorOsVersion(raw: String?): Int {
        if (raw.isNullOrBlank()) return 0
        val match = Regex("""(\d{1,2})""").find(raw) ?: return 0
        return match.groupValues[1].toIntOrNull() ?: 0
    }

    @JvmStatic
    fun readColorOsVersion(): Int {
        val candidates = arrayOf(
            sysProp("ro.build.version.oplusrom"),
            sysProp("ro.build.version.opporom"),
            sysProp("ro.oplus.version"),
            sysProp("ro.build.version.realmeui")
        )
        for (raw in candidates) {
            val v = parseColorOsVersion(raw)
            if (v > 0) return v
        }
        return 0
    }

    @JvmStatic
    fun readHyperFocusProtocol(context: Context?): Int {
        if (context == null) return 0
        return runCatching {
            Settings.System.getInt(context.contentResolver, "notification_focus_protocol", 0)
        }.getOrDefault(0)
    }

    @JvmStatic
    fun isHyperIslandFeatureEnabled(): Boolean {
        val raw = sysProp("persist.sys.feature.island")
        return raw == "1" || raw.equals("true", ignoreCase = true)
    }

    @JvmStatic
    fun isInternationalHyperOs(): Boolean {
        runCatching {
            val cls = Class.forName("miui.os.Build")
            if (cls.getField("IS_INTERNATIONAL_BUILD").getBoolean(null)) return true
        }
        val modDevice = sysProp("ro.product.mod_device").lowercase(Locale.ROOT)
        return modDevice.endsWith("_global") ||
            modDevice.contains("_eea_") ||
            modDevice.contains("_in_") ||
            modDevice.contains("_tw_") ||
            modDevice.contains("_ru_") ||
            modDevice.contains("_id_")
    }

    @JvmStatic
    fun queryCanShowFocus(context: Context?, targetPkg: String?): Boolean {
        if (context == null) return false
        val pkg = if (targetPkg.isNullOrEmpty()) context.packageName else targetPkg
        if (pkg.isNullOrEmpty()) return false
        return runCatching {
            val args = Bundle().apply { putString("package", pkg) }
            val res = context.contentResolver.call(Uri.parse(URI_MIUI_PUBLIC), "canShowFocus", null, args)
            res?.getBoolean("canShowFocus", false) == true
        }.getOrDefault(false)
    }

    @JvmStatic
    fun canPostPromotedNotifications(context: Context?): Boolean {
        if (Build.VERSION.SDK_INT < 36 || context == null) return false
        return runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
            val method = nm.javaClass.getMethod("canPostPromotedNotifications")
            method.invoke(nm) as? Boolean ?: false
        }.getOrDefault(false)
    }

    private fun sysProp(key: String): String = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val m = cls.getMethod("get", String::class.java, String::class.java)
        (m.invoke(null, key, "") as? String)?.trim().orEmpty()
    }.getOrDefault("")
}
