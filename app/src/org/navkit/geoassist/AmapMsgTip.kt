// language: Kotlin, file: AmapMsgTip.kt, module: MapAdKiller, target: 高德地图 17.06
package org.navkit.geoassist

import android.util.Log
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 首页顶部蓝色消息条（`msg_tip` 地图挂件，如「请查收：[你的签到红包]」活动推广）。
 *
 * <p>数据来自高德消息盒子（`aMap.db/ MSGBOX` 的服务端消息）；优先级 100..300 的营销消息经
 * `MainMapMsgBoxDispatcher.showTips(AmapMessage)` 显示为顶部蓝条。这里只拦「广告/活动」类
 * 消息（`isADMsg()`、`type=type_activity`、`actionUri` 含 `amap_blue_bar`），紧急/系统提示放行。
 * 拦在 dispatcher 入口而不是视图层：返回 false 时不会污染 `mMessageStatus` 的 tip 状态；
 * 开关 [Config.K_HOME_MSG_BAR] 语义 true=显示保留，默认 false=去除。
 */
class AmapMsgTip private constructor() {

    companion object {
        private const val CLS_DISPATCHER =
                "com.autonavi.bundle.amaphome.msg.impl.MapHomeMsgDispatchServiceImpl\$MainMapMsgBoxDispatcher"
        private const val CLS_MESSAGE = "com.autonavi.minimap.bundle.msgbox.entity.AmapMessage"
        private val logged = AtomicBoolean(false)

        @JvmStatic
        fun install(cl: ClassLoader) {
            val dispatcher = H.cls(cl, CLS_DISPATCHER)
            val message = H.cls(cl, CLS_MESSAGE)
            if (dispatcher == null || message == null) {
                H.log(Log.WARN, MainHook.TAG, "event=home_msg_bar_miss dispatcher=" +
                        (dispatcher != null) + " message=" + (message != null))
                return
            }
            H.hookSig(dispatcher, "showTips", "amap_home_msg_bar", object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    try {
                        if (!Config.visible(Config.K_HOME_MSG_BAR) && isAdLike(chain.getArg(0))) {
                            if (logged.compareAndSet(false, true)) {
                                H.log(Log.INFO, MainHook.TAG, "event=home_msg_bar_blocked via=dispatcher")
                            }
                            return false
                        }
                    } catch (ignored: Throwable) {
                    }
                    return chain.proceed()
                }
            }, message)
            H.log(Log.INFO, MainHook.TAG, "event=home_msg_bar_hook name=dispatcher.showTips")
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
                try {
                    val f = msg.javaClass.getDeclaredField(field)
                    f.isAccessible = true
                    val v = f.get(msg)
                    if (v is String) return v
                } catch (_: Throwable) {
                }
            }
            return ""
        }

        private fun isAdLike(msg: Any?): Boolean {
            if (msg == null) return false
            if (bool(msg, "isEmergencyNews")) return false
            if (bool(msg, "isADMsg")) return true
            if ("type_activity" == str(msg, arrayOf("getType"))) return true
            if (str(msg, arrayOf("getActionUri", "getActionURI", "getActionUrl")).contains("amap_blue_bar")) return true
            return false
        }
    }
}
