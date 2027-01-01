package org.navkit.bgeo

import android.os.Bundle
import android.os.SystemClock
import io.github.libxposed.api.XposedInterface
import org.navkit.core.LiveActivityConfig
import org.navkit.core.NavMode
import org.navkit.core.NavigationLeg
import org.navkit.core.NavigationTelemetry
import org.navkit.core.NavigationTelemetryHub
import org.navkit.core.TurnGlyph
import org.navkit.core.TrafficLightState
import org.navkit.core.TransitStage
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import kotlin.math.roundToInt

/**
 * Baidu Map live telemetry capture.
 *
 * Observe-only hooks across driving, traffic lights, walking/cycling, and bus/metro/mixed transit.
 * Publishes normalized [NavigationTelemetry] into [NavigationTelemetryHub] for [MainHook.PKG_BMAP].
 *
 * Rules:
 * - Never blocks or mutates host arguments or return values.
 * - Every hook callback fast-returns `chain.proceed()` when `!LiveActivityConfig.isEnabled()`.
 * - Every class/method/field lookup is wrapped in try/catch and missed targets log at most once.
 */
internal object BaiduLiveTelemetry {

    private const val TAG = "NKBGeoLive"
    private const val PKG = MainHook.PKG_BMAP
    private const val WALK_INFO = "com.baidu.baidumaps.desktopwidget.walkinfo."

    private val loggedMisses = ConcurrentHashMap.newKeySet<String>()
    private val fieldCache = ConcurrentHashMap<String, Field?>()
    private val methodCache = ConcurrentHashMap<String, Method?>()

    // Lightweight cross-callback transit hints so Bus/Metro/Mixed mode and line context stay accurate.
    @Volatile private var routeHasBus = false
    @Volatile private var routeHasSubway = false
    @Volatile private var lastTransitLine = ""
    @Volatile private var lastTargetStop = ""
    @Volatile private var lastArrivalText = ""
    @Volatile private var inTransfer: Method? = null

    private fun NavMode.isWalkBike() = this == NavMode.WALKING || this == NavMode.CYCLING || this == NavMode.EBIKE
    private fun NavMode.isTransit() = this == NavMode.BUS || this == NavMode.METRO || this == NavMode.MIXED

    // Several widget senders can finish asynchronously after another mode has started.
    private fun finishDriving() {
        carPanel = null
        finishIf { it == NavMode.DRIVING }
    }

    private fun finishWalkBike() {
        finishIf { it.isWalkBike() }
    }

    private inline fun finishIf(matches: (NavMode) -> Boolean) {
        // Explicit end may arrive after the telemetry has aged out for rendering.
        val active = NavigationTelemetryHub.latestFresh(PKG, maxAgeMs = Long.MAX_VALUE) ?: return
        if (matches(active.mode)) NavigationTelemetryHub.clear(PKG, active.sessionId)
    }

    private val ETA_HHMM_PATTERN = Pattern.compile("(\\d{1,2}:\\d{2})")
    private val STOP_COUNT_PATTERN = Pattern.compile("(?:还剩|剩余|共)\\s*(\\d+)\\s*站")
    private val MIN_SEC_PATTERN = Pattern.compile("(\\d+\\s*分钟|\\d+\\s*秒|即将到[达站]|车已到站)")

    @JvmStatic
    fun install(cl: ClassLoader) {
        var total = 0
        total += safeInstall("driving") { installDrivingAndTrafficLights(cl) }
        total += safeInstall("walk_bike") { installWalkAndBike(cl) }
        total += safeInstall("bus_metro") { installBusAndMetro(cl) }
        total += safeInstall("lifecycle") { installLifecycleCleanup(cl) }
        H.log(android.util.Log.INFO, TAG, "BaiduLiveTelemetry installed hooks=$total")
    }

    private inline fun safeInstall(section: String, block: () -> Int): Int {
        return try {
            block()
        } catch (t: Throwable) {
            logMissOnce("install:$section", t)
            0
        }
    }

    // =========================================================================
    // 1. Driving & Traffic Lights (In-Nav + Cruise)
    // =========================================================================

    private fun installDrivingAndTrafficLights(cl: ClassLoader): Int {
        var count = 0

        // (a) ExtGuideInnerClient (main-process desktop widget / island hub)
        val innerClientCls = resolveClass(cl, "com.baidu.baidumaps.desktopwidget.walkinfo.v0")
        if (innerClientCls != null) {
            count += hookAllSafe(innerClientCls, "Y", "v0_car") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        handleCarGuideInfo(chain.args.getOrNull(0), isEnd = false)
                    } catch (t: Throwable) {
                        logMissOnce("v0.Y", t)
                    }
                }
                result
            }
            count += hookAllSafe(innerClientCls, "Z", "v0_car_tl") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        handleCarTrafficInfo(chain.args.getOrNull(0), roadName = "", distanceMeters = -1, cruiseOnly = false)
                    } catch (t: Throwable) {
                        logMissOnce("v0.Z", t)
                    }
                }
                result
            }
            count += hookAllSafe(innerClientCls, "a0", "v0_cruise_tl") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        handleCruiseTrafficLightInfo(chain.args.getOrNull(0))
                    } catch (t: Throwable) {
                        logMissOnce("v0.a0", t)
                    }
                }
                result
            }
            count += hookAllSafe(innerClientCls, "O", "v0_end_reason") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        handleSubscribeEnd(chain.args.getOrNull(0))
                    } catch (t: Throwable) {
                        logMissOnce("v0.O", t)
                    }
                }
                result
            }
            count += hookAllSafe(innerClientCls, "N", "v0_end") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        handleSubscribeEnd(chain.args.getOrNull(0))
                    } catch (t: Throwable) {
                        logMissOnce("v0.N", t)
                    }
                }
                result
            }
        }

        // 22.4.0 moved z4 to x4. Match the complete signature before observing an OEM sender.
        val miCar = sender(cl, "a", "h", "ExtCarGuideInfo", "ExtCarTrafficInfo", "boolean")
        if (miCar != null) {
            if (H.hook(miCar, "baidu_oem_car") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        val isEnd = (chain.args.getOrNull(2) as? Boolean) == true
                        handleCarGuideInfo(chain.args.getOrNull(0), isEnd = isEnd)
                        if (!isEnd) {
                            val trafficObj = chain.args.getOrNull(1)
                            if (trafficObj != null) {
                                handleCarTrafficInfo(trafficObj, roadName = "", distanceMeters = -1, cruiseOnly = false)
                            }
                        }
                    } catch (t: Throwable) {
                        logMissOnce("oem_car", t)
                    }
                }
                result
            }) count++
        }

        val miLight = sender(cl, "e", "j", "ExtCruiseTrafficLightInfo")
        if (miLight != null) {
            if (H.hook(miLight, "baidu_oem_cruise") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        handleCruiseTrafficLightInfo(chain.args.getOrNull(0))
                    } catch (t: Throwable) {
                        logMissOnce("oem_cruise", t)
                    }
                }
                result
            }) count++
        }

        // (d) ExtCarGuideInfoParser (f/g build ExtCarGuideInfo directly in driving guide)
        val parserCls = resolveClass(cl, "com.baidu.baidumaps.desktopwidget.walkinfo.ExtCarGuideInfoParser")
        if (parserCls != null) {
            // e still has the name of the manoeuvre drawable. The widget only gets a bitmap.
            count += hookAllSafe(parserCls, "e", "car_panel") { chain ->
                val result = chain.proceed()
                if (result != null && LiveActivityConfig.isEnabled()) {
                    val panel = chain.args.firstOrNull()
                    carPanel = runCatching { readPanel(cl, panel) }.getOrNull()
                    runCatching { handleCarGuideInfo(result, false) }
                }
                result
            }
            for (mName in arrayOf("f", "g")) {
                count += hookAllSafe(parserCls, mName, "car_parser_$mName") { chain ->
                    val result = chain.proceed()
                    if (LiveActivityConfig.isEnabled() && result != null) {
                        try {
                            handleCarGuideInfo(result, isEnd = false)
                        } catch (t: Throwable) {
                            logMissOnce("ExtCarGuideInfoParser.$mName", t)
                        }
                    }
                    result
                }
            }
        }

        return count
    }

    private data class Panel(val road: String, val icon: String, val meters: Int, val time: Long,
                             val turn: String, val leg: Leg?, val progress: Int, val checked: Long = time)
    data class Leg(val following: String, val at: Int, val total: Int)
    @Volatile private var carPanel: Panel? = null

    // RouteGuideInfo is a moving list. Do not search ahead for a similarly named road.
    fun guideLeg(steps: List<*>, road: String, turn: String): Leg? {
        val first = steps.firstOrNull() as? Bundle ?: return null
        fun action(b: Bundle) = when (b.getInt("turnType", -1)) {
            1 -> "直行"
            2 -> "向右前方行驶"
            3 -> "右转"
            5 -> "掉头"
            7 -> "左转"
            8 -> "向左前方行驶"
            11, 18, 34 -> "靠左前方"
            12, 19, 35 -> "靠右前方"
            else -> ""
        }
        if (turn.isBlank() || turn != action(first) || road.isBlank() || road.startsWith("无名") ||
            first.getString("roadName") != road) return null
        val at = first.getInt("addDist", -1)
        val end = steps.last() as? Bundle ?: return null
        val endAt = end.getInt("addDist", -1)
        val length = end.getInt("length", -1)
        if (at < 0 || endAt < at || length < 0) return null
        val total = endAt + length
        if (total <= at) return null
        val single = Leg("", at, total)
        val next = steps.getOrNull(1) as? Bundle ?: return single
        // A planned "straight" (1) may become a left/right fork on the live panel.
        // Only use it when the current panel already confirms that direction.
        if (next.getInt("turnType", -1) == 1) return single
        val gap = next.getInt("addDist", -1) - at
        val following = action(next)
        val name = next.getString("roadName").orEmpty()
        if (gap !in 1..500 || gap != first.getInt("length") || gap >= total - at ||
            name.isBlank() || name == road || name.startsWith("无名") || following.isEmpty()) return single
        return Leg("${gap}米后$following", at, total)
    }

    private fun readPanel(cl: ClassLoader, panel: Any?): Panel? {
        val road = strField(panel, "g")
        val meters = intField(panel, "c", -1)
        val icon = strField(panel, "b")
        val turn = when (icon) {
            "turn_left.png" -> "左转"
            "turn_right.png" -> "右转"
            "turn_front.png" -> "直行"
            "turn_back.png" -> "掉头"
            "turn_right_front.png" -> "向右前方行驶"
            "turn_left_front.png" -> "向左前方行驶"
            "turn_left_side.png", "turn_left_side_ic.png", "turn_left_straight.png" -> "靠左前方"
            "turn_right_side.png", "turn_right_side_ic.png", "turn_right_straight.png" -> "靠右前方"
            else -> return null
        }
        if (road.isBlank() || meters < 0) return null
        TurnGlyph.update(icon, turn) { objField(panel, "a") as? android.graphics.drawable.Drawable }
        val now = SystemClock.uptimeMillis()
        val prev = carPanel
        // Even when the moving list temporarily starts on a different road, the engine
        // still provides whole-trip progress. Never infer it from the approaching turn.
        val engine = runCatching {
            val cls = Class.forName("com.baidu.navisdk.comapi.routeguide.BNRouteGuider", false, cl)
            cls.getMethod("getInstance").invoke(null)
        }.getOrNull()
        val progress = carProgress(invokeObj(engine, "getCarProgress") as? Number)
        if (meters >= 1000)
            return Panel(road, icon, meters, now, turn, null, progress)
        if (prev != null && prev.road == road && prev.icon == icon && meters <= prev.meters &&
            prev.meters < 1000 && now - prev.time in 0..2500 && now - prev.checked in 0..5000) {
            return prev.copy(meters = meters, time = now, progress = progress)
        }
        val leg = runCatching {
            val cls = engine?.javaClass ?: return@runCatching null
            val steps = cls.getMethod("getRouteGuideInfo", Int::class.javaPrimitiveType)
                .invoke(engine, 0) as? List<*> ?: return@runCatching null
            guideLeg(steps, road, turn)
        }.getOrNull()
        return Panel(road, icon, meters, now, turn, leg, progress)
    }

    fun carProgress(value: Number?): Int =
        value?.toFloat()?.takeIf { it in 0f..1f }?.let { (100 * it).toInt() } ?: -1

    // Both fields come from the same rounded widget display, not a raw GPS distance.
    fun panelDistance(distance: String, unit: String, meters: Int): Boolean = when {
        distance == "现在" -> meters in 0..29
        unit == "米" -> distance.toIntOrNull() == meters
        unit == "公里" -> distance.toDoubleOrNull()?.let { kotlin.math.abs(it * 1000 - meters) < 0.5 } == true
        else -> false
    }

    private fun handleCarGuideInfo(info: Any?, isEnd: Boolean) {
        if (isEnd) {
            finishDriving()
            return
        }
        if (info == null) return

        val distance = strField(info, "distance")
        val distanceUnit = strField(info, "distanceUnit")
        val operation = strField(info, "operation")
        val where = strField(info, "where")
        val mainNavInfo = strField(info, "mainNavInfo")
        val subNavInfo = strField(info, "subNavInfo")

        if (distance == "现在" && operation == "到达" && where == "目的地") {
            finishDriving()
            return
        }

        val enrich = LiveActivityConfig.isEnabled() &&
            LiveActivityConfig.platformMode() != LiveActivityConfig.PLATFORM_OFF
        val panel = carPanel?.takeIf {
            enrich && (operation == "进入" || operation == "去往") && where == it.road &&
                SystemClock.uptimeMillis() - it.time in 0..2500 &&
                panelDistance(distance, distanceUnit, it.meters)
        }
        val maneuver = panel?.turn ?: operation.ifEmpty { mainNavInfo }
        val leg = panel?.leg?.takeIf { panel.meters <= it.at }
        val done = if (leg != null) leg.at - panel.meters else 0
        val nextStepDist = joinNonBlank(distance, distanceUnit)
        val nextRoad = where.ifEmpty { subNavInfo }
        val remainDist = formatRemainDist(strField(info, "remainDistance"), strField(info, "remainDistanceUnit"))
        val eta = formatEta(strField(info, "arriveTime"))
        val lanes = listFieldStrings(info, "lineInfoNameList").joinToString("/")

        if (maneuver.isEmpty() && nextStepDist.isEmpty() && nextRoad.isEmpty() && remainDist.isEmpty() && eta.isEmpty()) {
            return
        }

        NavigationTelemetryHub.updateDriving(
            pkg = PKG,
            maneuver = maneuver,
            modeIconKey = mapTurnIcon(maneuver, fallback = "drive"),
            nextStepDistance = nextStepDist,
            nextRoadName = nextRoad,
            remainingDistance = if (leg != null) formatMeters(leg.total - done) else remainDist,
            remainingTime = "",
            etaText = eta,
            laneGuidance = lanes,
            progressPercent = panel?.progress?.takeIf { it >= 0 }
                ?: if (leg != null) (100L * done / leg.total).toInt() else -1,
            followingTurn = if (panel != null && panel.meters <= 500) leg?.following.orEmpty() else "",
            retainProgress = !LiveActivityConfig.nativeSenderActive()
        )
    }

    private fun handleCarTrafficInfo(
        info: Any?,
        roadName: String,
        distanceMeters: Int,
        cruiseOnly: Boolean
    ) {
        if (info == null) {
            if (cruiseOnly) {
                clearCruiseOrTrafficLight()
            }
            return
        }

        val direction = intField(info, "z", -1)
        val color = intField(info, "A", 0)
        val countdown = intField(info, "B", -1)
        val state = mapTrafficColor(color)
        val valid = direction != -1 && state != TrafficLightState.NONE && countdown >= 0
        if (!valid) {
            val prev = NavigationTelemetryHub.latestFresh(PKG)
            if (prev != null && prev.trafficLightState != TrafficLightState.NONE) {
                NavigationTelemetryHub.updateTrafficLight(PKG, TrafficLightState.NONE, -1)
            }
            return
        }

        val seconds = if (countdown in 1..999) countdown else -1
        val distText = if (distanceMeters > 0) formatMeters(distanceMeters) else ""

        if (cruiseOnly) {
            NavigationTelemetryHub.mergePartial(PKG) { prev ->
                val activeNav = prev != null && prev.mode != NavMode.UNKNOWN && prev.mode != NavMode.CRUISE
                val base = prev ?: NavigationTelemetry(
                    mode = NavMode.CRUISE,
                    maneuver = "路况巡航",
                    modeIconKey = "cruise",
                    sourceKind = "vendor_sdk"
                )
                base.copy(
                    mode = if (activeNav) base.mode else NavMode.CRUISE,
                    maneuver = if (activeNav) base.maneuver else "路况巡航",
                    modeIconKey = if (activeNav) base.modeIconKey else "cruise",
                    trafficLightState = state,
                    trafficLightSeconds = seconds,
                    nextRoadName = roadName.ifEmpty { base.nextRoadName },
                    nextStepDistance = distText.ifEmpty { base.nextStepDistance },
                    sourceKind = "vendor_sdk",
                    timestampMs = SystemClock.uptimeMillis()
                )
            }
        } else {
            NavigationTelemetryHub.updateTrafficLight(
                pkg = PKG,
                state = state,
                seconds = seconds,
                roadName = roadName,
                distance = distText,
                // ExtCarTrafficInfo.direction is the lamp group, not the next turn.
                signalDirection = when (direction) {
                    0 -> "直行"
                    1 -> "左转"
                    2 -> "右转"
                    3 -> "掉头"
                    else -> ""
                }
            )
        }
    }

    private fun handleCruiseTrafficLightInfo(cruiseInfo: Any?) {
        if (cruiseInfo == null) {
            clearCruiseOrTrafficLight()
            return
        }
        val validByMethod = invokeBool(cruiseInfo, "h")
        if (validByMethod == false) {
            clearCruiseOrTrafficLight()
            return
        }

        val accDist = intField(cruiseInfo, "D", -1)
        val roadName = strField(cruiseInfo, "E")
        val lights = objField(cruiseInfo, "G") as? List<*>
        val firstValid = lights?.firstOrNull { item ->
            item != null && intField(item, "z", -1) != -1 && intField(item, "A", 0) in 1..3
        } ?: lights?.firstOrNull()

        if (firstValid == null) {
            clearCruiseOrTrafficLight()
            return
        }
        handleCarTrafficInfo(firstValid, roadName = roadName, distanceMeters = accDist, cruiseOnly = true)
    }

    private fun clearCruiseOrTrafficLight() {
        val prev = NavigationTelemetryHub.latestFresh(PKG) ?: return
        if (prev.mode == NavMode.CRUISE) {
            NavigationTelemetryHub.clear(PKG, prev.sessionId)
        } else if (prev.trafficLightState != TrafficLightState.NONE) {
            NavigationTelemetryHub.updateTrafficLight(PKG, TrafficLightState.NONE, -1)
        }
    }

    private fun handleSubscribeEnd(subscribeType: Any?) {
        val typeName = (subscribeType as? Enum<*>)?.name ?: subscribeType?.toString().orEmpty()
        val type = typeName.uppercase(Locale.ROOT)
        when {
            "CRUISE" in type -> finishIf { it == NavMode.CRUISE }
            "CAR" in type && "RENT" !in type -> finishDriving()
            "BUS" in type || "SUBWAY" in type || "METRO" in type -> clearTransitSession()
            "WALK" in type || "BIKE" in type -> finishWalkBike()
        }
    }

    // =========================================================================
    // 2. Walking & Cycling
    // =========================================================================

    private fun installWalkAndBike(cl: ClassLoader): Int {
        var count = 0
        // v0.b0 routes active transfer guidance into the bus controller instead of a new trip.
        inTransfer = runCatching {
            H.cls(cl, WALK_INFO + "ExtBusGuideInfoManager")?.getDeclaredMethod("V")?.takeIf {
                it.returnType == Boolean::class.javaPrimitiveType && java.lang.reflect.Modifier.isStatic(it.modifiers)
            }?.apply { isAccessible = true }
        }.getOrNull()

        val innerClientCls = resolveClass(cl, "com.baidu.baidumaps.desktopwidget.walkinfo.v0")
        if (innerClientCls != null) {
            count += hookAllSafe(innerClientCls, "b0", "v0_walk_bike") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        handleWalkBikeGuideInfo(chain.args.getOrNull(0), isEnd = false)
                    } catch (t: Throwable) {
                        logMissOnce("v0.b0", t)
                    }
                }
                result
            }
        }

        val miWalk = sender(cl, "b", "F", "ExtGuideInfo", "boolean")
        if (miWalk != null) {
            if (H.hook(miWalk, "baidu_oem_walk_bike") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        val isEnd = (chain.args.getOrNull(1) as? Boolean) == true
                        handleWalkBikeGuideInfo(chain.args.getOrNull(0), isEnd = isEnd)
                    } catch (t: Throwable) {
                        logMissOnce("oem_walk_bike", t)
                    }
                }
                result
            }) count++
        }

        // ExtGuideInfoController (s0): fallback in case OEM walkinfo toggle skips v0.b0
        val controllerCls = resolveClass(cl, "com.baidu.baidumaps.desktopwidget.walkinfo.s0")
        if (controllerCls != null) {
            for (mName in arrayOf("P", "c", "d", "j", "k", "onOverviewChange")) {
                count += hookAllSafe(controllerCls, mName, "s0_$mName") { chain ->
                    val result = chain.proceed()
                    if (LiveActivityConfig.isEnabled()) {
                        try {
                            val extGuide = objField(chain.thisObject, "a")
                            handleWalkBikeGuideInfo(extGuide, isEnd = false)
                        } catch (t: Throwable) {
                            logMissOnce("s0.$mName", t)
                        }
                    }
                    result
                }
            }
            for (endName in arrayOf("f", "g")) {
                count += hookAllSafe(controllerCls, endName, "s0_end_$endName") { chain ->
                    val result = chain.proceed()
                    if (LiveActivityConfig.isEnabled()) {
                        try {
                            finishWalkBike()
                        } catch (t: Throwable) {
                            logMissOnce("s0.$endName", t)
                        }
                    }
                    result
                }
            }
        }

        return count
    }

    // Do not infer a mode from a road name such as 步行街 or a bicycle-lane warning.
    fun walkBikeMode(flag: Int, guide: String): NavMode = when {
        "电动车导航" in guide || "电动自行车导航" in guide || "电单车导航" in guide -> NavMode.EBIKE
        flag == 0 -> NavMode.WALKING
        // ExtGuideInfo.setJumpLink uses 0 for walknavi and non-zero for bikenavi.
        flag > 0 -> NavMode.CYCLING
        "步行导航" in guide -> NavMode.WALKING
        "骑行导航" in guide || "自行车导航" in guide -> NavMode.CYCLING
        else -> NavMode.UNKNOWN
    }

    private fun handleWalkBikeGuideInfo(info: Any?, isEnd: Boolean) {
        if (isEnd) {
            finishWalkBike()
            return
        }
        if (info == null) return

        val bwalkFlag = (objField(info, "bwalkFlag") as? Number)?.toInt() ?: invokeInt(info, "getBwalkFlag", -1)
        val rawGuide = strField(info, "guideInfo")
        val timeInfo = strField(info, "timeInfo")
        val disInfo = strField(info, "disInfo")
        val nextDisInfo = strField(info, "nextDisInfo")
        val percentVal = doubleField(info, "percent", -1.0)

        if (rawGuide.contains("导航结束") || rawGuide.contains("已到达终点")) {
            finishWalkBike()
            return
        }

        if (NavigationTelemetryHub.latestFresh(PKG)?.mode?.isTransit() == true &&
            runCatching { inTransfer?.invoke(null) == true }.getOrDefault(false)) return

        val mode = walkBikeMode(bwalkFlag, rawGuide)
        if (mode == NavMode.UNKNOWN) return
        val defaultIcon = if (mode == NavMode.WALKING) "walk" else "bike"
        val (maneuver, roadName) = splitWalkGuideText(rawGuide)
        val progress = when {
            percentVal in 0.0..100.0 -> percentVal.roundToInt().coerceIn(0, 100)
            else -> -1
        }

        if (maneuver.isEmpty() && nextDisInfo.isEmpty() && disInfo.isEmpty() && timeInfo.isEmpty()) {
            return
        }

        NavigationTelemetryHub.updateWalkBike(
            pkg = PKG,
            mode = mode,
            maneuver = maneuver,
            modeIconKey = mapTurnIcon(maneuver, fallback = defaultIcon),
            nextStepDistance = nextDisInfo,
            nextRoadName = roadName,
            remainingDistance = disInfo,
            remainingTime = timeInfo,
            etaText = "",
            progressPercent = progress
        )
    }

    // =========================================================================
    // 3. Bus, Metro & Mixed Routes (5 Transit Stages)
    // =========================================================================

    private fun installBusAndMetro(cl: ClassLoader): Int {
        var count = 0

        // (a) BusNaviRemindStrategy2 (unconditional main-process transit engine)
        val busRemindCls = resolveClass(cl, "com.baidu.baidumaps.route.bus.reminder.strategy.BusNaviRemindStrategy2")
        if (busRemindCls != null) {
            count += hookAllSafe(busRemindCls, "doRemind", "bus_doRemind") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        handleBusRemindTick(
                            bindData = chain.args.getOrNull(1),
                            routeCache = chain.args.getOrNull(2),
                            forceMetro = false
                        )
                    } catch (t: Throwable) {
                        logMissOnce("BusNaviRemindStrategy2.doRemind", t)
                    }
                }
                result
            }
            count += hookAllSafe(busRemindCls, "notifyNaviRemindWaiteForOEM", "bus_oem_wait") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        val line = strArg(chain.args, 1)
                        val station = strArg(chain.args, 2)
                        val tip = strArg(chain.args, 3)
                        if (line.isNotEmpty()) lastTransitLine = line
                        if (station.isNotEmpty()) lastTargetStop = station
                        mergeTransitHint(
                            stage = TransitStage.WAITING_ARRIVAL,
                            lineName = line,
                            targetStop = station,
                            arrivalText = tip,
                            alightingReminder = false
                        )
                    } catch (t: Throwable) {
                        logMissOnce("notifyNaviRemindWaiteForOEM", t)
                    }
                }
                result
            }
            count += hookAllSafe(busRemindCls, "notifyNaviRemindNextForOEM", "bus_oem_next") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        val remainStops = intArg(chain.args, 1, -1)
                        val nextStop = strArg(chain.args, 2)
                        mergeTransitHint(
                            stage = TransitStage.RIDING_TRANSIT,
                            nextStop = nextStop,
                            remainingStops = remainStops,
                            alightingReminder = remainStops in 0..1
                        )
                    } catch (t: Throwable) {
                        logMissOnce("notifyNaviRemindNextForOEM", t)
                    }
                }
                result
            }
            count += hookAllSafe(busRemindCls, "notifyNaviRemindWILLForOEM", "bus_oem_will") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        val stopName = strArg(chain.args, 1)
                        mergeTransitHint(
                            stage = TransitStage.RIDING_TRANSIT,
                            nextStop = stopName,
                            remainingStops = 1,
                            alightingReminder = true
                        )
                    } catch (t: Throwable) {
                        logMissOnce("notifyNaviRemindWILLForOEM", t)
                    }
                }
                result
            }
            count += hookAllSafe(busRemindCls, "notifyNaviRemindTransForOEM", "bus_oem_trans") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        val station = strArg(chain.args, 1)
                        val transferInfo = strArg(chain.args, 2)
                        mergeTransitHint(
                            stage = TransitStage.TRANSFER,
                            currentStop = station,
                            targetStop = station,
                            remainingStops = 0,
                            alightingReminder = true,
                            transferGuidance = transferInfo.ifEmpty { "准备换乘" }
                        )
                    } catch (t: Throwable) {
                        logMissOnce("notifyNaviRemindTransForOEM", t)
                    }
                }
                result
            }
            count += hookAllSafe(busRemindCls, "notifyNaviRemindEndStationForOEM", "bus_oem_end_station") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        val station = strArg(chain.args, 1)
                        mergeTransitHint(
                            stage = TransitStage.RIDING_TRANSIT,
                            targetStop = station,
                            remainingStops = 0,
                            alightingReminder = true,
                            transferGuidance = if (station.isNotEmpty()) "即将到达${station}，请准备下车" else "即将到站，请准备下车"
                        )
                    } catch (t: Throwable) {
                        logMissOnce("notifyNaviRemindEndStationForOEM", t)
                    }
                }
                result
            }
            count += hookAllSafe(busRemindCls, "notifyNaviEndForOEM", "bus_oem_end") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    clearTransitSession()
                }
                result
            }
            count += hookAllSafe(busRemindCls, "doExtraRemind", "bus_extra") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        if (intArg(chain.args, 0, -1) == 13) {
                            clearTransitSession()
                        }
                    } catch (t: Throwable) {
                        logMissOnce("BusNaviRemindStrategy2.doExtraRemind", t)
                    }
                }
                result
            }
        }

        // (b) SubwayRemindStrategy
        val subwayRemindCls = resolveClass(cl, "com.baidu.baidumaps.route.bus.reminder.strategy.SubwayRemindStrategy")
        if (subwayRemindCls != null) {
            count += hookAllSafe(subwayRemindCls, "doRemind", "subway_doRemind") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        handleBusRemindTick(
                            bindData = chain.args.getOrNull(1),
                            routeCache = chain.args.getOrNull(2),
                            forceMetro = true
                        )
                    } catch (t: Throwable) {
                        logMissOnce("SubwayRemindStrategy.doRemind", t)
                    }
                }
                result
            }
            count += hookAllSafe(subwayRemindCls, "doArriveStationRemind", "subway_arrive") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        val remindArr = chain.args.getOrNull(1) as? Array<*>
                        val line0 = remindArr?.getOrNull(0)?.toString().orEmpty()
                        val line1 = remindArr?.getOrNull(1)?.toString().orEmpty()
                        if (line0.isNotEmpty() || line1.isNotEmpty()) {
                            routeHasSubway = true
                            val isTransfer = line1.contains("换乘")
                            val stage = if (isTransfer) TransitStage.TRANSFER else TransitStage.RIDING_TRANSIT
                            val currentStop = line0.removePrefix("当前到站").trim()
                            val nextStop = if (!isTransfer && line1.startsWith("下一站")) line1.removePrefix("下一站").trim() else ""
                            mergeTransitHint(
                                modeOverride = if (routeHasBus) NavMode.MIXED else NavMode.METRO,
                                stage = stage,
                                currentStop = currentStop,
                                nextStop = nextStop,
                                alightingReminder = isTransfer || line1.contains("终点"),
                                transferGuidance = if (isTransfer) line1 else ""
                            )
                        }
                    } catch (t: Throwable) {
                        logMissOnce("SubwayRemindStrategy.doArriveStationRemind", t)
                    }
                }
                result
            }
            count += hookAllSafe(subwayRemindCls, "doExtraRemind", "subway_extra") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        if (intArg(chain.args, 0, -1) == 12) {
                            clearTransitSession()
                        }
                    } catch (t: Throwable) {
                        logMissOnce("SubwayRemindStrategy.doExtraRemind", t)
                    }
                }
                result
            }
        }

        // (c) BusNotificationUtil (covers real-time countdown prompts & alighting reminders)
        val busNotifCls = resolveClass(cl, "com.baidu.baidumaps.route.bus.reminder.utils.BusNotificationUtil")
        if (busNotifCls != null) {
            count += hookAllSafe(busNotifCls, "createNotification4RtPrompt", "bus_rt_prompt") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        val title = strArg(chain.args, 1)
                        val text = strArg(chain.args, 2)
                        val isClose = (chain.args.getOrNull(3) as? Boolean) == true
                        if (!isClose && (title.isNotEmpty() || text.isNotEmpty())) {
                            val rtText = extractArrivalCountdown("$title $text").ifEmpty { text }
                            if (rtText.isNotEmpty()) lastArrivalText = rtText
                            mergeTransitHint(
                                stage = TransitStage.WAITING_ARRIVAL,
                                lineName = lastTransitLine.ifEmpty { extractLineName(title) },
                                arrivalText = rtText
                            )
                        }
                    } catch (t: Throwable) {
                        logMissOnce("BusNotificationUtil.createNotification4RtPrompt", t)
                    }
                }
                result
            }
            count += hookAllSafe(busNotifCls, "createNotification4BusRemind", "bus_remind_notif") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        val title = strArg(chain.args, 1)
                        val c1 = strArg(chain.args, 2)
                        val c2 = strArg(chain.args, 3)
                        val state = strArg(chain.args, 4)
                        if (state != "close" && (title.isNotEmpty() || c1.isNotEmpty() || c2.isNotEmpty())) {
                            handleBusRemindNotification(title, c1, c2, state)
                        }
                    } catch (t: Throwable) {
                        logMissOnce("BusNotificationUtil.createNotification4BusRemind", t)
                    }
                }
                result
            }
        }

        // (d) ExtGuideInnerClient.X(ExtBusGuideInfo) + L(ExtBusGuideInfo, boolean) (sendBusPush)
        val innerClientCls = resolveClass(cl, "com.baidu.baidumaps.desktopwidget.walkinfo.v0")
        if (innerClientCls != null) {
            count += hookAllSafe(innerClientCls, "X", "v0_bus") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        handleExtBusGuideInfo(chain.args.getOrNull(0))
                    } catch (t: Throwable) {
                        logMissOnce("v0.X", t)
                    }
                }
                result
            }
            count += hookAllSafe(innerClientCls, "L", "v0_bus_push") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    try {
                        val arg0 = chain.args.getOrNull(0)
                        if (arg0 != null && arg0.javaClass.simpleName == "ExtBusGuideInfo") {
                            handleExtBusGuideInfo(arg0)
                        }
                    } catch (t: Throwable) {
                        logMissOnce("v0.L", t)
                    }
                }
                result
            }
        }

        return count
    }

    private fun handleBusRemindTick(bindData: Any?, routeCache: Any?, forceMetro: Boolean) {
        if (bindData == null) return

        val stepIndex = invokeInt(bindData, "getStepIndex", -1)
        val stepType = invokeInt(bindData, "getStepType", -1) // 3=vehicle, 5=walk, 7=bike, 8=taxi
        val isFinalStep = invokeBool(bindData, "isFinalStep") == true
        val isWaiting = invokeBool(bindData, "isWaitingStatus") == true
        val isSubwayBind = invokeBool(bindData, "isSubway") == true || forceMetro
        val remainStops = invokeInt(bindData, "getRemainStopCountInStep", -1)
        val remainDisInStep = invokeInt(bindData, "getRemainDisInStep", -1)
        val disToEnd = invokeInt(bindData, "getDisFromProject2End", -1)

        // Extract route metadata from RouteCache if available
        val routeInfo = extractRouteStepInfo(routeCache, stepIndex, stepType, isSubwayBind)
        if (routeInfo.hasBus || routeInfo.hasSubway) {
            routeHasBus = routeInfo.hasBus
            routeHasSubway = routeInfo.hasSubway
        } else if (isSubwayBind) routeHasSubway = true
        else if (stepType == 3) routeHasBus = true
        if (routeInfo.lineName.isNotEmpty()) lastTransitLine = routeInfo.lineName

        val mode = resolveTransitMode(isSubwayBind)
        val waitingBean = invokeObj(bindData, "getWaitingStationBean")
        val bindBean = invokeObj(bindData, "getBindStationBean")

        val nextStepDistText = if (remainDisInStep > 0) formatMeters(remainDisInStep) else ""
        val remainDistText = if (disToEnd > 0) formatMeters(disToEnd) else ""

        // Connector stages keep the actual mode in the current leg.
        if (stepType == 5 || stepType == 7 || stepType == 8) {
            val stage = if (isFinalStep) TransitStage.WALK_TO_DESTINATION else TransitStage.WALK_TO_STATION
            val target = when {
                isFinalStep -> "目的地"
                waitingBean != null -> invokeStr(waitingBean, "getName")
                routeInfo.nextVehicleStartStop.isNotEmpty() -> routeInfo.nextVehicleStartStop
                else -> routeInfo.stepEndName
            }
            if (target.isNotEmpty()) lastTargetStop = target
            NavigationTelemetryHub.updateTransit(
                pkg = PKG,
                mode = mode,
                stage = stage,
                lineName = if (!isFinalStep) routeInfo.nextVehicleLineName.ifEmpty { lastTransitLine } else "",
                targetStop = target,
                legs = routeInfo.legs,
                currentLeg = routeInfo.currentLeg,
                nextStepDistance = nextStepDistText,
                remainingDistance = remainDistText
            )
            return
        }

        // Stage 2: Waiting for vehicle at station
        if (isWaiting || (waitingBean != null && bindBean == null)) {
            val waitStation = if (waitingBean != null) invokeStr(waitingBean, "getName") else lastTargetStop
            if (waitStation.isNotEmpty()) lastTargetStop = waitStation
            NavigationTelemetryHub.updateTransit(
                pkg = PKG,
                mode = mode,
                stage = TransitStage.WAITING_ARRIVAL,
                lineName = routeInfo.lineName.ifEmpty { lastTransitLine },
                targetStop = waitStation,
                arrivalCountdownText = lastArrivalText,
                legs = routeInfo.legs,
                currentLeg = routeInfo.currentLeg,
                nextStepDistance = nextStepDistText,
                remainingDistance = remainDistText
            )
            return
        }

        // Stage 3 / Stage 4 / Arrived: Riding transit vehicle (bus / metro)
        if (stepType == 3 && bindBean != null) {
            val stationName = invokeStr(bindBean, "getName")
            val nextStop = invokeStr(bindBean, "getNextStationName")
            val exitPort = invokeStr(bindBean, "getExitPort")
            val isTransferStation = invokeBool(bindBean, "isSubwayTransferStation") == true
            val stationType = invokeInt(bindBean, "getStationType4Remind", 0)
            val statusEnum = invokeObj(bindBean, "getBindStatus4DuHelper")
            val statusName = (statusEnum as? Enum<*>)?.name ?: statusEnum?.toString().orEmpty()

            val targetStop = routeInfo.stepEndName.ifEmpty { lastTargetStop }
            if (targetStop.isNotEmpty()) lastTargetStop = targetStop

            val arrivingNow = statusName.startsWith("ARRIVE_STATION")
            val nearNow = statusName.startsWith("NEAR_STATION")

            val stage: TransitStage
            val alighting: Boolean
            var transferHint = ""

            if (arrivingNow && remainStops == 0) {
                if (isFinalStep) {
                    stage = TransitStage.ARRIVED
                    alighting = true
                    transferHint = buildExitOrArriveHint(stationName, exitPort, isFinal = true)
                } else {
                    stage = TransitStage.TRANSFER
                    alighting = true
                    transferHint = buildTransferHint(stationName, exitPort, routeInfo.nextVehicleLineName)
                }
            } else if (isTransferStation && (nearNow || remainStops == 0)) {
                stage = TransitStage.TRANSFER
                alighting = true
                transferHint = buildTransferHint(stationName, exitPort, routeInfo.nextVehicleLineName)
            } else {
                stage = TransitStage.RIDING_TRANSIT
                alighting = (remainStops in 0..1) || nearNow || stationType in setOf(1, 2, 10, 12)
                if (alighting && !isFinalStep && routeInfo.nextVehicleLineName.isNotEmpty()) {
                    transferHint = "即将换乘${routeInfo.nextVehicleLineName}"
                } else if (alighting && exitPort.isNotEmpty()) {
                    transferHint = "${exitPort}口出站"
                }
            }

            NavigationTelemetryHub.updateTransit(
                pkg = PKG,
                mode = mode,
                stage = stage,
                lineName = routeInfo.lineName.ifEmpty { lastTransitLine },
                currentStop = stationName,
                nextStop = nextStop,
                targetStop = targetStop,
                remainingStops = remainStops,
                arrivalCountdownText = lastArrivalText,
                alightingReminder = alighting,
                transferGuidance = transferHint,
                legs = routeInfo.legs,
                currentLeg = routeInfo.currentLeg,
                nextStepDistance = nextStepDistText,
                remainingDistance = remainDistText
            )
        }
    }

    private fun handleExtBusGuideInfo(info: Any?) {
        if (info == null) return
        val type = intField(info, "z", -1)
        if (type == 8) {
            clearTransitSession()
            return
        }

        // Overview (routeHasBus / routeHasSubway / ETA)
        val overview = objField(info, "E")
        if (overview != null) {
            val overviewText = "${strField(overview, "a")} ${strField(overview, "b")} ${strField(overview, "c")}"
            if (overviewText.contains("地铁")) routeHasSubway = true
            if (overviewText.contains("公交")) routeHasBus = true
        }

        val etaObj = objField(info, "H")
        val totalDuration = if (etaObj != null) strField(etaObj, "a") else ""
        val etaTime = if (etaObj != null) formatEta(strField(etaObj, "b")) else ""

        // Realtime bus/metro arrival updates
        val rtList = objField(info, "G") as? List<*>
        val firstRt = rtList?.firstOrNull()
        val rtLine = if (firstRt != null) strField(firstRt, "b") else ""
        val rtDir = if (firstRt != null) strField(firstRt, "c") else ""
        val rtText = if (firstRt != null) strField(firstRt, "d") else ""
        if (rtLine.isNotEmpty()) lastTransitLine = rtLine
        if (rtText.isNotEmpty()) lastArrivalText = rtText

        // Walk/bike transfer sub-info (type == 9)
        if (type == 9) {
            val walkGuide = objField(info, "I")
            if (walkGuide != null) {
                val guideStr = strField(walkGuide, "guideInfo")
                val nextDis = strField(walkGuide, "nextDisInfo")
                val remDis = strField(walkGuide, "disInfo")
                val remTime = strField(walkGuide, "timeInfo")
                val prev = NavigationTelemetryHub.latestFresh(PKG)?.takeIf { it.mode.isTransit() }
                val transferMode = walkBikeMode(intField(walkGuide, "bwalkFlag", -1), guideStr)
                val active = prev?.currentLeg ?: -1
                val plan = prev?.legs.orEmpty()
                val index = when {
                    plan.getOrNull(active)?.mode?.isWalkBike() == true -> active
                    active >= 0 && plan.getOrNull(active + 1)?.mode?.isWalkBike() == true -> active + 1
                    plan.isEmpty() && transferMode.isWalkBike() -> 0
                    else -> -1
                }
                val legs = if (index >= 0 && transferMode.isWalkBike()) {
                    if (plan.isEmpty()) listOf(NavigationLeg(transferMode))
                    else plan.toMutableList().also { it[index] = it[index].copy(mode = transferMode) }
                } else plan
                val stage = if (prev?.stage == TransitStage.WALK_TO_DESTINATION) {
                    TransitStage.WALK_TO_DESTINATION
                } else {
                    TransitStage.WALK_TO_STATION
                }
                NavigationTelemetryHub.updateTransit(
                    pkg = PKG,
                    mode = resolveTransitMode(forceMetro = false),
                    stage = stage,
                    legs = legs,
                    currentLeg = index,
                    lineName = lastTransitLine,
                    targetStop = lastTargetStop,
                    transferGuidance = guideStr.replace("#", " ").trim(),
                    nextStepDistance = nextDis,
                    remainingDistance = remDis,
                    remainingTime = remTime.ifEmpty { totalDuration },
                    etaText = etaTime
                )
                return
            }
        }

        val bindInfo = objField(info, "F")
        if (bindInfo != null) {
            val stepType = intField(bindInfo, "a", -1)
            val isFinal = boolField(bindInfo, "e")
            val endName = strField(bindInfo, "k")
            val remainDisInStep = strField(bindInfo, "m")
            val isNear = boolField(bindInfo, "n")
            val totalDis = strField(bindInfo, "o")
            val remainStops = intField(bindInfo, "s", -1)
            val stationInfo = objField(bindInfo, "r")

            val stationName = if (stationInfo != null) strField(stationInfo, "a") else ""
            val isSubway = if (stationInfo != null) boolField(stationInfo, "h") else false
            val isTransfer = if (stationInfo != null) boolField(stationInfo, "i") else false
            val exitPort = if (stationInfo != null) strField(stationInfo, "k") else ""
            val currentStation = if (stationInfo != null) strField(stationInfo, "o").ifEmpty { stationName } else ""
            val nextStation = if (stationInfo != null) strField(stationInfo, "r") else ""
            val statusEnum = if (stationInfo != null) objField(stationInfo, "n") else null
            val statusName = (statusEnum as? Enum<*>)?.name ?: statusEnum?.toString().orEmpty()

            if (isSubway) routeHasSubway = true
            else if (stepType == 3) routeHasBus = true
            if (endName.isNotEmpty()) lastTargetStop = endName

            val stage = when {
                stepType == 5 || stepType == 7 || stepType == 8 ->
                    if (isFinal) TransitStage.WALK_TO_DESTINATION else TransitStage.WALK_TO_STATION
                statusName.startsWith("ARRIVE_STATION") && remainStops == 0 ->
                    if (isFinal) TransitStage.ARRIVED else TransitStage.TRANSFER
                isTransfer && (statusName.startsWith("NEAR_STATION") || (remainStops == 0 && stationName.isNotEmpty())) ->
                    TransitStage.TRANSFER
                stepType == 3 ->
                    TransitStage.RIDING_TRANSIT
                rtText.isNotEmpty() ->
                    TransitStage.WAITING_ARRIVAL
                remainDisInStep.isNotEmpty() ->
                    if (isFinal) TransitStage.WALK_TO_DESTINATION else TransitStage.WALK_TO_STATION
                else -> return
            }

            val hasStopEvidence = stationName.isNotEmpty() || nextStation.isNotEmpty() ||
                statusName.startsWith("ARRIVE_STATION") || statusName.startsWith("NEAR_STATION")
            val alighting = stage == TransitStage.TRANSFER ||
                stage == TransitStage.ARRIVED ||
                (stage == TransitStage.RIDING_TRANSIT && (
                    isNear ||
                    (remainStops == 1 && (hasStopEvidence || endName.isNotEmpty())) ||
                    (remainStops == 0 && hasStopEvidence)
                ))

            NavigationTelemetryHub.updateTransit(
                pkg = PKG,
                mode = resolveTransitMode(isSubway),
                stage = stage,
                lineName = rtLine.ifEmpty { lastTransitLine },
                currentStop = currentStation,
                nextStop = nextStation,
                targetStop = endName.ifEmpty { lastTargetStop },
                remainingStops = remainStops,
                arrivalCountdownText = rtText.ifEmpty { lastArrivalText },
                alightingReminder = alighting,
                transferGuidance = when {
                    stage == TransitStage.TRANSFER -> buildTransferHint(currentStation, exitPort, "")
                    exitPort.isNotEmpty() && alighting -> "${exitPort}口出站"
                    rtDir.isNotEmpty() -> rtDir
                    else -> ""
                },
                nextStepDistance = remainDisInStep,
                remainingDistance = totalDis,
                remainingTime = totalDuration,
                etaText = etaTime
            )
        } else if (etaObj != null || rtText.isNotEmpty()) {
            val prev = NavigationTelemetryHub.latestFresh(PKG)
            if (prev != null && (prev.mode == NavMode.BUS || prev.mode == NavMode.METRO || prev.mode == NavMode.MIXED)) {
                NavigationTelemetryHub.mergePartial(PKG) { cur ->
                    val base = cur ?: prev
                    base.copy(
                        lineName = rtLine.ifEmpty { base.lineName },
                        arrivalCountdownText = rtText.ifEmpty { base.arrivalCountdownText },
                        remainingTime = totalDuration.ifEmpty { base.remainingTime },
                        etaText = etaTime.ifEmpty { base.etaText },
                        sourceKind = "vendor_sdk",
                        timestampMs = SystemClock.uptimeMillis()
                    )
                }
            }
        }
    }

    private fun handleBusRemindNotification(title: String, c1: String, c2: String, state: String) {
        val combined = "$title $c1 $c2"
        if (combined.contains("地铁")) routeHasSubway = true
        if (combined.contains("公交")) routeHasBus = true

        val stage = when {
            state == "100" || state == "101" || combined.contains("换乘") -> TransitStage.TRANSFER
            state == "104" || combined.contains("到达终点") || combined.contains("已到站") -> TransitStage.ARRIVED
            combined.contains("步行") && combined.contains("终点") -> TransitStage.WALK_TO_DESTINATION
            combined.contains("步行") -> TransitStage.WALK_TO_STATION
            combined.contains("候车") || combined.contains("即将到达") || combined.contains("分钟") -> TransitStage.WAITING_ARRIVAL
            else -> TransitStage.RIDING_TRANSIT
        }
        val alighting = stage == TransitStage.TRANSFER ||
            stage == TransitStage.ARRIVED ||
            combined.contains("准备下车") ||
            combined.contains("即将到站") ||
            state in setOf("100", "101", "102", "103", "104", "105")
        val stopsMatcher = STOP_COUNT_PATTERN.matcher(combined)
        val remainStops = if (stopsMatcher.find()) stopsMatcher.group(1)?.toIntOrNull() ?: -1 else -1

        mergeTransitHint(
            stage = stage,
            lineName = extractLineName(combined),
            remainingStops = remainStops,
            alightingReminder = alighting,
            transferGuidance = if (stage == TransitStage.TRANSFER || alighting) c1.ifEmpty { title } else ""
        )
    }

    private fun mergeTransitHint(
        modeOverride: NavMode? = null,
        stage: TransitStage,
        lineName: String = "",
        currentStop: String = "",
        nextStop: String = "",
        targetStop: String = "",
        remainingStops: Int = -1,
        arrivalText: String = "",
        alightingReminder: Boolean = false,
        transferGuidance: String = ""
    ) {
        val mode = modeOverride ?: resolveTransitMode(forceMetro = false)
        val prev = NavigationTelemetryHub.latestFresh(PKG)?.takeIf { it.mode.isTransit() }
        NavigationTelemetryHub.updateTransit(
            pkg = PKG,
            mode = mode,
            stage = stage,
            lineName = lineName.ifEmpty { prev?.lineName ?: lastTransitLine },
            currentStop = currentStop.ifEmpty { prev?.currentStop.orEmpty() },
            nextStop = nextStop.ifEmpty { prev?.nextStop.orEmpty() },
            targetStop = targetStop.ifEmpty { prev?.targetStop ?: lastTargetStop },
            remainingStops = if (remainingStops >= 0) remainingStops else prev?.remainingStops ?: -1,
            arrivalCountdownText = arrivalText.ifEmpty { prev?.arrivalCountdownText ?: lastArrivalText },
            alightingReminder = alightingReminder,
            transferGuidance = transferGuidance.ifEmpty { prev?.transferGuidance.orEmpty() },
            nextStepDistance = prev?.nextStepDistance.orEmpty(),
            remainingDistance = prev?.remainingDistance.orEmpty(),
            remainingTime = prev?.remainingTime.orEmpty(),
            etaText = prev?.etaText.orEmpty(),
            progressPercent = prev?.progressPercent ?: -1
        )
    }

    private fun clearTransitSession() {
        resetTransitHints()
        finishIf { it.isTransit() }
    }

    private fun resetTransitHints() {
        routeHasBus = false
        routeHasSubway = false
        lastTransitLine = ""
        lastTargetStop = ""
        lastArrivalText = ""
    }

    private fun resolveTransitMode(forceMetro: Boolean): NavMode {
        return when {
            routeHasBus && routeHasSubway -> NavMode.MIXED
            forceMetro || routeHasSubway -> NavMode.METRO
            else -> NavMode.BUS
        }
    }

    // =========================================================================
    // 4. Lifecycle Cleanup
    // =========================================================================

    private fun installLifecycleCleanup(cl: ClassLoader): Int {
        var count = 0
        val manager = resolveClass(cl, "com.baidu.baidumaps.route.bus.reminder.BusRemindManager")
        if (manager != null) {
            // A foreground service can be prestarted before a trip is confirmed.
            count += hookAllSafe(manager, "broadcastRemindStartEvent", "bus_start") { chain ->
                if (LiveActivityConfig.isEnabled()) runCatching {
                    resetTransitHints()
                    NavigationTelemetryHub.markStarted(PKG)
                }
                chain.proceed()
            }
            count += hookAllSafe(manager, "resume", "bus_resume") { chain ->
                val self = chain.thisObject
                val paused = LiveActivityConfig.isEnabled() && invokeBool(self, "isPaused") == true
                val result = chain.proceed()
                if (paused && invokeBool(self, "isActive") == true && invokeBool(self, "isPaused") == false) {
                    runCatching { NavigationTelemetryHub.markResumed(PKG) }
                }
                result
            }
        }
        val fgCls = resolveClass(cl, "com.baidu.baidumaps.route.bus.reminder.BusNaviForegroundService")
        if (fgCls != null) {
            count += hookAllSafe(fgCls, "onDestroy", "bus_fg_destroy") { chain ->
                val result = chain.proceed()
                if (LiveActivityConfig.isEnabled()) {
                    val prev = NavigationTelemetryHub.latestFresh(PKG)
                    if (prev != null && (prev.mode == NavMode.BUS || prev.mode == NavMode.METRO || prev.mode == NavMode.MIXED)) {
                        clearTransitSession()
                    }
                }
                result
            }
        }
        return count
    }

    // =========================================================================
    // RouteCache & Text Helpers
    // =========================================================================

    data class RouteStepInfo(
        val lineName: String = "",
        val stepEndName: String = "",
        val nextVehicleLineName: String = "",
        val nextVehicleStartStop: String = "",
        val hasBus: Boolean = false,
        val hasSubway: Boolean = false,
        val legs: List<NavigationLeg> = emptyList(),
        val currentLeg: Int = -1
    )

    private fun connector(type: Int): NavMode? = when (type) {
        5 -> NavMode.WALKING
        7 -> NavMode.CYCLING
        8 -> NavMode.TAXI
        else -> null
    }

    fun extractRouteStepInfo(routeCache: Any?, stepIndex: Int, stepType: Int, isSubway: Boolean): RouteStepInfo {
        val route = invokeObj(routeCache, "getRoute")
        // BusPositionComplexStrategy.getRouteStepType reads getLegs(0).getSteps(i).getStep(0).
        // Other entries inside a Steps group are alternatives, not extra trip legs.
        val first = (invokeObj(route, "getLegsList") as? List<*>)?.firstOrNull()
        val steps = invokeObj(first, "getStepsList") as? List<*>
        val legs = ArrayList<NavigationLeg>()
        var current = -1
        var line = ""
        var end = ""
        var nextLine = ""
        var nextStart = ""
        for ((nativeIndex, group) in steps.orEmpty().withIndex()) {
            val step = (invokeObj(group, "getStepList") as? List<*>)?.firstOrNull()
            val active = nativeIndex == stepIndex
            val kind = if (active && stepType >= 0) stepType else invokeInt(step, "getType", -1)
            val vehicle = invokeObj(step, "getVehicle")
            val name = invokeStr(vehicle, "getName")
            val mode = connector(kind) ?: when {
                kind != 3 && vehicle == null -> continue
                (active && isSubway) || invokeInt(vehicle, "getType", -1) == 1 || "地铁" in name -> NavMode.METRO
                else -> NavMode.BUS
            }
            if (active) {
                current = legs.size
                line = name
                end = invokeStr(vehicle, "getEndName")
            } else if (stepIndex >= 0 && nativeIndex > stepIndex && mode.isTransit() && nextLine.isEmpty()) {
                nextLine = name
                nextStart = invokeStr(vehicle, "getStartName")
            }
            legs.add(NavigationLeg(mode, if (mode.isTransit()) name else ""))
        }
        if (legs.isEmpty()) {
            val mode = connector(stepType) ?: return RouteStepInfo()
            return RouteStepInfo(legs = listOf(NavigationLeg(mode)), currentLeg = 0)
        }
        return RouteStepInfo(line, end, nextLine, nextStart,
            legs.any { it.mode == NavMode.BUS }, legs.any { it.mode == NavMode.METRO }, legs, current)
    }

    private fun mapTrafficColor(color: Int): TrafficLightState {
        return when (color) {
            1 -> TrafficLightState.RED
            2 -> TrafficLightState.YELLOW
            3 -> TrafficLightState.GREEN
            else -> TrafficLightState.NONE
        }
    }

    private fun mapTurnIcon(maneuver: String, fallback: String): String {
        return when {
            maneuver.contains("掉头") -> "uturn"
            maneuver.contains("环岛") -> "roundabout"
            maneuver.contains("左转") || maneuver.contains("靠左") -> "left"
            maneuver.contains("右转") || maneuver.contains("靠右") -> "right"
            maneuver.contains("到达") || maneuver.contains("目的地") -> "arrive"
            maneuver.contains("直行") -> "straight"
            else -> fallback
        }
    }

    private fun splitWalkGuideText(raw: String): Pair<String, String> {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return "" to ""
        if ('#' in cleaned) {
            val parts = cleaned.split('#').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.size >= 2) {
                return parts[0] to parts[1].removePrefix("进入").removePrefix("沿").trim()
            }
            return parts.firstOrNull().orEmpty() to ""
        }
        val enterIdx = cleaned.indexOf("进入")
        if (enterIdx > 0) {
            return cleaned.substring(0, enterIdx).trim() to cleaned.substring(enterIdx + 2).trim()
        }
        return cleaned to ""
    }

    private fun buildTransferHint(stationName: String, exitPort: String, nextLine: String): String {
        return buildString {
            if (stationName.isNotEmpty()) append("在").append(stationName)
            if (nextLine.isNotEmpty()) {
                append("换乘").append(nextLine)
            } else {
                append("下车换乘")
            }
            if (exitPort.isNotEmpty()) append("（").append(exitPort).append("口）")
        }
    }

    private fun buildExitOrArriveHint(stationName: String, exitPort: String, isFinal: Boolean): String {
        return buildString {
            if (stationName.isNotEmpty()) append("到达").append(stationName) else append("已到站")
            if (exitPort.isNotEmpty()) append("，").append(exitPort).append("口出站")
            else if (isFinal) append("，准备下车")
        }
    }

    private fun extractArrivalCountdown(text: String): String {
        val m = MIN_SEC_PATTERN.matcher(text)
        return if (m.find()) m.group(1)?.replace(" ", "").orEmpty() else ""
    }

    private fun extractLineName(text: String): String {
        val lineMatch = Pattern.compile("(\\d+号线|\\d+路|M\\d+|地铁\\d+号线|快速公交\\S*)").matcher(text)
        return if (lineMatch.find()) lineMatch.group(1).orEmpty() else ""
    }

    private fun formatRemainDist(value: String, unit: String): String {
        val v = value.trim()
        if (v.isEmpty()) return ""
        val u = unit.trim()
        return when {
            u.equals("km", ignoreCase = true) -> "${v}公里"
            u.equals("m", ignoreCase = true) -> "${v}米"
            u.isNotEmpty() -> "$v$u"
            else -> v
        }
    }

    private fun formatMeters(meters: Int): String {
        return if (meters >= 1000) {
            String.format(Locale.US, "%.1f公里", meters / 1000.0)
        } else {
            "${meters}米"
        }
    }

    private fun formatEta(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        val m = ETA_HHMM_PATTERN.matcher(t)
        return if (m.find()) "预计${m.group(1)}到达" else t
    }

    private fun joinNonBlank(a: String, b: String): String {
        val sa = a.trim()
        val sb = b.trim()
        return when {
            sa.isEmpty() -> sb
            sb.isEmpty() -> sa
            else -> "$sa$sb"
        }
    }

    // =========================================================================
    // Reflection & Safe Hook Helpers
    // =========================================================================

    private fun sender(cl: ClassLoader, owner: String, name: String, vararg types: String): Method? {
        val expected = types.map { if (it == "boolean") it else WALK_INFO + it }
        for (prefix in arrayOf("x4", "z4")) {
            val cls = H.cls(cl, "$prefix.$owner") ?: continue
            val method = runCatching {
                cls.declaredMethods.firstOrNull { candidate ->
                    candidate.name == name && candidate.returnType == Void.TYPE &&
                        candidate.parameterTypes.map { it.name } == expected
                }
            }.getOrNull()
            if (method != null) return method
        }
        return null
    }

    private fun resolveClass(cl: ClassLoader, name: String): Class<*>? {
        return try {
            H.cls(cl, name)
        } catch (t: Throwable) {
            logMissOnce("cls:$name", t)
            null
        }
    }

    private fun hookAllSafe(
        cls: Class<*>,
        methodName: String,
        idPrefix: String,
        hk: XposedInterface.Hooker
    ): Int {
        return try {
            val n = H.hookAll(cls, methodName, idPrefix, hk)
            if (n <= 0) {
                logMissOnce("method:${cls.name}#$methodName", null)
            }
            n
        } catch (t: Throwable) {
            logMissOnce("hook:${cls.name}#$methodName", t)
            0
        }
    }

    private fun findField(cls: Class<*>, name: String): Field? {
        val key = "${cls.name}#$name"
        return fieldCache.getOrPut(key) {
            var cur: Class<*>? = cls
            var found: Field? = null
            while (cur != null && cur != Any::class.java) {
                try {
                    found = cur.getDeclaredField(name).apply { isAccessible = true }
                    break
                } catch (_: NoSuchFieldException) {
                    cur = cur.superclass
                }
            }
            found
        }
    }

    private fun objField(target: Any?, name: String): Any? {
        if (target == null) return null
        return try {
            findField(target.javaClass, name)?.get(target)
        } catch (_: Throwable) {
            null
        }
    }

    private fun strField(target: Any?, name: String): String {
        return (objField(target, name) as? String)?.trim().orEmpty()
    }

    private fun intField(target: Any?, name: String, defaultVal: Int): Int {
        val v = objField(target, name) as? Number ?: return defaultVal
        return v.toInt()
    }

    private fun boolField(target: Any?, name: String): Boolean {
        return (objField(target, name) as? Boolean) == true
    }

    private fun doubleField(target: Any?, name: String, defaultVal: Double): Double {
        val v = objField(target, name) as? Number ?: return defaultVal
        return v.toDouble()
    }

    private fun listFieldStrings(target: Any?, name: String): List<String> {
        val raw = objField(target, name) as? List<*> ?: return emptyList()
        return raw.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
    }

    private fun findNoArgMethod(cls: Class<*>, name: String): Method? {
        val key = "${cls.name}#$name()"
        return methodCache.getOrPut(key) {
            var cur: Class<*>? = cls
            var found: Method? = null
            while (cur != null && cur != Any::class.java) {
                try {
                    found = cur.getDeclaredMethod(name).apply { isAccessible = true }
                    break
                } catch (_: NoSuchMethodException) {
                    cur = cur.superclass
                }
            }
            found
        }
    }

    private fun invokeObj(target: Any?, name: String): Any? {
        if (target == null) return null
        return try {
            findNoArgMethod(target.javaClass, name)?.invoke(target)
        } catch (_: Throwable) {
            null
        }
    }

    private fun invokeStr(target: Any?, name: String): String {
        return (invokeObj(target, name) as? String)?.trim().orEmpty()
    }

    private fun invokeInt(target: Any?, name: String, defaultVal: Int): Int {
        val v = invokeObj(target, name) as? Number ?: return defaultVal
        return v.toInt()
    }

    private fun invokeBool(target: Any?, name: String): Boolean? {
        return invokeObj(target, name) as? Boolean
    }

    private fun strArg(args: List<Any?>, idx: Int): String {
        return (args.getOrNull(idx) as? String)?.trim().orEmpty()
    }

    private fun intArg(args: List<Any?>, idx: Int, defaultVal: Int): Int {
        return (args.getOrNull(idx) as? Number)?.toInt() ?: defaultVal
    }

    private fun logMissOnce(key: String, t: Throwable?) {
        if (loggedMisses.add(key)) {
            if (t != null) {
                H.log(android.util.Log.WARN, TAG, "miss[$key]: ${t.javaClass.simpleName}: ${t.message}")
            } else {
                H.log(android.util.Log.WARN, TAG, "miss[$key]: not found")
            }
        }
    }
}
