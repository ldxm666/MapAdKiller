package org.navkit.core

import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader

/**
 * Pure Canvas vector symbols shared by native island RemoteViews bitmaps,
 * SuperIsland icons, and Android 16 ProgressStyle trackers.
 *
 * <p>Zero View/Window/overlay dependencies; thread-safe via [ThreadLocal] pen pooling.
 */
object NavigationSymbols {

    enum class StageBadgeState {
        DONE,
        CURRENT,
        PENDING
    }

    const val COLOR_MINT_HERO = 0xFF5DF7D6.toInt()
    const val COLOR_MINT_METRIC = 0xFF51F5D2.toInt()
    const val COLOR_MINT_ACTIVE = 0xFF60FADD.toInt()
    const val COLOR_GLOW_HERO = 0x5640DBFF
    const val COLOR_DOT_MATRIX = 0x485DE8F4

    const val COLOR_RAIL_DONE_BG = 0xFF163B3E.toInt()
    const val COLOR_RAIL_DONE_FG = 0xFF81B8B0.toInt()
    const val COLOR_RAIL_DONE_LINE = 0xFF398B83.toInt()
    const val COLOR_RAIL_CURRENT_BG = 0xFF60FADD.toInt()
    const val COLOR_RAIL_CURRENT_FG = 0xFF002E34.toInt()
    const val COLOR_RAIL_CURRENT_HALO = 0x2454F5D8
    const val COLOR_RAIL_PENDING_BG = 0xFF1C303F.toInt()
    const val COLOR_RAIL_PENDING_FG = 0xFFADC0CE.toInt()
    const val COLOR_RAIL_PENDING_LINE = 0xFF354957.toInt()

    private val TRANSIT_MODES = setOf(NavMode.METRO, NavMode.BUS)

    // A notification can be rendered by different workers. Keep only drawing tools, never a
    // canvas, bitmap, context or trip, and reuse the same path for all stops in a row.
    private val pens = object : ThreadLocal<Pen>() {
        override fun initialValue() = Pen()
    }

    @JvmStatic
    fun draw(canvas: Canvas, key: String, cx: Float, cy: Float, size: Float, color: Int) {
        if (!size.isFinite() || size <= 0f || (color ushr 24) == 0) return
        val turn = isTurnKey(key)
        val scale = size / (if (turn) 64f else 32f)
        val pen = pens.get()!!
        pen.prepare(color)
        val save = canvas.save()
        try {
            canvas.translate(cx - size / 2f, cy - size / 2f)
            canvas.scale(scale, scale)
            if (turn) pen.turn(canvas, key) else pen.mode(canvas, key)
        } finally {
            canvas.restoreToCount(save)
        }
    }

    /**
     * Draw the hero navigation icon with radial cyan glow (`#40DBFF56`) and radial-faded
     * dot-matrix halo (`#5DE8F435`), matching the target dark-island visual hierarchy.
     */
    @JvmStatic
    @JvmOverloads
    fun drawGlowingHeroIcon(
        canvas: Canvas,
        key: String,
        cx: Float,
        cy: Float,
        size: Float,
        accentColor: Int = COLOR_MINT_HERO
    ) {
        if (!size.isFinite() || size <= 0f) return
        val fx = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        // 1. Clean radial-masked dot-matrix grid ONLY (NO muddy solid/circular fog disc behind icon,
        //    matching HTML `.symbol:before`: 9px grid fading cleanly from 20% to 78% radius).
        val step = size / 8.5f
        val maxR = size * 0.49f
        val innerR = size * 0.14f
        val dotR = (size * 0.0155f).coerceAtLeast(1.0f)
        val baseRgb = COLOR_DOT_MATRIX and 0x00FFFFFF
        val peakAlpha = (COLOR_DOT_MATRIX ushr 24) and 0xFF
        for (i in -4..4) {
            for (j in -4..4) {
                val dx = i * step
                val dy = j * step
                val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
                if (dist > maxR) continue
                val norm = ((dist - innerR) / (maxR - innerR)).coerceIn(0f, 1f)
                val falloff = (1f - norm) * (1f - norm)
                val alpha = (peakAlpha * falloff).toInt().coerceIn(0, 255)
                if (alpha <= 5) continue
                fx.color = (alpha shl 24) or baseRgb
                canvas.drawCircle(cx + dx, cy + dy, dotR, fx)
            }
        }

        // 2. Tight stroke-hugging cyan glow (drop-shadow(0 0 9px #40dbff56)) + crisp foreground symbol
        val iconSize = size * 0.84f
        drawSoftGlowPass(canvas, key, cx, cy, iconSize, COLOR_GLOW_HERO, (size * 0.045f).coerceAtLeast(1.8f))
        draw(canvas, key, cx, cy, iconSize, accentColor)
    }

    private fun drawSoftGlowPass(
        canvas: Canvas,
        key: String,
        cx: Float,
        cy: Float,
        size: Float,
        glowColor: Int,
        blurRadius: Float
    ) {
        val turn = isTurnKey(key)
        val scale = size / (if (turn) 64f else 32f)
        val pen = pens.get()!!
        val scaledBlur = (blurRadius / scale).coerceAtLeast(0.8f)
        pen.prepareGlow(glowColor, scaledBlur)
        val save = canvas.save()
        try {
            canvas.translate(cx - size / 2f, cy - size / 2f)
            canvas.scale(scale, scale)
            if (turn) pen.turnGlow(canvas, key) else pen.mode(canvas, key)
        } finally {
            pen.clearMaskFilter()
            canvas.restoreToCount(save)
        }
    }

    /**
     * Draw a circular stage rail badge matching the target design:
     * - DONE: `#163B3E` circle + `#81B8B0` glyph
     * - CURRENT: `#54F5D824` outer halo + `#60FADD` circle + `#002E34` glyph
     * - PENDING: `#1C303F` circle + `#ADC0CE` glyph
     */
    @JvmStatic
    fun drawStageBadge(
        canvas: Canvas,
        key: String,
        cx: Float,
        cy: Float,
        radius: Float,
        state: StageBadgeState
    ) {
        if (!radius.isFinite() || radius <= 0f) return
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        if (state == StageBadgeState.CURRENT) {
            // Crisp flat outer halo ring (~3dp scaled, matching HTML box-shadow: 0 0 0 3px #54f5d824)
            bg.color = COLOR_RAIL_CURRENT_HALO
            canvas.drawCircle(cx, cy, radius * 1.22f, bg)
        }
        bg.color = when (state) {
            StageBadgeState.DONE -> COLOR_RAIL_DONE_BG
            StageBadgeState.CURRENT -> COLOR_RAIL_CURRENT_BG
            StageBadgeState.PENDING -> COLOR_RAIL_PENDING_BG
        }
        canvas.drawCircle(cx, cy, radius, bg)
        val glyphColor = when (state) {
            StageBadgeState.DONE -> COLOR_RAIL_DONE_FG
            StageBadgeState.CURRENT -> COLOR_RAIL_CURRENT_FG
            StageBadgeState.PENDING -> COLOR_RAIL_PENDING_FG
        }
        draw(canvas, key, cx, cy, radius * 1.26f, glyphColor)
    }

    /** Resolve stage symbol key for a [NavigationLeg] in a multi-modal rail. */
    @JvmStatic
    @JvmOverloads
    fun symbolKeyForLeg(
        leg: NavigationLeg,
        prevMode: NavMode? = null,
        nextMode: NavMode? = null
    ): String = when (leg.mode) {
        NavMode.WALKING -> "walk"
        NavMode.CYCLING -> "bike"
        NavMode.EBIKE -> "ebike"
        NavMode.METRO -> "metro"
        NavMode.BUS -> "bus"
        NavMode.TAXI -> "taxi"
        NavMode.DRIVING -> "drive"
        NavMode.CRUISE -> "cruise"
        NavMode.MIXED -> "transfer"
        NavMode.SHARE -> "share"
        NavMode.UNKNOWN -> if (prevMode in TRANSIT_MODES && nextMode in TRANSIT_MODES) "transfer" else "nav"
    }

    /** Resolve concise display label for a [NavigationLeg] on a timeline rail. */
    @JvmStatic
    @JvmOverloads
    fun labelForLeg(
        leg: NavigationLeg,
        prevMode: NavMode? = null,
        nextMode: NavMode? = null
    ): String = when (leg.mode) {
        NavMode.METRO, NavMode.BUS -> {
            val cleaned = leg.label.trim().removePrefix("地铁").trim()
            if (cleaned.isNotEmpty()) cleaned else leg.mode.label
        }
        NavMode.WALKING -> {
            if ("换乘" in leg.label || (prevMode in TRANSIT_MODES && nextMode in TRANSIT_MODES)) {
                "换乘"
            } else {
                leg.mode.label
            }
        }
        else -> leg.mode.label
    }

    /** Compute visible slice of [legs] centered around [currentLeg] up to [maxCount] stages. */
    @JvmStatic
    fun visibleLegWindow(legs: List<NavigationLeg>, currentLeg: Int, maxCount: Int): IntRange {
        if (legs.isEmpty() || maxCount <= 0) return IntRange.EMPTY
        if (legs.size <= maxCount) return legs.indices
        val anchor = if (currentLeg in legs.indices) currentLeg else 0
        val offset = maxCount / 2
        val start = (anchor - offset).coerceIn(0, legs.size - maxCount)
        return start until (start + maxCount)
    }

    @JvmStatic
    fun isTurnKey(key: String): Boolean = when (key) {
        "left", "right", "slight_left", "slight_right", "straight", "uturn", "roundabout" -> true
        else -> false
    }

    private class Pen {
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()

        fun prepare(color: Int) {
            stroke.maskFilter = null
            fill.maskFilter = null
            stroke.color = color
            stroke.strokeWidth = 2.25f
            stroke.style = Paint.Style.STROKE
            fill.color = color
        }

        fun prepareGlow(color: Int, blurRadius: Float) {
            val filter = BlurMaskFilter(blurRadius, BlurMaskFilter.Blur.NORMAL)
            stroke.maskFilter = filter
            fill.maskFilter = filter
            stroke.color = color
            stroke.strokeWidth = 2.6f
            stroke.style = Paint.Style.STROKE
            fill.color = color
        }

        fun clearMaskFilter() {
            stroke.maskFilter = null
            fill.maskFilter = null
        }

        private inline fun trace(c: Canvas, ink: Paint = stroke, shape: Path.() -> Unit) {
            path.rewind()
            path.shape()
            c.drawPath(path, ink)
        }

        // The 32-unit view box and 2.25-unit round stroke match the target SVG symbols.
        fun mode(c: Canvas, key: String) {
            when (key) {
                "walk" -> {
                    c.drawCircle(19f, 5f, 2.7f, fill)
                    trace(c) {
                        moveTo(7f, 17f)
                        lineTo(9f, 12f)
                        lineTo(16f, 9f)
                        lineTo(21f, 16f)
                        lineTo(26f, 17f)
                        moveTo(16f, 10f)
                        lineTo(13f, 19f)
                        lineTo(19f, 23f)
                        lineTo(21f, 29f)
                        moveTo(13f, 19f)
                        lineTo(11f, 24f)
                        lineTo(6f, 28f)
                    }
                }
                "metro", "train" -> {
                    c.drawRoundRect(6f, 3f, 26f, 24f, 5f, 5f, stroke)
                    trace(c) {
                        moveTo(7f, 15f); lineTo(25f, 15f)
                        moveTo(16f, 9f); lineTo(16f, 15f)
                        moveTo(7f, 9f); lineTo(25f, 9f)
                        moveTo(11f, 24f); lineTo(7f, 29f)
                        moveTo(21f, 24f); lineTo(25f, 29f)
                        moveTo(11f, 28f); lineTo(21f, 28f)
                    }
                    c.drawCircle(11f, 19.5f, 1.4f, fill)
                    c.drawCircle(21f, 19.5f, 1.4f, fill)
                }
                "bus", "transit" -> {
                    c.drawRoundRect(5f, 4f, 27f, 26f, 4f, 4f, stroke)
                    trace(c) {
                        moveTo(6f, 10f); lineTo(26f, 10f)
                        moveTo(6f, 18f); lineTo(26f, 18f)
                        moveTo(9f, 26f); lineTo(9f, 29f)
                        moveTo(23f, 26f); lineTo(23f, 29f)
                        moveTo(2f, 11f); lineTo(2f, 16f)
                        moveTo(30f, 11f); lineTo(30f, 16f)
                        moveTo(10f, 22f); lineTo(12f, 22f)
                        moveTo(20f, 22f); lineTo(22f, 22f)
                    }
                }
                "wait" -> {
                    c.drawCircle(16f, 16f, 12f, stroke)
                    trace(c) { moveTo(16f, 9f); lineTo(16f, 17f); lineTo(21f, 20f) }
                }
                "exit" -> trace(c) {
                    moveTo(13f, 4f); lineTo(4f, 4f); lineTo(4f, 28f); lineTo(13f, 28f)
                    moveTo(10f, 16f); lineTo(28f, 16f)
                    moveTo(21.5f, 9.5f); lineTo(28f, 16f); lineTo(21.5f, 22.5f)
                }
                "pin" -> {
                    trace(c) {
                        moveTo(16f, 29f)
                        cubicTo(16f, 29f, 6f, 19.5f, 6f, 12.5f)
                        arcTo(6f, 2.5f, 26f, 22.5f, 180f, 180f, false)
                        cubicTo(26f, 19.5f, 16f, 29f, 16f, 29f)
                        close()
                    }
                    c.drawCircle(16f, 12.5f, 3.6f, stroke)
                }
                "arrive" -> trace(c) {
                    moveTo(16f, 29f)
                    cubicTo(16f, 29f, 6f, 19f, 6f, 12f)
                    arcTo(6f, 2f, 26f, 22f, 180f, 180f, false)
                    cubicTo(26f, 19f, 16f, 29f, 16f, 29f)
                    close()
                    moveTo(12f, 12f); lineTo(15f, 15f); lineTo(20f, 9f)
                }
                "transfer", "mixed" -> trace(c) {
                    moveTo(4f, 10f); lineTo(27f, 10f)
                    moveTo(21f, 4f); lineTo(27f, 10f); lineTo(21f, 16f)
                    moveTo(28f, 22f); lineTo(5f, 22f)
                    moveTo(11f, 16f); lineTo(5f, 22f); lineTo(11f, 28f)
                }
                "bike" -> {
                    c.drawCircle(7f, 22f, 5.25f, stroke)
                    c.drawCircle(25f, 22f, 5.25f, stroke)
                    c.drawCircle(19f, 5f, 2.65f, fill)
                    trace(c) {
                        moveTo(23f, 13f); lineTo(19f, 13f)
                        lineTo(14.5f, 9f); lineTo(10f, 14f)
                        lineTo(16f, 18f); lineTo(16f, 24f)
                    }
                }
                "ebike" -> {
                    c.drawCircle(7f, 24f, 4.5f, stroke)
                    c.drawCircle(25f, 24f, 4.5f, stroke)
                    trace(c) {
                        moveTo(4f, 15f); lineTo(10f, 15f)
                        moveTo(8f, 15f); lineTo(13f, 22f); lineTo(16f, 22f)
                        quadTo(21f, 21f, 22f, 13f)
                        moveTo(19f, 6f); lineTo(22f, 6f); lineTo(25f, 24f)
                        moveTo(13f, 3f); lineTo(8f, 9f)
                        lineTo(15f, 9f); lineTo(12f, 13f)
                    }
                }
                "drive", "taxi" -> car(c, key == "taxi")
                "cruise" -> {
                    c.drawArc(3f, 5f, 29f, 31f, 145f, 250f, false, stroke)
                    trace(c) {
                        moveTo(4f, 18f); lineTo(6f, 18f)
                        moveTo(7.5f, 9.5f); lineTo(9f, 11f)
                        moveTo(16f, 6f); lineTo(16f, 8f)
                        moveTo(26f, 18f); lineTo(28f, 18f)
                        moveTo(16f, 19f); lineTo(23.5f, 10f)
                        moveTo(11f, 26f); lineTo(21f, 26f)
                    }
                    c.drawCircle(16f, 19f, 2.35f, fill)
                }
                "share" -> {
                    c.drawCircle(7f, 16f, 4.25f, stroke)
                    c.drawCircle(24f, 7f, 4.25f, stroke)
                    c.drawCircle(24f, 25f, 4.25f, stroke)
                    trace(c) {
                        moveTo(10.75f, 14f); lineTo(20.25f, 9f)
                        moveTo(10.75f, 18f); lineTo(20.25f, 23f)
                    }
                }
                "light_red", "light_green", "light_yellow" -> signal(c, key)
                else -> trace(c) { // nav
                    moveTo(16f, 3f)
                    lineTo(27f, 28f)
                    lineTo(16f, 23f)
                    lineTo(5f, 28f)
                    close()
                }
            }
        }

        private fun car(c: Canvas, taxi: Boolean) {
            val roof = if (taxi) 8f else 6f
            if (taxi) c.drawRoundRect(12f, 3f, 20f, roof, 1.5f, 1.5f, stroke)
            c.drawRoundRect(4f, 15f, 28f, 25f, 3.5f, 3.5f, stroke)
            trace(c) {
                moveTo(6f, 15f)
                lineTo(8f, roof + 2f)
                quadTo(8.75f, roof, 11f, roof)
                lineTo(21f, roof)
                quadTo(23.25f, roof, 24f, roof + 2f)
                lineTo(26f, 15f)
                moveTo(3f, 13f); lineTo(6f, 14f)
                moveTo(29f, 13f); lineTo(26f, 14f)
                moveTo(8f, 19.5f); lineTo(11f, 20f)
                moveTo(24f, 19.5f); lineTo(21f, 20f)
                moveTo(7f, 25f); lineTo(7f, 28f)
                moveTo(25f, 25f); lineTo(25f, 28f)
            }
        }

        private fun signal(c: Canvas, key: String) {
            c.drawRoundRect(9f, 2f, 23f, 30f, 6f, 6f, stroke)
            val active = when (key) {
                "light_red" -> 8
                "light_yellow" -> 16
                else -> 24
            }
            fill.alpha = stroke.alpha * 3 / 10
            for (y in 8..24 step 8) if (y != active) c.drawCircle(16f, y.toFloat(), 2.35f, fill)
            fill.color = when (active) {
                8 -> 0xFFFF676F.toInt()
                16 -> 0xFFFFCA52.toInt()
                else -> 0xFF48F3AF.toInt()
            }
            fill.alpha = stroke.alpha
            c.drawCircle(16f, active.toFloat(), 3.35f, fill)
        }

        // Blurred glow silhouette for turns (without muddying the blue origin badge)
        fun turnGlow(c: Canvas, key: String) {
            if (key == "left" || key == "slight_left") c.scale(-1f, 1f, 32f, 32f)
            val origin = when (key) {
                "straight", "roundabout" -> 32f
                "uturn" -> 47f
                else -> 16f
            }
            stroke.strokeWidth = 8.5f
            traceTurnShaft(c, key, origin)
            when (key) {
                "straight" -> arrow(c, 32f, 4f, -90f)
                "uturn" -> arrow(c, 17f, 47f, 90f)
                "roundabout" -> arrow(c, 16f, 32f, 84f)
                "slight_left", "slight_right" -> arrow(c, 47f, 5f, -45f)
                else -> arrow(c, 57f, 14f, 0f)
            }
        }

        private fun traceTurnShaft(c: Canvas, key: String, origin: Float) {
            trace(c) {
                moveTo(origin, 51f)
                when (key) {
                    "straight" -> lineTo(32f, 10f)
                    "uturn" -> {
                        lineTo(47f, 22f)
                        arcTo(17f, 7f, 47f, 37f, 0f, -180f, false)
                        lineTo(17f, 41f)
                    }
                    "roundabout" -> {
                        lineTo(32f, 38f)
                        arcTo(15f, 4f, 49f, 38f, 90f, -276f, false)
                    }
                    "slight_left", "slight_right" -> {
                        lineTo(16f, 42f)
                        quadTo(16f, 36f, 23f, 29f)
                        lineTo(41f, 11f)
                    }
                    else -> {
                        lineTo(16f, 29f)
                        quadTo(16f, 14f, 31f, 14f)
                        lineTo(51f, 14f)
                    }
                }
            }
        }

        // Turns occupy a 64-unit transparent view box. The card owns the glow and backdrop.
        fun turn(c: Canvas, key: String) {
            if (key == "left" || key == "slight_left") c.scale(-1f, 1f, 32f, 32f)
            val origin = when (key) {
                "straight", "roundabout" -> 32f
                "uturn" -> 47f
                else -> 16f
            }
            stroke.strokeWidth = 7f
            traceTurnShaft(c, key, origin)
            when (key) {
                "straight" -> arrow(c, 32f, 4f, -90f)
                "uturn" -> arrow(c, 17f, 47f, 90f)
                "roundabout" -> arrow(c, 16f, 32f, 84f)
                "slight_left", "slight_right" -> arrow(c, 47f, 5f, -45f)
                else -> arrow(c, 57f, 14f, 0f)
            }
            val alpha = stroke.alpha
            fill.color = 0xFF167EDF.toInt()
            fill.alpha = alpha
            c.drawCircle(origin, 51f, 10.5f, fill)
            stroke.style = Paint.Style.STROKE
            stroke.strokeWidth = 1.8f
            stroke.color = 0xFFB7E8FF.toInt()
            stroke.alpha = alpha
            c.drawCircle(origin, 51f, 10.5f, stroke)
            fill.color = Color.WHITE
            fill.alpha = alpha
            trace(c, fill) {
                moveTo(origin, 44f); lineTo(origin + 6f, 56f)
                lineTo(origin, 53f); lineTo(origin - 6f, 56f)
                close()
            }
        }

        private fun arrow(c: Canvas, x: Float, y: Float, angle: Float) {
            val save = c.save()
            c.translate(x, y)
            c.rotate(angle)
            stroke.style = Paint.Style.FILL_AND_STROKE
            stroke.strokeWidth = 2f
            trace(c) {
                moveTo(-15f, -10f)
                lineTo(0f, 0f)
                lineTo(-15f, 10f)
                close()
            }
            c.restoreToCount(save)
        }
    }
}
