package org.navkit.bgeo

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import io.github.libxposed.api.XposedInterface
import java.util.WeakHashMap

/** Search page only. The home query list and the search bar's own mic have separate owners. */
internal object BaiduSearchEntries {
    private const val HOME = "com.baidu.baidumaps.poi.newpoi.home."
    private const val PAGER = "androidx.viewpager2.widget.ViewPager2"
    private val categories = WeakHashMap<View, Int?>()
    private val voices = WeakHashMap<View, Unit>()

    fun install(loader: ClassLoader) {
        runCatching {
            // 22.4.0 ViewManager.j() creates exactly the pager and its indicator. The address
            // HorizontalScrollView is a sibling added later, never part of the returned group.
            val manager = H.cls(loader, HOME + "presenter.PoiSearchNewNaHeaderPresenter\$ViewManager")
            val factory = manager?.declaredMethods?.singleOrNull {
                it.parameterCount == 0 && it.returnType == ViewGroup::class.java
            } ?: return@runCatching
            H.hook(factory, "baidu_search_categories", XposedInterface.Hooker { chain ->
                val row = chain.proceed()
                if (row is ViewGroup && (0 until row.childCount).any { row.getChildAt(it).javaClass.name == PAGER }) {
                    bindCategories(row)
                }
                row
            })
        }.onFailure { H.log("event=baidu_search_categories_unsupported") }
        runCatching {
            // The keyboard schedules this search-only PopupWindow 100 ms later. Gate the
            // presentation itself to avoid leaving an invisible window intercepting touches.
            val bar = H.cls(loader, HOME + "widget.VoiceBar") ?: return@runCatching
            val task = H.cls(loader, HOME + "widget.VoiceBar\$c") ?: return@runCatching
            val owner = task.declaredFields.singleOrNull { it.type == bar } ?: return@runCatching
            owner.isAccessible = true
            val run = task.getDeclaredMethod("run")
            if (run.returnType != Void.TYPE || !View::class.java.isAssignableFrom(bar)) return@runCatching
            H.hook(run, "baidu_search_voice", XposedInterface.Hooker { chain ->
                val view = runCatching { owner.get(chain.thisObject) as? View }.getOrNull()
                if (view != null && !showVoice(view)) null else chain.proceed()
            })
        }.onFailure { H.log("event=baidu_search_voice_unsupported") }
    }

    fun bindCategories(row: View) {
        val original = categories[row]
        if (Spec.effectiveVisible(Spec.K_SEARCH_CATEGORIES, Spec.HOOK_READ)) {
            if (original != null && row.visibility == View.GONE) row.visibility = original
            categories[row] = null
        } else if (row.visibility != View.GONE) {
            categories[row] = row.visibility
            row.visibility = View.GONE
        }
    }

    fun showVoice(view: View): Boolean {
        voices[view] = Unit
        if (Spec.effectiveVisible(Spec.K_SEARCH_VOICE, Spec.HOOK_READ)) return true
        runCatching { BaiduHooks.invoke(view, "closePopupWindow") }
        return false
    }

    fun refresh(key: String?) {
        val action = Runnable {
            if (key == null || key == Spec.K_SEARCH_CATEGORIES) categories.keys.toList().forEach(::bindCategories)
            if ((key == null || key == Spec.K_SEARCH_VOICE) && voices.isNotEmpty() &&
                !Spec.effectiveVisible(Spec.K_SEARCH_VOICE, Spec.HOOK_READ)) {
                voices.keys.toList().forEach { showVoice(it) }
            }
        }
        val main = Looper.getMainLooper() ?: return
        if (Looper.myLooper() == main) action.run() else Handler(main).post(action)
    }
}
