package org.navkit.tgeo

import android.os.SystemClock
import android.util.Log
import io.github.libxposed.api.XposedInterface
import org.navkit.core.LiveActivityConfig
import org.navkit.core.ModuleLiveUpdate
import org.navkit.core.NavMode
import org.navkit.core.NavigationLeg
import org.navkit.core.NavigationTelemetry
import org.navkit.core.NavigationTelemetryHub
import org.navkit.core.TurnGlyph
import org.navkit.core.TrafficLightState
import org.navkit.core.TransitStage
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.HashSet
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 腾讯地图 (com.tencent.map) 导航实时遥测采集 (Milestone M2c)。
 *
 * 全钩子纯观测 (observe-only)：不修改或拦截宿主返回值；
 * 所有回调入口先检查 [LiveActivityConfig.isEnabled] 实现热开关快速放行；
 * 反射与类解析全部包裹 try/catch + log-once，版本或混淆变动时平滑降级。
 */
object TmapLiveTelemetry {

    private const val PKG_TMAP = MainHook.PKG_TMAP
    private const val SOURCE_ISLAND = "tmap_island"
    private const val SOURCE_NAV_DATA = "tmap_navdata"
    private const val SOURCE_TRAFFIC = "tmap_traffic"
    private const val SOURCE_WALK_BIKE = "tmap_walkbike"
    private const val SOURCE_TRANSIT = "tmap_transit"
    private const val SOURCE_PUSH = "tmap_push"

    private val installed = AtomicBoolean(false)
    private val missOnce = Collections.synchronizedSet(HashSet<String>())

    // ── 会话状态追踪（避免巡航/视图/推送之间相互踩踏） ─────────────────────────
    private val activeMode = AtomicReference(NavMode.UNKNOWN)
    @Volatile private var engine = WeakReference<Any>(null)
    @Volatile private var engineSession = 0L
    @Volatile private var activeRoute = WeakReference<Any>(null)
    private val simulationPaused = AtomicBoolean()
    private val totalTripDistanceM = AtomicInteger(-1)
    private val walkBikeTotalDistM = AtomicInteger(-1)

    // 驾车/步骑共用实时缓存字段，用于 NavViewDataManager 与策略/引擎多点拼装
    @Volatile private var lastDirectionCode: Int = -1
    @Volatile private var lastActionText: String = ""
    @Volatile private var lastManeuver: String = ""
    @Volatile private var followingTurn = ""
    @Volatile private var routeTurn: Pair<Int, String>? = null

    private fun followingAction(): String {
        val explicit = followingTurn
        val planned = routeTurn?.takeIf { it.first == lastDirectionCode }?.second ?: return explicit
        return if (explicit.isBlank() || planned.endsWith(explicit)) planned else explicit
    }
    @Volatile private var lastIconKey: String = ""
    @Volatile private var lastNextRoad: String = ""
    @Volatile private var lastStepDist: String = ""
    @Volatile private var lastRemDist: String = ""
    @Volatile private var lastRemTime: String = ""
    @Volatile private var lastEtaText: String = ""
    @Volatile private var lastLaneGuidance: String = ""
    @Volatile private var lastProgressPct: Int = -1
    @Volatile private var lastWalkBikeMinutes: Int = -1
    @Volatile private var lastWalkBikeRemDistM: Int = -1
    @Volatile private var lastTransitUpdateMs: Long = 0L

    @JvmStatic
    fun install(cl: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        try {
            installEngineLifecycle(cl)
            installDynamicIslandHooks(cl)
            installNavViewDataHooks(cl)
            installTrafficLightHooks(cl)
            installWalkBikeHooks(cl)
            installTransitHooks(cl)
            installTransitPushHooks(cl)
        } catch (t: Throwable) {
            logMissOnce("tmap.install", "install failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun NavMode.isWalkBike() = this == NavMode.WALKING || this == NavMode.CYCLING || this == NavMode.EBIKE
    private fun NavMode.isTransit() = this == NavMode.BUS || this == NavMode.METRO || this == NavMode.MIXED

    /** 11.9.0: only SDK start/stop are trip boundaries. View recreation, GPS
     * updates and notification refreshes do not reactivate an older map. */
    private fun installEngineLifecycle(cl: ClassLoader) {
        for ((name, mode) in listOf("TNaviCar" to NavMode.DRIVING, "TNaviWalk" to NavMode.WALKING,
            "TNaviBike" to NavMode.CYCLING, "TNaviCarbitBike" to NavMode.CYCLING, "TNaviBus" to NavMode.MIXED)) {
            val cls = safeCls(cl, "com.tencent.map.navisdk.api.$name", null) ?: continue
            hookMatching(cls, "tmap.$name.start", { m ->
                val p = m.parameterTypes
                m.name == "startNavi" && m.returnType == Void.TYPE && when (mode) {
                    NavMode.DRIVING -> p.size == 4 && p[1] == java.util.ArrayList::class.java &&
                        p[2] == Int::class.javaPrimitiveType && p[3] == String::class.java
                    else -> p.firstOrNull()?.name == "com.tencent.map.ama.route.data.Route" &&
                        (if (mode == NavMode.MIXED) p.size == 1 else p.size == 2 && p[1] == String::class.java)
                }
            }, observeAfter { owner, args ->
                if (owner != null) startEngine(owner, mode, if (mode == NavMode.DRIVING) null else args.firstOrNull())
            })
            // TNaviCarbitBike inherits TNaviBike.stopNavi.
            if (name != "TNaviCarbitBike") hookMatching(cls, "tmap.$name.stop", { m ->
                m.name == "stopNavi" && m.parameterTypes.isEmpty() && m.returnType == Void.TYPE
            }, observeAfter { owner, _ -> if (owner != null) stopEngine(owner) })
        }
    }

    private fun walkBikeType(mode: NavMode, route: Any?): NavMode {
        val electric = (safeField(route, "ROUTE_TYPE_ELEC_BIKE") as? Number)?.toInt()
        return if (mode == NavMode.CYCLING && electric != null && safeInt(route, "type", -1) == electric)
            NavMode.EBIKE else mode
    }

    private fun seedRouteEta(route: Any?, carObj: Any? = null) {
        if (route != null) {
            val total = safeInt(route, "distance", -1)
            if (total > 0) updateMaxTripDist(totalTripDistanceM, total)
            val leftM = safeInt(route, "leftNavDistanceMeter", -1)
            val effLeft = if (leftM > 0) leftM else total
            if (effLeft > 0) {
                lastRemDist = formatDistance(effLeft)
                val maxD = updateMaxTripDist(totalTripDistanceM, effLeft)
                if (maxD > 0) {
                    lastProgressPct = (((maxD - effLeft).coerceAtLeast(0) * 100L) / maxD)
                        .toInt().coerceIn(0, 100)
                }
            }
            val leftSec = safeInt(route, "leftNavTimeSecond", -1)
            val totalTime = safeInt(route, "time", -1)
            val sec = when {
                leftSec > 0 -> leftSec
                totalTime > 0 -> totalTime
                else -> -1
            }
            if (sec > 0) {
                val mins = if (sec > 180) ((sec + 30) / 60).coerceAtLeast(1) else sec
                lastRemTime = formatDurationMinutes(mins)
                lastEtaText = formatEtaFromMinutes(mins)
            }
        }
        if (carObj != null) {
            val leftDis = (safeCall(carObj, "getLeftDis") as? Number)?.toInt() ?: -1
            if (leftDis > 0) {
                lastRemDist = formatDistance(leftDis)
                val maxD = updateMaxTripDist(totalTripDistanceM, leftDis)
                if (maxD > 0) {
                    lastProgressPct = (((maxD - leftDis).coerceAtLeast(0) * 100L) / maxD)
                        .toInt().coerceIn(0, 100)
                }
            }
            val leftTime = (safeCall(carObj, "getLeftTime") as? Number)?.toInt() ?: -1
            if (leftTime > 0) {
                val mins = ((leftTime + 30) / 60).coerceAtLeast(1)
                lastRemTime = formatDurationMinutes(mins)
                lastEtaText = formatEtaFromMinutes(mins)
            }
        }
    }

    private fun refreshEtaFromCarOrManager(carObj: Any?, cl: ClassLoader?) {
        if (carObj != null) {
            val route = safeCall(carObj, "getNavRoute")
            seedRouteEta(route, carObj)
        }
        if (lastRemDist.isNotEmpty() && lastRemTime.isNotEmpty()) return
        if (cl == null) return
        try {
            val mgrCls = safeCls(cl, "com.tencent.map.ama.navigation.ui.views.data.NavViewDataManager", null) ?: return
            val innerData = safeField(mgrCls, "innerData") ?: return
            val guidance = safeField(innerData, "guidance") ?: return
            val etaData = safeField(guidance, "etaData") ?: return
            val distM = safeInt(etaData, "leftDistance", safeInt(etaData, "distance", -1))
            if (distM > 0 && lastRemDist.isEmpty()) {
                lastRemDist = formatDistance(distM)
                val maxD = updateMaxTripDist(totalTripDistanceM, distM)
                if (maxD > 0) {
                    lastProgressPct = (((maxD - distM).coerceAtLeast(0) * 100L) / maxD)
                        .toInt().coerceIn(0, 100)
                }
            }
            val mins = safeInt(etaData, "leftTime", safeInt(etaData, "time", -1))
            if (mins > 0 && lastRemTime.isEmpty()) {
                val estMins = if (mins > 180) ((mins + 30) / 60).coerceAtLeast(1) else mins
                lastRemTime = formatDurationMinutes(estMins)
                lastEtaText = formatEtaFromMinutes(estMins)
            }
        } catch (_: Throwable) {
        }
    }

    @Synchronized private fun startEngine(owner: Any, mode: NavMode, route: Any?) {
        // Carbit delegates to the bike implementation using the same route.
        if (route != null && engine.get() === owner && activeRoute.get() === route &&
            engineSession == NavigationTelemetryHub.currentSessionId(PKG_TMAP)) return
        if (mode.isTransit() && transitPlan(route, null) == null) return
        val actual = walkBikeType(mode, route)
        engineSession = NavigationTelemetryHub.markStarted(PKG_TMAP)
        engine = WeakReference(owner)
        simulationPaused.set(false)
        lastTransitUpdateMs = 0L
        activeRoute = WeakReference(null)
        activeMode.set(actual)
        resetDrivingWalkCache()
        when {
            actual.isWalkBike() -> onWalkBikeSessionStart(actual, route)
            actual.isTransit() && route != null -> onTransitRouteInit(route)
            else -> {
                refreshEtaFromCarOrManager(owner, owner.javaClass.classLoader)
                NavigationTelemetryHub.updateDriving(
                    PKG_TMAP,
                    maneuver = "驾车导航中",
                    remainingDistance = lastRemDist,
                    remainingTime = lastRemTime,
                    etaText = lastEtaText,
                    progressPercent = lastProgressPct
                )
            }
        }
    }

    @Synchronized private fun stopEngine(owner: Any) {
        if (engine.get() !== owner) return
        val session = engineSession
        engine.clear()
        engineSession = 0L
        activeMode.set(NavMode.UNKNOWN)
        resetDrivingWalkCache()
        activeRoute.clear()
        lastTransitUpdateMs = 0L
        NavigationTelemetryHub.clear(PKG_TMAP, session)
    }

    // =========================================================================
    // 1. 驾车 & 巡航动态岛数据链 (fkc / fkm / fkl / fkk -> fkb & fjz)
    // =========================================================================

    private fun installDynamicIslandHooks(cl: ClassLoader) {
        // DynamicIslandDataManager (com.tencent.map.navisdk.a.fkc)
        val fkcCls = safeCls(cl, "com.tencent.map.navisdk.a.fkc", "tmap.island.mgr")
        if (fkcCls != null) {
            hookMatching(
                fkcCls, "tmap.fkc.driving",
                { m ->
                    val p = m.parameterTypes
                    m.name == "a" && p.size == 2 &&
                        p[0] == String::class.java && p[1].name.endsWith(".fkb")
                },
                observeAfter { _, args ->
                    val data = args.getOrNull(1) ?: return@observeAfter
                    onDrivingIslandData(data)
                }
            )
            hookMatching(
                fkcCls, "tmap.fkc.lights_int",
                { m ->
                    val p = m.parameterTypes
                    m.name == "a" && p.size == 2 &&
                        p[0].isArray && p[0].componentType?.name?.endsWith(".fkj") == true &&
                        p[1] == Int::class.javaPrimitiveType
                },
                observeAfter { _, args ->
                    onTrafficLightArray(args.getOrNull(0), asCruise = false, roadName = "")
                }
            )
            hookMatching(
                fkcCls, "tmap.fkc.lights_car",
                { m ->
                    val p = m.parameterTypes
                    m.name == "a" && p.size == 1 &&
                        p[0].isArray && p[0].componentType?.name?.endsWith(".fkj") == true
                },
                observeAfter { _, args ->
                    onTrafficLightArray(args.getOrNull(0), asCruise = false, roadName = "")
                }
            )
            hookMatching(
                fkcCls, "tmap.fkc.lights_cruise",
                { m ->
                    val p = m.parameterTypes
                    m.name == "a" && p.size == 2 &&
                        p[0].isArray && p[0].componentType?.name?.endsWith(".fkj") == true &&
                        p[1] == Float::class.javaPrimitiveType
                },
                observeAfter { _, args ->
                    onTrafficLightArray(args.getOrNull(0), asCruise = true, roadName = "")
                }
            )
            hookMatching(
                fkcCls, "tmap.fkc.cruise_road",
                { m ->
                    val p = m.parameterTypes
                    m.name == "a" && p.size == 2 &&
                        p[0] == String::class.java && p[1] == String::class.java
                },
                observeAfter { _, args ->
                    val road = (args.getOrNull(0) as? String)?.trim().orEmpty()
                    val nextRoad = (args.getOrNull(1) as? String)?.trim().orEmpty()
                    onCruiseRoadUpdate(road, nextRoad, null)
                }
            )
            hookMatching(
                fkcCls, "tmap.fkc.stop0",
                { m -> m.name == "c" && m.parameterTypes.isEmpty() && m.returnType == Void.TYPE },
                observeAfter { _, _ -> clearIfActiveModes(NavMode.DRIVING, NavMode.CRUISE) }
            )
            hookMatching(
                fkcCls, "tmap.fkc.stop1",
                { m ->
                    val p = m.parameterTypes
                    m.name == "b" && p.size == 1 && p[0] == String::class.java
                },
                observeAfter { _, _ -> clearIfActiveModes(NavMode.DRIVING, NavMode.CRUISE) }
            )
        }

        // 厂商策略直挂兜底（Xiaomi fkm / OPPO fkl / Honor fkk）
        val strategyNames = arrayOf(
            "com.tencent.map.navisdk.a.fkm",
            "com.tencent.map.navisdk.a.fkl",
            "com.tencent.map.navisdk.a.fkk"
        )
        for (idx in strategyNames.indices) {
            val sName = strategyNames[idx]
            val sCls = safeCls(cl, sName, if (idx < 2) "tmap.strategy.$idx" else null) ?: continue
            hookMatching(
                sCls, "tmap.strategy$idx.driving",
                { m ->
                    val p = m.parameterTypes
                    m.name == "a" && p.size == 1 && p[0].name.endsWith(".fkb")
                },
                observeAfter { _, args ->
                    val data = args.getOrNull(0) ?: return@observeAfter
                    onDrivingIslandData(data)
                }
            )
            hookMatching(
                sCls, "tmap.strategy$idx.cruise",
                { m ->
                    val p = m.parameterTypes
                    m.name == "a" && p.size == 1 && p[0].name.endsWith(".fjz")
                },
                observeAfter { _, args ->
                    val data = args.getOrNull(0) ?: return@observeAfter
                    onCruiseIslandData(data)
                }
            )
        }
    }

    private fun onDrivingIslandData(fkb: Any) {
        if (activeMode.get().let { it.isWalkBike() || it.isTransit() }) return
        val dirCode = safeInt(fkb, "c", -1)
        val roadName = safeStr(fkb, "d")
        val distMeters = safeInt(fkb, "e", -1)
        val distNum = safeStr(fkb, "f")
        val distUnit = safeStr(fkb, "g")
        val laneArrow = safeStr(fkb, "h")
        val laneRecommend = safeStr(fkb, "i")
        val laneVisible = safeBool(fkb, "k", false)
        val actionText = safeStr(fkb, "p")
        val spEnhanceText = safeStr(fkb, "r")
        val lights = safeField(fkb, "a")

        activeMode.set(NavMode.DRIVING)
        if (dirCode >= 0) {
            if (dirCode != lastDirectionCode) followingTurn = ""
            lastDirectionCode = dirCode
        }
        if (actionText.isNotEmpty()) lastActionText = actionText
        if (roadName.isNotEmpty()) lastNextRoad = roadName

        val stepDist = when {
            distNum.isNotEmpty() -> (distNum + distUnit).trim()
            distMeters >= 0 -> formatDistance(distMeters)
            else -> lastStepDist
        }
        if (stepDist.isNotEmpty()) lastStepDist = stepDist

        val (iconKey, dirManeuver) = mapCarDirection(if (dirCode >= 0) dirCode else lastDirectionCode)
        val maneuver = when {
            spEnhanceText.isNotEmpty() -> spEnhanceText
            actionText.isNotEmpty() && dirManeuver.isEmpty() -> actionText
            dirManeuver.isNotEmpty() -> dirManeuver
            else -> lastManeuver
        }
        if (maneuver.isNotEmpty()) lastManeuver = maneuver
        lastIconKey = iconKey

        val lane = if (laneVisible) formatLaneText(laneArrow, laneRecommend) else ""
        lastLaneGuidance = lane

        // fkb omits remaining distance/time/progress; query live TNaviCar / NavViewDataManager
        // so background driving ticks always keep accurate ETA & route progress.
        val carRef = engine.get()
        if (carRef != null) {
            val leftDis = (safeCall(carRef, "getLeftDis") as? Number)?.toInt() ?: -1
            if (leftDis > 0) {
                lastRemDist = formatDistance(leftDis)
                val maxD = updateMaxTripDist(totalTripDistanceM, leftDis)
                if (maxD > 0) {
                    lastProgressPct = (((maxD - leftDis).coerceAtLeast(0) * 100L) / maxD)
                        .toInt().coerceIn(0, 100)
                }
            }
            val leftTime = (safeCall(carRef, "getLeftTime") as? Number)?.toInt() ?: -1
            if (leftTime > 0) {
                val mins = ((leftTime + 30) / 60).coerceAtLeast(1)
                lastRemTime = formatDurationMinutes(mins)
                lastEtaText = formatEtaFromMinutes(mins)
            }
        }
        if (lastRemDist.isEmpty() || lastRemTime.isEmpty()) {
            refreshEtaFromCarOrManager(carRef, fkb.javaClass.classLoader)
        }

        NavigationTelemetryHub.updateDriving(
            pkg = PKG_TMAP,
            maneuver = lastManeuver,
            modeIconKey = lastIconKey,
            nextStepDistance = lastStepDist,
            nextRoadName = lastNextRoad,
            remainingDistance = lastRemDist,
            remainingTime = lastRemTime,
            etaText = lastEtaText,
            laneGuidance = lastLaneGuidance,
            progressPercent = lastProgressPct,
            followingTurn = followingAction()
        )

        if (lights != null) {
            onTrafficLightArray(lights, asCruise = false, roadName = "")
        }
    }

    private fun onCruiseIslandData(fjz: Any) {
        val road = safeStr(fjz, "a")
        val nextRoad = safeStr(fjz, "b")
        val lights = safeField(fjz, "c")
        onCruiseRoadUpdate(road, nextRoad, lights)
    }

    private fun onCruiseRoadUpdate(road: String, nextRoad: String, lightsObj: Any?) {
        val cur = activeMode.get()
        // 已有主动转弯导航（驾车/步骑/公交）时不降级为巡航
        if (cur == NavMode.DRIVING || cur.isWalkBike() || cur.isTransit()) {
            if (lightsObj != null && cur == NavMode.DRIVING) {
                onTrafficLightArray(lightsObj, asCruise = false, roadName = "")
            }
            return
        }
        activeMode.set(NavMode.CRUISE)
        val displayRoad = nextRoad.ifEmpty { road }
        NavigationTelemetryHub.mergePartial(PKG_TMAP) { prev ->
            (prev ?: NavigationTelemetry()).copy(
                mode = NavMode.CRUISE,
                stage = TransitStage.NONE,
                maneuver = if (road.isNotEmpty()) "巡航中 · $road" else "巡航中",
                modeIconKey = "cruise",
                nextRoadName = displayRoad.ifEmpty { prev?.nextRoadName.orEmpty() },
                sourceKind = SOURCE_ISLAND
            )
        }
        if (lightsObj != null) {
            onTrafficLightArray(lightsObj, asCruise = true, roadName = displayRoad)
        }
    }

    private fun onTrafficLightArray(arrObj: Any?, asCruise: Boolean, roadName: String) {
        val arr = arrObj as? Array<*> ?: return
        var bestState = TrafficLightState.NONE
        var bestSec = -1
        for (item in arr) {
            if (item == null) continue
            val k = safeInt(item, "k", -1)
            val l = safeInt(item, "l", -1)
            val state = when (k) {
                0 -> TrafficLightState.RED
                1 -> TrafficLightState.GREEN
                2 -> TrafficLightState.YELLOW
                else -> TrafficLightState.NONE
            }
            if (state != TrafficLightState.NONE) {
                bestState = state
                bestSec = l
                break
            }
        }
        if (bestState == TrafficLightState.NONE && asCruise) {
            val cur = activeMode.get()
            if (cur != NavMode.CRUISE && cur != NavMode.UNKNOWN) return
        }
        if (asCruise && (activeMode.get() == NavMode.UNKNOWN || activeMode.get() == NavMode.CRUISE)) {
            activeMode.set(NavMode.CRUISE)
            NavigationTelemetryHub.mergePartial(PKG_TMAP) { prev ->
                (prev ?: NavigationTelemetry()).copy(
                    mode = NavMode.CRUISE,
                    modeIconKey = prev?.modeIconKey?.ifEmpty { "cruise" } ?: "cruise",
                    trafficLightState = bestState,
                    trafficLightSeconds = bestSec,
                    nextRoadName = roadName.ifEmpty { prev?.nextRoadName.orEmpty() },
                    sourceKind = SOURCE_TRAFFIC
                )
            }
        } else {
            NavigationTelemetryHub.updateTrafficLight(
                pkg = PKG_TMAP,
                state = bestState,
                seconds = bestSec,
                roadName = roadName
            )
        }
    }

    // =========================================================================
    // 2. NavViewDataManager (无动态岛开关限制，并补齐剩余里程/时间/ETA)
    // =========================================================================

    private fun installNavViewDataHooks(cl: ClassLoader) {
        // Observe only the simulator. Do not start it, change playback or touch real locations.
        if (android.os.Build.VERSION.SDK_INT >= 36) {
            safeCls(cl, "com.tencent.map.ama.navigation.location.NavSimulateGpsProvider", null)?.let { sim ->
                for (method in listOf("pauseSimu", "resumeSimu")) {
                    hookMethodByName(sim, method, "tmap.navdata.$method", observeAfter { obj, _ ->
                        if (!ModuleLiveUpdate.isActive(PKG_TMAP) || !LiveActivityConfig.nativeSenderActive()) return@observeAfter
                        val paused = safeField(obj, "mPause") as? Boolean ?: return@observeAfter
                        ModuleLiveUpdate.onSimulationPause(PKG_TMAP, paused)
                        if (simulationPaused.getAndSet(paused) && !paused && method == "resumeSimu" &&
                            activeMode.get() == NavMode.DRIVING) NavigationTelemetryHub.markResumed(PKG_TMAP)
                    })
                }
            }
        }
        // NextNextDirection has no distance. Use the active route's adjacent segment,
        // not EventPoint.distance (distance to the FIRST junction).
        safeCls(cl, "com.tencent.map.navisdk.api.TNaviCar", null)?.let { car ->
            hookMethodByName(car, "updatePoint", "tmap.navdata.point", observeAfter { self, args ->
                if (!LiveActivityConfig.isEnabled()) return@observeAfter
                val point = args.lastOrNull() ?: return@observeAfter
                val left = safeInt(point, "totalDistanceLeft", -1)
                val route = safeCall(self, "getNavRoute")
                val total = safeInt(route, "distance", -1)
                if (total > 0) updateMaxTripDist(totalTripDistanceM, total)
                val index = safeInt(point, "segmentIndex", -1)
                val dir = safeInt(point, "intersection", -1)
                val dist = safeInt(point, "distance", -1)
                val road = safeStr(point, "nextRoadName")
                val segments = safeField(route, "segments") as? List<*>
                routeTurn = null

                var updatedAny = false
                if (left > 0) {
                    lastRemDist = formatDistance(left)
                    val maxD = if (total > 0 && left <= total) total else updateMaxTripDist(totalTripDistanceM, left)
                    if (maxD > 0) {
                        lastProgressPct = (((maxD - left).coerceAtLeast(0) * 100L) / maxD)
                            .toInt().coerceIn(0, 100)
                    }
                    updatedAny = true
                }
                val leftTimeSec = (safeCall(self, "getLeftTime") as? Number)?.toInt()
                    ?: safeInt(route, "leftNavTimeSecond", -1)
                if (leftTimeSec > 0) {
                    val mins = ((leftTimeSec + 30) / 60).coerceAtLeast(1)
                    lastRemTime = formatDurationMinutes(mins)
                    lastEtaText = formatEtaFromMinutes(mins)
                    updatedAny = true
                } else if (lastRemTime.isEmpty() && route != null) {
                    seedRouteEta(route, self)
                }

                if (road.isNotEmpty()) {
                    lastNextRoad = road
                    updatedAny = true
                }
                if (dir >= 0) {
                    val (iconKey, maneuver) = mapCarDirection(dir)
                    if (lastDirectionCode < 0 || dir == lastDirectionCode) {
                        lastDirectionCode = dir
                        if (iconKey.isNotEmpty()) lastIconKey = iconKey
                        if (maneuver.isNotEmpty()) lastManeuver = maneuver
                    }
                }
                if (left > 0 && total > 0 && left <= total && dist in 0..left && index >= 0 && dir >= 0) {
                    val segment = segments?.getOrNull(index + 1)
                    if (segment != null && dist <= 500) {
                        val hint = segmentTurn(mapCarDirection(dir).second, safeStr(segment, "entranceAction"),
                            safeStr(segment, "exitAction"), safeInt(segment, "distance", -1))
                        if (hint.isNotBlank()) routeTurn = dir to hint
                    }
                }
                if (dist >= 0 && (left <= 0 || dist <= left)) {
                    lastStepDist = if (dist < 15) "现在" else formatDistance(dist)
                    updatedAny = true
                }
                if (updatedAny && !activeMode.get().let { it.isWalkBike() || it.isTransit() }) {
                    publishNavDataUpdate()
                }
            }, quiet = true)
            hookMethodByName(car, "updateNavProgressBar", "tmap.navdata.carprog", observeAfter { self, _ ->
                if (!LiveActivityConfig.isEnabled()) return@observeAfter
                if (activeMode.get().let { it.isWalkBike() || it.isTransit() }) return@observeAfter
                val prevDist = lastRemDist
                val prevTime = lastRemTime
                val prevPct = lastProgressPct
                refreshEtaFromCarOrManager(self, cl)
                if (lastRemDist != prevDist || lastRemTime != prevTime || lastProgressPct != prevPct) {
                    publishNavDataUpdate()
                }
            }, quiet = true)
            hookMethodByName(car, "onUpdateNavRoute", "tmap.navdata.carroute", observeAfter { self, args ->
                if (!LiveActivityConfig.isEnabled()) return@observeAfter
                if (activeMode.get().let { it.isWalkBike() || it.isTransit() }) return@observeAfter
                seedRouteEta(args.firstOrNull(), self)
                if (lastRemDist.isNotEmpty() || lastRemTime.isNotEmpty()) publishNavDataUpdate()
            }, quiet = true)
        }
        val mgrCls = safeCls(
            cl,
            "com.tencent.map.ama.navigation.ui.views.data.NavViewDataManager",
            "tmap.navdata"
        ) ?: return

        hookMethodByName(mgrCls, "startNav", "tmap.navdata.start", observeAfter { _, _ ->
            ModuleLiveUpdate.onSimulationPause(PKG_TMAP, false)
            if (engine.get() == null) resetDrivingWalkCache()
        })
        hookMethodByName(mgrCls, "clear", "tmap.navdata.clear", observeAfter { _, _ ->
            clearIfActiveModes(NavMode.DRIVING, NavMode.CRUISE, NavMode.WALKING, NavMode.CYCLING, NavMode.EBIKE)
        })
        hookMethodByName(mgrCls, "release", "tmap.navdata.release", observeAfter { _, _ ->
            clearIfActiveModes(NavMode.DRIVING, NavMode.CRUISE, NavMode.WALKING, NavMode.CYCLING, NavMode.EBIKE)
        })
        hookMethodByName(mgrCls, "updateLeftTurnDistance", "tmap.navdata.stepdist", observeAfter { _, args ->
            val dist = (args.getOrNull(0) as? Number)?.toInt() ?: return@observeAfter
            if (dist < 0) return@observeAfter
            val prefix = (args.getOrNull(1) as? String)?.trim().orEmpty()
            val formatted = if (dist < 15) "现在" else formatDistance(dist)
            lastStepDist = formatted
            if (prefix.isNotEmpty() && lastManeuver.isEmpty()) {
                lastManeuver = prefix
            }
            publishNavDataUpdate()
        })
        hookMethodByName(mgrCls, "updateDirectionIcon", "tmap.navdata.dir", observeAfter { _, args ->
            val dir = (args.getOrNull(0) as? Number)?.toInt() ?: return@observeAfter
            if (dir < 0) return@observeAfter
            if (dir != lastDirectionCode) followingTurn = ""
            lastDirectionCode = dir
            val isWalkBike = activeMode.get().isWalkBike()
            val (iconKey, maneuver) = if (isWalkBike) mapWalkBikeDirection(dir) else mapCarDirection(dir)
            if (!isWalkBike && dir in 1..59 && LiveActivityConfig.isEnabled()) {
                TurnGlyph.update("navi_icon_$dir", maneuver) {
                    val ctx = org.navkit.core.HostPrefs.hostContext() ?: return@update null
                    val res = ctx.resources.getIdentifier("navi_icon_$dir", "drawable", ctx.packageName)
                    if (res > 0) ctx.getDrawable(res) else null
                }
            }
            lastIconKey = iconKey
            if (maneuver.isNotEmpty()) lastManeuver = maneuver
            publishNavDataUpdate()
        })
        hookMethodByName(mgrCls, "updateNextNextDirection", "tmap.navdata.following", observeAfter { _, args ->
            if (activeMode.get() != NavMode.DRIVING || !LiveActivityConfig.isEnabled()) return@observeAfter
            val next = mapCarDirection((args.firstOrNull() as? Number)?.toInt() ?: 0).second
            if (next != followingTurn) {
                followingTurn = next
                publishNavDataUpdate()
            }
        })
        hookMethodByName(mgrCls, "updateRoadName", "tmap.navdata.road", observeAfter { _, args ->
            val isClear = (args.getOrNull(1) as? Boolean) ?: false
            if (isClear) return@observeAfter
            val name = (args.getOrNull(0) as? String)?.trim().orEmpty()
            if (name.isEmpty()) return@observeAfter
            lastNextRoad = name
            publishNavDataUpdate()
        })
        hookMethodByName(mgrCls, "updateAction", "tmap.navdata.action", observeAfter { _, args ->
            val action = (args.getOrNull(0) as? String)?.trim().orEmpty()
            if (action.isEmpty()) return@observeAfter
            lastActionText = action
            if (lastManeuver.isEmpty()) lastManeuver = action
            publishNavDataUpdate()
        })
        hookMethodByName(mgrCls, "updateProgressBar", "tmap.navdata.progbar", observeAfter { _, args ->
            if (activeMode.get().let { it.isWalkBike() || it.isTransit() }) return@observeAfter
            val route = args.firstOrNull() ?: return@observeAfter
            seedRouteEta(route, engine.get())
            if (lastRemDist.isNotEmpty() || lastRemTime.isNotEmpty()) {
                publishNavDataUpdate()
            }
        }, quiet = true)
        hookMethodByName(mgrCls, "updateEtaInfo", "tmap.navdata.eta", observeAfter { _, args ->
            val distMeters = (args.getOrNull(0) as? Number)?.toInt() ?: -1
            val minutes = (args.getOrNull(1) as? Number)?.toInt() ?: -1
            if (distMeters >= 0) {
                lastRemDist = formatDistance(distMeters)
                val maxDist = updateMaxTripDist(totalTripDistanceM, distMeters)
                if (maxDist > 0) {
                    lastProgressPct = (((maxDist - distMeters).coerceAtLeast(0) * 100L) / maxDist)
                        .toInt().coerceIn(0, 100)
                }
            }
            if (minutes >= 0) {
                lastRemTime = formatDurationMinutes(minutes)
                lastEtaText = formatEtaFromMinutes(minutes)
            }
            publishNavDataUpdate()
        })
        hookMethodByName(mgrCls, "updateLaneInfo", "tmap.navdata.lane", observeAfter { _, args ->
            val laneObj = args.getOrNull(0) ?: return@observeAfter
            val arrow = safeStr(laneObj, "arrow")
            val recommend = safeStr(laneObj, "recommend")
            val formatted = formatLaneText(arrow, recommend)
            if (formatted.isNotEmpty()) {
                lastLaneGuidance = formatted
                publishNavDataUpdate()
            }
        })
        hookMethodByName(mgrCls, "updateLaneVisible", "tmap.navdata.lanevis", observeAfter { _, args ->
            val visible = (args.getOrNull(0) as? Boolean) ?: return@observeAfter
            if (!visible) {
                lastLaneGuidance = ""
                publishNavDataUpdate()
            }
        })
    }

    private fun publishNavDataUpdate() {
        val cur = activeMode.get()
        if (cur.isWalkBike()) return publishWalkBike(cur)
        // 不覆盖正在运行的公交/地铁遥测
        if (cur == NavMode.BUS || cur == NavMode.METRO || cur == NavMode.MIXED) return
        activeMode.set(NavMode.DRIVING)
        NavigationTelemetryHub.updateDriving(
            pkg = PKG_TMAP,
            maneuver = lastManeuver,
            modeIconKey = lastIconKey.ifEmpty { "drive" },
            nextStepDistance = lastStepDist,
            nextRoadName = lastNextRoad,
            remainingDistance = lastRemDist,
            remainingTime = lastRemTime,
            etaText = lastEtaText,
            laneGuidance = lastLaneGuidance,
            progressPercent = lastProgressPct,
            followingTurn = followingAction()
        )
    }

    // =========================================================================
    // 3. 红绿灯倒计时 Presenter (驾车 / 巡航 / 步骑)
    // =========================================================================

    private fun installTrafficLightHooks(cl: ClassLoader) {
        val carTlCls = safeCls(
            cl,
            "com.tencent.map.ama.navigation.presenter.trafficlight.TrafficLightPresenter",
            "tmap.tl.car"
        )
        if (carTlCls != null) {
            hookMethodByName(carTlCls, "notifySDTrafficLightCountDown", "tmap.tl.car.sd",
                observeAfter { _, args ->
                    val list = args.getOrNull(1) as? List<*> ?: return@observeAfter
                    publishPresenterTrafficLight(list, isMulti = false, isCruise = false)
                }
            )
        }

        val cruiseTlCls = safeCls(
            cl,
            "com.tencent.map.ama.navigation.presenter.trafficlight.TrafficLightCruisePresenter",
            "tmap.tl.cruise"
        )
        if (cruiseTlCls != null) {
            hookMethodByName(cruiseTlCls, "notifySDTrafficLightCountDown", "tmap.tl.cruise.sd",
                observeAfter { _, args ->
                    val list = args.getOrNull(1) as? List<*> ?: return@observeAfter
                    publishPresenterTrafficLight(list, isMulti = true, isCruise = true)
                }
            )
            hookMethodByName(cruiseTlCls, "destroy", "tmap.tl.cruise.destroy",
                observeAfter { _, _ ->
                    if (activeMode.get() == NavMode.CRUISE) {
                        clearIfActiveModes(NavMode.CRUISE)
                    } else {
                        NavigationTelemetryHub.updateTrafficLight(PKG_TMAP, TrafficLightState.NONE, -1)
                    }
                }
            )
        }

        val wbTlCls = safeCls(
            cl,
            "com.tencent.map.ama.navigation.presenter.trafficlight.TrafficLightWalkBikePresenter",
            "tmap.tl.walkbike"
        )
        if (wbTlCls != null) {
            hookMethodByName(wbTlCls, "notifySDTrafficLightCountDown", "tmap.tl.wb.sd",
                observeAfter { _, args ->
                    val list = args.getOrNull(1) as? List<*> ?: return@observeAfter
                    publishPresenterTrafficLight(list, isMulti = false, isCruise = false)
                }
            )
        }
    }

    private fun publishPresenterTrafficLight(list: List<*>, isMulti: Boolean, isCruise: Boolean) {
        var bestState = TrafficLightState.NONE
        var bestSeconds = -1
        for (item in list) {
            if (item == null) continue
            val redState = if (isMulti) {
                val stateList = safeCall(item, "getRedLightStateList") as? List<*>
                stateList?.firstOrNull()
            } else {
                safeCall(item, "getState")
            } ?: continue
            val lightInfo = safeCall(redState, "getCurLightInfo") ?: continue
            val lightType = (safeCall(lightInfo, "getLightType") as? Number)?.toInt() ?: -1
            val remainTime = (safeCall(lightInfo, "getRemainTime") as? Number)?.toInt() ?: -1
            val state = mapLightType(lightType)
            if (state != TrafficLightState.NONE) {
                bestState = state
                bestSeconds = remainTime
                break
            }
        }
        if (isCruise) {
            val cur = activeMode.get()
            if (cur != NavMode.UNKNOWN && cur != NavMode.CRUISE) return
            if (bestState == TrafficLightState.NONE && cur == NavMode.UNKNOWN) return
            activeMode.set(NavMode.CRUISE)
            NavigationTelemetryHub.mergePartial(PKG_TMAP) { prev ->
                (prev ?: NavigationTelemetry()).copy(
                    mode = NavMode.CRUISE,
                    modeIconKey = prev?.modeIconKey?.ifEmpty { "cruise" } ?: "cruise",
                    maneuver = prev?.maneuver?.ifEmpty { "巡航中" } ?: "巡航中",
                    trafficLightState = bestState,
                    trafficLightSeconds = bestSeconds,
                    sourceKind = SOURCE_TRAFFIC
                )
            }
        } else {
            NavigationTelemetryHub.updateTrafficLight(PKG_TMAP, bestState, bestSeconds)
        }
    }

    // =========================================================================
    // 4. 步行与骑行 (WalkNavOutputer / BicycleNavOutputer / WalkNavView / TNaviWalk / TNaviBike)
    // =========================================================================

    private fun installWalkBikeHooks(cl: ClassLoader) {
        hookWalkBikeOutputer(cl, "com.tencent.map.ama.navigation.engine.WalkNavOutputer", NavMode.WALKING, "tmap.walk.out")
        hookWalkBikeOutputer(cl, "com.tencent.map.ama.navigation.engine.BicycleNavOutputer", NavMode.CYCLING, "tmap.bike.out")


        // WalkNavView (+ 父类 fyd / BicycleNavView) 捕捉准确的分钟 ETA、剩余距离与转向图标
        val walkViewCls = safeCls(cl, "com.tencent.map.ama.navigation.ui.walk.WalkNavView", "tmap.walk.view")
        if (walkViewCls != null) {
            hookWalkBikeViewClass(walkViewCls, "tmap.wbview")
            val superCls = walkViewCls.superclass
            if (superCls != null && superCls.name != "java.lang.Object" &&
                !superCls.name.startsWith("android.")
            ) {
                hookWalkBikeViewClass(superCls, "tmap.wbview.base", quiet = true)
            }
        }
        val bikeViewCls = safeCls(cl, "com.tencent.map.ama.navigation.ui.bicycle.BicycleNavView", null)
        if (bikeViewCls != null && bikeViewCls != walkViewCls) {
            hookWalkBikeViewClass(bikeViewCls, "tmap.bikeview", quiet = true)
        }

        // NavWalkBikeManager 兜底退出信号
        val wbMgrCls = safeCls(cl, "com.tencent.map.ama.navigation.NavWalkBikeManager", "tmap.wb.mgr")
        if (wbMgrCls != null) {
            hookMethodByName(wbMgrCls, "uploadNavData", "tmap.wb.event", observeAfter { _, args ->
                val evt = args.getOrNull(0)?.toString().orEmpty()
                if (evt.contains("NAV_EXIT")) {
                    clearIfActiveModes(NavMode.WALKING, NavMode.CYCLING, NavMode.EBIKE)
                }
            })
        }
    }

    private fun hookWalkBikeOutputer(cl: ClassLoader, className: String, mode: NavMode, idPrefix: String) {
        val cls = safeCls(cl, className, idPrefix) ?: return
        hookMethodByName(cls, "onInitializing", "$idPrefix.init", observeAfter { _, args ->
            // The same initialization can be reported by both API and outputer.
            // Only startNavi owns the session; this also covers a late hook attach.
            if (engine.get() == null) onWalkBikeSessionStart(mode, args.getOrNull(0))
        })
        hookMethodByName(cls, "onUpdateRoadAction", "$idPrefix.action", observeAfter { _, args ->
            val dir = (args.getOrNull(0) as? Number)?.toInt() ?: return@observeAfter
            val effMode = effectiveWalkBikeMode(mode) ?: return@observeAfter
            activeMode.set(effMode)
            val (iconKey, maneuver) = mapWalkBikeDirection(dir)
            lastDirectionCode = dir
            lastIconKey = iconKey
            if (maneuver.isNotEmpty()) lastManeuver = maneuver
            publishWalkBike(effMode)
        })
        hookMethodByName(cls, "onUpdateRoadName", "$idPrefix.road", observeAfter { _, args ->
            val road = (args.getOrNull(0) as? String)?.trim().orEmpty()
            if (road.isEmpty()) return@observeAfter
            val effMode = effectiveWalkBikeMode(mode) ?: return@observeAfter
            lastNextRoad = road
            publishWalkBike(effMode)
        })
        hookMethodByName(cls, "onUpdateLeftDistance", "$idPrefix.stepdist", observeAfter { _, args ->
            val dist = (args.getOrNull(0) as? Number)?.toInt() ?: return@observeAfter
            if (dist < 0) return@observeAfter
            val effMode = effectiveWalkBikeMode(mode) ?: return@observeAfter
            lastStepDist = if (dist < 15) "现在" else formatDistance(dist)
            publishWalkBike(effMode)
        })
        hookMethodByName(cls, "onUpdateLeftTimeDistance", "$idPrefix.rem", observeAfter { _, args ->
            val timeRaw = (args.getOrNull(0) as? Number)?.toInt() ?: -1
            val distMeters = (args.getOrNull(1) as? Number)?.toInt() ?: -1
            val effMode = effectiveWalkBikeMode(mode) ?: return@observeAfter
            if (distMeters >= 0) {
                lastWalkBikeRemDistM = distMeters
                lastRemDist = formatDistance(distMeters)
                val maxD = updateMaxTripDist(walkBikeTotalDistM, distMeters)
                if (maxD > 0) {
                    lastProgressPct = (((maxD - distMeters).coerceAtLeast(0) * 100L) / maxD)
                        .toInt().coerceIn(0, 100)
                }
            }
            // 仅当 WalkNavView / NavViewDataManager 未给出分钟值时由引擎时间兜底
            if (timeRaw > 0 && lastWalkBikeMinutes < 0) {
                val estMinutes = if (timeRaw > 180) ((timeRaw + 30) / 60).coerceAtLeast(1) else timeRaw
                lastRemTime = formatDurationMinutes(estMinutes)
                lastEtaText = formatEtaFromMinutes(estMinutes)
            }
            publishWalkBike(effMode)
        })
        hookMethodByName(cls, "onReleasing", "$idPrefix.release", observeAfter { _, _ ->
            if (mode == NavMode.CYCLING) clearIfActiveModes(mode, NavMode.EBIKE) else clearIfActiveModes(mode)
        })
    }

    private fun hookWalkBikeViewClass(cls: Class<*>, idPrefix: String, quiet: Boolean = false) {
        hookDeclaredByName(cls, "onUpdateTurnIcon", "$idPrefix.turn", observeAfter { _, args ->
            val dir = (args.getOrNull(1) as? Number)?.toInt() ?: return@observeAfter
            val mode = currentWalkBikeOrFallback(cls) ?: return@observeAfter
            val (iconKey, maneuver) = mapWalkBikeDirection(dir)
            lastDirectionCode = dir
            lastIconKey = iconKey
            if (maneuver.isNotEmpty()) lastManeuver = maneuver
            publishWalkBike(mode)
        }, quiet)
        hookDeclaredByName(cls, "onUpdateSegmentLeftDistance", "$idPrefix.segdist", observeAfter { _, args ->
            val dist = (args.getOrNull(1) as? Number)?.toInt() ?: return@observeAfter
            if (dist < 0) return@observeAfter
            val mode = currentWalkBikeOrFallback(cls) ?: return@observeAfter
            lastStepDist = if (dist < 15) "现在" else formatDistance(dist)
            publishWalkBike(mode)
        }, quiet)
        hookDeclaredByName(cls, "onUpdateRoadSigns", "$idPrefix.road", observeAfter { _, args ->
            val nextRoad = (args.getOrNull(1) as? String)?.trim().orEmpty()
            val curRoad = (args.getOrNull(0) as? String)?.trim().orEmpty()
            val displayRoad = nextRoad.ifEmpty { curRoad }
            if (displayRoad.isEmpty()) return@observeAfter
            val mode = currentWalkBikeOrFallback(cls) ?: return@observeAfter
            lastNextRoad = displayRoad
            publishWalkBike(mode)
        }, quiet)
        hookDeclaredByName(cls, "onUpdateRouteLeftDistance", "$idPrefix.routedist", observeAfter { _, args ->
            val dist = (args.getOrNull(1) as? Number)?.toInt() ?: return@observeAfter
            if (dist < 0) return@observeAfter
            val mode = currentWalkBikeOrFallback(cls) ?: return@observeAfter
            lastWalkBikeRemDistM = dist
            lastRemDist = formatDistance(dist)
            val maxD = updateMaxTripDist(walkBikeTotalDistM, dist)
            if (maxD > 0) {
                lastProgressPct = (((maxD - dist).coerceAtLeast(0) * 100L) / maxD)
                    .toInt().coerceIn(0, 100)
            }
            publishWalkBike(mode)
        }, quiet)
        hookDeclaredByName(cls, "onUpdateLeftTime", "$idPrefix.time", observeAfter { _, args ->
            val minutes = (args.getOrNull(1) as? Number)?.toInt() ?: return@observeAfter
            if (minutes < 0) return@observeAfter
            val mode = currentWalkBikeOrFallback(cls) ?: return@observeAfter
            lastWalkBikeMinutes = minutes
            lastRemTime = formatDurationMinutes(minutes)
            lastEtaText = formatEtaFromMinutes(minutes)
            publishWalkBike(mode)
        }, quiet)
    }

    private fun onWalkBikeSessionStart(fallback: NavMode, routeObj: Any?) {
        val mode = walkBikeType(fallback, routeObj)
        resetDrivingWalkCache()
        activeRoute = WeakReference<Any>(routeObj)
        activeMode.set(mode)
        val routeDist = safeInt(routeObj, "distance", -1)
        if (routeDist > 0) {
            walkBikeTotalDistM.set(routeDist)
            lastRemDist = formatDistance(routeDist)
            lastProgressPct = 0
        }
        val routeTimeSecOrMin = safeInt(routeObj, "time", -1)
        if (routeTimeSecOrMin > 0) {
            val mins = if (routeTimeSecOrMin > 180) ((routeTimeSecOrMin + 30) / 60).coerceAtLeast(1) else routeTimeSecOrMin
            lastWalkBikeMinutes = mins
            lastRemTime = formatDurationMinutes(mins)
            lastEtaText = formatEtaFromMinutes(mins)
        }
        lastIconKey = if (mode == NavMode.WALKING) "walk" else "bike"
        lastManeuver = "${mode.label}导航中"
        publishWalkBike(mode)
    }

    private fun effectiveWalkBikeMode(fallback: NavMode): NavMode? {
        val cur = activeMode.get()
        return when {
            cur == NavMode.UNKNOWN || cur == NavMode.CRUISE -> fallback
            cur == fallback || (fallback == NavMode.CYCLING && cur == NavMode.EBIKE) -> cur
            else -> null
        }
    }

    private fun currentWalkBikeOrFallback(viewCls: Class<*>): NavMode? {
        val cur = activeMode.get()
        if (cur.isWalkBike()) return cur
        if (cur == NavMode.DRIVING || cur == NavMode.BUS || cur == NavMode.METRO || cur == NavMode.MIXED) {
            return null
        }
        return if (viewCls.name.contains("Bicycle", ignoreCase = true)) NavMode.CYCLING else NavMode.WALKING
    }

    private fun publishWalkBike(mode: NavMode) {
        activeMode.set(mode)
        val defaultIcon = if (mode == NavMode.WALKING) "walk" else "bike"
        NavigationTelemetryHub.updateWalkBike(
            pkg = PKG_TMAP,
            mode = mode,
            maneuver = lastManeuver,
            modeIconKey = lastIconKey.ifEmpty { defaultIcon },
            nextStepDistance = lastStepDist,
            nextRoadName = lastNextRoad,
            remainingDistance = lastRemDist,
            remainingTime = lastRemTime,
            etaText = lastEtaText,
            progressPercent = lastProgressPct
        )
    }

    // =========================================================================
    // 5. 公交 / 地铁 / 混合出行 (gps RouteStateManager -> gqj RouteStateShowInfo)
    // =========================================================================

    private fun installTransitHooks(cl: ClassLoader) {
        val gpsCls = safeCls(cl, "com.tencent.map.navisdk.a.gps", "tmap.transit.state")
        if (gpsCls != null) {
            // RouteStateManager.a(Route, Context): 线路装载时立即发布首段混合/公交/地铁遥测
            hookMatching(
                gpsCls, "tmap.gps.setroute",
                { m ->
                    val p = m.parameterTypes
                    m.name == "a" && p.size == 2 &&
                        p[0].name.endsWith(".Route") &&
                        p[1].name == "android.content.Context"
                },
                observeAfter { _, args ->
                    val routeObj = args.getOrNull(0) ?: return@observeAfter
                    onTransitRouteInit(routeObj)
                }
            )
            // RouteStateManager.a(gqj) / b(gqj): 直接填充 gqj 展示字段的入口
            hookMatching(
                gpsCls, "tmap.gps.fill",
                { m ->
                    val p = m.parameterTypes
                    (m.name == "a" || m.name == "b") && p.size == 1 &&
                        p[0].name.endsWith(".gqj")
                },
                observeAfter { self, args ->
                    val gqj = args.getOrNull(0) ?: return@observeAfter
                    onRouteStateShowInfo(self, gqj)
                }
            )
            hookMatching(
                gpsCls, "tmap.gps.a",
                { m ->
                    (m.name == "a" || m.name == "b") &&
                        m.parameterTypes.isEmpty() &&
                        m.returnType.name.endsWith(".gqj")
                },
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val res = chain.proceed()
                        try {
                            if (!LiveActivityConfig.isEnabled()) return res
                            if (res != null) {
                                onRouteStateShowInfo(chain.thisObject, res)
                            }
                        } catch (t: Throwable) {
                            logMissOnce("tmap.gps.cb", "transit state err: ${t.message}")
                        }
                        return res
                    }
                }
            )
        }

        val gqpCls = safeCls(cl, "com.tencent.map.navisdk.a.gqp", "tmap.transit.hippy")
        if (gqpCls != null) {
            // HippyNaviModel.a(b, boolean): 点击「开始导航（下车提醒）」时立刻从 q (Route) 抽取首段状态
            hookMatching(
                gqpCls, "tmap.gqp.start",
                { m ->
                    val p = m.parameterTypes
                    m.name == "a" && p.size == 2 &&
                        p[1] == Boolean::class.javaPrimitiveType &&
                        p[0] != Boolean::class.javaPrimitiveType
                },
                observeAfter { self, _ ->
                    val routeObj = safeField(self, "q") ?: return@observeAfter
                    onTransitRouteInit(routeObj)
                }
            )
            hookMethodByName(gqpCls, "updateWillWalkDistance", "tmap.gqp.walkdist", observeAfter { self, args ->
                val distM = (args.getOrNull(0) as? Number)?.toInt() ?: -1
                if (distM < 0) return@observeAfter
                val routeObj = safeField(self, "q") ?: return@observeAfter
                if (!activeMode.get().isTransit()) onTransitRouteInit(routeObj)
                if (!activeMode.get().isTransit()) return@observeAfter
                if (NavigationTelemetryHub.latestFresh(PKG_TMAP)?.mode?.isTransit() != true) return@observeAfter
                NavigationTelemetryHub.mergePartial(PKG_TMAP) { prev ->
                    (prev ?: NavigationTelemetry()).copy(nextStepDistance = formatDistance(distM))
                }
            })
            hookMethodByName(gqpCls, "onDestinationArrival", "tmap.gqp.arrive", observeAfter { self, _ ->
                if (!activeMode.get().isTransit()) return@observeAfter
                val route = safeField(self, "q") ?: activeRoute.get()
                val plan = transitPlan(route, null)
                NavigationTelemetryHub.updateTransit(
                    pkg = PKG_TMAP,
                    mode = plan?.mode ?: activeMode.get(),
                    stage = TransitStage.ARRIVED,
                    targetStop = safeStr(safeField(route, "to"), "name"),
                    progressPercent = 100,
                    forceReset = true,
                    legs = plan?.legs.orEmpty(),
                    currentLeg = plan?.legs?.lastIndex ?: -1
                )
            })
            hookMatching(
                gqpCls, "tmap.gqp.stop",
                { m ->
                    val p = m.parameterTypes
                    m.name == "a" && p.size == 2 &&
                        p[0] == Boolean::class.javaPrimitiveType &&
                        p[1] == Boolean::class.javaPrimitiveType
                },
                observeAfter { _, _ ->
                    clearIfActiveModes(NavMode.BUS, NavMode.METRO, NavMode.MIXED)
                }
            )
        }
    }

    private data class TransitPlan(
        val legs: List<NavigationLeg>,
        val firstTransit: Any,
        val current: Int
    ) {
        val mode: NavMode get() = if (legs.size > 1) NavMode.MIXED else legs.first().mode
    }

    /** Tencent Route.allSegments contains start/end sentinels. Keep segment
     * identity: two rides on the same line can have entirely different stops.
     * Read CYCLE/TAXI from BusRouteSegment rather than guessing 7 vs 8. */
    private fun transitPlan(route: Any?, current: Any?): TransitPlan? {
        val segments = safeField(route, "allSegments") as? List<*> ?: return null
        if (segments.isEmpty() || segments.size > 128) return null
        val legs = ArrayList<NavigationLeg>()
        var firstTransit: Any? = null
        var index = -1
        for (seg in segments) {
            if (seg == null) continue
            val type = safeInt(seg, "type", -1)
            val mode = when (type) {
                0 -> NavMode.WALKING
                1 -> NavMode.BUS
                2 -> NavMode.METRO
                3, 4 -> continue // START / FINISH
                else -> when {
                    type < 0 -> return null
                    type == safeInt(seg, "CYCLE", -1) -> NavMode.CYCLING
                    type == safeInt(seg, "TAXI", -1) -> NavMode.TAXI
                    else -> return null
                }
            }
            if (seg === current) index = legs.size
            val label = if (mode.isTransit()) {
                if (firstTransit == null) firstTransit = seg
                safeStr(seg, "name")
            } else safeInt(seg, "distance", -1).takeIf { it > 0 }?.let { formatDistance(it) }.orEmpty()
            legs.add(NavigationLeg(mode, label))
        }
        return TransitPlan(legs, firstTransit ?: return null, index)
    }

    private fun onTransitRouteInit(routeObj: Any) {
        if (engine.get() != null && !activeMode.get().isTransit()) return
        if (activeRoute.get() === routeObj && activeMode.get().isTransit() &&
            NavigationTelemetryHub.latestFresh(PKG_TMAP)?.mode?.isTransit() == true) return
        val plan = transitPlan(routeObj, null) ?: return
        activeRoute = WeakReference(routeObj)
        val first = plan.legs.first()
        val station = safeStr(plan.firstTransit, "on")
        val exit = safeStr(safeField(plan.firstTransit, "onExit"), "name")
        val targetStop = when {
            station.isNotEmpty() && exit.isNotEmpty() -> "$station($exit)"
            station.isNotEmpty() -> station
            else -> safeStr(safeField(routeObj, "to"), "name")
        }
        val routeTimeRaw = safeInt(routeObj, "time", -1)
        val totalMin = when {
            routeTimeRaw > 180 -> ((routeTimeRaw + 30) / 60).coerceAtLeast(1)
            routeTimeRaw > 0 -> routeTimeRaw
            else -> -1
        }
        val routeDistM = safeInt(routeObj, "distance", -1)
        activeMode.set(plan.mode)
        lastTransitUpdateMs = SystemClock.uptimeMillis()
        NavigationTelemetryHub.updateTransit(
            pkg = PKG_TMAP,
            mode = plan.mode,
            stage = if (first.mode.isTransit()) TransitStage.WAITING_ARRIVAL else TransitStage.WALK_TO_STATION,
            lineName = safeStr(plan.firstTransit, "name"),
            targetStop = targetStop,
            nextStepDistance = if (first.mode.isTransit()) "" else first.label,
            remainingDistance = if (routeDistM > 0) formatDistance(routeDistM) else "",
            remainingTime = if (totalMin > 0) formatDurationMinutes(totalMin) else "",
            etaText = if (totalMin > 0) formatEtaFromMinutes(totalMin) else "",
            progressPercent = 0,
            forceReset = true,
            legs = plan.legs,
            currentLeg = 0
        )
    }

    private fun onRouteStateShowInfo(gpsObj: Any?, gqj: Any) {
        if (engine.get() != null && !activeMode.get().isTransit()) return
        val routeState = safeInt(gqj, "b", -1)
        if (routeState < 0) return

        val curSeg = safeField(gqj, "t")
        val nextSeg = safeField(gqj, "u")
        val nextNextSeg = safeField(gqj, "v")
        val routeObj = safeField(gpsObj, "t") ?: activeRoute.get()
        val plan = transitPlan(routeObj, curSeg)

        val segType = safeInt(curSeg, "type", -1)
        val nextType = safeInt(nextSeg, "type", -1)
        val nextNextType = safeInt(nextNextSeg, "type", -1)

        val remStops = safeInt(gqj, "x", -1)
        val passedTransitCount = safeInt(gqj, "z", 0)
        val segRemMin = safeInt(gqj, "o", -1)
        val totalRemMin = safeInt(gqj, "p", -1)
        val segRemDistM = safeInt(gqj, "r", -1)

        val mainStartLine = safeCharSeq(gqj, "A")
        val mainSecStart = safeCharSeq(gqj, "B")
        val mainSecTail = safeCharSeq(gqj, "C")
        val topSubInfo = safeCharSeq(gqj, "D")
        val topTabMainStart = safeCharSeq(gqj, "f")
        val topTabMainTail = safeCharSeq(gqj, "g")
        val topTabSub = safeCharSeq(gqj, "e")
        val allTimeStr = safeCharSeq(gqj, "q").ifEmpty { safeCharSeq(gqj, "i") }

        val destName = safeStr(safeField(routeObj, "to"), "name")
        val mode = plan?.mode ?: resolveTransitMode(routeObj, routeState, segType, nextType, nextNextType)

        // 实时公交到站信息 gqj.j (gpt.a) -> f (RealtimeBusInfo)
        val etaAdapterItem = safeField(gqj, "j")
        val rtBus = safeField(etaAdapterItem, "f")
        val rtStopNum = safeInt(rtBus, "stopNum", -1)
        val rtStrEta = safeStr(rtBus, "strEta")
        val rtDesc = safeStr(rtBus, "realtimeBusStatusDesc")
        val rtEtaSecOrMin = safeInt(rtBus, "eta", -1)

        val stage: TransitStage
        var lineName = ""
        var currentStop = ""
        var nextStop = ""
        var targetStop = ""
        var remainingStops = -1
        var arrivalCountdown = ""
        var alightingReminder = false
        var transferGuidance = ""
        var nextStepDistance = if (segRemDistM >= 0) formatDistance(segRemDistM) else ""

        when (routeState) {
            1, 17, 19 -> {
                stage = TransitStage.NONE
                lineName = safeStr(nextSeg ?: curSeg, "name")
                targetStop = destName
            }
            2, 3 -> {
                // z > 0 表示已经历至少一段公交/地铁，当前步行为站间换乘
                stage = if (passedTransitCount > 0) TransitStage.TRANSFER else TransitStage.WALK_TO_STATION
                val targetSeg = nextSeg ?: curSeg
                lineName = safeStr(targetSeg, "name")
                val onStation = safeStr(targetSeg, "on")
                val onExitName = safeStr(safeField(targetSeg, "onExit"), "name")
                targetStop = if (onExitName.isNotEmpty() && onStation.isNotEmpty()) {
                    "$onStation $onExitName"
                } else {
                    onStation
                }
                if (stage == TransitStage.TRANSFER) {
                    transferGuidance = buildNonBlankJoin(
                        if (targetStop.isNotEmpty()) "前往 $targetStop" else "",
                        if (lineName.isNotEmpty()) "换乘 $lineName" else ""
                    )
                }
            }
            4, 5, 10, 11 -> {
                stage = TransitStage.WAITING_ARRIVAL
                lineName = safeStr(curSeg, "name")
                currentStop = safeStr(curSeg, "on")
                targetStop = safeStr(curSeg, "off")
                arrivalCountdown = buildArrivalCountdown(rtDesc, rtStrEta, rtStopNum, rtEtaSecOrMin, topTabSub, topSubInfo, curSeg)
            }
            6, 8, 9, 13, 14, 15 -> {
                lineName = safeStr(curSeg, "name")
                targetStop = safeStr(curSeg, "off")
                val stations = safeField(curSeg, "stations") as? List<*>
                val stopPair = resolveCurrentAndNextStop(stations, remStops, curSeg)
                currentStop = stopPair.first
                nextStop = stopPair.second
                remainingStops = remStops

                val arrivedCurrentAlighStop = remStops == 0 ||
                    mainStartLine.startsWith("到达") ||
                    topTabMainStart.startsWith("到达")
                val nearAlight = remStops in 0..1 ||
                    topTabMainTail.contains("下车") ||
                    topTabMainTail.contains("出站") ||
                    mainStartLine.startsWith("到达") ||
                    topTabMainStart.startsWith("到达")
                alightingReminder = nearAlight

                val hasNextTransit = isTransitSegType(nextType) ||
                    (nextType == 0 && isTransitSegType(nextNextType))
                if (arrivedCurrentAlighStop && hasNextTransit) {
                    stage = TransitStage.TRANSFER
                    transferGuidance = topSubInfo.ifEmpty {
                        val nextLine = safeStr(if (isTransitSegType(nextType)) nextSeg else nextNextSeg, "name")
                        if (nextLine.isNotEmpty()) "下车换乘 $nextLine" else "准备下车换乘"
                    }
                } else {
                    stage = TransitStage.RIDING_TRANSIT
                    if (nearAlight) {
                        transferGuidance = buildNonBlankJoin(mainSecStart, topSubInfo)
                    }
                }
            }
            20 -> {
                stage = TransitStage.WALK_TO_DESTINATION
                targetStop = destName
                lineName = destName
            }
            16 -> {
                stage = TransitStage.ARRIVED
                targetStop = destName
                nextStepDistance = ""
            }
            22, 23, 24, 25, 26, 27, 28, 29, 30, 31 -> {
                // 骑行/打车与公交地铁混行段
                when (routeState) {
                    22, 26 -> stage = if (passedTransitCount > 0) TransitStage.TRANSFER else TransitStage.WALK_TO_STATION
                    30, 31 -> {
                        stage = if (isTransitSegType(nextType) || isTransitSegType(nextNextType)) {
                            TransitStage.TRANSFER
                        } else {
                            TransitStage.WALK_TO_DESTINATION
                        }
                        transferGuidance = topSubInfo.ifEmpty { mainStartLine }
                    }
                    else -> {
                        stage = if (segType == 1 || segType == 2) TransitStage.RIDING_TRANSIT else TransitStage.WALK_TO_STATION
                    }
                }
                lineName = safeStr(curSeg, "name").ifEmpty { safeStr(nextSeg, "name") }
                currentStop = safeStr(curSeg, "on")
                targetStop = safeStr(curSeg, "off").ifEmpty { destName }
            }
            else -> return
        }

        val remMin = if (totalRemMin > 0) totalRemMin else segRemMin
        val remTimeText = when {
            remMin > 0 -> formatDurationMinutes(remMin)
            allTimeStr.isNotEmpty() -> allTimeStr
            else -> ""
        }
        val etaText = if (remMin > 0) formatEtaFromMinutes(remMin) else ""
        val progress = when {
            stage == TransitStage.ARRIVED -> 100
            else -> computeTransitProgress(routeObj, gpsObj, curSeg)
        }

        val legs = plan?.legs.orEmpty()
        val current = when {
            stage == TransitStage.ARRIVED -> legs.lastIndex
            stage == TransitStage.WALK_TO_DESTINATION && legs.lastOrNull()?.mode?.isTransit() == false -> legs.lastIndex
            else -> plan?.current ?: -1
        }
        activeMode.set(mode)
        if (plan != null) activeRoute = WeakReference<Any>(routeObj)
        lastTransitUpdateMs = SystemClock.uptimeMillis()
        NavigationTelemetryHub.updateTransit(
            pkg = PKG_TMAP,
            mode = mode,
            stage = stage,
            lineName = lineName,
            currentStop = currentStop,
            nextStop = nextStop,
            targetStop = targetStop,
            remainingStops = remainingStops,
            arrivalCountdownText = arrivalCountdown,
            alightingReminder = alightingReminder,
            transferGuidance = transferGuidance,
            nextStepDistance = nextStepDistance,
            remainingDistance = "",
            remainingTime = remTimeText,
            etaText = etaText,
            progressPercent = progress,
            forceReset = stage == TransitStage.ARRIVED,
            legs = legs,
            currentLeg = current
        )
    }

    // =========================================================================
    // 6. 腾讯公交/地铁实时后台提醒推送 (NavNotificationManagerImpl / fsk)
    // =========================================================================

    private fun installTransitPushHooks(cl: ClassLoader) {
        val implCls = safeCls(
            cl,
            "com.tencent.map.ama.navigation.model.alive.NavNotificationManagerImpl",
            "tmap.push.impl"
        )
        if (implCls != null) {
            hookMethodByName(implCls, "sendPush", "tmap.push.send", observeAfter { _, args ->
                val title = (args.getOrNull(0) as? String).orEmpty()
                val text = (args.getOrNull(1) as? String).orEmpty()
                onTransitPush(title, text)
            })
            hookMethodByName(implCls, "cancelPush", "tmap.push.cancel", observeAfter { _, _ ->
                clearIfActiveModes(NavMode.BUS, NavMode.METRO, NavMode.MIXED)
            })
        }

        val fskCls = safeCls(cl, "com.tencent.map.navisdk.a.fsk", "tmap.push.fsk")
        if (fskCls != null) {
            hookMatching(
                fskCls, "tmap.fsk.send",
                { m ->
                    val p = m.parameterTypes
                    m.name == "a" && p.size == 4 &&
                        p[1] == String::class.java &&
                        p[2] == String::class.java &&
                        p[3] == Boolean::class.javaPrimitiveType
                },
                observeAfter { _, args ->
                    val title = (args.getOrNull(1) as? String).orEmpty()
                    val text = (args.getOrNull(2) as? String).orEmpty()
                    onTransitPush(title, text)
                }
            )
            hookMatching(
                fskCls, "tmap.fsk.cancel",
                { m ->
                    val p = m.parameterTypes
                    m.name == "b" && p.size == 1 && p[0].name == "android.content.Context"
                },
                observeAfter { _, _ ->
                    clearIfActiveModes(NavMode.BUS, NavMode.METRO, NavMode.MIXED)
                }
            )
        }
    }

    private fun onTransitPush(title: String, text: String) {
        val combined = "$title $text".trim()
        if (combined.isEmpty()) return
        val cur = activeMode.get()
        if (cur.isWalkBike() || cur == NavMode.DRIVING) return
        // A road name containing “站” or an arrival message is not a bus trip.
        val looksLikeTransit = combined.contains("下车提醒") || combined.contains("换乘") ||
            combined.contains("公交") || combined.contains("地铁")
        if (!looksLikeTransit && !cur.isTransit()) return

        val alighting = combined.contains("下车") || combined.contains("即将到达") ||
            combined.contains("准备下") || combined.contains("出站")
        val isTransfer = combined.contains("换乘")
        val isArrived = combined.contains("行程结束") || combined.contains("已到达目的地")
        val inferredMode = when {
            cur == NavMode.BUS || cur == NavMode.METRO || cur == NavMode.MIXED -> cur
            combined.contains("地铁") -> NavMode.METRO
            combined.contains("公交") -> NavMode.BUS
            else -> NavMode.BUS
        }
        val inferredStage = when {
            isArrived -> TransitStage.ARRIVED
            isTransfer -> TransitStage.TRANSFER
            alighting -> TransitStage.RIDING_TRANSIT
            combined.contains("步行") && combined.contains("目的地") -> TransitStage.WALK_TO_DESTINATION
            combined.contains("步行") || combined.contains("进站") -> TransitStage.WALK_TO_STATION
            combined.contains("等车") || combined.contains("候车") || combined.contains("即将到站") ->
                TransitStage.WAITING_ARRIVAL
            else -> TransitStage.NONE
        }

        val now = SystemClock.uptimeMillis()
        val recentGps = (now - lastTransitUpdateMs) < 3000L
        activeMode.set(inferredMode)
        NavigationTelemetryHub.mergePartial(PKG_TMAP, nowMs = now) { prev ->
            val base = prev?.takeIf { it.mode.isTransit() } ?: NavigationTelemetry(mode = inferredMode)
            val useStage = if (!recentGps && inferredStage != TransitStage.NONE) {
                inferredStage
            } else if (base.stage == TransitStage.NONE && inferredStage != TransitStage.NONE) {
                inferredStage
            } else {
                base.stage
            }
            base.copy(
                mode = if (base.mode == NavMode.UNKNOWN) inferredMode else base.mode,
                stage = useStage,
                alightingReminder = base.alightingReminder || alighting,
                transferGuidance = base.transferGuidance.ifEmpty {
                    if (isTransfer || alighting) text.ifEmpty { title } else ""
                },
                maneuver = base.maneuver.ifEmpty { title.ifEmpty { text } },
                sourceKind = SOURCE_PUSH
            )
        }
    }

    // =========================================================================
    // 工具与映射辅助函数
    // =========================================================================

    private fun resolveTransitMode(
        routeObj: Any?,
        routeState: Int,
        segType: Int,
        nextType: Int,
        nextNextType: Int
    ): NavMode {
        if (routeState in 22..31 || segType == 7 || segType == 8 || nextType == 7 || nextType == 8) {
            return NavMode.MIXED
        }
        var hasBus = segType == 1 || nextType == 1 || nextNextType == 1
        var hasSubway = segType == 2 || nextType == 2 || nextNextType == 2
        var hasBikeTaxi = false
        val allSegs = safeField(routeObj, "allSegments") as? List<*>
        if (allSegs != null) {
            for (seg in allSegs) {
                when (safeInt(seg, "type", -1)) {
                    1 -> hasBus = true
                    2 -> hasSubway = true
                    7, 8 -> hasBikeTaxi = true
                }
            }
        }
        return when {
            hasBikeTaxi -> NavMode.MIXED
            segType == 2 -> NavMode.METRO
            segType == 1 -> NavMode.BUS
            hasBus && hasSubway -> NavMode.MIXED
            hasSubway -> NavMode.METRO
            hasBus -> NavMode.BUS
            else -> NavMode.BUS
        }
    }

    private fun isTransitSegType(type: Int): Boolean = type == 1 || type == 2

    private fun buildArrivalCountdown(
        rtDesc: String,
        rtStrEta: String,
        rtStopNum: Int,
        rtEta: Int,
        topTabSub: CharSequence,
        topSubInfo: CharSequence,
        curSeg: Any?
    ): String {
        val parts = ArrayList<String>(3)
        if (rtDesc.isNotEmpty()) parts.add(rtDesc)
        if (rtStopNum > 0 && !rtDesc.contains("站")) parts.add("距您${rtStopNum}站")
        if (rtStrEta.isNotEmpty()) {
            parts.add(rtStrEta)
        } else if (rtEta > 0) {
            parts.add("约${rtEta}分钟")
        }
        if (parts.isNotEmpty()) return parts.joinToString(" · ")
        val tabStr = topTabSub.toString().trim()
        if (tabStr.isNotEmpty()) return tabStr
        val subStr = topSubInfo.toString().trim()
        if (subStr.isNotEmpty()) return subStr
        val dir = safeStr(curSeg, "to")
        return if (dir.isNotEmpty()) "${dir}方向" else ""
    }

    private fun resolveCurrentAndNextStop(
        stations: List<*>?,
        remStops: Int,
        curSeg: Any?
    ): Pair<String, String> {
        if (stations != null && stations.isNotEmpty() && remStops >= 0) {
            val n = stations.size
            val curIdx = (n - 1 - remStops).coerceIn(0, n - 1)
            val curName = safeStr(stations[curIdx], "name")
            val nextName = if (curIdx + 1 < n) safeStr(stations[curIdx + 1], "name") else ""
            return Pair(curName, nextName)
        }
        return Pair(safeStr(curSeg, "on"), safeStr(curSeg, "off"))
    }

    private fun computeTransitProgress(routeObj: Any?, gpsObj: Any?, curSeg: Any?): Int {
        val allSegs = safeField(routeObj, "allSegments") as? List<*> ?: return -1
        if (allSegs.isEmpty()) return -1
        var curIdx = -1
        var total = 0
        for (i in allSegs.indices) {
            val seg = allSegs[i] ?: continue
            val t = safeInt(seg, "type", -1)
            if (t == 3 || t == 4) continue
            if (seg === curSeg) curIdx = total
            total++
        }
        if (curIdx < 0 || total <= 0) return -1
        val segProg = if (curSeg != null) {
            val totalDist = safeInt(curSeg, "distance", 0)
            val remDist = safeInt(gpsObj, "r", -1)
            if (totalDist > 0 && remDist in 0..totalDist) {
                (totalDist - remDist).toFloat() / totalDist.toFloat()
            } else 0.5f
        } else 0f
        return (((curIdx + segProg) / total.toFloat()) * 100f).toInt().coerceIn(0, 99)
    }

    private fun mapLightType(lightType: Int): TrafficLightState = when (lightType) {
        3, 0 -> TrafficLightState.RED
        5, 1 -> TrafficLightState.GREEN
        7, 2 -> TrafficLightState.YELLOW
        else -> TrafficLightState.NONE
    }

    fun segmentTurn(current: String, entrance: String, exit: String, meters: Int): String {
        if (meters !in 1..500 || current.isBlank()) return ""
        fun normalize(action: String) = when (action) {
            "偏左转" -> "向左前方行驶"
            "偏右转" -> "向右前方行驶"
            else -> action
        }
        if (current != normalize(entrance)) return ""
        return when (exit) {
            "直行", "左转", "右转", "掉头", "偏左转", "偏右转" -> "${meters}米后${normalize(exit)}"
            else -> ""
        }
    }

    private fun mapCarDirection(dir: Int): Pair<String, String> = when (dir) {
        1 -> "straight" to "直行"
        2, 32, 33, 34, 35, 36 -> "left" to "左转"
        3, 42, 43, 44, 45, 46 -> "right" to "右转"
        4, 85, 86 -> "uturn" to "掉头"
        5 -> "left" to "靠左行驶"
        6, 10, 11, 12, 38 -> "left" to "向左前方行驶"
        7, 20, 21, 22, 47, 48 -> "right" to "向右前方行驶"
        8 -> "right" to "靠右行驶"
        13, 14 -> "left" to "向左后方转弯"
        15, 25 -> "right" to "向右后方转弯"
        23, 24 -> "left" to "左转掉头"
        30, 31 -> "left" to "偏左行驶"
        40, 41 -> "right" to "偏右行驶"
        in 51..59 -> "roundabout" to "驶入环岛"
        60, 61, 62 -> "arrive" to "到达目的地"
        65 -> "drive" to "进入隧道"
        66 -> "drive" to "通过桥梁"
        81, 82, 83, 84 -> "drive" to "驶入出口"
        87, 88, 89 -> "straight" to "直行"
        else -> "drive" to ""
    }

    private fun mapWalkBikeDirection(dir: Int): Pair<String, String> = when (dir) {
        1, 8, 84 -> "straight" to "直行"
        2, 32, 33, 34, 35, 36 -> "left" to "左转"
        3, 42, 43, 44, 45, 46 -> "right" to "右转"
        4, 86, 89 -> "uturn" to "掉头"
        5, 6, 10, 11, 12, 38 -> "left" to "向左前方"
        7, 20, 21, 22, 47, 48 -> "right" to "向右前方"
        13, 14 -> "left" to "向左后方"
        15, 25 -> "right" to "向右后方"
        in 51..59 -> "roundabout" to "通过环岛"
        60, 61, 62 -> "arrive" to "到达目的地"
        else -> (if (activeMode.get() == NavMode.WALKING) "walk" else "bike") to ""
    }

    private fun formatDistance(meters: Int): String = when {
        meters < 0 -> ""
        meters >= 1000 -> String.format(Locale.US, "%.1f公里", meters / 1000.0)
        else -> "${meters}米"
    }

    private fun formatDurationMinutes(minutes: Int): String = when {
        minutes < 0 -> ""
        minutes < 60 -> "${minutes.coerceAtLeast(1)}分钟"
        else -> {
            val h = minutes / 60
            val m = minutes % 60
            if (m == 0) "${h}小时" else "${h}小时${m}分钟"
        }
    }

    private fun formatEtaFromMinutes(minutes: Int): String {
        if (minutes < 0) return ""
        val target = System.currentTimeMillis() + minutes * 60_000L
        val hhmm = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(target))
        return "预计${hhmm}到达"
    }

    private fun formatLaneText(arrow: String, recommend: String): String {
        val raw = recommend.ifEmpty { arrow }.trim()
        if (raw.isEmpty()) return ""
        return if (raw.length > 16) raw.substring(0, 16) else raw
    }

    private fun updateMaxTripDist(holder: AtomicInteger, currentDistM: Int): Int {
        if (currentDistM <= 0) return holder.get()
        while (true) {
            val prev = holder.get()
            if (currentDistM <= prev) return prev
            if (holder.compareAndSet(prev, currentDistM)) return currentDistM
        }
    }

    @Synchronized private fun clearIfActiveModes(vararg modes: NavMode) {
        // A view's release or a push cancellation may arrive after another engine starts.
        if (engine.get() != null && engineSession == NavigationTelemetryHub.currentSessionId(PKG_TMAP)) return
        val cur = activeMode.get()
        if (cur in modes) {
            activeMode.set(NavMode.UNKNOWN)
            activeRoute.clear()
            lastTransitUpdateMs = 0L
            resetDrivingWalkCache()
            NavigationTelemetryHub.clear(PKG_TMAP)
        }
    }

    private fun resetDrivingWalkCache() {
        totalTripDistanceM.set(-1)
        walkBikeTotalDistM.set(-1)
        lastDirectionCode = -1
        followingTurn = ""
        routeTurn = null
        lastActionText = ""
        lastManeuver = ""
        lastIconKey = ""
        lastNextRoad = ""
        lastStepDist = ""
        lastRemDist = ""
        lastRemTime = ""
        lastEtaText = ""
        lastLaneGuidance = ""
        lastProgressPct = -1
        lastWalkBikeMinutes = -1
        lastWalkBikeRemDistM = -1
    }

    private fun buildNonBlankJoin(vararg parts: String): String {
        val nonBlank = parts.map { it.trim() }.filter { it.isNotEmpty() }
        return nonBlank.joinToString(" ")
    }

    // ── 通用反射与挂钩封装（安全 + log-once） ────────────────────────────────

    private fun observeAfter(onObserve: (thisObj: Any?, args: Array<Any?>) -> Unit): XposedInterface.Hooker {
        return object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val res = chain.proceed()
                try {
                    if (!LiveActivityConfig.isEnabled()) return res
                    onObserve(chain.thisObject, chain.args.toTypedArray())
                } catch (t: Throwable) {
                    logMissOnce("tmap.cb.${t.javaClass.simpleName}", "callback err: ${t.message}")
                }
                return res
            }
        }
    }

    private fun safeCls(cl: ClassLoader, name: String, missId: String?): Class<*>? {
        val c = H.cls(cl, name)
        if (c == null && missId != null) {
            logMissOnce(missId, "class missing: $name")
        }
        return c
    }

    private fun hookMethodByName(
        cls: Class<*>,
        methodName: String,
        id: String,
        hk: XposedInterface.Hooker,
        quiet: Boolean = false
    ): Int {
        var count = 0
        try {
            val methods = cls.declaredMethods
            for (i in methods.indices) {
                val m = methods[i]
                if (m.name != methodName) continue
                if (java.lang.reflect.Modifier.isAbstract(m.modifiers)) continue
                if (H.hook(m, "$id#$i", hk)) count++
            }
        } catch (t: Throwable) {
            if (!quiet) logMissOnce(id, "hookByName err: ${t.message}")
        }
        if (count == 0 && !quiet) logMissOnce(id, "method missing: ${cls.name}.$methodName")
        return count
    }

    private fun hookDeclaredByName(
        cls: Class<*>,
        methodName: String,
        id: String,
        hk: XposedInterface.Hooker,
        quiet: Boolean = false
    ): Int = hookMethodByName(cls, methodName, id, hk, quiet)

    private fun hookMatching(
        cls: Class<*>,
        id: String,
        predicate: (Method) -> Boolean,
        hk: XposedInterface.Hooker
    ): Int {
        var count = 0
        try {
            val methods = cls.declaredMethods
            for (i in methods.indices) {
                val m = methods[i]
                if (java.lang.reflect.Modifier.isAbstract(m.modifiers)) continue
                if (!predicate(m)) continue
                if (H.hook(m, "$id#$i", hk)) count++
            }
        } catch (t: Throwable) {
            logMissOnce(id, "hookMatching err: ${t.message}")
        }
        if (count == 0) logMissOnce(id, "method signature missing on ${cls.name}")
        return count
    }

    private fun safeField(obj: Any?, name: String): Any? = H.field(obj, name)

    private fun safeCall(obj: Any?, name: String): Any? = H.call(obj, name)

    private fun safeStr(obj: Any?, name: String): String {
        val v = H.field(obj, name) ?: return ""
        return v.toString().trim()
    }

    private fun safeCharSeq(obj: Any?, name: String): String {
        val v = H.field(obj, name) ?: return ""
        return v.toString().trim()
    }

    private fun safeInt(obj: Any?, name: String, defaultVal: Int): Int {
        val v = H.field(obj, name) as? Number ?: return defaultVal
        return v.toInt()
    }

    private fun safeBool(obj: Any?, name: String, defaultVal: Boolean): Boolean {
        val v = H.field(obj, name) as? Boolean ?: return defaultVal
        return v
    }

    private fun logMissOnce(key: String, detail: String) {
        if (missOnce.add(key)) {
            H.log(Log.WARN, MainHook.TAG, "telemetry_miss key=$key $detail")
        }
    }
}
