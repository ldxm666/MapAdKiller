package org.navkit.core

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

import org.navkit.geoassist.App
import org.navkit.geoassist.CaptureLog
import org.navkit.geoassist.Config
import org.navkit.geoassist.LearnedProvider
import org.navkit.geoassist.MainHook
import org.navkit.geoassist.SdkAutoBlock

import org.json.JSONObject

/**
 * 设置页 — Liquid Glass 风格（设计语言参考 Kyant0/AndroidLiquidGlass）。
 *
 * 视觉体系（纯框架 API 复刻，无 AndroidX / Compose 依赖）：
 *  · 柔和径向光斑（blob）铺底，营造折射底色
 *  · 半透明玻璃卡片：渐变高光描边（LayerDrawable 双层圆角）模拟玻璃厚度
 *  · 分组抽屉：默认折叠、点击展开（LayoutTransition 平滑重排 + 淡入位移）
 *  · 底部悬浮玻璃操作栏（胶囊按钮），避开导航栏
 *  · 胶囊开关（自绘 thumb/track）、行级涟漪、深色模式全适配
 *
 * 配置写入 LSPosed RemotePreferences（App 侧经 libxposed/service，
 * Hook 侧经 XposedModule#getRemotePreferences，同名 group 双侧共享）。
 */
class MainActivity : Activity() {

    private var statusView: TextView? = null
    /** 版本行（绿/黄/灰）与最佳适配行 */
    private var verLine: TextView? = null
    /** 醒目的更新入口：默认「检查版本更新」，有新版时变成「立即更新 vX」 */
    private var updateBtn: TextView? = null
    private var adLine: TextView? = null
    private var updateDialogShown = false
    /** 「已捕获广告 SDK」那一行；服务绑定后要重刷文案，否则一直显示 onCreate 时的空快照 */
    private var sdkRow: TextView? = null

    // 说明：scroll / page / bottomBar / barLp 与 hero / column / overlay / tabBar 是
    // v2.0.0「抽屉 + Pager 顶栏」旧骨架的残留字段。scroll / page / column / overlay / hero
    // 在本类里**只有声明、没有任何赋值**（永远为 null），引用它们的
    // buildHero / animateIn / applyHeroInset / addTab / buildBottomBar 也都是零调用
    // —— 见 docs/current-ui-inventory.md §4 P1。此处保留不删（删除单独提交），
    // Kotlin 侧用可空类型如实表达「可能为 null」。
    private var scroll: ScrollView? = null
    private var list: LinearLayout? = null // 抽屉分组挂载点（LayoutTransition 目标）
    private var page: FrameLayout? = null
    private var bottomBar: LinearLayout? = null
    private var barLp: FrameLayout.LayoutParams? = null

    // ── v2.2.0 版式骨架：vertical root = hero(含 tabs) + pager(weight) + 浮层底栏 ──
    /** 活动内容根：FrameLayout 遮罩层，承载页面列 + 悬浮底栏 */
    private var overlay: FrameLayout? = null
    /** 页面列（垂直）：hero + pager */
    private var column: LinearLayout? = null
    private var hero: LinearLayout? = null
    /** 顶部右侧的框架状态药丸（已连接 / 作用域） */
    private var navPill: LinearLayout? = null
    /** hero 里的实时指标行容器 */
    private var metricRow: LinearLayout? = null

    // ── v2.0.0 分页：百度 / 高德 / 其他，左右滑动切换 ──────────────────────
    private var pager: Pager? = null
    private var tabBar: LinearLayout? = null
    private val tabChips: MutableList<TextView> = ArrayList()
    private val pages: MutableList<ScrollView> = ArrayList()
    /** 百度那一页的开关（配置 group 与高德不同，要单独同步） */
    private val bmapSwitches: MutableMap<String, GlassSwitch> = LinkedHashMap()
    /** 腾讯那一页的开关（第三个 group：nk_tgeo_prefs） */
    private val tmapSwitches: MutableMap<String, GlassSwitch> = LinkedHashMap()
    private val amapStrictKeys: MutableSet<String> = java.util.HashSet()
    private val amapInvertKeys: MutableSet<String> = java.util.HashSet()
    private val bmapInvertKeys: MutableSet<String> = java.util.HashSet()
    private val tmapInvertKeys: MutableSet<String> = java.util.HashSet()

    /**
     * 设置页搜索：跨「百度 / 高德 / 腾讯 / 其他」四页过滤所有开关。
     *
     * <p>为什么值得单独一条：腾讯的工具目录在真机上有 90 多项（内置表 + 服务端下发合并），
     * 高德的「更多工具」有 100 多项。没有搜索时用户得在一个折叠抽屉里翻很久，
     * 而这恰恰是他唯一想用的功能。悬浮面板里早有同款（FloatingPanel.buildSearch），
     * 设置页一直缺，这一条补上。
     */
    private var finder: SwitchFinder? = null

    /** 展开状态快照：搜索时全部展开，退出搜索时按这个还原。 */
    private val expandSnapshot: MutableMap<Sec, Boolean> = LinkedHashMap()

    // ── 内置版只读闸（独立设置 App 专用） ────────────────────────────────
    /**
     * 页面 id → 该宿主是不是 LSPatch 内置版。null/缺失 = 还没测出来或测不出来，
     * 一律按模块版处理（fail-open，界面不锁）。
     */
    private val embeddedPages: MutableMap<Int, Boolean> = HashMap()
    /** 已经锁过的页面 id，避免重复遍历整棵视图树。 */
    private val embeddedLocked: MutableSet<Int> = HashSet()
    /** 锁定时显示在配置页顶部的说明条。 */
    private var embeddedNotice: TextView? = null

    // ── 搜索：页下标必须与 onCreate 里 pager.addView / addTab 的顺序一致 ──────────
    // （PAGE_OTHER 只被死掉的 buildOtherPage() 用，模块版用户进不去，见 §4 P1）

    private var dark = false
    private var embeddedHost: String? = null

    private fun embedded(): Boolean {
        return embeddedHost != null
    }

    private fun embeddedAmap(): Boolean {
        return EmbeddedSettingsPolicy.AMAP == embeddedHost
    }

    private fun settingsTargetLabel(): String {
        return if (embedded()) (if (embeddedAmap()) "高德" else "百度") else "高德和百度"
    }

    private fun uiPrefs(): android.content.SharedPreferences {
        return getSharedPreferences(
                if (embedded()) EmbeddedSettingsPolicy.UI_PREFS else App.UI_PREFS,
                Context.MODE_PRIVATE)
    }

    // ---------------------------------------------------------------- 生命周期

    protected override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (EmbeddedSettingsPolicy.isHostPackage(packageName)) {
            try {
                org.navkit.core.App.attachEmbedded(application)
                embeddedHost = packageName
            } catch (error: Throwable) {
                android.util.Log.w("NKEmbedded", "settings connection unavailable", error)
                finish()
                return
            }
        }
        dark = isDarkMode()
        // Two framework themes so AlertDialog follows day/night without a styles.xml.
        setTheme(if (dark) android.R.style.Theme_Material_NoActionBar
                 else android.R.style.Theme_Material_Light_NoActionBar)
        val sk = Skin(this, dark)
        skin = sk
        window.setBackgroundDrawable(ColorDrawable(sk.bg))
        window.setStatusBarColor(sk.bg)
        window.setNavigationBarColor(sk.bg)
        var sysUi = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        if (!dark) sysUi = sysUi or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        window.decorView.systemUiVisibility = sysUi

        contentHost = FrameLayout(this)
        contentHost.setBackgroundColor(0x00000000)
        val pg = Pager(this)
        pager = pg
        pg.setOnPageChanged(object : Pager.OnPageChanged {
            override fun onPageChanged(index: Int) {
                onTabShown(index)
            }
        })
        contentHost.addView(pg, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 搜索索引必须先于页面构建：registerPageTarget 会在建行之前重置该页索引。
        val fnd = SwitchFinder(this, dark)
        finder = fnd
        fnd.setPageJumper(object : SwitchFinder.PageJumper {
            override fun jump(page: Int) {
                showTab(TAB_CONFIG, true)
                for (i in 0 until appPageIds.size) {
                    if (appPageIds[i] == page) {
                        selectApp(i)
                        break
                    }
                }
            }
        })

        // 配置页先建：首页的「N 个开关」和备份页的统计都读这三张开关表。
        configScreen = buildConfigPage()
        homePage = buildHomePage()
        backupPage = buildBackupPage()
        aboutPage = buildAboutPage()
        pg.addView(homePage)
        pg.addView(configScreen)
        pg.addView(backupPage)
        pg.addView(aboutPage)

        navBar = buildBottomNav()
        // Keep the original floating capsule. Scroll containers reserve only its
        // touch area; the system already fits the status and gesture bars.
        val shell = FrameLayout(this)
        shell.setBackgroundColor(sk.bg)
        shell.addView(contentHost, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        shell.addView(navBar, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        reserveNavigationSpace(pg)
        setContentView(shell)

        // 高德发行版判定：一行日志，排障时直接 grep event=amap_edition
        try {
            org.navkit.geoassist.H.log(
                    android.util.Log.INFO, "NKGeo",
                    AmapEdition.describe(AmapEdition.detect(this)))
        } catch (ignored: Throwable) {
        }

        showTab(TAB_HOME, false)
        renderStatus()
        shell.post {
            val root = homePage?.getChildAt(0) as? ViewGroup
            if (root != null) UiKit.enterStaggered(root, sk.dp(HyperMotion.DISTANCE_SMALL).toFloat(),
                    HyperMotion.STAGGER, 0L)
        }

        // 首次进入的强制提示（3 秒后才能点掉）。异常全吞：设置页崩了比少弹一次严重得多。
        // 用户要求：去掉每次打开模块的提示弹窗（FirstRunNotice.maybeShow 调用已移除）

        // 抓取回执独立轮询（v2.3.0）：statusRefresher 只在 onStart~onStop 之间跑，
        // 而抓取期间用户一定被切到高德去了 —— 那段正是「抓完了」的时刻。要在后台也把
        // 结果提示（通知栏）发出去，就得有一条 onCreate~onDestroy 的独立心跳。
        // 它只读一次 prefs，不碰任何 View，代价可以忽略。
        statusHandler.removeCallbacks(captureResultPoller)
        statusHandler.post(captureResultPoller)
    }

    /**
     * 抓取回执轮询：done/failed 且「没提示过」时给一条明确反馈，
     * 成功且用户正看着设置页则 1.2 秒后自动退出。
     */
    private val captureResultPoller: Runnable = object : Runnable {
        override fun run() {
            try {
                if (!embedded()) readCaptureReport()
            } catch (t: Throwable) {
                // 心跳里任何异常都必须留痕：以前就是这里静默吞掉，用户只看到「一直转」。
                android.util.Log.w("NKCapture", "event=capture_poll_fail err=" + t)
            }
            statusHandler.postDelayed(this, CAPTURE_POLL_MS)
        }
    }

    // ── 状态心跳 ────────────────────────────────────────────────────────────
    // v2.2.0 修复：statusRefresher 此前**只被定义、从未 post**。于是 renderStatus()
    // 永不执行 —— 顶部三格指标永远停在「—」、状态药丸永远是个空横线，
    // 而 syncSwitches() 永不执行，所有开关停在构建期 setEnabled(false) 的灰胶囊上。
    // 这一个心跳同时驱动：指标文案 / 状态药丸 / 开关与真实配置对齐。
    protected override fun onStart() {
        super.onStart()
        statusHandler.removeCallbacks(statusRefresher)
        statusHandler.post(statusRefresher)
    }

    protected override fun onStop() {
        super.onStop()
        statusHandler.removeCallbacks(statusRefresher)
    }

    protected override fun onDestroy() {
        statusHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /** Push the pager down by the measured hero height so the two never overlap. */
    private fun applyHeroInset() {
        try {
            val raw = pager!!.layoutParams
            if (raw !is FrameLayout.LayoutParams) return
            val lp: FrameLayout.LayoutParams = raw
            val want = hero!!.height + dp(4)
            if (lp.topMargin != want) {
                lp.topMargin = want
                pager!!.layoutParams = lp
            }
        } catch (ignored: Throwable) {
        }
    }

    /** Entrance choreography: hero first, then the tabs, then the live page. */
    private fun animateIn() {
        UiKit.enter(hero!!, dp(10).toFloat(), 0L)
        tabBar?.let { UiKit.enter(it, dp(8).toFloat(), 70L) }
        navPill?.let { UiKit.enter(it, dp(12).toFloat(), 130L) }
        val current: View? = if (pager!!.pageCount() > 0) pager!!.getChildAt(pager!!.page()) else null
        if (current != null) UiKit.enter(current, dp(14).toFloat(), 40L)

        // Safety net: whatever happens above (cancelled animation, a mid-flight
        // relayout), make sure the page is visible shortly after.
        overlay!!.postDelayed(Runnable {
            UiKit.reveal(hero!!)
            tabBar?.let { UiKit.reveal(it) }
            if (current != null) UiKit.reveal(current)
        }, 900L)
    }

    private fun isDarkMode(): Boolean {
        val m = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return m == Configuration.UI_MODE_NIGHT_YES
    }

    // ---------------------------------------------------------------- 调色板

    private fun cBg(): Int = if (skin == null) 0xFFF4F5F7.toInt() else skin!!.bg

    private fun cGlass(): Int = if (skin == null) 0xFFFFFFFF.toInt() else skin!!.surface

    private fun cRimHi(): Int = if (skin == null) 0xFFFFFFFF.toInt() else skin!!.rimHi

    private fun cRimLo(): Int = if (skin == null) 0x33FFFFFF else skin!!.rimLo

    private fun cTxP(): Int = if (skin == null) 0xFF14171C.toInt() else skin!!.text

    private fun cTxS(): Int = if (skin == null) 0xFF5B6472.toInt() else skin!!.text2

    private fun cAccent(): Int = if (skin == null) 0xFF3482FF.toInt() else skin!!.accent

    private fun cRipple(): Int = if (dark) 0x22FFFFFF else 0x0F000000

    private fun cTrackOff(): Int = if (skin == null) 0x2E8A94A4 else skin!!.chipBg

    private fun cDotOk(): Int = if (skin == null) 0xFF12A150.toInt() else skin!!.success

    private fun cDotBad(): Int = if (skin == null) 0xFFE94634.toInt() else skin!!.danger

    private fun blobColors(): IntArray {
        return if (dark)
            intArrayOf(HyperDesign.alpha(skin!!.accent, 0.15f), HyperDesign.alpha(skin!!.success, 0.14f), HyperDesign.alpha(skin!!.accent, 0.13f))
        else
            intArrayOf(HyperDesign.alpha(skin!!.accent, 0.12f), HyperDesign.alpha(skin!!.success, 0.12f), 0x16A78BFA)
    }

    // ---------------------------------------------------------------- 背景光斑

    /**
     * Decorative bloom behind everything.
     *
     * Previous build added giant radial Views as a weighted band, which stole
     * half the screen and rendered as one enormous disc. Blooms now paint into a single
     * custom Drawable set as the WINDOW background, so they are truly behind the content
     * and cannot intercept touches or consume layout space.
     */
    /**
     * Decorative bloom behind everything.
     *
     * First attempt painted three huge radial gradients as the window background with
     * radii up to 0.62 of the screen diagonal; on a 1080x2400 panel that read as one
     * enormous green disc bleeding through the whole UI. Two lessons applied here:
     *   - the base colour is fully opaque first, so the blooms only tint, never flood;
     *   - alpha stays low (the caller passes faint ARGB) and radii are much smaller,
     *     confined to the top and bottom corners like a real background wash.
     */
    private fun applyWindowBloom() {
        try {
            window.setBackgroundDrawable(BloomDrawable(blobColors(), cBg()))
        } catch (ignored: Throwable) {
            window.setBackgroundDrawable(ColorDrawable(cBg()))
        }
    }

    /** Faint radial washes in the corners; never affects layout and never intercepts input. */
    private class BloomDrawable(private val colors: IntArray, private val base: Int) :
            android.graphics.drawable.Drawable() {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val cx = floatArrayOf(0.05f, 0.95f, 0.50f)
        private val cy = floatArrayOf(0.02f, 0.20f, 1.00f)
        private val rr = floatArrayOf(0.34f, 0.26f, 0.30f)

        private val shaders = arrayOfNulls<android.graphics.Shader>(cx.size)
        private var cachedW = -1
        private var cachedH = -1
        private var cachedLeft = Int.MIN_VALUE
        private var cachedTop = Int.MIN_VALUE

        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            if (b.isEmpty) return
            // Opaque base first: blooms are a tint over it, not the colour itself.
            canvas.drawColor(base)
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            val max = Math.max(w, h)
            // The window background keeps the same bounds for the whole session, so the
            // three radial shaders are built once instead of on every draw() pass -- the
            // old version allocated a fresh RadialGradient per bloom per frame.
            if (shaders[0] == null || w != cachedW.toFloat() || h != cachedH.toFloat()
                    || b.left != cachedLeft || b.top != cachedTop) {
                cachedW = w.toInt()
                cachedH = h.toInt()
                cachedLeft = b.left
                cachedTop = b.top
                var i = 0
                while (i < colors.size && i < cx.size) {
                    val x = b.left + w * cx[i]
                    val y = b.top + h * cy[i]
                    // Clamp radius hard: nothing bigger than a third of the screen.
                    val radius = Math.min(max * rr[i], max * 0.34f)
                    val solid = colors[i]
                    val clear = solid and 0x00FFFFFF
                    shaders[i] = android.graphics.RadialGradient(
                            x, y, radius, solid, clear, android.graphics.Shader.TileMode.CLAMP)
                    i++
                }
            }
            var i = 0
            while (i < shaders.size && i < cx.size) {
                if (shaders[i] == null) {
                    i++
                    continue
                }
                paint.setShader(shaders[i])
                val x = b.left + w * cx[i]
                val y = b.top + h * cy[i]
                val radius = Math.min(max * rr[i], max * 0.34f)
                canvas.drawCircle(x, y, radius, paint)
                i++
            }
            paint.setShader(null)
        }

        override fun setAlpha(alpha: Int) {}

        override fun setColorFilter(cf: android.graphics.ColorFilter?) {
            paint.setColorFilter(cf)
        }

        override fun getOpacity(): Int = android.graphics.PixelFormat.OPAQUE
    }

    // ---------------------------------------------------------------- 玻璃材质

    /** 玻璃面板：底层高光 rim + 内层半透明体，双层圆角模拟玻璃厚度 */
    private fun glass(radiusDp: Float): Drawable {
        val s = skin
        if (s != null) return s.glass(radiusDp)
        return UiKit.glass(cGlass(), cRimHi(), cRimLo(), dp(radiusDp).toFloat(), Math.max(1, dp(1f)))
    }

    /** 旧签名保留：直接委托给 UiKit，保证已有调用点仍可编译 */
    private fun ripple(content: Drawable, radiusDp: Float): Drawable {
        return UiKit.ripple(cRipple(), content, dp(radiusDp).toFloat())
    }

    private fun capsule(color: Int): GradientDrawable {
        val g = GradientDrawable()
        g.setShape(GradientDrawable.RECTANGLE)
        g.cornerRadius = dp(14f).toFloat()
        g.setColor(color)
        g.setSize(dp(46), dp(28))
        return g
    }

    /** 自绘胶囊开关：轨道染青、thumb 带骨至挤压，抛出带弹道感 */
    private fun makeSwitch(): GlassSwitch {
        val sw = GlassSwitch(this)
        sw.setTrackColors(cTrackOff(), cAccent())
        sw.setThumbColors(0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt())
        // 不再用 setAlpha 假装「未就绪」：开关从第一帧起就画真实状态、并且可点。
        // 服务未绑定时点击会走写入失败分支给出 Toast，而不是变成一颗点不动的灰胶囊。
        return sw
    }

    companion object {
        /** 回执轮询间隔。宿主发完广播到本地落盘是毫秒级，1.5 秒足够快又不会烧电。 */
        private const val CAPTURE_POLL_MS = 1500L

        const val PAGE_BAIDU = 0
        const val PAGE_AMAP = 1
        const val PAGE_TMAP = 2
        const val PAGE_OTHER = 3

        private const val GLASS_R = 22 // 卡片圆角 dp
        private const val HEAD_R = 18 // 抽屉头/按钮圆角 dp

        /**
         * 把一个开关报给搜索索引。
         *
         * <p>调用点在开关工厂里而不是页面构建循环里：那样才能同时拿到“界面显示的标题”
         * 和“配置键”，而不必让调用方再传一遍。
         */
        private fun index(f: SwitchFinder?, key: String?, title: String?, note: String?, page: Int) {
            if (f == null || key == null) return
            try {
                f.index(key, title, note, page)
            } catch (ignored: Throwable) {
            }
        }

        // ── 底部标签栏下标 ────────────────────────────────────────────────
        const val TAB_HOME = 0
        const val TAB_CONFIG = 1
        const val TAB_BACKUP = 2
        const val TAB_ABOUT = 3

        // ── 配置管理（死链 showConfigManager → showConfigMore → showConfigFile 用） ──
        private const val CFG_SNAPSHOT = "cfg_snapshot"
        private const val CFG_FILE = "Mapadkiller_config.json"

        /** 绑定前快轮询（等 LSPosed 服务），绑定后降频，避免每 800ms 白跑一遍 UI 刷新。 */
        private const val POLL_FAST = 400L
        private const val POLL_SLOW = 2500L

        /** 行上缓存的 haystack key。用框架不会占用的负数 id，避免再建 ids.xml。 */
        private const val TAG_HAYSTACK = 0x7f0f0001

        /**
         * 行上的「这是一个可配置项」记号。
         *
         * <p>抽屉头行要显示「N 项」计数，而计数必须在行全部建完之后才算得准。与其另建一张
         * key → 行 的映射（会和真实界面脱节），不如在行根上打个 tag，建完后沿子视图数一遍。
         * 只有真正承载配置的行（开关 / 滑块 / 离散值）才打，说明文字行不打。
         */
        private const val TAG_ITEM = 0x7f0f0002
        private const val TAG_DRAWER_HEAD = 0x7f0f0003

        /** 卡片内行的上下 padding —— 单行 8 dp（配 56 dp 最小高居中）、带副标题 10 dp。 */
        private const val ROW_PAD_V = 8
        private const val ROW_PAD_V_TALL = 10

        /** 已经提示过的抓取回执时间戳，**持久化**在 capture_report prefs 的 ack_at。 */
        private const val K_ACK_AT = "ack_at"

        /** root 直启高德的结果缓存：-1 未知 / 0 不可用 / 1 可用。 */
        private var sRootLaunch = -1

        private fun fixed(s: Skin, wDp: Int, hDp: Int): LinearLayout.LayoutParams {
            return LinearLayout.LayoutParams(s.dp(wDp.toFloat()), s.dp(hDp.toFloat()))
        }

        private fun fixedMargin(s: Skin, wDp: Int, hDp: Int, rightDp: Int): LinearLayout.LayoutParams {
            val lp = LinearLayout.LayoutParams(s.dp(wDp.toFloat()), s.dp(hDp.toFloat()))
            lp.rightMargin = s.dp(rightDp.toFloat())
            return lp
        }

        private fun withTop(s: Skin, topDp: Int): LinearLayout.LayoutParams {
            val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.topMargin = s.dp(topDp.toFloat())
            return lp
        }

        private fun hostPackageOf(pageId: Int): String? {
            if (pageId == PAGE_BAIDU) return EmbeddedSettingsPolicy.BAIDU
            if (pageId == PAGE_AMAP) return EmbeddedSettingsPolicy.AMAP
            if (pageId == PAGE_TMAP) return EmbeddedSettingsPolicy.TENCENT
            return null
        }

        private fun lockPage(v: View?) {
            if (v == null) return
            // A read-only page still allows browsing its categories.
            if (v.getTag(TAG_DRAWER_HEAD) != null) return
            if (v !is ScrollView) {
                if (v.isClickable) v.isClickable = false
                if (v.isLongClickable) v.isLongClickable = false
                if (v.isEnabled) v.isEnabled = false
                if (v is GlassSwitch || v is GlassSlider) {
                    v.setOnTouchListener(object : View.OnTouchListener {
                        override fun onTouch(view: View, event: MotionEvent): Boolean {
                            return true // 吞掉，不产生任何状态变化
                        }
                    })
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    lockPage(v.getChildAt(i))
                }
            }
        }
    }

    // ---------------------------------------------------------------- 版本 / 更新

    private val updateCb: UpdateChecker.Callback = UpdateChecker.Callback { latest, outdated, source ->
        renderVersionLines()
        if (outdated && latest != null && !updateDialogShown) {
            updateDialogShown = true
            showUpdateDialog(latest)
        }
    }

    /** 版本行配色：已是最新=绿、有新版本=黄、未获取=灰（点一下强制刷新）。 */
    private fun renderVersionLines() {
        val line = verLine ?: return
        val latest = UpdateChecker.latest(this)
        val out = UpdateChecker.isOutdated(this)
        line.text = if (out && latest != null) "可更新至 v$latest" else "当前 v" + Version.LABEL
        line.setTextColor(skin!!.text2)
        updateBtn?.let { button ->
            button.text = if (out) "更新" else if (latest == null) "检查" else "已是最新"
            button.setTextColor(if (out || latest == null) skin!!.accent else skin!!.text3)
            button.background = UiKit.rippleBare(cRipple(), dp(Skin.R_CONTROL).toFloat())
        }
    }

    /** 最佳适配：模块 hook 点验证过的目标版本 vs 本机实际版本 */
    private fun adaptSummary(): String {
        val sb = StringBuilder("已验证版本：")
        for (i in Version.TARGETS.indices) {
            val pkg = Version.TARGETS[i][0]
            if (embedded() && embeddedHost != pkg) continue
            val label = Version.TARGETS[i][1]
            val want = targetBaseline(Version.TARGETS[i])
            if (sb.length > "已验证版本：".length) sb.append("　")
            sb.append(label).append(' ').append(want)
            val inst = installedVersion(pkg)
            if (inst == null) {
                sb.append("（未安装）")
            } else if (matchesTargetVersion(Version.TARGETS[i], inst)) {
                sb.append("（本机 ").append(inst).append(" ✔）")
            } else {
                sb.append("（本机 ").append(inst).append("，逐项检测兼容）")
            }
        }
        return sb.toString()
    }

    private fun targetBaseline(target: Array<String>): String {
        if (target[0] == AmapEdition.PKG_AMAP && target.size > 3
                && AmapEdition.detect(this).edition == AmapEdition.Edition.PLAY) {
            return target[3]
        }
        return target[2]
    }

    private fun matchesTargetVersion(target: Array<String>, inst: String): Boolean {
        for (idx in 2 until target.size) {
            val v = target[idx]
            if (inst == v || inst.startsWith(v)) return true
        }
        return false
    }

    private fun installedVersion(pkg: String): String? {
        try {
            val pm = packageManager
            val pi = pm.getPackageInfo(pkg, 0)
            return pi?.versionName
        } catch (t: Throwable) {
            return null
        }
    }

    /**
     * 发现新版本：四个出口 —— **服务器下载**（主）/ GitHub 页（备用）/ Telegram / 稍后更新。
     * 用两行按钮，避免三个按钮塞不下第四个选项。
     */
    private fun showUpdateDialog(latest: String) {
        val dlg = AlertDialog.Builder(this).create()
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.background = skin!!.glassFor(box, GLASS_R.toFloat())
        val pad = dp(20)
        box.setPadding(pad, dp(18), pad, dp(14))

        box.addView(text("发现新版本 v" + latest, 18f, Typeface.BOLD, cTxP()))

        val msg = "当前版本 v" + Version.LABEL + "　→　最新版本 v" + latest +
                "\n\n【直接从服务器下载】「服务器下载」取的是作者服务器上的安装包，" +
                "国内网络可直接打开；内置版会自动选与你当前地图对应的那个包。" +
                "\n\n「GitHub 页」是项目发布页，需要能访问 GitHub，只作备用。" +
                "\n\n更新后建议强停三家地图 App 再重新打开。"
        val mv = text(msg, 13f, Typeface.NORMAL, cTxS())
        mv.setLineSpacing(0f, 1.28f)
        val mlp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        mlp.topMargin = dp(10)
        box.addView(mv, mlp)

        val r1 = LinearLayout(this)
        r1.orientation = LinearLayout.HORIZONTAL
        val rlp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        rlp.topMargin = dp(16)
        r1.addView(dlgButton("服务器下载", true, Runnable {
            openUrl(mirrorUrl())
            dlg.dismiss()
        }), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        r1.addView(spacer(dp(10)))
        r1.addView(dlgButton("GitHub 页", false, Runnable {
            openUrl(Version.RELEASES)
            dlg.dismiss()
        }), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(r1, rlp)

        val r2 = LinearLayout(this)
        r2.orientation = LinearLayout.HORIZONTAL
        val rlp2 = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        rlp2.topMargin = dp(10)
        r2.addView(dlgButton("TG 通知频道", false, Runnable {
            openUrl(Version.TG)
            dlg.dismiss()
        }), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        r2.addView(spacer(dp(10)))
        r2.addView(dlgButton("稍后更新", false, Runnable {
            dlg.dismiss()
        }), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(r2, rlp2)

        dlg.setView(box)
        dlg.show()
        try {
            val w = dlg.getWindow()
            if (w != null) w.setBackgroundDrawable(ColorDrawable(0))
        } catch (ignored: Throwable) {
        }
    }

    /**
     * 新版本安装包地址：服务端清单优先（内置版自动选宿主对应的包），
     * 拿不到才退回项目发布页（需要能访问 GitHub，只作兜底）。
     */
    private fun mirrorUrl(): String {
        try {
            val url = UpdateChecker.downloadUrl(this)
            if (url != null) return url
        } catch (ignored: Throwable) {
        }
        return Version.RELEASES
    }

    /** 圆角纯色背景（更新按钮用） */
    private fun capsuleBg(color: Int, radiusDp: Int): GradientDrawable {
        val g = GradientDrawable()
        g.setColor(color)
        g.cornerRadius = dp(radiusDp.toFloat()).toFloat()
        return g
    }

    private fun dlgButton(label: String, primary: Boolean, action: Runnable): TextView {
        val b = text(label, 14f, Typeface.BOLD, if (primary) 0xFFFFFFFF.toInt() else cAccent())
        b.gravity = Gravity.CENTER
        b.setPadding(dp(8), dp(12), dp(8), dp(12))
        val bg = GradientDrawable()
        bg.setColor(if (primary) (if (dark) 0xFF2F6BFF.toInt() else 0xFF0A6CF5.toInt())
        else (if (dark) HyperDesign.alpha(skin!!.accent, 0.20f) else HyperDesign.alpha(skin!!.accent, 0.12f)))
        bg.cornerRadius = dp(HEAD_R.toFloat()).toFloat()
        b.background = ripple(bg, HEAD_R.toFloat())
        b.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                action.run()
            }
        })
        return b
    }

    // ---------------------------------------------------------------- 区块构建

    /**
     * ⚠ 死代码（docs/current-ui-inventory.md §4 P1）：零调用 —— overlay / column / hero
     * 三个字段也从未赋值，本方法即使被调也会在 glass(24f) 之后崩在 hero 上。
     * 保留不删，仅标注。
     */
    private fun buildHero(host: LinearLayout) {
        // ── 玻璃状态卡：标题 + 右侧状态药丸 + 实时指标条 ──────────────────
        // Old build stacked five full-width text rows (740 px of a 2276 px screen) and
        // let the "verified versions" line wrap onto three lines. Everything that can be
        // a compact pill is one now, and the long version string is collapsed behind tap.
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.background = glass(24f)
        card.setPadding(dp(18), dp(16), dp(18), dp(14))
        card.elevation = 0f
        UiKit.clipRounded(card, dp(24f).toFloat())

        // 首行：标题 与 状态药丸
        val titleRow = LinearLayout(this)
        titleRow.orientation = LinearLayout.HORIZONTAL
        titleRow.gravity = Gravity.CENTER_VERTICAL

        val title = text("Mapadkiller", 21f, Typeface.BOLD, cTxP())
        titleRow.addView(title, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        navPill = LinearLayout(this)
        navPill!!.orientation = LinearLayout.HORIZONTAL
        navPill!!.gravity = Gravity.CENTER_VERTICAL
        navPill!!.setPadding(dp(11), dp(6), dp(13), dp(6))
        navPill!!.background = UiKit.ripple(cRipple(), UiKit.plate(pillBg(), dp(999).toFloat()), dp(999).toFloat())
        navPill!!.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                showStatusDetail()
            }
        })
        UiKit.pressable(navPill!!, 0.94f)
        // Exact pixel size: WRAP_CONTENT on a bare View with only a GradientDrawable
        // resolves to nothing, so the drawable expands and floods the parent. That is
        // exactly how a 7dp status dot once rendered as a full-screen green disc.
        val dotLp = LinearLayout.LayoutParams(dp(7), dp(7))
        dotLp.rightMargin = dp(6)
        dotLp.gravity = Gravity.CENTER_VERTICAL
        navPill!!.addView(dot(cDotOk(), 7), dotLp)
        statusPillText = text("—", 12f, Typeface.BOLD, cTxP())
        navPill!!.addView(statusPillText)
        titleRow.addView(navPill, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        card.addView(titleRow)

        // 副标题一行：作用域摘要（过长时省略，详情进弹层）
        statusView = text("", 12f, Typeface.NORMAL, cTxS())
        statusView!!.isSingleLine = true
        statusView!!.ellipsize = android.text.TextUtils.TruncateAt.END
        val slp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        slp.topMargin = dp(6)
        card.addView(statusView, slp)

        // 指标条：三个等宽小格子（版本 / 作用域 / 广告 SDK）
        metricRow = LinearLayout(this)
        metricRow!!.orientation = LinearLayout.HORIZONTAL
        val mlp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        mlp.topMargin = dp(14)
        card.addView(metricRow, mlp)
        buildMetrics()

        host.addView(card, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 版本提示行（放在卡片下方，单行、可点）
        verLine = text("", 12f, Typeface.BOLD, cTxS())
        verLine!!.setPadding(dp(6), dp(10), dp(6), 0)
        verLine!!.isSingleLine = true
        verLine!!.ellipsize = android.text.TextUtils.TruncateAt.END
        verLine!!.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                Toast.makeText(this@MainActivity, "正在检查更新…", Toast.LENGTH_SHORT).show()
                UpdateChecker.check(this@MainActivity, true, updateCb)
            }
        })
        host.addView(verLine, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        adLine = text("", 11f, Typeface.NORMAL, cTxS())
        adLine!!.setLineSpacing(0f, 1.2f)
        adLine!!.setPadding(dp(6), dp(4), dp(6), dp(2))
        adLine!!.visibility = View.GONE // 详细适配信息收进弹层，不再撑高首页
        host.addView(adLine)

        updateBtn = text("检查版本更新", 13f, Typeface.BOLD, 0xFFFFFFFF.toInt())
        updateBtn!!.gravity = Gravity.CENTER
        updateBtn!!.setPadding(dp(14), dp(11), dp(14), dp(11))
        val blp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        blp.topMargin = dp(12)
        updateBtn!!.background = UiKit.ripple(cRipple(), UiKit.gradient(
                cAccentTop(), cAccentBottom(), dp(16).toFloat()), dp(16).toFloat())
        updateBtn!!.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                if (UpdateChecker.isOutdated(this@MainActivity)) {
                    showUpdateDialog(UpdateChecker.latest(this@MainActivity)!!)
                    return
                }
                Toast.makeText(this@MainActivity, "正在检查更新…", Toast.LENGTH_SHORT).show()
                UpdateChecker.check(this@MainActivity, true, updateCb)
            }
        })
        UiKit.pressable(updateBtn!!, 0.97f)
        host.addView(updateBtn, blp)

        renderVersionLines()
    }

    private var statusPillText: TextView? = null

    /** 三格实时指标（等宽，各自可点） */
    private fun buildMetrics() {
        if (metricRow == null) return
        metricRow!!.removeAllViews()
        metricRow!!.addView(metric("版本", versionMetric, Runnable { verLine!!.performClick() }), metricLp(0))
        metricRow!!.addView(metric("作用域", scopeMetric, Runnable { showStatusDetail() }), metricLp(1))
        metricRow!!.addView(metric("广告 SDK", sdkMetric, Runnable { showLearnedSdks() }), metricLp(2))
    }

    private fun metricLp(index: Int): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        if (index > 0) lp.leftMargin = dp(8)
        return lp
    }

    private var versionMetric = "—"
    private var scopeMetric = "—"
    private var sdkMetric = "—"
    /** 作用域那一格的配色（绿=已勾选 / 红=未勾选 / 灰=读不到）。 */
    private var scopeMetricColor = 0xFF7A8290.toInt()
    /** 已捕获 SDK 数量的短缓存：心跳里不必每次都重建 + 排序整张清单。 */
    private var sdkCacheCount = -1
    private var sdkCacheAt = 0L

    /** 单格指标：值 + 标签，两行，玻璃底 */
    private fun metric(label: String, value: String, action: Runnable?): View {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(11), dp(9), dp(11), dp(9))
        box.background = UiKit.ripple(cRipple(), UiKit.plate(metricBg(), dp(13).toFloat()), dp(13).toFloat())
        box.contentDescription = label + " " + value
        box.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                action?.run()
            }
        })
        UiKit.pressable(box, 0.96f)
        val v = text(value, 14f, Typeface.BOLD, cTxP())
        v.isSingleLine = true
        v.ellipsize = android.text.TextUtils.TruncateAt.END
        box.addView(v)
        val l = text(label, 10f, Typeface.NORMAL, cTxS())
        l.setPadding(0, dp(2), 0, 0)
        box.addView(l)
        box.tag = v
        return box
    }

    /** 刷新三格指标文案 + 配色 */
    private fun refreshMetrics() {
        if (metricRow == null) return
        versionMetric = "v" + Version.LABEL
        val sdk = sdkCount()
        sdkMetric = sdk.toString()
        for (i in 0 until metricRow!!.childCount) {
            val box = metricRow!!.getChildAt(i)
            val tag = box.tag
            if (tag !is TextView) continue
            val tv = tag
            val value = if (i == 0) versionMetric else if (i == 1) scopeMetric else sdkMetric
            tv.textSize = if (value.length > 9) 11.5f else 14f
            // 三格各自配色：版本=强调色、作用域=绿/红/灰、SDK=有捕获才点亮。
            val color = if (i == 0) cAccent()
            else if (i == 1) scopeMetricColor
            else (if (sdk > 0) cAccent() else cTxS())
            if (!value.contentEquals(tv.text)) tv.text = value
            tv.setTextColor(color)
            box.contentDescription = (if (i == 0) "版本 " else if (i == 1) "作用域 " else "广告 SDK ") + value
        }
    }

    /** SDK 计数（1.5s 短缓存）：learnedListForApp() 会走服务读 + 排序，不该每拍都跑。 */
    private fun sdkCount(): Int {
        val now = android.os.SystemClock.uptimeMillis()
        if (sdkCacheCount >= 0 && now - sdkCacheAt < 1500L) return sdkCacheCount
        var n = 0
        try {
            n = SdkAutoBlock.learnedListForApp().size
        } catch (ignored: Throwable) {
        }
        sdkCacheCount = n
        sdkCacheAt = now
        return n
    }

    private fun pillBg(): Int = if (dark) 0x1FFFFFFF else 0x14FFFFFF

    private fun metricBg(): Int = if (dark) 0x14FFFFFF else 0x0D000000

    private fun cAccentTop(): Int = if (dark) 0xFF4C8DFF.toInt() else 0xFF3D82FF.toInt()

    private fun cAccentBottom(): Int = if (dark) skin!!.accent.toInt() else 0xFF0A5CE0.toInt()

    /** 小圆点指示器（尺寸由调用方的 LayoutParams 决定，避免 WRAP_CONTENT 无限拉伸） */
    private fun dot(color: Int, sizeDp: Int): View {
        val v = View(this)
        val g = GradientDrawable()
        g.setShape(GradientDrawable.OVAL)
        g.setColor(color)
        v.background = g
        return v
    }

    /**
     * 去广告卡片：始终开启、不折叠，作为页面第一块「仪表盘」
     *
     * ⚠ 死代码（§4 P1）：零调用，保留不删。
     */
    private fun buildForcedCard(root: LinearLayout) {
        val card = newCard()
        val head = text("高德 · 精确协议适配", 13f, Typeface.BOLD, cAccent())
        head.setPadding(dp(4), dp(10), 0, dp(4))
        card.addView(head)
        addNoteRow(card, "按功能检测原生入口，不因版本号变化停用整个模块。入口不兼容时仅跳过该项；其余功能继续生效。")
        addNoteRow(card, "高德已移除运行时 dex 检索、文本扫描与坐标重排。下方 SDK 清单用于百度、腾讯地图的原有兼容功能。")
        sdkRow = addActionButton(card, sdkSummary(), Runnable { showLearnedSdks() })
        root.addView(card, cardLp())
    }

    /**
     * 当前正在构建/正在被搜索的那一页的抽屉组。
     *
     * <p>不是 final：四页各建一次，每次换一块。正因为 {@link #secs} 只指当前页，
     * 搜索时遍历它才不会把另外三页的抽屉一起展开 —— 那会让 pager 里的每一页都被改坏。
     */
    private var secs: MutableList<Sec> = ArrayList()

    private class Sec {
        lateinit var group: LinearLayout
        lateinit var card: LinearLayout
        /** 卡片内的头行（标题 + 下拉箭头）。搜索态会藏起来，改用卡片外的纯文字标题。 */
        lateinit var head: View
        /** 搜索态专用：卡片外的纯文字分组标题（无背景、无卡片）。 */
        lateinit var label: TextView
        lateinit var chev: View
        /** 头行右侧的「N 项」计数（行全部建完后由 [refreshDrawerCounts] 填）。 */
        var count: TextView? = null
        var expanded = false
    }

    /** 抽屉分组：一张卡片 = 一个分类。头行常显，展开的内容落在同一张卡里。 */
    private fun newDrawer(title: String): Sec {
        val s = Sec()
        s.expanded = false
        s.group = LinearLayout(this)
        s.group.orientation = LinearLayout.VERTICAL
        // 主卡片：surfaceContainer 实底 + 16 dp squircle，**不描边**。
        // 这里刻意不用 GlassDrawable：它的「1 dp 深色外圈 + 0.8 dp 白色内圈」双层 rim
        // 在白底上会被看成一条浮在卡片外面的灰色阴影带（外圈 224 被两侧 255/253 夹住），
        // 再叠一层 skin.shadow() 就是用户报的「怪状阴影」。
        s.group.background = skin!!.solid(skin!!.surface, Skin.R_CARD.toFloat())
        UiKit.clipRounded(s.group, dp(Skin.R_CARD.toFloat()).toFloat())
        s.group.elevation = 0f

        val head = LinearLayout(this)
        head.setTag(TAG_DRAWER_HEAD, true)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.minimumHeight = dp(HyperDesign.ROW_H.toFloat())
        head.setPadding(dp(HyperDesign.ROW_PAD.toFloat()), dp(8), dp(HyperDesign.ROW_PAD.toFloat()), dp(8))
        head.background = UiKit.rippleBare(cRipple(), dp(Skin.R_INNER.toFloat()).toFloat())
        UiKit.pressable(head, HyperDesign.PRESS_ROW)

        head.addView(skin!!.rowTitle(title),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // 计数紧贴右侧：小灰字，和标题同一行 —— 别让它在最右边单独立柱。
        val cnt = skin!!.text("", Skin.T_CAPTION, Skin.REGULAR, skin!!.text3)
        val cntLp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        cntLp.rightMargin = dp(Skin.S2.toFloat())
        head.addView(cnt, cntLp)
        s.count = cnt

        s.chev = Icon(this, Icon.CHEVRON, skin!!.text3)
        head.addView(s.chev, LinearLayout.LayoutParams(dp(16), dp(16)))

        head.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                toggle(s)
            }
        })
        s.head = head
        s.group.addView(head, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 搜索态的分组标题：卡片外的纯文字，与抽屉头行互斥显示（平时 GONE）。
        // 左缘与卡片内行标题对齐：本页根容器已带 12 dp 页边距，标题只补卡内那 16 dp。
        s.label = sectionLabel(title)
        val llp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        llp.topMargin = dp(Skin.S4.toFloat())
        s.label.visibility = View.GONE
        list!!.addView(s.label, llp)

        s.card = LinearLayout(this)
        s.card.orientation = LinearLayout.VERTICAL
        // 卡内不再留左右 padding：行自带 16 dp，加起来正好等于分组标题的 16 dp。
        s.card.setPadding(0, 0, 0, dp(6f))
        s.card.visibility = View.GONE
        s.group.addView(s.card, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val glp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        glp.topMargin = dp(Skin.S2.toFloat())
        list!!.addView(s.group, glp)
        secs.add(s)
        return s
    }

    /**
     * 把每张抽屉卡片的「N 项」填上。
     *
     * <p>计数必须等行全部建完才算得准，所以放在整页构建的末尾统一扫一遍：只数打了
     * [TAG_ITEM] 的行（开关 / 滑块 / 离散值），说明文字行不算 —— 否则「18 项」里
     * 一半是标点，用户点开发现只有九个开关。
     */
    private fun refreshDrawerCounts(pageSecs: MutableList<Sec>) {
        for (i in pageSecs.indices) {
            val s = pageSecs[i]
            val cnt = s.count ?: continue
            var n = 0
            for (j in 0 until s.card.childCount) {
                if (s.card.getChildAt(j).getTag(TAG_ITEM) != null) n++
            }
            cnt.text = if (n > 0) n.toString() + " 项" else ""
        }
    }

    /**
     * Expand / collapse a drawer.
     *
     * The old build toggled visibility and faded a fixed-height card, so the rows below
     * teleported. Here the card's measured height is animated from 0 to its real size
     * while alpha and a small drift ride along, so the list opens like a drawer instead
     * of snapping. The chevron rotates with a spring so the tap feels acknowledged.
     */
    private fun toggle(s: Sec) {
        s.expanded = !s.expanded
        val parent = s.group.parent as? ViewGroup ?: s.group
        s.chev.animate().cancel()
        s.chev.animate().rotation(if (s.expanded) 90f else 0f).setStartDelay(0L)
                .setDuration(if (HyperMotion.enabled()) HyperMotion.DUR_MOVE else 0L)
                .setInterpolator(HyperMotion.STANDARD).start()
        s.head.isSelected = s.expanded
        UiKit.setExpanded(parent, s.card, s.expanded, true)
    }

    private fun revealNow(s: Sec) {
        s.card.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
        s.card.requestLayout()
        s.card.alpha = 0f
        s.card.animate().alpha(1f).setDuration(UiKit.DUR_BASE)
                .setInterpolator(UiKit.DECELERATE).start()
    }

    /** Measure a card at wrap_content without disturbing its current layout. */
    private fun measureCard(card: View): Int {
        try {
            var width = card.width
            if (width <= 0) width = if (overlay == null) 0 else overlay!!.width - dp(32)
            if (width <= 0) return 0
            card.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            return card.measuredHeight
        } catch (t: Throwable) {
            return 0
        }
    }

    /** Render the same key/title/metric catalogue as the embedded panel. */
    private fun buildDrawers() {
        fun addItem(card: LinearLayout, item: PanelTypes.Item) {
            val key = item.key
            if (key == null) addNoteRow(card, item.title)
            else {
                addSwitch(card, item.title, key, item.strict, item.invert)
                if (!item.note.isNullOrEmpty()) addNoteRow(card, item.note!!)
            }
        }
        for (group in AmapPanel.groups()) {
            // Keep long tool categories independently collapsible, but obtain
            // every ID/key from the shared catalogue used by the hooks.
            if (group.label == "首页工具" && group.sections != null) {
                val ordering = newDrawer("高德 · 工具排序")
                ordering.card.addView(AmapPanel.toolOrderEntry(this))
                for (section in group.sections!!) {
                    @Suppress("UNCHECKED_CAST")
                    val items = section[1] as Array<PanelTypes.Item>
                    if (items.isEmpty()) continue
                    val sec = newDrawer("高德 · 工具：" + section[0])
                    for (item in items) addItem(sec.card, item)
                }
                continue
            }
            val sec = newDrawer("高德 · " + group.label)
            if (group.note != null) addNoteRow(sec.card, group.note!!)
            group.items?.forEach { addItem(sec.card, it) }
            group.sections?.forEach { section ->
                val label = skin!!.text(section[0].toString(), Skin.T_CAPTION, Skin.MEDIUM, skin!!.text2)
                label.setPadding(dp(16), dp(12), dp(16), dp(4))
                sec.card.addView(label, skin!!.matchWrap())
                @Suppress("UNCHECKED_CAST")
                val items = section[1] as Array<PanelTypes.Item>
                items.forEach { addItem(sec.card, it) }
            }
            group.metrics?.forEach { metric ->
                val values = metric.values
                val step = if (values.size > 1) values[1] - values[0] else 0
                if (values.size > 3 && step > 0 && (1 until values.size).all { values[it] - values[it - 1] == step }) {
                    addCruiseSlider(sec.card, metric.title, metric.key, values.first(), values.last(), metric.def, metric.unit, step)
                } else addChoiceRow(sec.card, metric.title, metric.key, values, metric.def, metric.unit)
                if (metric.note != null) addNoteRow(sec.card, metric.note!!)
            }
            group.action?.let { action ->
                addActionButton(sec.card, action.label(), Runnable {
                    glassDialog("确认执行一键净化？", "将关闭后台冗余推送与唤醒等耗时项，部分项目需强停重开高德后生效。",
                            "确认", Runnable {
                                val written = action.run()
                                syncSwitches()
                                toast(if (written > 0) "已保存，强停重开高德后生效" else "配置写入失败，请检查服务连接")
                            }, null, null, "取消", null)
                })
            }
            if (group.label == "特殊功能") {
                addSlimButton(sec.card, MainHook.PKG_AMAP, "高德地图")
            }
        }
    }

    // ══════════════════════════════════════════════ v2.0.0 分页（百度 / 高德 / 其他）

    private fun newPage(): ScrollView {
        val sv = ScrollView(this)
        sv.setFillViewport(true)
        sv.clipToPadding = false
        sv.isVerticalScrollBarEnabled = false
        pages.add(sv)
        return sv
    }

    private fun pageRoot(sv: ScrollView): LinearLayout {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        val p = dp(HyperDesign.PAGE_PAD)
        root.setPadding(p, dp(4), p, dp(24))
        sv.addView(root)
        return root
    }

    /** 抽屉挂载点：CHANGING 过渡让折叠/展开时后续卡片平滑上移/下移 */
    private fun newMount(): LinearLayout {
        val mount = LinearLayout(this)
        mount.orientation = LinearLayout.VERTICAL
        return mount
    }

    /** 页 0：百度地图 —— 分类来自 org.navkit.bgeo.Spec（开关写 nk_bgeo_prefs） */
    private fun buildBaiduPage(): ScrollView {
        val sv = newPage()
        val root = pageRoot(sv)
        val mount = newMount()
        root.addView(mount)
        val old = list
        val pageSecs: MutableList<Sec> = ArrayList()
        secs = pageSecs
        list = mount
        expandSnapshot.clear()
        registerPageTarget(PAGE_BAIDU, pageSecs)
        try {
            val cats = org.navkit.bgeo.Spec.cats()
            for (i in cats.indices) {
                val cat = cats[i]
                val sec = newDrawer(cat.title ?: "")
                val catSub = cat.subtitle
                if (!catSub.isNullOrEmpty()) addNoteRow(sec.card, catSub)
                for (j in cat.rows.indices) {
                    val row = cat.rows[j]
                    val rowKey = row.key
                    if (rowKey == null) addNoteRow(sec.card, row.title ?: "")
                    else addBmapSwitch(sec.card, row.title ?: "", rowKey, row.note, row.invert)
                }
                if (cat.id == org.navkit.bgeo.Spec.CAT_DIAG) {
                    addActionButton(sec.card, "一键净化省电（关闭后台冗余项）", Runnable {
                        glassDialog("确认关闭后台冗余项？", "将关闭后台推送与定时唤醒，改动后需强停重开百度地图生效。",
                                "确认", Runnable {
                                    val written = org.navkit.bgeo.Cfg.enableAllPower()
                                    syncSwitches()
                                    toast(if (written > 0) "已保存，强停重开百度地图后生效" else "配置写入失败，请检查服务连接")
                                }, null, null, "取消", null)
                    })
                    addSlimButton(sec.card, org.navkit.bgeo.MainHook.PKG_BMAP, "百度地图")
                }
                // 全部默认收起：与高德页统一（v2.2.5，用户要求「不要固定展开」）
            }
        } finally {
            list = old
        }
        refreshDrawerCounts(pageSecs)
        addVersionFooter(root, "所有开关统一：打开 = 显示/保留，关闭 = 去除/拦截。首页与后台项改动后强停百度重开生效；" +
                "「我的」页开关重开该页即生效。")
        val reset = skin!!.text("全部恢复显示（清空百度侧配置）", Skin.T_CAPTION, Skin.MEDIUM,
                cDotBad())
        reset.gravity = Gravity.CENTER
        reset.setPadding(0, dp(12), 0, dp(8))
        reset.background = UiKit.rippleBare(cRipple(), dp(Skin.R_INNER.toFloat()).toFloat())
        reset.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                var ok = false
                try {
                    ok = org.navkit.bgeo.App.resetAll()
                } catch (ignored: Throwable) {
                }
                Toast.makeText(this@MainActivity,
                        if (ok) "已恢复默认，重开百度地图生效" else "LSPosed 服务未连接",
                        Toast.LENGTH_SHORT).show()
                if (ok) syncSwitches()
            }
        })
        root.addView(reset, skin!!.matchWrap())
        return sv
    }

    /** 页 1：高德地图 —— 沿用 MapAdKiller 的抽屉 */
    private fun buildAmapPage(): ScrollView {
        val sv = newPage()
        val root = pageRoot(sv)
        val mount = newMount()
        root.addView(mount)
        val old = list
        val pageSecs: MutableList<Sec> = ArrayList()
        secs = pageSecs
        list = mount
        registerPageTarget(PAGE_AMAP, pageSecs)
        try {
            buildDrawers()
        } finally {
            list = old
        }
        refreshDrawerCounts(pageSecs)
        addVersionFooter(root, "改动后请强停对应地图 App 并重新打开以生效；开关可随时单独开/关")
        return sv
    }

    /**
     * 给一页装上搜索 Target。
     *
     * <p>在页面构建<b>之前</b>调用：{@link SwitchFinder#register} 会重建该页索引，
     * 而索引是由开关工厂在随后的建行过程中一条条填进去的。
     *
     * <p>{@code pageSecs} 必须显式传进来：四页共用同一个 Activity，搜索真正发生时
     * {@link #secs} 早已指向最后构建的那一页。捕获当页自己的那份列表，
     * 搜索才碰不到别的页的抽屉。
     */
    private fun registerPageTarget(page: Int, pageSecs: MutableList<Sec>) {
        if (finder == null) return
        finder!!.register(page, object : SwitchFinder.Target {
            override fun applyQuery(query: String): Boolean {
                val saved = secs
                secs = pageSecs
                try {
                    val any = applyQueryOnPage(page, query)
                    applySearch(true)
                    return any
                } finally {
                    secs = saved
                }
            }

            override fun resetQuery() {
                val saved = secs
                secs = pageSecs
                try {
                    applySearch(false)
                    // 还原之后把每张卡片的行全部放出来，只显示命中项交由下次进入搜索时重算。
                    for (i in 0 until secs.size) {
                        val s = secs[i]
                        // 原先这里判 s == null || s.card == null：Sec 只在 newDrawer() 里构造、
                        // 三个字段必然赋值，是死判；Kotlin 侧用 lateinit 表达非空，故去掉。
                        s.group.visibility = View.VISIBLE
                        s.head.visibility = View.VISIBLE
                        s.label.visibility = View.GONE
                        filterRows(s.card, "")
                    }
                } finally {
                    secs = saved
                }
            }
        })
    }

    /** 页 2：腾讯地图 —— 分类来自 org.navkit.tgeo.Spec（开关写 nk_tgeo_prefs） */
    private fun buildTmapPage(): ScrollView {
        val sv = newPage()
        val root = pageRoot(sv)
        val mount = newMount()
        root.addView(mount)
        val old = list
        val pageSecs: MutableList<Sec> = ArrayList()
        secs = pageSecs
        list = mount
        registerPageTarget(PAGE_TMAP, pageSecs)
        try {
            // 工具目录由 hook 侧从腾讯地图进程里学回来；进本页时先同步一次。
            TmapPanel.syncLearnedTools()
            val cats = org.navkit.tgeo.Spec.cats()
            for (i in cats.indices) {
                val cat = cats[i]
                val sec = newDrawer(cat.title ?: "")
                val catSub = cat.subtitle
                if (!catSub.isNullOrEmpty()) addNoteRow(sec.card, catSub)
                for (j in cat.rows.indices) {
                    val row = cat.rows[j]
                    val rowKey = row.key
                    if (rowKey == null) addNoteRow(sec.card, row.title ?: "")
                    else addTmapSwitch(sec.card, row.title ?: "", rowKey, row.note)
                }
                if (cat.id == org.navkit.tgeo.Spec.CAT_DIAG) {
                    addSlimButton(sec.card, org.navkit.tgeo.MainHook.PKG_TMAP, "腾讯地图")
                }
                // 全部默认收起：与高德页统一（v2.2.5，用户要求「不要固定展开」）
            }
        } finally {
            list = old
        }
        refreshDrawerCounts(pageSecs)
        addVersionFooter(root, "适配腾讯地图 11.9.0。广告与推广默认全部去除；以下仅保留功能/布局开关（打开 = 显示，关闭 = 隐藏）。" +
                "底栏 / 工具宫格 / 设置家在重进首页时生效；「我的」页重进该页生效。" +
                "工具逐项开关需要先打开一次腾讯地图首页以学到完整目录。")
        return sv
    }

    /**
     * 页 3：其他 / 调试
     *
     * ⚠ 死代码（docs/current-ui-inventory.md §4 P1）：本方法**全类零调用**，唯一出现是
     * buildDrawers() 里的一句注释。模块版用户完全进不去这一页，它承载的
     * 「接收服务器公告 / 最新公告 / 隐藏桌面图标 / 抓取前 10 分钟 / 抓取后 10 分钟 /
     * 去广告说明」在模块版全部不可达。本轮只做转译 + 修 bug，**故意保留不删**
     * （删除动作单独提交）。保留时唯一的代价是未使用告警，故在此标注。
     */
    private fun buildOtherPage(): ScrollView {
        val sv = newPage()
        val root = pageRoot(sv)
        val mount = newMount()
        root.addView(mount)
        val old = list
        list = mount
        try {
            val sec = newDrawer("入口与调试")
            // 服务器公告（模块版）：「其他」页的兜底入口。开关走 Config/App.writeBoolean
            // 的同一条路（模块版 remote / 内置版 local 已分流），不另写 SharedPreferences。
            addSwitch(sec.card, "接收服务器公告", Announce.K_ON)
            addActionButton(sec.card, "最新公告", Runnable {
                Announce.showLatest(this@MainActivity)
            })
            if (embedded()) {
                addNoteRow(sec.card, "当前整合版设置仅控制本地图，配置保存在本地图的嵌入式模块服务中。修改后彻底退出并重开地图生效。")
                addNoteRow(sec.card, "返回可继续使用地图。更新整合版时，请下载对应地图的新版安装包。")
                if (embeddedAmap()) addSwitch(sec.card, "调试日志", Config.K_DEBUG_LOG)
                else addNoteRow(sec.card, "调试日志开关位于百度地图页的「诊断」分组。")
            } else {
                addLocalSwitch(sec.card, "隐藏桌面图标", App.K_HIDE_ICON)
                addNoteRow(sec.card, "隐藏后桌面图标消失；LSPosed 管理器里的「打开」入口不受影响（v1.1.0 起），" +
                        "快捷设置磁贴与 adb 命令也始终可用。")
                addNoteRow(sec.card, "高德工具列表隐藏后自动补位；旧版实验性坐标重排已移除。")
                addSwitch(sec.card, "调试日志（框架输出协议适配错误）", Config.K_DEBUG_LOG)
            }
            addActionButton(sec.card, "抓取前 10 分钟（立即生成 txt）", Runnable {
                val appCtx = applicationContext ?: this@MainActivity
                toast("正在导出最近十分钟的数据…")
                Thread(Runnable {
                    var path: String? = null
                    var errMsg: String? = null
                    try {
                        path = CaptureLog.dumpRecent(appCtx)
                    } catch (t: Throwable) {
                        errMsg = "${t.javaClass.simpleName}:${t.message ?: "err"}"
                        CaptureLog.note(android.util.Log.WARN, "NKApp", "event=capture_dump_fail err=$errMsg")
                        android.util.Log.w("NKEmbedded", "event=capture_dump_fail", t)
                    }
                    val reason = errMsg ?: CaptureLog.lastPublishError()
                    val msg = if (path != null) {
                        "已保存：$path"
                    } else {
                        "导出失败：" + (if (!reason.isNullOrEmpty()) reason else "系统拒绝写文件，见 logcat")
                    }
                    android.os.Handler(android.os.Looper.getMainLooper()).post(Runnable {
                        try {
                            Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show()
                        } catch (_: Throwable) {
                        }
                    })
                }, "nk-recent-export").start()
            })
            addActionButton(sec.card, if (CaptureLog.running())
                    "正在抓取最近十分钟的数据…（点此结束）" else "抓取后 10 分钟（从现在开始录）",
                    Runnable {
                        val started = CaptureLog.toggleLive(this@MainActivity)
                        toast(if (started) "正在抓取最近十分钟的数据…" else "已结束抓包，txt 已生成")
                    })
            addNoteRow(sec.card, "「前 10 分钟」立刻导出已经发生的事（只含这次打开高德以后的），" +
                    "「后 10 分钟」从这一刻开始录。" +
                    "两份 txt 都存到「内部存储/下载/Mapadkiller/」，文件管理器点「下载」就能看到；" +
                    "系统不给写时自动落到 Android/data/包名/files/NavKit/。")
            toggle(sec)
            val sec2 = newDrawer("去广告说明")
            addNoteRow(sec2.card, "高德使用版本专用协议适配；推荐内容由高德页的开关控制。百度、腾讯保留原有广告兼容规则和 SDK 清单。")
        } finally {
            list = old
        }
        addVersionFooter(root, if (embedded()) "Mapadkiller v" + Version.LABEL + " · 免 root 整合版"
        else "Mapadkiller v" + Version.LABEL + " · 高德 / 百度地图精简")
        return sv
    }

    /**
     * ⚠ 死代码（§4 P1）：零调用 —— tabBar 字段在本类里从未赋值，本方法即使被调也只会在
     * 第 1 行 return。保留不删，仅标注。
     */
    private fun addTab(label: String) {
        if (tabBar == null) return
        val chip = text(label, 13f, Typeface.BOLD, cTxS())
        chip.gravity = Gravity.CENTER
        chip.setPadding(dp(10), dp(10), dp(10), dp(10))
        chip.background = UiKit.rippleBare(cRipple(), dp(14f).toFloat())
        chip.isClickable = true
        UiKit.pressable(chip, 0.95f)
        chip.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                val i = tabChips.indexOf(v)
                if (i >= 0) {
                    pager!!.setPage(i, true)
                    selectTab(i)
                }
            }
        })
        val lp = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        lp.rightMargin = dp(6)
        tabChips.add(chip)
        tabBar!!.addView(chip, lp)
    }

    private fun selectTab(index: Int) {
        if (tabBar == null) return
        // 每页可搜的范围不同（“其他”页几乎没有），切页时同步决定搜索条去留。
        if (finder != null) {
            finder!!.dismissKeyboard()
            finder!!.attach(index)
        }
        for (i in 0 until tabChips.size) {
            val c = tabChips[i]
            val on = (i == index)
            // 段控样式：选中=染色胶囊 + 强调色文字；未选中=主文字色 + 0.72 不透明。
            // 之前未选中用 0.62 + 灰色文字，小屏上糊成一片“全是灰按钮”。
            c.setTextColor(if (on) cAccent() else cTxP())
            c.setTypeface(Typeface.DEFAULT_BOLD, if (on) Typeface.BOLD else Typeface.NORMAL)
            c.animate().cancel()
            c.animate().alpha(if (on) 1f else 0.72f)
                    .setDuration(UiKit.DUR_BASE)
                    .setInterpolator(UiKit.SPRING).start()
            c.background = if (on)
                UiKit.ripple(cRipple(), UiKit.plate(tabOnBg(), dp(14f).toFloat()), dp(14f).toFloat())
            else
                UiKit.rippleBare(cRipple(), dp(14f).toFloat())
        }
    }

    private fun tabOnBg(): Int = if (dark) HyperDesign.alpha(skin!!.accent, 0.20f) else HyperDesign.alpha(skin!!.accent, 0.12f)

    // ── 搜索：每页的查询落地 ──────────────────────────────────────────────

    /**
     * 进入/退出搜索时统一展开或还原抽屉，并把不相关的开关行收起来。
     *
     * <p>为什么必须展开：开关都放在默认折叠的抽屉里，用户搜“步行”却看到
     * “高德 · 首页推荐内容”的折叠头，等于什么都没发生。
     * 退出搜索时按 {@link #expandSnapshot} 还原，不让一次搜索永久改变用户的展开偏好。
     *
     * @param searching true = 展开全部 + 只留命中；false = 还原
     */
    private fun applySearch(searching: Boolean) {
        for (i in 0 until secs.size) {
            val s = secs[i]
            if (searching) {
                if (!expandSnapshot.containsKey(s)) expandSnapshot[s] = s.expanded
                if (!s.expanded) expand(s)
            } else {
                val was = expandSnapshot[s]
                if (was != null && was != s.expanded) {
                    if (was) expand(s)
                    else collapse(s)
                }
            }
            if (!searching) expandSnapshot.remove(s)
        }
    }

    private fun expand(s: Sec) {
        s.expanded = true
        val parent = s.group.parent as? ViewGroup ?: s.group
        UiKit.setExpanded(parent, s.card, true, false)
        s.chev.animate().cancel()
        s.chev.rotation = 90f
        s.head.isSelected = true
    }

    private fun collapse(s: Sec) {
        s.expanded = false
        val parent = s.group.parent as? ViewGroup ?: s.group
        UiKit.setExpanded(parent, s.card, false, false)
        s.chev.animate().cancel()
        s.chev.rotation = 0f
        s.head.isSelected = false
    }

    /**
     * 一页的查询实现：把该页所有抽屉里的开关行按命中收起/显示。
     *
     * <p>行的可见性靠“标题 + 备注 + 配置键”三段匹配（{@link SwitchFinder.Entry#haystack}），
     * 所以「步行」「walk」「tool_walk」敲法都命中同一个开关。
     */
    private fun applyQueryOnPage(page: Int, query: String?): Boolean {
        var any = false
        for (i in 0 until secs.size) {
            val s = secs[i]
            val shown = filterRows(s.card, query ?: "")
            // 抽屉一个命中都没有时整组收起，避免留一堆空壳标题。
            if (shown == 0) {
                s.group.visibility = View.GONE
                s.label.visibility = View.GONE
            } else {
                s.group.visibility = View.VISIBLE
                // 搜索态：分组标题走卡片外的纯文字 section header，卡内不再重复一条头行。
                s.head.visibility = View.GONE
                s.label.visibility = View.VISIBLE
                any = true
            }
        }
        return any
    }

    /**
     * @return 该卡片里被显示出来的开关行数
     *
     * <p>分割线必须跟着行一起藏。旧实现只藏行、不藏线：一个 20 行的工具抽屉搜出 2 行，
     * 中间就留下十几条 1 px 的 divider 叠成一条 40+ px 的灰色色带 —— 这正是用户
     * 反馈的「行与行之间有诡异的阴影/色带」。
     */
    private fun filterRows(host: ViewGroup, query: String): Int {
        val n = host.childCount
        val searching = query.length > 0
        val vis = BooleanArray(n)
        var shown = 0

        // 1) 开关行按 haystack 命中显隐；说明行 / 按钮没有 haystack，搜索态一并收起。
        for (i in 0 until n) {
            val child = host.getChildAt(i)
            val tag: Any? = if (child is ViewGroup) child.getTag(TAG_HAYSTACK) else null
            if (tag is String) {
                val hit = !searching || tag.lowercase(java.util.Locale.ROOT).contains(query)
                child.visibility = if (hit) View.VISIBLE else View.GONE
                vis[i] = hit
                if (hit) shown++
            } else {
                child.visibility = if (searching) View.GONE else View.VISIBLE
                vis[i] = !searching
            }
        }

        // 2) 1 px 分割线只在「前后两行都可见」时出现。
        if (searching) {
            for (i in 1 until n - 1) {
                val child = host.getChildAt(i)
                if (child is ViewGroup) continue
                if (child is TextView) continue
                if (vis[i - 1] && vis[i + 1]) child.visibility = View.VISIBLE
            }
        }
        return shown
    }

    /**
     * 百度那一页的信息卡：模块状态 + 最近一次规则执行 + 一键恢复
     *
     * ⚠ 死代码（§4 P1）：零调用，保留不删。
     */
    private fun addBmapInfoCard(root: LinearLayout) {
        val card = newCard()
        val clp = cardLp()
        root.addView(card, clp)

        val head = text("百度地图 · 界面精简", 15f, Typeface.BOLD, cTxP())
        head.setPadding(0, dp(2), 0, dp(8))
        card.addView(head)

        // 「最近一次规则执行 / 累计回报」那一大片诊断文字已按 LO 要求移除（2026-10-14）：
        // 用户要的是开关，不是 hook 计数。诊断仍可通过 logcat 看（TAG=BMapClean）。
        val reset = text("全部恢复显示（清空百度侧配置）", 13f, Typeface.BOLD, cDotBad())
        reset.setPadding(0, dp(14), 0, dp(4))
        reset.background = ripple(capsule(0x12FF6B70), HEAD_R.toFloat())
        reset.gravity = Gravity.CENTER
        val rlp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        rlp.topMargin = dp(12)
        reset.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                var ok = false
                try {
                    ok = org.navkit.bgeo.App.resetAll()
                } catch (ignored: Throwable) {
                }
                Toast.makeText(this@MainActivity,
                        if (ok) "已恢复默认，重开百度地图生效" else "LSPosed 服务未连接",
                        Toast.LENGTH_SHORT).show()
                if (ok) syncSwitches()
            }
        })
        card.addView(reset, rlp)
    }

    /** 百度组的开关行（配置 group 与高德不同，写 nk_bgeo_prefs） */
    private fun addBmapSwitch(card: LinearLayout, title: String, key: String, note: String?, invert: Boolean = false) {
        val row = newSwitchRow(card, key, title, note)
        // 短备注折进行内当副标题（miuix 的 title + summary 两行结构）；长段落仍在行下单独排，
        // 否则一条六行说明会把整行撑成一大块，开关孤零零挂在右侧中间。
        val inline = rowNote(note)
        val label = skin!!.rowText(title, inline)
        val labelLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        labelLp.rightMargin = dp(Skin.S2.toFloat())
        row.addView(label, labelLp)

        val sw = makeSwitch()
        sw.setLabel(title)
        if (invert) bmapInvertKeys.add(key) else bmapInvertKeys.remove(key)
        val def = org.navkit.bgeo.Spec.defaultVisible(key)
        val stored = try {
            org.navkit.bgeo.App.read(key, def)
        } catch (t: Throwable) {
            def
        }
        sw.setChecked(if (invert) !stored else stored, false)
        bmapSwitches[key] = sw
        index(finder, key, title, note, PAGE_BAIDU)
        row.addView(sw, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        sw.setOnCheckedChange(object : GlassSwitch.OnCheckedChange {
            override fun onCheckedChanged(view: GlassSwitch, next: Boolean) {
                val toWrite = if (invert) !next else next
                var ok = false
                try {
                    ok = org.navkit.bgeo.App.write(key, toWrite)
                    if (ok) {
                        if (toWrite && org.navkit.bgeo.Spec.isCommuteChild(key)) {
                            bmapSwitches[org.navkit.bgeo.Spec.K_HC]?.setChecked(true, true)
                        }
                        if (org.navkit.bgeo.Spec.isMineChild(key)) {
                            bmapSwitches[org.navkit.bgeo.Spec.K_MINE_APPLY]?.setChecked(true, true)
                        }
                    }
                } catch (ignored: Throwable) {
                }
                if (!ok) {
                    view.setChecked(!next, true)
                    Toast.makeText(this@MainActivity, "LSPosed 服务未连接，请稍后重试",
                            Toast.LENGTH_SHORT).show()
                }
            }
        })
        row.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                sw.performClick()
            }
        })
        if (!note.isNullOrEmpty() && rowNote(note) == null) addNoteRow(card, note)
    }

    /**
     * 腾讯那一页的信息卡：模块状态 + 最近一次回报 + 学到的工具目录条数
     *
     * ⚠ 死代码（§4 P1）：零调用，保留不删。
     */
    private fun addTmapInfoCard(root: LinearLayout) {
        val card = newCard()
        val clp = cardLp()
        root.addView(card, clp)

        val head = text("腾讯地图 · 界面精简", 15f, Typeface.BOLD, cTxP())
        head.setPadding(0, dp(2), 0, dp(8))
        card.addView(head)

        // 「界面规则执行 / 累计回报 / 已学到 N 个首页工具」那一大片诊断文字已按 LO 要求移除
        // （2026-10-14）：用户要的是开关，不是 hook 计数。诊断仍可通过 logcat 看（TAG=TMapClean）。
    }

    /** 腾讯组的开关行（第三个配置 group：nk_tgeo_prefs） */
    private fun addTmapSwitch(card: LinearLayout, title: String, key: String, note: String?, invert: Boolean = false) {
        val row = newSwitchRow(card, key, title, note)
        // 与百度页同一套：短备注进行内当副标题，长段落留在行下。
        val label = skin!!.rowText(title, rowNote(note))
        val labelLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        labelLp.rightMargin = dp(Skin.S2.toFloat())
        row.addView(label, labelLp)

        val sw = makeSwitch()
        sw.setLabel(title)
        if (invert) tmapInvertKeys.add(key) else tmapInvertKeys.remove(key)
        val def = org.navkit.tgeo.Spec.defaultChecked(
                key, org.navkit.tgeo.Spec.APP_READ)
        val stored = try {
            org.navkit.tgeo.App.read(key, def)
        } catch (t: Throwable) {
            def
        }
        sw.setChecked(if (invert) !stored else stored, false)
        tmapSwitches[key] = sw
        row.addView(sw, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        sw.setOnCheckedChange(object : GlassSwitch.OnCheckedChange {
            override fun onCheckedChanged(view: GlassSwitch, next: Boolean) {
                val toWrite = if (invert) !next else next
                var ok = false
                try {
                    ok = org.navkit.tgeo.App.write(key, toWrite)
                } catch (ignored: Throwable) {
                }
                if (!ok) {
                    view.setChecked(!next, true)
                    Toast.makeText(this@MainActivity, "LSPosed 服务未连接，请稍后重试",
                            Toast.LENGTH_SHORT).show()
                }
            }
        })
        row.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                sw.performClick()
            }
        })
        if (!note.isNullOrEmpty() && rowNote(note) == null) addNoteRow(card, note)
    }

    private fun addVersionFooter(root: LinearLayout, tip: String) {
        val t = skin!!.text(tip, Skin.T_CAPTION, Skin.REGULAR, skin!!.text3)
        t.setPadding(dp(HyperDesign.ROW_PAD.toFloat()), dp(Skin.S4.toFloat()),
                dp(HyperDesign.ROW_PAD.toFloat()), dp(2))
        root.addView(t, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    /**
     * 底部悬浮玻璃操作栏：作为 root 的覆盖层浮在 pager 之上，不占布局流
     *
     * ⚠ 死代码（§4 P1）：零调用。它是 showConfigManager() / showContact() 唯一的入口，
     * 所以整条「配置管理 → 导入导出 → 配置文件」弹窗链和「联系作者」也一并不可达。
     * 保留不删，仅标注。
     */
    private fun buildBottomBar() {
        bottomBar = LinearLayout(this)
        bottomBar!!.orientation = LinearLayout.HORIZONTAL
        bottomBar!!.gravity = Gravity.CENTER
        bottomBar!!.setPadding(dp(7), dp(7), dp(7), dp(7))
        bottomBar!!.background = glass(26f)
        bottomBar!!.elevation = 0f
        UiKit.clipRounded(bottomBar!!, dp(26f).toFloat())

        bottomBar!!.addView(barChip("SDK 清单", Runnable { showLearnedSdks() }))
        bottomBar!!.addView(spacer(dp(6)))
        bottomBar!!.addView(barChip("配置", Runnable { showConfigManager() }))
        bottomBar!!.addView(spacer(dp(6)))
        bottomBar!!.addView(barChip("联系作者", Runnable { showContact() }))

        // Root is a FrameLayout wrapper only for the bar overlay; the page column is the
        // first child. Using a dedicated overlay host keeps the bar out of the vertical
        // flow so the pager genuinely fills the remaining space.
        barLp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        barLp!!.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        barLp!!.setMargins(dp(14), 0, dp(14), dp(14))
    }

    private fun spacer(w: Int): View {
        val v = View(this)
        val lp = LinearLayout.LayoutParams(w, 1)
        v.layoutParams = lp
        return v
    }

    private fun barChip(label: String, action: Runnable): TextView {
        val c = text(label, 13f, Typeface.BOLD, cAccent())
        c.gravity = Gravity.CENTER
        c.setPadding(dp(16), dp(10), dp(16), dp(10))
        c.background = UiKit.ripple(cRipple(),
                UiKit.plate(if (dark) HyperDesign.alpha(skin!!.accent, 0.20f) else 0x330A6CF5, dp(20f).toFloat()), dp(20f).toFloat())
        c.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                action.run()
            }
        })
        UiKit.pressable(c, 0.93f)
        return c
    }

    // ---------------------------------------------------------------- 状态区

    /** Render a cached public-service snapshot; framework IPC stays off the UI thread. */
    private fun renderStatus() {
        if (statusView == null) return
        val state = org.navkit.core.App.frameworkStatus()
        val connected = state.connected

        var targets = arrayOf(MainHook.PKG_AMAP, MainHook.PKG_BMAP, MainHook.PKG_TMAP)
        var labels = arrayOf("高德", "百度", "腾讯")
        if (embedded()) {
            targets = arrayOf(embeddedHost!!)
            labels = arrayOf(if (embeddedAmap()) "高德" else "百度")
        }
        var scoped = 0
        val picked = StringBuilder()
        if (state.scopeKnown) {
            for (i in targets.indices) {
                if (state.scope.contains(targets[i])) {
                    scoped++
                    if (picked.length > 0) picked.append(" / ")
                    picked.append(labels[i])
                }
            }
        }
        val scopeOk = scoped > 0

        var l1 = if (connected)
            (if (state.loaded) "已连接 · " + state.frameworkLabel() else "已连接 · 正在读取框架信息…")
        else
            "正在连接框架服务 · 请确认已启用模块"
        if (connected && state.apiVersion > 0 && state.apiVersion < 102) {
            l1 += "（需要 API 102+）"
        }
        val l2: String
        if (!connected) l2 = "连接后读取地图作用域"
        else if (!state.loaded) l2 = "正在读取地图作用域…"
        else if (!state.scopeKnown) l2 = "作用域读取失败 · 请在框架管理器确认，稍后重试"
        else if (scopeOk) l2 = "作用域已勾选 · " + picked + "（" + scoped + "/" + targets.size + "）"
        else l2 = "作用域未包含地图 · 请在框架管理器勾选地图应用"

        val scopeColor = if (!state.scopeKnown) cTxS() else (if (scopeOk) cDotOk() else cDotBad())

        // The hero shows a one-line verdict plus a coloured status pill; the full
        // scope / compatibility dump now lives behind a tap so it cannot wrap and
        // stretch the header the way the old five-row block did.
        val pillColor = if (connected && scopeOk) cDotOk() else (if (connected) cDotBad() else cTxS())
        scopeMetric = if (state.scopeKnown) (scoped.toString() + "/" + targets.size) else "未知"
        scopeMetricColor = if (!state.scopeKnown) cTxS() else (if (scopeOk) cDotOk() else cDotBad())

        // 心跳每几秒跑一次；文案与配色没变就不要再 setText / 重新分配 drawable。
        val sig = connected.toString() + "|" + state.loaded + "|" + state.scopeKnown + "|" + scoped +
                "|" + targets.size + "|" + state.frameworkLabel() + "|" + l1 + "|" + l2
        if (sig != lastStatusSig) {
            lastStatusSig = sig
            if (statusPillText != null) {
                statusPillText!!.text = if (connected) (if (scopeOk) "已就绪" else "待配置") else "连接中"
                statusPillText!!.setTextColor(pillColor)
            }
            if (navPill != null && navPill!!.childCount > 0) {
                navPill!!.getChildAt(0).background = pillDot(pillColor)
            }
            statusView!!.text = l1 + "　·　" + l2
        }
        refreshMetrics()
        refreshDiagRows()
    }

    private var lastStatusSig: String? = null
    private var pillDotColor = 0
    private var pillDotCache: GradientDrawable? = null

    /** 缓存 7dp 状态圆点：renderStatus 跑在心跳上，不该每拍都分配一个 drawable。 */
    private fun pillDot(color: Int): GradientDrawable {
        if (pillDotCache == null || pillDotColor != color) {
            pillDotColor = color
            pillDotCache = dotDrawable(color, 7)
        }
        return pillDotCache!!
    }

    /** 圆形色点 drawable（用于刷新状态药丸里的圆点） */
    private fun dotDrawable(color: Int, sizeDp: Int): GradientDrawable {
        val s = dp(sizeDp)
        val g = GradientDrawable()
        g.setShape(GradientDrawable.OVAL)
        g.setColor(color)
        g.setSize(s, s)
        return g
    }

    /** 状态详情弹层：把 hero 折叠掉的适配 / 作用域信息集中展示 */
    private fun showStatusDetail() {
        val state = org.navkit.core.App.frameworkStatus()
        val sb = StringBuilder()
        sb.append("框架：").append(if (state.connected)
            (if (state.loaded) state.frameworkLabel() else "已连接（读取中）") else "未连接")
        if (state.apiVersion > 0) sb.append("　API ").append(state.apiVersion)
        sb.append("\n")
        sb.append("作用域：").append(if (state.scopeKnown) joinScope(state) else "读取失败")
        sb.append("\n")
        sb.append("本机版本：v").append(Version.LABEL)
        val latest = UpdateChecker.latest(this)
        if (!latest.isNullOrEmpty()) sb.append("　最新：v").append(latest)
        sb.append("\n")
        var sdk = 0
        try {
            sdk = SdkAutoBlock.learnedListForApp().size
        } catch (ignored: Throwable) {
        }
        sb.append("已捕获广告 SDK：").append(sdk).append(" 个")
        val ready = if (adLine == null) "" else adLine!!.text.toString()
        if (ready.length > 0) sb.append("\n").append(ready)

        glassDialog("运行状态", sb.toString(),
                "查看 SDK 清单", Runnable { showLearnedSdks() },
                null, null,
                "关闭", null)
    }

    private fun joinScope(state: FrameworkStatus.Snapshot): String {
        val targets = arrayOf(MainHook.PKG_AMAP, MainHook.PKG_BMAP, MainHook.PKG_TMAP)
        val labels = arrayOf("高德", "百度", "腾讯")
        val sb = StringBuilder()
        for (i in targets.indices) {
            if (!state.scope.contains(targets[i])) continue
            if (sb.length > 0) sb.append(" / ")
            sb.append(labels[i])
        }
        return if (sb.length == 0) "未包含地图" else sb.toString()
    }

    private val statusHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 绑定前快轮询（等 LSPosed 服务），绑定后降频，避免每 800ms 白跑一遍 UI 刷新。 */
    // POLL_FAST / POLL_SLOW 见文件末尾的 companion object

    private val statusRefresher: Runnable = object : Runnable {
        override fun run() {
            org.navkit.core.App.refreshFrameworkStatus()
            renderStatus()
            // 服务是异步绑定的：绑定前 readState() 只能回退默认 true，
            // 若此时就把开关画成"开"，用户重开设置页会以为配置全丢了。
            // 所以绑定成功后立刻按真实存储重刷一遍开关；DefaultConfig.applyOnce() 完成后也要再同步一次。
            val bound = App.svc() != null
            val defaultsRev = org.navkit.core.App.defaultsRevision()
            if (bound && (!synced || defaultsRev != lastDefaultsRev)) {
                synced = true
                lastDefaultsRev = defaultsRev
                syncSwitches()
            } else if (!bound && synced) {
                synced = false // 服务掉了：下次绑定要重新对齐一遍开关
            }
            statusHandler.postDelayed(this, if (synced) POLL_SLOW else POLL_FAST)
        }
    }

    private val switches: MutableMap<String, GlassSwitch> = LinkedHashMap()
    private val intSyncers: MutableList<() -> Unit> = ArrayList()

    @Volatile
    private var synced = false
    @Volatile
    private var lastDefaultsRev = -1L

    private fun syncSwitches() {
        try {
            val s = App.svc()
            if (s == null) return
            val p = s.getRemotePreferences(Config.PREF_GROUP)
            // 一次 getAll() 拿整张表：readVisible(prefs,key) 每个键都会复制一份 TreeMap。
            val values = p.all
            for (e in switches.entries) {
                val key = e.key
                val stored = if (amapStrictKeys.contains(key)) {
                    (values[key] as? Boolean) ?: false
                } else {
                    Config.readVisible(values, key)
                }
                e.value.setChecked(if (amapInvertKeys.contains(key)) !stored else stored, false)
            }
            for (sync in intSyncers) {
                try { sync() } catch (_: Throwable) {}
            }
            // 百度那一页用的是另一个 group（nk_bgeo_prefs）—— 单独再刷一遍
            try {
                val bp = s.getRemotePreferences(org.navkit.bgeo.Cfg.GROUP)
                for (e in bmapSwitches.entries) {
                    val key = e.key
                    val stored = bp.getBoolean(key, org.navkit.bgeo.Spec.defaultVisible(key))
                    e.value.setChecked(if (bmapInvertKeys.contains(key)) !stored else stored, false)
                }
            } catch (ignored: Throwable) {
            }
            // 腾讯那一页同理（nk_tgeo_prefs）
            try {
                for (e in tmapSwitches.entries) {
                    val key = e.key
                    val stored = org.navkit.tgeo.App.read(key,
                            org.navkit.tgeo.Spec.defaultChecked(
                                    key, org.navkit.tgeo.Spec.APP_READ))
                    e.value.setChecked(if (tmapInvertKeys.contains(key)) !stored else stored, false)
                }
            } catch (ignored: Throwable) {
            }
            refreshLiveActivityUi()
            refreshSdkRow()
        } catch (ignored: Throwable) {
        }
    }

    // ---------------------------------------------------------------- 对话框

    // ------------------------------------------------------------ 玻璃对话框

    /** 框架 AlertDialog 套玻璃皮：透明窗口 + 自绘玻璃圆角容器，标题/正文/三键齐全 */
    private fun glassDialog(title: String, message: String?,
                            posText: String?, posAction: Runnable?,
                            neuText: String?, neuAction: Runnable?,
                            negText: String?, negAction: Runnable?): AlertDialog {
        val dialog = MotionDialog(this)
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.background = skin!!.solid(skin!!.surface, HyperDesign.R_DIALOG)
        box.setPadding(dp(24), dp(24), dp(24), dp(16))
        box.addView(skin!!.text(title, HyperDesign.T_SUBTITLE, Skin.MEDIUM, skin!!.text))
        if (!message.isNullOrEmpty()) {
            val scroll = BoundedScrollView(this)
            scroll.addView(skin!!.body(message))
            box.addView(scroll, withTop(skin!!, 12))
        }
        val actions = listOfNotNull(negText?.let { Pair(it, negAction) }, neuText?.let { Pair(it, neuAction) },
                posText?.let { Pair(it, posAction) })
        val buttons = LinearLayout(this)
        val vertical = actions.size > 2 || resources.configuration.fontScale > 1.2f
        buttons.orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        buttons.gravity = Gravity.END
        for ((label, action) in actions) {
            val button = skin!!.textButton(label)
            button.minimumHeight = dp(48)
            button.setOnClickListener { dialog.dismissAfter(action) }
            val lp = LinearLayout.LayoutParams(if (vertical) ViewGroup.LayoutParams.MATCH_PARENT else 0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, if (vertical) 0f else 1f)
            buttons.addView(button, lp)
        }
        box.addView(buttons, withTop(skin!!, 16))
        dialog.setMotionView(box)
        dialog.show()
        return dialog
    }

    private fun tintBg(color: Int): GradientDrawable {
        val g = GradientDrawable()
        g.setColor(color)
        g.cornerRadius = dp(HEAD_R.toFloat()).toFloat()
        return g
    }

    // ------------------------------------------------------------ 配置管理

    /**
     * ⚠ 死代码（§4 P1）：只从零调用的 buildBottomBar() 可达，模块版用户永远打不开。
     * 保留不删，仅标注。CFG_SNAPSHOT / CFG_FILE 见文件末尾 companion object。
     */
    private fun showConfigManager() {
        val hasSnap = readSnapshot() != null
        glassDialog("配置管理",
                "保存配置：把高德、百度及桌面图标设置存到本地\n" +
                "恢复配置：回到上次保存的快照\n" +
                "导出 / 导入：通过分享或粘贴迁移到其它设备" + (if (hasSnap) "\n\n已有本地快照" else "\n\n尚未保存过快照"),
                "保存配置", Runnable { saveSnapshot() },
                "恢复配置", if (hasSnap) Runnable {
                    glassDialog("恢复配置？", "将覆盖当前全部开关，回到上次保存的快照。",
                            "恢复", Runnable { restoreSnapshot() }, null, null, "取消", null)
                } else null,
                "更多", Runnable { showConfigMore() })
    }

    /** ⚠ 死代码（§4 P1）：只在死掉的 showConfigManager() 链里被调。保留不删，仅标注。 */
    private fun showConfigMore() {
        glassDialog("导入 / 导出",
                "导出：生成配置文本并分享（可发给自己 / 存文件）\n" +
                "导入：粘贴配置文本恢复\n" +
                "文件：直接读写 .json 文件（推荐，跨设备迁移用这个）",
                "导出", Runnable { exportConfig() },
                "导入", Runnable { importConfig() },
                "文件…", Runnable { showConfigFile() })
    }

    /** 「文件…」二级菜单：真正的 .json 文件读写（系统文件选择器）。 */
    /** ⚠ 死代码（§4 P1）：只在 showConfigMore() → showConfigManager() 链里被调。保留不删，仅标注。 */
    private fun showConfigFile() {
        glassDialog("配置文件（.json）",
                "导出到文件：把" + settingsTargetLabel() + "的开关写成一个 .json，存到手机任意位置\n" +
                "从文件导入：选一个 .json，先预览将覆盖多少项，确认后才写入",
                "导出到文件", Runnable {
                    ConfigBackup.bind(configStore(), configSchema(), packageName)
                    ConfigBackup.startExport(this@MainActivity, ConfigBackup.REQ_EXPORT)
                    val err = ConfigBackup.takeError()
                    if (err != null) Toast.makeText(this@MainActivity, err, Toast.LENGTH_SHORT).show()
                },
                "从文件导入", Runnable {
                    ConfigBackup.bind(configStore(), configSchema(), packageName)
                    ConfigBackup.startImport(this@MainActivity, ConfigBackup.REQ_IMPORT)
                    val err = ConfigBackup.takeError()
                    if (err != null) Toast.makeText(this@MainActivity, err, Toast.LENGTH_SHORT).show()
                },
                "恢复默认", Runnable {
                    glassDialog("恢复默认？", "恢复" + settingsTargetLabel() + "的默认开关，强停地图 App 后生效。",
                            "恢复默认", Runnable { resetConfig() }, null, null, "取消", null)
                })
    }

    protected override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == ConfigBackup.REQ_EXPORT) {
            val message = ConfigBackup.handleExportResult(this, requestCode, resultCode, data)
            toast(message)
            setBackupStatus(message, !message.startsWith("已导出"))
        } else if (requestCode == ConfigBackup.REQ_IMPORT) {
            val message = ConfigBackup.handleImportResult(this, requestCode, resultCode, data)
            if (ConfigBackup.hasPendingImport()) {
                val detail = ConfigBackup.pendingSummary()
                glassDialog("确认导入？",
                        message + (if (detail.length == 0) "" else "\n\n" + detail) +
                                "\n\n确认后会覆盖同名配置，地图 App 需强停重开才生效。",
                        "导入", Runnable {
                            val result = ConfigBackup.confirmImport()
                            toast(result)
                            setBackupStatus(result, !result.startsWith("已导入"))
                            syncAllSwitches()
                        }, null, null, "取消", null)
            } else {
                toast(message)
                setBackupStatus(message, !message.startsWith("已取消"))
            }
        }
    }

    /** 空文案不弹（ConfigBackup 在用户取消时返回空串）。 */
    private fun toast(s: String?) {
        if (s == null || s.length == 0) return
        Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    }

    /** 导入后把界面上的开关状态拉回与配置一致。 */
    private fun syncAllSwitches() {
        try {
            syncSwitches()
        } catch (ignored: Throwable) {
        }
    }

    private fun configSchema(): MutableMap<String, MutableSet<String>> {
        val schema: MutableMap<String, MutableSet<String>> = LinkedHashMap()
        val amap: MutableSet<String> = LinkedHashSet(switches.keys)
        amap.add(ConfigBackup.LEARNED)
        amap.add(ToolOrderCodec.KEY)
        amap.add(Config.K_AMAP_FPS_TARGET)
        amap.add(Config.K_NAVI_INFO_PERCENT)
        amap.add(Config.K_CRUISE_KMH)
        amap.add(Config.K_CRUISE_SEC)
        // Keep old card keys importable after removing their individual UI rows.
        amap.addAll(FeedCardConfig.LEGACY_KEYS)
        amap.add(LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED)
        amap.add(LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM)
        amap.add(LiveActivityConfig.KEY_ISLAND_STYLE)
        if (!embedded() || embeddedAmap()) schema[ConfigBackup.AMAP] = amap
        if (!embedded() || !embeddedAmap()) {
            val bmap: MutableSet<String> = LinkedHashSet(bmapSwitches.keys)
            bmap.add(LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED)
            bmap.add(LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM)
            bmap.add(LiveActivityConfig.KEY_ISLAND_STYLE)
            schema[ConfigBackup.BAIDU] = bmap
        }
        if (!embedded()) {
            val tmap: MutableSet<String> = LinkedHashSet(tmapSwitches.keys)
            tmap.add(LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED)
            tmap.add(LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM)
            tmap.add(LiveActivityConfig.KEY_ISLAND_STYLE)
            schema[ConfigBackup.TMAP] = tmap
        }
        if (!embedded()) schema[ConfigBackup.UI] = LinkedHashSet(java.util.Arrays.asList(App.K_HIDE_ICON))
        return schema
    }

    private fun configStore(): ConfigBackup.Store {
        val service = App.svc()
        if (service == null) throw IllegalStateException("框架服务未连接，请稍后重试")
        return object : ConfigBackup.Store {
            private fun prefs(group: String): android.content.SharedPreferences {
                return if (ConfigBackup.UI == group) uiPrefs() else service.getRemotePreferences(group)
            }

            override fun read(group: String): Map<String, *> {
                return prefs(group).all
            }

            override fun write(group: String, values: Map<String, Any?>): Boolean {
                val editor = prefs(group).edit()
                for (entry in values.entries) {
                    val value = entry.value
                    if (value == null) editor.remove(entry.key)
                    else if (value is Boolean) editor.putBoolean(entry.key, value)
                    else if (value is Int) editor.putInt(entry.key, value)
                    else if (value is String && entry.key == ToolOrderCodec.KEY) editor.putString(entry.key, value)
                    else if (value is Set<*>) editor.putStringSet(entry.key, LinkedHashSet<String>(value as Set<String>))
                    else throw IllegalArgumentException("配置类型错误")
                }
                return editor.commit()
            }
        }
    }

    private fun collectConfig(): JSONObject {
        return ConfigBackup.encode(configStore(), configSchema(), packageName)
    }

    private fun saveSnapshot() {
        try {
            val json = collectConfig().toString()
            if (!uiPrefs().edit()
                    .putString(CFG_SNAPSHOT, json).commit()) throw IllegalStateException("本地快照写入失败")
            Toast.makeText(this, "配置已保存", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "保存失败：" + t.message, Toast.LENGTH_LONG).show()
        }
    }

    private fun readSnapshot(): JSONObject? {
        try {
            val j = uiPrefs()
                    .getString(CFG_SNAPSHOT, null)
            if (j != null) {
                val o = JSONObject(j)
                ConfigBackup.decode(o, configSchema())
                return o
            }
        } catch (ignored: Throwable) {
        }
        return null
    }

    private fun applyConfig(backup: JSONObject) {
        try {
            val groups = ConfigBackup.decode(backup, configSchema())
            applyParsedGroups(groups)
        } catch (error: Exception) {
            setBackupStatus(error.message, true)
            Toast.makeText(this, error.message, Toast.LENGTH_LONG).show()
        }
    }

    private fun applyParsedGroups(groups: Map<String, Map<String, Any?>>) {
        val count = ConfigBackup.apply(configStore(), groups)
        if (!embedded() && groups.containsKey(ConfigBackup.UI) && !App.setHideIcon(this, App.hideIcon(this)))
            throw IllegalStateException("开关已恢复，桌面图标更新失败，请重新切换图标开关")
        val names = ArrayList<String>()
        if (groups.containsKey(ConfigBackup.AMAP)) names.add("高德")
        if (groups.containsKey(ConfigBackup.BAIDU)) names.add("百度")
        if (groups.containsKey(ConfigBackup.TMAP)) names.add("腾讯")
        val scope = if (embedded()) settingsTargetLabel() else if (names.isEmpty()) "配置" else names.joinToString("、")
        val msg = "已导入" + scope + " 共 " + count + " 项，强停重开地图后生效"
        setBackupStatus(msg, false)
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        recreate()
    }

    private fun exportBackupToDownloads() {
        try {
            val path = ConfigBackup.exportToDownloads(this, configStore(), configSchema(), packageName, "all")
            val msg = "已导出：" + path
            setBackupStatus(msg, false)
            toast(msg)
        } catch (t: Throwable) {
            val msg = "导出失败：" + (t.message ?: t.javaClass.simpleName)
            setBackupStatus(msg, true)
            toast(msg)
        }
    }

    private fun importBackupFromDownloads() {
        val list = ConfigBackup.listDownloadBackups(this)
        if (list.isEmpty()) {
            toast("未在 Download/Mapadkiller 找到备份，尝试系统文件选择器")
            ConfigBackup.bind(configStore(), configSchema(), packageName)
            ConfigBackup.startImport(this, ConfigBackup.REQ_IMPORT)
            ConfigBackup.takeError()?.let {
                setBackupStatus(it, true)
                importConfig()
            }
            return
        }
        val names = list.map { it.second }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择 Download 备份文件")
            .setItems(names) { _, which ->
                try {
                    val schema = configSchema()
                    val text = ConfigBackup.readTextFromUri(this, list[which].first)
                    val groups = ConfigBackup.parseImportText(text, schema)
                    val parts = ArrayList<String>()
                    var total = 0
                    for (g in groups.entries) {
                        val label = when (g.key) {
                            ConfigBackup.AMAP -> "高德"
                            ConfigBackup.BAIDU -> "百度"
                            ConfigBackup.TMAP -> "腾讯"
                            ConfigBackup.UI -> "界面"
                            else -> g.key
                        }
                        parts.add("$label ${g.value.size} 项")
                        total += g.value.size
                    }
                    glassDialog("确认导入？",
                        "文件：${names[which]}\n可导入 ${total} 项（${parts.joinToString(" · ")}）\n\n确认后会覆盖同名配置，地图 App 需强停重开生效。",
                        "导入", Runnable {
                            try {
                                applyParsedGroups(groups)
                            } catch (e: Throwable) {
                                val err = "导入失败：" + (e.message ?: e.javaClass.simpleName)
                                setBackupStatus(err, true)
                                toast(err)
                            }
                        }, null, null, "取消", null)
                } catch (t: Throwable) {
                    val err = "读取失败：" + (t.message ?: t.javaClass.simpleName)
                    setBackupStatus(err, true)
                    toast(err)
                }
            }
            .setNegativeButton("改用系统文件器") { _, _ ->
                ConfigBackup.bind(configStore(), configSchema(), packageName)
                ConfigBackup.startImport(this, ConfigBackup.REQ_IMPORT)
                ConfigBackup.takeError()?.let {
                    setBackupStatus(it, true)
                    importConfig()
                }
            }
            .show()
    }

    private fun resetConfig() {
        try {
            val groups: MutableMap<String, MutableMap<String, Any?>> = LinkedHashMap()
            for (entry in configSchema().entries) {
                if (ConfigBackup.UI == entry.key) continue
                val values: MutableMap<String, Any?> = LinkedHashMap()
                for (key in entry.value) values[key] = null
                groups[entry.key] = values
            }
            ConfigBackup.apply(configStore(), groups)
            Toast.makeText(this, settingsTargetLabel() + "已恢复默认，重开地图后生效", Toast.LENGTH_LONG).show()
            recreate()
        } catch (error: Exception) {
            Toast.makeText(this, error.message, Toast.LENGTH_LONG).show()
        }
    }

    private fun restoreSnapshot() {
        val backup = readSnapshot()
        if (backup == null) {
            Toast.makeText(this, "没有可用快照", Toast.LENGTH_SHORT).show()
            return
        }
        applyConfig(backup)
    }

    private fun copyConfigToClipboard() {
        try {
            val count = ConfigBackup.copyToClipboard(this, configStore(), configSchema(), packageName)
            val msg = "已复制配置到剪贴板（共 " + count + " 项）"
            setBackupStatus(msg, false)
            toast(msg)
        } catch (t: Throwable) {
            val msg = "复制失败：" + (t.message ?: t.javaClass.simpleName)
            setBackupStatus(msg, true)
            toast(msg)
        }
    }

    private fun exportConfig() {
        try {
            val count = ConfigBackup.copyToClipboard(this, configStore(), configSchema(), packageName)
            val json = collectConfig().toString(2)
            val send = Intent(Intent.ACTION_SEND)
            send.type = "text/plain"
            send.putExtra(Intent.EXTRA_SUBJECT, CFG_FILE)
            send.putExtra(Intent.EXTRA_TEXT, json)
            send.putExtra(Intent.EXTRA_TITLE, CFG_FILE)
            toast("已复制 " + count + " 项到剪贴板，正在打开分享")
            startActivity(Intent.createChooser(send, "分享配置文本"))
        } catch (t: Throwable) {
            val msg = "分享失败：" + (t.message ?: t.javaClass.simpleName)
            setBackupStatus(msg, true)
            toast(msg)
        }
    }

    private fun importConfig() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
        val input = EditText(this)
        input.setHint("粘贴导出的 JSON 配置")
        input.setTextSize(13f)
        input.setTextColor(cTxP())
        input.setHintTextColor(cTxS())
        input.background = tintBg(if (dark) 0x33000000 else 0x14000000)
        input.setPadding(dp(12), dp(10), dp(12), dp(10))
        if (cm != null) {
            val cd = cm.primaryClip
            if (cd != null && cd.itemCount > 0) {
                val t = cd.getItemAt(0).text
                if (!t.isNullOrEmpty()) input.setText(t)
            }
        }
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.background = skin!!.glassFor(box, GLASS_R.toFloat())
        val pad = dp(20)
        box.setPadding(pad, dp(18), pad, dp(10))
        box.addView(text("导入配置", 18f, Typeface.BOLD, cTxP()))
        // 内置默认配置的入口与导入同源（都是「把一份 JSON 应用过来」），放在这里而不是
        // 再挤一个按钮进「更多」—— 那个对话框的三键布局是固定的。
        box.addView(restoreDefaultsRow())
        val ilp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(130))
        ilp.topMargin = dp(12)
        box.addView(input, ilp)
        val tip = text("粘贴后点导入；键名不匹配的项会被忽略", 12f, Typeface.NORMAL, cTxS())
        val tlp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        tlp.topMargin = dp(6)
        box.addView(tip, tlp)
        val btns = LinearLayout(this)
        btns.gravity = Gravity.RIGHT
        val blp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        blp.topMargin = dp(14)
        box.addView(btns, blp)
        val cancel = text("取消", 14f, Typeface.BOLD, cTxS())
        cancel.setPadding(dp(14), dp(10), dp(14), dp(10))
        val go = text("导入", 14f, Typeface.BOLD, cAccent())
        go.setPadding(dp(14), dp(10), dp(14), dp(10))
        go.background = ripple(if (dark) tintBg(HyperDesign.alpha(skin!!.accent, 0.20f)) else tintBg(HyperDesign.alpha(skin!!.accent, 0.12f)), HEAD_R.toFloat())
        val d2 = AlertDialog.Builder(this).create()
        d2.setView(box)
        d2.show()
        val w = d2.getWindow()
        if (w != null) {
            w.setBackgroundDrawable(ColorDrawable(0x00000000))
            val lp = w.getAttributes()
            lp.dimAmount = 0.45f
            lp.width = Math.min(resources.displayMetrics.widthPixels - dp(48), dp(360))
            w.setAttributes(lp)
        }
        go.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                try {
                    val groups = ConfigBackup.parseImportText(input.text.toString(), configSchema())
                    d2.dismiss()
                    applyParsedGroups(groups)
                } catch (t: Throwable) {
                    val msg = "导入失败：" + (t.message ?: t.javaClass.simpleName)
                    setBackupStatus(msg, true)
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        })
        cancel.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                d2.dismiss()
            }
        })
    }

    private fun doImport(text: String) {
        try {
            applyParsedGroups(ConfigBackup.parseImportText(text, configSchema()))
        } catch (t: Throwable) {
            Toast.makeText(this, "JSON 解析失败：" + (t.message ?: ""), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 「恢复默认配置」一行：重新应用模块内置的那份 JSON。
     *
     * <p>与 {@link #importConfig()} 的写入逻辑同源（都走 {@code DefaultConfig}），不重复造。
     * 与应用首启的区别只有一处：这里是无条件覆盖，所以先确认。
     */
    private fun restoreDefaultsRow(): View {
        val action = text("恢复默认配置", 13f, Typeface.BOLD, cAccent())
        action.setPadding(dp(2), dp(6), dp(2), dp(6))
        action.background = ripple(if (dark) tintBg(HyperDesign.alpha(skin!!.accent, 0.20f)) else tintBg(HyperDesign.alpha(skin!!.accent, 0.12f)), HEAD_R.toFloat())
        action.gravity = Gravity.CENTER
        action.contentDescription = "重新应用模块内置的默认配置，会覆盖当前开关"
        val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(10)
        action.layoutParams = lp
        action.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                glassDialog("恢复默认配置？",
                        "将把模块内置的默认配置重新写入，会覆盖你已经改过的开关。\n\n" +
                        "没有值的项（null）保持原样；写入后重开地图生效。",
                        "恢复", Runnable { applyBuiltInDefaults() }, null, null, "取消", null)
            }
        })
        return action
    }

    /** 应用内置默认配置并刷新界面；失败只提示，不中断。 */
    private fun applyBuiltInDefaults() {
        try {
            val result = DefaultConfig.apply(this)
            if (result.groups.isEmpty()) {
                Toast.makeText(this, "没有可写入的默认配置（服务未连接或资源缺失）",
                        Toast.LENGTH_LONG).show()
                return
            }
            Toast.makeText(this, "已恢复 " + result.applied + " 项，重开地图后生效",
                    Toast.LENGTH_LONG).show()
            recreate()
        } catch (t: Throwable) {
            Toast.makeText(this, "恢复失败：" + t.message, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * 联系作者：Telegram 群组 + GitHub Issues
     *
     * ⚠ 死代码（§4 P1）：只从零调用的 buildBottomBar() 可达。保留不删，仅标注。
     */
    private fun showContact() {
        glassDialog("联系作者",
                "TG 通知频道：发版公告 / 重要通知\n" +
                "TG 聊天群：反馈 / 交流 / 提问\n" +
                "GitHub Issues：bug 报告 / 功能需求",
                "TG 通知频道", Runnable { openUrl(Version.TG) },
                "TG 聊天群", Runnable { openUrl(Version.TG_CHAT) },
                "GitHub Issues", Runnable { openUrl("https://github.com/ldxm666/MapAdKiller/issues") })
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (t: Throwable) {
            Toast.makeText(this, "没有可用的浏览器", Toast.LENGTH_SHORT).show()
        }
    }

    /** 已捕获清单；还能一键清空重新学习 */
    private fun showLearnedSdks() {
        var list: List<String>? = null
        try {
            list = SdkAutoBlock.learnedListForApp()
        } catch (t: Throwable) {
            list = null
        }
        if (list.isNullOrEmpty()) {
            glassDialog("已捕获广告 SDK",
                    "还没有捕获记录。\n\n模块会扫描三家地图 App 自身 dex 里带广告特征的类，" +
                    "把厂商包名记下来并拦截；记录跨进程保存，下次启动直接生效。",
                    "知道了", null, null, null, null, null)
            return
        }
        val sb = StringBuilder()
        for (s in list!!) sb.append(s).append('\n')
        glassDialog("已捕获广告 SDK（" + list!!.size + "）",
                sb.toString().trim(),
                "关闭", null,
                "清空重新学习", Runnable {
                    try {
                        SdkAutoBlock.clearLearned()
                    } catch (ignored: Throwable) {
                    }
                    Toast.makeText(this@MainActivity, "已清空，强停对应地图后重新打开即重新学习",
                            Toast.LENGTH_LONG).show()
                    recreate()
                }, null, null)
    }

    // ---------------------------------------------------------------- 行工厂

    private fun newCard(): LinearLayout {
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.background = skin!!.glassFor(card, 20f)
        card.setPadding(dp(8), dp(6), dp(8), dp(6))
        UiKit.clipRounded(card, dp(20f).toFloat())
        skin!!.shadow(card, 3f)
        return card
    }

    private fun cardLp(): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(4)
        return lp
    }

    /**
     * 主卡片 —— miuix `Card`：`surfaceContainer` 实底、16 dp squircle、**不加描边**。
     *
     * <p>浅色下页面是 #F7F7F7、卡片是 #FFFFFF，靠 12 dp 页边距 + 16 dp 圆角切出层级；
     * 深色下页面 #000000、卡片 #242424，卡片是"提亮"而不是压暗。这和旧版
     * `glassFor()` 那种"同色 + 描边"的组合相反 —— 后者整页读起来像一堆线框盒子。
     *
     * <p>卡片自身**不带内边距**：每一行自带左右 16 dp，这样行标题的左缘（页面 12 + 16）
     * 才能和分组标题（28）严格对齐。需要整块文字时用 [Skin.card]。
     */
    private fun newSurfaceCard(): LinearLayout {
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.background = skin!!.solid(skin!!.surface, Skin.R_CARD.toFloat())
        UiKit.clipRounded(card, dp(Skin.R_CARD.toFloat()).toFloat())
        card.elevation = 0f
        return card
    }

    /**
     * 卡片内的一行：左右 16 dp、上下 8/10 dp、最小高 56 dp、行级涟漪 + 0.98 按压。
     *
     * <p>`tall = true` 用于带副标题的行：标题 17 + 副标题 14 两行叠加，最小高提到 64，
     * 上下 padding 各 10 —— 这样单行行和双行行的视觉节奏一致，不会一行高一行矮地跳。
     */
    private fun newCardRow(tall: Boolean): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.minimumHeight = dp((if (tall) HyperDesign.ROW_H_TALL else HyperDesign.ROW_H).toFloat())
        val v = dp((if (tall) ROW_PAD_V_TALL else ROW_PAD_V).toFloat())
        row.setPadding(dp(HyperDesign.ROW_PAD.toFloat()), v, dp(HyperDesign.ROW_PAD.toFloat()), v)
        row.background = UiKit.rippleBare(cRipple(), dp(Skin.R_INNER.toFloat()).toFloat())
        UiKit.pressable(row, HyperDesign.PRESS_ROW)
        return row
    }

    /**
     * 分组标题 —— 14 sp Bold、`onBackgroundVariant`、上 24 / 下 8、左缘与行标题对齐。
     *
     * <p>**不复用 `Skin.section()`**：那个方法自带的 28 dp 是「页面 12 + 卡片 16」的合并值，
     * 而本页的根容器已经带了 12 dp 页边距，直接叠上去会变成 40 dp —— 标题比行标题右移
     * 一整格，这正是"分组标题飘着"的来源。这里只留卡片内的 16 dp，由根容器补齐到 28。
     */
    private fun sectionLabel(label: String): TextView {
        val t = skin!!.text(label, 14f, Skin.BOLD, HyperDesign.of(dark).onBackgroundVariant)
        t.setPadding(dp(Skin.S4.toFloat()), dp(Skin.S2.toFloat()),
                dp(Skin.S4.toFloat()), dp(Skin.S2.toFloat()))
        return t
    }

    /** 加一个分组标题：上间距 16 + 标题自带 8 = 24 dp，下间距 8 dp。 */
    private fun addSectionTitle(parent: LinearLayout, label: String) {
        val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(Skin.S2.toFloat())
        parent.addView(sectionLabel(label), lp)
    }

    /**
     * 纯链接行 —— 关于页/备份页的次级列表用：标题 + 可选说明 + 右侧外链箭头。
     *
     * <p>**没有行内图标块**。旧版每行前面挂一个 38 dp 的灰底方块，视觉上读起来像
     * "图标没加载出来"；LSPosed 的设置页本身就不放行内图标，标题直接顶到左内边距。
     *
     * @param danger true 时标题走危险色（「恢复默认设置」用）
     * @param iconKind 右侧箭头；危险行固定用 CHEVRON
     */
    private fun plainLinkRow(title: String, summary: String?, danger: Boolean, action: Runnable,
                             iconKind: Int = Icon.EXTERNAL): LinearLayout {
        val row = newCardRow(summary != null)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.addView(skin!!.text(title, Skin.T_ROW, Skin.MEDIUM,
                if (danger) skin!!.danger else skin!!.text))
        if (summary != null) {
            val c = skin!!.text(summary, Skin.T_BODY, Skin.REGULAR, skin!!.text2)
            val clp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            clp.topMargin = dp(2f)
            col.addView(c, clp)
        }
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Icon(this, if (danger) Icon.CHEVRON else iconKind,
                skin!!.text3), fixed(skin!!, 16, 16))
        row.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                action.run()
            }
        })
        return row
    }

    /**
     * 行间分割线 —— 左缩进 16 dp，与文字左边缘对齐。
     *
     * <p>HyperOS 的分割线不从卡片边缘起笔。全宽分割线会把卡片切成"一格一格的表格"，
     * 缩进之后才读得出"这是一个分组内的多行"。缩进量等于行的左右 padding。
     */
    /** miuix `DividerDefaults.Thickness` —— 0.75 dp。 */
    private val DIVIDER_THICKNESS_DP = 0.75f

    /**
     * 行间分隔 —— **0 高，实际不画线**。
     *
     * <p>照 LSPosed Manager 的设置页取的样：卡片内的行之间没有分隔线，靠每行自带的
     * 上下 16 dp padding 形成呼吸，靠卡片与页面的底色差形成边界。画一条线立刻变成
     * 「表格」，一屏十几行就是十几条横线，这是"UI 太奇怪"的另一半原因。
     *
     * <p>保留这个函数和所有 addView 调用点，只为不改 30 多处调用；它现在只是一个
     * 0 高度的占位，视觉上等同不存在。
     */
    private fun divider(): View {
        val d = View(this)
        d.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0)
        return d
    }

    /** 行容器：56 dp 最小高、左右 16 dp、行级涟漪、可点回弹 */
    private fun newRow(card: LinearLayout): LinearLayout {
        if (card.childCount > 0) card.addView(divider())
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.minimumHeight = dp(HyperDesign.ROW_H.toFloat())
        row.setPadding(dp(HyperDesign.ROW_PAD.toFloat()), dp(ROW_PAD_V.toFloat()),
                dp(HyperDesign.ROW_PAD.toFloat()), dp(ROW_PAD_V.toFloat()))
        row.background = UiKit.rippleBare(cRipple(), dp(12f).toFloat())
        // 标记成「一个可配置项」：抽屉头行据此显示「N 项」。
        row.setTag(TAG_ITEM, java.lang.Boolean.TRUE)
        return row
    }

    /**
     * 开关行 + 搜索索引。
     *
     * <p>haystack（标题 + 备注 + 配置键）直接挂在行的 tag 上，搜索时
     * {@link #filterRows} 顺着视图树读出来即可 —— 不必另外维护一份
     * “行 → key”的映射，也就不可能和界面显示的文字脱节。
     */
    private fun newSwitchRow(card: LinearLayout, key: String?, title: String?, note: String?): LinearLayout {
        val row = newRow(card)
        val sb = StringBuilder()
        sb.append(title ?: "")
        if (!note.isNullOrEmpty()) sb.append('\n').append(note)
        sb.append('\n').append(key ?: "")
        row.setTag(TAG_HAYSTACK, sb.toString())
        return row
    }

    /**
     * 备注要不要折进行内当副标题。
     *
     * <p>miuix 的设置项行是「标题 17 + summary 14」两行结构，但这里的备注有一半是
     * 三五行长的原理说明。判断标准很朴素：单行、60 字以内 → 当副标题；否则留在行下
     * 当段落。两边都不丢字，只是排版不同。
     */
    private fun rowNote(note: String?): String? {
        if (note == null || note.isEmpty()) return null
        if (note.length > 60) return null
        if (note.indexOf('\n') >= 0) return null
        return note
    }

    /** 行上缓存的 haystack key。用框架不会占用的负数 id，避免再建 ids.xml。 */
    // TAG_HAYSTACK 常量见 companion object
    /** 统一规格开关行：60dp 最小高、左标题右侧胶囊开关、行间分隔线（写 RemotePreferences） */

    /**
     * 一行滑块（值 = min + position * 1）。高德「自动巡航」的两个触发值用它。
     *
     * <p>读写走 {@code Config.getInt/put}，和地图内悬浮球面板完全同一组 key，
     * 两边改哪边都同步。
     */
    private fun addCruiseSlider(card: LinearLayout, title: String, key: String,
                                min: Int, max: Int, def: Int, unit: String, step: Int = 1) {
        val row = skin!!.row()
        row.orientation = LinearLayout.VERTICAL

        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.addView(skin!!.text(title, Skin.T_ROW, Skin.MEDIUM, skin!!.text2),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val value = skin!!.text("", Skin.T_ROW, Skin.BOLD, skin!!.accent)
        head.addView(value, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(head, skin!!.matchWrap())

        val stops = (max - min) / step + 1
        // 先问服务（模块版：地图进程的 remote prefs），拿不到再退回本地（内置版同进程）。
        val raw = Math.max(min, Math.min(max, App.readInt(key, Config.getInt(key, def))))
        val initialPosition = ((raw - min + step / 2) / step).coerceIn(0, stops - 1)
        val init = min + initialPosition * step
        val slider = GlassSlider(this)
        slider.setStops(stops)
        slider.setTrackColors(0x1F8A94A4, skin!!.accent, skin!!.accent)
        slider.setTrackBandDp(40f)
        slider.setPosition(initialPosition)
        value.text = init.toString() + unit
        slider.contentDescription = title + "，" + init + unit
        slider.setOnPositionChange(object : GlassSlider.OnPositionChange {
            override fun onPositionChanged(view: GlassSlider, position: Int, settled: Boolean) {
                val v = min + position * step
                value.text = v.toString() + unit
                view.contentDescription = title + "，" + v + unit
                if (settled) {
                    // 只能走 App.writeInt：模块 App 和地图不是一个进程，写本地 prefs 地图侧永远读不到。
                    // 写失败（服务没绑上 = 高德没运行）就退回原值并说明原因 —— 静默丢弃会让用户
                    // 以为调好了，然后去怪巡航不触发。
                    if (!App.writeInt(key, v)) {
                        val back = Math.max(min, Math.min(max, App.readInt(key, def)))
                        view.setPosition(((back - min + step / 2) / step).coerceIn(0, stops - 1))
                        value.text = back.toString() + unit
                        view.contentDescription = title + "，" + back + unit
                        Toast.makeText(this@MainActivity,
                                "未连接地图：先打开高德，再回来调", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        })
        val slp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, skin!!.dp(56f))
        row.addView(slider, slp)
        intSyncers.add {
            val fresh = Math.max(min, Math.min(max, App.readInt(key, Config.getInt(key, def))))
            val pos = ((fresh - min + step / 2) / step).coerceIn(0, stops - 1)
            val v = min + pos * step
            slider.setPosition(pos)
            value.text = v.toString() + unit
            slider.contentDescription = title + "，" + v + unit
        }
        row.setTag(TAG_ITEM, java.lang.Boolean.TRUE)
        card.addView(row, skin!!.matchWrap())
    }

    /**
     * 一行「离散值」选择器：60 / 90 / 120 这种只允许几档的整数配置。
     *
     * <p>为什么不复用 {@link #addCruiseSlider}：那个是「min + position，步长 1」的连续滑块，
     * 帧率上限用它会长出 61 个无意义档位（77 帧、83 帧……）。帧率上限只有在屏幕刷新率的
     * 整数分频点上才有确定含义，所以这里给三个按钮，点哪个就是哪个。
     *
     * <p>写盘走 {@code App.writeInt}：模块 App 和地图不是一个进程，写本地 prefs 地图侧永远
     * 读不到。写失败（服务没绑上 = 高德没运行）要当场说清楚并保持原高亮，否则用户会以为调好了，
     * 然后去怪帧率没变。
     */
    private fun addChoiceRow(card: LinearLayout, title: String, key: String,
                             values: IntArray, def: Int, unit: String) {
        val row = skin!!.row()
        row.orientation = LinearLayout.VERTICAL

        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.addView(skin!!.text(title, Skin.T_ROW, Skin.MEDIUM, skin!!.text2),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(head, skin!!.matchWrap())

        val init = App.readInt(key, Config.getInt(key, def))
        val choices = LinearLayout(this)
        choices.orientation = LinearLayout.HORIZONTAL
        val buttons = arrayOfNulls<TextView>(values.size)
        for (i in values.indices) {
            val value = values[i]
            val accent = skin!!.accent
            val dim = skin!!.text2
            val button = skin!!.text(value.toString() + unit, Skin.T_ROW, Skin.BOLD,
                    if (value == init) accent else dim)
            button.gravity = Gravity.CENTER
            button.setPadding(0, dp(10), 0, dp(10))
            button.contentDescription = title + "，" + value + unit
            button.setOnClickListener(object : View.OnClickListener {
                override fun onClick(v: View) {
                    if (!App.writeInt(key, value)) {
                        Toast.makeText(this@MainActivity, "未连接地图：先打开高德，再回来调",
                                Toast.LENGTH_SHORT).show()
                        return
                    }
                    for (k in values.indices) {
                        buttons[k]!!.setTextColor(if (values[k] == value) accent else dim)
                    }
                }
            })
            buttons[i] = button
            choices.addView(button, LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        row.addView(choices, skin!!.matchWrap())
        intSyncers.add {
            val fresh = App.readInt(key, Config.getInt(key, def))
            val accent = skin!!.accent
            val dim = skin!!.text2
            for (k in values.indices) {
                buttons[k]?.setTextColor(if (values[k] == fresh) accent else dim)
            }
        }
        row.setTag(TAG_ITEM, java.lang.Boolean.TRUE)
        card.addView(row, skin!!.matchWrap())
    }

    private fun addSwitch(card: LinearLayout, title: String, key: String, strict: Boolean = false, invert: Boolean = false) {
        val row = newSwitchRow(card, key, title, null)

        // 标题 17 sp / Medium —— miuix 设置项行的两级字号（标题 17 + 副标题 14）。
        // 没有行内图标块：标题直接顶到 16 dp 内边距，与分组标题、卡片左缘成一条线。
        val label = skin!!.rowText(title, null)
        val labelLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        labelLp.rightMargin = dp(Skin.S2.toFloat())
        row.addView(label, labelLp)

        val sw = makeSwitch()
        sw.setLabel(title)
        if (strict) amapStrictKeys.add(key) else amapStrictKeys.remove(key)
        if (invert) amapInvertKeys.add(key) else amapInvertKeys.remove(key)
        sw.setChecked(readState(key, strict, invert), false)
        switches[key] = sw
        index(finder, key, title, null, PAGE_AMAP)
        row.addView(sw, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 单一真相路径：开关自己吃掉点击并翻转 → 回调里落盘；落盘失败就回滚。
        // 行点击只是把同一个 performClick() 代理一遍，所以胶囊与行永远不会打架。
        sw.setOnCheckedChange(object : GlassSwitch.OnCheckedChange {
            override fun onCheckedChanged(view: GlassSwitch, next: Boolean) {
                val toWrite = if (invert) !next else next
                if (App.writeBoolean(key, toWrite)) {
                    if (Config.K_TOOLS_ALLOWLIST == key) syncSwitches()
                } else {
                    view.setChecked(!next, true)
                    Toast.makeText(this@MainActivity, "LSPosed 服务未连接，请稍后重试",
                            Toast.LENGTH_SHORT).show()
                }
            }
        })
        row.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                sw.performClick()
            }
        })
    }

    /** 本地开关行（不走 LSPosed RemotePreferences），仅用于模块 App 自身组件可见性。 */
    private fun addLocalSwitch(card: LinearLayout, title: String, key: String) {
        val row = newRow(card)

        val label = skin!!.rowText(title, null)
        val labelLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        labelLp.rightMargin = dp(Skin.S2.toFloat())
        row.addView(label, labelLp)

        val sw = makeSwitch()
        sw.setLabel(title)
        var on = false
        try {
            on = getSharedPreferences(App.UI_PREFS, Context.MODE_PRIVATE).getBoolean(key, false)
        } catch (ignored: Throwable) {
        }
        sw.setChecked(on, false)
        row.addView(sw, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 本地开关不进 RemotePreferences：翻转后先弹确认，确认了才落盘，取消就回滚。
        sw.setOnCheckedChange(object : GlassSwitch.OnCheckedChange {
            override fun onCheckedChanged(view: GlassSwitch, next: Boolean) {
                if (!next) {
                    applyHide(false, view)
                    return
                }
                // 桌面入口（LAUNCHER alias）禁掉后桌面看不到，但 LSPosed 管理器
                // 走 CATEGORY_INFO 通道（见 AndroidManifest 注释），入口不受影响。
                glassDialog("隐藏桌面图标？",
                        "· 桌面/抽屉里的 Mapadkiller 图标消失\n" +
                        "· LSPosed 管理器里的「打开」入口不受影响，随时可回到本页\n" +
                        "· 快捷设置磁贴与 adb 命令同样始终可用",
                        "仍然隐藏", Runnable { applyHide(true, view) }, null, null, "取消", Runnable { view.setChecked(false, true) })
            }
        })
        row.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                sw.performClick()
            }
        })
    }

    private fun applyHide(hide: Boolean, sw: GlassSwitch) {
        if (embedded()) return
        val ok = App.setHideIcon(this, hide)
        sw.setChecked(hide)
        Toast.makeText(this,
                if (ok) (if (hide) "已隐藏桌面图标（LSPosed 管理器可随时再打开）" else "已恢复桌面图标")
                else "组件状态变更被系统拒绝",
                Toast.LENGTH_SHORT).show()
    }

    /** 当前状态：优先读 RemotePreferences（Hook 侧同一数据源），读不到按各键默认值 */
    private fun readState(key: String, strict: Boolean = false, invert: Boolean = false): Boolean {
        val def = if (strict) false else Config.defaultVisible(key)
        var stored = def
        try {
            val s = App.svc()
            if (s != null) {
                val p = s.getRemotePreferences(Config.PREF_GROUP)
                stored = if (strict) p.getBoolean(key, false) else Config.readVisible(p, key)
            }
        } catch (ignored: Throwable) {
        }
        return if (invert) !stored else stored
    }

    /** 把 SDK 计数刷新成实时值 */
    private fun refreshSdkRow() {
        try {
            sdkRow?.setText(sdkSummary())
        } catch (ignored: Throwable) {
        }
    }

    /** 设置页上那一行：已自动捕获多少个广告 SDK */
    private fun sdkSummary(): String {
        var n = 0
        try {
            n = SdkAutoBlock.learnedListForApp().size
        } catch (ignored: Throwable) {
        }
        return "已捕获广告 SDK：" + n + " 个 · 点按查看清单"
    }

    private fun addActionButton(card: LinearLayout, title: String, action: Runnable): TextView {
        if (card.childCount > 0) card.addView(divider())
        val label = text(title, 13.5f, Typeface.BOLD, cAccent())
        label.setPadding(dp(14), dp(13), dp(14), dp(13))
        label.gravity = Gravity.CENTER
        label.background = UiKit.ripple(cRipple(), UiKit.plate(tintBg(), dp(14).toFloat()), dp(14).toFloat())
        label.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                action.run()
            }
        })
        UiKit.pressable(label, 0.97f)
        val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(10)
        lp.bottomMargin = dp(10)
        card.addView(label, lp)
        return label
    }

    private fun addSlimButton(card: LinearLayout, pkg: String, mapName: String) {
        val defaultTitle = "立即清理冗余缓存（应用瘦身）"
        var btn: TextView? = null
        btn = addActionButton(card, defaultTitle, Runnable {
            val view = btn ?: return@Runnable
            if (!view.isEnabled) return@Runnable
            view.isEnabled = false
            view.text = "正在清理冗余缓存…"
            val t = Thread({
                val res = AppSlimmer.cleanViaRoot(pkg)
                runOnUiThread {
                    view.isEnabled = true
                    view.text = defaultTitle
                    val msg = when {
                        res.error != null -> res.error!!
                        res.bytes <= 0L -> "未发现可清理的冗余缓存（${mapName}已很干净）"
                        else -> "瘦身完成：为${mapName}释放 ${AppSlimmer.formatBytes(res.bytes)}（保留账号与离线地图）"
                    }
                    toast(msg)
                }
            }, "nk-slim-ui")
            t.isDaemon = true
            t.start()
        })
    }

    private fun tintBg(): Int = if (dark) HyperDesign.alpha(skin!!.accent, 0.20f) else 0x1A0A6CF5

    /** 说明文字：左侧细色条 + 淡色正文，与开关行区分开 */
    /** 说明文字：左右与行标题对齐（16 dp），14 sp / onSurfaceVariantSummary。 */
    private fun addNoteRow(card: LinearLayout, s: String) {
        // A hint belongs to the row above, so it is a quiet 14 sp line, not its own entry.
        val t = skin!!.text(s, Skin.T_BODY, Skin.REGULAR, skin!!.text2)
        t.setPadding(dp(HyperDesign.ROW_PAD.toFloat()), dp(2),
                dp(HyperDesign.ROW_PAD.toFloat()), dp(10))
        card.addView(t, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    // ══════════════════════════════════════════════════════════════════════
    // 版式：底部标签栏 + 首页 / 配置 / 备份 / 关于 四页
    // ══════════════════════════════════════════════════════════════════════
    //
    // 设计基线（见 Skin.java）：
    //   · 4/8/12/16/20/24/32 间距阶梯，卡片 20 dp 圆角 + 1 px 描边；
    //   · 每屏一个强调色（蓝），状态色只用于状态点；
    //   · 页面标题 26 sp / 卡片标题 15 sp / 正文 13.5 sp / 注释 12 sp / 标签 11 sp。
    // 信息架构：顶部原先那整块（标题 / 状态 / 三格指标 / 更新行）整体搬进首页；
    // 三个地图的开关页收进「配置」；配置文件的读写独立成「备份」；链接与通用设置进「关于」。

    // TAB_HOME / TAB_CONFIG / TAB_BACKUP / TAB_ABOUT 见 companion object

    // skin / contentHost / configScreen / homePage / backupPage / aboutPage 等字段
    // 在 Java 版里就声明在这个位置（类中部），Kotlin 允许属性先使用后声明，故保持原位。
    private var skin: Skin? = null
    private lateinit var contentHost: FrameLayout
    private lateinit var configScreen: View
    private var homePage: ScrollView? = null
    private lateinit var backupPage: ScrollView
    private lateinit var aboutPage: ScrollView
    private lateinit var configHost: FrameLayout
    private val appPages: MutableList<ScrollView> = ArrayList()
    private val appPageIds: MutableList<Int> = ArrayList()
    private val appChips: MutableList<TextView> = ArrayList()
    private lateinit var navBar: LinearLayout
    private var navHolder: FrameLayout? = null
    private var navIndicator: View? = null
    private var navIndicatorDriver: HyperMotion.Driver? = null
    private val navItems: MutableList<LinearLayout> = ArrayList()
    private val navIcons: MutableList<Icon> = ArrayList()
    private val navLabels: MutableList<TextView> = ArrayList()
    private var tabIndex = TAB_HOME
    private var homeAnimated = false
    private var appIndex = 0
    private var backupStatus: TextView? = null
    private var configSummary: TextView? = null
    /** 分段控件的滑动指示器（选中项底下的白色 squircle 滑块）。 */
    private var segmentTabs: MiuixTabs? = null
    /** 分段控件里承载 chip 的横排容器，用来按 chip 的 left/width 定位指示器。 */
    private var configTransition = 0
    /** 与 appPageIds 一一对应：该页对应的地图 App 未安装时为 true（chip 置灰、点击只提示）。 */
    private val appDisabled: MutableList<Boolean> = ArrayList()

    /* ────────────────────────────────────────────────────────────── 首页 */

    // ══════════════════════════════════════════════════════════════ 首页 · 服务器公告

    /**
     * 首页顶部的公告卡 —— 模块版的**主入口**（内置版的主入口在悬浮面板首页的横幅上）。
     *
     * <p>两种状态：有未读公告时整卡走 accent 着色 + 右侧红点，已读后退回普通玻璃卡，
     * 仍可点开重看。视觉原子全部来自 {@link Skin}（{@code card/glassFor/tintedGlass/rowTitle/
     * text/iconTile}），不新造圆角与字号。
     *
     * <p>卡片只建一次，内容用 {@link #renderAnnounceCard} 重建：这样点击事件不会随着公告
     * 状态变化丢失，也避免每次刷新往 root 里再塞一张卡。
     */
    private var announceCard: LinearLayout? = null

    private fun buildAnnounceCard(): LinearLayout {
        val row = newCardRow(true)
        row.isClickable = true
        row.isFocusable = true
        row.setOnClickListener { Announce.showLatest(this) }
        renderAnnounceCard(row)
        val ref = java.lang.ref.WeakReference(this)
        Announce.setOnChanged(Runnable {
            ref.get()?.let { activity ->
                activity.announceCard?.let { activity.renderAnnounceCard(it) }
            }
        })
        return row
    }

    /** 重画卡片内容（不改卡片本身）。未读 ⇒ 着色 + 红点；已读 ⇒ 普通卡 + 标题即最近一条。 */
    private fun renderAnnounceCard(card: LinearLayout) {
        val unread = try { Announce.hasUnread(this) } catch (_: Throwable) { false }
        val latest = try { Announce.latestTitle(this) } catch (_: Throwable) { null }
        card.removeAllViews()
        val column = skin!!.rowText("公告", latest ?: "查看项目公告")
        // Announcements stay a quiet row; unread state is a single small dot.
        val summary = column.getChildAt(1) as? TextView
        summary?.isSingleLine = true
        summary?.ellipsize = android.text.TextUtils.TruncateAt.END
        val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        lp.rightMargin = dp(8)
        card.addView(column, lp)
        if (unread) card.addView(dot(skin!!.accent, 6), fixedMargin(skin!!, 6, 6, 8))
        card.addView(Icon(this, Icon.CHEVRON, skin!!.text3), fixed(skin!!, 16, 16))
    }

    private fun buildHomePage(): ScrollView {
        val sv = ScrollView(this)
        sv.isFillViewport = true
        sv.isVerticalScrollBarEnabled = false
        val root = pageRoot(sv)
        root.addView(compactHeader("Mapadkiller", if (embedded()) "地图净化 · 内置版" else "地图净化 · LSPosed 模块"))

        val status = newSurfaceCard()
        status.setPadding(dp(16), dp(16), dp(16), dp(16))
        status.isClickable = true
        status.isFocusable = true
        status.setOnClickListener { showStatusDetail() }
        UiKit.pressable(status, HyperDesign.PRESS_ROW)
        val statusTop = LinearLayout(this)
        statusTop.gravity = Gravity.CENTER_VERTICAL
        navPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        navPill!!.addView(dot(skin!!.text3, 6), fixedMargin(skin!!, 6, 6, 8))
        statusPillText = skin!!.text("连接中", HyperDesign.T_SUBTITLE, Skin.MEDIUM, skin!!.text)
        navPill!!.addView(statusPillText)
        statusTop.addView(navPill, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statusTop.addView(Icon(this, Icon.CHEVRON, skin!!.text3), fixed(skin!!, 16, 16))
        status.addView(statusTop, skin!!.matchWrap())
        statusView = skin!!.caption("").apply {
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        status.addView(statusView, withTop(skin!!, 8))
        root.addView(status, skin!!.matchWrap())

        addSectionTitle(root, "地图应用")
        val apps = newSurfaceCard()
        val packages = arrayOf("com.baidu.BaiduMap", "com.autonavi.minimap", "com.tencent.map")
        val names = arrayOf("百度地图", "高德地图", "腾讯地图")
        val order = packages.indices.sortedBy { if (installedVersion(packages[it]) == null) 1 else 0 }
        for (index in order) {
            if (!embedded() || embeddedHost == packages[index]) apps.addView(appRow(packages[index], names[index], index))
        }
        root.addView(apps, skin!!.matchWrap())

        addSectionTitle(root, "工具")
        val tools = newSurfaceCard()
        tools.addView(cloudDataRow())
        tools.addView(logRow())
        announceCard = buildAnnounceCard()
        tools.addView(announceCard)

        val update = newCardRow(true)
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(skin!!.rowTitle("版本更新"))
        verLine = skin!!.caption("当前 v" + Version.LABEL)
        texts.addView(verLine, withTop(skin!!, 2))
        update.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        updateBtn = skin!!.textButton("检查").apply {
            setOnClickListener {
                if (UpdateChecker.isOutdated(this@MainActivity)) {
                    UpdateChecker.latest(this@MainActivity)?.let { showUpdateDialog(it) }
                } else {
                    text = "检查中…"
                    UpdateChecker.check(this@MainActivity, true, updateCb)
                }
            }
        }
        update.addView(updateBtn)
        update.setOnClickListener { updateBtn?.performClick() }
        tools.addView(update)
        root.addView(tools, skin!!.matchWrap())

        addSectionTitle(root, "实况活动通知")
        root.addView(buildLiveActivityCard(), skin!!.matchWrap())

        val foot = skin!!.footnote("免费开源 · 禁止倒卖")
        foot.gravity = Gravity.CENTER
        root.addView(foot, withTop(skin!!, 20))
        adLine = skin!!.footnote("").apply { visibility = View.GONE }
        loadCloudState()
        renderVersionLines()
        return sv
    }

    private fun compactHeader(title: String, subtitle: String? = null): LinearLayout {
        val header = LinearLayout(this)
        header.orientation = LinearLayout.VERTICAL
        header.setPadding(dp(HyperDesign.ROW_PAD), dp(12), dp(HyperDesign.ROW_PAD), dp(16))
        header.addView(skin!!.text(title, HyperDesign.T_TITLE, Skin.MEDIUM, skin!!.text))
        if (!subtitle.isNullOrEmpty()) header.addView(skin!!.caption(subtitle), withTop(skin!!, 4))
        return header
    }

    // ══════════════════════════════════════════════════ 首页 · 数据与日志（v2.2.6）

    /**
     * 云数据状态缓存。模块版（LSPosed）读不到宿主 UID 的 files/baseline、也没有 root 兜底，
     * 状态由宿主进程发广播回来，落在本 App 的 {@code capture_report} prefs 里
     * （见 {@code mapadkiller.CaptureReport}）。心跳里只读这份内存缓存，不碰磁盘。
     */
    private var cloudDone = false
    private var cloudFileCount = 0
    private var cloudStateKnown = false
    /** 面板已请求抓取、还没等到宿主回报结果。 */
    private var cloudPending = false
    /** 上次抓取失败原因（宿主的 baseline_capture_retry 原因码）。 */
    private var cloudError: String? = null
    /** 上次抓取完成时间。 */
    private var cloudAt = 0L
    private var cloudSub: TextView? = null
    private var logSub: TextView? = null

    /** 已经提示过的抓取回执时间戳，**持久化**在 {@code capture_report} prefs 的 {@code ack_at}。 */
    // K_ACK_AT 常量见 companion object
    private var ackAtCache = -1L
    /** 用户点「开始抓取 / 重新抓取」的时刻，用来算 {@code event=capture_done} 里的 ms=。 */
    private var captureAskedAt = 0L

    /** 「高德基线数据抓取」一行：仅高德服务端下发卡片 / 金刚位 / 工具宫格需要抓一份基线，百度/腾讯免抓。 */
    private fun cloudDataRow(): LinearLayout {
        val row = newCardRow(true)
        val col = skin!!.rowText("高德基线数据抓取", null)
        cloudSub = skin!!.caption("仅高德需要 · 读取状态…").apply {
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        col.addView(cloudSub, withTop(skin!!, 2))
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Icon(this, Icon.CHEVRON, skin!!.text3), fixed(skin!!, 16, 16))
        row.setOnClickListener { startCloudCapture() }
        return row
    }

    /** 「运行日志」一行：进程内环形缓冲（最近 10 分钟）查看 / 复制 / 导出 txt（排障用）。 */
    private fun logRow(): LinearLayout {
        val row = newCardRow(true)
        val col = skin!!.rowText("运行日志", null)
        logSub = skin!!.caption("导出 Hook 诊断日志 txt（排障用）").apply {
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        col.addView(logSub, withTop(skin!!, 2))
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Icon(this, Icon.CHEVRON, skin!!.text3), fixed(skin!!, 16, 16))
        row.setOnClickListener { showLogDialog() }
        return row
    }

    /** 心跳里只改文案，不碰磁盘 / 不起进程。 */
    private fun refreshDiagRows() {
        try {
            if (cloudSub != null) {
                if (!embedded()) readCaptureReport()
                val amapInstalled = embeddedAmap() || installedVersion("com.autonavi.minimap") != null
                val msg: String
                val err = cloudError
                if (!embedded() && !amapInstalled) {
                    msg = "未安装高德地图 · 仅高德需要（百度/腾讯免抓）"
                } else if (embedded() && CaptureGate.capturing(this)) {
                    msg = "正在抓取高德官方基线（请浏览首页/搜索/我的）…"
                } else if (!cloudStateKnown) {
                    msg = "仅高德需要 · 读取状态…"
                } else if (embedded() && cloudDone) {
                    msg = "高德基线已就绪" + (if (cloudFileCount > 0) "（" + cloudFileCount + " 项）" else "") + " · 点此说明或重抓"
                } else if (!embedded() && cloudPending) {
                    msg = "已请求抓取 · 请打开高德（若已在后台请划掉重开）"
                } else if (cloudDone) {
                    msg = "高德基线已抓全" + (if (cloudFileCount > 0) "（" + cloudFileCount + " 个配置" else "（本版本") +
                            (if (cloudAt > 0L) " · " + timeText(cloudAt) else "") +
                            "）· 点此说明或重抓"
                } else if (err != null && err.length > 0) {
                    msg = "上次未抓全（" + reasonText(err) + "）· 点此查看说明并重试"
                } else {
                    msg = "仅高德需要（百度/腾讯免抓）· 未抓取，点此查看说明"
                }
                if (!msg.contentEquals(cloudSub!!.text)) cloudSub!!.text = msg
            }
            if (logSub != null) {
                var n = 0
                try {
                    n = CaptureLog.recentCount()
                } catch (ignored: Throwable) {
                }
                val msg = if (n > 0)
                    "最近 " + n + " 条诊断事件 · 点此查看或导出 txt"
                else
                    "导出 Hook 诊断日志 txt（排障用，非基线抓取）"
                if (!msg.contentEquals(logSub!!.text)) logSub!!.text = msg
            }
        } catch (ignored: Throwable) {
        }
    }

    /**
     * 读一次云数据状态。
     *
     * <p>内置版：与宿主同进程同 UID，直接读 files/baseline。
     * <p>模块版：跨 UID，宿主的 state 文件读不到（模块 App 也不在 KernelSU 白名单，su 静默失败），
     * 只能读宿主抓完/失败时广播回来的 capture_report。旧实现只调
     * Baseline.isCaptured()，永远返回 false —— 首页就一直显示「未抓取」，
     * 用户当然认为「抓取一直失败」。
     */
    private fun loadCloudState() {
        if (embedded()) {
            try {
                cloudDone = CaptureGate.captured(this)
                cloudFileCount = CaptureGate.capturedFiles(this)
            } catch (ignored: Throwable) {
            }
            cloudStateKnown = true
            refreshDiagRows()
            return
        }
        readCaptureReport()
        cloudStateKnown = true
        refreshDiagRows()
        if (cloudDone) return
        // 本机还没收到过任何回报（比如模块刚更新）：再用权威接口确认一次，和广播结果取并集。
        Thread(Runnable {
            var ok = false
            var files = 0
            try {
                ok = org.navkit.geoassist.Baseline.isCaptured()
                if (ok) files = org.navkit.geoassist.Baseline.capturedFiles()
            } catch (ignored: Throwable) {
            }
            val done = ok
            val n = files
            runOnUiThread(Runnable {
                if (done && !cloudDone) {
                    cloudDone = true
                    if (n > 0) cloudFileCount = n
                }
                cloudStateKnown = true
                refreshDiagRows()
            })
        }, "nk-cloud-state").start()
    }

    /** 把宿主广播回来的抓取状态读进内存字段（SharedPreferences 有内存缓存，心跳里读也便宜）。 */
    private fun readCaptureReport() {
        try {
            val sp = getSharedPreferences(
                    org.navkit.geoassist.CaptureReport.P, Context.MODE_PRIVATE)
            val known = sp.getBoolean(org.navkit.geoassist.CaptureReport.K_KNOWN, false)
            if (!known) return
            val stage = sp.getString(org.navkit.geoassist.CaptureReport.K_STAGE, null)
            val captured = sp.getBoolean(org.navkit.geoassist.CaptureReport.K_CAPTURED, false)
            if (org.navkit.geoassist.CaptureReport.S_DONE == stage
                    || org.navkit.geoassist.CaptureReport.S_STATE == stage
                    || org.navkit.geoassist.CaptureReport.S_FAILED == stage) {
                if (captured) {
                    cloudDone = true
                    cloudFileCount = sp.getInt(org.navkit.geoassist.CaptureReport.K_FILES, cloudFileCount)
                    val at = sp.getLong(org.navkit.geoassist.CaptureReport.K_AT, 0L)
                    if (at > 0L) cloudAt = at
                    cloudError = null
                    cloudPending = false
                } else if (org.navkit.geoassist.CaptureReport.S_FAILED == stage
                        || org.navkit.geoassist.CaptureReport.S_STATE == stage) {
                    cloudError = sp.getString(org.navkit.geoassist.CaptureReport.K_ERROR, null)
                    cloudPending = false
                    if (org.navkit.geoassist.CaptureReport.S_FAILED == stage) cloudDone = false
                }
            } else if (org.navkit.geoassist.CaptureReport.S_PENDING == stage) {
                // 「已请求、等宿主回报」：即便手里还有上一次的成功结果，也要先显示等待中。
                cloudPending = true
            }
            // v2.3.0：状态读完顺手做一次「结果反馈」判定。放在这里（而不是广播接收器里）
            // 有个硬理由：接收器只负责落盘，它没有 Activity，判定不了「用户到底看没看屏幕」，
            // 也就分不出该弹 Toast（看完自动退出）还是该发通知栏（用户在高德里）。
            checkCaptureResult(stage, captured,
                    sp.getInt(org.navkit.geoassist.CaptureReport.K_FILES, 0),
                    sp.getLong(org.navkit.geoassist.CaptureReport.K_AT, 0L),
                    sp.getString(org.navkit.geoassist.CaptureReport.K_ERROR, null))
        } catch (t: Throwable) {
            // 不许静默：读回执失败 = 首页那行永远停在旧文案，没有日志就只能靠猜。
            android.util.Log.w("NKCapture", "event=capture_report_read_fail err=" + t)
        }
    }

    // ══════════════════════════════════════════════ 抓取结果反馈 + 自动退出（v2.3.0）

    /** 已提示过的回执时间戳（读一次就缓存，心跳不反复碰磁盘）。 */
    private fun ackAt(): Long {
        if (ackAtCache >= 0L) return ackAtCache
        try {
            ackAtCache = getSharedPreferences(
                    org.navkit.geoassist.CaptureReport.P, Context.MODE_PRIVATE)
                    .getLong(K_ACK_AT, 0L)
        } catch (t: Throwable) {
            android.util.Log.w("NKCapture", "event=capture_ack_read_fail err=" + t)
            ackAtCache = 0L
        }
        return ackAtCache
    }

    /** 记下「这条回执已经提示过」，落盘，避免重进页面/重启进程重复弹。 */
    private fun markAck(at: Long) {
        ackAtCache = at
        try {
            getSharedPreferences(org.navkit.geoassist.CaptureReport.P, Context.MODE_PRIVATE)
                    .edit().putLong(K_ACK_AT, at).commit()
        } catch (t: Throwable) {
            // 落盘失败只影响「下次还会提示一次」，不影响本次反馈，所以只记日志不中断。
            android.util.Log.w("NKCapture", "event=capture_ack_write_fail err=" + t)
        }
    }

    /**
     * 抓取结果的唯一出口：成功/失败各一条明确提示，成功且用户正看着本页时自动退出。
     *
     * <p><b>成功</b>：Toast（前台）或通知栏（后台），文案带抓到多少项；1.2 秒后 finish()，
     * 把界面还给地图。摘要留在首页那行（「已抓取 N 个配置文件 · 今天 03:47」），
     * 所以退出后用户回来仍然找得到结果，不会「一关就什么都不知道了」。
     *
     * <p><b>失败</b>：只提示、**绝不自动退出**。用户要停在这一页看到原因并重试；
     * 自动退出会把「失败」变成「什么都没发生」，那正是这次要修的老毛病。
     */
    private fun checkCaptureResult(stage: String?, captured: Boolean, files: Int, at: Long, error: String?) {
        val done = org.navkit.geoassist.CaptureReport.S_DONE == stage && captured
        val failed = org.navkit.geoassist.CaptureReport.S_FAILED == stage
        if (!done && !failed) return
        val stamp = if (at > 0L) at else System.currentTimeMillis()
        if (stamp <= ackAt()) return // 这条回执已经提示过（含冷启动时的历史结果）
        val age = System.currentTimeMillis() - stamp
        if (age > 10L * 60L * 1000L) {
            // 隔了太久的旧结果（比如进程被杀、第二天才打开）只更新列表，不再打扰。
            android.util.Log.i("NKCapture", "event=capture_feedback_skip reason=stale age_ms=" + age)
            markAck(stamp)
            return
        }
        var fg = false
        try {
            fg = !isFinishing && hasWindowFocus()
        } catch (t: Throwable) {
            android.util.Log.w("NKCapture", "event=capture_fg_probe_fail err=" + t)
        }
        var toasted = false
        try {
            toasted = org.navkit.geoassist.CaptureLog.notifyResult(
                    this, fg, done, files, if (done) ("amap:" + files) else "",
                    if (captureAskedAt > 0L) stamp - captureAskedAt else 0L,
                    stamp, if (done) null else reasonText(error))
        } catch (t: Throwable) {
            // 提示这条路整个挂了：记下来并**记账**，否则心跳每 1.5 秒重试一次，
            // logcat 会被同一条异常刷满。抓取结果本身已经落盘，首页那行仍然是对的。
            android.util.Log.w("NKCapture", "event=capture_feedback_fail err=" + t)
            markAck(stamp)
            return
        }
        // 提示真的发出去了才记账：先记账再提示的话，提示一失败就永久丢了，
        // 用户永远等不到那条「抓取完成」。
        markAck(stamp)
        if (!done || !toasted) return // 失败 / 走的是通知栏（用户不在本页）⇒ 不退出
        // 成功且用户正看着设置页：留 1.2 秒让 Toast 被看见，然后自动退出。
        statusHandler.postDelayed(Runnable {
            try {
                if (!isFinishing) finish()
                android.util.Log.i("NKCapture", "event=capture_finish ok=true")
            } catch (t: Throwable) {
                android.util.Log.w("NKCapture", "event=capture_finish_fail err=" + t)
            }
        }, 1200L)
        android.util.Log.i("NKCapture", "event=capture_finish scheduled_ms=1200")
    }

    /** 抓取时间显示：「今天 14:32」/「10-27 14:32」。 */
    private fun timeText(at: Long): String {
        try {
            val c = java.util.Calendar.getInstance()
            val t = java.util.Calendar.getInstance()
            t.timeInMillis = at
            val hm = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(at))
            val today = c.get(java.util.Calendar.YEAR) == t.get(java.util.Calendar.YEAR)
                    && c.get(java.util.Calendar.DAY_OF_YEAR) == t.get(java.util.Calendar.DAY_OF_YEAR)
            if (today) return "今天 " + hm
            return java.text.SimpleDateFormat("MM-dd ", java.util.Locale.getDefault()).format(java.util.Date(at)) + hm
        } catch (ignored: Throwable) {
            return ""
        }
    }

    /** 抓取失败原因 → 人话。 */
    private fun reasonText(code: String?): String {
        if (code == null) return "未知原因"
        if (code.contains("prefs_incomplete")) return "高德启动太慢，配置没写完"
        if (code.contains("fallback_thin")) return "没等到首页，抓到的配置太少"
        if (code.contains("no_host_context")) return "高德进程还没起来"
        if (code.contains("timeout")) return "等待超时"
        return code
    }

    /** 本地记一条「已请求抓取」，等宿主的广播回来后覆盖成真正的结果。 */
    private fun markCapturePending() {
        try {
            getSharedPreferences(org.navkit.geoassist.CaptureReport.P, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(org.navkit.geoassist.CaptureReport.K_KNOWN, true)
                    .putString(org.navkit.geoassist.CaptureReport.K_STAGE,
                            org.navkit.geoassist.CaptureReport.S_PENDING)
                    .putBoolean(org.navkit.geoassist.CaptureReport.K_CAPTURED, cloudDone)
                    .putLong(org.navkit.geoassist.CaptureReport.K_AT, System.currentTimeMillis())
                    .commit()
        } catch (ignored: Throwable) {
        }
    }

    /**
     * 把高德拉到前台：进程没起来就是干净的一次启动（冷启动会直接进入采集），
     * 进程还活着则由 CaptureGate.applyRecaptureRequest 在 onResume 写下采集标记
     * 并提示用户「关掉高德再打开一次」。
     *
     * <p>直接 startActivity 在部分 ROM（HyperOS 等）会被「链式启动 / 后台弹出界面」
     * 的 ConfirmStartActivity 确认框拦一道，所以同时排一个几秒后的系统闹钟拉起启动页，
     * 和内置版 CaptureGate.restartHost 用的是同一招。
     */
    /**
     * root 直启：su -c am start 是 shell 身份，不受 HyperOS「链式启动 /
     * 后台弹出界面」那个 ConfirmStartActivity 确认框拦截。真机上之前的
     * startActivity 全被那个框吃掉，用户看到的就是「点了抓取，什么都没发生」。
     */
    // sRootLaunch（-1 未知 / 0 不可用 / 1 可用）见 companion object

    private fun launchHostByRoot(): Boolean {
        if (sRootLaunch == 0) return false
        try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c",
                    "am force-stop com.autonavi.minimap && sleep 0.4 && am start -n com.autonavi.minimap/com.autonavi.map.activity.SplashActivity"))
            val done = p.waitFor(8, java.util.concurrent.TimeUnit.SECONDS)
            val rc = if (done) p.exitValue() else -1
            if (!done) try {
                p.destroy()
            } catch (ignored: Throwable) {
            }
            if (rc == 0) {
                sRootLaunch = 1
                org.navkit.geoassist.SafeLog.i(org.navkit.geoassist.MainHook.TAG,
                        "event=cloud_launch root ok")
                return true
            }
            if (rc == 1) sRootLaunch = 0
            org.navkit.geoassist.SafeLog.w(org.navkit.geoassist.MainHook.TAG,
                    "event=cloud_launch root failed rc=" + rc)
        } catch (t: Throwable) {
            sRootLaunch = 0
            org.navkit.geoassist.SafeLog.w(org.navkit.geoassist.MainHook.TAG,
                    "event=cloud_launch root failed " + t)
        }
        return false
    }

    private fun launchHost() {
        try {
            if (launchHostByRoot()) return
            val i = packageManager.getLaunchIntentForPackage("com.autonavi.minimap")
            if (i == null) {
                toast("没找到高德地图，请手动打开一次")
                org.navkit.geoassist.SafeLog.w(org.navkit.geoassist.MainHook.TAG, "event=cloud_launch no_launch_intent")
                return
            }
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                    or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
            try {
                startActivity(i)
                org.navkit.geoassist.SafeLog.i(org.navkit.geoassist.MainHook.TAG, "event=cloud_launch direct ok")
            } catch (t: Throwable) {
                org.navkit.geoassist.SafeLog.w(org.navkit.geoassist.MainHook.TAG, "event=cloud_launch direct failed " + t)
            }
            try {
                var flags = android.app.PendingIntent.FLAG_CANCEL_CURRENT
                if (android.os.Build.VERSION.SDK_INT >= 23) flags = flags or android.app.PendingIntent.FLAG_IMMUTABLE
                val pi = android.app.PendingIntent.getActivity(this, 0x4D43, i, flags)
                val am = getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager
                if (am != null) {
                    val at = System.currentTimeMillis() + 2500L
                    try {
                        if (android.os.Build.VERSION.SDK_INT >= 23) {
                            am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi)
                        } else {
                            am.set(android.app.AlarmManager.RTC_WAKEUP, at, pi)
                        }
                    } catch (tt: Throwable) {
                        am.set(android.app.AlarmManager.RTC_WAKEUP, at, pi)
                    }
                    org.navkit.geoassist.SafeLog.i(org.navkit.geoassist.MainHook.TAG, "event=cloud_launch alarm_at=+2500ms")
                }
            } catch (t: Throwable) {
                org.navkit.geoassist.SafeLog.w(org.navkit.geoassist.MainHook.TAG, "event=cloud_launch alarm failed " + t)
            }
        } catch (t: Throwable) {
            toast("打开高德失败：" + t.message)
        }
    }

    private fun startCloudCapture() {
        try {
            val isEmbedded = embedded()
            val amapVer = installedVersion("com.autonavi.minimap")
            if (!isEmbedded && amapVer == null) {
                glassDialog("仅支持抓取高德地图",
                        "当前未在本机检测到 高德地图（com.autonavi.minimap）。\n\n" +
                                "• 本功能抓取的 APK：高德地图（官方原版 APK 或高德免 Root 内置版 APK）；\n" +
                                "• 本功能抓取的内容：高德服务端下发的首页工具宫格图标、金刚位、家/公司通勤栏与卡片配置基线，防止净化后工具图标空白或宫格缺格；\n" +
                                "• 百度地图、腾讯地图无需执行此抓取。",
                        "知道了", null, null, null, null, null)
                return
            }
            val done = cloudDone
            val targetApk = if (isEmbedded) {
                "高德地图免 Root 内置版 APK（com.autonavi.minimap" +
                        (if (amapVer != null) " v$amapVer" else "") + "）"
            } else {
                "手机上已安装的高德地图官方原版 APK（com.autonavi.minimap" +
                        (if (amapVer != null) " v$amapVer" else "") + "）"
            }
            val headNote = if (done) {
                "已抓取当前版本基线" +
                        (if (cloudFileCount > 0) "（" + cloudFileCount + " 个配置文件" else "（") +
                        (if (cloudAt > 0L) " · " + timeText(cloudAt) else "") + "）。如需因更新版本或宫格缺图标而重抓：\n\n"
            } else {
                ""
            }
            val stepNote = if (isEmbedded) {
                "点「开始抓取」后会暂关净化并自动重启高德，请依次点开 ① 首页 → ② 搜索框 → ③「我的」页并停留约 15~20 秒，抓完自动提示重启恢复净化。"
            } else {
                "点「开始抓取」后将自动打开高德并以纯官方状态运行一次（如有 Root 权限会自动强停冷启动；否则请划掉高德后台重开一次）。" +
                        "请依次点开 ① 首页 → ② 搜索框 → ③「我的」页并停留约 15~20 秒，抓完后高德会自动重启恢复净化。"
            }
            val message = headNote +
                    "【抓取的 APK】" + targetApk + "；百度地图、腾讯地图无需抓取。\n" +
                    "【抓取的功能】只读备份高德服务端下发的首页工具宫格图标、金刚位、家/公司通勤栏、底栏及卡片原始配置（不上传任何账号或位置隐私），" +
                    "避免精简后工具无图标、宫格缺格或家/公司栏消失。\n" +
                    "【操作步骤】" + stepNote
            glassDialog(if (done) "重新抓取高德基线数据？" else "高德基线数据抓取说明", message,
                    if (done) "重新抓取" else "开始抓取",
                    Runnable { doStartCloudCapture(isEmbedded) },
                    null, null, "取消", null)
        } catch (t: Throwable) {
            toast("操作失败：" + t.message)
        }
    }

    private fun doStartCloudCapture(isEmbedded: Boolean) {
        try {
            // 记下起点：成功回执要打 event=capture_done ms=…，没有起点这个字段永远是 0。
            captureAskedAt = System.currentTimeMillis()
            // 抓取期间用户基本都在高德里，结果只能靠通知栏送达 —— 顺手把权限要了。
            // 不申请的话 Android 13+ 会静默丢掉 notify()，用户又变成「抓完了也没提示」。
            ensureNotifyPermission()
            if (isEmbedded) {
                if (!CaptureGate.setCaptureMode(this, true)) {
                    toast("写入采集标记失败，请检查存储权限")
                    return
                }
                toast("正在重启高德，请稍候…")
                CaptureGate.restartHost(this)
                return
            }
            toast("正在请求抓取云数据…")
            Thread(Runnable {
                var result = false
                var error: String? = null
                try {
                    result = org.navkit.geoassist.Baseline.requestRecapture()
                } catch (t: Throwable) {
                    error = t.message.toString()
                }
                val ok = result
                val err = error
                if (err != null) {
                    runOnUiThread(Runnable { toast("请求失败：" + err) })
                    return@Runnable
                }
                runOnUiThread(Runnable {
                    if (ok) {
                        // 本地先记成「已请求」，宿主真正抓完会用广播把这一行改成「已抓取 N 项」。
                        markCapturePending()
                        cloudPending = true
                        cloudError = null
                        cloudStateKnown = true
                        refreshDiagRows()
                        toast("已请求抓取 · 正在打开高德，若弹出“允许启动”请点允许")
                        launchHost()
                    } else {
                        val why = org.navkit.geoassist.Baseline.lastRequestError()
                        toast("请求失败：" + (if (why == null) "框架服务未连接" else why))
                    }
                })
            }, "nk-cloud-request").start()
        } catch (t: Throwable) {
            toast("操作失败：" + t.message)
        }
    }

    /**
     * Android 13+ 的通知权限（POST_NOTIFICATIONS）。
     *
     * <p>为什么在「开始抓取」这一刻要：后台抓取完成时设置页一定不在前台，通知栏是唯一
     * 还能看见「抓完了」的通道；没授权时 notify() 会被系统静默丢弃 —— 用户看到
     * 的仍然是「抓完没反应」。在用户主动点抓取的瞬间申请，上下文最自然，也不会一启动
     * 就弹权限框。已授权 / 低版本直接返回。
     */
    private fun ensureNotifyPermission() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 33) return
            if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return
            }
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 0x4D43)
            android.util.Log.i("NKCapture", "event=capture_notify_permission_requested")
        } catch (t: Throwable) {
            // 申请失败不算错误：提示会退回 Toast，抓取本身一点不受影响。
            android.util.Log.w("NKCapture", "event=capture_notify_permission_fail err=" + t)
        }
    }

    private var liveActivitySwitch: GlassSwitch? = null
    private var liveActivityModeSub: TextView? = null
    private var liveActivityStyleSub: TextView? = null
    private var liveActivityStyleDesc: TextView? = null
    private val liveActivityStylePills: MutableMap<Int, TextView> = LinkedHashMap()
    private var liveActivityCapsSub: TextView? = null
    private var nativeSenderRow: View? = null
    private var nativeSenderSub: TextView? = null
    private val nativeSenders = arrayOf("由地图应用发送（默认）", "由模块发送（状态栏胶囊）")

    private fun buildLiveActivityCard(): LinearLayout {
        val card = newSurfaceCard()

        // 1) 启用开关
        val toggleRow = newCardRow(true)
        val toggleTexts = skin!!.rowText("开启实况活动通知", "导航中自动增强小米超级岛、OPPO 流体云与 Android 原生实况")
        toggleRow.addView(toggleTexts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(Skin.S2.toFloat())
        })
        val sw = makeSwitch()
        sw.setLabel("开启实况活动通知")
        sw.setChecked(LiveActivityConfig.readEnabled(embeddedHost), false)
        sw.setOnCheckedChange(object : GlassSwitch.OnCheckedChange {
            override fun onCheckedChanged(view: GlassSwitch, next: Boolean) {
                val ok = LiveActivityConfig.writeEnabled(embeddedHost, next)
                if (!ok) {
                    view.setChecked(!next, true)
                    Toast.makeText(this@MainActivity, "LSPosed 服务未连接，请稍后重试", Toast.LENGTH_SHORT).show()
                } else {
                    refreshLiveActivityUi()
                }
            }
        })
        liveActivitySwitch = sw
        toggleRow.addView(sw, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        toggleRow.setOnClickListener { sw.performClick() }
        card.addView(toggleRow)

        // 2) 平台模式选择器（0..4）
        val modeRow = newCardRow(true)
        val modeCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        modeCol.addView(skin!!.rowTitle("实况通知平台模式"))
        val modeSub = skin!!.caption("").apply {
            setTextColor(skin!!.accent)
        }
        liveActivityModeSub = modeSub
        modeCol.addView(modeSub, withTop(skin!!, 2))
        modeRow.addView(modeCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        modeRow.addView(Icon(this, Icon.CHEVRON, skin!!.text3), fixed(skin!!, 16, 16))
        modeRow.setOnClickListener { showLiveActivityModeDialog() }
        card.addView(modeRow)

        // 2b) 灵动岛视觉样式选择器（Root 三选一：接力 / 深午夜蓝 5 段卡 / 多段进度条；内置版二选一）
        val styleRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                dp(HyperDesign.ROW_PAD.toFloat()),
                dp(ROW_PAD_V_TALL.toFloat()),
                dp(HyperDesign.ROW_PAD.toFloat()),
                dp(ROW_PAD_V_TALL.toFloat())
            )
        }
        val styleHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        styleHead.addView(
            skin!!.rowTitle("灵动岛样式"),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val styleSub = skin!!.caption("").apply {
            setTextColor(skin!!.accent)
        }
        liveActivityStyleSub = styleSub
        styleHead.addView(
            styleSub,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        styleRow.addView(styleHead, skin!!.matchWrap())

        val styleStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val stripBg = GradientDrawable().apply {
                setColor(cTrackOff())
                cornerRadius = dp(12f).toFloat()
            }
            background = stripBg
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        liveActivityStylePills.clear()
        val styleChoices = if (embedded()) {
            listOf(
                LiveActivityConfig.STYLE_RELAY to "接力（推荐）",
                LiveActivityConfig.STYLE_PROGRESS to "多段进度条"
            )
        } else {
            listOf(
                LiveActivityConfig.STYLE_RELAY to "接力（推荐）",
                LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE to "深午夜蓝 5 段卡",
                LiveActivityConfig.STYLE_PROGRESS to "多段进度条"
            )
        }
        for ((idx, pair) in styleChoices.withIndex()) {
            val (styleId, pillLabel) = pair
            val pill = TextView(this).apply {
                text = pillLabel
                textSize = 12.5f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(6), dp(8), dp(6), dp(8))
                setOnClickListener {
                    if (!LiveActivityConfig.writeIslandStyle(this@MainActivity, styleId)) {
                        toast("样式未保存，请检查配置连接后重试")
                        return@setOnClickListener
                    }
                    updateLiveActivityStyleSelector(styleId)
                    refreshLiveActivityUi()
                    toast("已切换灵动岛样式：${LiveActivityConfig.styleLabel(styleId)}")
                }
            }
            UiKit.pressable(pill, 0.96f)
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx > 0) leftMargin = dp(4)
            }
            styleStrip.addView(pill, lp)
            liveActivityStylePills[styleId] = pill
        }
        styleRow.addView(styleStrip, withTop(skin!!, 8))

        val styleDesc = skin!!.caption("").apply {
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        liveActivityStyleDesc = styleDesc
        styleRow.addView(styleDesc, withTop(skin!!, 6))
        card.addView(styleRow)

        if (!embedded() && android.os.Build.VERSION.SDK_INT >= 36) {
            val row = newCardRow(true)
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(skin!!.rowTitle("原生实况通知方式"))
            val sub = skin!!.caption("").apply { setTextColor(skin!!.accent) }
            nativeSenderSub = sub
            col.addView(sub, withTop(skin!!, 2))
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Icon(this, Icon.CHEVRON, skin!!.text3), fixed(skin!!, 16, 16))
            row.setOnClickListener {
                AlertDialog.Builder(this).setTitle("原生实况通知方式")
                    .setSingleChoiceItems(nativeSenders, if (LiveActivityConfig.moduleSender()) 1 else 0) { dlg, i ->
                        if (LiveActivityConfig.writeModuleSender(i == 1)) {
                            if (i == 1) ensureNotifyPermission()
                            refreshLiveActivityUi()
                        } else toast("LSPosed 服务未连接，请稍后重试")
                        dlg.dismiss()
                    }.setNegativeButton("取消", null).show()
            }
            nativeSenderRow = row
            card.addView(row)
        }

        // 3) 能力状态说明
        val capsRow = newCardRow(true)
        capsRow.isClickable = false
        val capsCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        capsCol.addView(skin!!.rowTitle("设备实况能力检测"))
        val capsSub = skin!!.caption("").apply {
            maxLines = 4
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        liveActivityCapsSub = capsSub
        capsCol.addView(capsSub, withTop(skin!!, 2))
        capsRow.addView(capsCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (LiveActivityPlatform.nativeSurface() != null) {
            capsRow.setOnClickListener {
                val pkg = embeddedHost ?: packageName
                val action = runCatching {
                    android.provider.Settings::class.java.getField("ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS")
                        .get(null) as String
                }.getOrDefault(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                val settings = Intent(action).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, pkg)
                try {
                    startActivity(settings)
                } catch (_: android.content.ActivityNotFoundException) {
                    runCatching {
                        startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, pkg))
                    }
                }
            }
        }
        card.addView(capsRow)

        // 4) 发送测试实况通知
        val testRow = newCardRow(true)
        val testCol = skin!!.rowText("发送测试实况通知", "验证超级岛 / 流体云 / 原生 Live Updates 样式与系统支持情况")
        testRow.addView(testCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        testRow.addView(Icon(this, Icon.CHEVRON, skin!!.text3), fixed(skin!!, 16, 16))
        testRow.setOnClickListener {
            ensureNotifyPermission()
            try {
                val res = LiveActivityPublisher.postTestNotification(this@MainActivity)
                toast(res.message)
                refreshLiveActivityUi(res.message)
            } catch (t: Throwable) {
                toast("发送测试实况通知失败：" + (t.message ?: t.javaClass.simpleName))
            }
        }
        card.addView(testRow)

        refreshLiveActivityUi()
        return card
    }

    private fun showLiveActivityModeDialog() {
        LivePlatformSelector.show(this, dark, LiveActivityConfig.readPlatform(embeddedHost)) { mode ->
            if (LiveActivityConfig.writePlatform(embeddedHost, mode)) {
                refreshLiveActivityUi()
            } else {
                toast("LSPosed 服务未连接，请稍后重试")
            }
        }
    }

    private fun updateLiveActivityStyleSelector(activeStyle: Int) {
        val norm = LiveActivityConfig.normalizeStyle(activeStyle)
        val effective = if (embedded() && norm == LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE) {
            LiveActivityConfig.STYLE_RELAY
        } else {
            norm
        }
        liveActivityStyleSub?.text = LiveActivityConfig.styleLabel(effective)
        liveActivityStyleDesc?.text = LiveActivityConfig.styleDescription(effective)
        for ((styleId, pill) in liveActivityStylePills) {
            val selected = styleId == effective
            val pillBg = GradientDrawable().apply {
                cornerRadius = dp(9.5f).toFloat()
                if (selected) {
                    setColor(
                        if (styleId == LiveActivityConfig.STYLE_RELAY) {
                            if (dark) 0xFF3E3060.toInt() else 0xFFECE4FF.toInt()
                        } else {
                            if (dark) HyperDesign.alpha(skin!!.accent, 0.28f) else skin!!.surface
                        }
                    )
                    if (styleId == LiveActivityConfig.STYLE_RELAY) {
                        setStroke(dp(1f), 0xFFC4ABFF.toInt())
                    } else if (!dark) {
                        setStroke(dp(1f), HyperDesign.alpha(skin!!.accent, 0.35f))
                    }
                } else {
                    setColor(0x00000000)
                }
            }
            pill.background = UiKit.ripple(cRipple(), pillBg, dp(9.5f).toFloat())
            pill.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            pill.setTextColor(
                when {
                    selected && styleId == LiveActivityConfig.STYLE_RELAY ->
                        if (dark) 0xFFE5DAFF.toInt() else 0xFF4A2599.toInt()
                    selected -> skin!!.accent
                    else -> cTxS()
                }
            )
        }
    }

    private fun refreshLiveActivityUi(extraStatus: String? = null) {
        try {
            if (!embedded()) {
                IslandCapability.registerPongReceiver(this)
                IslandCapability.sendHookPing(this)
            }
            val enabled = LiveActivityConfig.readEnabled(embeddedHost)
            liveActivitySwitch?.setChecked(enabled, false)
            val mode = LiveActivityConfig.normalizePlatform(LiveActivityConfig.readPlatform(embeddedHost))
            liveActivityModeSub?.text = LiveActivityConfig.platformLabel(mode)
            val islandStyle = LiveActivityConfig.readIslandStyle(embeddedHost)
            updateLiveActivityStyleSelector(islandStyle)
            val caps = LiveActivityPlatform.probeCapabilities(this, embeddedHost, mode)
            val capSnap = IslandCapability.probe(this, embeddedHost, embedded(), hostAuthorizedHyperOs = !embedded())
            if (!embedded() && capSnap.vendor == IslandCapability.Vendor.COLOROS) {
                LiveActivityConfig.writeColorOsSysUiHookBoot(this, capSnap.colorOsSystemUiHookActive)
            }
            val activeRoute = LiveActivityPlatform.resolveRouteFromSnapshot(capSnap, mode, hostAuthorizedHyperOs = !embedded())
            val routeSummary = when (activeRoute) {
                IslandCapability.RenderRoute.HYPEROS_CUSTOM_RV ->
                    if (capSnap.hyperSystemUiHookActive) "超级岛自定义展开卡（SystemUI 钩子已就绪）"
                    else "超级岛自定义展开卡（国际版原生通道）"
                IslandCapability.RenderRoute.HYPEROS_TEMPLATE_V2 ->
                    if (capSnap.vendor == IslandCapability.Vendor.HYPEROS && !embedded() && !capSnap.hyperSystemUiHookActive)
                        "超级岛原生模板（勾选系统界面作用域可启用自定义大卡）"
                    else "超级岛原生模板"
                IslandCapability.RenderRoute.COLOROS_ROOT_FLUID_CLOUD ->
                    if (capSnap.colorOsCustomViewReady) "ColorOS 流体云自定义卡片（SystemUI 钩子已就绪）"
                    else "ColorOS 流体云增强通道（SystemUI 钩子已连接）"
                IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE ->
                    "Android 原生实况"
                IslandCapability.RenderRoute.NATIVE_CUSTOM_REMOTE_VIEWS ->
                    "原生通知自定义卡片（无悬浮窗）"
                IslandCapability.RenderRoute.STANDARD_RICH_NOTIFICATION ->
                    "标准通知栏增强"
                null -> "已关闭"
            }
            val summary = if (extraStatus.isNullOrEmpty()) {
                if (enabled) routeSummary else "实况通知已关闭"
            } else {
                "$extraStatus\n$routeSummary"
            }
            val native = caps.resolvedStrategy == LiveActivityPlatform.Strategy.ANDROID_NATIVE
            nativeSenderRow?.visibility = if (native) View.VISIBLE else View.GONE
            val relay = nativeSenderRow != null && native && LiveActivityConfig.moduleSender()
            nativeSenderSub?.text = nativeSenders[if (relay) 1 else 0]
            val moduleActive = !embedded() && enabled && (relay ||
                activeRoute == IslandCapability.RenderRoute.HYPEROS_CUSTOM_RV ||
                activeRoute == IslandCapability.RenderRoute.COLOROS_ROOT_FLUID_CLOUD ||
                activeRoute == IslandCapability.RenderRoute.NATIVE_CUSTOM_REMOTE_VIEWS)
            if (!embedded() && (!enabled || !moduleActive) && nativeSenderSub?.tag == true)
                ModuleLiveUpdate.cancelAll(this)
            nativeSenderSub?.tag = moduleActive
            val nativeSurface = caps.nativeSurface
            liveActivityCapsSub?.text = if (nativeSurface != null && extraStatus.isNullOrEmpty()) {
                when {
                    nativeSenderRow != null && !relay -> "$nativeSurface · $routeSummary（可切换为由模块发送）"
                    !caps.nativePromotedSupported -> "$nativeSurface · 点此打开系统通知设置，允许实时动态。"
                    else -> "$nativeSurface · $routeSummary"
                }
            } else if (nativeSenderRow != null && native && extraStatus.isNullOrEmpty()) {
                when {
                    !relay -> "$routeSummary · 使用地图原通知，胶囊取决于地图的实时动态权限。"
                    !caps.nativePromotedSupported -> "$routeSummary · 请在系统设置中允许模块发送通知和实时动态。"
                    else -> "$routeSummary · 模块显示导航胶囊，点通知返回地图。"
                }
            } else summary
        } catch (_: Throwable) {
        }
    }

    /** 运行日志入口：模块版异步抓取宿主/框架 logcat + 跨端诊断摘要；内置版也附带完整诊断头。 */
    private fun showLogDialog() {
        val appCtx = applicationContext ?: this@MainActivity
        var count = 0
        try {
            count = CaptureLog.recentCount()
        } catch (ignored: Throwable) {
        }
        toast(if (embedded()) "正在整理诊断日志…" else "正在读取宿主与框架日志…")
        Thread(Runnable {
            val hostLogcat = try {
                CaptureLog.fetchHostLogcat(if (embedded()) 250 else 500)
            } catch (t: Throwable) {
                CaptureLog.note(android.util.Log.WARN, "NKApp", "event=fetch_logcat_fail err=${t.javaClass.simpleName}:${t.message}")
                android.util.Log.w("NKApp", "event=fetch_logcat_fail", t)
                ""
            }
            val header = try {
                buildDiagnosticHeader(appCtx)
            } catch (t: Throwable) {
                CaptureLog.note(android.util.Log.WARN, "NKApp", "event=diag_header_fail err=${t.javaClass.simpleName}:${t.message}")
                android.util.Log.w("NKApp", "event=diag_header_fail", t)
                "[诊断摘要构建失败: ${t.javaClass.simpleName}: ${t.message}]"
            }
            val fullReport = try {
                CaptureLog.buildDiagnosticsText(header, hostLogcat, 400)
            } catch (t: Throwable) {
                CaptureLog.note(android.util.Log.WARN, "NKApp", "event=diag_build_fail err=${t.javaClass.simpleName}:${t.message}")
                android.util.Log.w("NKApp", "event=diag_build_fail", t)
                header + "\n\n" + hostLogcat
            }
            runOnUiThread(Runnable {
                if (isFinishing || isDestroyed) return@Runnable
                showLogSheet(fullReport, header, hostLogcat, count)
            })
        }, "nk-host-log").start()
    }

    private fun buildDiagnosticHeader(ctx: Context): String {
        val sb = StringBuilder(4096)

        // [1. 环境与框架状态]
        sb.append("[1. 环境与框架状态]\n")
        sb.append("module=").append(Version.NAME).append(" (").append(Version.CODE).append(")\n")
        sb.append("process_mode=").append(if (embedded()) "embedded host=$embeddedHost" else "module pkg=$packageName").append('\n')
        sb.append("device=").append(android.os.Build.MANUFACTURER).append(' ')
            .append(android.os.Build.MODEL)
            .append(" brand=").append(android.os.Build.BRAND)
            .append(" rom=").append(android.os.Build.DISPLAY)
            .append(" android=").append(android.os.Build.VERSION.RELEASE)
            .append(" sdk=").append(android.os.Build.VERSION.SDK_INT).append('\n')
        val fw = org.navkit.core.App.frameworkStatus()
        sb.append("framework_connected=").append(fw.connected)
            .append(" loaded=").append(fw.loaded)
            .append(" label=").append(fw.frameworkLabel())
            .append(" api=").append(fw.apiVersion)
            .append(" scope_known=").append(fw.scopeKnown)
            .append(" scope=").append(fw.scope)
        if (fw.scopeError.isNotEmpty()) sb.append(" scope_error=").append(fw.scopeError)
        sb.append('\n')
        try {
            val liveEnabled = LiveActivityConfig.readEnabled(embeddedHost)
            val liveMode = LiveActivityConfig.readPlatform(embeddedHost)
            val liveStyle = LiveActivityConfig.readIslandStyle(embeddedHost)
            val caps = LiveActivityPlatform.probeCapabilities(ctx, embeddedHost, liveMode)
            sb.append("live_activity: enabled=").append(liveEnabled)
                .append(" mode=").append(liveMode)
                .append(" (").append(LiveActivityConfig.platformLabel(liveMode)).append(")")
                .append(" style=").append(liveStyle)
                .append(" (").append(LiveActivityConfig.styleLabel(liveStyle)).append(")")
                .append(" | ").append(caps.summaryText()).append('\n')
        } catch (t: Throwable) {
            sb.append("live_activity: probe_err=").append(t.javaClass.simpleName).append('\n')
        }
        sb.append('\n')

        // [2. 宿主地图安装与签名诊断]
        sb.append("[2. 宿主地图安装与签名诊断]\n")
        val hosts = arrayOf(
            Pair(MainHook.PKG_AMAP, "高德地图"),
            Pair(MainHook.PKG_BMAP, "百度地图"),
            Pair(MainHook.PKG_TMAP, "腾讯地图")
        )
        for ((pkg, label) in hosts) {
            sb.append(pkg).append(" (").append(label).append("): ")
                .append(describeHostPackage(ctx, pkg)).append('\n')
        }
        try {
            val cr = ctx.getSharedPreferences(org.navkit.geoassist.CaptureReport.P, Context.MODE_PRIVATE)
            sb.append("amap_capture_report: known=").append(cr.getBoolean(org.navkit.geoassist.CaptureReport.K_KNOWN, false))
                .append(" stage=").append(cr.getString(org.navkit.geoassist.CaptureReport.K_STAGE, "-"))
                .append(" captured=").append(cr.getBoolean(org.navkit.geoassist.CaptureReport.K_CAPTURED, false))
                .append(" files=").append(cr.getInt(org.navkit.geoassist.CaptureReport.K_FILES, 0))
                .append(" ver=").append(cr.getString(org.navkit.geoassist.CaptureReport.K_VERSION, "-"))
                .append(" err=").append(cr.getString(org.navkit.geoassist.CaptureReport.K_ERROR, "-"))
                .append('\n')
        } catch (t: Throwable) {
            sb.append("amap_capture_report: err=").append(t.javaClass.simpleName).append('\n')
        }
        try {
            val localSdk = LearnedProvider.readLocal(ctx).size
            val totalSdk = SdkAutoBlock.learnedListForApp().size
            sb.append("amap_learned_sdk: local=").append(localSdk).append(" total=").append(totalSdk).append('\n')
        } catch (t: Throwable) {
            sb.append("amap_learned_sdk: err=").append(t.javaClass.simpleName).append('\n')
        }
        try {
            val br = ctx.getSharedPreferences(org.navkit.bgeo.ReportReceiver.P, Context.MODE_PRIVATE)
            sb.append("bgeo_report: stage=").append(br.getString("stage", "-"))
                .append(" count=").append(br.getInt("count", 0))
                .append(" hook_ts=").append(br.getLong("hook_ts", 0L))
                .append(" scan_ts=").append(br.getLong("scan_ts", 0L))
                .append(" detail=").append(br.getString("detail", "-"))
                .append('\n')
        } catch (t: Throwable) {
            sb.append("bgeo_report: err=").append(t.javaClass.simpleName).append('\n')
        }
        try {
            val tr = ctx.getSharedPreferences(org.navkit.tgeo.ReportReceiver.P, Context.MODE_PRIVATE)
            val catCount = org.navkit.tgeo.ReportReceiver.catalog(ctx)?.getOrNull(0)?.size ?: 0
            sb.append("tgeo_report: stage=").append(tr.getString("stage", "-"))
                .append(" count=").append(tr.getInt("count", 0))
                .append(" hook_ts=").append(tr.getLong("hook_ts", 0L))
                .append(" scan_ts=").append(tr.getLong("scan_ts", 0L))
                .append(" catalog=").append(catCount)
                .append(" detail=").append(tr.getString("detail", "-"))
                .append('\n')
        } catch (t: Throwable) {
            sb.append("tgeo_report: err=").append(t.javaClass.simpleName).append('\n')
        }
        sb.append('\n')

        // [3. 当前配置摘要]
        sb.append("[3. 当前配置摘要]\n")
        val svc = App.svc()
        sb.append("service_bound=").append(svc != null)
            .append(" defaults_rev=").append(org.navkit.core.App.defaultsRevision()).append('\n')
        appendPrefsSummary(sb, ctx, "amap", Config.PREF_GROUP, "nk_local_prefs", svc) { k -> Config.defaultVisible(k) }
        appendPrefsSummary(sb, ctx, "baidu", org.navkit.bgeo.Cfg.GROUP, org.navkit.bgeo.Cfg.GROUP, svc) { k -> org.navkit.bgeo.Spec.defaultVisible(k) }
        appendPrefsSummary(sb, ctx, "tmap", org.navkit.tgeo.Cfg.GROUP, org.navkit.tgeo.Cfg.GROUP, svc) { k -> org.navkit.tgeo.Spec.defaultVisible(k) }
        return sb.toString().trim()
    }

    private fun describeHostPackage(ctx: Context, pkg: String): String {
        return try {
            val pm = ctx.packageManager
            val flags = if (android.os.Build.VERSION.SDK_INT >= 28) {
                android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION")
                android.content.pm.PackageManager.GET_SIGNATURES
            }
            val pi = pm.getPackageInfo(pkg, flags)
            val vName = pi.versionName ?: "?"
            val vCode = if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
            val apkPath = pi.applicationInfo?.sourceDir
            var isLspatch = false
            if (!apkPath.isNullOrEmpty()) {
                try {
                    java.util.zip.ZipFile(apkPath).use { z ->
                        isLspatch = z.getEntry("assets/lspatch/config.json") != null
                    }
                } catch (_: Throwable) {
                }
            }
            var rawSig: ByteArray? = null
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                val si = pi.signingInfo
                if (si != null) {
                    val arr = si.apkContentsSigners ?: si.signingCertificateHistory
                    if (arr != null && arr.isNotEmpty()) rawSig = arr[0].toByteArray()
                }
            }
            if (rawSig == null) {
                @Suppress("DEPRECATION")
                val arr = pi.signatures
                if (arr != null && arr.isNotEmpty()) rawSig = arr[0].toByteArray()
            }
            var sigHash = "-"
            var dn = "-"
            if (rawSig != null) {
                try {
                    val d = java.security.MessageDigest.getInstance("SHA-256").digest(rawSig)
                    val hex = StringBuilder(16)
                    for (i in 0 until minOf(8, d.size)) {
                        val b = d[i].toInt() and 0xff
                        if (b < 16) hex.append('0')
                        hex.append(Integer.toHexString(b))
                    }
                    sigHash = hex.toString()
                } catch (_: Throwable) {
                }
                try {
                    val cert = java.security.cert.CertificateFactory.getInstance("X.509")
                        .generateCertificate(java.io.ByteArrayInputStream(rawSig)) as java.security.cert.X509Certificate
                    dn = cert.subjectX500Principal.name
                } catch (_: Throwable) {
                    dn = "?"
                }
            }
            "v$vName ($vCode) embedded=$isLspatch sig=$sigHash dn=\"$dn\""
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            "not_installed"
        } catch (t: Throwable) {
            "err=${t.javaClass.simpleName}:${t.message}"
        }
    }

    private inline fun appendPrefsSummary(
        sb: StringBuilder,
        ctx: Context,
        label: String,
        remoteGroup: String,
        localGroup: String,
        svc: io.github.libxposed.service.XposedService?,
        defaultOf: (String) -> Boolean
    ) {
        try {
            val map: Map<String, *>? = if (embedded()) {
                if (embeddedHost == null || LiveActivityConfig.prefGroupForPkg(embeddedHost, true) == localGroup) {
                    ctx.getSharedPreferences(localGroup, Context.MODE_PRIVATE).all
                } else null
            } else {
                svc?.getRemotePreferences(remoteGroup)?.all
            }
            if (map == null) {
                sb.append("  ").append(label).append(": unavailable\n")
                return
            }
            val overrides = ArrayList<String>()
            val notable = ArrayList<String>()
            for ((k, v) in java.util.TreeMap(map)) {
                if (k == "_defaults_applied" || k == "_defaults_rev" || k == "debug_log" ||
                    k == "mine_apply" ||
                    k == LiveActivityConfig.K_LIVE_ACTIVITY_ENABLED ||
                    k == LiveActivityConfig.K_LIVE_ACTIVITY_PLATFORM ||
                    k == LiveActivityConfig.KEY_ISLAND_STYLE
                ) {
                    notable.add("$k=$v")
                } else if (v is Boolean && !k.startsWith("tool_") && v != defaultOf(k)) {
                    if (overrides.size < 30) overrides.add("$k=$v")
                }
            }
            sb.append("  ").append(label).append(" (keys=").append(map.size).append("): ")
                .append(if (notable.isEmpty()) "(no key flags)" else notable.joinToString(", "))
                .append('\n')
            if (overrides.isNotEmpty()) {
                sb.append("    non_default: ").append(overrides.joinToString(", ")).append('\n')
            }
        } catch (t: Throwable) {
            sb.append("  ").append(label).append(": err=").append(t.javaClass.simpleName).append('\n')
        }
    }

    /** 日志弹层：等宽只读文本 + 复制 / 导出 txt。 */
    private fun showLogSheet(fullReport: String, header: String, hostLogcat: String, count: Int) {
        val appCtx = applicationContext ?: this@MainActivity
        if (isFinishing || isDestroyed) return
        try {
            val content = if (fullReport.isNotEmpty()) {
                fullReport
            } else if (embedded()) {
                "还没有日志事件。\n\n模块加载、hook 安装、巡航判定、抓取流程都会实时写进这里。"
            } else {
                "还没有日志事件。\n\n没能读到宿主日志（需要 root）。\n点下方「导出 txt」可导出当前诊断摘要。"
            }

            val dlg = AlertDialog.Builder(this).create()

            val box = LinearLayout(this)
            box.orientation = LinearLayout.VERTICAL
            box.background = skin!!.glassFor(box, GLASS_R.toFloat())
            box.setPadding(dp(18), dp(16), dp(18), dp(8))

            box.addView(text("运行日志与诊断", 17f, Typeface.BOLD, cTxP()))
            val subText = if (embedded()) {
                (if (count > 0) "宿主事件 $count 条" else "暂无宿主事件") + " · 含环境与实况诊断"
            } else {
                "含环境/签名/配置诊断 + 宿主 Logcat" + (if (count > 0) " · 模块事件 $count 条" else "")
            }
            val sub = text(subText, 11.5f, Typeface.NORMAL, cTxS())
            val subLp = skin!!.matchWrap()
            subLp.topMargin = dp(3)
            box.addView(sub, subLp)

            val tv = TextView(this)
            tv.text = content
            tv.setTextSize(10.5f)
            tv.setTypeface(Typeface.MONOSPACE)
            tv.setTextColor(cTxS())
            tv.setTextIsSelectable(true)
            tv.setLineSpacing(0f, 1.15f)
            tv.setPadding(dp(10), dp(10), dp(10), dp(10))
            tv.background = tintBg(if (dark) 0x1FFFFFFF else 0x0A000000)

            val sc = ScrollView(this)
            sc.isVerticalScrollBarEnabled = true
            sc.addView(tv, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val scLp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Math.min(dp(420), (resources.displayMetrics.heightPixels * 0.52f).toInt()))
            scLp.topMargin = dp(12)
            box.addView(sc, scLp)

            val btns = LinearLayout(this)
            btns.orientation = LinearLayout.HORIZONTAL
            btns.gravity = Gravity.RIGHT
            val btnLp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            btnLp.topMargin = dp(10)
            box.addView(btns, btnLp)

            btns.addView(sheetButton("复制", dlg, Runnable {
                try {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("NKDiag", content))
                    toast("已复制到剪贴板")
                } catch (t: Throwable) {
                    toast("复制失败：" + t.message)
                }
            }), btnMargin())

            btns.addView(sheetButton("导出 txt", dlg, Runnable {
                Thread(Runnable {
                    var path: String? = null
                    var errMsg: String? = null
                    try {
                        path = CaptureLog.dumpDiagnostics(appCtx, header, hostLogcat)
                    } catch (t: Throwable) {
                        errMsg = "${t.javaClass.simpleName}:${t.message ?: "err"}"
                        CaptureLog.note(android.util.Log.WARN, "NKApp", "event=diag_export_fail err=$errMsg")
                        android.util.Log.w("NKApp", "event=diag_export_fail", t)
                    }
                    val reason = errMsg ?: CaptureLog.lastPublishError()
                    if (path == null && !reason.isNullOrEmpty()) {
                        CaptureLog.note(android.util.Log.WARN, "NKApp", "event=diag_export_fail reason=$reason")
                        android.util.Log.w("NKApp", "event=diag_export_fail reason=$reason")
                    }
                    val msg = if (path != null) {
                        "已导出：$path"
                    } else {
                        "导出失败：" + (if (!reason.isNullOrEmpty()) reason else "请稍后重试")
                    }
                    android.os.Handler(android.os.Looper.getMainLooper()).post(Runnable {
                        try {
                            Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show()
                        } catch (t: Throwable) {
                            android.util.Log.w("NKApp", "event=diag_export_toast_fail", t)
                        }
                    })
                }, "nk-diag-export").start()
            }), btnMargin())

            btns.addView(sheetButton("关闭", dlg, null), btnMargin())

            dlg.setView(box)
            dlg.show()
            val w = dlg.getWindow()
            if (w != null) {
                w.setBackgroundDrawable(ColorDrawable(0x00000000))
                val lp = w.getAttributes()
                lp.dimAmount = 0.45f
                lp.width = Math.min(resources.displayMetrics.widthPixels - dp(40), dp(460))
                w.setAttributes(lp)
            }
        } catch (t: Throwable) {
            CaptureLog.note(android.util.Log.WARN, "NKApp", "event=show_log_sheet_fail err=${t.javaClass.simpleName}:${t.message}")
            android.util.Log.w("NKApp", "event=show_log_sheet_fail", t)
            android.os.Handler(android.os.Looper.getMainLooper()).post(Runnable {
                try {
                    Toast.makeText(appCtx, "打开日志失败：" + t.message, Toast.LENGTH_LONG).show()
                } catch (_: Throwable) {
                }
            })
        }
    }

    private fun btnMargin(): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.leftMargin = dp(8)
        return lp
    }

    private fun sheetButton(label: String, dlg: AlertDialog?, action: Runnable?): TextView {
        val b = text(label, 14f, Typeface.BOLD, cAccent())
        b.setPadding(dp(14), dp(10), dp(14), dp(10))
        b.background = ripple(if (dark) tintBg(HyperDesign.alpha(skin!!.accent, 0.20f)) else tintBg(HyperDesign.alpha(skin!!.accent, 0.12f)), HEAD_R.toFloat())
        b.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                action?.run()
                dlg?.dismiss()
            }
        })
        return b
    }

    /** 三格指标（版本 / 作用域 / 广告 SDK）：继续复用 refreshMetrics() 的刷新契约。 */
    private fun buildHomeMetrics() {
        if (metricRow == null) return
        metricRow!!.removeAllViews()
        metricRow!!.addView(homeMetric("版本"), weightLp(0))
        metricRow!!.addView(homeMetric("作用域"), weightLp(1))
        metricRow!!.addView(homeMetric("广告 SDK"), weightLp(2))
    }

    private fun homeMetric(label: String): View {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        val value = skin!!.text("—", 19f, Skin.BOLD, skin!!.text)
        value.isSingleLine = true
        value.ellipsize = android.text.TextUtils.TruncateAt.END
        box.addView(value)
        val name = skin!!.text(label, Skin.T_LABEL, Skin.REGULAR, skin!!.text2)
        val nlp = skin!!.matchWrap()
        nlp.topMargin = skin!!.dp(2f)
        box.addView(name, nlp)
        box.tag = value
        box.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                showStatusDetail()
            }
        })
        return box
    }

    private fun weightLp(index: Int): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        if (index > 0) lp.leftMargin = skin!!.dp(Skin.S4.toFloat())
        return lp
    }

    private fun appRow(pkg: String, label: String, vendor: Int): LinearLayout {
        val version = installedVersion(pkg)
        if (version == null) return appRowUninstalled(pkg, label, vendor)
        val row = newCardRow(true)
        row.addView(appIcon(pkg, label), fixedMargin(skin!!, 32, 32, 12))
        val count = when (vendor) { 0 -> bmapSwitches.size; 1 -> switches.size; else -> tmapSwitches.size }
        var summary = "v$version · $count 项开关"
        if (AmapEdition.PKG_AMAP == pkg) summary += " · " + AmapEdition.detect(this).label()
        row.addView(skin!!.rowText(label, summary), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Icon(this, Icon.CHEVRON, skin!!.text3), fixed(skin!!, 16, 16))
        row.setOnClickListener {
            selectApp(if (embedded()) 0 else vendor)
            showTab(TAB_CONFIG, true)
        }
        return row
    }

    /**
     * 未安装的地图：一行紧凑条目（44dp），不占 42dp 图标位、不画灰底单字。
     * 仍然可点 —— 进对应功能页能看到有哪些开关、推荐哪个版本，只是不再占一整坨。
     */
    private fun appRowUninstalled(pkg: String, label: String, vendor: Int): LinearLayout {
        val row = newCardRow(true)
        val icon = when (pkg) {
            "com.tencent.map" -> TencentIconAsset.drawable(this)
            "com.baidu.BaiduMap" -> BaiduIconAsset.drawable(this)
            "com.autonavi.minimap" -> AmapIconAsset.drawable(this)
            else -> null
        }
        val image = ImageView(this)
        image.setImageDrawable(icon)
        image.alpha = 0.6f
        UiKit.clipRounded(image, dp(8).toFloat())
        row.addView(image, fixedMargin(skin!!, 32, 32, 12))
        row.addView(skin!!.rowText(label, "未安装"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Icon(this, Icon.CHEVRON, skin!!.text3), fixed(skin!!, 16, 16))
        row.setOnClickListener { toast("$label 未安装") }
        return row
    }

    /** 模块当前验证过的目标版本（Version.TARGETS 是唯一事实源）。 */
    private fun recommendedVersion(pkg: String): String? {
        // Recommendation follows the build actually installed on this device: the module
        // is verified against that build, so showing a hard-coded version that differs
        // from the phone just makes the row look wrong.
        val installed = installedVersion(pkg)
        if (installed != null && installed.length > 0) return installed
        for (i in Version.TARGETS.indices) {
            if (Version.TARGETS[i][0] == pkg) return Version.TARGETS[i][2]
        }
        return null
    }

    /** 装了的应用用真实图标；取不到图标时用 accent 字标兜底（不再用灰底灰字）。未安装的行不走这里。 */
    private fun appIcon(pkg: String, label: String): View {
        val box = FrameLayout(this)
        var icon: Drawable? = null
        try {
            icon = packageManager.getApplicationIcon(pkg)
        } catch (ignored: Throwable) {
        }
        if (icon != null) {
            val image = ImageView(this)
            image.setImageDrawable(icon)
            image.scaleType = ImageView.ScaleType.FIT_CENTER
            box.addView(image, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        } else {
            // 字标兜底：accent 底 + 白字，看起来像有意设计，而不是灰底灰字的半成品
            val letter = skin!!.text(label.substring(0, 1), 16f, Skin.BOLD, skin!!.onAccent)
            letter.gravity = Gravity.CENTER
            box.background = skin!!.solid(skin!!.accent, 11f)
            box.addView(letter, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        UiKit.clipRounded(box, skin!!.dp(11f).toFloat())
        return box
    }

    private fun buildAuthorCard(): LinearLayout {
        val card = skin!!.listCard()
        val who = LinearLayout(this)
        who.orientation = LinearLayout.HORIZONTAL
        who.gravity = Gravity.CENTER_VERTICAL
        who.setPadding(skin!!.dp(Skin.S2.toFloat()), skin!!.dp(Skin.S2.toFloat()), skin!!.dp(Skin.S2.toFloat()), skin!!.dp(Skin.S2.toFloat()))

        val avatar = ImageView(this)
        val face = AvatarAsset.drawable(this)
        if (face != null) avatar.setImageDrawable(face)
        val avLp = LinearLayout.LayoutParams(skin!!.dp(44f), skin!!.dp(44f))
        avLp.rightMargin = skin!!.dp(Skin.S3.toFloat())
        who.addView(avatar, avLp)
        UiKit.clipRounded(avatar, skin!!.dp(22f).toFloat())

        who.addView(skin!!.rowText("ldxm666", "开源作者 · 地图广告净化"),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(who)
        card.addView(skin!!.hairline())

        val mark = GithubMark(this)
        mark.setColor(skin!!.text)
        card.addView(linkRow(mark, "GitHub 主页", "github.com/ldxm666", Version.REPO))
        card.addView(skin!!.hairline())
        val send = Icon(this, Icon.SEND, skin!!.accent)
        card.addView(linkRow(send, "Telegram 群组", "t.me/+2rqisPe5tJxjNTk1", Version.TG))
        return card
    }

    private fun linkRow(icon: View, title: String, subtitle: String?, url: String): LinearLayout {
        val row = skin!!.row()
        val badge = LinearLayout(this)
        badge.orientation = LinearLayout.HORIZONTAL
        badge.gravity = Gravity.CENTER
        badge.background = skin!!.solid(skin!!.chipBg, 10f)
        badge.addView(icon, fixed(skin!!, 18, 18))
        row.addView(badge, fixedMargin(skin!!, 38, 38, 12))
        row.addView(skin!!.rowText(title, subtitle), LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val chev = Icon(this, Icon.EXTERNAL, skin!!.text3)
        row.addView(chev, fixed(skin!!, 16, 16))
        row.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                openUrl(url)
            }
        })
        return row
    }

    private fun iconTile(kind: Int, color: Int, fill: Int): View {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.HORIZONTAL
        box.gravity = Gravity.CENTER
        box.background = skin!!.solid(fill, 11f)
        box.addView(Icon(this, kind, color), fixed(skin!!, 20, 20))
        return box
    }

    // fixed / fixedMargin / withTop 三个布局工厂见 companion object

    /* ──────────────────────────────────────────────────────────── 赞赏 */

    /** 「赞赏支持」行：骨架照抄 linkRow，只是点开的是收款码对话框而不是外链。 */
    private fun donateRow(): View {
        val row = skin!!.row()
        val badge = LinearLayout(this)
        badge.orientation = LinearLayout.HORIZONTAL
        badge.gravity = Gravity.CENTER
        badge.background = skin!!.solid(skin!!.chipBg, 10f)
        badge.addView(Icon(this, Icon.SEND, skin!!.accent), fixed(skin!!, 18, 18))
        row.addView(badge, fixedMargin(skin!!, 38, 38, 12))
        row.addView(skin!!.rowText("赞赏支持", "感谢投喂 · 扫码请作者喝杯咖啡"),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Icon(this, Icon.CHEVRON, skin!!.text3), fixed(skin!!, 16, 16))
        row.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                showDonateDialog()
            }
        })
        return row
    }

    /** 收款码来自 DonateAsset（base64 内嵌，无 R 类）；解码失败退化成一行文字，不崩。 */
    private fun showDonateDialog() {
        // 统一到 DonateUi，模块版与内置版同一套观感
        DonateUi.show(this)
    }

    /* ──────────────────────────────────────────────────────────── 配置页 */

    private fun buildConfigPage(): View {
        val screen = LinearLayout(this)
        screen.orientation = LinearLayout.VERTICAL
        screen.setBackgroundColor(0x00000000)

        val head = LinearLayout(this)
        head.orientation = LinearLayout.VERTICAL
        // 文字左缘统一落在 28 dp（页边距 12 + 卡内 16）—— 和分组标题、行标题同一条竖线。
        val textInset = HyperDesign.PAGE_PAD + HyperDesign.ROW_PAD
        head.setPadding(dp(textInset), dp(16), dp(textInset), dp(12))
        val heading = LinearLayout(this)
        heading.gravity = Gravity.CENTER_VERTICAL
        heading.addView(skin!!.text("配置", HyperDesign.T_TITLE, Skin.MEDIUM, skin!!.text),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        configSummary = skin!!.caption("")
        heading.addView(configSummary)
        head.addView(heading, skin!!.matchWrap())
        screen.addView(head, skin!!.matchWrap())

        val tabs = MiuixTabs(this, dark)
        tabs.setItems(if (embedded()) listOf(if (embeddedAmap()) "高德地图" else "百度地图")
                else listOf("百度地图", "高德地图", "腾讯地图"), true,
                MiuixTabs.OnSelect { selectApp(it) })
        segmentTabs = tabs
        appChips.addAll(tabs.labels())
        val tabsLp = skin!!.matchWrap()
        tabsLp.leftMargin = dp(HyperDesign.PAGE_PAD)
        tabsLp.rightMargin = dp(HyperDesign.PAGE_PAD)
        screen.addView(tabs, tabsLp)

        // 内置版只读说明条：不是脚注 —— 整页置灰之后，这一条是用户唯一的出口提示，
        // 必须首屏可见、且「长按悬浮球」几个字要能一眼抓住（见 applyEmbeddedNotice 的 Spannable）。
        embeddedNotice = skin!!.text("", Skin.T_CAPTION, Skin.REGULAR, skin!!.text2)
        embeddedNotice!!.visibility = View.GONE
        embeddedNotice!!.setLineSpacing(0f, 1.2f)
        val noticePad = skin!!.dp(Skin.S3.toFloat())
        embeddedNotice!!.setPadding(dp(16), dp(8), dp(16), dp(4))
        embeddedNotice!!.background = null
        embeddedNotice!!.isFocusable = true
        embeddedNotice!!.setOnClickListener {
            val pkg = appPageIds.getOrNull(appIndex)?.let { hostPackageOf(it) }
            val launch = pkg?.let { packageManager.getLaunchIntentForPackage(it) }
            if (launch != null) startActivity(launch)
            else toast("请先安装对应地图")
        }
        val noticeLp = skin!!.matchWrap()
        noticeLp.topMargin = 0
        noticeLp.leftMargin = skin!!.dp(HyperDesign.PAGE_PAD.toFloat())
        noticeLp.rightMargin = skin!!.dp(HyperDesign.PAGE_PAD.toFloat())
        screen.addView(embeddedNotice, noticeLp)

        val searchBar = finder!!.bar()
        // 搜索框也收进同一套语言：卡片底 + 12 dp squircle，高度 48（miuix 输入框
        // 上下 16 + 17 sp 正文 ≈ 52，这里略收，避免把首屏挤满）。
        searchBar.background = skin!!.solid(skin!!.surface, Skin.R_CONTROL.toFloat())
        UiKit.clipRounded(searchBar, dp(Skin.R_CONTROL.toFloat()).toFloat())
        val searchLp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, skin!!.dp(48f))
        searchLp.topMargin = skin!!.dp(Skin.S2.toFloat())
        searchLp.leftMargin = skin!!.dp(HyperDesign.PAGE_PAD.toFloat())
        searchLp.rightMargin = skin!!.dp(HyperDesign.PAGE_PAD.toFloat())
        screen.addView(searchBar, searchLp)
        val resultsHost = finder!!.resultsHost()
        try {
            if (resultsHost is android.widget.HorizontalScrollView) {
                val hs = resultsHost
                hs.clipToPadding = false
                hs.setPadding(skin!!.dp(HyperDesign.PAGE_PAD.toFloat()), skin!!.dp(Skin.S2.toFloat()), skin!!.dp(HyperDesign.PAGE_PAD.toFloat()), 0)
                // 结果统计胶囊：SwitchFinder 里 results 是 VERTICAL 的，塞进横向滚动容器后
                // 会一个个竖着排（截图里「百度 · 2」「高德 · 2」各占一行）。这里掰回横排。
                if (hs.childCount > 0 && hs.getChildAt(0) is LinearLayout) {
                    (hs.getChildAt(0) as LinearLayout).orientation = LinearLayout.HORIZONTAL
                }
            }
        } catch (ignored: Throwable) {
        }
        screen.addView(resultsHost, skin!!.matchWrap())


        configHost = FrameLayout(this)
        val hostLp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        hostLp.topMargin = skin!!.dp(Skin.S2.toFloat())
        screen.addView(configHost, hostLp)

        if (embedded()) {
            addAppPage(if (embeddedAmap()) buildAmapPage() else buildBaiduPage(),
                    if (embeddedAmap()) PAGE_AMAP else PAGE_BAIDU)
        } else {
            addAppPage(buildBaiduPage(), PAGE_BAIDU)
            addAppPage(buildAmapPage(), PAGE_AMAP)
            addAppPage(buildTmapPage(), PAGE_TMAP)
        }
        // 没装的地图：该段置灰 40%，点它只弹一行提示。
        // 直接切过去会得到一整页「读不到任何配置」的空壳 —— 用户以为模块坏了，其实是 App 没装。
        appDisabled.clear()
        for (i in appPageIds.indices) {
            val off = !appPageInstalled(appPageIds[i])
            appDisabled.add(off)
            if (i < appChips.size && off) appChips[i].alpha = 0.4f
        }
        var initial = 0
        for (i in appDisabled.indices) {
            if (!appDisabled[i]) {
                initial = i
                break
            }
        }
        selectApp(initial)
        tabs.post { tabs.select(appIndex, false) }
        probeEmbeddedBuilds()
        return screen
    }

    /** 该页对应的地图 App 是否装着。内置版的"页"就是宿主自己，恒为已安装。 */
    private fun appPageInstalled(pageId: Int): Boolean {
        if (embedded()) return true
        val pkg = hostPackageOf(pageId) ?: return true
        return installedVersion(pkg) != null
    }

    /**
     * 把选中滑块挪到第 [appIndex] 段的下面。
     *
     * <p>指示器是背景层里一个独立 View，靠 `translationX` 平移 —— 这正是 miuix TabRow 的实现
     * （每个项自己换背景的话，200 ms 的移动就无从谈起，切换只会"啪"地跳一下）。
     * 宽度跟 chip 实测宽走：等分时都一样，横竖屏/密度变化后由 layout 监听重新对齐。
     */
    private fun layoutSegmentIndicator(animate: Boolean) {
        segmentTabs?.select(appIndex, animate)
    }

    private fun addAppChip(segment: LinearLayout, label: String) {
        val index = appChips.size
        // 16 sp / Medium —— 分段控件读的是 miuix body1，不是标签尺寸；旧版 13.5 sp 像三颗 chip。
        val chip = skin!!.text(label, 16f, Skin.MEDIUM, skin!!.text2)
        chip.gravity = Gravity.CENTER
        chip.isClickable = true
        chip.setOnClickListener(object : View.OnClickListener {
            override fun onClick(v: View) {
                selectApp(index)
            }
        })
        // 等分铺满；不再留 2 dp 缝 —— "当前在哪一段"由背景滑块表达，不靠描边。
        val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        segment.addView(chip, lp)
        appChips.add(chip)
    }

    private fun addAppPage(page: ScrollView, pageId: Int) {
        page.visibility = View.GONE
        appPages.add(page)
        appPageIds.add(pageId)
        configHost.addView(page, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /** 切换地图应用（0 百度 / 1 高德 / 2 腾讯；内置版只有一个，下标恒为 0）。 */
    private fun selectApp(index: Int) {
        if (index !in appPages.indices) return
        if (index < appDisabled.size && appDisabled[index] && appDisabled.any { !it }) {
            toast(appChips[index].text.toString() + "未安装")
            return
        }
        val previous = appIndex
        val changed = previous != index
        val generation = ++configTransition
        val animate = changed && tabIndex == TAB_CONFIG && HyperMotion.enabled(configHost)
        appIndex = index
        for (i in appPages.indices) {
            val page = appPages[i]
            page.animate().cancel()
            page.translationX = 0f
            page.translationY = 0f
            page.alpha = 1f
            page.visibility = if (i == index || (animate && i == previous)) View.VISIBLE else View.GONE
        }
        if (animate) {
            val direction = if (index > previous) 1 else -1
            val outgoing = appPages[previous]
            outgoing.animate().alpha(0f).translationX(-direction * dp(HyperMotion.DISTANCE_SMALL).toFloat())
                .setStartDelay(0L).setDuration(HyperMotion.DUR_EXIT).setInterpolator(HyperMotion.ACCELERATE)
                .withEndAction { if (generation == configTransition) outgoing.visibility = View.GONE }.start()
            UiKit.contentIn(appPages[index], direction)
        }
        layoutSegmentIndicator(animate)
        if (index < appPageIds.size) {
            val pageId = appPageIds[index]
            val count = when (pageId) { PAGE_BAIDU -> bmapSwitches.size; PAGE_AMAP -> switches.size; else -> tmapSwitches.size }
            configSummary?.text = "$count 项开关"
        }
        if (tabIndex == TAB_CONFIG) finder?.attach(appPageIds[index])
        applyEmbeddedNotice()
    }

    // ------------------------------------------------ 内置版只读闸（独立 App 侧）

    /**
     * 后台判定三个宿主包是不是 LSPatch 内置版。
     *
     * <p>只在<b>独立 App</b> 里跑：进程内面板（embedded()==true）本身就活在地图进程里，
     * 写的就是宿主 prefs，不需要也没必要判。
     */
    private fun probeEmbeddedBuilds() {
        if (embedded()) return
        for (i in 0 until appPageIds.size) {
            val pageId = appPageIds[i]
            val pkg = hostPackageOf(pageId)
            if (pkg == null) continue
            EmbeddedBuild.detect(this, pkg, object : EmbeddedBuild.Callback {
                override fun onResult(isEmbeddedBuild: Boolean) {
                    runOnUiThread(Runnable {
                        embeddedPages[pageId] = isEmbeddedBuild
                        applyEmbeddedNotice()
                    })
                }
            })
        }
    }

    /**
     * 当前页若是内置版宿主：顶部出说明条 + 整页置灰不可点。
     *
     * <p>为什么必须锁而不能只提示：UI 是「先写先翻」—— 开关拨过去、Toast 也可能报成功，
     * 但写的是<b>本 App 沙箱</b>，宿主进程读的是它自己的沙箱，永远读不到。
     * 只提示不锁，用户还是会以为改好了。
     */
    private fun applyEmbeddedNotice() {
        val notice = embeddedNotice
        if (notice == null) return
        val pageId = if (appIndex >= 0 && appIndex < appPageIds.size) appPageIds[appIndex] else -1
        val locked = embeddedPages[pageId] == true
        notice.visibility = if (locked) View.VISIBLE else View.GONE
        if (!locked) return
        notice.text = buildEmbeddedNoticeText()
        if (embeddedLocked.add(pageId)) {
            val page = if (appIndex >= 0 && appIndex < appPages.size) appPages[appIndex] else null
            lockPage(page)
        }
    }

    /**
     * 说明条文案：**「长按悬浮球」几个字单独加粗 + 主色**。
     *
     * <p>整页置灰之后用户能读到的只有这一条，所以它不能和旁边的说明文字一个灰度 ——
     * 用 {@link StyleSpan} 加粗 + {@link ForegroundColorSpan} 上主色，扫一眼就能落到
     * "该去哪儿改"这个动作上。
     */
    private fun buildEmbeddedNoticeText(): CharSequence {
        val text = "内置版配置在地图内修改，点此打开地图。"
        return SpannableString(text).apply {
            val action = "打开地图"
            val start = text.indexOf(action)
            setSpan(ForegroundColorSpan(cAccent()), start, start + action.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    /**
     * 把一页里所有可交互控件关掉，<b>但保留滚动</b>（长页面还得能看）。
     *
     * <p>两道保险：setEnabled/setClickable 走框架的分发拦截；
     * 对自绘控件（{@link GlassSwitch} / {@link GlassSlider}）再加一个吞掉手势的
     * OnTouchListener，因为它们各自重写了 onTouchEvent，
     * 只靠 enabled 状态不一定拦得住。
     */
    // lockPage / hostPackageOf 见 companion object

    private fun addNavItem(parent: LinearLayout, kind: Int, label: String) {
        val index = navItems.size
        val item = LinearLayout(this)
        item.orientation = LinearLayout.VERTICAL
        item.gravity = Gravity.CENTER
        item.setPadding(0, dp(4), 0, dp(4))
        item.isClickable = true
        item.isFocusable = true
        item.contentDescription = label
        val iconHost = FrameLayout(this)
        val icon = Icon(this, kind, skin!!.text3)
        iconHost.addView(icon, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        item.addView(iconHost, LinearLayout.LayoutParams(dp(46), dp(28)))
        val text = skin!!.text(label, 10.5f, Skin.MEDIUM, skin!!.text3)
        text.gravity = Gravity.CENTER
        text.isSingleLine = true
        item.addView(text, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        item.setOnClickListener { showTab(index, true) }
        UiKit.pressable(item, HyperDesign.PRESS_ROW)
        parent.addView(item, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        navItems.add(item)
        navIcons.add(icon)
        navLabels.add(text)
    }

    private fun applyNav() {
        for (i in navItems.indices) {
            val selected = i == tabIndex
            navItems[i].isSelected = selected
            navIcons[i].setColor(if (selected) skin!!.text else skin!!.text3)
            navLabels[i].setTextColor(if (selected) skin!!.text else skin!!.text3)
            navLabels[i].typeface = if (selected) Skin.MEDIUM else Skin.REGULAR
        }
        moveNavIndicator(tabIndex, true)
    }

    private fun showTab(index: Int, animate: Boolean) {
        if (index < TAB_HOME || index > TAB_ABOUT || pager == null) return
        pager!!.setPage(index, animate)
        if (!animate) onTabShown(index)
    }

    /** Tab is on screen: refresh the bar, wire the search index, restore scroll state. */
    private fun onTabShown(index: Int) {
        tabIndex = index
        if (index == TAB_CONFIG && appIndex < appPageIds.size) finder?.attach(appPageIds[appIndex])
        else finder?.dismissKeyboard()
        applyNav()
    }

    /* ────────────────────────────────────────────────────── 滚动联动动效 */

    private var navBarHidden = false

    /**
     * 给每一页的 ScrollView 挂滚动联动：**向下滚隐藏底栏，向上滚把它唤回来**。
     *
     * <p>这是「上拉下滑」最自然的一处：底栏是悬浮的，内容往下翻的时候它挡着视线，
     * 藏起来；想切页时手指往回一拨就回来。LSPosed 的悬浮元素是同一套思路。
     *
     * <p>每个 ScrollView 各自持有上一次的 y（不能用共享字段 —— 四个页面同时在 pager 里，
     * 共用一个值会在切页那一刻读到别页的偏移，底栏"莫名其妙弹一下"）。
     */
    private fun attachScrollAnimations() {
        val pg = pager ?: return
        for (i in 0 until pg.pageCount()) {
            val sv = findScrollView(pg.getChildAt(i)) ?: continue
            var lastY = 0
            sv.setOnScrollChangeListener(object : View.OnScrollChangeListener {
                override fun onScrollChange(v: View, sx: Int, sy: Int, osx: Int, osy: Int) {
                    val dy = sy - lastY
                    lastY = sy
                    // 小于这个阈值的位移是手指微抖或回弹，不该触发显隐。
                    if (Math.abs(dy) < skin!!.dp(8f)) return
                    if (dy > 0) {
                        // 往下翻：离开顶部一段距离后收起，避免刚进页面就把栏藏掉。
                        if (!navBarHidden && sy > skin!!.dp(32f)) setNavBarHidden(true)
                    } else {
                        if (navBarHidden) setNavBarHidden(false)
                    }
                }
            })
        }
    }

    private fun findScrollView(v: View?): ScrollView? {
        if (v == null) return null
        if (v is ScrollView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val hit = findScrollView(v.getChildAt(i))
                if (hit != null) return hit
            }
        }
        return null
    }

    /** 收起 / 唤出底栏。位移 + 淡出同步做，只位移会看到栏底还有一条影。 */
    private fun setNavBarHidden(hidden: Boolean) {
        if (navBarHidden == hidden) return
        navBarHidden = hidden
        val dy = if (hidden) (navBar.height + skin!!.dp(16f)).toFloat() else 0f
        navBar.animate().cancel()
        navBar.animate().translationY(dy)
                .alpha(if (hidden) 0f else 1f)
                .setDuration(if (hidden) 200L else 260L)
                .setInterpolator(if (hidden) UiKit.ACCELERATE else UiKit.SPRING)
                .start()
    }

    /** 取某个 tab 的根容器（首页/配置/备份/关于），拿不到返回 null。 */
    private fun pageFor(index: Int): View? {
        return try {
            when (index) {
                TAB_HOME -> homePage
                TAB_CONFIG -> if (pager != null && pager!!.pageCount() > TAB_CONFIG)
                    pager!!.getChildAt(TAB_CONFIG) else null
                TAB_BACKUP -> if (pager != null && pager!!.pageCount() > TAB_BACKUP)
                    pager!!.getChildAt(TAB_BACKUP) else null
                TAB_ABOUT -> if (pager != null && pager!!.pageCount() > TAB_ABOUT)
                    pager!!.getChildAt(TAB_ABOUT) else null
                else -> null
            }
        } catch (t: Throwable) {
            null
        }
    }

    /* ────────────────────────────────────────────────────────────── 备份页 */

    private fun buildBackupPage(): ScrollView {
        val sv = ScrollView(this)
        sv.isFillViewport = true
        sv.isVerticalScrollBarEnabled = false
        val root = pageRoot(sv)
        root.addView(compactHeader("备份", "配置文件与本机快照"))
        backupStatus = skin!!.caption("").apply {
            visibility = View.GONE
            setPadding(dp(16), 0, dp(16), dp(12))
        }
        root.addView(backupStatus, skin!!.matchWrap())

        val files = newSurfaceCard()
        files.addView(plainLinkRow("导出到 Download 目录（推荐）", "免选路径，直接保存至 Download/Mapadkiller/", false, Runnable {
            exportBackupToDownloads()
        }, Icon.CHEVRON))
        files.addView(plainLinkRow("从 Download 备份恢复", "从最近导出的 JSON 列表中挑选应用", false, Runnable {
            importBackupFromDownloads()
        }, Icon.CHEVRON))
        files.addView(plainLinkRow("导出到指定位置", "打开系统文件选择器保存 JSON", false, Runnable {
            try {
                ConfigBackup.bind(configStore(), configSchema(), packageName)
                ConfigBackup.startExport(this, ConfigBackup.REQ_EXPORT)
                ConfigBackup.takeError()?.let {
                    toast("系统文件选择器不可用，已自动保存到 Download")
                    exportBackupToDownloads()
                }
            } catch (t: Throwable) {
                val msg = "导出失败：" + (t.message ?: t.javaClass.simpleName)
                setBackupStatus(msg, true)
                toast(msg)
            }
        }, Icon.CHEVRON))
        files.addView(plainLinkRow("从任意文件导入", "通过系统文件选择器选择 JSON 并预览", false, Runnable {
            try {
                ConfigBackup.bind(configStore(), configSchema(), packageName)
                ConfigBackup.startImport(this, ConfigBackup.REQ_IMPORT)
                ConfigBackup.takeError()?.let {
                    setBackupStatus(it, true)
                    toast("系统文件选择器不可用，改用文本导入")
                    importConfig()
                }
            } catch (t: Throwable) {
                val msg = "导入失败：" + (t.message ?: t.javaClass.simpleName)
                setBackupStatus(msg, true)
                toast(msg)
            }
        }, Icon.CHEVRON))
        root.addView(files, skin!!.matchWrap())

        addSectionTitle(root, "剪贴板与分享")
        val clip = newSurfaceCard()
        clip.addView(plainLinkRow("复制配置到剪贴板", "包含高德、百度与腾讯的全部配置（含数值设置）", false, Runnable { copyConfigToClipboard() }, Icon.CHEVRON))
        clip.addView(plainLinkRow("从剪贴板 / 文本导入", "支持直接粘贴 JSON、微信转发或代码块文本", false, Runnable { importConfig() }, Icon.CHEVRON))
        clip.addView(plainLinkRow("分享配置文本", null, false, Runnable { exportConfig() }, Icon.CHEVRON))
        root.addView(clip, skin!!.matchWrap())

        addSectionTitle(root, "本机快照与重置")
        val snapshot = newSurfaceCard()
        snapshot.addView(plainLinkRow("保存快照", "重装应用或清除数据后失效", false, Runnable {
            saveSnapshot()
            setBackupStatus("已保存本机快照", false)
        }, Icon.CHEVRON))
        snapshot.addView(plainLinkRow("恢复快照", null, false, Runnable {
            if (readSnapshot() == null) setBackupStatus("还没有保存过快照", true)
            else glassDialog("恢复快照？", "将覆盖当前全部开关。", "恢复", Runnable { restoreSnapshot() }, null, null, "取消", null)
        }, Icon.CHEVRON))
        snapshot.addView(plainLinkRow("恢复默认设置", null, true, Runnable {
            glassDialog("恢复默认？", "将恢复全部地图开关，重新进入地图后生效。", "恢复默认", Runnable { resetConfig() }, null, null, "取消", null)
        }, Icon.CHEVRON))
        root.addView(snapshot, skin!!.matchWrap())
        return sv
    }

    private fun setBackupStatus(message: String?, error: Boolean) {
        if (backupStatus == null) return
        // 空状态不留一行空白：TextView 即使没有文字也占一个行高，会在首卡上方顶出 18 dp 空洞。
        backupStatus!!.visibility = if (message.isNullOrEmpty()) View.GONE else View.VISIBLE
        backupStatus!!.text = message
        backupStatus!!.setTextColor(if (error) skin!!.danger else skin!!.text3)
    }

    private fun configCounts(): String {
        val sb = StringBuilder()
        if (!embedded() || !embeddedAmap()) {
            if (sb.length > 0) sb.append(" · ")
            sb.append("百度 ").append(bmapSwitches.size).append(" 项")
        }
        if (!embedded() || embeddedAmap()) {
            if (sb.length > 0) sb.append(" · ")
            sb.append("高德 ").append(switches.size).append(" 项")
        }
        if (!embedded()) {
            sb.append(" · 腾讯 ").append(tmapSwitches.size).append(" 项")
        }
        return sb.toString()
    }

    /* ────────────────────────────────────────────────────────────── 关于页 */

    private fun buildAboutPage(): ScrollView {
        val sv = ScrollView(this)
        sv.isFillViewport = true
        sv.isVerticalScrollBarEnabled = false
        val root = pageRoot(sv)
        val header = LinearLayout(this)
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(dp(16), dp(16), dp(16), dp(20))
        val logo = ImageView(this)
        logo.contentDescription = "Mapadkiller 应用图标"
        logo.scaleType = ImageView.ScaleType.FIT_CENTER
        val moduleIcon = ModuleResources.drawable(this, "ic_launcher")
        logo.setImageDrawable(moduleIcon ?: if (!embedded()) applicationInfo.loadIcon(packageManager) else null)
        UiKit.clipRounded(logo, dp(10).toFloat())
        header.addView(logo, fixedMargin(skin!!, 44, 44, 12))
        val title = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        title.addView(skin!!.text("Mapadkiller", HyperDesign.T_TITLE, Skin.MEDIUM, skin!!.text))
        title.addView(skin!!.caption("v" + Version.LABEL + " · " + if (embedded()) "内置版" else "LSPosed 模块"), withTop(skin!!, 4))
        header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(header, skin!!.matchWrap())

        val links = newSurfaceCard()
        links.addView(plainLinkRow("GitHub 项目", null, false, Runnable { openUrl(Version.REPO) }))
        links.addView(plainLinkRow("Telegram 交流", null, false, Runnable { openUrl(Version.TG) }))
        links.addView(plainLinkRow("赞赏支持", null, false, Runnable { showDonateDialog() }, Icon.CHEVRON))
        root.addView(links, skin!!.matchWrap())

        addSectionTitle(root, "支持版本")
        val versions = newSurfaceCard()
        for (target in Version.TARGETS) {
            if (embedded() && target[0] != embeddedHost) continue
            val installed = installedVersion(target[0])
            val row = newCardRow(true)
            row.isClickable = false
            row.addView(skin!!.rowText(target[1], "本机 " + (installed ?: "未安装") + " · 适配基线 " + targetBaseline(target)), skin!!.matchWrap())
            versions.addView(row)
        }
        root.addView(versions, skin!!.matchWrap())

        addSectionTitle(root, "通用")
        val general = newSurfaceCard()
        if (embedded()) {
            addNoteRow(general, "配置仅作用于当前地图。")
            if (embeddedAmap()) addSwitch(general, "调试日志", Config.K_DEBUG_LOG)
        } else {
            addLocalSwitch(general, "隐藏桌面图标", App.K_HIDE_ICON)
        }
        root.addView(general, skin!!.matchWrap())
        val note = skin!!.caption("安装与签名说明：LSPosed 模块需配合官方原版地图使用；安装免 Root 内置版前须先彻底卸载官方原版（勿勾选保留数据），否则系统会提示签名不一致无法安装；同系列内置版升级可直接覆盖。\n\n免费开源，禁止倒卖。不上传配置与使用数据；联网仅用于检查更新和获取公告。反馈问题时请附上机型、地图版本与运行日志。")
        note.setPadding(dp(16), dp(16), dp(16), dp(8))
        root.addView(note, skin!!.matchWrap())
        return sv
    }




    // ---------------------------------------------------------------- 基础工厂

    private fun text(s: String, sp: Float, style: Int, color: Int): TextView {
        val t = TextView(this)
        t.text = s
        t.setTextSize(sp)
        t.setTypeface(if (style == Typeface.BOLD) Typeface.DEFAULT_BOLD else Typeface.DEFAULT, style)
        t.setTextColor(color)
        return t
    }

    private fun dp(v: Int): Int {
        return Math.round(v * resources.displayMetrics.density)
    }

    private fun dp(v: Float): Int {
        return Math.round(v * resources.displayMetrics.density)
    }

    /* ──────────────────────────────────────────────────── 底部标签栏 */

    /**
     * 底部导航 —— **平铺**，不是浮动胶囊。
     *
     * <p>照 LSPosed Manager 的底栏：图标直接落在页面底色上，没有容器卡片、没有阴影、
     * 没有圆角，只在顶缘有一条极淡的分界。之前做成「悬浮胶囊 + 26 dp 圆角 + 10 dp 阴影」，
     * 和上面那些卡片抢层级，整页看起来像三层浮片叠在一起 —— 这也是"太奇怪"的一部分。
     */
    /**
     * 悬浮底栏 —— 一颗悬在内容之上的胶囊，选中有滑动指示器。
     *
     * 结构：
     * ```
     * navBar        透明，只负责给胶囊留外边距（16 dp 侧 / 10 dp 底 + 手势条 inset）
     *  └ holder     FrameLayout，背景 = squircle(surface, 28)，带 8 dp 投影
     *      ├ indicator  选中指示器，一个 squircle 色块，跟弹簧在四项之间滑动
     *      └ row        4 个 tab，各占 1/4 宽
     * ```
     *
     * 指示器用 `translationX` 驱动而不是重建背景：这样连点两个 tab 时它会**从当前位置
     * 滑过去**，而不是先消失再出现。位置在 `applyNav` 里按实测宽度算，因为第一次调用时
     * 还没 layout，宽度是 0。
     */
    private fun buildBottomNav(): LinearLayout {
        navBar = LinearLayout(this)
        navBar.orientation = LinearLayout.VERTICAL
        navBar.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        navBar.setPadding(dp(16), 0, dp(16), dp(10))
        val holder = FrameLayout(this)
        navHolder = holder
        holder.background = skin!!.solid(HyperDesign.alpha(skin!!.surface, 0.88f), 28f)
        UiKit.clipRounded(holder, dp(28f).toFloat())
        skin!!.shadow(holder, 10f)
        navBar.addView(holder, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(68)))
        val indicator = View(this)
        indicator.background = skin!!.solid(HyperDesign.alpha(skin!!.accent, if (dark) 0.18f else 0.10f), 20f)
        indicator.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        navIndicator = indicator
        val ilp = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
        ilp.leftMargin = dp(10)
        ilp.topMargin = dp(5)
        ilp.bottomMargin = dp(5)
        holder.addView(indicator, ilp)
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.setPadding(dp(6), dp(5), dp(6), dp(5))
        holder.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addNavItem(row, Icon.HOME, "首页")
        addNavItem(row, Icon.TUNE, "配置")
        addNavItem(row, Icon.ARCHIVE, "备份")
        addNavItem(row, Icon.INFO, "关于")
        holder.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> moveNavIndicator(tabIndex, false) }
        return navBar
    }

    /**
     * 把选中指示器滑到第 [index] 项。
     *
     * 宽度要在 layout 之后才知道，所以这里用 `post` 兜一次；已经在屏幕上的调用直接算。
     * 弹簧参数 (0.85, 0.30)：略微过冲，读起来是「滑过去轻轻撞一下」。
     */
    private fun moveNavIndicator(index: Int, animate: Boolean) {
        val holder = navHolder ?: return
        val indicator = navIndicator ?: return
        if (holder.width <= 0) { holder.post { moveNavIndicator(tabIndex, false) }; return }
        val inset = dp(6)
        val cellWidth = (holder.width - inset * 2) / 4f
        val lp = indicator.layoutParams as FrameLayout.LayoutParams
        val targetWidth = maxOf(1, cellWidth.toInt() - dp(8))
        if (lp.width != targetWidth) {
            lp.width = targetWidth
            indicator.layoutParams = lp
        }
        val target = cellWidth * index
        var driver = navIndicatorDriver
        if (driver == null) {
            driver = HyperMotion.drivePage(indicator.translationX, HyperMotion.Driver.Sink { indicator.translationX = it }).bindTo(indicator)
            navIndicatorDriver = driver
        }
        if (animate) driver.to(target) else driver.snapTo(target)
    }

    private fun reserveNavigationSpace(view: View) {
        if (view is ScrollView) {
            view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom + dp(86))
            view.clipToPadding = false
        } else if (view is ViewGroup) {
            for (i in 0 until view.childCount) reserveNavigationSpace(view.getChildAt(i))
        }
    }
}
