package org.navkit.geoassist

import org.json.JSONObject
import org.navkit.core.ModuleLiveUpdate
import org.navkit.core.NavigationTelemetry
import org.navkit.core.NavMode
import org.navkit.core.TrafficLightState

/** Copy only the selected route's turn data; never keep a native path or location history. */
internal class AmapDriveRoute(private val total: Int, private val legs: List<Leg>) {
    class Leg(val road: String, val length: Int, val action: String)

    // A segment ends at its own action; the target shown by LiveView belongs to the NEXT segment.
    fun enrich(t: NavigationTelemetry): ModuleLiveUpdate.PlannedStep? {
        if (t.mode != NavMode.DRIVING || t.trafficLightState != TrafficLightState.NONE ||
            t.nextRoadName.isBlank() || t.maneuver.isBlank() || total <= 0) return null
        val meters = meters(t.nextStepDistance) ?: return null
        val rounding = if (meters >= 1000) 50 else 0
        // No nearest-junction guesses. A repeated road with two possible exits is ambiguous.
        val i = (0 until legs.lastIndex).singleOrNull { j ->
            legs[j + 1].road == t.nextRoadName && legs[j].action == t.maneuver &&
                meters <= legs[j].length + rounding
        } ?: return null
        val next = legs[i + 1]
        val junction = total - legs.subList(i + 1, legs.size).sumOf { it.length }
        val done = junction - minOf(meters, legs[i].length)
        if (done !in 0 until total) return null
        val following = if (next.length in 1..500 && next.action.isNotEmpty() && i + 1 < legs.lastIndex)
            next.length.toString() + "米后" + next.action else ""
        val step = t.copy(
            followingTurn = t.followingTurn.ifBlank { following },
            remainingDistance = t.remainingDistance.ifBlank { AmapLiveTelemetry.formatMeters(total - done) },
            progressPercent = if (t.progressPercent >= 0) t.progressPercent else done * 100 / total
        )
        // Keep markers stationary even when the displayed remaining kilometres round up or down.
        val points = if (t.followingTurn.isNotBlank() || t.progressPercent >= 0) ModuleLiveUpdate.routePoints(step)
        else listOfNotNull(junction, (junction + next.length).takeIf { following.isNotEmpty() })
            .filter { it > done }.map { (100 * it + total / 2) / total }
            .filter { it in step.progressPercent + 1..99 }.distinct().toIntArray()
        return ModuleLiveUpdate.PlannedStep(step, points)
    }

    companion object {
        private val distance = Regex("""(\d{1,6}(?:\.\d+)?)\s*(米|m|公里|km|千米)""")

        private fun meters(text: String): Int? {
            if (text == "现在") return 0
            val m = distance.matchEntire(text.trim()) ?: return null
            val scale = if (m.groupValues[2] in listOf("米", "m")) 1 else 1000
            return (m.groupValues[1].toDouble() * scale).toInt()
        }

        // On ramps, LiveView alternates the road name and a list of destinations without
        // re-sending the fork icon. A distance increase means a different junction.
        fun sameStep(prev: NavigationTelemetry, target: String, action: String, distance: String): Boolean {
            if (prev.nextRoadName.isBlank()) return true
            val old = meters(prev.nextStepDistance) ?: return false
            val now = meters(distance) ?: return false
            if (now > old) return false
            if (target == prev.nextRoadName) return true
            return prev.maneuver in listOf("靠左行驶", "靠右行驶", "左前方", "右前方") &&
                (action == "去往" || ' ' in prev.nextRoadName)
        }

        // Same acquire/read/release lifetime as DriveNavi's RealNaviEventManager.onCalRoute.
        // Unsupported app versions and malformed route sets simply keep single-turn guidance.
        fun read(cl: ClassLoader, payload: String): AmapDriveRoute? = runCatching {
            if (payload.length !in 1..4096) return null
            val data = JSONObject(payload)
            val routes = data.getJSONArray("routeSet")
            val focus = data.getInt("focusIndex")
            if (routes.length() !in 1..16 || focus !in 0 until routes.length()) return null
            val ids = IntArray(routes.length()) { routes.getInt(it) }
            val manager = cl.loadClass("com.autonavi.jni.eyrie.amap.tbt.NaviManager")
            val result = cl.loadClass("com.autonavi.jni.ae.route.route.CalcRouteResult")
            val api = manager.getMethod("getInstance").invoke(null) ?: return null
            val release = manager.getMethod("releasePathResult", Long::class.javaPrimitiveType)
            val bind = result.getMethod("setPtr", Long::class.javaPrimitiveType)
            val paths = result.getConstructor().newInstance()
            val handle = manager.getMethod("createPathResult", IntArray::class.java).invoke(api, ids) as Long
            if (handle == 0L) return null
            try {
                bind.invoke(paths, handle)
                if (paths.int("getPathCount") != ids.size) return null
                val route = paths.at("getRoute", focus) ?: return null
                val total = route.int("getRouteLength")
                val n = route.int("getSegmentCount")
                if (total !in 1..2_000_000 || n !in 2..256) return null
                val legs = List(n) { i ->
                    val seg = route.at("getSegment", i) ?: return null
                    val length = seg.int("getSegLength")
                    if (length !in 0..total) return null
                    val action = if (seg.int("getAssistAction") != 0) "" else when (seg.int("getMainAction")) {
                        1 -> "左转"
                        2 -> "右转"
                        3 -> "左前方"
                        4 -> "右前方"
                        7 -> "掉头"
                        8 -> "直行"
                        9 -> "靠左行驶"
                        else -> ""
                    }
                    val road = (0 until minOf(4, seg.int("getLinkCount"))).firstNotNullOfOrNull { j ->
                        val link = seg.at("getLink", j) ?: return@firstNotNullOfOrNull null
                        (link.javaClass.getMethod("getLinkRoadName").invoke(link) as? String)
                            ?.trim()?.takeIf { it.length in 2..64 }
                    }.orEmpty()
                    Leg(road, length, action)
                }
                if (legs.sumOf { it.length } == total) AmapDriveRoute(total, legs) else null
            } finally {
                release.invoke(api, handle)
            }
        }.getOrNull()

        private fun Any.int(method: String) = javaClass.getMethod(method).invoke(this) as Int
        private fun Any.at(method: String, i: Int) =
            javaClass.getMethod(method, Int::class.javaPrimitiveType).invoke(this, i)
    }
}
