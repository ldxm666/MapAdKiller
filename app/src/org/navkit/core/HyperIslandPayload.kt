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
import android.os.Bundle
import org.json.JSONObject
import java.util.regex.Pattern

/**
 * Xiaomi HyperOS Super Island ({@code miui.focus.param} / {@code miui.focus.pics}) payload builder.
 *
 * <p>Contract invariants:
 * <ul>
 *   <li>Respects existing rich host {@code miui.focus.param}: skips overwriting unless
 *       {@code overwriteBareFocus == true} and {@link #hasBareHostFocusPayload(String)} holds.</li>
 *   <li>NEVER modifies or clears {@code contentView}, {@code bigContentView}, or
 *       {@code headsUpContentView} {@code RemoteViews}.</li>
 * </ul>
 */
class HyperIslandPayload private constructor() {

    data class ApplyResult(
        @JvmField val applied: Boolean,
        @JvmField val reason: String,
        @JvmField val paramJson: String?
    )

    companion object {
        const val EXTRA_FOCUS_PARAM = "miui.focus.param"
        const val EXTRA_FOCUS_PICS = "miui.focus.pics"
        const val EXTRA_FOCUS_ACTIONS = "miui.focus.actions"
        const val EXTRA_NK_SELF_ENHANCED = "nk.live.self_enhanced"
        const val PIC_KEY_NAV = "miui.focus.pic_nav"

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

        @JvmStatic
        fun buildParamJson(state: NavigationNotificationParser.NavigationState, protocol: Int): JSONObject {
            val proto = protocol.coerceIn(1, 3)
            val accent = safeAccentHex(state.accentColorHex)
            val subText = state.subContent.ifBlank { state.chipText }

            val picInfo = JSONObject()
                .put("type", 1)
                .put("pic", PIC_KEY_NAV)

            val highlightInfo = JSONObject()
                .put("title", state.title)
                .put("content", state.detail)
                .put("subContent", subText)
                .put("picFunction", PIC_KEY_NAV)
                .put("colorTitle", accent)

            val baseInfo = JSONObject()
                .put("type", 1)
                .put("title", state.title)
                .put("content", state.detail)
                .put("subContent", subText)
                .put("picFunction", PIC_KEY_NAV)

            val smallIslandArea = JSONObject()
            if (state.progressPercent >= 0) {
                val combinePicInfo = JSONObject()
                    .put("picInfo", picInfo)
                    .put(
                        "progressInfo",
                        JSONObject()
                            .put("progress", state.progressPercent)
                            .put("colorReach", accent)
                    )
                smallIslandArea.put("combinePicInfo", combinePicInfo)
            } else {
                smallIslandArea.put("picInfo", picInfo)
            }
            smallIslandArea.put(
                "textInfo",
                JSONObject()
                    .put("title", state.chipText)
                    .put("narrowFont", true)
            )

            val bigLeftTitle = compactPillTitle(state)
            val bigIslandLeft = JSONObject()
                .put("type", 1)
                .put("picInfo", JSONObject().put("type", 1).put("pic", PIC_KEY_NAV))
                .put(
                    "textInfo",
                    JSONObject()
                        .put("title", bigLeftTitle)
                        .put("content", state.detail)
                )

            val rightTextInfo = JSONObject()
                .put("title", state.chipText)
            if (state.subContent.isNotEmpty() && state.subContent != state.chipText) {
                rightTextInfo.put("content", state.subContent)
            }

            val bigIslandArea = JSONObject()
                .put("imageTextInfoLeft", bigIslandLeft)
                .put(
                    "imageTextInfoRight",
                    JSONObject()
                        .put("type", 2)
                        .put("textInfo", rightTextInfo)
                )
                .put(
                    "textInfo",
                    JSONObject().put("title", state.chipText)
                )

            val paramIsland = JSONObject()
                .put("islandProperty", 1)
                .put("islandPriority", 2)
                .put("highlightColor", accent)
                .put("smallIslandArea", smallIslandArea)
                .put("bigIslandArea", bigIslandArea)

            val paramV2 = JSONObject()
                .put("protocol", proto)
                .put("business", "navigation")
                .put("ticker", state.chipText)
                .put("tickerPic", PIC_KEY_NAV)
                .put("aodTitle", state.title)
                .put("aodPic", PIC_KEY_NAV)
                .put("picInfo", picInfo)
                .put("updatable", true)
                .put("enableFloat", false)
                .put("isShowNotification", true)
                .put("islandFirstFloat", false)
                .put("highlightInfo", highlightInfo)
                .put("baseInfo", baseInfo)
                .put("param_island", paramIsland)

            if (state.progressPercent >= 0 || state.indeterminate) {
                paramV2.put(
                    "progressInfo",
                    JSONObject()
                        .put("progress", if (state.progressPercent >= 0) state.progressPercent else 0)
                        .put("isAutoProgress", state.indeterminate)
                        .put("colorProgress", accent)
                )
            }

            return JSONObject().put("param_v2", paramV2)
        }

        @JvmStatic
        fun buildPicsBundle(
            notification: Notification?,
            state: NavigationNotificationParser.NavigationState,
            context: Context?
        ): Bundle {
            val pics = Bundle()
            val icon = resolveNavIcon(notification, state.modeIconKey, state.accentColorHex, context)
            if (icon != null) {
                pics.putParcelable(PIC_KEY_NAV, icon)
            }
            return pics
        }

        /**
         * Avoid repeating the exact right-side chip prefix inside the compact left-side island pill
         * (e.g. left="进入观景路二段", right="138米右转") so road names never clip unnecessarily.
         */
        private fun compactPillTitle(state: NavigationNotificationParser.NavigationState): String {
            val title = state.title.trim()
            val chip = state.chipText.trim()
            if (title.isEmpty() || chip.isEmpty() || title == chip) return title
            val cleaned = if (title.startsWith("前方 ")) title.substring(3).trim() else title
            if (cleaned.startsWith(chip) && cleaned.length > chip.length + 1) {
                val tail = cleaned.substring(chip.length).trimStart(' ', '·', '，', ',')
                if (tail.length >= 2) return tail
            }
            return cleaned
        }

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
                if (island == null || island.length() == 0) {
                    return true
                }

                // Native vendor driving/walking/cruise islands (e.g. Tencent fkm, Baidu z4.a)
                // store turn/distance/road inside iconTextInfo, bigIslandArea.textInfo, or
                // imageTextInfoRight alongside dedicated turn/light pic keys.
                val texts = ArrayList<String>(12)
                collectFocusStrings(pv2.optJSONObject("highlightInfo"), texts)
                collectFocusStrings(pv2.optJSONObject("baseInfo"), texts)
                collectFocusStrings(pv2.optJSONObject("iconTextInfo"), texts)
                collectFocusStrings(pv2.optJSONObject("competitionIconTextInfo"), texts)
                collectIslandAreaStrings(island.optJSONObject("bigIslandArea"), texts)
                collectIslandAreaStrings(island.optJSONObject("smallIslandArea"), texts)
                pv2.optString("aodTitle", "").takeIf { it.isNotBlank() }?.let { texts.add(it) }
                pv2.optString("ticker", "").takeIf { it.isNotBlank() }?.let { texts.add(it) }

                val joined = texts.joinToString(" ").trim()
                if (joined.isEmpty()) return true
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

        private fun collectFocusStrings(obj: JSONObject?, out: MutableList<String>) {
            if (obj == null) return
            for (k in arrayOf("title", "content", "subContent", "frontTitle", "subTitle")) {
                val v = obj.optString(k, "").trim()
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
         * Applies HyperOS Super Island payload to [notification] extras without touching
         * {@code contentView}/{@code bigContentView}/{@code headsUpContentView}.
         */
        @JvmStatic
        @JvmOverloads
        fun apply(
            notification: Notification,
            state: NavigationNotificationParser.NavigationState,
            protocol: Int,
            context: Context?,
            overwriteBareFocus: Boolean = false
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

            val jsonStr = buildParamJson(state, protocol).toString()
            extras.putString(EXTRA_FOCUS_PARAM, jsonStr)
            extras.putBoolean(EXTRA_NK_SELF_ENHANCED, true)

            val existingPics = extras.getBundle(EXTRA_FOCUS_PICS)
            if (replacedBare || existingPics == null || existingPics.isEmpty) {
                val pics = buildPicsBundle(notification, state, context)
                if (!pics.isEmpty) {
                    val mergedPics = if (existingPics != null && !existingPics.isEmpty) {
                        Bundle(existingPics).apply { putAll(pics) }
                    } else {
                        pics
                    }
                    extras.putBundle(EXTRA_FOCUS_PICS, mergedPics)
                }
            }

            return ApplyResult(true, if (replacedBare) "upgraded_bare_focus" else "applied", jsonStr)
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
            extras.putString(EXTRA_FOCUS_PARAM, cachedParamJson)
            extras.putBoolean(EXTRA_NK_SELF_ENHANCED, true)
            if (cachedPics != null && !cachedPics.isEmpty &&
                (replacedBare || extras.getBundle(EXTRA_FOCUS_PICS) == null)
            ) {
                extras.putBundle(EXTRA_FOCUS_PICS, Bundle(cachedPics))
            }
        }

        private fun safeAccentHex(raw: String?): String {
            if (raw.isNullOrBlank()) return NavigationNotificationParser.COLOR_BLUE
            return try {
                Color.parseColor(raw)
                raw
            } catch (_: Throwable) {
                NavigationNotificationParser.COLOR_BLUE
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
