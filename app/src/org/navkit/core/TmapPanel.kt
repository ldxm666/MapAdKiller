package org.navkit.core

import org.navkit.tgeo.App as TmapApp
import org.navkit.tgeo.ReportReceiver
import org.navkit.tgeo.Spec

/**
 * 腾讯地图 side of the floating panel: the switch catalogue and the config plumbing.
 *
 * <h3>Why this file exists separately</h3>
 * Same reason as [BaiduPanel]: the orb renders one vendor's switches, never several.
 * {@code tools/build_variant.py} replaces this file with a no-op stub when it builds a variant
 * that does not carry 腾讯, so a shipped APK contains no code for a map it never runs inside.
 *
 * <h3>Catalogue source</h3>
 * Categories and rows come straight from [Spec.cats] -- the same table the standalone
 * settings page renders and the same keys the hooks read. There is deliberately no second copy.
 *
 * <h3>Learned tool catalogue</h3>
 * 腾讯's home tool grid is server-driven: the APK ships no static tool list (only four fallback
 * {@code tools_ic_*} drawables). The hook side therefore reports every {@code name → title} pair
 * it sees in the real process through {@code tmapclean.Report}, and
 * [syncLearnedTools] feeds that back into [Spec] before the rows are built.
 * Without it the per-tool switches would have nothing to list.
 */
class TmapPanel private constructor() {

    companion object {
        /** 腾讯's catalogue, mapped onto the panel's view model. */
        @JvmStatic
        fun groups(): Array<PanelTypes.Group> {
            TmapApp.ensureBound()
            syncLearnedTools()
            val cats = Spec.cats()
            val out = ArrayList<PanelTypes.Group>(cats.size)
            for (cat in cats) {
                val isSpecial = cat.id == Spec.CAT_DIAG
                val items = ArrayList<PanelTypes.Item>(cat.rows.size + (if (isSpecial) 1 else 0))
                if (isSpecial) {
                    items.add(
                        PanelTypes.Item(
                            FloatingConfig.K_FLOAT_ENABLED, "悬浮窗入口（悬浮球）",
                            "打开显示可拖动悬浮球；关闭后彻底移除悬浮层，可随时点击地图右上角工具栏中的「Mapadkiller」重新打开本面板。"
                        )
                    )
                }
                for (row in cat.rows) {
                    items.add(PanelTypes.Item(row.key, row.title, row.note,
                            row.key == AppSlimmer.K_SLIM_AUTO, false))
                }
                out.add(PanelTypes.Group(cat.title, items.toTypedArray(), cat.subtitle, isSpecial))
            }
            return out.toTypedArray()
        }

        /**
         * True when a writable path is available inside the host process.
         *
         * <p>{@code App.ensureBound()} is what makes this answer true inside 腾讯地图.
         * The shared {@code mapclean.App.attachEmbedded} forwarding never reaches
         * {@code tmapclean.App.onBind} in this host (it is gated on a vendor list that only
         * names 高德 and 百度), so the 腾讯 holder has to bind the LSPatch service itself.
         * Registration is synchronous once the framework has delivered the service, so the
         * first panel render already sees it. See {@code tmapclean.App#ensureBound}.
         */
        @JvmStatic
        fun writable(): Boolean {
            return try {
                TmapApp.ensureBound()
                TmapApp.svc() != null
            } catch (ignored: Throwable) {
                false
            }
        }

        /** 见 [BaiduPanel.hasStored] —— 同一个「关掉重启又回来」的根因。 */
        @JvmStatic
        fun hasStored(key: String): Boolean {
            return try {
                val p = org.navkit.tgeo.Cfg.prefs()
                p != null && p.contains(key)
            } catch (t: Throwable) {
                false
            }
        }

        @JvmStatic
        fun read(key: String): Boolean {
            return try {
                TmapApp.read(key, Spec.defaultChecked(key, Spec.APP_READ))
            } catch (t: Throwable) {
                Spec.defaultChecked(key, Spec.APP_READ)
            }
        }

        @JvmStatic
        fun write(key: String, value: Boolean): Boolean {
            return try {
                TmapApp.write(key, value)
            } catch (ignored: Throwable) {
                false
            }
        }

        @JvmStatic
        fun invalidate() {
            org.navkit.tgeo.Cfg.invalidate()
        }

        /**
         * Nothing to push: 腾讯 applies these switches when the affected view is built
         * (底栏 / 工具宫格 / 我的页都在重新进入页面时重建)，改动后重开腾讯地图生效。
         */
        @JvmStatic
        fun apply(key: String) {
            org.navkit.tgeo.MainHook.onConfigChanged(key)
        }

        /**
         * 把 hook 侧学到的工具目录灌进 [Spec]。
         *
         * <p>每次构建面板都调一次：目录只在真正打开过腾讯首页之后才有，
         * 用户在设置页里下拉刷新即可看到逐项开关出现。
         */
        @JvmStatic
        fun syncLearnedTools() {
            try {
                val app = TmapApp.app()
                if (app == null) return
                val catalog = ReportReceiver.catalog(app)
                if (catalog != null) Spec.learnTools(catalog[0], catalog[1])
            } catch (ignored: Throwable) {
            }
        }
    }
}