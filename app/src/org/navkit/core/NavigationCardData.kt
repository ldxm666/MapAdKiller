package org.navkit.core

import android.os.Bundle
import org.navkit.core.NavigationNotificationParser.NavigationState

/** Visual density tiers matching native island expanded, constrained/AOD, and collapsed slots. */
enum class CardDensity {
    EXPANDED,
    LIMITED,
    COLLAPSED
}

/**
 * Unified native navigation card model shared across HyperOS SuperIsland, ColorOS Fluid Cloud,
 * Android 16 Live Updates, and standard notification surfaces.
 *
 * <p>Zero vendor imports and zero Parcelable fields in extras serialization so SystemUI and
 * cross-process senders can read/write safely without ClassLoader issues.
 */
data class NavigationCardData @JvmOverloads constructor(
    val source: String,
    val mode: String,
    val metric: String,
    val unit: String,
    val instruction: String,
    val road: String,
    val detail: String,
    val symbol: String,
    val legs: List<NavigationLeg>,
    val currentLeg: Int,
    val chip: String,
    val stage: TransitStage = TransitStage.NONE,
    val progressPercent: Int = -1,
    val navMode: NavMode = NavMode.UNKNOWN,
    val accentColorHex: String = NavigationNotificationParser.COLOR_BLUE,
    val partialSegmentOnly: Boolean = false
) {
    /**
     * Normalized presentation model for the **「03 接力（Relay）」** island style across
     * Xiaomi Template `14-2` / `14-1`, Android 16 `BigTextStyle` / `Standard`, and ColorOS Fluid Cloud.
     */
    data class RelayPresentation(
        val lineBadgeNum: String,
        val header: String,
        val title: String,
        val subtitle: String,
        val nextText: String,
        val nextIconKey: String,
        val hasNext: Boolean,
        val androidChip: String,
        val xiaomiChip: String,
        val iconKey: String,
        val isTransit: Boolean,
        val isArrived: Boolean
    )

    /** Concise verified map name (高德 / 百度 / 腾讯). */
    val sourceShortName: String
        get() = source.removeSuffix("地图").trim().ifBlank { source.trim() }

    /** Verified map + mode label for expanded headers and accessibility. */
    val sourceLabel: String
        get() = listOf(source.trim(), mode.trim()).filter { it.isNotEmpty() }.joinToString(" · ")

    /** True when the journey has at least 2 known segments and a valid active index. */
    val hasTimelineRail: Boolean
        get() = legs.size >= 2 && currentLeg in legs.indices

    /** True for bus, metro, mixed, or multi-leg journeys. */
    val isTransitOrCombo: Boolean
        get() = stage != TransitStage.NONE ||
            navMode == NavMode.BUS ||
            navMode == NavMode.METRO ||
            navMode == NavMode.MIXED ||
            legs.size >= 2

    /** Header text displayed beside the amber status dot on expanded/limited cards. */
    @JvmOverloads
    fun headerText(compact: Boolean = false): String {
        val brand = if (compact) sourceShortName else source.trim().ifBlank { sourceShortName }
        val base = listOf(brand, mode.trim()).filter { it.isNotEmpty() }.joinToString(" · ")
        if (!hasTimelineRail) return base
        val segInfo = "第 ${currentLeg + 1} / ${legs.size} 段"
        return if (base.isEmpty()) segInfo else "$base · $segInfo"
    }

    /**
     * Concise collapsed-pill text (<= 7 chars without source prefix, e.g. 剩3站下车, 300m右转,
     * 步行350m, 101路候车) suitable for SuperIsland pills, Fluid Cloud capsules, and Live Update chips.
     */
    @JvmOverloads
    fun pillChip(includeSource: Boolean = false): String {
        val core = deriveConcisePillCore()
        if (!includeSource || sourceShortName.isEmpty()) return core
        if (core.isEmpty()) return sourceShortName
        if (core.startsWith(sourceShortName)) return core
        val withDot = "$sourceShortName·$core"
        if (withDot.length <= NavigationNotificationParser.MAX_CHIP_LENGTH) return withDot
        val direct = "$sourceShortName$core"
        if (direct.length <= NavigationNotificationParser.MAX_CHIP_LENGTH) return direct
        return core
    }

    private fun deriveConcisePillCore(): String {
        val u = compactUnit(unit)
        val rawCore = when (stage) {
            TransitStage.RIDING_TRANSIT -> when {
                instruction == "请下车" || instruction == "准备下车" -> "即将下车"
                metric.isNotEmpty() && unit == "站" -> "剩${metric}站下车"
                else -> "乘车中"
            }
            TransitStage.WAITING_ARRIVAL -> when {
                metric.isNotEmpty() && unit.isNotEmpty() -> "${metric}${unit}候车"
                else -> "候车中"
            }
            TransitStage.TRANSFER -> when {
                metric.isNotEmpty() && u.isNotEmpty() -> "换乘${metric}${u}"
                else -> "站内换乘"
            }
            TransitStage.WALK_TO_STATION -> {
                val verb = when (symbol) {
                    "bike" -> "骑行"
                    "ebike" -> "电动"
                    "taxi" -> "打车"
                    else -> "步行"
                }
                if (metric.isNotEmpty() && u.isNotEmpty()) "$verb${metric}${u}" else "${verb}进站"
            }
            TransitStage.WALK_TO_DESTINATION -> {
                if (metric.isNotEmpty() && u.isNotEmpty()) "剩${metric}${u}" else "步行终点"
            }
            TransitStage.ARRIVED -> "已到达"
            TransitStage.NONE -> when {
                symbol.startsWith("light_") && metric.isNotEmpty() -> {
                    val phase = when (symbol) {
                        "light_red" -> "红灯"
                        "light_green" -> "绿灯"
                        "light_yellow" -> "黄灯"
                        else -> ""
                    }
                    "${phase}${metric}秒"
                }
                metric.isNotEmpty() && u.isNotEmpty() -> {
                    val dir = shortActionLabel(instruction, symbol)
                    if (dir.isNotEmpty()) "${metric}${u}${dir}" else "${metric}${u}"
                }
                else -> ""
            }
        }
        val chosen = rawCore.ifBlank {
            chip.removePrefix(source).removePrefix(sourceShortName).trimStart(' ', '·')
        }.ifBlank {
            instruction.take(7)
        }.ifBlank {
            mode.take(7)
        }
        return shrinkPillToken(chosen, 7)
    }

    /**
     * Deterministic semantic signature covering all rendered fields so island surfaces can
     * deduplicate identical updates and eliminate flicker.
     */
    fun contentSignature(): String {
        val sb = StringBuilder(160)
        sb.append(source).append('|')
            .append(navMode.name).append('|')
            .append(mode).append('|')
            .append(stage.name).append('|')
            .append(metric).append('|')
            .append(unit).append('|')
            .append(instruction).append('|')
            .append(road).append('|')
            .append(detail).append('|')
            .append(chip).append('|')
            .append(symbol).append('|')
            .append(currentLeg).append('|')
            .append(progressPercent).append('|')
            .append(accentColorHex).append('|')
            .append(if (partialSegmentOnly) '1' else '0').append('|')
        for (i in legs.indices) {
            if (i > 0) sb.append(',')
            sb.append(legs[i].mode.name).append(':').append(legs[i].label)
        }
        return sb.toString()
    }

    /** Deterministic signature of only collapsed-pill fields (brand, icon, chip, accent). */
    fun pillSignature(): String = "$sourceShortName|$symbol|${pillChip(false)}|$accentColorHex"

    companion object {
        const val EXTRA_PREFIX = "nk.island.card."
        private const val SCHEMA_VERSION = 1

        private const val K_VERSION = EXTRA_PREFIX + "v"
        private const val K_SOURCE = EXTRA_PREFIX + "source"
        private const val K_MODE = EXTRA_PREFIX + "mode"
        private const val K_NAV_MODE = EXTRA_PREFIX + "nav_mode"
        private const val K_STAGE = EXTRA_PREFIX + "stage"
        private const val K_METRIC = EXTRA_PREFIX + "metric"
        private const val K_UNIT = EXTRA_PREFIX + "unit"
        private const val K_INSTRUCTION = EXTRA_PREFIX + "instruction"
        private const val K_ROAD = EXTRA_PREFIX + "road"
        private const val K_DETAIL = EXTRA_PREFIX + "detail"
        private const val K_SYMBOL = EXTRA_PREFIX + "symbol"
        private const val K_CHIP = EXTRA_PREFIX + "chip"
        private const val K_PILL_CHIP = EXTRA_PREFIX + "pill_chip"
        private const val K_PROGRESS = EXTRA_PREFIX + "progress"
        private const val K_ACCENT = EXTRA_PREFIX + "accent"
        private const val K_PARTIAL = EXTRA_PREFIX + "partial"
        private const val K_SIG = EXTRA_PREFIX + "sig"
        private const val K_LEGS = EXTRA_PREFIX + "legs"
        private const val K_CURRENT_LEG = EXTRA_PREFIX + "current_leg"
        const val K_STYLE = EXTRA_PREFIX + "style"

        private val ALL_EXTRA_KEYS = arrayOf(
            K_VERSION, K_SOURCE, K_MODE, K_NAV_MODE, K_STAGE, K_METRIC, K_UNIT,
            K_INSTRUCTION, K_ROAD, K_DETAIL, K_SYMBOL, K_CHIP, K_PILL_CHIP,
            K_PROGRESS, K_ACCENT, K_PARTIAL, K_SIG, K_LEGS, K_CURRENT_LEG, K_STYLE
        )

        private const val MAX_LEGS = 32
        private const val MAX_LABEL = 24
        private val controls = Regex("""[\p{Cc}\p{Cf}]+""")
        private val coordinates = Regex("""[+-]?\d{1,3}\.\d{3,}\s*[,，; ]\s*[+-]?\d{1,3}\.\d{3,}""")
        private val distance = Regex("""(\d{1,7}(?:\.\d{1,3})?)\s*(公里|千米|km|米|m)(?![a-z/])""", RegexOption.IGNORE_CASE)
        private val duration = Regex("""(?:约|剩余|还需)?\s*(?:(\d{1,3})\s*小时)?\s*(?:(\d{1,3})\s*(?:分钟|分|min))?""")
        private val clock = Regex("""(?:预计)?\s*((?:[01]?\d|2[0-3]):[0-5]\d)\s*(?:到达)?""")
        private val lineNumber = Regex("""(\d+)\s*(号线|路)""")
        private val alphaNumLineBadge = Regex("""(?<![A-Za-z0-9])([A-Za-z]{1,3}\d{1,4})(?![A-Za-z0-9])""")
        private val numericLineBadge = Regex("""(?<!\d)(\d{1,4})\s*(?:号线|路|线)""")
        private val transitLineCue = Regex("""地铁|公交|轨交|轻轨|有轨|快线|专线|环线|铁路|城际""")
        private val bareShortNumber = Regex("""^\d{1,4}$""")
        private val transferLineExtract = Regex("""(?:换乘|转乘|转)\s*(地铁\s*\d{1,3}\s*号线|\d{1,3}\s*号线|[A-Za-z]?\d{1,4}\s*路|BRT\d*号线|轻轨\d*号线)""")
        private val afterWalkExtract = Regex("""(?:下车后|出站后)?\s*·?\s*(步行|骑行)\s*(\d+(?:\.\d+)?)\s*(公里|千米|km|米|m)""", RegexOption.IGNORE_CASE)
        private val followingDetailPrefix = Regex("""^随后\s*([^·]+)""")
        private val boilerplateRelay = Regex(
            """^(?:高德地图|百度地图|腾讯地图)?(?:正在为您|持续为您提供|持续为您|正在)?(?:驾车|步行|骑行|电动车|公交|地铁|打车|巡航)?导航(?:服务|中)?(?:[>»。!！\s]*)$"""
        )
        private val entry = Regex("""进入|转入|驶入|去往""")
        private val accentHex = Regex("""#[0-9A-Fa-f]{6}""")
        private val connectors = setOf(NavMode.WALKING, NavMode.CYCLING, NavMode.EBIKE, NavMode.TAXI)
        private val lines = setOf(NavMode.BUS, NavMode.METRO)

        private fun compactUnit(raw: String): String = when (raw.trim().removeSuffix("后").lowercase()) {
            "米", "m" -> "m"
            "公里", "千米", "km" -> "km"
            else -> raw.trim()
        }

        private fun shortActionLabel(instruction: String, symbol: String): String = when {
            instruction.contains("左前方") || instruction.contains("靠左") || symbol == "slight_left" -> "左前"
            instruction.contains("右前方") || instruction.contains("靠右") || symbol == "slight_right" -> "右前"
            instruction.contains("掉头") || instruction.contains("调头") || symbol == "uturn" -> "掉头"
            instruction.contains("环岛") || symbol == "roundabout" -> "环岛"
            instruction.contains("左转") || symbol == "left" -> "左转"
            instruction.contains("右转") || symbol == "right" -> "右转"
            instruction.contains("直行") || symbol == "straight" -> "直行"
            instruction.contains("到达") || symbol == "arrive" -> "到达"
            else -> ""
        }

        private fun shrinkPillToken(raw: String, maxChars: Int): String {
            val s = raw.trim()
            if (s.length <= maxChars) return s
            val compact = s
                .replace("公里", "km")
                .replace("千米", "km")
                .replace("米", "m")
                .replace("分钟", "分")
                .replace("候车中", "候车")
                .replace(" ", "")
            if (compact.length <= maxChars) return compact
            val arrows = compact
                .replace("左前方", "↖")
                .replace("右前方", "↗")
                .replace("左转", "←")
                .replace("右转", "→")
                .replace("直行", "↑")
                .replace("掉头", "↶")
            return if (arrows.length <= maxChars) arrows else arrows.take(maxChars)
        }

        private fun signalIconOf(state: NavigationState): String {
            if (state.trafficLightSeconds < 0) return ""
            return when (state.trafficLightState) {
                TrafficLightState.RED -> "light_red"
                TrafficLightState.YELLOW -> "light_yellow"
                TrafficLightState.GREEN -> "light_green"
                TrafficLightState.NONE -> ""
            }
        }

        // Omit an overlong label instead of chopping a line ID, station name or distance.
        private fun String?.clean(limit: Int = 48): String {
            if (this == null || length > limit) return ""
            val text = replace(controls, " ").trim()
            return text.takeUnless {
                it == "null" || it == "--" || it == "正在为您导航" ||
                    coordinates.containsMatchIn(it)
            }.orEmpty()
        }

        private fun measure(value: String): Pair<String, String>? {
            val match = distance.matchEntire(value) ?: return null
            return match.groupValues[1].removeSuffix(".0") to when (match.groupValues[2].lowercase()) {
                "m", "米" -> "米"
                else -> "公里"
            }
        }

        private fun joined(vararg parts: String) = parts.filter { it.isNotBlank() }.distinct().joinToString(" · ")

        private fun summary(t: NavigationTelemetry): String {
            val remaining = measure(t.remainingDistance.clean(20))?.let { "剩余 " + it.first + " " + it.second }.orEmpty()
            val time = duration.matchEntire(t.remainingTime.clean(24))?.groupValues
            val hours = time?.get(1).orEmpty()
            val minutes = time?.get(2).orEmpty()
            val estimate = listOfNotNull(
                hours.takeIf { it.isNotEmpty() }?.plus(" 小时"),
                minutes.takeIf { it.isNotEmpty() }?.plus(" 分钟")
            ).joinToString(" ")
            val eta = if (estimate.isNotEmpty()) "约 $estimate" else
                clock.matchEntire(t.etaText.clean(24))?.let { it.groupValues[1] + " 到达" }.orEmpty()
            return joined(remaining, eta)
        }

        /** Build a unified card directly in-process from a [NavigationState] and optional [NavigationTelemetry]. */
        @JvmStatic
        @JvmOverloads
        fun fromState(state: NavigationState, telemetry: NavigationTelemetry? = null): NavigationCardData {
            val payload = Bundle()
            write(payload, telemetry)
            return read(payload, state)
        }

        /** Only bounded text and integers cross the process boundary. Never parcel vendor objects. */
        @JvmStatic
        fun write(out: Bundle, t: NavigationTelemetry?) {
            if (t == null) return
            fun put(key: String, value: String, limit: Int = 48) {
                value.clean(limit).takeIf { it.isNotEmpty() }?.let { out.putString("card.$key", it) }
            }
            put("step", t.nextStepDistance, 20)
            put("road", t.nextRoadName)
            put("summary", summary(t))
            if (t.progressPercent in 0..100) out.putInt("card.progress", t.progressPercent)
            if (t.legs.size in 1..MAX_LEGS) {
                out.putStringArray("card.legs", Array(t.legs.size) { i ->
                    val leg = t.legs[i]
                    leg.mode.name + "|" + leg.label.clean(MAX_LABEL)
                })
                if (t.currentLeg in t.legs.indices) out.putInt("card.index", t.currentLeg)
            }
            if (t.stage == TransitStage.NONE) {
                put("action", t.maneuver)
                put("following", t.followingTurn)
                return
            }
            put("stage", t.stage.name)
            put("line", t.lineName, MAX_LABEL)
            put("target", t.targetStop)
            when (t.stage) {
                TransitStage.WAITING_ARRIVAL -> {
                    put("boarding", t.currentStop)
                    put("arrival", t.arrivalCountdownText)
                }
                TransitStage.RIDING_TRANSIT -> {
                    if (t.remainingStops in 0..999) out.putInt("card.stops", t.remainingStops)
                    if (t.alightingReminder) out.putBoolean("card.alight", true)
                    put("next", t.nextStop)
                    put("guide", t.transferGuidance)
                }
                TransitStage.TRANSFER -> put("guide", t.transferGuidance)
                else -> Unit
            }
        }

        private fun encodeLegs(legs: List<NavigationLeg>): Array<String>? {
            if (legs.size !in 1..MAX_LEGS) return null
            return Array(legs.size) { i ->
                val leg = legs[i]
                leg.mode.name + "|" + leg.label.clean(MAX_LABEL)
            }
        }

        private fun decodeLegs(encoded: Array<String>?): List<NavigationLeg> {
            if (encoded == null || encoded.size !in 1..MAX_LEGS) return emptyList()
            return encoded.map { raw ->
                val token = raw.clean(MAX_LABEL + 12)
                if ('|' !in token) return emptyList()
                val mode = NavMode.values().firstOrNull { it.name == token.substringBefore('|') }
                    ?: return emptyList()
                NavigationLeg(mode, token.substringAfter('|').clean(MAX_LABEL))
            }
        }

        private fun readLegs(data: Bundle): List<NavigationLeg> = decodeLegs(data.getStringArray("card.legs"))

        private fun icon(mode: NavMode) = when (mode) {
            NavMode.WALKING -> "walk"
            NavMode.CYCLING -> "bike"
            NavMode.EBIKE -> "ebike"
            NavMode.BUS -> "bus"
            NavMode.METRO -> "metro"
            NavMode.MIXED -> "mixed"
            NavMode.DRIVING -> "drive"
            NavMode.TAXI -> "taxi"
            NavMode.CRUISE -> "cruise"
            NavMode.SHARE -> "share"
            NavMode.UNKNOWN -> "nav"
        }

        private fun lineLabel(name: String, mode: NavMode?): String {
            val formatted = name.removePrefix("地铁").trim().replace(lineNumber, "$1 $2")
            return if (mode == NavMode.METRO || name.startsWith("地铁")) "地铁 $formatted".trim()
            else formatted
        }

        @JvmStatic
        fun read(data: Bundle, state: NavigationState): NavigationCardData {
            fun field(key: String, limit: Int = 48) = data.getString("card.$key").clean(limit)
            val legs = readLegs(data)
            val index = data.getInt("card.index", -1).takeIf { it in legs.indices } ?: -1
            val active = legs.getOrNull(index)
            val next = if (index >= 0) legs.getOrNull(index + 1) else null
            val stageName = field("stage", 24)
            val stage = TransitStage.values().firstOrNull { it.name == stageName } ?: state.stage
            val step = field("step", 20)
            val metric = measure(step)
            val road = field("road")
            val summary = field("summary")
            val target = field("target")
            val guide = field("guide")
            val title = state.title.clean(96).substringBefore("→").trim()
            val progress = data.getInt("card.progress", state.progressPercent).let {
                if (it in 0..100) it else -1
            }
            val accent = state.accentColorHex.takeIf { accentHex.matches(it) }
                ?: NavigationNotificationParser.COLOR_BLUE
            val transitContext = stage != TransitStage.NONE ||
                state.mode == NavMode.BUS || state.mode == NavMode.METRO || state.mode == NavMode.MIXED
            val partial = transitContext && !(legs.size >= 2 && index in legs.indices)

            fun card(
                mode: String,
                value: Pair<String, String>?,
                instruction: String,
                place: String,
                detail: String,
                symbol: String
            ): NavigationCardData {
                val base = NavigationCardData(
                    source = state.sourceName,
                    mode = mode,
                    metric = value?.first.orEmpty(),
                    unit = value?.second.orEmpty(),
                    instruction = instruction,
                    road = place,
                    detail = detail,
                    symbol = symbol,
                    legs = legs,
                    currentLeg = index,
                    chip = state.chipText,
                    stage = stage,
                    progressPercent = progress,
                    navMode = state.mode,
                    accentColorHex = accent,
                    partialSegmentOnly = partial
                )
                return if (base.chip.isNotBlank()) base else base.copy(chip = base.pillChip(false))
            }

            val transitMode = active?.mode?.takeIf { it in lines } ?: state.mode.takeIf { it in lines }
                ?: if (state.modeIconKey == "metro") NavMode.METRO else null
            val line = lineLabel(
                active?.takeIf { it.mode in lines }?.label.orEmpty().ifBlank { field("line", MAX_LABEL) },
                transitMode
            )
            when (stage) {
                TransitStage.RIDING_TRANSIT -> {
                    val stops = data.getInt("card.stops", state.remainingStops).takeIf { it in 0..999 }
                    val alight = data.getBoolean("card.alight", state.alightingReminder)
                    val upcoming = field("next")
                    val action = when {
                        stops == 0 -> "请下车"
                        stops != null -> "后下车"
                        alight -> "准备下车"
                        upcoming.isNotBlank() -> "下一站"
                        else -> "乘车中"
                    }
                    val place = when {
                        action == "下一站" -> upcoming
                        target.isNotBlank() -> target.removeSuffix("下车") + "下车"
                        upcoming.isNotBlank() -> "下一站 $upcoming"
                        else -> ""
                    }
                    val after = when {
                        next == null -> ""
                        next.mode in connectors -> {
                            val d = measure(next.label.removePrefix(next.mode.label).trim())
                            "下车后 · " + next.mode.label + if (d != null) " " + d.first + " " + d.second else ""
                        }
                        next.mode in lines && next.label.isNotBlank() -> "换乘 " + lineLabel(next.label, next.mode)
                        else -> ""
                    }
                    val mode = when {
                        line.isBlank() -> transitMode?.label ?: state.mode.label
                        line.startsWith("地铁") -> line
                        else -> "乘坐 $line"
                    }
                    return card(
                        mode,
                        stops?.takeIf { it > 0 }?.let { it.toString() to "站" },
                        action,
                        place,
                        guide.ifBlank { after }.ifBlank { summary },
                        icon(transitMode ?: state.mode)
                    )
                }
                TransitStage.WAITING_ARRIVAL -> {
                    val number = lineNumber.matchEntire(line.removePrefix("地铁").trim())
                    val station = field("boarding").ifBlank { target }
                    return card(
                        "等候 $line".trim(),
                        number?.let { it.groupValues[1] to it.groupValues[2] },
                        "候车中",
                        if (station.isBlank()) "" else "在 " + station.removeSuffix("上车") + "上车",
                        field("arrival").ifBlank { summary },
                        "wait"
                    )
                }
                TransitStage.WALK_TO_STATION, TransitStage.WALK_TO_DESTINATION, TransitStage.TRANSFER -> {
                    val last = stage == TransitStage.WALK_TO_DESTINATION
                    val transfer = stage == TransitStage.TRANSFER
                    val connector = active?.mode?.takeIf { it in connectors } ?: when (state.modeIconKey) {
                        "bike" -> NavMode.CYCLING
                        "ebike" -> NavMode.EBIKE
                        "taxi" -> NavMode.TAXI
                        else -> if (transfer) null else NavMode.WALKING
                    }
                    if (connector == null) {
                        return card("换乘", null, "准备换乘", guide.ifBlank { target }, summary, "transfer")
                    }
                    val nextLine = next?.takeIf { it.mode in lines }
                    val onward = lineLabel(
                        nextLine?.label.orEmpty().ifBlank { field("line", MAX_LABEL) },
                        nextLine?.mode
                    )
                    val mode = connector.label + when {
                        last -> "到终点"
                        transfer -> "换乘"
                        else -> "到站"
                    }
                    val action = when {
                        last -> "到达终点"
                        metric == null -> if (transfer) "换乘" else "前往乘车站"
                        nextLine?.mode == NavMode.METRO -> "后进站"
                        else -> "后到站"
                    }
                    val place = when {
                        transfer && guide.isNotBlank() -> guide
                        last && road.isNotBlank() && connector == NavMode.WALKING -> "沿" + road + "步行"
                        target.isNotBlank() && target != "目的地" -> "前往 $target"
                        else -> road
                    }
                    val showNext = !last && onward.isNotBlank() &&
                        !place.replace(" ", "").contains(onward.replace(" ", ""))
                    return card(
                        mode,
                        metric,
                        action,
                        place,
                        if (showNext) "下一段 · $onward" else summary,
                        if (last) "arrive" else icon(connector)
                    )
                }
                TransitStage.ARRIVED -> return card("到达", null, "已到达目的地", target, "", "arrive")
                TransitStage.NONE -> Unit
            }

            // A map may publish only a notification. Only a leading step distance belongs to
            // the manoeuvre. Never turn a remaining route length, time or speed into a step.
            val primary = field("action").ifBlank { title }
            val ahead = primary.removePrefix("前方").trim()
            val prefix = distance.find(ahead)?.takeIf { it.range.first == 0 }
            val value = metric ?: prefix?.let { measure(it.value) }
            val movement = (if (prefix == null) primary else ahead.removePrefix(prefix.value).trim())
                .removePrefix("后").trim()
            val split = entry.find(movement)
            val place = road.ifBlank { split?.let { movement.substring(it.range.last + 1).trim() }.orEmpty() }
            val action = when {
                split != null && place.isNotBlank() -> movement.take(split.range.first).ifBlank { split.value }
                movement == state.mode.label + "导航中" || movement == "正在导航" ||
                    road.isNotBlank() && movement.startsWith("沿$road") -> NavigationArtwork.action(state).orEmpty()
                else -> movement
            }
            val direction = NavigationArtwork.direction(state.copy(title = action))
            val signal = data.getString("signal") ?: signalIconOf(state)
            val seconds = data.getInt("seconds", state.trafficLightSeconds)
            val phase = when (signal) {
                "light_red" -> "红灯"
                "light_green" -> "绿灯"
                "light_yellow" -> "黄灯"
                else -> ""
            }
            if (direction == null && phase.isNotBlank() && seconds in 0..999) {
                return card(state.mode.label, seconds.toString() to "秒", phase, place, summary, signal)
            }
            val displayValue = if (value != null && action.isNotBlank()) {
                value.first to (value.second + "后")
            } else {
                value
            }
            val instruction = when {
                action.isBlank() -> ""
                value != null -> action
                step == "现在" && !action.startsWith("现在") -> "现在$action"
                else -> action
            }
            val extra = state.detail.clean(160).removePrefix(state.route).removePrefix(state.compactRoute)
                .trimStart(' ', '·').removePrefix(place).trimStart(' ', '·')
            val detail = summary.ifBlank { extra.takeUnless { it == title || it == state.subContent }.orEmpty() }
            val following = field("following")
            val symbol = direction ?: if (state.modeIconKey == "arrive") "arrive" else icon(state.mode)
            val mode = if (state.mode == NavMode.MIXED && active != null) {
                if (active.mode in lines) lineLabel(active.label, active.mode).ifBlank { active.mode.label }
                else active.mode.label
            } else state.mode.label
            return card(
                mode,
                displayValue,
                instruction,
                place,
                if (following.isNotEmpty()) joined("随后 $following", detail) else detail,
                symbol
            )
        }

        /**
         * Extract a compact route badge token for **03 接力（Relay）** line signs:
         * - `"地铁 2 号线"` -> `"2"`
         * - `"公交 101 路"` -> `"101"`
         * - `"城际铁路 S5124"` -> `"S5124"`
         * - `"步行导航"` / `"滨江路"` -> `""`
         */
        @JvmStatic
        fun extractLineBadgeNum(lineName: String): String {
            val cleaned = lineName.replace(controls, " ").trim()
            if (cleaned.isEmpty()) return ""
            alphaNumLineBadge.find(cleaned)?.groupValues?.get(1)?.let { token ->
                val upper = token.uppercase()
                if (upper.length <= 5) return upper
            }
            numericLineBadge.find(cleaned)?.groupValues?.get(1)?.let { num ->
                if (num.length <= 4) return num
            }
            if (bareShortNumber.matches(cleaned)) return cleaned
            if (transitLineCue.containsMatchIn(cleaned)) {
                Regex("""(?<!\d)(\d{1,4})(?!\d)""").find(cleaned)?.groupValues?.get(1)?.let { return it }
            }
            return ""
        }

        private fun normalizeRelayLineHeader(raw: String, transitMode: NavMode?): String {
            val cleaned = raw.clean(MAX_LABEL)
                .removePrefix("乘坐").removePrefix("等候").removePrefix("乘")
                .trim()
            if (cleaned.isEmpty()) return ""
            val spaced = cleaned.replace(Regex("""(\d+)\s*(号线|路)"""), "$1 $2").trim()
            return when {
                spaced.startsWith("地铁") -> "地铁 " + spaced.removePrefix("地铁").trim()
                spaced.startsWith("公交") -> "公交 " + spaced.removePrefix("公交").trim()
                transitMode == NavMode.METRO || spaced.contains("号线") -> "地铁 $spaced"
                transitMode == NavMode.BUS && Regex("""^\d{1,4}\s*路""").containsMatchIn(spaced) -> "公交 $spaced"
                else -> spaced
            }
        }

        private fun formatShortTransitTarget(rawLabel: String, mode: NavMode): String {
            val cleaned = rawLabel.clean(MAX_LABEL)
                .removePrefix("乘坐").removePrefix("地铁").removePrefix("公交").trim()
            if (cleaned.isEmpty()) return mode.label
            val spaced = cleaned.replace(Regex("""(\d+)\s*(号线|路)"""), "$1 $2").trim()
            return spaced
        }

        private fun cleanRelayStopName(raw: String): String {
            return raw.clean(48)
                .removePrefix("前往").removePrefix("在").removePrefix("下一站")
                .trim()
                .removeSuffix("下车").removeSuffix("上车")
                .trim()
        }

        private fun isBoilerplateRelayText(text: String): Boolean {
            val t = text.trim()
            return t.isEmpty() || boilerplateRelay.matches(t)
        }

        private fun mapFollowingToRelay(rawFollowing: String): Pair<String, String> {
            val cleaned = rawFollowing.clean(32).trim()
            if (cleaned.isEmpty()) return "" to ""
            return when {
                cleaned.contains("到达") || cleaned.contains("终点") -> "到达" to "pin"
                cleaned.contains("掉头") || cleaned.contains("调头") -> "再掉头" to "uturn"
                cleaned.contains("左转") || cleaned.contains("左前") || cleaned.contains("靠左") -> "再左转" to "left"
                cleaned.contains("右转") || cleaned.contains("右前") || cleaned.contains("靠右") -> "再右转" to "right"
                cleaned.contains("直行") -> "再直行" to "straight"
                cleaned.contains("环岛") -> "再进环岛" to "roundabout"
                else -> "" to ""
            }
        }

        /**
         * Derive the **「03 接力（Relay）」** presentation model matching the approved design spec
         * (`MapAdKiller-导航灵动岛.html` `info(2, d, os)`).
         *
         * <p>Strictly honest with sparse data: never fabricates `nextText` when no reliable
         * following turn, transfer leg, or transfer guidance exists; never emits boilerplate such
         * as `"正在为您导航"`.
         */
        @JvmStatic
        @JvmOverloads
        fun toRelayPresentation(
            card: NavigationCardData,
            state: NavigationState? = null,
            telemetry: NavigationTelemetry? = null
        ): RelayPresentation {
            val isArrived = card.stage == TransitStage.ARRIVED ||
                state?.stage == TransitStage.ARRIVED ||
                card.instruction.contains("已到达") ||
                (card.stage == TransitStage.NONE && card.metric.isEmpty() &&
                    (card.instruction == "到达" || card.instruction == "到达目的地" ||
                        card.symbol == "arrive" || card.symbol == "pin"))

            val activeLeg = card.legs.getOrNull(card.currentLeg)
            val nextLeg = if (card.currentLeg in card.legs.indices) card.legs.getOrNull(card.currentLeg + 1) else null
            val legAfterNext = if (card.currentLeg in card.legs.indices) card.legs.getOrNull(card.currentLeg + 2) else null

            val isConnectorStage = card.stage == TransitStage.WALK_TO_STATION ||
                card.stage == TransitStage.WALK_TO_DESTINATION ||
                card.stage == TransitStage.TRANSFER

            val isTransit = !isArrived && !isConnectorStage && (
                card.stage == TransitStage.RIDING_TRANSIT ||
                    card.stage == TransitStage.WAITING_ARRIVAL ||
                    activeLeg?.mode == NavMode.METRO ||
                    activeLeg?.mode == NavMode.BUS ||
                    card.navMode == NavMode.METRO ||
                    card.navMode == NavMode.BUS ||
                    card.symbol == "metro" ||
                    card.symbol == "bus"
                )

            val stops: Int? = telemetry?.remainingStops?.takeIf { it in 0..999 }
                ?: state?.remainingStops?.takeIf { it in 0..999 }
                ?: if (card.unit == "站") card.metric.toIntOrNull()?.takeIf { it in 0..999 } else null

            val isExiting = card.symbol == "exit" ||
                card.stage == TransitStage.WALK_TO_STATION ||
                (isTransit && (
                    stops == 0 ||
                        card.instruction.contains("请下车") ||
                        card.instruction.contains("本站下车")
                    ))

            val transitMode: NavMode? = when {
                activeLeg?.mode in lines -> activeLeg?.mode
                card.navMode in lines -> card.navMode
                card.symbol == "metro" || state?.modeIconKey == "metro" -> NavMode.METRO
                card.symbol == "bus" || state?.modeIconKey == "bus" -> NavMode.BUS
                else -> null
            }

            val rawLineCandidate = listOf(
                telemetry?.lineName.orEmpty(),
                activeLeg?.takeIf { it.mode in lines }?.label.orEmpty(),
                card.mode.takeIf { isTransit }.orEmpty(),
                state?.route.takeIf { isTransit }.orEmpty()
            ).firstOrNull { it.isNotBlank() }.orEmpty()

            val cleanLineHeader = if (isTransit) normalizeRelayLineHeader(rawLineCandidate, transitMode) else ""
            val lineBadgeNum = if (isTransit && !isArrived && !isExiting) {
                extractLineBadgeNum(rawLineCandidate.ifBlank { cleanLineHeader })
            } else {
                ""
            }

            val header = when {
                isArrived -> "行程结束"
                isTransit && cleanLineHeader.isNotBlank() -> cleanLineHeader
                isConnectorStage -> when (card.symbol) {
                    "bike" -> "骑行导航"
                    "ebike" -> "电动车导航"
                    "taxi" -> "打车导航"
                    else -> "步行导航"
                }
                else -> when (card.navMode) {
                    NavMode.DRIVING, NavMode.CRUISE -> "驾车导航"
                    NavMode.WALKING -> "步行导航"
                    NavMode.CYCLING -> "骑行导航"
                    NavMode.EBIKE -> "电动车导航"
                    NavMode.TAXI -> "打车导航"
                    NavMode.METRO -> "地铁导航"
                    NavMode.BUS -> "公交导航"
                    NavMode.MIXED -> when (card.symbol) {
                        "bike" -> "骑行导航"
                        "ebike" -> "电动车导航"
                        "walk" -> "步行导航"
                        else -> "换乘导航"
                    }
                    else -> when (card.symbol) {
                        "walk" -> "步行导航"
                        "bike" -> "骑行导航"
                        "ebike" -> "电动车导航"
                        "metro" -> "地铁导航"
                        "bus" -> "公交导航"
                        else -> "驾车导航"
                    }
                }
            }

            // 1) Derive reliable next-step relay preview (never fabricated when missing or arrived).
            var nextText = ""
            var nextIconKey = ""
            var transferWalkNote = ""

            if (!isArrived) {
                if (isTransit || isConnectorStage) {
                    if (isTransit && nextLeg != null && nextLeg.mode in connectors &&
                        legAfterNext != null && legAfterNext.mode in lines
                    ) {
                        // 5-stage pattern: Riding Metro -> Walk 180m -> Bus 101:
                        // Next relay previews "转 101 路" and the walk distance stays in subtitle.
                        val walkMeasure = measure(nextLeg.label.removePrefix(nextLeg.mode.label).trim())
                        if (walkMeasure != null) {
                            transferWalkNote = "${nextLeg.mode.label} ${walkMeasure.first} ${walkMeasure.second}"
                        }
                        val targetLine = formatShortTransitTarget(legAfterNext.label, legAfterNext.mode)
                        nextText = "转 $targetLine"
                        nextIconKey = if (legAfterNext.mode == NavMode.METRO) "metro" else "bus"
                    } else if (nextLeg != null) {
                        when {
                            nextLeg.mode in lines -> {
                                val targetLine = formatShortTransitTarget(nextLeg.label, nextLeg.mode)
                                val verb = if (isTransit) "转" else "乘"
                                nextText = "$verb $targetLine"
                                nextIconKey = if (nextLeg.mode == NavMode.METRO) "metro" else "bus"
                            }
                            nextLeg.mode in connectors -> {
                                val d = measure(nextLeg.label.removePrefix(nextLeg.mode.label).trim())
                                nextText = if (d != null) "${nextLeg.mode.label} ${d.first} ${d.second}" else nextLeg.mode.label
                                nextIconKey = icon(nextLeg.mode)
                            }
                        }
                    } else if (card.stage == TransitStage.WALK_TO_DESTINATION) {
                        nextText = "到达"
                        nextIconKey = "pin"
                    } else {
                        val guidanceSrc = listOf(
                            telemetry?.transferGuidance.orEmpty(),
                            card.detail
                        ).firstOrNull { it.isNotBlank() }.orEmpty()
                        val lineMatch = transferLineExtract.find(guidanceSrc)
                        if (lineMatch != null) {
                            val matched = lineMatch.groupValues[1]
                            val isMetroNext = matched.contains("地铁") || matched.contains("号线")
                            val shortLine = formatShortTransitTarget(matched, if (isMetroNext) NavMode.METRO else NavMode.BUS)
                            val verb = if (isTransit) "转" else "乘"
                            nextText = "$verb $shortLine"
                            nextIconKey = if (isMetroNext) "metro" else "bus"
                        } else {
                            val walkMatch = afterWalkExtract.find(guidanceSrc)
                            if (walkMatch != null) {
                                val verb = walkMatch.groupValues[1]
                                val num = walkMatch.groupValues[2].removeSuffix(".0")
                                val unit = if (walkMatch.groupValues[3].lowercase() in listOf("m", "米")) "米" else "公里"
                                nextText = "$verb $num $unit"
                                nextIconKey = if (verb == "骑行") "bike" else "walk"
                            }
                        }
                    }
                } else {
                    val followingCandidate = listOf(
                        telemetry?.followingTurn.orEmpty(),
                        state?.title?.takeIf { it.contains("→") }?.substringAfter("→")?.trim().orEmpty(),
                        followingDetailPrefix.find(card.detail)?.groupValues?.get(1)?.trim().orEmpty()
                    ).firstOrNull { it.isNotBlank() }.orEmpty()
                    val (mappedText, mappedIcon) = mapFollowingToRelay(followingCandidate)
                    nextText = mappedText
                    nextIconKey = mappedIcon
                }
            }

            val hasNext = !isArrived && nextText.isNotBlank() && nextIconKey.isNotBlank()

            // 2) Derive title & subtitle strictly obeying HTML info(2, d, os) rules.
            val targetStop = cleanRelayStopName(telemetry?.targetStop.orEmpty().ifBlank { card.road })
            val cleanedDetailWithoutFollowing = card.detail
                .replace(Regex("""^随后\s*[^·]+(?:\s*·\s*)?"""), "")
                .trim()
                .takeUnless { isBoilerplateRelayText(it) }
                .orEmpty()

            val title: String
            val subtitle: String

            when {
                isArrived -> {
                    title = "已到达"
                    subtitle = cleanRelayStopName(card.road.ifBlank { telemetry?.targetStop.orEmpty() })
                        .ifBlank { "目的地" }
                }
                isTransit && card.stage == TransitStage.WAITING_ARRIVAL -> {
                    title = if (cleanLineHeader.isNotBlank()) "等候 $cleanLineHeader" else "候车中"
                    val boarding = card.road.clean(48).ifBlank {
                        if (targetStop.isNotBlank()) "在 ${targetStop}上车" else ""
                    }
                    subtitle = joined(boarding, cleanedDetailWithoutFollowing.takeIf { it != boarding }.orEmpty())
                }
                isTransit && isExiting -> {
                    title = "请在本站下车"
                    val note = telemetry?.transferGuidance?.clean(24)
                        ?.takeIf { it.isNotBlank() && it != targetStop && !it.contains(nextText) }
                        .orEmpty()
                    subtitle = if (targetStop.isNotBlank() && note.isNotBlank() && "$targetStop · $note".length <= 20) {
                        "$targetStop · $note"
                    } else {
                        targetStop.ifBlank { note }.ifBlank { cleanLineHeader }
                    }
                }
                isTransit && hasNext && targetStop.isNotBlank() && targetStop.length <= 6 -> {
                    title = "${targetStop}下车"
                    val stopsText = when {
                        stops == 1 -> "下一站"
                        stops != null && stops > 1 -> "还有 $stops 站"
                        card.instruction.contains("下一站") -> "下一站"
                        else -> card.instruction.removeSuffix("下车").ifBlank { "乘车中" }
                    }
                    val subNote = transferWalkNote.ifBlank {
                        cleanedDetailWithoutFollowing.takeIf {
                            it.isNotBlank() && it != targetStop && !it.contains(nextText) &&
                                !it.startsWith("下车后") && !it.startsWith("换乘") && !it.startsWith("下一段")
                        }.orEmpty()
                    }
                    subtitle = if (subNote.isNotBlank() && "$stopsText · $subNote".length <= 20) {
                        "$stopsText · $subNote"
                    } else {
                        stopsText
                    }
                }
                isTransit -> {
                    title = when {
                        stops == 1 -> "下一站下车"
                        stops != null && stops > 1 -> "$stops 站后下车"
                        card.instruction.contains("下车") -> card.instruction
                        card.metric.isNotEmpty() && card.unit.isNotEmpty() ->
                            "${card.metric} ${card.unit}${card.instruction}"
                        else -> card.instruction.ifBlank { "乘车中" }
                    }
                    subtitle = if (targetStop.isNotBlank() && transferWalkNote.isNotBlank() &&
                        "$targetStop · $transferWalkNote".length <= 18
                    ) {
                        "$targetStop · $transferWalkNote"
                    } else {
                        targetStop.ifBlank { cleanedDetailWithoutFollowing }.ifBlank { cleanLineHeader }
                    }
                }
                isConnectorStage -> {
                    val verb = when (card.symbol) {
                        "bike" -> "骑行"
                        "ebike" -> "骑行"
                        "taxi" -> "打车"
                        else -> "步行"
                    }
                    val u = card.unit.removeSuffix("后")
                    title = when {
                        card.metric.isNotEmpty() && u.isNotEmpty() -> "$verb ${card.metric} $u"
                        card.instruction.isNotBlank() -> card.instruction
                        else -> "${verb}前往"
                    }
                    val place = card.road.clean(48).removePrefix("前往 ").trim()
                    val nonDupDetail = cleanedDetailWithoutFollowing
                        .takeIf { it.isNotBlank() && !it.startsWith("下一段") && it != place && !it.contains(nextText) }
                        .orEmpty()
                    subtitle = if (place.isNotBlank() && nonDupDetail.isNotBlank() && "$place · $nonDupDetail".length <= 20) {
                        "$place · $nonDupDetail"
                    } else {
                        place.ifBlank { nonDupDetail }.ifBlank { header }
                    }
                }
                else -> {
                    val cleanUnit = card.unit.removeSuffix("后")
                    title = when {
                        card.symbol.startsWith("light_") && card.metric.isNotEmpty() ->
                            "${card.instruction} ${card.metric} 秒"
                        card.metric.isNotEmpty() && card.unit.isNotEmpty() -> when {
                            card.instruction == "直行" -> "直行 ${card.metric} $cleanUnit"
                            card.instruction.isNotBlank() -> "${card.metric} ${card.unit}${card.instruction}"
                            else -> "${card.metric} $cleanUnit"
                        }
                        card.instruction.isNotBlank() -> card.instruction
                        else -> state?.title?.substringBefore("→")?.trim()
                            ?.takeUnless { isBoilerplateRelayText(it) }
                            .orEmpty().ifBlank { header }
                    }
                    val place = card.road.clean(48).takeUnless { isBoilerplateRelayText(it) }.orEmpty()
                    val lane = telemetry?.laneGuidance?.clean(24)
                        ?.takeIf { it.isNotBlank() && !it.contains("nsdk_ic_") }
                        ?: state?.laneGuidance?.clean(24)
                            ?.takeIf { it.isNotBlank() && !it.contains("nsdk_ic_") }
                        ?: ""
                    val note = lane.ifBlank { cleanedDetailWithoutFollowing }
                        .takeIf { it.isNotBlank() && it != place && it != title && !it.contains(place.ifBlank { "\u0000" }) }
                        .orEmpty()
                    val compactNote = if (note.isNotBlank() && place.isNotBlank() && "$place · $note".length > 22 && note.contains(" · ")) {
                        note.substringAfterLast(" · ").trim()
                    } else {
                        note
                    }
                    subtitle = when {
                        place.isNotBlank() && compactNote.isNotBlank() && "$place · $compactNote".length <= 22 ->
                            "$place · $compactNote"
                        place.isNotBlank() -> place
                        note.isNotBlank() -> note
                        else -> header
                    }
                }
            }

            // 3) Icon key & compact chips (<= 6 chars).
            val iconKey = when {
                isArrived -> "pin"
                isTransit && isExiting -> "exit"
                card.symbol == "arrive" -> "pin"
                else -> card.symbol.ifBlank { "nav" }
            }

            val u = compactUnit(card.unit)
            val rawAndroidChip = when {
                isArrived -> "已到达"
                isTransit && isExiting -> "请下车"
                isTransit && (stops == 1 || card.instruction.contains("下一站") || card.instruction.contains("准备下车")) ->
                    "准备下车"
                isTransit && stops != null && stops > 1 -> "${stops}站下车"
                card.stage == TransitStage.WAITING_ARRIVAL ->
                    if (lineBadgeNum.isNotEmpty()) "${lineBadgeNum}候车" else "候车中"
                isConnectorStage -> {
                    val verb = when (card.symbol) {
                        "bike" -> "骑行"
                        "ebike" -> "电动"
                        "taxi" -> "打车"
                        else -> "步行"
                    }
                    if (card.metric.isNotEmpty() && u.isNotEmpty()) "$verb${card.metric}${u}" else "${verb}进站"
                }
                card.symbol.startsWith("light_") && card.metric.isNotEmpty() -> {
                    val phase = when (card.symbol) {
                        "light_red" -> "红灯"
                        "light_green" -> "绿灯"
                        "light_yellow" -> "黄灯"
                        else -> ""
                    }
                    "${phase}${card.metric}秒"
                }
                card.metric.isNotEmpty() && u.isNotEmpty() -> {
                    val dir = shortActionLabel(card.instruction, card.symbol)
                    val combined = if (dir.isNotEmpty()) "${card.metric}${u}${dir}" else "${card.metric}${u}"
                    if (combined.length <= 6) combined
                    else if (dir == "直行" && "${card.metric}${u}".length <= 6) "${card.metric}${u}"
                    else combined
                }
                else -> card.pillChip(false)
            }
            val androidChip = shrinkPillToken(rawAndroidChip, 6)

            val urgent = isArrived ||
                isExiting ||
                (stops != null && stops <= 1) ||
                card.instruction.contains("下一站") ||
                card.instruction.contains("请下车") ||
                card.instruction.startsWith("现在")

            val xiaomiChip = if (isTransit && !urgent && hasNext &&
                (nextIconKey == "bus" || nextIconKey == "metro") &&
                stops != null && stops > 0
            ) {
                shrinkPillToken("${stops}站换乘", 6)
            } else {
                androidChip
            }

            return RelayPresentation(
                lineBadgeNum = lineBadgeNum,
                header = header,
                title = title,
                subtitle = subtitle,
                nextText = if (hasNext) nextText else "",
                nextIconKey = if (hasNext) nextIconKey else "",
                hasNext = hasNext,
                androidChip = androidChip,
                xiaomiChip = xiaomiChip,
                iconKey = iconKey,
                isTransit = isTransit,
                isArrived = isArrived
            )
        }

        /**
         * Serialize [card] into [extras] under prefix `"nk.island.card."` using plain
         * primitives and `String[]` ONLY (zero Parcelables) so SystemUI can safely inspect
         * `StatusBarNotification.notification.extras` without ClassLoader hazards.
         */
        @JvmStatic
        @JvmOverloads
        fun writeToNotificationExtras(
            extras: Bundle,
            card: NavigationCardData,
            islandStyle: Int = LiveActivityConfig.islandStyle()
        ) {
            clearNotificationExtras(extras)
            extras.putInt(K_VERSION, SCHEMA_VERSION)
            extras.putInt(K_STYLE, LiveActivityConfig.normalizeStyle(islandStyle))
            extras.putString(K_SOURCE, card.source.clean(32))
            extras.putString(K_MODE, card.mode.clean(32))
            extras.putString(K_NAV_MODE, card.navMode.name)
            extras.putString(K_STAGE, card.stage.name)
            extras.putString(K_METRIC, card.metric.clean(16))
            extras.putString(K_UNIT, card.unit.clean(12))
            extras.putString(K_INSTRUCTION, card.instruction.clean(64))
            extras.putString(K_ROAD, card.road.clean(64))
            extras.putString(K_DETAIL, card.detail.clean(96))
            extras.putString(K_SYMBOL, card.symbol.clean(24))
            extras.putString(K_CHIP, card.chip.clean(24))
            extras.putString(K_PILL_CHIP, card.pillChip(false).clean(16))
            extras.putInt(K_PROGRESS, card.progressPercent.coerceIn(-1, 100))
            val accent = card.accentColorHex.takeIf { accentHex.matches(it) }
                ?: NavigationNotificationParser.COLOR_BLUE
            extras.putString(K_ACCENT, accent)
            extras.putBoolean(K_PARTIAL, card.partialSegmentOnly)
            extras.putString(K_SIG, card.contentSignature().take(256))
            val encodedLegs = encodeLegs(card.legs)
            if (encodedLegs != null) {
                extras.putStringArray(K_LEGS, encodedLegs)
                extras.putInt(K_CURRENT_LEG, card.currentLeg.takeIf { it in card.legs.indices } ?: -1)
            } else {
                extras.putInt(K_CURRENT_LEG, -1)
            }
        }

        /**
         * Deserialize a [NavigationCardData] from `"nk.island.card.*"` notification extras.
         * Returns `null` when absent, malformed, or empty.
         */
        @JvmStatic
        fun readFromNotificationExtras(extras: Bundle?): NavigationCardData? {
            if (extras == null || extras.getInt(K_VERSION, 0) <= 0) return null
            val source = extras.getString(K_SOURCE).clean(32)
            val mode = extras.getString(K_MODE).clean(32)
            val metric = extras.getString(K_METRIC).clean(16)
            val unit = extras.getString(K_UNIT).clean(12)
            val instruction = extras.getString(K_INSTRUCTION).clean(64)
            val road = extras.getString(K_ROAD).clean(64)
            val detail = extras.getString(K_DETAIL).clean(96)
            val symbol = extras.getString(K_SYMBOL).clean(24).ifBlank { "nav" }
            val chip = extras.getString(K_CHIP).clean(24)
            if (source.isBlank() && instruction.isBlank() && road.isBlank() && metric.isBlank()) return null

            val navModeName = extras.getString(K_NAV_MODE).clean(24)
            val navMode = NavMode.values().firstOrNull { it.name == navModeName } ?: NavMode.UNKNOWN
            val stageName = extras.getString(K_STAGE).clean(24)
            val stage = TransitStage.values().firstOrNull { it.name == stageName } ?: TransitStage.NONE
            val progress = extras.getInt(K_PROGRESS, -1).let { if (it in 0..100) it else -1 }
            val accent = extras.getString(K_ACCENT)?.takeIf { accentHex.matches(it) }
                ?: NavigationNotificationParser.COLOR_BLUE
            val legs = decodeLegs(extras.getStringArray(K_LEGS))
            val currentLeg = extras.getInt(K_CURRENT_LEG, -1).takeIf { it in legs.indices } ?: -1
            val partial = extras.getBoolean(K_PARTIAL, false)

            val parsed = NavigationCardData(
                source = source,
                mode = mode,
                metric = metric,
                unit = unit,
                instruction = instruction,
                road = road,
                detail = detail,
                symbol = symbol,
                legs = legs,
                currentLeg = currentLeg,
                chip = chip,
                stage = stage,
                progressPercent = progress,
                navMode = navMode,
                accentColorHex = accent,
                partialSegmentOnly = partial
            )
            return if (parsed.chip.isNotBlank()) parsed else parsed.copy(chip = parsed.pillChip(false))
        }

        /** Remove all `"nk.island.card.*"` keys from [extras]. */
        @JvmStatic
        fun clearNotificationExtras(extras: Bundle?) {
            if (extras == null) return
            for (k in ALL_EXTRA_KEYS) extras.remove(k)
        }
    }
}
