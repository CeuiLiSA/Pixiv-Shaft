package ceui.pixiv.ui.comic.reader

/**
 * 漫画阅读器「圈选翻译」纯坐标映射器：
 * - 在横翻（单页可见）与条漫（多页同屏可见）两种布局下，找出与选框重叠面积最大的目标页；
 * - 将选框裁剪并转换到该页图片 View 的局部坐标系；
 * - 将内容坐标归一化为 `[0, 1]` 矩形交给 OCR 流水线。
 */
internal object ComicManualSelectionMapper {

    data class RectBounds(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)
    }

    data class PageCandidate(
        val pageIndex: Int,
        /** 该页图片 View 在圈选层坐标系下的边界矩形。 */
        val boundsInOverlay: RectBounds,
    )

    data class MatchedSelection(
        val pageIndex: Int,
        /** 裁剪后的选框在命中页图片 View 局部坐标系下的矩形。 */
        val localRect: RectBounds,
    )

    fun resolveTargetPage(
        selection: RectBounds,
        candidates: List<PageCandidate>,
        minSizePx: Float,
    ): MatchedSelection? {
        var best: MatchedSelection? = null
        var bestArea = 0f
        for (candidate in candidates) {
            val bounds = candidate.boundsInOverlay
            val interLeft = maxOf(selection.left, bounds.left)
            val interTop = maxOf(selection.top, bounds.top)
            val interRight = minOf(selection.right, bounds.right)
            val interBottom = minOf(selection.bottom, bounds.bottom)
            val width = interRight - interLeft
            val height = interBottom - interTop
            if (width <= 0f || height <= 0f) continue
            val area = width * height
            if (area > bestArea) {
                bestArea = area
                best = MatchedSelection(
                    pageIndex = candidate.pageIndex,
                    localRect = RectBounds(
                        left = interLeft - bounds.left,
                        top = interTop - bounds.top,
                        right = interRight - bounds.left,
                        bottom = interBottom - bounds.top,
                    ),
                )
            }
        }
        val matched = best ?: return null
        if (matched.localRect.width < minSizePx || matched.localRect.height < minSizePx) {
            return null
        }
        return matched
    }

    fun normalizeContentRect(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        contentWidth: Int,
        contentHeight: Int,
    ): RectBounds? {
        if (contentWidth <= 0 || contentHeight <= 0) return null
        val left = (minOf(x1, x2) / contentWidth).coerceIn(0f, 1f)
        val top = (minOf(y1, y2) / contentHeight).coerceIn(0f, 1f)
        val right = (maxOf(x1, x2) / contentWidth).coerceIn(0f, 1f)
        val bottom = (maxOf(y1, y2) / contentHeight).coerceIn(0f, 1f)
        if (right <= left || bottom <= top) return null
        return RectBounds(left, top, right, bottom)
    }
}
