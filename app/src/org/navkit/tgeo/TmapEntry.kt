package org.navkit.tgeo

import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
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

/**
 * 腾讯地图免 root 内置版的<b>右上角 `ToolBar` 胶囊原生入口</b>：
 * 按宿主 `tool_bar.xml` 实测尺寸动态克隆同级按钮槽位（32×32dp 按钮、20×20dp 镂空图标、
 * 24×0.5dp 分隔线与上下对称 6dp 间距），同步宿主日夜色与原生 `setupItemPressState` 按压态；
 * 当宿主按钮全部隐藏时自动收起顶部分隔线，避免孤立横线。
 */
object TmapEntry {

    private const val ENTRY_TAG = "navkit_tmap_entry"
    private const val DIVIDER_TAG = "navkit_tmap_divider"
    private const val ICON_TAG = "navkit_tmap_entry_icon"
    private const val LABEL_TAG = "navkit_tmap_entry_label"
    private const val ENTRY_LABEL = "净化"
    private const val ENTRY_DESC = "Mapadkiller 净化设置"
    private val APPLIED_STATE = java.util.WeakHashMap<View, Long>()

    @JvmStatic
    fun bindToolBar(toolBar: View?, nightOverride: Boolean? = null) {
        if (!Cfg.embedded() || toolBar == null) return
        try {
            val layerGroup = H.call(toolBar, "getLayerBtnGroup") as? LinearLayout ?: return
            val container = layerGroup.parent as? LinearLayout ?: return
            val ctx = toolBar.context ?: return
            val dark = nightOverride ?: (
                (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
                )

            val sampleText = findVisibleTextView(layerGroup)
            val hasVisibleLabel = sampleText != null
            val nativeGapPx = resolveGapPx(ctx, layerGroup)
            val iconSizePx = resolveIconSizePx(ctx, layerGroup)
            val iconSizeDp = iconSizePx / ctx.resources.displayMetrics.density.coerceAtLeast(1f)
            val dividerSpec = sampleSiblingDivider(ctx, container, dark)
            val tintColor = sampleText?.currentTextColor
                ?: if (dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()

            val prevNative = findLastVisibleNativeChild(container)
            val prevIsDivider = prevNative != null && isThinDivider(ctx, prevNative)
            val showDivider = prevNative != null && !prevIsDivider
            val prevBottomMargin = (prevNative?.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
            val dividerTopMargin = if (showDivider) Math.max(0, nativeGapPx - prevBottomMargin) else 0

            val stateSig = (if (dark) 1L else 0L) or
                ((if (hasVisibleLabel) 1L else 0L) shl 1) or
                ((if (showDivider) 1L else 0L) shl 2) or
                ((dividerTopMargin.toLong() and 0xFFFFL) shl 8) or
                ((tintColor.toLong() and 0xFFFFFFFFL) shl 24)

            val existing = container.findViewWithTag<View>(ENTRY_TAG)
            val existingDivider = container.findViewWithTag<View>(DIVIDER_TAG)
            if (existing != null && APPLIED_STATE[toolBar] == stateSig) return

            if (existingDivider != null) {
                existingDivider.visibility = if (showDivider) View.VISIBLE else View.GONE
                existingDivider.setBackgroundColor(dividerSpec.color)
                val lp = existingDivider.layoutParams as? LinearLayout.LayoutParams
                if (lp != null) {
                    lp.width = dividerSpec.widthPx
                    lp.height = dividerSpec.heightPx
                    lp.topMargin = dividerTopMargin
                    lp.bottomMargin = nativeGapPx
                    lp.gravity = Gravity.CENTER_HORIZONTAL
                    existingDivider.layoutParams = lp
                }
            }

            if (existing != null) {
                existing.contentDescription = ENTRY_DESC
                val icon = existing.findViewWithTag<ImageView>(ICON_TAG)
                icon?.setImageDrawable(FloatingController.createEntryIcon(ctx, iconSizeDp, tintColor, tintColor))
                val label = existing.findViewWithTag<TextView>(LABEL_TAG)
                if (label != null) {
                    label.setTextColor(tintColor)
                    label.visibility = if (hasVisibleLabel) View.VISIBLE else View.GONE
                }
                if (!applyPressState(toolBar, existing)) {
                    UiKit.pressable(existing, 0.92f)
                }
                APPLIED_STATE[toolBar] = stateSig
                return
            }

            val divider = View(ctx).apply {
                tag = DIVIDER_TAG
                visibility = if (showDivider) View.VISIBLE else View.GONE
                setBackgroundColor(dividerSpec.color)
            }
            val dividerLp = LinearLayout.LayoutParams(dividerSpec.widthPx, dividerSpec.heightPx).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dividerTopMargin
                bottomMargin = nativeGapPx
            }
            container.addView(divider, dividerLp)

            val itemWidth = layerGroup.layoutParams?.width?.takeIf { it > 0 } ?: UiKit.dp(ctx, 32f)
            val itemHeight = layerGroup.layoutParams?.height?.takeIf { it > 0 }
                ?: if (hasVisibleLabel) UiKit.dp(ctx, 44f) else UiKit.dp(ctx, 32f)

            val item = LinearLayout(ctx).apply {
                tag = ENTRY_TAG
                contentDescription = ENTRY_DESC
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                clipChildren = false
                clipToPadding = false
                val padV = if (hasVisibleLabel) UiKit.dp(ctx, 3f) else 0
                setPadding(0, padV, 0, padV)
            }

            val iconView = ImageView(ctx).apply {
                tag = ICON_TAG
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setImageDrawable(FloatingController.createEntryIcon(ctx, iconSizeDp, tintColor, tintColor))
            }
            item.addView(iconView, LinearLayout.LayoutParams(iconSizePx, iconSizePx))

            if (hasVisibleLabel && sampleText != null) {
                val labelView = TextView(ctx).apply {
                    tag = LABEL_TAG
                    text = ENTRY_LABEL
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, sampleText.textSize)
                    typeface = sampleText.typeface
                    includeFontPadding = sampleText.includeFontPadding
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

            val itemLp = LinearLayout.LayoutParams(itemWidth, itemHeight).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            container.addView(item, itemLp)
            APPLIED_STATE[toolBar] = stateSig
        } catch (_: Throwable) {
        }
    }

    private class DividerSpec(val widthPx: Int, val heightPx: Int, val color: Int)

    private fun sampleSiblingDivider(ctx: Context, container: LinearLayout, dark: Boolean): DividerSpec {
        val defaultW = UiKit.dp(ctx, 24f)
        val defaultH = Math.max(1, Math.round(UiKit.dpf(ctx, 0.5f)))
        val defaultColor = if (dark) 0x22FFFFFF else 0x14000000
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            if (child.tag == DIVIDER_TAG || child.tag == ENTRY_TAG) continue
            if (child is ViewGroup) continue
            val lp = child.layoutParams ?: continue
            val h = if (lp.height > 0) lp.height else child.height
            if (h in 1..UiKit.dp(ctx, 2f)) {
                val w = if (lp.width > 0) lp.width else defaultW
                val bgColor = (child.background as? ColorDrawable)?.color ?: defaultColor
                return DividerSpec(w, h, bgColor)
            }
        }
        return DividerSpec(defaultW, defaultH, defaultColor)
    }

    private fun resolveGapPx(ctx: Context, layerGroup: LinearLayout): Int {
        val bm = (layerGroup.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
        return if (bm > 0) bm else UiKit.dp(ctx, 6f)
    }

    private fun resolveIconSizePx(ctx: Context, layerGroup: ViewGroup): Int {
        val sampleImg = findFirstImageView(layerGroup)
        val lpW = sampleImg?.layoutParams?.width ?: 0
        if (lpW > 0) return lpW
        val measured = sampleImg?.width ?: 0
        if (measured > 0) return measured
        return UiKit.dp(ctx, 20f)
    }

    private fun isThinDivider(ctx: Context, view: View): Boolean {
        if (view is ViewGroup) return false
        val lpH = view.layoutParams?.height ?: 0
        val h = if (lpH > 0) lpH else view.height
        return h in 1..UiKit.dp(ctx, 2f)
    }

    private fun findLastVisibleNativeChild(container: LinearLayout): View? {
        for (i in container.childCount - 1 downTo 0) {
            val child = container.getChildAt(i)
            if (child.tag == ENTRY_TAG || child.tag == DIVIDER_TAG) continue
            if (child.visibility == View.VISIBLE) return child
        }
        return null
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

    private fun findFirstImageView(root: ViewGroup): ImageView? {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child is ImageView && child.visibility == View.VISIBLE) return child
            if (child is ViewGroup) {
                val found = findFirstImageView(child)
                if (found != null) return found
            }
        }
        return null
    }

    private fun findVisibleTextView(root: ViewGroup): TextView? {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child is TextView && child.visibility == View.VISIBLE) return child
            if (child is ViewGroup) {
                val found = findVisibleTextView(child)
                if (found != null) return found
            }
        }
        return null
    }
}
