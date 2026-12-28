package org.navkit.geoassist

import android.os.Build
import android.os.SystemClock
import android.util.Log
import io.github.libxposed.api.XposedInterface
import org.json.JSONArray
import org.json.JSONObject
import org.navkit.core.HostPrefs
import org.navkit.core.LiveActivityConfig
import org.navkit.core.TurnGlyph
import org.navkit.core.ModuleLiveUpdate
import org.navkit.core.NavMode
import org.navkit.core.NavigationTelemetry
import org.navkit.core.NavigationTelemetryHub
import org.navkit.core.TrafficLightState
import org.navkit.core.TransitStage
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.regex.Pattern

/**
 * Amap live navigation telemetry capture (CN 17.06.0.2020 & Play 17.06.0.2022).
 *
 * <p>Captures driving turn-by-turn, traffic-light countdowns, lane guidance, walking/cycling
 * guidance, and bus/metro/mixed route stages into [NavigationTelemetryHub]. On non-OPPO
 * devices, safely virtualizes Amap's OPPO-gated DriveLiveView / TrafficLight / Bus AOD
 * device checks (short-circuiting OPPO-only IPC when its system client is absent) so
 * Xiaomi HyperOS Super Island and Android 16 Live Updates receive full live guidance.
 */
object AmapLiveTelemetry {

    private const val PKG = MainHook.PKG_AMAP
    private const val TAG = "NKLive"

    private const val BIZ_FOOT = 101
    private const val BIZ_RIDE = 102
    private const val BIZ_BUS = 103
    private const val BIZ_DRIVE_LIVE_VIEW = 111
    private const val BIZ_TRAFFIC_LIGHT = 112
    private const val BIZ_TAXI = 201
    private const val BIZ_TAXI_T2 = 202
    private const val BIZ_OPPO_TEMPLATE = 1000
    private const val BIZ_VIVO_TEMPLATE = 10000
    private const val BIZ_HONOR_TEMPLATE = 10100
    private const val BIZ_UA_TEMPLATE = 20001

    private val loggedMisses: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val lastSampleLogAt = AtomicLong(0L)
    private val loggedIconSample = AtomicBoolean(false)
    private val loggedLaneSample = AtomicBoolean(false)

    private val NEXT_STEP_DIST_REGEX = Pattern.compile(
        "(?:前方|距离|距)?\\s*(\\d+(?:\\.\\d+)?\\s*(?:公里|km|米|m))",
        Pattern.CASE_INSENSITIVE
    )
    private val REMAINING_DIST_REGEX = Pattern.compile(
        "(?:剩余|全程剩余|还剩)\\s*(\\d+(?:\\.\\d+)?\\s*(?:公里|km|米|m))",
        Pattern.CASE_INSENSITIVE
    )
    private val REMAINING_TIME_REGEX = Pattern.compile(
        "(?:约|剩余|还需)?\\s*(\\d+(?:\\.\\d+)?\\s*(?:小时|分钟|min|分))",
        Pattern.CASE_INSENSITIVE
    )
    private val ETA_REGEX = Pattern.compile("(?:预计)?\\s*(\\d{1,2}:\\d{2})\\s*到达")
    private val ROAD_REGEX = Pattern.compile(
        "(?:进入|沿|驶入|转入|去往)\\s*([\\u4e00-\\u9fa5A-Za-z0-9·_-]{2,18})"
    )
    private val LIGHT_REGEX = Pattern.compile("(红灯|绿灯|黄灯)\\s*(?:倒计时)?\\s*(\\d{1,3})\\s*秒")
    private val LANE_REGEX = Pattern.compile(
        "(?:推荐|建议|请走)?\\s*([最左右直行掉头转前侧并主辅公交潮汐可变专用、/+]+车道(?:\\([^)]+\\))?)"
    )
    private val LINE_REGEX = Pattern.compile(
        "(地铁\\s*\\d+号线|\\d+号线|\\d+路(?:快车|区间|夜)?|[A-Za-z]?\\d+路|BRT\\d*号线|轻轨\\d*号线)"
    )
    private val REMAINING_STOPS_REGEX = Pattern.compile(
        "(?:剩余|还有|距下车站(?:还有)?|剩)\\s*(\\d{1,2})\\s*站"
    )
    private val NEXT_STOP_REGEX = Pattern.compile(
        "(?:下一站|下站)[:：·\\s]*([\\u4e00-\\u9fa5A-Za-z0-9()（）]{2,18}?)(?=[\\s·,，。]|$|(?:后下车|剩余|还有))"
    )
    private val TARGET_STOP_REGEX = Pattern.compile(
        "(?:步行至|步行到|步行前往|骑行至|骑行前往|前往|在|下车站[:：]?|即将到达)\\s*([\\u4e00-\\u9fa5A-Za-z0-9()（）]{2,18}?站)(?=[\\s·,，。]|$|上车|下车|换乘)"
    )
    private val ARRIVAL_REGEX = Pattern.compile(
        "(即将到站|即将进站|车已到站|距本站\\s*\\d+\\s*站|预计\\s*\\d+\\s*分钟到站|\\d+\\s*站\\s*[·\\s]*\\d+\\s*分钟)"
    )

    @JvmStatic
    fun install(cl: ClassLoader) {
        try {
            val mod = H.module
            if (mod != null) {
                val isEmbedded = org.navkit.core.EmbeddedSettingsPolicy.integrated(
                    mod.frameworkName, org.navkit.core.HostPrefs.hostContext()
                ) || org.navkit.core.HostPrefs.embedded()
                LiveActivityConfig.attachHost(mod, PKG, isEmbedded)
            }
        } catch (_: Throwable) {
        }
        if (!LiveActivityConfig.isEnabled() || LiveActivityConfig.platformMode() == LiveActivityConfig.PLATFORM_OFF) {
            H.log(Log.INFO, TAG, "event=hook_skipped key=live_activity reason=switch_off")
            return
        }
        var total = 0
        total += hookWearableBridges(cl)
        total += hookDriveAndTrafficLight(cl)
        total += hookWalkAndRide(cl)
        total += hookNotifyAndTransit(cl)
        H.log(Log.INFO, TAG, "event=amap_live_telemetry_install hooks=$total")
    }

    // ── Hook Installation ─────────────────────────────────────────────────────────

    private fun hookWearableBridges(cl: ClassLoader): Int {
        var ok = 0
        // 1. NativesModuleWearable (AJX -> Java entry before OEM isSupport gating)
        resolveClass(cl, "com.amap.bundle.wearable.ajx.NativesModuleWearable")?.let { c ->
            // Unlock DriveLiveView AJX telemetry stream on non-OPPO/OnePlus/Realme ROMs
            // (real OPPO devices keep native behavior untouched).
            ok += hookInterceptSafe(c, "areActivitiesEnabled", "amap_lt_wear_enabled") { chain ->
                if (LiveActivityConfig.isEnabled() && !isOppoFamilyBrand()) {
                    true
                } else {
                    chain.proceed()
                }
            }
            ok += hookAllSafe(c, "sendLockScreenMessage", "amap_lt_wear_lock") { args ->
                val bizType = (args.getOrNull(0) as? Number)?.toInt() ?: return@hookAllSafe
                val dataType = (args.getOrNull(1) as? Number)?.toInt() ?: return@hookAllSafe
                val payload = args.getOrNull(2) as? String ?: return@hookAllSafe
                if (bizType == BIZ_DRIVE_LIVE_VIEW) {
                    handleDriveLiveView(dataType, payload)
                } else {
                    handleWearableMessage(bizType, payload)
                }
            }
            ok += hookAllSafe(c, "sendMessage", "amap_lt_wear_ajx_msg") { args ->
                val bizType = (args.getOrNull(0) as? Number)?.toInt() ?: return@hookAllSafe
                val payload = args.getOrNull(1) as? String ?: return@hookAllSafe
                handleWearableMessage(bizType, payload)
            }
            ok += hookAllSafe(c, "sendNotify", "amap_lt_wear_ajx_notify") { args ->
                val bizType = (args.getOrNull(0) as? Number)?.toInt() ?: return@hookAllSafe
                val title = args.getOrNull(1) as? String ?: ""
                val content = args.getOrNull(2) as? String ?: ""
                handleWearableNotify(bizType, title, content)
            }
            ok += hookAllSafe(c, "bizEnd", "amap_lt_wear_ajx_end") { args ->
                val bizType = (args.getOrNull(0) as? Number)?.toInt() ?: return@hookAllSafe
                handleWearableBizEnd(bizType)
            }
        }

        // 2. WearableService (Java -> AMapDeviceManager entry)
        resolveClass(cl, "com.amap.bundle.wearable.WearableService")?.let { c ->
            ok += hookAllSafe(c, "sendMessage", "amap_lt_wear_svc_msg") { args ->
                val bizType = (args.getOrNull(0) as? Number)?.toInt() ?: return@hookAllSafe
                val payload = args.getOrNull(1) as? String ?: return@hookAllSafe
                handleWearableMessage(bizType, payload)
            }
            ok += hookAllSafe(c, "sendNotify", "amap_lt_wear_svc_notify") { args ->
                val bizType = (args.getOrNull(0) as? Number)?.toInt() ?: return@hookAllSafe
                val title = args.getOrNull(1) as? String ?: ""
                val content = args.getOrNull(2) as? String ?: ""
                handleWearableNotify(bizType, title, content)
            }
            ok += hookAllSafe(c, "bizEnd", "amap_lt_wear_svc_end") { args ->
                val bizType = (args.getOrNull(0) as? Number)?.toInt() ?: return@hookAllSafe
                handleWearableBizEnd(bizType)
            }
        }
        return ok
    }

    @Volatile private var nativeDrive = false
    private var iconReader: java.lang.reflect.Method? = null

    // Type 6 closes LiveView when Amap comes to the foreground. It does NOT end the trip.
    private fun endNativeRoute() {
        nativeDrive = false
        ModuleLiveUpdate.drivePlan = null
        TurnGlyph.clear()
    }

    private fun hookDriveAndTrafficLight(cl: ClassLoader): Int {
        var ok = 0
        if (Build.VERSION.SDK_INT >= 36 && !HostPrefs.embedded()) {
            resolveClass(cl, "com.amap.bundle.drive.ajx.module.ModuleDriveNavi")?.let { c ->
                ok += hookAllSafe(c, "onCalRoute", "amap_lt_native_route") { args ->
                    endNativeRoute()
                    nativeDrive = LiveActivityConfig.nativeSenderActive()
                    if (nativeDrive) {
                        iconReader = runCatching { cl.loadClass("com.autonavi.jni.ajx3.platform.ackor.AjxFileInfo")
                            .getMethod("getFileDataByPath", String::class.java) }.getOrNull()
                        val payload = args.firstOrNull() as? String ?: return@hookAllSafe
                        ModuleLiveUpdate.drivePlan = AmapDriveRoute.read(cl, payload)?.let { it::enrich }
                    }
                }
                ok += hookAllSafe(c, "doNaviFinish", "amap_lt_native_end") { endNativeRoute() }
            }
        }
        // Oppo Drive Live View (DriveLiveViewNaviInfo / DriveLiveViewTrafficLightInfo / lanes).
        // When OPPO's IntelligentIntent ContentProviderClient (field h) is null on non-OPPO
        // ROMs, virtualize isSupport/send/disconnect cleanly so AJX streams driving telemetry
        // without touching missing ColorOS IPC or hitting NPE on h.release().
        resolveClass(cl, "com.amap.bundle.wearable.connect.third.oppo.OppoDriveLiveViewDevice")?.let { c ->
            ok += hookInterceptSafe(c, "isSupport", "amap_lt_oppo_drive_support") { chain ->
                val thisObj = chain.getThisObject()
                if (LiveActivityConfig.isEnabled() && thisObj != null &&
                    H.getObjectField(thisObj, "h") == null
                ) {
                    val cb = chain.getArgs().getOrNull(1)
                    if (invokeSupportCallback(cb, true)) {
                        return@hookInterceptSafe null
                    }
                }
                chain.proceed()
            }
            ok += hookInterceptSafe(c, "send", "amap_lt_oppo_drive_send") { chain ->
                val args = chain.getArgs()
                val msg = args.getOrNull(0) as? String
                if (LiveActivityConfig.isEnabled() && !msg.isNullOrEmpty()) {
                    try {
                        handleDriveLiveViewEnvelope(msg)
                    } catch (_: Throwable) {
                    }
                }
                val thisObj = chain.getThisObject()
                if (thisObj != null && H.getObjectField(thisObj, "h") == null) {
                    // Virtualized non-OPPO device: skip ColorOS IntelligentIntent IPC & retry loop.
                    return@hookInterceptSafe null
                }
                chain.proceed()
            }
            ok += hookInterceptSafe(c, "disconnect", "amap_lt_oppo_drive_disc") { chain ->
                val thisObj = chain.getThisObject()
                if (thisObj != null && H.getObjectField(thisObj, "h") == null) {
                    (H.getObjectField(thisObj, "c") as? AtomicBoolean)?.set(false)
                    (H.getObjectField(thisObj, "d") as? AtomicBoolean)?.set(false)
                    return@hookInterceptSafe null
                }
                chain.proceed()
            }
        }
        // Oppo/Vivo TrafficLightConnectDevice (BIZ_TRAFFIC_LIGHT = 112): virtualize when
        // ContentProviderClient (field d) is null on non-OPPO/non-vivo ROMs.
        resolveClass(cl, "com.amap.bundle.wearable.connect.third.oppo.TrafficLightConnectDevice", optional = true)?.let { c ->
            ok += hookInterceptSafe(c, "isSupport", "amap_lt_oppo_tl_support") { chain ->
                val thisObj = chain.getThisObject()
                if (LiveActivityConfig.isEnabled() && thisObj != null &&
                    H.getObjectField(thisObj, "d") == null
                ) {
                    val cb = chain.getArgs().getOrNull(1)
                    if (invokeSupportCallback(cb, true)) {
                        return@hookInterceptSafe null
                    }
                }
                chain.proceed()
            }
            ok += hookInterceptSafe(c, "send", "amap_lt_oppo_tl_send") { chain ->
                val msg = chain.getArgs().getOrNull(0) as? String
                if (LiveActivityConfig.isEnabled() && !msg.isNullOrEmpty()) {
                    try {
                        handleTrafficLightPayload(msg)
                    } catch (_: Throwable) {
                    }
                }
                val thisObj = chain.getThisObject()
                if (thisObj != null && H.getObjectField(thisObj, "d") == null) {
                    return@hookInterceptSafe null
                }
                chain.proceed()
            }
        }
        resolveClass(cl, "com.amap.bundle.wearable.connect.config.drive.DriveLiveViewMsgFormatterForOppo")?.let { c ->
            ok += hookAllSafe(c, "format", "amap_lt_oppo_drive_fmt") { args ->
                val msg = args.getOrNull(0) as? String ?: return@hookAllSafe
                handleDriveLiveViewEnvelope(msg)
            }
        }
        // Car-projection ongoing card & extra-screen route info (observe-only)
        resolveClass(cl, "com.amap.bundle.drive.carprojection.module.AjxModuleCarProjection", optional = true)?.let { c ->
            ok += hookAllSafe(c, "notifyOngoingCard", "amap_lt_carproj_card") { args ->
                val json = args.getOrNull(0) as? String ?: return@hookAllSafe
                if (json.isNotEmpty()) handleLiveCardTemplateJson(json)
            }
        }
        resolveClass(cl, "com.autonavi.bundle.routecommon.util.ExtraScreenNaviInfoLogic", optional = true)?.let { c ->
            ok += hookAllSafe(c, "onNaviInfoChanged", "amap_lt_extrascreen_info") { args ->
                val info = args.getOrNull(0) ?: return@hookAllSafe
                handleRouteNaviInfoObject(info)
            }
        }
        // Xiaomi Focus / UA connected devices
        resolveClass(cl, "com.amap.bundle.wearable.connect.third.xiaomi.XIAOMIConnectDevice")?.let { c ->
            ok += hookAllSafe(c, "send", "amap_lt_xiaomi_send") { args ->
                val msg = args.getOrNull(0) as? String ?: return@hookAllSafe
                handleXiaomiFocusJson(msg)
            }
        }
        resolveClass(cl, "com.amap.bundle.wearable.connect.third.xiaomi.XiaomiUAConnectedDevice")?.let { c ->
            ok += hookAllSafe(c, "send", "amap_lt_xiaomi_ua_send") { args ->
                val msg = args.getOrNull(0) as? String ?: return@hookAllSafe
                handleLiveCardTemplateJson(msg)
            }
        }
        // TrafficLightMsgFormatter + Eyrie NaviSceneState / CruiseSceneState
        resolveClass(cl, "com.amap.bundle.wearable.connect.config.car.TrafficLightMsgFormatter")?.let { c ->
            ok += hookAllSafe(c, "format", "amap_lt_tl_fmt") { args ->
                val msg = args.getOrNull(0) as? String ?: return@hookAllSafe
                handleTrafficLightPayload(msg)
            }
        }
        resolveClass(cl, "com.autonavi.bundle.routecommon.trafficlight.NaviSceneState\$a", optional = true)?.let { c ->
            ok += hookAllSafe(c, "onNaviEvent", "amap_lt_tl_navi_evt") { args ->
                val json = args.getOrNull(0) as? String ?: return@hookAllSafe
                handleEyrieTrafficLightEvent(json)
            }
        }
        resolveClass(cl, "com.autonavi.bundle.routecommon.trafficlight.CruiseSceneState\$a", optional = true)?.let { c ->
            ok += hookAllSafe(c, "onNaviEvent", "amap_lt_tl_cruise_evt") { args ->
                val json = args.getOrNull(0) as? String ?: return@hookAllSafe
                handleEyrieTrafficLightEvent(json)
            }
        }
        return ok
    }

    private fun hookWalkAndRide(cl: ClassLoader): Int {
        var ok = 0
        resolveClass(cl, "com.amap.bundle.wearable.connect.third.xiaomi.XIAOMIFootRideConnectDevice")?.let { c ->
            ok += hookAllSafe(c, "send", "amap_lt_xiaomi_fr_send") { args ->
                val msg = args.getOrNull(0) as? String ?: return@hookAllSafe
                handleFootRideJson(null, msg)
            }
        }
        resolveClass(cl, "com.amap.bundle.wearable.connect.config.ride.RideFootMsgFormatterForHonor")?.let { c ->
            ok += hookAllSafe(c, "format", "amap_lt_honor_fr_fmt") { args ->
                val msg = args.getOrNull(0) as? String ?: return@hookAllSafe
                handleFootRideJson(null, msg)
            }
        }
        resolveClass(cl, "com.autonavi.bundle.routecommon.ajx.ModuleRoute")?.let { c ->
            ok += hookAllSafe(c, "notifyNaviInfo", "amap_lt_mod_route_info") { args ->
                val jo = args.getOrNull(0) as? JSONObject ?: return@hookAllSafe
                handleRouteNaviInfoJson(jo)
            }
        }
        resolveClass(cl, "com.autonavi.bundle.routecommon.util.RouteNaviInfoController")?.let { c ->
            ok += hookAllSafe(c, "notifyNaviInfo", "amap_lt_route_info_ctrl") { args ->
                val info = args.getOrNull(0) ?: return@hookAllSafe
                handleRouteNaviInfoObject(info)
            }
        }
        resolveClass(cl, "com.autonavi.minimap.route.foot.page.AjxFootNaviPage")?.let { c ->
            ok += hookAllSafe(c, "onNotifyChange", "amap_lt_foot_notify") { args ->
                val title = args.getOrNull(0) as? String ?: ""
                val text = args.getOrNull(1) as? String ?: ""
                handleWalkBikeText(NavMode.WALKING, title, text)
            }
            ok += hookAllSafe(c, "destroy", "amap_lt_foot_destroy") { _ ->
                clearIfMode(NavMode.WALKING)
            }
        }
        resolveClass(cl, "com.autonavi.minimap.route.ride.dest.page.AjxRideNaviPageNew")?.let { c ->
            ok += hookAllSafe(c, "onNotifyChange", "amap_lt_ride_notify") { args ->
                val title = args.getOrNull(0) as? String ?: ""
                val text = args.getOrNull(1) as? String ?: ""
                handleWalkBikeText(NavMode.CYCLING, title, text)
            }
            ok += hookAllSafe(c, "destroy", "amap_lt_ride_destroy") { _ ->
                clearIfMode(NavMode.CYCLING)
            }
        }
        return ok
    }

    private fun hookNotifyAndTransit(cl: ClassLoader): Int {
        var ok = 0
        resolveClass(cl, "com.autonavi.minimap.ajx3.modules.os.ModuleAmapNotification")?.let { c ->
            ok += hookAllSafe(c, "startForegroundNotification", "amap_lt_ajx_fg") { args ->
                handleNotificationChannelUpdate(
                    channelHint = args.getOrNull(0) as? String ?: "",
                    title = args.getOrNull(1) as? String ?: "",
                    content = args.getOrNull(2) as? String ?: ""
                )
            }
            ok += hookAllSafe(c, "startForegroundNotificationCallback", "amap_lt_ajx_fg_cb") { args ->
                handleNotificationChannelUpdate(
                    channelHint = args.getOrNull(0) as? String ?: "",
                    title = args.getOrNull(1) as? String ?: "",
                    content = args.getOrNull(2) as? String ?: ""
                )
            }
            ok += hookAllSafe(c, "startForegroundNotificationWithType", "amap_lt_ajx_fg_type") { args ->
                handleNotificationChannelUpdate(
                    channelHint = args.getOrNull(0) as? String ?: "",
                    title = args.getOrNull(1) as? String ?: "",
                    content = args.getOrNull(2) as? String ?: ""
                )
            }
            ok += hookAllSafe(c, "sendDefaultLocalNotification", "amap_lt_ajx_local") { args ->
                handleNotificationChannelUpdate(
                    channelHint = args.getOrNull(0) as? String ?: "",
                    title = args.getOrNull(1) as? String ?: "",
                    content = args.getOrNull(2) as? String ?: ""
                )
            }
            ok += hookAllSafe(c, "cancelForegroundNotification", "amap_lt_ajx_fg_cancel") { args ->
                val id = args.getOrNull(0) as? String ?: ""
                if (isRouteChannelHint(id)) {
                    NavigationTelemetryHub.clear(PKG)
                }
            }
        }

        resolveClass(cl, "com.autonavi.bundle.amaphome.compat.service.NotifyServiceImpl")?.let { c ->
            ok += hookAllSafe(c, "updateBackStageInfo", "amap_lt_notify_svc_upd") { args ->
                val chObj = args.getOrNull(0)
                val chKey = extractChannelIdString(chObj)
                val title = args.getOrNull(2) as? String ?: ""
                val content = args.getOrNull(3) as? String ?: ""
                handleNotificationChannelUpdate(chKey, title, content)
            }
            ok += hookAllSafe(c, "clearPush", "amap_lt_notify_svc_clr") { _ ->
                NavigationTelemetryHub.clear(PKG)
            }
        }

        // Virtualize OPPOAodConnectDevice for BIZ_BUS (tag == "bus") on non-OPPO ROMs so
        // Amap's bus/metro AJX page streams sendNotify(103, title, content) without binding FlashViews.
        resolveClass(cl, "com.amap.bundle.wearable.connect.third.oppoaod.OPPOAodConnectDevice", optional = true)?.let { c ->
            ok += hookInterceptSafe(c, "isSupport", "amap_lt_oppo_bus_support") { chain ->
                val thisObj = chain.getThisObject()
                val cfg = chain.getArgs().getOrNull(0)
                if (LiveActivityConfig.isEnabled() && !isOppoFamilyBrand() &&
                    isBusAodDevice(thisObj, cfg)
                ) {
                    val cb = chain.getArgs().getOrNull(1)
                    if (invokeSupportCallback(cb, true)) {
                        return@hookInterceptSafe null
                    }
                }
                chain.proceed()
            }
            ok += hookInterceptSafe(c, "connect", "amap_lt_oppo_bus_connect") { chain ->
                val thisObj = chain.getThisObject()
                if (LiveActivityConfig.isEnabled() && !isOppoFamilyBrand() &&
                    thisObj != null && isBusAodDevice(thisObj, null) &&
                    H.getObjectField(thisObj, "d") == null
                ) {
                    (H.getObjectField(thisObj, "e") as? AtomicBoolean)?.set(true)
                    notifyVirtualDeviceConnected(cl, thisObj, "OPPOAod")
                    return@hookInterceptSafe null
                }
                chain.proceed()
            }
            ok += hookInterceptSafe(c, "sendNotify", "amap_lt_oppo_bus_notify") { chain ->
                val args = chain.getArgs()
                val title = args.getOrNull(0) as? String ?: ""
                val msg = args.getOrNull(1) as? String ?: ""
                if (LiveActivityConfig.isEnabled() && (title.isNotEmpty() || msg.isNotEmpty())) {
                    try {
                        handleTransitText(title, msg, "bus")
                    } catch (_: Throwable) {
                    }
                }
                val thisObj = chain.getThisObject()
                if (!isOppoFamilyBrand() && thisObj != null && H.getObjectField(thisObj, "d") == null) {
                    return@hookInterceptSafe null
                }
                chain.proceed()
            }
            ok += hookInterceptSafe(c, "disconnect", "amap_lt_oppo_bus_disc") { chain ->
                val thisObj = chain.getThisObject()
                if (!isOppoFamilyBrand() && thisObj != null && H.getObjectField(thisObj, "d") == null) {
                    (H.getObjectField(thisObj, "e") as? AtomicBoolean)?.set(false)
                    return@hookInterceptSafe null
                }
                chain.proceed()
            }
        }

        // CN 17.06.0.2020 carries RouteNotification; Play splits may omit it
        resolveClass(cl, "com.autonavi.minimap.route.common.notification.RouteNotification", optional = true)?.let { c ->
            ok += hookAllSafeWithThis(c, "setContent", "amap_lt_route_notif_content") { thisObj, args ->
                val content = args.getOrNull(0) as? String ?: return@hookAllSafeWithThis
                val title = try {
                    c.getMethod("getTitle").invoke(thisObj) as? String ?: ""
                } catch (_: Throwable) {
                    ""
                }
                val type = try {
                    (c.getMethod("getType").invoke(thisObj) as? Number)?.toInt() ?: 0
                } catch (_: Throwable) {
                    0
                }
                when (type) {
                    1 -> handleTransitText(title, content, "bus")
                    2, 7 -> handleWalkBikeText(NavMode.WALKING, title, content)
                    3, 8 -> handleWalkBikeText(NavMode.CYCLING, title, content)
                    else -> if (content.isNotEmpty()) handleGenericNavText(title, content, "")
                }
            }
        }
        return ok
    }

    // ── Telemetry Decoders ────────────────────────────────────────────────────────

    private fun handleWearableMessage(bizType: Int, rawJson: String) {
        if (rawJson.isEmpty()) return
        when (bizType) {
            BIZ_DRIVE_LIVE_VIEW -> handleDriveLiveViewEnvelope(rawJson)
            BIZ_TRAFFIC_LIGHT -> handleTrafficLightPayload(rawJson)
            BIZ_FOOT -> handleFootRideJson(NavMode.WALKING, rawJson)
            BIZ_RIDE -> handleFootRideJson(NavMode.CYCLING, rawJson)
            BIZ_BUS -> handleTransitJson(rawJson)
            BIZ_TAXI, BIZ_TAXI_T2 -> handleTaxiJson(rawJson)
            BIZ_OPPO_TEMPLATE, BIZ_VIVO_TEMPLATE, BIZ_HONOR_TEMPLATE, BIZ_UA_TEMPLATE ->
                handleLiveCardTemplateJson(rawJson)
            else -> handleLiveCardTemplateJson(rawJson)
        }
    }

    private fun handleWearableNotify(bizType: Int, title: String, content: String) {
        if (title.isEmpty() && content.isEmpty()) return
        when (bizType) {
            BIZ_BUS -> handleTransitText(title, content, "bus")
            BIZ_FOOT -> handleWalkBikeText(NavMode.WALKING, title, content)
            BIZ_RIDE -> handleWalkBikeText(NavMode.CYCLING, title, content)
            BIZ_DRIVE_LIVE_VIEW, BIZ_TRAFFIC_LIGHT -> handleDrivingText(title, content)
            BIZ_TAXI, BIZ_TAXI_T2 -> publishSimpleMode(NavMode.TAXI, "taxi", title, content)
            else -> handleGenericNavText(title, content, "")
        }
    }

    private fun handleWearableBizEnd(bizType: Int) {
        when (bizType) {
            BIZ_FOOT -> clearIfMode(NavMode.WALKING)
            BIZ_RIDE -> clearIfMode(NavMode.CYCLING)
            BIZ_BUS -> {
                val cur = NavigationTelemetryHub.latestFresh(PKG)
                if (cur != null && (cur.mode == NavMode.BUS || cur.mode == NavMode.METRO || cur.mode == NavMode.MIXED)) {
                    NavigationTelemetryHub.clear(PKG)
                }
            }
            BIZ_DRIVE_LIVE_VIEW -> {
                endNativeRoute()
                clearIfMode(NavMode.DRIVING)
            }
            BIZ_TAXI, BIZ_TAXI_T2 -> clearIfMode(NavMode.TAXI)
            BIZ_TRAFFIC_LIGHT -> {
                val cur = NavigationTelemetryHub.latestFresh(PKG)
                if (cur != null) {
                    if (cur.mode == NavMode.CRUISE) {
                        NavigationTelemetryHub.clear(PKG)
                    } else if (cur.trafficLightState != TrafficLightState.NONE) {
                        NavigationTelemetryHub.updateTrafficLight(PKG, TrafficLightState.NONE, -1)
                    }
                }
            }
        }
    }

    private fun handleDriveLiveViewEnvelope(rawJson: String) {
        try {
            val jo = JSONObject(rawJson)
            if (jo.has("dataType")) {
                val dataType = jo.optInt("dataType", -1)
                val dataStr = jo.optString("data", "")
                handleDriveLiveView(dataType, dataStr)
                return
            }
            if (jo.has("param")) {
                handleXiaomiFocusJson(rawJson)
            }
        } catch (_: Throwable) {
        }
    }

    private fun handleDriveLiveView(dataType: Int, dataStr: String) {
        when (dataType) {
            6 -> {
                clearIfMode(NavMode.DRIVING)
                return
            }
            1 -> {
                if (dataStr.isNotEmpty()) handleTrafficLightPayload(dataStr)
                return
            }
            2 -> {
                if (dataStr.isNotEmpty() && dataStr != "[]") {
                    val lane = parseLaneJsonOrText(dataStr)
                    if (lane.isNotEmpty()) {
                        NavigationTelemetryHub.updateDriving(PKG, modeIconKey = if (nativeDrive) "nav" else "drive", laneGuidance = lane)
                    }
                }
                return
            }
            4 -> {
                if (dataStr.isNotEmpty()) {
                    if (loggedLaneSample.compareAndSet(false, true)) {
                        H.log(Log.INFO, TAG, "event=amap_lt_lane_sample raw=${dataStr.take(160)}")
                    }
                    val lane = parseLaneJsonOrText(dataStr)
                    if (lane.isNotEmpty()) {
                        NavigationTelemetryHub.updateDriving(PKG, modeIconKey = if (nativeDrive) "nav" else "drive", laneGuidance = lane)
                    }
                }
                return
            }
            5 -> {
                if (dataStr.isNotEmpty()) {
                    handleDriveTurnIconPayload(dataStr)
                }
                return
            }
            3 -> {
                if (dataStr.isEmpty()) return
                try {
                    val d = JSONObject(dataStr)
                    val dist = d.optString("distance", "").trim()
                    val unit = d.optString("unit", "").trim()
                    val stepDist = if (dist.isNotEmpty()) {
                        if (unit.isNotEmpty() && !dist.endsWith(unit)) dist + unit else dist
                    } else {
                        ""
                    }
                    val nextAction = d.optString("nextAction", "").trim()
                    val nextTarget = d.optString("nextTarget", "").trim()
                    val remDist = formatOptionalDist(d, "remainDistance", "remainDist", "routeRemainDist", "route_remain_dist")
                    val remTime = formatOptionalTime(d, "remainTime", "routeRemainTime", "route_remain_time")
                    val eta = d.optString("eta", d.optString("etaText", "")).trim()
                    val lane = d.optString("lane", d.optString("laneGuidance", "")).trim()
                    val progress = d.optInt("progress", d.optInt("progressPercent", -1))

                    val turns = if (LiveActivityConfig.nativeSenderActive()) ModuleLiveUpdate.turnsIn(nextAction) else null
                    val extracted = turns?.first ?: extractManeuver(nextAction)
                    val prev = NavigationTelemetryHub.latestFresh(PKG)
                    val keepPrevTurn = extracted.isEmpty() &&
                        (nextAction.isEmpty() || nextAction == "进入" || nextAction == "沿" || nextAction == "驶入" ||
                            nativeDrive && nextAction == "去往") &&
                        prev != null && prev.mode == NavMode.DRIVING &&
                        (!nativeDrive || AmapDriveRoute.sameStep(prev, nextTarget, nextAction, stepDist)) &&
                        prev.modeIconKey in setOf("left", "right", "uturn", "roundabout", "straight", "arrive")
                    val maneuver = when {
                        extracted.isNotEmpty() -> extracted
                        keepPrevTurn -> prev!!.maneuver
                        else -> nextAction
                    }
                    val iconKey = when {
                        extracted.isNotEmpty() -> maneuverToIconKey(extracted, "drive")
                        keepPrevTurn -> prev!!.modeIconKey
                        else -> maneuverToIconKey(maneuver, "drive")
                    }
                    if (stepDist.isNotEmpty() || maneuver.isNotEmpty() || nextTarget.isNotEmpty()) {
                        logDriveSampleThrottled(dataType, stepDist, maneuver, nextTarget, remDist, remTime)
                        NavigationTelemetryHub.updateDriving(
                            pkg = PKG,
                            maneuver = maneuver,
                            modeIconKey = iconKey,
                            nextStepDistance = stepDist,
                            nextRoadName = nextTarget,
                            remainingDistance = remDist,
                            remainingTime = remTime,
                            etaText = eta,
                            laneGuidance = lane,
                            progressPercent = progress,
                            followingTurn = turns?.second.orEmpty()
                        )
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun handleDriveTurnIconPayload(dataStr: String) {
        try {
            val iconPath = if (dataStr.trim().startsWith("{")) {
                JSONObject(dataStr).optString("iconType", "").trim()
            } else {
                dataStr.trim()
            }
            if (iconPath.isEmpty()) return
            if (loggedIconSample.compareAndSet(false, true)) {
                H.log(Log.INFO, TAG, "event=amap_lt_icon_sample iconType=${iconPath.take(120)}")
            }
            val (iconKey, maneuver) = decodeAmapTurnIconType(iconPath)
            if (nativeDrive && iconPath.matches(Regex(""".*/amap_bundle_lib_drivecommon/src/img/sou\d{1,3}@2x\.webp"""))) {
                TurnGlyph.update(iconPath, maneuver) {
                    val bytes = iconReader?.invoke(null, iconPath) as? ByteArray ?: return@update null
                    if (bytes.size !in 1..65536) return@update null
                    val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@update null
                    android.graphics.drawable.BitmapDrawable(HostPrefs.hostContext()?.resources, bmp)
                }
            }
            if (iconKey == "drive" && maneuver.isEmpty()) return
            NavigationTelemetryHub.updateDriving(
                pkg = PKG,
                maneuver = maneuver,
                modeIconKey = iconKey
            )
        } catch (_: Throwable) {
        }
    }

    private fun decodeAmapTurnIconType(iconPath: String): Pair<String, String> {
        val lower = iconPath.lowercase(Locale.ROOT)
        // Match standard Amap ManeuverIconID / souN asset filenames (e.g. hud_sou3.png, sou_2.svg, icon_turn_right)
        val numMatcher = Pattern.compile("(?:sou|maneuver|turn|icon)[_-]?(\\d{1,2})(?:\\D|$)").matcher(lower)
        if (numMatcher.find()) {
            val code = numMatcher.group(1)?.toIntOrNull() ?: -1
            if (nativeDrive && code == 65) return Pair("left", "靠左行驶")
            if (nativeDrive && code == 66) return Pair("right", "靠右行驶")
            when (code) {
                2, 6, 20 -> return Pair("left", "左转")
                3, 7, 21 -> return Pair("right", "右转")
                4 -> return Pair("left", "左前方")
                5 -> return Pair("right", "右前方")
                8, 19 -> return Pair("uturn", "掉头")
                9, 13, 14 -> return Pair("straight", "直行")
                11, 12, 17, 18 -> return Pair("roundabout", "环岛")
                15 -> return Pair("arrive", "到达")
            }
        }
        return when {
            lower.contains("uturn") || lower.contains("turn_around") || lower.contains("u_turn") -> Pair("uturn", "掉头")
            lower.contains("roundabout") || lower.contains("rotary") -> Pair("roundabout", "环岛")
            lower.contains("left_front") || lower.contains("slight_left") -> Pair("left", "左前方")
            lower.contains("right_front") || lower.contains("slight_right") -> Pair("right", "右前方")
            lower.contains("left") -> Pair("left", "左转")
            lower.contains("right") -> Pair("right", "右转")
            lower.contains("straight") || lower.contains("front") -> Pair("straight", "直行")
            lower.contains("arrive") || lower.contains("dest") || lower.contains("end") -> Pair("arrive", "到达")
            else -> Pair("drive", "")
        }
    }

    private fun handleEyrieTrafficLightEvent(rawJson: String) {
        try {
            val jo = JSONObject(rawJson)
            if (jo.optInt("eventType", -1) != 26035) return
            val arr = jo.optJSONArray("commonInfos")
            if (arr == null || arr.length() == 0) {
                val cur = NavigationTelemetryHub.latestFresh(PKG)
                if (cur != null && cur.trafficLightState != TrafficLightState.NONE) {
                    NavigationTelemetryHub.updateTrafficLight(PKG, TrafficLightState.NONE, -1)
                }
                return
            }
            val first = arr.optJSONObject(0) ?: return
            handleTrafficLightPayload(first.toString())
        } catch (_: Throwable) {
        }
    }

    private fun handleTrafficLightPayload(rawJson: String) {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || trimmed == "{}") {
            val cur = NavigationTelemetryHub.latestFresh(PKG)
            if (cur != null && cur.trafficLightState != TrafficLightState.NONE) {
                NavigationTelemetryHub.updateTrafficLight(PKG, TrafficLightState.NONE, -1)
            }
            return
        }
        try {
            val statusInfos: JSONArray?
            val roadName: String
            val distance: String
            if (trimmed.startsWith("[")) {
                val outer = JSONArray(trimmed)
                val first = outer.optJSONObject(0) ?: return
                statusInfos = first.optJSONArray("statusInfos")
                roadName = first.optString("roadName", "").trim()
                distance = formatOptionalDist(first, "distance", "remainDist")
            } else {
                val jo = JSONObject(trimmed)
                statusInfos = jo.optJSONArray("statusInfos")
                roadName = jo.optString("roadName", "").trim()
                distance = formatOptionalDist(jo, "distance", "remainDist")
            }
            val parsed = parseStatusInfos(statusInfos)
            if (parsed != null) {
                NavigationTelemetryHub.updateTrafficLight(
                    pkg = PKG,
                    state = parsed.first,
                    seconds = parsed.second,
                    roadName = roadName,
                    distance = distance
                )
            } else {
                val cur = NavigationTelemetryHub.latestFresh(PKG)
                if (cur != null && cur.trafficLightState != TrafficLightState.NONE) {
                    NavigationTelemetryHub.updateTrafficLight(PKG, TrafficLightState.NONE, -1)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun parseStatusInfos(statusInfos: JSONArray?): Pair<TrafficLightState, Int>? {
        if (statusInfos == null || statusInfos.length() == 0) return null
        // Priority: straight (mainAction=1), left (8), right (2), or first valid showType==2
        val preferredActions = intArrayOf(1, 8, 2, -1)
        for (wantedAction in preferredActions) {
            for (i in 0 until statusInfos.length()) {
                val item = statusInfos.optJSONObject(i) ?: continue
                val showType = item.optInt("showType", 2)
                if (showType != 2) continue
                val mainAction = item.optInt("mainAction", 0)
                if (wantedAction != -1 && mainAction != wantedAction) continue
                val status = item.optInt("status", 0)
                val state = when (status) {
                    2, 3 -> TrafficLightState.RED
                    4, 5 -> TrafficLightState.GREEN
                    8 -> TrafficLightState.YELLOW
                    else -> TrafficLightState.NONE
                }
                if (state != TrafficLightState.NONE) {
                    val sec = item.optInt("remainTime", -1)
                    return Pair(state, sec)
                }
            }
        }
        return null
    }

    private fun handleFootRideJson(explicitMode: NavMode?, rawJson: String) {
        try {
            val root = JSONObject(rawJson)
            val msg = root.optJSONObject("message") ?: return
            val status = msg.optInt("status", -1)
            val isArrived = msg.optBoolean("isArrived", false)
            if (status == 0 || isArrived) {
                NavigationTelemetryHub.clear(PKG)
                return
            }
            val bizStr = root.optString("bizType", "")
            val mode = explicitMode ?: when {
                bizStr == "102" || bizStr.equals("ride", ignoreCase = true) -> NavMode.CYCLING
                else -> NavMode.WALKING
            }

            val firstDesc = msg.optString("first_desc", "").trim()
            val secondDesc = msg.optString("second_desc", "").trim()
            val combined = "$firstDesc $secondDesc".trim()
            if (combined.isEmpty()) return

            val segRemain = positiveInt(
                msg.optInt("segment_remain_dist", -1),
                msg.optInt("segment_remain_length", -1),
                msg.optInt("remain_length", -1)
            )
            val routeRemainDist = positiveInt(
                msg.optInt("route_remain_dist", -1),
                msg.optInt("route_remain_length", -1)
            )
            val routeTotalDist = positiveInt(
                msg.optInt("route_total_dist", -1),
                msg.optInt("route_total_length", -1)
            )
            val routeRemainTime = msg.optInt("route_remain_time", -1)

            val maneuver = extractManeuver(firstDesc)
                .ifEmpty { extractManeuver(secondDesc) }
                .ifEmpty { footRideIconToManeuver(msg.optInt("icon", -1)) }
            val defaultIcon = if (mode == NavMode.CYCLING) "bike" else "walk"
            val iconKey = maneuverToIconKey(maneuver, defaultIcon)

            val nextDist = if (segRemain > 0) formatMeters(segRemain)
            else extractGroup(NEXT_STEP_DIST_REGEX, firstDesc)

            val nextRoad = msg.optString("next_route_name", "").trim()
                .ifEmpty { extractGroup(ROAD_REGEX, secondDesc) }
                .ifEmpty { extractGroup(ROAD_REGEX, firstDesc) }

            val remDist = if (routeRemainDist > 0) formatMeters(routeRemainDist)
            else extractGroup(REMAINING_DIST_REGEX, combined)

            val remTime = if (routeRemainTime > 0) formatSeconds(routeRemainTime)
            else extractGroup(REMAINING_TIME_REGEX, combined)

            val progress = if (routeTotalDist > 0 && routeRemainDist in 0..routeTotalDist) {
                (((routeTotalDist - routeRemainDist).toLong() * 100L) / routeTotalDist.toLong())
                    .toInt().coerceIn(0, 100)
            } else {
                -1
            }

            NavigationTelemetryHub.updateWalkBike(
                pkg = PKG,
                mode = mode,
                maneuver = maneuver,
                modeIconKey = iconKey,
                nextStepDistance = nextDist,
                nextRoadName = nextRoad,
                remainingDistance = remDist,
                remainingTime = remTime,
                progressPercent = progress
            )
        } catch (_: Throwable) {
        }
    }

    private fun handleXiaomiFocusJson(rawJson: String) {
        try {
            val root = JSONObject(rawJson)
            val p = root.optJSONObject("param") ?: return
            val title = p.optString("title", "").trim()
            val content = p.optString("content", "").trim()
            val subContent = p.optString("subContent", "").trim()
            if (title.isEmpty() && content.isEmpty()) return
            handleGenericNavText(title, "$content $subContent".trim(), "drive")
        } catch (_: Throwable) {
        }
    }

    private fun handleLiveCardTemplateJson(rawJson: String) {
        try {
            val jo = JSONObject(rawJson)
            val title = firstNonEmpty(
                jo.optString("mainTitle", ""),
                jo.optString("title", ""),
                jo.optJSONObject("param")?.optString("title", "") ?: ""
            )
            val sub = firstNonEmpty(
                jo.optString("subTitle", ""),
                jo.optString("content", ""),
                jo.optJSONObject("param")?.optString("content", "") ?: ""
            )
            val compact = jo.optString("compactLeading", "").trim()
            val minimal = jo.optString("minimalText", "").trim()
            val payloadStr = jo.optString("payload", "").trim()
            val combinedExtra = buildString {
                if (sub.isNotEmpty()) append(sub)
                if (compact.isNotEmpty()) append(" ").append(compact)
                if (minimal.isNotEmpty()) append(" ").append(minimal)
                if (payloadStr.startsWith("{")) {
                    try {
                        val p = JSONObject(payloadStr)
                        val pt = p.optString("mainTitle", "")
                        val ps = p.optString("subTitle", "")
                        if (pt.isNotEmpty()) append(" ").append(pt)
                        if (ps.isNotEmpty()) append(" ").append(ps)
                    } catch (_: Throwable) {
                    }
                }
            }.trim()
            if (title.isNotEmpty() || combinedExtra.isNotEmpty()) {
                handleGenericNavText(title, combinedExtra, "")
            }
        } catch (_: Throwable) {
        }
    }

    private fun handleTaxiJson(rawJson: String) {
        try {
            val root = JSONObject(rawJson)
            val p = root.optJSONObject("param") ?: root
            val title = p.optString("title", "").trim()
            val content = p.optString("content", "").trim()
            if (title.isNotEmpty() || content.isNotEmpty()) {
                publishSimpleMode(NavMode.TAXI, "taxi", title, content)
            }
        } catch (_: Throwable) {
        }
    }

    private fun handleTransitJson(rawJson: String) {
        try {
            val jo = JSONObject(rawJson)
            val title = jo.optString("title", jo.optString("mainTitle", "")).trim()
            val content = jo.optString("content", jo.optString("subTitle", "")).trim()
            if (title.isNotEmpty() || content.isNotEmpty()) {
                handleTransitText(title, content, "bus")
            }
        } catch (_: Throwable) {
        }
    }

    private fun handleRouteNaviInfoJson(jo: JSONObject) {
        val bizType = jo.optString("bizType", "").trim()
        val title = jo.optString("title", "").trim()
        val content = jo.optString("content", "").trim()
        val icon = jo.optInt("icon", -1)
        val status = jo.optInt("status", -1)
        dispatchRouteNaviInfo(bizType, title, content, status, icon)
    }

    private fun handleRouteNaviInfoObject(info: Any) {
        val bizType = (H.getObjectField(info, "a") as? String)?.trim() ?: ""
        val title = (H.getObjectField(info, "b") as? String)?.trim() ?: ""
        val content = (H.getObjectField(info, "c") as? String)?.trim() ?: ""
        val status = (H.getObjectField(info, "d") as? Int) ?: -1
        val icon = (H.getObjectField(info, "e") as? Int) ?: -1
        dispatchRouteNaviInfo(bizType, title, content, status, icon)
    }

    private fun dispatchRouteNaviInfo(
        bizType: String,
        title: String,
        content: String,
        status: Int,
        icon: Int
    ) {
        if (status == 0 && title.isEmpty() && content.isEmpty()) {
            NavigationTelemetryHub.clear(PKG)
            return
        }
        val b = bizType.lowercase(Locale.ROOT)
        when {
            b.contains("ride") -> handleWalkBikeText(NavMode.CYCLING, title, content, icon)
            b.contains("foot") || b.contains("walk") -> handleWalkBikeText(NavMode.WALKING, title, content, icon)
            b.contains("bus") || b.contains("subway") || b.contains("transit") ->
                handleTransitText(title, content, b)
            else -> handleGenericNavText(title, content, b)
        }
    }

    private fun handleNotificationChannelUpdate(channelHint: String, title: String, content: String) {
        val ch = channelHint.lowercase(Locale.ROOT)
        if (title.isEmpty() && content.isEmpty()) return
        val combined = "$title $content"

        when {
            ch.contains("bus") || ch.contains("transfer") -> {
                if (isGenericBoilerplate(combined) && hasActionableTransitTelemetry()) return
                handleTransitText(title, content, ch)
            }
            ch.contains("walk") || ch.contains("foot") || ch.contains("noti_run") -> {
                if (isGenericBoilerplate(combined) && hasActionableModeTelemetry(NavMode.WALKING)) return
                handleWalkBikeText(NavMode.WALKING, title, content)
            }
            ch.contains("ride") || ch.contains("noti_ride") || ch.contains("danche") -> {
                if (isGenericBoilerplate(combined) && hasActionableModeTelemetry(NavMode.CYCLING)) return
                handleWalkBikeText(NavMode.CYCLING, title, content)
            }
            ch.contains("car") || ch.contains("drive") -> {
                if (isGenericBoilerplate(combined) && hasActionableModeTelemetry(NavMode.DRIVING)) return
                handleDrivingText(title, content)
            }
            ch.contains("bg_cruise") || ch.contains("edog") -> {
                if (isGenericBoilerplate(combined) && hasActionableModeTelemetry(NavMode.CRUISE)) return
                handleGenericNavText(title, content, ch)
            }
            ch.contains("jiaoche") || ch.contains("taxi") -> {
                publishSimpleMode(NavMode.TAXI, "taxi", title, content)
            }
            else -> {
                if (!isGenericBoilerplate(combined)) {
                    handleGenericNavText(title, content, ch)
                }
            }
        }
    }

    private fun handleGenericNavText(title: String, content: String, channelHint: String) {
        val combined = "$title $content".trim()
        if (combined.isEmpty()) return
        if (combined.contains("公交") || combined.contains("地铁") || combined.contains("号线") ||
            combined.contains("上车") || combined.contains("下车") || combined.contains("换乘") ||
            combined.contains("候车") || combined.contains("出站")
        ) {
            handleTransitText(title, content, channelHint)
            return
        }
        if (combined.contains("骑行")) {
            handleWalkBikeText(NavMode.CYCLING, title, content)
            return
        }
        if (combined.contains("步行")) {
            handleWalkBikeText(NavMode.WALKING, title, content)
            return
        }
        if (combined.contains("打车") || combined.contains("网约车") || combined.contains("快车") ||
            combined.contains("接驾")
        ) {
            publishSimpleMode(NavMode.TAXI, "taxi", title, content)
            return
        }
        handleDrivingText(title, content)
    }

    private fun handleDrivingText(title: String, content: String) {
        val combined = "$title $content".trim()
        if (combined.isEmpty()) return
        if (isGenericBoilerplate(combined) && hasActionableModeTelemetry(NavMode.DRIVING)) return

        val (lightState, lightSec) = extractLightFromText(combined)
        if (lightState != TrafficLightState.NONE) {
            NavigationTelemetryHub.updateTrafficLight(
                pkg = PKG,
                state = lightState,
                seconds = lightSec,
                roadName = extractGroup(ROAD_REGEX, combined),
                distance = extractGroup(NEXT_STEP_DIST_REGEX, combined)
            )
            if (extractManeuver(combined).isEmpty()) return
        }

        val maneuver = extractManeuver(combined)
        val iconKey = maneuverToIconKey(maneuver, "drive")
        val nextDist = extractGroup(NEXT_STEP_DIST_REGEX, combined)
        val nextRoad = extractGroup(ROAD_REGEX, combined)
        val remDist = extractGroup(REMAINING_DIST_REGEX, combined)
        val remTime = extractGroup(REMAINING_TIME_REGEX, combined)
        val eta = extractGroup(ETA_REGEX, combined)
        val lane = extractGroup(LANE_REGEX, combined)

        NavigationTelemetryHub.updateDriving(
            pkg = PKG,
            maneuver = maneuver,
            modeIconKey = iconKey,
            nextStepDistance = nextDist,
            nextRoadName = nextRoad,
            remainingDistance = remDist,
            remainingTime = remTime,
            etaText = eta,
            laneGuidance = lane
        )
    }

    private fun handleWalkBikeText(mode: NavMode, title: String, content: String, iconCode: Int = -1) {
        val combined = "$title $content".trim()
        if (combined.isEmpty()) return
        if (isGenericBoilerplate(combined) && hasActionableModeTelemetry(mode)) return

        val maneuver = extractManeuver(combined).ifEmpty { footRideIconToManeuver(iconCode) }
        val defaultIcon = if (mode == NavMode.CYCLING) "bike" else "walk"
        val iconKey = maneuverToIconKey(maneuver, defaultIcon)
        val nextDist = extractGroup(NEXT_STEP_DIST_REGEX, combined)
        val nextRoad = extractGroup(ROAD_REGEX, combined)
        val remDist = extractGroup(REMAINING_DIST_REGEX, combined)
        val remTime = extractGroup(REMAINING_TIME_REGEX, combined)
        val eta = extractGroup(ETA_REGEX, combined)

        NavigationTelemetryHub.updateWalkBike(
            pkg = PKG,
            mode = mode,
            maneuver = maneuver,
            modeIconKey = iconKey,
            nextStepDistance = nextDist,
            nextRoadName = nextRoad,
            remainingDistance = remDist,
            remainingTime = remTime,
            etaText = eta
        )
    }

    private fun handleTransitText(title: String, content: String, channelHint: String) {
        val combined = "$title $content".trim()
        if (combined.isEmpty()) return

        val mode = when {
            combined.contains("换乘") ||
                ((combined.contains("步行") || combined.contains("骑行")) &&
                    (combined.contains("上车") || combined.contains("出站") ||
                        combined.contains("地铁") || combined.contains("公交"))) -> NavMode.MIXED
            combined.contains("地铁") || combined.contains("号线") ||
                combined.contains("进站") || combined.contains("出站") -> NavMode.METRO
            else -> NavMode.BUS
        }

        val stage = when {
            combined.contains("到达目的地") || combined.contains("已到达终点") -> TransitStage.ARRIVED
            combined.contains("换乘") -> TransitStage.TRANSFER
            combined.contains("出站") || combined.contains("步行至终点") ||
                combined.contains("步行去往终点") -> TransitStage.WALK_TO_DESTINATION
            (combined.contains("步行至") || combined.contains("步行到") ||
                combined.contains("步行前往") || combined.contains("骑行至") ||
                combined.contains("骑行前往")) &&
                (combined.contains("上车") || combined.contains("站") ||
                    combined.contains("地铁") || combined.contains("公交")) -> TransitStage.WALK_TO_STATION
            channelHint.contains("bus_arrival") || combined.contains("准备上车") ||
                combined.contains("即将到站") || combined.contains("即将进站") ||
                combined.contains("候车") || combined.contains("等待上车") ||
                combined.contains("车已到站") || combined.contains("上车提醒") ||
                combined.contains("距本站") -> TransitStage.WAITING_ARRIVAL
            combined.contains("乘坐") || combined.contains("下一站") ||
                combined.contains("下站") || combined.contains("后下车") ||
                combined.contains("下车提醒") ||
                (combined.contains("剩") && combined.contains("站")) ||
                (combined.contains("还有") && combined.contains("站")) ||
                combined.contains("车厢") -> TransitStage.RIDING_TRANSIT
            else -> TransitStage.NONE
        }

        val lineName = extractGroup(LINE_REGEX, combined)
        val nextStop = extractGroup(NEXT_STOP_REGEX, combined)
        val targetStop = extractGroup(TARGET_STOP_REGEX, combined)
        val remStops = extractGroup(REMAINING_STOPS_REGEX, combined).toIntOrNull() ?: -1
        val arrivalText = extractGroup(ARRIVAL_REGEX, combined)
        val alighting = remStops in 0..1 ||
            combined.contains("即将到达") || combined.contains("准备下车") ||
            combined.contains("即将下车") || combined.contains("下站下车") ||
            combined.contains("到站下车") ||
            (remStops < 0 && combined.contains("下车提醒") && !combined.contains("每次"))
        val transfer = if (stage == TransitStage.TRANSFER) {
            if (lineName.isNotEmpty()) "换乘$lineName" else "站内换乘"
        } else {
            ""
        }
        val nextDist = extractGroup(NEXT_STEP_DIST_REGEX, combined)
        val remDist = extractGroup(REMAINING_DIST_REGEX, combined)
        val remTime = extractGroup(REMAINING_TIME_REGEX, combined)
        val eta = extractGroup(ETA_REGEX, combined)

        NavigationTelemetryHub.updateTransit(
            pkg = PKG,
            mode = mode,
            stage = stage,
            lineName = lineName,
            nextStop = nextStop,
            targetStop = targetStop,
            remainingStops = remStops,
            arrivalCountdownText = arrivalText,
            alightingReminder = alighting,
            transferGuidance = transfer,
            nextStepDistance = nextDist,
            remainingDistance = remDist,
            remainingTime = remTime,
            etaText = eta
        )
    }

    private fun publishSimpleMode(mode: NavMode, iconKey: String, title: String, content: String) {
        val combined = "$title $content".trim()
        NavigationTelemetryHub.publish(
            PKG,
            NavigationTelemetry(
                mode = mode,
                maneuver = title.ifEmpty { mode.label },
                modeIconKey = iconKey,
                nextStepDistance = extractGroup(NEXT_STEP_DIST_REGEX, combined),
                remainingDistance = extractGroup(REMAINING_DIST_REGEX, combined),
                remainingTime = extractGroup(REMAINING_TIME_REGEX, combined),
                etaText = extractGroup(ETA_REGEX, combined)
            )
        )
    }

    // ── Utilities ─────────────────────────────────────────────────────────────────

    private fun resolveClass(cl: ClassLoader, name: String, optional: Boolean = false): Class<*>? {
        val c = H.cls(cl, name)
        if (c == null && !optional && loggedMisses.add("cls:$name")) {
            H.log(Log.INFO, TAG, "event=amap_lt_class_miss name=$name")
        }
        return c
    }

    private fun hookInterceptSafe(
        cls: Class<*>,
        methodName: String,
        id: String,
        onIntercept: (XposedInterface.Chain) -> Any?
    ): Int {
        return try {
            H.hookAll(cls, methodName, id, object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    return try {
                        onIntercept(chain)
                    } catch (_: Throwable) {
                        chain.proceed()
                    }
                }
            })
        } catch (t: Throwable) {
            if (loggedMisses.add("hook:${cls.name}.$methodName")) {
                H.log(Log.WARN, TAG, "event=amap_lt_hook_fail target=${cls.name}.$methodName", t)
            }
            0
        }
    }

    private fun isOppoFamilyBrand(): Boolean {
        val b = (Build.BRAND ?: "").lowercase(Locale.ROOT)
        return b == "oppo" || b == "oneplus" || b == "realme"
    }

    private fun invokeSupportCallback(cb: Any?, supported: Boolean): Boolean {
        if (cb == null) return false
        return try {
            val m = cb.javaClass.getMethod("onCallback", Boolean::class.javaPrimitiveType)
            m.invoke(cb, supported)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun isBusAodDevice(deviceObj: Any?, configObj: Any?): Boolean {
        val tagFromDev = (deviceObj?.let { H.getObjectField(it, "c") } as? String)?.trim().orEmpty()
        if (tagFromDev.equals("bus", ignoreCase = true)) return true
        val tagFromCfg = (configObj?.let { H.getObjectField(it, "c") } as? String)?.trim().orEmpty()
        return tagFromCfg.equals("bus", ignoreCase = true)
    }

    private fun notifyVirtualDeviceConnected(cl: ClassLoader, deviceObj: Any, fallbackName: String) {
        try {
            val devInfo = H.getObjectField(deviceObj, "a")
            val cbHelper = H.getObjectField(deviceObj, "b") ?: return
            val brand = (devInfo?.let { H.getObjectField(it, "b") } as? String).orEmpty()
            val name = (devInfo?.let { H.getObjectField(it, "a") } as? String).orEmpty().ifEmpty { fallbackName }
            val msg = try {
                val msgUtilCls = H.cls(cl, "com.amap.bundle.wearable.utils.MessageUtil")
                val m = msgUtilCls?.getMethod("a", String::class.java, String::class.java, String::class.java)
                m?.invoke(null, brand, name, "connect_success") as? String
            } catch (_: Throwable) {
                null
            } ?: "connect_success"
            val iface = H.cls(cl, "com.amap.bundle.wearable.connect.sdk.inter.IDevice") ?: return
            val onConnect = cbHelper.javaClass.getMethod(
                "onConnect",
                iface,
                Int::class.javaPrimitiveType,
                String::class.java
            )
            onConnect.invoke(cbHelper, deviceObj, 1, msg)
        } catch (_: Throwable) {
        }
    }

    private fun logDriveSampleThrottled(
        dataType: Int,
        stepDist: String,
        maneuver: String,
        nextTarget: String,
        remDist: String,
        remTime: String
    ) {
        val now = SystemClock.uptimeMillis()
        val prev = lastSampleLogAt.get()
        if (prev == 0L || now - prev >= 10_000L) {
            if (lastSampleLogAt.compareAndSet(prev, now)) {
                H.log(
                    Log.INFO,
                    TAG,
                    "event=amap_lt_drive_sample dt=$dataType step=$stepDist act=$maneuver road=$nextTarget rem=$remDist/$remTime"
                )
            }
        }
    }

    private fun hookAllSafe(
        cls: Class<*>,
        methodName: String,
        id: String,
        invokeAfter: Boolean = true,
        onCall: (Array<Any?>) -> Unit
    ): Int {
        return try {
            H.hookAll(cls, methodName, id, object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = if (invokeAfter) chain.proceed() else null
                    if (LiveActivityConfig.isEnabled()) {
                        try {
                            val args = chain.getArgs().toTypedArray()
                            onCall(args)
                        } catch (_: Throwable) {
                        }
                    }
                    return if (invokeAfter) result else chain.proceed()
                }
            })
        } catch (t: Throwable) {
            if (loggedMisses.add("hook:${cls.name}.$methodName")) {
                H.log(Log.WARN, TAG, "event=amap_lt_hook_fail target=${cls.name}.$methodName", t)
            }
            0
        }
    }

    private fun hookAllSafeWithThis(
        cls: Class<*>,
        methodName: String,
        id: String,
        onCall: (Any?, Array<Any?>) -> Unit
    ): Int {
        return try {
            H.hookAll(cls, methodName, id, object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    if (LiveActivityConfig.isEnabled()) {
                        try {
                            val args = chain.getArgs().toTypedArray()
                            onCall(chain.getThisObject(), args)
                        } catch (_: Throwable) {
                        }
                    }
                    return result
                }
            })
        } catch (t: Throwable) {
            if (loggedMisses.add("hook:${cls.name}.$methodName")) {
                H.log(Log.WARN, TAG, "event=amap_lt_hook_fail target=${cls.name}.$methodName", t)
            }
            0
        }
    }

    private fun clearIfMode(mode: NavMode) {
        val cur = NavigationTelemetryHub.latestFresh(PKG) ?: return
        if (cur.mode == mode) {
            NavigationTelemetryHub.clear(PKG)
        }
    }

    private fun hasActionableModeTelemetry(mode: NavMode): Boolean {
        val cur = NavigationTelemetryHub.latestFresh(PKG) ?: return false
        return cur.mode == mode && cur.hasActionableContent()
    }

    private fun hasActionableTransitTelemetry(): Boolean {
        val cur = NavigationTelemetryHub.latestFresh(PKG) ?: return false
        val isTransit = cur.mode == NavMode.BUS || cur.mode == NavMode.METRO || cur.mode == NavMode.MIXED
        return isTransit && cur.hasActionableContent()
    }

    private fun isGenericBoilerplate(text: String): Boolean {
        if (NEXT_STEP_DIST_REGEX.matcher(text).find()) return false
        if (REMAINING_DIST_REGEX.matcher(text).find()) return false
        if (REMAINING_TIME_REGEX.matcher(text).find()) return false
        if (ETA_REGEX.matcher(text).find()) return false
        if (ROAD_REGEX.matcher(text).find()) return false
        if (LIGHT_REGEX.matcher(text).find()) return false
        if (NEXT_STOP_REGEX.matcher(text).find()) return false
        if (REMAINING_STOPS_REGEX.matcher(text).find()) return false
        if (extractManeuver(text).isNotEmpty()) return false
        return text.contains("持续为您") || text.contains("正在为您") || text.contains("伴您出行") ||
            text.contains("正在导航") || text.contains("正在探测")
    }

    private fun isRouteChannelHint(id: String): Boolean {
        val lower = id.lowercase(Locale.ROOT)
        return lower.contains("car") || lower.contains("walk") || lower.contains("ride") ||
            lower.contains("bus") || lower.contains("cruise") || lower.contains("edog")
    }

    private fun extractChannelIdString(chObj: Any?): String {
        if (chObj == null) return ""
        val d = H.getObjectField(chObj, "d") as? String
        if (!d.isNullOrEmpty()) return d
        return chObj.toString()
    }

    private fun parseLaneJsonOrText(dataStr: String): String {
        val trimmed = dataStr.trim()
        return try {
            when {
                trimmed.startsWith("[") -> {
                    val arr = JSONArray(trimmed)
                    val recLanes = ArrayList<String>(4)
                    val allLanes = ArrayList<String>(4)
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val svg = item.optString("svgSrc", "").lowercase(Locale.ROOT)
                        val fill = item.optString("fillColor", "").trim()
                        val label = decodeLaneSvgLabel(svg)
                        if (label.isEmpty()) continue
                        if (!allLanes.contains(label)) allLanes.add(label)
                        val isActive = fill.isNotEmpty() && !fill.contains("gray", ignoreCase = true) &&
                            !fill.contains("disable", ignoreCase = true) && !fill.endsWith("66")
                        if (isActive && !recLanes.contains(label)) recLanes.add(label)
                    }
                    val chosen = if (recLanes.isNotEmpty()) recLanes else allLanes
                    if (chosen.isNotEmpty()) {
                        chosen.take(3).joinToString("/") + "车道"
                    } else {
                        extractGroup(LANE_REGEX, trimmed)
                    }
                }
                trimmed.startsWith("{") -> {
                    val jo = JSONObject(trimmed)
                    firstNonEmpty(
                        jo.optString("laneGuidance", ""),
                        jo.optString("laneText", ""),
                        jo.optString("desc", ""),
                        extractGroup(LANE_REGEX, trimmed)
                    )
                }
                else -> extractGroup(LANE_REGEX, trimmed)
            }
        } catch (_: Throwable) {
            extractGroup(LANE_REGEX, trimmed)
        }
    }

    private fun decodeLaneSvgLabel(svgLower: String): String {
        if (svgLower.isEmpty()) return ""
        return when {
            svgLower.contains("uturn") || svgLower.contains("turn_around") -> "掉头"
            svgLower.contains("bus") -> "公交"
            svgLower.contains("left") && svgLower.contains("front") -> "左转直行"
            svgLower.contains("right") && svgLower.contains("front") -> "右转直行"
            svgLower.contains("left") -> "左转"
            svgLower.contains("right") -> "右转"
            svgLower.contains("front") || svgLower.contains("straight") -> "直行"
            else -> ""
        }
    }

    private fun extractLightFromText(text: String): Pair<TrafficLightState, Int> {
        val cleaned = text.replace("红绿灯", " ")
        val m = LIGHT_REGEX.matcher(cleaned)
        if (m.find()) {
            val c = m.group(1) ?: ""
            val s = m.group(2)?.toIntOrNull() ?: -1
            val st = when {
                c.contains("红") -> TrafficLightState.RED
                c.contains("绿") -> TrafficLightState.GREEN
                c.contains("黄") -> TrafficLightState.YELLOW
                else -> TrafficLightState.NONE
            }
            return Pair(st, s)
        }
        return Pair(TrafficLightState.NONE, -1)
    }

    private fun extractManeuver(text: String): String = when {
        text.contains("左前方") -> "左前方"
        text.contains("右前方") -> "右前方"
        text.contains("左后方") -> "左转"
        text.contains("右后方") -> "右转"
        text.contains("左转") -> "左转"
        text.contains("右转") -> "右转"
        text.contains("掉头") -> "掉头"
        text.contains("环岛") -> "环岛"
        text.contains("直行") -> "直行"
        text.contains("到达") || text.contains("终点") -> "到达"
        else -> ""
    }

    private fun footRideIconToManeuver(icon: Int): String = when (icon) {
        2 -> "左转"
        3 -> "右转"
        4 -> "左前方"
        5 -> "右前方"
        6 -> "左转"
        7 -> "右转"
        8 -> "掉头"
        9 -> "直行"
        -6, -4 -> "到达"
        else -> ""
    }

    private fun maneuverToIconKey(maneuver: String, defaultKey: String): String = when {
        maneuver.contains("左") -> "left"
        maneuver.contains("右") -> "right"
        maneuver.contains("掉头") -> "uturn"
        maneuver.contains("环岛") -> "roundabout"
        maneuver.contains("直行") -> "straight"
        maneuver.contains("到达") || maneuver.contains("终点") -> "arrive"
        else -> defaultKey
    }

    private fun extractGroup(pattern: Pattern, text: String): String {
        if (text.isEmpty()) return ""
        val m = pattern.matcher(text)
        return if (m.find()) (m.group(1) ?: "").trim() else ""
    }

    private fun formatOptionalDist(jo: JSONObject, vararg keys: String): String {
        for (k in keys) {
            if (!jo.has(k)) continue
            val raw = jo.opt(k) ?: continue
            if (raw is Number) {
                val v = raw.toInt()
                if (v > 0) return formatMeters(v)
            } else {
                val s = raw.toString().trim()
                if (s.isNotEmpty()) {
                    val num = s.toIntOrNull()
                    return if (num != null && num > 0) formatMeters(num) else s
                }
            }
        }
        return ""
    }

    private fun formatOptionalTime(jo: JSONObject, vararg keys: String): String {
        for (k in keys) {
            if (!jo.has(k)) continue
            val raw = jo.opt(k) ?: continue
            if (raw is Number) {
                val v = raw.toInt()
                if (v > 0) return formatSeconds(v)
            } else {
                val s = raw.toString().trim()
                if (s.isNotEmpty()) {
                    val num = s.toIntOrNull()
                    return if (num != null && num > 0) formatSeconds(num) else s
                }
            }
        }
        return ""
    }

    internal fun formatMeters(meters: Int): String {
        return if (meters >= 1000) {
            String.format(Locale.US, "%.1f公里", meters.toDouble() / 1000.0)
        } else {
            "${meters}米"
        }
    }

    private fun formatSeconds(seconds: Int): String {
        if (seconds <= 0) return ""
        var rem = seconds
        val sb = StringBuilder()
        if (rem > 3540) {
            sb.append(rem / 3600).append("小时")
            rem %= 3600
        }
        val mins = kotlin.math.ceil(rem.toDouble() / 60.0).toInt().coerceAtLeast(1)
        sb.append(mins).append("分钟")
        return sb.toString()
    }

    private fun positiveInt(vararg vals: Int): Int {
        for (v in vals) {
            if (v > 0) return v
        }
        return -1
    }

    private fun firstNonEmpty(vararg candidates: String?): String {
        for (c in candidates) {
            if (!c.isNullOrBlank()) return c.trim()
        }
        return ""
    }
}
