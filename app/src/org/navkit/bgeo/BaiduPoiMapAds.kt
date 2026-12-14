package org.navkit.bgeo

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

import io.github.libxposed.api.XposedInterface

/**
 * 百度地点地图页（半屏/全屏地图）推广位清理（#73）：
 *
 * <ol>
 *   <li><b>顶部/底部悬浮促销横幅</b>（如「酒店限时大促·周边好房5折起 / 去订房」「长途出行就选顺风车」）：
 *       来自 {@code PoiDetailTalosPresenter} 渲染到 {@code R.id.talos_container} 的
 *       {@code talosAboveDetailhead} 数据。命中推广特征时传空串走宿主自身收起分支，
 *       同步通知 {@code onTalosViewChanged(0)} 归零高度，不留白。</li>
 *   <li><b>选中地点大泡泡广告</b>（如「订周边酒店 / 特价房 限时抢! >」）：
 *       来自 {@code PoiDetailOverlayePresenter.pickHeadMsg(headResultMsg, simplifyHeadResultMsg)}。
 *       命中推广/关闭按钮（{@code waterdrop_close}）特征且存在精简水滴时，改走宿主原生的
 *       {@code simplifyHeadResultMsg} 分支，完整保留地点大头针、360° 图标与名称。</li>
 *   <li><b>单点详情附近紫标酒店推荐</b>（如在景区页附带的「特价房仅剩5间」附近酒店点）：
 *       仅在单点详情上下文（{@code PoiSearchBmLayerManager.s(Inf, ...)} 或仅含单结果的
 *       {@code j(PoiResult, ...)}）过滤 {@code PoiBmlayer.mapPoiItems_} 中
 *       {@code uid != mainUid} 且含酒店/特价房推荐特征的条目；始终保留选中地点自身、
 *       AOI 蓝框、出入口/停车场/售票处等子点，且绝不影响用户主动搜索酒店的多结果页。</li>
 *   <li><b>详情页浮标 / 弹窗广告</b>：{@code PoiDetailOpPresenter.updateData}、
 *       {@code PoiAdvertPresenter.showBannerView} / {@code dispatchMessage("adIconShow")}。</li>
 * </ol>
 */
class BaiduPoiMapAds private constructor() {

    companion object {

        private val TALOS_PROMO_KEYS = arrayOf(
            "酒店限时", "特价好房", "周边好房", "去订房", "订酒店", "特价房", "低价预订",
            "顺风车", "领券", "优惠券", "大额红包", "红包", "大促", "借钱", "商户年付",
            "hotel", "coupon", "hitch", "promo", "activity_banner", "advert"
        )

        private val HEAD_BUBBLE_PROMO_KEYS = arrayOf(
            "waterdrop_close", "订周边酒店", "特价房", "限时抢", "低价预订",
            "周边好房", "酒店限时", "去订房", "大额红包", "特惠订房", "hotel"
        )

        private val NEARBY_PIN_PROMO_KEYS = arrayOf(
            "特价房", "低价预订", "限时抢", "订周边", "周边好房", "酒店限时", "去订房",
            "大促", "酒店", "宾馆", "民宿", "旅馆", "旅社", "客栈", "招待所", "hotel", "Hotel"
        )

        private val NEARBY_PIN_SAFE_KEYS = arrayOf(
            "出入口", "停车场", "售票", "游客中心", "洗手间", "卫生间", "地铁", "公交"
        )

        private val inSinglePoiDetail = ThreadLocal<Boolean>()
        private val detailMainIsHotel = ThreadLocal<Boolean>()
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

        private fun containsAny(text: String?, keys: Array<String>): Boolean {
            if (text == null || text.isEmpty()) return false
            for (k in keys) {
                if (text.indexOf(k) >= 0) return true
            }
            return false
        }

        // ── 1. 地图底部/顶部悬浮促销横幅（talos_container）────────────────────

        private fun installTalosBanner(cl: ClassLoader) {
            val presenter = H.cls(cl, "com.baidu.baidumaps.poi.newpoi.detail.presenter.PoiDetailTalosPresenter")
            val drawerState = H.cls(cl, "com.baidu.baidumaps.poi.widget.multistate.DrawerState")
            val templateCls = H.cls(cl, "com.baidu.entity.pb.Template")
            if (presenter == null) return

            if (drawerState != null) {
                BaiduHooks.hook(presenter, "loadTalosView", "baidu_poi_talos_load",
                    XposedInterface.Hooker { chain ->
                        val raw = chain.getArg(0) as? String
                        if (hideMisc() && containsAny(raw, TALOS_PROMO_KEYS)) {
                            if (talosLogs.getAndIncrement() < 8) {
                                H.log("event=baidu_poi_talos_banner_drop via=loadTalosView")
                            }
                            return@Hooker chain.proceed(arrayOf<Any?>("", chain.getArg(1)))
                        }
                        chain.proceed()
                    }, String::class.java, drawerState)
            }

            if (templateCls != null) {
                val getTalos: Method? = try {
                    templateCls.getMethod("getTalosAboveDetailhead")
                } catch (_: Throwable) { null }
                val talosDataField: Field? = try {
                    presenter.getDeclaredField("talosData").apply { isAccessible = true }
                } catch (_: Throwable) { null }
                val setVis: Method? = try {
                    presenter.getDeclaredMethod("setTalosContainerVisibility", Int::class.javaPrimitiveType!!)
                        .apply { isAccessible = true }
                } catch (_: Throwable) { null }

                BaiduHooks.hook(presenter, "updateTalosView", "baidu_poi_talos_update",
                    XposedInterface.Hooker { chain ->
                        val tmpl = chain.getArg(2)
                        val data = if (tmpl != null && getTalos != null) {
                            try { getTalos.invoke(tmpl) as? String } catch (_: Throwable) { null }
                        } else null
                        if (hideMisc() && containsAny(data, TALOS_PROMO_KEYS)) {
                            if (talosLogs.getAndIncrement() < 8) {
                                H.log("event=baidu_poi_talos_banner_drop via=updateTalosView")
                            }
                            val res = chain.proceed(arrayOf<Any?>(chain.getArg(0), chain.getArg(1), null))
                            try { talosDataField?.set(chain.thisObject, null) } catch (_: Throwable) {}
                            try { setVis?.invoke(chain.thisObject, 8) } catch (_: Throwable) {}
                            return@Hooker res
                        }
                        chain.proceed()
                    }, Any::class.java, String::class.java, templateCls)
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
                    if (!hideMisc()) return@Hooker chain.proceed()
                    val full = chain.getArg(0)
                    val simple = chain.getArg(1)
                    if (full != null && simple != null) {
                        val simpleEmpty = try { isEmptyM.invoke(simple) as? Boolean ?: true } catch (_: Throwable) { true }
                        if (!simpleEmpty) {
                            val bytes = try { toBytesM.invoke(full) as? ByteArray } catch (_: Throwable) { null }
                            val text = if (bytes != null && bytes.isNotEmpty()) String(bytes, StandardCharsets.UTF_8) else null
                            if (containsAny(text, HEAD_BUBBLE_PROMO_KEYS)) {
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

        // ── 4. 单点详情附近酒店推荐大头针（PoiBmlayer）──────────────────────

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
                            val prev = inSinglePoiDetail.get()
                            inSinglePoiDetail.set(true)
                            try {
                                chain.proceed()
                            } finally {
                                inSinglePoiDetail.set(prev)
                            }
                        } else {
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
                    if ((fromThread || fromLContainer) && !isHotelCtx && (hideRec() || hideMisc())) {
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

        private fun isHotelInf(inf: Any?): Boolean {
            if (inf == null) return false
            return try {
                val content = inf.javaClass.getMethod("getContent").invoke(inf) ?: return false
                val name = try { content.javaClass.getMethod("getName").invoke(content) as? String } catch (_: Throwable) { null }
                val tag = try { content.javaClass.getMethod("getStdTag").invoke(content) as? String } catch (_: Throwable) { null }
                containsAny(name, arrayOf("酒店", "宾馆", "民宿", "旅馆", "旅社", "客栈"))
                    || containsAny(tag, arrayOf("酒店", "宾馆", "民宿", "旅馆", "住宿"))
            } catch (_: Throwable) { false }
        }

        private fun isHotelSearchResult(poiResult: Any?): Boolean {
            if (poiResult == null) return false
            return try {
                val count = poiResult.javaClass.getMethod("getContentsCount").invoke(poiResult) as? Int ?: 0
                if (count <= 1) return false
                // 多结果搜索列表里若多数结果本身就是酒店，则用户主动搜酒店，绝不误伤。
                val getC = poiResult.javaClass.getMethod("getContents", Int::class.javaPrimitiveType!!)
                val checkN = Math.min(count, 4)
                var hotelHits = 0
                for (i in 0 until checkN) {
                    val c = getC.invoke(poiResult, i) ?: continue
                    val name = try { c.javaClass.getMethod("getName").invoke(c) as? String } catch (_: Throwable) { null }
                    val tag = try { c.javaClass.getMethod("getStdTag").invoke(c) as? String } catch (_: Throwable) { null }
                    if (containsAny(name, arrayOf("酒店", "宾馆", "民宿", "旅馆", "旅社", "客栈"))
                            || containsAny(tag, arrayOf("酒店", "宾馆", "民宿", "旅馆", "住宿"))) {
                        hotelHits++
                    }
                }
                hotelHits >= 2
            } catch (_: Throwable) {
                false
            }
        }

        private fun isPromoNearbyPin(item: Any, toBytesM: Method): Boolean {
            val bytes = try { toBytesM.invoke(item) as? ByteArray } catch (_: Throwable) { null } ?: return false
            if (bytes.isEmpty()) return false
            val text = String(bytes, StandardCharsets.UTF_8)
            if (containsAny(text, NEARBY_PIN_SAFE_KEYS)) return false
            return containsAny(text, NEARBY_PIN_PROMO_KEYS)
        }
    }
}
