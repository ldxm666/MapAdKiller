package org.navkit.bgeo

import android.view.View
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Filter the native More rows before Baidu lays out their cells. */
internal object BaiduMoreTools {
    private const val ROW = "com.baidu.baidumaps.duhelper.view.MoreFunctionsRow"
    private const val FAVORITES = "com.baidu.baidumaps.duhelper.adapter.DuhelperCustomFuncAdapter"
    private const val SEARCH_RESULTS = "com.baidu.baidumaps.duhelper.moreshortcut.MoreShortCutSearchPage\$f"
    private val collapsed = WeakHashMap<View, Int>()

    fun install(cl: ClassLoader) {
        val wrapped = H.cls(cl, "s8.k")
        val getModel = wrapped?.declaredMethods?.singleOrNull {
            it.name == "a" && it.parameterCount == 0 &&
                it.returnType.name == "com.baidu.baidumaps.duhelper.model.DuHelperDataModel"
        }?.apply { isAccessible = true }
        val getWrapped = if (wrapped != null && getModel != null) { cell: Any? ->
            if (wrapped.isInstance(cell)) getModel.invoke(cell) else null
        } else null
        for (method in H.cls(cl, ROW)?.declaredMethods.orEmpty()) {
            if (method.name != "updateViews" || method.returnType != Void.TYPE) continue
            val params = method.parameterTypes
            if (params.contentEquals(arrayOf(List::class.java))) {
                H.hook(method, "baidu_more_recent", filter(0) { it })
            } else if (params.size == 6 && params[0] == String::class.java &&
                params[1] == List::class.java && getWrapped != null) {
                H.hook(method, "baidu_more_catalog", filter(1, getWrapped))
            }
        }
        if (getWrapped != null) {
            installFavorites(cl, getWrapped)
            installSearch(cl, getWrapped)
        }
    }

    private fun installFavorites(cl: ClassLoader, model: (Any?) -> Any?) {
        val adapter = H.cls(cl, FAVORITES) ?: return
        val holder = H.cls(cl, "$FAVORITES\$Holder") ?: return
        val bind = method(adapter, "onBindViewHolder", holder, Int::class.javaPrimitiveType!!) ?: return
        H.hook(bind, "baidu_more_favorite") { chain ->
            val result = chain.proceed()
            val index = chain.getArg(1) as? Int ?: return@hook result
            val view = BaiduHooks.fieldOrNull(chain.getArg(0), "itemView") as? View ?: return@hook result
            val list = BaiduHooks.fieldOrNull(chain.getThisObject(), "mFeatureModelList") as? List<*>
            val visible = BaiduHooks.toolItemVisible(BaiduHooks.toolModelLabel(model(list?.getOrNull(index))))
            // Keep RecyclerView positions and the user's saved shortcut order intact.
            if (visible) restore(view) else collapse(view)
            result
        }
    }

    private fun installSearch(cl: ClassLoader, model: (Any?) -> Any?) {
        val search = H.cls(cl, SEARCH_RESULTS) ?: return
        val adapter = H.cls(cl, "com.baidu.mapframework.recycleradapter.multype.RecyclerMultiItemTypeAdapter") ?: return
        val setData = method(adapter, "setDatas", List::class.java) ?: return
        H.hook(setData, "baidu_more_search") { chain ->
            val source = chain.getArg(0) as? List<*>
            if (!search.isInstance(chain.getThisObject()) || source == null) return@hook chain.proceed()
            val kept = source.filter { BaiduHooks.toolItemVisible(BaiduHooks.toolModelLabel(model(it))) }
            if (kept.size == source.size) chain.proceed() else chain.proceed(arrayOf<Any?>(kept))
        }
    }

    private fun method(owner: Class<*>, name: String, vararg params: Class<*>): Method? =
        runCatching { owner.getDeclaredMethod(name, *params) }.getOrNull()?.takeIf { it.returnType == Void.TYPE }

    private fun filter(at: Int, model: (Any?) -> Any?) = XposedInterface.Hooker { chain ->
        val source = chain.getArg(at) as? List<*> ?: return@Hooker chain.proceed()
        val row = chain.getThisObject() as? View ?: return@Hooker chain.proceed()
        val kept = source.filter { BaiduHooks.toolItemVisible(BaiduHooks.toolModelLabel(model(it))) }
        restore(row)
        if (kept.size == source.size) return@Hooker chain.proceed()
        val args = chain.getArgs().toTypedArray()
        args[at] = kept
        val result = chain.proceed(args)
        if (kept.isEmpty()) collapse(row)
        if (Cfg.debug()) H.log("baidu_more_tools dropped=${source.size - kept.size}")
        result
    }

    private fun restore(view: View) {
        collapsed.remove(view)?.let { if (view.visibility == View.GONE) view.visibility = it }
    }

    private fun collapse(view: View) {
        if (view.visibility != View.GONE) {
            collapsed[view] = view.visibility
            view.visibility = View.GONE
        }
    }
}
