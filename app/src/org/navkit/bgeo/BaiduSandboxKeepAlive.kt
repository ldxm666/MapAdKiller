package org.navkit.bgeo

import android.app.Application
import android.content.ComponentName
import android.os.Bundle
import android.os.IBinder

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicInteger

import io.github.libxposed.api.XposedInterface

/**
 * 百度地图 `:SandBoxProcess` 账号/钱包 IPC 自愈修复（修复 #74，并改善 #47 钱包链路）。
 *
 * <p>根因（百度 22.3.0 反编译实证）：
 * <ol>
 *   <li>{@code SandBoxServiceHelper.startSandBoxService()} 将静态标志 {@code serviceConnecting = true}
 *       后调用 {@code bindService()}，但 {@code SandboxServiceConnection.onServiceConnected()}
 *       <b>从未把 {@code serviceConnecting} 复位为 {@code false}</b>。免 root 内置版子进程
 *       冷启慢于 500ms（触发 {@code AnrTerminator} 超时）或被 LMK 回收后，{@code SandBoxProxy}
 *       调用 {@code startSandBoxService()} 时 {@code !serviceConnecting} 恒为 false，导致
 *       {@code :SandBoxProcess} 永久无法重连，只能强停重开。</li>
 *   <li>{@code binderDied()} / {@code onServiceDisconnected()} 未清空
 *       {@code SandBoxServiceManager.sandBoxService}，旧的死 Binder 继续被复用。</li>
 *   <li>{@code SapiAccountProxy} 的 {@code getBduss}/{@code getUid}/{@code getDisplayName}
 *       均在 IPC 失败时回退到本会话已登录的 {@code sapiBackup}，唯独 {@code isLogin()}
 *       未检查 {@code UncheckedResult.isSuccess()}，任何瞬时 IPC 失败都会返回 {@code false}
 *       触发误掉登录态。</li>
 * </ol>
 *
 * <p>安全边界：当 IPC 正常返回时严格透传宿主原始 {@code status}（未登录/主动退出必为 false，
 * 绝不伪造登录态）；仅在 IPC 本身失败且 {@code sapiBackup} 同时保有本会话真实非空
 * {@code bduss} 与 {@code uid}（主动 {@code logout()} 会清空 {@code sapiBackup}）时
 * 兜底返回 true 并异步拉起重连。
 */
class BaiduSandboxKeepAlive private constructor() {

    companion object {

        private val healLogs = AtomicInteger()
        private val fallbackLogs = AtomicInteger()
        private const val RESTART_COOLDOWN_MS = 3000L
        @Volatile
        private var lastRestartAt = 0L

        @JvmStatic
        fun canRestart(hasClient: Boolean, startTime: Long, nowMs: Long, lastRestartMs: Long): Boolean {
            if (!hasClient || startTime <= 0L) return false
            return lastRestartMs == 0L || (nowMs - lastRestartMs) >= RESTART_COOLDOWN_MS
        }

        @JvmStatic
        fun install(cl: ClassLoader) {
            val helperCls = H.cls(cl, "com.baidu.mapframework.sandbox.SandBoxServiceHelper")
            val connCls = H.cls(cl, "com.baidu.mapframework.sandbox.SandBoxServiceHelper\$SandboxServiceConnection")
            val deathCls = H.cls(cl, "com.baidu.mapframework.sandbox.SandBoxServiceHelper\$SandboxServiceConnection\$1")
            val mgrCls = H.cls(cl, "com.baidu.mapframework.sandbox.SandBoxServiceManager")
            val proxyCls = H.cls(cl, "com.baidu.mapframework.sandbox.SandBoxProxy")
            val accountCls = H.cls(cl, "com.baidu.mapframework.sandbox.sapi.proxy.SapiAccountProxy")
            val ifaceCls = H.cls(cl, "com.baidu.mapframework.sandbox.ISandBoxService")

            if (helperCls == null || mgrCls == null || proxyCls == null) return

            val serviceConnectingField: Field? = try {
                helperCls.getDeclaredField("serviceConnecting").apply { isAccessible = true }
            } catch (_: Throwable) { null }
            val helperClientField: Field? = try {
                helperCls.getDeclaredField("client").apply { isAccessible = true }
            } catch (_: Throwable) { null }
            val startTimeField: Field? = try {
                helperCls.getDeclaredField("startTime").apply { isAccessible = true }
            } catch (_: Throwable) { null }
            val connClientField: Field? = try {
                connCls?.getDeclaredField("client")?.apply { isAccessible = true }
            } catch (_: Throwable) { null }
            val restartMethod: Method? = try {
                helperCls.getDeclaredMethod("restartSandBoxService", Application::class.java)
                    .apply { isAccessible = true }
            } catch (_: Throwable) { null }
            val mgrInstanceM: Method? = try {
                mgrCls.getDeclaredMethod("getInstance").apply { isAccessible = true }
            } catch (_: Throwable) { null }
            val mgrGetM: Method? = try {
                mgrCls.getDeclaredMethod("getSandBoxService").apply { isAccessible = true }
            } catch (_: Throwable) { null }
            val mgrSetM: Method? = try {
                if (ifaceCls != null) {
                    mgrCls.getDeclaredMethod("setSandBoxService", ifaceCls).apply { isAccessible = true }
                } else null
            } catch (_: Throwable) { null }
            val asBinderM: Method? = try {
                ifaceCls?.getMethod("asBinder")
            } catch (_: Throwable) { null }

            fun resetConnecting() {
                try { serviceConnectingField?.setBoolean(null, false) } catch (_: Throwable) {}
            }

            fun clearService(onlyIfDead: Boolean): Boolean {
                try {
                    val mgr = mgrInstanceM?.invoke(null) ?: return false
                    val svc = mgrGetM?.invoke(mgr)
                    if (svc != null && onlyIfDead) {
                        val binder = asBinderM?.invoke(svc) as? IBinder
                        if (binder != null && binder.isBinderAlive) return false
                    }
                    if (svc != null) {
                        mgrSetM?.invoke(mgr, null)
                        return true
                    }
                } catch (_: Throwable) {}
                return false
            }

            fun triggerRestart(reason: String) {
                // 必须在宿主已经初始化 SandBoxServiceHelper.client 与首次 startSandBoxService 之后才允许拉起，
                // 否则 restartSandBoxService 会把 null client 绑进 SandboxServiceConnection，
                // onServiceConnected 执行 this.client.onFeedBack(72, intent) 直接主线程 NPE 闪退！
                val hasClient = try { helperClientField?.get(null) != null } catch (_: Throwable) { false }
                val startedAt = try { startTimeField?.getLong(null) ?: 0L } catch (_: Throwable) { 0L }
                val now = android.os.SystemClock.uptimeMillis()
                if (!canRestart(hasClient, startedAt, now, lastRestartAt)) return
                lastRestartAt = now
                resetConnecting()
                try {
                    val app = Class.forName("android.app.ActivityThread")
                        .getMethod("currentApplication").invoke(null) as? Application
                    if (app != null && restartMethod != null) {
                        restartMethod.invoke(null, app)
                        if (healLogs.getAndIncrement() < 8) {
                            H.log("event=baidu_sandbox_heal reason=$reason")
                        }
                    }
                } catch (_: Throwable) {}
            }

            // 1. onServiceConnected：防 null client NPE 闪退，并在结束后复位 serviceConnecting = false
            if (connCls != null) {
                BaiduHooks.hook(connCls, "onServiceConnected", "baidu_sandbox_connected",
                    XposedInterface.Hooker { chain ->
                        if (connClientField != null) {
                            val connObj = chain.thisObject
                            var c = try { connClientField.get(connObj) } catch (_: Throwable) { null }
                            if (c == null && helperClientField != null) {
                                val hc = try { helperClientField.get(null) } catch (_: Throwable) { null }
                                if (hc != null) {
                                    try {
                                        connClientField.set(connObj, hc)
                                        c = hc
                                    } catch (_: Throwable) {}
                                }
                            }
                            if (c == null) {
                                resetConnecting()
                                if (healLogs.getAndIncrement() < 8) {
                                    H.log("event=baidu_sandbox_skip_null_client")
                                }
                                return@Hooker null
                            }
                        }
                        try {
                            chain.proceed()
                        } finally {
                            resetConnecting()
                        }
                    }, ComponentName::class.java, IBinder::class.java)

                // 2. onServiceDisconnected 前清理失效服务引用并复位连接标志
                BaiduHooks.hook(connCls, "onServiceDisconnected", "baidu_sandbox_disconnected",
                    XposedInterface.Hooker { chain ->
                        clearService(onlyIfDead = false)
                        resetConnecting()
                        chain.proceed()
                    }, ComponentName::class.java)
            }

            // 3. binderDied 前清理失效服务引用并复位连接标志
            if (deathCls != null) {
                BaiduHooks.hook(deathCls, "binderDied", "baidu_sandbox_binder_died",
                    XposedInterface.Hooker { chain ->
                        clearService(onlyIfDead = false)
                        resetConnecting()
                        chain.proceed()
                    })
            }

            // 4. callUncheckFunction 失败时若 Binder 已死则立刻清理并重连
            val callUncheckM: Method? = try {
                proxyCls.getDeclaredMethod("callUncheckFunction", Int::class.javaPrimitiveType!!, Bundle::class.java)
                    .apply { isAccessible = true }
            } catch (_: Throwable) { null }
            val uncheckedCls = H.cls(cl, "com.baidu.mapframework.sandbox.UncheckedResult")
            val isSuccessM: Method? = try { uncheckedCls?.getMethod("isSuccess") } catch (_: Throwable) { null }
            val getResultM: Method? = try { uncheckedCls?.getMethod("getResultBundle") } catch (_: Throwable) { null }

            if (callUncheckM != null && isSuccessM != null) {
                BaiduHooks.hook(proxyCls, "callUncheckFunction", "baidu_sandbox_call",
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        val ok = try { result != null && (isSuccessM.invoke(result) as? Boolean == true) } catch (_: Throwable) { true }
                        if (!ok) {
                            if (clearService(onlyIfDead = true)) {
                                triggerRestart("dead_binder_on_call")
                            } else {
                                resetConnecting()
                            }
                        }
                        result
                    }, Int::class.javaPrimitiveType!!, Bundle::class.java)
            }

            // 5. SapiAccountProxy.isLogin()：IPC 正常时严格返回宿主真实状态；
            //    仅当 IPC 瞬时失败且本会话 sapiBackup 同时有非空 bduss+uid 时兜底不误掉线。
            if (accountCls != null && callUncheckM != null && isSuccessM != null && getResultM != null) {
                val backupField: Field? = try {
                    accountCls.getDeclaredField("sapiBackup").apply { isAccessible = true }
                } catch (_: Throwable) { null }
                if (backupField != null) {
                    BaiduHooks.hook(accountCls, "isLogin", "baidu_sandbox_is_login",
                        XposedInterface.Hooker { chain ->
                            val unchecked = try {
                                callUncheckM.invoke(null, 6, Bundle())
                            } catch (_: Throwable) {
                                return@Hooker chain.proceed()
                            }
                            val ok = try { unchecked != null && (isSuccessM.invoke(unchecked) as? Boolean == true) } catch (_: Throwable) { false }
                            if (ok) {
                                val bundle = try { getResultM.invoke(unchecked) as? Bundle } catch (_: Throwable) { null }
                                return@Hooker (bundle != null && bundle.containsKey("status") && bundle.getBoolean("status"))
                            }
                            // IPC 失败：仅检查本会话已缓存的真实登录凭据（logout() 会清空 sapiBackup）
                            val backup = try { backupField.get(chain.thisObject) } catch (_: Throwable) { null }
                            val bduss = try { backup?.javaClass?.getMethod("getBduss")?.invoke(backup) as? String } catch (_: Throwable) { null }
                            val uid = try { backup?.javaClass?.getMethod("getUid")?.invoke(backup) as? String } catch (_: Throwable) { null }
                            triggerRestart("is_login_ipc_failed")
                            if (!bduss.isNullOrEmpty() && !uid.isNullOrEmpty()) {
                                if (fallbackLogs.getAndIncrement() < 8) {
                                    H.log("event=baidu_sandbox_login_preserved reason=ipc_transient_failure")
                                }
                                return@Hooker true
                            }
                            false
                        })
                }
            }
        }
    }
}
