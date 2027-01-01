package org.navkit.core

import android.app.Notification
import android.os.Build
import android.os.Bundle
import android.widget.RemoteViews
import java.lang.reflect.Field
import java.util.Locale
import java.util.regex.Pattern

/**
 * Pure, deterministic parser classifying ongoing host map notifications into structured
 * [NavigationState] models across standard extras, [Notification.tickerText],
 * channel/category metadata, [RemoteViews] text actions, and optional [NavigationTelemetry] fusion.
 */
class NavigationNotificationParser private constructor() {

    data class NavigationState @JvmOverloads constructor(
        @JvmField val title: String,
        @JvmField val detail: String,
        @JvmField val chipText: String,
        @JvmField val progressPercent: Int,
        @JvmField val indeterminate: Boolean,
        @JvmField val modeIconKey: String,
        @JvmField val subContent: String = "",
        @JvmField val mode: NavMode = NavMode.UNKNOWN,
        @JvmField val stage: TransitStage = TransitStage.NONE,
        @JvmField val trafficLightState: TrafficLightState = TrafficLightState.NONE,
        @JvmField val trafficLightSeconds: Int = -1,
        @JvmField val laneGuidance: String = "",
        @JvmField val remainingStops: Int = -1,
        @JvmField val alightingReminder: Boolean = false,
        @JvmField val accentColorHex: String = COLOR_BLUE,
        @JvmField val route: String = "",
        @JvmField val compactRoute: String = "",
        @JvmField val sourceName: String = ""
    )

    companion object {
        const val MAX_CHIP_LENGTH = 10

        const val COLOR_BLUE = "#1A73E8"
        const val COLOR_GREEN = "#0F9D58"
        const val COLOR_RED = "#D93025"
        const val COLOR_AMBER = "#F29900"
        const val COLOR_TEAL = "#00897B"

        private val NAV_CHANNEL_HINTS = arrayOf(
            "navi", "nav", "navigation", "route", "guide", "cruise", "drive", "car",
            "bus", "subway", "transit", "taxi", "ride", "trip", "order", "travel",
            "commute", "traffic", "light", "share", "remind", "foot", "walk", "bike",
            "cycle", "truck", "motor", "common_channel",
            "导航", "巡航", "驾车", "公交", "地铁", "打车", "出行", "行程", "路况", "提醒", "位置"
        )

        private val EXCLUDE_CHANNEL_HINTS = arrayOf(
            "download", "push", "promo", "ad_", "_ad", "keepalive", "alive",
            "daemon", "update", "upgrade", "splash", "marketing", "redpacket",
            "screenrecord", "record_screen"
        )

        private val NAV_TEXT_CUES = arrayOf(
            // Core navigation & turns
            "导航", "左转", "右转", "左前方", "右前方", "掉头", "直行", "环岛",
            "出口", "进入", "驶入", "前方", "到达", "终点", "剩余", "公里", "分钟",
            // Driving, truck, moto, cruise, traffic lights, radar
            "驾车", "开车", "行车", "货车", "摩托", "电动车", "巡航", "限速",
            "车道", "高架", "隧道", "高速", "服务区", "收费站", "电子眼", "电子狗",
            "红绿灯", "绿灯", "红灯", "黄灯", "读秒", "路况", "拥堵", "违章", "测速", "拍照", "探测",
            // Walking, cycling, running
            "步行", "骑行", "骑手", "电动自行车", "电单车", "运动记录",
            // Bus, metro, transit, commute
            "公交", "地铁", "换乘", "上车", "下车", "发车", "到站", "上车提醒",
            "下车提醒", "到站提醒", "实时公交", "候车", "乘车", "站台", "车厢", "通勤", "伴您出行",
            // Taxi, ride-hailing, hitch, designated driver
            "打车", "网约车", "快车", "专车", "出租车", "顺风车", "代驾", "司机",
            "接驾", "接单", "上车点", "车牌", "师傅", "行程中", "叫车", "拼车", "距您",
            // Location sharing
            "位置共享", "共享位置"
        )

        private val EXCLUDE_TEXT_CUES = arrayOf(
            "正在下载", "下载中", "开始下载", "离线地图下载", "语音包下载", "检查更新", "版本更新",
            "安装包", "保活", "正在运行以保持", "领现金", "优惠券", "打车券",
            "红包", "签到", "广告", "活动推荐", "推荐活动", "屏幕录制", "录屏",
            "download", "updating"
        )

        private val DIST_OR_ETA_REGEX = Pattern.compile(
            "(\\d+(?:\\.\\d+)?\\s*(?:公里|km|米|m|分钟|min|小时|h|站|秒))",
            Pattern.CASE_INSENSITIVE
        )

        private val NEXT_STEP_DIST_REGEX = Pattern.compile(
            "(?:前方|距离|距)?\\s*(\\d+(?:\\.\\d+)?\\s*(?:公里|km|米|m))\\s*(?:左转|右转|左前方|右前方|掉头|直行|环岛|进入|驶入|到达|至)",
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

        private val ETA_TIME_REGEX = Pattern.compile(
            "(?:预计)?\\s*(\\d{1,2}:\\d{2})\\s*到达"
        )

        private val NEXT_ROAD_REGEX = Pattern.compile(
            "(?:进入|沿|驶入|转入|去往)\\s*([\\u4e00-\\u9fa5A-Za-z0-9·_-]{2,16})"
        )

        private val TRAFFIC_LIGHT_REGEX = Pattern.compile(
            "(红灯|绿灯|黄灯)\\s*(?:倒计时)?\\s*(\\d{1,3})\\s*秒"
        )

        private val LANE_GUIDANCE_REGEX = Pattern.compile(
            "(?:推荐|建议|请走)?\\s*([最左右直行掉头转前侧并主辅公交潮汐可变专用、/+]+车道(?:\\([^)]+\\))?)"
        )

        private val REMAINING_STOPS_REGEX = Pattern.compile(
            "(?:剩余|还有|距下车站(?:还有)?|剩)\\s*(\\d{1,2})\\s*站"
        )

        private val LINE_NAME_REGEX = Pattern.compile(
            "(地铁\\s*\\d+号线|\\d+号线|\\d+路(?:快车|区间|夜)?|[A-Za-z]?\\d+路|BRT\\d*号线|轻轨\\d*号线)"
        )

        private val NEXT_STOP_REGEX = Pattern.compile(
            "(?:下一站|下站)[:：·\\s]*([\\u4e00-\\u9fa5A-Za-z0-9()（）]{2,18}?)(?=[\\s·,，。]|$|(?:后下车|剩余|还有))"
        )

        private val TARGET_STOP_REGEX = Pattern.compile(
            "(?:步行至|骑行至|前往|在|下车站[:：]?|即将到达)\\s*([\\u4e00-\\u9fa5A-Za-z0-9()（）]{2,18}?站)(?=[\\s·,，。]|$|上车|下车|换乘)"
        )

        private val ARRIVAL_COUNTDOWN_REGEX = Pattern.compile(
            "(即将到站|即将进站|车已到站|距本站\\s*\\d+\\s*站|预计\\s*\\d+\\s*分钟到站|\\d+\\s*站\\s*[·\\s]*\\d+\\s*分钟)"
        )

        private val BOILERPLATE_PREFIXES = arrayOf(
            "高德地图持续为您", "高德地图正在为您", "高德地图",
            "百度地图伴您", "百度地图正在为您", "百度地图",
            "腾讯地图持续为您提供", "腾讯地图正在为您", "腾讯地图导航", "腾讯地图",
            "持续为您提供", "正在为您", "持续为您", "正在进行", "正在实时", "已为您开启", "已开启"
        )

        private val BOILERPLATE_EXACT_FRAGMENTS = arrayOf(
            "正在为您驾车导航", "正在为您步行导航", "正在为您骑行导航", "正在为您导航",
            "持续为您提供公交导航服务", "持续为您提供导航服务", "持续为您提供步行导航服务",
            "持续为您提供骑行导航服务", "持续为您导航", "正在导航", "伴您出行", "实时公交下车提醒",
            "将提前1站和下车时提醒您", "提前1站和下车时提醒您",
            "将在每次地铁到站时提醒您", "实时探测红绿灯", "等灯不焦虑",
            "实时探测红绿灯和路况", "导航中"
        )

        private val ACTIVE_NAV_CHANNELS = setOf(
            "navi", "route_channel_id", "com.baidu.baidumap.bus",
            "com.baidu.baidumap.mipush.carguide", "tencent_map_xiaomi_island"
        )

        private val PERCENT_REGEX = Pattern.compile("(\\d{1,3})\\s*%")
        private val EBIKE_MODE = Pattern.compile(
            "(?:^|正在为您|已开启|[ ·：])(?:电动自行车|电动车|电单车)(?:骑行|导航|路线|出行|模式|\\s*\\d|$)"
        )
        private val WHITESPACE_REGEX = Pattern.compile("\\s+")

        @JvmStatic
        @JvmOverloads
        fun parse(
            notification: Notification?,
            fromForegroundService: Boolean = false,
            telemetry: NavigationTelemetry? = null
        ): NavigationState? {
            if (notification == null) return null
            if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return null

            val category = notification.category
            if (Notification.CATEGORY_PROMO == category ||
                Notification.CATEGORY_RECOMMENDATION == category
            ) {
                return null
            }

            val isPersistentFlag = fromForegroundService ||
                (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
                (notification.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0 ||
                (notification.flags and Notification.FLAG_NO_CLEAR) != 0
            val isLiveCategory = Notification.CATEGORY_NAVIGATION == category ||
                Notification.CATEGORY_TRANSPORT == category ||
                Notification.CATEGORY_STATUS == category ||
                Notification.CATEGORY_STOPWATCH == category
            val hasHostFocusParam = try {
                !notification.extras?.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM).isNullOrBlank()
            } catch (_: Throwable) {
                false
            }
            val channelId = if (Build.VERSION.SDK_INT >= 26) {
                try {
                    notification.channelId ?: ""
                } catch (_: Throwable) {
                    ""
                }
            } else {
                ""
            }
            val channelLower = channelId.lowercase(Locale.ROOT)
            for (bad in EXCLUDE_CHANNEL_HINTS) {
                if (channelLower.contains(bad)) return null
            }

            val isActiveNavChannel = ACTIVE_NAV_CHANNELS.contains(channelLower)
            if (!isPersistentFlag && !isLiveCategory && !hasHostFocusParam && !isActiveNavChannel) return null

            val extras: Bundle? = notification.extras
            val extraTitle = charSeq(extras, Notification.EXTRA_TITLE)
            val extraText = charSeq(extras, Notification.EXTRA_TEXT)
            val extraBig = charSeq(extras, Notification.EXTRA_BIG_TEXT)
            val extraSub = charSeq(extras, Notification.EXTRA_SUB_TEXT)
            val ticker = clean(notification.tickerText)
            val rvTexts = extractRemoteViewsTexts(notification)

            val allLines = ArrayList<String>(8)
            addUnique(allLines, extraTitle)
            addUnique(allLines, extraText)
            addUnique(allLines, extraBig)
            addUnique(allLines, extraSub)
            addUnique(allLines, ticker)
            for (line in rvTexts) addUnique(allLines, line)

            if (allLines.isEmpty()) return null

            val combined = allLines.joinToString(" ")
            val combinedLower = combined.lowercase(Locale.ROOT)
            for (bad in EXCLUDE_TEXT_CUES) {
                if (combinedLower.contains(bad)) return null
            }
            if (Notification.CATEGORY_PROGRESS == category &&
                (combinedLower.contains("下载") || combinedLower.contains("更新") || combinedLower.contains("安装"))
            ) {
                return null
            }

            val isNavCategory = Notification.CATEGORY_NAVIGATION == category ||
                Notification.CATEGORY_TRANSPORT == category
            val isAmapNavigating = try {
                extras?.getBoolean("com.autonavi.minimap.navigating", false) == true
            } catch (_: Throwable) {
                false
            }
            val isNavChannel = NAV_CHANNEL_HINTS.any { channelLower.contains(it) }
            val hasNavCue = NAV_TEXT_CUES.any { combined.contains(it) } ||
                DIST_OR_ETA_REGEX.matcher(combined).find()

            if (!isNavCategory && !isAmapNavigating && !isNavChannel && !hasNavCue) {
                return null
            }
            if (!isPersistentFlag && !isAmapNavigating && !hasNavCue) {
                return null
            }
            if (!isPersistentFlag && !isLiveCategory && !hasHostFocusParam && isActiveNavChannel) {
                val hasOngoingNavPhrase = combined.contains("持续为您提供") ||
                    combined.contains("正在为您") ||
                    combined.contains("持续为您导航") ||
                    combined.contains("下车提醒") ||
                    combined.contains("上车提醒") ||
                    combined.contains("导航中")
                if (!hasOngoingNavPhrase) return null
            }
            if (!isAmapNavigating && !hasNavCue &&
                (combined.contains("后台运行") || combined.contains("定位服务") || combined.contains("小组件正在为您服务"))
            ) {
                return null
            }

            val rawTitle = firstNonEmpty(extraTitle, rvTexts.getOrNull(0), ticker, extraText, "正在导航")
            val rawDetail = firstNonEmpty(
                extraBig,
                extraText.takeIf { it != rawTitle },
                rvTexts.firstOrNull { it != rawTitle },
                extraSub,
                ticker.takeIf { it != rawTitle },
                rawTitle
            )

            val (rawProgress, indeterminate) = extractProgress(extras, combined)

            // 1) Parse structured signals directly from notification text
            val detectedMode = detectNavMode(combined, channelLower)
            // "前方 120 米右转" is not evidence of a car when a live walking/bike fix exists.
            val notifMode = if (detectedMode == NavMode.DRIVING && telemetry != null &&
                (telemetry.mode == NavMode.WALKING || telemetry.mode == NavMode.CYCLING ||
                    telemetry.mode == NavMode.EBIKE) &&
                !combined.contains("驾车") && !combined.contains("开车") && !combined.contains("车道") &&
                !channelLower.contains("drive") && !channelLower.contains("carguide")) telemetry.mode else detectedMode
            val notifStage = detectTransitStage(combined, notifMode)
            val (notifLightState, notifLightSec) = extractTrafficLight(combined)
            val notifLane = extractGroup(LANE_GUIDANCE_REGEX, combined)
            val notifStops = extractGroup(REMAINING_STOPS_REGEX, combined).toIntOrNull() ?: -1
            val notifAlighting = detectAlightingReminder(combined, notifStops)
            val notifLine = extractGroup(LINE_NAME_REGEX, combined)
            val notifNextStop = extractGroup(NEXT_STOP_REGEX, combined)
            val notifTargetStop = extractGroup(TARGET_STOP_REGEX, combined)
            val notifArrival = extractGroup(ARRIVAL_COUNTDOWN_REGEX, combined)
            val notifManeuver = extractManeuver(combined)
            val notifNextStepDist = extractGroup(NEXT_STEP_DIST_REGEX, combined)
            val notifNextRoad = extractGroup(NEXT_ROAD_REGEX, combined)
            val notifRemDist = extractGroup(REMAINING_DIST_REGEX, combined)
            val notifRemTime = extractGroup(REMAINING_TIME_REGEX, combined)
            val notifEta = extractGroup(ETA_TIME_REGEX, combined)
            val notifTransfer = if (notifStage == TransitStage.TRANSFER) {
                if (notifLine.isNotEmpty()) "换乘$notifLine" else "请按指引站内换乘"
            } else {
                ""
            }
            val notifIcon = detectModeIconKey(combined, notifMode, notifStage, notifLightState)

            // 2) Apply mode-mismatch guard before fusing with vendor telemetry
            val leg = telemetry?.let { it.legs.getOrNull(it.currentLeg) }
            val tel = if (telemetry != null && (isModeCompatible(notifMode, telemetry.mode, telemetry.stage) ||
                leg?.mode == notifMode && telemetry.mode == NavMode.MIXED)) {
                telemetry
            } else {
                null
            }

            val isBoilerplate = isBoilerplateNotification(rawTitle, rawDetail)

            // 3) Fuse fields
            val mode = if (tel?.mode == NavMode.MIXED && leg != null) NavMode.MIXED
                else resolveFusedMode(notifMode, tel, isBoilerplate)
            val connector = NavigationPresentation.connectorMode(
                if (tel != null && leg != null) leg.mode else when {
                    combined.contains("电动车") || combined.contains("电单车") ||
                        combined.contains("电动自行车") -> NavMode.EBIKE
                    combined.contains("骑行") -> NavMode.CYCLING
                    else -> NavMode.WALKING
                }
            )
            val stage = if (tel != null && tel.stage != TransitStage.NONE &&
                (notifStage == TransitStage.NONE || isBoilerplate || isTransitMode(mode))
            ) {
                tel.stage
            } else {
                notifStage
            }
            val lightState = if (tel != null && tel.trafficLightState != TrafficLightState.NONE) {
                tel.trafficLightState
            } else {
                notifLightState
            }
            val lightSeconds = if (tel != null && tel.trafficLightSeconds >= 0) {
                tel.trafficLightSeconds
            } else {
                notifLightSec
            }
            val lane = firstNonEmpty(notifLane, tel?.laneGuidance)
            val remStops = when {
                tel != null && tel.remainingStops >= 0 -> tel.remainingStops
                isBoilerplate -> -1
                else -> notifStops
            }
            val stageAllowsAlighting = stage == TransitStage.RIDING_TRANSIT ||
                stage == TransitStage.TRANSFER ||
                stage == TransitStage.ARRIVED ||
                stage == TransitStage.NONE
            val alighting = stageAllowsAlighting && (
                (tel?.alightingReminder == true) ||
                (!isBoilerplate && notifAlighting) ||
                (stage == TransitStage.RIDING_TRANSIT && remStops in 0..1)
            )
            val progress = when {
                rawProgress >= 0 -> rawProgress
                tel != null && tel.progressPercent >= 0 -> tel.progressPercent
                else -> -1
            }

            val lineName = firstNonEmpty(tel?.lineName, notifLine)
            val nextStop = firstNonEmpty(tel?.nextStop, notifNextStop)
            val targetStop = firstNonEmpty(tel?.targetStop, notifTargetStop)
            val arrivalText = firstNonEmpty(tel?.arrivalCountdownText, notifArrival)
            val transferText = firstNonEmpty(tel?.transferGuidance, notifTransfer)
            val maneuver = firstNonEmpty(notifManeuver, tel?.maneuver)
            val nextDist = firstNonEmpty(notifNextStepDist, tel?.nextStepDistance)
            val nextRoad = firstNonEmpty(notifNextRoad, tel?.nextRoadName)
            val remDist = firstNonEmpty(notifRemDist, tel?.remainingDistance)
            val remTime = firstNonEmpty(notifRemTime, tel?.remainingTime)
            val eta = firstNonEmpty(notifEta, tel?.etaText)

            val modeIconKey = when {
                stage == TransitStage.WALK_TO_STATION || stage == TransitStage.WALK_TO_DESTINATION ->
                    NavigationPresentation.connectorIcon(connector)
                stage == TransitStage.RIDING_TRANSIT && tel != null &&
                    (leg?.mode == NavMode.METRO || tel.modeIconKey == "metro") -> "metro"
                else -> resolveModeIconKey(
                    notifIcon = notifIcon,
                    tel = tel,
                    mode = mode,
                    stage = stage,
                    maneuver = maneuver,
                    lightState = lightState,
                    isBoilerplate = isBoilerplate
                )
            }
            val accentColor = resolveAccentColor(mode, stage, lightState, alighting)

            val (finalTitle, finalDetail, subContent) = buildDisplayStrings(
                rawTitle = rawTitle,
                rawDetail = rawDetail,
                extraSub = extraSub,
                isBoilerplate = isBoilerplate,
                tel = tel,
                mode = mode,
                stage = stage,
                maneuver = maneuver,
                nextDist = nextDist,
                nextRoad = nextRoad,
                remDist = remDist,
                remTime = remTime,
                eta = eta,
                lightState = lightState,
                lightSeconds = lightSeconds,
                lane = lane,
                lineName = lineName,
                nextStop = nextStop,
                targetStop = targetStop,
                remStops = remStops,
                arrivalText = arrivalText,
                alighting = alighting,
                transferText = transferText,
                connector = connector
            )

            val chipText = buildRichChipText(
                title = finalTitle,
                detail = finalDetail,
                subText = subContent.ifEmpty { extraSub },
                ticker = ticker,
                mode = mode,
                stage = stage,
                maneuver = maneuver,
                nextDist = nextDist,
                lightState = lightState,
                lightSeconds = lightSeconds,
                lineName = lineName,
                remStops = remStops,
                arrivalText = arrivalText,
                alighting = alighting,
                connector = connector
            )

            val legs = tel?.legs.orEmpty()
            val index = tel?.currentLeg ?: -1
            return NavigationState(
                title = finalTitle,
                detail = finalDetail,
                chipText = chipText,
                progressPercent = progress,
                indeterminate = indeterminate,
                modeIconKey = modeIconKey,
                subContent = subContent,
                mode = mode,
                stage = stage,
                trafficLightState = lightState,
                trafficLightSeconds = lightSeconds,
                laneGuidance = lane,
                remainingStops = remStops,
                alightingReminder = alighting,
                accentColorHex = accentColor,
                route = NavigationPresentation.routeText(legs, index, 26),
                compactRoute = NavigationPresentation.routeText(legs, index, 14)
            )
        }

        private fun isModeCompatible(
            notifMode: NavMode,
            telMode: NavMode,
            telStage: TransitStage
        ): Boolean {
            if (notifMode == NavMode.UNKNOWN || telMode == NavMode.UNKNOWN) return true
            if (notifMode == telMode) return true
            if ((notifMode == NavMode.CYCLING || notifMode == NavMode.EBIKE) &&
                (telMode == NavMode.CYCLING || telMode == NavMode.EBIKE)) return true
            if ((notifMode == NavMode.DRIVING && telMode == NavMode.CRUISE) ||
                (notifMode == NavMode.CRUISE && telMode == NavMode.DRIVING)
            ) {
                return true
            }
            if ((notifMode == NavMode.BUS || notifMode == NavMode.METRO) &&
                (telMode == NavMode.BUS || telMode == NavMode.METRO || telMode == NavMode.MIXED)
            ) {
                return true
            }
            if (notifMode == NavMode.MIXED && (telMode == NavMode.BUS || telMode == NavMode.METRO)) {
                return true
            }
            if (notifMode == NavMode.WALKING && telMode == NavMode.MIXED &&
                (telStage == TransitStage.WALK_TO_STATION || telStage == TransitStage.WALK_TO_DESTINATION)
            ) {
                return true
            }
            return false
        }

        private fun isTransitMode(mode: NavMode): Boolean {
            return mode == NavMode.BUS || mode == NavMode.METRO || mode == NavMode.MIXED
        }

        private fun resolveFusedMode(
            notifMode: NavMode,
            tel: NavigationTelemetry?,
            isBoilerplate: Boolean
        ): NavMode {
            if (tel == null || tel.mode == NavMode.UNKNOWN) return notifMode
            if (tel.mode == NavMode.EBIKE || notifMode == NavMode.EBIKE) return NavMode.EBIKE
            if (notifMode == NavMode.UNKNOWN || isBoilerplate) return tel.mode
            if (tel.mode == NavMode.MIXED && (notifMode == NavMode.BUS || notifMode == NavMode.METRO || notifMode == NavMode.WALKING)) {
                return NavMode.MIXED
            }
            if (notifMode == NavMode.CRUISE && tel.mode == NavMode.DRIVING && tel.maneuver.isNotEmpty()) {
                return NavMode.DRIVING
            }
            return notifMode
        }

        private fun isBoilerplateNotification(title: String, detail: String): Boolean {
            val merged = "$title $detail"
            // Explicit static foreground service announcements (even if they contain "1站")
            if (merged.contains("将提前1站和下车时提醒您") ||
                merged.contains("提前1站和下车时提醒您") ||
                merged.contains("将在每次地铁到站时提醒您")
            ) {
                return true
            }
            if (DIST_OR_ETA_REGEX.matcher(merged).find()) return false
            if (extractManeuver(merged).isNotEmpty()) return false
            if (NEXT_ROAD_REGEX.matcher(merged).find()) return false
            if (TRAFFIC_LIGHT_REGEX.matcher(merged).find()) return false
            if (NEXT_STOP_REGEX.matcher(merged).find()) return false
            if (REMAINING_STOPS_REGEX.matcher(merged).find()) return false

            val strippedTitle = stripBoilerplate(title)
            val strippedDetail = stripBoilerplate(detail)
            val titleBoiler = strippedTitle.isEmpty() ||
                BOILERPLATE_PREFIXES.any { title.startsWith(it) } ||
                BOILERPLATE_EXACT_FRAGMENTS.any { title.contains(it) }
            val detailBoiler = strippedDetail.isEmpty() ||
                BOILERPLATE_EXACT_FRAGMENTS.any { detail.contains(it) } ||
                detail == title
            return titleBoiler && detailBoiler
        }

        private fun buildDisplayStrings(
            rawTitle: String,
            rawDetail: String,
            extraSub: String,
            isBoilerplate: Boolean,
            tel: NavigationTelemetry?,
            mode: NavMode,
            stage: TransitStage,
            maneuver: String,
            nextDist: String,
            nextRoad: String,
            remDist: String,
            remTime: String,
            eta: String,
            lightState: TrafficLightState,
            lightSeconds: Int,
            lane: String,
            lineName: String,
            nextStop: String,
            targetStop: String,
            remStops: Int,
            arrivalText: String,
            alighting: Boolean,
            transferText: String,
            connector: NavMode
        ): Triple<String, String, String> {
            val hasTelContent = tel != null && tel.hasActionableContent()
            val lightSummary = formatTrafficLightSummary(lightState, lightSeconds)
            val remSummary = listOfNotNull(
                remDist.takeIf { it.isNotEmpty() }?.let { "剩余$it" },
                remTime.takeIf { it.isNotEmpty() },
                eta.takeIf { it.isNotEmpty() }
            ).joinToString(" · ")

            val subParts = ArrayList<String>(3)
            if (lightSummary.isNotEmpty()) subParts.add(lightSummary)
            if (lane.isNotEmpty()) subParts.add(lane)

            if (stage != TransitStage.NONE) {
                val stageTitle = when (stage) {
                    TransitStage.WALK_TO_STATION -> buildString {
                        append(connector.label)
                        if (nextDist.isNotEmpty()) append(nextDist)
                        if (targetStop.isNotEmpty()) append("至").append(targetStop)
                        else append("前往乘车站")
                    }
                    TransitStage.WAITING_ARRIVAL -> buildString {
                        append(lineName.ifEmpty { mode.label })
                        append(" · ")
                        append(arrivalText.ifEmpty { "候车中" })
                    }
                    TransitStage.RIDING_TRANSIT -> when {
                        alighting && targetStop.isNotEmpty() -> "即将到达 $targetStop，准备下车"
                        alighting -> "即将到站，请准备下车"
                        lineName.isNotEmpty() && nextStop.isNotEmpty() -> "$lineName · 下一站 $nextStop"
                        nextStop.isNotEmpty() -> "下一站 $nextStop"
                        lineName.isNotEmpty() -> "正在乘坐 $lineName"
                        else -> rawTitle
                    }
                    TransitStage.TRANSFER -> when {
                        transferText.isNotEmpty() -> transferText
                        lineName.isNotEmpty() -> "换乘 $lineName"
                        else -> "准备换乘"
                    }
                    TransitStage.WALK_TO_DESTINATION -> buildString {
                        append("出站").append(connector.label)
                        if (nextDist.isNotEmpty()) append(nextDist)
                        append("至终点")
                    }
                    TransitStage.ARRIVED -> "已到达目的地"
                    TransitStage.NONE -> rawTitle
                }

                val stageDetail = when (stage) {
                    TransitStage.WALK_TO_STATION -> listOfNotNull(
                        lineName.takeIf { it.isNotEmpty() }?.let { "乘坐$it" },
                        remSummary.takeIf { it.isNotEmpty() }
                    ).joinToString(" · ").ifEmpty { rawDetail }
                    TransitStage.WAITING_ARRIVAL -> listOfNotNull(
                        targetStop.takeIf { it.isNotEmpty() }?.let { "${it}上车" },
                        arrivalText.takeIf { it.isNotEmpty() },
                        remTime.takeIf { it.isNotEmpty() }
                    ).joinToString(" · ").ifEmpty { rawDetail }
                    TransitStage.RIDING_TRANSIT -> listOfNotNull(
                        lineName.takeIf { it.isNotEmpty() && !stageTitle.contains(it) },
                        if (remStops >= 0) "剩余${remStops}站" else null,
                        targetStop.takeIf { it.isNotEmpty() }?.let { "${it}下车" }
                    ).joinToString(" · ").ifEmpty { rawDetail }
                    TransitStage.TRANSFER -> listOfNotNull(
                        targetStop.takeIf { it.isNotEmpty() }?.let { "前往$it" },
                        remSummary.takeIf { it.isNotEmpty() }
                    ).joinToString(" · ").ifEmpty { rawDetail }
                    TransitStage.WALK_TO_DESTINATION -> remSummary.ifEmpty { rawDetail }
                    TransitStage.ARRIVED -> remSummary.ifEmpty { "行程结束" }
                    TransitStage.NONE -> rawDetail
                }

                val stageSub = when (stage) {
                    TransitStage.RIDING_TRANSIT -> listOfNotNull(
                        if (alighting) "下车提醒" else null,
                        remSummary.takeIf { it.isNotEmpty() },
                        extraSub.takeIf { it.isNotEmpty() && it != stageDetail }
                    ).joinToString(" · ")
                    TransitStage.TRANSFER -> listOfNotNull(
                        "站内换乘",
                        remSummary.takeIf { it.isNotEmpty() }
                    ).joinToString(" · ")
                    else -> listOfNotNull(
                        remSummary.takeIf { it.isNotEmpty() && !stageDetail.contains(it) },
                        eta.takeIf { it.isNotEmpty() && !stageDetail.contains(it) },
                        extraSub.takeIf { it.isNotEmpty() && it != stageDetail }
                    ).joinToString(" · ")
                }

                val finalTitle = if (isBoilerplate || hasTelContent) stageTitle else rawTitle
                val finalDetail = if (isBoilerplate || hasTelContent) stageDetail else rawDetail
                return Triple(finalTitle, finalDetail, stageSub)
            }

            if (isBoilerplate && hasTelContent) {
                val builtTitle = buildString {
                    val isConnector = maneuver == "进入" || maneuver == "沿" ||
                        maneuver == "驶入" || maneuver == "转入" ||
                        maneuver == "去往" || maneuver == "至"
                    if (nextDist.isNotEmpty() && maneuver.isNotEmpty()) {
                        append(nextDist)
                        if (isConnector) {
                            append(" ").append(maneuver)
                            if (nextRoad.isNotEmpty()) append(nextRoad)
                        } else {
                            append(maneuver)
                            if (nextRoad.isNotEmpty()) append("进入").append(nextRoad)
                        }
                    } else if (maneuver.isNotEmpty()) {
                        append(maneuver)
                        if (nextRoad.isNotEmpty()) {
                            if (!isConnector) append("进入")
                            append(nextRoad)
                        }
                    } else if (lightSummary.isNotEmpty()) {
                        append(lightSummary)
                        if (nextRoad.isNotEmpty()) append(" · ").append(nextRoad)
                    } else if (nextRoad.isNotEmpty()) {
                        append("沿").append(nextRoad).append(when (mode) {
                            NavMode.WALKING -> "步行"
                            NavMode.CYCLING, NavMode.EBIKE -> "骑行"
                            else -> "行驶"
                        })
                    } else {
                        append(mode.label).append("导航中")
                    }
                }
                val builtDetail = remSummary.ifEmpty {
                    if (subParts.isNotEmpty()) subParts.joinToString(" · ") else rawDetail
                }
                if (subParts.isEmpty() && eta.isNotEmpty() && !builtDetail.contains(eta)) {
                    subParts.add(eta)
                }
                return Triple(builtTitle, builtDetail, subParts.joinToString(" · "))
            }

            // Rich notification: keep primary title/detail, enrich subContent with telemetry
            if (remSummary.isNotEmpty() && !rawDetail.contains(remSummary) &&
                (remDist.isEmpty() || !rawDetail.contains(remDist))
            ) {
                subParts.add(remSummary)
            } else if (subParts.isEmpty() && eta.isNotEmpty() && !rawDetail.contains(eta)) {
                subParts.add(eta)
            } else if (subParts.isEmpty() && extraSub.isNotEmpty() && extraSub != rawDetail) {
                subParts.add(extraSub)
            }
            return Triple(rawTitle, rawDetail, subParts.joinToString(" · "))
        }

        private fun formatTrafficLightSummary(state: TrafficLightState, seconds: Int): String {
            return when (state) {
                TrafficLightState.RED -> if (seconds >= 0) "红灯 ${seconds}秒" else "前方红灯"
                TrafficLightState.GREEN -> if (seconds >= 0) "绿灯 ${seconds}秒" else "前方绿灯"
                TrafficLightState.YELLOW -> if (seconds >= 0) "黄灯 ${seconds}秒" else "前方黄灯"
                TrafficLightState.NONE -> ""
            }
        }

        private fun resolveModeIconKey(
            notifIcon: String,
            tel: NavigationTelemetry?,
            mode: NavMode,
            stage: TransitStage,
            maneuver: String,
            lightState: TrafficLightState,
            isBoilerplate: Boolean
        ): String {
            if (stage != TransitStage.NONE) {
                return when (stage) {
                    TransitStage.WALK_TO_STATION, TransitStage.WALK_TO_DESTINATION -> "walk"
                    TransitStage.WAITING_ARRIVAL -> "wait"
                    TransitStage.TRANSFER -> "transfer"
                    TransitStage.ARRIVED -> "arrive"
                    TransitStage.RIDING_TRANSIT, TransitStage.NONE -> when (mode) {
                        NavMode.METRO -> "metro"
                        else -> "bus"
                    }
                }
            }
            if (maneuver.isEmpty() && lightState != TrafficLightState.NONE) {
                return when (lightState) {
                    TrafficLightState.RED -> "light_red"
                    TrafficLightState.GREEN -> "light_green"
                    TrafficLightState.YELLOW -> "light_yellow"
                    TrafficLightState.NONE -> notifIcon
                }
            }
            if (isBoilerplate && tel != null && tel.modeIconKey.isNotEmpty() && tel.modeIconKey != "nav") {
                return tel.modeIconKey
            }
            if (notifIcon != "nav") return notifIcon
            if (tel != null && tel.modeIconKey.isNotEmpty() && tel.modeIconKey != "nav") {
                return tel.modeIconKey
            }
            return when (mode) {
                NavMode.DRIVING -> "drive"
                NavMode.WALKING -> "walk"
                NavMode.CYCLING, NavMode.EBIKE -> "bike"
                NavMode.BUS -> "bus"
                NavMode.METRO -> "metro"
                NavMode.MIXED -> "transfer"
                NavMode.CRUISE -> "cruise"
                NavMode.TAXI -> "taxi"
                NavMode.SHARE -> "share"
                NavMode.UNKNOWN -> "nav"
            }
        }

        private fun resolveAccentColor(
            mode: NavMode,
            stage: TransitStage,
            lightState: TrafficLightState,
            alighting: Boolean
        ): String {
            if (alighting || lightState == TrafficLightState.RED) return COLOR_RED
            if (lightState == TrafficLightState.GREEN) return COLOR_GREEN
            if (lightState == TrafficLightState.YELLOW || stage == TransitStage.TRANSFER) return COLOR_AMBER
            return when (mode) {
                NavMode.BUS, NavMode.METRO, NavMode.MIXED -> COLOR_GREEN
                NavMode.WALKING, NavMode.CYCLING, NavMode.EBIKE -> COLOR_TEAL
                else -> COLOR_BLUE
            }
        }

        private fun detectNavMode(text: String, channelLower: String): NavMode {
            val hasLineName = LINE_NAME_REGEX.matcher(text).find()
            val hasMetroCue = text.contains("地铁") || text.contains("号线") ||
                text.contains("轻轨") || text.contains("有轨电车") ||
                text.contains("进站") || text.contains("出站")
            val hasBusCue = text.contains("公交") || text.contains("实时公交") ||
                text.contains("下车提醒") || text.contains("上车提醒") ||
                text.contains("到站提醒") || text.contains("候车") ||
                text.contains("路快车") || text.contains("BRT") ||
                (hasLineName && !hasMetroCue)
            val hasExplicitTaxiCue = text.contains("打车") || text.contains("网约车") ||
                text.contains("专车") || text.contains("顺风车") ||
                text.contains("代驾") || text.contains("接驾") || text.contains("接单") ||
                (text.contains("快车") && !hasMetroCue && !hasBusCue)
            return when {
                hasExplicitTaxiCue -> NavMode.TAXI
                text.contains("位置共享") || text.contains("共享位置") -> NavMode.SHARE
                text.contains("换乘") ||
                    (text.contains("步行") && (text.contains("上车") || text.contains("地铁") || text.contains("公交") || text.contains("出站"))) ||
                    ((text.contains("骑行") || text.contains("电动车")) &&
                        (text.contains("上车") || text.contains("公交") || text.contains("地铁"))) -> NavMode.MIXED
                hasMetroCue -> NavMode.METRO
                hasBusCue -> NavMode.BUS
                EBIKE_MODE.matcher(text).find() && !text.contains("驾车导航") -> NavMode.EBIKE
                text.contains("骑行") || text.contains("自行车") || text.contains("骑手") -> NavMode.CYCLING
                text.contains("步行") -> NavMode.WALKING
                (text.contains("巡航") || text.contains("电子眼") || text.contains("违章") ||
                    text.contains("测速") || text.contains("探测红绿灯")) &&
                    extractManeuver(text).isEmpty() -> NavMode.CRUISE
                text.contains("驾车") || text.contains("开车") || text.contains("行车") ||
                    text.contains("货车") || text.contains("摩托") || text.contains("车道") ||
                    text.contains("高架") || text.contains("隧道") || text.contains("高速") ||
                    extractManeuver(text).isNotEmpty() || channelLower.contains("drive") ||
                    channelLower.contains("carguide") -> NavMode.DRIVING
                else -> NavMode.UNKNOWN
            }
        }

        private fun detectTransitStage(text: String, mode: NavMode): TransitStage {
            if (!isTransitMode(mode) &&
                !text.contains("上车") && !text.contains("下车") && !text.contains("换乘") &&
                !text.contains("候车") && !text.contains("出站")
            ) {
                return TransitStage.NONE
            }
            return when {
                text.contains("到达目的地") || text.contains("已到达终点") -> TransitStage.ARRIVED
                text.contains("换乘") -> TransitStage.TRANSFER
                text.contains("出站") || text.contains("步行至终点") || text.contains("步行去往终点") -> TransitStage.WALK_TO_DESTINATION
                (text.contains("步行至") || text.contains("步行到") || text.contains("步行前往") ||
                    text.contains("骑行至") || text.contains("骑行前往") || text.contains("电动车至")) &&
                    (text.contains("上车") || text.contains("站") || text.contains("地铁") || text.contains("公交")) -> TransitStage.WALK_TO_STATION
                text.contains("准备上车") || text.contains("即将到站") || text.contains("即将进站") ||
                    text.contains("候车") || text.contains("等待上车") || text.contains("车已到站") ||
                    text.contains("上车提醒") || text.contains("距本站") -> TransitStage.WAITING_ARRIVAL
                text.contains("乘坐") || text.contains("下一站") || text.contains("下站") ||
                    text.contains("后下车") || text.contains("下车提醒") || text.contains("剩") && text.contains("站") ||
                    text.contains("还有") && text.contains("站") || text.contains("车厢") -> TransitStage.RIDING_TRANSIT
                else -> TransitStage.NONE
            }
        }

        private fun extractTrafficLight(text: String): Pair<TrafficLightState, Int> {
            val cleaned = text.replace("红绿灯", " ")
            val m = TRAFFIC_LIGHT_REGEX.matcher(cleaned)
            if (m.find()) {
                val color = m.group(1) ?: ""
                val sec = m.group(2)?.toIntOrNull() ?: -1
                val state = when {
                    color.contains("红") -> TrafficLightState.RED
                    color.contains("绿") -> TrafficLightState.GREEN
                    color.contains("黄") -> TrafficLightState.YELLOW
                    else -> TrafficLightState.NONE
                }
                return Pair(state, sec)
            }
            return when {
                cleaned.contains("红灯") -> Pair(TrafficLightState.RED, -1)
                cleaned.contains("绿灯") -> Pair(TrafficLightState.GREEN, -1)
                cleaned.contains("黄灯") -> Pair(TrafficLightState.YELLOW, -1)
                else -> Pair(TrafficLightState.NONE, -1)
            }
        }

        private fun detectAlightingReminder(text: String, remainingStops: Int): Boolean {
            if (remainingStops in 0..1) return true
            if (text.contains("即将到达") || text.contains("准备下车") ||
                text.contains("即将下车") || text.contains("下站下车") ||
                text.contains("到站下车")
            ) {
                return true
            }
            // Only treat generic "下车提醒" as active alighting alert when stops are not known > 1
            if (remainingStops < 0 && text.contains("下车提醒") && !text.contains("每次")) {
                return true
            }
            return false
        }

        private fun extractManeuver(text: String): String = when {
            text.contains("左前方") -> "左前方"
            text.contains("右前方") -> "右前方"
            text.contains("左转") -> "左转"
            text.contains("右转") -> "右转"
            text.contains("掉头") -> "掉头"
            text.contains("环岛") -> "环岛"
            text.contains("直行") -> "直行"
            text.contains("到达") || text.contains("终点") -> "到达"
            else -> ""
        }

        private fun extractGroup(pattern: Pattern, text: String): String {
            val m = pattern.matcher(text)
            if (m.find()) {
                return clean(m.group(1))
            }
            return ""
        }

        private fun extractProgress(extras: Bundle?, combined: String): Pair<Int, Boolean> {
            val indeterminate = try {
                extras?.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false) == true
            } catch (_: Throwable) {
                false
            }
            val max = try {
                extras?.getInt(Notification.EXTRA_PROGRESS_MAX, 0) ?: 0
            } catch (_: Throwable) {
                0
            }
            val raw = try {
                extras?.getInt(Notification.EXTRA_PROGRESS, -1) ?: -1
            } catch (_: Throwable) {
                -1
            }
            if (max > 0 && raw >= 0) {
                val pct = ((raw.toLong() * 100L) / max.toLong()).toInt().coerceIn(0, 100)
                return Pair(pct, indeterminate)
            }
            val m = PERCENT_REGEX.matcher(combined)
            if (m.find()) {
                val pct = m.group(1)?.toIntOrNull()
                if (pct != null && pct in 0..100) {
                    return Pair(pct, indeterminate)
                }
            }
            return Pair(-1, indeterminate)
        }

        private fun buildRichChipText(
            title: String,
            detail: String,
            subText: String,
            ticker: String,
            mode: NavMode,
            stage: TransitStage,
            maneuver: String,
            nextDist: String,
            lightState: TrafficLightState,
            lightSeconds: Int,
            lineName: String,
            remStops: Int,
            arrivalText: String,
            alighting: Boolean,
            connector: NavMode
        ): String {
            // 1. Active traffic light countdown takes top chip priority
            if (lightState != TrafficLightState.NONE && lightSeconds >= 0) {
                val label = when (lightState) {
                    TrafficLightState.RED -> "红灯${lightSeconds}秒"
                    TrafficLightState.GREEN -> "绿灯${lightSeconds}秒"
                    TrafficLightState.YELLOW -> "黄灯${lightSeconds}秒"
                    TrafficLightState.NONE -> ""
                }
                if (label.isNotEmpty() && label.length <= MAX_CHIP_LENGTH) return label
            }

            // 2. Stage-specific priority tokens for transit/mixed trips
            if (stage != TransitStage.NONE) {
                val stageChip = when (stage) {
                    TransitStage.ARRIVED -> "已到达"
                    TransitStage.RIDING_TRANSIT -> when {
                        alighting && remStops == 1 -> "剩1站下车"
                        alighting -> "即将下车"
                        remStops > 0 -> "剩${remStops}站"
                        else -> "乘车中"
                    }
                    TransitStage.TRANSFER -> {
                        val compactLine = compactLineName(lineName)
                        if (compactLine.isNotEmpty() && ("换乘$compactLine").length <= MAX_CHIP_LENGTH) {
                            "换乘$compactLine"
                        } else {
                            "换乘提醒"
                        }
                    }
                    TransitStage.WAITING_ARRIVAL -> {
                        if (arrivalText.isNotEmpty()) {
                            truncate(compactUnit(arrivalText), MAX_CHIP_LENGTH)
                        } else {
                            "候车中"
                        }
                    }
                    TransitStage.WALK_TO_STATION -> {
                        if (nextDist.isNotEmpty()) {
                            truncate(connector.label + compactUnit(nextDist), MAX_CHIP_LENGTH)
                        } else {
                            connector.label + "至站"
                        }
                    }
                    TransitStage.WALK_TO_DESTINATION -> {
                        if (nextDist.isNotEmpty()) {
                            truncate(connector.label + compactUnit(nextDist), MAX_CHIP_LENGTH)
                        } else {
                            "出站" + connector.label
                        }
                    }
                    TransitStage.NONE -> ""
                }
                if (stageChip.isNotEmpty()) return truncate(stageChip, MAX_CHIP_LENGTH)
            }

            // 3. Immediate maneuver + distance token
            if (nextDist.isNotEmpty() && maneuver.isNotEmpty()) {
                val d = compactUnit(nextDist)
                val shortTurn = shortTurnSuffix(maneuver)
                if (shortTurn.isNotEmpty() && d.length + shortTurn.length <= MAX_CHIP_LENGTH) {
                    return d + shortTurn
                }
            }

            return buildChipText(title, detail, subText, ticker)
        }

        private fun compactLineName(line: String): String {
            return WHITESPACE_REGEX.matcher(line).replaceAll("")
                .replace("地铁", "")
                .replace("快车", "")
        }

        @JvmStatic
        fun buildChipText(title: String, detail: String, subText: String, ticker: String): String {
            val candidates = listOf(title, detail, subText, ticker)
            for (src in candidates) {
                if (src.isEmpty()) continue
                val m = DIST_OR_ETA_REGEX.matcher(src)
                if (m.find()) {
                    val token = compactUnit(m.group(1) ?: "")
                    if (token.isNotEmpty() && token.length <= MAX_CHIP_LENGTH) {
                        val turn = shortTurnSuffix(src)
                        if (turn.isNotEmpty() && token.length + turn.length <= MAX_CHIP_LENGTH) {
                            return token + turn
                        }
                        return token
                    }
                }
            }
            val joined = candidates.filter { it.isNotEmpty() }.joinToString(" ")
            val isGenericTitle = BOILERPLATE_PREFIXES.any { title.startsWith(it) }
            if (isGenericTitle) {
                val modePill = shortModePill(joined)
                if (modePill.isNotEmpty()) return modePill
                val strippedDetail = stripBoilerplate(detail)
                if (strippedDetail.isNotEmpty()) return truncate(strippedDetail, MAX_CHIP_LENGTH)
            }
            for (src in candidates) {
                if (src.isNotEmpty()) {
                    val compacted = stripBoilerplate(src)
                    if (compacted.isNotEmpty()) {
                        return truncate(compacted, MAX_CHIP_LENGTH)
                    }
                }
            }
            val modePill = shortModePill(joined)
            return if (modePill.isNotEmpty()) modePill else "导航中"
        }

        private fun stripBoilerplate(raw: String): String {
            var s = WHITESPACE_REGEX.matcher(raw).replaceAll("")
                .replace(">>", "")
                .replace("》", "")
            for (p in BOILERPLATE_PREFIXES) {
                if (s.startsWith(p) && s.length > p.length) {
                    s = s.substring(p.length)
                }
            }
            if (BOILERPLATE_PREFIXES.any { it == s }) return ""
            return s.trim()
        }

        private fun shortModePill(text: String): String = when {
            text.contains("换乘") -> "换乘出行"
            text.contains("下车提醒") -> "下车提醒"
            text.contains("上车提醒") -> "上车提醒"
            text.contains("到站提醒") -> "到站提醒"
            text.contains("地铁") || text.contains("轻轨") -> "地铁出行"
            text.contains("公交") || text.contains("路快车") || text.contains("BRT") -> "公交出行"
            text.contains("打车") || text.contains("快车") || text.contains("专车") || text.contains("网约车") -> "打车中"
            text.contains("顺风车") -> "顺风车"
            text.contains("代驾") -> "代驾中"
            text.contains("接驾") || text.contains("接单") -> "等待接驾"
            text.contains("红绿灯") -> "红绿灯"
            text.contains("违章") || text.contains("测速") || text.contains("电子眼") || text.contains("巡航") -> "路况巡航"
            text.contains("货车") -> "货车导航"
            text.contains("摩托") -> "摩托导航"
            text.contains("驾车") -> "驾车导航"
            text.contains("电动车") || text.contains("电单车") || text.contains("电动自行车") -> "电动车导航"
            text.contains("骑行") || text.contains("自行车") -> "骑行导航"
            text.contains("步行") -> "步行导航"
            text.contains("位置共享") || text.contains("共享位置") -> "位置共享"
            text.contains("运动") -> "运动记录"
            else -> ""
        }

        private fun compactUnit(raw: String): String {
            return WHITESPACE_REGEX.matcher(raw).replaceAll("")
                .replace("公里", "km")
                .replace("分钟", "分")
                .replace("小时", "h")
        }

        private fun shortTurnSuffix(text: String): String = when {
            text.contains("左转") -> "左转"
            text.contains("右转") -> "右转"
            text.contains("掉头") -> "掉头"
            text.contains("直行") -> "直行"
            text.contains("环岛") -> "环岛"
            text.contains("到达") -> "到达"
            text.contains("红灯") -> "红灯"
            text.contains("绿灯") -> "绿灯"
            text.contains("下车") -> "下车"
            text.contains("上车") -> "上车"
            else -> ""
        }

        private fun truncate(s: String, maxLen: Int): String {
            if (s.length <= maxLen) return s
            return s.substring(0, maxLen)
        }

        @JvmStatic
        fun detectModeIconKey(text: String): String {
            val mode = detectNavMode(text, "")
            val stage = detectTransitStage(text, mode)
            val (light, _) = extractTrafficLight(text)
            return detectModeIconKey(text, mode, stage, light)
        }

        private fun detectModeIconKey(
            text: String,
            mode: NavMode,
            stage: TransitStage,
            lightState: TrafficLightState
        ): String {
            if (stage != TransitStage.NONE) {
                return when (stage) {
                    TransitStage.WALK_TO_STATION, TransitStage.WALK_TO_DESTINATION -> "walk"
                    TransitStage.WAITING_ARRIVAL -> "wait"
                    TransitStage.TRANSFER -> "transfer"
                    TransitStage.ARRIVED -> "arrive"
                    TransitStage.RIDING_TRANSIT, TransitStage.NONE -> when (mode) {
                        NavMode.METRO -> "metro"
                        else -> "bus"
                    }
                }
            }
            return when {
                text.contains("左转") || text.contains("左前方") || text.contains("靠左") -> "left"
                text.contains("右转") || text.contains("右前方") || text.contains("靠右") -> "right"
                text.contains("掉头") -> "uturn"
                text.contains("环岛") -> "roundabout"
                text.contains("直行") -> "straight"
                text.contains("到达") || text.contains("终点") -> "arrive"
                text.contains("打车") || text.contains("顺风车") || text.contains("网约车") || text.contains("接驾") || text.contains("代驾") -> "taxi"
                text.contains("换乘") -> "transfer"
                text.contains("候车") || text.contains("上车提醒") || text.contains("即将到站") -> "wait"
                text.contains("地铁") || text.contains("号线") || text.contains("轻轨") || text.contains("有轨电车") -> "metro"
                text.contains("公交") || text.contains("下车提醒") || text.contains("路快车") || text.contains("BRT") -> "bus"
                text.contains("巡航") || text.contains("违章") || text.contains("路况") -> "cruise"
                lightState == TrafficLightState.RED && extractManeuver(text).isEmpty() && !text.contains("探测") -> "light_red"
                lightState == TrafficLightState.GREEN && extractManeuver(text).isEmpty() && !text.contains("探测") -> "light_green"
                lightState == TrafficLightState.YELLOW && extractManeuver(text).isEmpty() && !text.contains("探测") -> "light_yellow"
                text.contains("红绿灯") -> "cruise"
                text.contains("驾车") || text.contains("货车") || text.contains("摩托") -> "drive"
                mode == NavMode.CYCLING || mode == NavMode.EBIKE -> "bike"
                text.contains("步行") -> "walk"
                text.contains("位置共享") || text.contains("共享位置") -> "share"
                else -> "nav"
            }
        }

        /**
         * Safely extracts visible [CharSequence] values from [RemoteViews] actions
         * (including nested [RemoteViews] containers) without inflating the view hierarchy.
         */
        @JvmStatic
        @Suppress("DEPRECATION")
        fun extractRemoteViewsTexts(notification: Notification): List<String> {
            val out = ArrayList<String>(6)
            val views = arrayOf(
                notification.contentView,
                notification.bigContentView,
                notification.headsUpContentView
            )
            for (rv in views) {
                if (rv != null) collectRemoteViewsText(rv, out, 0)
            }
            return out
        }

        private fun collectRemoteViewsText(rv: RemoteViews, out: MutableList<String>, depth: Int) {
            if (depth > 4) return
            try {
                val actionsField = findField(rv.javaClass, "mActions") ?: return
                actionsField.isAccessible = true
                val actions = actionsField.get(rv) as? Iterable<*> ?: return
                for (action in actions) {
                    if (action == null) continue
                    var methodName: String? = null
                    var textVal: CharSequence? = null
                    var c: Class<*>? = action.javaClass
                    while (c != null && c != Any::class.java) {
                        for (f in c.declaredFields) {
                            try {
                                f.isAccessible = true
                                val v = f.get(action)
                                if (v is RemoteViews && v !== rv) {
                                    collectRemoteViewsText(v, out, depth + 1)
                                } else if (f.name == "methodName" && v is String) {
                                    methodName = v
                                } else if (v is CharSequence && f.name != "methodName") {
                                    if (textVal == null || f.name == "value") {
                                        textVal = v
                                    }
                                }
                            } catch (_: Throwable) {
                            }
                        }
                        c = c.superclass
                    }
                    if (textVal != null && (methodName == null || methodName.contains("Text", ignoreCase = true))) {
                        addUnique(out, clean(textVal))
                    }
                }
            } catch (_: Throwable) {
            }
        }

        private fun findField(cls: Class<*>?, name: String): Field? {
            var cur = cls
            while (cur != null && cur != Any::class.java) {
                try {
                    return cur.getDeclaredField(name)
                } catch (_: NoSuchFieldException) {
                    cur = cur.superclass
                }
            }
            return null
        }

        private fun charSeq(extras: Bundle?, key: String): String {
            if (extras == null) return ""
            return try {
                clean(extras.getCharSequence(key))
            } catch (_: Throwable) {
                ""
            }
        }

        private fun clean(cs: CharSequence?): String {
            if (cs == null) return ""
            return WHITESPACE_REGEX.matcher(cs.toString()).replaceAll(" ").trim()
        }

        private fun addUnique(list: MutableList<String>, text: String) {
            if (text.isNotEmpty() && !list.contains(text)) {
                list.add(text)
            }
        }

        private fun firstNonEmpty(vararg items: String?): String {
            for (item in items) {
                if (!item.isNullOrEmpty()) return item
            }
            return ""
        }
    }
}
