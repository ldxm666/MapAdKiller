package org.navkit.geoassist

import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

import org.json.JSONObject

import io.github.libxposed.api.XposedInterface

/**
 * Unconditionally strips POI-detail feed ads (`WaterFeedTitle` / `WaterFeed`) and
 * suppresses the `FirstPoint.page.js` top-of-location recommendation bubble
 * (`extra.showFirstBubble = 0`) unless [Config.K_POI_FIRST_BUBBLE] is enabled.
 */
object AmapPlaceAds {
    const val FIRST_POINT_PATH = "path://amap_bundle_poi/src/FirstPoint.page.js"
    private val requests: MutableMap<Any, Boolean> = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())
    private val reported = AtomicBoolean()
    private val bubbleReported = AtomicBoolean()

    @JvmStatic
    fun install(cl: ClassLoader) {
        installFirstBubbleGuard(cl)
        val request = H.cls(cl, "com.autonavi.minimap.ajx3.modules.net.ModuleRequest")
        val callback = H.cls(cl, "com.autonavi.minimap.ajx3.core.JsFunctionCallback")
        val module = H.cls(cl, "com.autonavi.minimap.ajx3.modules.AbstractModule")
        val context = H.cls(cl, "com.autonavi.minimap.ajx3.context.IAjxContext")
        if (request == null || callback == null || module == null || context == null) return
        val getContext: Method = H.method(module, "getContext") ?: return
        val getPath: Method = H.method(context, "getJsPath") ?: return
        val register = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                try {
                    val options = chain.getArg(1)
                    if (options is String && !options.contains(AmapPlaceData.DETAIL_PATH)
                            && !options.contains("poi\\/detail")) {
                        return chain.proceed()
                    }
                    val source = if (options is JSONObject) options else JSONObject(options as String)
                    if (AmapPlaceData.DETAIL_PATH == AmapData.requestPath(source.optString("url"))) {
                        val pageContext = getContext.invoke(chain.getThisObject())
                        val page = if (pageContext == null) null else getPath.invoke(pageContext)
                        if (detailPage(page) && chain.getArg(2) != null) requests.put(chain.getArg(2)!!, java.lang.Boolean.TRUE)
                    }
                } catch (ignored: Exception) {}
                return chain.proceed()
            }
        }
        H.hookSig(request, "fetch", "amap_place_request_fetch", register, String::class.java, String::class.java, callback)
        H.hookSig(request, "sendHttp", "amap_place_request_http", register, String::class.java, JSONObject::class.java, callback)
        H.hookSig(request, "notifyJs", "amap_place_response_xhr", response(true),
                callback, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java, String::class.java, Int::class.javaPrimitiveType, String::class.java, String::class.java)
        H.hookSig(request, "notifyResponse", "amap_place_response_http", response(false),
                callback, Int::class.javaPrimitiveType, JSONObject::class.java, String::class.java, Int::class.javaPrimitiveType, String::class.java)
    }

    /** Force `extra.showFirstBubble = 0` when loading `FirstPoint.page.js`. */
    private fun installFirstBubbleGuard(cl: ClassLoader) {
        val ajx = H.cls(cl, "com.autonavi.minimap.ajx3.views.AmapAjxView") ?: return
        val map = H.cls(cl, "java.util.HashMap") ?: return
        H.hookSig(ajx, "loadInternal", "amap_place_first_bubble", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                try {
                    val path = chain.getArg(0) as? String
                    if (path == null || !path.startsWith(FIRST_POINT_PATH)) return chain.proceed()
                    if (Config.visible(Config.K_POI_FIRST_BUBBLE)) return chain.proceed()
                    val data = chain.getArg(1)
                    val patched = stripFirstBubble(path, data)
                    if (patched !== data) {
                        val args = chain.getArgs().toTypedArray()
                        args[1] = patched
                        if (bubbleReported.compareAndSet(false, true)) {
                            H.log("event=amap_first_bubble_suppressed path=" + FIRST_POINT_PATH)
                        }
                        return chain.proceed(args)
                    }
                } catch (_: Throwable) {
                }
                return chain.proceed()
            }
        }, String::class.java, Any::class.java, String::class.java, String::class.java,
                Integer.TYPE, Integer.TYPE, String::class.java, java.lang.Long.TYPE, map)
    }

    @JvmStatic
    fun stripFirstBubble(path: String?, data: Any?): Any? {
        if (path == null || data !is String) return data
        val base = path.substringBefore('?').substringBefore('#')
        if (base != FIRST_POINT_PATH) return data
        if (!data.contains("showFirstBubble")) return data
        return try {
            val root = JSONObject(data)
            val extra = root.optJSONObject("extra") ?: return data
            if (extra.optInt("showFirstBubble", 0) == 0) return data
            extra.put("showFirstBubble", 0)
            root.toString()
        } catch (_: Throwable) {
            data
        }
    }

    private fun detailPage(value: Any?): Boolean {
        if (value !is String) return false
        var path = value
        val query = path.indexOf('?')
        val fragment = path.indexOf('#')
        var end = if (query < 0) path.length else query
        if (fragment >= 0) end = Math.min(end, fragment)
        path = path.substring(0, end)
        return "path://amap_bundle_poi/src/poi.jsx.js" == path ||
                FIRST_POINT_PATH == path
    }

    private fun response(xhr: Boolean): XposedInterface.Hooker {
        return object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                if (xhr && (chain.getArg(2) as? Int) != 4) return chain.proceed()
                val scoped = requests.remove(chain.getArg(0)) == java.lang.Boolean.TRUE
                if (!scoped || (chain.getArg(1) as? Int) != 200 || chain.getArg(3) !is String)
                    return chain.proceed()
                val raw = chain.getArg(3) as String
                val filtered = AmapPlaceData.response(AmapPlaceData.DETAIL_PATH, raw, false)
                if (filtered == null || raw == filtered) return chain.proceed()
                val args = chain.getArgs().toTypedArray()
                args[3] = filtered
                if (reported.compareAndSet(false, true)) H.log("event=amap_place_feed_drop modules=WaterFeedTitle,WaterFeed")
                return chain.proceed(args)
            }
        }
    }
}
