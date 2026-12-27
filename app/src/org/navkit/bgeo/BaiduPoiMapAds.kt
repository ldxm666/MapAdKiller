package org.navkit.bgeo

import android.os.Bundle
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

import io.github.libxposed.api.XposedInterface

/**
 * 百度地点地图页（半屏/全屏地图）推广位清理（#73 & 2.4.2）：
 *
 * <ol>
 *   <li><b>顶部/底部悬浮促销横幅</b>（如「酒店限时大促·周边好房5折起 / 去订房」「长途出行就选顺风车」）：
 *       来自 {@code PoiDetailTalosPresenter} 与 {@code SimplifyPoiDetailTalosPresenter} 渲染到
 *       {@code R.id.talos_container} 的 {@code talosAboveDetailhead} 数据。
 *       命中推广特征时收起容器（{@code setTalosContainerVisibility(View.GONE)}），并在抽屉状态变化
 *       （{@code onStateChanged}）时保持收起，不留白、不回弹。</li>
 *   <li><b>选中地点大泡泡广告</b>（如「订周边酒店 / 特价房 限时抢! >」）：
 *       来自 {@code PoiDetailOverlayePresenter.pickHeadMsg(headResultMsg, simplifyHeadResultMsg)}。
 *       命中推广/关闭按钮（{@code waterdrop_close}）特征且存在精简水滴时，改走宿主原生的
 *       {@code simplifyHeadResultMsg} 分支，完整保留地点大头针、360° 图标与名称。</li>
 *   <li><b>单点详情附近紫标酒店/饭店推荐</b>（如在景区页附带的「特价房仅剩5间」附近酒店/饭店点）：
 *       仅在单点详情上下文（{@code PoiSearchBmLayerManager.s(Inf, ...)} 或仅含单结果的
 *       {@code j(PoiResult, ...)}）过滤 {@code PoiBmlayer.mapPoiItems_} 中
 *       {@code uid != mainUid} 且含酒店/饭店推荐特征的条目；始终保留选中地点自身、
 *       AOI 蓝框、出入口/停车场/售票处等子点，且绝不影响用户主动搜索酒店/饭店的多结果页或饭店 POI 详情。</li>
 *   <li><b>详情页浮标 / 弹窗广告</b>：{@code PoiDetailOpPresenter.updateData}、
 *       {@code PoiAdvertPresenter.showBannerView} / {@code dispatchMessage("adIconShow")}。</li>
 * </ol>
 */
class BaiduPoiMapAds private constructor() {

    companion object {

        private val TALOS_HOTEL_KEYS = arrayOf(
            "酒店限时", "特价好房", "周边好房", "去订房", "订酒店", "订周边酒店", "附近酒店",
            "特价房", "低价预订", "预订立减", "酒店特惠", "特惠订房", "酒店预订",
            "hotel", "ctservice"
        )

        private val TALOS_NON_HOTEL_KEYS = arrayOf(
            "顺风车", "领券", "优惠券", "出行券", "专属券", "打车券", "大额红包", "红包",
            "大促", "抢购", "借钱", "商户年付", "门票特惠",
            "coupon", "hitch", "promo", "activity_banner", "advert",
            "travelguide", "poilocalrec", "carcoupon", "welfare", "redpacket"
        )

        private val HEAD_BUBBLE_HOTEL_KEYS = arrayOf(
            "订周边酒店", "附近酒店", "特价房", "低价预订", "周边好房", "酒店限时",
            "去订房", "特惠订房", "订酒店", "酒店预订", "酒店特惠", "特价好房",
            "hotel"
        )

        private val HEAD_BUBBLE_STRICT_NON_HOTEL_KEYS = arrayOf(
            "大额红包", "顺风车", "领券", "优惠券", "借钱", "商户年付"
        )

        private val HEAD_BUBBLE_GENERIC_PROMO_KEYS = arrayOf(
            "waterdrop_close", "限时抢"
        )

        private val NEARBY_PIN_HOTEL_KEYS = arrayOf(
            "特价房", "低价预订", "订周边", "周边好房", "酒店限时", "去订房",
            "酒店", "宾馆", "民宿", "旅馆", "旅社", "客栈", "招待所",
            "hotel"
        )

        private val NEARBY_PIN_NON_HOTEL_KEYS = arrayOf(
            "饭店", "限时抢", "大促"
        )

        private val EXEMPT_PRIMARY_NAME_KEYS = arrayOf(
            "酒店", "宾馆", "民宿", "旅馆", "旅社", "客栈", "招待所", "饭店", "hotel", "Hotel"
        )

        private val EXEMPT_PRIMARY_TAG_KEYS = arrayOf(
            "酒店", "宾馆", "民宿", "旅馆", "住宿", "饭店"
        )

        private val NEARBY_PIN_SAFE_KEYS = arrayOf(
            "出入口", "停车场", "售票", "游客中心", "洗手间", "卫生间", "地铁", "公交"
        )

        private val inSinglePoiDetail = ThreadLocal<Boolean>()
        private val detailMainIsHotel = ThreadLocal<Boolean>()
        private val inDetailHeadTalosFlow = ThreadLocal<Int>()
        private val activeTalosPresenter = ThreadLocal<Any?>()
        private val activeTalosDataField = ThreadLocal<Field?>()
        private val activeTalosSetVis = ThreadLocal<Method?>()
        private val activeTalosIsHotelCtx = ThreadLocal<Boolean?>()
        private val droppedPresenters: MutableSet<Any> =
            Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Any, Boolean>()))
        private val talosDropSeen: MutableSet<String> = ConcurrentHashMap.newKeySet()

        @Volatile private var lastDetailUid: String? = null
        @Volatile private var lastDetailIsHotel: Boolean = false
        @Volatile private var lastLContainerOverlayAtMs: Long = 0L
        private val talosLogs = AtomicInteger()
        private val bubbleLogs = AtomicInteger()
        private val pinLogs = AtomicInteger()
        private val advertLogs = AtomicInteger()

        @JvmStatic
        fun install(cl: ClassLoader) {
            installTalosBanner(cl)
            installOpAndAdvert(cl)
            installHeadBubble(cl)
            installNearbyPins(cl)
        }

        private fun hideMisc(): Boolean =
            !Cfg.visible(Spec.K_POI_MISC, Spec.defaultVisible(Spec.K_POI_MISC))

        private fun hideRec(): Boolean =
            !Cfg.visible(Spec.K_POI_REC, Spec.defaultVisible(Spec.K_POI_REC))

        private fun hideHotelInfo(): Boolean =
            !Cfg.visible(Spec.K_POI_HOTEL_INFO, Spec.defaultVisible(Spec.K_POI_HOTEL_INFO))

        private fun currentIsHotelCtx(): Boolean =
            if (inSinglePoiDetail.get() == true) (detailMainIsHotel.get() == true) else lastDetailIsHotel

        private fun containsAny(text: String?, keys: Array<String>): Boolean {
            if (text == null || text.isEmpty()) return false
            for (k in keys) {
                if (text.indexOf(k) >= 0) return true
            }
            return false
        }

        private fun containsAnyIgnoreCase(text: String?, keys: Array<String>): Boolean {
            if (text.isNullOrEmpty()) return false
            val lower = text.lowercase(java.util.Locale.US)
            for (k in keys) {
                if (lower.indexOf(k.lowercase(java.util.Locale.US)) >= 0) return true
            }
            return false
        }

        /**
         * Safely decode JSON strings (including {@code \uXXXX} escapes and nested JSON payloads)
         * using {@link org.json.JSONObject}/{@link org.json.JSONArray}, with a fallback unicode
         * unescaper for partial payloads.
         */
        @JvmStatic
        fun decodeTalosJson(raw: String?): String {
            if (raw.isNullOrEmpty()) return ""
            val out = StringBuilder(raw.length)
            fun collectJson(value: Any?, depth: Int) {
                if (value == null || depth > 8) return
                when (value) {
                    is org.json.JSONObject -> {
                        val it = value.keys()
                        while (it.hasNext()) {
                            val k = it.next()
                            out.append(k).append(' ')
                            collectJson(value.opt(k), depth + 1)
                        }
                    }
                    is org.json.JSONArray -> {
                        for (i in 0 until value.length()) {
                            collectJson(value.opt(i), depth + 1)
                        }
                    }
                    is String -> {
                        out.append(value).append(' ')
                        val t = value.trim()
                        if (depth < 6 && ((t.startsWith("{") && t.endsWith("}"))
                                || (t.startsWith("[") && t.endsWith("]")))) {
                            try {
                                val nested = org.json.JSONTokener(t).nextValue()
                                if (nested is org.json.JSONObject || nested is org.json.JSONArray) {
                                    collectJson(nested, depth + 1)
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                }
            }
            val trimmed = raw.trim()
            if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
                || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
                try {
                    val parsed = org.json.JSONTokener(trimmed).nextValue()
                    if (parsed is org.json.JSONObject || parsed is org.json.JSONArray) {
                        collectJson(parsed, 0)
                        if (out.isNotEmpty()) return out.toString()
                    }
                } catch (_: Throwable) {}
            }
            return unescapeUnicode(raw)
        }

        private fun unescapeUnicode(raw: String): String {
            if (raw.indexOf("\\u") < 0) return raw
            val sb = StringBuilder(raw.length)
            var i = 0
            val n = raw.length
            while (i < n) {
                if (i + 5 < n && raw[i] == '\\' && raw[i + 1] == 'u') {
                    val code = raw.substring(i + 2, i + 6).toIntOrNull(16)
                    if (code != null) {
                        sb.append(code.toChar())
                        i += 6
                        continue
                    }
                }
                sb.append(raw[i])
                i++
            }
            return sb.toString()
        }

        @JvmStatic
        fun matchTalosHotelKey(raw: String?): String? {
            if (raw.isNullOrEmpty()) return null
            val decoded = decodeTalosJson(raw)
            if (decoded.isEmpty()) return null
            val lower = decoded.lowercase(java.util.Locale.US)
            for (k in TALOS_HOTEL_KEYS) {
                if (lower.indexOf(k.lowercase(java.util.Locale.US)) >= 0) return k
            }
            return null
        }

        @JvmStatic
        fun matchTalosNonHotelKey(raw: String?): String? {
            if (raw.isNullOrEmpty()) return null
            val decoded = decodeTalosJson(raw)
            if (decoded.isEmpty()) return null
            val lower = decoded.lowercase(java.util.Locale.US)
            for (k in TALOS_NON_HOTEL_KEYS) {
                if (lower.indexOf(k.lowercase(java.util.Locale.US)) >= 0) return k
            }
            return null
        }

        @JvmStatic
        fun matchTalosPromoKey(raw: String?): String? =
            matchTalosHotelKey(raw) ?: matchTalosNonHotelKey(raw)

        @JvmStatic
        @JvmOverloads
        fun matchTalosDropReason(raw: String?, isHotelCtx: Boolean = currentIsHotelCtx()): String? {
            if (raw.isNullOrEmpty()) return null
            val hotelKey = matchTalosHotelKey(raw)
            if (hotelKey != null) {
                return if (isHotelCtx || !hideHotelInfo()) null else hotelKey
            }
            if (!hideMisc()) return null
            return matchTalosNonHotelKey(raw)
        }

        private fun matchTalosDropReasonList(candidates: List<String>, isHotelCtx: Boolean): String? {
            if (candidates.isEmpty()) return null
            for (raw in candidates) {
                val hotelKey = matchTalosHotelKey(raw)
                if (hotelKey != null) {
                    return if (isHotelCtx || !hideHotelInfo()) null else hotelKey
                }
            }
            if (!hideMisc()) return null
            for (raw in candidates) {
                val nonHotelKey = matchTalosNonHotelKey(raw)
                if (nonHotelKey != null) return nonHotelKey
            }
            return null
        }

        @JvmStatic
        fun isTalosPromo(raw: String?): Boolean = matchTalosPromoKey(raw) != null

        @JvmStatic
        @JvmOverloads
        fun shouldSimplifyHeadBubble(text: String?, isHotelCtx: Boolean = currentIsHotelCtx()): Boolean {
            if (text.isNullOrEmpty()) return false
            if (containsAnyIgnoreCase(text, HEAD_BUBBLE_HOTEL_KEYS)) {
                return !isHotelCtx && hideHotelInfo()
            }
            if (!hideMisc()) return false
            if (containsAnyIgnoreCase(text, HEAD_BUBBLE_STRICT_NON_HOTEL_KEYS)) return true
            if (isHotelCtx) return false
            return containsAnyIgnoreCase(text, HEAD_BUBBLE_GENERIC_PROMO_KEYS)
        }

        private fun logTalosDrop(presenter: String, via: String, reason: String) {
            val dedupKey = "$presenter:$via:$reason"
            if (!talosDropSeen.add(dedupKey)) return
            if (talosLogs.getAndIncrement() < 16) {
                H.log("event=baidu_poi_talos_banner_drop presenter=$presenter via=$via reason=$reason")
            }
        }

        private fun findField(cls: Class<*>?, name: String): Field? {
            var c = cls
            while (c != null && c != Any::class.java) {
                try {
                    return c.getDeclaredField(name).apply { isAccessible = true }
                } catch (_: Throwable) {}
                c = c.superclass
            }
            return null
        }

        private fun findMethod(cls: Class<*>?, name: String, vararg params: Class<*>): Method? {
            var c = cls
            while (c != null && c != Any::class.java) {
                try {
                    return c.getDeclaredMethod(name, *params).apply { isAccessible = true }
                } catch (_: Throwable) {}
                c = c.superclass
            }
            return null
        }

        private fun collapsePresenter(self: Any?, talosDataField: Field?, setVis: Method?) {
            if (self == null) return
            try { talosDataField?.set(self, null) } catch (_: Throwable) {}
            try { setVis?.invoke(self, 8) } catch (_: Throwable) {}
        }

        @JvmStatic
        @JvmOverloads
        fun handleTalosUpdate(
            presenterInstance: Any?,
            presenterName: String,
            tmpl: Any?,
            getTalos: Method?,
            talosDataField: Field?,
            setVis: Method?,
            isHotelCtx: Boolean = currentIsHotelCtx()
        ): Boolean {
            val data = if (tmpl != null && getTalos != null) {
                try { getTalos.invoke(tmpl) as? String } catch (_: Throwable) { null }
            } else null
            val reason = matchTalosDropReason(data, isHotelCtx)
            if (reason != null) {
                if (presenterInstance != null) droppedPresenters.add(presenterInstance)
                collapsePresenter(presenterInstance, talosDataField, setVis)
                logTalosDrop(presenterName, "updateTalosView", reason)
                return true
            }
            if (!data.isNullOrEmpty() && presenterInstance != null) {
                droppedPresenters.remove(presenterInstance)
            }
            return false
        }

        @JvmStatic
        @JvmOverloads
        fun handleTalosRawData(
            presenterInstance: Any?,
            presenterName: String,
            via: String,
            raw: String?,
            talosDataField: Field?,
            setVis: Method?,
            isHotelCtx: Boolean = currentIsHotelCtx()
        ): Boolean {
            val reason = matchTalosDropReason(raw, isHotelCtx)
            if (reason != null) {
                if (presenterInstance != null) droppedPresenters.add(presenterInstance)
                collapsePresenter(presenterInstance, talosDataField, setVis)
                logTalosDrop(presenterName, via, reason)
                return true
            }
            if (!raw.isNullOrEmpty() && presenterInstance != null) {
                droppedPresenters.remove(presenterInstance)
            }
            return false
        }

        @JvmStatic
        fun enforceTalosCollapsedIfDropped(
            presenterInstance: Any?,
            talosDataField: Field?,
            setVis: Method?
        ) {
            if (presenterInstance == null || (!hideMisc() && !hideHotelInfo())) return
            if (droppedPresenters.contains(presenterInstance)) {
                collapsePresenter(presenterInstance, talosDataField, setVis)
            }
        }

        private fun <T> withTalosFlow(
            self: Any?,
            talosDataField: Field?,
            setVis: Method?,
            isHotelCtx: Boolean,
            block: () -> T
        ): T {
            val prevDepth = inDetailHeadTalosFlow.get() ?: 0
            val prevP = activeTalosPresenter.get()
            val prevF = activeTalosDataField.get()
            val prevV = activeTalosSetVis.get()
            val prevH = activeTalosIsHotelCtx.get()
            inDetailHeadTalosFlow.set(prevDepth + 1)
            activeTalosPresenter.set(self)
            activeTalosDataField.set(talosDataField)
            activeTalosSetVis.set(setVis)
            activeTalosIsHotelCtx.set(isHotelCtx)
            return try {
                block()
            } finally {
                if (prevDepth <= 0) inDetailHeadTalosFlow.remove() else inDetailHeadTalosFlow.set(prevDepth)
                activeTalosPresenter.set(prevP)
                activeTalosDataField.set(prevF)
                activeTalosSetVis.set(prevV)
                activeTalosIsHotelCtx.set(prevH)
            }
        }

        // ── 1. 地图底部/顶部悬浮促销横幅（talos_container）────────────────────

        private fun installTalosBanner(cl: ClassLoader) {
            val templateCls = H.cls(cl, "com.baidu.entity.pb.Template")
            val getTalos: Method? = try {
                templateCls?.getMethod("getTalosAboveDetailhead")
            } catch (_: Throwable) { null }
            val poiResultCls = H.cls(cl, "com.baidu.entity.pb.PoiResult")
            val infCls = H.cls(cl, "com.baidu.entity.pb.Inf")
            val contentsCls = H.cls(cl, "com.baidu.entity.pb.PoiResult\$Contents")

            val detailPresenter = H.cls(cl, "com.baidu.baidumaps.poi.newpoi.detail.presenter.PoiDetailTalosPresenter")
            if (detailPresenter != null) {
                installTalosPresenter(
                    detailPresenter, "baidu_poi_talos", templateCls, getTalos,
                    poiResultCls, infCls, contentsCls
                )
            }
            val simplifyPresenter = H.cls(cl, "com.baidu.baidumaps.poi.newpoi.navidetail.presenter.SimplifyPoiDetailTalosPresenter")
            if (simplifyPresenter != null) {
                installTalosPresenter(
                    simplifyPresenter, "baidu_simplify_talos", templateCls, getTalos,
                    poiResultCls, infCls, contentsCls
                )
            }

            installPoiTalosManager(cl, detailPresenter, simplifyPresenter)
        }

        private fun installTalosPresenter(
            presenter: Class<*>,
            tagPrefix: String,
            templateCls: Class<*>?,
            getTalos: Method?,
            poiResultCls: Class<*>?,
            infCls: Class<*>?,
            contentsCls: Class<*>?
        ) {
            val presenterName = presenter.simpleName
            val talosDataField = findField(presenter, "talosData")
            val setVis = findMethod(presenter, "setTalosContainerVisibility", Int::class.javaPrimitiveType!!)

            H.hookAll(presenter, "updateTalosView", "${tagPrefix}_update",
                XposedInterface.Hooker { chain ->
                    val args = chain.args.toTypedArray()
                    var tmplIdx = -1
                    var tmplObj: Any? = null
                    var resolvedHotelCtx: Boolean? = null
                    for (i in args.indices) {
                        val arg = args[i] ?: continue
                        if (tmplObj == null && templateCls != null && templateCls.isInstance(arg)) {
                            tmplIdx = i
                            tmplObj = arg
                        }
                        if (resolvedHotelCtx == null) {
                            resolvedHotelCtx = when {
                                poiResultCls != null && poiResultCls.isInstance(arg) -> isHotelSearchResult(arg)
                                infCls != null && infCls.isInstance(arg) -> isHotelInf(arg)
                                contentsCls != null && contentsCls.isInstance(arg) -> isHotelContent(arg)
                                else -> null
                            }
                        }
                    }
                    if (resolvedHotelCtx != null) {
                        lastDetailIsHotel = resolvedHotelCtx
                    }
                    val isHotelCtx = resolvedHotelCtx ?: currentIsHotelCtx()
                    if (tmplObj != null && handleTalosUpdate(
                            chain.thisObject, presenterName, tmplObj, getTalos, talosDataField, setVis, isHotelCtx
                        )
                    ) {
                        if (args.size == 3 && tmplIdx == 2) {
                            args[2] = null
                            val res = withTalosFlow(chain.thisObject, talosDataField, setVis, isHotelCtx) {
                                chain.proceed(args)
                            }
                            collapsePresenter(chain.thisObject, talosDataField, setVis)
                            return@Hooker res
                        }
                        val exec = chain.executable as? Method
                        if (exec == null || exec.returnType == Void.TYPE) {
                            return@Hooker null
                        }
                        args[tmplIdx] = null
                        val res = withTalosFlow(chain.thisObject, talosDataField, setVis, isHotelCtx) {
                            chain.proceed(args)
                        }
                        collapsePresenter(chain.thisObject, talosDataField, setVis)
                        return@Hooker res
                    }
                    withTalosFlow(chain.thisObject, talosDataField, setVis, isHotelCtx) {
                        chain.proceed()
                    }
                })

            H.hookAll(presenter, "loadTalosView", "${tagPrefix}_load",
                XposedInterface.Hooker { chain ->
                    val args = chain.args.toTypedArray()
                    val raw = if (args.isNotEmpty()) args[0] as? String else null
                    val isHotelCtx = currentIsHotelCtx()
                    if (handleTalosRawData(
                            chain.thisObject, presenterName, "loadTalosView", raw, talosDataField, setVis, isHotelCtx
                        )
                    ) {
                        if (args.isNotEmpty() && args[0] is String) args[0] = ""
                        val res = withTalosFlow(chain.thisObject, talosDataField, setVis, isHotelCtx) {
                            chain.proceed(args)
                        }
                        collapsePresenter(chain.thisObject, talosDataField, setVis)
                        return@Hooker res
                    }
                    withTalosFlow(chain.thisObject, talosDataField, setVis, isHotelCtx) {
                        chain.proceed()
                    }
                })

            H.hookAll(presenter, "updateTalosData", "${tagPrefix}_data",
                XposedInterface.Hooker { chain ->
                    val args = chain.args.toTypedArray()
                    val raw = if (args.isNotEmpty()) args[0] as? String else null
                    val isHotelCtx = currentIsHotelCtx()
                    if (handleTalosRawData(
                            chain.thisObject, presenterName, "updateTalosData", raw, talosDataField, setVis, isHotelCtx
                        )
                    ) {
                        val exec = chain.executable as? Method
                        if (exec == null || exec.returnType == Void.TYPE) {
                            return@Hooker null
                        }
                        if (args.isNotEmpty() && args[0] is String) args[0] = ""
                        val res = withTalosFlow(chain.thisObject, talosDataField, setVis, isHotelCtx) {
                            chain.proceed(args)
                        }
                        collapsePresenter(chain.thisObject, talosDataField, setVis)
                        return@Hooker res
                    }
                    withTalosFlow(chain.thisObject, talosDataField, setVis, isHotelCtx) {
                        chain.proceed()
                    }
                })

            H.hookAll(presenter, "onStateChanged", "${tagPrefix}_state",
                XposedInterface.Hooker { chain ->
                    val res = chain.proceed()
                    enforceTalosCollapsedIfDropped(chain.thisObject, talosDataField, setVis)
                    res
                })
        }

        private fun resolvePoiTalosManager(
            cl: ClassLoader,
            detailPresenter: Class<*>?,
            simplifyPresenter: Class<*>?
        ): Class<*>? {
            val candidates = arrayOf(
                "com.baidu.baidumaps.poi.newpoi.talos.PoiTalosMananger",
                "com.baidu.baidumaps.poi.newpoi.detail.talos.PoiTalosMananger",
                "com.baidu.baidumaps.poi.newpoi.detail.PoiTalosMananger",
                "com.baidu.baidumaps.poi.newpoi.PoiTalosMananger",
                "com.baidu.baidumaps.poi.newpoi.manager.PoiTalosMananger",
                "com.baidu.baidumaps.poi.talos.PoiTalosMananger",
                "com.baidu.baidumaps.talos.PoiTalosMananger"
            )
            for (name in candidates) {
                val c = H.cls(cl, name)
                if (c != null) return c
            }
            for (p in arrayOf(detailPresenter, simplifyPresenter)) {
                if (p == null) continue
                try {
                    for (f in p.declaredFields) {
                        val t = f.type
                        if (t.name.endsWith("PoiTalosMananger") || t.name.endsWith("PoiTalosManager")) {
                            return t
                        }
                    }
                } catch (_: Throwable) {}
            }
            return null
        }

        private fun installPoiTalosManager(
            cl: ClassLoader,
            detailPresenter: Class<*>?,
            simplifyPresenter: Class<*>?
        ) {
            val mgr = resolvePoiTalosManager(cl, detailPresenter, simplifyPresenter) ?: return
            BaiduHooks.hook(mgr, "g", "baidu_poi_talos_mgr_g",
                XposedInterface.Hooker { chain ->
                    val depth = inDetailHeadTalosFlow.get() ?: 0
                    if (depth > 0 && (hideMisc() || hideHotelInfo())) {
                        val s0 = chain.getArg(0) as? String
                        val bundle = chain.getArg(1) as? Bundle
                        val s2 = chain.getArg(2) as? String
                        val candidates = ArrayList<String>(4)
                        if (!s0.isNullOrEmpty()) candidates.add(s0)
                        if (!s2.isNullOrEmpty()) candidates.add(s2)
                        collectBundleStrings(bundle, candidates)
                        val isHotelCtx = activeTalosIsHotelCtx.get() ?: currentIsHotelCtx()
                        val reason = matchTalosDropReasonList(candidates, isHotelCtx)
                        if (reason != null) {
                            val presenter = activeTalosPresenter.get()
                            if (presenter != null) droppedPresenters.add(presenter)
                            collapsePresenter(presenter, activeTalosDataField.get(), activeTalosSetVis.get())
                            logTalosDrop("PoiTalosMananger", "g", reason)
                            return@Hooker defaultReturnValue((chain.executable as? Method)?.returnType)
                        }
                    }
                    chain.proceed()
                }, String::class.java, Bundle::class.java, String::class.java)
        }

        private fun collectBundleStrings(bundle: Bundle?, out: MutableList<String>) {
            if (bundle == null) return
            try {
                for (k in bundle.keySet()) {
                    val v = bundle.get(k) as? String ?: continue
                    if (v.isNotEmpty()) out.add(v)
                }
            } catch (_: Throwable) {}
        }

        private fun defaultReturnValue(rt: Class<*>?): Any? {
            if (rt == null || !rt.isPrimitive || rt == Void.TYPE) return null
            return when (rt) {
                java.lang.Boolean.TYPE -> java.lang.Boolean.FALSE
                java.lang.Integer.TYPE -> Integer.valueOf(0)
                java.lang.Long.TYPE -> java.lang.Long.valueOf(0L)
                java.lang.Float.TYPE -> java.lang.Float.valueOf(0f)
                java.lang.Double.TYPE -> java.lang.Double.valueOf(0.0)
                java.lang.Short.TYPE -> java.lang.Short.valueOf(0.toShort())
                java.lang.Byte.TYPE -> java.lang.Byte.valueOf(0.toByte())
                java.lang.Character.TYPE -> Character.valueOf('\u0000')
                else -> null
            }
        }

        // ── 2. 详情页浮标广告与弹窗广告 ────────────────────────────────────

        private fun installOpAndAdvert(cl: ClassLoader) {
            val op = H.cls(cl, "com.baidu.baidumaps.poi.newpoi.detail.presenter.PoiDetailOpPresenter")
            if (op != null) {
                BaiduHooks.hook(op, "updateData", "baidu_poi_op_ad",
                    XposedInterface.Hooker { chain ->
                        if (hideMisc() && chain.getArg(0) != null) {
                            if (advertLogs.getAndIncrement() < 8) {
                                H.log("event=baidu_poi_op_ad_drop")
                            }
                            return@Hooker chain.proceed(arrayOf<Any?>(null))
                        }
                        chain.proceed()
                    }, Any::class.java)
            }

            val advert = H.cls(cl, "com.baidu.baidumaps.poi.newpoi.detail.presenter.PoiAdvertPresenter")
            if (advert != null) {
                BaiduHooks.hook(advert, "showBannerView", "baidu_poi_advert_banner",
                    XposedInterface.Hooker { chain ->
                        if (hideMisc()) {
                            if (advertLogs.getAndIncrement() < 8) {
                                H.log("event=baidu_poi_advert_banner_drop")
                            }
                            return@Hooker null
                        }
                        chain.proceed()
                    })
                val cb = H.cls(cl, "com.baidu.mapframework.braavos.CallbackContext")
                if (cb != null) {
                    BaiduHooks.hook(advert, "dispatchMessage", "baidu_poi_advert_icon",
                        XposedInterface.Hooker { chain ->
                            if (hideMisc() && "adIconShow" == chain.getArg(0)) {
                                if (advertLogs.getAndIncrement() < 8) {
                                    H.log("event=baidu_poi_advert_icon_drop")
                                }
                                return@Hooker null
                            }
                            chain.proceed()
                        }, String::class.java, org.json.JSONArray::class.java, cb)
                }
            }
        }

        // ── 3. 选中地点大泡泡推广（如「订周边酒店 / 特价房 限时抢!」）──────────

        private fun installHeadBubble(cl: ClassLoader) {
            val overlay = H.cls(cl, "com.baidu.baidumaps.poi.newpoi.detail.presenter.PoiDetailOverlayePresenter")
            val bsm = H.cls(cl, "com.google.protobuf.micro.ByteStringMicro")
            if (overlay == null || bsm == null) return
            val isEmptyM: Method? = try { bsm.getMethod("isEmpty") } catch (_: Throwable) { null }
            val toBytesM: Method? = try { bsm.getMethod("toByteArray") } catch (_: Throwable) { null }
            if (isEmptyM == null || toBytesM == null) return

            BaiduHooks.hook(overlay, "pickHeadMsg", "baidu_poi_head_bubble",
                XposedInterface.Hooker { chain ->
                    if (!hideMisc() && !hideHotelInfo()) return@Hooker chain.proceed()
                    val full = chain.getArg(0)
                    val simple = chain.getArg(1)
                    if (full != null && simple != null) {
                        val simpleEmpty = try { isEmptyM.invoke(simple) as? Boolean ?: true } catch (_: Throwable) { true }
                        if (!simpleEmpty) {
                            val bytes = try { toBytesM.invoke(full) as? ByteArray } catch (_: Throwable) { null }
                            val text = if (bytes != null && bytes.isNotEmpty()) String(bytes, StandardCharsets.UTF_8) else null
                            if (shouldSimplifyHeadBubble(text, currentIsHotelCtx())) {
                                if (bubbleLogs.getAndIncrement() < 8) {
                                    H.log("event=baidu_poi_head_bubble_simplified")
                                }
                                // 传 (simple, null) 走宿主原分支，返回宿主机内 kotlin.Pair(simple, null)
                                return@Hooker chain.proceed(arrayOf<Any?>(simple, null))
                            }
                        }
                    }
                    chain.proceed()
                }, bsm, bsm)
        }

        // ── 4. 单点详情附近酒店/饭店推荐大头针（PoiBmlayer）──────────────────────

        private fun installNearbyPins(cl: ClassLoader) {
            val mgr = H.cls(cl, "com.baidu.baidumaps.poi.utils.PoiSearchBmLayerManager")
            val infCls = H.cls(cl, "com.baidu.entity.pb.Inf")
            val poiResultCls = H.cls(cl, "com.baidu.entity.pb.PoiResult")
            val listenerCls = H.cls(cl, "com.baidu.baidumaps.poi.utils.PoiSearchBmLayerManager\$a")
            val bmLayerCls = H.cls(cl, "com.baidu.entity.pb.PoiBmlayer")
            if (mgr == null || bmLayerCls == null) return

            val overlayCls = H.cls(cl, "com.baidu.baidumaps.poi.newpoi.detail.presenter.PoiDetailOverlayePresenter")
            val mapStatusCls = H.cls(cl, "com.baidu.platform.comapi.map.MapStatus")
            if (overlayCls != null && poiResultCls != null && mapStatusCls != null) {
                BaiduHooks.hook(overlayCls, "updatePoiDynamicOverlayOrPoiSearchBmLayer", "baidu_poi_detail_overlay_ctx",
                    XposedInterface.Hooker { chain ->
                        val pr = chain.getArg(0)
                        val isHotel = isHotelSearchResult(pr)
                        val prev = inSinglePoiDetail.get()
                        val prevHotel = detailMainIsHotel.get()
                        inSinglePoiDetail.set(true)
                        detailMainIsHotel.set(isHotel)
                        lastDetailIsHotel = isHotel
                        extractFirstPoiUid(pr)?.let { lastDetailUid = it }
                        try {
                            chain.proceed()
                        } finally {
                            inSinglePoiDetail.set(prev)
                            detailMainIsHotel.set(prevHotel)
                        }
                    }, poiResultCls, mapStatusCls)
            }

            // 详情页二级容器（LContainer）异步加载的周边酒店紫标大头针走
            // LContainerMapPresenter.showPoiOverlay(LcontainerResp) -> PoiSearchBmLayerManager.o -> 后台线程 p(bmLayer, ..., null, ...)
            val lcontainerPresenter = H.cls(cl, "com.baidu.baidumaps.poi.newpoi.second.LContainerMapPresenter")
            val lcontainerResp = H.cls(cl, "com.baidu.entity.pb.LcontainerResp")
            if (lcontainerPresenter != null && lcontainerResp != null) {
                BaiduHooks.hook(lcontainerPresenter, "showPoiOverlay", "baidu_poi_lcontainer_overlay",
                    XposedInterface.Hooker { chain ->
                        lastLContainerOverlayAtMs = System.currentTimeMillis()
                        chain.proceed()
                    }, lcontainerResp)
            }

            if (infCls != null && listenerCls != null) {
                BaiduHooks.hook(mgr, "s", "baidu_poi_bmlayer_inf",
                    XposedInterface.Hooker { chain ->
                        val inf = chain.getArg(0)
                        val isHotel = isHotelInf(inf)
                        val prev = inSinglePoiDetail.get()
                        val prevHotel = detailMainIsHotel.get()
                        inSinglePoiDetail.set(true)
                        detailMainIsHotel.set(isHotel)
                        lastDetailIsHotel = isHotel
                        extractInfUid(inf)?.let { lastDetailUid = it }
                        try {
                            chain.proceed()
                        } finally {
                            inSinglePoiDetail.set(prev)
                            detailMainIsHotel.set(prevHotel)
                        }
                    }, infCls, Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!, listenerCls)
            }

            if (poiResultCls != null && listenerCls != null) {
                val getCountM: Method? = try { poiResultCls.getMethod("getContentsCount") } catch (_: Throwable) { null }
                BaiduHooks.hook(mgr, "j", "baidu_poi_bmlayer_result",
                    XposedInterface.Hooker { chain ->
                        val pr = chain.getArg(0)
                        val count = if (pr != null && getCountM != null) {
                            try { getCountM.invoke(pr) as? Int ?: 99 } catch (_: Throwable) { 99 }
                        } else 99
                        if (count <= 1 && inSinglePoiDetail.get() != true) {
                            val isHotel = isHotelSearchResult(pr)
                            val prev = inSinglePoiDetail.get()
                            val prevHotel = detailMainIsHotel.get()
                            inSinglePoiDetail.set(true)
                            detailMainIsHotel.set(isHotel)
                            lastDetailIsHotel = isHotel
                            extractFirstPoiUid(pr)?.let { lastDetailUid = it }
                            try {
                                chain.proceed()
                            } finally {
                                inSinglePoiDetail.set(prev)
                                detailMainIsHotel.set(prevHotel)
                            }
                        } else {
                            if (count > 1) {
                                lastLContainerOverlayAtMs = 0L
                                lastDetailIsHotel = isHotelSearchResult(pr)
                            }
                            chain.proceed()
                        }
                    }, poiResultCls, Boolean::class.javaPrimitiveType!!, String::class.java, listenerCls)
            }

            val itemsField: Field? = try {
                bmLayerCls.getDeclaredField("mapPoiItems_").apply { isAccessible = true }
            } catch (_: Throwable) { null }
            val mapPoiItemCls = H.cls(cl, "com.baidu.entity.pb.MapPoiItem")
            val getUidM: Method? = try { mapPoiItemCls?.getMethod("getUid") } catch (_: Throwable) { null }
            val toBytesM: Method? = try { mapPoiItemCls?.getMethod("toByteArray") } catch (_: Throwable) { null }
            val markersField: Field? = try {
                mapPoiItemCls?.getDeclaredField("poiMarkers_")?.apply { isAccessible = true }
            } catch (_: Throwable) { null }
            val markerCls = H.cls(cl, "com.baidu.entity.pb.MapPoiMarkerItem")
            val markerGetUidM: Method? = try { markerCls?.getMethod("getUid") } catch (_: Throwable) { null }
            val markerToBytesM: Method? = try { markerCls?.getMethod("toByteArray") } catch (_: Throwable) { null }
            if (itemsField == null || getUidM == null || toBytesM == null) return

            BaiduHooks.hook(mgr, "p", "baidu_poi_bmlayer_filter",
                XposedInterface.Hooker { chain ->
                    val mainUid = chain.getArg(2) as? String
                    val fromThread = inSinglePoiDetail.get() == true
                    val fromLContainer = mainUid.isNullOrEmpty() &&
                        (System.currentTimeMillis() - lastLContainerOverlayAtMs) in 0L..5000L
                    val isHotelCtx = if (fromThread) (detailMainIsHotel.get() == true) else lastDetailIsHotel
                    if ((fromThread || fromLContainer) && !isHotelCtx && (hideRec() || hideMisc() || hideHotelInfo())) {
                        val bmLayer = chain.getArg(0)
                        val effectiveMainUid = if (!mainUid.isNullOrEmpty()) mainUid else lastDetailUid
                        if (bmLayer != null) {
                            try {
                                val rawList = itemsField.get(bmLayer) as? List<*>
                                if (rawList != null && rawList.isNotEmpty()) {
                                    val kept = ArrayList<Any?>(rawList.size)
                                    var droppedItems = 0
                                    var droppedMarkers = 0
                                    for (item in rawList) {
                                        if (item == null) continue
                                        val uid = try { getUidM.invoke(item) as? String } catch (_: Throwable) { null }
                                        val isMain = !effectiveMainUid.isNullOrEmpty() && uid == effectiveMainUid
                                        if (!isMain && (rawList.size > 1 || fromLContainer) && isPromoNearbyPin(item, toBytesM)) {
                                            droppedItems++
                                            continue
                                        }
                                        // 单个 MapPoiItem 内部（如主 POI 下挂载的 poiMarkers_ 列表）也会附带周边紫标特价酒店大头针
                                        if (markersField != null && markerGetUidM != null && markerToBytesM != null) {
                                            val rawMarkers = markersField.get(item) as? List<*>
                                            if (rawMarkers != null && rawMarkers.isNotEmpty()) {
                                                val keptMarkers = ArrayList<Any?>(rawMarkers.size)
                                                var localDropped = 0
                                                for (marker in rawMarkers) {
                                                    if (marker == null) continue
                                                    val mUid = try { markerGetUidM.invoke(marker) as? String } catch (_: Throwable) { null }
                                                    val mIsMain = !effectiveMainUid.isNullOrEmpty() && mUid == effectiveMainUid
                                                    if (!mIsMain && isPromoNearbyPin(marker, markerToBytesM)) {
                                                        localDropped++
                                                    } else {
                                                        keptMarkers.add(marker)
                                                    }
                                                }
                                                if (localDropped > 0) {
                                                    markersField.set(item, keptMarkers)
                                                    droppedMarkers += localDropped
                                                }
                                            }
                                        }
                                        kept.add(item)
                                    }
                                    if (droppedItems > 0) {
                                        itemsField.set(bmLayer, kept)
                                    }
                                    if (droppedItems > 0 || droppedMarkers > 0) {
                                        if (pinLogs.getAndIncrement() < 8) {
                                            H.log("event=baidu_poi_map_pins_drop items=$droppedItems markers=$droppedMarkers kept=${kept.size} via=${if (fromLContainer) "lcontainer" else "detail"}")
                                        }
                                        if (fromLContainer && kept.isEmpty()) {
                                            return@Hooker null
                                        }
                                    }
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                    chain.proceed()
                }, bmLayerCls, Boolean::class.javaPrimitiveType!!, String::class.java, Boolean::class.javaPrimitiveType!!)
        }

        private fun extractFirstPoiUid(poiResult: Any?): String? {
            if (poiResult == null) return null
            return try {
                val count = poiResult.javaClass.getMethod("getContentsCount").invoke(poiResult) as? Int ?: 0
                if (count <= 0) return null
                val first = poiResult.javaClass.getMethod("getContents", Int::class.javaPrimitiveType!!).invoke(poiResult, 0) ?: return null
                first.javaClass.getMethod("getUid").invoke(first) as? String
            } catch (_: Throwable) { null }
        }

        private fun extractInfUid(inf: Any?): String? {
            if (inf == null) return null
            return try {
                val content = inf.javaClass.getMethod("getContent").invoke(inf) ?: return null
                content.javaClass.getMethod("getUid").invoke(content) as? String
            } catch (_: Throwable) { null }
        }

        private fun isHotelContent(content: Any?): Boolean {
            if (content == null) return false
            val name = try { content.javaClass.getMethod("getName").invoke(content) as? String } catch (_: Throwable) { null }
            val tag = try { content.javaClass.getMethod("getStdTag").invoke(content) as? String } catch (_: Throwable) { null }
            return containsAny(name, EXEMPT_PRIMARY_NAME_KEYS)
                || containsAny(tag, EXEMPT_PRIMARY_TAG_KEYS)
        }

        @JvmStatic
        fun isHotelInf(inf: Any?): Boolean {
            if (inf == null) return false
            return try {
                val content = inf.javaClass.getMethod("getContent").invoke(inf) ?: return false
                isHotelContent(content)
            } catch (_: Throwable) { false }
        }

        @JvmStatic
        fun isHotelSearchResult(poiResult: Any?): Boolean {
            if (poiResult == null) return false
            return try {
                val count = poiResult.javaClass.getMethod("getContentsCount").invoke(poiResult) as? Int ?: 0
                if (count <= 0) return false
                val getC = poiResult.javaClass.getMethod("getContents", Int::class.javaPrimitiveType!!)
                if (count == 1) {
                    return isHotelContent(getC.invoke(poiResult, 0))
                }
                // 多结果搜索列表里若多数结果本身就是酒店或饭店，则用户主动搜酒店/饭店，绝不误伤。
                val checkN = Math.min(count, 4)
                var hotelHits = 0
                for (i in 0 until checkN) {
                    if (isHotelContent(getC.invoke(poiResult, i))) hotelHits++
                }
                hotelHits >= 2
            } catch (_: Throwable) {
                false
            }
        }

        @JvmStatic
        fun shouldDropNearbyPinText(text: String?, isHotelCtx: Boolean): Boolean {
            if (isHotelCtx || text.isNullOrEmpty()) return false
            if (containsAny(text, NEARBY_PIN_SAFE_KEYS)) return false
            if (containsAnyIgnoreCase(text, NEARBY_PIN_HOTEL_KEYS)) {
                return hideHotelInfo()
            }
            if (!hideMisc() && !hideRec()) return false
            return containsAnyIgnoreCase(text, NEARBY_PIN_NON_HOTEL_KEYS)
        }

        private fun isPromoNearbyPin(item: Any, toBytesM: Method): Boolean {
            val bytes = try { toBytesM.invoke(item) as? ByteArray } catch (_: Throwable) { null } ?: return false
            if (bytes.isEmpty()) return false
            val text = String(bytes, StandardCharsets.UTF_8)
            return shouldDropNearbyPinText(text, false)
        }
    }
}

