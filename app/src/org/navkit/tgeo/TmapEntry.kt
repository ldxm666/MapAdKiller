package org.navkit.tgeo

import android.content.res.Configuration
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.navkit.core.FloatingConfig
import org.navkit.core.FloatingController
import org.navkit.core.UiKit

/** Native entry row embedded directly inside Tencent Map's top-right ToolBar capsule. */
object TmapEntry {

    private const val ENTRY_TAG = "navkit_tmap_entry"
    private const val DIVIDER_TAG = "navkit_tmap_divider"
    private const val ICON_TAG = "navkit_tmap_entry_icon"
    private const val LABEL_TAG = "navkit_tmap_entry_label"
    private val APPLIED_STYLE = java.util.WeakHashMap<View, Int>()

    @JvmStatic
    fun bindToolBar(toolBar: View?) {
        if (!Cfg.embedded() || toolBar == null) return
        try {
            val layerGroup = H.call(toolBar, "getLayerBtnGroup") as? LinearLayout ?: return
            val container = layerGroup.parent as? LinearLayout ?: return
            val ctx = toolBar.context ?: return
            val dark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val darkBit = if (dark) 1 else 0
            val existing = container.findViewWithTag<View>(ENTRY_TAG)
            if (existing != null && APPLIED_STYLE[toolBar] == darkBit) return

            val fallbackTint = if (dark) 0xFFE8ECF2.toInt() else 0xFF222222.toInt()
            val tintColor = findSampleTextColor(layerGroup) ?: fallbackTint

            val existingDivider = container.findViewWithTag<View>(DIVIDER_TAG)
            if (existingDivider != null) {
                existingDivider.setBackgroundColor(if (dark) 0x24FFFFFF else 0x18000000)
            }

            val hasVisibleLabel = hasVisibleTextView(layerGroup)
            if (existing != null) {
                existing.contentDescription = "Mapadkiller"
                val icon = existing.findViewWithTag<ImageView>(ICON_TAG)
                icon?.setImageDrawable(FloatingController.createEntryIcon(ctx, 22f, tintColor, tintColor))
                val label = existing.findViewWithTag<TextView>(LABEL_TAG)
                if (label != null) {
                    label.setTextColor(tintColor)
                    label.visibility = if (hasVisibleLabel) View.VISIBLE else View.GONE
                }
                if (!applyPressState(toolBar, existing)) {
                    UiKit.pressable(existing, 0.92f)
                }
                APPLIED_STYLE[toolBar] = darkBit
                return
            }

            val divider = View(ctx).apply {
                tag = DIVIDER_TAG
                setBackgroundColor(if (dark) 0x24FFFFFF else 0x18000000)
            }
            val dividerLp = LinearLayout.LayoutParams(UiKit.dp(ctx, 22f), 1).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            container.addView(divider, dividerLp)

            val itemWidth = layerGroup.layoutParams?.width ?: ViewGroup.LayoutParams.MATCH_PARENT
            val layerH = layerGroup.layoutParams?.height ?: 0
            val itemHeight = if (layerH > 0) layerH else UiKit.dp(ctx, 48f)

            val item = LinearLayout(ctx).apply {
                tag = ENTRY_TAG
                contentDescription = "Mapadkiller"
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                val padV = if (hasVisibleLabel) UiKit.dp(ctx, 4f) else 0
                setPadding(0, padV, 0, padV)
            }

            val iconView = ImageView(ctx).apply {
                tag = ICON_TAG
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setImageDrawable(FloatingController.createEntryIcon(ctx, 22f, tintColor, tintColor))
            }
            val iconSize = UiKit.dp(ctx, 22f)
            item.addView(iconView, LinearLayout.LayoutParams(iconSize, iconSize))

            if (hasVisibleLabel) {
                val labelView = TextView(ctx).apply {
                    tag = LABEL_TAG
                    text = "Mapadkiller"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 7.5f)
                    maxLines = 1
                    gravity = Gravity.CENTER
                    setTextColor(tintColor)
                }
                val labelLp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = UiKit.dp(ctx, 2f)
                }
                item.addView(labelView, labelLp)
            }

            if (!applyPressState(toolBar, item)) {
                UiKit.pressable(item, 0.92f)
            }
            item.setOnClickListener {
                FloatingConfig.ensureServiceFrom(it.context)
                FloatingController.openEmbeddedPanel(it)
            }

            container.addView(item, LinearLayout.LayoutParams(itemWidth, itemHeight))
            APPLIED_STYLE[toolBar] = darkBit
        } catch (_: Throwable) {
        }
    }

    private fun applyPressState(toolBar: View, target: View): Boolean {
        return try {
            val m = H.method(toolBar.javaClass, "setupItemPressState", View::class.java) ?: return false
            m.invoke(toolBar, target)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun hasVisibleTextView(root: ViewGroup): Boolean {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child is TextView && child.visibility == View.VISIBLE) return true
            if (child is ViewGroup && hasVisibleTextView(child)) return true
        }
        return false
    }

    private fun findSampleTextColor(root: ViewGroup): Int? {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child is TextView) return child.currentTextColor
            if (child is ViewGroup) {
                val found = findSampleTextColor(child)
                if (found != null) return found
            }
        }
        return null
    }
}
