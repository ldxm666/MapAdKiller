package org.navkit.bgeo

import android.util.Log

import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicInteger

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule

/**
 * API 102 通用挂钩工具。
 *
 * 设计取向与"静默失效"相反：每一次挂钩都打 HOOKED 或 miss，
 * 安装结束打 install_done ok=/miss=。用户拿 logcat 就能判断
 * "模块没生效" 是挂钩失败还是规则没命中。
 */
class H private constructor() {

    companion object {

        @Volatile
        @JvmField
        var module: XposedModule? = null

        /**
         * Per-hook chatter ("HOOKED …", first "HIT …") is useful when debugging but costly on
         * a cold start: 110 hooks x one log line each lands right in the first-frame window.
         * Off by default; the miss warnings and the install_done summary stay.
         */
        @Volatile
        @JvmField
        var verbose = false

        @JvmField
        val ok = AtomicInteger()

        @JvmField
        val miss = AtomicInteger()

        @JvmStatic
        fun log(priority: Int, tag: String, msg: String) {
            try {
                org.navkit.geoassist.CaptureLog.note(priority, tag, msg)
            } catch (_: Throwable) {
            }
            val m = module
            if (m != null) {
                m.log(priority, tag, msg)
            } else {
                Log.println(priority, tag, msg)
            }
        }

        @JvmStatic
        fun log(priority: Int, tag: String, msg: String, t: Throwable?) {
            try {
                org.navkit.geoassist.CaptureLog.note(priority, tag, msg + if (t != null) " : " + t else "")
            } catch (_: Throwable) {
            }
            val m = module
            if (m != null) {
                m.log(priority, tag, msg, t)
            } else {
                Log.println(priority, tag, msg + " : " + t)
            }
        }

        @JvmStatic
        fun log(msg: String) {
            log(Log.INFO, MainHook.TAG, msg)
        }

        @JvmStatic
        fun cls(cl: ClassLoader?, name: String): Class<*>? {
            return try { cl!!.loadClass(name) } catch (t: Throwable) { null }
        }

        /**
         * 挂一个可执行体（方法**或构造器**）；返回是否成功。
         *
         * <p>参数类型是 {@link java.lang.reflect.Executable} 而不是 {@code Method}：
         * 构造器在反射里是 {@code Constructor}，**不在 {@code getDeclaredMethods()} 里**，
         * 必须走 {@code getDeclaredConstructors()}。libxposed 的
         * {@code hook(Executable)} 两者都收，所以这里放宽类型。
         * （2.2.7 第一次写"创建即隐藏"时按 Method 找 {@code <init>}，结果一个都没挂上，
         * 日志里就是 {@code widgets=0/8}。）
         */
        @JvmStatic
        fun hook(m: java.lang.reflect.Executable?, id: String, hk: XposedInterface.Hooker): Boolean {
            if (m == null) {
                miss.incrementAndGet()
                log(Log.WARN, MainHook.TAG, "miss " + id + " (method not found)")
                return false
            }
            try {
                m.isAccessible = true
                val mod = module
                if (mod == null) {
                    miss.incrementAndGet()
                    log(Log.WARN, MainHook.TAG, "miss " + id + " (module null)")
                    return false
                }
                val inner: XposedInterface.Hooker = hk
                val hid = id
                val guarded = org.navkit.core.HookGuard(id, inner,
                        object : org.navkit.core.HookGuard.Reporter {
                            override fun disabled(name: String, error: Throwable) {
                                log(Log.WARN, MainHook.TAG, "event=hook_disabled id=" + name + " reason=" + error.javaClass.simpleName + ": " + error.message)
                            }
                        })
                mod.hook(m)
                   .setId(id)
                   .setExceptionMode(XposedInterface.ExceptionMode.DEFAULT)
                   .intercept(object : XposedInterface.Hooker {
                       private var first = true
                       override fun intercept(chain: XposedInterface.Chain): Any? {
                           if (first) {
                               first = false
                               if (verbose) log(Log.INFO, MainHook.TAG, "HIT " + hid)
                           }
                           return guarded.intercept(chain)
                       }
                   })
                ok.incrementAndGet()
                if (verbose) log(Log.INFO, MainHook.TAG, "HOOKED " + id + " -> " + m)
                return true
            } catch (t: Throwable) {
                miss.incrementAndGet()
                log(Log.WARN, MainHook.TAG, "miss " + id + " err=" + t)
                return false
            }
        }

        /**
         * 按名取方法（取第一个非抽象、参数个数匹配的）。
         * argCount &lt; 0 表示不限参数个数。
         */
        @JvmStatic
        fun method(c: Class<*>?, name: String, argCount: Int): Method? {
            if (c == null) return null
            try {
                for (m in c.declaredMethods) {
                    if (m.name != name) continue
                    if (Modifier.isAbstract(m.modifiers)) continue
                    if (argCount >= 0 && m.parameterTypes.size != argCount) continue
                    return m
                }
            } catch (ignored: Throwable) {}
            return null
        }

        @JvmStatic
        fun hookAll(c: Class<*>?, name: String, idPrefix: String, hk: XposedInterface.Hooker): Int {
            if (c == null) return 0
            val all: Array<Method> = try {
                c.declaredMethods
            } catch (_: Throwable) {
                return 0
            }
            var n = 0
            for (i in all.indices) {
                val m = all[i]
                if (m.name != name || Modifier.isAbstract(m.modifiers)) continue
                if (hook(m, idPrefix + "_" + i, hk)) n++
            }
            return n
        }

        @JvmStatic
        fun hostDataRoots(pkg: String): List<String> {
            val roots = java.util.LinkedHashSet<String>()
            fun addRoot(raw: String?) {
                if (raw == null) return
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return
                val resolved = try {
                    java.io.File(trimmed).canonicalPath
                } catch (_: Throwable) {
                    trimmed
                }.trimEnd('/')
                if (resolved.isNotEmpty()) roots.add(resolved)
            }
            fun collectFromContext(ctx: android.content.Context?) {
                if (ctx == null) return
                val ctxPkg = try { ctx.packageName } catch (_: Throwable) { null }
                if (pkg.isNotEmpty() && ctxPkg != pkg) return
                try { addRoot(ctx.applicationInfo?.dataDir) } catch (_: Throwable) {}
                try { addRoot(ctx.filesDir?.parentFile?.canonicalPath) } catch (_: Throwable) {}
            }
            try { collectFromContext(org.navkit.core.HostPrefs.hostContext()) } catch (_: Throwable) {}
            val currentApp = try {
                Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null) as? android.content.Context
            } catch (_: Throwable) { null }
            collectFromContext(currentApp)
            if (pkg.isNotEmpty()) {
                val userId = try { android.os.Process.myUid() / 100000 } catch (_: Throwable) { 0 }
                addRoot("/data/user/$userId/$pkg")
                addRoot("/data/user_de/$userId/$pkg")
                addRoot("/data/user/0/$pkg")
                addRoot("/data/data/$pkg")
            }
            return java.util.ArrayList(roots)
        }

        @JvmStatic
        fun isWithinHostSubdir(canonicalPath: String, pkg: String, relSubdir: String): Boolean {
            if (canonicalPath.isEmpty()) return false
            val normPath = canonicalPath.trimEnd('/')
            val normRel = relSubdir.trim('/')
            for (root in hostDataRoots(pkg)) {
                val base = if (normRel.isEmpty()) root.trimEnd('/') else root.trimEnd('/') + "/" + normRel
                if (normPath == base || normPath.startsWith(base + "/")) return true
            }
            return false
        }

        @JvmStatic
        fun done(pkg: String) {
            log(Log.INFO, MainHook.TAG, "event=install_done pkg=" + pkg
                    + " ok=" + ok.get() + " miss=" + miss.get())
        }
    }
}