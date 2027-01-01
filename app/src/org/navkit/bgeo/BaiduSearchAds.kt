package org.navkit.bgeo

import android.view.View
import android.view.ViewGroup

import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicInteger

import org.json.JSONArray

import io.github.libxposed.api.XposedInterface

/** Search recommendations have two independent producers: the Mystique header
 * and PoiNoteListPresenter's RankingInfo row appended to historyDataList.
 * Remove only the verified ranking model/type and preserve unknown entries,
 * including cache reads when the page returns from search results.
 */
class BaiduSearchAds private constructor() {

    companion object {

        @JvmStatic
        fun install(loader: ClassLoader) {
            BaiduSearchEntries.install(loader)
            installRankingList(loader)
            installSugPromoFilter(loader)
            val version = org.navkit.core.Compatibility.packageInfo(loader, MainHook.PKG_BMAP)
            // 22.0.0 (1650) 起生效。旧写法是 `versionCode == 1650`，等于 22.0.40 /
            // 22.0.50 / 22.1.0 整段被跳过 —— 搜索框那一栏的推广就是这么漏出来的
            // （用户报障「搜索框下一栏隐藏失效，开关无用」）。
            // 反射段自带 try/catch + schema 校验（见 installSearchPromotions 末尾的
            // ReflectiveOperationException 分支），版本不符只会记 unsupported，不会崩。
            if (version == null || version.versionCode >= 1650) installSearchPromotions(loader)
            val presenter = H.cls(loader, "com.baidu.baidumaps.poi.newpoi.home.presenter.PoiRecommendHotWordPresenter")
            val template = H.cls(loader, "com.baidu.entity.pb.HwResult\$ReciTemplate")
            BaiduHooks.hook(presenter, "onCreateView", object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    collapse(chain.thisObject)
                    return null
                }
            })
            if (template != null) BaiduHooks.hook(presenter, "handleRecommend", object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    collapse(chain.thisObject)
                    return null
                }
            }, template, Boolean::class.javaPrimitiveType!!)
        }

        @JvmStatic
        private fun installSearchPromotions(loader: ClassLoader) {
            val home = H.cls(loader, "com.baidu.baidumaps.aihome.search.SearchPresenter")
            val hintLogs = AtomicInteger()
            // Only advertctrl's box_txt JSONArray enters handleDatas(). Empty
            // data follows the host's own default hint/model reset and UI dispatch.
            BaiduHooks.hook(home, "handleDatas", object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (hintLogs.getAndIncrement() < 4) H.log("event=baidu_search_promotion_drop source=box_txt")
                    return chain.proceed(arrayOf<Any?>(JSONArray()))
                }
            }, JSONArray::class.java)

            val header = H.cls(loader, "com.baidu.baidumaps.poi.newpoi.home.presenter.PoiSearchNewNaHeaderPresenter")
            val manager = H.cls(loader, "com.baidu.baidumaps.poi.newpoi.home.presenter.PoiSearchNewNaHeaderPresenter\$ViewManager")
            try {
                if (header == null || manager == null) return
                val addresses = header.getDeclaredMethod("refreshAddressCapsuleView")
                val managerField = header.getDeclaredField("viewManager")
                val guessCard = manager.getDeclaredMethod("l")
                if (addresses.returnType !== java.lang.Void.TYPE || managerField.type !== manager
                        || guessCard.returnType !== View::class.java) return
                addresses.isAccessible = true
                managerField.isAccessible = true
                guessCard.isAccessible = true
                val chipLogs = AtomicInteger()
                // Reuse the native address builder for home/company/favorites and
                // saved addresses. Jingang category buttons are updated separately.
                BaiduHooks.hook(header, "refreshCapsuleView", object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        addresses.invoke(chain.thisObject)
                        if (chipLogs.getAndIncrement() < 4) H.log("event=baidu_search_promotion_drop source=query_chips")
                        return null
                    }
                })
                // Address rendering calls this independent RcmdWordInfo card.
                // Collapse its exact getter; never touch the address/category rows.
                BaiduHooks.hook(header, "refreshGuessCard", object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val view = guessCard.invoke(managerField.get(chain.thisObject))
                        if (view is View) view.visibility = View.GONE
                        return null
                    }
                })
            } catch (ignored: ReflectiveOperationException) {
                H.log("event=baidu_search_promotion_unsupported reason=header_schema")
            }
        }

        @JvmStatic
        private fun installRankingList(loader: ClassLoader) {
            val presenter = H.cls(loader, "com.baidu.baidumaps.poi.newpoi.home.presenter.PoiNoteListPresenter")
            val note = H.cls(loader, "com.baidu.baidumaps.poi.model.PoiNoteModel")
            val sug = H.cls(loader, "com.baidu.baidumaps.poi.model.PoiSugModel")
            var type: Field? = null
            try {
                if (note != null && sug != null && note.superclass === sug) {
                    val candidate = sug.getDeclaredField("type")
                    if (candidate.type === Int::class.javaPrimitiveType) {
                        candidate.isAccessible = true
                        type = candidate
                    }
                }
            } catch (ignored: ReflectiveOperationException) {}
            if (type == null) {
                H.log("event=baidu_hot_ranking_unsupported reason=model_schema")
                return
            }
            val rankingType = type
            val logs = AtomicInteger()
            // In Baidu 22.0.0, handleNoteData() supplies only RankingInfo as a
            // PoiNoteModel(type=18). The merger receives no search/history rows.
            BaiduHooks.hook(presenter, "addRecommendDataToHisList", object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val input = chain.getArg(0)
                    val output = withoutRanking(input, note, rankingType)
                    logRankingDrop(logs, "merge", input, output)
                    return if (input === output) chain.proceed() else chain.proceed(arrayOf<Any?>(output))
                }
            }, ArrayList::class.java)
            // PoiHistoryPresenter.initHistoryDataList() appends this cached feed
            // after constructing the actual history and its clear/more controls.
            BaiduHooks.hook(presenter, "getNoteDataList", object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val input = chain.proceed()
                    val output = withoutRanking(input, note, rankingType)
                    logRankingDrop(logs, "cache", input, output)
                    return output
                }
            })
        }

        private val SUG_HOTEL_KEYS = arrayOf(
            "附近酒店", "特价房", "订酒店", "订周边酒店", "酒店预订", "hotel"
        )

        private val SUG_AI_GUIDE_KEYS = arrayOf(
            "问一问AI", "问一问",
            "aimode", "ai_chat", "ai_ask", "ai_guide", "aiguide", "ask_ai",
            "游玩攻略", "最佳路线", "帮我介绍"
        )

        private val SUG_GENERIC_PROMO_KEYS = arrayOf(
            "立即查看"
        )

        private fun hideHotelInfo(): Boolean =
            !Cfg.visible(Spec.K_POI_HOTEL_INFO, Spec.defaultVisible(Spec.K_POI_HOTEL_INFO))

        private fun containsAnyIgnoreCase(text: String?, keys: Array<String>): Boolean {
            if (text.isNullOrEmpty()) return false
            val lower = text.lowercase(java.util.Locale.US)
            for (k in keys) {
                if (lower.indexOf(k.lowercase(java.util.Locale.US)) >= 0) return true
            }
            return false
        }

        /**
         * 搜索下拉联想列表推广/AI行清理（#73）：
         * 过滤掉「xx附近酒店 立即查看 >」与「问一问AI >」动态卡及酒店预订卡（type=20），
         * 在 {@code PoiSugPresenter.addSugListBackground(List)} 之前原地摘除，
         * 保留全部真实地点联想并让宿主自动重算圆角。
         */
        @JvmStatic
        private fun installSugPromoFilter(loader: ClassLoader) {
            val sugPresenter = H.cls(loader, "com.baidu.baidumaps.poi.newpoi.home.uicomponent.sug.PoiSugPresenter")
            val uiModel = H.cls(loader, "com.baidu.baidumaps.poi.newpoi.home.uicomponent.sug.PoiSugUIModel")
            val baseModel = H.cls(loader, "com.baidu.baidumaps.poi.model.PoiSugModel")
            val poiElement = H.cls(loader, "com.baidu.entity.pb.SusvrResponse\$PoiElement")
            if (sugPresenter == null || uiModel == null || baseModel == null) return

            val typeField: Field? = try {
                baseModel.getDeclaredField("type").apply { isAccessible = true }
            } catch (_: Throwable) { null }
            val itemField: Field? = try {
                baseModel.getDeclaredField("item").apply { isAccessible = true }
            } catch (_: Throwable) { null }
            val titleField: Field? = try {
                baseModel.getDeclaredField("title").apply { isAccessible = true }
            } catch (_: Throwable) { null }
            val isHotelM = try {
                uiModel.getMethod("isHotelInCard")
            } catch (_: Throwable) { null }
            val dynamicDataM = try {
                poiElement?.getMethod("getDynamicCardData")
            } catch (_: Throwable) { null }
            val uidM = try {
                poiElement?.getMethod("getUid")
            } catch (_: Throwable) { null }
            val toBytesM = try {
                poiElement?.getMethod("toByteArray")
            } catch (_: Throwable) { null }
            if (typeField == null) return

            val logs = AtomicInteger()
            BaiduHooks.hook(sugPresenter, "addSugListBackground", "baidu_sug_promo_filter",
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val raw = chain.getArg(0)
                        if (raw is MutableList<*> && raw.isNotEmpty()) {
                            var dropped = 0
                            try {
                                val it = raw.iterator()
                                while (it.hasNext()) {
                                    val row = it.next() ?: continue
                                    if (isSugPromo(row, typeField, itemField, titleField, isHotelM, dynamicDataM, uidM, toBytesM)) {
                                        it.remove()
                                        dropped++
                                    }
                                }
                            } catch (_: Throwable) {}
                            if (dropped > 0 && logs.getAndIncrement() < 8) {
                                H.log("event=baidu_sug_promo_drop dropped=$dropped kept=${raw.size}")
                            }
                        }
                        return chain.proceed()
                    }
                }, java.util.List::class.java)
        }

        private fun unescapeUnicode(raw: String): String {
            if (raw.indexOf("\\u") < 0) return raw
            val sb = StringBuilder(raw.length)
            var i = 0
            val n = raw.length
            while (i < n) {
                if (i + 5 < n && raw[i] == '\\' && raw[i + 1] == 'u') {
                    val hex = raw.substring(i + 2, i + 6)
                    val code = hex.toIntOrNull(16)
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
        fun shouldDropSugText(text: String?): Boolean {
            if (text.isNullOrEmpty()) return false
            val decoded = unescapeUnicode(text)
            if (containsAnyIgnoreCase(decoded, SUG_AI_GUIDE_KEYS)) return true
            if (containsAnyIgnoreCase(decoded, SUG_HOTEL_KEYS)) return hideHotelInfo()
            return containsAnyIgnoreCase(decoded, SUG_GENERIC_PROMO_KEYS)
        }

        @JvmStatic
        fun shouldDropSugItem(
            type: Int,
            hotelInCard: Boolean,
            dynamicData: String?,
            uid: String?,
            title: String?,
            rawText: String?
        ): Boolean {
            if (type == 20 || hotelInCard) return hideHotelInfo()
            val checkUidless = uid.isNullOrEmpty() &&
                type != 5 && type != 6 && type != 7 && type != 15 && type != 19
            val texts = ArrayList<String>(3)
            if (!dynamicData.isNullOrEmpty()) texts.add(unescapeUnicode(dynamicData))
            if (checkUidless) {
                if (!title.isNullOrEmpty()) texts.add(unescapeUnicode(title))
                if (!rawText.isNullOrEmpty()) texts.add(unescapeUnicode(rawText))
            }
            if (texts.isEmpty()) return false
            for (s in texts) {
                if (containsAnyIgnoreCase(s, SUG_AI_GUIDE_KEYS)) return true
            }
            for (s in texts) {
                if (containsAnyIgnoreCase(s, SUG_HOTEL_KEYS)) return hideHotelInfo()
            }
            for (s in texts) {
                if (containsAnyIgnoreCase(s, SUG_GENERIC_PROMO_KEYS)) return true
            }
            return false
        }

        private fun isSugPromo(
            row: Any,
            typeField: Field,
            itemField: Field?,
            titleField: Field?,
            isHotelM: java.lang.reflect.Method?,
            dynamicDataM: java.lang.reflect.Method?,
            uidM: java.lang.reflect.Method?,
            toBytesM: java.lang.reflect.Method?
        ): Boolean {
            val t = try { typeField.getInt(row) } catch (_: Throwable) { -1 }
            if (t == 20) return hideHotelInfo()
            if (isHotelM != null && row.javaClass.name.endsWith("PoiSugUIModel")) {
                val hotel = try { isHotelM.invoke(row) as? Boolean ?: false } catch (_: Throwable) { false }
                if (hotel) return hideHotelInfo()
            }
            val item = if (itemField != null) try { itemField.get(row) } catch (_: Throwable) { null } else null
            if (item != null) {
                val dyn = if (dynamicDataM != null) try { dynamicDataM.invoke(item) as? String } catch (_: Throwable) { null } else null
                val uid = if (uidM != null) try { uidM.invoke(item) as? String } catch (_: Throwable) { null } else null
                val checkUidless = uid.isNullOrEmpty() && t != 5 && t != 6 && t != 7 && t != 15 && t != 19
                val title = if (checkUidless && titleField != null) {
                    try { titleField.get(row) as? String } catch (_: Throwable) { null }
                } else null
                val rawText = if (checkUidless && toBytesM != null) {
                    val bytes = try { toBytesM.invoke(item) as? ByteArray } catch (_: Throwable) { null }
                    if (bytes != null && bytes.isNotEmpty()) String(bytes, java.nio.charset.StandardCharsets.UTF_8) else null
                } else null
                return shouldDropSugItem(t, false, dyn, uid, title, rawText)
            }
            return false
        }

        @Throws(IllegalAccessException::class)
        @JvmStatic
        private fun withoutRanking(input: Any?, note: Class<*>?, type: Field): Any? {
            if (input !is List<*>) return input
            val rows = input
            var kept: ArrayList<Any?>? = null
            for (i in 0 until rows.size) {
                val row = rows[i]
                if (row != null && row.javaClass === note && type.getInt(row) == 18) {
                    if (kept == null) kept = ArrayList(rows.subList(0, i))
                } else if (kept != null) kept.add(row)
            }
            return if (kept == null) input else kept
        }

        @JvmStatic
        private fun logRankingDrop(logs: AtomicInteger, source: String, input: Any?, output: Any?) {
            if (logs.getAndIncrement() < 8) H.log("event=baidu_hot_ranking_drop source=" + source
                    + " dropped=" + (if (input is List<*> && output is List<*>) input.size - output.size else 0))
        }

        @Throws(Exception::class)
        @JvmStatic
        private fun collapse(presenter: Any?) {
            val component = BaiduHooks.field(presenter, "component")
            val list = BaiduHooks.field(component, "listPresenter")
            val binding = BaiduHooks.field(list, "headerBinding")
            val container = BaiduHooks.field(binding, "recHotWordContainer")
            if (container !is View) return
            val view = container
            view.minimumHeight = 0
            view.visibility = View.GONE
            if (view is ViewGroup && view.childCount != 0) view.removeAllViews()
        }
    }
}
