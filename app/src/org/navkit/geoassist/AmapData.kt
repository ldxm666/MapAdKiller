package org.navkit.geoassist

import android.content.Context

import org.json.JSONArray
import org.json.JSONObject

import java.util.ArrayList
import java.util.Collections
import java.util.HashSet
import java.util.LinkedHashSet
import java.util.Locale

/** Version 17 protocol adapter: fixed paths and stable identifiers, never display text. */
object AmapData {
    interface Settings {
        fun enabled(key: String): Boolean
        fun selected(key: String): Boolean = enabled(key)
    }
    interface OrderedSettings : Settings { fun toolOrder(): List<String> }
    @JvmField
    val CURRENT: Settings = object : OrderedSettings {
        override fun toolOrder(): List<String> = AmapToolOrder.current()
        override fun enabled(key: String): Boolean {
            // 热键走 volatile 读（零 map 查、零时间比较）；其余键保持原样。
            val hot = Config.hotFlag(key)
            return hot?.on() ?: Config.visible(key)
        }
        override fun selected(key: String): Boolean {
            val hot = Config.hotFlag(key)
            return hot?.on() ?: Config.selected(key)
        }
    }
    @JvmField
    val TOOLS: Array<Array<String>> = arrayOf(
        arrayOf("102", "驾车"), arrayOf("103", "公交地铁"), arrayOf("168", "租车"), arrayOf("106", "打车"),
        arrayOf("317", "订酒店"), arrayOf("327", "火车票"), arrayOf("469", "顺风车"), arrayOf("483", "高德扫街"),
        arrayOf("461", "高德出行节"), arrayOf("362", "代驾"), arrayOf("418", "秒送"), arrayOf("151", "实时公交"),
        arrayOf("380", "旅游度假"), arrayOf("116", "车主服务"), arrayOf("113", "景点游玩"), arrayOf("115", "离线地图"),
        arrayOf("104", "步行"), arrayOf("105", "骑行"), arrayOf("86", "更多工具")
    )

    /**
     * How many tool cells the home toolbar renders.
     *
     * <p>The 17.02 native factory walks successive id keys and starts a row every
     * five cells. [renderToolbox] trims unused trailing keys at that boundary so
     * a short selection creates only the required native rows.
     *
     * <p><b>必须是 10（2 行 × 5 列），不能是 11。</b>宿主 `ToolboxPanelV2` 的宫格容器
     * 固定只排两行；写第 11 个槽位会被挤成第三行，直接压到下面的「回家 / 去单位」行上
     * —— 这就是用户报的「工具宫格有点重叠」。第 11 个及以后的工具仍然可以在「更多工具」里找到。
     */
    const val HOME_SLOTS = 10

    /** 15.21 专用分支开关（由 AmapMine1521.install 置位；17.02 永远 false）。 */
    @JvmField
    @Volatile
    var IS_1521 = false

    /** The app's fixed 「更多工具」 entry; it lives in the slot list like any other tool. */
    const val MORE_TOOLS = "86"

    /**
     * 官方 `local_tool_list_for_xml_v2` 的真实字段集 —— 从设备 toolbox.xml 逐字段核出来的，
     * 一个不多一个不少（15 个）。**没有 weight**：宿主的工具行固定切 5 列，一旦槽位被带上
     * weight，LinearLayout 会按权重重新分配宽度，多个 cell 就挤在一起、视觉上重叠。
     * 所以写槽位时只允许写这 15 个字段。
     */
    private val OFFICIAL_FIELDS = arrayOf(
        "id", "schema", "name", "size", "containerClass", "isLottie", "displayLottie",
        "displayImage", "imageUrlRender", "lottieUrlRender", "imageClass", "itemDataForClick",
        "display", "imageToken", "moreItem"
    )
    private val SLOT_FIELDS = arrayOf(
        "id", "schema", "name", "size", "containerClass", "isLottie", "displayLottie",
        "displayImage", "imageUrlRender", "lottieUrlRender", "imageClass", "itemDataForClick",
        "display", "imageToken", "moreItem", "label", "tips", "redDot", "badge",
        "imageLegacy", "icon", "weight", "cid", "red_dot_key"
    )

    @JvmStatic
    fun toolVisible(id: String?, s: Settings): Boolean {
        val visible = toolVisibleRaw(id, s)
        reportTool(id, visible)
        return visible
    }

    /**
     * 搜索页金刚位（美食 / 酒店 / 景点门票 / 加油充电 / 超划算 / 扫街榜 那一排）的 tool id。
     *
     * <p>真机实测（2026-10-25 23:57）：搜索页那排 **就是 toolbox payload 被 AJX 页渲染**，
     * 走的正是本类的 `toolVisible`；把 `ui_tools_visible` 关掉后那排整块消失
     * （截图 y370~554 高饱和像素 0.000 实证）。所以「整排开关」在这里收口最干净：
     * 由 [Config.searchGrid] 控制，**默认 true = 完全维持原有行为**。
     *
     * <p>按 id 判定，不按文案（文案是服务端下发的，随时会变）。
     * 新出现的运营工具如果漏网，看日志 `event=amap_tool_visible` 补 id 即可。
     */
    private val SEARCH_GRID_IDS: Set<String> = HashSet(listOf(
                    "323",   // 美食
                    "490",   // 加油充电
                    "501",   // 超市
                    "544",   // 超划算
                    "483",   // 高德扫街榜
                    "484")) // 特价酒店

    /**
     * 搜索页时间窗：`AmapSearchGrid` 在搜索页 `load` 时打一个时间戳，
     * 窗口内构建的 toolbox payload 会跳过 [SEARCH_GRID_IDS]。
     *
     * <p>为什么用时间窗而不是 ThreadLocal：payload 构建可能在别的线程/更晚的时机发生，
     * 线程标记会漏；时间窗只覆盖「刚打开搜索页的那几秒」，首页/更多工具页都不在那个窗口内
     * ⇒ 默认行为（未开窗）逐字节不变。
     */
    @Volatile
    private var searchPageUntil = 0L

    /** 由 AmapSearchGrid 在搜索页加载时调用。 */
    @JvmStatic
    fun markSearchPage(millis: Long) {
        searchPageUntil = android.os.SystemClock.uptimeMillis() + millis
    }

    private fun inSearchPageWindow(): Boolean {
        return android.os.SystemClock.uptimeMillis() < searchPageUntil
    }

    /** 搜索页金刚位：开关关掉 + 处于搜索页时间窗 ⇒ 从 payload 里跳过。 */
    // ★ 已证伪（勿再启用）：曾假设「搜索页那排 = 首页 toolbox payload」，据此按 id 剔除。
    //   5 轮实机否证：即使去掉时间窗，sat 仍恒为 0.341；且同一构建上关掉 ui_tools_visible
    //   也丝毫不影响那排 ⇒ 它并不走这份 payload。留着恒 false，保持原有行为逐字节不变，
    //   同时避免误伤「更多工具」页（那 6 个 id 确实在它的候选列表里）。
    private fun skipSearchGrid(id: String?): Boolean {
        return false   // 原实现：id != null && SEARCH_GRID_IDS.contains(id) && !Config.searchGrid()
    }

    private fun toolVisibleRaw(id: String?, s: Settings): Boolean {
        if (!s.enabled(Config.K_TOOLS_VISIBLE)) return false
        val allowlist = s.enabled(Config.K_TOOLS_ALLOWLIST)
        val key = AmapToolCatalog.key(id) ?: return false
        return if (allowlist || key.startsWith("tool_id_")) s.selected(key) else s.enabled(key)
    }

    /** Retain native home slots according to the same preferences shown in the panel. */
    @JvmStatic
    fun toolKeep(id: String?, s: Settings): Boolean {
        if (id == null || id.isEmpty()) return false
        if (!s.enabled(Config.K_TOOLS_VISIBLE)) {
            reportKeep(id, null, false, "switch_off")
            return false
        }
        val key = AmapToolCatalog.key(id)
        if (key == null) {
            reportKeep(id, null, true, "unknown")
            return true
        }
        val kept = s.enabled(key)
        reportKeep(id, key, kept, if (kept) "enabled" else "switch_off")
        return kept
    }

    /**
     * 「模块补位」判定 —— 只用于 `fill`：只有用户在模块面板里**显式打开**的工具
     * 才会被补进空位，避免 `tool_id_*` 那 ~95 条目录工具全部塞进首页。
     */
    @JvmStatic
    fun toolFill(id: String?, s: Settings): Boolean {
        if (id == null || id.isEmpty()) return false
        if (!s.enabled(Config.K_TOOLS_VISIBLE)) return false
        val key = AmapToolCatalog.key(id) ?: return false
        val filled: Boolean
        if (key.startsWith("tool_id_")) filled = s.selected(key)
        else filled = s.enabled(key)
        reportFill(id, key, filled, s.selected(key))
        return filled
    }

    /** toolFill 诊断：每个 id 只报一次，封顶 60 条。 */
    private val FILL_REPORTED: MutableSet<String> =
            Collections.synchronizedSet(HashSet<String>())

    private fun reportFill(id: String, key: String?, filled: Boolean, selected: Boolean) {
        try {
            if (FILL_REPORTED.size >= TOOL_REPORT_MAX) return
            if (!FILL_REPORTED.add(id)) return
            H.logv("event=amap_tool_fill id=" + id + " key=" + key + " filled=" + filled
                    + " selected=" + selected)
        } catch (ignored: Throwable) {
        }
    }

    /** toolKeep 诊断：每个 id 只报一次，封顶 60 条。 */
    private val KEEP_REPORTED: MutableSet<String> =
            Collections.synchronizedSet(HashSet<String>())

    private fun reportKeep(id: String, key: String?, kept: Boolean, why: String) {
        try {
            if (KEEP_REPORTED.size >= TOOL_REPORT_MAX) return
            if (!KEEP_REPORTED.add(id)) return
            H.logv("event=amap_tool_keep id=" + id + " key=" + key + " kept=" + kept + " why=" + why)
        } catch (ignored: Throwable) {
        }
    }

    // ── 节流诊断（每个 id 只打一次，总数封顶）────────────────────────────────────
    // 用途：定位「工具栏隐藏未生效」时，先在真机确认某个 id 到底有没有走这里。
    // 判读：
    //   · 日志里**没有** id=317/116  ⇒ 这条 UI 不经过 toolVisible（走的是别的构建器）；
    //   · 有且 visible=false         ⇒ 过滤算对了，是构建器在过滤后把格子又加回来了；
    //   · 有且 visible=true          ⇒ 配置/默认值判定与预期不符。
    // 封顶 60 条 + 每个 id 一次，首页反复重建也不会刷屏。
    private val TOOL_REPORTED: MutableSet<String> =
            Collections.synchronizedSet(HashSet<String>())
    private const val TOOL_REPORT_MAX = 60

    private fun reportTool(id: String?, visible: Boolean) {
        try {
            if (id == null || id.isEmpty()) return
            if (TOOL_REPORTED.size >= TOOL_REPORT_MAX) return
            if (!TOOL_REPORTED.add(id)) return
            H.log("event=amap_tool_visible id=" + id
                    + " label=" + toolLabel(id)
                    + " key=" + AmapToolCatalog.key(id)
                    + " visible=" + visible)
        } catch (ignored: Throwable) {
        }
    }

    /** id → 中文标题；查不到就回 "?"（不猜、不抛）。 */
    private fun toolLabel(id: String): String {
        try {
            for (entry in AmapToolCatalog.ENTRIES) {
                if (id == entry[0]) return entry[1]
            }
            for (entry in TOOLS) {
                if (id == entry[0]) return entry[1]
            }
        } catch (ignored: Throwable) {
        }
        return "?"
    }

    /**
     * 把一段「工具面板 payload 字符串」过滤后返回（字符串进出，供 hook `k84.f()` 使用）。
     *
     * <h3>为什么需要这个入口</h3>
     * 17.02 实测（classes.dex / classes5.dex）：`k84.f()Ljava/lang/String;` 被 **5 处**调用：
     * <pre>
     *   quickservice/toolbox/a.a(...)        ← QS 面板工厂**内部兜底**（入参没有 id0 时）
     *   ToolboxPanelV2.init(...)             ← 兜底
     *   ToolboxPanelV3.init(...)             ← 兜底
     *   BootBizDataPreloaderImpl.getToolboxData()  ← 它自己也是用 k84.f() 建缓存字段 g
     *   BootBizDataPreloaderImpl.prepare(...)
     * </pre>
     * 也就是说：只要走到任何一条兜底，payload 就**直接来自 `k84.f()`**，
     * 完全不经过 `getToolboxData` / `AjxModuleLocalStorage` 上的 hook ⇒
     * 这正是「过滤逻辑没错、工具却照样显示」的根因。所以必须在**最上游**也拦一道。
     *
     * <p>参数 `fill` 恒为 false：`k84.f()` 是 App 自己的默认清单，
     * 往里"发明槽位"会污染它的默认数据。
     */
    @JvmStatic
    fun toolboxRaw(raw: String?, s: Settings): String? {
        if (raw == null || raw.isEmpty() || raw.length > 4 * 1024 * 1024) return raw
        // 重入闸：本线程已经在这条路径上 ⇒ 说明是自我递归（hook 里又调到被 hook 的方法）。
        // 这时**原样放行**，绝不往下走 —— 见 defaultPayload() 上方那段现场栈。
        if (IN_RAW.get() != null) return raw
        IN_RAW.set(true)
        try {
            val source = JSONObject(raw)
            val out = toolbox(source, s, false)
            return if (out === source) raw else out.toString()
        } catch (t: Throwable) {
            return raw   // 解析不了就原样放行，绝不因为诊断/过滤把面板搞崩
        } finally {
            IN_RAW.remove()
        }
    }

    @JvmStatic
    fun toolSelected(id: String?, s: Settings): Boolean {
        val key = AmapToolCatalog.key(id) ?: return false
        return s.selected(key)
    }

    @JvmStatic
    @Throws(Exception::class)
    fun storage(key: String?, raw: String?, s: Settings): String? {
        if (raw == null || raw.isEmpty()) return raw
        if ("local_tool_list_for_xml_v2" == key) return toolbox(JSONObject(raw), s).toString()
        if ("tool_list_data" == key) return catalog(raw, s)
        if ("recommendTools" != key && "aosRecommendTools" != key
                && "choiceTools" != key) return raw
        val out = JSONObject(raw)
        val listKey = if ("choiceTools" == key) "choiceTools" else "recommendTools"
        val source = out.optJSONArray(listKey) ?: return raw
        val kept = JSONArray()
        for (i in 0 until source.length()) {
            val tool = source.optJSONObject(i)
            if (tool == null || toolVisible(tool.optString("id"), s)) kept.put(source.opt(i))
        }
        if (kept.length() == source.length()) return raw
        out.put(listKey, kept)
        return out.toString()
    }

    /** The live QS canvas reads local storage directly, bypassing the native factory.
     * Reconcile only its render copy; More Tools must still see the original selection.
     */
    @JvmStatic
    fun homeToolPage(path: String?): Boolean = path?.substringBefore('?')?.substringBefore('#') ==
            "path://amap_bundle_quickservice/src/pages/QuickServiceRedesign.page.js"

    @JvmStatic
    fun virtualHomeToolWrite(path: String?, namespace: String?, key: String?): Boolean =
            namespace == "toolbox" && key == "local_tool_list_for_xml_v2" && homeToolPage(path)

    @JvmStatic
    fun homeToolStorage(path: String?, key: String?, raw: String?, s: Settings, ctx: Context?): String? {
        if (raw.isNullOrEmpty() || !homeToolPage(path))
            return storage(key, raw, s)
        if (key == "local_tool_list_for_xml_v2") {
            val out = toolbox(JSONObject(raw), s, ctx)
            // AJX reads king_switch itself; the native factory's empty sentinel does not apply.
            return out.toString()
        }
        if (key != "recommendTools" && key != "choiceTools") return storage(key, raw, s)
        val out = JSONObject(raw)
        val list = out.optJSONArray(key) ?: return raw
        // Runtime verification: recommendTools is this page's visible grid; choiceTools
        // supplies the More Tools folder preview. Filling both duplicates grid tools into
        // that preview, producing miniature icons and a recommendation badge. Keep the
        // complete selected grid below; suppress only the disposable homepage preview.
        if (key == "choiceTools") return out.put(key, JSONArray()).toString()
        val items = readToolCatalog(ctx)
        for (i in 0 until list.length()) list.optJSONObject(i)?.let { items[it.optString("id")] = it }
        val source = try {
            ctx?.getSharedPreferences("toolbox", Context.MODE_PRIVATE)
                    ?.getString("local_tool_list_for_xml_v2", null)?.let { JSONObject(it) }
        } catch (_: Exception) { null } ?: JSONObject().also { slots ->
            for (i in 0 until list.length()) list.optJSONObject(i)?.let { writeSlotItem(slots, it, i) }
            AmapToolCatalog.ENTRIES.firstOrNull { it[0] == MORE_TOOLS }?.let { writeSlot(slots, it, list.length()) }
        }
        val rendered = toolbox(source, s, ctx)
        val selected = JSONArray()
        // This AJX page always allocates its own final More cell before native binding,
        // even when we hide it. Feeding ten regular cells creates an unsupported eleventh
        // cell and duplicate bindings. Keep its reserved slot out of the render payload.
        val capacity = HOME_SLOTS - 1
        for (i in 0 until HOME_SLOTS) {
            if (selected.length() >= capacity) break
            val id = rendered.optString("id$i")
            // AJX appends More itself. AmapHomeTools hides that exact cell when disabled.
            if (id.isEmpty() || id == MORE_TOOLS) continue
            val item = items[id] ?: AmapToolCatalog.ENTRIES.firstOrNull { it[0] == id }?.let { AmapToolCatalog.item(it) }
            if (item != null) selected.put(JSONObject(item.toString()))
        }
        out.put(key, selected)
        return out.toString()
    }

    /**
     * 过滤云端「更多工具」目录 `tool_list_data`（120 KB 分类 JSON）。
     *
     * <p>这是 313 的**第二个口子**：页面从 `AjxModuleLocalStorage#getItemSync("toolbox",
     * "tool_list_data")` 整包读走，再渲染 6 个分类；`storage()` 以前对这个 key 走 default
     * 分支原样返回，于是 313 永远在候选列表里，随时能被再选回首页。
     *
     * <p>只剔优惠加油，且用户打开 `tool_id_313` 时仍然保留；其它分类、
     * 其它字段一个字节都不动（无改动直接返回原串）。
     */
    @JvmStatic
    fun catalog(raw: String?, s: Settings): String? {
        if (raw == null || raw.isEmpty() || raw.length > 4 * 1024 * 1024) return raw
        val showFuel = s.enabled(AmapToolCatalog.FUEL_PROMOTION_KEY)
        if (!showFuel) {
            val cached = filteredCatalog
            if (cached?.input == raw) return cached.output
        }
        try {
            val src = JSONObject(raw)
            val cats = src.optJSONArray("category") ?: return raw
            if (s === CURRENT) AmapToolDiscovery.fromCatalog(src)
            var removed = 0
            for (i in 0 until cats.length()) {
                val cat = cats.optJSONObject(i)
                val tools = cat?.optJSONArray("tools")
                if (tools == null || tools.length() == 0) continue
                val kept = JSONArray()
                for (j in 0 until tools.length()) {
                    val tool = tools.optJSONObject(j)
                    val id = tool?.optString("id")
                    if (id == AmapToolCatalog.FUEL_PROMOTION_ID && !showFuel) {
                        removed++
                        continue
                    }
                    kept.put(tools.opt(j))
                }
                if (kept.length() != tools.length()) cat.put("tools", kept)
            }
            if (removed == 0) return raw
            val out = src.toString()
            filteredCatalog = FilteredCatalog(raw, out)
            H.log("event=amap_catalog_filter removed=" + removed)
            return out
        } catch (t: Throwable) {
            return raw   // 解析失败原样放行，绝不把「更多工具」页搞崩
        }
    }

    private data class FilteredCatalog(val input: String, val output: String)
    @Volatile private var filteredCatalog: FilteredCatalog? = null

    /** Filter-only form: keep the app's own slots, drop the ones switched off. */
    @JvmStatic
    @Throws(Exception::class)
    fun toolbox(source: JSONObject, s: Settings): JSONObject {
        return toolbox(source, s, false)
    }

    /**
     * Rewrite the home toolbar's slot payload.
     *
     * <h3>Why this is more than a filter</h3>
     * The app does not build the toolbar from a list of enabled tools: it renders whatever
     * slots its own `local_tool_list_for_xml_v2` happens to contain, and it rewrites
     * that list itself from the 「更多工具」 page. Filtering alone therefore only ever
     * <i>removes</i> cells -- switching 步行 or 骑行 on did nothing, because those ids were
     * never in the list. On this build the list held exactly two entries
     * (`103 公交地铁` and `86 更多工具`), so 「打开了步行骑行但 UI 没有」 was
     * structural, not a rendering glitch.
     *
     * <p>The payload is now reconciled instead: the app's own order is preserved for the
     * tools it placed, and enabled catalogue tools that are missing fill the remaining cells.
     *
     * @param fill only the boot payload is filled. `local_tool_list_for_xml_v2` is the
     *             app's own store and is read back by the 「更多工具」 page, so invented slots
     *             are never written into it.
     */
    @JvmStatic
    @Throws(Exception::class)
    fun toolbox(source: JSONObject, s: Settings, fill: Boolean): JSONObject {
        return toolbox(source, s, fill, HOME_SLOTS)
    }

    /**
     * Same as [toolbox] with an explicit slot cap.
     *
     * <p>`maxSlots <= 0` means "keep the host's own slot count" -- required by 15.21,
     * whose default payload carries 15 tools and whose panel pages through them; truncating
     * to [HOME_SLOTS] would silently drop tools the user enabled.
     */
    @JvmStatic
    @Throws(Exception::class)
    fun toolbox(source: JSONObject, s: Settings, fill: Boolean, maxSlots: Int): JSONObject {
        if (s === CURRENT) AmapToolDiscovery.fromSlots(source)
        val order = (s as? OrderedSettings)?.toolOrder().orEmpty()
        if (order.isNotEmpty()) return orderedToolbox(source, s, fill, maxSlots, order, null)
        val kept = ArrayList<Int>()
        val scanLimit = if (maxSlots <= 0) 32 else Math.max(10, maxSlots)
        var count = 0
        while (count < scanLimit && source.has("id" + count)) {
            val id = source.optString("id" + count)
            if (id.length > 0 && toolKeep(id, s) && !skipSearchGrid(id)) kept.add(count)
            count++
        }

        val extra = ArrayList<Array<String>>()
        if (fill) {
            val present = HashSet<String>()
            for (index in kept) present.add(source.optString("id" + index))
            for (entry in AmapToolCatalog.ENTRIES) {
                if (maxSlots > 0 && kept.size + extra.size >= maxSlots) break
                if (present.contains(entry[0]) || !toolFill(entry[0], s) || skipSearchGrid(entry[0])) continue
                extra.add(entry)
                present.add(entry[0])
            }
        }
        if (count == kept.size && extra.isEmpty() && !Config.toolColorIcon()) return source

        val out = JSONObject(source.toString())
        val cells = if (fill) (if (maxSlots <= 0) Math.max(count, kept.size + extra.size)
                else Math.max(count, maxSlots)) else Math.max(count, kept.size + extra.size)
        // 宿主自己的「空槽」是行距占位，**不能删键**。
        // toolbox.a.a 的循环条件是 has("id"+i)：键一消失就提前结束，后面本该由空槽
        // 撑出来的行距全部丢失，两行工具就被压在一起（用户看到的“重叠”）。
        // 正确做法：拿宿主本来的空槽当模板，原样回填到剩余槽位。
        val pad = emptySlotTemplate(source, count)
        for (i in 0 until cells) {
            for (field in SLOT_FIELDS) out.remove(field + i)
            if (i < kept.size) copySlot(source, out, kept[i], i)
            else if (i - kept.size < extra.size) writeSlot(out, extra[i - kept.size], i)
            else if (pad != null) {
                for (field in SLOT_FIELDS) if (pad.has(field)) out.put(field + i, pad.opt(field))
            } else blankSlot(out, i)
        }
        if (kept.isEmpty() && extra.isEmpty()) out.put("king_switch", "0")
        moveMoreToolsLast(out)
        applyColorIcons(out, null)
        return out
    }

    /** Native 17.02 factory creates a row for every five id keys, even empty ones.
     * Trim only its disposable render payload; stored slots and their actions stay intact.
     * An empty payload still needs a valid id0/size0, otherwise the factory falls back to
     * its default tools. Its resulting empty row is collapsed by the native-home hook.
     */
    @JvmStatic
    fun renderToolbox(source: JSONObject): JSONObject {
        val out = JSONObject(source.toString())
        var last = -1
        for (i in 0 until HOME_SLOTS) if (out.optString("id$i").isNotEmpty()) last = i
        val end = Math.max(1, last + 1)
        for (i in end until 32) for (field in SLOT_FIELDS) out.remove(field + i)
        out.put("king_switch", "1")
        if (last < 0) {
            blankSlot(out, 0)
            out.put("id0", "").put("size0", "90px")
        }
        return out
    }

    /** The tool ids of the first [HOME_SLOTS] cells, for one-line logcat evidence. */
    @JvmStatic
    fun slotIds(payload: JSONObject?): String {
        val out = StringBuilder()
        for (i in 0 until HOME_SLOTS) {
            val id = if (payload == null) "" else payload.optString("id" + i)
            if (out.length > 0) out.append(',')
            out.append(if (id.isEmpty()) "-" else id)
        }
        return out.toString()
    }

    /**
     * 取宿主自己下发的一个「空槽」当行距占位模板。
     *
     * <p>实测（AMap 17.02.0.1541）：宿主 `local_tool_list_for_xml_v2` 线上 payload
     * 是 `id0..id10` 共 11 个键，后 3 个是 `id=""` 的空槽。这些空槽撑出每行
     * 的上下留白；一旦把键删掉，`toolbox.a.a` 的 `has("id"+i)` 立刻为假、
     * 循环提前结束，行距消失 → 两行图标贴在一起。
     */
    @Throws(Exception::class)
    private fun emptySlotTemplate(source: JSONObject, count: Int): JSONObject? {
        for (i in 0 until count) {
            if (source.optString("id" + i).length > 0) continue
            val pad = JSONObject()
            for (field in SLOT_FIELDS) if (source.has(field + i)) pad.put(field, source.opt(field + i))
            return if (pad.length() == 0) null else pad
        }
        return null
    }

    /** Move one of the app's own slots, action and icon included. */
    @Throws(Exception::class)
    private fun copySlot(from: JSONObject, to: JSONObject, source: Int, target: Int) {
        for (field in SLOT_FIELDS) {
            val key = field + source
            if (from.has(key)) to.put(field + target, from.opt(key))
        }
        if (to.optString("id" + target).isEmpty()) {
            blankSlot(to, target)
            return
        }
        to.put("display" + target, "flex")
        if (!to.has("size" + target)) to.put("size" + target, "90px")
    }

    /**
     * Build a slot for a tool the app did not place on the toolbar.
     *
     * <p>Every field comes from [AmapToolCatalog], which is extracted from this build's
     * own tool directory -- no id, name, route or icon is invented. The click payload matches
     * exactly what the app's own click handler parses
     * (`com.autonavi...toolbox.v3.f.a`: `Uri.decode` then `optString("schema")`;
     * the optional `ut` block is only used for analytics and its absence is handled).
     */
    /**
     * Fill missing cells from the host's own tool catalogue (toolbox.xml:tool_list_data).
     *
     * <p>The static [AmapToolCatalog] was extracted from 17.00; a tool that exists there
     * but not in the installed build's catalogue gets silently dropped by the renderer. Using
     * the host's own item objects means every id, schema and icon is one the app already knows.
     */
    @JvmStatic
    @Throws(Exception::class)
    fun toolbox(source: JSONObject, s: Settings, ctx: Context?): JSONObject {
        val base = toolbox(source, s, false)
        if (ctx == null) return toolbox(source, s, true)
        val host = readToolCatalog(ctx)
        // Before the first catalogue fetch, use the verified built-in native routes.
        if (host.isEmpty()) return toolbox(source, s, true)
        return toolboxWithCatalog(source, s, base, host)
    }

    private fun readToolCatalog(ctx: Context?): MutableMap<String, JSONObject> {
        val host = java.util.HashMap<String, JSONObject>()
        try {
            val raw = ctx?.getSharedPreferences("toolbox", Context.MODE_PRIVATE)
                    ?.getString("tool_list_data", null)
            if (raw != null) {
                val cats = JSONObject(raw).optJSONArray("category")
                if (cats != null) for (i in 0 until cats.length()) {
                    val cat = cats.optJSONObject(i)
                    val list = cat?.optJSONArray("tools")
                    if (list == null) continue
                    for (j in 0 until list.length()) {
                        val item = list.optJSONObject(j)
                        if (item != null) host.put(item.optString("id"), item)
                    }
                }
            }
        } catch (ignored: Throwable) {}
        return host
    }

    private fun toolboxWithCatalog(source: JSONObject, s: Settings, base: JSONObject,
            host: MutableMap<String, JSONObject>): JSONObject {
        val order = (s as? OrderedSettings)?.toolOrder().orEmpty()
        if (order.isNotEmpty()) return orderedToolbox(source, s, true, HOME_SLOTS, order, host)
        val kept = java.util.ArrayList<String>()
        for (i in 0 until 16) {
            if (!source.has("id" + i)) break
            val id = source.optString("id" + i)
            if (id.length > 0 && toolKeep(id, s)) kept.add(id)
        }
        val extra = java.util.ArrayList<JSONObject>()
        val present = HashSet<String>(kept)
        for (entry in AmapToolCatalog.ENTRIES) {
            if (kept.size + extra.size >= HOME_SLOTS) break
            if (present.contains(entry[0]) || !toolFill(entry[0], s)) continue
            val item = host[entry[0]] ?: continue
            mergeDefaultIcon(item, entry[0])
            extra.add(item); present.add(entry[0])
        }
        val out = JSONObject(base.toString())
        val cells = Math.max(HOME_SLOTS, kept.size + extra.size)
        for (i in 0 until cells) for (field in SLOT_FIELDS) out.remove(field + i)
        var slot = 0
        for (i in 0 until 16) {
            if (slot >= kept.size) break
            val id = source.optString("id" + i)
            if (id.length > 0 && toolKeep(id, s)) copySlot(source, out, i, slot++)
        }
        for (item in extra) if (slot < HOME_SLOTS) writeSlotItem(out, item, slot++)
        while (slot < HOME_SLOTS) blankSlot(out, slot++)
        if (kept.isEmpty() && extra.isEmpty()) out.put("king_switch", "0")
        moveMoreToolsLast(out)
        applyColorIcons(out, host)
        return out
    }

    /** Reconcile before truncation, moving the entire native slot/action together. */
    private fun orderedToolbox(source: JSONObject, s: Settings, fill: Boolean, maxSlots: Int,
            order: List<String>, host: Map<String, JSONObject>?): JSONObject {
        val slots = LinkedHashMap<String, JSONObject>()
        var count = 0
        while (count < 64 && source.has("id$count")) {
            val id = source.optString("id$count")
            if (id.isNotEmpty() && toolKeep(id, s) && !skipSearchGrid(id) && !slots.containsKey(id)) {
                val slot = JSONObject()
                for (field in SLOT_FIELDS) if (source.has(field + count)) slot.put(field, source.opt(field + count))
                slots[id] = slot
            }
            count++
        }
        if (fill) for (entry in AmapToolCatalog.ENTRIES) {
            val id = entry[0]
            if (slots.containsKey(id) || !toolFill(id, s) || skipSearchGrid(id)) continue
            val item = host?.get(id)
            if (host != null && item == null) continue
            val temp = JSONObject()
            if (item == null) writeSlot(temp, entry, 0) else {
                mergeDefaultIcon(item, id)
                writeSlotItem(temp, item, 0)
            }
            val slot = JSONObject()
            for (field in SLOT_FIELDS) if (temp.has(field + "0")) slot.put(field, temp.opt(field + "0"))
            slots[id] = slot
        }
        val sorted = AmapToolOrder.reconcile(order, slots.keys.toList())
        val cap = if (maxSlots > 0) maxSlots else Math.max(count, sorted.size)
        val more = sorted.contains(MORE_TOOLS)
        val ids = sorted.filter { it != MORE_TOOLS }.take(Math.max(0, cap - if (more) 1 else 0)).toMutableList()
        if (more && cap > 0) ids.add(MORE_TOOLS)
        val out = JSONObject(source.toString())
        val cells = Math.max(count, Math.max(ids.size, if (fill && maxSlots > 0) maxSlots else 0))
        val pad = emptySlotTemplate(source, count)
        for (i in 0 until cells) {
            for (field in SLOT_FIELDS) out.remove(field + i)
            val slot = if (i < ids.size) slots[ids[i]] else pad
            if (slot == null) blankSlot(out, i)
            else for (field in SLOT_FIELDS) if (slot.has(field)) out.put(field + i, slot.opt(field))
        }
        if (ids.isEmpty()) out.put("king_switch", "0")
        applyColorIcons(out, host)
        return out
    }

    /** 高德原生宫格把「更多工具」当作收尾格：它必须在最后一个有效槽位，否则后面不再渲染。 */
    private fun moveMoreToolsLast(out: JSONObject) {
        try {
            var more = -1
            var last = -1
            for (i in 0 until HOME_SLOTS) {
                val id = out.optString("id" + i)
                if (id.isEmpty()) continue
                last = i
                if (MORE_TOOLS == id) more = i
            }
            if (more < 0 || last < 0 || more == last) return
            for (f in SLOT_FIELDS) {
                val km = f + more
                val kl = f + last
                val hm = out.has(km)
                val hl = out.has(kl)
                val vm = if (hm) out.opt(km) else null
                val vl = if (hl) out.opt(kl) else null
                if (hl) out.put(km, vl) else out.remove(km)
                if (hm) out.put(kl, vm) else out.remove(kl)
            }
        } catch (ignored: Throwable) {
        }
    }

    /**
     * 「工具图标统一彩绘（实验）」：把首页工具栏每个槽位的图标换成高德「更多工具」目录里的
     * 彩绘圆底 PNG（`tool_list_data[*].iconV2`）。
     *
     * <p>原生首页的 `imageUrlRender` 对第二行工具给的是线条 token 图，而
     * `tool_list_data.iconV2` 是同一工具的彩色圆底图（实测饱和度 0.76~0.87）。
     * 这里只改数据：把 URL 换成目录里的彩绘 PNG，并去掉 `imageToken`/`imageClass`，
     * 让原生 `DtImageView` 走 URL 分支。**不自绘、不发明资源**。
     */
    private fun applyColorIcons(out: JSONObject, host: Map<String, JSONObject>?) {
        try {
            if (!Config.toolColorIcon()) return
            for (i in 0 until HOME_SLOTS) {
                val id = out.optString("id" + i)
                if (id.isEmpty()) continue
                val icon = colorIconUrl(id, host)
                if (icon.isEmpty()) continue
                out.put("imageUrlRender" + i, icon)
                out.remove("imageToken" + i)
                out.remove("imageClass" + i)
                out.put("displayImage" + i, "flex")
                out.put("display" + i, "flex")
            }
        } catch (ignored: Throwable) {
        }
    }

    /** 彩绘图标 URL：宿主目录 iconV2 → 静态目录 iconV2 → k84.f() 默认槽位 imageUrlRender。 */
    private fun colorIconUrl(id: String, host: Map<String, JSONObject>?): String {
        try {
            val item = host?.get(id)
            if (item != null) {
                val icon = item.optString("iconV2", item.optString("imageV2", ""))
                if (isHttp(icon)) return icon
            }
            for (entry in AmapToolCatalog.ENTRIES) {
                if (id == entry[0] && entry.size > 4 && isHttp(entry[4])) return entry[4]
            }
            val def = defaultSlot(id)
            if (def != null) {
                val url = def.optString("imageUrlRender")
                if (isHttp(url)) return url
            }
        } catch (ignored: Throwable) {
        }
        return ""
    }

    private fun isHttp(value: String?): Boolean {
        return value != null && (value.startsWith("http://") || value.startsWith("https://"))
    }

    /**
     * 用 `k84.f()` 默认清单里的原生 slot 字段补全目录条目缺的图标字段。
     *
     * <p>宿主的 `tool_list_data` 目录条目只有 icon URL（没有 `imageClass`），
     * 而「步行 / 骑行」这类 token 图标必须有 `imageClass` 才有彩色圆形底 —— 否则
     * 原生渲染出来就是一条细线。默认清单 `k84.f()` 里同一工具带完整原生字段。
     */
    private fun mergeDefaultIcon(item: JSONObject, id: String) {
        try {
            val def = defaultSlot(id) ?: return
            for (f in arrayOf("imageClass", "imageToken", "imageUrlRender", "imageLegacy",
                    "icon", "size", "containerClass", "displayImage", "displayLottie",
                    "isLottie", "moreItem")) {
                if (!item.has(f) && def.has(f)) item.put(f, def.opt(f))
            }
        } catch (ignored: Throwable) {
        }
    }

    // ── 原厂默认工具清单缓存 + 重入闸（2026-11 冷启动修复）────────────────────────────
    //
    // 现场证据（MIUI AppScout HANG self-trace，pid 主线程）：
    //     AmapNativeHome$19.intercept (hook k84.f)          ← 我们
    //       → AmapData.toolboxRaw → toolbox → applyColorIcons
    //         → colorIconUrl → defaultSlot → k84.f() 反射调用 ← 又打回自己的 hook
    //           → AmapNativeHome$19.intercept ...            ← 无限自我递归
    // 每一层都要 new JSONObject(5.5 KB) + copySlot 拼字符串，主线程被吃掉 1.3 s + 4.3 s，
    // SplashActivity.onCreate 实测 6538 ms，系统直接判 APP_SCOUT_HANG。
    //
    // 修法：k84.f() 的返回值是**进程内恒定**的常量清单，取一次就够。
    //   1. rememberDefaultRaw() 由 hook 在**过滤之前**回填原厂串（保证拿到的是未被裁剪的）；
    //   2. defaultSlot() 只读缓存，缓存没有才反射取一次；
    //   3. 取数期间置线程本地闸门，闸门已置位时**绝不**再反射调用 —— 这一条是兜底，
    //      即使将来有人把 hook 改成别的顺序，也不会再出现递归。
    // 不改的后果：用户打开「工具图标统一彩绘」后，每次首页创建都会递归到 StackOverflow
    // 才停，冷启动白白多出 5 秒白屏。

    /**
     * 默认工具清单上游的混淆名候选，顺序 = 优先级。**唯一事实来源** ——
     * `AmapNativeHome` 挂 hook、本类 [defaultPayload] 反射取模板，两处都读这张表。
     *
     * <p>R8 的类编号跨构建整体重排：国内 17.02.0.1541 是 `k84.f()`，
     * Play 17.02.2.2014 是 `s27.d()`。两版都实测过形状 —— static、无参、返回 String、
     * 内容是带 `id0` 的工具 JSON，且被 `quickservice.toolbox.a.a` 与
     * `ToolboxPanelV2/V3.init` 调用。
     *
     * <p><b>必须连方法一起验。</b>`Lk84;` 在 Play 版依然存在，但已经是另一个无关类
     * （只有 `a`/`b`）；只按类名解析会拿到一个永远不 HIT 的 hook 点。
     */
    @JvmField
    val TOOL_DEFAULT_RAW: Array<Array<String>> = arrayOf(
        arrayOf("com.autonavi.bundle.amaphome.lite.quickservice.toolbox.ToolboxData", "b"),
        arrayOf("k84", "f"),
        arrayOf("s27", "d")
    )

    /**
     * 单键 prefs 读取 helper（`c(String key,String def)String`）的混淆名候选。
     * 同样按序命中：17.03 `LocalStorageHelper`，17.02 国内 `wm3`，Play 是 `lv3`。
     */
    @JvmField
    val PREFS_HELPER: Array<Array<String>> = arrayOf(
        arrayOf("com.autonavi.minimap.ajx3.util.LocalStorageHelper", "c"),
        arrayOf("wm3", "c"),
        arrayOf("lv3", "c")
    )

    /** k84.f() 的原厂返回值（未过滤）。volatile：主线程写、其它线程读。 */
    @Volatile
    private var sDefaultRaw: String? = null

    /** 解析后的默认清单。同样只建一次。 */
    @Volatile
    private var sDefaultPayload: JSONObject? = null

    /** 取数闸门：非 null = 当前线程已经在 defaultSlot 的反射取数路径上。 */
    private val IN_DEFAULT = ThreadLocal<Boolean>()

    /** 取数闸门：非 null = 当前线程已经在 toolboxRaw 里。用于挡住任何形式的自我重入。 */
    private val IN_RAW = ThreadLocal<Boolean>()

    /**
     * 由 `k84.f()` 的 hook 在**过滤之前**调用，把原厂串存下来。
     *
     * <p>必须"先存再过滤"：hook 的返回值是过滤后的串，拿它当"默认清单模板"会缺槽位。
     */
    @JvmStatic
    fun rememberDefaultRaw(raw: String?) {
        if (raw == null || raw.isEmpty() || sDefaultRaw != null) return
        sDefaultRaw = raw
    }

    /** 从宿主默认工具清单 `k84.f()` 里取某个 id 的原始 slot 对象（只读，走缓存）。 */
    private fun defaultSlot(id: String): JSONObject? {
        try {
            val d = defaultPayload() ?: return null
            for (i in 0 until 16) {
                if (id != d.optString("id" + i)) continue
                val slot = JSONObject()
                for (f in SLOT_FIELDS) if (d.has(f + i)) slot.put(f, d.opt(f + i))
                return slot
            }
        } catch (ignored: Throwable) {
        }
        return null
    }

    /**
     * 默认清单 JSON：缓存优先；没有缓存时反射调用一次 `k84.f()`。
     *
     * <p>闸门已置位（= 本线程正处在 `k84.f()` 的 hook 里）时直接返回 null，
     * 让调用方降级为"没有默认模板"，而不是再递归一层。
     */
    private fun defaultPayload(): JSONObject? {
        val cached = sDefaultPayload
        if (cached != null) return cached
        var raw = sDefaultRaw
        if (raw == null) {
            if (IN_DEFAULT.get() != null) return null
            IN_DEFAULT.set(true)
            try {
                var cl = Thread.currentThread().contextClassLoader
                if (cl == null) cl = AmapData::class.java.classLoader
                // 候选表：国内 k84.f()，Play s27.d()。取第一个「类能加载 且 方法真存在」的。
                // 逐个内层 catch：Play 上 Lk84 存在但没有 f()，那只是候选落空，不是失败。
                for (c in TOOL_DEFAULT_RAW) {
                    try {
                        val value = cl!!.loadClass(c[0]).getMethod(c[1]).invoke(null)
                        if (value is String) {
                            raw = value
                            break
                        }
                    } catch (ignored: Throwable) {
                    }
                }
            } catch (ignored: Throwable) {
            } finally {
                IN_DEFAULT.remove()
            }
            // hook 里回填的原厂串优先于上面这次 invoke 的返回值（后者已被过滤）。
            val pristine = sDefaultRaw
            if (pristine != null) raw = pristine
            if (raw == null) return null
            sDefaultRaw = raw
        }
        try {
            val parsed = JSONObject(raw)
            sDefaultPayload = parsed
            return parsed
        } catch (ignored: Throwable) {
            return null
        }
    }

    /** Write one cell from a host catalogue item (all ids/schemas/icons are the app's own). */
    @Throws(Exception::class)
    private fun writeSlotItem(to: JSONObject, item: JSONObject, target: Int) {
        val id = item.optString("id")
        val schema = item.optString("schema")
        // 先整份复制宿主导出的 slot 字段（含 imageClass / imageToken / containerClass 等），
        // 再按需覆盖；只挑几个字段会把「彩色圆形底」这种原生属性丢掉。
        for (field in OFFICIAL_FIELDS) if (item.has(field)) to.put(field + target, item.opt(field))
        to.put("id" + target, id)
        to.put("name" + target, item.optString("name"))
        to.put("schema" + target, schema)
        val itemSize = item.optString("size")
        to.put("size" + target, if (itemSize.endsWith("px")) itemSize else "90px")
        to.put("isLottie" + target, false)
        to.put("displayLottie" + target, "none")
        to.put("displayImage" + target, "flex")
        to.put("lottieUrlRender" + target, "")
        to.put("display" + target, "flex")
        to.put("moreItem" + target, MORE_TOOLS == id)
        // 图标：宿主目录条目的图标键有 imageToken / imageLegacy / icon / iconV2 多种拼写，
        // 只读 iconV2 会让「带 token 但不带 URL」的工具在原生槽位上缺图。
        // **保守约束**：已有 imageToken / imageUrlRender 时绝不改写。
        if (!item.has("imageToken") && !item.has("imageUrlRender")) {
            var icon = item.optString("iconV2", item.optString("imageV2", item.optString("image")))
            if (icon.isEmpty()) icon = AmapToolIcons.imageOf(item)
            if (icon.startsWith("@")) to.put("imageToken" + target, icon.substring(1))
            else to.put("imageUrlRender" + target, icon)
        }
        to.put("itemDataForClick" + target, android.net.Uri.encode(
                JSONObject().put("schema", schema).toString()))
    }

    @Throws(Exception::class)
    private fun writeSlot(to: JSONObject, entry: Array<String>, target: Int) {
        val item = AmapToolCatalog.item(entry)
        val id = item.optString("id")
        val schema = item.optString("schema")
        val icon = item.optString("iconV2")
        to.put("id" + target, id)
        to.put("name" + target, item.optString("name"))
        to.put("schema" + target, schema)
        to.put("size" + target, "90px")
        to.put("containerClass" + target, "")
        to.put("isLottie" + target, false)
        to.put("displayLottie" + target, "none")
        to.put("displayImage" + target, "flex")
        to.put("lottieUrlRender" + target, "")
        to.put("display" + target, "flex")
        to.put("moreItem" + target, MORE_TOOLS == id)
        if (icon.startsWith("@")) to.put("imageToken" + target, icon.substring(1))
        else to.put("imageUrlRender" + target, icon)
        // Uri.encode, not URLEncoder: the app decodes with Uri.decode, which does not turn
        // "+" back into a space, and several tool routes contain one.
        to.put("itemDataForClick" + target, android.net.Uri.encode(
                JSONObject().put("schema", schema).toString()))
    }

    /**
     * A slot the host must not see at all.
     *
     * <p>Measured on 17.02 (classes5, ToolboxPanelV2.init -> toolbox.a.a):
     * `a.a` pre-validates every `size<i>` it can find with
     * `optString("size"+i)` -> `endsWith("px")` -> `parseInt`. A key that
     * exists but is empty (or `"0px"`) makes `parseInt` yield 0, and the whole
     * payload is thrown away and replaced by the built-in `k84.f()` default. Only a
     * <b>missing</b> key (`JSONObject.has` == false) makes the pre-check skip cleanly.
     * So an unused slot is removed, never written as an empty value.
     */
    private fun blankSlot(to: JSONObject, index: Int) {
        for (field in SLOT_FIELDS) to.remove(field + index)
    }

    /**
     * Card names the home recommendation canvas is allowed to emit. Anything that
     * reaches the canvas while its switch is off is dropped here as a second line of
     * defence, so a single toggle can never release the whole feed again.
     *
     * Card names arrive as camelCase or snake_case depending on which emitter produced
     * them; the installed build reads cardName, card_name, bizName, biz_name and name.
     * Normalising here means one switch covers every spelling.
     */
    private fun normalize(name: String?): String {
        if (name == null) return ""
        val out = StringBuilder(name.length)
        for (i in 0 until name.length) {
            val c = name[i]
            if (c == '_' || c == '-' || c == ' ') continue
            out.append(c.lowercaseChar())
        }
        return out.toString()
    }

    /**
     * Resolve a card's identity the same way the installed build does.
     *
     * The app's own helper (gu2.A) walks the tree with five key fallbacks
     * (cardName / card_name / bizName / biz_name / name). The previous version read
     * only component.extra_info.cardName, so any card using another spelling was never
     * recognised and was therefore never filtered.
     */
    @JvmStatic
    fun cardName(source: JSONObject?): String {
        if (source == null) return ""
        val component = source.optJSONObject("component")
        var name = firstNonEmpty(component)
        if (name.isEmpty()) name = firstNonEmpty(source)
        if (name.isEmpty()) {
            var extra = component?.optJSONObject("extra_info")
            if (extra == null && component != null) extra = component.optJSONObject("extraInfo")
            name = firstNonEmpty(extra)
        }
        return name
    }

    private fun firstNonEmpty(o: JSONObject?): String {
        if (o == null) return ""
        for (key in arrayOf("cardName", "card_name", "bizName", "biz_name", "name")) {
            val value = o.optString(key)
            if (value.isNotEmpty() && "null" != value) return value
        }
        return ""
    }

    @JvmStatic
    fun cardVisible(name: String?, s: Settings): Boolean {
        return AmapCardRules.key(name)?.let { s.enabled(it) } ?: true
    }

    /** Preserve the stream sequence; remove hidden payloads and stop empty feed pagination. */
    @JvmStatic
    @Throws(Exception::class)
    fun stream(source: JSONObject, s: Settings): JSONObject? {
        val hasComponent = source.optJSONObject("component") != null
        val hide = hasComponent && !AmapCardRules.visible(source, s)
        val terminal = source.optBoolean("is_done") || source.optBoolean("isDone")
        val stopPaging = terminal && !s.enabled(Config.K_FEED_BOARD) && !s.enabled(Config.K_FEED_CONTENT) &&
                (source.optBoolean("has_more") || source.optBoolean("hasMore"))
        if (!hide && !stopPaging) return source
        val out = JSONObject(source.toString())
        if (hide) {
            val component = out.getJSONObject("component")
            val empty = JSONObject()
            for (key in arrayOf("id", "extra_info", "extraInfo", "log_param")) {
                if (component.has(key)) empty.put(key, component.get(key))
            }
            empty.put("type", "markdown"); empty.put("text", ""); empty.put("is_done", true)
            out.put("component", empty)
        }
        if (stopPaging) {
            // When paged feed cards are disabled, forwarding has_more=true causes
            // QuickServiceRedesign to request an empty next page and render
            // "加载失败，请点击重试" below the weather card.
            out.put("has_more", false)
            if (out.has("hasMore")) out.put("hasMore", false)
        }
        return out
    }

    private val ROUTE_SAFE_WORDS = arrayOf(
        "未来用时概况", "停车点", "停车场", "出入口", "充电桩", "服务区", "限行", "交通管制", "施工"
    )
    private val ROUTE_PROMO_WORDS = arrayOf(
        "导航个性化设置", "导航套装", "导航套餐", "水豚噜噜", "熊出没",
        "终点附近饮品", "终点附近上榜美食", "周边高分景点", "你对本次推荐内容满意么",
        "扫街榜", "状元榜", "内容由AI生成"
    )
    private val ROUTE_PROMO_CARDS = arrayOf(
        "personaliz", "naviskin", "voicepack", "dressup", "satisfaction",
        "nearfood", "neardrink", "nearscenic", "endpoirec", "routerec"
    )

    @JvmStatic
    fun isRouteStreamPromo(source: JSONObject?): Boolean {
        if (source == null) return false
        val component = source.optJSONObject("component") ?: return false
        val body = component.toString()
        for (safe in ROUTE_SAFE_WORDS) if (body.contains(safe)) return false
        val name = normalize(cardName(source))
        for (kw in ROUTE_PROMO_CARDS) if (name.contains(kw)) return true
        for (kw in ROUTE_PROMO_WORDS) if (body.contains(kw)) return true
        if (body.contains("限时特惠") && body.contains("抢购")) return true
        return false
    }

    /** Filter promo/AI cards (A1/A3) from non-home route LLMSession streams without breaking terminal sequence. */
    @JvmStatic
    fun routeStream(source: JSONObject): JSONObject {
        if (!isRouteStreamPromo(source)) return source
        val out = JSONObject(source.toString())
        val component = out.optJSONObject("component") ?: return source
        val empty = JSONObject()
        for (key in arrayOf("id", "extra_info", "extraInfo", "log_param")) {
            if (component.has(key)) empty.put(key, component.get(key))
        }
        empty.put("type", "markdown"); empty.put("text", ""); empty.put("is_done", true)
        out.put("component", empty)
        return out
    }

    @JvmStatic
    fun requestPath(url: String?): String {
        if (url == null) return ""
        val begin = url.indexOf("/ws/")
        if (begin < 0) return ""
        val end = url.indexOf('?', begin)
        return if (end < 0) url.substring(begin) else url.substring(begin, end)
    }
    private const val HOME_MAIN_PAGE_PREFIX = "/ws/faas/amap-navigation/main-page"

    private fun isHomeMainPagePath(path: String?): Boolean {
        if (path == null || !path.startsWith(HOME_MAIN_PAGE_PREFIX)) return false
        return !path.startsWith("/ws/faas/amap-navigation/main-page-assets")
            && !path.startsWith("/ws/faas/amap-navigation/main-page-location")
    }

    private fun isRouteTaxiDiversionPath(path: String?): Boolean {
        return "/ws/shield/dsp/app/taxi/diversion/v2" == path
            || "/ws/boss/transportation/diversion/driving_navigation" == path
            || "/ws/shield/maps/valueadded/private_car/multi_ridetype_recommend" == path
    }

    @JvmStatic
    fun handles(path: String?): Boolean {
        return "/ws/promote/main-page/assets" == path
            || isHomeMainPagePath(path)
            || isRouteTaxiDiversionPath(path)
            || (path != null && path.startsWith("/ws/shield/dsp/profile/index/nodefaas"))
    }

    @JvmStatic
    @Throws(Exception::class)
    fun response(path: String?, raw: String?, s: Settings): String? {
        if (raw == null || raw.isEmpty()) return raw
        if (isHomeMainPagePath(path)) {
            if (raw.indexOf("cardList") < 0) return raw
            return AmapCardRules.response(raw, s)
        }
        val out = JSONObject(raw)
        if (isRouteTaxiDiversionPath(path)) {
            if (!out.has("data")) return raw
            val d = out.opt("data")
            if (d is JSONArray) out.put("data", JSONArray())
            else if (d is JSONObject) out.put("data", JSONObject())
            else return raw
            return out.toString()
        }
        if ("/ws/promote/main-page/assets" == path) {
            if (s.enabled(Config.K_FEED_FESTIVAL) || !out.has("data")) return raw
            val d = out.opt("data")
            if (d is JSONArray) out.put("data", JSONArray())
            else if (d is JSONObject) out.put("data", JSONObject())
            else return raw
            return out.toString()
        }
        if (path == null || !path.startsWith("/ws/shield/dsp/profile/index/nodefaas")) return raw
        val data = out.optJSONObject("data") ?: return raw
        var changed = false
        for (field in arrayOf("cardList", "commonCard", "mineNotLoginCache")) {
            val cards = data.optJSONArray(field) ?: continue
            val (kept, fieldChanged) = filterMineCardArray(cards, s)
            if (fieldChanged) {
                data.put(field, kept)
                changed = true
            }
        }
        return if (changed) out.toString() else raw
    }

    /**
     * Filter AJX "mine_space" local storage payloads (`mineFootprintCard`, `mineSceneCard`,
     * `PopularActivitiesIncentiveCard`) in memory.
     */
    @JvmStatic
    fun mineStorage(key: String?, raw: String?, s: Settings): String? {
        if (raw == null || raw.isEmpty() || key == null) return raw
        if ("mineFootprintCard" == key) {
            if (s.enabled(Config.K_MY_FOOTPRINT)) return raw
            val out = JSONObject(raw)
            if (out.has("data") && !out.isNull("data")) {
                out.put("data", JSONObject.NULL)
                return out.toString()
            }
            return raw
        }
        if ("PopularActivitiesIncentiveCard" == key) {
            if (s.enabled(Config.K_MY_PROMO_ROW)) return raw
            val out = JSONObject(raw)
            if (out.has("data") && !out.isNull("data")) {
                out.put("data", JSONObject.NULL)
                return out.toString()
            }
            return raw
        }
        if ("mineSceneCard" == key) {
            val out = JSONObject(raw)
            val data = out.optJSONObject("data") ?: return raw
            var changed = false
            for (field in arrayOf("commonCard", "mineNotLoginCache", "cardList")) {
                val arr = data.optJSONArray(field) ?: continue
                val (kept, fieldChanged) = filterMineCardArray(arr, s)
                if (fieldChanged) {
                    data.put(field, kept)
                    changed = true
                }
            }
            return if (changed) out.toString() else raw
        }
        return raw
    }

    private fun isKnownMineUserCard(type: String): Boolean {
        return type == "MinePageConfCard"
                || type == "MineRowSlideCard"
                || type.startsWith("UserCircleCard")
                || type.startsWith("MineNewVirtualAssetCard")
                || type.startsWith("MineNewBEntranceCard")
                || type.startsWith("MineNewDoubleRowCard")
                || type.contains("Footprint", ignoreCase = true)
    }

    private fun isMinePromoCard(type: String, card: JSONObject): Boolean {
        if (type == "CommonActivityCard"
                || type.startsWith("CommonActivityCard")
                || type.startsWith("PopularActivities")
                || type.startsWith("MineGoodsDisplayCard")) {
            return true
        }
        val low = type.lowercase(Locale.ROOT)
        if (low.contains("activitycard")
                || low.contains("activitiescard")
                || low.contains("incentivecard")
                || low.contains("bannercard")
                || low.contains("promocard")
                || low.contains("promotioncard")
                || low.contains("marketingcard")
                || low.contains("operationcard")
                || low.contains("commercialcard")) {
            return true
        }
        if (isKnownMineUserCard(type)) return false
        val content = card.optJSONObject("content") ?: return false
        return content.optJSONArray("activityList") != null
                || content.optJSONArray("bannerList") != null
    }

    private fun filterMineCardArray(cards: JSONArray, s: Settings): Pair<JSONArray, Boolean> {
        val kept = JSONArray()
        var changed = false
        for (i in 0 until cards.length()) {
            val card = cards.optJSONObject(i)
            if (card == null) { kept.put(cards.opt(i)); continue }
            val type = card.optString("dataType")
            if (("MineRowSlideCard" == type || type.startsWith("UserCircleCard"))
                    && !s.enabled(Config.K_MY_FRIENDS)) { changed = true; continue }
            if (type.startsWith("MineMemberRecommendTaskCard") && !s.enabled(Config.K_MY_TASK)) { changed = true; continue }
            if (isMinePromoCard(type, card) && !s.enabled(Config.K_MY_PROMO_ROW)) { changed = true; continue }
            if (type.startsWith("ContentCenterFeedCard") && !s.enabled(Config.K_MY_GUESS)) { changed = true; continue }
            if (type.startsWith("MineNewVirtualAssetCard") && !s.enabled(Config.K_MY_VOICE_CAR)) {
                changed = true
                continue
            }
            if (type.contains("Footprint", ignoreCase = true) && !s.enabled(Config.K_MY_FOOTPRINT)) {
                changed = true
                continue
            }
            // ── 15.21 真值（2026-10-26 探针）：dataType 与 17.02 不同 ──
            if (IS_1521) {
                if ("MineNewBEntranceCard" == type) {
                    val content = card.optJSONObject("content")
                    if (content != null) {
                        if (!s.enabled(Config.K_MY_ORDER_ROW)) {
                            content.put("entranceList_1", JSONArray())
                            content.put("entranceList", JSONArray())
                            H.log("event=mine1521_strip dataType=" + type + " key=" + Config.K_MY_ORDER_ROW)
                            changed = true
                        }
                        if (!s.enabled(Config.K_MY_SERVICE_ROW)) {
                            content.put("entranceList_2", JSONArray())
                            H.log("event=mine1521_strip dataType=" + type + " key=" + Config.K_MY_SERVICE_ROW)
                            changed = true
                        }
                    }
                }
                if ("MineNewDoubleRowCard" == type && !s.enabled(Config.K_MY_SERVICE_ROW)) {
                    H.log("event=mine1521_strip dataType=" + type + " key=" + Config.K_MY_SERVICE_ROW)
                    changed = true
                    continue
                }
                if ("MineGoodsDisplayCard" == type && !s.enabled(Config.K_MY_PROMO_ROW)) {
                    H.log("event=mine1521_strip dataType=" + type + " key=" + Config.K_MY_PROMO_ROW)
                    changed = true
                    continue
                }
                if (("PopularActivitiesCard" == type || "MineScrollerWithIndicatorTemplate" == type)
                        && !s.enabled(Config.K_MY_TASK)) {
                    H.log("event=mine1521_strip dataType=" + type + " key=" + Config.K_MY_TASK)
                    changed = true
                    continue
                }
            }
            if (type.startsWith("MineNewBEntranceCardV")) {
                val content = card.optJSONObject("content")
                if (content != null) {
                    if (!s.enabled(Config.K_MY_ORDER_ROW)) { content.put("entranceList_1", JSONArray()); changed = true }
                    if (!s.enabled(Config.K_MY_SERVICE_ROW)) { content.put("entranceList_2", JSONArray()); changed = true }
                    val one = content.optJSONArray("entranceList_1")
                    val two = content.optJSONArray("entranceList_2")
                    if (one != null && two != null && one.length() == 0 && two.length() == 0) {
                        changed = true
                        continue
                    }
                }
            }
            kept.put(card)
        }
        return Pair(kept, changed)
    }
}
