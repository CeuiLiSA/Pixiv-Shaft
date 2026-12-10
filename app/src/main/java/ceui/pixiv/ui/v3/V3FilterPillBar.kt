package ceui.pixiv.ui.v3

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.doOnLayout
import ceui.lisa.R
import ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font

/**
 * V3 页内单选筛选胶囊条（对齐 `CommunityNotificationFragment` 互动通知筛选条规范）：
 * - 全圆胶囊（999dp）、34dp 可见高度 + 上下各 7dp 透明沿组成 48dp 触控热区；
 * - 未选：`alpha08` 底 + `alpha15` 描边 + `v3_text_2` 500 字重；
 * - 选中：`alpha20` 底 + `alpha30` 描边 + `textAccent` 600 字重（不挂前置对勾）；
 * - 满宽横滑无裁边渐隐，底部配通栏 1px `hairline_divider`；宽屏（> 720dp）左右留白与 720dp 内容列对齐。
 */
internal class V3FilterPillBar(
    context: Context,
    labels: List<CharSequence>,
    showDivider: Boolean = true,
    onSelect: (Int) -> Unit,
) : LinearLayout(context) {

    private val palette = V3Palette.from(context)
    private val idleTextColor = context.color(R.color.v3_text_2)
    private val insetY = context.dp(7)
    private val basePadX = context.dp(16)
    private val padY = context.dp(6)
    private val maxColumnWidth = context.dp(720)
    private var selectedIndex = -1
    private var laidOut = false

    private val strip = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val scroller = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        clipToPadding = false
        setPadding(basePadX, padY, basePadX, padY)
        addView(strip, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    private val divider = View(context).apply {
        setBackgroundResource(R.drawable.hairline_divider)
    }

    private val chips: List<TextView>

    init {
        orientation = VERTICAL
        addView(scroller, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (showDivider) {
            addView(divider, LayoutParams(LayoutParams.MATCH_PARENT, 1))
        }

        chips = labels.mapIndexed { index, text ->
            buildChip(text).also { chip ->
                chip.setOnClickListener {
                    if (index != selectedIndex) {
                        WitHaptics.selection(it)
                    }
                    onSelect(index)
                }
                strip.addView(
                    chip,
                    LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        if (index > 0) marginStart = context.dp(8)
                    },
                )
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0) return
        val edge = maxOf(basePadX, (w - maxColumnWidth) / 2 + basePadX)
        if (scroller.paddingStart != edge || scroller.paddingEnd != edge) {
            scroller.setPaddingRelative(edge, padY, edge, padY)
        }
    }

    fun select(index: Int) {
        if (index !in chips.indices) return
        val changed = selectedIndex != index
        selectedIndex = index
        chips.forEachIndexed { i, chip ->
            applyChipStyle(chip, selected = i == index)
        }
        if (changed) {
            revealInScroll(chips[index])
        }
    }

    private fun buildChip(text: CharSequence): TextView = context.label(text, 13f, 500, idleTextColor).apply {
        fontFeatureSettings = "tnum"
        gravity = Gravity.CENTER
        isSingleLine = true
        minHeight = context.dp(48)
        setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(6))
        isClickable = true
        isFocusable = true
        pressScale()
        applyChipStyle(this, selected = false)
    }

    private fun applyChipStyle(chip: TextView, selected: Boolean) {
        val pillBg = if (selected) {
            shape(context.dpF(999f), palette.alpha20, palette.alpha30, context.hairlinePx())
        } else {
            shape(context.dpF(999f), palette.alpha08, palette.alpha15, context.hairlinePx())
        }
        chip.isSelected = selected
        chip.typeface = context.v3Font(if (selected) 600 else 500)
        chip.setTextColor(if (selected) palette.textAccent else idleTextColor)
        chip.background = ZeroPaddingInsetDrawable(pillBg, 0, insetY, 0, insetY)
    }

    private fun revealInScroll(chip: TextView) {
        chip.doOnLayout {
            val contentWidth = scroller.width - scroller.paddingLeft - scroller.paddingRight
            if (contentWidth <= 0) return@doOnLayout
            val target = when {
                chip.left < scroller.scrollX -> chip.left
                chip.right > scroller.scrollX + contentWidth -> chip.right - contentWidth
                else -> null
            }?.coerceAtLeast(0)
            if (target != null) {
                if (laidOut) scroller.smoothScrollTo(target, 0) else scroller.scrollTo(target, 0)
            }
            laidOut = true
        }
    }
}
