package org.navkit.bgeo

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.lang.reflect.Method
import java.security.MessageDigest

import io.github.libxposed.api.XposedInterface

/** Only verified page modules are adapted; built-ins and other Talos pages are untouched. */
class BaiduTalos private constructor() {

    companion object {

        private val paths: MutableMap<String, String> = HashMap()

        @JvmStatic
        fun install(cl: ClassLoader) {
            BaiduHooks.hook(H.cls(cl, "com.baidu.talos.core.runtime.TalosBaseRuntime"), "getModulePath",
                    XposedInterface.Hooker { chain ->
                        val path = chain.proceed() as String?
                        val module = chain.getArg(0) as String?
                        if (module == "userCore" || module == "userCenter") {
                            val runtime = chain.getThisObject()
                            if (runtime != null) BaiduMineCards.track(runtime)
                        }
                        adapt(module, path)
                    }, String::class.java)
            val pm = H.cls(cl, "com.baidu.talos.core.data.ParamMap")
            val callback = H.cls(cl, "com.baidu.talos.core.bridge.a")
            val bridge = H.cls(cl, "com.baidu.talos.core.bridge.TalosBridge")
            if (pm == null || callback == null) return
            for (name in arrayOf("loadJSFile", "preLoadJSFile")) {
                BaiduHooks.hook(bridge, name, XposedInterface.Hooker { chain ->
                    val map = chain.getArg(0)
                    // ParamMap 为 null 时 Method.invoke(null, ...) 会抛 NullPointerException；
                    // 这一条会被 mapclean.HookGuard 判死，于是"百度页面脚本适配"整个进程失效
                    // （用户侧看不到任何提示，只是推荐流/我的页突然恢复原样）。先原样放行。
                    if (map == null) return@Hooker chain.proceed()
                    val get = paramGet(pm)
                    val put = paramPut(pm)
                    if (get == null || put == null) return@Hooker chain.proceed()
                    val biz = get.invoke(map, "biz_pkg_name") as String?
                    val path = get.invoke(map, "biz_pkg_path") as String?
                    val replacement = adapt(biz, path)
                    if (replacement != null && replacement != path) put.invoke(map, "biz_pkg_path", replacement)
                    chain.proceed()
                }, pm, callback)
            }
        }

        /**
         * ParamMap.getString / putString 的 Method 缓存。
         *
         * <p>原来每次 {@code loadJSFile}/{@code preLoadJSFile} 都各查一次 {@code getMethod}
         * —— 那要遍历整张方法表并对每个参数类型做比较，而页面加载正是启动期热路径。
         *
         * <p>benign race：多个线程同时查就是查两次、结果一样，不加锁也不阻塞。缓存校验
         * {@code getDeclaringClass()==pm}，万一哪天解析到另一个同类名的 ParamMap 也不会串。
         */
        @Volatile
        private var GET_STRING: Method? = null

        @Volatile
        private var PUT_STRING: Method? = null

        private fun paramGet(pm: Class<*>): Method? {
            val m = GET_STRING
            if (m != null && m.declaringClass === pm) return m
            // 缓存不命中（或命中别的类）就重查一次。查不到必须返回 **null** 而不是把旧值
            // 带回去 —— 拿一个属于别的类的 Method 去 invoke 会抛 IllegalArgumentException，
            // 那又会把整条 hook 拖下水。
            try {
                val fresh = pm.getMethod("getString", String::class.java)
                GET_STRING = fresh
                return fresh
            } catch (ignored: Throwable) {
                return null
            }
        }

        private fun paramPut(pm: Class<*>): Method? {
            val m = PUT_STRING
            if (m != null && m.declaringClass === pm) return m
            try {
                val fresh = pm.getMethod("putString", String::class.java, String::class.java)
                PUT_STRING = fresh
                return fresh
            } catch (ignored: Throwable) {
                return null
            }
        }

        @Synchronized
        private fun adapt(module: String?, path: String?): String? {
            if (path == null || module == null) return path
            val isRouteYf = "BMNavTalosYFPage" == module || "bdmap.aide.yfPage" == module ||
                path.contains("/bdmap.aide.yfPage/")
            if ("userCore" != module && "userCenter" != module && "HomeFeed" != module && !isRouteYf) return path
            val effectiveModule = if (isRouteYf) "BMNavTalosYFPage" else module
            try {
                val requested = File(path)
                val source = File(requested.parentFile, "index.android.bundle")
                val canonical = source.canonicalPath
                if (!H.isWithinHostSubdir(canonical, MainHook.PKG_BMAP, "files/talos/dpmbundles")) return path
                if (!source.isFile || source.length() > 6 * 1024 * 1024) return path
                val original = read(source)
                val key = sourceKey(effectiveModule, canonical, original)
                val cached = paths[key]
                if (cached != null && File(cached).isFile) return cached
                val result = BaiduPageScripts.adapt(effectiveModule, original)
                if (result == original) {
                    paths[key] = canonical
                    return canonical
                }
                // V8 caches by path. Include both source and configuration in the content hash.
                val digest = MessageDigest.getInstance("SHA-256").digest(result.toByteArray(charset("UTF-8")))
                val hash = digest.take(12).joinToString("") { "%02x".format(it.toInt() and 255) }
                val out = File(source.parentFile, "index.android.nk-237.$hash.bundle")
                val current = if (out.isFile) read(out) else null
                if (result != current) {
                    val temp = File.createTempFile(".nk-237-", ".tmp", source.parentFile)
                    try {
                        FileOutputStream(temp).use { f -> f.write(result.toByteArray(charset("UTF-8"))) }
                        if (!temp.renameTo(out)) throw java.io.IOException("bundle rename failed")
                    } finally {
                        if (temp.exists()) temp.delete()
                    }
                }
                if (paths.size >= 32) paths.clear()
                paths[key] = out.absolutePath
                H.log("talos adapted module=" + module + " bytes=" + result.toByteArray(charset("UTF-8")).size)
                return out.absolutePath
            } catch (t: Throwable) {
                H.log("talos adapter skipped " + module + ": " + t.javaClass.simpleName)
                return path
            }
        }

        /** Bundle updaters may preserve ZIP timestamps and byte lengths. */
        private fun sourceKey(module: String, canonical: String, original: String): String {
            val hash = MessageDigest.getInstance("SHA-256").digest(original.toByteArray(charset("UTF-8")))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            return module + ":" + canonical + ":" + hash + ":" + BaiduPageScripts.signature()
        }

        private fun read(file: File): String {
            FileInputStream(file).use { input ->
                ByteArrayOutputStream().use { out ->
                    val b = ByteArray(65536)
                    var n: Int
                    while (true) {
                        n = input.read(b)
                        if (n == -1) break
                        out.write(b, 0, n)
                    }
                    return out.toString("UTF-8")
                }
            }
        }
    }
}
