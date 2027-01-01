package org.navkit.core

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.EditText
import android.widget.TextView
import java.lang.reflect.Method
import java.util.ArrayDeque
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/** Fallback for native cards whose copy is served remotely. Match complete visible labels. */
internal class VisibleCardFilter(private vararg val rules: Rule, private val log: (String) -> Unit) {
    data class Rule(
        val key: String,
        val titles: Set<String> = emptySet(),
        val companionLabels: Set<String> = emptySet(),
        val distinctSectionLabels: Set<String> = emptySet(),
        val titleContains: Set<String> = emptySet(),
        val companionContains: Set<String> = emptySet(),
        val anyCompanionContains: Set<String> = emptySet(),
        val maxWidthFraction: Float = 1f,
        val visible: () -> Boolean
    )

    companion object {
        private val ajxTextMethodCache = ConcurrentHashMap<Class<*>, Method?>()
        private val NO_METHOD: Method = Any::class.java.getMethod("toString")
        private val HTML_TAG = Regex("<[^>]+>")

        private fun readAjxLabel(view: View): String {
            val cls = view.javaClass
            val name = cls.name
            if (!name.startsWith("com.autonavi.minimap.ajx3.widget.view.")) return ""
            var cached = ajxTextMethodCache[cls]
            if (cached == null) {
                cached = try {
                    cls.getMethod("getText").takeIf { it.parameterCount == 0 } ?: NO_METHOD
                } catch (_: Throwable) {
                    NO_METHOD
                }
                ajxTextMethodCache[cls] = cached
            }
            if (cached === NO_METHOD) return ""
            val raw = try { cached.invoke(view)?.toString() } catch (_: Throwable) { null } ?: return ""
            val clean = if (raw.indexOf('<') >= 0) HTML_TAG.replace(raw, "") else raw
            return clean.trim()
        }
    }

    private val bound = WeakHashMap<View, Unit>()

    fun bind(activity: Activity) {
        bindRoot(activity.window?.decorView ?: return)
    }

    fun bindRoot(root: View) {
        if (bound.put(root, Unit) != null) return
        val watcher = Watch(root)
        root.viewTreeObserver.addOnGlobalLayoutListener(watcher)
        root.addOnAttachStateChangeListener(watcher)
        watcher.onGlobalLayout()
    }

    private inner class Watch(private val root: View) : ViewTreeObserver.OnGlobalLayoutListener,
        View.OnAttachStateChangeListener, Runnable {
        private val hidden = HashMap<View, Int>()
        private val hiddenHeights = HashMap<View, Int>()
        private val reported = HashSet<String>()
        private var scheduled = false

        override fun onGlobalLayout() {
            if (scheduled) return
            scheduled = root.postDelayed(this, 240L)
        }

        override fun onViewAttachedToWindow(v: View) = Unit

        override fun onViewDetachedFromWindow(v: View) {
            root.removeCallbacks(this)
            root.viewTreeObserver.removeOnGlobalLayoutListener(this)
            root.removeOnAttachStateChangeListener(this)
            bound.remove(root)
            restore(emptySet())
        }

        override fun run() {
            scheduled = false
            if (!root.isAttachedToWindow || root.windowVisibility != View.VISIBLE) return
            val active = rules.filterNot { it.visible() }
            val affected = LinkedHashSet<View>()
            if (active.isNotEmpty()) {
                val labels = findLabels()
                for ((view, label) in labels) for (rule in active) {
                    val matchedTitle = (rule.titles.isNotEmpty() && label in rule.titles) ||
                        (rule.titleContains.isNotEmpty() && rule.titleContains.any { label.contains(it) })
                    if (!matchedTitle) continue
                    val card = cardFor(view, rule, labels) ?: continue
                    affected.add(card)
                    if (reported.add(rule.key)) log("event=visible_promo_hidden key=${rule.key}")
                }
            }
            restore(affected)
            for (view in affected) {
                val parent = view.parent as? View
                val isRvItem = parent != null && isListContainer(parent)
                if (view.visibility != View.GONE) {
                    hidden.putIfAbsent(view, view.visibility)
                    view.visibility = View.GONE
                }
                if (isRvItem) {
                    val lp = view.layoutParams
                    if (lp != null && lp.height != 0) {
                        hiddenHeights.putIfAbsent(view, lp.height)
                        lp.height = 0
                        view.layoutParams = lp
                        view.requestLayout()
                        parent?.requestLayout()
                    }
                }
            }
        }

        private fun restore(affected: Set<View>) {
            val iterator = hidden.iterator()
            while (iterator.hasNext()) {
                val (view, visibility) = iterator.next()
                if (view in affected) continue
                if (view.visibility == View.GONE) view.visibility = visibility
                val origH = hiddenHeights.remove(view)
                if (origH != null) {
                    val lp = view.layoutParams
                    if (lp != null && lp.height == 0) {
                        lp.height = origH
                        view.layoutParams = lp
                        view.requestLayout()
                    }
                }
                iterator.remove()
            }
        }

        private fun findLabels(): List<Pair<View, String>> {
            val labels = ArrayList<Pair<View, String>>()
            val stack = ArrayDeque<View>().apply { add(root) }
            var inspected = 0
            while (stack.isNotEmpty() && inspected++ < 4000) {
                val view = stack.removeLast()
                if (view.visibility != View.VISIBLE && view !in hidden) continue
                val label = when {
                    view is EditText -> ""
                    view is TextView -> view.text?.toString()?.trim().orEmpty()
                    else -> readAjxLabel(view)
                }
                val description = view.contentDescription?.toString()?.trim().orEmpty()
                if (label.isNotEmpty()) labels.add(view to label)
                if (description.isNotEmpty() && description != label) labels.add(view to description)
                if (view is ViewGroup) for (i in 0 until view.childCount) stack.add(view.getChildAt(i))
            }
            return labels
        }

        private fun hasDistinctSection(matches: List<String>, distinct: Set<String>): Boolean {
            if (distinct.isEmpty()) return false
            for (m in matches) {
                if (m in distinct) return true
                for (d in distinct) if (m.contains(d)) return true
            }
            return false
        }

        private fun matchesAllCompanions(matches: List<String>, rule: Rule): Boolean {
            if (!rule.companionLabels.all(matches::contains)) return false
            if (rule.anyCompanionContains.isNotEmpty() &&
                rule.anyCompanionContains.none { sub -> matches.any { it.contains(sub) } }) return false
            if (rule.companionContains.isEmpty()) return true
            return rule.companionContains.all { sub -> matches.any { it.contains(sub) } }
        }

        private fun isListContainer(v: View): Boolean {
            var c: Class<*>? = v.javaClass
            while (c != null && c != ViewGroup::class.java && c != Any::class.java) {
                val n = c.name
                if (n.contains("RecyclerView") || n.contains("AjxList") || n.contains("ListView")) return true
                c = c.superclass
            }
            return false
        }

        private fun isScrollContainer(v: View): Boolean {
            var c: Class<*>? = v.javaClass
            while (c != null && c != ViewGroup::class.java && c != Any::class.java) {
                val n = c.name
                if (n.contains("RecyclerView") || n.contains("AjxList") || n.contains("ScrollView")
                    || n.contains("ListView") || n.contains("ViewPager") || n.contains("Scroller")) return true
                c = c.superclass
            }
            return false
        }

        private fun ascendSameLabels(start: View, startCount: Int, rule: Rule, labels: List<Pair<View, String>>): View {
            var best = start
            val maxH = if (root.height > 0) (root.height * 0.55f).toInt() else Int.MAX_VALUE
            repeat(5) {
                val parent = best.parent as? ViewGroup ?: return best
                if (parent === root || parent.id == android.R.id.content || isScrollContainer(parent)) return best
                if (rule.maxWidthFraction < 1f && parent.width > root.width * rule.maxWidthFraction) return best
                if (parent.height > maxH) return best
                val pMatches = labels.filter { (child, _) -> within(child, parent) }.map { it.second }
                if (hasDistinctSection(pMatches, rule.distinctSectionLabels)) return best
                if (pMatches.size != startCount) return best
                best = parent
            }
            return best
        }

        private fun cardFor(view: View, rule: Rule, labels: List<Pair<View, String>>): View? {
            if (view === root || view.id == android.R.id.content) return null
            if (rule.companionLabels.isEmpty() && rule.companionContains.isEmpty() && rule.anyCompanionContains.isEmpty()) {
                var best = view
                val maxH = if (root.height > 0) (root.height * 0.55f).toInt() else Int.MAX_VALUE
                repeat(5) {
                    val parent = best.parent as? ViewGroup ?: return best
                    if (parent === root || parent.id == android.R.id.content || isScrollContainer(parent)) return best
                    if (parent.height > maxH) return best
                    val matches = labels.filter { (child, _) -> within(child, parent) }.map { it.second }
                    if (hasDistinctSection(matches, rule.distinctSectionLabels)) return best
                    val onlyOwnLabels = matches.all { text ->
                        text in rule.titles || rule.titleContains.any { sub -> text.contains(sub) }
                    }
                    if (!onlyOwnLabels) return best
                    best = parent
                }
                return best
            }
            var node = view
            repeat(8) {
                if (node === root || node.id == android.R.id.content) return null
                if (rule.maxWidthFraction < 1f && (root.width <= 0 || node.width > root.width * rule.maxWidthFraction)) return null
                val matches = labels.filter { (child, _) -> within(child, node) }.map { it.second }
                if (hasDistinctSection(matches, rule.distinctSectionLabels)) return null
                if (matchesAllCompanions(matches, rule)) {
                    return ascendSameLabels(node, matches.size, rule, labels)
                }
                node = node.parent as? ViewGroup ?: return null
            }
            return null
        }
    }

    private fun within(child: View, parent: View): Boolean {
        var current: View? = child
        while (current != null) {
            if (current === parent) return true
            current = current.parent as? View
        }
        return false
    }
}
