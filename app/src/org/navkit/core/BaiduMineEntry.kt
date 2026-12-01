package org.navkit.core

import android.util.Log
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.RelativeLayout
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 百度内置版的<b>右上角胶囊原生入口</b>：
 * 直接向原生 `RightBarDataManager` 列表末尾追加一条 `Mapadkiller` 项，
 * 在首页及巡航右上角胶囊的 `RightBarItemViewHolder` 中渲染自适应图标与点击响应。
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
        private const val ENTRY_TITLE = "Mapadkiller"
        private const val CUSTOM_ICON_TAG = "navkit_baidu_icon"
        private const val TAG_ORIG_TEXT_SIZE = 0x4E4B5453 // "NKTS"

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
                    "event=baidu_right_entry_installed hooks=$n dataMgr=${dataMgrCls != null} homeHolder=${homeHolderCls != null}"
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
                    list.add(model)
                } catch (t: Throwable) {
                    Log.w(TAG, "event=baidu_right_data_append_err err=" + t.javaClass.simpleName)
                }
                return result
            }
        }

        private val HOLDER_UPDATE: XposedInterface.Hooker = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                try {
                    val holder = chain.thisObject ?: return result
                    val model = chain.args.firstOrNull() ?: return result
                    val id = readField(model, "id") as? String
                    val textView = readField(holder, "text") as? TextView
                    val imageContainer = readField(holder, "image") as? ViewGroup

                    if (id == ENTRY_ID) {
                        if (textView != null) {
                            if (textView.getTag(TAG_ORIG_TEXT_SIZE) == null) {
                                textView.setTag(TAG_ORIG_TEXT_SIZE, java.lang.Float.valueOf(textView.textSize))
                            }
                            textView.text = ENTRY_TITLE
                            textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 7.5f)
                            textView.maxLines = 1
                            textView.setPadding(0, 0, 0, 0)
                        }
                        val tint = textView?.currentTextColor ?: 0xFF222222.toInt()
                        if (imageContainer != null) {
                            imageContainer.background = null
                            imageContainer.visibility = View.VISIBLE
                            var customIcon: ImageView? = null
                            for (i in 0 until imageContainer.childCount) {
                                val child = imageContainer.getChildAt(i)
                                if (child.tag == CUSTOM_ICON_TAG && child is ImageView) {
                                    customIcon = child
                                } else {
                                    child.visibility = View.GONE
                                }
                            }
                            if (customIcon == null) {
                                customIcon = ImageView(imageContainer.context).apply {
                                    tag = CUSTOM_ICON_TAG
                                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                                }
                                val lp = RelativeLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                ).apply {
                                    addRule(RelativeLayout.CENTER_IN_PARENT)
                                }
                                imageContainer.addView(customIcon, lp)
                            }
                            customIcon.visibility = View.VISIBLE
                            customIcon.scaleType = ImageView.ScaleType.CENTER_INSIDE
                            customIcon.setImageDrawable(
                                FloatingController.createEntryIcon(imageContainer.context, 22f, tint, tint)
                            )
                        }
                    } else {
                        if (textView != null) {
                            val orig = textView.getTag(TAG_ORIG_TEXT_SIZE) as? Float
                            if (orig != null) {
                                textView.setTextSize(TypedValue.COMPLEX_UNIT_PX, orig)
                                textView.setTag(TAG_ORIG_TEXT_SIZE, null)
                            }
                        }
                        if (imageContainer != null) {
                            for (i in 0 until imageContainer.childCount) {
                                val child = imageContainer.getChildAt(i)
                                child.visibility = if (child.tag == CUSTOM_ICON_TAG) View.GONE else View.VISIBLE
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
                return result
            }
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
