package ceui.pixiv.ui.navigation.drawer

import android.content.Context
import android.util.AttributeSet
import android.widget.LinearLayout
import ceui.pixiv.witstudio.theme.dp

/**
 * 抽屉容器：配合 XML 的 `layout_width="match_parent"` 让 `DrawerLayout` 的 64dp 最小留白真正生效
 * （写死 dp 时 `ViewGroup.getChildMeasureSpec` 会直接忽略 `mMinDrawerMargin`），同时在常见大屏与
 * 平板上将抽屉宽度封顶到 [MAX_WIDTH_DP]。横屏起始侧有挖孔时补足挖孔宽度，仍受 `DrawerLayout` 给出的上限约束。
 */
class DrawerSheetLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    var startCutoutPx: Int = 0
        set(value) {
            val coerced = value.coerceAtLeast(0)
            if (field == coerced) return
            field = coerced
            requestLayout()
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val mode = MeasureSpec.getMode(widthMeasureSpec)
        val available = MeasureSpec.getSize(widthMeasureSpec)
        val cap = context.dp(MAX_WIDTH_DP) + startCutoutPx
        val clamped = if (mode != MeasureSpec.UNSPECIFIED && available > cap) {
            MeasureSpec.makeMeasureSpec(cap, MeasureSpec.EXACTLY)
        } else {
            widthMeasureSpec
        }
        super.onMeasure(clamped, heightMeasureSpec)
    }

    companion object {
        const val MAX_WIDTH_DP = 296
    }
}
