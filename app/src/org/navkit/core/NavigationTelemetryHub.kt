package org.navkit.core

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

/**
 * Navigation transport mode for Live Activity cards and telemetry fusion.
 *
 * <p>Zero vendor imports: shared across module and all slim variants.
 */
enum class NavMode(@JvmField val label: String) {
    DRIVING("驾车"),
    WALKING("步行"),
    CYCLING("骑行"),
    EBIKE("电动车"),
    BUS("公交"),
    METRO("地铁"),
    MIXED("换乘出行"),
    CRUISE("路况巡航"),
    TAXI("打车"),
    SHARE("位置共享"),
    UNKNOWN("导航")
}

/** One observed leg of a journey. The label may contain a line name or walking distance. */
data class NavigationLeg @JvmOverloads constructor(
    @JvmField val mode: NavMode,
    @JvmField val label: String = ""
)

/** Both values use elapsedRealtimeNanos, shared by processes since boot. A refresh changes neither. */
internal data class NavigationSession(val id: Long, val activatedAt: Long)

/**
 * Stage of a bus, metro, or mixed multi-modal trip.
 */
enum class TransitStage {
    NONE,
    WALK_TO_STATION,
    WAITING_ARRIVAL,
    RIDING_TRANSIT,
    TRANSFER,
    WALK_TO_DESTINATION,
    ARRIVED
}

/**
 * Active traffic-light phase observed from navigation or cruise telemetry.
 */
enum class TrafficLightState {
    NONE,
    RED,
    GREEN,
    YELLOW
}

/**
 * Normalized, vendor-neutral navigation telemetry snapshot.
 */
data class NavigationTelemetry @JvmOverloads constructor(
    @JvmField val mode: NavMode = NavMode.UNKNOWN,
    @JvmField val stage: TransitStage = TransitStage.NONE,
    @JvmField val maneuver: String = "",
    @JvmField val modeIconKey: String = "nav",
    @JvmField val nextStepDistance: String = "",
    @JvmField val nextRoadName: String = "",
    @JvmField val remainingDistance: String = "",
    @JvmField val remainingTime: String = "",
    @JvmField val etaText: String = "",
    @JvmField val trafficLightState: TrafficLightState = TrafficLightState.NONE,
    @JvmField val trafficLightSeconds: Int = -1,
    @JvmField val laneGuidance: String = "",
    @JvmField val lineName: String = "",
    @JvmField val currentStop: String = "",
    @JvmField val nextStop: String = "",
    @JvmField val targetStop: String = "",
    @JvmField val remainingStops: Int = -1,
    @JvmField val arrivalCountdownText: String = "",
    @JvmField val alightingReminder: Boolean = false,
    @JvmField val transferGuidance: String = "",
    @JvmField val progressPercent: Int = -1,
    @JvmField val indeterminate: Boolean = false,
    @JvmField val sourceKind: String = "vendor_sdk",
    @JvmField val timestampMs: Long = 0L,
    @JvmField val signalDirection: String = "",
    @JvmField val followingTurn: String = "",
    @JvmField val legs: List<NavigationLeg> = emptyList(),
    @JvmField val currentLeg: Int = -1,
    @JvmField val sessionId: Long = 0L
) {
    fun hasActionableContent(): Boolean {
        return maneuver.isNotEmpty() ||
            nextStepDistance.isNotEmpty() ||
            nextRoadName.isNotEmpty() ||
            remainingDistance.isNotEmpty() ||
            remainingTime.isNotEmpty() ||
            etaText.isNotEmpty() ||
            trafficLightState != TrafficLightState.NONE ||
            trafficLightSeconds >= 0 ||
            laneGuidance.isNotEmpty() ||
            lineName.isNotEmpty() ||
            nextStop.isNotEmpty() ||
            targetStop.isNotEmpty() ||
            remainingStops >= 0 ||
            arrivalCountdownText.isNotEmpty() ||
            alightingReminder ||
            transferGuidance.isNotEmpty() ||
            stage != TransitStage.NONE || currentLeg in legs.indices
    }

    /** True when concrete guidance (turn, step, road, or transit stage) is present, not bare ETA/summary. */
    fun hasRichGuidance(): Boolean {
        return maneuver.isNotEmpty() ||
            nextStepDistance.isNotEmpty() ||
            nextRoadName.isNotEmpty() ||
            stage != TransitStage.NONE ||
            lineName.isNotEmpty() ||
            nextStop.isNotEmpty() ||
            targetStop.isNotEmpty() ||
            remainingStops >= 0 ||
            arrivalCountdownText.isNotEmpty() ||
            alightingReminder ||
            transferGuidance.isNotEmpty() ||
            currentLeg in legs.indices
    }
}

/**
 * Thread-safe, vendor-neutral hub aggregating real-time navigation telemetry emitted by
 * vendor hooks (M2) so [NavigationNotificationParser] and [LiveActivityHook] can enrich
 * or replace static foreground notifications with stage-specific Live Activity cards.
 *
 * <p>Zero vendor imports and zero embedded-only UI dependencies.
 */
class NavigationTelemetryHub private constructor() {

    fun interface TelemetryListener {
        fun onTelemetryUpdated(
            pkg: String,
            telemetry: NavigationTelemetry,
            materialStageChange: Boolean
        )
    }

    companion object {
        const val DEFAULT_TTL_MS = 15_000L
        const val STAGE_GUARD_STALE_MS = 30_000L
        const val STATIONARY_HOLD_MS = 120_000L

        private val store = ConcurrentHashMap<String, NavigationTelemetry>()
        private val storeLock = Any()
        private val sessions = HashMap<String, NavigationSession>()
        private var lastActivation = 0L

        private fun newSession(): NavigationSession {
            val event = maxOf(SystemClock.elapsedRealtimeNanos(), lastActivation + 1L)
            lastActivation = event
            return NavigationSession(event, event)
        }

        internal fun session(pkg: String): NavigationSession = synchronized(storeLock) {
            sessions.getOrPut(pkg) { newSession() }
        }

        @JvmStatic
        fun currentSessionId(pkg: String): Long = synchronized(storeLock) { sessions[pkg]?.id ?: 0L }

        internal fun isCurrent(pkg: String, frame: NavigationTelemetry): Boolean = store[pkg] === frame

        /** Call only on a new navigation, never on a location fix or leg transition. */
        @JvmStatic
        fun markStarted(pkg: String): Long {
            if (pkg.isBlank()) return 0L
            val previous: NavigationSession?
            val next: NavigationSession
            synchronized(storeLock) {
                next = newSession()
                previous = sessions.put(pkg, next)
                store.remove(pkg)
            }
            if (previous != null) ModuleLiveUpdate.end(pkg, previous.id)
            return next.id
        }

        /** An explicit resume must reach the sender even if the first guidance frame is unchanged. */
        @JvmStatic
        fun markResumed(pkg: String): Long {
            if (pkg.isBlank()) return 0L
            val resumed: NavigationSession
            val latest: NavigationTelemetry?
            synchronized(storeLock) {
                val event = newSession()
                resumed = sessions[pkg]?.copy(activatedAt = event.activatedAt) ?: event
                sessions[pkg] = resumed
                latest = latestFresh(pkg)
            }
            if (ModuleLiveUpdate.isActive(pkg)) {
                // Keep the original deadline for a cached ETA or signal. Resume is not a fresh GPS fix.
                ModuleLiveUpdate.resume(pkg, resumed)
            } else if (latest != null) {
                runCatching { listener?.onTelemetryUpdated(pkg, latest, true) }
            }
            return resumed.id
        }

        @Volatile
        private var listener: TelemetryListener? = null

        @JvmStatic
        fun setListener(l: TelemetryListener?) {
            listener = l
        }

        @JvmStatic
        @JvmOverloads
        fun publish(
            pkg: String,
            telemetry: NavigationTelemetry,
            nowMs: Long = SystemClock.uptimeMillis(),
            forceReset: Boolean = false
        ): NavigationTelemetry = mergePartial(pkg, nowMs, forceReset) { telemetry }

        @JvmStatic
        @JvmOverloads
        fun mergePartial(
            pkg: String,
            nowMs: Long = SystemClock.uptimeMillis(),
            forceReset: Boolean = false,
            updater: (NavigationTelemetry?) -> NavigationTelemetry
        ): NavigationTelemetry {
            if (pkg.isEmpty()) return updater(null)
            val ts = if (nowMs > 0L) nowMs else SystemClock.uptimeMillis()
            var merged: NavigationTelemetry
            var materialStageChange = false
            var meaningfulChange = false

            synchronized(storeLock) {
                val prev = store[pkg]
                if (prev != null && ts < prev.timestampMs) return prev
                val rawNext = updater(prev)
                if (rawNext === prev) return rawNext
                if (rawNext.sessionId != 0L && rawNext.sessionId != sessions[pkg]?.id) {
                    return prev ?: rawNext
                }
                val guardedStage = sanitizeStageTransition(prev, rawNext, ts, forceReset)
                if (prev != null && guardedStage != rawNext.stage) return prev
                val legs = rawNext.legs.toList()
                merged = rawNext.copy(
                    stage = guardedStage,
                    progressPercent = if (rawNext.progressPercent in 0..100) rawNext.progressPercent else -1,
                    timestampMs = ts,
                    legs = legs,
                    currentLeg = rawNext.currentLeg.takeIf { it in legs.indices } ?: -1,
                    sessionId = session(pkg).id
                )
                store[pkg] = merged
                materialStageChange = isMaterialStageChange(prev, merged)
                meaningfulChange = isMeaningfulChange(prev, merged)
            }

            if (meaningfulChange) {
                try {
                    listener?.onTelemetryUpdated(pkg, merged, materialStageChange)
                } catch (_: Throwable) {
                }
            }
            return merged
        }

        @JvmStatic
        @JvmOverloads
        fun updateDriving(
            pkg: String,
            maneuver: String = "",
            modeIconKey: String = "drive",
            nextStepDistance: String = "",
            nextRoadName: String = "",
            remainingDistance: String = "",
            remainingTime: String = "",
            etaText: String = "",
            laneGuidance: String = "",
            progressPercent: Int = -1,
            nowMs: Long = SystemClock.uptimeMillis(),
            followingTurn: String = "",
            retainProgress: Boolean = true
        ): NavigationTelemetry {
            return mergePartial(pkg, nowMs) { prev ->
                val keepPrevDrive = prev != null &&
                    (prev.mode == NavMode.DRIVING || prev.mode == NavMode.CRUISE) &&
                    (nowMs - prev.timestampMs) in 0L..STATIONARY_HOLD_MS
                val keepPrevLight = keepPrevDrive && (nowMs - prev.timestampMs) in 0L..DEFAULT_TTL_MS
                NavigationTelemetry(
                    mode = NavMode.DRIVING,
                    stage = TransitStage.NONE,
                    maneuver = maneuver.ifEmpty { if (keepPrevDrive) prev!!.maneuver else "" },
                    modeIconKey = if (modeIconKey.isNotEmpty() && modeIconKey != "nav") {
                        modeIconKey
                    } else if (keepPrevDrive && prev!!.modeIconKey != "nav") {
                        prev.modeIconKey
                    } else {
                        "drive"
                    },
                    nextStepDistance = nextStepDistance.ifEmpty { if (keepPrevDrive) prev!!.nextStepDistance else "" },
                    nextRoadName = nextRoadName.ifEmpty { if (keepPrevDrive) prev!!.nextRoadName else "" },
                    remainingDistance = remainingDistance.ifEmpty { if (keepPrevDrive) prev!!.remainingDistance else "" },
                    remainingTime = remainingTime.ifEmpty { if (keepPrevDrive) prev!!.remainingTime else "" },
                    etaText = etaText.ifEmpty { if (keepPrevDrive) prev!!.etaText else "" },
                    trafficLightState = if (keepPrevLight) prev!!.trafficLightState else TrafficLightState.NONE,
                    trafficLightSeconds = if (keepPrevLight) prev!!.trafficLightSeconds else -1,
                    signalDirection = if (keepPrevLight) prev!!.signalDirection else "",
                    followingTurn = followingTurn,
                    laneGuidance = laneGuidance.ifEmpty { if (keepPrevDrive) prev!!.laneGuidance else "" },
                    progressPercent = if (progressPercent in 0..100) progressPercent else if (keepPrevDrive && retainProgress) prev!!.progressPercent else -1,
                    indeterminate = false,
                    sourceKind = "vendor_sdk"
                )
            }
        }

        @JvmStatic
        @JvmOverloads
        fun updateTrafficLight(
            pkg: String,
            state: TrafficLightState,
            seconds: Int = -1,
            roadName: String = "",
            distance: String = "",
            nowMs: Long = SystemClock.uptimeMillis(),
            signalDirection: String = ""
        ): NavigationTelemetry {
            return mergePartial(pkg, nowMs) { prev ->
                val activePrev = prev != null && (nowMs - prev.timestampMs) in 0L..DEFAULT_TTL_MS
                val baseMode = if (activePrev && prev!!.mode != NavMode.UNKNOWN) prev.mode else NavMode.CRUISE
                val lightIcon = when (state) {
                    TrafficLightState.RED -> "light_red"
                    TrafficLightState.GREEN -> "light_green"
                    TrafficLightState.YELLOW -> "light_yellow"
                    TrafficLightState.NONE -> if (activePrev) prev!!.modeIconKey else "cruise"
                }
                val resolvedIcon = if (activePrev && prev!!.maneuver.isNotEmpty() &&
                    prev.modeIconKey in setOf("left", "right", "uturn", "roundabout", "straight")
                ) {
                    prev.modeIconKey
                } else {
                    lightIcon
                }
                NavigationTelemetry(
                    mode = baseMode,
                    stage = if (activePrev) prev!!.stage else TransitStage.NONE,
                    maneuver = if (activePrev) prev!!.maneuver else "",
                    modeIconKey = resolvedIcon,
                    nextStepDistance = if (distance.isNotEmpty()) distance else if (activePrev) prev!!.nextStepDistance else "",
                    nextRoadName = if (roadName.isNotEmpty()) roadName else if (activePrev) prev!!.nextRoadName else "",
                    remainingDistance = if (activePrev) prev!!.remainingDistance else "",
                    remainingTime = if (activePrev) prev!!.remainingTime else "",
                    etaText = if (activePrev) prev!!.etaText else "",
                    trafficLightState = state,
                    trafficLightSeconds = seconds,
                    signalDirection = if (state == TrafficLightState.NONE) "" else signalDirection,
                    followingTurn = if (activePrev) prev!!.followingTurn else "",
                    legs = if (activePrev) prev!!.legs else emptyList(),
                    currentLeg = if (activePrev) prev!!.currentLeg else -1,
                    laneGuidance = if (activePrev) prev!!.laneGuidance else "",
                    progressPercent = if (activePrev) prev!!.progressPercent else -1,
                    indeterminate = if (activePrev) prev!!.indeterminate else false,
                    sourceKind = "vendor_sdk"
                )
            }
        }

        @JvmStatic
        @JvmOverloads
        fun updateWalkBike(
            pkg: String,
            mode: NavMode,
            maneuver: String = "",
            modeIconKey: String = "",
            nextStepDistance: String = "",
            nextRoadName: String = "",
            remainingDistance: String = "",
            remainingTime: String = "",
            etaText: String = "",
            progressPercent: Int = -1,
            nowMs: Long = SystemClock.uptimeMillis()
        ): NavigationTelemetry {
            val safeMode = if (mode == NavMode.CYCLING || mode == NavMode.EBIKE) mode else NavMode.WALKING
            val defaultIcon = if (safeMode == NavMode.WALKING) "walk" else "bike"
            return mergePartial(pkg, nowMs) { prev ->
                val keepPrev = prev != null && prev.mode == safeMode &&
                    (nowMs - prev.timestampMs) in 0L..STATIONARY_HOLD_MS
                NavigationTelemetry(
                    mode = safeMode,
                    stage = TransitStage.NONE,
                    maneuver = maneuver.ifEmpty { if (keepPrev) prev!!.maneuver else "" },
                    modeIconKey = if (modeIconKey.isNotEmpty() && modeIconKey != "nav") {
                        modeIconKey
                    } else if (keepPrev && prev!!.modeIconKey != "nav") {
                        prev.modeIconKey
                    } else {
                        defaultIcon
                    },
                    nextStepDistance = nextStepDistance.ifEmpty { if (keepPrev) prev!!.nextStepDistance else "" },
                    nextRoadName = nextRoadName.ifEmpty { if (keepPrev) prev!!.nextRoadName else "" },
                    remainingDistance = remainingDistance.ifEmpty { if (keepPrev) prev!!.remainingDistance else "" },
                    remainingTime = remainingTime.ifEmpty { if (keepPrev) prev!!.remainingTime else "" },
                    etaText = etaText.ifEmpty { if (keepPrev) prev!!.etaText else "" },
                    progressPercent = if (progressPercent in 0..100) progressPercent else if (keepPrev) prev!!.progressPercent else -1,
                    indeterminate = false,
                    sourceKind = "vendor_sdk"
                )
            }
        }

        @JvmStatic
        @JvmOverloads
        fun updateTransit(
            pkg: String,
            mode: NavMode,
            stage: TransitStage,
            lineName: String = "",
            currentStop: String = "",
            nextStop: String = "",
            targetStop: String = "",
            remainingStops: Int = -1,
            arrivalCountdownText: String = "",
            alightingReminder: Boolean = false,
            transferGuidance: String = "",
            nextStepDistance: String = "",
            remainingDistance: String = "",
            remainingTime: String = "",
            etaText: String = "",
            progressPercent: Int = -1,
            forceReset: Boolean = false,
            nowMs: Long = SystemClock.uptimeMillis(),
            legs: List<NavigationLeg> = emptyList(),
            currentLeg: Int = -1
        ): NavigationTelemetry {
            val safeMode = when (mode) {
                NavMode.BUS, NavMode.METRO, NavMode.MIXED -> mode
                else -> NavMode.MIXED
            }
            return mergePartial(pkg, nowMs, forceReset) { prev ->
                val previousTrip = prev?.takeIf { !forceReset && isTransitMode(it.mode) &&
                    (nowMs - it.timestampMs) in 0L..STAGE_GUARD_STALE_MS }
                val route = legs.ifEmpty { previousTrip?.legs.orEmpty() }
                val samePlan = previousTrip != null && previousTrip.legs == route
                val index = when {
                    currentLeg in route.indices -> currentLeg
                    currentLeg == -1 && lineName.isNotBlank() &&
                        (stage == TransitStage.RIDING_TRANSIT || stage == TransitStage.WAITING_ARRIVAL) &&
                        route.count { it.label == lineName } == 1 -> route.indexOfFirst { it.label == lineName }
                    currentLeg == -1 && samePlan && previousTrip != null &&
                        (lineName.isBlank() || previousTrip.lineName == lineName) &&
                        (previousTrip.stage == stage || previousTrip.stage == TransitStage.TRANSFER &&
                            stage == TransitStage.WAITING_ARRIVAL && lineName == previousTrip.lineName) -> previousTrip.currentLeg
                    else -> -1
                }
                if (samePlan && previousTrip != null && index >= 0 && index < previousTrip.currentLeg)
                    return@mergePartial previousTrip
                val sameTransit = samePlan && previousTrip != null && index == previousTrip.currentLeg &&
                    !(previousTrip.stage == TransitStage.TRANSFER && stage != TransitStage.TRANSFER) &&
                    !(lineName.isNotBlank() && previousTrip.lineName.isNotBlank() && lineName != previousTrip.lineName)
                val effStage = if (stage != TransitStage.NONE) stage else if (sameTransit) prev!!.stage else TransitStage.NONE
                val legMode = route.getOrNull(index)?.mode
                val icon = when (effStage) {
                    TransitStage.WALK_TO_STATION, TransitStage.WALK_TO_DESTINATION ->
                        NavigationPresentation.connectorIcon(legMode)
                    TransitStage.WAITING_ARRIVAL -> "wait"
                    TransitStage.TRANSFER -> "transfer"
                    TransitStage.ARRIVED -> "arrive"
                    TransitStage.RIDING_TRANSIT, TransitStage.NONE -> when (legMode ?: safeMode) {
                        NavMode.METRO -> "metro"
                        NavMode.BUS -> "bus"
                        else -> "bus"
                    }
                }
                NavigationTelemetry(
                    mode = if (route.size > 1) NavMode.MIXED else safeMode,
                    legs = route,
                    currentLeg = index,
                    stage = effStage,
                    maneuver = when (effStage) {
                        TransitStage.TRANSFER -> "换乘"
                        TransitStage.ARRIVED -> "到达"
                        TransitStage.RIDING_TRANSIT -> if (alightingReminder) "下车提醒" else ""
                        else -> ""
                    },
                    modeIconKey = icon,
                    nextStepDistance = nextStepDistance.ifEmpty { if (sameTransit) prev!!.nextStepDistance else "" },
                    remainingDistance = remainingDistance.ifEmpty { if (sameTransit) prev!!.remainingDistance else "" },
                    remainingTime = remainingTime.ifEmpty { if (sameTransit) prev!!.remainingTime else "" },
                    etaText = etaText.ifEmpty { if (sameTransit) prev!!.etaText else "" },
                    lineName = lineName.ifEmpty { if (sameTransit) prev!!.lineName else "" },
                    currentStop = currentStop.ifEmpty { if (sameTransit) prev!!.currentStop else "" },
                    nextStop = nextStop.ifEmpty { if (sameTransit) prev!!.nextStop else "" },
                    targetStop = targetStop.ifEmpty { if (sameTransit) prev!!.targetStop else "" },
                    remainingStops = if (remainingStops >= 0) remainingStops else if (sameTransit && effStage == prev!!.stage) prev.remainingStops else -1,
                    arrivalCountdownText = arrivalCountdownText.ifEmpty {
                        if (sameTransit && effStage == prev!!.stage) prev.arrivalCountdownText else ""
                    },
                    alightingReminder = alightingReminder || (effStage == TransitStage.RIDING_TRANSIT && remainingStops in 0..1),
                    transferGuidance = transferGuidance.ifEmpty {
                        if (sameTransit && (effStage == TransitStage.TRANSFER || effStage == TransitStage.WAITING_ARRIVAL)) prev!!.transferGuidance else ""
                    },
                    progressPercent = if (progressPercent in 0..100) progressPercent else if (sameTransit) prev!!.progressPercent else -1,
                    indeterminate = false,
                    sourceKind = "vendor_sdk"
                )
            }
        }

        @JvmStatic
        @JvmOverloads
        fun latestFresh(
            pkg: String?,
            nowMs: Long = SystemClock.uptimeMillis(),
            maxAgeMs: Long = DEFAULT_TTL_MS
        ): NavigationTelemetry? {
            if (pkg.isNullOrEmpty()) return null
            val entry = store[pkg] ?: return null
            if (maxAgeMs <= 0L) return null
            val age = nowMs - entry.timestampMs
            return if (age in 0L..maxAgeMs) entry else null
        }

        /**
         * Stationary hold lookup: preserves concrete maneuver/step/road/transit stage across
         * stationary GPS gaps up to [STATIONARY_HOLD_MS] (120s), while stripping expired
         * traffic-light countdowns older than [DEFAULT_TTL_MS] so signals never linger.
         */
        @JvmStatic
        @JvmOverloads
        fun latestStationary(
            pkg: String?,
            nowMs: Long = SystemClock.uptimeMillis(),
            maxAgeMs: Long = STATIONARY_HOLD_MS
        ): NavigationTelemetry? {
            val entry = latestFresh(pkg, nowMs, maxAgeMs) ?: return null
            val age = nowMs - entry.timestampMs
            if (age > DEFAULT_TTL_MS &&
                (entry.trafficLightState != TrafficLightState.NONE || entry.trafficLightSeconds >= 0)
            ) {
                val safeIcon = if (entry.modeIconKey.startsWith("light_")) {
                    if (entry.mode == NavMode.CRUISE) "cruise" else "drive"
                } else {
                    entry.modeIconKey
                }
                return entry.copy(
                    trafficLightState = TrafficLightState.NONE,
                    trafficLightSeconds = -1,
                    signalDirection = "",
                    modeIconKey = safeIcon
                )
            }
            return entry
        }

        @JvmStatic
        fun clear(pkg: String?) {
            if (!pkg.isNullOrEmpty()) clear(pkg, currentSessionId(pkg))
        }

        @JvmStatic
        fun clear(pkg: String?, sessionId: Long) {
            if (pkg.isNullOrEmpty() || sessionId <= 0L) return
            val ended = synchronized(storeLock) {
                val current = sessions[pkg] ?: return
                if (current.id != sessionId) return
                sessions.remove(pkg)
                store.remove(pkg)
                current
            }
            ModuleLiveUpdate.end(pkg, ended.id)
        }

        @JvmStatic
        fun resetForTest() {
            synchronized(storeLock) {
                store.clear()
                sessions.clear()
            }
            listener = null
        }

        private fun isTransitMode(mode: NavMode): Boolean {
            return mode == NavMode.BUS || mode == NavMode.METRO || mode == NavMode.MIXED
        }

        private fun sanitizeStageTransition(
            prev: NavigationTelemetry?,
            next: NavigationTelemetry,
            nowMs: Long,
            forceReset: Boolean
        ): TransitStage {
            if (prev == null || forceReset) return next.stage
            if ("recalculate".equals(next.sourceKind, ignoreCase = true)) return next.stage

            val elapsed = nowMs - prev.timestampMs
            if (elapsed < 0L || elapsed > STAGE_GUARD_STALE_MS) return next.stage

            if (!isTransitMode(prev.mode) || !isTransitMode(next.mode)) {
                return next.stage
            }
            if (next.legs.isNotEmpty() && (next.legs != prev.legs ||
                    next.currentLeg in next.legs.indices && next.currentLeg > prev.currentLeg)) return next.stage

            if (next.stage == TransitStage.NONE && prev.stage != TransitStage.NONE) {
                return prev.stage
            }

            if (prev.stage == TransitStage.NONE) return next.stage

            val allowed = when (prev.stage) {
                TransitStage.NONE -> true
                TransitStage.WALK_TO_STATION -> true
                TransitStage.WAITING_ARRIVAL -> next.stage != TransitStage.WALK_TO_STATION
                TransitStage.RIDING_TRANSIT -> next.stage in setOf(
                    TransitStage.RIDING_TRANSIT,
                    TransitStage.TRANSFER,
                    TransitStage.WALK_TO_DESTINATION,
                    TransitStage.ARRIVED
                )
                TransitStage.TRANSFER -> next.stage in setOf(
                    TransitStage.TRANSFER,
                    TransitStage.WAITING_ARRIVAL,
                    TransitStage.RIDING_TRANSIT,
                    TransitStage.WALK_TO_DESTINATION,
                    TransitStage.ARRIVED
                )
                TransitStage.WALK_TO_DESTINATION -> next.stage in setOf(
                    TransitStage.WALK_TO_DESTINATION,
                    TransitStage.ARRIVED
                )
                TransitStage.ARRIVED -> next.stage == TransitStage.ARRIVED
            }
            return if (allowed) next.stage else prev.stage
        }

        private fun isMaterialStageChange(
            prev: NavigationTelemetry?,
            curr: NavigationTelemetry
        ): Boolean {
            if (prev == null) return true
            if (prev.mode != curr.mode) return true
            if (prev.currentLeg != curr.currentLeg || prev.legs != curr.legs) return true
            if (prev.stage != curr.stage) return true
            if (prev.modeIconKey != curr.modeIconKey) return true
            if (!prev.alightingReminder && curr.alightingReminder) return true
            if (prev.nextRoadName.isEmpty() && curr.nextRoadName.isNotEmpty()) return true
            if (prev.nextStepDistance.isEmpty() && curr.nextStepDistance.isNotEmpty()) return true
            if (prev.lineName.isEmpty() && curr.lineName.isNotEmpty()) return true
            return false
        }

        private fun isMeaningfulChange(
            prev: NavigationTelemetry?,
            curr: NavigationTelemetry
        ): Boolean {
            if (prev == null) return true
            return prev.copy(timestampMs = 0L) != curr.copy(timestampMs = 0L)
        }
    }
}
