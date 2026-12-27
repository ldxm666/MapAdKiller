package org.navkit.geoassist

import android.util.Log

import java.lang.reflect.Executable
import java.lang.reflect.Method

import io.github.libxposed.api.XposedInterface

/**
 * 强制去除版本更新提示（默认生效，不提供开关）。
 *
 * <h3>只掐"提示升级"这一条链路，网络层一条不碰</h3>
 * 高德的更新检查是 `ws/app/conf/app_update` 这条自有协议，请求由
 * `AppUpdateRequest`（classes6）发出，回调是
 * `AppUpgradeController$AppUpdateCallBack.b(Object)`（classes4）。
 * 回调里做的事很多 —— 写 `gray_res`、记 `app_uct` 次数、手动检查时弹
 * "已是最新版本" Toast —— 这些都不该动。真正决定"弹不弹升级框"的只有两个方法：
 *
 * <pre>
 *   AppUpgradeController.w(Lcom/amap/bundle/appupgrade/e;ZZ)V   唯一调用方 = AppUpdateCallBack.b
 *       └─ 不满足展示条件就 return；否则 new AppUpgradeController$a(...) + UiExecutor.post
 *          → $a.run 里 AlertView$a = UpgradeHelper.c(...) → IPageContext.showViewLayer + 动画
 *
 *   AppUpgradeController.v(Z)V                                  另一个 AlertView 构造点
 * </pre>
 *
 * 所以把这两个方法变成空实现，就等于"请求照发、回调照跑、书签照写，只是永远不弹框"。
 * 这是能想到的最保守的落点：不动 AOS 网络层（不会误伤任何正常请求），不动回调里的状态机
 * （不会把"手动检查"的 ProgressDlg 卡住），也不碰 `ws/app/conf/app_update` 本身。
 *
 * <h3>为什么不用 hookAll 之外的写法</h3>
 * 精确签名要用 `Lcom/amap/bundle/appupgrade/e;` 这个混淆类做参数类型。类名跨版本
 * 会重排，一旦解析失败，精确签名这条就整条落空。所以先用精确签名，失败再退回按名 + 运行时
 * 形状校验（返回 void、形参个数对得上）—— 校验放在拦截器里，就算将来多了同名的别的重载，
 * 也只会放行而不是把它 return 掉。
 *
 * <h3>找不到就安静跳过</h3>
 * 类不在、方法不在、框架没给 module：全部只留一行 WARN，不抛、不重试、不猜替代类。
 */
object AmapUpdateBlock {

    private const val CLS_CONTROLLER = "com.amap.bundle.appupgrade.AppUpgradeController"

    @JvmStatic
    fun install(cl: ClassLoader) {
        val controller = H.cls(cl, CLS_CONTROLLER)
        if (controller == null) {
            H.log(Log.WARN, MainHook.TAG,
                    "event=anchor_miss feature=update_block name=" + CLS_CONTROLLER)
            return
        }

        // 按公开参数类型动态匹配，不依赖跨构建重排的混淆方法名：
        //   国内 17.06.0.2020：u(Z)V / v(AppUpgradeInfo,Z,File)V / w(AppUpgradeInfo,Z,Z)V / x(I,String,Z)V
        //   Play 17.06.0.2022：r(Z)V / s(AppUpgradeInfo,Z,File)V / t(I,String,Z)V
        //   旧版 17.02：w(e,Z,Z)V / v(Z)V（Play: w(I,String,Z)V / v(c,Z,Z)V）
        val infoCls = H.cls(cl, "com.amap.bundle.appupgrade.AppUpgradeInfo")
        val hookedNames = HashSet<String>()
        var matched = 0
        val singleBoolVoid = ArrayList<Method>()
        for (m in controller.declaredMethods) {
            if (m.returnType != Void.TYPE) continue
            if (java.lang.reflect.Modifier.isStatic(m.modifiers)) continue
            val ps = m.parameterTypes
            val sigMatch = when (ps.size) {
                1 -> if (ps[0] == java.lang.Boolean.TYPE) { singleBoolVoid.add(m); false } else false
                3 -> (infoCls != null && ps[0] == infoCls && ps[1] == java.lang.Boolean.TYPE &&
                        (ps[2] == java.lang.Boolean.TYPE || ps[2] == java.io.File::class.java)) ||
                        (ps[0] == Integer.TYPE && ps[1] == String::class.java && ps[2] == java.lang.Boolean.TYPE)
                else -> false
            }
            if (sigMatch && hookedNames.add(m.name + "/" + ps.size)) {
                H.hookSig(controller, m.name, "amap_update_block_" + m.name + "_" + ps.size,
                        suppress(ps.size), *ps)
                matched++
            }
        }
        if (singleBoolVoid.size == 1) {
            val m = singleBoolVoid[0]
            if (hookedNames.add(m.name + "/1")) {
                H.hookSig(controller, m.name, "amap_update_block_bool_" + m.name,
                        suppress(1), java.lang.Boolean.TYPE)
                matched++
            }
        }
        // 兼容 17.02 旧版（参数为混淆类型 com.amap.bundle.appupgrade.e / c）
        var legacy = 0
        if (matched == 0) {
            legacy += H.hookAll(controller, "w", "amap_update_block_w", suppress(3))
            legacy += H.hookAll(controller, "v", "amap_update_block_v", suppress(1, 3))
        }

        H.log(Log.INFO, MainHook.TAG,
                "event=update_block_install matched=" + matched + " legacy=" + legacy
                        + " hooks=" + hookedNames.sorted().joinToString(","))
        if (Config.debugLog()) probeCallback(cl)
    }

    /**
     * 只观察、不改行为：证明「更新检查这条链路真的跑到了」。
     *
     * <h3>为什么必须有这个探针</h3>
     * 只把 `w`/`v` 变成空实现，能证明的是「没弹框」，<b>不能</b>证明「检查真的执行过」——
     * 用户点了「检查更新」、请求失败、或者 tap 根本没命中，日志是一模一样的空白。
     * 这种情况写「已拦截」就是假通过。
     *
     * <p>`AppUpgradeController$AppUpdateCallBack.b(Object)` 是 `ws/app/conf/app_update`
     * 的响应回调，也是 `w` 的唯一调用方。它一旦命中，就说明：
     * 请求发了 → 响应回来了 → 回调跑了 → 而且框没弹出来。三段合一才算证据。
     *
     * <p>只在首次命中打一行，之后零成本；只 `proceed`，不碰参数也不碰返回值。
     */
    private fun probeCallback(cl: ClassLoader) {
        val callback = H.cls(cl, "com.amap.bundle.appupgrade.AppUpgradeController\$AppUpdateCallBack")
        if (callback == null) {
            H.log(Log.WARN, MainHook.TAG, "event=anchor_miss feature=update_probe"
                    + " name=AppUpgradeController\$AppUpdateCallBack")
            return
        }
        val observer = object : XposedInterface.Hooker {
            private var hits = 0

            override fun intercept(chain: XposedInterface.Chain): Any? {
                // 计数而不是「只打一次」：冷启动时高德自己会走一遍更新检查，那一次会把一次性
                // 标记吃掉，于是**手动点「检查更新」那一次在日志里完全看不见** —— 而那正是
                // 要证的那一次。前 5 次都打，之后闭嘴。
                if (hits < 5) {
                    hits++
                    H.log(Log.INFO, MainHook.TAG, "event=update_check_reached"
                            + " method=AppUpdateCallBack.b n=" + hits)
                }
                return chain.proceed()
            }
        }
        // 形状不写死：b(Object) 的形参类型是混淆实体，跨版本会变。这里按名字挂，
        // 反正只 proceed，挂到哪个重载都不会改变行为。
        H.hookAll(callback, "b", "amap_update_probe_b", observer)
    }

    /**
     * Swallow the call when it has the expected shape, pass it through otherwise.
     *
     * <p>The shape check is what makes the by-name fallback safe: `hookAll` hooks every
     * overload with that name, and returning `null` from a method that is supposed to
     * return a value would corrupt the caller. Only a `void` method with the expected
     * parameter count is suppressed.
     */
    private fun suppress(vararg parameterCounts: Int): XposedInterface.Hooker {
        return object : XposedInterface.Hooker {
            private var reported = false

            override fun intercept(chain: XposedInterface.Chain): Any? {
                // getReturnType() lives on Method, not on Executable: an Executable may be a
                // Constructor, which has no return type at all.
                val executable: Executable = chain.executable
                if (executable !is Method) return chain.proceed()
                val method = executable
                if (method.returnType != Void.TYPE) return chain.proceed()
                var wanted = false
                for (n in parameterCounts) {
                    if (method.parameterCount == n) {
                        wanted = true
                        break
                    }
                }
                if (!wanted) return chain.proceed()
                if (!reported) {
                    reported = true
                    H.log(Log.INFO, MainHook.TAG, "event=update_blocked method="
                            + method.name + " params=" + method.parameterCount)
                }
                return null
            }
        }
    }
}
