package ceui.pixiv.ui.novel

import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.utils.Settings
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.widget.WitLiquidGlassLayout
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import ceui.pixiv.witstudio.widget.WitLiquidGlassView
import ceui.pixiv.witstudio.widget.WitScrollEdgeBlurView

/**
 * 小说详情页（[NovelTextFragment]）与小说系列详情页（[NovelSeriesFragment]）共用的顶部渐进模糊控制器。
 *
 * 视觉参数与交互节奏对齐插画 V3 一级详情页（`ArtworkV3Fragment` 无顶栏信息栏形态）：
 * 首屏静止在顶时 `alpha = 0`（零离屏采样开销），向下滚动在 40dp 行程内平滑渐显，
 * 保护高度为 `statusBarTop + 16dp` + `20dp` 羽化尾，分屏下窗等无状态栏场景自动隐藏。
 */
internal class NovelTopScrollEdgeController(
    private val host: WitLiquidGlassLayout,
    private val edge: WitScrollEdgeBlurView,
    private val listView: RecyclerView,
    private val settings: () -> Settings?,
) {
    private var statusBarTopPx: Int = 0

    fun syncQuality() {
        val quality = WitLiquidGlassQuality.fromOrdinal(settings()?.liquidGlassQuality ?: 0)
        host.quality = quality
        edge.quality = quality
    }

    fun syncAnchor(statusBarTopPx: Int = this.statusBarTopPx) {
        this.statusBarTopPx = statusBarTopPx
        val ctx = edge.context
        val anchor = novelTopScrollEdgeAnchorPx(
            statusBarTopPx = statusBarTopPx,
            extraAnchorPx = ctx.dp(EXTRA_ANCHOR_DP),
        )
        if (anchor <= 0) {
            val wasVisible = edge.isVisible
            edge.isVisible = false
            if (wasVisible) {
                host.invalidate()
            }
            return
        }
        val wasVisible = edge.isVisible
        edge.isVisible = true
        edge.tone = WitLiquidGlassView.Tone.THEME
        edge.scrimColor = ctx.color(R.color.v3_bg)
        edge.anchorHeightPx = anchor
        syncAlpha()
        if (!wasVisible && edge.alpha > 0f) {
            host.invalidate()
        }
    }

    fun syncAlpha() {
        if (!edge.isVisible) return
        val fadeRangePx = edge.context.dp(FADE_RANGE_DP).coerceAtLeast(1)
        val scrolledPx = computeScrolledFromTop(listView, fadeRangePx)
        val targetAlpha = novelTopScrollEdgeAlpha(scrolledPx, fadeRangePx)
        val wasZero = edge.alpha <= 0f
        val hitBoundary = (targetAlpha == 0f && edge.alpha != 0f) || (targetAlpha == 1f && edge.alpha != 1f)
        if (hitBoundary || kotlin.math.abs(edge.alpha - targetAlpha) > ALPHA_EPSILON) {
            edge.alpha = targetAlpha
            if (wasZero != (targetAlpha <= 0f)) {
                (edge.parent as? View)?.invalidate()
            }
        }
    }

    private fun computeScrolledFromTop(rv: RecyclerView, maxNeededPx: Int): Int {
        if (maxNeededPx <= 0 || !rv.canScrollVertically(-1)) return 0
        val lm = rv.layoutManager ?: return 0
        val child0 = lm.findViewByPosition(0) ?: return maxNeededPx
        val topMargin = (child0.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
        val firstStart = lm.getDecoratedTop(child0) - topMargin
        val scrolled = (lm.paddingTop - firstStart).coerceAtLeast(0)
        return scrolled.coerceAtMost(maxNeededPx)
    }

    companion object {
        /** 状态栏下方的缓冲高度（对齐插画 V3 一级详情页无顶栏形态的 +16dp）。 */
        private const val EXTRA_ANCHOR_DP = 16

        /** 列表上滚这么多之后顶部渐进模糊完全显现（对齐插画 V3 一级详情页的 40dp）。 */
        private const val FADE_RANGE_DP = 40

        private const val ALPHA_EPSILON = 0.004f
    }
}
