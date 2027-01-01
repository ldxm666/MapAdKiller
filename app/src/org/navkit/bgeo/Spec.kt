package org.navkit.bgeo

/**
 * 配置规格 —— **设置页与 Hook 侧共用同一份键名**，杜绝两侧漂移。
 *
 * 键值语义统一为「可见」布尔：
 *   true  = 显示（缺省）
 *   false = 隐藏
 * 总开关与逐项开关同语义，只是作用域不同（整块 / 单个入口）。
 *
 * 与 MapAdKiller（高德）的区别刻意做在这里：
 *   高德是一页长列表（十几个分组堆在 MainActivity 里），
 *   本模块是**两级**：MainActivity 只列分类，点进去 CategoryActivity 才看到该分类的项。
 */
class Spec private constructor() {

    /** 配置键；null 表示纯说明行（不可点） */
    class Row @JvmOverloads constructor(
        @JvmField val key: String?,
        @JvmField val title: String?,
        @JvmField val note: String?,
        /** true = 整块总开关 */
        @JvmField val master: Boolean,
        /** true = UI 显示反转（打开 = 保留/false，关闭 = 拦截/true） */
        @JvmField val invert: Boolean = false
    )

    class Cat {
        @JvmField
        val id: Int
        @JvmField
        val title: String?
        @JvmField
        val subtitle: String?
        @JvmField
        val rows: Array<Row>

        constructor(id: Int, title: String?, subtitle: String?, rows: Array<Row>) {
            this.id = id
            this.title = title
            this.subtitle = subtitle
            this.rows = rows
        }
    }

    /** 键值读取器：Hook 侧走 Cfg（XposedModule#getRemotePreferences），App 侧走 App.read（XposedService）。 */
    fun interface Read {
        fun visible(key: String): Boolean
    }

    companion object {

        // ── 键名 ───────────────────────────────────────────────────────────
        /** 底部五入口栏 整栏总开关 */
        const val K_BAR = "ui_bottom_bar"
        /** 单 tab：K_TAB + 标签文本 */
        const val K_TAB = "tab_"
        /** 工具宫格 整块总开关 */
        const val K_TOOLS = "ui_tool_grid"
        /** 首页工具面板排成一行、压掉第二行空白。true = 已优化。 */
        const val K_HOME_TOOLS_COMPACT = "home_tools_compact"
        /** 单格：K_TOOL + 文案 */
        const val K_TOOL = "tool_"
        /** 回家/去公司 整行总开关 */
        const val K_HC = "ui_home_company"
        const val K_HC_HOME = "hc_home"
        const val K_HC_COMPANY = "hc_company"
        const val K_HC_SETTING = "hc_setting"
        /** 天气 总开关 */
        const val K_WEATHER = "ui_weather"
        /** 地图右侧原生天气条「21°C 27 限行」 */
        const val K_WX_MAP = "wx_map"
        /** 底部行程/天气卡（Talos 渲染） */
        const val K_WX_CARD = "wx_card"
        const val K_AI_NOW = "ai_now_card"
        const val K_MAP_POI = "map_poi"
        /** 地图浮层挂件：左下角「低碳能量」气泡 + 「一键穿越」浮标。 */
        const val K_ROUTE_WIDGET = "route_widget"
        /** 路线详情中间插入的横幅广告。 */
        const val K_ROUTE_AD = "route_ad"
        /** 路线页底部「探索××周边」三图推荐卡。 */
        const val K_ROUTE_EXPLORE = "route_explore"
        /** 路线页底部「特惠打车」领券条。 */
        const val K_ROUTE_TAXI = "route_taxi"
        /** 首页出行方式快捷格里的「古今地图」入口。 */
        const val K_ROUTE_GUJIN = "route_gujin"
        /** 搜索框下面那排快捷入口（美食 / 加油站 / 景点 / 厕所 / 酒店…）。默认显示。 */
        const val K_SEARCH_CHIPS = "search_chips"
        const val K_SEARCH_CATEGORIES = "search_categories"
        const val K_SEARCH_VOICE = "search_voice"

        // ── 推荐信息流（展开态：频道栏 + 优质内容精选 + 推荐卡片，全部由 Talos 渲染） ──
        /** 整块推荐信息流 = component_container6 */
        const val K_FEED = "ui_feed"
        /** 频道栏「推荐 / 看世界 / 成都市 …」 */
        const val K_FEED_CHIPS = "feed_chips"
        /** 「优质内容精选」标题及其下方的推荐卡片 */
        const val K_FEED_QUALITY = "feed_quality"

        // ── 「我的」页（user_center_talos_container，同样全是 Talos 渲染） ──────
        /** 顶部图标宫格：收藏/历史行程/语音包/导航车标/臻享会员 + 订单/街景打卡/度小满/我的店铺/离线地图 */
        const val K_MINE_GRID = "mine_grid"
        const val K_MINE_VOICE = "mine_voice"
        const val K_MINE_CAR = "mine_car"
        /** 「导航车标」区块（与宫格里的同名入口是两回事） */
        const val K_MINE_CARNAV = "mine_carnav"
        const val K_MINE_SPORT = "mine_sport"
        const val K_MINE_BUILD = "mine_build"
        /** Separate render-loop cards; never alter shared phoneInfo.gk or server data. */
        const val K_MINE_OPS = "mine_ops"
        const val K_MINE_AD = "mine_ad"
        const val K_MINE_SKIN_PROMOTION = "mine_skin_promotion"
        /** 右上角红色「签到 / 领现金」悬浮按钮 */
        const val K_MINE_SIGN = "mine_sign"

        /** Master gate (default on). Off renders the complete original card model. */
        const val K_MINE_APPLY = "mine_apply"

        /**
         * 地点详情页（长按地图 / POI 详情）三块推广位。默认**已移除**。
         *
         * <p>这一页是本地 H5 模板（{@code cards/&#42;.umd.min.js} 一张卡一块），
         * 摘除点在 {@code js/app.*.js} 的 Vuex {@code setPageData} 入参上，
         * 见 {@link BaiduPoiAds}。等价于原生列表的 {@code getItemCount}：
         * 卡片不进 groupDataList ⇒ {@code v-for} 连占位壳都不生成，天然不留白。
         */
        const val K_POI_GUESS = "poi_guess_search"
        const val K_POI_REC = "poi_nearby_rec"
        const val K_POI_CARDS = "poi_nearby_cards"
        /** 第二排：在线房源 / 周边小区·周边新楼盘 / 社区生活 */
        const val K_POI_HOUSE = "poi_house_listing"
        const val K_POI_ESTATE = "poi_nearby_estate"
        const val K_POI_LIFE = "poi_community_life"
        /** 第三排：详情页里零散的运营/推广位（带「广告」角标的那类）。 */
        const val K_POI_MISC = "poi_misc_promo"
        /**
         * 地点详情 / 地图页 / 搜索联想中的酒店房价、酒景套餐、附近酒店推荐与预订介绍。
         * 默认隐藏（false）；打开后保留相关酒店信息，非酒店推广仍始终去除。
         */
        const val K_POI_HOTEL_INFO = "poi_hotel_info"

        /**
         * 各键的默认「可见」值。
         *
         * v0.4.0 起默认值跟着**能力**走：
         *   - 「我的」页总闸默认**开**（数据层方案失效安全，最坏情况是不生效，不会白屏）；
         *   - 广告/运营卡（{@link #K_MINE_OPS}）与热门活动（{@link #K_MINE_AD}）默认**关（隐藏）**
         *     —— 用户要的就是它们消失，其余区块默认保持原样。
         */
        /** 非核心 / 金融 / 运营类首页工具默认隐藏，导航出行工具默认显示。 */
        private val TOOLS_DEFAULT_OFF: Set<String> = java.util.HashSet(listOf(
                "实时公交", "订酒店", "问一问", "优惠加油", "加油充电", "更多",
                "顺风车", "爱去榜", "租车", "叫代驾", "录语音包",
                "智行", "新能源", "停车助手", "新手导航", "现金签到", "测距",
                "特价拼车", "特惠打车", "火车机票", "找充电桩", "记录车位", "车位预约",
                "连接车机", "手车互联", "ETC", "道路救援", "旅游", "美食团购",
                "休闲娱乐", "全民共建", "低碳星球", "足迹", "收藏", "语音包", "运动",
                "度小满借钱", "极速借款", "借钱", "出行保", "红包卡券", "订单"
        ))

        /**
         * 纯广告 / 推广位：默认无条件全部去除，不提供开关，并忽略任何旧版偏好值。
         * 注意保留 K_FEED (component_container6) 容器本身可见，以免误伤位于其中的天气卡与通勤卡，
         * 仅强制关闭 K_FEED_CHIPS（频道栏）与 K_FEED_QUALITY（推荐信息流内容）。
         */
        @JvmField
        val ALWAYS_BLOCKED_KEYS: Set<String> = java.util.Collections.unmodifiableSet(
                java.util.LinkedHashSet(
                        listOf(
                                K_FEED_CHIPS, K_FEED_QUALITY,
                                K_POI_GUESS, K_POI_REC, K_POI_CARDS,
                                K_POI_HOUSE, K_POI_ESTATE, K_POI_LIFE, K_POI_MISC,
                                K_ROUTE_WIDGET, K_ROUTE_AD, K_ROUTE_EXPLORE, K_ROUTE_TAXI, K_ROUTE_GUJIN,
                                K_MINE_OPS, K_MINE_AD, K_MINE_SIGN
                        )
                )
        )

        @JvmStatic
        fun isAlwaysBlocked(key: String?): Boolean = key != null && ALWAYS_BLOCKED_KEYS.contains(key)

        @JvmStatic
        fun defaultVisible(key: String?): Boolean {
            if (isAlwaysBlocked(key)) return false
            // 首页工具面板紧凑排列：默认**关**。上一版把父容器高度压塌过（图标被裁、压到下一行），
            // 真机确认干净之前不上线。
            if (K_HOME_TOOLS_COMPACT == key || org.navkit.core.AppSlimmer.K_SLIM_AUTO == key || Cfg.K_DEBUG == key) return false
            if (K_AI_NOW == key || K_POI_HOTEL_INFO == key || K_MINE_SKIN_PROMOTION == key) return false
            if (key != null && key.startsWith(K_TOOL)) {
                return !TOOLS_DEFAULT_OFF.contains(key.substring(K_TOOL.length))
            }
            // 地图标注：总开关 + 13 个分类 + 长尾桶，默认全部「关（隐藏）」。
            // 这里必须和 BaiduLabelSettings.rows() 的默认值、BaiduPoiLayer.hiddenCategories()
            // 的缺省值保持一致 —— 三处任何一处不同，设置页显示「开」而实际在隐藏。
            if (isPoiKey(key)) return false
            return true
        }

        /** 是不是「地图标注」那一族键（总开关 / 13 个分类 / 长尾桶）。 */
        @JvmStatic
        fun isPoiKey(key: String?): Boolean {
            if (K_MAP_POI == key || BaiduLabelSettings.KEY_OTHER == key) return true
            for (c in BaiduLabelSettings.CATS) if (c.key == key) return true
            return false
        }

        /** Enabling an individual card also enables its otherwise blocking master. */
        @JvmStatic
        fun isMineChild(key: String): Boolean {
            return key == K_MINE_GRID || key == K_MINE_CAR || key == K_MINE_VOICE ||
                    key == K_MINE_CARNAV || key == K_MINE_SPORT || key == K_MINE_BUILD ||
                    key == K_MINE_OPS || key == K_MINE_AD || key == K_MINE_SIGN
        }

        /** Legacy implementation only; no production hook uses this shared gate. */
        @JvmStatic
        fun opsHidden(): Boolean {
            return !Cfg.visible(K_MINE_OPS, defaultVisible(K_MINE_OPS))
                    || !Cfg.visible(K_MINE_CARNAV, defaultVisible(K_MINE_CARNAV))
        }

        /** 「我的」页规则是否启用（默认开；关掉则整页完全不受影响） */
        @JvmStatic
        fun mineEnabled(): Boolean {
            return Cfg.visible(K_MINE_APPLY, defaultVisible(K_MINE_APPLY))
        }

        /**
         * 「我的」页**强制清除**（不给开关，属于广告/运营卡）：
         * 西湖问答、天天领钱、出行保、借钱、热门活动。
         * 每项是一组文案锚点：同一容器内命中全部锚点才算该卡（出行保/借钱左右并排，所以同组出现）。
         */
        @JvmField
        val MINE_FORCE: Array<Array<String>> = arrayOf(
                arrayOf("西湖属于哪个省？", "答对领钱"),
                arrayOf("天天领钱"),
                arrayOf("出行保", "借钱"),
                arrayOf("热门活动")
        )

        /**
         * 「我的」页顶部图标宫格的文案（真机 TREE 实测）。
         * 宫格整块 = 同时含 ≥6 个这些文案、且**不含任何 MINE_SECTION_ANCHORS** 的容器。
         */
        @JvmField
        val MINE_GRID_TEXTS: Array<String> = arrayOf(
                "收藏", "历史行程", "语音包", "臻享会员", "订单",
                "街景打卡", "度小满", "我的店铺", "离线地图"
        )

        /**
         * 我的页各区块的标题锚点 —— 用来做**消歧**：
         * 候选容器如果同时含别的区块锚点，说明它是包了好几块的壳，一律拒绝
         * （v0.1.7 白屏/误伤就是被这种"壳"命中的）。
         *
         * 实测修正：「全民共建」那一块的标题是**图片徽章**，TextView 里只有「反馈中心」，
         * 所以它的锚点必须用「反馈中心」——用「全民共建」永远匹配不到（用户实测关不掉）。
         */
        @JvmField
        val MINE_SECTION_ANCHORS: Array<String> = arrayOf(
                "天天领钱", "出行保", "借钱", "热门活动",
                "热门语音", "我的车", "百度运动", "反馈中心"
        )

        // ── 分类 id ────────────────────────────────────────────────────────
        const val CAT_BAR = 0
        const val CAT_TOOLS = 1
        const val CAT_HC = 2
        const val CAT_WX = 3
        const val CAT_DIAG = 4
        const val CAT_FEED = 5
        const val CAT_MINE = 6
        const val CAT_MAP = 7
        const val CAT_SEARCH = 8
        const val CAT_ROUTE = 9
        const val CAT_POI = 10

        /** 频道栏文案锚点（需同一容器内同时命中 ≥2 个才算频道栏，避免误伤卡片文案） */
        @JvmField
        val CHIP_ANCHORS: Array<String> = arrayOf("推荐", "看世界", "成都市")
        /** 优质内容精选标题锚点 */
        const val QUALITY_ANCHOR = "优质内容精选"

        /** 底部栏 5 个入口（截图 + 真机树实证的顺序） */
        @JvmField
        val TABS: Array<String> = arrayOf("首页", "周边", "长按说话", "打车", "我的")

        /**
         * 工具宫格文案。
         *
         * 真机取证（v0.1.5 probe，把每个格子的文案打进 logcat）实测三行是：
         *   row1 = 驾车 / 公共交通 / 打车 / 步行 / 骑行
         *   row2 = 实时公交 / 订酒店 / 问一问 / 优惠加油 / 顺风车 / 更多
         *   row3 = 爱去榜 / 租车 / 叫代驾 / 录语音包 / 更多
         *
         * <p>22.0.50 起宫格换了文案（真机截图实测）：
         *   row1 = 驾车 / 公共交通 / 打车 / 步行
         *   row2 = 智行 / 新能源 / 停车助手
         *   row3 = 新手导航 / 现金签到 / 测距
         * 新文案同样加进清单 —— 否则设置页不会为它们生成开关，格子就只能整块开关、不能单点控制。
         *
         * 也就是说宫格内容是**服务端下发**的，行数/文案会变（这正是"第三行没有开关"的根因）。
         * 因此除了这份静态清单，设置页还会合并 hook 侧回报的**实际发现文案**（见 Spec.mergeDiscovered），
         * 未知文案在没被回报前一律保持可见（失效安全）。
         */
        @JvmField
        val TOOLS: Array<String> = arrayOf(
                "驾车", "公共交通", "打车", "步行", "骑行",
                "地铁图", "离线地图", "加油充电", "3D地球", "行程助手",
                "实时公交", "订酒店", "问一问", "优惠加油", "更多",
                "顺风车", "爱去榜", "租车", "叫代驾", "录语音包",
                "智行", "新能源", "停车助手", "新手导航", "现金签到", "测距",
                "乘车码", "3D实景", "火车机票", "特价拼车", "特惠打车",
                "自动驾驶", "货车", "摩托车", "车道巡航", "位置共享",
                "常用地址", "历史行程", "组队出行", "车主服务", "找充电桩",
                "记录车位", "车位预约", "连接车机", "手车互联", "ETC",
                "道路救援", "充电桩地图", "停车场地图", "旅游", "美食团购",
                "休闲娱乐", "全民共建", "低碳星球", "足迹", "收藏",
                "语音包", "运动", "度小满借钱", "极速借款", "借钱",
                "出行保", "红包卡券", "订单", "IP广场",
                "骑手地图", "开始跑步", "跑步路线", "货车行程", "骑行路线",
                "看新车", "高价卖车", "爱车估值", "我的店铺", "跑腿", "我的旅程", "皮肤",
                "看好房", "语音玩法", "发起护航", "玩转地图", "马克地图", "出游攻略", "街景打卡",
                "电影院", "地点报错", "驾驶培训", "新增地点", "旅游攻略", "高铁游", "丽人美发", "拍照赚钱"
        )

        /** hook 侧发现、经广播回报上来的额外格子文案（设置页合并展示） */
        private val DISCOVERED = java.util.LinkedHashSet<String>()

        @JvmStatic
        fun toolLabel(title: String?): String? = when (val name = title?.trim()) {
            null, "" -> null
            "公交地铁" -> "公共交通"
            "ＩＰ广场", "IP 广场" -> "IP广场"
            else -> name
        }

        /** 追加发现到的宫格文案；返回是否有变化（有变化需要让 CATS 缓存失效） */
        @JvmStatic
        fun mergeDiscovered(labels: Collection<String?>?): Boolean {
            if (labels == null || labels.isEmpty()) return false
            synchronized(Spec::class.java) {
                var changed = false
                for (s in labels) {
                    val t = toolLabel(s) ?: continue
                    if (t.length > 32 || t.any(Char::isISOControl)) continue
                    if (DISCOVERED.add(t)) changed = true
                }
                if (changed) CATS = null   // 让设置页下次重建分类时带上新文案
                return changed
            }
        }

        /** 静态清单 ∪ 已发现文案 */
        private fun allToolLabels(): Array<String> {
            synchronized(Spec::class.java) {
                val all = java.util.LinkedHashSet<String>()
                for (i in TOOLS.indices) all.add(TOOLS[i])
                all.addAll(DISCOVERED)
                return all.toTypedArray()
            }
        }

        // ── 已发现文案的**持久化** ───────────────────────────────────────────
        // 广播接收（ReportReceiver）与面板渲染都在宿主进程里，但进程会被回收；
        // 只靠内存里的 DISCOVERED，重开百度后新格子的开关又会消失。所以落盘，
        // 进程启动时（BaiduHooks.install）读回。

        /** 与 ReportReceiver 同一个 SharedPreferences 文件名 */
        const val P_DISCOVERED = ReportReceiver.P
        private const val KEY_DISCOVERED = "discovered_tools"
        private const val SEP = "\n"

        @Volatile
        private var sCtx: android.content.Context? = null
        @Volatile
        private var sLoaded = false

        /** 宿主进程 Application（由 BaiduHooks.install 注入）；为 null 时退化为纯内存模式。 */
        @JvmStatic
        fun attach(ctx: android.content.Context?) {
            if (ctx != null) sCtx = ctx.applicationContext
        }

        /** 把已发现文案落盘（逗号/换行分隔；文案里不会含换行） */
        @JvmStatic
        fun persistDiscovered() {
            synchronized(Spec::class.java) {
                val c = sCtx
                if (c == null) return
                try {
                    val sb = StringBuilder()
                    for (s in DISCOVERED) { if (sb.length > 0) sb.append(SEP); sb.append(s) }
                    c.getSharedPreferences(P_DISCOVERED, android.content.Context.MODE_PRIVATE)
                            .edit().putString(KEY_DISCOVERED, sb.toString()).commit()
                } catch (t: Throwable) {
                    H.log(android.util.Log.WARN, MainHook.TAG, "discovered persist failed: " + t)
                }
            }
        }

        /** 进程启动时读回已发现文案；只在拿到有效 Context 后锁存 sLoaded。 */
        @JvmStatic
        fun loadDiscovered() {
            if (sLoaded) return
            val c = sCtx ?: return
            sLoaded = true
            try {
                val raw = c.getSharedPreferences(P_DISCOVERED, android.content.Context.MODE_PRIVATE)
                        .getString(KEY_DISCOVERED, "")
                if (raw == null || raw.length == 0) return
                val list = java.util.ArrayList<String>()
                for (s in raw.split(SEP)) if (s.isNotEmpty()) list.add(s)
                if (mergeDiscovered(list)) {
                    H.log(android.util.Log.INFO, MainHook.TAG,
                            "discovered tool labels restored: " + list.size)
                }
            } catch (t: Throwable) {
                H.log(android.util.Log.WARN, MainHook.TAG, "discovered load failed: " + t)
            }
        }

        /**
         * 供 **hook 侧** 使用的同一份清单（静态清单 ∪ 已发现文案）。
         *
         * <p>必须与设置页用同一份，否则会出现「设置页有开关、勾了却不生效」：
         * 设置页按 {@link #allToolLabels()} 生成开关，hook 侧若只遍历静态 {@link #TOOLS}，
         * 那么新发现文案的键在 hook 侧根本不被查询，开关就是个摆设。
         */
        @JvmStatic
        fun toolLabels(): Array<String> {
            synchronized(Spec::class.java) {
                return allToolLabels()
            }
        }

        @Volatile
        private var CATS: Array<Cat>? = null

        @JvmStatic
        fun cats(): Array<Cat> {
            synchronized(Spec::class.java) {
                val cached = CATS
                if (cached != null) return cached
                val bar = arrayOfNulls<Row>(1 + TABS.size)
                bar[0] = Row(K_BAR, "显示底部入口栏", "所有开关统一：打开 = 显示保留，关闭 = 去除隐藏。", true)
                for (i in TABS.indices) bar[i + 1] = Row(K_TAB + TABS[i], TABS[i], if (i == 0) "整栏显示时保留首页，确保可以返回地图。" else null, false)
                val toolList = allToolLabels()
                val tools = arrayOfNulls<Row>(1 + toolList.size)
                tools[0] = Row(K_TOOLS, "显示首页工具宫格", "关闭后所有首页工具入口一起去除。", true)
                for (i in toolList.indices) tools[i + 1] = Row(K_TOOL + toolList[i], toolList[i], null, false)
                val built = arrayOf<Cat>(
                        Cat(CAT_HC, "首页 · 回家 / 去公司", "广告与推广默认全部去除；以下仅保留功能项（打开 = 显示，关闭 = 去除）。", arrayOf<Row>(
                                Row(K_HC, "显示通勤地址栏", null, true), Row(K_HC_HOME, "回家 / 设置家", null, false), Row(K_HC_COMPANY, "去公司 / 设置公司", null, false), Row(K_HC_SETTING, "地址管理入口", "百度原生的通勤地址管理按钮。", false))),
                        Cat(CAT_WX, "首页 · 天气 / 行程栏", "打开 = 显示，关闭 = 去除；地图天气条与首页卡片分别控制。", arrayOf<Row>(
                                Row(K_WEATHER, "显示天气 / 行程栏", null, true), Row(K_WX_MAP, "地图天气条", null, false), Row(K_WX_CARD, "底部行程 / 天气卡", null, false),
                                Row(K_AI_NOW, "AI此刻 / 首页主提示卡", "包含 AI 天气和行程主提示；重开百度生效。", false))),
                        Cat(CAT_TOOLS, "首页工具", "打开 = 显示，关闭 = 从首页工具宫格去除；保留原有点击功能。", tools.requireNoNulls()),
                        Cat(CAT_SEARCH, "搜索与地点详情", "分别控制首页和搜索页的快捷入口，以及地点详情中的酒店预订信息。", arrayOf<Row>(
                                Row(K_SEARCH_CHIPS, "首页搜索框快捷入口", "控制首页搜索框下方的快捷入口。", false),
                                Row(K_SEARCH_CATEGORIES, "搜索页分类图标", "控制搜索页上方的美食、酒店、景点等图标，家、公司、收藏仍保留。", false),
                                Row(K_SEARCH_VOICE, "搜索页「点我说话」", "控制搜索页底部的语音入口，输入框和键盘的麦克风仍可使用。", false),
                                Row(K_POI_HOTEL_INFO, "酒店价格与预订介绍", "打开 = 保留地点详情中的酒店房价、酒景套餐、附近酒店推荐卡片、地图酒店价格气泡/紫标及搜索联想酒店入口；关闭 = 默认去除（查看酒店自身基础详情与主动搜酒店不受影响）。重进页面生效。", false))),
                        Cat(CAT_MAP, "地图图层", "打开 = 显示对应兴趣点与店名，关闭 = 去除隐藏；地名、街道与路网始终保留。改动后需彻底关闭再打开百度。", BaiduLabelSettings.rows()),
                        Cat(CAT_MINE, "我的页", "广告与推广卡片默认全部去除；以下仅保留功能卡片（打开 = 显示，关闭 = 去除）。", arrayOf<Row>(
                                Row(K_MINE_VOICE, "热门语音", null, false),
                                Row(K_MINE_CAR, "我的车", null, false), Row(K_MINE_CARNAV, "导航车标（区块）", null, false),
                                Row(K_MINE_BUILD, "全民共建 / 反馈中心", null, false), Row(K_MINE_SPORT, "百度运动", null, false),
                                Row(K_MINE_GRID, "顶部图标宫格", null, false),
                                Row(K_MINE_SKIN_PROMOTION, "我的页皮肤推广浮层", null, false))),
                        Cat(CAT_BAR, "底栏", "打开 = 显示该标签，关闭 = 去除隐藏（剩余入口均分）。", bar.requireNoNulls()),
                        Cat(CAT_DIAG, "特殊功能", "百度 22.3.0 适配；所有扩展控制、后台省电、应用瘦身与诊断统一在此。后台项：打开 = 允许运行，关闭 = 拦截省电，改动后需强停重开百度。", arrayOf<Row>(
                                Row(Cfg.K_PUSH_HARD_OFF, "推送长连接（硬档）", "打开 = 允许推送长连接；关闭 = 彻底拦截以省电。", false, true),
                                Row(Cfg.K_PUSH_OFF, "推送消息处理", "打开 = 正常收发推送；关闭 = 拦截推送消息。", false, true),
                                Row(Cfg.K_PUSH_KILL_OFF, "推送通道服务（激进档）", "打开 = 保留服务；关闭 = 通道服务起来即退出。", false, true),
                                Row(Cfg.K_BG_SERVICE_OFF, "后台常驻服务", "打开 = 保留后台服务；关闭 = 拦截更新等非必要常驻服务。", false, true),
                                Row(Cfg.K_TIMER_OFF, "后台周期定时任务", "打开 = 保留定时唤醒；关闭 = 拦截 Alarm / Job / Work。", false, true),
                                Row(Cfg.K_WIDGET_OFF, "桌面小组件周期刷新", "打开 = 允许标准刷新；关闭 = 拦截周期更新广播。", false, true),
                                Row(Cfg.K_TRACK_OFF, "第三方统计埋点", "打开 = 允许统计上报；关闭 = 阻止统计 SDK 初始化。", false, true),
                                Row(K_MINE_APPLY, "启用「我的」页精简规则（总控）", "关闭后还原「我的」页功能卡片（纯广告卡片仍始终去除）。", true),
                                Row(org.navkit.core.AppSlimmer.K_SLIM_AUTO, "启动时自动瘦身清理", "每 24 小时自动清理开屏缓存、崩溃日志与临时安装包（保留账号与离线地图）。", false),
                                Row(Cfg.K_DEBUG, "调试日志", "记录适配与钩子诊断日志；重开百度生效。", false)))
                )
                CATS = built
                return built
            }
        }

        @JvmStatic
        fun cat(id: Int): Cat {
            val all = cats()
            for (i in all.indices) if (all[i].id == id) return all[i]
            return all[0]
        }

        /** Hook 侧读取器 */
        @JvmField
        val HOOK_READ: Read = Read { key -> Cfg.visible(key, defaultVisible(key)) }

        /** App 侧读取器 */
        @JvmField
        val APP_READ: Read = Read { key -> App.read(key, defaultVisible(key)) }

        @JvmStatic
        fun isCommuteChild(key: String?): Boolean =
            key == K_HC_HOME || key == K_HC_COMPANY || key == K_HC_SETTING

        /**
         * 「实际上会不会被隐藏」——天气总开关关掉时，两个子项一并视为隐藏，
         * 这样设置页显示的计数与 Hook 侧真实行为一致。
         */
        @JvmStatic
        fun effectiveVisible(key: String?, r: Read): Boolean {
            if (key == null) return true
            if (isAlwaysBlocked(key)) return false
            if (key.startsWith(K_TAB) && !r.visible(K_BAR)) return false
            if (key.startsWith(K_TOOL) && !r.visible(K_TOOLS)) return false
            if (isCommuteChild(key) && !r.visible(K_HC)) return false
            if ((K_WX_MAP == key || K_WX_CARD == key || K_AI_NOW == key) && !r.visible(K_WEATHER)) return false
            if ((K_FEED_CHIPS == key || K_FEED_QUALITY == key) && !r.visible(K_FEED)) return false
            if (key.startsWith("mine_") && K_MINE_APPLY != key && K_MINE_SKIN_PROMOTION != key && !r.visible(K_MINE_APPLY)) return true
            if ((K_TAB + TABS[0]) == key) return true
            return r.visible(key)
        }

        /** 该分类里被隐藏的项数（不含总开关自身），用于一级页摘要 */
        @JvmStatic
        fun hiddenCount(c: Cat, r: Read): Int {
            var n = 0
            for (i in c.rows.indices) {
                val row = c.rows[i]
                if (row.master) continue
                if (!effectiveVisible(row.key, r)) n++
            }
            return n
        }
    }
}
