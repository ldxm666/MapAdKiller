package org.navkit.core

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import org.navkit.core.NavigationNotificationParser.NavigationState

/** Optional Android 16+ sender. No notification listener, host APK changes or framework hooks. */
internal object ModuleLiveUpdate {
    const val METHOD = "nativeNavigation"
    private const val ID = 24202
    private const val MAX_AGE = 15000L
    private const val PLACEHOLDER = "正在为您导航"
    private val accentFormat = Regex("#[0-9A-Fa-f]{6}")
    private val consecutive = Regex("""(直行|左转|右转|掉头|调头)[，, ]*(?:然后|再|随后|接着|→)\s*((?:\d+(?:\.\d+)?(?:米|公里|km|m)后)?(?:直行|左转|右转|掉头|调头))""")

    fun turnsIn(text: String): Pair<String, String>? {
        val match = consecutive.find(text.take(160)) ?: return null
        return match.groupValues[1] to match.groupValues[2]
    }
    private val distance = Regex("""(\d+(?:\.\d+)?)\s*(公里|千米|km|米|m)""", RegexOption.IGNORE_CASE)

    // Host process: coalesce updates on one worker. Never call another process in notify/startForeground.
    private val worker by lazy {
        Handler(HandlerThread("NKLiveSender").apply { start() }.looper)
    }
    private var host: Context? = null
    // Maps emit the icon, distance and road as separate callbacks in the same frame.
    // Keep the newest snapshot at a fixed deadline instead of throttling the second field.
    private const val BATCH_MS = 20L
    private const val MIN_INTERVAL_MS = 250L
    private class Frame(val data: Bundle, val state: NavigationState, val direction: String, val road: String)
    private var pending: Frame? = null
    private val roadWindow = RoadWindow()
    // Optional per-host route data, applied only to module-sent cards, never to the upstream telemetry.
    class PlannedStep(val data: NavigationTelemetry, val points: IntArray)
    @Volatile var drivePlan: ((NavigationTelemetry) -> PlannedStep?)? = null
    private var nextSend = 0L
    private var last: NavigationState? = null
    private var lastOpen: PendingIntent? = null
    private var lastMask: ByteArray? = null
    private var simulationPaused = false
    private var lastAt = 0L

    // Use the upstream chip priority, including signals, before shortening step distances.
    fun guidance(t: NavigationTelemetry): NavigationState? {
        if (!t.hasActionableContent()) return null
        val step = if ("nsdk_ic_" in t.laneGuidance) t.copy(laneGuidance = "") else t
        // Tencent simulation can deliver steps with no foreground notification at all.
        val base = Notification().apply {
            category = Notification.CATEGORY_NAVIGATION
            extras = Bundle().apply { putString(Notification.EXTRA_TITLE, PLACEHOLDER) }
        }
        val parsed = NavigationNotificationParser.parse(base, true, step) ?: return null
        if (parsed.stage != TransitStage.NONE || parsed.mode == NavMode.CRUISE) return parsed
        val rawTurn = step.maneuver.trim()
        val pair = turnsIn(rawTurn)
        val turn = pair?.first ?: rawTurn
        val following = step.followingTurn.ifBlank { pair?.second.orEmpty() }
        val d = distance.find(step.nextStepDistance)
        val now = step.nextStepDistance.trim() == "现在"
        // Keep the imminent action visible even with a long road name. Never use leg distance as trip progress.
        val s = if ((d != null || now) && turn.isNotEmpty() && !distance.containsMatchIn(turn)) {
            val action = turn.removePrefix("后")
            val title = (if (d != null) d.value + "后" else "现在") + when (action) {
                "进入", "驶入", "转入", "去往", "至" -> action + step.nextRoadName
                else -> action
            }
            val body = listOf(step.nextRoadName, parsed.detail)
                .filter { it.isNotBlank() && it != PLACEHOLDER &&
                    it != parsed.subContent && !title.contains(it) }
                .distinct().joinToString(" · ")
            parsed.copy(title = title, detail = body)
        } else parsed
        val route = if (following.isNotBlank() && turn.isNotBlank() && !s.title.contains("→")) {
            // Both instructions share a single line in the system chip's expanded card.
            val title = (s.title + " → " + following)
                .replace("向左前方行驶", "左前方").replace("向右前方行驶", "右前方")
            s.copy(title = title)
        } else s
        val key = when {
            "掉头" in turn || "调头" in turn -> "uturn"
            "左转" in turn || "左前方" in turn -> "left"
            "右转" in turn || "右前方" in turn -> "right"
            "直行" in turn -> "straight"
            "环岛" in turn -> "roundabout"
            s.trafficLightState == TrafficLightState.NONE && s.modeIconKey.startsWith("light_") -> "nav"
            else -> if (d != null && s.modeIconKey == "drive") "nav" else s.modeIconKey
        }
        // A signal takes priority in the chip, not over the next manoeuvre on the card.
        if (s.trafficLightState != TrafficLightState.NONE && s.trafficLightSeconds >= 0) {
            val sub = if (step.signalDirection.isBlank()) s.subContent else
                step.signalDirection + "信号 · " + s.subContent
            return route.copy(modeIconKey = key, subContent = sub)
        }
        val chip = if (now) "现在" else if (d == null) s.chipText else d.groupValues[1].removeSuffix(".0") +
            if (d.groupValues[2].lowercase() in listOf("m", "米")) "m" else "km"
        return route.copy(modeIconKey = key, chipText = chip)
    }

    // Position upcoming manoeuvres on the existing route scale, not at arbitrary equal intervals.
    fun routePoints(t: NavigationTelemetry): IntArray {
        fun meters(text: String): Double? {
            val match = distance.matchEntire(text.trim()) ?: return null
            val value = match.groupValues[1].toDoubleOrNull() ?: return null
            return value * if (match.groupValues[2].lowercase() in listOf("米", "m")) 1 else 1000
        }
        val progress = t.progressPercent
        if (progress !in 0..99 || t.stage != TransitStage.NONE || t.maneuver.isBlank()) return intArrayOf()
        val remaining = meters(t.remainingDistance) ?: return intArrayOf()
        // At a turn the tracker covers the first marker, not the one after it.
        val first = if (t.nextStepDistance.trim() == "现在") 0.0 else meters(t.nextStepDistance) ?: return intArrayOf()
        if (first >= remaining) return intArrayOf()
        val following = t.followingTurn.ifBlank { turnsIn(t.maneuver)?.second.orEmpty() }
        val second = meters(following.substringBefore("后"))
        return listOfNotNull(first, second?.let { first + it })
            .map { progress + Math.round(it / remaining * (100 - progress)).toInt() }
            .filter { it in progress + 1..99 }.distinct().toIntArray()
    }

    // Tencent stops its simulator on Home, without ending the route. Wait for a real fix on resume.
    @Synchronized
    fun onSimulationPause(pkg: String, paused: Boolean) {
        if (host?.packageName != pkg || paused == simulationPaused) return
        simulationPaused = paused
        if (!paused) return
        val step = NavigationTelemetryHub.latestFresh(pkg) ?: return
        if (step.mode == NavMode.DRIVING) send(host, pkg, null, step, lastOpen)
    }

    @Synchronized
    fun send(context: Context?, pkg: String, state: NavigationState?, t: NavigationTelemetry?, open: PendingIntent?) {
        if (context == null || context.packageName != pkg) return
        val app = context.applicationContext ?: context
        val matched = if (t?.mode == NavMode.DRIVING) drivePlan?.invoke(t) else null
        val step = matched?.data ?: t?.takeIf {
            state == null || it.mode == NavMode.DRIVING ||
                ((it.mode == NavMode.WALKING || it.mode == NavMode.CYCLING) && it.progressPercent >= 0 &&
                    it.nextStepDistance.isNotBlank() && it.maneuver.isNotBlank())
        }
        val current = step?.let { guidance(it) } ?: state ?: return
        val paused = simulationPaused && current.mode == NavMode.DRIVING
        val s = if (paused) current.copy(chipText = "模拟暂停", subContent = "模拟暂停 · 返回地图继续",
            trafficLightState = TrafficLightState.NONE, trafficLightSeconds = -1) else current
        val glyph = TurnGlyph.forTurn(step)
        val now = SystemClock.uptimeMillis()
        if (s == last && open == lastOpen && glyph === lastMask && now - lastAt < 20000L) return
        last = s
        lastAt = now
        lastOpen = open
        lastMask = glyph
        val data = Bundle().apply {
            putLong("at", SystemClock.elapsedRealtime())
            putString("title", s.title.take(96))
            putString("text", s.detail.take(160))
            putString("sub", s.subContent.take(80))
            if (step != null && s.progressPercent >= 0) putIntArray("points", matched?.points ?: routePoints(step))
            putString("icon", s.modeIconKey.take(24))
            if (glyph != null) putByteArray("turn", glyph)
            putString("mode", s.mode.name)
            putString("accent", s.accentColorHex)
            putString("signal", signalIcon(s))
            putInt("seconds", s.trafficLightSeconds)
            putInt("progress", s.progressPercent)
            putBoolean("transit", s.stage != TransitStage.NONE)
            if (paused) putBoolean("paused", true)
            if (open != null) putParcelable("open", open)
        }
        host = app
        val scheduled = pending != null
        pending = Frame(data, s, step?.signalDirection.orEmpty(), step?.nextRoadName.orEmpty())
        if (!scheduled) worker.postAtTime(flush, maxOf(now + BATCH_MS, nextSend))
    }

    private val flush = Runnable {
        val (app, data) = synchronized(this) {
            val app = host ?: return@Runnable
            val frame = pending ?: return@Runnable
            pending = null
            // Advance on outgoing updates only; no extra timer or map callbacks.
            val chip = compactText(frame.state, frame.direction, frame.road,
                app.resources.configuration.fontScale, roadWindow)
            frame.data.putString("chip", chip.take(NavigationNotificationParser.MAX_CHIP_LENGTH))
            nextSend = SystemClock.uptimeMillis() + MIN_INTERVAL_MS
            app to frame.data
        }
        deliver(app, data)
    }

    @Synchronized
    fun isActive(pkg: String): Boolean = host?.packageName == pkg

    @Synchronized
    fun end(pkg: String) {
        val app = host ?: return
        if (app.packageName != pkg) return
        host = null
        last = null
        lastOpen = null
        lastMask = null
        simulationPaused = false
        TurnGlyph.clear()
        roadWindow.clear()
        worker.removeCallbacks(flush)
        nextSend = 0L
        pending = null
        worker.post { deliver(app, null) }
    }

    private fun deliver(app: Context, data: Bundle?) {
        try {
            app.contentResolver.call(Uri.parse("content://org.navkit.geoassist.store"), METHOD, null, data)
        } catch (e: Exception) {
            Log.w("NKLive", "Module sender unavailable: " + e.javaClass.simpleName)
        }
    }

    // The tracker represents the traveller, not the upcoming turn or the current signal.
    fun trackerKey(mode: NavMode, icon: String): String? = when (mode) {
        NavMode.DRIVING, NavMode.CRUISE -> "drive"
        NavMode.WALKING -> "walk"
        NavMode.CYCLING -> "bike"
        NavMode.TAXI -> "taxi"
        NavMode.BUS, NavMode.METRO, NavMode.MIXED -> when (icon) {
            "walk", "metro", "bus" -> icon
            else -> if (mode == NavMode.METRO) "metro" else "bus"
        }
        NavMode.SHARE, NavMode.UNKNOWN -> null
    }

    fun signalIcon(s: NavigationState): String? {
        if (s.trafficLightSeconds < 0) return null
        return when (s.trafficLightState) {
            TrafficLightState.RED -> "light_red"
            TrafficLightState.YELLOW -> "light_yellow"
            TrafficLightState.GREEN -> "light_green"
            TrafficLightState.NONE -> null
        }
    }

    // The system owns the chip background. Keep the phase in the card and in the lamp mask.
    @JvmOverloads
    fun compactText(s: NavigationState, signalDirection: String = "", road: String = "", fontScale: Float = 1f,
                    window: RoadWindow = RoadWindow()): String {
        val signal = signalIcon(s)
        if (signal == null && (s.mode == NavMode.DRIVING || s.mode == NavMode.WALKING || s.mode == NavMode.CYCLING))
            return roadChip(s.chipText, road.trim(), fontScale, window, s.modeIconKey)
        window.clear()
        val dot = when (signal) {
            "light_red" -> "🔴"
            "light_green" -> "🟢"
            "light_yellow" -> "🟡"
            else -> return s.chipText
        }
        val arrow = when (signalDirection) {
            "直行" -> "↑"
            "左转" -> "←"
            "右转" -> "→"
            "掉头" -> "↶"
            else -> ""
        }
        return "$dot${s.trafficLightSeconds}秒$arrow"
    }

    private val roadLabel = Regex("""[一-鿿]{2,32}|[GSXY]\d{1,4}""")

    class RoadWindow(private val clock: () -> Long = SystemClock::uptimeMillis) {
        private var name = ""
        private var part = 0
        private var offset = 0
        private var width = 0
        private var shownAt = 0L

        fun clear() { name = ""; part = 0; offset = 0; width = 0 }

        fun label(key: String, names: List<String>): String {
            if (key != name) { clear(); name = key }
            // A second frame (e.g. ETA or progress) can arrive only 250 ms later.
            // Keep the label readable without delaying a new distance, turn or signal.
            val now = clock()
            if (width == 0) shownAt = now
            else if (now - shownAt >= 500) {
                if (offset + width >= names[part].length) { offset = 0; part = (part + 1) % names.size }
                else offset++
                shownAt = now
            }
            return names[part]
        }

        fun slice(road: String, count: Int): String {
            width = count
            offset = minOf(offset, road.length - count)
            return road.substring(offset, offset + count)
        }
    }

    // SystemUI may drop the entire string when it overflows. Estimate the available
    // width in em, not UTF-16 units. Slide only Chinese names, never road numbers.
    private fun roadChip(prefix: String, sign: String, fontScale: Float, window: RoadWindow, turn: String): String {
        // Exit signs can list several destinations. Never splice the end of one onto the start of another.
        val names = if (sign.length in 2..80)
            sign.split(' ', '(', ')', '（', '）').filter { it.isNotEmpty() } else emptyList()
        if ((prefix != "现在" && !distance.matches(prefix)) || names.size !in 1..4 ||
            names.any { !roadLabel.matches(it) || it.startsWith("无名") ||
                it in listOf("内部路", "内部道路", "目的地", "未知道路", "前方道路", "路口", "未命名道路") }) {
            window.clear()
            return prefix
        }
        val road = window.label(turn + ":" + sign, names)
        fun fits(name: String): Boolean {
            val chip = prefix + name
            val em = chip.fold(0) { width, c -> width + when (c) {
                in '0'..'9', 'k' -> 58
                '.' -> 30
                'm' -> 90
                in 'A'..'Z' -> 80
                else -> 100
            } }
            return chip.length <= NavigationNotificationParser.MAX_CHIP_LENGTH &&
                em * fontScale.coerceAtLeast(0.85f) <= 499f
        }
        if (fits(road)) return prefix + window.slice(road, road.length)
        if (road.first() in '一'..'鿿') {
            for (count in minOf(5, road.length - 1) downTo 2) {
                if (fits(road.take(count))) return prefix + window.slice(road, count)
            }
        }
        window.clear()
        return prefix
    }

    // Module process. The provider has already verified the Binder caller, not a package in extras.
    fun receive(ctx: Context, pkg: String, uid: Int, data: Bundle?) {
        if (Build.VERSION.SDK_INT < 36 || !EmbeddedSettingsPolicy.isHostPackage(pkg)) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (data == null) {
            nm.cancel(pkg, ID)
            return
        }
        val age = SystemClock.elapsedRealtime() - data.getLong("at")
        if (age !in 0L..MAX_AGE ||
            !LiveActivityConfig.moduleSender(pkg) || !LiveActivityConfig.readEnabled(pkg) ||
            LiveActivityPlatform.resolveStrategy(ctx, LiveActivityConfig.readPlatform(pkg), false) !=
                LiveActivityPlatform.Strategy.ANDROID_NATIVE || !nm.areNotificationsEnabled() ||
            !LiveActivityPlatform.supportsNativePromoted(ctx)) return
        fun field(key: String, limit: Int) = data.getString(key).orEmpty().take(limit)
        val map = when (pkg) {
            EmbeddedSettingsPolicy.AMAP -> "高德地图"
            EmbeddedSettingsPolicy.BAIDU -> "百度地图"
            EmbeddedSettingsPolicy.TENCENT -> "腾讯地图"
            else -> return
        }
        val modeName = field("mode", 16)
        val mode = NavMode.values().firstOrNull { it.name == modeName } ?: NavMode.UNKNOWN
        val label = "$map · ${mode.label}"
        val title = field("title", 96)
        val sub = field("sub", 80).takeUnless { it == title }.orEmpty()
        val body = field("text", 160).takeUnless { it == title || it == PLACEHOLDER }.orEmpty().ifBlank { sub }
        val accent = field("accent", 7).takeIf { accentFormat.matches(it) }
            ?: NavigationNotificationParser.COLOR_BLUE
        val s = NavigationState(title, body.ifBlank { label }, field("chip", NavigationNotificationParser.MAX_CHIP_LENGTH),
            data.getInt("progress", -1).coerceIn(-1, 100), false, field("icon", 24),
            if (body.isBlank()) "" else if (body.contains(sub)) label else sub, accentColorHex = accent)
        if (s.title.isBlank()) return
        val open = data.getParcelable("open", PendingIntent::class.java)?.takeIf {
            it.creatorUid == uid && it.creatorPackage == pkg && it.isActivity
        } ?: ctx.packageManager.getLaunchIntentForPackage(pkg)?.let {
            PendingIntent.getActivity(ctx, ID, it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        } ?: return
        LiveActivityPublisher.ensureChannel(ctx)
        val signal = field("signal", 16).takeIf { it == "light_red" || it == "light_yellow" || it == "light_green" }
        // Do not leave an expired signal on screen if the map stops sending callbacks.
        val timeout = when {
            signal != null -> (data.getInt("seconds").coerceIn(0, 59) + 1) * 1000L - age
            pkg == EmbeddedSettingsPolicy.TENCENT && data.getBoolean("paused") -> 180000L
            data.getBoolean("transit") -> 300000L
            else -> 60000L
        }
        if (timeout <= 0) return
        val glyph = if (mode == NavMode.DRIVING) TurnGlyph.decode(data.getByteArray("turn")) else null
        val mask = glyph?.takeIf { signal == null }
            ?: HyperIslandPayload.drawNavBadgeBitmap(signal ?: s.modeIconKey, accent, mask = true)
        val action = if (signal != null && s.modeIconKey in listOf("drive", "nav", "cruise")) signal else s.modeIconKey
        val badge = glyph?.let { TurnGlyph.badge(it, accent) }
            ?: HyperIslandPayload.drawNavBadgeBitmap(action, accent, size = 144)
        val builder = Notification.Builder(ctx, LiveActivityPublisher.CHANNEL_ID)
            .setSmallIcon(Icon.createWithBitmap(mask))
            .setLargeIcon(badge).setColor(android.graphics.Color.parseColor(accent))
            .setContentTitle(s.title).setContentText(s.detail).setSubText(s.subContent.ifBlank { null })
            .setContentIntent(open).setCategory(Notification.CATEGORY_NAVIGATION)
            .addAction(Notification.Action.Builder(null as Icon?, "返回$map", open).build())
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setTimeoutAfter(timeout)
        val tracker = if (s.progressPercent < 0) null else trackerKey(mode, s.modeIconKey)?.let {
            Icon.createWithBitmap(HyperIslandPayload.drawNavBadgeBitmap(it, accent))
        }
        val points = data.getIntArray("points")?.takeIf { it.size <= 2 }
        val needsProgressStyle = s.progressPercent >= 0 || LiveActivityPlatform.nativeSurface() != null
        if (!needsProgressStyle || !LiveUpdateCompat.attachProgressStyle(builder, s, tracker, points)) {
            builder.setStyle(Notification.BigTextStyle().bigText(s.detail))
        }
        LiveUpdateCompat.requestPromotion(builder, s)
        val n = builder.build()
        LiveUpdateCompat.applyExtrasInPlace(n, s)
        nm.notify(pkg, ID, n)
    }

    fun cancelAll(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        for (pkg in listOf(EmbeddedSettingsPolicy.AMAP, EmbeddedSettingsPolicy.BAIDU, EmbeddedSettingsPolicy.TENCENT))
            nm.cancel(pkg, ID)
    }
}
