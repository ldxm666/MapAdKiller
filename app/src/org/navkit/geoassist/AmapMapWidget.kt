package org.navkit.geoassist

import android.os.Bundle
import android.view.View
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/** Map promotions & floating ad/activity widgets are unconditionally hidden (no switch). */
class AmapMapWidget {
    companion object {
        @JvmField
        val PROMO_WIDGET_TYPES: Set<String> = setOf(
                "template_rank",
                "activity",
                "accompany",
                "accompany_shrink",
                "entrance",
                "business_position",
                "central_card",
                "map_recommend_tag_list",
                "gallery"
        )

        @JvmStatic
        fun isPromoWidgetType(type: Any?): Boolean = type is String && PROMO_WIDGET_TYPES.contains(type)

        @JvmStatic
        fun install(cl: ClassLoader) {
            val template = H.cls(cl, "com.autonavi.bundle.uitemplate.mapwidget.MapWidgetContainer")
            val contract = H.cls(cl, "com.autonavi.bundle.uitemplate.mapwidget.inter.IMapWidget")
            val property = H.cls(cl, "com.autonavi.bundle.uitemplate.api.IWidgetProperty")
            val getProperty = H.method(contract, "getWidgetProperty")
            val getType = H.method(property, "getWidgetType")
            val getView = H.method(contract, "getContentView")
            if (contract != null && getProperty != null && getType != null && getView != null) {
                H.hookSig(template, "addWidget", "amap_map_promo_template_add",
                        templateAddHook(getProperty, getType, getView), contract, Integer.TYPE)
                H.hookSig(template, "setWidgetVisible", "amap_map_promo_template_visibility",
                        templateVisibilityHook(getProperty, getType, getView), contract, Integer.TYPE)
                for (name in arrayOf("MapWidgetManagerImpl", "MapWidgetManagerService")) {
                    val manager = H.cls(cl, "com.autonavi.bundle.uitemplate.mapwidget.impl." + name)
                    val method = H.method(manager, "setWidgetVisibleForType", String::class.java, Integer.TYPE) ?: continue
                    try { H.module?.deoptimize(method) }
                    catch (error: Throwable) { H.log("event=map_promo_deopt_failed err=" + error.javaClass.simpleName) }
                }
            }
            val widget = H.cls(cl, "com.autonavi.bundle.uitemplate.mapwidget.widget.activity.OperateActivityMapWidget")
            if (widget != null) {
                for ((name, params) in listOf(
                        "setVisibility" to arrayOf<Class<*>>(Integer.TYPE),
                        "setVisibility" to arrayOf<Class<*>>(Integer.TYPE, java.lang.Boolean.TYPE),
                        "setContentViewVisibility" to arrayOf<Class<*>>(Integer.TYPE))) {
                    val method = H.method(widget, name, *params) ?: continue
                    if (method.returnType != Void.TYPE) continue
                    method.isAccessible = true
                    H.hookSig(widget, name, "amap_map_promo_widget_" + name + params.size,
                            visibilityHook(method), *params)
                }
            }
            // Suppress accompany & entrance floating promo broadcasts before downloading assets.
            for (suffix in arrayOf("a", "b")) {
                val recv = H.cls(cl, "com.autonavi.bundle.amaphome.page.bizunit.MapHomeCardBizUnit\$$suffix")
                if (recv != null) {
                    H.hookSig(recv, "onBroadcastReceive", "amap_map_card_broadcast_$suffix",
                            H.VOID, String::class.java, Array<Any>::class.java)
                }
            }
            val presenter = H.cls(cl, "com.autonavi.bundle.uitemplate.mapwidget.widget.activity.OperateActivityWidgetPresenter")
            val message = H.cls(cl, "com.autonavi.minimap.bundle.msgbox.entity.AmapMessage")
            val type = H.cls(cl, "com.autonavi.minimap.bundle.msgbox.entity.ActivityMsgType")
            val callback = H.cls(cl, "com.autonavi.minimap.bundle.msgbox.listener.ActivityEventCallback")
            if (message == null || type == null || callback == null) return
            H.hookSig(presenter, "showActivity", "amap_map_promo_start", startHook(),
                    message, java.util.HashMap::class.java, String::class.java, type, callback, Bundle::class.java)
        }

        @JvmStatic fun startHook(): XposedInterface.Hooker = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? = false
        }

        private fun promoView(widget: Any?, getProperty: Method, getType: Method, getView: Method): View? {
            if (widget == null) return null
            return try {
                val property = getProperty.invoke(widget) ?: return null
                if (!isPromoWidgetType(getType.invoke(property))) null else getView.invoke(widget) as? View
            } catch (error: Throwable) {
                H.logv("event=map_promo_property_failed err=" + error.javaClass.simpleName)
                null
            }
        }

        @JvmStatic fun templateAddHook(getProperty: Method, getType: Method, getView: Method): XposedInterface.Hooker =
                object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                val view = promoView(chain.getArg(0), getProperty, getType, getView) ?: return result
                view.visibility = View.GONE
                return result
            }
        }

        @JvmStatic fun templateVisibilityHook(getProperty: Method, getType: Method, getView: Method): XposedInterface.Hooker =
                object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                promoView(chain.getArg(0), getProperty, getType, getView) ?: return chain.proceed()
                val args = chain.getArgs().toTypedArray()
                args[1] = View.GONE
                return chain.proceed(args)
            }
        }

        @JvmStatic fun visibilityHook(method: Method): XposedInterface.Hooker = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val args = chain.getArgs().toTypedArray()
                args[0] = View.GONE
                return chain.proceed(args)
            }
        }

        @JvmStatic fun onConfigChanged(key: String?) {
            // Unconditionally hidden; nothing to toggle live.
        }

        @JvmStatic fun refreshWidgets() {
            // Unconditionally hidden; nothing to toggle live.
        }
    }
}
