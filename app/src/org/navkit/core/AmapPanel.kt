package org.navkit.core

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import org.navkit.geoassist.Config
import io.github.libxposed.service.XposedService

/**
 * 高德地图 side of the floating panel: the switch catalogue and the config plumbing.
 *
 * <p>Moved out of [FloatingPanel] / [FloatingConfig] so that each vendor's panel
 * lives in exactly one file. `tools/build_variant.py` drops this file and substitutes a
 * no-op stub when it builds the 百度 免 root variant (and vice versa for [BaiduPanel]),
 * which is what keeps a shipped APK free of the map it will never run inside.
 *
 * <p>Everything here is 高德-specific: the keys are 高德's, the group is
 * `nk_amap_prefs`, and [apply] pushes a fresh write into the running map.
 */
class AmapPanel private constructor() {

    companion object {

        /** Write-path diagnostics: a switch that refuses to flip must say why, in one line. */
        private const val TAG_WRITE = "NKCfg"

        /** Shown above the tool catalogue; see the 5-cell explanation below. */
        private const val TOOL_NOTE =
            "可拖动或上下移动调整顺序，每行最多 5 格、最多 2 行；更多工具固定在末尾，超出的工具仍可在其中找到。"

        /** 闭区间步进序列，给滑块的停靠点用（例如 5..60 步进 1）。 */
        private fun steps(from: Int, to: Int, step: Int): IntArray {
            val count = (to - from) / step + 1
            val out = IntArray(count)
            for (i in 0 until count) out[i] = from + i * step
            return out
        }

        @JvmStatic
        fun groups(): Array<PanelTypes.Group> {
            return arrayOf(
                // ── 1 首页 ────────────────────────────────────────────────────
                PanelTypes.Group(
                    "首页", arrayOf(
                        arrayOf<Any?>(
                            "启动与搜索", arrayOf(
                                PanelTypes.Item(
                                    Config.K_ALIMAMA_SPLASH_OFF,
                                    "开屏广告",
                                    "默认去除：关闭后拦截阿里妈妈开屏广告请求与缓存，保留无广告结束流程（不跳过品牌启动页）。改动后重开高德生效。",
                                    false, true
                                ),
                                PanelTypes.Item(
                                    Config.K_SPLASH_SKIP,
                                    "品牌启动页",
                                    "默认显示：高德品牌开屏界面并非广告，不推荐去除（强行跳过不提速）。改动后重开高德生效。",
                                    true, true
                                ),
                                PanelTypes.Item(
                                    Config.K_HOTWORD_OFF,
                                    "搜索框热词轮播",
                                    "默认去除：关闭后搜索框固定为默认提示文字，不再滚动运营推广词。",
                                    false, true
                                ),
                                PanelTypes.Item(
                                    Config.K_SEARCH_GRID,
                                    "搜索页快捷金刚位（实验）",
                                    "搜索框下方彩色入口（美食 / 酒店 / 门票 / 加油 / 超划算 / 扫街榜）。关闭后去除该排（首次进入会有约 0.3 秒闪隐）。"
                                ),
                            )
                        ),
                        arrayOf<Any?>(
                            "工具栏与通勤", arrayOf(
                                PanelTypes.Item(
                                    Config.K_TOOLS_VISIBLE,
                                    "首页工具宫格",
                                    "关闭后首页不再显示驾车 / 公交等工具入口。"
                                ),
                                PanelTypes.Item(
                                    moreToolsKey(),
                                    "更多工具入口",
                                    "首页工具栏中的「更多工具」格；关闭后去除。"
                                ),
                                PanelTypes.Item(
                                    Config.K_HOME_CHIPS,
                                    "设置家 / 设置单位 / 常去地点",
                                    "首页工具栏下方的快捷通勤入口；改动立即生效。"
                                ),
                            )
                        ),
                        arrayOf<Any?>(
                            "首页卡片", arrayOf(
                                PanelTypes.Item(Config.K_FEED_WEATHER, "天气卡片"),
                                PanelTypes.Item(Config.K_TAXI_CARD, "去哪里打车卡片"),
                                PanelTypes.Item(
                                    Config.K_FEED_OTHER,
                                    "推荐与活动卡片",
                                    "扫街榜、内容攻略与出行节等首页推荐流；关闭后去除。"
                                ),
                                PanelTypes.Item(
                                    Config.K_HOME_MSG_BAR,
                                    "首页顶部消息蓝条",
                                    "默认去除：首页顶部蓝色通知条（如「请查收：[你的签到红包]」活动推广）；" +
                                            "打开后恢复显示；紧急/系统消息始终保留。"
                                ),
                            )
                        ),
                    ), "所有界面元素开关逻辑统一：打开 = 显示保留，关闭 = 去除隐藏。"
                ),

                // ── 2 首页工具（逐项） ────────────────────────────────────────
                PanelTypes.Group("首页工具", toolSections(), TOOL_NOTE),

                // ── 3 地图图层 ────────────────────────────────────────────────
                PanelTypes.Group(
                    "地图图层", arrayOf(
                        PanelTypes.Item(
                            Config.K_MAP_POI,
                            "地图兴趣点图标与名称（总开关）",
                            "打开后可在下方按分类选择；关闭后去除地图上所有兴趣点图标与名称（道路与地名保留）。修改标注后需重开高德。"
                        ),
                        *org.navkit.geoassist.AmapPoiSettings.KEYS.mapIndexed { i, key ->
                            PanelTypes.Item(
                                key, "显示${org.navkit.geoassist.AmapPoiSettings.TITLES[i]} POI",
                                "需先开启兴趣点总开关；修改后重开高德生效。"
                            )
                        }.toTypedArray(),
                        PanelTypes.Item(
                            Config.K_AMAP_BUILDING_ON,
                            "3D 建筑物模型（实验）",
                            "打开 = 保留原生 3D 与扁平楼块；关闭 = 去除建筑物模型（仅留路网与绿地地名）。⚠ 改动需强停并重开高德生效。",
                            false, true
                        ),
                        PanelTypes.Item(
                            Config.K_MAP_PROMO,
                            "地图右侧运营挂件",
                            "地图右侧扫街榜、活动等悬浮入口；关闭后去除。"
                        ),
                        PanelTypes.Item(
                            Config.K_PLACE_RECOMMEND,
                            "地点详情「发现好去处」",
                            "长按选点详情里的照片推荐流；关闭后去除。"
                        ),
                    ), "所有开关统一：打开 = 显示保留，关闭 = 去除隐藏。"
                ),

                // ── 4 打车页 ──────────────────────────────────────────────────
                PanelTypes.Group(
                    "打车页", arrayOf(
                        PanelTypes.Item(Config.K_TAXI_ACTIVITY, "活动专区", "打开 = 显示，关闭 = 去除；重启高德生效。"),
                        PanelTypes.Item(Config.K_TAXI_COUPON, "出行优惠套餐"),
                        PanelTypes.Item(Config.K_TAXI_AD, "轮播广告"),
                        PanelTypes.Item(Config.K_TAXI_OPERATION, "横滑推广"),
                        PanelTypes.Item(Config.K_TAXI_TASK, "任务 / 新人推广"),
                        PanelTypes.Item(Config.K_TAXI_VIP, "优享会员卡片"),
                        PanelTypes.Item(
                            Config.K_TAXI_MILEAGE,
                            "会员里程活动",
                            "只影响打车首页推广区，不影响定位、叫车与订单。"
                        ),
                    ), "所有开关统一：打开 = 显示保留，关闭 = 去除隐藏（重启高德生效）。"
                ),

                // ── 5 我的页 ──────────────────────────────────────────────────
                PanelTypes.Group(
                    "我的页", arrayOf(
                        PanelTypes.Item(
                            Config.K_MY_HEADER_MSG,
                            "右上角消息与加好友图标",
                            "保留设置齿轮图标；关闭后去除消息气泡与添加好友图标。"
                        ),
                        PanelTypes.Item(
                            Config.K_MY_FOOTPRINT,
                            "足迹卡片",
                            "里程、城市与地点足迹大卡；关闭后去除。"
                        ),
                        PanelTypes.Item(
                            Config.K_MY_VOICE_CAR,
                            "语音包与车标卡片",
                            "「我的导航」里的语音包、车标双列卡片；关闭后去除。"
                        ),
                        PanelTypes.Item(Config.K_MY_ORDER_ROW, "订单 / 收藏 / 待评价"),
                        PanelTypes.Item(Config.K_MY_SERVICE_ROW, "车辆服务 / 高德运动"),
                        PanelTypes.Item(Config.K_MY_TASK, "达人任务卡片"),
                        PanelTypes.Item(Config.K_MY_PROMO_ROW, "热门活动卡"),
                        PanelTypes.Item(Config.K_MY_GUESS, "猜你喜欢"),
                        PanelTypes.Item(Config.K_MY_FRIENDS, "好友动态"),
                    ), "所有开关统一：打开 = 显示保留，关闭 = 去除隐藏。"
                ),

                // ── 6 底栏 ────────────────────────────────────────────────────
                PanelTypes.Group(
                    "底栏", arrayOf(
                        PanelTypes.Item(Config.K_TAB_PREFIX + "探索", "标签「探索」"),
                        PanelTypes.Item(Config.K_TAB_PREFIX + "长按说话", "标签「长按说话」"),
                        PanelTypes.Item(Config.K_TAB_PREFIX + "打车", "标签「打车」"),
                        PanelTypes.Item(Config.K_TAB_PREFIX + "我的", "标签「我的」"),
                    ), "打开 = 显示该标签，关闭 = 去除隐藏（即时生效；仅剩首页时整栏隐藏）。"
                ),

                // ── 7 特殊功能（增强、后台/推送、瘦身、参数滑块、版本）────────
                PanelTypes.Group(
                    "特殊功能",
                    specialSections(),
                    arrayOf(
                        PanelTypes.Metric(
                            Config.K_AMAP_FPS_TARGET, "目标帧率上限",
                            "在上方打开「锁定地图帧率上限」后生效（60 / 90 / 120 帧即时切换）。", " 帧",
                            intArrayOf(60, 90, 120), null, 60
                        ),
                        PanelTypes.Metric(
                            Config.K_NAVI_INFO_PERCENT, "导航信息栏大小（横屏）",
                            "车机横屏时等比例放大顶部转向卡。100% 为原生大小，松手生效。",
                            "%", steps(100, 200, 10), null, 100
                        ),
                        PanelTypes.Metric(
                            Config.K_CRUISE_KMH, "自动巡航触发速度下限",
                            "仅作用于「模块接管自动巡航」。",
                            "km/h", steps(Config.CRUISE_KMH_MIN, Config.CRUISE_KMH_MAX, 1), null,
                            Config.CRUISE_KMH_DEFAULT
                        ),
                        PanelTypes.Metric(
                            Config.K_CRUISE_SEC, "自动巡航触发持续时间",
                            "速度持续达标多少秒后自动进入巡航。",
                            "秒", steps(Config.CRUISE_SEC_MIN, Config.CRUISE_SEC_MAX, 1), null,
                            Config.CRUISE_SEC_DEFAULT
                        ),
                    ),
                    "所有扩展功能、后台省电控制、应用瘦身与诊断统一收拢在此页；" +
                            "后台控制项逻辑统一：打开 = 允许运行，关闭 = 拦截去除。改动后台类开关后需强停并重开高德。",
                    object : PanelTypes.Action {
                        override fun label(): String = "一键净化省电（关闭后台冗余项）"
                        override fun run(): Int = powerAllOn()
                    },
                    true
                ),
            )
        }

        private fun specialSections(): Array<Array<Any?>> {
            val base = powerSections()
            val out = java.util.ArrayList<Array<Any?>>()
            out.add(
                arrayOf<Any?>(
                    "功能增强与渲染", arrayOf(
                        PanelTypes.Item(
                            Config.K_AMAP_FPS_ON,
                            "锁定地图帧率上限",
                            "默认关闭；打开后按下方「目标帧率上限」锁帧渲染。"
                        ),
                        PanelTypes.Item(
                            Config.K_TOOLS_ALLOWLIST,
                            "工具栏白名单模式（仅显示已开启项）",
                            "打开后未设置和新增的推广工具一律不进入首页工具栏。"
                        ),
                        PanelTypes.Item(
                            Config.K_TOOL_COLOR_ICON,
                            "工具图标统一彩绘（实验）",
                            "打开后首页工具栏全部使用彩色圆底图标；默认关闭保持原生设计。"
                        ),
                        PanelTypes.Item(
                            Config.K_VOICE_CLASSIC,
                            "原生语音兼容模式",
                            "适配 17.02+；打开后强制走经典语音页，排查 AI 语音异常，重启生效。"
                        ),
                        PanelTypes.Item(
                            Config.K_LABELS_ON,
                            "启用第三方标注补充过滤",
                            "默认关闭（核心标注过滤已在原生层生效）；打开会增加帧间回调可能影响帧率。",
                            true
                        ),
                        PanelTypes.Item(
                            Config.K_CRUISE_OFFICIAL,
                            "高德原生自动进入巡航（推荐）",
                            "恢复官方状态机（20km/h 持续 10 秒自动巡航）；关闭则不布防。"
                        ),
                        PanelTypes.Item(
                            Config.K_CRUISE_AUTO,
                            "模块接管自动进入巡航（兜底）",
                            "按下方速度与时间阈值自动进入巡航。"
                        ),
                        PanelTypes.Item(
                            Config.K_CRUISE_FORCE_OFF,
                            "允许自动进入巡航（总控）",
                            "打开 = 允许自动巡航按上方配置运行；关闭 = 彻底禁止自动进入巡航。",
                            false, true
                        ),
                    )
                )
            )
            for (sec in base) out.add(sec)
            out.add(
                arrayOf<Any?>(
                    "账号与风控", arrayOf(
                        PanelTypes.Item(
                            Config.K_AMAP_FAKE_LOGIN,
                            "高德伪登录态（免登录）",
                            "默认关闭：开启后未登录时向高德注入稳定的本地伪账号身份（isLogin/uid/会话/「游客」资料），" +
                                    "解除「我的页 → 登录引导页」与依赖登录状态的入口限制，并屏蔽登录页/预登录页拦截。" +
                                    "已登录真实账号时原样透传，不影响真实登录。关闭即恢复高德原生登录判断（即时生效）。" +
                                    "服务端校验真实账号凭证的功能（订单、云同步等）不在此开关范围内。"
                        ),
                        PanelTypes.Item(
                            Config.K_AMAP_FC_BYPASS,
                            "屏蔽风控处置与强制登录弹窗",
                            "默认开启：旁路阿里安全 FC 响应动作（LOGIN / DENY / WUA 等风控处置）与 x-amap-dspc / 461 " +
                                    "处置响应，并屏蔽强制登录面板兜底（AccountProvider.login），" +
                                    "避免服务端风控触发强制登录、验证弹窗或请求拦截（3001）。" +
                                    "关闭即恢复高德原生风控链路（即时生效）。"
                        ),
                    )
                )
            )
            out.add(
                arrayOf<Any?>(
                    "应用瘦身与入口", concat(
                        arrayOf(
                            PanelTypes.Item(
                                AppSlimmer.K_SLIM_AUTO,
                                "启动时自动瘦身清理",
                                "默认关闭：打开后每 24 小时启动后自动清理开屏缓存、崩溃日志与临时安装包（不碰账号与离线地图）。",
                                true
                            )
                        ),
                        othersItems()
                    )
                )
            )
            return out.toTypedArray()
        }

        /**
         * 「其他」页的条目。
         *
         * <p>「悬浮窗入口（悬浮球）」**只在免 root 内置版出现**：模块模式（root/LSPosed）根本
         * 没有悬浮窗（`FloatingHooks.install` 一条 hook 都不装），留着这一行只会让人困惑
         * —— 用户明确要求"应用内悬浮窗整条移除，只给免 root 用"。内置版保持原样。
         */
        /** 把两段 Item 拼成一个数组 —— 其他页要同时挂动态项（悬浮球）和固定项（实验）。 */
        private fun concat(a: Array<PanelTypes.Item>, b: Array<PanelTypes.Item>): Array<PanelTypes.Item> {
            return a + b
        }

        private fun othersItems(): Array<PanelTypes.Item> {
            val out = java.util.ArrayList<PanelTypes.Item>()
            if (FloatingConfig.isEmbedded()) {
                out.add(
                    PanelTypes.Item(
                        FloatingConfig.K_FLOAT_ENABLED, "悬浮窗入口（悬浮球）",
                        "打开显示可拖动悬浮球；关闭后彻底移除悬浮层，可随时点击地图右上角「+」菜单中的「净化设置」重新打开本面板。"
                    )
                )
            }
            out.add(
                PanelTypes.Item(
                    Config.K_DEBUG_LOG, "调试日志",
                    "把协议适配错误输出到 logcat，排障用。"
                )
            )
            return out.toArray(arrayOf<PanelTypes.Item>())
        }

        /**
         * 净化页的 chip 文字。
         *
         * <p>两个字是刻意的：chip 行是横向滚动的，组名越长，它越容易被裁在屏幕边缘 —— 用户已经
         * 两次因为「看不到入口」而报障。完整名字写在说明第一句里。
         *
         * <p>叫「净化」而不是原来的「省电」：这一页现在装的是推送长连接、后台进程、埋点上报、
         * 开屏广告 —— 只有第一条真的省电，其余都是去广告。老用户可能在找「省电」，所以说明
         * 第一句里保留了「省电 / 后台」原词。
         */
        private const val POWER_CHIP = "净化"

        /**
         * 省电页的说明：把最容易误读的语义放在最上面，末尾再加安装期门控的生效条件。
         *
         * <p>这一页的开关「打开 = 该行为已被拦截」而不是「打开 = 启用功能」，和别的页正好相反，
         * 不写清楚用户一定会以为自己关掉了省电。
         *
         * <p>末尾那句是必需的：这批拦截已改成**安装期门控**（开关为关时根本不装 hook），
         * 所以改完必须强停并重开高德才会重新走安装流程 —— 否则用户会以为开关没生效。
         * 每行不再重复这句，避免 11 行都在说同一件事。
         */
        private const val POWER_NOTE =
            "净化 / 后台（原「省电」页）。这一页的开关：开 = 该行为已被拦截；关 = 恢复高德原生行为。" +
                    "默认仅拦截营销推送与埋点，保留 ACCS 长连接以维持手车互联、多设备互联与语音通道；" +
                    "如需极致省电可手动开启激进推送长连接拦截。" +
                    "⚠ 本页开关改动后需强停并重开高德才生效（关闭时会彻底不加载对应实现，零性能开销）。"

        /** Keys written by 「一键省电」: every gate that only removes background work without breaking ACCS, location or offline sync. */
        private val POWER_ALL_KEYS: Array<String> = arrayOf(
            Config.K_PUSH_OFF,
            Config.K_SUBPROC_WIDGET_OFF,
            Config.K_TRACK_OFF,
            Config.K_ALIMAMA_SPLASH_OFF,
            Config.K_ALIMAMA_LOG_OFF,
        )

        /**
         * 净化 / 后台 的四段开关。
         *
         * <p>只在高德侧注册：`push_*` / `subproc_*` / `track_off` /
         * `alimama_*` 的实现（`AmapJob`/`AmapTrack`/`AmapAlimama`/
         * `AmapSubprocess`）只存在于高德钩子里，放进百度/腾讯面板会变成点了没反应的空开关。
         *
         * <p>`labels_on` 是唯一反义的一项：`true` = 启用第三方标注过滤，且它的消费方
         * （`AmapPoiLayer.install`）用的是 `Config.selected()` 严格读 ⇒ 默认 false，
         * 所以它带 `strict` 标记，否则开关会显示成「开」而过滤其实是关的。
         */
        @JvmStatic
        fun powerSections(): Array<Array<Any?>> {
            return arrayOf(
                arrayOf<Any?>(
                    "后台运行与推送", arrayOf(
                        PanelTypes.Item(
                            Config.K_PUSH_OFF,
                            "Agoo 营销推送消息",
                            "默认去除（关）：仅拦截营销推送投递，保留手车互联与多设备互联。",
                            false, true
                        ),
                        PanelTypes.Item(
                            Config.K_PUSH_HARD_OFF,
                            "推送长连接（ACCS 互联通道）",
                            "默认开启（保留手车互联/多设备互联/语音通道）；关闭可彻底掐断 ACCS。",
                            false, true
                        ),
                        PanelTypes.Item(
                            Config.K_PUSH_KILL_OFF,
                            "推送服务壳（ChannelService）",
                            "默认开启；关闭后强行停止通道服务，会影响互联功能。",
                            false, true
                        ),
                        PanelTypes.Item(
                            Config.K_SUBPROC_JOB_OFF,
                            "周期后台任务（WorkManager / Job）",
                            "默认开启（保留离线地图续传与后台同步）；关闭可拦截周期后台任务。",
                            false, true
                        ),
                        PanelTypes.Item(
                            Config.K_SUBPROC_OFF,
                            "子进程后台常驻（总控）",
                            "默认去除（关）：排查功能异常时可打开放行全部子进程任务。",
                            false, true
                        ),
                        PanelTypes.Item(
                            Config.K_SUBPROC_WIDGET_OFF,
                            "桌面小组件周期刷新",
                            "默认去除（关）：仅保留导航通知与系统卡片。",
                            false, true
                        ),
                        PanelTypes.Item(
                            Config.K_SUBPROC_LOTUSPOOL_OFF,
                            "云控后台调度池（LotusPool）",
                            "默认开启（保留定位云控与热修配置同步）；关闭可静默调度池。",
                            false, true
                        ),
                    )
                ),
                arrayOf<Any?>(
                    "埋点与诊断", arrayOf(
                        PanelTypes.Item(
                            Config.K_TRACK_OFF,
                            "阿里 UT 埋点上报",
                            "默认去除（关）：出现异常无法归因时可打开恢复上报排查。",
                            false, true
                        ),
                        PanelTypes.Item(
                            Config.K_ALIMAMA_LOG_OFF,
                            "广告曝光日志上报",
                            "默认去除（关）：只影响曝光上报，不影响广告展示拦截。",
                            false, true
                        ),
                        PanelTypes.Item(
                            Config.K_LIGHT_RUNTIME,
                            "精简后台诊断探针（推荐开启）",
                            "打开 = 跳过全量网络与存储取证探针，降低开销；关闭 = 恢复完整取证。"
                        ),
                    )
                ),
            )
        }

        /**
         * 「一键省电」：把 9 个省电键一次性写成 true。
         *
         * <p>一次 `edit()/commit()` 而不是 9 次 [write]：后者每个键都会跑一遍
         * [apply]（`AmapNativeHome.onConfigChanged` + `NativeLabelAssets.refresh`），
         * 而这两个动作对这 9 个键毫无意义 —— 它们全是 hook 侧的闸门，不改视图树。
         *
         * @return 写入成功的键数；0 表示没有任何可写路径（服务未连接且 prefs 不可用）。
         */
        @JvmStatic
        fun powerAllOn(): Int {
            val service = try {
                org.navkit.geoassist.App.svc()
            } catch (ignored: Throwable) {
                null
            }
            if (service != null && !FloatingConfig.isEmbedded()) {
                try {
                    val editor: SharedPreferences.Editor =
                        service.getRemotePreferences(Config.PREF_GROUP).edit()
                    for (key in POWER_ALL_KEYS) editor.putBoolean(key, true)
                    if (editor.commit()) {
                        markWrite(true, null)
                        invalidate()
                        return POWER_ALL_KEYS.size
                    }
                } catch (ignored: Throwable) {
                }
            }
            try {
                val editor = Config.edit()
                if (editor != null) {
                    for (key in POWER_ALL_KEYS) editor.putBoolean(key, true)
                    if (editor.commit()) {
                        markWrite(true, null)
                        invalidate()
                        return POWER_ALL_KEYS.size
                    }
                }
            } catch (ignored: Throwable) {
            }
            markWrite(false, R_COMMIT_FALSE)
            return 0
        }

        /**
         * Every entry of 高德's "More Tools" catalogue, grouped the way the app groups it.
         *
         * <p>Keys come from [org.navkit.geoassist.AmapToolCatalog.key], so a switch
         * here writes exactly the key the hook reads -- there is no parallel key scheme to drift
         * out of sync with the standalone settings page.
         *
         * <p>Within a section the enabled switches are listed first: the catalogue runs past a
         * hundred entries, and the handful that are actually on are what the user comes back to
         * adjust. The split is stable, so a row does not jump around while the sheet is open.
         */
        @JvmStatic
        fun toolSections(): Array<Array<Any?>> {
            val out = java.util.ArrayList<Array<Any?>>()
            for (group in org.navkit.geoassist.AmapToolCatalog.GROUPS) {
                val on = java.util.ArrayList<PanelTypes.Item>()
                val off = java.util.ArrayList<PanelTypes.Item>()
                for (entry in org.navkit.geoassist.AmapToolCatalog.ENTRIES) {
                    if (group != entry[2]) continue
                    // 「更多工具」 lives in the 首页 group instead: it is the app's fixed cell, not
                    // one of the catalogue's promotional tools, and listing it here as well would
                    // give the same key two switches.
                    if (org.navkit.geoassist.AmapData.MORE_TOOLS == entry[0]) continue
                    val key = org.navkit.geoassist.AmapToolCatalog.key(entry[0]) ?: continue
                    val item = PanelTypes.Item(key, entry[1], "工具 ID " + entry[0])
                    (if (Config.visible(key)) on else off).add(item)
                }
                if (on.isEmpty() && off.isEmpty()) continue
                on.addAll(off)
                out.add(arrayOf<Any?>(group, on.toArray(arrayOf<PanelTypes.Item>())))
            }
            return out.toArray(arrayOf<Array<Any?>>())
        }

        /** The key of the app's fixed 「更多工具」 cell, as the hook side spells it. */
        @JvmStatic
        fun moreToolsKey(): String {
            val key = org.navkit.geoassist.AmapToolCatalog.key(
                org.navkit.geoassist.AmapData.MORE_TOOLS
            )
            return if (key == null) Config.K_TOOL_PREFIX + "更多工具" else key
        }

        /**
         * Which write path is currently usable.
         *
         * <p>2 = the framework service (`WRITE_SVC`); 1 = a local in-process backend
         * (`WRITE_PREFS`); 0 = neither.
         */
        @JvmStatic
        fun writePath(): Int {
            return when (effectiveBackend()) {
                BACKEND_REMOTE -> 2
                BACKEND_LOCAL -> 1
                else -> 0
            }
        }

        /* ------------------------------------------------ 配置后端（对齐 amap-core2） */

        /** No backend at all: nothing can be read or written (mirrors `Config.BACKEND_NONE`). */
        const val BACKEND_NONE = Config.BACKEND_NONE

        /** Local SharedPreferences backend: works in-process, no framework channel needed. */
        const val BACKEND_LOCAL = Config.BACKEND_LOCAL

        /** Framework remote-preferences backend (the service is bound). */
        const val BACKEND_REMOTE = Config.BACKEND_REMOTE

        /**
         * `Config.backend()` -- `amap-core2` 的最终 API（L288）。
         *
         * <p>早前这里用反射，是因为那个接口还没落地、名字也没定；现在它是正式接口，直接调。
         */
        private fun configBackend(): Int {
            try {
                return Config.backend()
            } catch (t: Throwable) {
                return BACKEND_NONE
            }
        }

        /** -1 = not probed, 0 = refused, 1 = the probe write landed. One probe per process. */
        @Volatile
        private var probeState = -1

        /** Harmless key used by the probe; written and removed immediately. */
        private const val K_PROBE = "_probe"

        /**
         * Prove writability with one real write instead of trusting a static verdict.
         *
         * <p>Tries both channels (service, then in-process preferences), removes the key again, and
         * logs exactly one line: `event=cfg_probe ok|fail backend=… reason=…`. This is what
         * keeps the pill honest when `Config.backend()` answers NONE on a device where a
         * write would actually succeed.
         */
        @JvmStatic
        fun probeWritable(): Boolean {
            val known = probeState
            if (known >= 0) return known == 1
            var ok = false
            var reason = "no_channel"
            val service = try {
                org.navkit.geoassist.App.svc()
            } catch (ignored: Throwable) {
                null
            }
            if (service != null) {
                try {
                    val e = service.getRemotePreferences(Config.PREF_GROUP).edit()
                    e.putLong(K_PROBE, System.currentTimeMillis())
                    if (e.commit()) {
                        ok = true
                        try {
                            service.getRemotePreferences(Config.PREF_GROUP)
                                .edit().remove(K_PROBE).commit()
                        } catch (ignored: Throwable) {
                        }
                    } else {
                        reason = "svc_commit_false"
                    }
                } catch (t: Throwable) {
                    reason = "svc_" + t.javaClass.simpleName
                }
            } else {
                reason = "svc_null"
            }
            if (!ok) {
                try {
                    // Config.edit() is null when there is no backend at all -- that is the NONE
                    // case, not an error, so it must not throw.
                    val e = Config.edit()
                    if (e == null) {
                        reason = "no_backend"
                    } else {
                        e.putLong(K_PROBE, System.currentTimeMillis())
                        if (e.commit()) {
                            ok = true
                            try {
                                val r = Config.edit()
                                if (r != null) r.remove(K_PROBE).commit()   // 不留脏键
                            } catch (ignored: Throwable) {
                            }
                        } else {
                            reason = "prefs_commit_false"
                        }
                    }
                } catch (t: Throwable) {
                    reason = "prefs_" + t.javaClass.simpleName
                }
            }
            probeState = if (ok) 1 else 0
            val declared = configBackend()
            Log.i(
                TAG_WRITE, "event=cfg_probe " + (if (ok) "ok" else "fail")
                        + " backend=" + (if (declared < 0) "unknown" else declared.toString())
                        + (if (ok) "" else " reason=" + reason)
            )
            return ok
        }

        /**
         * The backend to report, after verification.
         *
         * <p>NONE is never taken at face value: it is checked with one real write, and a successful
         * write upgrades the answer to LOCAL. A stale NONE is exactly what told users 「只读」 while
         * the sheet was sitting inside the target app.
         */
        @JvmStatic
        fun effectiveBackend(): Int {
            val declared = configBackend()
            if (declared == BACKEND_NONE) return if (probeWritable()) BACKEND_LOCAL else BACKEND_NONE
            return declared
        }

        /* ------------------------------------------------ 最近一次写入结果（药丸着色用） */

        /** Nothing has been written yet in this process. */
        const val W_UNTRIED = 0

        /** The last write landed. */
        const val W_OK = 1

        /** The last write was refused (permissions / IO / read-only proxy). */
        const val W_REFUSED = 2

        @Volatile
        private var lastWrite = W_UNTRIED

        @Volatile
        private var lastWriteReason: String? = null

        /** Reason codes, kept short so they fit a log line and a toast. */
        const val R_SVC_NULL = "svc_null"
        const val R_PREFS_NULL = "prefs_null"
        const val R_COMMIT_FALSE = "commit_false"
        const val R_IO = "io"

        /** No backend at all (`Config.BACKEND_NONE`): nothing to write through. */
        const val R_NO_BACKEND = "no_backend"

        private fun markWrite(ok: Boolean, reason: String?) {
            lastWrite = if (ok) W_OK else W_REFUSED
            lastWriteReason = if (ok) null else reason
            // A successful write proves a backend exists -- upgrade a stale "no channel" verdict
            // so the pill cannot keep saying 只读 after the channel came back.
            if (ok) probeState = 1
        }

        /** [W_UNTRIED] / [W_OK] / [W_REFUSED]. */
        @JvmStatic
        fun lastWriteState(): Int {
            return lastWrite
        }

        /** [R_SVC_NULL] / [R_PREFS_NULL] / [R_COMMIT_FALSE] / [R_IO]. */
        @JvmStatic
        fun lastWriteReason(): String? {
            return lastWriteReason
        }

        /**
         * Kept as a thin alias for older call sites: the real check is now
         * [probeWritable], which also tries the service channel and uses the `_probe`
         * key the lead specified. Two probes writing two different keys was just clutter.
         */
        @JvmStatic
        fun prefsWritable(): Boolean {
            return probeWritable()
        }

        /** True when a writable path is currently available. */
        @JvmStatic
        fun writable(): Boolean {
            return writePath() > 0
        }

        /** `ok` / `null`, for the write-failure logs. */
        private fun svcState(service: XposedService?): String {
            return if (service != null) "ok" else "null"
        }

        /** `ok` / `null` for the module instance the prefs fallback needs. */
        private fun moduleState(): String {
            try {
                return if (org.navkit.geoassist.H.module == null) "null" else "ok"
            } catch (t: Throwable) {
                return "null"
            }
        }

        @JvmStatic
        fun read(key: String): Boolean {
            return Config.visible(key)
        }

        @JvmStatic fun toolOrderEntry(context: android.content.Context): android.view.View =
                org.navkit.geoassist.AmapToolOrderEditor.entry(context)

        @JvmStatic fun toolOrderValues(): Map<String, *> = try {
            if (org.navkit.geoassist.CfgStore.embedded()) org.navkit.geoassist.CfgStore.readAll()
            else org.navkit.geoassist.App.svc()?.getRemotePreferences(Config.PREF_GROUP)?.all ?: Config.snapshot()
        } catch (_: Throwable) { Config.snapshot() }

        @JvmStatic fun writeToolOrder(ids: List<String>): Boolean {
            val encoded = try { ToolOrderCodec.encode(ids) } catch (_: Throwable) { return false }
            val ok = if (org.navkit.geoassist.CfgStore.embedded()) Config.put(Config.K_TOOLS_ORDER, encoded)
            else try {
                val p = org.navkit.geoassist.App.svc()?.getRemotePreferences(Config.PREF_GROUP) ?: return false
                ToolOrderCodec.persist(p, Config.K_TOOLS_ORDER, encoded)
            } catch (_: Throwable) { false }
            if (ok) apply(Config.K_TOOLS_ORDER)
            return ok
        }

        /**
         * True when the key has an <b>explicit</b> stored value.
         *
         * <p>Needed because `Config.visible()` cannot tell "unset" from "set to the default":
         * the mode-aware default for `float_enabled` only applies to keys the user never
         * wrote. Returns false when there is no backend at all (nothing is stored by definition).
         */
        @JvmStatic
        fun hasStored(key: String): Boolean {
            try {
                val p = Config.prefs()
                return p != null && p.contains(key)
            } catch (t: Throwable) {
                return false
            }
        }

        /**
         * The 地图兴趣点 switch, read the way the hooks read it.
         *
         * <p>Used by [NativeLabelAssets] to decide the mask it hands the native filter. The
         * key differs per vendor, which is why this is a per-panel method rather than a constant.
         */
        @JvmStatic
        fun mapPoiVisible(): Boolean {
            return Config.visible(Config.K_MAP_POI)
        }

        @JvmStatic
        fun mapPoiHiddenMask(): Int = org.navkit.geoassist.AmapPoiSettings.hiddenMask()

        /**
         * Persist one switch. Uses `commit()` rather than `apply()`: the user may
         * leave the map immediately after flipping a switch, and an async write would be lost.
         *
         * <p>Two paths, in this order, and <b>both are tried</b>:
         * <ol>
         *   <li>the framework service (`App.svc()`) -- writable in every build;</li>
         *   <li>`Config.put(...)` -- the local backend `amap-core2` added, which needs no
         *       framework channel at all and is therefore the path that works when the remote
         *       preferences never arrive (returns false when `Config.BACKEND_NONE`).</li>
         * </ol>
         * Every branch logs unconditionally: a switch that refuses to flip is a user-visible
         * failure, and 「服务未连接」 alone cannot say which of the two paths died.
         */
        @JvmStatic
        fun write(key: String, value: Boolean): Boolean {
            val service = try {
                org.navkit.geoassist.App.svc()
            } catch (ignored: Throwable) {
                null
            }
            if (service != null && !org.navkit.geoassist.CfgStore.embedded()) {
                try {
                    if (service.getRemotePreferences(Config.PREF_GROUP)
                            .edit().putBoolean(key, value).commit()
                    ) {
                        markWrite(true, null)
                        Log.i(TAG_WRITE, "event=cfg_write_ok key=" + key + " via=svc")
                        apply(key)
                        return true
                    }
                    Log.w(
                        TAG_WRITE, "event=cfg_write_fail key=" + key + " svc=ok module="
                                + moduleState() + " stage=svc reason=" + R_COMMIT_FALSE
                    )
                } catch (t: Throwable) {
                    Log.w(
                        TAG_WRITE, "event=cfg_write_fail key=" + key + " svc=ok module="
                                + moduleState() + " stage=svc reason=" + R_IO
                                + " err=" + t.javaClass.simpleName
                    )
                }
            } else {
                Log.w(
                    TAG_WRITE, "event=cfg_write_fail key=" + key + " svc=null module="
                            + moduleState() + " stage=svc reason=" + R_SVC_NULL
                )
            }
            try {
                if (Config.put(key, value)) {
                    markWrite(true, null)
                    Log.i(TAG_WRITE, "event=cfg_write_ok key=" + key + " via=prefs")
                    apply(key)
                    return true
                }
                val reason = if (configBackend() == BACKEND_NONE) R_NO_BACKEND else R_COMMIT_FALSE
                markWrite(false, reason)
                Log.w(
                    TAG_WRITE, "event=cfg_write_fail key=" + key + " svc=" + svcState(service)
                            + " module=" + moduleState() + " stage=prefs reason=" + reason
                )
            } catch (t: Throwable) {
                val reason = if (t is NullPointerException) R_PREFS_NULL else R_IO
                markWrite(false, reason)
                Log.w(
                    TAG_WRITE, "event=cfg_write_fail key=" + key + " svc=" + svcState(service)
                            + " module=" + moduleState() + " stage=prefs reason=" + reason
                            + " err=" + t.javaClass.simpleName
                )
            }
            // Third path: the LSPosed remote-preference file itself. getRemotePreferences(group)
            // in the host is backed by the *module package's* shared_prefs/<group>.xml, so writing
            // it from the module app is what actually makes a switch visible to 高德 when the
            // module has no running service channel (the standalone-module case).
            try {
                val ctx = App.ctx()
                if (ctx != null && ctx.getSharedPreferences(
                        org.navkit.geoassist.Config.PREF_GROUP,
                        Context.MODE_PRIVATE
                    ).edit().putBoolean(key, value).commit()
                ) {
                    markWrite(true, null)
                    Log.i(TAG_WRITE, "event=cfg_write_ok key=" + key + " via=module_prefs")
                    apply(key)
                    return true
                }
            } catch (t: Throwable) {
                Log.w(
                    TAG_WRITE, "event=cfg_write_fail key=" + key + " stage=module_prefs err="
                            + t.javaClass.simpleName
                )
            }
            return false
        }

        /**
         * Read one switch the way its <b>consumer</b> reads it when "on" means the literal stored
         * value rather than "the behaviour is suppressed".
         *
         * <p>Only `labels_on` uses this today: `AmapPoiLayer.install` gates on
         * `Config.selected(K_LABELS_ON)` (strict `Boolean.TRUE`), so its default is
         * false. Hydrating that row through [read] would answer true (the
         * `defaultVisible` fallback) and the switch would lie about the filter being on.
         */
        @JvmStatic
        fun readStrict(key: String): Boolean {
            try {
                return Config.selected(key)
            } catch (t: Throwable) {
                return false
            }
        }

        @JvmStatic
        fun invalidate() {
            try {
                Config.invalidate()
            } catch (ignored: Throwable) {
            }
        }

        /**
         * Read one <b>int</b>-valued key (the orb's appearance settings).
         *
         * <p>Separate from [read] because that one is the switch channel: it asks
         * `Config.visible()`, which resolves a missing key through `defaultVisible`
         * and returns a boolean. A slider value has no business in that table.
         *
         * <p>Reads the live [Config.prefs] rather than the 2 s snapshot, so a value the
         * user just released is visible to the very next call. Any failure (module instance not
         * ready, group missing) returns `fallback` -- the caller is the orb constructor and
         * must never be handed an exception.
         */
        @JvmStatic
        fun readInt(key: String, fallback: Int): Int {
            try {
                // Config.getInt 自己处理"后端不可用"（返回 fallback，不抛），比直接摸 prefs 稳。
                return Config.getInt(key, fallback)
            } catch (t: Throwable) {
                return fallback
            }
        }

        /**
         * Persist one int-valued key, same write order as [write]:
         * the embedded service first (writable in the integrated build), then the hook-side
         * preferences.
         *
         * <p>Refresh only the navigation header for its own key. Other numeric keys
         * are read by their consumers; none requires a home-page or map-label refresh.
         */
        @JvmStatic
        fun writeInt(key: String, value: Int): Boolean {
            val service = try {
                org.navkit.geoassist.App.svc()
            } catch (ignored: Throwable) {
                null
            }
            if (service != null && !org.navkit.geoassist.CfgStore.embedded()) {
                try {
                    // commit 返回 true 不代表值留得住：内置版里 remote 是只读代理，commit 说成功、
                    // 下次读还是旧值。必须回读校验，对不上就落到下面的 Config.put
                    // （内置版走 CfgStore 的 local+remote 合并路径）。
                    if (service.getRemotePreferences(Config.PREF_GROUP)
                            .edit().putInt(key, value).commit()
                        && Config.getInt(key, if (value == 0) 1 else 0) == value
                    ) {
                        markWrite(true, null)
                        Log.i(TAG_WRITE, "event=cfg_write_ok key=" + key + " via=svc")
                        invalidate()
                        if (key == Config.K_NAVI_INFO_PERCENT) org.navkit.geoassist.AmapNaviScale.refresh()
                        return true
                    }
                    Log.w(
                        TAG_WRITE, "event=cfg_write_fail key=" + key + " svc=ok module="
                                + moduleState() + " stage=svc reason=" + R_COMMIT_FALSE
                    )
                } catch (t: Throwable) {
                    Log.w(
                        TAG_WRITE, "event=cfg_write_fail key=" + key + " svc=ok module="
                                + moduleState() + " stage=svc reason=" + R_IO
                                + " err=" + t.javaClass.simpleName
                    )
                }
            } else {
                Log.w(
                    TAG_WRITE, "event=cfg_write_fail key=" + key + " svc=null module="
                            + moduleState() + " stage=svc reason=" + R_SVC_NULL
                )
            }
            try {
                if (Config.put(key, value)) {
                    markWrite(true, null)
                    Log.i(TAG_WRITE, "event=cfg_write_ok key=" + key + " via=prefs")
                    invalidate()
                    if (key == Config.K_NAVI_INFO_PERCENT) org.navkit.geoassist.AmapNaviScale.refresh()
                    return true
                }
                val reason = if (configBackend() == BACKEND_NONE) R_NO_BACKEND else R_COMMIT_FALSE
                markWrite(false, reason)
                Log.w(
                    TAG_WRITE, "event=cfg_write_fail key=" + key + " svc=" + svcState(service)
                            + " module=" + moduleState() + " stage=prefs reason=" + reason
                )
            } catch (t: Throwable) {
                val reason = if (t is NullPointerException) R_PREFS_NULL else R_IO
                markWrite(false, reason)
                Log.w(
                    TAG_WRITE, "event=cfg_write_fail key=" + key + " svc=" + svcState(service)
                            + " module=" + moduleState() + " stage=prefs reason=" + reason
                            + " err=" + t.javaClass.simpleName
                )
            }
            return false
        }

        /**
         * Push a freshly written switch into the running map.
         *
         * <p>The panel and the hooks share one process in the integrated build, so a toggle can be
         * applied to the view tree and to the native filter immediately. Without this the change
         * only became visible the next time the home page happened to be rebuilt -- which is what
         * made 「设置家」 and the tool switches look dead even though the write had landed.
         * Every step is best-effort: a failure here must never make the write look unsuccessful.
         */
        @JvmStatic
        fun apply(key: String?) {
            try {
                Config.invalidate(key)
            } catch (ignored: Throwable) {
            }
            try {
                NativeLabelAssets.refresh()
            } catch (ignored: Throwable) {
            }
        }
    }
}
