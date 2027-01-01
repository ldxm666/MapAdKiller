package org.navkit.core

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import org.navkit.core.NavigationNotificationParser.NavigationState

/**
 * Unified module-process native island & live-update sender (zero overlays / floating windows).
 *
 * <p>Routes through [IslandCapability.RenderRoute]:
 * HyperOS Custom RemoteViews -> HyperOS Template V2 -> ColorOS Root Fluid Cloud ->
 * Android 16 Multi-Segment Live Updates -> API 26–35 DecoratedCustomViewStyle -> Rich BigText.
 */
internal object ModuleLiveUpdate {
    const val METHOD = "nativeNavigation"
    private const val ID = 24202
    private const val ACTIVE_TAG = "navkit.navigation"
    private const val MAX_AGE = 15000L
    private const val PLACEHOLDER = "正在为您导航"
    private val accentFormat = Regex("#[0-9A-Fa-f]{6}")
    private val consecutive = Regex("""(直行|左转|右转|掉头|调头)[，, ]*(?:然后|再|随后|接着|→)\s*((?:\d+(?:\.\d+)?(?:米|公里|km|m)后)?(?:直行|左转|右转|掉头|调头))""")
    private val distance = Regex("""(\d+(?:\.\d+)?)\s*(公里|千米|km|米|m)""", RegexOption.IGNORE_CASE)

    fun turnsIn(text: String): Pair<String, String>? {
        val match = consecutive.find(text.take(160)) ?: return null
        return match.groupValues[1] to match.groupValues[2]
    }

    // Host process: coalesce updates on one worker. Never call another process in notify/startForeground.
    private val worker by lazy {
        Handler(HandlerThread("NKLiveSender").apply { start() }.looper)
    }
    private var host: Context? = null
    // Maps emit the icon, distance and road as separate callbacks in the same frame.
    // Keep the newest snapshot at a fixed deadline instead of throttling the second field.
    private const val BATCH_MS = 20L
    private const val MIN_INTERVAL_MS = 250L
    private const val RECHECK_MS = 25_000L
    private const val SILENT_RENEW_NOTIFY_MS = 40_000L

    private class Frame(val data: Bundle, val state: NavigationState, val direction: String, val road: String)
    private var pending: Frame? = null

    // Optional per-host route data, applied only to module-sent cards, never to the upstream telemetry.
    class PlannedStep(val data: NavigationTelemetry, val points: IntArray)
    @Volatile var drivePlan: ((NavigationTelemetry) -> PlannedStep?)? = null
    private var nextSend = 0L
    private var last: NavigationState? = null
    private var lastOpen: PendingIntent? = null
    private var lastMask: ByteArray? = null
    private var simulationPaused = false
    private var lastAt = 0L
    private var lastSession: NavigationSession? = null
    private var lastWindowFrame: Bundle? = null
    private var lastBaseChip = ""
    private var lastLegs = emptyList<NavigationLeg>()
    private var lastLeg = -1
    private var sequence = 0L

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
                .filter {
                    it.isNotBlank() && it != PLACEHOLDER &&
                        it != parsed.subContent && !title.contains(it)
                }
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
        val step = NavigationTelemetryHub.latestFresh(pkg) ?: NavigationTelemetryHub.latestStationary(pkg) ?: return
        if (step.mode == NavMode.DRIVING) send(host, pkg, null, step, lastOpen)
    }

    private fun isRichState(s: NavigationState): Boolean {
        if (s.stage != TransitStage.NONE) return true
        if (s.modeIconKey in setOf("left", "right", "uturn", "roundabout", "straight", "arrive", "metro", "bus", "transfer", "wait")) {
            return true
        }
        return NavigationArtwork.direction(s) != null
    }

    private fun isDegradedSummary(s: NavigationState): Boolean {
        if (s.stage != TransitStage.NONE) return false
        if (s.trafficLightState != TrafficLightState.NONE && s.trafficLightSeconds >= 0) return false
        if (NavigationArtwork.direction(s) != null) return false
        return s.modeIconKey in setOf("drive", "nav", "walk", "bike", "cruise")
    }

    @Synchronized
    fun send(context: Context?, pkg: String, state: NavigationState?, t: NavigationTelemetry?, open: PendingIntent?) {
        if (context == null || context.packageName != pkg) return
        if (t != null && t.sessionId != 0L && !NavigationTelemetryHub.isCurrent(pkg, t)) return
        val app = context.applicationContext ?: context
        val session = NavigationTelemetryHub.session(pkg)
        if (t != null && t.sessionId != 0L && session.id != t.sessionId) return
        if (session.id != lastSession?.id) {
            simulationPaused = false
            lastOpen = null
            lastWindowFrame = null
            lastBaseChip = ""
        }
        val compatible = t?.takeIf {
            state == null || state.mode == NavMode.UNKNOWN || state.mode == it.mode ||
                state.mode == NavMode.EBIKE && it.mode == NavMode.CYCLING
        }
        val matched = if (compatible?.mode == NavMode.DRIVING) drivePlan?.invoke(compatible) else null
        val step = matched?.data ?: compatible?.takeIf {
            state == null || it.mode == NavMode.DRIVING ||
                ((it.mode == NavMode.WALKING || it.mode == NavMode.CYCLING || it.mode == NavMode.EBIKE) &&
                    it.nextStepDistance.isNotBlank() && it.maneuver.isNotBlank())
        }
        val rawCurrent = step?.let { guidance(it) } ?: state ?: return
        val now = SystemClock.uptimeMillis()

        // Stationary anti-degradation guard: never let a bare foreground summary (e.g. "剩余25分钟")
        // overwrite a richer maneuver/step/transit state while stationary within STATIONARY_HOLD_MS.
        val prevState = last
        val current = if (step == null && prevState != null && session == lastSession &&
            (now - lastAt) in 0L..NavigationTelemetryHub.STATIONARY_HOLD_MS &&
            isRichState(prevState) && isDegradedSummary(rawCurrent)
        ) {
            val freshMeta = rawCurrent.detail.takeIf { it.isNotBlank() && it != PLACEHOLDER && it != prevState.title }
            prevState.copy(
                detail = freshMeta ?: prevState.detail,
                subContent = rawCurrent.subContent.ifBlank { prevState.subContent },
                trafficLightState = TrafficLightState.NONE,
                trafficLightSeconds = -1
            )
        } else {
            rawCurrent
        }

        val paused = simulationPaused && current.mode == NavMode.DRIVING
        val s = when {
            paused -> current.copy(
                chipText = "模拟暂停",
                subContent = "模拟暂停 · 返回地图继续",
                trafficLightState = TrafficLightState.NONE,
                trafficLightSeconds = -1
            )
            state?.mode == NavMode.EBIKE && current.mode == NavMode.CYCLING -> current.copy(mode = NavMode.EBIKE)
            else -> current
        }
        val glyph = TurnGlyph.forTurn(step)
        val target = open?.takeIf {
            it.creatorUid == android.os.Process.myUid() &&
                it.creatorPackage == pkg &&
                (Build.VERSION.SDK_INT < 31 || it.isActivity)
        } ?: lastOpen
        val journey = step ?: compatible
        if (session == lastSession && s == last && target == lastOpen && glyph === lastMask &&
            lastLegs == journey?.legs.orEmpty() && lastLeg == (journey?.currentLeg ?: -1) &&
            now - lastAt < 20000L
        ) return
        lastLegs = journey?.legs.orEmpty()
        lastLeg = journey?.currentLeg ?: -1
        last = s
        lastAt = now
        lastOpen = target
        lastSession = session
        lastMask = glyph
        val data = Bundle().apply {
            putLong("at", SystemClock.elapsedRealtime())
            putLong("session", session.id)
            putLong("activated", session.activatedAt)
            putLong("sequence", ++sequence)
            if (s.route.isNotBlank()) {
                putString("route", s.route)
                putString("compactRoute", s.compactRoute)
            }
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
            if (target != null) putParcelable("open", target)
            // Always write structured legs/stops/boarding/transfer data for native cards.
            NavigationCardData.write(this, journey)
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
            // Stable collapsed chip: never scroll road substrings every 500ms in live pills.
            val chip = NavigationPresentation.stepChip(frame.state)
                ?: compactText(frame.state, frame.direction, "", app.resources.configuration.fontScale)
            frame.data.putString("chip", chip.take(NavigationNotificationParser.MAX_CHIP_LENGTH))
            val signal = frame.data.getString("signal")
            if (signal == null) {
                lastBaseChip = chip.take(NavigationNotificationParser.MAX_CHIP_LENGTH)
            }
            lastWindowFrame = frame.data
            worker.removeCallbacks(recheck)
            worker.removeCallbacks(signalExpiryRecheck)
            if (!frame.data.getBoolean("paused")) {
                if (signal != null) {
                    val sec = frame.data.getInt("seconds", 0).coerceIn(0, 59)
                    // Schedule clean recovery right when the countdown finishes so the card never vanishes.
                    worker.postDelayed(signalExpiryRecheck, (sec + 1) * 1000L + 150L)
                } else {
                    worker.postDelayed(recheck, RECHECK_MS)
                }
            }
            nextSend = SystemClock.uptimeMillis() + MIN_INTERVAL_MS
            app to frame.data
        }
        deliver(app, data)
    }

    /** A fresh SDK sample need not change the displayed text. In poor GPS conditions the
     * map's own ongoing navigation service can bridge a short gap, never an expired signal. */
    fun mayRenew(ageMs: Long, fresh: Boolean, service: Boolean, signal: Boolean, paused: Boolean): Boolean =
        !signal && !paused && ageMs >= 0 && (fresh || service && ageMs < 120_000L)

    private val recheck = Runnable { recheckNavigation() }
    private val signalExpiryRecheck = Runnable { expireTrafficSignal() }

    /** Strip an expired traffic-light signal without dropping the underlying navigation card. */
    private fun expireTrafficSignal() {
        val (app, cleared) = synchronized(this) {
            val app = host ?: return
            val frame = lastWindowFrame ?: return
            val session = lastSession ?: return
            if (pending != null || frame.getString("signal") == null) return
            val pkg = app.packageName
            if (NavigationTelemetryHub.currentSessionId(pkg) != frame.getLong("session")) return
            val now = SystemClock.elapsedRealtime()
            val updated = Bundle(frame).apply {
                remove("signal")
                putInt("seconds", -1)
                if (lastBaseChip.isNotBlank()) putString("chip", lastBaseChip)
                val curIcon = getString("icon").orEmpty()
                if (curIcon.startsWith("light_")) putString("icon", "drive")
                putLong("at", now)
                putLong("sequence", ++sequence)
                putLong("activated", session.activatedAt)
            }
            lastWindowFrame = updated
            worker.removeCallbacks(recheck)
            worker.postDelayed(recheck, RECHECK_MS)
            app to updated
        }
        deliver(app, cleared)
    }

    private fun hasActiveNavigationService(app: Context, pkg: String, open: PendingIntent?): Boolean {
        return runCatching {
            val nm = app.getSystemService(NotificationManager::class.java) ?: return false
            nm.activeNotifications?.any { own ->
                if (own.packageName != pkg) return@any false
                val n = own.notification ?: return@any false
                val ongoing = (n.flags and (Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_ONGOING_EVENT)) != 0
                if (!ongoing) return@any false
                val cat = n.category
                val isNavCat = cat == Notification.CATEGORY_NAVIGATION || cat == Notification.CATEGORY_TRANSPORT
                val matchesIntent = open != null && n.contentIntent == open
                val ch = if (Build.VERSION.SDK_INT >= 26) n.channelId.orEmpty().lowercase() else ""
                val knownChannel = when (pkg) {
                    EmbeddedSettingsPolicy.AMAP -> own.id == 99910001 || ch == "route_channel_id" || ch.contains("navi") || ch.contains("bus")
                    EmbeddedSettingsPolicy.BAIDU -> ch.contains("bus") || ch.contains("carguide") || ch.contains("navi") || ch.contains("walk")
                    EmbeddedSettingsPolicy.TENCENT -> ch.contains("island") || ch.contains("navi") || ch.contains("route") || ch.contains("bus")
                    else -> false
                }
                isNavCat || matchesIntent || knownChannel
            } == true
        }.getOrDefault(false)
    }

    private fun recheckNavigation() {
        val app: Context
        val frame: Bundle
        val open: PendingIntent?
        synchronized(this) {
            app = host ?: return
            frame = lastWindowFrame ?: return
            open = lastOpen
        }
        val pkg = app.packageName
        val id = frame.getLong("session")
        if (NavigationTelemetryHub.currentSessionId(pkg) != id || !LiveActivityConfig.moduleRelayActive(app)) {
            return
        }
        val sample = NavigationTelemetryHub.latestFresh(pkg)
        val fresh = sample != null && sample.sessionId == id &&
            sample.trafficLightState == TrafficLightState.NONE && sample.hasActionableContent()
        val service = !fresh && hasActiveNavigationService(app, pkg, open)
        val now = SystemClock.elapsedRealtime()
        val evidence = frame.getLong("lastSampleAt", frame.getLong("at"))
        if (!mayRenew(now - evidence, fresh, service, frame.getString("signal") != null, frame.getBoolean("paused"))) {
            return
        }
        val renewed = synchronized(this) {
            val session = lastSession ?: return
            if (pending != null || lastWindowFrame !== frame || session.id != id) return
            worker.postDelayed(recheck, RECHECK_MS)
            Bundle(frame).apply {
                putLong("lastSampleAt", if (fresh) now else evidence)
                putLong("at", now)
                putLong("sequence", ++sequence)
                putLong("activated", session.activatedAt)
            }.also { lastWindowFrame = it }
        }
        deliver(app, renewed)
    }

    @Synchronized
    fun isActive(pkg: String): Boolean = host?.packageName == pkg

    @Synchronized
    fun resume(pkg: String, session: NavigationSession) {
        val app = host ?: return
        if (app.packageName != pkg || session.id != lastSession?.id || simulationPaused) return
        val frame = pending
        if (frame != null) {
            // The first batch may not have left the host yet. Do not let resume overtake it.
            frame.data.putLong("activated", session.activatedAt)
            lastSession = session
            return
        }
        val data = Bundle().apply {
            putLong("at", SystemClock.elapsedRealtime())
            putLong("session", session.id)
            putLong("activated", session.activatedAt)
            putLong("sequence", ++sequence)
            putBoolean("resume", true)
        }
        lastSession = session
        worker.post { deliver(app, data) }
    }

    @Synchronized
    @JvmOverloads
    fun end(pkg: String, sessionId: Long = 0L) {
        val app = host ?: return
        if (app.packageName != pkg) return
        val session = lastSession ?: return
        if (sessionId != 0L && session.id != sessionId) return
        val end = Bundle().apply {
            putLong("at", SystemClock.elapsedRealtime())
            putLong("session", session.id)
            putLong("sequence", ++sequence)
            putBoolean("end", true)
        }
        host = null
        lastSession = null
        last = null
        lastOpen = null
        lastMask = null
        lastWindowFrame = null
        lastBaseChip = ""
        lastLegs = emptyList()
        lastLeg = -1
        simulationPaused = false
        TurnGlyph.clear()
        worker.removeCallbacks(flush)
        worker.removeCallbacks(recheck)
        worker.removeCallbacks(signalExpiryRecheck)
        nextSend = 0L
        pending = null
        worker.post { deliver(app, end) }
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
        NavMode.CYCLING, NavMode.EBIKE -> "bike"
        NavMode.TAXI -> "taxi"
        NavMode.BUS, NavMode.METRO, NavMode.MIXED -> when (icon) {
            "walk", "bike", "taxi", "metro", "bus" -> icon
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
    fun compactText(
        s: NavigationState,
        signalDirection: String = "",
        road: String = "",
        fontScale: Float = 1f,
        window: RoadWindow = RoadWindow()
    ): String {
        val signal = signalIcon(s)
        if (signal == null && (s.mode == NavMode.DRIVING || s.mode == NavMode.WALKING ||
                s.mode == NavMode.CYCLING || s.mode == NavMode.EBIKE)
        ) {
            return roadChip(s.chipText, road.trim(), fontScale, window, s.modeIconKey)
        }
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

    private fun roadChip(prefix: String, sign: String, fontScale: Float, window: RoadWindow, turn: String): String {
        val names = if (sign.length in 2..80)
            sign.split(' ', '(', ')', '（', '）').filter { it.isNotEmpty() } else emptyList()
        if ((prefix != "现在" && !distance.matches(prefix)) || names.size !in 1..4 ||
            names.any {
                !roadLabel.matches(it) || it.startsWith("无名") ||
                    it in listOf("内部路", "内部道路", "目的地", "未知道路", "前方道路", "路口", "未命名道路")
            }
        ) {
            window.clear()
            return prefix
        }
        val road = window.label(turn + ":" + sign, names)
        fun fits(name: String): Boolean {
            val chip = prefix + name
            val em = chip.fold(0) { width, c ->
                width + when (c) {
                    in '0'..'9', 'k' -> 58
                    '.' -> 30
                    'm' -> 90
                    in 'A'..'Z' -> 80
                    else -> 100
                }
            }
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

    // ── Module Process: Arbitration, Capability Routing, Anti-Flicker Publication ──

    private class Card(
        val state: NavigationState,
        val cardData: NavigationCardData,
        val uid: Int,
        val mapName: String,
        val open: PendingIntent,
        val signal: String?,
        val turnMaskBytes: ByteArray?,
        val points: IntArray?
    )

    private val cards = NavigationArbiter<Card>()
    private var visible: NavigationArbiter.Entry<Card>? = null
    private var expiry: Runnable? = null
    private var lastPublishedKey: String? = null
    private var lastPublishedSession: String? = null
    private var lastNotifyAtMs: Long = 0L
    @Volatile private var hookProbeDispatched: Boolean = false
    @Volatile private var colorOsColdStartVerifyScheduled: Boolean = false

    /** Wake standalone module process once on ColorOS startup so it can ping SystemUI and record boot-scoped readiness. */
    fun probeHookStatus(context: Context?) {
        if (context == null || hookProbeDispatched) return
        hookProbeDispatched = true
        val app = context.applicationContext ?: context
        worker.post {
            deliver(app, Bundle().apply { putBoolean("probe", true) })
        }
    }

    @Suppress("DEPRECATION")
    private fun extractPendingIntent(data: Bundle): PendingIntent? {
        return if (Build.VERSION.SDK_INT >= 33) {
            data.getParcelable("open", PendingIntent::class.java)
        } else {
            data.getParcelable("open")
        }
    }

    // Module process. The provider has already verified the Binder caller, not a package in extras.
    @Synchronized
    fun receive(ctx: Context, pkg: String, uid: Int, data: Bundle?) {
        if (Build.VERSION.SDK_INT < 26 || !EmbeddedSettingsPolicy.isHostPackage(pkg)) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (data == null) {
            // Older hosts only know their package-specific tag. Never cancel a current session.
            nm.cancel(pkg, ID)
            return
        }
        IslandCapability.registerPongReceiver(ctx)
        IslandCapability.sendHookPing(ctx)
        if (data.getBoolean("probe")) {
            val appCtx = ctx.applicationContext ?: ctx
            IslandCapability.sendHookPing(appCtx, force = true)
            for (delayMs in longArrayOf(500L, 1500L)) {
                worker.postDelayed({
                    val s = IslandCapability.probe(appCtx, appCtx.packageName, isEmbedded = false, hostAuthorizedHyperOs = false)
                    if (s.vendor == IslandCapability.Vendor.COLOROS) {
                        LiveActivityConfig.writeColorOsSysUiHookBoot(appCtx, s.colorOsSystemUiHookActive)
                    }
                }, delayMs)
            }
            return
        }

        val now = SystemClock.elapsedRealtime()
        val age = now - data.getLong("at")
        val session = data.getLong("session")
        val activation = data.getLong("activated")
        val seq = data.getLong("sequence")
        val latest = SystemClock.elapsedRealtimeNanos()
        val eventAge = now - data.getLong("eventAt", data.getLong("at"))
        if (age < 0L || session !in 1L..latest || seq <= 0L) return
        if (data.getBoolean("end")) {
            if (cards.end(pkg, session, seq)) publishWinner(ctx, nm)
            return
        }
        if (eventAge !in 0L..MAX_AGE || age > 300000L || activation !in session..latest) return
        if (!canPublish(ctx, nm, pkg)) {
            cards.discard(pkg)
            publishWinner(ctx, nm)
            return
        }
        if (data.getBoolean("resume")) {
            if (cards.resume(pkg, session, activation, seq, now)) publishWinner(ctx, nm)
            return
        }
        fun field(key: String, limit: Int) = data.getString(key).orEmpty().take(limit)
        val map = NavigationSource.fromPackage(pkg)?.fullName ?: return
        val modeName = field("mode", 16)
        val mode = NavMode.values().firstOrNull { it.name == modeName } ?: NavMode.UNKNOWN
        val title = field("title", 96)
        val sub = field("sub", 80).takeUnless { it == title }.orEmpty()
        val body = field("text", 160).takeUnless { it == title || it == PLACEHOLDER }.orEmpty().ifBlank { sub }
        val accent = field("accent", 7).takeIf { accentFormat.matches(it) }
            ?: NavigationNotificationParser.COLOR_BLUE
        val raw = NavigationState(
            title = title,
            detail = body,
            chipText = field("chip", NavigationNotificationParser.MAX_CHIP_LENGTH),
            progressPercent = data.getInt("progress", -1).coerceIn(-1, 100),
            indeterminate = false,
            modeIconKey = field("icon", 24),
            subContent = sub,
            mode = mode,
            accentColorHex = accent,
            route = field("route", 26),
            compactRoute = field("compactRoute", 14)
        )
        if (raw.title.isBlank()) return
        val s = NavigationPresentation.forMap(pkg, raw, ctx.resources.configuration.fontScale)
        val open = NavigationPresentation.returnIntent(ctx, pkg, uid, extractPendingIntent(data)) ?: return
        val signal = field("signal", 16).takeIf { it == "light_red" || it == "light_yellow" || it == "light_green" }
        val timeout = when {
            signal != null -> (data.getInt("seconds").coerceIn(0, 59) + 1) * 1000L - age
            pkg == EmbeddedSettingsPolicy.TENCENT && data.getBoolean("paused") -> 180000L - age
            data.getBoolean("transit") -> 300000L - age
            else -> 60000L - age
        }
        if (timeout <= 0) return

        val cardData = NavigationCardData.read(data, s)
        val card = Card(
            state = s,
            cardData = cardData,
            uid = uid,
            mapName = map,
            open = open,
            signal = signal,
            turnMaskBytes = data.getByteArray("turn"),
            points = data.getIntArray("points")?.takeIf { it.size <= 2 }
        )
        val incoming = NavigationArbiter.Entry(
            pkg, session, activation, seq, now + timeout, data.getBoolean("paused"), card
        )
        if (cards.offer(incoming)) publishWinner(ctx, nm, incoming)
    }

    private fun resolveModuleRoute(ctx: Context, pkg: String): Pair<IslandCapability.Snapshot, IslandCapability.RenderRoute?> {
        val overrideMode = LiveActivityConfig.readPlatform(pkg)
        var snap = IslandCapability.probe(ctx, ctx.packageName, isEmbedded = false, hostAuthorizedHyperOs = false)
        if (snap.vendor == IslandCapability.Vendor.COLOROS) {
            if (snap.colorOsSystemUiHookActive) {
                LiveActivityConfig.writeColorOsSysUiHookBoot(ctx, true)
            } else if (LiveActivityConfig.isColorOsSysUiHookConfirmed(ctx)) {
                // Module process cold-started before async ACTION_PONG arrived: honor current-boot
                // confirmation immediately so frame 1 is not dropped, and re-verify after 400ms.
                snap = snap.copy(
                    colorOsSystemUiHookActive = true,
                    preferredRoute = IslandCapability.RenderRoute.COLOROS_ROOT_FLUID_CLOUD
                )
                if (!colorOsColdStartVerifyScheduled) {
                    colorOsColdStartVerifyScheduled = true
                    val appCtx = ctx.applicationContext ?: ctx
                    worker.postDelayed({
                        colorOsColdStartVerifyScheduled = false
                        val check = IslandCapability.probe(appCtx, appCtx.packageName, isEmbedded = false, hostAuthorizedHyperOs = false)
                        if (check.vendor == IslandCapability.Vendor.COLOROS && !check.colorOsSystemUiHookActive) {
                            LiveActivityConfig.writeColorOsSysUiHookBoot(appCtx, false)
                            val nm = appCtx.getSystemService(NotificationManager::class.java)
                            if (nm != null) publishWinner(appCtx, nm)
                        }
                    }, 400L)
                }
            }
        }
        val route = LiveActivityPlatform.resolveRouteFromSnapshot(snap, overrideMode, hostAuthorizedHyperOs = false)
        return snap to route
    }

    private fun canPublish(ctx: Context, nm: NotificationManager, pkg: String): Boolean {
        if (!LiveActivityConfig.readEnabled(pkg) || !nm.areNotificationsEnabled()) return false
        val overrideMode = LiveActivityConfig.readPlatform(pkg)
        if (overrideMode == LiveActivityConfig.PLATFORM_OFF) return false
        val (snap, route) = resolveModuleRoute(ctx, pkg)
        if (route == null) return false
        if (route == IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE) {
            return LiveActivityConfig.moduleSender(pkg) &&
                Build.VERSION.SDK_INT >= 36 &&
                (snap.canPostPromoted || LiveActivityPlatform.isHyperOsLiveUpdateSupported(ctx))
        }
        return true
    }

    private fun buildNotification(
        ctx: Context,
        snap: IslandCapability.Snapshot,
        route: IslandCapability.RenderRoute,
        card: Card,
        firstFrame: Boolean,
        timeoutMs: Long,
        islandStyle: Int = LiveActivityConfig.islandStyle()
    ): Notification {
        LiveActivityPublisher.ensureChannel(ctx)
        val style = LiveActivityConfig.normalizeStyle(islandStyle)
        val s = card.state
        val cardData = card.cardData
        val accent = s.accentColorHex
        val glyph = if (s.mode == NavMode.DRIVING) TurnGlyph.decode(card.turnMaskBytes) else null
        val relayPreview = if (style == LiveActivityConfig.STYLE_RELAY) {
            NavigationCardData.toRelayPresentation(cardData, s)
        } else null
        val mask = if (relayPreview != null) {
            NavigationArtwork.relaySmallIcon(relayPreview.iconKey.ifBlank { cardData.symbol }, 64, Color.WHITE)
        } else {
            glyph?.takeIf { card.signal == null }
                ?: HyperIslandPayload.drawNavBadgeBitmap(card.signal ?: s.modeIconKey, accent, mask = true)
        }
        val smallIcon = Icon.createWithBitmap(mask)
        val largeIconPx = if (route == IslandCapability.RenderRoute.HYPEROS_CUSTOM_RV &&
            style == LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE
        ) 96 else 224
        val largeIcon = if (relayPreview != null) {
            NavigationArtwork.relayMark(cardData, relayPreview, 192)
        } else {
            NavigationArtwork.iconForCard(cardData, largeIconPx, withDarkTileBackdrop = true)
        }

        val builder = Notification.Builder(ctx, LiveActivityPublisher.CHANNEL_ID)
            .setSmallIcon(smallIcon)
            .setLargeIcon(largeIcon)
            .setColor(
                if (style == LiveActivityConfig.STYLE_RELAY) NavigationArtwork.COLOR_RELAY_ACCENT
                else runCatching { Color.parseColor(accent) }.getOrDefault(0xFF1A73E8.toInt())
            )
            .setContentTitle(LiveUpdateCompat.title(s))
            .setContentText(s.detail)
            .setSubText(s.subContent.ifBlank { cardData.sourceLabel })
            .setContentIntent(card.open)
            .setCategory(Notification.CATEGORY_NAVIGATION)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setTimeoutAfter(timeoutMs.coerceAtLeast(1000L))

        if (style != LiveActivityConfig.STYLE_RELAY) {
            builder.addAction(Notification.Action.Builder(null as Icon?, "返回${card.mapName}", card.open).build())
        }

        val extras = Bundle()

        // Cascading native route dispatch (strictly zero overlays)
        var effectiveRoute = route
        if (effectiveRoute == IslandCapability.RenderRoute.HYPEROS_CUSTOM_RV) {
            when (style) {
                LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE -> {
                    val applied = HyperIslandPayload.applyCustomFocus(
                        ctx, builder, extras, s, cardData, firstFrame,
                        NavigationArtwork.pillIcon(cardData.symbol, 48)
                    )
                    if (applied) {
                        builder.addExtras(extras)
                        return builder.build()
                    }
                    effectiveRoute = when {
                        snap.hyperXmsUnlocked || snap.isInternationalBuild -> IslandCapability.RenderRoute.HYPEROS_TEMPLATE_V2
                        snap.apiLevel >= 36 && snap.canPostPromoted -> IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE
                        snap.apiLevel in 26..35 -> IslandCapability.RenderRoute.NATIVE_CUSTOM_REMOTE_VIEWS
                        else -> IslandCapability.RenderRoute.STANDARD_RICH_NOTIFICATION
                    }
                }
                LiveActivityConfig.STYLE_RELAY -> {
                    val relayApplied = HyperIslandPayload.applyRelayTemplate(
                        ctx, builder, extras, s, cardData, firstFrame
                    )
                    if (relayApplied) {
                        builder.addExtras(extras)
                        return builder.build()
                    }
                    LiveUpdateCompat.applyPromotedRelay(ctx, builder, s, cardData)
                    return builder.build()
                }
                LiveActivityConfig.STYLE_PROGRESS -> {
                    if (Build.VERSION.SDK_INT >= 36 &&
                        (snap.canPostPromoted || LiveActivityPlatform.isHyperOsLiveUpdateSupported(ctx))
                    ) {
                        val promoted = LiveUpdateCompat.applyPromotedLiveUpdate(
                            ctx, builder, s, cardData, null, smallIcon, card.points, LiveActivityConfig.STYLE_PROGRESS
                        )
                        if (promoted) return builder.build()
                    }
                    effectiveRoute = IslandCapability.RenderRoute.HYPEROS_TEMPLATE_V2
                }
            }
        }

        if (effectiveRoute == IslandCapability.RenderRoute.HYPEROS_TEMPLATE_V2) {
            if (style == LiveActivityConfig.STYLE_RELAY) {
                val relayApplied = HyperIslandPayload.applyRelayTemplate(
                    ctx, builder, extras, s, cardData, firstFrame
                )
                if (relayApplied) {
                    builder.addExtras(extras)
                    return builder.build()
                }
            }
            LiveUpdateCompat.applyStandardRichNotification(ctx, builder, s, cardData, largeIcon)
            val n = builder.build()
            val proto = if (snap.hyperFocusProtocol in 1..3) snap.hyperFocusProtocol else 3
            HyperIslandPayload.apply(
                notification = n,
                state = s,
                protocol = proto,
                context = ctx,
                overwriteBareFocus = true,
                card = cardData,
                firstFrame = firstFrame,
                islandStyle = style
            )
            return n
        }

        if (effectiveRoute == IslandCapability.RenderRoute.COLOROS_ROOT_FLUID_CLOUD) {
            if (Build.VERSION.SDK_INT >= 36) {
                LiveUpdateCompat.applyPromotedLiveUpdate(
                    ctx,
                    builder,
                    s,
                    cardData,
                    if (style == LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE) largeIcon else null,
                    if (style == LiveActivityConfig.STYLE_RELAY) null else smallIcon,
                    card.points,
                    style
                )
            } else {
                LiveUpdateCompat.applyStandardRichNotification(ctx, builder, s, cardData, largeIcon)
            }
            ColorOsFluidCloudAdapter.applyColorOsExtras(
                builder = builder,
                extras = extras,
                card = cardData,
                iconBitmap = NavigationArtwork.pillIcon(cardData.symbol, 48),
                rootHookActive = true,
                apiLevel = Build.VERSION.SDK_INT,
                isEmbedded = false,
                firstFrame = firstFrame
            )
            extras.putInt(NavigationCardData.K_STYLE, style)
            builder.addExtras(extras)
            return builder.build()
        }

        if (effectiveRoute == IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE) {
            val promoted = LiveUpdateCompat.applyPromotedLiveUpdate(
                ctx,
                builder,
                s,
                cardData,
                if (style == LiveActivityConfig.STYLE_PROGRESS) null else largeIcon,
                if (style == LiveActivityConfig.STYLE_RELAY) null else smallIcon,
                card.points,
                style
            )
            if (snap.vendor == IslandCapability.Vendor.COLOROS) {
                ColorOsFluidCloudAdapter.applyColorOsExtras(
                    builder = builder,
                    extras = extras,
                    card = cardData,
                    iconBitmap = null,
                    rootHookActive = false,
                    apiLevel = Build.VERSION.SDK_INT,
                    isEmbedded = false,
                    firstFrame = firstFrame
                )
                if (!extras.isEmpty) builder.addExtras(extras)
            }
            if (style != LiveActivityConfig.STYLE_RELAY && !promoted) {
                LiveUpdateCompat.applyStandardRichNotification(ctx, builder, s, cardData, largeIcon)
            }
            return builder.build()
        }

        if (effectiveRoute == IslandCapability.RenderRoute.NATIVE_CUSTOM_REMOTE_VIEWS) {
            if (LiveUpdateCompat.applyNativeCustomRemoteViews(ctx, builder, cardData)) {
                return builder.build()
            }
        }

        LiveUpdateCompat.applyStandardRichNotification(ctx, builder, s, cardData, largeIcon)
        return builder.build()
    }

    /** Semantic content-signature dedup avoids flicker; foreground card is never republished for background fixes. */
    @Synchronized
    private fun publishWinner(ctx: Context, nm: NotificationManager, verified: NavigationArbiter.Entry<Card>? = null) {
        val now = SystemClock.elapsedRealtime()
        var winner = cards.winner(now)
        while (winner != null && winner !== visible && winner !== verified) {
            val candidate = winner
            val allowed = runCatching {
                ctx.packageManager.getPackageUid(candidate.pkg, 0) == candidate.value.uid &&
                    canPublish(ctx, nm, candidate.pkg)
            }.getOrDefault(false)
            if (allowed) break
            cards.discard(candidate.pkg)
            winner = cards.winner(now)
        }

        if (winner == null) {
            if (visible != null) {
                nm.cancel(ACTIVE_TAG, ID)
                visible = null
                lastPublishedKey = null
                lastPublishedSession = null
                lastNotifyAtMs = 0L
            }
        } else {
            val selected = winner
            val (snap, route) = resolveModuleRoute(ctx, selected.pkg)
            if (route == null || !canPublish(ctx, nm, selected.pkg)) {
                if (visible != null) nm.cancel(ACTIVE_TAG, ID)
                visible = null
                lastPublishedKey = null
                lastPublishedSession = null
                lastNotifyAtMs = 0L
            } else {
                val islandStyle = LiveActivityConfig.readIslandStyle(selected.pkg)
                val sessionKey = "${selected.pkg}|${selected.sessionId}"
                val contentKey = "$sessionKey|${route.name}|style=$islandStyle|${selected.value.cardData.contentSignature()}"
                val sameContent = contentKey == lastPublishedKey &&
                    visible?.pkg == selected.pkg &&
                    visible?.sessionId == selected.sessionId
                val needsSilentRenewal = (now - lastNotifyAtMs) >= SILENT_RENEW_NOTIFY_MS

                if (!sameContent || needsSilentRenewal) {
                    if (visible == null) cancelLegacyTags(nm)
                    val firstFrame = lastPublishedSession != sessionKey
                    val n = buildNotification(
                        ctx, snap, route, selected.value, firstFrame, selected.expiresAt - now, islandStyle
                    )
                    nm.notify(ACTIVE_TAG, ID, n)
                    lastPublishedKey = contentKey
                    lastPublishedSession = sessionKey
                    lastNotifyAtMs = now
                }
                visible = selected
            }
        }

        expiry?.let { worker.removeCallbacks(it) }
        expiry = cards.nextExpiry()?.let { next ->
            Runnable { publishWinner(ctx, nm) }.also { worker.postDelayed(it, (next - now).coerceAtLeast(1L)) }
        }
    }

    @Synchronized
    fun cancelAll(ctx: Context) {
        expiry?.let { worker.removeCallbacks(it) }
        expiry = null
        visible = null
        lastPublishedKey = null
        lastPublishedSession = null
        lastNotifyAtMs = 0L
        cards.clear()
        cancelNotification(ctx)
    }

    @Synchronized
    fun cancelNotification(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.cancel(ACTIVE_TAG, ID)
        cancelLegacyTags(nm)
    }

    private fun cancelLegacyTags(nm: NotificationManager) {
        for (pkg in listOf(EmbeddedSettingsPolicy.AMAP, EmbeddedSettingsPolicy.BAIDU, EmbeddedSettingsPolicy.TENCENT)) {
            nm.cancel(pkg, ID)
        }
    }
}
