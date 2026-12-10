package ceui.pixiv.ui.common

import android.content.Context
import android.graphics.Color
import android.widget.TextView
import ceui.lisa.R
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font

/**
 * 把 [ceui.pixiv.feeds.FeedFragment] 的空态/错误态两个 TextView 刷成 V3 样式。
 *
 * feeds 模块刻意不认识主题（见 feeds/build.gradle 的依赖注释），所以这段样式只能落在宿主侧，
 * 由每个页面在 onViewCreated 里调一次。
 *
 * @param horizontalPaddingDp 动作按钮的左右内边距。多数页面 20，货架类列表窄一些用 22。
 */
fun styleFeedStateViews(
    ctx: Context,
    stateText: TextView,
    stateAction: TextView,
    horizontalPaddingDp: Int = 20,
) {
    val palette = V3Palette.from(ctx)
    stateText.apply {
        typeface = ctx.v3Font(400)
        textSize = 14f
        setTextColor(ctx.color(R.color.v3_text_2))
        lineHeightRatio(1.6f)
    }
    stateAction.apply {
        typeface = ctx.v3Font(600)
        textSize = 14f
        setTextColor(palette.onPrimary)
        background = ctx.ripple(palette.pillPrimary(999f), shape(999f, Color.WHITE))
        minHeight = ctx.dp(48)
        val pad = ctx.dp(horizontalPaddingDp)
        setPadding(pad, ctx.dp(10), pad, ctx.dp(10))
        pressScale()
    }
}
