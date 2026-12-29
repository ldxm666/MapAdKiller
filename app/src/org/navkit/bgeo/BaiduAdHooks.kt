package org.navkit.bgeo

import android.view.View
import java.util.List

import io.github.libxposed.api.XposedInterface

/** Native homepage promotions, verified against Baidu Map 22.0.0 (1650). */
class BaiduAdHooks private constructor() {

    companion object {

        private const val PRESENTERS = "com.baidu.baidumaps.aihome.map.presenter."

        /**
         * {@code showEventEntry} 两个重载共用的短路体：不 proceed ⇒ 图标根本不建。
         *
         * <p>抽成常量而不是写两遍 {@code chain -> null}：这两处必须是同一个决定，
         * 分开写迟早有人只改一份，就变成「普通入口拦了、强制入口漏了」这种半截状态。
         * 目标方法返回 {@code void}，返回 {@code null} 合法（调用方丢弃返回值）。
         */
        private val SUPPRESS: XposedInterface.Hooker = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                return null
            }
        }

        @JvmStatic
        fun install(cl: ClassLoader) {
            val yellow = H.cls(cl, PRESENTERS + "YellowBannerPresenter")
            // Prevent both ordinary notices and carousel notices before inflation/timer creation.
            BaiduHooks.hook(yellow, "showYellowBanner", XposedInterface.Hooker { chain -> null },
                    H.cls(cl, "com.baidu.baidumaps.base.yellowbanner.e"))
            BaiduHooks.hook(yellow, "showSwitcherBanner", XposedInterface.Hooker { chain -> null }, List::class.java)
            BaiduHooks.hook(yellow, "tryShowYellowBanner", XposedInterface.Hooker { chain -> null })
            BaiduHooks.hook(yellow, "showYbBannerAnim", XposedInterface.Hooker { chain -> null })
            BaiduHooks.hook(yellow, "onResumeForYB", XposedInterface.Hooker { chain -> null })
            BaiduHooks.hook(yellow, "initViews", XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                BaiduHooks.hide(BaiduHooks.field(chain.getThisObject(), "mYbView") as View?)
                result
            })

            val operation = H.cls(cl, PRESENTERS + "HomeMapOperatePresenter")
            // V22/coin activity icon: suppress ordinary and splash-linked entry creation.
            // 22.1.0 实查（dexsql 直读 base.apk 的 methods 表）showEventEntry 有**两个**重载：
            //   showEventEntry()V    ← 无参入口
            //   showEventEntry(Z)V   ← 带"是否强制"标志的入口
            // 只挂 (Z) 时无参那条照常把 V22 / 现金签到图标建出来。更难受的是它**查不出来**：
            // 宿主走无参重载 ⇒ 我们的钩子从未被调用 ⇒ logcat 里只有 HOOKED、没有 HIT、没有 miss，
            // 表现就是「升级后广告图标又回来了」却一条异常都没有。
            BaiduHooks.hook(operation, "showEventEntry", SUPPRESS, java.lang.Boolean.TYPE)
            // 无参重载：id 显式区分（baidu_evententry_0），不与被上面那条占用的自动 id 混在一起。
            BaiduHooks.hook(operation, "showEventEntry", "baidu_evententry_0", SUPPRESS)
            // 22.0.50: xe.c -> fe.c; 22.3.0: fe.c -> je.c (R8 每版重排事件载体类名).
            // 按方法名 + 参数特征（单参且该参数类声明返回 SplashLinkageModel 的方法，或退回候选类名）动态匹配，
            // 避免升级后再次出现 miss baidu_onEventMainThreadHomeMapOperatePresenter。
            val linkageMethod = findSplashLinkageEventMethod(cl, operation)
            if (linkageMethod != null) {
                H.hook(linkageMethod, "baidu_onEventMainThreadHomeMapOperatePresenter", SUPPRESS)
            } else {
                BaiduHooks.hook(operation, "onEventMainThread", SUPPRESS, H.cls(cl, "je.c") ?: H.cls(cl, "fe.c"))
            }
            BaiduHooks.hook(operation, "setEventEntryVisibleForYB", XposedInterface.Hooker { chain ->
                chain.proceed(arrayOf<Any?>(false))
            }, java.lang.Boolean.TYPE)
            BaiduHooks.hook(operation, "onResume", XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                BaiduHooks.hide(BaiduHooks.field(chain.getThisObject(), "mEventEntryView") as View?)
                result
            })

            // B1: 首页左侧悬浮 AI 气泡（「问我」）— GlobalAiEntranceView / AiEntranceView
            for (name in arrayOf(
                "com.baidu.baidumaps.aihome.globalai.GlobalAiEntranceView",
                "com.baidu.baidumaps.aihome.globalai.AiEntranceView"
            )) {
                val cls = H.cls(cl, name) ?: continue
                BaiduHooks.hook(cls, "setVisibility", "baidu_global_ai_vis_${cls.simpleName}", XposedInterface.Hooker { chain ->
                    chain.proceed(arrayOf<Any?>(View.GONE))
                }, Integer.TYPE)
                for ((idx, ctor) in cls.declaredConstructors.withIndex()) {
                    H.hook(ctor, "baidu_global_ai_ctor_${cls.simpleName}_$idx", XposedInterface.Hooker { chain ->
                        val r = chain.proceed()
                        (chain.thisObject as? View)?.visibility = View.GONE
                        r
                    })
                }
            }

            // B2: 驾车路线页左上角语音/运营挂件（「陪伴团团 / 解锁语音」— FloatOpView）
            for (name in arrayOf(
                "com.baidu.baidumaps.operation.floatop.FloatOpView",
                "com.baidu.voicesquare.module.postcard.view.FloatOpView"
            )) {
                val cls = H.cls(cl, name) ?: continue
                for ((idx, ctor) in cls.declaredConstructors.withIndex()) {
                    H.hook(ctor, "baidu_floatop_ctor_${cls.simpleName}_$idx", XposedInterface.Hooker { chain ->
                        val r = chain.proceed()
                        (chain.thisObject as? View)?.visibility = View.GONE
                        r
                    })
                }
                for (m in cls.declaredMethods) {
                    if (m.returnType != Void.TYPE) continue
                    if (m.name == "show" || m.name == "showTextLink" || m.name == "setFloatIconModel") {
                        H.hook(m, "baidu_floatop_${cls.simpleName}_${m.name}_${m.parameterCount}", XposedInterface.Hooker { chain ->
                            (chain.thisObject as? View)?.visibility = View.GONE
                            null
                        })
                    }
                }
            }

            // B3b: 运营弹窗 / 增长引擎弹窗 / 应用内领券悬浮横幅（PopAdDialog / PopAdView / PopBizView / CommonPopDialog）
            val popDialog = H.cls(cl, "com.baidu.baidumaps.operation.popad.PopAdDialog")
            if (popDialog != null) {
                BaiduHooks.hook(popDialog, "onCreate", "baidu_popad_dialog", XposedInterface.Hooker { chain ->
                    val r = chain.proceed()
                    try { (chain.thisObject as? android.app.Dialog)?.dismiss() } catch (_: Throwable) {}
                    r
                }, android.os.Bundle::class.java)
            }
            for (name in arrayOf(
                "com.baidu.baidumaps.operation.popad.PopAdView",
                "com.baidu.baidumaps.operation.popad.PopBizView",
                "com.baidu.baidumaps.operation.commonpop.CommonPopAutoCloseCustomView"
            )) {
                val cls = H.cls(cl, name) ?: continue
                for ((idx, ctor) in cls.declaredConstructors.withIndex()) {
                    H.hook(ctor, "baidu_popview_${cls.simpleName}_$idx", XposedInterface.Hooker { chain ->
                        val r = chain.proceed()
                        (chain.thisObject as? View)?.visibility = View.GONE
                        r
                    })
                }
                for (m in cls.declaredMethods) {
                    if (m.returnType == Void.TYPE && (m.name == "bindBizData" || m.name == "onAttachedToWindow")) {
                        H.hook(m, "baidu_popview_${cls.simpleName}_${m.name}_${m.parameterCount}", XposedInterface.Hooker { chain ->
                            (chain.thisObject as? View)?.visibility = View.GONE
                            null
                        })
                    }
                }
            }
            val commonPop = H.cls(cl, "com.baidu.baidumaps.operation.commonpop.CommonPopDialog")
            if (commonPop != null) {
                BaiduHooks.hook(commonPop, "onViewAttachedToWindow", "baidu_commonpop_attach", XposedInterface.Hooker { chain ->
                    val v = chain.getArg(0) as? View
                    if (v != null) v.visibility = View.GONE
                    try { commonPop.getMethod("dismiss").invoke(chain.thisObject) } catch (_: Throwable) {}
                    null
                }, View::class.java)
            }
            val commonPopRepo = H.cls(cl, "com.baidu.baidumaps.operation.commonpop.repo.CommonPopRepository")
            if (commonPopRepo != null) {
                for (m in commonPopRepo.declaredMethods) {
                    if (m.name == "e" && m.returnType == Void.TYPE && m.parameterCount == 2) {
                        H.hook(m, "baidu_commonpop_repo_refresh", SUPPRESS)
                    }
                }
            }
        }

        private fun findSplashLinkageEventMethod(cl: ClassLoader, operation: Class<*>?): java.lang.reflect.Method? {
            if (operation == null) return null
            val modelCls = H.cls(cl, "com.baidu.baidumaps.operation.splash.model.SplashLinkageModel")
            try {
                for (m in operation.declaredMethods) {
                    if (m.name != "onEventMainThread") continue
                    val ps = m.parameterTypes
                    if (ps.size != 1) continue
                    val p = ps[0]
                    if (modelCls != null) {
                        val matches = try {
                            p.declaredMethods.any { it.returnType == modelCls }
                                    || p.declaredConstructors.any { c -> c.parameterTypes.any { it == modelCls } }
                        } catch (_: Throwable) { false }
                        if (matches) return m
                    } else if (!p.name.startsWith("com.baidu.")) {
                        return m
                    }
                }
            } catch (_: Throwable) {
            }
            return null
        }
    }
}
