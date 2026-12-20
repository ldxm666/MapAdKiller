package org.navkit.tgeo

import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView

import java.util.WeakHashMap

import io.github.libxposed.api.XposedInterface

/**
 * 首页「设置家 / 设置公司」一行、以及下方推荐信息流卡片。
 *
 * <h3>dex 实证锚点（11.7.0，tools/dex_query.py 逐条反编译）</h3>
 * <pre>
 *  navisdk.a.ewt                     = 首页默认卡片的适配器
 *    d(ViewGroup)V  code_off=0x267f60 = initSimpleHomeAndCompanyView
 *        inflate → findViewById → aB:LinearLayout / aJ:TextView（公司行）
 *                              → aH:LinearLayout / aI:TextView（家行）
 *        aB → aq() → ap() → 日志 "getDefaultCompanyClickListener"
 *        aH → ao() → ar() → 日志 "getDefaultHomeClickListener"
 *    d(String)V     code_off=0x2683f4 = refreshDefaultAddressUI（模式/文案刷新）
 *        由 c(String)V → lambda$34YLaN8FqCTzAQl1zOqMT-uoMIg 调用；
 *        c(String) 走 kje.e 主线程调度，带 "mini"/"expanding"/"default" 三种模式串。
 *    createView(ViewGroup)V          = 卡片入口；if(bd) c(...) else b(...)，两者最终都到 d(...)
 *
 *  navisdk.a.gcd
 *    a(ArrayList)List code_off=0x3b86f4 = 服务端 Card → 首页 iri 的唯一转换点
 *        iri.a=Card.cardType  iri.b=Card.template  iri.c=Card.priority  iri.j=Card.cardName
 *
 *  HomeCardPresenter.e(List)V code_off=0x2c1d7c → HomePageCardAdapter.a(List)V
 *        = "addOrUpdateHeaders: N"，更靠近 UI 的注入口
 *
 *  kuiklyPoi...render.RenderPeopleStillWatchingKt.a(...)  = 「大家都在看」渲染入口
 *        ⚠ 类名必须是 components/LookAndLook/RecommendationViewAttr（目录分隔符 /）
 * </pre>
 *
 * <h3>踩过的坑（都在真机上验证过，改之前先读完）</h3>
 * <ol>
 *   <li>只 GONE {@code ewt.aH/aB} → <b>无效</b>。真机 PATH 取证显示那只是最内层节点，
 *       外层行容器（{@code #expanding_default}）仍 VISIBLE，整行照显示。</li>
 *   <li>按文案猜层级、整链 GONE → 会把标题「收藏与关注」一起弄没（误伤）。</li>
 *   <li>改 {@code ewt} 的数据方法（updateAddressList 等）→ 整张首页卡片被清空。
 *       因为 {@code ewt} 是整张卡片的适配器，不是设置家那一行。</li>
 * </ol>
 *
 * <h3>现行策略（v1.2.6：按区块分别收口，两个开关互不牵连）</h3>
 * <ul>
 *   <li><b>收藏与关注</b>（{@code ui_home_fav}）：VL 卡片根 ComponentHost 的「收藏与关注」区块
 *       —— 标题 + 设置家/设置公司一行。</li>
 *   <li><b>推荐信息流</b>（{@code ui_home_feed}）：VL 卡片里的「大家都在看」区块
 *       —— 标题 + 频道栏 + 下方推荐卡片。</li>
 *   <li>两个区块都靠<b>内容特征</b>判定（{@code SectionsRecyclerView} /
 *       {@code LithoHorizontalScrollView} = 信息流；{@code VLImageView} = 收藏与关注），
 *       不依赖下标，也不依赖任何混淆名。见 [applySections]。</li>
 *   <li>旧版原生行（{@code aH/aB} + LCA 文案法）保留作兜底；认不出 Litho 结构时
 *       退回「两个开关都关才整块收」的保守做法（失效安全，绝不误伤）。</li>
 *   <li>已废弃：{@code installHippyGate()}（拦 {@code loadHippyView("poi")}）。
 *       真机 xref 证明首页根本不走 Hippy，那条闸门只误伤地点详情页。</li>
 *   <li>推荐卡片的数据层过滤（{@code gcd.a(ArrayList)} / {@code HomeCardPresenter.e(List)}）
 *       保留作第二道防线；真机实测这两条路径在 11.7.0 上不触发（首页走 VL），
 *       认不出卡片名时一律保留（失效安全）。</li>
 * </ul>
 */
object TmapHomeFav {

    private val HOME_CARD_CANDIDATES = arrayOf(
        "com.tencent.map.navisdk.a.fdg",
        "com.tencent.map.navisdk.a.ewv",
        "com.tencent.map.navisdk.a.ewt"
    )
    private val TRANSFORM_CANDIDATES = arrayOf(
        "com.tencent.map.navisdk.a.gjb",
        "com.tencent.map.navisdk.a.gcn",
        "com.tencent.map.navisdk.a.gcd"
    )
    private const val SLIDE_ADAPTER =
        "com.tencent.map.hippy.extend.view.slideview.SlideCardView\$Adapter"
    private const val HOME_PAGE_CARD_ADAPTER =
        "com.tencent.map.ama.mainpage.business.pages.home.view.HomePageCardAdapter"

    private val HOOKED_CARDS: MutableSet<Class<*>> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    private fun isHomeCardShape(c: Class<*>): Boolean =
        H.method(c, "getLevelHeights") != null &&
            H.method(c, "d", android.view.ViewGroup::class.java) != null &&
            H.method(c, "b", android.content.Context::class.java)?.returnType == android.view.ViewGroup::class.java

    private fun resolveHomeCard(cl: ClassLoader): Class<*>? {
        var cur = H.cls(cl, HOME_PAGE_CARD_ADAPTER)?.superclass
        while (cur != null && cur != Any::class.java) {
            if (isHomeCardShape(cur)) return cur
            cur = cur.superclass
        }
        val slideAdapter = H.cls(cl, SLIDE_ADAPTER)
        for (name in HOME_CARD_CANDIDATES) {
            val c = H.cls(cl, name) ?: continue
            val isAdapter = if (slideAdapter != null) slideAdapter.isAssignableFrom(c)
                else c.superclass?.name?.startsWith("com.tencent.map.navisdk.a.") == true
            if (isAdapter && isHomeCardShape(c)) return c
        }
        return null
    }

    private fun isTransformShape(c: Class<*>?): Boolean {
        if (c == null) return false
        val m = H.method(c, "a", java.util.ArrayList::class.java)
        val svc = H.method(c, "a")
        return m != null && java.util.List::class.java.isAssignableFrom(m.returnType) &&
            svc != null && svc.returnType.name.endsWith(".HomeCardsService")
    }

    private fun resolveTransform(cl: ClassLoader): Class<*>? {
        try {
            val presenter = H.cls(cl, CARD_PRESENTER)
            if (presenter != null) {
                for (f in presenter.declaredFields) {
                    if (isTransformShape(f.type)) return f.type
                }
            }
        } catch (_: Throwable) { }
        for (name in TRANSFORM_CANDIDATES) {
            val c = H.cls(cl, name) ?: continue
            if (isTransformShape(c)) return c
        }
        return null
    }

    /** 建卡入口：d(ViewGroup)V = initSimpleHomeAndCompanyView（唯一签名，勿挂成 b） */
    private const val BUILD = "d"

    /** 模式/文案刷新入口：d(String)V = refreshDefaultAddressUI */
    private const val REFRESH = "d"

    /** ewt 持有根视图的字段（实证自 createView 的 iput） */
    private val ROOT_FIELDS = arrayOf("at", "ar", "aw")

    /** 服务端卡片 → iri 的唯一转换点，跨版本由 resolveTransform 解析。 */
    private const val CARD_TRANSFORM_LEGACY = "com.tencent.map.navisdk.a.gcd"

    /** 更靠近 UI 的卡片注入口 */
    private const val CARD_PRESENTER =
        "com.tencent.map.ama.newhome.presenter.HomeCardPresenter"

    /** 文案锚点（dex 实证：ewt.J()="设置家"、ewt.I()="设置公司/学校"） */
    private val FAV_TEXTS = arrayOf("设置家", "设置公司", "学校")

    private const val CARD_ROOT_MARK = "tv_home_back_card"

    /** 服务端下发的推荐/运营类卡片名（本地无静态值，只能按名匹配） */
    private val FEED_CARD_NAMES = arrayOf(
        "recommend", "feed", "operation", "welfare", "coupon",
        "newuser", "new_user", "activity", "banner", "promotion",
        "addshortcut", "add_shortcut", "desktop",
    )

    // ══════════════════════════════════════════════════════════════════
    // 安装
    // ══════════════════════════════════════════════════════════════════

    @JvmStatic
    fun install(cl: ClassLoader) {
        val card = resolveHomeCard(cl)
        if (card == null) {
            Diag.note("homecard", "deferred_to_slide_adapter")
        } else {
            Diag.note("homecard", card.name)
            hookHomeCardClass(card)
        }
        installFeedFilter(cl)
        installHomeCardGate(cl, card)
    }

    /** 供 [TmapTools] 在 SlideCardView.setAdapter 首次见到新版本适配器类时动态补挂（#82-6）。 */
    @JvmStatic
    fun onAdapterClassSeen(cls: Class<*>) {
        if (!isHomeCardShape(cls)) return
        if (hookHomeCardClass(cls)) {
            hookHomeCardHeader(cls)
            Diag.note("homecard", "dynamic:" + cls.name)
        }
    }

    private fun hookHomeCardClass(card: Class<*>): Boolean {
        if (!HOOKED_CARDS.add(card)) return false

        // ① 建卡入口：d(ViewGroup)V —— 精确签名（ewt 里 d 的重载很多）
        H.hookSig(card, BUILD, "tmap_homefav_build", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                Diag.hit("homefav_build")
                applyHomeFav(chain.getThisObject())
                scheduleFavHide(chain.getThisObject())
                // 取证：这棵树上到底有几条"设置家"、各自的 id 链是什么。
                if (Cfg.debug()) {
                    val root = viewOf(chain.getThisObject())
                    if (root != null) {
                        root.postDelayed(object : Runnable {
                            override fun run() {
                                val sb = StringBuilder(1500)
                                val n = IntArray(1)
                                countFav(root, 0, sb, n)
                                H.log(Log.INFO, MainHook.TAG, "FAVCOUNT n=" + n[0] + " | " + sb)
                                // 追加：卡片根的直接子节点全列出来，看那一行到底是哪个
                                val cardRoot = findCardRoot(root, 0)
                                if (cardRoot is ViewGroup) {
                                    val cs = StringBuilder(600)
                                    val cg = cardRoot
                                    cs.append("cardRoot=").append(idOf(cardRoot))
                                        .append(" children=").append(cg.childCount).append(':')
                                    for (i in 0 until cg.childCount) {
                                        val c = cg.getChildAt(i)
                                        if (c == null) continue
                                        cs.append('[').append(i).append(']')
                                            .append(c.javaClass.simpleName)
                                            .append('(').append(c.visibility).append(')')
                                            .append("id=").append(idOf(c)).append(' ')
                                    }
                                    H.log(Log.INFO, MainHook.TAG, "CARDROOT " + cs)
                                }
                            }
                        }, 900L)
                    }
                }
                return result
            }
        }, android.view.ViewGroup::class.java)

        // ② 模式切换 / 文案刷新入口：d(String)V = refreshDefaultAddressUI
        //    建卡只在冷启动走一次；下拉展开 / 收起 / mini 切换走的是这条。
        //    不挂这里，收起态那一行永远活着 —— 上一版就是这么失效的。
        H.hookSig(card, REFRESH, "tmap_homefav_refresh", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                applyHomeFav(chain.getThisObject())
                scheduleFavHide(chain.getThisObject())
                return result
            }
        }, java.lang.String::class.java)
        return true
    }

    private fun hookHomeCardHeader(card: Class<*>) {
        val ok = H.hookSig(card, "b", "tmap_homecard_header",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    if (result is View) {
                        lastHeader = java.lang.ref.WeakReference<View>(result)
                        applySections(result)
                    }
                    return result
                }
            }, android.content.Context::class.java)
        Diag.note("homecard_gate", if (ok) card.simpleName + ".b(Context)" else "miss_sig")
    }

    // ══════════════════════════════════════════════════════════════════
    // 首页 VL 卡片：按区块分别收口（收藏与关注 / 推荐信息流）
    // ══════════════════════════════════════════════════════════════════

    /**
     * 首页那一整块 VL（VectorLayout）卡片的载体字段。
     *
     * <p>dex 实证（11.7.0 classes14.dex，{@code tools/dex_query.py --Dump createView}）：
     * <pre>
     *   Lcom/tencent/map/navisdk/a/ewt;->createView(Landroid/view/ViewGroup;)Landroid/view/View;
     *     [ 258] invoke-virtual ViewGroup-&gt;getContext()Landroid/content/Context;
     *     [ 262] invoke-direct  ewt-&gt;b(Landroid/content/Context;)Landroid/view/ViewGroup;
     *     [ 266] iput-object    ewt-&gt;ak:Landroid/view/ViewGroup;   ← 就是它
     *     [ 287] invoke-virtual HomeRecycleView-&gt;addHeaderView(Landroid/view/View;)
     *
     *   Lcom/tencent/map/navisdk/a/ewt;->b(Landroid/content/Context;)Landroid/view/ViewGroup;
     *     [ 28] const 0x7f0b0b10
     *     [ 31] invoke-virtual ConstraintLayout-&gt;setId(I)V
     * </pre>
     * {@code 0x7f0b0b10} = {@code app:id/home_hippy_main}（真机 {@code dumpsys activity top} 实证）。
     */
    private const val CARD_HEADER_FIELD = "ak"

    /** VL 卡片根（VectorLayout 渲染器）；区块都在它里面。 */
    private const val VL_CARD = "com.tencent.map.extraordinarymap.res.MapVLCardView"

    /** VL 卡片里的 Litho 根视图 */
    private const val LITHO_VIEW = "com.facebook.litho.LithoView"

    /** Litho 的组件宿主（每渲染一个组件就有一个，是真实 ViewGroup） */
    private const val COMPONENT_HOST = "com.facebook.litho.ComponentHost"

    /** 只有「推荐信息流」区块里才有这两个：卡片列表 / 频道栏 */
    private val FEED_MARKS = arrayOf(
        "com.facebook.litho.widget.SectionsRecyclerView",
        "com.facebook.litho.widget.LithoHorizontalScrollView",
    )

    /**
     * 只要子树里有这些，就<b>不</b>当作「收藏与关注」区块处理。
     *
     * <p>「收藏与关注」是一块紧凑的两行（标题 + 设置家/设置公司），里面不会出现列表或横向滚动；
     * 反过来，通勤卡 / 实时公交这类卡片一定带列表。把它们挡在这条判定之外，
     * 就不会出现"关掉设置家把通勤卡也关了"的误伤。
     */
    private val NOT_FAV_MARKS = arrayOf(
        "com.facebook.litho.widget.SectionsRecyclerView",
        "com.facebook.litho.widget.LithoHorizontalScrollView",
        "com.facebook.litho.widget.LithoRecylerView",
        "androidx.recyclerview.widget.RecyclerView",
    )

    /** 区块归属：收藏与关注（标题 + 设置家/设置公司一行） */
    private const val SEC_FAV = "fav"

    /** 区块归属：推荐信息流（大家都在看标题 + 频道栏 + 推荐卡片） */
    private const val SEC_FEED = "feed"

    /**
     * 被本模块收掉的区块：{@code view → 归属}。开关重开时只恢复<b>我们收过的</b>，
     * 绝不把应用自己藏起来的节点翻出来。
     */
    private class Hidden(val kind: String, val visibility: Int)

    private val HIDDEN: MutableMap<View, Hidden> =
        java.util.Collections.synchronizedMap(WeakHashMap<View, Hidden>())

    /** 区块视图 → 归属（只在结构变化时重建，避免每次回调都遍历树）。 */
    private val SECTIONS: MutableMap<View, String> =
        java.util.Collections.synchronizedMap(WeakHashMap<View, String>())
    private var sectionChildren = emptyList<java.lang.ref.WeakReference<View>>()

    /** 缓存的 Litho 根与卡片载体（结构变化时重建）。 */
    @Volatile
    private var cachedRoot = java.lang.ref.WeakReference<ViewGroup>(null)

    @Volatile
    private var cachedHeader = java.lang.ref.WeakReference<View>(null)

    /** 上一次算出来的区块状态（只在变化时打日志，避免 onSizeChanged 刷屏）。 */
    @Volatile
    private var lastSectionState = ""

    /** 最近一次建出来的 VL 卡片载体（开关变化时用它就地收口 / 恢复）。 */
    @Volatile
    private var lastHeader = java.lang.ref.WeakReference<View>(null)

    private val favHideGen = WeakHashMap<View, Int>()
    private var lastNoRootView = java.lang.ref.WeakReference<View>(null)
    @Volatile
    private var lastNoRootKids = -1
    @Volatile
    private var lastNoRootAt = 0L
    private val ID_NAMES = java.util.concurrent.ConcurrentHashMap<Int, String>()

    /**
     * 首页卡片的两个开关分别落在 VL 卡片的两个区块上。
     *
     * <h3>为什么不再是「整块 GONE」</h3>
     * 2.1.x 的 {@code installHippyGate()} 拦 {@code loadHippyView("poi")} —— 真机 xref 证伪：
     * 全 APK 只有 {@code evo.a(PoiParam,String)}（地点详情页）与 {@code hcz.b(String)}
     * （启动期预加载）调用它，首页根本不走这条路。v1.2.6 第一版改成整块 GONE
     * {@code home_hippy_main}，效果对了但粒度不对：LO 实测「单独打开设置家，
     * 下方的大家都在看也一并出来了」。
     *
     * <h3>真机结构（dumpsys 子树实证，11.7.0）</h3>
     * {@code home_hippy_main} → {@code MapVLCardView} → {@code TDFCardView} → {@code LithoView}
     * → 根 {@code ComponentHost}，它<b>恰好有两个直接子节点</b>：
     * <pre>
     *   [0] ComponentHost  0,0-1080,189    「收藏与关注」标题 + 「设置家 / 设置公司」一行
     *   [1] ComponentHost  0,189-1080,N    「大家都在看」标题 + 频道栏 + 推荐卡片信息流
     * </pre>
     * 归属判定<b>不看下标</b>，看内容：含 {@code SectionsRecyclerView}（卡片列表）或
     * {@code LithoHorizontalScrollView}（频道栏）的是信息流区块，含 {@code VLImageView}
     * 的是收藏与关注区块。两个区块都是真实 ViewGroup，GONE 之后 Litho 不再为它测量，
     * 卡片自己会缩短（不留白）。
     */
    private fun installHomeCardGate(cl: ClassLoader, card: Class<*>?) {
        // ① 卡片载体建出来的那一刻：记下它，并按区块收口
        if (card != null) {
            hookHomeCardHeader(card)
        } else {
            Diag.note("homecard_gate", "deferred_to_slide_adapter")
        }

        // ② 卡片数据到达 / 尺寸变化时再收一次：Litho 会重挂载区块，ComponentHost 会换新的
        val vl = H.cls(cl, VL_CARD)
        if (vl == null) {
            Diag.note("homecard_vl", "miss_class")
            return
        }
        val reapply: XposedInterface.Hooker = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                val self = chain.getThisObject()
                if (self is View) applySections(self)
                return result
            }
        }
        // 低频入口：updateData（数据到达）/ init（卡片初始化）
        H.hookDeclared(vl, "updateData", "tmap_homecard_data", reapply)
        H.hookDeclared(vl, "init", "tmap_homecard_init", reapply)

        installDragLimit(cl)

        // 兜底入口：卡片尺寸变化（Litho 重挂载区块时一定会走到）。
        // ⚠ 这里<b>只允许</b>走廉价守卫 [onCardLayout] —— 开关全开直接返回，
        //   区块表建好之后也只做几个字段比较，绝不在布局回调里遍历视图树 /
        //   无脑 setLayoutParams（那会变成"设高度 → 布局 → 再设高度"的死循环，
        //   LO 实测整机卡顿）。
        H.hookSig(vl, "onSizeChanged", "tmap_homecard_size",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val self = chain.getThisObject()
                    if (self is View) onCardLayout(self)
                    return result
                }
            }, java.lang.Integer.TYPE, java.lang.Integer.TYPE, java.lang.Integer.TYPE,
            java.lang.Integer.TYPE)
    }

    /**
     * 布局回调里的<b>廉价守卫</b>（每次布局都会走到，必须极轻）。
     *
     * <p>只做三件事：开关全开 → 立刻返回；区块表还没建 → 走一次完整流程；
     * 区块表已建 → 只比较几个 {@code getVisibility()}，有偏差才走完整流程。
     * 不遍历树、不碰 LayoutParams，所以不会造成卡顿。
     */
    private fun onCardLayout(card: View?) {
        if (card == null) return
        if (Cfg.visible(Spec.K_HOME_FAV, true) && Cfg.visible(Spec.K_HOME_FEED)) {
            return                                    // 常见情况：零开销
        }
        if (SECTIONS.isEmpty()) {
            // 结构还没认出来：只允许极少数几次重试（Litho 树很大，每次布局都遍历会卡死）。
            // 真正的兜底在低频入口：init / updateData / 延迟补刀 / 开关变化。
            if (resolveBudget <= 0) return
            applySections(card, true)
            return
        }
        val root = cachedRoot.get()
        if ((root != null && sectionsStale(root)) || !contentResolved() || sectionsNeedFix())
            applySections(card, true)
    }

    /** 已缓存的区块里有没有"该藏却没藏 / 该显却没显"的（O(区块数)）。 */
    private fun sectionsNeedFix(): Boolean {
        val keys: List<View>
        synchronized(SECTIONS) { keys = ArrayList(SECTIONS.keys) }
        for (i in keys.indices) {
            val v = keys[i]
            val kind = SECTIONS[v]
            if (v == null || kind == null) continue
            val want = if (SEC_FAV == kind) Cfg.visible(Spec.K_HOME_FAV, true)
            else Cfg.visible(Spec.K_HOME_FEED)
            val vis = v.visibility
            if (want && vis != View.VISIBLE) return true
            if (!want && vis != View.GONE) return true
        }
        return false
    }

    /**
     * 按 {@code ui_home_fav} / {@code ui_home_feed} 两个开关收口 VL 卡片里的两个区块，
     * 并把卡片载体的高度收到"可见内容"那么高。
     *
     * <h3>性能约定（v2.1.6 实测卡顿后重写，务必遵守）</h3>
     * <ul>
     *   <li><b>开关全开 = 零开销</b>：绝大多数用户什么都不关，这种情况直接 return，
     *       不遍历视图树、不碰 LayoutParams。</li>
     *   <li><b>绝不挂 onSizeChanged</b>：那是每帧都回调的，在里面做树遍历 + setLayoutParams
     *       会直接引发"设高度 → 重新布局 → 再设高度"的循环，整机卡顿。区块可见性只在
     *       低频事件上收口：卡片建出来 / {@code init} / {@code updateData}（数据到达）/
     *       开关变化 / 少量延迟补刀。</li>
     *   <li><b>高度目标只算一次</b>：区块的"自然高度"在载体还没被钉高度时量到一次并记住，
     *       之后只用它算目标值 —— 不读当前（已被约束的）尺寸，所以不会来回抖。</li>
     * </ul>
     */
    private fun applySections(anyInside: View?) {
        applySections(anyInside, false)
    }

    /**
     * @param fromLayout 是否来自布局回调。布局回调里<b>最多</b>允许 [RESOLVE_BUDGET]
     *                   次"完整解析"—— Litho 的组件树有几千个节点，认不出结构时每次都去
     *                   遍历一遍会直接把地图拖卡（LO 实测"非常非常卡"就是这个）。
     *                   低频入口（卡片建出来 / init / updateData / 开关变化 / 延迟补刀）
     *                   会把这个预算重新充满。
     */
    private fun applySections(anyInside: View?, fromLayout: Boolean) {
        if (anyInside == null) return
        if (fromLayout) {
            if (resolveBudget <= 0) return
            resolveBudget--
        } else {
            resolveBudget = RESOLVE_BUDGET
        }
        val favOn = Cfg.visible(Spec.K_HOME_FAV, true)
        val feedOn = Cfg.visible(Spec.K_HOME_FEED)

        // ① 没什么要藏的：只做"恢复"，而且只在真的藏过东西时才做。
        if (favOn && feedOn) {
            if (!HIDDEN.isEmpty()) restoreSections()
            TmapPanelFit.request(anyInside)      // 全部显示：不限制拖动
            return
        }

        // ② 拿缓存；缓存失效才做一次树遍历
        var header: View? = cachedHeader.get()
        var root: ViewGroup? = cachedRoot.get()
        var vl: View? = null
        var litho: View? = null
        if (header == null || root == null || root.parent == null
            || header.parent == null
        ) {
            val found: View = findByClass(anyInside, VL_CARD, 0) ?: anyInside
            vl = found
            header = if (found.parent is View) found.parent as View else null
            litho = findByClass(found, LITHO_VIEW, 0)
            val lithoFound = litho
            root = if (lithoFound == null) null else firstHost(lithoFound)
            cachedHeader = java.lang.ref.WeakReference<View>(header)
            cachedRoot = java.lang.ref.WeakReference<ViewGroup>(root)
            SECTIONS.clear()
        }
        val lithoRoot = root
        if (lithoRoot == null) {
            val now = android.os.SystemClock.uptimeMillis()
            val kids = (anyInside as? ViewGroup)?.childCount ?: -1
            if (anyInside === lastNoRootView.get() && kids == lastNoRootKids && now - lastNoRootAt < 400L) {
                if (!favOn && !feedOn && anyInside.visibility != View.GONE) {
                    hideOnce(anyInside, "fallback_whole")
                    captureDragLimit(anyInside)
                }
                return
            }
            lastNoRootView = java.lang.ref.WeakReference(anyInside)
            lastNoRootKids = kids
            lastNoRootAt = now
            // Litho 结构还没建起来（卡片刚建出来时必然如此）。两个开关都关 → 整块先收掉，
            // 并同样量一次拖动上界 —— 否则这一档没有收口点，
            // 卡片又能滑到隐藏区的空白里（LO 实测："把设置家关闭后又可以滑动了"）。
            if (!favOn && !feedOn) {
                hideOnce(anyInside, "fallback_whole")
                captureDragLimit(anyInside)
            }
            if (Cfg.debug()) probeNoRoot(anyInside, vl, header, litho, root)
            noteState("no_litho_root favOn=" + favOn + " feedOn=" + feedOn)
            return
        }

        // ②b 上一轮可能是"整块收"（两个开关都关、Litho 还没挂载时走的退路）。
        //     现在要按区块收，必须先把整块放回去，否则区块永远收不出来、开关也放不回来。
        if (header != null && "whole" == HIDDEN[header]?.kind) {
            try {
                restoreOwned(header)
            } catch (ignored: Throwable) {
            }
            TmapPanelFit.request(anyInside)
            val again = header
            again.postDelayed(object : Runnable {
                override fun run() {
                    applySections(again)
                }
            }, 150L)
            noteState("unhide_whole")
            return
        }

        // ③ 区块表：只在结构变了（子节点换了 / 数量变了）才重建
        if (sectionsStale(lithoRoot) || !contentResolved()) rebuildSections(lithoRoot)

        // ④ 可见性：O(区块数)，不遍历树
        var changed = 0
        val keys: List<View>
        synchronized(SECTIONS) { keys = ArrayList(SECTIONS.keys) }
        for (i in keys.indices) {
            val v = keys[i]
            val kind = SECTIONS[v]
            if (v == null || kind == null) continue
            val want = if (SEC_FAV == kind) favOn else feedOn
            if (setSection(v, want, kind)) changed++
        }

        // ⑤ 隐藏区不许滑到：区块可见性变了就重新量一次上界。
        //    ⚠ 必须重置：开关从"设置家开/信息流关"切到"两个都关"时内容会变矮，
        //    不重置的话上界还停在旧的大值，卡片又能滑到空白区（LO 实测）。
        if (changed > 0) TmapPanelFit.request(anyInside)
        captureDragLimit(header)

        noteState(
            "changed=" + changed + " fav=" + countKind(SEC_FAV)
                    + " feed=" + countKind(SEC_FEED)
                    + " favOn=" + favOn + " feedOn=" + feedOn
        )
    }

    private fun countKind(kind: String): Int {
        var n = 0
        synchronized(SECTIONS) {
            for (v in SECTIONS.values) if (kind == v) n++
        }
        return n
    }

    /** 区块表是否需要重建：根的子节点换了、或数量变了。 */
    private fun sectionsStale(root: ViewGroup): Boolean {
        synchronized(SECTIONS) {
            if (sectionChildren.size != root.childCount) return true
            for (i in sectionChildren.indices)
                if (sectionChildren[i].get() !== root.getChildAt(i)) return true
        }
        return false
    }

    /** 重建区块表（一次树遍历，只在结构变化时发生）。 */
    private fun rebuildSections(root: ViewGroup) {
        val fresh = java.util.HashMap<View, String>()
        var seenFeed = false
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child == null) continue
            var kind = sectionOf(child)
            // This native layout places its compact address block before the list. A trailing
            // image/loading footer is after that list and must never be mistaken for addresses.
            if (kind == null && !seenFeed && i + 1 < root.childCount &&
                hasAny(root.getChildAt(i + 1), FEED_MARKS) && hasAddressIcon(child, 0))
                kind = SEC_FAV
            if (kind == SEC_FEED) seenFeed = true
            if (Cfg.debug()) Cfg.log("TMSections child=$i top=${child.top} height=${child.height}" +
                " kind=$kind clickable=${child.isClickable} icon=${hasAddressIcon(child, 0)}" +
                " pair=${hasAddressActions(child, 0, intArrayOf(180))} root=${root.height}")
            if (kind != null) fresh.put(child, kind)
        }
        synchronized(SECTIONS) {
            SECTIONS.clear()
            SECTIONS.putAll(fresh)
            sectionChildren = (0 until root.childCount).map {
                java.lang.ref.WeakReference(root.getChildAt(it))
            }
        }
    }

    /**
     * 一次性取证：认不出 Litho 结构时，把每一步的结果打出来。
     *
     * <p>为什么需要：{@code MapVLCardView.onSizeChanged} 只在卡片第一次量尺寸时回调一次，
     * 那时 Litho 还没挂载，所以这一次必然是 {@code no_litho_root}。真正要判断的是
     * "后面几次回调为什么也没找到" —— 只靠 ok/miss 统计看不出来，必须把中间结果打出来。
     */
    private fun probeNoRoot(anyInside: View, vl: View?, header: View?, litho: View?,
                            root: ViewGroup?) {
        if (probeBudget <= 0) return
        probeBudget--
        var vlKids = -1
        var lithoKids = -1
        var rootKids = -1
        var hdrKids = -1
        try {
            if (vl is ViewGroup) vlKids = vl.childCount
        } catch (ignored: Throwable) {
        }
        try {
            if (litho is ViewGroup) lithoKids = litho.childCount
        } catch (ignored: Throwable) {
        }
        try {
            if (root != null) rootKids = root.childCount
        } catch (ignored: Throwable) {
        }
        try {
            if (header is ViewGroup) hdrKids = header.childCount
        } catch (ignored: Throwable) {
        }
        H.log(
            Log.INFO, MainHook.TAG, "homecard probe in="
                    + anyInside.javaClass.simpleName
                    + " vl=" + (if (vl == null) "null" else vl.javaClass.simpleName) + "/" + vlKids
                    + " hdr=" + (if (header == null) "null" else header.javaClass.simpleName) + "/" + hdrKids
                    + " litho=" + (if (litho == null) "null" else litho.javaClass.name) + "/" + lithoKids
                    + " root=" + (if (root == null) "null" else root.javaClass.simpleName) + "/" + rootKids
        )
    }

    /** 状态只在变化时打一条 logcat。 */
    private fun noteState(state: String) {
        Diag.note("homecard_sections", state)
        if (state != lastSectionState) {
            lastSectionState = state
            H.log(Log.INFO, MainHook.TAG, "homecard sections " + state)
        }
    }

    /**
     * 布局回调里允许的"完整解析"次数（每次低频入口重新充满）。
     *
     * <p>Litho 的组件树有几千个节点，认不出结构时如果每次布局都去遍历一遍，
     * 会把地图直接拖卡（LO 实测"非常非常卡"）。低频入口（卡片建出来 / init /
     * updateData / 开关变化 / 延迟补刀）会把这个预算重新充满。
     */
    private const val RESOLVE_BUDGET = 3

    @Volatile
    private var resolveBudget = RESOLVE_BUDGET

    /** 取证预算：认不出 Litho 结构时最多打几条 probe 日志。 */
    @Volatile
    private var probeBudget = 10

    private fun installDragLimit(cl: ClassLoader) = TmapPanelFit.install(cl)

    private fun captureDragLimit(header: View?) = TmapPanelFit.request(header)

    @JvmStatic fun contentResolved(): Boolean = !Cfg.visible(Spec.K_HOME_FAV) ||
        SECTIONS.values.any { it == SEC_FAV }

    /** Litho can draw a section with drawables and zero Android child views. */
    @JvmStatic fun visibleSectionBottom(ancestor: View): Int {
        var end = -1
        for (view in ArrayList(SECTIONS.keys)) {
            end = maxOf(end, TmapPanelContent.boxBottom(view, ancestor))
        }
        return end
    }

    /** 判定一个根 ComponentHost 的直接子节点属于哪个区块（认不出返回 null = 不碰）。 */
    private fun sectionOf(v: View?): String? {
        if (hasAny(v, FEED_MARKS)) return SEC_FEED
        if (hasAny(v, NOT_FAV_MARKS)) return null   // 带列表/横向滚动 → 不是「收藏与关注」
        // Litho draws these labels as drawables, not Android TextViews. Image-only detection
        // also matches the feed's loading/footer host, whose height can fill the viewport.
        if (hasFavText(v, 0, intArrayOf(180)) || hasAddressActions(v, 0, intArrayOf(180)))
            return SEC_FAV
        return null
    }

    /** Native Home/Company are two sibling clickable icon rows; feed footers have one action. */
    private fun hasAddressActions(v: View?, depth: Int, budget: IntArray): Boolean {
        if (v !is ViewGroup || depth > 14 || budget[0]-- <= 0) return false
        if (v.childCount == 2) {
            val home = v.getChildAt(0)
            val company = v.getChildAt(1)
            if (home.isClickable && company.isClickable &&
                hasAddressIcon(home, 0) && hasAddressIcon(company, 0)) return true
        }
        for (i in 0 until v.childCount) {
            if (hasAddressActions(v.getChildAt(i), depth + 1, budget)) return true
        }
        return false
    }

    private fun hasAddressIcon(v: View, depth: Int): Boolean {
        if (depth > 14) return false
        if (v is ImageView || v.javaClass.name ==
            "com.tencent.vectorlayout.vlcomponent.image.VLImageView") return true
        if (v is ViewGroup) for (i in 0 until v.childCount) {
            if (hasAddressIcon(v.getChildAt(i), depth + 1)) return true
        }
        return false
    }

    private fun hasFavText(v: View?, depth: Int, budget: IntArray): Boolean {
        if (v == null || depth > 14 || budget[0]-- <= 0) return false
        val items = H.call(H.call(v, "getTextContent"), "getTextItems") as? List<*>
        if (items != null && items.any {
            val text = it?.toString() ?: ""
            text.contains("收藏与关注") || text.contains("设置家") || text.contains("设置公司")
        }) return true
        if (v is TextView && isFavText(v.text)) return true
        if (v is ViewGroup) for (i in 0 until v.childCount) {
            if (hasFavText(v.getChildAt(i), depth + 1, budget)) return true
        }
        return false
    }

    private fun hasAny(v: View?, classes: Array<String>): Boolean {
        for (i in classes.indices) {
            if (findByClass(v, classes[i], 0) != null) return true
        }
        return false
    }

    /** 收 / 放一个区块；只记录和恢复<b>我们改过</b>的可见性。 */
    private fun setSection(v: View?, visible: Boolean, kind: String): Boolean {
        if (v == null) return false
        try {
            if (visible) {
                if (kind == HIDDEN[v]?.kind) {
                    restoreOwned(v)
                    H.log(Log.INFO, MainHook.TAG, "homecard SHOW section=" + kind)
                    return true
                }
                return false
            }
            if (v.visibility != View.GONE) {
                hideOwned(v, kind)
                H.log(
                    Log.INFO, MainHook.TAG, "homecard HIDE section=" + kind
                            + " cls=" + v.javaClass.simpleName
                )
                return true
            }
        } catch (ignored: Throwable) {
        }
        return false
    }

    /** 开关重开：把本模块收过的区块放回去。 */
    private fun restoreSections() {
        val keys: List<View>
        synchronized(HIDDEN) { keys = ArrayList(HIDDEN.keys) }
        for (i in keys.indices) {
            val v = keys[i]
            // 弱引用表的 key 一律非 null（只有 setSection / hideOnce 会 put）：
            // Java 版这里那句 HIDDEN.remove(null) 是不可达的防御分支，放行效果等同 continue。
            try {
                restoreOwned(v)
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun hideOwned(view: View, kind: String) {
        val original = HIDDEN[view]?.visibility ?: view.visibility
        HIDDEN[view] = Hidden(kind, original)
        view.visibility = View.GONE
    }

    private fun restoreOwned(view: View) {
        val state = HIDDEN.remove(view) ?: return
        if (view.visibility == View.GONE) view.visibility = state.visibility
    }

    /** 收一次可见性（认不出区块结构时的兜底）。 */
    private fun hideOnce(v: View?, why: String) {
        if (v == null) return
        try {
            if (v.visibility == View.GONE) return
            hideOwned(v, "whole")
            H.log(
                Log.INFO, MainHook.TAG, "homecard HIT why=" + why
                        + " id=" + idOf(v) + " cls=" + v.javaClass.simpleName
            )
        } catch (ignored: Throwable) {
        }
    }

    /** 从 {@code ewt} 实例取卡片载体（字段 {@code ak}，退路是它持有的根视图）。 */
    private fun headerOf(self: Any?): View? {
        if (self is View) return self
        val v = H.field(self, CARD_HEADER_FIELD)
        if (v is View) return v
        return viewOf(self)
    }

    /** 这个 View 是不是某个类（含父类，按继承链判断）。 */
    private fun classIs(v: View?, name: String): Boolean {
        if (v == null) return false
        var node: Class<*>? = v.javaClass
        while (node != null) {
            val k: Class<*> = node
            if (name == k.name) return true
            node = k.superclass
        }
        return false
    }

    /** 深度优先按类名找节点（含自身，带节点预算避免深树遍历卡顿）。 */
    private fun findByClass(v: View?, cls: String, depth: Int, budget: IntArray = intArrayOf(400)): View? {
        if (v == null || depth > 14 || budget[0]-- <= 0) return null
        if (cls == v.javaClass.name) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val r = findByClass(v.getChildAt(i), cls, depth + 1, budget)
                if (r != null) return r
            }
        }
        return null
    }

    /** LithoView 的第一个 ComponentHost 子节点 = 组件树的根。 */
    private fun firstHost(litho: View?): ViewGroup? {
        if (litho !is ViewGroup) return null
        for (i in 0 until litho.childCount) {
            val c = litho.getChildAt(i)
            if (c is ViewGroup && COMPONENT_HOST == c.javaClass.name) {
                return c
            }
        }
        return null
    }

    // ══════════════════════════════════════════════════════════════════
    // 设置家 / 设置公司 —— 收口
    // ══════════════════════════════════════════════════════════════════

    /**
     * 字段法：GONE {@code aH}（家行）与 {@code aB}（公司行）。
     *
     * <p>注意这只是第一层 —— 真机 PATH 证明外层还有行容器（展开态 {@code #expanding_default}），
     * 所以必须配合 [scheduleFavHide] 的 LCA 法才真正生效。
     */
    private fun applyHomeFav(self: Any?) {
        if (self == null) return
        CONTROLLERS[self] = true
        if (Cfg.visible(Spec.K_HOME_FAV, true)) {
            restoreLegacy()
            return
        }
        // ① 主收口：VL 卡片里的「收藏与关注」区块（标题 + 设置家/设置公司一行）
        applySections(headerOf(self))
        var hid = 0
        for (i in FAV_ROW_FIELDS.indices) {
            val row = H.field(self, FAV_ROW_FIELDS[i])
            if (row !is View) continue
            try {
                if (row.visibility != View.GONE) {
                    hideOwned(row, "legacy")

                }
                hid++
            } catch (ignored: Throwable) {
            }
        }
        H.log(
            Log.INFO, MainHook.TAG, "homefav fields=" + hid
                    + " switch=" + (if (Cfg.visible(Spec.K_HOME_FAV, true)) "on" else "off")
        )
    }

    /** dex 实证：aH=家行 LinearLayout，aB=公司行 LinearLayout（ewt 字段表） */
    private val CONTROLLERS = WeakHashMap<Any, Boolean>()

    private fun restoreLegacy() {
        for (view in ArrayList(HIDDEN.keys)) {
            if (HIDDEN[view]?.kind == "legacy") {
                restoreOwned(view)
            }
        }
    }

    private val FAV_ROW_FIELDS = arrayOf("aH", "aB")

    /**
     * 延迟收口：等腾讯把这一块摆回来之后再收一次。
     *
     * <p>为什么要多轮：这一块的数据是异步到的（{@code cardList:newMessage} 事件到达后
     * 才渲染「收藏与关注 / 大家都在看 / 推荐卡片」），而 RecyclerView 的 header 也可能
     * 在重绑时被重新摆出来。多轮收口覆盖「数据到达」「重绑」「下拉展开/收起」三种时机。
     *
     * <p>每轮都先按字段/ID 收 VL 卡片，再跑旧版原生行的 LCA 兜底。
     */
    private fun scheduleFavHide(self: Any?) {
        if (self == null) return
        if (Cfg.visible(Spec.K_HOME_FAV, true) && Cfg.visible(Spec.K_HOME_FEED)) return
        val root = viewOf(self) ?: return
        val gen = synchronized(favHideGen) {
            ((favHideGen[root] ?: 0) + 1).also { favHideGen[root] = it }
        }
        for (delay in longArrayOf(120L, 800L)) {
            root.postDelayed(object : Runnable {
                override fun run() {
                    if (synchronized(favHideGen) { favHideGen[root] != gen } || !root.isAttachedToWindow) return
                    applySections(headerOf(self))
                    if (Cfg.visible(Spec.K_HOME_FAV, true)) return
                    val hits = IntArray(1)
                    hideByLca(root, hits)
                    if (hits[0] > 0 && Cfg.debug()) {
                        H.log(
                            Log.INFO, MainHook.TAG,
                            "homefav_lca@" + delay + " hid=" + hits[0]
                        )
                    }
                }
            }, delay)
        }
    }

    /**
     * LCA 法（2026-10-14 按真机 FAVCOUNT 证据修正）。
     *
     * <p>真机链路（logcat FAVCOUNT 实证）：
     * <pre>
     *   tv_home_back_card_expanding(0)              ← 整块卡片容器（VISIBLE）
     *     └ expanding_default(8)                   ← 已 GONE，但不是那一行
     *         ├ tv_home_card_add_home_expanding(8) → TextView[设置家]
     *         └ tv_home_card_add_company_expanding(8) → TextView[设置公司/学校]
     * </pre>
     * 上一版把 {@code expanding_default} 藏了，行还在 —— 因为真正占位的是
     * {@code tv_home_back_card_expanding} 自己。但它里面还含标题「收藏与关注」，
     * 整块藏会把标题一起弄没（真机误伤过）。
     *
     * <p>正解：爬到<b>含两个锚点的最深公共祖先</b>就停 —— 即 {@code expanding_default}
     * 这层本身没错，但它已被证明不是占位节点。所以规则改为：
     * 找到 {@code tv_home_back_card_*} 容器后，把它<b>除标题兄弟外的那个子节点</b>藏掉；
     * 若只有一个子节点且含全部锚点，就藏这个子节点。
     */
    private fun hideByLca(root: View, hits: IntArray) {
        if (root !is ViewGroup || Cfg.visible(Spec.K_HOME_FAV, true)) return
        val anchors = ArrayList<View>(4)
        collectFavText(root, 0, anchors)
        if (anchors.isEmpty()) return
        val first = anchors[0]
        // 从锚点往上爬到卡片根（tv_home_back_card_*）
        var cardRoot: View? = null
        var cur: View? = first
        var i = 0
        while (i < 14 && cur != null) {
            val id = idOf(cur)
            if (id != null && id.contains(CARD_ROOT_MARK)) {
                cardRoot = cur
                break
            }
            val p = cur.parent
            cur = if (p is View) p else null
            i++
        }
        val cr = cardRoot
        if (cr == null || cr !is ViewGroup) return
        // 在卡片根下找"含锚点且不是标题"的子节点
        val g = cr
        var target: View? = null
        for (j in 0 until g.childCount) {
            val c = g.getChildAt(j)
            if (c == null || c === first) continue
            val sub = ArrayList<View>(4)
            if (c is TextView) {
                if (isFavText(c.text)) sub.add(c)
            } else if (c is ViewGroup) {
                collectFavText(c, 0, sub)
            }
            if (sub.isEmpty()) continue
            // 该子节点含锚点 → 它就是要藏的"那一行"（标题兄弟不含锚点，自动跳过）
            target = c
            break
        }
        if (target == null || target === cr || target === root) return
        try {
            if (target.visibility != View.GONE) {
                hideOwned(target, "legacy")

                hits[0]++
                H.log(
                    Log.INFO, MainHook.TAG, "homefav_row HIT id=" + idOf(target)
                            + " cls=" + target.javaClass.simpleName
                            + " childCount=" + (if (target is ViewGroup) target.childCount else -1)
                )
            }
        } catch (ignored: Throwable) {
        }

        // ── 兜底：Kuikly 自绘节点 ──────────────────────────────────────
        // 真机 CARDROOT 取证（logcat）显示卡片根 tv_home_back_card_expanding 的三个子节点：
        //   [0] View(0) id=null                     ← Kuikly 渲染容器，屏幕上那一行就是它画的
        //   [1] LinearLayout(8) id=tv_home_card_ziyuanTitle   ← 已 GONE（废弃）
        //   [2] LinearLayout(8) id=expanding_default          ← 已 GONE（废弃）
        // 只 GONE 那两个有 id 的废弃节点对屏幕毫无影响 —— 这就是"开关看起来无效"的最终原因。
        // 所以必须把 children[0] 这个无 id 的 Kuikly View 也收掉。
        if (hits[0] == 0) {
            val cg2 = cr
            for (j in 0 until cg2.childCount) {
                val c = cg2.getChildAt(j)
                if (c == null) continue
                val cid = idOf(c)
                if (cid == null && c.visibility != View.GONE) {
                    // 无 id 的 Kuikly 渲染容器
                    try {
                        hideOwned(c, "legacy")

                        hits[0]++
                        H.log(
                            Log.INFO, MainHook.TAG, "homefav_kuikly HIT cls="
                                    + c.javaClass.name + " childCount="
                                    + (if (c is ViewGroup) c.childCount else -1)
                        )
                    } catch (ignored: Throwable) {
                    }
                    break
                }
            }
        }
    }

    /** 收集文案命中的 TextView（深度有界，避免全树扫描）。 */
    private fun collectFavText(g: ViewGroup, depth: Int, out: MutableList<View>) {
        if (depth > 22 || out.size > 6) return
        for (i in 0 until g.childCount) {
            val c = g.getChildAt(i)
            if (c == null) continue
            if (c is TextView && isFavText(c.text)) out.add(c)
            else if (c is ViewGroup) collectFavText(c, depth + 1, out)
        }
    }

    /** 子树里是否含"另一个"锚点（LCA 判定用）。 */
    private fun containsOtherFav(v: View?, first: View): Boolean {
        if (v !is ViewGroup) return false
        val all = ArrayList<View>(6)
        collectFavText(v, 0, all)
        for (i in all.indices) {
            if (all[i] !== first) return true
        }
        return false
    }

    /** 卡片根下含锚点的直接子节点（退路用）。 */
    private fun childContainingFav(g: ViewGroup, first: View): View? {
        for (i in 0 until g.childCount) {
            val c = g.getChildAt(i)
            if (c == null || c === first) continue
            val all = ArrayList<View>(4)
            if (c is TextView) {
                if (isFavText(c.text)) return c
            } else if (c is ViewGroup) {
                collectFavText(c, 0, all)
                if (!all.isEmpty()) return c
            }
        }
        return null
    }

    private fun isFavText(t: CharSequence?): Boolean {
        if (t == null) return false
        val s = t.toString().trim()
        if (s.length == 0 || s.length > 12) return false
        for (i in FAV_TEXTS.indices) {
            if (s.contains(FAV_TEXTS[i])) return true
        }
        return false
    }

    private fun idOf(v: View?): String? {
        if (v == null) return null
        val id = v.id
        if (id == View.NO_ID || id == 0) return null
        ID_NAMES[id]?.let { return if (it.isEmpty()) null else it }
        val resolved = try {
            val nm = v.resources.getResourceName(id)
            if (nm == null) "" else {
                val s = nm.indexOf('/')
                if (s > 0) nm.substring(s + 1) else nm
            }
        } catch (_: Throwable) {
            ""
        }
        ID_NAMES.putIfAbsent(id, resolved)
        return if (resolved.isEmpty()) null else resolved
    }

    /** 取证：统计树上"设置家"锚点数量，并打出每条的 id 链。 */
    private fun countFav(v: View?, depth: Int, sb: StringBuilder, n: IntArray) {
        if (v == null || depth > 22 || sb.length > 1400) return
        if (v is TextView && isFavText(v.text)) {
            n[0]++
            if (sb.length > 0) sb.append(" || ")
            sb.append(idChain(v))
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) countFav(v.getChildAt(i), depth + 1, sb, n)
        }
    }

    /** 找 tv_home_back_card_* 卡片根容器。 */
    private fun findCardRoot(v: View?, depth: Int): View? {
        if (v == null || depth > 22) return null
        val id = idOf(v)
        if (id != null && id.contains(CARD_ROOT_MARK)) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val r = findCardRoot(v.getChildAt(i), depth + 1)
                if (r != null) return r
            }
        }
        return null
    }

    /** 从该节点往上打到根的 id 链。 */
    private fun idChain(v: View): String {
        val sb = StringBuilder(200)
        var cur: View? = v
        var i = 0
        while (i < 12 && cur != null) {
            val id = idOf(cur)
            if (sb.length > 0) sb.append('<')
            sb.append(if (id == null) cur.javaClass.simpleName else id)
                .append('(').append(cur.visibility).append(')')
            val p = cur.parent
            cur = if (p is View) p else null
            i++
        }
        return sb.toString()
    }

    /** 从 ewt 实例取它当前持有的根视图（三个候选字段，实证自 createView 的 iput）。 */
    private fun viewOf(ewt: Any?): View? {
        for (i in ROOT_FIELDS.indices) {
            val v = H.field(ewt, ROOT_FIELDS[i])
            if (v is View) return v
        }
        return null
    }

    // ══════════════════════════════════════════════════════════════════
    // 首页下方推荐信息流卡片（K_HOME_FEED）
    // ══════════════════════════════════════════════════════════════════

    private fun installFeedFilter(cl: ClassLoader) {
        filterTransform(cl)
        filterPresenter(cl)
    }

    /** ① 数据层：gcn/gcd.a(ArrayList)List —— 服务端 Card → iri/irr 的唯一转换点。 */
    private fun filterTransform(cl: ClassLoader) {
        val g = resolveTransform(cl)
        if (g == null) {
            Diag.note("homefeed_hook", "miss_transform")
            return
        }
        H.hookSig(g, "a", "tmap_homefeed", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                if (Cfg.visible(Spec.K_HOME_FEED)) return result
                if (result !is List<*>) return result
                val dropped = dropFeedCards(result)
                if (dropped > 0) {
                    H.log(Log.INFO, MainHook.TAG, "homefeed " + g.simpleName + " dropped=" + dropped)
                }
                return result
            }
        }, java.util.ArrayList::class.java)
        Diag.note("homefeed_hook", g.simpleName + ".a(ArrayList)")
    }

    /** ② UI 层：HomeCardPresenter.e(List) → adapter.addOrUpdateHeaders（双保险）。 */
    private fun filterPresenter(cl: ClassLoader) {
        val p = H.cls(cl, CARD_PRESENTER)
        H.hookSig(p, "e", "tmap_homefeed_ui", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val arg = chain.getArg(0)
                if (!Cfg.visible(Spec.K_HOME_FEED) && arg is List<*>) {
                    val dropped = dropFeedCards(arg)
                    if (dropped > 0) {
                        H.log(Log.INFO, MainHook.TAG, "homefeed_ui dropped=" + dropped)
                    }
                }
                return chain.proceed()
            }
        }, java.util.List::class.java)
    }

    @Suppress("UNCHECKED_CAST")
    private fun dropFeedCards(cards: List<*>): Int {
        var dropped = 0
        val it = (cards as MutableList<Any?>).iterator()
        while (it.hasNext()) {
            val c = it.next()
            if (isFeedCard(c)) {
                try {
                    it.remove()
                    dropped++
                } catch (ignored: Throwable) {
                }
            }
        }
        return dropped
    }

    /**
     * 是否「下方推荐信息流」卡片。
     *
     * <p>判据 {@code iri.j}（= {@code Card.cardName}，服务端下发）。
     * 认不出就<b>保留</b> —— 宁可这个开关没效果，也不能把通勤卡/实时公交误删。
     */
    private fun isFeedCard(iri: Any?): Boolean {
        if (iri == null) return false
        val name = H.field(iri, "j")
        if (name !is String) return false
        val n = name.lowercase()
        if (n.length == 0) return false
        for (i in FEED_CARD_NAMES.indices) {
            if (n.contains(FEED_CARD_NAMES[i])) return true
        }
        return false
    }

    // ══════════════════════════════════════════════════════════════════
    // 开关变化后即时恢复（不必重开地图）
    // ══════════════════════════════════════════════════════════════════

    @JvmStatic
    fun refresh() {
        val favOn = Cfg.visible(Spec.K_HOME_FAV, true)
        val feedOn = Cfg.visible(Spec.K_HOME_FEED)
        // 两个都开 → 先恢复，再按区块收口；只要有一个关着就走 applySections 的收口分支。
        if (favOn && feedOn) restoreSections()
        if (favOn) restoreLegacy()
        for (controller in ArrayList(CONTROLLERS.keys)) applyHomeFav(controller)
        val header = lastHeader.get()
        if (header != null) applySections(header)
        TmapTools.homeContentChanged()
        Diag.note("homefav_switch", if (favOn) "on" else "off")
        Diag.note("homefeed_switch", if (feedOn) "on" else "off")
    }

    // ══════════════════════════════════════════════════════════════════
    // 只读诊断（排障用）
    // ══════════════════════════════════════════════════════════════════

    private fun argsOf(chain: XposedInterface.Chain): Array<Any?> {
        try {
            val list = chain.getArgs()
            if (list == null) return arrayOfNulls(0)
            val out = arrayOfNulls<Any?>(list.size)
            for (i in list.indices) out[i] = list[i]
            return out
        } catch (ignored: Throwable) {
        }
        return arrayOfNulls(0)
    }

    private fun labels(root: ViewGroup?, depth: Int): String {
        if (root == null || depth > 10) return ""
        val sb = StringBuilder()
        try {
            var i = 0
            while (i < root.childCount && sb.length < 200) {
                val child = root.getChildAt(i)
                if (child != null) {
                    if (child is TextView) {
                        val t = child.text
                        if (t != null && t.length > 0) {
                            if (sb.length > 0) sb.append('|')
                            sb.append(t)
                        }
                    } else if (child is ViewGroup) {
                        val sub = labels(child, depth + 1)
                        if (sub.length > 0) {
                            if (sb.length > 0) sb.append('|')
                            sb.append(sub)
                        }
                    }
                }
                i++
            }
        } catch (t: Throwable) {
            H.log(Log.WARN, MainHook.TAG, "tmap_homefav: labels failed " + t)
        }
        return sb.toString()
    }
}
