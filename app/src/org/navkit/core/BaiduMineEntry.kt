package org.navkit.core

import android.content.res.Configuration
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RelativeLayout
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 百度内置版的<b>右上角胶囊原生入口</b>：
 * 直接向原生 `RightBarDataManager` 列表末尾追加一条 2 字短标签（「净化」）项，
 * 沿用宿主原生的 `10dp` 字体、颜色、间距与 `26×23dp` 图标槽，同时兼容首页与巡航右栏 ViewHolder，
 * 且跳过宿主异步占位图与埋点上报，呈现零闪烁、无违和的原生交互。
 *
 * <h3>跨变体约束</h3>
 * 本类位于 `org.navkit.core`，会编译进高德/腾讯变体中；因此所有百度类名必须以点分隔字符串动态加载，
 * 严禁 `import com.baidu.*` 或出现斜杠描述符。
 */
class BaiduMineEntry private constructor() {

    companion object {

        private const val TAG = "NKCore"

        private const val DATA_MGR_CLASS =
            "com.baidu.mapframework.common.mapview.action.RightBarDataManager"

        private const val MODEL_CLASS =
            "com.baidu.mapframework.common.mapview.action.RightBarModel"

        private const val MODEL_TYPE_CLASS =
            "com.baidu.mapframework.common.mapview.action.RightBarModel\$Type"

        private const val ACTION_ARG_CLASS =
            "com.baidu.baidumaps.duhelper.model.DuHelperDataModel\$a"

        private const val HOME_HOLDER_CLASS =
            "com.baidu.mapframework.common.mapview.action.RightBarItemViewHolder"

        private const val CRUISE_HOLDER_CLASS =
            "com.baidu.baidumaps.aihome.cruise.rightbar.CruiseRightBarItemViewHolder"

        private const val ENTRY_ID = "mapadkiller"
        private const val ENTRY_TITLE = "净化"
        private const val ICON_SIZE_DP = 21f
        private const val CUSTOM_ICON_TAG = "navkit_baidu_icon"
        private const val TAG_CUSTOM_IMAGE_BOUND = 0x4E4B4249 // "NKBI"

        @JvmStatic
        fun install(module: XposedModule?, pkg: String?, cl: ClassLoader?) {
            if (module == null || cl == null) return
            if (!org.navkit.geoassist.HostInfo.isEmbedded()) {
                Log.i(TAG, "event=baidu_mine_entry_skipped reason=module_mode")
                return
            }
            Vendor.host(pkg)
            if (!Vendor.baidu()) {
                Log.i(TAG, "event=baidu_mine_entry_skipped reason=not_baidu host=" + Vendor.host())
                return
            }
            try {
                var n = 0
                val dataMgrCls = loadOptional(cl, DATA_MGR_CLASS)
                if (dataMgrCls != null) {
                    n += hookAll(module, dataMgrCls, "getCurrentRightBarList", "baidu_right_data", DATA_HOOK)
                } else {
                    Log.i(TAG, "event=baidu_right_entry_anchor_missing what=data_mgr class=$DATA_MGR_CLASS")
                }

                val homeHolderCls = loadOptional(cl, HOME_HOLDER_CLASS)
                if (homeHolderCls != null) {
                    n += hookAll(module, homeHolderCls, "updateItemView", "baidu_home_right_update", HOLDER_UPDATE)
                    n += hookAll(module, homeHolderCls, "onClick", "baidu_home_right_click", HOLDER_CLICK)
                } else {
                    Log.i(TAG, "event=baidu_right_entry_anchor_missing what=home_holder class=$HOME_HOLDER_CLASS")
                }

                val cruiseHolderCls = loadOptional(cl, CRUISE_HOLDER_CLASS)
                if (cruiseHolderCls != null) {
                    n += hookAll(module, cruiseHolderCls, "updateItemView", "baidu_cruise_right_update", HOLDER_UPDATE)
                    n += hookAll(module, cruiseHolderCls, "onClick", "baidu_cruise_right_click", HOLDER_CLICK)
                }

                Log.i(
                    TAG,
                    "event=baidu_right_entry_installed hooks=$n dataMgr=${dataMgrCls != null} homeHolder=${homeHolderCls != null} cruiseHolder=${cruiseHolderCls != null}"
                )
            } catch (t: Throwable) {
                Log.w(TAG, "event=baidu_right_entry_error err=" + t.javaClass.simpleName, t)
            }
        }

        private fun loadOptional(cl: ClassLoader, name: String): Class<*>? {
            return try {
                cl.loadClass(name)
            } catch (_: Throwable) {
                null
            }
        }

        private val DATA_HOOK: XposedInterface.Hooker = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                try {
                    val list = result as? MutableList<Any?> ?: return result
                    for (item in list) {
                        if (item != null && readField(item, "id") == ENTRY_ID) {
                            return result
                        }
                    }
                    val mgr = chain.thisObject ?: return result
                    val cl = mgr.javaClass.classLoader ?: return result
                    val modelCls = cl.loadClass(MODEL_CLASS)
                    val typeCls = cl.loadClass(MODEL_TYPE_CLASS)
                    val actionArgCls = cl.loadClass(ACTION_ARG_CLASS)
                    val typeNull = typeCls.getField("NULL").get(null)
                    val ctor = modelCls.getDeclaredConstructor(
                        String::class.java,
                        actionArgCls,
                        typeCls,
                        String::class.java
                    )
                    ctor.isAccessible = true
                    val model = ctor.newInstance(ENTRY_TITLE, null, typeNull, ENTRY_TITLE)
                    writeField(model, "id", ENTRY_ID)
                    writeField(model, "icon", "")
                    writeField(model, "nightIcon", "")
                    writeField(model, "onlyShowAtHome", false)
                    // 紧跟「图层」之后（index 1），避免百度右侧栏在 4+ 项折叠时把入口藏进「v」折叠区
                    val insertIdx = if (list.isNotEmpty()) 1 else 0
                    list.add(insertIdx, model)
                } catch (t: Throwable) {
                    Log.w(TAG, "event=baidu_right_data_append_err err=" + t.javaClass.simpleName)
                }
                return result
            }
        }

        private val HOLDER_UPDATE: XposedInterface.Hooker = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val holder = chain.thisObject
                val model = chain.args.firstOrNull()
                val id = if (model != null) readField(model, "id") as? String else null

                if (holder != null && id == ENTRY_ID) {
                    try {
                        bindCustomHolder(holder)
                        return null
                    } catch (t: Throwable) {
                        Log.w(TAG, "event=baidu_right_bind_err err=" + t.javaClass.simpleName)
                    }
                }

                // 复用回收的 ViewHolder 渲染百度原生项前，先还原我们隐藏/替换过的视图状态
                if (holder != null) {
                    try {
                        restoreNativeHolder(holder)
                    } catch (_: Throwable) {
                    }
                }
                return chain.proceed()
            }
        }

        private fun bindCustomHolder(holder: Any) {
            val textView = resolveTextView(holder)
            val imageView = resolveImageView(holder)
            val itemView = readField(holder, "itemView") as? View
            val favImage = invokeNoArg(holder, "getFavImage") as? View
                ?: readField(holder, "favImage") as? View
            val animView = invokeNoArg(holder, "getAnimView") as? View
                ?: readField(holder, "animView") as? View
            val redPoint = invokeNoArg(holder, "getRedPoint") as? View
                ?: readField(holder, "redPoint") as? View

            favImage?.visibility = View.GONE
            animView?.visibility = View.GONE
            redPoint?.visibility = View.GONE

            // 严格保持宿主原生 TextView 的 10dp 字号、字重、颜色与排版，只设置 2 字中文「净化」
            if (textView != null) {
                textView.text = ENTRY_TITLE
                textView.visibility = View.VISIBLE
            }
            itemView?.tag = ENTRY_TITLE
            itemView?.contentDescription = "Mapadkiller 净化设置"

            val ctx = imageView?.context ?: textView?.context ?: itemView?.context ?: return
            val dark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val fallbackTint = if (dark) 0xFFE8ECF2.toInt() else 0xFF333333.toInt()
            val tint = textView?.currentTextColor ?: fallbackTint
            val drawable = FloatingController.createEntryIcon(ctx, ICON_SIZE_DP, tint, tint)

            when (imageView) {
                is ViewGroup -> {
                    imageView.background = null
                    imageView.visibility = View.VISIBLE
                    var customIcon: ImageView? = null
                    for (i in 0 until imageView.childCount) {
                        val child = imageView.getChildAt(i)
                        if (child.tag == CUSTOM_ICON_TAG && child is ImageView) {
                            customIcon = child
                        } else {
                            child.visibility = View.GONE
                        }
                    }
                    if (customIcon == null) {
                        customIcon = ImageView(ctx).apply {
                            tag = CUSTOM_ICON_TAG
                            scaleType = ImageView.ScaleType.CENTER_INSIDE
                        }
                        val lp: ViewGroup.LayoutParams = when (imageView) {
                            is RelativeLayout -> RelativeLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            ).apply {
                                addRule(RelativeLayout.CENTER_IN_PARENT)
                            }
                            is FrameLayout -> FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                Gravity.CENTER
                            )
                            else -> ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        }
                        imageView.addView(customIcon, lp)
                    }
                    customIcon.visibility = View.VISIBLE
                    customIcon.setImageDrawable(drawable)
                }
                is ImageView -> {
                    imageView.visibility = View.VISIBLE
                    imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE
                    imageView.setImageDrawable(drawable)
                    imageView.setTag(TAG_CUSTOM_IMAGE_BOUND, java.lang.Boolean.TRUE)
                }
            }
        }

        private fun restoreNativeHolder(holder: Any) {
            val imageView = resolveImageView(holder)
            when (imageView) {
                is ViewGroup -> {
                    for (i in 0 until imageView.childCount) {
                        val child = imageView.getChildAt(i)
                        child.visibility = if (child.tag == CUSTOM_ICON_TAG) View.GONE else View.VISIBLE
                    }
                }
                is ImageView -> {
                    if (imageView.getTag(TAG_CUSTOM_IMAGE_BOUND) == java.lang.Boolean.TRUE) {
                        imageView.scaleType = ImageView.ScaleType.FIT_XY
                        imageView.setImageDrawable(null)
                        imageView.setTag(TAG_CUSTOM_IMAGE_BOUND, null)
                    }
                }
            }
        }

        private fun resolveTextView(holder: Any): TextView? {
            val viaGetter = invokeNoArg(holder, "getText") as? TextView
            if (viaGetter != null) return viaGetter
            val viaName = readField(holder, "text") as? TextView
            if (viaName != null) return viaName
            return readFieldByType(holder, TextView::class.java)
        }

        private fun resolveImageView(holder: Any): View? {
            val viaGetter = invokeNoArg(holder, "getImage") as? View
            if (viaGetter != null) return viaGetter
            val viaName = readField(holder, "image") as? View
            if (viaName != null) return viaName
            return readFieldByType(holder, ImageView::class.java)
        }

        private fun invokeNoArg(target: Any, methodName: String): Any? {
            var cls: Class<*>? = target.javaClass
            while (cls != null && cls !== Any::class.java) {
                try {
                    val m = cls.getDeclaredMethod(methodName)
                    m.isAccessible = true
                    return m.invoke(target)
                } catch (_: NoSuchMethodException) {
                    cls = cls.superclass
                } catch (_: Throwable) {
                    return null
                }
            }
            return null
        }

        private fun <T> readFieldByType(target: Any, wanted: Class<T>): T? {
            var cls: Class<*>? = target.javaClass
            while (cls != null && cls !== Any::class.java) {
                val fields = try {
                    cls.declaredFields
                } catch (_: Throwable) {
                    null
                }
                if (fields != null) {
                    for (f in fields) {
                        if (Modifier.isStatic(f.modifiers)) continue
                        if (!wanted.isAssignableFrom(f.type)) continue
                        try {
                            f.isAccessible = true
                            val v = f.get(target)
                            if (wanted.isInstance(v)) return wanted.cast(v)
                        } catch (_: Throwable) {
                        }
                    }
                }
                cls = cls.superclass
            }
            return null
        }

        private val HOLDER_CLICK: XposedInterface.Hooker = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                try {
                    val model = chain.args.firstOrNull()
                    if (model != null && readField(model, "id") == ENTRY_ID) {
                        val holder = chain.thisObject
                        val itemView = if (holder != null) readField(holder, "itemView") as? View else null
                        Log.i(TAG, "event=baidu_rightbar_entry_clicked")
                        FloatingController.openEmbeddedPanel(itemView)
                        return null
                    }
                } catch (_: Throwable) {
                }
                return chain.proceed()
            }
        }

        private fun readField(target: Any, fieldName: String): Any? {
            var cls: Class<*>? = target.javaClass
            while (cls != null && cls !== Any::class.java) {
                try {
                    val f = cls.getDeclaredField(fieldName)
                    f.isAccessible = true
                    return f.get(target)
                } catch (_: NoSuchFieldException) {
                    cls = cls.superclass
                } catch (_: Throwable) {
                    return null
                }
            }
            return null
        }

        private fun writeField(target: Any, fieldName: String, value: Any?) {
            var cls: Class<*>? = target.javaClass
            while (cls != null && cls !== Any::class.java) {
                try {
                    val f = cls.getDeclaredField(fieldName)
                    f.isAccessible = true
                    f.set(target, value)
                    return
                } catch (_: NoSuchFieldException) {
                    cls = cls.superclass
                } catch (_: Throwable) {
                    return
                }
            }
        }

        private fun hookAll(
            module: XposedModule,
            c: Class<*>,
            method: String,
            id: String,
            hooker: XposedInterface.Hooker
        ): Int {
            var n = 0
            var k: Class<*>? = c
            while (k != null && k !== Any::class.java) {
                val cur = k
                val methods: Array<Method>? = try {
                    cur.declaredMethods
                } catch (_: Throwable) {
                    null
                }
                if (methods != null) {
                    for (m in methods) {
                        if (method != m.name) continue
                        if (Modifier.isAbstract(m.modifiers)) continue
                        try {
                            m.isAccessible = true
                            module.hook(m)
                                .setId(id + "#" + cur.simpleName + "#" + n)
                                .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                                .intercept(hooker)
                            n++
                        } catch (t: Throwable) {
                            Log.w(
                                TAG,
                                "event=baidu_mine_entry_hook_error id=" + id + " err=" + t.javaClass.simpleName
                            )
                        }
                    }
                }
                k = cur.superclass
            }
            return n
        }
    }
}
