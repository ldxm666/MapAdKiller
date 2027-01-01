package org.navkit.core

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import org.json.JSONObject
import org.navkit.core.NavigationNotificationParser.NavigationState
import java.util.regex.Pattern

/**
 * Xiaomi HyperOS Super Island payload builder supporting both:
 * <ul>
 *   <li><b>Custom RemoteViews Focus Mode</b> ({@code miui.focus.param.custom} +
 *       {@code miui.focus.rv.island.expand} / {@code miui.focus.rv} / {@code miui.focus.rv.tiny})
 *       for HyperOS Root &amp; Global ROMs.</li>
 *   <li><b>Spec-Valid Standard Template V2 Mode</b> ({@code miui.focus.param} with discrete
 *       Xiaomi Focus templates: Template 1, Template 4, Template 14-2, and Template 19) for
 *       non-root / embedded fallback.</li>
 * </ul>
 *
 * <p>Contract invariants:
 * <ul>
 *   <li>Only bare focus stubs may be rebuilt. Native navigation cards retain their protocol,
 *       actions, artwork, layout types and numeric widgets when we annotate their text.</li>
 *   <li>In standard template mode, NEVER modifies or clears {@code contentView},
 *       {@code bigContentView}, or {@code headsUpContentView} {@code RemoteViews}.</li>
 *   <li>Emits discrete spec-valid templates ONLY (never mixes conflicting component blocks, never
 *       emits invalid {@code smallIslandArea.textInfo} or undocumented {@code isAutoProgress}, and
 *       enforces the 3072 UTF-8 byte ceiling).</li>
 * </ul>
 */
class HyperIslandPayload private constructor() {

    data class ApplyResult(
        @JvmField val applied: Boolean,
        @JvmField val reason: String,
        @JvmField val paramJson: String?
    )

    internal class NativeFocus(val state: NavigationState, val param: String, val turn: Icon?) {
        fun applyTo(extras: Bundle) {
            if (turn != null) {
                val pics = extras.getBundle(EXTRA_FOCUS_PICS)?.let { Bundle(it) } ?: Bundle()
                pics.putParcelable(PIC_KEY_TURN, turn)
                extras.putBundle(EXTRA_FOCUS_PICS, pics)
            }
            extras.putString(EXTRA_FOCUS_PARAM, param)
        }
    }

    private enum class StandardTemplate {
        TRAFFIC_LIGHT_14_2,
        TRANSIT_MULTI_19,
        PROGRESS_TRACK_4,
        HERO_MANEUVER_1
    }

    companion object {
        const val EXTRA_FOCUS_PARAM = "miui.focus.param"
        const val EXTRA_FOCUS_PARAM_CUSTOM = "miui.focus.param.custom"
        const val EXTRA_FOCUS_TICKER = "miui.focus.ticker"
        const val EXTRA_FOCUS_PICS = "miui.focus.pics"
        const val EXTRA_FOCUS_ACTIONS = "miui.focus.actions"
        const val EXTRA_FOCUS_RV = "miui.focus.rv"
        const val EXTRA_FOCUS_RV_NIGHT = "miui.focus.rvNight"
        const val EXTRA_FOCUS_RV_ISLAND_EXPAND = "miui.focus.rv.island.expand"
        const val EXTRA_FOCUS_RV_AOD = "miui.focus.rvAod"
        const val EXTRA_FOCUS_RV_FULL_AOD = "miui.focus.rv.fullAod"
        const val EXTRA_FOCUS_RV_TINY = "miui.focus.rv.tiny"
        const val EXTRA_FOCUS_RV_TINY_NIGHT = "miui.focus.rv.tinyNight"
        const val EXTRA_ENABLE_FLOAT = "miui.enableFloat"
        const val EXTRA_ISLAND_FIRST_FLOAT = "miui.island.firstFloat"
        const val EXTRA_ISLAND_UPDATE_NO_FLOAT = "miui.island.updateNoFloat"
        const val EXTRA_NK_SELF_ENHANCED = "nk.live.self_enhanced"
        const val EXTRA_PROGRESS_SEGMENTS = "android.progressSegments"

        const val PIC_KEY_NAV = "miui.focus.pic_nav"
        const val PIC_KEY_TURN = "miui.focus.pic_nk_turn"
        const val PIC_KEY_TICKER = "miui.focus.pic_ticker"
        const val PIC_KEY_AOD = "miui.focus.pic_aod"
        const val PIC_KEY_HERO = "miui.focus.pic_nk_hero"
        const val PIC_KEY_PROGRESS_FORWARD = "miui.focus.pic_nk_forward"
        const val PIC_KEY_PROGRESS_MID = "miui.focus.pic_nk_mid"
        const val PIC_KEY_PROGRESS_MID_UNSELECTED = "miui.focus.pic_nk_mid_off"
        const val PIC_KEY_PROGRESS_END = "miui.focus.pic_nk_end"
        const val PIC_KEY_PROGRESS_END_UNSELECTED = "miui.focus.pic_nk_end_off"
        const val PIC_KEY_RELAY_MARK = "miui.focus.pic_relay_mark"
        const val PIC_KEY_RELAY_NEXT = "miui.focus.pic_relay_next"

        const val COLOR_MINT_HIGHLIGHT = "#51F5D2"
        const val COLOR_RELAY_HIGHLIGHT = "#C4ABFF"
        const val COLOR_RELAY_LIGHT_ACCENT = "#5E35B1"
        const val COLOR_RELAY_TITLE_LIGHT = "#17191C"
        const val COLOR_RELAY_TITLE_DARK = "#FAFAFC"
        const val COLOR_RELAY_SUB_LIGHT = "#5C6068"
        const val COLOR_RELAY_SUB_DARK = "#B6B9C2"
        const val COLOR_DARK_CARD_BG = "#060E19"
        const val COLOR_SPECIAL_BADGE_BG = "#163B3E"
        const val COLOR_PROGRESS_START = "#398B83"
        const val MAX_FOCUS_PARAM_BYTES = 3072
        const val CUSTOM_TIMEOUT_MINUTES = 30

        private val TURN_PICTURES = setOf(
            "miui.focus.pic_nav_icon", "miui.focus.pic_carguid", "miui.focus.pic_walkguid",
            "miui.focus.pic_turn_icon", "miui.focus.pic_navi_icon"
        )

        private val DETAIL_CUE_REGEX = Pattern.compile(
            "(\\d+(?:\\.\\d+)?\\s*(?:公里|km|米|m|分钟|min|小时|h|站|秒)|" +
                "左转|右转|左前方|右前方|掉头|直行|环岛|到达|终点|红灯|绿灯|黄灯|车道|" +
                "下一站|下站|换乘|上车|下车|候车|号线)"
        )

        private val BARE_BOILERPLATE_CUES = arrayOf(
            "正在导航", "持续为您导航", "正在为您", "持续为您提供", "导航中", "伴您出行",
            "高德地图", "百度地图", "腾讯地图"
        )

        private val RICH_HOST_NAV_PIC_KEYS = arrayOf(
            "pic_nav_icon", "pic_carguid", "pic_walkguid",
            "pic_traffic_light", "pic_sp_enhance_icon"
        )

        private val CARD_TEXT_BLOCKS = arrayOf("highlightInfo", "baseInfo", "iconTextInfo", "competitionIconTextInfo")
        private val NAV_BUSINESSES = setOf(
            "amap", "map", "route", "traffic", "bus", "metro", "cruise",
            "walk", "bike", "drive", "transit"
        )
        private val UNITS = setOf("米", "公里", "km", "m", "秒", "s", "站")
        private val NUMERIC_TEXT = Regex("""\d+(?:[.:]\d+)*""")
        private val TENCENT_ENTRY = Regex("""\d+(?:\.\d+)?\s*(?:米|公里|km|m)\s*(?:进入|驶入|转入)""")
        private val GENERIC_TEXT = Regex(
            """^(?:高德地图|腾讯地图|百度地图)?(?:正在为您|持续为您提供|持续为您|正在)?(?:驾车|步行|骑行|电动车)?(?:导航(?:服务|中)?|伴您出行)?[> ]*$"""
        )

        @Volatile private var cachedMidDoneIcon: Icon? = null
        @Volatile private var cachedMidPendingIcon: Icon? = null
        @Volatile private var cachedEndDoneIcon: Icon? = null
        @Volatile private var cachedEndPendingIcon: Icon? = null

        /**
         * Builds the root JSON for {@code miui.focus.param.custom} (HyperOS Custom RemoteViews mode).
         *
         * <p>Note: Custom focus JSON sits directly at root (NO {@code param_v2} wrapper), uses
         * anti-flicker float flags ({@code enableFloat} / {@code islandFirstFloat} only on
         * {@code firstFrame}), emits spec-valid {@code bigIslandArea} (Template 2) and
         * {@code smallIslandArea} (never invalid {@code smallIslandArea.textInfo}), and enforces
         * the 3072 UTF-8 byte ceiling.
         */
        @JvmStatic
        @JvmOverloads
        fun buildCustomParamJson(
            state: NavigationState,
            card: NavigationCardData,
            firstFrame: Boolean,
            hasIcon: Boolean = true
        ): String {
            val ticker = card.pillChip(includeSource = true).ifBlank { state.chipText }.ifBlank { "导航中" }
            val aodTitle = buildAodTitle(state, card)
            val accent = COLOR_MINT_HIGHLIGHT

            val root = JSONObject()
                .put("ticker", ticker)
                .put("aodTitle", aodTitle)
                .put("updatable", true)
                .put("enableFloat", firstFrame)
                .put("islandFirstFloat", firstFrame)
                .put("isShowNotification", true)
                .put("timeout", CUSTOM_TIMEOUT_MINUTES)
                .put("outEffectColor", accent)
                .put("param_island", buildParamIsland(state, card, accent, PIC_KEY_NAV))

            if (hasIcon) {
                root.put("tickerPic", PIC_KEY_NAV)
                root.put("tickerPicDark", PIC_KEY_NAV)
                root.put("aodPic", PIC_KEY_NAV)
            }

            return enforceByteLimit(root, isCustom = true)
        }

        /**
         * Applies HyperOS Custom RemoteViews focus mode ({@code RenderRoute.HYPEROS_CUSTOM_RV}).
         *
         * <p>Verified live on Xiaomi HyperOS 3 {@code MIUISystemUIPlugin.apk}:
         * <ul>
         *   <li>Strips {@code android.progressSegments}, {@code android.requestPromotedOngoing},
         *       and {@code miui.focus.param} so {@code FocusNotifPreHandler} does NOT abort via
         *       {@code handleProgressStyle()} or wipe {@code miui.focus.rv*} via
         *       {@code resetAllParam()}.</li>
         *   <li>Populates strictly the 3 Binder-lean RemoteViews slots
         *       ({@code miui.focus.rv.island.expand}, {@code miui.focus.rv},
         *       {@code miui.focus.rv.tiny}) and reuses a single {@link #PIC_KEY_NAV} icon across
         *       {@code tickerPic}/{@code tickerPicDark}/{@code aodPic}. Omitting redundant dark/AOD
         *       duplicate RVs lets {@code FocusNotifPreHandler} reuse our already-dark views and
         *       keeps Binder IPC well under Android's 1 MB transaction ceiling.</li>
         *   <li>Sets anti-flicker extras ({@code miui.enableFloat}, {@code miui.island.firstFloat},
         *       {@code miui.island.updateNoFloat}) and {@code setOnlyAlertOnce(true)}.</li>
         * </ul>
         *
         * @return {@code true} if custom RemoteViews were built and applied; {@code false} when
         *         module XML layouts are unavailable (e.g. embedded APK), leaving extras untouched.
         */
        @JvmStatic
        @JvmOverloads
        fun applyCustomFocus(
            context: Context,
            builder: Notification.Builder,
            extras: Bundle,
            state: NavigationState,
            card: NavigationCardData,
            firstFrame: Boolean,
            activeIcon: Bitmap? = null
        ): Boolean {
            val views = NativeIslandRemoteViews.buildAll(context, card) ?: return false

            // Prevent HyperOS 3 FocusNotifPreHandler from aborting on ProgressStyle or wiping RVs,
            // and drop any stale duplicate dark/AOD RV slots to stay far below the 1 MB Binder cap.
            stripPromotedAndStandardFocus(extras)
            stripRedundantCustomRvSlots(extras)

            val pillBmp = activeIcon ?: runCatching { NavigationArtwork.pillIcon(card.symbol, 48) }.getOrNull()
            val pillIcon = pillBmp?.let { runCatching { Icon.createWithBitmap(it) }.getOrNull() }

            if (pillIcon != null) {
                val existingPics = extras.getBundle(EXTRA_FOCUS_PICS)
                val mergedPics = if (existingPics != null) Bundle(existingPics) else Bundle()
                mergedPics.putParcelable(PIC_KEY_NAV, pillIcon)
                mergedPics.remove(PIC_KEY_TICKER)
                mergedPics.remove(PIC_KEY_AOD)
                extras.putBundle(EXTRA_FOCUS_PICS, mergedPics)
            }

            val paramJson = buildCustomParamJson(state, card, firstFrame, hasIcon = pillIcon != null)
            val ticker = card.pillChip(includeSource = true).ifBlank { state.chipText }.ifBlank { "导航中" }

            extras.putString(EXTRA_FOCUS_PARAM_CUSTOM, paramJson)
            extras.putString(EXTRA_FOCUS_TICKER, ticker)
            extras.putParcelable(EXTRA_FOCUS_RV_ISLAND_EXPAND, views.expanded)
            extras.putParcelable(EXTRA_FOCUS_RV, views.limited)
            extras.putParcelable(EXTRA_FOCUS_RV_TINY, views.compact)

            // Anti-flicker float lifecycle verified against FocusNotifPreHandler.updateDynamicIslandView
            extras.putBoolean(EXTRA_ENABLE_FLOAT, firstFrame)
            extras.putBoolean(EXTRA_ISLAND_FIRST_FLOAT, firstFrame)
            extras.putBoolean(EXTRA_ISLAND_UPDATE_NO_FLOAT, !firstFrame)
            extras.putBoolean(EXTRA_NK_SELF_ENHANCED, true)

            val builderExtras = runCatching { builder.extras }.getOrNull()
            if (builderExtras != null && builderExtras !== extras) {
                stripPromotedAndStandardFocus(builderExtras)
                stripRedundantCustomRvSlots(builderExtras)
                builderExtras.putAll(extras)
            }

            builder.setOngoing(true)
            builder.setOnlyAlertOnce(true)
            return true
        }

        private fun stripPromotedAndStandardFocus(bundle: Bundle) {
            bundle.remove(EXTRA_PROGRESS_SEGMENTS)
            bundle.remove(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING)
            bundle.remove(EXTRA_FOCUS_PARAM)
        }

        private fun stripPromotedAndCustomFocus(bundle: Bundle) {
            bundle.remove(EXTRA_PROGRESS_SEGMENTS)
            bundle.remove(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING)
            bundle.remove(EXTRA_FOCUS_PARAM_CUSTOM)
            bundle.remove(EXTRA_FOCUS_RV)
            bundle.remove(EXTRA_FOCUS_RV_ISLAND_EXPAND)
            bundle.remove(EXTRA_FOCUS_RV_TINY)
            stripRedundantCustomRvSlots(bundle)
        }

        private fun stripRedundantCustomRvSlots(bundle: Bundle) {
            bundle.remove(EXTRA_FOCUS_RV_NIGHT)
            bundle.remove("miui.focus.rv.night")
            bundle.remove(EXTRA_FOCUS_RV_AOD)
            bundle.remove(EXTRA_FOCUS_RV_FULL_AOD)
            bundle.remove(EXTRA_FOCUS_RV_TINY_NIGHT)
        }

        /**
         * Builds spec-valid Xiaomi HyperOS Focus {@code param_v2} JSON for **「03 接力（Relay）」**
         * (Template {@code 14-2} when {@code relay.hasNext}, gracefully degrading to Template
         * {@code 14-1} when {@code !relay.hasNext}).
         *
         * <p>Strictly obeys verified {@code MIUISystemUIPlugin.apk} bytecode:
         * <ul>
         *   <li>{@code AREA_A -> iconTextInfo} ({@code MODULE_NEW_IMAGE_TEXT}): {@code animIconInfo}
         *       sets {@code src}/{@code srcDark} to {@link #PIC_KEY_RELAY_MARK} and OMITS
         *       {@code type} so {@code ModuleNewImageTextViewHolder.showEffects} renders static
         *       48x48dp {@code focus_profile} with our {@code relayMark} icon.</li>
         *   <li>{@code AREA_C -> picInfo(type = 5)} ({@code MODULE_MARK_TEXT_IMAGE}) ONLY when
         *       {@code relay.hasNext}, carrying non-countdown lavender {@code relay.nextText} and
         *       {@link #PIC_KEY_RELAY_NEXT}. Omitted when {@code !relay.hasNext} (Template 14-1).</li>
         *   <li>{@code param_island}: lavender {@code #C4ABFF} {@code bigIslandArea}
         *       ({@code imageTextInfoLeft(type=1)} + highlighted {@code textInfo(relay.xiaomiChip)})
         *       and {@code smallIslandArea.picInfo(type=1)} (ZERO invalid {@code smallIslandArea.textInfo}).</li>
         * </ul>
         */
        @JvmStatic
        @JvmOverloads
        fun buildRelayParamJson(
            state: NavigationState,
            protocol: Int,
            card: NavigationCardData,
            relay: NavigationCardData.RelayPresentation,
            firstFrame: Boolean = false
        ): JSONObject {
            val proto = protocol.coerceIn(1, 3)
            val ticker = relay.xiaomiChip.ifBlank { relay.androidChip }
                .ifBlank { card.pillChip(includeSource = false) }
                .ifBlank { state.chipText }
                .ifBlank { "导航中" }
            val aodTitle = buildRelayAodTitle(relay, state, card)
            val titleText = relay.title.trim().ifBlank { buildHeroHeadline(state, card) }
            val hasNextChip = relay.hasNext && relay.nextText.isNotBlank()
            val rawSubText = relay.subtitle.trim()
            // On Xiaomi Template 14-2, AREA_C picInfo(type=5) reserves ~110dp on the right;
            // trim compound "A · B" subtitles > 9 chars to the primary segment so focus_content
            // never ellipsizes ("...") on real HyperOS 3 displays (full subtitle kept on 14-1).
            val subText = if (hasNextChip && rawSubText.length > 9 && rawSubText.contains(" · ")) {
                rawSubText.substringBefore(" · ").trim()
            } else {
                rawSubText
            }

            val animIconInfo = JSONObject()
                .put("src", PIC_KEY_RELAY_MARK)
                .put("srcDark", PIC_KEY_RELAY_MARK)
            val iconTextInfo = JSONObject()
                .put("title", titleText)
                .put("colorTitle", COLOR_RELAY_TITLE_LIGHT)
                .put("colorTitleDark", COLOR_RELAY_TITLE_DARK)
                .put("animIconInfo", animIconInfo)
            if (subText.isNotEmpty()) {
                iconTextInfo.put("content", subText)
                iconTextInfo.put("colorContent", COLOR_RELAY_SUB_LIGHT)
                iconTextInfo.put("colorContentDark", COLOR_RELAY_SUB_DARK)
            }

            val paramV2 = JSONObject()
                .put("protocol", proto)
                .put("business", "navigation")
                .put("ticker", ticker)
                .put("tickerPic", PIC_KEY_RELAY_MARK)
                .put("tickerPicDark", PIC_KEY_RELAY_MARK)
                .put("aodTitle", aodTitle)
                .put("aodPic", PIC_KEY_RELAY_MARK)
                .put("updatable", true)
                .put("reopen", false)
                .put("enableFloat", firstFrame)
                .put("islandFirstFloat", firstFrame)
                .put("isShowNotification", true)
                .put("timeout", CUSTOM_TIMEOUT_MINUTES)
                .put("outEffectColor", COLOR_RELAY_HIGHLIGHT)
                .put("iconTextInfo", iconTextInfo)
                .put("param_island", buildRelayParamIsland(relay, ticker))

            if (relay.hasNext && relay.nextText.isNotBlank()) {
                val picInfo = JSONObject()
                    .put("type", 5)
                    .put("title", relay.nextText.trim())
                    .put("colorTitle", COLOR_RELAY_LIGHT_ACCENT)
                    .put("colorTitleDark", COLOR_RELAY_HIGHLIGHT)
                    .put("pic", PIC_KEY_RELAY_NEXT)
                    .put("picDark", PIC_KEY_RELAY_NEXT)
                paramV2.put("picInfo", picInfo)
            }

            val root = JSONObject().put("param_v2", paramV2)
            enforceByteLimit(root, isCustom = false)
            return root
        }

        private fun buildRelayParamIsland(
            relay: NavigationCardData.RelayPresentation,
            fallbackChip: String
        ): JSONObject {
            val chip = relay.xiaomiChip.trim().ifBlank { fallbackChip }.ifBlank { "导航" }
            val bigIslandLeft = JSONObject()
                .put("type", 1)
                .put("picInfo", JSONObject().put("type", 1).put("pic", PIC_KEY_RELAY_MARK))
                .put("textInfo", JSONObject().put("title", ""))

            val bigIslandArea = JSONObject()
                .put("imageTextInfoLeft", bigIslandLeft)
                .put(
                    "textInfo",
                    JSONObject()
                        .put("title", chip)
                        .put("narrowFont", true)
                        .put("showHighlightColor", true)
                )

            val smallIslandArea = JSONObject()
                .put("picInfo", JSONObject().put("type", 1).put("pic", PIC_KEY_RELAY_MARK))

            return JSONObject()
                .put("islandProperty", 1)
                .put("islandPriority", 2)
                .put("highlightColor", COLOR_RELAY_HIGHLIGHT)
                .put("bigIslandArea", bigIslandArea)
                .put("smallIslandArea", smallIslandArea)
        }

        private fun buildRelayAodTitle(
            relay: NavigationCardData.RelayPresentation,
            state: NavigationState,
            card: NavigationCardData
        ): String {
            val primary = relay.title.trim().ifBlank { buildHeroHeadline(state, card) }
            val sub = relay.subtitle.trim()
            val combined = if (sub.isNotEmpty() && !primary.contains(sub)) "$primary · $sub" else primary
            return limitCodePoints(combined, 28)
        }

        /**
         * Builds the {@code miui.focus.pics} Bundle for Xiaomi Relay Template {@code 14-2} / {@code 14-1}:
         * attaches {@link #PIC_KEY_RELAY_MARK} ({@code NavigationArtwork.relayMark}) and, when
         * {@code relay.hasNext}, {@link #PIC_KEY_RELAY_NEXT} ({@code NavigationArtwork.relayNextIcon}).
         */
        @JvmStatic
        fun buildRelayPicsBundle(
            card: NavigationCardData,
            relay: NavigationCardData.RelayPresentation
        ): Bundle {
            val pics = Bundle()
            runCatching {
                Icon.createWithBitmap(NavigationArtwork.relayMark(card, relay, 192))
            }.getOrNull()?.let { pics.putParcelable(PIC_KEY_RELAY_MARK, it) }

            if (relay.hasNext && relay.nextText.isNotBlank()) {
                val nextKey = relay.nextIconKey.ifBlank { relay.iconKey }
                runCatching {
                    Icon.createWithBitmap(NavigationArtwork.relayNextIcon(nextKey, 72))
                }.getOrNull()?.let { pics.putParcelable(PIC_KEY_RELAY_NEXT, it) }
            }
            return pics
        }

        /**
         * Applies Xiaomi Native Template {@code 14-2} / {@code 14-1} **「03 接力（Relay）」**
         * ({@code RenderRoute.HYPEROS_TEMPLATE_V2}) to a {@link Notification.Builder}.
         *
         * <p>Strips {@code android.progressSegments}, {@code android.requestPromotedOngoing},
         * {@code miui.focus.param.custom}, and {@code miui.focus.rv*} so {@code FocusNotifPreHandler}
         * cleanly routes through {@code buildParamsFocusNotification -> TemplateFactoryV3}.
         */
        @JvmStatic
        @JvmOverloads
        fun applyRelayTemplate(
            context: Context,
            builder: Notification.Builder,
            extras: Bundle,
            state: NavigationState,
            card: NavigationCardData,
            firstFrame: Boolean = false,
            relay: NavigationCardData.RelayPresentation? = null
        ): Boolean {
            return try {
                val resolvedRelay = relay ?: NavigationCardData.toRelayPresentation(card, state)
                val protocol = LiveActivityPlatform.hyperOsFocusProtocol(context).let {
                    if (it > 0) it else 3
                }

                stripPromotedAndCustomFocus(extras)

                val paramJson = buildRelayParamJson(state, protocol, card, resolvedRelay, firstFrame).toString()
                val ticker = resolvedRelay.xiaomiChip.ifBlank { resolvedRelay.androidChip }
                    .ifBlank { state.chipText }.ifBlank { "导航中" }

                val existingPics = extras.getBundle(EXTRA_FOCUS_PICS)
                val relayPics = buildRelayPicsBundle(card, resolvedRelay)
                if (!relayPics.isEmpty) {
                    val mergedPics = if (existingPics != null && !existingPics.isEmpty) {
                        Bundle(existingPics).apply { putAll(relayPics) }
                    } else {
                        relayPics
                    }
                    if (!resolvedRelay.hasNext) {
                        mergedPics.remove(PIC_KEY_RELAY_NEXT)
                    }
                    extras.putBundle(EXTRA_FOCUS_PICS, mergedPics)
                }

                extras.putString(EXTRA_FOCUS_PARAM, paramJson)
                extras.putString(EXTRA_FOCUS_TICKER, ticker)
                extras.putBoolean(EXTRA_ENABLE_FLOAT, firstFrame)
                extras.putBoolean(EXTRA_ISLAND_FIRST_FLOAT, firstFrame)
                extras.putBoolean(EXTRA_ISLAND_UPDATE_NO_FLOAT, !firstFrame)
                extras.putBoolean(EXTRA_NK_SELF_ENHANCED, true)

                val builderExtras = runCatching { builder.extras }.getOrNull()
                if (builderExtras != null && builderExtras !== extras) {
                    stripPromotedAndCustomFocus(builderExtras)
                    builderExtras.putAll(extras)
                }

                builder.setOngoing(true)
                builder.setOnlyAlertOnce(true)
                true
            } catch (_: Throwable) {
                false
            }
        }

        private fun isTrafficLightOnlyFrame(state: NavigationState, card: NavigationCardData): Boolean =
            state.trafficLightState != TrafficLightState.NONE &&
                state.trafficLightSeconds >= 0 &&
                card.stage == TransitStage.NONE

        private fun shouldUseRelayTemplate(
            state: NavigationState,
            card: NavigationCardData,
            islandStyle: Int
        ): Boolean =
            LiveActivityConfig.normalizeStyle(islandStyle) == LiveActivityConfig.STYLE_RELAY &&
                !isTrafficLightOnlyFrame(state, card)

        /**
         * Builds spec-valid standard HyperOS Focus {@code param_v2} JSON ({@code RenderRoute.HYPEROS_TEMPLATE_V2}).
         *
         * <p>When {@code islandStyle == LiveActivityConfig.STYLE_RELAY} (default) and NOT a
         * traffic-light-only frame, delegates to **Template 14-2 / 14-1 「03 接力（Relay）」**
         * ({@link #buildRelayParamJson}). Otherwise emits strictly ONE discrete Xiaomi template:
         * <ul>
         *   <li>Traffic-light countdown -&gt; Template 14-2 ({@code baseInfo(1)} + {@code picInfo(5)})</li>
         *   <li>Transit / multi-modal combo -&gt; Template 19 ({@code baseInfo(2)} + {@code picInfo(3)} + {@code multiProgressInfo})</li>
         *   <li>Driving / walk / bike with route progress -&gt; Template 4 ({@code baseInfo(2)} + {@code picInfo(1)} + gradient {@code progressInfo})</li>
         *   <li>Driving / walk / bike without route progress -&gt; Template 1 ({@code baseInfo(1)} + {@code picInfo(3)} glowing artwork)</li>
         * </ul>
         */
        @JvmStatic
        @JvmOverloads
        fun buildParamJson(
            state: NavigationState,
            protocol: Int,
            card: NavigationCardData? = null,
            firstFrame: Boolean = false,
            islandStyle: Int = LiveActivityConfig.islandStyle()
        ): JSONObject {
            val proto = protocol.coerceIn(1, 3)
            val resolvedCard = card ?: NavigationCardData.fromState(state)
            if (shouldUseRelayTemplate(state, resolvedCard, islandStyle)) {
                val relay = NavigationCardData.toRelayPresentation(resolvedCard, state)
                return buildRelayParamJson(state, proto, resolvedCard, relay, firstFrame)
            }
            val template = selectStandardTemplate(state, resolvedCard)
            val accent = COLOR_MINT_HIGHLIGHT
            val ticker = resolvedCard.pillChip(includeSource = true).ifBlank { state.chipText }.ifBlank { "导航中" }
            val aodTitle = buildAodTitle(state, resolvedCard)

            val paramV2 = JSONObject()
                .put("protocol", proto)
                .put("business", "navigation")
                .put("ticker", ticker)
                .put("tickerPic", PIC_KEY_NAV)
                .put("aodTitle", aodTitle)
                .put("aodPic", PIC_KEY_NAV)
                .put("updatable", true)
                .put("reopen", false)
                .put("timeout", CUSTOM_TIMEOUT_MINUTES)
                .put("enableFloat", firstFrame)
                .put("isShowNotification", true)
                .put("islandFirstFloat", firstFrame)
                .put("outEffectColor", accent)
                .put("param_island", buildParamIsland(state, resolvedCard, accent, PIC_KEY_NAV))

            when (template) {
                StandardTemplate.TRAFFIC_LIGHT_14_2 -> {
                    val signalColor = trafficLightColorHex(state.trafficLightState)
                    val headline = buildHeroHeadline(state, resolvedCard)
                    val content = resolvedCard.road.ifBlank { resolvedCard.detail }.ifBlank { state.detail }
                    val sub = resolvedCard.headerText(compact = false).ifBlank { state.subContent }

                    val baseInfo = JSONObject()
                        .put("type", 1)
                        .put("title", headline)
                        .put("colorTitle", signalColor)
                        .put("colorTitleDark", signalColor)
                        .put("content", content)
                    if (sub.isNotBlank() && sub != content) {
                        baseInfo.put("subContent", sub)
                    }

                    val picInfo = JSONObject()
                        .put("type", 5)
                        .put("pic", PIC_KEY_HERO)
                        .put("picDark", PIC_KEY_HERO)
                        .put("title", state.trafficLightSeconds.coerceAtLeast(0).toString())
                        .put("colorTitle", signalColor)

                    paramV2.put("baseInfo", baseInfo)
                    paramV2.put("picInfo", picInfo)
                }

                StandardTemplate.TRANSIT_MULTI_19 -> {
                    val headline = buildHeroHeadline(state, resolvedCard)
                    val content = resolvedCard.road.ifBlank { state.detail }
                    val subLine = listOf(resolvedCard.detail, resolvedCard.sourceLabel)
                        .filter { it.isNotBlank() && it != content && it != headline }
                        .distinct()
                        .joinToString(" · ")
                    val stageBadge = when {
                        resolvedCard.hasTimelineRail -> "第 ${resolvedCard.currentLeg + 1}/${resolvedCard.legs.size} 段"
                        resolvedCard.mode.isNotBlank() -> resolvedCard.mode
                        else -> state.mode.label
                    }

                    val baseInfo = JSONObject()
                        .put("type", 2)
                        .put("title", headline)
                        .put("colorTitle", accent)
                        .put("colorTitleDark", accent)
                        .put("subTitle", resolvedCard.sourceLabel.ifBlank { resolvedCard.mode })
                        .put("specialTitle", stageBadge)
                        .put("colorSpecialBg", COLOR_SPECIAL_BADGE_BG)
                        .put("colorSpecialTitle", accent)
                        .put("colorSpecialTitleDark", accent)
                        .put("content", content)
                    if (subLine.isNotBlank()) {
                        baseInfo.put("subContent", subLine)
                    }

                    val picInfo = JSONObject()
                        .put("type", 3)
                        .put("pic", PIC_KEY_HERO)
                        .put("picDark", PIC_KEY_HERO)

                    val multiPoints = if (resolvedCard.legs.size >= 2) {
                        resolvedCard.legs.size.coerceIn(2, 4)
                    } else {
                        2
                    }
                    val multiProgressInfo = JSONObject()
                        .put("title", buildMultiProgressTitle(resolvedCard))
                        .put("progress", effectiveTransitProgress(state, resolvedCard))
                        .put("points", multiPoints)
                        .put("color", accent)

                    paramV2.put("baseInfo", baseInfo)
                    paramV2.put("picInfo", picInfo)
                    paramV2.put("multiProgressInfo", multiProgressInfo)
                    paramV2.put("bgInfo", JSONObject().put("type", 1).put("colorBg", COLOR_DARK_CARD_BG))
                }

                StandardTemplate.PROGRESS_TRACK_4 -> {
                    val headline = buildHeroHeadline(state, resolvedCard)
                    val content = resolvedCard.road.ifBlank { state.detail }
                    val subLine = listOf(resolvedCard.detail, resolvedCard.sourceLabel)
                        .filter { it.isNotBlank() && it != content && it != headline }
                        .distinct()
                        .joinToString(" · ")
                    val progress = effectiveProgress(state, resolvedCard).coerceIn(0, 100)

                    val baseInfo = JSONObject()
                        .put("type", 2)
                        .put("title", headline)
                        .put("colorTitle", accent)
                        .put("colorTitleDark", accent)
                        .put("subTitle", resolvedCard.sourceLabel.ifBlank { state.mode.label })
                        .put("content", content)
                    if (subLine.isNotBlank()) {
                        baseInfo.put("subContent", subLine)
                    }

                    val picInfo = JSONObject()
                        .put("type", 1)
                        .put("pic", PIC_KEY_NAV)

                    val progressInfo = JSONObject()
                        .put("progress", progress)
                        .put("colorProgress", COLOR_PROGRESS_START)
                        .put("colorProgressEnd", accent)
                        .put("picForward", PIC_KEY_PROGRESS_FORWARD)
                        .put("picMiddle", PIC_KEY_PROGRESS_MID)
                        .put("picMiddleUnselected", PIC_KEY_PROGRESS_MID_UNSELECTED)
                        .put("picEnd", PIC_KEY_PROGRESS_END)
                        .put("picEndUnselected", PIC_KEY_PROGRESS_END_UNSELECTED)

                    paramV2.put("baseInfo", baseInfo)
                    paramV2.put("picInfo", picInfo)
                    paramV2.put("progressInfo", progressInfo)
                    paramV2.put("bgInfo", JSONObject().put("type", 1).put("colorBg", COLOR_DARK_CARD_BG))
                }

                StandardTemplate.HERO_MANEUVER_1 -> {
                    val headline = buildHeroHeadline(state, resolvedCard)
                    val content = resolvedCard.road.ifBlank { state.detail }
                    val subLine = listOf(resolvedCard.sourceLabel, resolvedCard.detail)
                        .filter { it.isNotBlank() && it != content && it != headline }
                        .distinct()
                        .joinToString(" · ")

                    val baseInfo = JSONObject()
                        .put("type", 1)
                        .put("title", headline)
                        .put("colorTitle", accent)
                        .put("colorTitleDark", accent)
                        .put("content", content)
                    if (subLine.isNotBlank()) {
                        baseInfo.put("subContent", subLine)
                    }

                    val picInfo = JSONObject()
                        .put("type", 3)
                        .put("pic", PIC_KEY_HERO)
                        .put("picDark", PIC_KEY_HERO)

                    paramV2.put("baseInfo", baseInfo)
                    paramV2.put("picInfo", picInfo)
                    paramV2.put("bgInfo", JSONObject().put("type", 1).put("colorBg", COLOR_DARK_CARD_BG))
                }
            }

            val root = JSONObject().put("param_v2", paramV2)
            enforceByteLimit(root, isCustom = false)
            return root
        }

        private fun selectStandardTemplate(
            state: NavigationState,
            card: NavigationCardData
        ): StandardTemplate {
            if (state.trafficLightState != TrafficLightState.NONE &&
                state.trafficLightSeconds >= 0 &&
                card.stage == TransitStage.NONE
            ) {
                return StandardTemplate.TRAFFIC_LIGHT_14_2
            }
            if (card.isTransitOrCombo) {
                return StandardTemplate.TRANSIT_MULTI_19
            }
            if (effectiveProgress(state, card) in 0..100) {
                return StandardTemplate.PROGRESS_TRACK_4
            }
            return StandardTemplate.HERO_MANEUVER_1
        }

        /**
         * Builds spec-valid {@code param_island} shared by custom RV and standard V2 payloads:
         * - {@code bigIslandArea}: Template 2 ({@code imageTextInfoLeft(type=1)} with concise
         *   {@code <= 4} CJK char A-zone + {@code textInfo} B-zone pill chip). Never emits invalid
         *   {@code imageTextInfoRight(type=2)} without required {@code picInfo}.
         * - {@code smallIslandArea}: {@code combinePicInfo} when numeric progress is available,
         *   otherwise {@code picInfo(type=1)}. Never emits invalid {@code smallIslandArea.textInfo}.
         */
        private fun buildParamIsland(
            state: NavigationState,
            card: NavigationCardData,
            accent: String,
            pillPicKey: String
        ): JSONObject {
            val aZoneTitle = compactAZoneTitle(state, card)
            val bZoneChip = card.pillChip(includeSource = false)
                .ifBlank { state.chipText.removePrefix(state.sourceName).removePrefix(card.sourceShortName).trimStart(' ', '·') }
                .ifBlank { card.mode.ifBlank { "导航" } }

            val bigIslandLeft = JSONObject()
                .put("type", 1)
                .put("picInfo", JSONObject().put("type", 1).put("pic", pillPicKey))
                .put(
                    "textInfo",
                    JSONObject()
                        .put("title", aZoneTitle)
                        .put("narrowFont", false)
                        .put("showHighlightColor", false)
                )

            val bigIslandArea = JSONObject()
                .put("imageTextInfoLeft", bigIslandLeft)
                .put(
                    "textInfo",
                    JSONObject()
                        .put("title", bZoneChip)
                        .put("narrowFont", true)
                        .put("showHighlightColor", true)
                )

            val progress = effectiveProgress(state, card)
            val smallPicInfo = JSONObject()
                .put("type", 1)
                .put("pic", pillPicKey)
            val smallIslandArea = JSONObject()
            if (progress in 0..100) {
                smallIslandArea.put(
                    "combinePicInfo",
                    JSONObject()
                        .put("picInfo", smallPicInfo)
                        .put(
                            "progressInfo",
                            JSONObject()
                                .put("progress", progress)
                                .put("colorReach", accent)
                        )
                )
            } else {
                smallIslandArea.put("picInfo", smallPicInfo)
            }

            return JSONObject()
                .put("islandProperty", 1)
                .put("islandPriority", 2)
                .put("highlightColor", accent)
                .put("bigIslandArea", bigIslandArea)
                .put("smallIslandArea", smallIslandArea)
        }

        private fun compactAZoneTitle(state: NavigationState, card: NavigationCardData): String {
            val src = card.sourceShortName
            val role = if (state.trafficLightState != TrafficLightState.NONE &&
                state.trafficLightSeconds >= 0 &&
                card.stage == TransitStage.NONE
            ) {
                when (state.trafficLightState) {
                    TrafficLightState.RED -> "红灯"
                    TrafficLightState.YELLOW -> "黄灯"
                    TrafficLightState.GREEN -> "绿灯"
                    TrafficLightState.NONE -> "信号"
                }
            } else {
                when (card.navMode) {
                    NavMode.DRIVING -> "驾车"
                    NavMode.WALKING -> "步行"
                    NavMode.CYCLING -> "骑行"
                    NavMode.EBIKE -> "电动"
                    NavMode.BUS -> "公交"
                    NavMode.METRO -> "地铁"
                    NavMode.MIXED -> "换乘"
                    NavMode.CRUISE -> "巡航"
                    NavMode.TAXI -> "打车"
                    NavMode.SHARE -> "共享"
                    NavMode.UNKNOWN -> card.mode.take(2).ifBlank { "导航" }
                }
            }
            val combined = if (src.isNotEmpty()) src + role else role
            return limitCodePoints(combined, 4)
        }

        private fun buildHeroHeadline(state: NavigationState, card: NavigationCardData): String {
            if (card.metric.isNotBlank()) {
                val u = card.unit.trim()
                val inst = card.instruction.trim()
                return buildString {
                    append(card.metric.trim())
                    append(u)
                    if (inst.isNotEmpty()) append(inst)
                }
            }
            return card.instruction.ifBlank { state.title }.ifBlank { card.mode }.ifBlank { "导航中" }
        }

        private fun buildAodTitle(state: NavigationState, card: NavigationCardData): String {
            val primary = buildHeroHeadline(state, card)
            val road = card.road.trim()
            val combined = if (road.isNotEmpty() && !primary.contains(road)) "$primary · $road" else primary
            return limitCodePoints(combined, 28)
        }

        private fun buildMultiProgressTitle(card: NavigationCardData): String {
            if (card.hasTimelineRail) {
                val window = NavigationSymbols.visibleLegWindow(card.legs, card.currentLeg, 4)
                val chain = window.map { idx ->
                    val prev = card.legs.getOrNull(idx - 1)?.mode
                    val next = card.legs.getOrNull(idx + 1)?.mode
                    NavigationSymbols.labelForLeg(card.legs[idx], prev, next)
                }.filter { it.isNotBlank() }.joinToString("→")
                if (chain.isNotBlank()) return limitCodePoints(chain, 24)
            }
            return limitCodePoints(card.headerText(compact = true).ifBlank { card.mode }.ifBlank { "公交地铁导航" }, 24)
        }

        private fun effectiveProgress(state: NavigationState, card: NavigationCardData): Int {
            if (card.progressPercent in 0..100) return card.progressPercent
            if (state.progressPercent in 0..100) return state.progressPercent
            return -1
        }

        private fun effectiveTransitProgress(state: NavigationState, card: NavigationCardData): Int {
            val explicit = effectiveProgress(state, card)
            if (explicit in 0..100) return explicit
            if (card.hasTimelineRail && card.legs.isNotEmpty()) {
                return (((card.currentLeg + 0.5f) / card.legs.size.toFloat()) * 100f).toInt().coerceIn(5, 95)
            }
            return when (card.stage) {
                TransitStage.WALK_TO_STATION -> 20
                TransitStage.WAITING_ARRIVAL -> 35
                TransitStage.RIDING_TRANSIT -> 60
                TransitStage.TRANSFER -> 75
                TransitStage.WALK_TO_DESTINATION -> 90
                TransitStage.ARRIVED -> 100
                TransitStage.NONE -> 50
            }
        }

        private fun trafficLightColorHex(light: TrafficLightState): String = when (light) {
            TrafficLightState.RED -> "#FF5A5F"
            TrafficLightState.YELLOW -> "#FFB833"
            TrafficLightState.GREEN -> COLOR_MINT_HIGHLIGHT
            TrafficLightState.NONE -> COLOR_MINT_HIGHLIGHT
        }

        private fun limitCodePoints(raw: String, maxCodePoints: Int): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || maxCodePoints <= 0) return ""
            val count = trimmed.codePointCount(0, trimmed.length)
            if (count <= maxCodePoints) return trimmed
            return trimmed.substring(0, trimmed.offsetByCodePoints(0, maxCodePoints))
        }

        private fun enforceByteLimit(root: JSONObject, isCustom: Boolean): String {
            var encoded = root.toString()
            if (encoded.toByteArray(Charsets.UTF_8).size <= MAX_FOCUS_PARAM_BYTES) {
                return encoded
            }
            val body = if (isCustom) root else (root.optJSONObject("param_v2") ?: root)
            body.remove("bgInfo")
            body.remove("outEffectColor")
            encoded = root.toString()
            if (encoded.toByteArray(Charsets.UTF_8).size <= MAX_FOCUS_PARAM_BYTES) {
                return encoded
            }

            body.optJSONObject("baseInfo")?.let { base ->
                base.remove("subContent")
                base.remove("specialTitle")
                base.remove("colorSpecialBg")
                base.remove("colorSpecialTitle")
                base.remove("colorSpecialTitleDark")
                base.remove("colorTitleDark")
                base.remove("subTitle")
                truncateJsonField(base, "content", 36)
                truncateJsonField(base, "title", 28)
            }
            body.optJSONObject("iconTextInfo")?.let { iti ->
                iti.remove("subContent")
                truncateJsonField(iti, "content", 32)
                truncateJsonField(iti, "title", 24)
            }
            body.optJSONObject("picInfo")?.let { pic ->
                truncateJsonField(pic, "title", 12)
            }
            body.optJSONObject("multiProgressInfo")?.let { mp ->
                truncateJsonField(mp, "title", 16)
            }
            truncateJsonField(body, "aodTitle", 18)
            truncateJsonField(body, "ticker", 12)

            encoded = root.toString()
            if (encoded.toByteArray(Charsets.UTF_8).size <= MAX_FOCUS_PARAM_BYTES) {
                return encoded
            }

            // Final hard guard for pathological text payloads
            body.optJSONObject("baseInfo")?.let { base ->
                truncateJsonField(base, "content", 14)
                truncateJsonField(base, "title", 14)
            }
            body.optJSONObject("iconTextInfo")?.let { iti ->
                truncateJsonField(iti, "content", 14)
                truncateJsonField(iti, "title", 14)
            }
            body.optJSONObject("picInfo")?.let { pic ->
                truncateJsonField(pic, "title", 8)
            }
            body.optJSONObject("param_island")?.optJSONObject("bigIslandArea")?.let { big ->
                big.optJSONObject("textInfo")?.let { truncateJsonField(it, "title", 8) }
                big.optJSONObject("imageTextInfoLeft")?.optJSONObject("textInfo")?.let {
                    truncateJsonField(it, "title", 4)
                }
            }
            return root.toString()
        }

        private fun truncateJsonField(obj: JSONObject, key: String, maxCodePoints: Int) {
            val value = obj.opt(key) as? String ?: return
            if (value.codePointCount(0, value.length) > maxCodePoints) {
                obj.put(key, limitCodePoints(value, maxCodePoints))
            }
        }

        @JvmStatic
        @JvmOverloads
        fun buildPicsBundle(
            notification: Notification?,
            state: NavigationNotificationParser.NavigationState,
            context: Context?,
            card: NavigationCardData? = null,
            islandStyle: Int = LiveActivityConfig.islandStyle()
        ): Bundle {
            val resolvedCard = card ?: NavigationCardData.fromState(state)
            if (shouldUseRelayTemplate(state, resolvedCard, islandStyle)) {
                val relay = NavigationCardData.toRelayPresentation(resolvedCard, state)
                val relayPics = buildRelayPicsBundle(resolvedCard, relay)
                if (!relayPics.isEmpty) {
                    return relayPics
                }
            }
            val template = selectStandardTemplate(state, resolvedCard)
            val pics = Bundle()

            val navIcon = runCatching {
                Icon.createWithBitmap(NavigationArtwork.pillIcon(resolvedCard.symbol, 64))
            }.getOrNull() ?: turnIcon(state)
                ?: resolveNavIcon(notification, state.modeIconKey, state.accentColorHex, context)
            if (navIcon != null) {
                pics.putParcelable(PIC_KEY_NAV, navIcon)
            }

            when (template) {
                StandardTemplate.TRAFFIC_LIGHT_14_2 -> {
                    val lightKey = when (state.trafficLightState) {
                        TrafficLightState.RED -> "light_red"
                        TrafficLightState.YELLOW -> "light_yellow"
                        TrafficLightState.GREEN -> "light_green"
                        TrafficLightState.NONE -> resolvedCard.symbol
                    }
                    val lightIcon = runCatching {
                        Icon.createWithBitmap(drawNavBadgeBitmap(lightKey, trafficLightColorHex(state.trafficLightState), size = 96))
                    }.getOrNull() ?: navIcon
                    if (lightIcon != null) {
                        pics.putParcelable(PIC_KEY_HERO, lightIcon)
                    }
                }

                StandardTemplate.TRANSIT_MULTI_19,
                StandardTemplate.HERO_MANEUVER_1 -> {
                    val heroIcon = runCatching {
                        Icon.createWithBitmap(
                            NavigationArtwork.iconForCard(resolvedCard, 224, withDarkTileBackdrop = true)
                        )
                    }.getOrNull() ?: turnIcon(state) ?: navIcon
                    if (heroIcon != null) {
                        pics.putParcelable(PIC_KEY_HERO, heroIcon)
                    }
                }

                StandardTemplate.PROGRESS_TRACK_4 -> {
                    val forwardKey = when (resolvedCard.navMode) {
                        NavMode.WALKING -> "walk"
                        NavMode.CYCLING -> "bike"
                        NavMode.EBIKE -> "ebike"
                        NavMode.TAXI -> "taxi"
                        else -> "drive"
                    }
                    val forwardIcon = runCatching {
                        Icon.createWithBitmap(NavigationArtwork.pillIcon(forwardKey, 48))
                    }.getOrNull() ?: navIcon
                    if (forwardIcon != null) {
                        pics.putParcelable(PIC_KEY_PROGRESS_FORWARD, forwardIcon)
                    }
                    progressMidIcon(selected = true)?.let { pics.putParcelable(PIC_KEY_PROGRESS_MID, it) }
                    progressMidIcon(selected = false)?.let { pics.putParcelable(PIC_KEY_PROGRESS_MID_UNSELECTED, it) }
                    progressEndIcon(selected = true)?.let { pics.putParcelable(PIC_KEY_PROGRESS_END, it) }
                    progressEndIcon(selected = false)?.let { pics.putParcelable(PIC_KEY_PROGRESS_END_UNSELECTED, it) }
                }
            }

            return pics
        }

        private fun progressMidIcon(selected: Boolean): Icon? {
            if (selected) cachedMidDoneIcon?.let { return it }
            else cachedMidPendingIcon?.let { return it }
            val icon = runCatching {
                val bmp = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
                val c = Canvas(bmp)
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = if (selected) NavigationSymbols.COLOR_MINT_METRIC else NavigationSymbols.COLOR_RAIL_PENDING_LINE
                }
                c.drawCircle(12f, 12f, if (selected) 7f else 5.5f, p)
                Icon.createWithBitmap(bmp)
            }.getOrNull()
            if (icon != null) {
                if (selected) cachedMidDoneIcon = icon else cachedMidPendingIcon = icon
            }
            return icon
        }

        private fun progressEndIcon(selected: Boolean): Icon? {
            if (selected) cachedEndDoneIcon?.let { return it }
            else cachedEndPendingIcon?.let { return it }
            val icon = runCatching {
                val tint = if (selected) NavigationSymbols.COLOR_MINT_METRIC else NavigationSymbols.COLOR_RAIL_PENDING_FG
                Icon.createWithBitmap(NavigationArtwork.pillIcon("arrive", 32, tintColor = tint))
            }.getOrNull()
            if (icon != null) {
                if (selected) cachedEndDoneIcon = icon else cachedEndPendingIcon = icon
            }
            return icon
        }

        private fun turnIcon(state: NavigationState): Icon? = runCatching {
            NavigationArtwork.turn(state)?.let { Icon.createWithBitmap(it) }
        }.getOrNull()

        /**
         * Returns {@code true} when [existingParam] is missing {@code param_island} (e.g. legacy
         * HyperOS protocol=1 focus payloads that do not render a Super Island pill on HyperOS 3).
         */
        @JvmStatic
        fun isMissingParamIsland(existingParam: String?): Boolean {
            if (existingParam.isNullOrBlank()) return false
            return try {
                val root = JSONObject(existingParam)
                val pv2 = root.optJSONObject("param_v2") ?: root
                val island = pv2.optJSONObject("param_island")
                island == null || island.length() == 0
            } catch (_: Throwable) {
                false
            }
        }

        /**
         * Returns {@code true} when [existingParam] is a bare/stub HyperOS focus JSON missing
         * {@code param_island} or carrying only generic keepalive text without maneuver, distance,
         * ETA, traffic-light, or transit-stop details.
         */
        @JvmStatic
        fun hasBareHostFocusPayload(existingParam: String?): Boolean {
            if (existingParam.isNullOrBlank()) return false
            return try {
                val root = JSONObject(existingParam)
                val pv2 = root.optJSONObject("param_v2") ?: root
                val island = pv2.optJSONObject("param_island")
                // A quiet title ("导航中") can still sit next to a fully authored picture,
                // countdown or exit action. These layouts are never disposable stubs.
                if (pv2.has("actionInfo") || pv2.has("buttonInfo") || pv2.has("actions") ||
                    pv2.has("iconTextInfo") || pv2.has("competitionIconTextInfo") ||
                    (pv2.optJSONObject("picInfo")?.optInt("type") ?: 0) in 2..5 ||
                    island?.optJSONObject("bigIslandArea")?.has("fixedWidthDigitInfo") == true
                ) return false
                if (island == null || island.length() == 0) {
                    return true
                }

                // Native vendor driving/walking/cruise islands (e.g. Tencent fkm, Baidu z4.a)
                // store turn/distance/road inside iconTextInfo, bigIslandArea.textInfo, or
                // imageTextInfoRight alongside dedicated turn/light pic keys.
                val texts = focusStrings(pv2, island)

                val joined = texts.joinToString(" ").trim()
                if (joined.isEmpty()) return RICH_HOST_NAV_PIC_KEYS.none { existingParam.contains(it) }
                if (DETAIL_CUE_REGEX.matcher(joined).find()) return false

                // Check if host island carries a native nav/turn/traffic-light pic key AND
                // non-boilerplate content (e.g. a road name or numeric countdown in bigIslandArea).
                val hasNativeNavPic = RICH_HOST_NAV_PIC_KEYS.any { existingParam.contains(it) }
                if (hasNativeNavPic) {
                    val hasRealToken = texts.any { t ->
                        val s = t.trim()
                        s.isNotEmpty() && BARE_BOILERPLATE_CUES.none { s == it || s.contains(it) }
                    }
                    if (hasRealToken) return false
                }

                BARE_BOILERPLATE_CUES.any { joined.contains(it) }
            } catch (_: Throwable) {
                false
            }
        }

        private fun focusStrings(pv2: JSONObject, island: JSONObject): List<String> {
            val texts = ArrayList<String>(12)
            for (key in CARD_TEXT_BLOCKS) collectFocusStrings(pv2.optJSONObject(key), texts)
            collectIslandAreaStrings(island.optJSONObject("bigIslandArea"), texts)
            collectIslandAreaStrings(island.optJSONObject("smallIslandArea"), texts)
            for (key in arrayOf("aodTitle", "ticker")) {
                (pv2.opt(key) as? String)?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
            }
            return texts
        }

        private fun collectFocusStrings(obj: JSONObject?, out: MutableList<String>) {
            if (obj == null) return
            for (k in arrayOf("title", "content", "subContent", "frontTitle", "subTitle")) {
                val v = (obj.opt(k) as? String)?.trim().orEmpty()
                if (v.isNotEmpty()) out.add(v)
            }
        }

        private fun collectIslandAreaStrings(area: JSONObject?, out: MutableList<String>) {
            if (area == null) return
            collectFocusStrings(area.optJSONObject("textInfo"), out)
            collectFocusStrings(area.optJSONObject("imageTextInfoLeft")?.optJSONObject("textInfo"), out)
            collectFocusStrings(area.optJSONObject("imageTextInfoRight")?.optJSONObject("textInfo"), out)
            collectFocusStrings(area.optJSONObject("fixedWidthDigitInfo"), out)
        }

        /**
         * Native cards often put the only useful distance, road or mode in the focus JSON.
         * Read these as parser inputs without changing the host's Notification text. Never
         * rebuild the protocol from our template or traverse action/command objects.
         */
        internal fun nativeFocus(
            notification: Notification, pkg: String, fromForeground: Boolean,
            telemetry: NavigationTelemetry?, fontScale: Float
        ): NativeFocus? = runCatching {
            val source = NavigationSource.fromPackage(pkg) ?: return@runCatching null
            val raw = notification.extras?.getString(EXTRA_FOCUS_PARAM) ?: return@runCatching null
            val root = JSONObject(raw)
            val card = root.optJSONObject("param_v2") ?: root
            val island = card.objectSlot("param_island") ?: return@runCatching null
            val business = (card.opt("business") as? String).orEmpty().lowercase()
            val navigation = business.contains("nav") || business.contains("guide") || business.contains("导航")
            if (!navigation && business.isNotBlank() && business !in NAV_BUSINESSES &&
                notification.category != Notification.CATEGORY_NAVIGATION
            ) return@runCatching null
            val texts = focusStrings(card, island).distinct()
            val input = notification.clone()
            val extras = input.extras ?: return@runCatching null
            if (extras.getCharSequence(Notification.EXTRA_TITLE).isNullOrBlank()) {
                extras.putString(
                    Notification.EXTRA_TITLE,
                    texts.firstOrNull() ?: if (navigation) "正在导航" else return@runCatching null
                )
            }
            if (texts.isNotEmpty()) {
                val original = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
                extras.putString(Notification.EXTRA_SUB_TEXT, (listOf(original) + texts).joinToString(" ").trim())
            }
            val parsed = NavigationNotificationParser.parse(input, fromForeground || navigation, telemetry)
                ?: return@runCatching null
            val iconText = card.optJSONObject("iconTextInfo")
            // Tencent's fkm car template can arrive before its first SDK frame. Never use the
            // ambiguous "导航中" alone or override an explicit walking, cycling or transit mode.
            val entry = source == NavigationSource.TENCENT && parsed.mode == NavMode.UNKNOWN &&
                card.optInt("protocol") == 1 && card.optJSONObject("baseInfo")?.optInt("type") == 2 &&
                iconText != null && iconText.optJSONObject("animIconInfo")?.optString("src") == "miui.focus.pic_nav_icon" &&
                TENCENT_ENTRY.matches(iconText.optString("title", "").trim())
            val state = if (entry) parsed.copy(mode = NavMode.DRIVING, modeIconKey = "drive") else parsed
            val label = source.fullName + " · " + state.mode.label
            val shortLabel = source.shortName + when (state.mode) {
                NavMode.CRUISE -> "巡航"
                NavMode.MIXED -> "换乘"
                else -> state.mode.label
            }
            val route = if (fontScale > 1.15f) state.compactRoute else state.route
            val instruction = state.title.takeUnless { GENERIC_TEXT.matches(it) }
                ?: iconText?.optString("title", "").orEmpty()
            val chip = state.chipText.takeUnless { GENERIC_TEXT.matches(it) } ?: state.mode.label

            for (key in CARD_TEXT_BLOCKS) {
                val block = card.optJSONObject(key) ?: continue
                // Native icon rows do not necessarily render subContent. Keep their distance,
                // units and road intact and use the non-numeric line for identification.
                if (key == "iconTextInfo" || key == "competitionIconTextInfo") {
                    if (!block.addLabel("content", label)) block.addLabel("subContent", label)
                } else {
                    block.addLabel("subContent", label)
                    block.fillPlaceholder("title", instruction)
                    block.fillPlaceholder("content", state.detail.takeUnless { it == instruction }.orEmpty())
                    if (route.isNotBlank()) block.addLabel("content", route)
                }
            }
            if (card.has("aodTitle")) card.addLabel("aodTitle", shortLabel)
            if (card.has("ticker")) card.addLabel("ticker", shortLabel)

            val big = island.objectSlot("bigIslandArea")
            if (big != null) {
                val left = big.optJSONObject("imageTextInfoLeft")
                val right = big.optJSONObject("imageTextInfoRight")
                val side = listOfNotNull(right, left).firstOrNull {
                    it.optInt("type") != 5 && it.optJSONObject("textInfo")?.isNumericTitle() == false
                }
                val row = side?.objectSlot("textInfo") ?: big.objectSlot("textInfo")
                if (row != null) {
                    if (!row.addLabel("title", shortLabel)) row.addLabel("frontTitle", shortLabel)
                    row.fillPlaceholder("content", state.compactRoute.ifBlank { instruction })
                }
            }
            // Only annotate smallIslandArea.textInfo if the host already emitted one; never invent
            // an undocumented smallIslandArea.textInfo block on spec-compliant host cards.
            val small = island.optJSONObject("smallIslandArea")
            val text = small?.optJSONObject("textInfo")
            if (text != null) {
                if (text.isNumericTitle()) text.addLabel("frontTitle", source.shortName)
                else if (!text.has("title") || text.opt("title") is String) {
                    val title = text.optString("title", "").trim()
                    val hint = if (GENERIC_TEXT.matches(title)) chip else title
                    val step = NavigationPresentation.stepChip(state.copy(chipText = hint)) ?: hint
                    text.put("title", NavigationPresentation.shortText(source, step, fontScale))
                }
            }
            val turn = decorateTurnPictures(card, big, small, state)
            NativeFocus(state, root.toString(), turn)
        }.getOrNull()

        private fun JSONObject.objectSlot(key: String): JSONObject? =
            if (has(key)) optJSONObject(key) else JSONObject().also { put(key, it) }

        private fun JSONObject.isNumericTitle() =
            opt("title") is Number || NUMERIC_TEXT.matches(optString("title", "").trim())

        private fun JSONObject.fillPlaceholder(key: String, value: String) {
            if (value.isBlank() || GENERIC_TEXT.matches(value)) return
            if (!has(key) || (opt(key) as? String)?.trim()?.let { GENERIC_TEXT.matches(it) } == true) {
                put(key, value)
            }
        }

        private fun JSONObject.addLabel(key: String, label: String): Boolean {
            val old = if (has(key)) (opt(key) as? String)?.trim() ?: return false else ""
            if (NUMERIC_TEXT.matches(old) || old in UNITS) return false
            if (!old.startsWith(label)) put(key, if (GENERIC_TEXT.matches(old)) label else "$label · $old")
            return true
        }

        /** Limit replacements to recognized turn icons. In particular, never rewrite lane maps,
         * junction previews, traffic lights, fixed-width digits, button artwork or action targets. */
        private fun decorateTurnPictures(
            card: JSONObject, big: JSONObject?, small: JSONObject?, state: NavigationState
        ): Icon? {
            val slots = ArrayList<Pair<JSONObject, String>>()
            fun add(obj: JSONObject?, key: String) {
                if (obj != null && obj.optString(key) in TURN_PICTURES) slots.add(obj to key)
            }
            add(card, "tickerPic")
            add(card, "aodPic")
            for (key in CARD_TEXT_BLOCKS) {
                val block = card.optJSONObject(key)
                add(block, "picFunction")
                add(block?.optJSONObject("animIconInfo"), "src")
                add(block?.optJSONObject("animIconInfo"), "srcDark")
            }
            for (area in listOfNotNull(big, small)) {
                val pictures = listOfNotNull(
                    area.optJSONObject("picInfo"),
                    area.optJSONObject("combinePicInfo")?.optJSONObject("picInfo"),
                    area.optJSONObject("imageTextInfoLeft")?.optJSONObject("picInfo"),
                    area.optJSONObject("imageTextInfoRight")?.optJSONObject("picInfo")
                )
                for (pic in pictures) {
                    add(pic, "pic")
                    add(pic, "picDark")
                }
            }
            val original = card.optJSONObject("picInfo")
            val canExpand = state.trafficLightState == TrafficLightState.NONE &&
                !card.has("actionInfo") && !card.has("buttonInfo") && !card.has("actions") &&
                (!card.has("picInfo") || (original != null && original.optInt("type", 1) in 1..3 &&
                    listOf("pic", "picDark").all {
                        val name = original.optString(it, "")
                        name.isBlank() || name in TURN_PICTURES
                    }))
            if (slots.isEmpty() && !canExpand) return null
            val icon = turnIcon(state) ?: return null
            for ((obj, key) in slots) obj.put(key, PIC_KEY_TURN)
            if (canExpand) {
                card.objectSlot("picInfo")?.put("type", 3)
                    ?.put("pic", PIC_KEY_TURN)?.put("picDark", PIC_KEY_TURN)
            }
            return icon
        }

        /**
         * Applies spec-valid standard HyperOS Super Island {@code param_v2} payload to
         * [notification] extras without touching {@code contentView}/{@code bigContentView}/
         * {@code headsUpContentView} or overwriting existing host actions/pics.
         */
        @JvmStatic
        @JvmOverloads
        fun apply(
            notification: Notification,
            state: NavigationNotificationParser.NavigationState,
            protocol: Int,
            context: Context?,
            overwriteBareFocus: Boolean = false,
            card: NavigationCardData? = null,
            firstFrame: Boolean = false,
            islandStyle: Int = LiveActivityConfig.islandStyle()
        ): ApplyResult {
            var extras = notification.extras
            var replacedBare = false
            if (extras != null) {
                val existing = extras.getString(EXTRA_FOCUS_PARAM)
                if (!existing.isNullOrBlank()) {
                    if (overwriteBareFocus && hasBareHostFocusPayload(existing)) {
                        replacedBare = true
                    } else {
                        return ApplyResult(false, "already_has_focus_param", existing)
                    }
                }
            } else {
                extras = Bundle()
                notification.extras = extras
            }

            val resolvedCard = card ?: NavigationCardData.fromState(state)
            val template = buildParamJson(state, protocol, resolvedCard, firstFrame, islandStyle)
            val jsonStr = template.toString()
            installTemplate(extras, jsonStr, template, firstFrame)

            val existingPics = extras.getBundle(EXTRA_FOCUS_PICS)
            val pics = buildPicsBundle(notification, state, context, resolvedCard, islandStyle)
            if (!pics.isEmpty) {
                val mergedPics = if (existingPics != null && !existingPics.isEmpty) {
                    Bundle(existingPics).apply { putAll(pics) }
                } else {
                    pics
                }
                if (shouldUseRelayTemplate(state, resolvedCard, islandStyle) &&
                    !pics.containsKey(PIC_KEY_RELAY_NEXT)
                ) {
                    mergedPics.remove(PIC_KEY_RELAY_NEXT)
                }
                extras.putBundle(EXTRA_FOCUS_PICS, mergedPics)
            }

            return ApplyResult(true, if (replacedBare) "upgraded_bare_focus" else "applied", jsonStr)
        }

        /** Keep Xiaomi templates separate from a host's previous Android Live Update. */
        private fun installTemplate(extras: Bundle, json: String, template: JSONObject?, firstFrame: Boolean) {
            stripPromotedAndCustomFocus(extras)
            extras.remove(LiveUpdateCompat.EXTRA_SHORT_CRITICAL_TEXT)
            extras.putString(EXTRA_FOCUS_PARAM, json)
            val ticker = template?.optJSONObject("param_v2")?.optString("ticker").orEmpty()
            if (ticker.isNotBlank()) extras.putString(EXTRA_FOCUS_TICKER, ticker)
            extras.putBoolean(EXTRA_ENABLE_FLOAT, firstFrame)
            extras.putBoolean(EXTRA_ISLAND_FIRST_FLOAT, firstFrame)
            extras.putBoolean(EXTRA_ISLAND_UPDATE_NO_FLOAT, !firstFrame)
            extras.putBoolean(EXTRA_NK_SELF_ENHANCED, true)
        }

        @JvmStatic
        @JvmOverloads
        fun applyCached(
            notification: Notification,
            cachedParamJson: String,
            cachedPics: Bundle?,
            overwriteBareFocus: Boolean = false
        ) {
            var extras = notification.extras
            var replacedBare = false
            if (extras != null) {
                val existing = extras.getString(EXTRA_FOCUS_PARAM)
                if (!existing.isNullOrBlank()) {
                    if (overwriteBareFocus && hasBareHostFocusPayload(existing)) {
                        replacedBare = true
                    } else {
                        return
                    }
                }
            } else {
                extras = Bundle()
                notification.extras = extras
            }
            installTemplate(extras, cachedParamJson, runCatching { JSONObject(cachedParamJson) }.getOrNull(), false)
            val current = extras.getBundle(EXTRA_FOCUS_PICS)
            if (cachedPics != null && !cachedPics.isEmpty &&
                (replacedBare || current == null || !current.containsKey(PIC_KEY_NAV))
            ) {
                val merged = current?.let { Bundle(it) } ?: Bundle()
                for (key in cachedPics.keySet()) {
                    if (key == null || !key.startsWith("miui.focus.pic_")) continue
                    val icon = getIconCompat(cachedPics, key) ?: continue
                    merged.putParcelable(key, icon)
                }
                if (!merged.isEmpty) {
                    extras.putBundle(EXTRA_FOCUS_PICS, merged)
                }
            }
        }

        private fun getIconCompat(bundle: Bundle, key: String): Icon? {
            return if (Build.VERSION.SDK_INT >= 33) {
                bundle.getParcelable(key, Icon::class.java)
            } else {
                @Suppress("DEPRECATION")
                bundle.getParcelable(key)
            }
        }

        private fun safeParseColor(raw: String?, fallback: Int): Int {
            if (raw.isNullOrBlank()) return fallback
            return try {
                Color.parseColor(raw)
            } catch (_: Throwable) {
                fallback
            }
        }

        private fun resolveNavIcon(
            notification: Notification?,
            modeIconKey: String,
            accentColorHex: String,
            context: Context?
        ): Icon? {
            if (modeIconKey.isNotEmpty() && modeIconKey != "nav") {
                try {
                    val bmp = drawNavBadgeBitmap(modeIconKey, accentColorHex)
                    return Icon.createWithBitmap(bmp)
                } catch (_: Throwable) {
                }
            }
            if (notification != null) {
                try {
                    val small = notification.smallIcon
                    if (small != null) return small
                } catch (_: Throwable) {
                }
            }
            try {
                val bmp = drawNavBadgeBitmap(modeIconKey.ifEmpty { "nav" }, accentColorHex)
                return Icon.createWithBitmap(bmp)
            } catch (_: Throwable) {
            }
            if (context != null) {
                try {
                    val resId = if (context.applicationInfo.icon != 0) {
                        context.applicationInfo.icon
                    } else {
                        android.R.drawable.ic_menu_compass
                    }
                    return Icon.createWithResource(context, resId)
                } catch (_: Throwable) {
                }
            }
            return null
        }

        @JvmStatic
        @JvmOverloads
        fun drawNavBadgeBitmap(modeIconKey: String, accentColorHex: String, mask: Boolean = false, size: Int = 64): Bitmap {
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            if (size != 64) canvas.scale(size / 64f, size / 64f)

            val bgColor = when (modeIconKey) {
                "light_red" -> 0xFFD93025.toInt()
                "light_green" -> 0xFF0F9D58.toInt()
                "light_yellow" -> 0xFFF29900.toInt()
                "transfer" -> 0xFFF29900.toInt()
                "bus", "metro", "transit", "wait" -> 0xFF0F9D58.toInt()
                "walk", "bike" -> 0xFF00897B.toInt()
                else -> safeParseColor(accentColorHex, 0xFF1A73E8.toInt())
            }

            val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = bgColor
                style = Paint.Style.FILL
            }
            // Android tints the alpha mask of a status icon; an opaque badge would become a dot.
            if (mask) canvas.scale(1.35f, 1.35f, 32f, 32f)
            else canvas.drawCircle(32f, 32f, 64f * 0.46f, bg)

            val fg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                style = Paint.Style.FILL
                strokeWidth = 4.6f
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val path = Path()
            when (modeIconKey) {
                "left" -> {
                    path.moveTo(40f, 48f)
                    path.lineTo(40f, 26f)
                    path.lineTo(22f, 26f)
                    fg.style = Paint.Style.STROKE
                    canvas.drawPath(path, fg)
                    drawTriangle(canvas, fg, 15f, 26f, 26f, 18f, 26f, 34f)
                }
                "right" -> {
                    path.moveTo(24f, 48f)
                    path.lineTo(24f, 26f)
                    path.lineTo(42f, 26f)
                    fg.style = Paint.Style.STROKE
                    canvas.drawPath(path, fg)
                    drawTriangle(canvas, fg, 49f, 26f, 38f, 18f, 38f, 34f)
                }
                "uturn" -> {
                    fg.style = Paint.Style.STROKE
                    path.moveTo(40f, 48f)
                    path.lineTo(40f, 25f)
                    path.arcTo(RectF(22f, 15f, 40f, 33f), 0f, -180f, false)
                    path.lineTo(22f, 40f)
                    canvas.drawPath(path, fg)
                    drawTriangle(canvas, fg, 22f, 47f, 15f, 37f, 29f, 37f)
                }
                "roundabout" -> {
                    fg.style = Paint.Style.STROKE
                    canvas.drawCircle(32f, 32f, 10f, fg)
                    canvas.drawLine(32f, 48f, 32f, 42f, fg)
                    canvas.drawLine(32f, 22f, 32f, 15f, fg)
                    drawTriangle(canvas, fg, 32f, 11f, 26f, 19f, 38f, 19f)
                }
                "straight" -> {
                    fg.style = Paint.Style.STROKE
                    canvas.drawLine(32f, 48f, 32f, 22f, fg)
                    drawTriangle(canvas, fg, 32f, 13f, 23f, 25f, 41f, 25f)
                }
                "arrive" -> {
                    fg.style = Paint.Style.STROKE
                    canvas.drawCircle(32f, 28f, 10f, fg)
                    fg.style = Paint.Style.FILL
                    canvas.drawCircle(32f, 28f, 4f, fg)
                    path.moveTo(22f, 33f)
                    path.lineTo(32f, 50f)
                    path.lineTo(42f, 33f)
                    fg.style = Paint.Style.STROKE
                    canvas.drawPath(path, fg)
                }
                "drive" -> {
                    fg.style = Paint.Style.STROKE
                    val body = RectF(18f, 28f, 46f, 42f)
                    canvas.drawRoundRect(body, 5f, 5f, fg)
                    path.moveTo(22f, 28f)
                    path.lineTo(26f, 19f)
                    path.lineTo(38f, 19f)
                    path.lineTo(42f, 28f)
                    canvas.drawPath(path, fg)
                    fg.style = Paint.Style.FILL
                    canvas.drawCircle(24f, 44f, 3.2f, fg)
                    canvas.drawCircle(40f, 44f, 3.2f, fg)
                }
                "walk" -> {
                    fg.style = Paint.Style.FILL
                    canvas.drawCircle(33f, 16f, 4f, fg)
                    fg.style = Paint.Style.STROKE
                    canvas.drawLine(32f, 21f, 30f, 34f, fg)
                    canvas.drawLine(30f, 34f, 22f, 48f, fg)
                    canvas.drawLine(30f, 34f, 40f, 48f, fg)
                    canvas.drawLine(31f, 25f, 22f, 32f, fg)
                    canvas.drawLine(32f, 25f, 41f, 31f, fg)
                }
                "bike" -> {
                    fg.style = Paint.Style.STROKE
                    canvas.drawCircle(21f, 41f, 7f, fg)
                    canvas.drawCircle(43f, 41f, 7f, fg)
                    path.moveTo(21f, 41f)
                    path.lineTo(31f, 27f)
                    path.lineTo(43f, 41f)
                    path.moveTo(31f, 27f)
                    path.lineTo(39f, 23f)
                    canvas.drawPath(path, fg)
                }
                "bus", "transit" -> {
                    fg.style = Paint.Style.STROKE
                    canvas.drawRoundRect(RectF(20f, 16f, 44f, 43f), 5f, 5f, fg)
                    canvas.drawLine(20f, 31f, 44f, 31f, fg)
                    fg.style = Paint.Style.FILL
                    canvas.drawCircle(25f, 37f, 2.6f, fg)
                    canvas.drawCircle(39f, 37f, 2.6f, fg)
                    fg.style = Paint.Style.STROKE
                    canvas.drawLine(24f, 43f, 24f, 48f, fg)
                    canvas.drawLine(40f, 43f, 40f, 48f, fg)
                }
                "metro" -> {
                    fg.style = Paint.Style.STROKE
                    canvas.drawRoundRect(RectF(21f, 15f, 43f, 41f), 6f, 6f, fg)
                    canvas.drawLine(21f, 29f, 43f, 29f, fg)
                    canvas.drawLine(25f, 41f, 20f, 49f, fg)
                    canvas.drawLine(39f, 41f, 44f, 49f, fg)
                    fg.style = Paint.Style.FILL
                    canvas.drawCircle(26f, 35f, 2.5f, fg)
                    canvas.drawCircle(38f, 35f, 2.5f, fg)
                }
                "transfer" -> {
                    fg.style = Paint.Style.STROKE
                    canvas.drawLine(19f, 25f, 42f, 25f, fg)
                    drawTriangle(canvas, fg, 47f, 25f, 38f, 19f, 38f, 31f)
                    fg.style = Paint.Style.STROKE
                    canvas.drawLine(45f, 39f, 22f, 39f, fg)
                    drawTriangle(canvas, fg, 17f, 39f, 26f, 33f, 26f, 45f)
                }
                "wait" -> {
                    fg.style = Paint.Style.STROKE
                    canvas.drawCircle(32f, 32f, 15f, fg)
                    canvas.drawLine(32f, 22f, 32f, 33f, fg)
                    canvas.drawLine(32f, 33f, 40f, 37f, fg)
                }
                "light_red", "light_green", "light_yellow" -> {
                    fg.style = Paint.Style.STROKE
                    canvas.drawRoundRect(RectF(23f, 13f, 41f, 51f), 7f, 7f, fg)
                    val activeY = when (modeIconKey) {
                        "light_red" -> 21f
                        "light_yellow" -> 32f
                        else -> 43f
                    }
                    fg.style = Paint.Style.FILL
                    canvas.drawCircle(32f, activeY, 4.3f, fg)
                    fg.alpha = 110
                    for (y in floatArrayOf(21f, 32f, 43f)) {
                        if (y != activeY) canvas.drawCircle(32f, y, 3.2f, fg)
                    }
                    fg.alpha = 255
                }
                "cruise" -> {
                    fg.style = Paint.Style.STROKE
                    canvas.drawArc(RectF(16f, 18f, 48f, 50f), 195f, 150f, false, fg)
                    canvas.drawLine(32f, 36f, 42f, 24f, fg)
                    fg.style = Paint.Style.FILL
                    canvas.drawCircle(32f, 36f, 3.5f, fg)
                }
                "taxi" -> {
                    fg.style = Paint.Style.STROKE
                    canvas.drawRoundRect(RectF(18f, 28f, 46f, 43f), 5f, 5f, fg)
                    canvas.drawRect(RectF(26f, 19f, 38f, 25f), fg)
                    fg.style = Paint.Style.FILL
                    canvas.drawCircle(24f, 45f, 3f, fg)
                    canvas.drawCircle(40f, 45f, 3f, fg)
                }
                "share" -> {
                    fg.style = Paint.Style.STROKE
                    canvas.drawLine(22f, 32f, 40f, 21f, fg)
                    canvas.drawLine(22f, 32f, 40f, 43f, fg)
                    fg.style = Paint.Style.FILL
                    canvas.drawCircle(21f, 32f, 4.5f, fg)
                    canvas.drawCircle(41f, 21f, 4.5f, fg)
                    canvas.drawCircle(41f, 43f, 4.5f, fg)
                }
                else -> {
                    path.moveTo(32f, 14f)
                    path.lineTo(46f, 48f)
                    path.lineTo(32f, 40f)
                    path.lineTo(18f, 48f)
                    path.close()
                    canvas.drawPath(path, fg)
                }
            }
            return bmp
        }

        private fun drawTriangle(
            canvas: Canvas,
            paint: Paint,
            x1: Float, y1: Float,
            x2: Float, y2: Float,
            x3: Float, y3: Float
        ) {
            val prev = paint.style
            paint.style = Paint.Style.FILL
            val p = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
                lineTo(x3, y3)
                close()
            }
            canvas.drawPath(p, paint)
            paint.style = prev
        }
    }
}
