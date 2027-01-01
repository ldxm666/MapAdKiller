package org.navkit.tgeo

import android.view.View
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Track home-map lifecycle only. The native annotation layer also contains
 * road and geographic names, so even "hide all POIs" must leave it untouched.
 */
object TmapAnnotations {
    private val bases = WeakHashMap<Any, WeakReference<Any>>()
    private val generations = WeakHashMap<Any, Int>()

    @JvmStatic fun install(cl: ClassLoader) {
        val base = H.cls(cl, "com.tencent.map.api.view.MapBaseView")
        val after = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                chain.getThisObject()?.let { observe(it) }
                return result
            }
        }
        H.hookSig(base, "showViews", "tmap_annotation_ready", after)
        H.hookSig(base, "setHomeView", "tmap_annotation_scene", after, java.lang.Boolean.TYPE)
        H.hookSig(base, "onAttachedToWindow", "tmap_annotation_attach", after)
        H.hookSig(base, "destroy", "tmap_annotation_destroy", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                chain.getThisObject()?.let { detach(it) }
                return chain.proceed()
            }
        })
    }

    private fun detach(base: Any) {
        val sdk = synchronized(bases) {
            generations.remove(base)
            bases.remove(base)?.get()
        }
        if (sdk != null) TmapPoiCategories.bind(sdk, false, null)
    }

    private fun observe(base: Any) {
        val generation = synchronized(bases) {
            if (!bases.containsKey(base)) bases[base] = WeakReference<Any>(null)
            ((generations[base] ?: 0) + 1).also { generations[base] = it }
        }
        bind(base)
        // Native engines may appear AFTER attach/showViews. Keep the base even when
        // binding fails, and retry a bounded number of times. No perpetual polling.
        val view = base as? View ?: return
        val weak = WeakReference(base)
        for (delay in longArrayOf(80L, 350L, 1200L)) view.postDelayed({
            val current = weak.get() ?: return@postDelayed
            val valid = synchronized(bases) { generations[current] == generation }
            if (valid) bind(current)
        }, delay)
    }

    private fun bind(base: Any) {
        val home = H.call(base, "isHomePage") == true
        val map = H.field(H.call(base, "getSceneSwitch"), "map")
        val sdk = H.field(H.field(H.field(map, "mMapEngine"), "mJNIWrapper"), "mTXMap")
        val previous = synchronized(bases) { bases.put(base, WeakReference<Any>(sdk))?.get() }
        if (previous != null && previous !== sdk) TmapPoiCategories.bind(previous, false, null)
        if (sdk != null) TmapPoiCategories.bind(sdk, home, (base as? View)?.context)
    }

    @JvmStatic fun refresh() {
        // Re-resolve every time: a style/engine rebuild can replace the SDK
        // while the MapBaseView itself stays alive.
        val snapshot = synchronized(bases) { bases.keys.toList() }
        for (base in snapshot) observe(base)
    }
}
