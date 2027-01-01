package org.navkit.core

import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import java.util.Locale

/**
 * ROM and runtime capability detection for system-level Live Activity notifications:
 * Xiaomi HyperOS Super Island, OPPO ColorOS Fluid Cloud, and Android 16+ Native Live Updates.
 *
 * <p>Uses reflection for Android 16 (API 36+) APIs so {@code compileSdk = android-34} compiles cleanly.
 */
class LiveActivityPlatform private constructor() {

    enum class Strategy {
        HYPEROS,
        COLOROS,
        ANDROID_NATIVE,
        NONE
    }

    data class Capabilities(
        @JvmField val manufacturer: String,
        @JvmField val sdkInt: Int,
        @JvmField val isHyperOs: Boolean,
        @JvmField val focusProtocol: Int,
        @JvmField val islandFeature: Boolean,
        @JvmField val focusWhitelist: Boolean?,
        @JvmField val isColorOs: Boolean,
        @JvmField val nativePromotedSupported: Boolean,
        @JvmField val promotedPermissionGranted: Boolean,
        @JvmField val resolvedStrategy: Strategy,
        @JvmField val nativeSurface: String?,
        @JvmField val islandRoute: IslandCapability.RenderRoute? = null,
        @JvmField val systemUiHookActive: Boolean = false,
        @JvmField val xiaomiAppIdDeclared: Boolean? = null
    ) {
        fun routeLabel(): String = when (islandRoute) {
            IslandCapability.RenderRoute.HYPEROS_TEMPLATE_V2 -> "小米原生模板"
            IslandCapability.RenderRoute.HYPEROS_CUSTOM_RV -> "小米自定义卡片"
            IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE -> "Android 实况"
            IslandCapability.RenderRoute.COLOROS_ROOT_FLUID_CLOUD -> "ColorOS 流体云"
            IslandCapability.RenderRoute.NATIVE_CUSTOM_REMOTE_VIEWS,
            IslandCapability.RenderRoute.STANDARD_RICH_NOTIFICATION -> "通知栏卡片"
            null -> "已关闭"
        }

        /** A provider allowing focus is not an XMS signature check or a display receipt. */
        fun routeHint(embedded: Boolean): String = when (islandRoute) {
            IslandCapability.RenderRoute.HYPEROS_TEMPLATE_V2,
            IslandCapability.RenderRoute.HYPEROS_CUSTOM_RV -> when {
                !isHyperOs || focusProtocol < 1 -> "未检测到小米焦点通知协议，建议选择自动适配。"
                embedded -> xiaomiRequestHint(focusProtocol, focusWhitelist, xiaomiAppIdDeclared)
                focusWhitelist == false -> "系统未允许焦点通知，请检查小米通知设置。"
                else -> "小米原生模板 · 焦点协议 v$focusProtocol，显示由系统决定。"
            }
            IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE -> when {
                !nativePromotedSupported -> "请在系统设置中允许此地图发送实况通知。"
                isHyperOs -> "通过 Android 实况请求上岛，卡片由小米系统渲染。"
                else -> "使用 Android 原生实况，卡片由系统渲染。"
            }
            IslandCapability.RenderRoute.COLOROS_ROOT_FLUID_CLOUD -> "使用 ColorOS 流体云。"
            IslandCapability.RenderRoute.NATIVE_CUSTOM_REMOTE_VIEWS,
            IslandCapability.RenderRoute.STANDARD_RICH_NOTIFICATION -> "当前使用通知栏导航卡片。"
            null -> "实况通知已关闭"
        }

        fun summaryText(): String {
            val parts = ArrayList<String>(8)
            parts.add("strategy=" + resolvedStrategy.name)
            if (islandRoute != null) {
                parts.add("route=" + islandRoute.name)
            }
            parts.add("rom=" + manufacturer)
            parts.add("sdk=" + sdkInt)
            if (isHyperOs) {
                parts.add("hyperos_protocol=" + focusProtocol)
                parts.add("island_feature=" + islandFeature)
                parts.add("focus_whitelist=" + (focusWhitelist?.toString() ?: "unknown"))
                parts.add("app_id_declared=" + (xiaomiAppIdDeclared?.toString() ?: "unknown"))
            }
            if (isColorOs) {
                parts.add("coloros=true")
            }
            if (systemUiHookActive) {
                parts.add("sysui_hook=active")
            }
            parts.add("native_promoted=" + nativePromotedSupported)
            parts.add("perm_promoted=" + promotedPermissionGranted)
            if (nativeSurface != null) parts.add("native_surface=" + nativeSurface)
            return parts.joinToString(" ")
        }
    }

    companion object {
        private const val PERM_POST_PROMOTED = "android.permission.POST_PROMOTED_NOTIFICATIONS"
        private const val URI_MIUI_PUBLIC = "content://miui.statusbar.notification.public"

        @JvmStatic
        fun nativeSurfaceForEnv(manufacturer: String?, brand: String?, sdkInt: Int): String? {
            if (sdkInt < 36) return null
            val device = listOf(manufacturer, brand).map { it.orEmpty().trim().lowercase(Locale.ROOT) }
            return when {
                "honor" in device -> "荣耀灵动胶囊"
                "samsung" in device -> "三星 Now Bar"
                else -> null
            }
        }

        @JvmStatic
        fun nativeSurface(): String? = nativeSurfaceForEnv(Build.MANUFACTURER, Build.BRAND, Build.VERSION.SDK_INT)

        @JvmStatic
        fun isXiaomiHyperOs(): Boolean {
            val mfg = (Build.MANUFACTURER ?: "").lowercase(Locale.ROOT)
            val brand = (Build.BRAND ?: "").lowercase(Locale.ROOT)
            if (mfg.contains("xiaomi") || mfg.contains("redmi") || mfg.contains("poco")
                || mfg.contains("blackshark")
                || brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco")
            ) {
                return true
            }
            return sysProp("ro.miui.ui.version.name").isNotEmpty()
                || sysProp("ro.build.version.hyperos").isNotEmpty()
                || isHyperIslandFeatureEnabled()
        }

        @JvmStatic
        fun isHyperIslandFeatureEnabled(): Boolean {
            val raw = sysProp("persist.sys.feature.island")
            return raw == "1" || raw.equals("true", ignoreCase = true)
        }

        @JvmStatic
        fun isXiaomiInternationalBuild(): Boolean = IslandCapability.isInternationalHyperOs()

        /** XMS uses the sending APK's application metadata, not push SDK credentials or payload metadata. */
        @JvmStatic
        fun xiaomiAppIdDeclared(context: Context?): Boolean? {
            if (context == null) return null
            return runCatching {
                val info = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
                hasXiaomiAppId(info.metaData)
            }.getOrNull()
        }

        @JvmStatic
        fun hasXiaomiAppId(metadata: Bundle?): Boolean {
            @Suppress("DEPRECATION")
            val value = metadata?.get("com.xiaomi.xms.APP_ID")
            return when (value) {
                is String -> value.trim().removePrefix("appid=").trim().let { it.isNotEmpty() && it != "0" }
                is Int -> value > 0
                is Long -> value > 0L
                else -> false
            }
        }

        @JvmStatic
        fun xiaomiRequestHint(protocol: Int, focusAllowed: Boolean?, appIdDeclared: Boolean?): String {
            val permission = when (focusAllowed) {
                true -> "焦点通知已开启"
                false -> "焦点通知未开启"
                null -> "焦点权限未知"
            }
            val appId = when (appIdDeclared) {
                true -> "已声明 App ID"
                false -> "未检测到 App ID"
                null -> "App ID 未知"
            }
            val next = when {
                focusAllowed == false -> "请在系统通知设置中允许这款地图使用焦点通知。"
                appIdDeclared == false -> "需由地图开发者配置小米服务并登记应用签名。"
                appIdDeclared == null -> "无法读取地图的配置，小米仍需核验地图签名。"
                else -> "小米还需核验地图签名和场景授权。"
            }
            return "协议 v$protocol · $permission · $appId\n$next"
        }

        @JvmStatic
        fun isHyperOsLiveUpdateSupported(context: Context?): Boolean {
            if (Build.VERSION.SDK_INT < 36) return false
            if (context == null) return false
            return try {
                val ai = context.packageManager.getApplicationInfo("com.android.systemui", PackageManager.GET_META_DATA)
                ai.metaData?.getBoolean("miui.island_support_liveupdate", false) == true
            } catch (_: Throwable) {
                false
            }
        }

        @JvmStatic
        fun hyperOsFocusProtocol(context: Context?): Int {
            if (context == null) return 0
            return try {
                Settings.System.getInt(context.contentResolver, "notification_focus_protocol", 0)
            } catch (_: Throwable) {
                0
            }
        }

        /**
         * Safely queries Xiaomi's SystemUI provider {@code canShowFocus}.
         * Returns {@code false} on non-Xiaomi devices, SecurityException (cross-package UID check),
         * or any provider failure.
         */
        @JvmStatic
        fun canShowXiaomiFocus(context: Context?, targetPkg: String?): Boolean {
            return queryXiaomiFocusOrNull(context, targetPkg) == true
        }

        @JvmStatic
        fun queryXiaomiFocusOrNull(context: Context?, targetPkg: String?): Boolean? {
            if (context == null) return null
            val pkg = if (targetPkg.isNullOrEmpty()) context.packageName else targetPkg
            if (pkg.isNullOrEmpty()) return null
            return try {
                val args = Bundle()
                args.putString("package", pkg)
                val res = context.contentResolver.call(
                    Uri.parse(URI_MIUI_PUBLIC),
                    "canShowFocus",
                    null,
                    args
                )
                if (res != null && res.containsKey("canShowFocus")) {
                    res.getBoolean("canShowFocus", false)
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
        }

        @JvmStatic
        fun isOppoColorOs(): Boolean {
            val mfg = (Build.MANUFACTURER ?: "").lowercase(Locale.ROOT)
            val brand = (Build.BRAND ?: "").lowercase(Locale.ROOT)
            if (mfg.contains("oppo") || mfg.contains("oneplus") || mfg.contains("realme")
                || brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme")
            ) {
                return true
            }
            return sysProp("ro.build.version.opporom").isNotEmpty()
                || sysProp("ro.oplus.version").isNotEmpty()
                || sysProp("ro.build.version.realmeui").isNotEmpty()
        }

        @JvmStatic
        fun hasPromotedPermission(context: Context?): Boolean {
            if (context == null) return false
            if (Build.VERSION.SDK_INT < 23) return true
            return try {
                context.checkSelfPermission(PERM_POST_PROMOTED) == PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) {
                false
            }
        }

        @JvmStatic
        fun supportsNativePromoted(context: Context?): Boolean {
            if (Build.VERSION.SDK_INT < 36) return false
            if (context == null) return true
            return try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return false
                val method = nm.javaClass.getMethod("canPostPromotedNotifications")
                val result = method.invoke(nm)
                result as? Boolean ?: false
            } catch (_: Throwable) {
                false
            }
        }

        @JvmStatic
        @JvmOverloads
        fun resolveStrategy(
            context: Context?,
            overrideMode: Int,
            isEmbedded: Boolean = false
        ): Strategy {
            val hyperOs = isXiaomiHyperOs()
            val protocol = hyperOsFocusProtocol(context)
            val island = isHyperIslandFeatureEnabled()
            val colorOs = isOppoColorOs()
            val nativePromoted = supportsNativePromoted(context)
            val hyperOsLiveUpdate = hyperOs && (
                isHyperOsLiveUpdateSupported(context) ||
                    (Build.VERSION.SDK_INT >= 36 && hasPromotedPermission(context))
                )
            val international = hyperOs && isXiaomiInternationalBuild()
            return resolveStrategyForEnv(
                overrideMode = overrideMode,
                isHyperOs = hyperOs,
                focusProtocol = protocol,
                islandFeature = island,
                isColorOs = colorOs,
                nativePromoted = nativePromoted,
                sdkInt = Build.VERSION.SDK_INT,
                isEmbedded = isEmbedded,
                isInternationalHyperOs = international,
                hyperOsLiveUpdateSupported = hyperOsLiveUpdate
            )
        }

        /** Deterministic strategy resolver suitable for unit testing across simulated ROMs. */
        @JvmStatic
        @JvmOverloads
        fun resolveStrategyForEnv(
            overrideMode: Int,
            isHyperOs: Boolean,
            focusProtocol: Int,
            islandFeature: Boolean,
            isColorOs: Boolean,
            nativePromoted: Boolean,
            sdkInt: Int,
            isEmbedded: Boolean = false,
            isInternationalHyperOs: Boolean = false,
            hyperOsLiveUpdateSupported: Boolean = false
        ): Strategy {
            return when (LiveActivityConfig.normalizePlatform(overrideMode)) {
                LiveActivityConfig.PLATFORM_OFF -> Strategy.NONE
                LiveActivityConfig.PLATFORM_HYPEROS -> Strategy.HYPEROS
                LiveActivityConfig.PLATFORM_COLOROS -> Strategy.COLOROS
                LiveActivityConfig.PLATFORM_ANDROID_NATIVE -> Strategy.ANDROID_NATIVE
                else -> {
                    if (isHyperOs && (focusProtocol >= 1 || islandFeature)) {
                        // Turning off promotion must not silently switch a CN island to a
                        // Xiaomi template. The panel explains which permission is missing.
                        if (isEmbedded && !isInternationalHyperOs && sdkInt >= 36 &&
                            (islandFeature || nativePromoted || hyperOsLiveUpdateSupported)
                        ) {
                            Strategy.ANDROID_NATIVE
                        } else {
                            Strategy.HYPEROS
                        }
                    } else if (isColorOs) {
                        Strategy.COLOROS
                    } else if (nativePromoted || sdkInt >= 36) {
                        Strategy.ANDROID_NATIVE
                    } else {
                        Strategy.NONE
                    }
                }
            }
        }

        /**
         * Resolve the active [IslandCapability.RenderRoute] honoring user platform overrides
         * in [LiveActivityConfig] while delegating [LiveActivityConfig.PLATFORM_AUTO] to
         * [IslandCapability.resolveRoute]. Returns `null` when platform mode is `PLATFORM_OFF`.
         */
        @JvmStatic
        @JvmOverloads
        fun resolveRouteWithMode(
            context: Context?,
            targetPkg: String? = null,
            overrideMode: Int = LiveActivityConfig.PLATFORM_AUTO,
            isEmbedded: Boolean = HostPrefs.embedded() || EmbeddedSettingsPolicy.integrated(null, context),
            hostAuthorizedHyperOs: Boolean = false
        ): IslandCapability.RenderRoute? {
            val norm = LiveActivityConfig.normalizePlatform(overrideMode)
            if (norm == LiveActivityConfig.PLATFORM_OFF) return null
            val snap = IslandCapability.probe(context, targetPkg, isEmbedded, hostAuthorizedHyperOs)
            return resolveRouteFromSnapshot(snap, norm, hostAuthorizedHyperOs)
        }

        /** Pure route resolver for [IslandCapability.Snapshot] + user [overrideMode] (unit-testable). */
        @JvmStatic
        @JvmOverloads
        fun resolveRouteFromSnapshot(
            snap: IslandCapability.Snapshot,
            overrideMode: Int = LiveActivityConfig.PLATFORM_AUTO,
            hostAuthorizedHyperOs: Boolean = false
        ): IslandCapability.RenderRoute? = when (LiveActivityConfig.normalizePlatform(overrideMode)) {
            LiveActivityConfig.PLATFORM_OFF -> null
            LiveActivityConfig.PLATFORM_HYPEROS -> {
                if (!snap.isEmbedded &&
                    (snap.hyperCustomFocusUnlocked || snap.isInternationalBuild) &&
                    snap.hyperFocusProtocol >= 2
                ) {
                    IslandCapability.RenderRoute.HYPEROS_CUSTOM_RV
                } else {
                    IslandCapability.RenderRoute.HYPEROS_TEMPLATE_V2
                }
            }
            LiveActivityConfig.PLATFORM_COLOROS -> when {
                !snap.isEmbedded && snap.colorOsSystemUiHookActive ->
                    IslandCapability.RenderRoute.COLOROS_ROOT_FLUID_CLOUD
                snap.apiLevel >= 36 ->
                    IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE
                !snap.isEmbedded ->
                    IslandCapability.RenderRoute.NATIVE_CUSTOM_REMOTE_VIEWS
                else ->
                    IslandCapability.RenderRoute.STANDARD_RICH_NOTIFICATION
            }
            LiveActivityConfig.PLATFORM_ANDROID_NATIVE -> when {
                snap.apiLevel >= 36 ->
                    IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE
                !snap.isEmbedded ->
                    IslandCapability.RenderRoute.NATIVE_CUSTOM_REMOTE_VIEWS
                else ->
                    IslandCapability.RenderRoute.STANDARD_RICH_NOTIFICATION
            }
            else -> IslandCapability.resolveRoute(snap, hostAuthorizedHyperOs)
        }

        @JvmStatic
        @JvmOverloads
        fun probeCapabilities(
            context: Context?,
            targetPkg: String? = null,
            overrideMode: Int = LiveActivityConfig.PLATFORM_AUTO
        ): Capabilities {
            val mfg = Build.MANUFACTURER ?: "unknown"
            val sdk = Build.VERSION.SDK_INT
            val hyperOs = isXiaomiHyperOs()
            val protocol = hyperOsFocusProtocol(context)
            val island = isHyperIslandFeatureEnabled()
            val whitelist = if (hyperOs) queryXiaomiFocusOrNull(context, targetPkg) else null
            val colorOs = isOppoColorOs()
            val nativePromoted = supportsNativePromoted(context)
            val permPromoted = hasPromotedPermission(context)
            val embedded = HostPrefs.embedded() || EmbeddedSettingsPolicy.integrated(null, context)
            val international = hyperOs && isXiaomiInternationalBuild()
            val hyperOsLiveUpdate = hyperOs && (
                isHyperOsLiveUpdateSupported(context) || (sdk >= 36 && permPromoted)
                )
            val strategy = resolveStrategyForEnv(
                overrideMode = overrideMode,
                isHyperOs = hyperOs,
                focusProtocol = protocol,
                islandFeature = island,
                isColorOs = colorOs,
                nativePromoted = nativePromoted,
                sdkInt = sdk,
                isEmbedded = embedded,
                isInternationalHyperOs = international,
                hyperOsLiveUpdateSupported = hyperOsLiveUpdate
            )
            // Embedded notifications are sent directly by the map. Test the same strategy
            // used during navigation, including on pre-36 ROMs and when promotion is off.
            val capSnap = if (embedded) null else IslandCapability.probe(
                context = context,
                targetPkg = targetPkg,
                isEmbedded = false,
                hostAuthorizedHyperOs = whitelist == true || targetPkg == null
            )
            val effectiveRoute = if (capSnap == null) {
                embeddedRoute(strategy, sdk, overrideMode)
            } else {
                resolveRouteFromSnapshot(capSnap, overrideMode, whitelist == true || targetPkg == null)
            }
            val hookActive = capSnap != null && (capSnap.hyperSystemUiHookActive || capSnap.colorOsSystemUiHookActive)
            return Capabilities(
                manufacturer = mfg,
                sdkInt = sdk,
                isHyperOs = hyperOs,
                focusProtocol = protocol,
                islandFeature = island,
                focusWhitelist = whitelist,
                isColorOs = colorOs,
                nativePromotedSupported = nativePromoted,
                promotedPermissionGranted = permPromoted,
                resolvedStrategy = strategy,
                nativeSurface = if (strategy == Strategy.ANDROID_NATIVE) nativeSurface() else null,
                islandRoute = effectiveRoute,
                systemUiHookActive = hookActive,
                xiaomiAppIdDeclared = if (hyperOs && embedded) xiaomiAppIdDeclared(context) else null
            )
        }

        @JvmStatic
        fun embeddedRoute(strategy: Strategy, sdk: Int, mode: Int): IslandCapability.RenderRoute? = when {
            mode == LiveActivityConfig.PLATFORM_OFF -> null
            strategy == Strategy.HYPEROS -> IslandCapability.RenderRoute.HYPEROS_TEMPLATE_V2
            sdk >= 36 && (strategy == Strategy.ANDROID_NATIVE || strategy == Strategy.COLOROS) ->
                IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE
            else -> IslandCapability.RenderRoute.STANDARD_RICH_NOTIFICATION
        }

        private fun sysProp(key: String): String {
            return try {
                val cls = Class.forName("android.os.SystemProperties")
                val m = cls.getMethod("get", String::class.java, String::class.java)
                (m.invoke(null, key, "") as? String)?.trim() ?: ""
            } catch (_: Throwable) {
                ""
            }
        }
    }
}
