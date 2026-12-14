package org.navkit.tgeo

import android.view.View
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Home-only native controls. Preserve each original visibility and its native click listener. */
object TmapMapIcons {
    private const val BASE = "com.tencent.map.api.view.MapBaseView"
    private const val TOOLBAR = "com.tencent.map.api.view.ToolBar"
    private val getters = arrayOf("getToolBar", "getSceneSwitch", "getCompass", "getZoomView",
        "getLocateBtn", "getScreenshotView", "getShare", "getShareView", "getDayNightView",
        "getCopyrightView", "getScale", "getScaleView", "getRouteView")
    private val bases = WeakHashMap<Any, Array<WeakReference<View>?>>()
    private val hidden = WeakHashMap<View, Int>()

    @JvmStatic fun install(cl: ClassLoader) {
        val after = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                chain.getThisObject()?.let { applyBase(it) }
                return result
            }
        }
        val base = H.cls(cl, BASE)
        H.hookAll(base, "showViews", "tmap_mapicons_show", after)
        H.hookAll(base, "setToolBarElementVisible", "tmap_mapicons_layout", after)
        val barCls = H.cls(cl, TOOLBAR)
        H.hookSig(barCls, "setVisible", "tmap_mapicons_bar",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val selfBar = chain.getThisObject() as? View
                    if (Cfg.visible(Spec.K_MAP_ICONS)) {
                        val r = chain.proceed()
                        if (selfBar != null) TmapEntry.bindToolBar(selfBar)
                        return r
                    }
                    val target = chain.getArg(0) as? View ?: return chain.proceed()
                    val requested = chain.getArg(1) as? Int ?: return chain.proceed()
                    val baseView = baseOf(selfBar) ?: return chain.proceed()
                    if (keepToolBarForEntry(baseView, target)) {
                        val r = chain.proceed()
                        if (selfBar != null) TmapEntry.bindToolBar(selfBar)
                        return r
                    }
                    if (H.call(baseView, "isHomePage") != true)
                        return chain.proceed()
                    hidden[target] = requested
                    val r = chain.proceed(arrayOf<Any?>(target, View.GONE))
                    if (selfBar != null) TmapEntry.bindToolBar(selfBar)
                    return r
                }
            }, View::class.java, Integer.TYPE)
        H.hookSig(barCls, "setNightMode", "tmap_toolbar_night",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val bar = chain.getThisObject() as? View
                    val night = chain.getArg(0) as? Boolean
                    if (bar != null) TmapEntry.bindToolBar(bar, night)
                    return result
                }
            }, java.lang.Boolean.TYPE)
    }

    private fun baseOf(start: View?): View? {
        var node = start
        var depth = 0
        while (node != null && depth++ < 16) {
            var cls: Class<*>? = node.javaClass
            while (cls != null) {
                if (cls.name == BASE) return node
                cls = cls.superclass
            }
            node = node.parent as? View
        }
        return null
    }

    private fun keepToolBarForEntry(base: Any, target: View?): Boolean =
        Cfg.embedded() &&
            (!Cfg.visible("float_enabled", true) ||
                (org.navkit.core.FloatingConfig.isEmbedded() && !org.navkit.core.FloatingConfig.floatEnabled())) &&
            target != null && target === (H.call(base, "getToolBar") as? View)

    private fun applyBase(base: Any) {
        // Native controls arrive in stages. Populate missing getter slots lazily on each native
        // update so late controls obey the same switch without per-call reflection overhead.
        val slots = bases.getOrPut(base) { arrayOfNulls(getters.size) }
        for (i in getters.indices) {
            if (slots[i]?.get() == null) {
                val resolved = H.call(base, getters[i]) as? View
                if (resolved != null) slots[i] = WeakReference(resolved)
            }
        }
        val hide = !Cfg.visible(Spec.K_MAP_ICONS) && H.call(base, "isHomePage") == true
        if (hide || hidden.isNotEmpty()) {
            for (ref in slots) {
                val view = ref?.get() ?: continue
                if (hide && !keepToolBarForEntry(base, view)) {
                    if (view.visibility != View.GONE) {
                        if (!hidden.containsKey(view)) hidden[view] = view.visibility
                        view.visibility = View.GONE
                    }
                } else restore(view)
            }
        }
        slots[0]?.get()?.let { TmapEntry.bindToolBar(it) }
    }

    private fun restore(view: View) {
        val original = hidden.remove(view) ?: return
        if (view.visibility == View.GONE) view.visibility = original
    }

    @JvmStatic fun refresh() {
        if (Cfg.visible(Spec.K_MAP_ICONS)) for (view in ArrayList(hidden.keys)) restore(view)
        for (base in ArrayList(bases.keys)) applyBase(base)
    }
}
