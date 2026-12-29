package org.navkit.geoassist

import android.app.Activity
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

import org.json.JSONObject

import io.github.libxposed.api.XposedInterface
import org.navkit.core.VisibleCardFilter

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
    private val visiblePromos = VisibleCardFilter(
        VisibleCardFilter.Rule(Config.K_PLACE_HOUSEKEEPER, setOf("找房管家"), setOf("租房/出租", "买房/卖房"),
            setOf("位置及周边配套")) { Config.visible(Config.K_PLACE_HOUSEKEEPER) },
        VisibleCardFilter.Rule(Config.K_ROUTE_SUBSCRIPTION, setOf("订阅我的专属出行资讯"), setOf("立即订阅")) {
            Config.visible(Config.K_ROUTE_SUBSCRIPTION)
        },
        VisibleCardFilter.Rule(Config.K_ROUTE_RED_PACKET, setOf("新年到，对口令领红包"), setOf("去开红包")) {
            Config.visible(Config.K_ROUTE_RED_PACKET)
        },
        // A1: 驾车路线底部抽屉 — 付费皮肤/语音推广卡（「导航个性化设置」）
        VisibleCardFilter.Rule("amap_route_skin_promo",
            titles = setOf("导航个性化设置"),
            companionLabels = setOf("限时特惠", "抢购"),
            distinctSectionLabels = setOf("未来用时概况", "开始导航", "方案1")
        ) { false },
        // A2: 驾车路线页 — 方案旁「特价打车」导流卡片
        VisibleCardFilter.Rule("amap_route_taxi_card",
            titleContains = setOf("特价打车"),
            companionContains = setOf("打车享"),
            distinctSectionLabels = setOf("方案1", "开始导航", "驾车")
        ) { false },
        // A3: 驾车路线底部抽屉 — 终点周边吃喝榜单与满意度卡片
        VisibleCardFilter.Rule("amap_route_end_rec",
            titles = setOf("终点附近饮品", "终点附近上榜美食", "周边高分景点"),
            companionLabels = setOf("更多"),
            distinctSectionLabels = setOf("未来用时概况", "开始导航", "购票提醒", "官方")
        ) { false },
        VisibleCardFilter.Rule("amap_route_ai_satis",
            titles = setOf("你对本次推荐内容满意么？", "你对本次推荐内容满意么?", "内容由AI生成"),
            distinctSectionLabels = setOf("未来用时概况", "开始导航")
        ) { false },
        // A4: 小区 POI 与搜索列表 — 房源推荐、底部找房横幅与 [AI 咨询] 浮钮
        VisibleCardFilter.Rule("amap_house_listing_header",
            titles = setOf("本小区房源推荐", "周边房源"),
            distinctSectionLabels = setOf("位置及周边配套", "出入口", "交通便利度", "大家都在搜", "楼宇信息")
        ) { false },
        VisibleCardFilter.Rule("amap_house_listing_row_rent",
            titles = setOf("元/月"),
            companionLabels = setOf("打电话"),
            distinctSectionLabels = setOf("位置及周边配套", "楼宇信息", "酒店", "停车场", "出入口")
        ) { false },
        VisibleCardFilter.Rule("amap_house_listing_row_sale",
            titleContains = setOf("万/套", "元/㎡", "元/m²"),
            companionLabels = setOf("打电话"),
            distinctSectionLabels = setOf("位置及周边配套", "楼宇信息", "酒店", "停车场", "出入口")
        ) { false },
        VisibleCardFilter.Rule("amap_house_footer_banner",
            titleContains = setOf("住哪儿，地图帮你找"),
            distinctSectionLabels = setOf("位置及周边配套", "路线", "搜周边")
        ) { false },
        VisibleCardFilter.Rule("amap_poi_ai_consult_btn",
            titles = setOf("AI"),
            companionLabels = setOf("咨询"),
            distinctSectionLabels = setOf("路线", "导航", "搜周边", "分享", "酒店")
        ) { false },
        log = H::log
    )

    @JvmStatic
    fun install(cl: ClassLoader) {
        installFirstBubbleGuard(cl)
        H.hookSig(Activity::class.java, "onResume", "amap_promo_card_views", XposedInterface.Hooker { chain ->
            val result = chain.proceed()
            (chain.getThisObject() as? Activity)?.let(visiblePromos::bind)
            result
        })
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
                val filtered = AmapPlaceData.response(AmapPlaceData.DETAIL_PATH, raw, false,
                    Config.visible(Config.K_PLACE_HOUSEKEEPER))
                if (filtered == null || raw == filtered) return chain.proceed()
                val args = chain.getArgs().toTypedArray()
                args[3] = filtered
                if (reported.compareAndSet(false, true)) H.log("event=amap_place_feed_drop")
                return chain.proceed(args)
            }
        }
    }
}
