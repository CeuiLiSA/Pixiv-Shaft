package ceui.pixiv.ui.artlist

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import android.view.View
import ceui.lisa.R
import ceui.lisa.utils.DensityUtil
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.SkeletonBlock
import ceui.pixiv.ui.common.IllustListLayout
import ceui.pixiv.ui.common.appendJustifiedSkeletonBlocks
import ceui.pixiv.ui.common.justifiedColumnsFor
import ceui.pixiv.witstudio.theme.color

internal class ArtlistDetailSkeletonView(
    context: Context,
    private val tab: ArtlistDetailTab,
    private val layout: IllustListLayout,
    private val baseColumns: Int,
) : FeedSkeletonView(context) {
    private val page = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.color(R.color.v3_bg) }
    private val surface = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.color(R.color.v3_surface_1) }
    private val curator = RectF()
    private val note = RectF()
    private var toolbarHeight = 0
    private var sheetTop = 0f

    init {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun applyTopToolbarHeight(height: Int) {
        if (toolbarHeight == height) return
        toolbarHeight = height
        rebuildBlocks()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val corner = dp(ARTLIST_SHEET_CORNER_DP)
        canvas.drawRect(0f, 0f, width.toFloat(), sheetTop + corner, surface)
        canvas.drawRoundRect(0f, sheetTop, width.toFloat(), height + corner, corner, corner, page)
        if (!curator.isEmpty) canvas.drawRoundRect(curator, dp(18), dp(18), surface)
        if (!note.isEmpty) canvas.drawRoundRect(note, dp(18), dp(18), surface)
        super.onDraw(canvas)
    }

    override fun buildBlocks(w: Float, h: Float, out: MutableList<SkeletonBlock>) {
        val contentWidth = minOf(w, dp(ARTLIST_CONTENT_MAX_WIDTH_DP))
        curator.setEmpty()
        note.setEmpty()
        sheetTop = 0f
        val left = (w - contentWidth) / 2f + dp(16)
        val right = w - left
        val heroTop = toolbarHeight + dp(ARTLIST_HERO_TOP_GAP_DP)
        val titleLeft = left + dp(110)
        val titleWidth = right - titleLeft
        if (titleWidth < dp(56)) return

        // The square cover sits 8dp down in the 104dp deck. The metadata column can grow past it.
        out.add(block(left + dp(12), heroTop, dp(72), dp(96), dp(20)))
        out.add(block(left, heroTop + dp(8), dp(96), dp(96), dp(20)))
        val titleTop = heroTop + dp(4)
        val titleHeight = lineHeight(20f)
        val handleTop = titleTop + titleHeight + dp(8)
        val handleHeight = lineHeight(11f) + dp(8)
        val handleWidth = minOf(dp(86), titleWidth * 0.45f)
        val metricsTop = handleTop + handleHeight + dp(4)
        val metricsHeight = maxOf(dp(48), lineHeight(13f))
        out.add(block(titleLeft, titleTop + dp(2), titleWidth * 0.68f, titleHeight - dp(4), dp(5)))
        out.add(block(titleLeft, handleTop, handleWidth, handleHeight, handleHeight / 2f))
        out.add(block(
            titleLeft + handleWidth + dp(8), handleTop + (handleHeight - dp(10)) / 2,
            (titleWidth - handleWidth - dp(8)) * 0.72f, dp(10), dp(4),
        ))
        out.add(block(titleLeft, metricsTop + (metricsHeight - dp(12)) / 2, titleWidth - dp(54), dp(12), dp(4)))
        out.add(block(right - dp(44), metricsTop + (metricsHeight - dp(40)) / 2, dp(40), dp(40), dp(20)))

        val curatorTop = maxOf(heroTop + dp(104), metricsTop + metricsHeight) + dp(14)
        val curatorHeight = maxOf(dp(54), lineHeight(13.5f) + lineHeight(11.5f) + dp(18))
        val curatorMid = curatorTop + curatorHeight / 2
        curator.set(left, curatorTop, right, curatorTop + curatorHeight)
        out.add(block(left + dp(12), curatorMid - dp(18), dp(36), dp(36), dp(18)))
        out.add(block(left + dp(58), curatorMid - dp(14), (right - left) * 0.28f, dp(12), dp(4)))
        out.add(block(left + dp(58), curatorMid + dp(4), (right - left) * 0.36f, dp(9), dp(4)))
        out.add(block(right - dp(70), curatorMid - dp(10), dp(46), dp(20), dp(10)))

        sheetTop = curator.bottom + dp(ARTLIST_HERO_BOTTOM_GAP_DP)
        val tabsHeight = dp(54)
        val tabsWidth = minOf(dp(228), (right - left) - dp(76))
        val tabStep = tabsWidth / ArtlistDetailTab.entries.size
        val tabTop = sheetTop + (tabsHeight - dp(16)) / 2 + dp(3)
        for (entry in ArtlistDetailTab.entries) {
            val x = left + dp(2) + entry.ordinal * tabStep
            out.add(block(x, tabTop, tabStep - dp(16), dp(16), dp(6)))
            if (entry == tab) {
                out.add(block(x + dp(3), sheetTop + tabsHeight - dp(3), tabStep - dp(22), dp(3), dp(2)))
            }
        }
        if (tab == ArtlistDetailTab.WORKS) {
            out.add(block(right - dp(74), sheetTop + dp(14), dp(78), dp(32), dp(16)))
            val gridTop = buildWorksHeader(left, right, sheetTop + tabsHeight + dp(14), out)
            if (gridTop < h) buildGrid(w, h, gridTop, out)
        }
    }

    private fun buildWorksHeader(left: Float, right: Float, top: Float, out: MutableList<SkeletonBlock>): Float {
        val width = right - left
        val noteHeight = lineHeight(14f) + dp(24)
        note.set(left, top, right, top + noteHeight)
        out.add(block(left + dp(14), top + dp(12), dp(3), noteHeight - dp(24), dp(2)))
        out.add(block(left + dp(28), top + (noteHeight - dp(12)) / 2, (width - dp(42)) * 0.86f, dp(12), dp(4)))

        val sectionHeight = maxOf(dp(48), lineHeight(15.5f))
        val artistsTop = note.bottom + dp(10)
        sectionTitle(left, artistsTop, sectionHeight, dp(114), out)
        out.add(block(right - dp(40), artistsTop + (sectionHeight - dp(12)) / 2, dp(36), dp(12), dp(4)))
        val avatarsTop = artistsTop + sectionHeight + dp(11)
        for (index in 0..2) {
            val x = left + dp(6 + index * 76)
            if (x + dp(54) > right) break
            out.add(block(x, avatarsTop, dp(54), dp(54), dp(27)))
            out.add(block(x + dp(5), avatarsTop + dp(61), dp(44), dp(10), dp(4)))
        }

        val tagsTop = avatarsTop + dp(76) + lineHeight(11.5f)
        sectionTitle(left, tagsTop, sectionHeight, dp(82), out)
        out.add(block(right - dp(40), tagsTop + (sectionHeight - dp(12)) / 2, dp(36), dp(12), dp(4)))
        val tagsHeight = maxOf(dp(48), lineHeight(12.5f) + dp(12))
        val tagsRowTop = tagsTop + sectionHeight + dp(2)
        pills(left, right, tagsRowTop + dp(8), tagsHeight - dp(16), intArrayOf(104, 72, 138), out)

        val worksTop = tagsRowTop + tagsHeight + dp(10)
        val worksHeight = maxOf(dp(20), lineHeight(11.5f) + dp(4), lineHeight(15.5f))
        sectionTitle(left, worksTop, worksHeight, dp(120), out)
        val filterTop = worksTop + worksHeight + dp(4)
        val filterHeight = maxOf(dp(44), lineHeight(12.5f) + dp(10))
        pills(left, right, filterTop + dp(6), filterHeight - dp(12), intArrayOf(50, 78, 64), out)
        return filterTop + filterHeight + dp(12)
    }

    private fun sectionTitle(left: Float, top: Float, height: Float, width: Float, out: MutableList<SkeletonBlock>) {
        val center = top + height / 2
        out.add(block(left, center - dp(8.5f), dp(4), dp(17), dp(2)))
        out.add(block(left + dp(13), center - dp(7), width, dp(14), dp(5)))
    }

    private fun pills(left: Float, right: Float, top: Float, height: Float, widths: IntArray, out: MutableList<SkeletonBlock>) {
        var x = left
        for (width in widths) {
            if (x >= right) break
            val pillWidth = minOf(dp(width), right - x)
            out.add(block(x, top, pillWidth, height, height / 2))
            x += pillWidth + dp(8)
        }
    }

    private fun buildGrid(w: Float, h: Float, top: Float, out: MutableList<SkeletonBlock>) {
        val space = DensityUtil.dp2px(8f)
        val corner = dp(8)
        if (layout == IllustListLayout.JUSTIFIED) {
            appendJustifiedSkeletonBlocks(w, h, top, baseColumns, space, corner, out)
            return
        }
        val columns = if (layout == IllustListLayout.SINGLE_COLUMN) 1
        else justifiedColumnsFor(resources, w.toInt(), baseColumns)
        val spanWidth = w.toInt() / columns
        val half = space / 2
        for (column in 0 until columns) {
            val leading = if (column == 0) space else half
            val trailing = if (column == columns - 1) space else half
            val tileWidth = (spanWidth - leading - trailing).toFloat()
            if (tileWidth <= 0f) continue
            val x = (column * spanWidth + leading).toFloat()
            var y = top
            var sample = column
            while (y < h) {
                val ratio = if (layout == IllustListLayout.GRID) 1f else WORK_HEIGHT_RATIOS[sample % WORK_HEIGHT_RATIOS.size]
                val tileHeight = tileWidth * ratio
                out.add(block(x, y, tileWidth, tileHeight, corner))
                y += tileHeight + space
                sample += columns
            }
        }
    }

    private fun dp(value: Int) = value * density
    private fun dp(value: Float) = value * density
    private fun lineHeight(sp: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics) * 1.35f

    private companion object {
        val WORK_HEIGHT_RATIOS = floatArrayOf(0.78f, 0.72f, 1.28f, 0.92f, 1.08f, 1.44f)
    }
}
