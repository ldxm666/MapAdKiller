package org.navkit.geoassist

import android.content.Context
import android.os.Bundle
import org.navkit.core.HostPrefs
import org.json.JSONObject

/** Persist newly served tool names for the panel, while visibility always uses numeric IDs. */
internal object AmapToolDiscovery {
    const val METHOD = "putAmapTools"
    private const val PREFS = "nk_amap_tool_catalog"
    private const val LIMIT = 192
    private val sent = LinkedHashMap<String, String>()
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "nk-amap-tool-discovery").apply { isDaemon = true }
    }

    fun fromSlots(source: JSONObject) {
        val items = Bundle()
        for (i in 0 until 32) {
            if (!source.has("id$i")) break
            add(items, source.optString("id$i"), source.optString("name$i"))
        }
        report(items)
    }

    fun fromCatalog(source: JSONObject) {
        val categories = source.optJSONArray("category") ?: return
        val items = Bundle()
        for (i in 0 until categories.length()) {
            val tools = categories.optJSONObject(i)?.optJSONArray("tools") ?: continue
            for (j in 0 until tools.length()) {
                val item = tools.optJSONObject(j) ?: continue
                add(items, item.optString("id"), item.optString("name"))
            }
        }
        report(items)
    }

    private fun add(items: Bundle, id: String, raw: String?) {
        if (items.size() >= LIMIT || !AmapToolCatalog.isNumericId(id) || AmapToolCatalog.builtIn(id)) return
        val name = raw?.trim()?.takeIf { it.length in 1..32 && it.none(Char::isISOControl) } ?: return
        items.putString(id, name)
    }

    @Synchronized
    private fun report(items: Bundle) {
        val ctx = HostPrefs.hostContext() ?: return
        val pending = Bundle()
        for (id in items.keySet()) {
            val name = items.getString(id) ?: continue
            if (sent.size >= LIMIT && id !in sent) continue
            if (sent.put(id, name) != name) pending.putString(id, name)
        }
        if (pending.isEmpty) return
        worker.execute {
            val saved = runCatching {
                if (HostPrefs.embedded()) persist(ctx, pending)
                else ctx.contentResolver.call(LearnedProvider.URI, METHOD, null, pending)
                    ?.getBoolean("saved") == true
            }.getOrDefault(false)
            if (!saved) synchronized(this) {
                for (id in pending.keySet()) if (sent[id] == pending.getString(id)) sent.remove(id)
            }
        }
    }

    @Synchronized
    fun persist(ctx: Context, items: Bundle): Boolean {
        val clean = Bundle()
        for (id in items.keySet()) add(clean, id, items.getString(id))
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.all
        val edit = prefs.edit()
        var count = saved.size
        for (id in clean.keySet()) {
            if (id !in saved && count++ >= LIMIT) continue
            edit.putString(id, clean.getString(id))
        }
        return edit.commit()
    }

    fun learned(): Map<String, String> {
        val ctx = org.navkit.core.App.app() ?: HostPrefs.hostContext() ?: return emptyMap()
        return runCatching {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.mapNotNull { (id, name) ->
                if (name is String && AmapToolCatalog.isNumericId(id) && !AmapToolCatalog.builtIn(id)) id to name else null
            }.toMap()
        }.getOrDefault(emptyMap())
    }
}
