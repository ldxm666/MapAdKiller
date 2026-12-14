package org.navkit.geoassist

import android.view.View
import android.view.ViewGroup
import android.view.MotionEvent
import android.view.ViewTreeObserver
import java.lang.ref.WeakReference
import java.util.WeakHashMap

import io.github.libxposed.api.XposedInterface

/**
 * The original 115 dp cap leaves a narrow selected pill after removing tabs.
 *
 * <p>另外：**只剩「首页」(Main) 一个标签时，整条底部栏隐藏**，而不是留一个孤立图标。
 * 只隐藏 4 个 tab 是不够的 —— `tabContainer` 自带皮肤背景、
 * elevation 阴影和左右 padding，它们会原样留在屏幕上，也就是用户看到的「孤零零一个首页
 * 图标 + 一条空条」。所以「只剩一个」必须把 `LiteTabBar` 整个 GONE，并把自身与
 * 宿主包装容器的高度归零（宿主可能按固定高度预留空间 ⇒ 地图底部出现白条）。
 */
object AmapTabLayout {
    @JvmStatic
    fun install(cl: ClassLoader) {
        val barClass = H.cls(cl, "com.autonavi.bundle.uitemplate.tab.LiteTabBar")
        H.hookSig(barClass, "init", "amap_tab_padding",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    // Keep the host's complete model/view/controller list. Filtering at init
                    // destroys disabled tabs and makes re-enabling them impossible until restart.
                    // GONE children retain their native indices and LinearLayout redistributes
                    // the remaining weights without rebuilding callbacks or the selected model.
                    val result = chain.proceed()
                    val container = H.getObjectField(chain.getThisObject(), "tabContainer")
                    if (container is View) container.setPadding(0, 0, 0, 0)
                    settle(chain.getThisObject())
                    return result
                }
            }, java.util.List::class.java)
        // 兜底一：`init` 之后宿主还可能 setVisibility(VISIBLE)、或在重新进入首页时把底部栏
        // 重新 attach 回来。`onAttachedToWindow` 是 LiteTabBar **自己声明**的方法
        // （`public onAttachedToWindow()V`，17.02 classes5 实测），所以 getDeclaredMethod 拿得到；
        // 每次 attach 都重新挂一次布局复核（detach 会销毁旧 ViewTreeObserver）。
        H.hookSig(barClass, "onAttachedToWindow", "amap_tab_bar_attach", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                settle(chain.getThisObject())
                return result
            }
        })
        val click = H.cls(cl, "com.autonavi.bundle.uitemplate.tab.LiteTabBar\$c")
        for (method in arrayOf("onTabClick", "onTabDoubleClick")) H.hookSig(click, method, "amap_tab_click_" + method, object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val tab = H.getObjectField(chain.getThisObject(), "a")
                val displayed = viewId(chain.getArg(0) as View)
                if (displayed.isNotEmpty()) return if (visible(displayed) && displayed == tabId(tab)) chain.proceed() else null
                return if (visible(tabId(tab))) chain.proceed() else null
            }
        }, View::class.java)
        // ★ 17.01 适配：17.00 的 tab 模型类叫 `th6`，17.01 变成 `re6`。
        // 单字母混淆类名每版必变，而下面 4 个 dispatchTab* 钩子全部被 `if (tab != null)`
        // 守着 —— 名字一错不是报错，而是**整体静默跳过**，表现为「底部 tab 隐藏开关点了没反应」。
        // 所以这里不硬编码：先从 `LiteTabBar.dispatchTabClickBefore` / `dispatchTabClick`
        // 的真实参数表反推模型类，再退回混淆类名候选。
        // 抗混淆锚点：`LiteTabBar` 是稳定类名，它的 `dispatchTab*(…,X)` 里的 X 就是 tab 模型类。
        val tab = dispatchTabModel(cl)
        val bar = H.cls(cl, "com.autonavi.bundle.uitemplate.tab.LiteTabBar")
        val layout = H.cls(cl, "com.autonavi.bundle.uitemplate.tab.view.TabItemLayoutV2")
        H.hookSig(layout, "setTabId", "amap_embedded_home_entry", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                val view = chain.getThisObject() as View
                val id = chain.getArg(0) as? String
                if (id != null) synchronized(viewIds) { viewIds[view] = id }
                // BootHomeTabPage's default page is the stable Main tab and cannot be hidden.
                if ("Main" == chain.getArg(0))
                    org.navkit.core.EmbeddedSettings.bindEntry(chain.getThisObject() as View, MainHook.PKG_AMAP)
                return result
            }
        }, String::class.java)
        H.hookSig(layout, "onTouchEvent", "amap_embedded_home_touch", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                return if (org.navkit.core.EmbeddedSettings.consumeEntryTouch(
                                chain.getThisObject() as View, chain.getArg(0) as MotionEvent)) true else chain.proceed()
            }
        }, MotionEvent::class.java)
        if (tab != null) {
            val dispatch: XposedInterface.Hooker = object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val model = chain.getArg(chain.getArgs().size - 1)
                    return if (visible(tabId(model))) chain.proceed() else null
                }
            }
            H.hookSig(bar, "dispatchTabClick", "amap_tab_dispatch", dispatch, tab)
            H.hookSig(bar, "dispatchTabClick", "amap_tab_dispatch_event", dispatch, Int::class.javaPrimitiveType, tab)
            H.hookSig(bar, "dispatchTabClickBefore", "amap_tab_dispatch_before", dispatch, tab)
        }
        if (tab != null) H.hookSig(H.cls(cl, "com.autonavi.bundle.uitemplate.tab.LiteTabBar"), "dispatchTabTouchEvent", "amap_tab_touch", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                return if (visible(tabId(chain.getArg(0)))) chain.proceed() else true
            }
        }, tab, View::class.java, MotionEvent::class.java)
        H.hookSig(H.cls(cl, "com.autonavi.bundle.uitemplate.tab.view.TabItemLayoutV2"),
            "applyAmapEdgeContentOffset", "amap_tab_center", H.VOID)
        H.hookSig(H.cls(cl, "com.autonavi.bundle.uitemplate.tab.view.TabFocusBackgroundViewHolder"),
            "d", "amap_tab_focus_edges", object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val image = H.getObjectField(chain.getThisObject(), "d")
                    if (image is View) applyFocusInset(image)
                    return null
                }
            })
        H.hookSig(H.cls(cl, "com.autonavi.bundle.uitemplate.tab.view.TabItemLayoutV2"), "onMeasure",
            "amap_tab_background", object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.getThisObject() as View
                    val id = tabBackgroundId(view)
                    val background: View? = if (id == 0) null else view.findViewById(id)
                    if (background != null) {
                        val lp: ViewGroup.LayoutParams = background.layoutParams
                        val inset = dp2px(view, TAB_FOCUS_INSET_DP)
                        val hostH = View.MeasureSpec.getSize(chain.getArg(1) as Int)
                        val defaultH = dp2px(view, TAB_BG_HEIGHT_DP)
                        val targetH = if (hostH > inset * 2) Math.min(defaultH, hostH - inset * 2) else defaultH
                        var changed = false
                        if (lp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                            changed = true
                        }
                        // Keep the native 51dp pill height inside the 60dp outer capsule (4.5dp
                        // vertical inset) so its 25.5dp radius stays concentric with the 30dp
                        // outer capsule and never overflows the rounded corners.
                        if (lp.height != targetH) {
                            lp.height = targetH
                            changed = true
                        }
                        if (changed) background.layoutParams = lp
                        if (background is ViewGroup) {
                            for (i in 0 until background.childCount) {
                                applyFocusInset(background.getChildAt(i), targetH)
                            }
                        }
                    }
                    return chain.proceed()
                }
            }, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
    }

    private const val TAB_BG_HEIGHT_DP = 51f
    private const val TAB_FOCUS_INSET_DP = 4.5f

    private fun dp2px(view: View, dp: Float): Int {
        val density = view.resources?.displayMetrics?.density ?: 1f
        return Math.round(dp * density)
    }

    /**
     * Keep the selected focus pill concentrically inset inside the 60dp outer capsule
     * (4.5dp on left/right matching the 4.5dp top/bottom inset from the 51dp bg layer),
     * preventing negative host margins or zero-margin 25.5dp corners from spilling outside
     * the 30dp outer capsule edge when tabs are hidden.
     */
    private fun applyFocusInset(image: View, targetHeightPx: Int = 0) {
        val inset = dp2px(image, TAB_FOCUS_INSET_DP)
        val lp = image.layoutParams
        if (lp is ViewGroup.MarginLayoutParams) {
            val needUpdate = lp.width != ViewGroup.LayoutParams.MATCH_PARENT
                    || lp.height != ViewGroup.LayoutParams.MATCH_PARENT
                    || lp.marginStart != inset || lp.marginEnd != inset
                    || lp.leftMargin != inset || lp.rightMargin != inset
                    || lp.topMargin != 0 || lp.bottomMargin != 0
            if (needUpdate) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                lp.setMargins(inset, 0, inset, 0)
                lp.marginStart = inset
                lp.marginEnd = inset
                image.layoutParams = lp
            }
        }
        val bg = image.background
        if (bg is android.graphics.drawable.GradientDrawable) {
            val h = if (targetHeightPx > 0) targetHeightPx else dp2px(image, TAB_BG_HEIGHT_DP)
            val radius = h / 2f
            if (Math.abs(bg.cornerRadius - radius) > 0.5f) {
                bg.cornerRadius = radius
            }
        }
    }

    private fun tabId(tab: Any?): String {
        if (tab == null) return ""
        val id = H.getObjectField(tab, "a")
        return id?.toString() ?: ""
    }

    /**
     * `tab_bg_layer` 的资源 id，整个进程只解析一次。
     *
     * <p>原来是每次 onMeasure 都调 `Resources.getIdentifier(name, type, pkg)` ——
     * 那是一次真正的资源表查询（遍历/二分 type 表与 entry 表，还要拼字符串比较），
     * 而 onMeasure 在滑动、指示器动画、面板展开收起时每秒会跑几十上百次。
     * 同一个包名下的 id 恒定，缓存后每帧成本从「一次资源表查询」降为「一次 volatile 读」。
     *
     * <p>解析失败（=0）也照样记下：那说明这个版本没有该资源，重复查询只会更慢。
     * 行为与旧实现完全一致（拿到 0 时同样跳过），所以不需要开关。
     */
    @Volatile
    private var tabBgResolved = false
    @Volatile
    private var tabBgId = 0

    private fun tabBackgroundId(view: View): Int {
        if (tabBgResolved) return tabBgId
        synchronized(this) {
            if (tabBgResolved) return tabBgId
            var id = 0
            try {
                id = view.resources.getIdentifier("tab_bg_layer", "id", MainHook.PKG_AMAP)
            } catch (ignored: Throwable) {
                id = 0
            }
            tabBgId = id
            tabBgResolved = true
            return id
        }
    }

    private val viewIds = WeakHashMap<View, String>()

    private fun viewId(view: View?): String {
        if (view == null) return ""
        synchronized(viewIds) { viewIds[view]?.let { return it } }
        // 17.02 CN and Play expose setTabId + a private tabId field, but NO getTabId.
        val stored = H.getObjectField(view, "tabId") as? String
        if (stored != null) {
            synchronized(viewIds) { viewIds[view] = stored }
            return stored
        }
        try {
            return view.javaClass.getMethod("getTabId").invoke(view).toString()
        } catch (ignored: Exception) {
            return ""
        }
    }

    private fun visible(id: String?): Boolean {
        val label = if ("Nearby" == id) "探索" else if ("Message" == id) "长按说话"
        else if ("Taxi" == id) "打车" else if ("Mine" == id) "我的" else null
        return label == null || Config.tabVisible(label)
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 只剩「首页」时整条底部栏隐藏
    // ══════════════════════════════════════════════════════════════════════════
    //
    // 判定只看**这个 LiteTabBar 实例自己的事实**，不用全局状态：
    //   ids   = 宿主原生模型列表的完整 id（包括当前被隐藏的标签）；
    //   extra = init 参数里有多少个本模块不认识的标签。
    // 每次复核时按当前配置重新数一遍 ids：`live = ids 里仍 visible 的个数`。
    //   live <= 1  ⇒ 只剩「首页」⇒ 整条栏 GONE（这就是 Bug3 的验收条件）；
    //   extra > 0  ⇒ 栏里还有本模块管不到的标签（新版本多出来的），**永不整条隐藏**。
    //
    // 为什么不用「配置里开了几个开关」当门槛：宿主给的 tab 列表不是固定的 —— 17.02 实测
    // 同一台设备可能只给「首页 + 我的」两个 tab，此时把「我的」关掉后 kept 只剩 Main，
    // 但「探索/长按说话/打车」三个键仍是默认 true ⇒ 配置总数算出 4 ⇒ 永不隐藏 ⇒ bug 还在。
    // 只有按宿主实际提供的 id 数才两种形态都对；关闭的 View 保留原生索引以支持恢复。
    //
    // 用 id 实时重算而不是只在 init 时算一次，是为了**关闭方向实时生效**：用户把标签逐个
    // 关到只剩首页时，布局复核那一帧就会把整条栏收掉，不用退出首页。
    //
    // 防抖/幂等：hide()/show() 只在状态真的变了时才动 View，`applying` 兜住递归
    // （setLayoutParams → requestLayout → onGlobalLayout → apply 这条环）。
    private class BarState {
        var built: Int = -1              // 原生 tab 数（日志/排查用）
        var extra: Int = 0               // init 参数里本模块不认识的标签数；>0 ⇒ 永不整条隐藏
        var ids: Array<String>? = null   // 完整模型 id，用来实时算「现在还剩几个标签」
        var selfHeight: Int = Integer.MIN_VALUE    // 隐藏前 LiteTabBar 自己的 lp.height
        var parentHeight: Int = Integer.MIN_VALUE  // 隐藏前宿主包装容器（若唯一子 View）的 lp.height
        var hidden: Boolean = false      // 是否由**我们**隐藏（宿主的 GONE 不算，避免抢它的可见性）
        var logged: Boolean = false      // 是否已打过一条判定日志（每实例只打一条，避免刷屏）
        var vto: ViewTreeObserver? = null        // 已挂过复核监听的那个 ViewTreeObserver
        var fix: Runnable? = null        // 布局后复核用的 Runnable（每实例复用，避免每次布局都 new）
        val itemVisibility = WeakHashMap<View, Int>()
    }

    private val states = WeakHashMap<View, BarState>()
    private var applying = false

    /** Shared by embedded writes and libxposed remote preference notifications. */
    @JvmStatic
    fun refresh(key: String?) {
        if (key != null && !key.startsWith("tab_")) return
        val bars = synchronized(states) { states.keys.toTypedArray() }
        for (bar in bars) {
            val ref = WeakReference(bar)
            bar.post { ref.get()?.let { settle(it) } }
        }
    }

    /** Only our own hidden bar in this view tree releases the homepage's reserved space. */
    @JvmStatic
    fun hiddenFor(view: View): Boolean {
        val root = view.rootView
        var found = false
        synchronized(states) {
            for ((bar, st) in states) {
                // Preloaded or detached bars belong to no screen yet. Unknown/new tabs and
                // another activity's bar must never shrink this screen's content area.
                if (bar.parent == null || bar.rootView !== root) continue
                if (st.ids?.contains("Main") != true || !st.hidden || !shouldHide(st) ||
                        bar.visibility != View.GONE) return false
                found = true
            }
        }
        return found
    }

    private fun state(bar: View): BarState {
        synchronized(states) {
            var st = states.get(bar)
            if (st == null) {
                st = BarState()
                states.put(bar, st)
            }
            return st
        }
    }

    /** 本模块认识的标签 id：Main（首页，恒显示）+ 4 个可关的。其余一律当「未知标签」保守处理。 */
    private fun known(id: String?): Boolean {
        return "Main" == id || "Nearby" == id || "Message" == id
                || "Taxi" == id || "Mine" == id
    }

    /** 按当前配置应该有几个标签：Main 恒有（BootHomeTabPage 默认页，不可隐藏）。 */
    private fun configTabs(): Int {
        var n = 1
        for (label in Config.TABS) if (Config.tabVisible(label)) n++
        return n
    }

    /** init / onAttachedToWindow 都走这里：刷新 id 快照 + 挂一次布局复核 + 立刻按状态落一次。 */
    private fun settle(barObj: Any?) {
        try {
            if (barObj !is View) return
            val bar = barObj
            syncIds(bar)
            watch(bar)
            apply(bar)
            // init can run before attachment; recheck the actual shared tree on attach too.
            AmapNativeHome.onTabLayoutChanged(bar)
        } catch (t: Throwable) {
            // ⚠ 必须自己吞：HookGuard 只要看到 hooker 抛异常就会**永久禁用这个钩子**
            // （mapclean\HookGuard.intercept → disabled=true ⇒ 之后直通原方法），
            // 那等于底部 tab 过滤整体失效。所以这里宁可少隐藏一次，也不能让钩子被摘掉。
            fail(t)
        }
    }

    /**
     * 用宿主的权威列表 `mTabs` 重新取一遍 id。
     *
     * <p>为什么不能只在 init 时记一次：`mTabs` 是 `LiteTabBar` 自己的成员，
     * 宿主完全可能在 init 之后 `addTab(int,tab)` / 直接改这个 List。用旧快照数数会
     * 少数（多出来的 tab 被当成不存在）⇒ 可能**该显示时把整条栏隐藏掉**。
     * 这里只在 attach/init（= settle）时刷，成本可忽略；17.02 实测 `addTab` 在
     * LiteTabBar 上**没有调用方**、`removeTab` 零引用，所以刷新只是保险。
     */
    private fun syncIds(bar: View) {
        val own = H.getObjectField(bar, "mTabs")
        if (own !is List<*>) return
        val tabs = own
        val ids = Array(tabs.size) { i -> tabId(tabs[i]) }
        val st = state(bar)
        st.built = ids.size
        st.ids = ids
        st.extra = ids.count { !known(it) }
    }

    private var failLogged = false

    private fun fail(t: Throwable) {
        if (failLogged) return
        failLogged = true
        H.log("event=tab_bar_hide_failed err=" + t)
    }

    private fun apply(bar: View?) {
        if (bar == null || applying) return
        val st = state(bar)
        applying = true
        try {
            val container = H.getObjectField(bar, "tabContainer") as? ViewGroup
            if (container != null) {
                returnToMainIfNeeded(bar, container)
                for (i in 0 until container.childCount) {
                    val child = container.getChildAt(i)
                    val id = viewId(child)
                    if (!visible(id)) {
                        if (!st.itemVisibility.containsKey(child)) st.itemVisibility[child] = child.visibility
                        if (child.visibility != View.GONE) child.visibility = View.GONE
                    } else {
                        val original = st.itemVisibility.remove(child)
                        if (original != null && child.visibility != original) child.visibility = original
                    }
                }
            }
            val want = shouldHide(st)
            // Reassert only our own collapse after a host layout; do not reveal a bar
            // that the host itself hid for navigation, a sheet or another page.
            if (want && (!st.hidden || bar.visibility != View.GONE || bar.layoutParams?.height != 0)) hide(bar, st)
            else if (!want && st.hidden) show(bar, st)
            if (!st.logged) {
                st.logged = true
                H.log("event=tab_bar_state" + diag(st) + " note=保持原样")
            }
        } catch (t: Throwable) {
            fail(t)                    // 同上：绝不让异常冒到 HookGuard 那里把钩子摘掉
        } finally {
            applying = false
        }
    }

    /** Use the retained native click controller so hiding the active tab leaves a valid page. */
    private fun returnToMainIfNeeded(bar: View, container: ViewGroup) {
        val selected = H.getObjectField(bar, "mCurrentTab") ?: return
        if (visible(tabId(selected))) return
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            if (viewId(child) != "Main") continue
            val listener = child.javaClass.getMethod("getOnItemClickListener").invoke(child) ?: return
            listener.javaClass.getMethod("onTabClick", View::class.java).invoke(listener, child)
            return
        }
    }

    /** 一行诊断：批验时直接 grep `tabs= live= extra= hide=`。 */
    private fun diag(st: BarState): String {
        return " tabs=" + st.built + " live=" + liveCount(st) + " extra=" + st.extra + " hide=" + st.hidden
    }

    /**
     * 整条栏该不该隐藏。
     *
     * <p>判据是**栏里实际建出来的标签里，按当前配置还有几个要显示**（不是配置里开了几个开关）——
     * 因为宿主给的 tab 列表不是固定的：17.02 实测同一台设备可能只给「首页 + 我的」两个，
     * 也可能给 5 个。用配置总数当门槛会在「宿主只给 2 个」时漏判（把「我的」关掉后
     * 配置总数仍算出 4 ⇒ 永不隐藏 ⇒ 用户看到的还是 bug）。
     *
     * <p>三个来源：`ids`（init 实际保留的 tab id，实时按配置重算）、`extra`（未知标签 ⇒ 保守
     * 不动）、以及「从没走过 init 钩子」时的配置兜底。
     */
    private fun shouldHide(st: BarState): Boolean {
        if (st.extra != 0) return false             // 栏里有本模块不认识的标签 ⇒ 永不整条抹掉
        return liveCount(st) <= 1
    }

    /** 栏里**实际建出来**的标签中，按当前配置还有几个要显示（没走过 init 钩子时退回配置总数）。 */
    private fun liveCount(st: BarState): Int {
        val ids = st.ids ?: return configTabs()
        var live = 0
        for (id in ids) if (visible(id)) live++
        return live
    }

    private fun hide(bar: View, st: BarState) {
        val changed = !st.hidden
        val container = H.getObjectField(bar, "tabContainer")
        if (container is View) container.setPadding(0, 0, 0, 0)
        st.selfHeight = collapse(bar, st.selfHeight)
        val parent = bar.parent
        if (parent is ViewGroup && parent.childCount == 1)
            st.parentHeight = collapse(parent, st.parentHeight)
        if (bar.visibility != View.GONE) bar.visibility = View.GONE
        st.hidden = true
        st.logged = true
        H.log("event=tab_bar_hidden" + diag(st) + " note=只剩首页标签，整条底部栏隐藏")
        if (changed) AmapNativeHome.onTabLayoutChanged(bar)
    }

    private fun show(bar: View, st: BarState) {
        restore(bar, st.selfHeight)
        st.selfHeight = Integer.MIN_VALUE
        val parent = bar.parent
        if (parent is ViewGroup && parent.childCount == 1) {
            restore(parent, st.parentHeight)
            st.parentHeight = Integer.MIN_VALUE
        }
        if (bar.visibility != View.VISIBLE) bar.visibility = View.VISIBLE
        st.hidden = false
        st.logged = true
        H.log("event=tab_bar_restored" + diag(st) + " note=恢复原生标签与底栏高度")
        AmapNativeHome.onTabLayoutChanged(bar)
    }

    /** 高度归零（GONE 之后父布局若仍按固定高度预留空间，地图底部就会留一条白条）。返回保存的原高度。 */
    private fun collapse(view: View, savedIn: Int): Int {
        var saved = savedIn
        val lp = view.layoutParams ?: return saved
        if (lp.height == 0) return saved
        if (saved == Integer.MIN_VALUE) saved = lp.height
        lp.height = 0
        view.layoutParams = lp
        return saved
    }

    private fun restore(view: View, saved: Int) {
        val lp = view.layoutParams ?: return
        if (saved != Integer.MIN_VALUE && lp.height != saved) {
            lp.height = saved
            view.layoutParams = lp
        }
    }

    /**
     * 布局完成后复核一次。
     *
     * <p>为什么不在 `onDraw`/`dispatchDraw` 里改可见性：那两条在**每一帧**的
     * 绘制路径上，改可见性会 requestLayout ⇒ 再绘制 ⇒ 再改，直接死循环。
     * `OnGlobalLayoutListener` 只在整棵树真的重新布局时触发，代价是每次几个字段读。
     *
     * <p>复核本身**不在布局过程中**改 View（那会触发 "requestLayout() improperly called
     * during layout"）：先做一次零分配的判断，只有状态确实不一致时才 post 一帧去改。
     */
    private fun watch(bar: View) {
        try {
            val vto = bar.viewTreeObserver
            val st = state(bar)
            if (st.vto === vto) return              // 同一个 VTO 只挂一次；detach 后 VTO 换了会重挂
            st.vto = vto
            val ref = WeakReference(bar)
            val fix: Runnable = st.fix ?: Runnable { ref.get()?.let { apply(it) } }.also { st.fix = it }
            vto.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    try {
                        // 直接闭包住 st，不再走 state() 的同步 map 查 —— 这个回调在**每次布局**
                        // 都会跑，热路径上不该有锁。判据不一致才 post 一帧去改。
                        val target = ref.get() ?: return
                        val container = H.getObjectField(target, "tabContainer") as? ViewGroup
                        var changed = st.hidden != shouldHide(st)
                                || (st.hidden && (target.visibility != View.GONE || target.layoutParams?.height != 0))
                        if (container != null) for (i in 0 until container.childCount) {
                            val child = container.getChildAt(i)
                            if ((!visible(viewId(child)) && child.visibility != View.GONE)
                                    || (visible(viewId(child)) && st.itemVisibility.containsKey(child))) changed = true
                        }
                        if (changed) { target.removeCallbacks(fix); target.post(fix) }
                    } catch (t: Throwable) {
                        // 这个回调跑在 ViewRootImpl.performTraversals 里，抛出去就是**整个 App 崩**
                        fail(t)
                    }
                }
            })
        } catch (ignored: Throwable) {
            // 拿不到 ViewTreeObserver 不影响主路径：init / onAttachedToWindow 已经落过一次状态。
        }
    }

    /**
     * 反推 tab 模型类（17.00 叫 `th6`，17.01 叫 `re6`，17.02 叫 `fh6`）。
     *
     * <p>为什么必须反推而不是写死：`dispatchTabClick(I,tab)` /
     * `dispatchTabClickBefore(tab)` / `dispatchTabTouchEvent(tab,View,MotionEvent)`
     * 这四个钩子都用 `H.hookSig(..., tab)` 做**精确签名**匹配。类名一错，
     * `getDeclaredMethod` 直接抛 NoSuchMethod、`H.hookSig` 吞掉，结果是
     * **四个钩子一起静默失效**，而日志里只有 `miss`，看起来像「这版本来就没这功能」。
     *
     * <p>顺序：
     * <ol>
     *   <li>`dispatchTabClickBefore` 的唯一非基本类型参数（17.01 = `re6`，17.02 = `fh6`）；</li>
     *   <li>`dispatchTabClick(int, X)` 里那个非 int、非 View 的参数；</li>
     *   <li>退回混淆类名候选 `fh6` / `re6` / `th6`。</li>
     * </ol>
     * 拿不到就返回 null，四个钩子照旧跳过（与旧行为一致，不会更糟）。
     * <p>⚠ 反推出来的类名每版都变，**不要在注释或日志里把它当成稳定事实**；稳定性在
     * `LiteTabBar` 这个类名和 `dispatchTab*` 这组方法名上。
     */
    private fun dispatchTabModel(cl: ClassLoader): Class<*>? {
        val bar = H.cls(cl, "com.autonavi.bundle.uitemplate.tab.LiteTabBar")
        if (bar != null) {
            try {
                for (m in bar.declaredMethods) {
                    if ("dispatchTabClickBefore" != m.name) continue
                    val types = m.parameterTypes
                    if (types.size == 1 && !types[0].isPrimitive) return types[0]
                }
                for (m in bar.declaredMethods) {
                    if ("dispatchTabClick" != m.name) continue
                    for (type in m.parameterTypes) {
                        if (type.isPrimitive || type == View::class.java) continue
                        return type
                    }
                }
            } catch (ignored: Throwable) {
                // fall through to the name candidates
            }
        }
        // 17.02.0.1541 实测：tab 模型类是 `fh6`（`LiteTabBar` 的 dispatchTabClickBefore(Lfh6;)V、
        // dispatchTabClick(Lfh6;)V、dispatchTabClick(ILfh6;)V、dispatchTabTouchEvent(Lfh6;View;MotionEvent)Z
        // 四个方法里全是 Lfh6;）⇒ 上面的反推**依然能推出 fh6**，所以候选表只是兜底。
        // ⚠ 注意 `th6` 在 17.02 是**存在的**，但已经不是 tab 模型类（被无关类占用）。
        // 这也是为什么候选表必须把本版实测名 `fh6` 排在最前：万一反推失败而落到兜底，
        // 至少拿到的是对的那个类，而不是一个"存在但无关"的同名类。
        for (name in arrayOf("fh6", "re6", "th6")) {
            val candidate = H.cls(cl, name)
            if (candidate != null) return candidate
        }
        H.log("event=anchor_miss anchor=LiteTabBar.dispatchTab*(tab) note=无法反推 tab 模型类，"
                + "底部 tab 隐藏/点击拦截将跳过")
        return null
    }
}
