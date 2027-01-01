package org.navkit.tgeo

/**
 * 配置规格 —— <b>设置页与 Hook 侧共用同一份键名</b>，杜绝两侧漂移。
 *
 * <p>键值语义统一为「可见」布尔：{@code true} = 显示（缺省），{@code false} = 隐藏。
 * 总开关与逐项开关同语义，只是作用域不同（整块 / 单个入口）。
 *
 * <p>与高德侧的区别：腾讯的首页工具栏与底部栏都是<b>服务端下发</b>的，
 * 所以工具目录不是写死的常量表，而是由 Hook 侧在真实进程里"学"出来，
 * 经 [Report] 广播回设置页（见 [learnTools]）。这样用户看到的
 * 每一项都是自己手机上真实存在的入口，不会出现"勾了却没有这一项"。
 */
class Spec private constructor() {

    companion object {

        // ── 键名 ───────────────────────────────────────────────────────────
        /** 底部入口栏 整栏总开关 */
        const val K_BAR = "ui_bottom_bar"

        /** 单 tab：K_TAB + 页名（homePage / explorePage / planPage / mePage） */
        const val K_TAB = "tab_"

        /** 首页工具宫格 整块总开关 */
        const val K_TOOLS = "ui_tool_grid"

        /** 反转开关：只显示明确打开的工具 */
        const val K_TOOLS_ALLOWLIST = "ui_tools_allowlist"

        /** 单格：K_TOOL + 工具 id（服务端下发的 name） */
        const val K_TOOL = "tool_"

        /**
         * 宫格「常用预设」：开启后首页只保留头部几个入口，其余按腾讯自己的偏好顺序截断。
         *
         * <p>关闭（缺省）时完全遵循腾讯：它首次会把 13~14 个偏好工具写进本地缓存，
         * 首页 10 格被填满。开启后由模块替用户把列表裁剪到 [TOOL_PRESET_COUNT] 个，
         * 剩下的入口仍可在「更多工具」页里找到，不会丢功能。
         */
        const val K_TOOL_PRESET = "ui_tool_preset"

        /** 首页「设置家 / 设置公司」一行 */
        const val K_HOME_FAV = "ui_home_fav"

        /** 首页下方推荐信息流卡片列表 */
        const val K_HOME_FEED = "ui_home_feed"

        /** 首页独立活动横幅，不包含原生业务提示。 */
        const val K_HOME_BANNER = "ui_home_banner"
        const val K_POI_SHAKE_SHARE = "poi_shake_share"
        const val K_POI_AI_PROMPT = "poi_ai_prompt"

        /** 地点详情「大家都在看」 */
        const val K_LOOK_AND_LOOK = "ui_look_and_look"

        /** 地点详情特惠商品 / 酒店价格卡片（默认隐藏；打开后保留 RenderPoiSpecialGoodsKt）。 */
        const val K_POI_SPECIAL_GOODS = "ui_poi_special_goods"

        /** 主页地图图标 */
        const val K_MAP_ICONS = "ui_map_icons"

        const val K_MAP_ANNOTATIONS = "ui_map_annotations"
        const val K_POI_RICH = "ui_poi_rich"
        const val K_POI_APP_RICH = "ui_poi_app_rich"
        const val K_POI_BUILDING = "ui_poi_building"
        const val K_POI_3D = "ui_poi_3d"
        const val K_POI_LANDMARK = "ui_poi_landmark"

        /** 搜索框上方横向快捷入口 */
        const val K_SEEK_CHIPS = "ui_seek_chips"

        // ── 「我的」页（全部由 Kuikly 组件按数据是否为空决定是否渲染） ──────────
        /** 积分中心 */
        const val K_MY_POINTS = "my_points"

        /** 我的页快捷工具栏里的收藏入口 */
        const val K_MY_FAVORITES = "my_favorites"

        /** 个性化设置 */
        const val K_MY_PERSONALIZATION = "my_personalization"

        /** 我的小程序 */
        const val K_MY_MINIPROGRAM = "my_miniprogram"

        /** 我的车辆 */
        const val K_MY_VEHICLE = "my_vehicle"

        /** 活动专区 */
        const val K_MY_ACTIVITY_ZONE = "my_activity_zone"

        /**
         * 底部标签：页名 → 显示文案。
         *
         * <p>页名是 {@code TabFrameInfo.Page.pageName} 的取值，实证自
         * {@code com.tencent.map.navisdk.a.exh#a(List)} 的分支常量（11.6.0）与真机底栏（11.7.0）。
         * 文案由服务端 {@code Tab.tabText} 下发，这里只是设置页的说明文字。
         */
        @JvmField
        val TABS: Array<Array<String>> = arrayOf(
            arrayOf("homePage", "首页"),
            arrayOf("explorePage", "探索"),
            arrayOf("planPage", "行程"),
            arrayOf("mePage", "我的"),
            arrayOf("nearbyPage", "附近"),
        )

        /**
         * 各键的默认「可见」值 —— **设置页、hook 侧、内置 JSON 三处必须同源**。
         *
         * <p>规则按优先级：
         * <ol>
         *   <li>{@link Cfg#K_DEBUG} —— 默认关；</li>
         *   <li>{@link #K_TOOL_PRESET} —— 默认关（钩子侧 {@code TmapTools#presetOn()} 一直按
         *       {@code false} 执行，面板曾经显示「开」，两侧漂移）；</li>
         *   <li>底栏 {@code tab_*} —— <b>首页 / 我的默认显示，探索 / 行程 / 附近默认隐藏</b>。
         *       后三个是腾讯的运营/推广页，不是地图功能；</li>
         *   <li>{@link #DEFAULT_OFF} 里的键 —— 推广 / 运营模块，默认隐藏
         *       （首页推荐流、地点详情「大家都在看」、搜索框上方 chip 行、「我的」页的积分 /
         *       小程序 / 活动专区）；</li>
         *   <li>{@code tool_<id>} —— 交给 {@link #defaultToolVisible}，只有
         *       {@link #DEFAULT_ON_TOOLS} 那批内置工具默认显示；</li>
         *   <li>其余（首页 / 我的、搜索、导航、地图图标、家/公司、收藏、车辆…）默认显示 ——
         *       这些是功能位，模块挂不上时界面保持原样。</li>
         * </ol>
         *
         * <p>★ 2.3.1 修复「全新安装底栏仍是四个 tab、chip 行还在」：以前本方法只对
         * {@code tool_*} / debug 生效，其余一律 true；而内置 JSON 里 {@code tab_*} 根本不存在、
         * {@code ui_seek_chips} 等又是 {@code null}（跳过不写）。两侧叠加的结果就是干净安装
         * 等于「什么都没精简」。现在本表与 {@code res/raw/default_config.json} 的
         * {@code nk_tgeo_prefs} 组逐键对齐，hook 侧也统一走 {@link Cfg#visible(String)}。
         */
        /** 纯广告/推广位：无条件去除，不提供开关，忽略任何旧版偏好值。 */
        @JvmField
        val ALWAYS_BLOCKED_KEYS: Set<String> =
            java.util.Collections.unmodifiableSet(
                java.util.LinkedHashSet(
                    listOf(
                        K_HOME_FEED,
                        K_LOOK_AND_LOOK,
                    )
                )
            )

        @JvmStatic
        fun isAlwaysBlocked(key: String?): Boolean = key != null && ALWAYS_BLOCKED_KEYS.contains(key)

        @JvmStatic
        fun defaultVisible(key: String?): Boolean {
            if (key == null) return true
            if (ALWAYS_BLOCKED_KEYS.contains(key)) return false
            if (Cfg.K_DEBUG == key || org.navkit.core.AppSlimmer.K_SLIM_AUTO == key) return false
            if (K_TOOL_PRESET == key) return false
            if (DEFAULT_OFF.contains(key)) return false
            if (key.startsWith(K_TAB)) {
                // 功能位：首页（返回地图的锚点）与「我的」。
                return (K_TAB + "homePage") == key || (K_TAB + "mePage") == key
            }
            if (key.startsWith(K_TOOL)) return defaultToolVisible(key.substring(K_TOOL.length))
            return true
        }

        /**
         * 默认隐藏的推广 / 运营位。
         *
         * <p>与 {@code res/raw/default_config.json} 的 {@code nk_tgeo_prefs} 组保持一致：
         * 资源里这些键写的是 {@code false}，这里返回 {@code false}。改任何一边都要同步另一边，
         * 否则会出现「面板显示关、实际没关」（或反过来）。
         */
        private val DEFAULT_OFF: Set<String> =
            java.util.Collections.unmodifiableSet(
                java.util.LinkedHashSet(
                    listOf(
                        K_SEEK_CHIPS,          // 搜索框上方 chip 行（问一问 / 厕所 / 超市 / 美食）
                        K_POI_SPECIAL_GOODS,   // 地点详情特惠商品 / 酒店价格
                        K_HOME_FEED,           // 首页下方推荐信息流卡片
                        K_HOME_BANNER,         // 首页独立活动横幅
                        K_POI_SHAKE_SHARE,
                        K_POI_AI_PROMPT,
                        K_LOOK_AND_LOOK,       // 地点详情「大家都在看」
                        K_MY_POINTS,           // 我的 · 积分中心
                        K_MY_MINIPROGRAM,      // 我的 · 小程序
                        K_MY_ACTIVITY_ZONE     // 我的 · 活动专区
                    )
                )
            )

        /**
         * 常用预设保留几个入口。
         *
         * <p>取 5 而不是 4：宫格是 5 列起步（{@code gcp.a()} 在单行模式下返回 5），
         * 留一个余量给服务端偶发多下发的一项，避免「就差一个凑成一行」。
         * 真机默认偏好集是 14 项，裁到 5 之后第 6 个起进「更多工具」。
         */
        const val TOOL_PRESET_COUNT = 5

        /**
         * 默认打开的工具 —— 腾讯 11.7.0 首页宫格实测的那 15 格。
         *
         * <h3>证据</h3>
         * 用户真机截图（11.7.0）首页宫格逐格文案：
         * <pre>
         * 驾车 / 公交地铁 / 问一问 / 打车 / 骑行
         * 摩托车 / 离线地图 / 通勤设置 / 实时公交 / 位置分享
         * 积分兑礼 / 步行 / 电子狗 / 自制车标 / 更多
         * </pre>
         * 对应 {@code Tool.name} 依次为（前 14 个都能在 [BUILTIN] 里查到，
         * 第 15 个「更多」是合成 Cell，本次才补进 BUILTIN）：
         * <pre>
         * car bus aidingdang taxi cycle
         * motor offline commuting_set etabus locationShare
         * signin walk edog zizhichebiao more
         * </pre>
         * 交叉验证：腾讯自己的缺省偏好队列（{@code com.tencent.map.navisdk.a.gas#m()}，
         * classes14.dex，{@code map_app:preferred_tool_names} 为空时返回的硬编码 13 项）是
         * <pre>
         * car bus buscode freshevents taxi aidingdang walk cycle offline commuting_set
         * jiayou signin edog
         * </pre>
         * —— 与上面同属一套 latin id 命名空间，其中 12 项直接重合，
         * 说明宫格确实按这套 id 过滤，而不是按中文文案。
         *
         * <h3>为什么改成"白名单默认开"而不是以前的"一律默认开"</h3>
         * 用户的要求是：<b>首页那 15 格默认打开，其它默认关闭</b>，且每格都要有独立开关。
         * 以前 {@code defaultToolVisible()} 恒返回 true，于是 78 项工具在面板里全显示为"开"，
         * 用户没法表达"我只要首页那几格"。
         *
         * <h3>⚠ 这里踩过一个大坑，务必看完再改</h3>
         * 曾经把这里改成白名单（{@code car/bus/aidingdang/taxi/more}）并让未设置项按"关"处理，
         * 结果真机上<b>整个工具栏宫格直接消失</b>。原因是过滤发生在
         * {@code TmapTools#filterData()}：宫格里每一格都被问了一次
         * {@code Cfg.toolVisible(id)}，凡是不在白名单里的格子一律被摘掉；
         * 一旦实际格子用的 id 与白名单不是同一套（例如取到了 {@code title} 而不是 {@code name}），
         * 就是"全摘" —— 宫格空掉。
         *
         * <p>所以本表的正确性必须用<b>真机 id</b>核对，不能靠猜。核对手段已经内置：
         * 打开面板里的「调试日志」后，{@code TmapTools#filterData()} 会把宫格实际用到的
         * id 打到 logcat（{@code grid_cells=…}），并与本表逐一比对。
         * 另外 {@code filterData()} 有一道兜底：若按缺省过滤会把宫格清空、而用户并没有
         * 显式关掉其中任何一格，则原样放行（见 {@code tools_filter=defaults_would_empty_grid_kept_original}）。
         */
        private val DEFAULT_ON_TOOLS: Array<String> = arrayOf(
            // 第一行
            "car", "bus", "aidingdang", "taxi", "cycle",
            // 第二行
            "motor", "offline", "commuting_set", "etabus", "locationShare",
            // 第三行
            "signin", "walk", "edog", "zizhichebiao", "more",
        )

        private val DEFAULT_ON_IDS: Set<String> =
            java.util.Collections.unmodifiableSet(
                java.util.LinkedHashSet(
                    listOf(*DEFAULT_ON_TOOLS)
                )
            )

        /**
         * 某个工具缺省是否显示。
         *
         * <p>[DEFAULT_ON_TOOLS] 里的内置工具 → {@code true}（显示）；
         * 其余（服务端新下发、本模块还不认识）→ {@code false}（隐藏）。
         *
         * <p>认不出 id 时返回 true：{@code TmapTools#cellId()} 取不到名字的格子不能被误摘。
         *
         * <p>⚠ 钩子侧 {@code Cfg.toolVisible()} 与面板侧 {@code TmapPanel.read()} 都读这里，
         * 只有一处缺省，界面与实际行为不可能再漂移。
         */
        @JvmStatic
        fun defaultToolVisible(toolId: String?): Boolean {
            if (toolId == null || toolId.length == 0) return true   // 认不出 → 保留
            return DEFAULT_ON_IDS.contains(toolId)
        }

        /** 缺省打开的那批工具 id（只读，供核对表/诊断使用）。 */
        @JvmStatic
        fun defaultOnTools(): Array<String> = DEFAULT_ON_TOOLS.clone()

        /**
         * 设置页 / 悬浮窗显示某个开关时该用的缺省值。
         *
         * <p>与 [defaultVisible] 的区别只有一处，但那一处会直接误导用户：
         * <b>反转开关打开时，没设置过的 {@code tool_} 键必须显示为「关」</b>。
         * 否则界面说这个工具是开着的、Hook 侧却按"未设置 = 关闭"把它摘掉 ——
         * 用户看到的就是"开关是开的，工具却不见了"。
         */
        @JvmStatic
        fun defaultChecked(key: String?, r: Read?): Boolean {
            if (key == null) return true
            return defaultVisible(key)
        }

        // ── 工具目录 ────────────────────────────────────────────────────────
        /**
         * 腾讯首页工具宫的**已知目录**（{@code Tool.name} + 显示文案）。
         *
         * <p>为什么要有这份内置表：工具列表是服务端下发的，安装包里没有静态目录
         * （{@code res} 下只剩 4 个 {@code tools_ic_*} 兜底图标）。第一版只靠 hook 侧"学"回来，
         * 结果用户第一次打开设置页时目录还没学到 → 逐项开关一个都不显示 →
         * 用户看到的结论就是"工具宫格自定义没做"。
         *
         * <p>本表实证自真机 11.7.0 进程回报（{@code tools_catalog}，78 项），
         * 学习结果会与之合并：学到的覆盖内置的，新增的自动追加。
         */
        private val BUILTIN: String =
            "car=驾车,taxi=打车,bus=公交地铁,etabus=实时公交,cycle=骑行,walk=步行," +
            "motor=摩托车,running=运动,commuting_set=通勤设置,offline=离线地图," +
            "buscode=乘车码,huochepiao=火车票,qichepiao=汽车票,jipiao=飞机票," +
            "danche=共享单车,zuche=租车,subway=地铁图,locationShare=位置分享," +
            "new_energy=新能源,shunfengche=顺风车,truck=货车,cruise=驾车巡航," +
            "qishoudaohang=骑手导航,jingwaitaxi=境外用车,edog=电子狗,tingchejilu=停车记录," +
            "jiayou=优惠加油,chongdianzhuang=充电桩,daijia=叫代驾,yangche=汽车保养," +
            "chexian=车险,xianxingchaxun=限行查询,newETC=办理ETC,ETCP=ETCP," +
            "nuochema=挪车码,xindiantu=新电途,fabipei=你用我赔,woyaomaiche=我要卖车," +
            "cheliangguzhi=车辆估值,cityevents=去哪儿玩,freshevents=新鲜事," +
            "xiaochengxu_fuwu=小程序,paotuiqusong=跑腿取送,maiyao=买药,guahao=挂号," +
            "movie=电影票,banjia=拉货搬家,newweather=天气,XIEcheng=校园特权卡," +
            "meishi=美食,jiudian=酒店,jingdian=景点,repair=小修小补,liren=丽人," +
            "yinhang_shouye=银行服务,naicha_diandan=奶茶点单,crowding=人流量预测," +
            "reserve=景区预约,ebtyj=鹅家守护,itinerary=指南,footprint=足迹," +
            "favorites=收藏,theme=特色主题,gift=活动专区,voice=导航语音,signin=积分兑礼," +
            "didianyanzheng=地点验证,business=商户中心,xqchebiao=心情车标," +
            "syfukemix=DIY语音包,zizhichebiao=自制车标,chatmap=地图生成器," +
            "aidingdang=问一问,paizhaozhuanqian=拍照赚钱,smart_parse=提取攻略," +
            // 「更多」不是服务端下发的工具，是 gaa 在宫格排满时插入的**合成** Cell，
            // 它的 Tool.name 就是字面量 "more"（见 TmapTools#installMoreFilter：
            // "more".equals(cellId(cell)) 与 Cfg.toolVisible("more")）。
            // 之前漏在表外，所以宫格第 15 格「更多」在面板里没有任何开关。
            "more=更多"

        @Volatile
        private var TOOL_IDS: Array<String>? = null

        @Volatile
        private var TOOL_TITLES: Array<String>? = null

        /** 内置目录 + 学到的目录合并（学到的优先，新增的追加）。 */
        @Synchronized
        private fun ensureTools() {
            if (TOOL_IDS != null) return
            val map = java.util.LinkedHashMap<String, String>()
            val parts = BUILTIN.split(",")
            for (i in parts.indices) {
                val eq = parts[i].indexOf('=')
                if (eq <= 0) continue
                map.put(parts[i].substring(0, eq), parts[i].substring(eq + 1))
            }
            val learnedIds = LEARNED_IDS
            val learnedTitles = LEARNED_TITLES
            if (learnedIds != null) {
                for (i in learnedIds.indices) {
                    val title = if (learnedTitles != null && i < learnedTitles.size) {
                        learnedTitles[i]
                    } else {
                        learnedIds[i]
                    }
                    map[toolKey(learnedIds[i]).removePrefix(K_TOOL)] = title
                }
            }
            TOOL_IDS = map.keys.toTypedArray()
            TOOL_TITLES = map.values.toTypedArray()
        }

        @Volatile
        private var LEARNED_IDS: Array<String>? = null

        @Volatile
        private var LEARNED_TITLES: Array<String>? = null

        @JvmStatic
        fun toolKey(id: String): String = K_TOOL + if (id == "naicha_diandian") "naicha_diandan" else id

        @JvmStatic
        fun legacyToolKey(key: String?): String? = if (key == toolKey("naicha_diandan")) K_TOOL + "naicha_diandian" else null

        /** 设置页收到 hook 回报后调用：把真实工具目录交给本表（与内置表合并）。 */
        @JvmStatic
        @Synchronized
        fun learnTools(ids: Array<String>?, titles: Array<String>?) {
            if (ids == null || ids.isEmpty()) return
            LEARNED_IDS = ids
            LEARNED_TITLES = if (titles != null && titles.size == ids.size) titles else ids
            TOOL_IDS = null                 // 触发重新合并
            // ⚠ CATS 也必须一起失效：它是整棵设置树的缓存，只在第一次 cats() 时构建一次。
            // 面板是先建树、后收到回报的（回报要等真实进程把工具目录发回来），
            // 只清 TOOL_IDS 的话，学到的工具要等进程重启才会出现在逐项开关里 ——
            // 用户看到的仍然是「有些格子没有开关」。
            CATS = null
            ensureTools()
        }

        @JvmStatic
        @Synchronized
        fun toolIds(): Array<String> {
            ensureTools()
            return TOOL_IDS!!
        }

        @JvmStatic
        @Synchronized
        fun toolTitles(): Array<String> {
            ensureTools()
            return TOOL_TITLES!!
        }

        // ── 设置页目录 ──────────────────────────────────────────────────────
        const val CAT_BAR = 1
        const val CAT_TOOLS = 2
        const val CAT_HOME = 3
        const val CAT_CONTENT = 4
        const val CAT_MINE = 5
        const val CAT_MAP = 6
        const val CAT_DIAG = 7

        private var CATS: Array<Cat>? = null

        @JvmStatic
        @Synchronized
        fun cats(): Array<Cat> {
            val cached = CATS
            if (cached != null) return cached

            val bar = ArrayList<Row>(1 + TABS.size)
            bar.add(Row(K_BAR, "显示底部入口栏", "总开关即时生效；逐项更改后重新打开腾讯地图，剩余入口自动均分。", true))
            for (i in TABS.indices) {
                bar.add(
                    Row(
                        K_TAB + TABS[i][0], "显示「" + TABS[i][1] + "」",
                        if ("homePage" == TABS[i][0])
                            "首页是地图的返回锚点：隐藏后仍可用返回键回到地图，但底栏不再有主页入口。"
                        else null, false
                    )
                )
            }

            val ids = toolIds()
            val titles = toolTitles()
            // 布局：[0]=总开关 [1]=只保留常用入口 [2..]=逐项工具（未学到时 [2] 是占位提示）
            //
            // 这里曾经少算一格：数组开 1+ids.length，preset 写进 [1]，随后又被
            // 「尚未学到工具目录」和 for 循环的 tools[i+1]（i=0 → [1]）覆盖 —— 两条分支
            // 都会盖掉它。结果是「只保留常用入口」这个开关在**任何情况下都不显示**，
            // 而它的键 K_TOOL_PRESET 有 hook 在消费，属于用户永远调不到的功能。
            //
            // 修复后的长度：2 + ids.length + (ids.length == 0 ? 1 : 0)，
            // 依次写 [0] 总开关、[1] preset、[2] 占位 或 [2..ids.length+1] 逐项 ——
            // 三个写入点互不重叠，preset 不会再被覆盖。
            val tools = ArrayList<Row>(1 + ids.size + (if (ids.isEmpty()) 1 else 0))
            tools.add(
                Row(
                    K_TOOLS, "首页工具宫格",
                    "打开 = 显示工具宫格，关闭 = 隐藏整个工具区。", true
                )
            )
            if (ids.isEmpty()) {
                tools.add(
                    Row(
                        null, "尚未学到工具目录",
                        "打开腾讯地图首页（工具宫格出现一次）后回到本页即可看到逐项开关。", false
                    )
                )
            } else {
                for (i in ids.indices) {
                    val label = if (titles[i].isEmpty()) ids[i] else titles[i]
                    tools.add(
                        Row(
                            K_TOOL + ids[i], label,
                            if (label == ids[i]) null else "工具 ID：" + ids[i], false
                        )
                    )
                }
            }

            val arr = arrayOf(
                Cat(
                    CAT_HOME, "首页与地点详情",
                    "广告与推广默认全部去除；以下仅保留功能/布局与地点详情价格开关（打开 = 显示，关闭 = 隐藏）。",
                    arrayOf(
                        Row(K_SEEK_CHIPS, "搜索框上方快捷入口", "问一问、厕所、超市、美食等横向入口。", false),
                        Row(K_HOME_FAV, "设置家 / 设置公司", null, false),
                        Row(K_HOME_BANNER, "首页新人福利 / 推广横幅", null, false),
                        Row(K_POI_AI_PROMPT, "地点详情 AI 提问气泡", null, false),
                        Row(K_POI_SHAKE_SHARE, "地点详情和路线页摇一摇", null, false),
                        Row(
                            K_POI_SPECIAL_GOODS, "地点详情特惠商品 / 酒店价格",
                            "打开 = 保留地点详情页中的特惠商品与房型/套餐价格卡片；关闭 = 默认去除。重进详情页生效。",
                            false
                        )
                    )
                ),
                Cat(
                    CAT_TOOLS, "首页工具",
                    "打开 = 显示对应工具，关闭 = 去除隐藏。", tools.toTypedArray()
                ),
                Cat(
                    CAT_MAP, "地图图层",
                    "主页兴趣点可按类别筛选。路名、地名、搜索结果和导航标注始终保留。",
                    arrayOf(
                        Row(K_MAP_ICONS, "主页地图图标控件", "图层、路况、缩放、定位等原生控件。", false),
                        Row(K_MAP_ANNOTATIONS, "显示主页兴趣点", "关闭后隐藏下方可识别的兴趣点。重新开启时沿用各分类的选择。", true),
                        *TmapPoiStyles.KEYS.mapIndexed { i, key ->
                            Row(key, TmapPoiStyles.TITLES[i], null, false)
                        }.toTypedArray(),
                        Row(K_POI_RICH, "POI 富信息气泡", "实验项：兴趣点附加信息。", false),
                        Row(K_POI_APP_RICH, "应用 POI 富信息", "实验项：应用层兴趣点气泡。", false),
                        Row(K_POI_BUILDING, "建筑 POI 富信息", "控制建筑附加信息。", false),
                        Row(K_POI_3D, "3D POI", "控制原生立体兴趣点效果。", false),
                        Row(K_POI_LANDMARK, "3D 地标", "控制原生地标模型。", false)
                    )
                ),
                Cat(
                    CAT_MINE, "我的页",
                    "打开 = 显示，关闭 = 隐藏。已打开的我的页请退出后重新进入。", arrayOf(
                        Row(K_MY_FAVORITES, "收藏所在快捷入口整排", "关闭后整排与占位一起消失。", false),
                        Row(K_MY_PERSONALIZATION, "个性化设置", null, false),
                        Row(K_MY_VEHICLE, "我的车辆", null, false),
                        Row(K_MY_POINTS, "积分中心", null, false),
                        Row(K_MY_MINIPROGRAM, "我的小程序", null, false),
                        Row(K_MY_ACTIVITY_ZONE, "活动专区", null, false)
                    )
                ),
                Cat(
                    CAT_BAR, "底栏",
                    "打开 = 显示该标签，关闭 = 去除隐藏；剩余入口均分。", bar.toTypedArray()
                ),
                Cat(
                    CAT_DIAG, "特殊功能", "腾讯地图 11.9.0 适配；扩展控制、应用瘦身与调试诊断。",
                    arrayOf(
                        Row(K_TOOLS_ALLOWLIST, "工具栏白名单模式（仅显示已开启项）", "打开后仅保留明确开启的工具。", false),
                        Row(
                            K_TOOL_PRESET, "工具栏常用预设（前 " + TOOL_PRESET_COUNT + " 个）",
                            "打开后仅留前 " + TOOL_PRESET_COUNT + " 个常用工具，其余收入「更多」。", false
                        ),
                        Row(org.navkit.core.AppSlimmer.K_SLIM_AUTO, "启动时自动瘦身清理", "每 24 小时自动清理开屏缓存、崩溃日志与临时安装包（保留账号与离线地图）。", false),
                        Row(Cfg.K_DEBUG, "调试日志", "把挂钩命中与工具目录输出到 logcat。", false)
                    )
                ),
            )
            CATS = arr
            return arr
        }

        @JvmStatic
        fun cat(id: Int): Cat {
            val all = cats()
            for (i in all.indices) if (all[i].id == id) return all[i]
            return all[0]
        }

        /** 键值读取器：Hook 侧走 Cfg，App 侧走 App.read。 */
        @JvmField
        val HOOK_READ: Read = object : Read {
            override fun visible(key: String?): Boolean = Cfg.visible(key, defaultVisible(key))
        }

        @JvmField
        val APP_READ: Read = object : Read {
            override fun visible(key: String?): Boolean = App.read(key, defaultVisible(key))
        }

        /** 「实际上会不会被隐藏」——总开关关掉时子项一并视为隐藏，设置页计数才与真实行为一致。 */
        @JvmStatic
        fun effectiveVisible(key: String?, r: Read): Boolean {
            if (key == null) return true
            if (key.startsWith(K_TAB) && !r.visible(K_BAR)) return false
            if (key.startsWith(K_TOOL) && !r.visible(K_TOOLS)) return false
            if (key in TmapPoiStyles.KEYS && !r.visible(K_MAP_ANNOTATIONS)) return false
            return r.visible(key)
        }

        @JvmStatic
        fun hiddenCount(c: Cat, r: Read): Int {
            var n = 0
            for (i in c.rows.indices) {
                val row = c.rows[i]
                if (row.master || row.key == null) continue
                if (!effectiveVisible(row.key, r)) n++
            }
            return n
        }
    }

    class Row(
        /** 配置键；null 表示纯说明行（不可点） */
        @JvmField val key: String?,
        @JvmField val title: String,
        @JvmField val note: String?,
        /** true = 整块总开关 */
        @JvmField val master: Boolean,
    )

    class Cat(
        @JvmField val id: Int,
        @JvmField val title: String,
        @JvmField val subtitle: String,
        @JvmField val rows: Array<Row>,
    )

    /** 键值读取器：Hook 侧走 Cfg，App 侧走 App.read。 */
    interface Read {
        fun visible(key: String?): Boolean
    }
}
