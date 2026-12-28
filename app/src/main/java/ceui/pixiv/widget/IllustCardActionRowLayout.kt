package ceui.pixiv.widget

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import kotlin.math.max

/**
 * 瀑布流卡片右下角操作行的轻量容器（替代 `FlexboxLayout`）：
 * 等价实现 `flexWrap="wrap" + justifyContent="flex_end" + alignItems="flex_end"`，
 * 零堆内存分配（不建 `FlexLine` / `FlexboxHelper` / 样式属性表），
 * 在典型单按钮场景（99% 卡片只显示收藏爱心）走 O(1) 单趟快路径。
 */
class IllustCardActionRowLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ViewGroup(context, attrs, defStyleAttr) {

    override fun generateDefaultLayoutParams(): LayoutParams =
        MarginLayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    override fun generateLayoutParams(attrs: AttributeSet?): LayoutParams =
        MarginLayoutParams(context, attrs)

    override fun generateLayoutParams(p: LayoutParams?): LayoutParams =
        if (p is MarginLayoutParams) MarginLayoutParams(p) else MarginLayoutParams(p)

    override fun checkLayoutParams(p: LayoutParams?): Boolean = p is MarginLayoutParams

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val count = childCount
        val padH = paddingLeft + paddingRight
        val padV = paddingTop + paddingBottom
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val maxAvailWidth = if (widthMode == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE
        } else {
            (MeasureSpec.getSize(widthMeasureSpec) - padH).coerceAtLeast(0)
        }

        var lineWidth = 0
        var lineHeight = 0
        var totalWidth = 0
        var totalHeight = 0
        var hasVisible = false

        for (i in 0 until count) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            hasVisible = true
            measureChildWithMargins(child, widthMeasureSpec, 0, heightMeasureSpec, 0)
            val lp = child.layoutParams as MarginLayoutParams
            val childW = child.measuredWidth + startMarginOf(lp) + endMarginOf(lp)
            val childH = child.measuredHeight + lp.topMargin + lp.bottomMargin

            if (lineWidth > 0 && lineWidth + childW > maxAvailWidth) {
                totalWidth = max(totalWidth, lineWidth)
                totalHeight += lineHeight
                lineWidth = childW
                lineHeight = childH
            } else {
                lineWidth += childW
                lineHeight = max(lineHeight, childH)
            }
        }

        if (hasVisible) {
            totalWidth = max(totalWidth, lineWidth)
            totalHeight += lineHeight
        }

        setMeasuredDimension(
            resolveSize(totalWidth + padH, widthMeasureSpec),
            resolveSize(totalHeight + padV, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val count = childCount
        if (count == 0) return
        val parentWidth = r - l
        val availWidth = (parentWidth - paddingLeft - paddingRight).coerceAtLeast(0)
        val isRtl = layoutDirection == LAYOUT_DIRECTION_RTL

        var lineStartIndex = 0
        var lineTop = paddingTop
        while (lineStartIndex < count) {
            while (lineStartIndex < count && getChildAt(lineStartIndex).visibility == View.GONE) {
                lineStartIndex++
            }
            if (lineStartIndex >= count) break

            var lineWidth = 0
            var lineHeight = 0
            var lineEndIndex = lineStartIndex
            while (lineEndIndex < count) {
                val child = getChildAt(lineEndIndex)
                if (child.visibility == View.GONE) {
                    lineEndIndex++
                    continue
                }
                val lp = child.layoutParams as MarginLayoutParams
                val childW = child.measuredWidth + startMarginOf(lp) + endMarginOf(lp)
                val childH = child.measuredHeight + lp.topMargin + lp.bottomMargin
                if (lineWidth > 0 && lineWidth + childW > availWidth) {
                    break
                }
                lineWidth += childW
                lineHeight = max(lineHeight, childH)
                lineEndIndex++
            }

            if (isRtl) {
                // flex-end in RTL aligns the packed row against paddingLeft, placing children R->L.
                var x = paddingLeft + lineWidth
                for (i in lineStartIndex until lineEndIndex) {
                    val child = getChildAt(i)
                    if (child.visibility == View.GONE) continue
                    val lp = child.layoutParams as MarginLayoutParams
                    val childRight = x - startMarginOf(lp)
                    val childLeft = childRight - child.measuredWidth
                    val childBottom = lineTop + lineHeight - lp.bottomMargin
                    val childTop = childBottom - child.measuredHeight
                    child.layout(childLeft, childTop, childRight, childBottom)
                    x = childLeft - endMarginOf(lp)
                }
            } else {
                // flex-end in LTR aligns the packed row against the right edge, bottom-aligned.
                var x = parentWidth - paddingRight - lineWidth
                for (i in lineStartIndex until lineEndIndex) {
                    val child = getChildAt(i)
                    if (child.visibility == View.GONE) continue
                    val lp = child.layoutParams as MarginLayoutParams
                    val childLeft = x + startMarginOf(lp)
                    val childRight = childLeft + child.measuredWidth
                    val childBottom = lineTop + lineHeight - lp.bottomMargin
                    val childTop = childBottom - child.measuredHeight
                    child.layout(childLeft, childTop, childRight, childBottom)
                    x = childRight + endMarginOf(lp)
                }
            }

            lineTop += lineHeight
            lineStartIndex = lineEndIndex
        }
    }

    private fun startMarginOf(lp: MarginLayoutParams): Int =
        if (lp.isMarginRelative) lp.marginStart else lp.leftMargin

    private fun endMarginOf(lp: MarginLayoutParams): Int =
        if (lp.isMarginRelative) lp.marginEnd else lp.rightMargin
}
