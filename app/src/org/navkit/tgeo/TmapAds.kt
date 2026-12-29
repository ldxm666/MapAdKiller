package org.navkit.tgeo

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.view.View
import io.github.libxposed.api.XposedInterface
import org.navkit.core.VisibleCardFilter

/**
 * 腾讯地图 11.9.0 全链路纯广告 / 运营弹窗默认去除（无开关，始终生效）。
 *
 * 覆盖问题（均基于 11.9.0 versionCode 6041 DEX 实证）：
 * 1. #82-1 骑手导航页悬浮任务栏（RiderNavFloatView）与「VIP 领音乐会员」浮窗
 *    （RiderActivityOperationData / RiderCoinOperationView / MapStateRiderNav.mRiderCoinOpController / koc）。
 * 2. #82-2 骑手/驾车/公交路线页推广横幅（OperationBannerView / OperationEggView / RiderCoinSplashOverlay /
 *    BusOperationBanner / BusBanner / OperationActivityManager）与底部「顺路赚钱」入口（FloatingBarView）。
 * 3. #82-3 地点详情页推广模块（附近活动 / 近期活动 / 周边出行 / 打卡领礼 / 精选笔记 /
 *    无人机航拍与放烟花推广栏默认无条件去除；特惠商品 / 酒店价格由 {@link Spec#K_POI_SPECIAL_GOODS} 控制，默认去除）。
 * 4. #82-4 启动全局弹窗（GlobalPopupInteract.handleInteractiveSelect("global_popup", ...)），
 *    防止被半透明遮罩覆盖导致首页无法点击。
 *
 * 放在 org.navkit.tgeo 包内，使 LSPosed 模块版与免 root 内置版共享同一套拦截。
 */
object TmapAds {

    private const val RIDER_TASK_ICON_LIGHT = "06ef82e717a17e4423ad25a78bdce836"
    private const val RIDER_TASK_ICON_DARK = "bb8b2fa803810d2e66bc4639e4a668e9"

    private val TOOLBAR_BLOCK_TEXTS = arrayOf("顺路赚钱", "任务大厅", "赚钱")

    @JvmStatic
    fun shouldStripToolbarItem(text: String?, accessibilityText: String?, icon: String?): Boolean {
        val t = text.orEmpty()
        val a = accessibilityText.orEmpty()
        for (kw in TOOLBAR_BLOCK_TEXTS) {
            if (t.contains(kw) || a.contains(kw)) return true
        }
        val ic = icon.orEmpty()
        return ic.contains(RIDER_TASK_ICON_LIGHT) || ic.contains(RIDER_TASK_ICON_DARK)
    }

    @JvmStatic
    fun shouldBlockGlobalPopup(type: String?): Boolean = "global_popup" == type

    @JvmStatic
    fun install(cl: ClassLoader) {
        installRiderNavAds(cl)
        installRouteAds(cl)
        installPoiDetailAds(cl)
        installGlobalPopupGuard(cl)
        installHomeBannerItem(cl)
        installPoiShakeShare(cl)
        installSearchHotwordGuard(cl)
        val resume = H.method(Activity::class.java, "onResume")
        H.hook(resume, "tmap_promo_card_views") { chain ->
            val result = chain.proceed()
            (chain.getThisObject() as? Activity)?.let(promoCards::bind)
            result
        }
    }

    private const val DEFAULT_SEARCH_HINT = "搜索地点"
    private val CLEAN_SEARCH_HINTS = setOf("搜索地点", "搜地点", "搜索地点、公交、地铁", "查找地点、公交、地铁")

    @JvmStatic
    fun isPromoSearchHint(text: String?, vlData: String?, actionType: String?, reportId: String?): Boolean {
        if (!vlData.isNullOrBlank() || !actionType.isNullOrBlank() || !reportId.isNullOrBlank()) return true
        val t = text?.trim().orEmpty()
        return t.isNotEmpty() && t !in CLEAN_SEARCH_HINTS
    }

    private fun sanitizeSearchHint(hint: Any?): Boolean {
        if (hint == null) return false
        val text = H.call(hint, "getText") as? String
        val vlData = H.call(hint, "getVlData") as? String
        val actionType = H.call(hint, "getActionType") as? String
        val reportId = H.call(hint, "getReportId") as? String
        if (!isPromoSearchHint(text, vlData, actionType, reportId)) return false
        try { hint.javaClass.getMethod("setText", String::class.java).invoke(hint, DEFAULT_SEARCH_HINT) } catch (_: Throwable) {}
        for (setter in arrayOf("setVlData", "setVlSource", "setActionType", "setReportId", "setTouchKey", "setTraceId")) {
            try { hint.javaClass.getMethod(setter, String::class.java).invoke(hint, "") } catch (_: Throwable) {}
        }
        try {
            val typeCls = hint.javaClass.getMethod("getType").returnType
            if (typeCls.isEnum) {
                val constants = typeCls.enumConstants
                val textType = constants?.firstOrNull {
                    val n = it.toString().uppercase(java.util.Locale.US)
                    n.contains("TEXT") || n.contains("NORMAL") || n.contains("DEFAULT")
                }
                if (textType != null) {
                    hint.javaClass.getMethod("setType", typeCls).invoke(hint, textType)
                }
            }
        } catch (_: Throwable) {}
        Diag.hit("tmap_search_hotword_blocked")
        return true
    }

    private fun installSearchHotwordGuard(cl: ClassLoader) {
        val box = H.cls(cl, "com.tencent.map.common.view.SearchInputContainer") ?: return
        val hintData = H.cls(cl, "com.tencent.map.common.view.SearchInputContainer\$HintData") ?: return
        val hook = XposedInterface.Hooker { chain ->
            val hint = chain.getArg(0)
            if (sanitizeSearchHint(hint)) {
                val args = chain.getArgs().toTypedArray()
                if (args.size >= 2 && args[1] is Boolean) args[1] = java.lang.Boolean.FALSE
                return@Hooker chain.proceed(args)
            }
            chain.proceed()
        }
        H.hookSig(box, "setHint", "tmap_search_hint_set", hook, hintData, java.lang.Boolean.TYPE)
        H.hookSig(box, "updateTextHint", "tmap_search_hint_text", hook, hintData, java.lang.Boolean.TYPE)
        H.hookSig(box, "updateVLHint", "tmap_search_hint_vl", XposedInterface.Hooker { chain ->
            val hint = chain.getArg(0)
            if (sanitizeSearchHint(hint)) {
                try {
                    val updateText = H.method(box, "updateTextHint", hintData, java.lang.Boolean.TYPE)
                    updateText?.invoke(chain.getThisObject(), hint, java.lang.Boolean.FALSE)
                } catch (_: Throwable) {}
                return@Hooker null
            }
            chain.proceed()
        }, hintData, java.lang.Boolean.TYPE)
    }

    private val promoCards = VisibleCardFilter(
        VisibleCardFilter.Rule(Spec.K_HOME_BANNER, setOf("新人福利"), setOf("点击领取今日福利")) {
            Cfg.visible(Spec.K_HOME_BANNER)
        },
        VisibleCardFilter.Rule(Spec.K_POI_AI_PROMPT, setOf("地名有什么来历吗？", "地名有什么来历吗?", "Ai+ 叮当在线，随时解答！", "叮当在线，随时解答！")) {
            Cfg.visible(Spec.K_POI_AI_PROMPT)
        },
        VisibleCardFilter.Rule("mine_login_points_subtitle", setOf("前往积分中心领取奖励", "积分、打车券、惊喜升舱、热门皮肤，等你领！"),
            distinctSectionLabels = setOf("立即登录")) { false },
        log = H::log
    )

    private fun ownClass(cl: ClassLoader, name: String, dynamicOnly: Boolean): Class<*>? {
        val c = H.cls(cl, name) ?: return null
        return if (!dynamicOnly || c.classLoader === cl) c else null
    }

    private fun installPoiShakeShare(cl: ClassLoader, dynamicOnly: Boolean = false): Int {
        val container = H.cls(cl, "com.tencent.kuikly.core.base.ViewContainer")
        val block = H.cls(cl, "kotlin.jvm.functions.Function1")
        val condition = H.cls(cl, "com.tencent.kuikly.core.directives.ConditionView")
        val hook = XposedInterface.Hooker { chain ->
            if (Cfg.visible(Spec.K_POI_SHAKE_SHARE)) chain.proceed() else null
        }
        var count = 0
        if (container != null && block != null) {
            val poiBtn = ownClass(cl, "com.tencent.map.kuiklyPoi.components.TapBleShareButtonKt", dynamicOnly)
            val m = H.method(poiBtn, "a", container, block)
            if (m != null && m.returnType == Void.TYPE && H.hook(m, "tmap_poi_shake_share", hook)) count++
        }
        val inline = ownClass(cl, "com.tencent.map.kuiklyPoi.components.MapComponentsView\$renderTapBleButton\$1\$2", dynamicOnly)
        if (inline != null && condition != null) {
            for (name in arrayOf("invoke", "c")) {
                val m = H.method(inline, name, condition)
                if (m != null && m.returnType == Void.TYPE && H.hook(m, "tmap_poi_shake_inline_$name", hook)) count++
            }
        }
        count += installRouteShakeShare(cl, dynamicOnly)
        return count
    }

    private fun installRouteShakeShare(cl: ClassLoader, dynamicOnly: Boolean): Int {
        val routeBtn = ownClass(cl, "com.tencent.map.route.components.common.TapBleShareButtonKt", dynamicOnly) ?: return 0
        val hook = XposedInterface.Hooker { chain ->
            if (Cfg.visible(Spec.K_POI_SHAKE_SHARE)) chain.proceed() else null
        }
        var count = 0
        for (m in routeBtn.declaredMethods) {
            if (m.name == "TapBleShareButtonView" && m.returnType == Void.TYPE && m.parameterTypes.size == 2) {
                if (H.hook(m, "tmap_route_shake_share", hook)) count++
            }
        }
        return count
    }

    @JvmStatic
    fun installPoiDynamic(cl: ClassLoader): Int =
        installPoiDetailAds(cl, dynamicOnly = true) + installPoiShakeShare(cl, dynamicOnly = true)

    @JvmStatic
    fun installRouteDynamic(cl: ClassLoader): Int =
        installRouteAds(cl, dynamicOnly = true) + installRouteShakeShare(cl, dynamicOnly = true)

    /** #82-1：骑手导航悬浮任务条 + 「VIP 领音乐会员」活动浮标。 */
    private fun installRiderNavAds(cl: ClassLoader) {
        val floatView = H.cls(cl, "com.tencent.map.ama.navigation.ui.rider.RiderNavFloatView")
        if (floatView != null) {
            H.hookSig(floatView, "updateData", "tmap_rider_float_data", object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    Diag.hit("rider_float_data")
                    val self = chain.getThisObject()
                    if (self is View) self.visibility = View.GONE
                    return chain.proceed(arrayOf<Any?>(0, 0.0))
                }
            }, Integer.TYPE, java.lang.Double.TYPE)
            H.hookSig(floatView, "applyDrivingVisibility", "tmap_rider_float_vis",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        Diag.hit("rider_float_vis")
                        return chain.proceed(arrayOf<Any?>(java.lang.Boolean.FALSE))
                    }
                }, java.lang.Boolean.TYPE)
        }

        val opData = H.cls(cl, "com.tencent.map.operation.rider.RiderActivityOperationData")
        if (opData != null) {
            H.hookBool0(opData, "isValid", "tmap_rider_op_valid", H.FALSE)
        }

        val coinView = H.cls(cl, "com.tencent.map.operation.rider.RiderCoinOperationView")
        if (coinView != null) {
            H.hookSig(coinView, "a", "tmap_rider_coin_init", object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val res = chain.proceed()
                    Diag.hit("rider_coin_init")
                    (chain.getThisObject() as? View)?.visibility = View.GONE
                    return res
                }
            }, Context::class.java)
            H.hookSig(coinView, "a", "tmap_rider_coin_idle", H.VOID,
                String::class.java, Integer.TYPE, Integer.TYPE)
            H.hookSig(coinView, "b", "tmap_rider_coin_reward", H.VOID,
                String::class.java, Integer.TYPE, Integer.TYPE)
        }

        // 动态定位 RiderCoinOperationController（11.9.0 = navisdk.a.gbw）
        val ctrl = resolveRiderCoinController(cl)
        if (ctrl != null) {
            for (mName in arrayOf("a", "b", "c", "e")) {
                H.hookSig(ctrl, mName, "tmap_rider_coin_ctrl_$mName", H.VOID)
            }
        }

        // RiderCoinOperationManager（11.9.0 = navisdk.a.koc）：按签名核验后吞掉展示入口
        val mgr = resolveRiderCoinManager(cl)
        if (mgr != null) {
            H.hookSig(mgr, "a", "tmap_rider_coin_mgr_a", H.VOID,
                Activity::class.java, Integer.TYPE, Rect::class.java)
            H.hookSig(mgr, "b", "tmap_rider_coin_mgr_b", H.VOID,
                Activity::class.java, Integer.TYPE, Rect::class.java)
        }
    }

    private fun resolveRiderCoinController(cl: ClassLoader): Class<*>? {
        try {
            val nav = H.cls(cl, "com.tencent.map.ama.navigation.ui.rider.MapStateRiderNav")
            val f = nav?.getDeclaredField("mRiderCoinOpController")?.type
            if (f != null && H.method(f, "c") != null) return f
        } catch (_: Throwable) { }
        val fallback = H.cls(cl, "com.tencent.map.navisdk.a.gbw")
        if (fallback != null && H.method(fallback, "c") != null &&
            H.method(fallback, "a", java.lang.Boolean.TYPE) != null
        ) {
            return fallback
        }
        return null
    }

    private fun resolveRiderCoinManager(cl: ClassLoader): Class<*>? {
        val c = H.cls(cl, "com.tencent.map.navisdk.a.koc") ?: return null
        val hasShow = H.method(c, "a", Activity::class.java, Integer.TYPE, Rect::class.java) != null
        val hasViewField = try {
            c.declaredFields.any { it.type.name == "com.tencent.map.operation.rider.RiderCoinOperationView" }
        } catch (_: Throwable) {
            false
        }
        return if (hasShow && hasViewField) c else null
    }

    /** #82-2：骑手/驾车/公交路线页推广横幅、彩蛋、金币浮层与底部「顺路赚钱」。 */
    private fun installRouteAds(cl: ClassLoader, dynamicOnly: Boolean = false): Int {
        var count = 0
        count += swallowAll(cl, "com.tencent.map.route.components.operation.OperationBannerViewKt",
            "operationBannerView", "tmap_route_op_banner", dynamicOnly)
        count += swallowAll(cl, "com.tencent.map.route.components.operation.OperationEggViewKt",
            "operationEggView", "tmap_route_op_egg", dynamicOnly)
        count += swallowAll(cl, "com.tencent.map.route.components.operation.RiderCoinSplashOverlayKt",
            "riderCoinSplashOverlay", "tmap_route_coin_splash", dynamicOnly)
        count += swallowAll(cl, "com.tencent.map.route.components.common.HistoryRoutes.bus.BannerView.BusOperationBannerViewKt",
            "BusOperationBanner", "tmap_route_bus_op_banner", dynamicOnly)
        count += swallowAll(cl, "com.tencent.map.route.components.common.HistoryRoutes.bus.BannerView.BusBannerViewKt",
            "BusBanner", "tmap_route_bus_banner", dynamicOnly)

        val opMgr = ownClass(cl, "com.tencent.map.route.components.operation.OperationManager", dynamicOnly)
        if (opMgr != null && (!dynamicOnly || opMgr.declaredMethods.any { it.name == "peekBannerCache" })) {
            count += H.hookAll(opMgr, "peekBannerCache", "tmap_route_op_cache", H.VOID)
        }

        if (!dynamicOnly) {
            val actMgr = H.cls(cl, "com.tencent.map.operation.model.OperationActivityManager")
            val actCb = H.cls(cl, "com.tencent.map.operation.model.OperationActivityManager\$b")
            if (actMgr != null && actCb != null) {
                if (H.hookSig(actMgr, "a", "tmap_op_activity_mgr", H.VOID,
                        Context::class.java, Integer.TYPE, actCb)) count++
            }
        }

        // 路线底栏：移除「顺路赚钱 / 任务大厅」项并关闭角标
        val bar = ownClass(cl, "com.tencent.map.route.components.common.FloatingBarView", dynamicOnly)
        if (bar != null) {
            if (H.hookSig(bar, "setSecondaryItems", "tmap_route_floating_items",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val raw = chain.getArg(0) as? List<*> ?: return chain.proceed()
                        var removed = 0
                        val kept = ArrayList<Any?>(raw.size)
                        for (item in raw) {
                            val text = H.call(item, "getText") as? String
                            val acc = H.call(item, "getAccessibilityText") as? String
                            val icon = H.call(item, "getIcon") as? String
                            if (shouldStripToolbarItem(text, acc, icon)) {
                                removed++
                            } else {
                                kept.add(item)
                            }
                        }
                        if (removed == 0) return chain.proceed()
                        Diag.count("route_toolbar_ad", raw.size, removed)
                        return chain.proceed(arrayOf<Any?>(kept))
                    }
                }, java.util.List::class.java)) count++
            if (H.hookSig(bar, "setShowRiderTaskHallNewBadge", "tmap_route_task_badge",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? =
                        chain.proceed(arrayOf<Any?>(java.lang.Boolean.FALSE))
                }, java.lang.Boolean.TYPE)) count++
        }
        return count
    }

    @JvmStatic
    fun shouldBlockPoiSpecialGoods(): Boolean = !Cfg.visible(Spec.K_POI_SPECIAL_GOODS)

    /** #82-3：地点详情页推广模块（活动 / 周边出行 / 打卡领礼 / 特惠商品 / 酒店订房 / 精选笔记 / 航拍与放烟花）。 */
    private fun installPoiDetailAds(cl: ClassLoader, dynamicOnly: Boolean = false): Int {
        val p = "com.tencent.map.kuiklyPoi.pages.poidetail.components."
        var count = 0
        count += swallowAll(cl, p + "render.RenderNearbyActivityKt", "a", "tmap_poi_nearby_act", dynamicOnly)
        count += swallowAll(cl, p + "render.RenderRecentActivityKt", "a", "tmap_poi_recent_act", dynamicOnly)
        count += swallowAll(cl, p + "render.RenderPoiAroundMobilityKt", "a", "tmap_poi_around_mob", dynamicOnly)
        count += swallowAll(cl, p + "render.RenderPoiCheckinGiftKt", "a", "tmap_poi_checkin_gift", dynamicOnly)
        val specialHook = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                if (!shouldBlockPoiSpecialGoods()) return chain.proceed()
                Diag.hit("tmap_poi_special_goods")
                return null
            }
        }
        val specialGoods = ownClass(cl, p + "render.RenderPoiSpecialGoodsKt", dynamicOnly)
        if (specialGoods != null) count += H.hookAll(specialGoods, "a", "tmap_poi_special_goods", specialHook)
        val hotelOrder = ownClass(cl, p + "HotelOrderViewKt", dynamicOnly)
        if (hotelOrder != null) count += H.hookAll(hotelOrder, "a", "tmap_poi_hotel_order", specialHook)
        val noteView = ownClass(cl, p + "noteList.PoiDetailNoteViewKt", dynamicOnly)
        if (noteView != null) {
            for (m in noteView.declaredMethods) {
                if ((m.name == "PoiDetailNoteView" || m.name == "a") && m.returnType == Void.TYPE) {
                    if (H.hook(m, "tmap_poi_note_view_${m.name}", object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            Diag.hit("tmap_poi_note_view")
                            return null
                        }
                    })) count++
                }
            }
        }
        val aiCard = ownClass(cl, p + "AIdingdang.AIAssistantCardKt", dynamicOnly)
        if (aiCard != null) {
            val aiHook = XposedInterface.Hooker { chain ->
                if (Cfg.visible(Spec.K_POI_AI_PROMPT)) chain.proceed()
                else {
                    Diag.hit("tmap_poi_ai_assistant_card")
                    null
                }
            }
            for (m in aiCard.declaredMethods) {
                if ((m.name == "a" || m.name == "b") && m.returnType == Void.TYPE && m.parameterTypes.size == 2) {
                    if (H.hook(m, "tmap_poi_ai_card_${m.name}", aiHook)) count++
                }
            }
        }
        count += swallowAll(cl, p + "noteList.PoiDetailNoteGridViewKt", "a", "tmap_poi_note_grid", dynamicOnly)
        count += swallowAll(cl, p + "headerView.views.FireworksViewKt", "a", "tmap_poi_fireworks", dynamicOnly)
        count += swallowAll(cl, p + "headerView.OnMapLongClickHeaderViewKt", "a", "tmap_poi_longclick_promo", dynamicOnly)
        return count
    }

    /** #82-4：屏蔽启动全局推广弹窗（保留 poi_marker 与 app_icon 正常交互）。 */
    private fun installGlobalPopupGuard(cl: ClassLoader) {
        val gpi = H.cls(cl, "com.tencent.map.util.globalPopupInteract.GlobalPopupInteract") ?: return
        H.hookSig(gpi, "handleInteractiveSelect", "tmap_global_popup_guard",
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val type = chain.getArg(0) as? String
                    if (shouldBlockGlobalPopup(type)) {
                        Diag.hit("global_popup_blocked")
                        return null
                    }
                    return chain.proceed()
                }
            }, String::class.java, java.util.List::class.java)
    }

    /** 首页 banner 数据绑定兜底（确保免 root 内置版无 geoassist 时同样生效）。 */
    private fun installHomeBannerItem(cl: ClassLoader) {
        val item = H.cls(cl, "com.tencent.map.ama.newhome.widget.HomeBannerItem") ?: return
        H.hookAll(item, "setItemData", "tmap_home_banner_item", XposedInterface.Hooker { chain ->
            if (Cfg.visible(Spec.K_HOME_BANNER)) chain.proceed() else null
        })
    }

    private fun swallowAll(cl: ClassLoader, className: String, methodName: String, tag: String,
                           dynamicOnly: Boolean = false): Int {
        val cls = ownClass(cl, className, dynamicOnly) ?: return 0
        if (dynamicOnly && cls.declaredMethods.none { it.name == methodName }) return 0
        return H.hookAll(cls, methodName, tag, object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                Diag.hit(tag)
                return null
            }
        })
    }
}
