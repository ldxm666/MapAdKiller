package org.navkit.core

import org.navkit.bgeo.App as BmapApp
import org.navkit.bgeo.Spec as BmapSpec

/**
 * 百度地图 side of the floating panel: the switch catalogue and the config plumbing.
 *
 * <h3>Why this file exists separately from [AmapPanel]</h3>
 * The orb renders one vendor's switches, never both. Keeping each vendor in its own file is
 * what lets the 免 root 内置 builds stay honest: {@code tools/build_variant.py} drops the other
 * vendor's package and replaces the matching panel class with a no-op stub, so the shipped
 * APK contains no code for a map it will never run inside.
 *
 * <h3>Catalogue source</h3>
 * The categories and rows come straight from [BmapSpec.cats], which is the same catalogue
 * the standalone settings page renders and the same keys the hooks read. There is deliberately
 * no second copy of the switch list here.
 *
 * <h3>Reads and writes</h3>
 * The group is {@code nk_bgeo_prefs}. Writes go through [BmapApp], which holds the
 * LSPosed service; in an integrated LSPatch build that service is the writable Binder the
 * patcher hands the host, and {@code mapclean.App.attachEmbedded} makes sure the 百度 holder
 * has it.
 */
class BaiduPanel private constructor() {

    companion object {
        /** 百度's catalogue, mapped onto the panel's view model. */
        @JvmStatic
        fun groups(): Array<PanelTypes.Group> {
            return arrayOf(
                PanelTypes.Group(
                    "首页", sections(
                        BmapSpec.CAT_HC, BmapSpec.CAT_WX, BmapSpec.CAT_FEED
                    ),
                    "所有开关统一：打开 = 显示保留，关闭 = 去除隐藏。"
                ),

                PanelTypes.Group(
                    "首页工具", sections(BmapSpec.CAT_TOOLS),
                    "所有开关统一：打开 = 显示，关闭 = 从宫格去除。"
                ),

                PanelTypes.Group(
                    "搜索与路线", sections(
                        BmapSpec.CAT_SEARCH, BmapSpec.CAT_POI, BmapSpec.CAT_ROUTE
                    ),
                    "搜索快捷入口、地点详情推广位与路线页卡片（打开 = 显示，关闭 = 去除）。"
                ),

                PanelTypes.Group(
                    "地图图层", sections(BmapSpec.CAT_MAP),
                    "打开 = 显示对应兴趣点与店名，关闭 = 去除隐藏；地名、街道与路网始终保留。重开百度生效。"
                ),

                PanelTypes.Group(
                    "我的页", sections(BmapSpec.CAT_MINE),
                    "打开 = 显示保留，关闭 = 去除隐藏。"
                ),

                PanelTypes.Group(
                    "底栏", sections(BmapSpec.CAT_BAR),
                    "打开 = 显示该标签，关闭 = 去除隐藏（剩余标签均分）。"
                ),

                PanelTypes.Group(
                    "特殊功能", powerSections(), null,
                    "所有扩展控制、后台省电、应用瘦身与诊断统一在此；打开 = 允许运行，关闭 = 拦截去除。⚠ 后台项改动后需强停重开百度 22.2.20 生效。",
                    object : PanelTypes.Action {
                        override fun label(): String = "一键净化省电（关闭后台冗余项）"

                        override fun run(): Int {
                            return try {
                                org.navkit.bgeo.Cfg.enableAllPower()
                            } catch (t: Throwable) {
                                0
                            }
                        }
                    },
                    true
                ),
            )
        }

        private fun sections(vararg ids: Int): Array<Array<Any?>> {
            val all = BmapSpec.cats()
            val out = java.util.ArrayList<Array<Any?>>()
            for (id in ids) {
                for (c in all) {
                    if (c.id != id) continue
                    val items = arrayOfNulls<PanelTypes.Item>(c.rows.size)
                    for (j in c.rows.indices) {
                        val row = c.rows[j]
                        items[j] = PanelTypes.Item(row.key.orEmpty(), row.title.orEmpty(), row.note, false, row.invert)
                    }
                    out.add(arrayOf<Any?>(c.title, items.requireNoNulls()))
                }
            }
            return out.toTypedArray()
        }

        private fun powerSections(): Array<Array<Any?>> {
            return arrayOf(
                arrayOf<Any?>(
                    "后台运行与推送", arrayOf(
                        PanelTypes.Item(
                            org.navkit.bgeo.Cfg.K_PUSH_HARD_OFF,
                            "推送长连接（硬档）",
                            "打开 = 允许推送长连接；关闭 = 彻底拦截以省电。",
                            false, true
                        ),
                        PanelTypes.Item(
                            org.navkit.bgeo.Cfg.K_PUSH_OFF,
                            "推送消息处理",
                            "打开 = 正常收发推送；关闭 = 拦截推送消息。",
                            false, true
                        ),
                        PanelTypes.Item(
                            org.navkit.bgeo.Cfg.K_PUSH_KILL_OFF,
                            "推送通道服务（激进档）",
                            "打开 = 保留服务；关闭 = 通道服务起来即退出。",
                            false, true
                        ),
                        PanelTypes.Item(
                            org.navkit.bgeo.Cfg.K_BG_SERVICE_OFF,
                            "后台常驻服务",
                            "打开 = 保留后台服务；关闭 = 拦截更新等非必要常驻服务。",
                            false, true
                        ),
                        PanelTypes.Item(
                            org.navkit.bgeo.Cfg.K_TIMER_OFF,
                            "后台周期定时任务",
                            "打开 = 保留定时唤醒；关闭 = 拦截 Alarm / Job / Work。",
                            false, true
                        ),
                        PanelTypes.Item(
                            org.navkit.bgeo.Cfg.K_WIDGET_OFF,
                            "桌面小组件周期刷新",
                            "打开 = 允许标准刷新；关闭 = 拦截周期更新广播。",
                            false, true
                        ),
                        PanelTypes.Item(
                            org.navkit.bgeo.Cfg.K_TRACK_OFF,
                            "第三方统计埋点",
                            "打开 = 允许统计上报；关闭 = 阻止统计 SDK 初始化。",
                            false, true
                        )
                    )
                ),
                arrayOf<Any?>(
                    "总控与瘦身", arrayOf(
                        PanelTypes.Item(
                            BmapSpec.K_MINE_APPLY,
                            "启用「我的」页精简规则（总控）",
                            "关闭后「我的」页恢复全部原生卡片。"
                        ),
                        PanelTypes.Item(
                            AppSlimmer.K_SLIM_AUTO,
                            "启动时自动瘦身清理",
                            "每 24 小时启动后自动清理开屏缓存、崩溃日志与临时安装包（保留账号与离线地图）。",
                            true
                        ),
                        PanelTypes.Item(
                            FloatingConfig.K_FLOAT_ENABLED, "悬浮窗入口（悬浮球）",
                            "打开显示可拖动悬浮球；关闭后彻底移除悬浮层，可随时点击地图右上角工具栏中的「Mapadkiller」重新打开本面板。",
                            false, false
                        ),
                        PanelTypes.Item(
                            org.navkit.bgeo.Cfg.K_DEBUG, "调试日志",
                            "记录适配错误及收银台调用阶段日志；重开百度生效。"
                        )
                    )
                )
            )
        }

        /**
         * True when a writable path is available inside the host process.
         *
         * <p>★ 2.3.0：原来写的是 {@code App.svc() != null} —— 那只是**框架服务通道**，内置版里恒为 null，
         * 于是面板把一份完全能写的配置显示成「只读」。现在与 [FloatingConfig.writePath] 同源：
         * 服务在，或者宿主本地预置能真实写入，都算可写。
         */
        @JvmStatic
        fun writable(): Boolean {
            return try {
                FloatingConfig.writable()
            } catch (ignored: Throwable) {
                false
            }
        }

        /**
         * 这个键是否**被显式写过**。
         *
         * <p>存在的理由：{@code FloatingConfig.hasStored()} 以前对百度/腾讯无条件返回 true，
         * 于是悬浮球开关的读取永远走「读不到就用默认值」那条路 —— 默认值是
         * {@code floatDefault() = isEmbedded() = true}，用户关掉、重启，球必回来。
         * 只有真的问一次存储，才能区分「从没写过」和「写过 false」。
         */
        @JvmStatic
        fun hasStored(key: String): Boolean {
            return try {
                val p = org.navkit.bgeo.Cfg.prefs()
                p != null && p.contains(key)
            } catch (t: Throwable) {
                false
            }
        }

        @JvmStatic
        fun read(key: String): Boolean {
            return try {
                // 百度's catalogue carries its own defaults (a few rows default to off), and the
                // hook side uses the same table -- so the panel and the hooks cannot disagree.
                val v = BmapApp.read(key, BmapSpec.defaultVisible(key))
                tracePanelRead(key, v)
                v
            } catch (t: Throwable) {
                BmapSpec.defaultVisible(key)
            }
        }

        /**
         * 面板**自己**读到什么 —— 每键每进程一行，上限 40 行。
         *
         * <p>存在的理由：{@code Cfg} 的 {@code event=cfg_r} 是读取侧的流水，但一条日志分不清
         * 是 hook 在读还是面板在读。用户的原话是「面板里关掉、重启又变回开」，所以修完之后
         * 必须有一条**从面板这一侧发出**的值，否则只能靠截图对账。
         */
        private fun tracePanelRead(key: String, v: Boolean) {
            if (PANEL_LOG.get() >= 40) return
            if (!PANEL_SEEN.add(key)) return
            if (PANEL_LOG.incrementAndGet() > 40) return
            org.navkit.bgeo.Cfg.log(
                "event=cfg_panel_r pid=" +
                    android.os.Process.myPid() + " key=" + key + " v=" + v +
                    " backend=" + org.navkit.bgeo.Cfg.backend()
            )
        }

        private val PANEL_LOG = java.util.concurrent.atomic.AtomicInteger()

        private val PANEL_SEEN: MutableSet<String> = java.util.Collections.synchronizedSet(
            java.util.HashSet<String>()
        )

        /**
         * The 地图标注 switch, read the way 百度's hooks read it.
         *
         * <p>百度's own default for this key is off (see {@code Spec.defaultVisible}), and the
         * native side needs the same answer the hooks use or the panel would lie.
         */
        @JvmStatic
        fun mapPoiVisible(): Boolean {
            return try {
                org.navkit.bgeo.Cfg.visible(
                    org.navkit.bgeo.Spec.K_MAP_POI,
                    org.navkit.bgeo.Spec.defaultVisible(
                        org.navkit.bgeo.Spec.K_MAP_POI
                    )
                )
            } catch (t: Throwable) {
                false
            }
        }

        @JvmStatic
        fun write(key: String, value: Boolean): Boolean {
            return try {
                BmapApp.write(key, value)
            } catch (ignored: Throwable) {
                false
            }
        }

        @JvmStatic
        fun invalidate() {
            // ★ 2.3.0：以前这里是空实现，注释说「hook 侧自己按 2 s TTL 重读，没有快照要丢」。
            // 但 Cfg 现在除了 2 s TTL 快照之外还**缓存了 {@code Flag} 的解析态**（安装期门控、
            // 省电开关都读它）。写完不 invalidate ⇒ 拨了开关，同一进程内的 Flag 还留着旧值，
            // 要等下一次 prefs 变更回调才刷 —— 表现就是「拨了没用，重启才好」。
            try {
                org.navkit.bgeo.Cfg.invalidate()
            } catch (ignored: Throwable) {
            }
        }

        /**
         * Nothing to push: 百度 applies its switches when the affected view is built, and the
         * map-label switch explicitly needs the app restarted (its row says so).
         */
        @JvmStatic
        fun apply(key: String) {
        }
    }
}
