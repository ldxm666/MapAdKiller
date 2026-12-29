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
        @JvmField val nativeSurface: String?
    ) {
        fun summaryText(): String {
            val parts = ArrayList<String>(6)
            parts.add("strategy=" + resolvedStrategy.name)
            parts.add("rom=" + manufacturer)
            parts.add("sdk=" + sdkInt)
            if (isHyperOs) {
                parts.add("hyperos_protocol=" + focusProtocol)
                parts.add("island_feature=" + islandFeature)
                parts.add("focus_whitelist=" + (focusWhitelist?.toString() ?: "unknown"))
            }
            if (isColorOs) {
                parts.add("coloros=true")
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
        fun isXiaomiInternationalBuild(): Boolean {
            try {
                val cls = Class.forName("miui.os.Build")
                val f = cls.getField("IS_INTERNATIONAL_BUILD")
                if (f.getBoolean(null)) return true
            } catch (_: Throwable) {
            }
            val modDevice = sysProp("ro.product.mod_device").lowercase(Locale.ROOT)
            return modDevice.endsWith("_global") || modDevice.contains("_eea_") || modDevice.contains("_in_")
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
                        // On China HyperOS 3+ (Android 16+), re-signed non-root embedded APKs fail
                        // XMS signature auth for miui.focus.param, whereas Android 16 Promoted
                        // Ongoing notifications are natively converted into Super Island pills by
                        // MIUISystemUIPlugin without signature checks.
                        if (isEmbedded && !isInternationalHyperOs && sdkInt >= 36 &&
                            (nativePromoted || hyperOsLiveUpdateSupported)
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
                nativeSurface = if (strategy == Strategy.ANDROID_NATIVE) nativeSurface() else null
            )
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
