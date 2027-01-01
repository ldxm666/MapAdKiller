package org.navkit.core

import android.app.Notification
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

/**
 * Clean-room vendor adapter for OPPO / OnePlus / realme ColorOS Fluid Cloud.
 *
 * <p>Included in both Root LSPosed and Non-Root embedded builds (zero Xposed, SystemUI, or vendor
 * map imports). All Android 16 (API 36+) builder methods are invoked via reflection so this file
 * compiles cleanly against {@code compileSdk = 34} / {@code minSdk = 26}.
 *
 * <p>Strict promotion safety on ColorOS 16+ (Non-Root):
 * <ul>
 *   <li>Never attaches custom {@code RemoteViews} ({@code setCustomContentView} /
 *       {@code setCustomBigContentView}) or {@code setColorized(true)} on API 36+, because Android
 *       16 strictly disqualifies such notifications from {@code FLAG_PROMOTED_ONGOING}.</li>
 *   <li>Never injects proprietary {@code oplusLiveAlertOptions} or {@code oplus_small_icon} in
 *       Non-Root API 36 mode so OEM routers evaluate the notification purely as a standard
 *       Android 16 {@code ProgressStyle} Live Update.</li>
 * </ul>
 */
object ColorOsFluidCloudAdapter {

    const val EXTRA_OPLUS_LIVE_ALERT_OPTIONS = "oplusLiveAlertOptions"
    const val EXTRA_OPLUS_SMALL_ICON = "oplus_small_icon"
    const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"
    const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
    const val EXTRA_CARD_PREFIX = "nk.island.card."
    const val EXTRA_CARD_SIGNATURE = "nk.island.card.sig"
    const val EXTRA_CARD_FIRST_FRAME = "nk.island.card.firstFrame"

    const val HOST_NOTIFICATION_LIST = 16
    const val REMIND_TYPE_NONE = 0
    const val REMIND_TYPE_EXPAND_3S = 11

    enum class ColorOsMode {
        /** Root ColorOS SystemUI hook active: emit structured card extras + Fluid Cloud metadata. */
        ROOT_FLUID_CLOUD,

        /** Non-Root ColorOS 16+ (API 36+): pure Android 16 ProgressStyle Live Update promotion. */
        NON_ROOT_API36_PROMOTED,

        /** Non-Root ColorOS 14/15 standalone: DecoratedCustomViewStyle custom dark RemoteViews. */
        NON_ROOT_LEGACY_CUSTOM_RV,

        /** Non-Root ColorOS 14/15 embedded: standard rich BigTextStyle + largeIcon notification. */
        NON_ROOT_LEGACY_RICH
    }

    data class ApplyResult(
        @JvmField val mode: ColorOsMode,
        @JvmField val useCustomRemoteViews: Boolean,
        @JvmField val chipText: String,
        @JvmField val liveAlertOptionsJson: String?
    )

    @JvmStatic
    fun resolveMode(rootHookActive: Boolean, apiLevel: Int, isEmbedded: Boolean): ColorOsMode {
        if (rootHookActive && !isEmbedded) {
            return ColorOsMode.ROOT_FLUID_CLOUD
        }
        if (apiLevel >= 36) {
            return ColorOsMode.NON_ROOT_API36_PROMOTED
        }
        return if (isEmbedded) {
            ColorOsMode.NON_ROOT_LEGACY_RICH
        } else {
            ColorOsMode.NON_ROOT_LEGACY_CUSTOM_RV
        }
    }

    @JvmStatic
    fun shouldUseCustomRemoteViews(
        apiLevel: Int,
        isEmbedded: Boolean,
        rootHookActive: Boolean
    ): Boolean = resolveMode(rootHookActive, apiLevel, isEmbedded) == ColorOsMode.NON_ROOT_LEGACY_CUSTOM_RV

    /**
     * Builds the verified ColorOS {@code oplusLiveAlertOptions} JSON payload.
     *
     * <p>First frame uses {@code remindType = 11} (brief 3s expand); subsequent distance ticks use
     * {@code remindType = 0} so live updates refresh smoothly in place without repeatedly popping
     * open the expanded card.
     */
    @JvmStatic
    @JvmOverloads
    fun buildLiveAlertOptionsJson(
        firstFrame: Boolean,
        dismissible: Boolean = true,
        showInNotificationList: Boolean = true,
        showOnLockScreen: Boolean = true
    ): String {
        val root = JSONObject()
        root.put("isMilestone", false)
        root.put("remindType", if (firstFrame) REMIND_TYPE_EXPAND_3S else REMIND_TYPE_NONE)
        root.put(
            "extensibleActionMap",
            JSONObject().put("isDismissible", dismissible)
        )
        if (showInNotificationList) {
            root.put("showHostMap", JSONArray().put(HOST_NOTIFICATION_LIST))
        }
        if (showOnLockScreen && showInNotificationList) {
            root.put("lockScreenShowHostMap", JSONArray().put(HOST_NOTIFICATION_LIST))
        }
        return root.toString()
    }

    /** Trims whitespace/control chars and clamps to compact code points for status-bar pills. */
    @JvmStatic
    @JvmOverloads
    fun sanitizeChipText(raw: String, maxCodePoints: Int = 7): String {
        val compact = raw.replace(Regex("""[\p{Cc}\p{Cf}\s]+"""), "").trim()
        if (compact.isEmpty() || maxCodePoints <= 0) return ""
        val count = compact.codePointCount(0, compact.length)
        if (count <= maxCodePoints) return compact
        val end = compact.offsetByCodePoints(0, maxCodePoints)
        return compact.substring(0, end)
    }

    /**
     * Applies ColorOS-appropriate extras and reflection-guarded Android 16 builder flags.
     *
     * <p>Marked {@code internal} because {@link NavigationCardData} is package-internal in
     * {@code org.navkit.core}; callers in {@code org.navkit.core} invoke it directly.
     */
    @JvmOverloads
    internal fun applyColorOsExtras(
        builder: Notification.Builder,
        extras: Bundle,
        card: NavigationCardData,
        iconBitmap: Bitmap?,
        rootHookActive: Boolean,
        apiLevel: Int,
        isEmbedded: Boolean,
        firstFrame: Boolean = false
    ): ApplyResult {
        val mode = resolveMode(rootHookActive, apiLevel, isEmbedded)
        val fallbackChip = buildString {
            append(card.metric)
            append(card.unit)
            append(card.instruction)
        }
        val chip = sanitizeChipText(
            card.chip.ifBlank { fallbackChip.ifBlank { card.mode } },
            maxCodePoints = 7
        )

        when (mode) {
            ColorOsMode.ROOT_FLUID_CLOUD -> {
                NavigationCardData.writeToNotificationExtras(extras, card)
                extras.putString(EXTRA_CARD_SIGNATURE, card.contentSignature())
                extras.putBoolean(EXTRA_CARD_FIRST_FRAME, firstFrame)
                if (chip.isNotEmpty()) {
                    extras.putString(EXTRA_SHORT_CRITICAL_TEXT, chip)
                    if (apiLevel >= 36) {
                        invokeSetShortCriticalText(builder, chip)
                    }
                }
                if (iconBitmap != null) {
                    runCatching {
                        extras.putParcelable(EXTRA_OPLUS_SMALL_ICON, Icon.createWithBitmap(iconBitmap))
                    }
                }
                val optionsJson = buildLiveAlertOptionsJson(firstFrame = firstFrame)
                extras.putString(EXTRA_OPLUS_LIVE_ALERT_OPTIONS, optionsJson)
                builder.setOngoing(true)
                builder.setOnlyAlertOnce(true)
                builder.setColorized(false)
                builder.setGroupSummary(false)
                return ApplyResult(
                    mode = mode,
                    useCustomRemoteViews = false,
                    chipText = chip,
                    liveAlertOptionsJson = optionsJson
                )
            }

            ColorOsMode.NON_ROOT_API36_PROMOTED -> {
                // Keep Android 16 promoted ongoing notifications strictly clean of proprietary
                // overrides so ColorOS 16 promotes ProgressStyle directly into Fluid Cloud.
                clearRootOnlyExtras(extras)
                extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                invokeSetRequestPromotedOngoing(builder, true)
                if (chip.isNotEmpty()) {
                    extras.putString(EXTRA_SHORT_CRITICAL_TEXT, chip)
                    invokeSetShortCriticalText(builder, chip)
                }
                builder.setOngoing(true)
                builder.setOnlyAlertOnce(true)
                builder.setColorized(false)
                builder.setGroupSummary(false)
                return ApplyResult(
                    mode = mode,
                    useCustomRemoteViews = false,
                    chipText = chip,
                    liveAlertOptionsJson = null
                )
            }

            ColorOsMode.NON_ROOT_LEGACY_CUSTOM_RV,
            ColorOsMode.NON_ROOT_LEGACY_RICH -> {
                clearRootOnlyExtras(extras)
                builder.setOngoing(true)
                builder.setOnlyAlertOnce(true)
                return ApplyResult(
                    mode = mode,
                    useCustomRemoteViews = (mode == ColorOsMode.NON_ROOT_LEGACY_CUSTOM_RV),
                    chipText = chip,
                    liveAlertOptionsJson = null
                )
            }
        }
    }

    private fun clearRootOnlyExtras(extras: Bundle) {
        extras.remove(EXTRA_OPLUS_LIVE_ALERT_OPTIONS)
        extras.remove(EXTRA_OPLUS_SMALL_ICON)
        extras.remove(EXTRA_CARD_SIGNATURE)
        extras.remove(EXTRA_CARD_FIRST_FRAME)
        val stale = ArrayList<String>()
        for (key in extras.keySet()) {
            if (key != null && key.startsWith(EXTRA_CARD_PREFIX)) {
                stale.add(key)
            }
        }
        for (key in stale) {
            extras.remove(key)
        }
    }

    private fun invokeSetRequestPromotedOngoing(builder: Notification.Builder, value: Boolean) {
        try {
            val method = builder.javaClass.getMethod(
                "setRequestPromotedOngoing",
                Boolean::class.javaPrimitiveType
            )
            method.invoke(builder, value)
        } catch (_: Throwable) {
        }
    }

    private fun invokeSetShortCriticalText(builder: Notification.Builder, text: String) {
        try {
            val method = builder.javaClass.getMethod(
                "setShortCriticalText",
                CharSequence::class.java
            )
            method.invoke(builder, text)
            return
        } catch (_: Throwable) {
        }
        try {
            val method = builder.javaClass.getMethod(
                "setShortCriticalText",
                String::class.java
            )
            method.invoke(builder, text)
        } catch (_: Throwable) {
        }
    }
}
