// language: Kotlin, file: AmapMsgTip.kt, module: MapAdKiller, target: 高德地图 17.06
package org.navkit.geoassist

import android.app.Activity
import android.util.Log
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 首页与地图页顶部蓝色/图文消息条、跑马灯、联动活动条及营销弹窗（v2.4.1 起默认强制去除，无需开关）。
 *
 * <p>覆盖高德 17.06 全部已核实入口（仅放行紧急预警 `isEmergencyNews()`）：
 * <ul>
 *   <li>`MainMapMsgBoxDispatcher.showTips` / `showMarqueeTips`</li>
 *   <li>`MsgTipWidgetPresenter.showMarqueeTips` / `MsgTipMapWidget.showTips`</li>
 *   <li>`ImageTextBlueBarMapWidgetPresenter.handleDataChange`（清空为 `""` 走原生 `clear()`）</li>
 *   <li>`ImageTextMessageManager.b` / `LinkageMsgManager.e` / `DeliveryDisplayHelper.start`</li>
 *   <li>`MainMapMsgDialog.setAmapMessage` / `AMapHomeMsgManager.i`</li>
 * </ul>
 */
class AmapMsgTip private constructor() {

    companion object {
        private const val CLS_DISPATCHER =
                "com.autonavi.bundle.amaphome.msg.impl.MapHomeMsgDispatchServiceImpl\$MainMapMsgBoxDispatcher"
        private const val CLS_MSG_TIP_PRESENTER =
                "com.autonavi.bundle.uitemplate.mapwidget.widget.msgtip.MsgTipWidgetPresenter"
        private const val CLS_MSG_TIP_WIDGET =
                "com.autonavi.bundle.uitemplate.mapwidget.widget.msgtip.MsgTipMapWidget"
        private const val CLS_BLUE_BAR_PRESENTER =
                "com.autonavi.bundle.uitemplate.mapwidget.widget.activity.ImageTextBlueBarMapWidgetPresenter"
        private const val CLS_IMAGE_TEXT_MGR =
                "com.autonavi.minimap.bundle.msgbox.imagetextmessage.ImageTextMessageManager"
        private const val CLS_IMAGE_TEXT_MSG =
                "com.autonavi.minimap.bundle.msgbox.imagetextmessage.ImageTextMessage"
        private const val CLS_LINKAGE_MGR =
                "com.autonavi.bundle.amaphome.linkagemsg.LinkageMsgManager"
        private const val CLS_DELIVERY =
                "com.autonavi.minimap.bundle.msgbox.mainmap.DeliveryDisplayHelper"
        private const val CLS_MSG_DIALOG =
                "com.autonavi.bundle.amaphome.dialog.MainMapMsgDialog"
        private const val CLS_HOME_MSG_MGR =
                "com.autonavi.minimap.bundle.msgbox.util.AMapHomeMsgManager"
        private const val CLS_MESSAGE = "com.autonavi.minimap.bundle.msgbox.entity.AmapMessage"

        private val logged = AtomicBoolean(false)

        @JvmStatic
        fun install(cl: ClassLoader) {
            val message = H.cls(cl, CLS_MESSAGE)
            val dispatcher = H.cls(cl, CLS_DISPATCHER)
            if (dispatcher != null && message != null) {
                H.hookSig(dispatcher, "showTips", "amap_home_msg_bar", object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        try {
                            if (shouldBlockMessage(chain.getArg(0))) {
                                logOnce("dispatcher.showTips")
                                return false
                            }
                        } catch (_: Throwable) {
                        }
                        return chain.proceed()
                    }
                }, message)
                H.hookSig(dispatcher, "showMarqueeTips", "amap_home_msg_marquee", object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        try {
                            val kept = filterEmergencyOnly(chain.getArg(0))
                            if (kept.isEmpty()) {
                                logOnce("dispatcher.showMarqueeTips")
                                return false
                            }
                            val args = chain.getArgs().toTypedArray()
                            args[0] = kept
                            return chain.proceed(args)
                        } catch (_: Throwable) {
                        }
                        return chain.proceed()
                    }
                }, List::class.java)
                H.log(Log.INFO, MainHook.TAG, "event=home_msg_bar_hook name=dispatcher.showTips+showMarqueeTips")
            } else {
                H.log(Log.WARN, MainHook.TAG, "event=home_msg_bar_miss dispatcher=" +
                        (dispatcher != null) + " message=" + (message != null))
            }

            // MsgTipWidgetPresenter.showMarqueeTips(List, String, int)
            val tipPresenter = H.cls(cl, CLS_MSG_TIP_PRESENTER)
            if (tipPresenter != null) {
                H.hookSig(tipPresenter, "showMarqueeTips", "amap_msg_tip_presenter_marquee",
                        object : XposedInterface.Hooker {
                            override fun intercept(chain: XposedInterface.Chain): Any? {
                                try {
                                    val kept = filterEmergencyOnly(chain.getArg(0))
                                    if (kept.isEmpty()) {
                                        logOnce("presenter.showMarqueeTips")
                                        return null
                                    }
                                    val args = chain.getArgs().toTypedArray()
                                    args[0] = kept
                                    return chain.proceed(args)
                                } catch (_: Throwable) {
                                }
                                return chain.proceed()
                            }
                        }, List::class.java, String::class.java, Integer.TYPE)
            }

            // MsgTipMapWidget.showTips(AmapMessage, int)
            val tipWidget = H.cls(cl, CLS_MSG_TIP_WIDGET)
            if (tipWidget != null && message != null) {
                H.hookSig(tipWidget, "showTips", "amap_msg_tip_widget_show",
                        object : XposedInterface.Hooker {
                            override fun intercept(chain: XposedInterface.Chain): Any? {
                                try {
                                    if (shouldBlockMessage(chain.getArg(0))) {
                                        logOnce("widget.showTips")
                                        return false
                                    }
                                } catch (_: Throwable) {
                                }
                                return chain.proceed()
                            }
                        }, message, Integer.TYPE)
            }

            // ImageTextBlueBarMapWidgetPresenter.handleDataChange(String)
            val blueBarPresenter = H.cls(cl, CLS_BLUE_BAR_PRESENTER)
            if (blueBarPresenter != null) {
                H.hookSig(blueBarPresenter, "handleDataChange", "amap_image_text_blue_bar",
                        object : XposedInterface.Hooker {
                            override fun intercept(chain: XposedInterface.Chain): Any? {
                                val raw = chain.getArg(0) as? String
                                if (!raw.isNullOrEmpty()) {
                                    logOnce("imageTextBlueBar")
                                    val args = chain.getArgs().toTypedArray()
                                    args[0] = ""
                                    return chain.proceed(args)
                                }
                                return chain.proceed()
                            }
                        }, String::class.java)
            }

            // ImageTextMessageManager.b(ImageTextMessage)
            val imgTextMgr = H.cls(cl, CLS_IMAGE_TEXT_MGR)
            val imgTextMsg = H.cls(cl, CLS_IMAGE_TEXT_MSG)
            if (imgTextMgr != null && imgTextMsg != null) {
                H.hookSig(imgTextMgr, "b", "amap_image_text_msg_show", object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        logOnce("imageTextMessage")
                        return null
                    }
                }, imgTextMsg)
            }

            // LinkageMsgManager.e(boolean)
            val linkageMgr = H.cls(cl, CLS_LINKAGE_MGR)
            if (linkageMgr != null) {
                H.hookSig(linkageMgr, "e", "amap_linkage_msg_show", object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        logOnce("linkageMsg")
                        return null
                    }
                }, java.lang.Boolean.TYPE)
            }

            // DeliveryDisplayHelper.start(Activity, AmapMessage)
            val delivery = H.cls(cl, CLS_DELIVERY)
            if (delivery != null && message != null) {
                H.hookSig(delivery, "start", "amap_delivery_display_start", object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        try {
                            if (shouldBlockMessage(chain.getArg(1))) {
                                logOnce("deliveryDisplay")
                                return null
                            }
                        } catch (_: Throwable) {
                        }
                        return chain.proceed()
                    }
                }, Activity::class.java, message)
            }

            // MainMapMsgDialog.setAmapMessage(AmapMessage)
            val msgDialog = H.cls(cl, CLS_MSG_DIALOG)
            if (msgDialog != null && message != null) {
                H.hookSig(msgDialog, "setAmapMessage", "amap_main_map_msg_dialog",
                        object : XposedInterface.Hooker {
                            override fun intercept(chain: XposedInterface.Chain): Any? {
                                try {
                                    if (shouldBlockMessage(chain.getArg(0))) {
                                        logOnce("mainMapMsgDialog")
                                        return null
                                    }
                                } catch (_: Throwable) {
                                }
                                return chain.proceed()
                            }
                        }, message)
            }

            // AMapHomeMsgManager.i(AmapMessage)
            val homeMsgMgr = H.cls(cl, CLS_HOME_MSG_MGR)
            if (homeMsgMgr != null && message != null) {
                H.hookSig(homeMsgMgr, "i", "amap_home_msg_activity_show",
                        object : XposedInterface.Hooker {
                            override fun intercept(chain: XposedInterface.Chain): Any? {
                                try {
                                    if (shouldBlockMessage(chain.getArg(0))) {
                                        logOnce("homeMsgManager.i")
                                        return null
                                    }
                                } catch (_: Throwable) {
                                }
                                return chain.proceed()
                            }
                        }, message)
            }
        }

        private fun logOnce(via: String) {
            if (logged.compareAndSet(false, true)) {
                H.log(Log.INFO, MainHook.TAG, "event=home_msg_bar_blocked via=" + via)
            }
        }

        /** 纯逻辑入口（便于单元测试）：除紧急预警外，全部蓝条/运营/角色推广消息一律拦截。 */
        @JvmStatic
        fun shouldBlock(isEmergencyNews: Boolean): Boolean = !isEmergencyNews

        @JvmStatic
        fun shouldBlockMessage(msg: Any?): Boolean {
            if (msg == null) return false
            return shouldBlock(isEmergencyNews(msg))
        }

        private fun isEmergencyNews(msg: Any): Boolean {
            if (bool(msg, "isEmergencyNews")) return true
            return "type_emergency" == str(msg, arrayOf("getType", "type"))
        }

        private fun filterEmergencyOnly(raw: Any?): List<Any?> {
            val list = raw as? List<*> ?: return emptyList()
            val kept = ArrayList<Any?>()
            for (item in list) {
                if (item != null && isEmergencyNews(item)) kept.add(item)
            }
            return kept
        }

        private fun bool(msg: Any, name: String): Boolean {
            return try {
                msg.javaClass.getMethod(name).invoke(msg) == java.lang.Boolean.TRUE
            } catch (_: Throwable) {
                false
            }
        }

        private fun str(msg: Any, names: Array<String>): String {
            for (name in names) {
                try {
                    val v = msg.javaClass.getMethod(name).invoke(msg)
                    if (v is String) return v
                } catch (_: Throwable) {
                }
            }
            for (name in names) {
                val field = name.removePrefix("get").replaceFirstChar { it.lowercaseChar() }
                var cls: Class<*>? = msg.javaClass
                while (cls != null && cls != Any::class.java) {
                    try {
                        val f = cls.getDeclaredField(field)
                        f.isAccessible = true
                        val v = f.get(msg)
                        if (v is String) return v
                        break
                    } catch (_: NoSuchFieldException) {
                        cls = cls.superclass
                    } catch (_: Throwable) {
                        break
                    }
                }
            }
            return ""
        }
    }
}
