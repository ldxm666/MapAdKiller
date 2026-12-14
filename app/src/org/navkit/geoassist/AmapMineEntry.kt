package org.navkit.geoassist

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import org.navkit.core.FloatingController
import org.navkit.core.UiKit
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * 高德免 root 内置版的<b>右上角「+」菜单原生入口</b>：
 * 在 `WidgetPopWindow.setData` 阶段追加一条与宿主同尺寸（24dp 镂空线性图标 + 4 字中文标题「净化设置」）
 * 的菜单项，不修改 `MoreWidgetPresenter` 原列表（零埋点泄漏），并在 `initView` 后同步宿主文本色与按压态。
 */
object AmapMineEntry {

    /** 应急开关（默认 false = 入口开启）。 */
    private const val K_MINE_ENTRY_OFF = "mine_entry_off"

    private const val ENTRY_ID = "mapadkiller"
    private const val ENTRY_TITLE = "净化设置"
    private const val ICON_SIZE_DP = 24f

    private val KNOWN_MORE_IDS = hashSetOf(
        "scan", "feedback", "publish_note", "location_command",
        "track_record", "track_recording", "geoecho", "notice"
    )

    private val inMoreClick = ThreadLocal<Boolean>()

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
                hooks += H.hookAll(
                    presenterCls,
                    "internalClickListener",
                    "amap_plus_more_click",
                    MORE_CLICK_GUARD
                )
                hooks += H.hookAll(
                    presenterCls,
                    "getItemData",
                    "amap_plus_item_data",
                    GET_ITEM_DATA_FALLBACK
                )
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
                    "setData",
                    "amap_plus_pop_set_data",
                    POP_SET_DATA
                )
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

    private val MORE_CLICK_GUARD: XposedInterface.Hooker = object : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            inMoreClick.set(true)
            return try {
                chain.proceed()
            } finally {
                inMoreClick.set(false)
            }
        }
    }

    /**
     * 正常情况下不改写 `getItemData` 返回值（避免高德将自定义项上报至 `amap.P00001.moremenu.show`）；
     * 仅在极端离线/冷启动尚未下发 `menuList` 导致空列表时兜底返回单条入口，保证点「+」必能打开面板。
     */
    private val GET_ITEM_DATA_FALLBACK: XposedInterface.Hooker = object : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val orig = chain.proceed()
            try {
                val list = orig as? List<*>
                if (list != null && list.isNotEmpty()) return orig
                val ctx = (chain.args.firstOrNull() as? Context) ?: return orig
                val presenter = chain.thisObject ?: return orig
                val cl = presenter.javaClass.classLoader ?: return orig
                val entry = createEntryItem(cl, ctx, Color.WHITE) ?: return orig
                val out = ArrayList<Any?>(1)
                out.add(entry)
                return out
            } catch (t: Throwable) {
                H.log("event=amap_plus_fallback_error err=" + t.javaClass.simpleName)
                return orig
            }
        }
    }

    private val POP_SET_DATA: XposedInterface.Hooker = object : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val popWindow = chain.thisObject ?: return chain.proceed()
            val list = chain.args.firstOrNull() as? List<*> ?: return chain.proceed()
            var injected = false
            val targetList: List<*> = try {
                if (!isMorePopList(list)) {
                    list
                } else if (containsEntry(list)) {
                    injected = true
                    list
                } else {
                    val ctx = (readField(popWindow, "mContext") as? Context)
                    val cl = popWindow.javaClass.classLoader
                    if (ctx != null && cl != null) {
                        val entry = createEntryItem(cl, ctx, Color.WHITE)
                        if (entry != null) {
                            val copy = ArrayList<Any?>(list.size + 1)
                            copy.addAll(list)
                            copy.add(entry)
                            injected = true
                            copy
                        } else list
                    } else list
                }
            } catch (t: Throwable) {
                H.log("event=amap_plus_append_error err=" + t.javaClass.simpleName)
                list
            }

            val result = if (targetList !== list) {
                chain.proceed(arrayOf<Any?>(targetList))
            } else {
                chain.proceed()
            }
            if (injected) {
                try {
                    polishInjectedRow(popWindow as? PopupWindow)
                } catch (_: Throwable) {
                }
            }
            return result
        }
    }

    private fun isMorePopList(list: List<*>): Boolean {
        if (inMoreClick.get() == true) return true
        for (item in list) {
            if (item == null) continue
            val id = readField(item, "a") as? String ?: continue
            if (id == ENTRY_ID || KNOWN_MORE_IDS.contains(id)) return true
        }
        return false
    }

    private fun containsEntry(list: List<*>): Boolean {
        for (item in list) {
            if (item != null && readField(item, "a") == ENTRY_ID) return true
        }
        return false
    }

    private fun createEntryItem(cl: ClassLoader, ctx: Context, iconColor: Int): Any? {
        val itemCls = cl.loadClass("com.autonavi.bundle.uitemplate.view.WidgetPopWindow\$PopItemData")
        val ctor = itemCls.getDeclaredConstructor()
        ctor.isAccessible = true
        val data = ctor.newInstance()
        writeField(data, "a", ENTRY_ID)
        writeField(data, "b", ENTRY_TITLE)
        writeField(data, "d", "")
        writeField(data, "c", FloatingController.createEntryIcon(ctx, ICON_SIZE_DP, iconColor, iconColor))
        return data
    }

    /**
     * 在 `WidgetPopWindow.initView()` 完成后对末尾菜单项做原生视觉校准：
     * 1) 图标色与同菜单 `DtTextView` 实际前景色对齐（避免未来浅底主题隐身）；
     * 2) 补齐与宿主弹窗 8dp 圆角一致的柔和按压反馈。
     */
    private fun polishInjectedRow(popWindow: PopupWindow?) {
        val root = popWindow?.contentView as? ViewGroup ?: return
        val card = findMenuCard(root) ?: return
        val row = findRowByTitle(card, ENTRY_TITLE) ?: return
        val ctx = row.context ?: return

        val tv = findFirstTextView(row)
        val iv = findFirstImageView(row)
        val textColor = tv?.currentTextColor ?: Color.WHITE
        if (iv != null && textColor != Color.WHITE) {
            iv.setImageDrawable(FloatingController.createEntryIcon(ctx, ICON_SIZE_DP, textColor, textColor))
        }

        if (row.background == null) {
            val r = UiKit.dpf(ctx, 8f)
            val isOnlyRow = countClickableRows(card) <= 1
            val radii = if (isOnlyRow) {
                floatArrayOf(r, r, r, r, r, r, r, r)
            } else {
                floatArrayOf(0f, 0f, 0f, 0f, r, r, r, r)
            }
            val pressedColor = if (isLightColor(textColor)) 0x1EFFFFFF else 0x14000000
            val pressed = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(pressedColor)
                cornerRadii = radii
            }
            val selector = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), pressed)
                addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
            }
            row.background = selector
        }
    }

    private fun isLightColor(argb: Int): Boolean {
        val r = Color.red(argb)
        val g = Color.green(argb)
        val b = Color.blue(argb)
        return (r * 299 + g * 587 + b * 114) / 1000 >= 140
    }

    private fun findMenuCard(root: ViewGroup): ViewGroup? {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child is ViewGroup && child.childCount > 0) return child
        }
        return null
    }

    private fun findRowByTitle(card: ViewGroup, title: String): ViewGroup? {
        for (i in card.childCount - 1 downTo 0) {
            val child = card.getChildAt(i) as? ViewGroup ?: continue
            val tv = findFirstTextView(child)
            if (tv != null && title == tv.text?.toString()) return child
        }
        return null
    }

    private fun countClickableRows(card: ViewGroup): Int {
        var count = 0
        for (i in 0 until card.childCount) {
            if (card.getChildAt(i) is ViewGroup) count++
        }
        return count
    }

    private fun findFirstTextView(group: ViewGroup): TextView? {
        for (i in 0 until group.childCount) {
            val c = group.getChildAt(i)
            if (c is TextView) return c
            if (c is ViewGroup) {
                val found = findFirstTextView(c)
                if (found != null) return found
            }
        }
        return null
    }

    private fun findFirstImageView(group: ViewGroup): ImageView? {
        for (i in 0 until group.childCount) {
            val c = group.getChildAt(i)
            if (c is ImageView) return c
            if (c is ViewGroup) {
                val found = findFirstImageView(c)
                if (found != null) return found
            }
        }
        return null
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
