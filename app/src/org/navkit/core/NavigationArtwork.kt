package org.navkit.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.LruCache
import java.lang.reflect.Method
import org.navkit.core.NavigationNotificationParser.NavigationState

/**
 * Bounded LRU-cached color artwork and dark radial-gradient backgrounds for native island cards.
 *
 * <p>Covers ALL navigation modes, transit stages, traffic lights, wait/arrive badges, and turn
 * maneuvers. Never caches road names, trip strings, or host images.
 */
object NavigationArtwork {

    private const val TURN_TILE_SIZE = 224
    private const val CACHE_MAX_BYTES = 6 * 1024 * 1024 // 6 MB bounded bitmap pool

    private const val BG_GLOW = 0xFF063245.toInt()
    private const val BG_MID = 0xFF071927.toInt()
    private const val BG_EDGE = 0xFF060E19.toInt()
    private const val BG_TOP_INSET = 0x2EACCDD0
    private const val COLOR_AMBER_DOT = 0xFFFFBE60.toInt()

    const val COLOR_RELAY_ACCENT = 0xFFC4ABFF.toInt()
    const val COLOR_RELAY_INK = 0xFF241549.toInt()
    const val COLOR_RELAY_ROAD_BG = 0xFFA088EB.toInt()
    const val COLOR_RELAY_SOFT = 0xFFB6B9C2.toInt()

    private val cache = object : LruCache<String, Bitmap>(CACHE_MAX_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return runCatching { value.allocationByteCount }.getOrDefault(value.byteCount).coerceAtLeast(1)
        }
    }

    @Volatile private var asSharedChecked = false
    @Volatile private var asSharedMethod: Method? = null

    private fun shareForBinder(bmp: Bitmap): Bitmap {
        if (Build.VERSION.SDK_INT < 31) return bmp
        if (!asSharedChecked) {
            asSharedChecked = true
            asSharedMethod = runCatching { Bitmap::class.java.getMethod("asShared") }.getOrNull()
        }
        val m = asSharedMethod ?: return bmp
        val shared = runCatching { m.invoke(bmp) as? Bitmap }.getOrNull() ?: return bmp
        if (shared !== bmp) {
            runCatching { bmp.recycle() }
        }
        return shared
    }

    private val movement = Regex("""左前方|右前方|靠左|靠右|左转|右转|掉头|调头|直行|环岛""")
    private val directions = mapOf(
        "左转" to "left", "右转" to "right", "左前方" to "slight_left", "右前方" to "slight_right",
        "靠左" to "slight_left", "靠右" to "slight_right", "掉头" to "uturn", "调头" to "uturn",
        "直行" to "straight", "环岛" to "roundabout"
    )
    private val actions = mapOf(
        "left" to "左转", "right" to "右转", "straight" to "直行", "uturn" to "掉头",
        "slight_left" to "左前方", "slight_right" to "右前方", "roundabout" to "环岛"
    )

    private inline fun getOrRender(
        type: String,
        key: String,
        width: Int,
        height: Int,
        state: String,
        render: () -> Bitmap
    ): Bitmap {
        val cacheKey = "$type|$key|${width}x${height}|$state"
        val cached = cache.get(cacheKey)
        if (cached != null && !cached.isRecycled) return cached
        val bmp = shareForBinder(render())
        cache.put(cacheKey, bmp)
        return bmp
    }

    @JvmStatic
    fun clearCache() {
        cache.evictAll()
    }

    @JvmStatic
    fun direction(s: NavigationState): String? {
        if (s.stage != TransitStage.NONE || s.mode == NavMode.SHARE || s.mode == NavMode.BUS ||
            s.mode == NavMode.METRO || s.mode == NavMode.MIXED ||
            s.modeIconKey.startsWith("light_") || s.modeIconKey == "arrive"
        ) return null
        // A second manoeuvre, lane hint or street name must not determine the first arrow.
        val first = s.title.substringBefore("→").substringBefore("然后").substringBefore("再")
            .substringBefore("进入").substringBefore("驶入").substringBefore("去往").substringBefore("车道")
        val explicit = movement.find(first)?.value?.let { directions[it] }
        return explicit ?: s.modeIconKey.takeIf { it in actions }
    }

    @JvmStatic
    fun action(s: NavigationState): String? = actions[direction(s)]

    /** Resolve the unified symbol key for ANY navigation state (driving, transit, wait, light, arrive). */
    @JvmStatic
    fun symbolKey(s: NavigationState): String {
        direction(s)?.let { return it }
        if (s.modeIconKey.startsWith("light_")) return s.modeIconKey
        if (s.trafficLightState != TrafficLightState.NONE && s.trafficLightSeconds >= 0 && s.stage == TransitStage.NONE) {
            return when (s.trafficLightState) {
                TrafficLightState.RED -> "light_red"
                TrafficLightState.YELLOW -> "light_yellow"
                TrafficLightState.GREEN -> "light_green"
                TrafficLightState.NONE -> "nav"
            }
        }
        when (s.stage) {
            TransitStage.ARRIVED -> return "arrive"
            TransitStage.WAITING_ARRIVAL -> return "wait"
            TransitStage.TRANSFER -> return if (s.modeIconKey in setOf("walk", "bike", "ebike", "taxi")) s.modeIconKey else "transfer"
            TransitStage.WALK_TO_DESTINATION -> return "arrive"
            TransitStage.WALK_TO_STATION -> return when (s.modeIconKey) {
                "bike", "ebike", "taxi" -> s.modeIconKey
                else -> "walk"
            }
            TransitStage.RIDING_TRANSIT -> return if (s.mode == NavMode.METRO || s.modeIconKey == "metro") "metro" else "bus"
            TransitStage.NONE -> Unit
        }
        if (s.modeIconKey == "arrive") return "arrive"
        return when (s.mode) {
            NavMode.EBIKE -> "ebike"
            NavMode.CYCLING -> "bike"
            NavMode.WALKING -> "walk"
            NavMode.METRO -> "metro"
            NavMode.BUS -> "bus"
            NavMode.MIXED -> "transfer"
            NavMode.CRUISE -> "cruise"
            NavMode.TAXI -> "taxi"
            NavMode.SHARE -> "share"
            NavMode.DRIVING -> "drive"
            NavMode.UNKNOWN -> s.modeIconKey.ifBlank { "nav" }
        }
    }

    /** Turn-only 224x224 glowing tile (preserves existing callers checking for turn-specific artwork). */
    @JvmStatic
    fun turn(s: NavigationState): Bitmap? {
        val key = direction(s) ?: return null
        return runCatching {
            getOrRender("turn_tile", key, TURN_TILE_SIZE, TURN_TILE_SIZE, "dark") {
                renderTurnTile(key, TURN_TILE_SIZE)
            }
        }.getOrNull()
    }

    /**
     * High-contrast artwork for ANY [NavigationState] (turns, transit, wait, arrive, e-bike, lights)
     * rendered on a dark radial-gradient rounded tile for `largeIcon` or SuperIsland `picInfo`.
     */
    @JvmStatic
    @JvmOverloads
    fun iconForState(state: NavigationState, sizePx: Int = TURN_TILE_SIZE): Bitmap {
        val safeSize = sizePx.coerceIn(48, 256)
        val turnDir = direction(state)
        if (turnDir != null) {
            return getOrRender("turn_tile", turnDir, safeSize, safeSize, "dark") {
                renderTurnTile(turnDir, safeSize)
            }
        }
        return heroIcon(symbolKey(state), safeSize, withDarkTileBackdrop = true)
    }

    /** High-contrast glowing hero icon for a [NavigationCardData]. */
    @JvmStatic
    @JvmOverloads
    fun iconForCard(
        card: NavigationCardData,
        sizePx: Int = 128,
        withDarkTileBackdrop: Boolean = false
    ): Bitmap {
        val key = card.symbol.ifBlank { "nav" }
        return heroIcon(key, sizePx, withDarkTileBackdrop)
    }

    /**
     * Cached glowing hero symbol bitmap (with radial cyan glow & dot-matrix halo).
     * When [withDarkTileBackdrop] is false, the background is transparent so it composites
     * cleanly onto our dark radial-gradient card background.
     */
    @JvmStatic
    @JvmOverloads
    fun heroIcon(
        symbolKey: String,
        sizePx: Int = 128,
        withDarkTileBackdrop: Boolean = false
    ): Bitmap {
        val safeKey = symbolKey.ifBlank { "nav" }
        val safeSize = sizePx.coerceIn(40, 256)
        val variant = if (withDarkTileBackdrop) "tile" else "transparent"
        return getOrRender("hero", safeKey, safeSize, safeSize, variant) {
            if (withDarkTileBackdrop && NavigationSymbols.isTurnKey(safeKey)) {
                renderTurnTile(safeKey, safeSize)
            } else {
                val bmp = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
                val c = Canvas(bmp)
                if (withDarkTileBackdrop) {
                    val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        shader = RadialGradient(
                            safeSize * 0.70f, safeSize * 0.32f, safeSize * 0.88f,
                            0xFF0A4257.toInt(), 0xFF041323.toInt(), Shader.TileMode.CLAMP
                        )
                    }
                    c.drawRoundRect(
                        RectF(0f, 0f, safeSize.toFloat(), safeSize.toFloat()),
                        safeSize * 0.24f, safeSize * 0.24f, bg
                    )
                }
                NavigationSymbols.drawGlowingHeroIcon(
                    c, safeKey, safeSize * 0.5f, safeSize * 0.5f, safeSize.toFloat()
                )
                bmp
            }
        }
    }

    /** Cached circular timeline stage badge bitmap (`DONE`, `CURRENT`, `PENDING`). */
    @JvmStatic
    @JvmOverloads
    fun stageBadge(
        symbolKey: String,
        state: NavigationSymbols.StageBadgeState,
        sizePx: Int = 48
    ): Bitmap {
        val safeKey = symbolKey.ifBlank { "nav" }
        val safeSize = sizePx.coerceIn(24, 128)
        return getOrRender("stage", safeKey, safeSize, safeSize, state.name) {
            val bmp = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val radius = safeSize * (if (state == NavigationSymbols.StageBadgeState.CURRENT) 0.40f else 0.47f)
            NavigationSymbols.drawStageBadge(c, safeKey, safeSize * 0.5f, safeSize * 0.5f, radius, state)
            bmp
        }
    }

    /** Cached compact transparent symbol bitmap for collapsed pills & shade headers. */
    @JvmStatic
    @JvmOverloads
    fun pillIcon(
        symbolKey: String,
        sizePx: Int = 48,
        tintColor: Int = 0xFF5CF8D8.toInt()
    ): Bitmap {
        val safeKey = symbolKey.ifBlank { "nav" }
        val safeSize = sizePx.coerceIn(24, 128)
        return getOrRender("pill", safeKey, safeSize, safeSize, Integer.toHexString(tintColor)) {
            val bmp = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            NavigationSymbols.draw(c, safeKey, safeSize * 0.5f, safeSize * 0.5f, safeSize * 0.86f, tintColor)
            bmp
        }
    }

    /**
     * **「03 接力（Relay）」** rounded lavender route/turn badge (`48x48` grid scaled to [sizePx])
     * faithfully reproducing `relayMark(d)` from the approved HTML design:
     * - Rounded square (`rx = 12/48`) filled with `#C4ABFF` (`COLOR_RELAY_ACCENT`).
     * - Transit line sign (`relay.lineBadgeNum.isNotEmpty() && !relay.isArrived`): bold centered
     *   `#241549` line number + bottom metro rail bar (`y = 36..39`) + 3 station nodes at
     *   `x = 11, 24, 37`.
     * - Left / right turns: subtle `#A088EB` crossroad (`y=20..31`, `x=9..19`, mirrored for left)
     *   + bold `#241549` directional bend arrow clipped inside the rounded square.
     * - Other modes/actions (`walk`, `exit`, `pin`, `straight`, `uturn`, `bus`, `metro`, etc.):
     *   bold monochrome `#241549` vector glyph centered in `8..40 / 48`.
     */
    @JvmStatic
    @JvmOverloads
    fun relayMark(
        card: NavigationCardData,
        relay: NavigationCardData.RelayPresentation? = null,
        sizePx: Int = 192
    ): Bitmap {
        val safeSize = sizePx.coerceIn(48, 256)
        val r = relay ?: NavigationCardData.toRelayPresentation(card)
        val showLineNum = r.lineBadgeNum.isNotEmpty() && !r.isArrived && r.iconKey != "exit"
        val iconKey = r.iconKey.ifBlank { card.symbol }.ifBlank { "nav" }
        val cacheKey = if (showLineNum) "num:${r.lineBadgeNum}" else "icon:$iconKey"
        return getOrRender("relay_mark", cacheKey, safeSize, safeSize, "v1") {
            val bmp = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val scale = safeSize / 48f
            val save = c.save()
            c.scale(scale, scale)

            val clipPath = Path().apply {
                addRoundRect(RectF(0f, 0f, 48f, 48f), 12f, 12f, Path.Direction.CW)
            }
            c.clipPath(clipPath)

            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = COLOR_RELAY_ACCENT
            }
            c.drawRect(0f, 0f, 48f, 48f, fill)

            if (showLineNum) {
                val num = r.lineBadgeNum
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = COLOR_RELAY_INK
                    textAlign = Paint.Align.CENTER
                    runCatching {
                        Typeface.DEFAULT_BOLD
                            ?: Typeface.DEFAULT?.let { Typeface.create(it, Typeface.BOLD) }
                            ?: Typeface.create("sans-serif", Typeface.BOLD)
                    }.getOrNull()?.let { typeface = it }
                    isFakeBoldText = true
                    textSize = when {
                        num.length <= 1 -> 30f
                        num.length <= 3 -> 20f
                        num.length == 4 -> 15f
                        else -> 12.5f
                    }
                }
                val measured = textPaint.measureText(num)
                if (measured > 41f && measured > 0f) {
                    textPaint.textSize = textPaint.textSize * (41f / measured)
                }
                val baselineY = when {
                    num.length <= 1 -> 29.7f
                    num.length <= 3 -> 27.0f
                    num.length == 4 -> 25.5f
                    else -> 24.5f
                }
                c.drawText(num, 24f, baselineY, textPaint)

                // Bottom metro rail bar (y = 36..39) + 3 station nodes at x = 11, 24, 37
                fill.color = COLOR_RELAY_INK
                c.drawRect(0f, 36f, 48f, 39f, fill)
                for (nx in floatArrayOf(11f, 24f, 37f)) {
                    fill.color = COLOR_RELAY_INK
                    c.drawCircle(nx, 37.5f, 4.0f, fill)
                    fill.color = COLOR_RELAY_ACCENT
                    c.drawCircle(nx, 37.5f, 1.6f, fill)
                }
            } else if (iconKey == "left" || iconKey == "right") {
                val mirror = iconKey == "left"
                val turnSave = c.save()
                if (mirror) {
                    c.translate(48f, 0f)
                    c.scale(-1f, 1f)
                }
                // Faint crossroad (#A088EB)
                fill.color = COLOR_RELAY_ROAD_BG
                c.drawRect(0f, 20f, 48f, 31f, fill)
                c.drawRect(9f, 0f, 19f, 48f, fill)

                // Bold directional bend arrow (#241549) matching HTML path:
                // M11 48V35q0-13 13-13h5v-6l12 9.5L29 35v-6h-5q-6 0-6 6v13Z
                fill.color = COLOR_RELAY_INK
                val bend = Path().apply {
                    moveTo(11f, 48f)
                    lineTo(11f, 35f)
                    quadTo(11f, 22f, 24f, 22f)
                    lineTo(29f, 22f)
                    lineTo(29f, 16f)
                    lineTo(41f, 25.5f)
                    lineTo(29f, 35f)
                    lineTo(29f, 29f)
                    lineTo(24f, 29f)
                    quadTo(18f, 29f, 18f, 35f)
                    lineTo(18f, 48f)
                    close()
                }
                c.drawPath(bend, fill)
                c.restoreToCount(turnSave)
            } else {
                drawRelayGlyph32(
                    c = c,
                    key = iconKey,
                    left = 8f,
                    top = 8f,
                    size = 32f,
                    fgColor = COLOR_RELAY_INK,
                    cutoutColor = COLOR_RELAY_ACCENT
                )
            }

            c.restoreToCount(save)
            bmp
        }
    }

    /**
     * Bold monochrome 32-unit geometric road-sign / transit pictogram for **「03 接力（Relay）」**
     * notification `smallIcon` (top-left lavender circle badge & status-bar collapsed pill).
     *
     * <p>Faithfully reproduces `glyph(key, c, bg)` from the approved HTML design (bold 6u-stem
     * solid filled turn arrows with zero bottom dot, solid bus/metro/pin silhouettes with crisp
     * transparent cutouts via `Path.Op.DIFFERENCE`).
     */
    @JvmStatic
    @JvmOverloads
    fun relaySmallIcon(
        symbolKey: String,
        sizePx: Int = 64,
        tintColor: Int = Color.WHITE
    ): Bitmap {
        val safeKey = symbolKey.ifBlank { "nav" }
        val safeSize = sizePx.coerceIn(24, 192)
        return getOrRender("relay_small", safeKey, safeSize, safeSize, Integer.toHexString(tintColor)) {
            val bmp = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val pad = safeSize * 0.06f
            drawRelayGlyph32(
                c = c,
                key = safeKey,
                left = pad,
                top = pad,
                size = safeSize - pad * 2f,
                fgColor = tintColor,
                cutoutColor = null
            )
            bmp
        }
    }

    /**
     * Crisp monochrome vector icon for **「03 接力（Relay）」** next-step indicator (Xiaomi `14-2`
     * `AREA_C` `picInfo(type=5)` right icon and ColorOS Relay card). Reuses the exact same bold
     * 32-unit geometric pictogram renderer as [relaySmallIcon] with transparent cutouts.
     */
    @JvmStatic
    @JvmOverloads
    fun relayNextIcon(
        symbolKey: String,
        sizePx: Int = 72,
        tintColor: Int = COLOR_RELAY_ACCENT
    ): Bitmap {
        val safeKey = symbolKey.ifBlank { "nav" }
        val safeSize = sizePx.coerceIn(24, 192)
        return getOrRender("relay_next", safeKey, safeSize, safeSize, Integer.toHexString(tintColor)) {
            val bmp = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val pad = safeSize * 0.08f
            drawRelayGlyph32(
                c = c,
                key = safeKey,
                left = pad,
                top = pad,
                size = safeSize - pad * 2f,
                fgColor = tintColor,
                cutoutColor = null
            )
            bmp
        }
    }

    /**
     * Draw a 32-unit bold monochrome Relay pictogram matching `glyph(key, c, bg)` in the approved
     * HTML (`MapAdKiller-导航灵动岛.html:261-277`). When [cutoutColor] is `null`, interior details
     * are subtracted via `Path.Op.DIFFERENCE` so alpha-masked `smallIcon` & transparent `relayNextIcon`
     * bitmaps have crystal-clear transparent holes over any surface.
     */
    private fun drawRelayGlyph32(
        c: Canvas,
        key: String,
        left: Float,
        top: Float,
        size: Float,
        fgColor: Int,
        cutoutColor: Int?
    ) {
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fgColor
        }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = fgColor
            strokeWidth = 3.65f
        }
        fun drawWithCutout(body: Path, cutout: Path) {
            if (cutoutColor != null) {
                c.drawPath(body, fill)
                val cutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = cutoutColor
                }
                c.drawPath(cutout, cutPaint)
            } else {
                val combined = Path(body)
                if (combined.op(cutout, Path.Op.DIFFERENCE)) {
                    c.drawPath(combined, fill)
                } else {
                    c.drawPath(body, fill)
                    val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.FILL
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
                    }
                    c.drawPath(cutout, clearPaint)
                }
            }
        }

        val save = c.save()
        c.translate(left, top)
        c.scale(size / 32f, size / 32f)

        when (key) {
            "left", "right" -> {
                if (key == "left") {
                    c.translate(32f, 0f)
                    c.scale(-1f, 1f)
                }
                // Exact HTML path:
                // M5 29V18C5 11.7 8.75 8 15 8h3V3.2c0-1.2.98-1.7 1.92-.88l10 8.13c.75.64.75 1.63 0 2.2l-10 8.07c-1 .76-1.92.35-1.92-.92V14h-2.85C12.3 14 11 15.28 11 18v11Z
                val p = Path().apply {
                    moveTo(5f, 29f)
                    lineTo(5f, 18f)
                    cubicTo(5f, 11.7f, 8.75f, 8f, 15f, 8f)
                    lineTo(18f, 8f)
                    lineTo(18f, 3.2f)
                    cubicTo(18f, 2.0f, 18.98f, 1.5f, 19.92f, 2.32f)
                    lineTo(29.92f, 10.45f)
                    cubicTo(30.67f, 11.09f, 30.67f, 12.08f, 29.92f, 12.65f)
                    lineTo(19.92f, 20.72f)
                    cubicTo(18.92f, 21.48f, 18f, 21.07f, 18f, 19.8f)
                    lineTo(18f, 14f)
                    lineTo(15.15f, 14f)
                    cubicTo(12.3f, 14f, 11f, 15.28f, 11f, 18f)
                    lineTo(11f, 29f)
                    close()
                }
                c.drawPath(p, fill)
            }
            "slight_left", "slight_right" -> {
                if (key == "slight_left") {
                    c.translate(32f, 0f)
                    c.scale(-1f, 1f)
                }
                // Bold 6u-stem solid filled diagonal road-sign arrow (zero bottom dot)
                val p = Path().apply {
                    moveTo(8f, 30f)
                    lineTo(8f, 20.5f)
                    cubicTo(8f, 16.9f, 9.4f, 14.3f, 12.0f, 11.7f)
                    lineTo(16.6f, 7.1f)
                    lineTo(13.2f, 3.7f)
                    cubicTo(12.4f, 2.9f, 12.85f, 1.8f, 14.0f, 1.8f)
                    lineTo(26.6f, 1.8f)
                    cubicTo(27.5f, 1.8f, 28.2f, 2.5f, 28.2f, 3.4f)
                    lineTo(28.2f, 16.0f)
                    cubicTo(28.2f, 17.15f, 27.1f, 17.6f, 26.3f, 16.8f)
                    lineTo(22.9f, 13.4f)
                    lineTo(16.3f, 20.0f)
                    cubicTo(14.8f, 21.5f, 14f, 22.8f, 14f, 25.0f)
                    lineTo(14f, 30f)
                    close()
                }
                c.drawPath(p, fill)
            }
            "straight" -> {
                // Exact HTML path:
                // M12.9 30V13.9H7c-1 0-1.6-1.1-.95-1.95l8.8-10.3c.69-.77 1.6-.77 2.28 0L26 12c.65.85.13 1.9-.97 1.9H19.1V30Z
                val p = Path().apply {
                    moveTo(12.9f, 30f)
                    lineTo(12.9f, 13.9f)
                    lineTo(7f, 13.9f)
                    cubicTo(6f, 13.9f, 5.4f, 12.8f, 6.05f, 11.95f)
                    lineTo(14.85f, 1.65f)
                    cubicTo(15.54f, 0.88f, 16.45f, 0.88f, 17.13f, 1.65f)
                    lineTo(26f, 12f)
                    cubicTo(26.65f, 12.85f, 26.13f, 13.9f, 25.03f, 13.9f)
                    lineTo(19.1f, 13.9f)
                    lineTo(19.1f, 30f)
                    close()
                }
                c.drawPath(p, fill)
            }
            "uturn" -> {
                // Bold 6u-stem solid filled U-turn road-sign arrow (zero bottom dot)
                val p = Path().apply {
                    moveTo(21f, 30f)
                    lineTo(21f, 12f)
                    cubicTo(21f, 9.2f, 18.8f, 7.5f, 16f, 7.5f)
                    cubicTo(13.2f, 7.5f, 11f, 9.2f, 11f, 12f)
                    lineTo(11f, 17.2f)
                    lineTo(15.2f, 17.2f)
                    cubicTo(16.3f, 17.2f, 16.8f, 18.25f, 16.1f, 19.1f)
                    lineTo(9.1f, 27.9f)
                    cubicTo(8.5f, 28.65f, 7.5f, 28.65f, 6.9f, 27.9f)
                    lineTo(0.8f, 19.1f)
                    cubicTo(0.15f, 18.25f, 0.65f, 17.2f, 1.75f, 17.2f)
                    lineTo(5.2f, 17.2f)
                    lineTo(5.2f, 12f)
                    cubicTo(5.2f, 6.0f, 9.9f, 1.8f, 16f, 1.8f)
                    cubicTo(22.1f, 1.8f, 26.8f, 6.0f, 26.8f, 12f)
                    lineTo(26.8f, 30f)
                    close()
                }
                c.drawPath(p, fill)
            }
            "roundabout" -> {
                // Bold solid roundabout ring + entry stem + upper-right exit arrow (zero bottom dot)
                val body = Path().apply {
                    addCircle(15f, 14f, 8.6f, Path.Direction.CW)
                    addRect(RectF(12.2f, 20f, 17.8f, 30.5f), Path.Direction.CW)
                    // Upper-right exit stem + head
                    moveTo(19.2f, 7.6f)
                    lineTo(23.5f, 3.3f)
                    lineTo(21.2f, 1.0f)
                    lineTo(29.8f, 1.0f)
                    lineTo(29.8f, 9.6f)
                    lineTo(27.5f, 7.3f)
                    lineTo(22.6f, 12.2f)
                    close()
                }
                val cutout = Path().apply {
                    addCircle(15f, 14f, 4.1f, Path.Direction.CW)
                }
                drawWithCutout(body, cutout)
            }
            "walk" -> {
                c.drawCircle(19.4f, 4f, 3.25f, fill)
                stroke.strokeWidth = 3.65f
                val p = Path().apply {
                    moveTo(5f, 16f); lineTo(7f, 11f); lineTo(14f, 8.9f); lineTo(19f, 15f); lineTo(25.7f, 16.1f)
                    moveTo(14.3f, 9f); lineTo(12.1f, 18.1f); lineTo(19.2f, 22.3f); lineTo(21.6f, 29.4f)
                    moveTo(12.1f, 18.1f); lineTo(9.9f, 24.2f); lineTo(3.8f, 29.3f)
                }
                c.drawPath(p, stroke)
            }
            "exit" -> {
                stroke.strokeWidth = 3.8f
                val p = Path().apply {
                    moveTo(13f, 4f); lineTo(4f, 4f); lineTo(4f, 28f); lineTo(13f, 28f)
                    moveTo(10f, 16f); lineTo(29f, 16f)
                    moveTo(22f, 9f); lineTo(29f, 16f); lineTo(22f, 23f)
                }
                c.drawPath(p, stroke)
            }
            "pin", "arrive" -> {
                val body = Path().apply {
                    moveTo(16f, 31f)
                    cubicTo(16f, 31f, 4f, 20.1f, 4f, 13f)
                    arcTo(RectF(4f, 1f, 28f, 25f), 180f, 180f, false)
                    cubicTo(28f, 20.1f, 16f, 31f, 16f, 31f)
                    close()
                }
                val cutout = Path().apply {
                    addCircle(16f, 13f, 4.9f, Path.Direction.CW)
                }
                drawWithCutout(body, cutout)
            }
            "bus", "transit" -> {
                val body = Path().apply {
                    addRoundRect(RectF(4.3f, 2f, 27.7f, 26f), 5f, 5f, Path.Direction.CW)
                    addRoundRect(RectF(6f, 23f, 11f, 30f), 1.6f, 1.6f, Path.Direction.CW)
                    addRoundRect(RectF(21f, 23f, 26f, 30f), 1.6f, 1.6f, Path.Direction.CW)
                    addRoundRect(RectF(1f, 10f, 3.4f, 16f), 1.2f, 1.2f, Path.Direction.CW)
                    addRoundRect(RectF(28.6f, 10f, 31f, 16f), 1.2f, 1.2f, Path.Direction.CW)
                }
                val cutout = Path().apply {
                    addRoundRect(RectF(7f, 8f, 25f, 17f), 1.7f, 1.7f, Path.Direction.CW)
                    addRoundRect(RectF(11f, 4.5f, 21f, 6.1f), 0.8f, 0.8f, Path.Direction.CW)
                    addCircle(9.2f, 21.7f, 1.8f, Path.Direction.CW)
                    addCircle(22.8f, 21.7f, 1.8f, Path.Direction.CW)
                }
                drawWithCutout(body, cutout)
            }
            "metro", "train" -> {
                // Exact HTML path:
                // M5 18.8V8c0-4.4 3.2-6.7 11-6.7S27 3.6 27 8v10.8a6.1 6.1 0 0 1-6.1 6.1h-9.8a6.1 6.1 0 0 1-6.1-6.1Z
                val body = Path().apply {
                    moveTo(5f, 18.8f)
                    lineTo(5f, 8f)
                    cubicTo(5f, 3.6f, 8.2f, 1.3f, 16f, 1.3f)
                    cubicTo(23.8f, 1.3f, 27f, 3.6f, 27f, 8f)
                    lineTo(27f, 18.8f)
                    arcTo(RectF(14.8f, 12.7f, 27f, 24.9f), 0f, 90f, false)
                    lineTo(11.1f, 24.9f)
                    arcTo(RectF(5f, 12.7f, 17.2f, 24.9f), 90f, 90f, false)
                    close()
                    moveTo(10f, 23f); lineTo(13.9f, 23f); lineTo(11.6f, 26.5f)
                    lineTo(20.4f, 26.5f); lineTo(18f, 23f); lineTo(22f, 23f)
                    lineTo(27.2f, 30.4f); lineTo(23f, 30.4f); lineTo(22.05f, 28.9f)
                    lineTo(10f, 28.9f); lineTo(9f, 30.4f); lineTo(4.8f, 30.4f)
                    close()
                }
                val cutout = Path().apply {
                    addRoundRect(RectF(7.8f, 7.4f, 24.2f, 15.6f), 2.2f, 2.2f, Path.Direction.CW)
                    addRoundRect(RectF(12f, 4.1f, 20f, 5.5f), 0.7f, 0.7f, Path.Direction.CW)
                    addCircle(10.1f, 20.25f, 1.75f, Path.Direction.CW)
                    addCircle(21.9f, 20.25f, 1.75f, Path.Direction.CW)
                }
                drawWithCutout(body, cutout)
            }
            "drive", "taxi" -> {
                val body = Path().apply {
                    if (key == "taxi") {
                        addRoundRect(RectF(11.5f, 2.5f, 20.5f, 6.5f), 1.6f, 1.6f, Path.Direction.CW)
                    }
                    moveTo(5.5f, 14f)
                    lineTo(8.2f, 6.8f)
                    cubicTo(8.9f, 5.2f, 10.2f, 4.5f, 12f, 4.5f)
                    lineTo(20f, 4.5f)
                    cubicTo(21.8f, 4.5f, 23.1f, 5.2f, 23.8f, 6.8f)
                    lineTo(26.5f, 14f)
                    close()
                    addRoundRect(RectF(3.2f, 13.5f, 28.8f, 25.2f), 4.2f, 4.2f, Path.Direction.CW)
                    addRoundRect(RectF(5.5f, 23.5f, 10.8f, 29.5f), 1.8f, 1.8f, Path.Direction.CW)
                    addRoundRect(RectF(21.2f, 23.5f, 26.5f, 29.5f), 1.8f, 1.8f, Path.Direction.CW)
                }
                val cutout = Path().apply {
                    moveTo(8.4f, 13.2f)
                    lineTo(10.2f, 8.2f)
                    lineTo(21.8f, 8.2f)
                    lineTo(23.6f, 13.2f)
                    close()
                    addCircle(8.6f, 19.6f, 2.1f, Path.Direction.CW)
                    addCircle(23.4f, 19.6f, 2.1f, Path.Direction.CW)
                }
                drawWithCutout(body, cutout)
            }
            "wait" -> {
                stroke.strokeWidth = 3.0f
                c.drawCircle(16f, 16f, 12.6f, stroke)
                stroke.strokeWidth = 3.2f
                val hands = Path().apply {
                    moveTo(16f, 8f); lineTo(16f, 16f); lineTo(21.5f, 19.3f)
                }
                c.drawPath(hands, stroke)
            }
            "bike", "ebike", "transfer", "mixed",
            "light_red", "light_green", "light_yellow", "cruise", "share" -> {
                NavigationSymbols.draw(c, key, 16f, 16f, 30f, fgColor)
            }
            else -> {
                val nav = Path().apply {
                    moveTo(16f, 1f)
                    lineTo(30f, 30f)
                    lineTo(16f, 24f)
                    lineTo(2f, 30f)
                    close()
                }
                c.drawPath(nav, fill)
            }
        }
        c.restoreToCount(save)
    }

    /**
     * Frameless soft circular midnight-navy medallion (`#E8071927` radial -> transparent edge)
     * with subtle dot-matrix halo and an enlarged, bold, clutter-free `#5DF7D6` glowing navigation
     * symbol for Android 16 promoted `ProgressStyle` cards (`48dp` `right_icon`).
     *
     * <p>Omits the small bottom origin circle on turn arrows so the arrow itself fills ~68% of the
     * medallion and reads sharply at 48dp without visual clutter.
     */
    @JvmStatic
    @JvmOverloads
    fun promotedLargeIcon(card: NavigationCardData, sizePx: Int = 192): Bitmap {
        val safeKey = card.symbol.ifBlank { "nav" }
        val safeSize = sizePx.coerceIn(64, 256)
        return getOrRender("promoted_medallion", safeKey, safeSize, safeSize, "v2") {
            val bmp = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val cx = safeSize * 0.5f
            val cy = safeSize * 0.5f
            val radius = safeSize * 0.48f

            // Circular midnight-navy soft medallion with transparent outer corners and subtle cyan glow.
            val medallionPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
                style = Paint.Style.FILL
                shader = RadialGradient(
                    safeSize * 0.62f,
                    safeSize * 0.34f,
                    radius * 1.06f,
                    intArrayOf(0xF50B465C.toInt(), 0xEE071927.toInt(), 0xDC06101B.toInt(), 0x00060E19),
                    floatArrayOf(0f, 0.56f, 0.88f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            c.drawCircle(cx, cy, radius, medallionPaint)

            // Crisp dot-matrix backdrop inside the circular medallion
            val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            val step = safeSize / 9.2f
            val maxR = radius * 0.82f
            val dotR = (safeSize * 0.013f).coerceAtLeast(1.1f)
            for (i in -4..4) {
                for (j in -4..4) {
                    val dx = i * step
                    val dy = j * step
                    val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
                    if (dist > maxR) continue
                    val falloff = (1f - dist / maxR).coerceIn(0f, 1f)
                    val alpha = (0x46 * falloff * falloff).toInt()
                    if (alpha <= 6) continue
                    dotPaint.color = (alpha shl 24) or 0x5DE8F4
                    c.drawCircle(cx + dx, cy + dy, dotR, dotPaint)
                }
            }

            // Feather-thin inner cyan rim so the medallion separates cleanly from #1A1B1E without looking boxy.
            val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = (safeSize * 0.013f).coerceAtLeast(1.4f)
                color = 0x4251F5D2
            }
            c.drawCircle(cx, cy, radius * 0.91f, rimPaint)

            if (NavigationSymbols.isTurnKey(safeKey)) {
                drawBoldTurnGlyph(c, safeKey, safeSize.toFloat())
            } else {
                NavigationSymbols.drawGlowingHeroIcon(c, safeKey, cx, cy, safeSize * 0.82f)
            }
            bmp
        }
    }

    /** Enlarged, clutter-free glowing cyan turn arrow (no bottom blue dot) sized for 48dp medallions. */
    private fun drawBoldTurnGlyph(c: Canvas, key: String, size: Float) {
        val save = c.save()
        c.scale(size / 100f, size / 100f)
        if (key == "left" || key == "slight_left") c.scale(-1f, 1f, 50f, 50f)

        val originX = when (key) {
            "straight", "roundabout" -> 50f
            "uturn" -> 67f
            else -> 32f
        }
        val route = Path().apply { moveTo(originX, 78f) }
        val tip = Path()
        fun arrow(x: Float, y: Float, degrees: Float) {
            tip.moveTo(0f, -15.5f)
            tip.lineTo(15.5f, 8.5f)
            tip.lineTo(0f, 4.5f)
            tip.lineTo(-15.5f, 8.5f)
            tip.close()
            tip.transform(Matrix().apply { setRotate(degrees); postTranslate(x, y) })
        }
        when (key) {
            "uturn" -> {
                route.lineTo(67f, 44f)
                route.cubicTo(67f, 16f, 33f, 16f, 33f, 44f)
                route.lineTo(33f, 60f)
                arrow(33f, 67f, 180f)
            }
            "straight" -> {
                route.lineTo(50f, 30f)
                arrow(50f, 22f, 0f)
            }
            "roundabout" -> {
                route.lineTo(50f, 58f)
                route.arcTo(RectF(31f, 19f, 69f, 57f), 90f, -280f)
                arrow(31f, 42f, 164f)
            }
            "slight_left", "slight_right" -> {
                route.lineTo(32f, 64f)
                route.quadTo(32f, 52f, 42f, 44f)
                route.lineTo(65f, 28f)
                arrow(71f, 24f, 56f)
            }
            else -> {
                route.lineTo(32f, 52f)
                route.quadTo(32f, 29f, 54f, 29f)
                route.lineTo(68f, 29f)
                arrow(75f, 29f, 90f)
            }
        }
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        for (w in intArrayOf(22, 16)) {
            p.strokeWidth = w.toFloat()
            p.color = if (w == 22) 0x1E28DCFF else 0x4442F0FF
            c.drawPath(route, p)
        }
        p.strokeWidth = 10.8f
        p.shader = LinearGradient(50f, 78f, 50f, 22f, 0xFF2FA8FF.toInt(), 0xFF5DF7D6.toInt(), Shader.TileMode.CLAMP)
        c.drawPath(route, p)
        p.shader = null
        p.style = Paint.Style.FILL
        p.color = 0xFF60FADD.toInt()
        c.drawPath(tip, p)
        c.restoreToCount(save)
    }

    /**
     * Sleek `2:1` landscape (`40dp × 20dp`) glowing vehicle/transit/walker capsule pill for Android 16
     * `ProgressStyle.setProgressTrackerIcon(...)`. Differentiates the tracker from turn-arrow icons
     * so `smallIcon`, `largeIcon`, and `trackerIcon` never repeat the same arrow 3×.
     */
    @JvmStatic
    @JvmOverloads
    fun landscapeTrackerIcon(
        mode: NavMode,
        symbolKey: String,
        widthPx: Int = 120,
        heightPx: Int = 60
    ): Bitmap {
        val w = widthPx.coerceIn(60, 240)
        val h = heightPx.coerceIn(30, 120)
        val glyphKey = when {
            symbolKey in setOf("metro", "bus", "walk", "bike", "ebike", "taxi", "cruise", "arrive", "wait") -> symbolKey
            mode == NavMode.METRO -> "metro"
            mode == NavMode.BUS -> "bus"
            mode == NavMode.WALKING -> "walk"
            mode == NavMode.CYCLING -> "bike"
            mode == NavMode.EBIKE -> "ebike"
            mode == NavMode.TAXI -> "taxi"
            mode == NavMode.CRUISE -> "cruise"
            else -> "drive"
        }
        return getOrRender("tracker_capsule", glyphKey, w, h, "v1") {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val padX = w * 0.05f
            val padY = h * 0.08f
            val rect = RectF(padX, padY, w - padX, h - padY)
            val radius = rect.height() * 0.5f

            // Subtle outer glow
            val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = 0x2E51F5D2
            }
            c.drawRoundRect(RectF(padX * 0.4f, padY * 0.3f, w - padX * 0.4f, h - padY * 0.3f), h * 0.5f, h * 0.5f, glow)

            // Dark-teal capsule body
            val body = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
                style = Paint.Style.FILL
                shader = LinearGradient(
                    0f, padY, w.toFloat(), h - padY,
                    0xFF0E3440.toInt(), 0xFF09222C.toInt(), Shader.TileMode.CLAMP
                )
            }
            c.drawRoundRect(rect, radius, radius, body)

            // Crisp #51F5D2 capsule border
            val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = (h * 0.06f).coerceAtLeast(2.2f)
                color = NavigationSymbols.COLOR_MINT_METRIC
            }
            c.drawRoundRect(rect, radius, radius, rim)

            // Centered crisp vehicle / transit / walker glyph
            NavigationSymbols.draw(c, glyphKey, w * 0.5f, h * 0.5f, h * 0.62f, NavigationSymbols.COLOR_MINT_HERO)
            bmp
        }
    }

    /**
     * Crisp glowing `#51F5D2` progress-bar tracker icon for Android 16 `ProgressStyle`.
     */
    @JvmStatic
    @JvmOverloads
    fun trackerIcon(symbolKey: String, sizePx: Int = 64): Bitmap {
        val safeKey = symbolKey.ifBlank { "nav" }
        val safeSize = sizePx.coerceIn(32, 128)
        return getOrRender("tracker", safeKey, safeSize, safeSize, "v1") {
            val bmp = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val cx = safeSize * 0.5f
            val cy = safeSize * 0.5f
            val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = 0x3651F5D2
            }
            c.drawCircle(cx, cy, safeSize * 0.46f, bg)
            bg.color = 0xFF0A2431.toInt()
            c.drawCircle(cx, cy, safeSize * 0.37f, bg)
            val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = (safeSize * 0.055f).coerceAtLeast(2f)
                color = NavigationSymbols.COLOR_MINT_METRIC
            }
            c.drawCircle(cx, cy, safeSize * 0.37f, rim)
            NavigationSymbols.draw(c, safeKey, cx, cy, safeSize * 0.52f, NavigationSymbols.COLOR_MINT_HERO)
            bmp
        }
    }

    /**
     * Sleek glowing cyan-teal origin dot for Android 16 `ProgressStyle.setProgressStartIcon(...)`.
     */
    @JvmStatic
    @JvmOverloads
    fun startDotIcon(sizePx: Int = 44): Bitmap {
        val safeSize = sizePx.coerceIn(24, 96)
        return getOrRender("start_dot", "origin", safeSize, safeSize, "v1") {
            val bmp = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val cx = safeSize * 0.5f
            val cy = safeSize * 0.5f
            val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                shader = RadialGradient(
                    cx, cy, safeSize * 0.46f,
                    intArrayOf(0x6651F5D2, 0x2451F5D2, 0x0051F5D2),
                    floatArrayOf(0f, 0.58f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            c.drawCircle(cx, cy, safeSize * 0.46f, halo)
            val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = NavigationSymbols.COLOR_MINT_METRIC
            }
            c.drawCircle(cx, cy, safeSize * 0.25f, core)
            val center = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = 0xFFE6FFFA.toInt()
            }
            c.drawCircle(cx, cy, safeSize * 0.11f, center)
            bmp
        }
    }

    /**
     * Crisp destination pin icon for Android 16 `ProgressStyle.setProgressEndIcon(...)`.
     */
    @JvmStatic
    @JvmOverloads
    fun endPinIcon(sizePx: Int = 56): Bitmap {
        val safeSize = sizePx.coerceIn(28, 128)
        return getOrRender("end_pin", "arrive", safeSize, safeSize, "v1") {
            val bmp = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val cx = safeSize * 0.5f
            val cy = safeSize * 0.5f
            val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = 0xFF1A313E.toInt()
            }
            c.drawCircle(cx, cy, safeSize * 0.40f, disc)
            NavigationSymbols.draw(c, "arrive", cx, cy, safeSize * 0.58f, NavigationSymbols.COLOR_MINT_ACTIVE)
            bmp
        }
    }

    /** Cached crisp amber status dot matching HTML `.dot { width:7px; height:7px; background:#ffbe60 }`. */
    @JvmStatic
    @JvmOverloads
    fun amberDot(sizePx: Int = 24): Bitmap {
        val safeSize = sizePx.coerceIn(12, 48)
        return getOrRender("dot", "amber", safeSize, safeSize, "solid") {
            val bmp = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = COLOR_AMBER_DOT
            }
            c.drawCircle(safeSize * 0.5f, safeSize * 0.5f, safeSize * 0.44f, p)
            bmp
        }
    }

    /**
     * Smooth 100%-opaque elliptical dark radial-gradient card background bitmap matching
     * `radial-gradient(ellipse at 94% 34%, #063245 0%, #071927 38%, #060e19 74%)`.
     *
     * <p>Pass {@code cornerRadiusPx = 0f} for full-bleed native SystemUI containers (HyperOS
     * SuperIsland / notification rows) that already clip rounded corners and draw their own rim,
     * eliminating blurry double borders.
     */
    @JvmStatic
    @JvmOverloads
    fun cardBackground(
        widthPx: Int = 200,
        heightPx: Int = 100,
        cornerRadiusPx: Float = 0f
    ): Bitmap {
        val w = widthPx.coerceIn(64, 400)
        val h = heightPx.coerceIn(20, 220)
        val rKey = (cornerRadiusPx.coerceAtLeast(0f) * 10f).toInt().toString()
        return getOrRender("card_bg", "dark_radial_v3", w, h, rKey) {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            drawCardBackground(c, w.toFloat(), h.toFloat(), cornerRadiusPx)
            bmp
        }
    }

    /** Resolution-independent dark radial-gradient [Drawable] for native View containers. */
    @JvmStatic
    @JvmOverloads
    fun cardBackgroundDrawable(cornerRadiusPx: Float = 28f): Drawable = object : Drawable() {
        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val save = canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            drawCardBackground(canvas, b.width().toFloat(), b.height().toFloat(), cornerRadiusPx)
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun drawCardBackground(canvas: Canvas, w: Float, h: Float, cornerRadiusPx: Float) {
        val rect = RectF(0f, 0f, w, h)
        val r = cornerRadiusPx.coerceIn(0f, minOf(w, h) * 0.5f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)

        // Exact HTML elliptical radial gradient anchored at (94%, 34%):
        // #063245 (0%) -> #071927 (38%) -> #060E19 (74%..100%), 100% opaque.
        val cx = w * 0.94f
        val cy = h * 0.34f
        val shader = RadialGradient(
            cx,
            cy,
            (w * 0.76f).coerceAtLeast(1f),
            intArrayOf(BG_GLOW, BG_MID, BG_EDGE, BG_EDGE),
            floatArrayOf(0f, 0.38f, 0.74f, 1f),
            Shader.TileMode.CLAMP
        )
        shader.setLocalMatrix(Matrix().apply { setScale(1.0f, 0.72f, cx, cy) })

        paint.style = Paint.Style.FILL
        paint.shader = shader
        if (r <= 0.5f) {
            // 100% opaque full-bleed fill for SystemUI containers that own outer corner clipping & rim.
            canvas.drawColor(BG_EDGE)
            canvas.drawRect(rect, paint)
            return
        }
        canvas.drawRoundRect(rect, r, r, paint)

        // Subtle inset border highlight (#ACCDD02E) only when rendering standalone rounded card.
        paint.shader = LinearGradient(
            0f, 0f, 0f, h * 0.45f,
            BG_TOP_INSET, 0x08ACCDD0, Shader.TileMode.CLAMP
        )
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        canvas.drawRoundRect(RectF(0.5f, 0.5f, w - 0.5f, h - 0.5f), r, r, paint)
    }

    private fun renderTurnTile(key: String, size: Int): Bitmap {
        val image = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(image)
        c.scale(size / 100f, size / 100f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            shader = RadialGradient(70f, 32f, 88f, 0xFF0A4257.toInt(), 0xFF041323.toInt(), Shader.TileMode.CLAMP)
        }
        c.drawRoundRect(RectF(0f, 0f, 100f, 100f), 24f, 24f, p)
        p.shader = null
        p.color = 0x354BC4E1
        for (x in 14..86 step 9) for (y in 14..86 step 9) c.drawCircle(x.toFloat(), y.toFloat(), 0.85f, p)

        if (key == "left" || key == "slight_left") c.scale(-1f, 1f, 50f, 50f)
        val origin = when (key) {
            "straight", "roundabout" -> 50f
            "uturn" -> 71f
            else -> 28f
        }
        val route = Path().apply { moveTo(origin, 74f) }
        val tip = Path()
        fun arrow(x: Float, y: Float, degrees: Float) {
            tip.moveTo(0f, -14f)
            tip.lineTo(14f, 8f)
            tip.lineTo(0f, 5f)
            tip.lineTo(-14f, 8f)
            tip.close()
            tip.transform(android.graphics.Matrix().apply { setRotate(degrees); postTranslate(x, y) })
        }
        when (key) {
            "uturn" -> {
                route.lineTo(71f, 43f)
                route.cubicTo(71f, 13f, 29f, 13f, 29f, 43f)
                route.lineTo(29f, 56f)
                arrow(29f, 61f, 180f)
            }
            "straight" -> {
                route.lineTo(50f, 32f)
                arrow(50f, 26f, 0f)
            }
            "roundabout" -> {
                route.lineTo(50f, 55f)
                // No exit number was supplied. Show the circular flow only.
                route.arcTo(RectF(31f, 17f, 69f, 55f), 90f, -282f)
                arrow(32f, 41f, 164f)
            }
            "slight_left", "slight_right" -> {
                route.lineTo(28f, 62f)
                route.quadTo(28f, 52f, 37f, 45f)
                route.lineTo(65f, 28f)
                arrow(70f, 25f, 58f)
            }
            else -> {
                route.lineTo(28f, 50f)
                route.quadTo(28f, 27f, 50f, 27f)
                route.lineTo(68f, 27f)
                arrow(73f, 27f, 90f)
            }
        }
        p.style = Paint.Style.STROKE
        for (w in intArrayOf(23, 17, 13)) {
            p.strokeWidth = w.toFloat()
            p.color = when (w) {
                23 -> 0x1020CBFF
                17 -> 0x2626EEFF
                else -> 0x5040DDFF
            }
            c.drawPath(route, p)
        }
        p.strokeWidth = 9.6f
        p.shader = LinearGradient(50f, 74f, 50f, 24f, 0xFF2A97FF.toInt(), 0xFF50FFDC.toInt(), Shader.TileMode.CLAMP)
        c.drawPath(route, p)
        p.shader = null
        p.style = Paint.Style.FILL
        p.color = 0xFF55FFDA.toInt()
        c.drawPath(tip, p)
        p.color = 0x394CCCFF
        c.drawCircle(origin, 74f, 19f, p)
        p.color = 0xFFCBF3FF.toInt()
        c.drawCircle(origin, 74f, 14.5f, p)
        p.color = 0xFF1179E3.toInt()
        c.drawCircle(origin, 74f, 12.2f, p)
        p.color = Color.WHITE
        c.drawPath(Path().apply {
            moveTo(origin, 65f)
            lineTo(origin + 7f, 80f)
            lineTo(origin, 77f)
            lineTo(origin - 7f, 80f)
            close()
        }, p)
        return image
    }
}
