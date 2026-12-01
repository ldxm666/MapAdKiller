package org.navkit.geoassist

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.PopupWindow
import io.github.libxposed.api.XposedInterface
import org.navkit.core.FloatingController
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * 高德免 root 内置版的<b>右上角「+」菜单原生入口</b>：
 * 直接往原生 `MoreWidgetPresenter` + `WidgetPopWindow` 下拉菜单末尾追加一条 `Mapadkiller` 项，
 * 单击即收起下拉窗并打开设置面板；地图主界面不新增任何多余悬浮图标。
 */
object AmapMineEntry {

    /** 应急开关（默认 false = 入口开启）。 */
    private const val K_MINE_ENTRY_OFF = "mine_entry_off"

    private const val ENTRY_ID = "mapadkiller"
    private const val ENTRY_TITLE = "Mapadkiller"

    @JvmStatic
    fun install(cl: ClassLoader) {
        val embedded: Boolean = try {
            HostInfo.isEmbedded()
        } catch (t: Throwable) {
            H.log("event=mine_entry_skipped reason=hostinfo_error err=" + t.javaClass.simpleName)
            return
        }
        if (!embedded) {
            H.log("event=mine_entry_skipped reason=module_mode")
            return
        }
        val off: Boolean = try {
            Config.selected(K_MINE_ENTRY_OFF)
        } catch (_: Throwable) {
            false
        }
        if (off) {
            H.log("event=mine_entry_off switch=$K_MINE_ENTRY_OFF (hooks NOT installed)")
            return
        }

        var hooks = 0
        try {
            val presenterCls = H.cls(
                cl,
                "com.autonavi.bundle.uitemplate.mapwidget.widget.more.MoreWidgetPresenter"
            )
            if (presenterCls != null) {
                hooks += H.hookAll(presenterCls, "getItemData", "amap_plus_item_data", GET_ITEM_DATA)
            } else {
                H.log("event=anchor_miss anchor=MoreWidgetPresenter")
            }
        } catch (t: Throwable) {
            H.log("event=amap_plus_data_hook_error err=" + t.javaClass.simpleName)
        }

        try {
            val popCls = H.cls(
                cl,
                "com.autonavi.bundle.uitemplate.view.WidgetPopWindow"
            )
            if (popCls != null) {
                hooks += H.hookAll(
                    popCls,
                    "setOnItemClickListener",
                    "amap_plus_click_listener",
                    SET_CLICK_LISTENER
                )
            } else {
                H.log("event=anchor_miss anchor=WidgetPopWindow")
            }
        } catch (t: Throwable) {
            H.log("event=amap_plus_pop_hook_error err=" + t.javaClass.simpleName)
        }

        H.log("event=mine_entry_right_top_installed hooks=$hooks")
    }

    private val GET_ITEM_DATA: XposedInterface.Hooker = object : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val orig = chain.proceed()
            try {
                val list = orig as? List<*>
                if (list != null) {
                    for (item in list) {
                        if (item != null && readField(item, "a") == ENTRY_ID) {
                            return orig
                        }
                    }
                }
                val ctx = (chain.args.firstOrNull() as? Context) ?: return orig
                val presenter = chain.thisObject ?: return orig
                val cl = presenter.javaClass.classLoader ?: return orig
                val itemCls = cl.loadClass(
                    "com.autonavi.bundle.uitemplate.view.WidgetPopWindow\$PopItemData"
                )
                val ctor = itemCls.getDeclaredConstructor()
                ctor.isAccessible = true
                val data = ctor.newInstance()
                writeField(data, "a", ENTRY_ID)
                writeField(data, "b", ENTRY_TITLE)
                writeField(data, "d", "")
                writeField(
                    data,
                    "c",
                    FloatingController.createEntryIcon(ctx, 22f, 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt())
                )

                val out = ArrayList<Any?>(list?.size?.plus(1) ?: 1)
                if (list != null) out.addAll(list)
                out.add(data)
                return out
            } catch (t: Throwable) {
                H.log("event=amap_plus_append_error err=" + t.javaClass.simpleName)
                return orig
            }
        }
    }

    private val SET_CLICK_LISTENER: XposedInterface.Hooker = object : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val origListener = chain.args.firstOrNull() ?: return chain.proceed()
            val popWindow = chain.thisObject ?: return chain.proceed()
            try {
                val cl = popWindow.javaClass.classLoader ?: return chain.proceed()
                val iface = cl.loadClass(
                    "com.autonavi.bundle.uitemplate.view.WidgetPopWindow\$OnItemClickListener"
                )
                if (!iface.isInstance(origListener)) return chain.proceed()
                val proxy = Proxy.newProxyInstance(
                    cl,
                    arrayOf(iface),
                    object : InvocationHandler {
                        override fun invoke(proxyObj: Any, method: Method, args: Array<Any?>?): Any? {
                            val name = method.name
                            if (name == "equals") {
                                val other = args?.firstOrNull()
                                return proxyObj === other || origListener == other
                            }
                            if (name == "hashCode") return System.identityHashCode(proxyObj)
                            if (name == "toString") return origListener.toString()

                            if (name == "onItemClick" && args != null && args.size >= 2) {
                                val itemData = args[1]
                                val id = if (itemData != null) readField(itemData, "a") as? String else null
                                if (id == ENTRY_ID) {
                                    try {
                                        (popWindow as? PopupWindow)?.dismiss()
                                    } catch (_: Throwable) {
                                    }
                                    val clickedView = args[0] as? View
                                    Handler(Looper.getMainLooper()).post {
                                        FloatingController.openEmbeddedPanel(clickedView)
                                    }
                                    H.log("event=amap_plus_entry_clicked")
                                    return null
                                }
                            }
                            return if (args == null) {
                                method.invoke(origListener)
                            } else {
                                method.invoke(origListener, *args)
                            }
                        }
                    }
                )
                return chain.proceed(arrayOf<Any?>(proxy))
            } catch (t: Throwable) {
                H.log("event=amap_plus_listener_wrap_error err=" + t.javaClass.simpleName)
                return chain.proceed()
            }
        }
    }

    private fun readField(target: Any, fieldName: String): Any? {
        var cls: Class<*>? = target.javaClass
        while (cls != null && cls != Any::class.java) {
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
        while (cls != null && cls != Any::class.java) {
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
}
