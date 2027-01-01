package org.navkit.core

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import org.navkit.core.NavigationNotificationParser.NavigationState

/** Resolve identity only from the host package, never from notification or route text. */
enum class NavigationSource(val fullName: String, val shortName: String) {
    AMAP("高德地图", "高德"),
    BAIDU("百度地图", "百度"),
    TENCENT("腾讯地图", "腾讯");

    companion object {
        @JvmStatic
        fun fromPackage(pkg: String): NavigationSource? = when (pkg) {
            EmbeddedSettingsPolicy.AMAP -> AMAP
            EmbeddedSettingsPolicy.BAIDU -> BAIDU
            EmbeddedSettingsPolicy.TENCENT -> TENCENT
            else -> null
        }
    }
}

/** Shared presentation for host notifications and module-sent Live Updates. */
object NavigationPresentation {
    fun connectorMode(mode: NavMode?): NavMode = when (mode) {
        NavMode.CYCLING -> NavMode.CYCLING
        NavMode.EBIKE -> NavMode.EBIKE
        NavMode.TAXI -> NavMode.TAXI
        else -> NavMode.WALKING
    }

    fun connectorIcon(mode: NavMode?) = when (connectorMode(mode)) {
        NavMode.CYCLING, NavMode.EBIKE -> "bike"
        NavMode.TAXI -> "taxi"
        else -> "walk"
    }

    private fun label(leg: NavigationLeg, compact: Boolean): String {
        val text = leg.label.trim().replace("\n", " ").replace("\r", " ")
        if (text.isBlank() || text == leg.mode.label) return leg.mode.label
        return when (leg.mode) {
            NavMode.METRO, NavMode.BUS -> if (compact && text.length > 6) leg.mode.label else text
            else -> if (compact) leg.mode.label else if (text.startsWith(leg.mode.label)) text else leg.mode.label + text
        }
    }

    /** Keep whole line identifiers. Never imply that leg zero is active when the index is unknown. */
    @JvmStatic
    fun routeText(legs: List<NavigationLeg>, currentLeg: Int, limit: Int): String {
        if (legs.size < 2 || limit <= 0) return ""
        fun section(range: IntRange, compact: Boolean) = range.joinToString("→") { index ->
            val name = label(legs[index], compact)
            if (index == currentLeg) "【$name】" else name
        }
        if (legs.size <= limit) {
            val full = section(legs.indices, false)
            if (full.length <= limit) return full
        }
        if (currentLeg !in legs.indices) return ""
        val nearby = currentLeg..minOf(currentLeg + 1, legs.lastIndex)
        val pair = section(nearby, true)
        if (pair.length <= limit) return pair
        return nearby.joinToString("→") { index ->
            val mode = legs[index].mode.label
            if (index == currentLeg) "【$mode】" else mode
        }.takeIf { it.length <= limit }.orEmpty()
    }

    private val step = Regex("""^(\d+(?:\.\d+)?(?:km|m|米|公里|站|分|秒))""")
    private val arrows = mapOf("左转" to "←", "右转" to "→", "直行" to "↑", "掉头" to "↶",
        "左前方" to "↖", "右前方" to "↗")
    private val stopWarning = Regex("""^(?:剩余?)?(\d+站下车)$""")
    private val justDistance = Regex("""^(?:现在|\d+(?:\.\d+)?(?:km|m|米|公里))$""")

    /** Relay frames store the distance separately from the manoeuvre. A road label is secondary. */
    @JvmStatic
    fun stepChip(state: NavigationState): String? {
        if (state.trafficLightSeconds >= 0 || !justDistance.matches(state.chipText)) return null
        val turn = NavigationArtwork.action(state) ?: return null
        return state.chipText + turn
    }

    /** Reserve two glyphs for the source. Prefer a complete distance over a clipped road name. */
    @JvmStatic
    fun shortText(source: NavigationSource, raw: String, fontScale: Float): String {
        val prefix = source.shortName
        val content = raw.removePrefix(source.fullName).removePrefix(prefix).trimStart(' ', '·')
            .replace("🔴", "红").replace("🟢", "绿").replace("🟡", "黄")
            .replace("红灯", "红").replace("绿灯", "绿").replace("黄灯", "黄")
        fun fits(candidate: String): Boolean {
            if (candidate.length > NavigationNotificationParser.MAX_CHIP_LENGTH) return false
            val width = candidate.fold(0) { sum, ch ->
                sum + when (ch) {
                    in '0'..'9', 'k', 's' -> 58
                    '.', '·' -> 30
                    'm' -> 90
                    else -> 100
                }
            }
            return width * fontScale.coerceAtLeast(0.85f) <= 500f
        }
        val warning = stopWarning.matchEntire(content)?.groupValues?.get(1)
        if (warning != null && prefix.length + warning.length <= NavigationNotificationParser.MAX_CHIP_LENGTH)
            return prefix + warning
        val compact = content.replace("公里", "km").replace("米", "m").replace(Regex("""(?<=[m米])后(?=左转|右转|直行|掉头)"""), "")
        if (compact.firstOrNull() in listOf('红', '黄', '绿') && "秒" in compact) {
            val countdown = compact.substringBefore('秒')
            if (countdown.drop(1).toIntOrNull() != null && countdown.length <= 4) {
                val signal = prefix + countdown + "s"
                val dir = compact.substringAfter('秒').takeIf { it in arrows.values }.orEmpty()
                return if (fits(signal + dir)) signal + dir else signal
            }
        }
        val arrow = arrows.entries.firstOrNull { compact.endsWith(it.key) }
        if (arrow != null) {
            val unit = compact.removeSuffix(arrow.key)
            if (justDistance.matches(unit)) {
                val friendly = unit.replace("km", "公里").replace("m", "米") + arrow.key
                val full = prefix + "·" + friendly
                if (fontScale <= 1.05f && full.length <= 9) return full
                val terse = prefix + unit + arrow.value
                if (terse.length <= NavigationNotificationParser.MAX_CHIP_LENGTH) return terse
            }
        }
        if (fits(prefix + content)) return prefix + content
        val short = if (arrow == null) compact else compact.removeSuffix(arrow.key) + arrow.value
        if (fits(prefix + short)) return prefix + short
        if (short.lastOrNull()?.toString() in arrows.values && prefix.length + short.length <=
            NavigationNotificationParser.MAX_CHIP_LENGTH) return prefix + short
        val distance = step.find(short)?.value
        if (distance != null && prefix.length + distance.length <= NavigationNotificationParser.MAX_CHIP_LENGTH)
            return prefix + distance
        // Never substring a number, a route identifier or a surrogate pair.
        val action = when {
            short.contains("下车") -> "下车"
            short.startsWith("换乘") -> "换乘"
            short.startsWith("步行") -> "步行"
            short.startsWith("骑行") -> "骑行"
            short.startsWith("电动车") -> "电动车"
            short.contains("到站") -> "到站"
            else -> short
        }
        return if (prefix.length + action.length <= NavigationNotificationParser.MAX_CHIP_LENGTH)
            prefix + action else prefix
    }

    @JvmStatic
    fun forMap(pkg: String, state: NavigationState, fontScale: Float): NavigationState {
        val source = NavigationSource.fromPackage(pkg) ?: return state
        if (state.sourceName == source.fullName) return state
        val label = source.fullName + " · " + state.mode.label
        val route = if (fontScale > 1.15f) state.compactRoute else state.route
        val detail = listOf(route, state.detail.takeUnless { it == state.title || it == "正在为您导航" }.orEmpty())
            .filter { it.isNotBlank() }.joinToString(" · ")
        val extra = state.subContent.takeUnless { it.isBlank() || detail.contains(it) || it.startsWith(label) }
        return state.copy(
            sourceName = source.fullName,
            detail = detail.ifBlank { state.detail },
            subContent = if (extra != null) "$label · $extra" else label,
            chipText = shortText(source, stepChip(state) ?: state.chipText, fontScale)
        )
    }

    @JvmStatic
    fun acceptsReturn(pkg: String, uid: Int, creatorPackage: String?, creatorUid: Int, isActivity: Boolean): Boolean =
        EmbeddedSettingsPolicy.isHostPackage(pkg) && uid >= 0 && creatorPackage == pkg && creatorUid == uid && isActivity

    /** Only accept a direct activity owned by this specific map. Fallback opens its own launcher. */
    fun returnIntent(ctx: Context, pkg: String, uid: Int, original: PendingIntent?): PendingIntent? {
        if (!EmbeddedSettingsPolicy.isHostPackage(pkg)) return null
        if (original != null && Build.VERSION.SDK_INT >= 31 &&
            acceptsReturn(pkg, uid, original.creatorPackage, original.creatorUid, original.isActivity)) return original
        return runCatching {
            val launch = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return null
            if (launch.component?.packageName != pkg) return null
            PendingIntent.getActivity(ctx, pkg.hashCode(), launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }.getOrNull()
    }
}
