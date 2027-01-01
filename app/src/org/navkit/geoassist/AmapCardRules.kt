package org.navkit.geoassist

import org.json.JSONObject
import org.json.JSONArray

/** One classifier for HTTP, cached card lists and home_qs streaming envelopes. */
object AmapCardRules {
    private val fields = arrayOf("cardName", "card_name", "bizName", "biz_name", "dataType", "data_type", "dataKey", "data_key", "name")

    // Two independently served QS tiles. The logo is sometimes an image, and the
    // tool grid uses the same brand. Never identify a tile by the brand or CTA alone.
    private fun tileKey(card: JSONObject): String? {
        val body = card.optJSONObject("component") ?: card
        if (body.optString("id") == "544" || body.optString("toolId") == "544") return null
        var brand = false
        var deal = false
        var price = false
        var question = false
        var action = false
        var budget = 160
        fun inspect(node: Any?, depth: Int) {
            if (depth > 5 || budget-- <= 0) return
            when (node) {
                is JSONObject -> {
                    val keys = node.keys()
                    while (budget > 0 && keys.hasNext()) {
                        val key = keys.next()
                        val value = node.opt(key)
                        if (key in priceFields && (value is Number ||
                                (value is String && value.toDoubleOrNull() != null))) price = true
                        if (key in labelFields || (key in containers && (value is JSONObject || value is JSONArray)))
                            inspect(value, depth + 1)
                    }
                }
                is JSONArray -> for (i in 0 until minOf(node.length(), 12)) inspect(node.opt(i), depth + 1)
                is String -> {
                    if (node.length > 100) return
                    val label = node.trim()
                    when {
                        label == "超划算" -> brand = true
                        label == "低价抢先囤" -> deal = true
                        label == "去看看" -> action = true
                        label.contains("帮忙确认一下地点") || label.contains("帮忙确认地点") -> question = true
                        label.startsWith("¥") || label.startsWith("￥") -> price = true
                    }
                }
            }
        }
        inspect(body, 0)
        return when {
            question && action -> Config.K_FEED_PLACE_TASK
            deal && (brand || price) -> Config.K_FEED_DEALS
            else -> null
        }
    }

    private val priceFields = setOf("price", "salePrice", "discountPrice", "currentPrice", "sale_price")
    private val labelFields = setOf("name", "title", "text", "subtitle", "subTitle", "buttonText", "btnText",
        "actionText", "mainTitle", "desc", "description", "label", "slogan", "question", "priceText", "cardTitle")
    private val containers = setOf("data", "cardData", "card_data", "bizData", "content", "header", "action",
        "button", "btn", "items", "goods", "goodsList", "products", "productList", "list", "body", "footer")

    @JvmStatic
    fun key(name: String?): String? {
        val id = name.orEmpty().lowercase(java.util.Locale.ROOT).replace(Regex("[_\\-\\s]"), "")
        return when {
            id == "taxiqsmarket" -> Config.K_TAXI_HOME_PROMOTION
            id.contains("sharetriptaxi") || id == "taxiqs" -> Config.K_TAXI_CARD
            id == "frequentlocations" || id == "frequentlocation" -> Config.K_HOME_CHIPS
            id.contains("weather") -> Config.K_FEED_WEATHER
            id.contains("tipsranking") || id.contains("ranking") || id.contains("bangdan") || id.contains("榜单") -> Config.K_FEED_BOARD
            id == "ridesharerecruit" || id == "qs年终彩蛋卡" || id.contains("festival") || id.contains("promote") || id.contains("activity") || id.contains("coupon") -> Config.K_FEED_FESTIVAL
            id.contains("contentcenter") || id.contains("contentfeed") || id == "feed" || id.startsWith("recommend") -> Config.K_FEED_CONTENT
            else -> null
        }
    }

    @JvmStatic
    fun key(card: JSONObject): String? {
        val component = card.optJSONObject("component")
        // Strong identities (including weather) take precedence over display copy.
        val nodes = arrayOf(card, component, card.optJSONObject("extra_info"), card.optJSONObject("extraInfo"),
                component?.optJSONObject("extra_info"), component?.optJSONObject("extraInfo"))
        // A marketing identity takes precedence over a generic taxi identity in the envelope.
        var match: String? = null
        for (node in nodes) if (node != null) for (field in fields) {
            val found = key(node.optString(field))
            if (found == Config.K_TAXI_HOME_PROMOTION) return found
            if (match == null) match = found
        }
        if (match != null && match != Config.K_FEED_CONTENT && match != Config.K_FEED_FESTIVAL) return match
        return tileKey(card) ?: match
    }

    @JvmStatic
    fun visible(card: JSONObject, settings: AmapData.Settings): Boolean =
            key(card)?.let { settings.enabled(it) } ?: true

    /** Returns the original string if unchanged; preserves mapBizList and status metadata. */
    @JvmStatic
    fun response(raw: String, settings: AmapData.Settings): String {
        val root = JSONObject(raw)
        val data = root.optJSONObject("data") ?: return raw
        val cards = data.optJSONArray("cardList") ?: return raw
        val kept = JSONArray()
        for (i in 0 until cards.length()) {
            val card = cards.optJSONObject(i)
            if (card == null || visible(card, settings)) kept.put(cards.opt(i))
        }
        if (kept.length() == cards.length()) return raw
        data.put("cardList", kept)
        return root.toString()
    }

    @JvmStatic
    fun cached(raw: String, settings: AmapData.Settings): String =
            if (raw.contains("\"cardList\"") && raw.contains("\"mapBizList\"")) response(raw, settings) else raw
}
