package org.navkit.geoassist

import android.view.View
import android.view.ViewGroup
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runtime AJX DOM controller for Amap's 「我的」 page (`MinePage.page.js`).
 *
 * Complements data-layer filtering in [AmapData.response] / [AmapData.mineStorage] so:
 * - Top-right message & add-friend header icons (`K_MY_HEADER_MSG`) are hidden/restored cleanly
 *   without affecting the settings gear icon.
 * - Footprint card (`K_MY_FOOTPRINT`) and Voice/Car card (`K_MY_VOICE_CAR`) also collapse/restore
 *   when rendered from bundled fallback data or toggled live.
 */
object AmapMinePage {

    private const val MINE_PATH = "path://amap_bundle_mine/src/pages/MinePage.page.js"
    private const val DISPLAY_NONE = 0x3f00007e
    private const val DISPLAY_FLEX = 0x3f00007f

    private val PASS_DELAYS_MS = longArrayOf(80L, 260L, 700L, 1500L)
    private val hiddenHeaderViews = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<View, Boolean>()))
    private val hiddenFootprintViews = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<View, Boolean>()))
    private val hiddenVoiceCarViews = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<View, Boolean>()))

    @Volatile
    private var activeView: WeakReference<View>? = null
    private val probeLogged = AtomicBoolean(false)

    @JvmStatic
    fun install(cl: ClassLoader) {
        val ajx = H.cls(cl, "com.autonavi.minimap.ajx3.views.AmapAjxView") ?: return
        val map = H.cls(cl, "java.util.HashMap") ?: return
        H.hookSig(ajx, "loadInternal", "amap_mine_page_load", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                try {
                    val path = chain.getArg(0) as? String ?: return result
                    if (!isMinePage(path)) return result
                    val view = chain.getThisObject() as? View ?: return result
                    activeView = WeakReference(view)
                    schedulePasses(view)
                } catch (t: Throwable) {
                    if (Config.debugLog()) H.log("event=amap_mine_page_err hook=loadInternal err=${t.javaClass.simpleName}")
                }
                return result
            }
        }, String::class.java, Any::class.java, String::class.java, String::class.java,
                Integer.TYPE, Integer.TYPE, String::class.java, java.lang.Long.TYPE, map)

        H.hookSig(ajx, "pageShow", "amap_mine_page_show", object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                try {
                    val view = chain.getThisObject() as? View ?: return result
                    val ctx = view.javaClass.getMethod("getAjxContext").invoke(view)
                    val path = if (ctx != null) {
                        val loader = view.javaClass.classLoader
                        val api = loader?.loadClass("com.autonavi.minimap.ajx3.context.IAjxContext")
                        api?.getMethod("getJsPath")?.invoke(ctx) as? String
                    } else null
                    if (!isMinePage(path)) return result
                    activeView = WeakReference(view)
                    schedulePasses(view)
                } catch (t: Throwable) {
                    if (Config.debugLog()) H.log("event=amap_mine_page_err hook=pageShow err=${t.javaClass.simpleName}")
                }
                return result
            }
        }, java.lang.Boolean.TYPE, Any::class.java)
    }

    @JvmStatic
    fun onConfigChanged(key: String?) {
        if (key != null &&
                key != Config.K_MY_HEADER_MSG &&
                key != Config.K_MY_FOOTPRINT &&
                key != Config.K_MY_VOICE_CAR) {
            return
        }
        val view = activeView?.get() ?: return
        if (!view.isAttachedToWindow) return
        view.post { apply(view) }
    }

    @JvmStatic
    fun isMinePage(path: String?): Boolean {
        if (path == null) return false
        val q = path.indexOf('?')
        val h = path.indexOf('#')
        var end = if (q < 0) path.length else q
        if (h >= 0 && h < end) end = h
        val base = path.substring(0, end)
        return MINE_PATH == base
    }

    private fun schedulePasses(view: View) {
        for (delay in PASS_DELAYS_MS) {
            view.postDelayed({ apply(view) }, delay)
        }
    }

    private fun apply(view: View) {
        if (!view.isAttachedToWindow) return
        val showHeaderMsg = Config.visible(Config.K_MY_HEADER_MSG)
        val showFootprint = Config.visible(Config.K_MY_FOOTPRINT)
        val showVoiceCar = Config.visible(Config.K_MY_VOICE_CAR)
        try {
            val loader = view.javaClass.classLoader ?: return
            val ajxCtx = view.javaClass.getMethod("getAjxContext").invoke(view) ?: return
            val api = loader.loadClass("com.autonavi.minimap.ajx3.context.IAjxContext")
            val path = api.getMethod("getJsPath").invoke(ajxCtx) as? String
            if (!isMinePage(path)) return
            val tree = api.getMethod("getDomTree").invoke(ajxCtx) ?: return
            val rootNode = findRootNode(tree, view)
            val nodes = collectAllNodes(tree, rootNode, view)
            val define = loader.loadClass("com.autonavi.jni.ajx3.dom.KeyDefine")
            val display = define.getMethod("name2Type", String::class.java).invoke(null, "display") as Int
            if (display == 0) return

            if (Config.debugLog() && probeLogged.compareAndSet(false, true)) {
                H.log("event=amap_mine_apply root=${rootNode != null} nodes=${nodes.size} hdrShow=$showHeaderMsg fpShow=$showFootprint vcShow=$showVoiceCar")
            }

            if (showHeaderMsg) {
                restoreSet(hiddenHeaderViews, display)
            } else {
                val targets = findHeaderMessageViews(nodes, view)
                for (target in targets) {
                    if (setDisplay(target, display, DISPLAY_NONE)) hiddenHeaderViews.add(target)
                }
                if (targets.isNotEmpty()) {
                    H.log("event=amap_mine_header_msg hidden=true count=${targets.size}")
                }
            }

            if (showFootprint) {
                restoreSet(hiddenFootprintViews, display)
            } else {
                val fp = findCardByKeyword(nodes, rootNode, arrayOf("足迹"), arrayOf("footprint", "minefootprint"))
                for (target in fp) {
                    if (setDisplay(target, display, DISPLAY_NONE)) hiddenFootprintViews.add(target)
                }
                if (fp.isNotEmpty()) {
                    H.log("event=amap_mine_footprint hidden=true count=${fp.size}")
                }
            }

            if (showVoiceCar) {
                restoreSet(hiddenVoiceCarViews, display)
            } else {
                val vc = findCardByKeyword(nodes, rootNode, arrayOf("语音包", "车标"),
                        arrayOf("virtualasset", "scenecard", "voice_card", "car_logo"))
                for (target in vc) {
                    if (setDisplay(target, display, DISPLAY_NONE)) hiddenVoiceCarViews.add(target)
                }
                if (vc.isNotEmpty()) {
                    H.log("event=amap_mine_voice_car hidden=true count=${vc.size}")
                }
            }

            if (!Config.visible(Config.K_MY_PROMO_ROW)) {
                val promo = findPromoBannerCards(nodes, rootNode)
                for (target in promo) {
                    setDisplay(target, display, DISPLAY_NONE)
                }
                if (promo.isNotEmpty()) {
                    H.log("event=amap_mine_promo_banner hidden=true count=${promo.size}")
                }
            }
        } catch (t: Throwable) {
            if (Config.debugLog()) H.log("event=amap_mine_page_err err=${t.javaClass.simpleName}")
        }
    }

    private fun restoreSet(set: MutableSet<View>, display: Int) {
        val snapshot: List<View>
        synchronized(set) {
            if (set.isEmpty()) return
            snapshot = ArrayList(set)
            set.clear()
        }
        for (v in snapshot) {
            if (v.isAttachedToWindow) setDisplay(v, display, DISPLAY_FLEX)
        }
    }

    private fun findRootNode(tree: Any, view: View): Any? {
        val fieldRoot = field(tree, "c")
        if (fieldRoot != null) return fieldRoot
        val getRoot = try { tree.javaClass.getMethod("getRootNode") } catch (_: Throwable) { null }
        val r = try { getRoot?.invoke(tree) } catch (_: Throwable) { null }
        if (r != null) return r
        fun findFromViews(v: View, depth: Int): Any? {
            if (depth > 6) return null
            val n = nodeOf(v)
            if (n != null) {
                var cur: Any = n
                for (step in 0 until 8) {
                    val p = field(cur, "c") ?: return cur
                    cur = p
                }
                return cur
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val hit = findFromViews(v.getChildAt(i), depth + 1)
                    if (hit != null) return hit
                }
            }
            return null
        }
        return findFromViews(view, 0)
    }

    private fun collectAllNodes(tree: Any, rootNode: Any?, page: View): List<Any> {
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val list = ArrayList<Any>()
        fun addNode(node: Any?) {
            if (node != null && seen.add(node)) list.add(node)
        }
        fun walkDom(node: Any?, depth: Int) {
            if (node == null || depth > 12 || !seen.add(node)) return
            list.add(node)
            for (child in children(node)) walkDom(child, depth + 1)
        }
        walkDom(rootNode, 0)
        try {
            val sparse = field(tree, "s")
            if (sparse != null) {
                val sizeM = sparse.javaClass.getMethod("size")
                val valAtM = sparse.javaClass.getMethod("valueAt", Int::class.javaPrimitiveType!!)
                val size = (sizeM.invoke(sparse) as? Int) ?: 0
                for (i in 0 until size.coerceAtMost(600)) {
                    addNode(valAtM.invoke(sparse, i))
                }
            }
        } catch (_: Throwable) {
        }
        fun walkViews(v: View, depth: Int) {
            if (depth > 10) return
            addNode(nodeOf(v))
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walkViews(v.getChildAt(i), depth + 1)
            }
        }
        walkViews(page, 0)
        return list
    }

    /**
     * Find top-right header action icons excluding the settings gear icon.
     * Supports semantic IDs/classes/srcs as well as top-right clickable geometry fallback.
     */
    private fun findHeaderMessageViews(nodes: List<Any>, page: View): List<View> {
        val out = LinkedHashSet<View>()
        val screenW = page.resources.displayMetrics.widthPixels.coerceAtLeast(1080)
        val density = page.resources.displayMetrics.density
        val maxTopY = (140f * density).toInt()
        val minLeftX = (screenW * 0.52f).toInt()
        val minIconPx = (12f * density).toInt()
        val maxIconPx = (68f * density).toInt()
        val dedupePx = (14f * density).toInt()
        val candidates = ArrayList<Triple<Int, View, Boolean>>()

        for (node in nodes) {
            val id = attr(node, "id").orEmpty().lowercase()
            val cls = attr(node, "class").orEmpty().lowercase()
            val src = attr(node, "src").orEmpty().lowercase()
            val desc = attr(node, "accessibilityValue").orEmpty().lowercase()
            val isSetting = id.contains("setting") || cls.contains("setting") ||
                    src.contains("setting") || desc.contains("设置")
            val isExplicitMsgOrFriend = !isSetting && (
                    id.contains("message") || id.contains("msg") || id.contains("friend") ||
                    id.contains("im_") || cls.contains("message") || cls.contains("friend") ||
                    src.contains("message") || src.contains("friend") || src.contains("add_user") ||
                    src.contains("chat") || desc.contains("消息") || desc.contains("好友"))

            val v = boundView(node) ?: continue
            if (!v.isAttachedToWindow || v.width <= 0 || v.height <= 0) continue
            val xy = IntArray(2)
            v.getLocationOnScreen(xy)
            val x = xy[0]
            val y = xy[1]
            if (isExplicitMsgOrFriend && y in 0..maxTopY) {
                out.add(climbSmallIconWrapper(node, v, maxIconPx))
            } else if (y in 0..maxTopY && x >= minLeftX &&
                    v.width in minIconPx..maxIconPx && v.height in minIconPx..maxIconPx) {
                val tag = field(node, "f")?.toString()
                if (tag == "image" || tag == "img" || hasClickEvent(node) || v.isClickable) {
                    val target = climbSmallIconWrapper(node, v, maxIconPx)
                    val txy = IntArray(2)
                    target.getLocationOnScreen(txy)
                    candidates.add(Triple(txy[0], target, isSetting))
                }
            }
        }

        if (out.isEmpty() && candidates.size >= 2) {
            // Keep the rightmost top icon (the settings gear); hide the icons immediately to its left.
            candidates.sortBy { it.first }
            val distinct = ArrayList<Triple<Int, View, Boolean>>()
            for (c in candidates) {
                val dup = distinct.any { existing ->
                    existing.second === c.second ||
                            (kotlin.math.abs(existing.first - c.first) < dedupePx &&
                                    containsAncestorOrDescendant(existing.second, c.second))
                }
                if (!dup) distinct.add(c)
            }
            if (distinct.size >= 2) {
                for (i in 0 until distinct.size - 1) {
                    val item = distinct[i]
                    if (!item.third) out.add(item.second)
                }
            }
        }
        return out.toList()
    }

    private fun hasClickEvent(node: Any): Boolean {
        val evs = field(node, "o") as? Collection<*>
        if (evs != null && evs.isNotEmpty()) return true
        return attr(node, "onclick") != null || attr(node, "onClick") != null
    }

    private fun climbSmallIconWrapper(node: Any, v: View, maxPx: Int): View {
        val parent = field(node, "c") ?: return v
        val pv = boundView(parent) ?: return v
        if (pv.isAttachedToWindow && pv.width in 1..maxPx && pv.height in 1..maxPx) {
            return pv
        }
        return v
    }

    private fun containsAncestorOrDescendant(a: View, b: View): Boolean {
        var cur: Any? = b
        while (cur is View) {
            if (cur === a) return true
            cur = cur.parent
        }
        cur = a
        while (cur is View) {
            if (cur === b) return true
            cur = cur.parent
        }
        return false
    }

    private fun findPromoBannerCards(nodes: List<Any>, root: Any?): List<View> {
        val out = LinkedHashSet<View>()
        for (node in nodes) {
            val id = attr(node, "id").orEmpty().lowercase()
            val cls = attr(node, "class").orEmpty().lowercase()
            val schema = attr(node, "schema").orEmpty().lowercase()
            val href = attr(node, "href").orEmpty().lowercase()
            val matched = id.contains("commonactivity") || cls.contains("commonactivity")
                    || id.contains("common_activity") || cls.contains("common_activity")
                    || id.contains("popularactivit") || cls.contains("popularactivit")
                    || id.contains("mine_banner") || cls.contains("mine_banner")
                    || schema.contains("from=mine_banner") || href.contains("from=mine_banner")
            if (matched) {
                val cardNode = climbCardContainer(node, root)
                val v = cardNode?.let { boundView(it) }
                if (v != null && v.isAttachedToWindow) out.add(v)
            }
        }
        return out.toList()
    }

    private fun findCardByKeyword(nodes: List<Any>, root: Any?, labels: Array<String>, hints: Array<String>): List<View> {
        val out = LinkedHashSet<View>()
        for (node in nodes) {
            val txt = attr(node, "text").orEmpty()
            val id = attr(node, "id").orEmpty().lowercase()
            val cls = attr(node, "class").orEmpty().lowercase()
            val matched = labels.any { it == txt } || hints.any { id.contains(it) || cls.contains(it) }
            if (matched) {
                val cardNode = climbCardContainer(node, root)
                val v = cardNode?.let { boundView(it) }
                if (v != null && v.isAttachedToWindow) out.add(v)
            }
        }
        return out.toList()
    }

    private fun climbCardContainer(node: Any, root: Any?): Any? {
        var cur: Any? = node
        var best: Any? = node
        for (i in 0 until 6) {
            val parent = cur?.let { field(it, "c") } ?: break
            if (parent === root) break
            val v = boundView(parent)
            if (v != null && v.width > 0 && v.height > 0) {
                val density = v.resources.displayMetrics.density
                val xy = IntArray(2)
                v.getLocationOnScreen(xy)
                // Stop before climbing into the top header or full-page scroller
                if (xy[1] <= (110f * density).toInt() || v.height > (280f * density).toInt()) break
                best = parent
            }
            cur = parent
        }
        return best
    }

    private fun setDisplay(target: View, display: Int, value: Int): Boolean {
        return try {
            val m = target.javaClass.getMethod("setStyle",
                    Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Any::class.java,
                    Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!,
                    Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
            m.invoke(target, 2, display, value, true, true, true, true)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun nodeOf(view: View): Any? {
        return try {
            val prop = view.javaClass.getMethod("getProperty").invoke(view) ?: return null
            prop.javaClass.getMethod("getNode").invoke(prop)
        } catch (_: Throwable) {
            null
        }
    }

    private fun boundView(node: Any): View? {
        val view = field(node, "u") as? View ?: return null
        val n = nodeOf(view)
        return if (n === node) view else null
    }

    private fun children(node: Any): List<Any> {
        return try {
            @Suppress("UNCHECKED_CAST")
            ((node.javaClass.getMethod("i").invoke(node) as? List<Any?>)?.filterNotNull()).orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun attr(node: Any, key: String): String? {
        return try {
            node.javaClass.getMethod("h", String::class.java).invoke(node, key) as? String
        } catch (_: Throwable) {
            null
        }
    }

    private fun field(owner: Any, name: String): Any? {
        var type: Class<*>? = owner.javaClass
        while (type != null) {
            try {
                return type.getDeclaredField(name).apply { isAccessible = true }.get(owner)
            } catch (_: NoSuchFieldException) {
                type = type.superclass
            }
        }
        return null
    }
}
