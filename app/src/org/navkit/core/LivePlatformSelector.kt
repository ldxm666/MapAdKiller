package org.navkit.core

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView

/** Same platform choices and selection semantics in the map panel and the standalone app. */
class LivePlatformSelector(
    context: Context, dark: Boolean, private val accent: Int, onSelect: (Int) -> Unit
) : LinearLayout(context) {
    private val skin = Skin(context, dark)
    private val selectedFill = HyperDesign.alpha(accent, if (dark) 0.14f else 0.10f)

    init {
        orientation = VERTICAL
        val pad = skin.dp(4f)
        setPadding(pad, pad, pad, pad)
        background = skin.solid(if (dark) 0x0DFFFFFF else 0x09000000, 18f)
        for (mode in LiveActivityConfig.MIN_PLATFORM..LiveActivityConfig.MAX_PLATFORM) {
            val row = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = skin.dp(46f)
                setPadding(skin.dp(14f), pad, skin.dp(14f), pad)
                isFocusable = true
                contentDescription = LiveActivityConfig.platformLabel(mode)
                accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = "android.widget.RadioButton"
                        info.isCheckable = true
                        info.isChecked = host.isSelected
                    }
                }
                addView(skin.text(LiveActivityConfig.platformLabel(mode), 15f, Skin.MEDIUM, skin.text),
                    LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(Icon(context, Icon.CHECK, accent), LayoutParams(skin.dp(20f), skin.dp(20f)))
                setOnClickListener { onSelect(mode) }
                UiKit.pressable(this, HyperDesign.PRESS_ROW)
            }
            addView(row, skin.matchWrap())
        }
    }

    fun select(mode: Int) {
        for (i in 0 until childCount) {
            val row = getChildAt(i) as LinearLayout
            val chosen = i == LiveActivityConfig.normalizePlatform(mode)
            row.isSelected = chosen
            row.background = if (chosen) skin.solid(selectedFill, 14f)
                else UiKit.rippleBare(selectedFill, skin.dp(14f).toFloat())
            (row.getChildAt(0) as TextView).setTextColor(if (chosen) accent else skin.text)
            row.getChildAt(1).visibility = if (chosen) View.VISIBLE else View.INVISIBLE
        }
    }

    companion object {
        fun show(context: Context, dark: Boolean, current: Int, onSelect: (Int) -> Unit) {
            val skin = Skin(context, dark)
            val dialog = MotionDialog(context)
            val box = LinearLayout(context).apply {
                orientation = VERTICAL
                background = skin.solid(skin.surface, HyperDesign.R_DIALOG)
                setPadding(skin.dp(18f), skin.dp(22f), skin.dp(18f), skin.dp(10f))
            }
            box.addView(skin.text("实况通知平台", HyperDesign.T_SECTION, Skin.MEDIUM, skin.text),
                skin.matchWrap().apply { leftMargin = skin.dp(8f) })
            val choices = LivePlatformSelector(context, dark, skin.accent) { mode ->
                dialog.dismissAfter(Runnable { onSelect(mode) })
            }
            choices.select(current)
            box.addView(BoundedScrollView(context).apply { addView(choices) },
                skin.matchWrap().apply { topMargin = skin.dp(14f) })
            box.addView(skin.textButton("取消").apply { setOnClickListener { dialog.dismiss() } }, skin.matchWrap())
            dialog.setMotionView(box)
            dialog.show()
        }
    }
}
