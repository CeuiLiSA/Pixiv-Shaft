package ceui.pixiv.widget

import android.appwidget.AppWidgetManager
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 桌面小组件封面位图的尺寸计算（#1504）。
 *
 * 旧实现有两个叠加问题，在高 DPI 竖屏桌面（如 MIUI 14 五列网格）上
 * 把封面压成正方形位图，再被布局的 fitXY 拉满竖长单元格，画面与
 * 预绘制圆角一起纵向拉伸：
 * 1. 宽度读了 OPTION_APPWIDGET_MAX_WIDTH——那是横屏宽度，竖屏宽度
 *    是 OPTION_APPWIDGET_MIN_WIDTH，竖屏高度是 OPTION_APPWIDGET_MAX_HEIGHT；
 * 2. 宽、高各自独立 coerceIn 截断，高 DPI 下两轴同时触顶即成 1:1。
 *
 * 这里统一按竖屏真实尺寸取宽高比，再对 (宽, 高) 等比缩放封顶长边，
 * 像素上限（IPC 预算）不变，比例不再被破坏。布局侧配合 centerCrop，
 * 桌面缩放未触发重渲染时也只裁剪、不拉伸。
 */
internal object WidgetCoverSize {

    /**
     * 小组件在竖屏下的实际尺寸（dp）。
     *
     * API 31+ 优先 OPTION_APPWIDGET_SIZES（启动器给出的精确尺寸列表，
     * 同时含竖屏与横屏）；否则用 MIN_WIDTH × MAX_HEIGHT 这一竖屏组合。
     * 启动器没报尺寸时回退 [defaultWidthDp] × [defaultHeightDp]。
     */
    fun portraitSizeDp(
        opts: Bundle,
        defaultWidthDp: Int,
        defaultHeightDp: Int,
    ): Pair<Float, Float> {
        val sizesDp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION")
            opts.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                ?.map { it.width to it.height }
                .orEmpty()
        } else {
            emptyList()
        }
        return selectPortraitSizeDp(
            sizesDp = sizesDp,
            minWidthDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0),
            maxHeightDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0),
            defaultWidthDp = defaultWidthDp,
            defaultHeightDp = defaultHeightDp,
        )
    }

    /** [portraitSizeDp] 的纯逻辑部分，单独拆出便于单测。 */
    fun selectPortraitSizeDp(
        sizesDp: List<Pair<Float, Float>>,
        minWidthDp: Int,
        maxHeightDp: Int,
        defaultWidthDp: Int,
        defaultHeightDp: Int,
    ): Pair<Float, Float> {
        val valid = sizesDp.filter { it.first > 0f && it.second > 0f }
        if (valid.isNotEmpty()) {
            // 竖屏宽度即 OPTION_APPWIDGET_MIN_WIDTH，取宽度最接近它的一项；
            // 启动器没报 MIN_WIDTH 时取宽度最小的一项（竖屏屏宽比横屏窄）。
            return if (minWidthDp > 0) {
                valid.minByOrNull { abs(it.first - minWidthDp) }!!
            } else {
                valid.minByOrNull { it.first }!!
            }
        }
        val widthDp = if (minWidthDp > 0) minWidthDp.toFloat() else defaultWidthDp.toFloat()
        val heightDp = if (maxHeightDp > 0) maxHeightDp.toFloat() else defaultHeightDp.toFloat()
        return widthDp to heightDp
    }

    /**
     * 把 (宽, 高) 等比缩放到长边落在 [minLongerSidePx, maxLongerSidePx] 内。
     *
     * 长边封顶保证单张位图字节数不超过旧实现的上限（IPC 预算不变）；
     * 长边保底沿用旧实现的清晰度下限。宽高比全程不变。
     */
    fun fitWithinLongerSide(
        widthPx: Float,
        heightPx: Float,
        minLongerSidePx: Int,
        maxLongerSidePx: Int,
    ): Pair<Int, Int> {
        val width = widthPx.coerceAtLeast(1f)
        val height = heightPx.coerceAtLeast(1f)
        val longer = max(width, height)
        val scale = longer.coerceIn(minLongerSidePx.toFloat(), maxLongerSidePx.toFloat()) / longer
        return (width * scale).roundToInt().coerceAtLeast(1) to
            (height * scale).roundToInt().coerceAtLeast(1)
    }
}
