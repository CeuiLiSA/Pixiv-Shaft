package ceui.pixiv.chat.ui

import kotlin.math.roundToInt

internal data class ChatPhotoCell(val x: Int, val y: Int, val width: Int, val height: Int)

internal enum class ChatPhotoCropMode {
    /** Standard full-bleed center crop (0px letterbox / pillarbox). */
    CENTER_CROP,

    /** Top-aligned full-bleed crop for ultra-tall scrolling screenshots (keeps header legible). */
    TOP_CROP,
}

internal data class ChatPhotoSingleSpec(
    val width: Int,
    val height: Int,
    val cropMode: ChatPhotoCropMode,
    val isLongImage: Boolean,
)

/**
 * WeChat / QQ style single-photo bubble geometry:
 * - Normal photos & phone screenshots (`minW/maxH <= aspect <= maxW/minH`) size strictly to the
 *   image's real aspect ratio so the bubble hugs the photo edge-to-edge with zero crop and zero dead bars.
 * - Ultra-tall scrolling screenshots (`aspect < minW/maxH`) clamp to a sleek `minW × maxH` card
 *   with [ChatPhotoCropMode.TOP_CROP] and a `长图` badge.
 * - Ultra-wide panoramas (`aspect > maxW/minH`) clamp to `maxW × minH` with
 *   [ChatPhotoCropMode.CENTER_CROP] and a `长图` badge.
 */
internal fun layoutSingleChatPhoto(
    maxWidth: Int,
    maxHeight: Int,
    minWidth: Int,
    minHeight: Int,
    aspect: Float,
): ChatPhotoSingleSpec {
    val safeMaxW = maxWidth.coerceAtLeast(1)
    val safeMaxH = maxHeight.coerceAtLeast(1)
    val safeMinW = minWidth.coerceIn(1, safeMaxW)
    val safeMinH = minHeight.coerceIn(1, safeMaxH)
    val safeAspect = if (aspect.isFinite() && aspect > 0.01f) aspect else 1f

    val boxBreakRatio = safeMaxW.toFloat() / safeMaxH.toFloat()
    val width: Int
    val height: Int
    if (safeAspect >= boxBreakRatio) {
        width = safeMaxW
        height = (safeMaxW / safeAspect).roundToInt().coerceIn(safeMinH, safeMaxH)
    } else {
        height = safeMaxH
        width = (safeMaxH * safeAspect).roundToInt().coerceIn(safeMinW, safeMaxW)
    }

    val renderedRatio = width.toFloat() / height.toFloat()
    val isUltraTall = safeAspect < renderedRatio * LONG_TALL_THRESHOLD
    val isUltraWide = safeAspect > renderedRatio * LONG_WIDE_THRESHOLD
    return ChatPhotoSingleSpec(
        width = width,
        height = height,
        cropMode = if (isUltraTall) ChatPhotoCropMode.TOP_CROP else ChatPhotoCropMode.CENTER_CROP,
        isLongImage = isUltraTall || isUltraWide,
    )
}

internal fun layoutChatPhotoAlbum(
    width: Int,
    spacing: Int,
    minimumTileSize: Int,
    aspects: List<Float>,
    maxSingleHeight: Int = (width * 1.24f).roundToInt(),
    minSingleWidth: Int = maxOf(minimumTileSize, (width * 0.50f).roundToInt()),
    minSingleHeight: Int = maxOf(minimumTileSize, (width * 0.42f).roundToInt()),
): List<ChatPhotoCell> {
    if (width <= 0 || aspects.isEmpty()) return emptyList()
    if (aspects.size == 1) {
        val single = layoutSingleChatPhoto(
            maxWidth = width,
            maxHeight = maxSingleHeight.coerceAtLeast(minimumTileSize),
            minWidth = minSingleWidth,
            minHeight = minSingleHeight,
            aspect = aspects[0],
        )
        return listOf(ChatPhotoCell(0, 0, single.width, single.height))
    }

    val ratios = aspects.map { it.coerceIn(0.52f, 2.2f) }
    val gap = spacing.coerceAtMost((width - minOf(width, 3)) / 2)
    if (ratios.size == 3 && ratios[0] < 1f && width >= 3) {
        val side = width - gap
        val stacked = 1f / ratios[1] + 1f / ratios[2]
        val min = minimumTileSize.coerceAtMost(side / 2)
        val minLeft = maxOf(min, (side * 0.34f).roundToInt())
        val maxLeft = minOf(side - min, (side * 0.64f).roundToInt())
        val left = ((side * stacked + gap) * ratios[0] / (1 + stacked * ratios[0]))
            .roundToInt().coerceIn(minLeft, maxLeft)
        val right = side - left
        val height = (left / ratios[0]).roundToInt().coerceAtLeast(gap + 2)
        val minHeight = minimumTileSize.coerceIn(1, (height - gap) / 2)
        val top = ((height - gap) / ratios[1] / stacked).roundToInt().coerceIn(minHeight, height - gap - minHeight)
        return listOf(
            ChatPhotoCell(0, 0, left, height),
            ChatPhotoCell(left + gap, 0, right, top),
            ChatPhotoCell(left + gap, top + gap, right, height - gap - top),
        )
    }

    val candidates = when (ratios.size) {
        2 -> listOf(listOf(2))
        3 -> listOf(listOf(1, 2))
        4 -> listOf(listOf(2, 2))
        5 -> listOf(listOf(2, 3), listOf(3, 2))
        6 -> listOf(listOf(3, 3))
        7 -> listOf(listOf(3, 2, 2), listOf(2, 3, 2), listOf(2, 2, 3))
        8 -> listOf(listOf(2, 3, 3), listOf(3, 2, 3), listOf(3, 3, 2))
        else -> listOf(listOf(3, 3, 3))
    }
    val rowSizes = candidates.minBy { sizes ->
        var index = 0
        val heights = sizes.map { size ->
            val height = (width - gap * (size - 1)) / ratios.subList(index, index + size).sum()
            index += size
            height
        }
        heights.max() - heights.min()
    }
    val result = ArrayList<ChatPhotoCell>(ratios.size)
    var index = 0
    var top = 0
    for (size in rowSizes) {
        val row = ratios.subList(index, index + size)
        val available = width - gap * (size - 1)
        val sum = row.sum()
        val min = minimumTileSize.coerceAtMost(available / size)
        // Give landscape rows in a mosaic more room without stretching their contents.
        val rowMinimum = if (size > 1) (available * 0.8f / size).roundToInt() else 0
        val naturalHeight = available / sum
        val preferredHeight = if (ratios.size == 2) maxOf(naturalHeight * 1.18f, available * 0.55f) else naturalHeight
        val height = preferredHeight.roundToInt().coerceIn(maxOf(1, min, rowMinimum), (width * 1.65f).toInt())
        var offset = 0
        var weight = 0f
        for ((column, ratio) in row.withIndex()) {
            weight += ratio
            val remaining = row.lastIndex - column
            val end = if (remaining == 0) {
                available
            } else {
                (available * weight / sum).roundToInt().coerceIn(offset + min, available - min * remaining)
            }
            result += ChatPhotoCell(offset + gap * column, top, end - offset, height)
            offset = end
        }
        index += size
        top += height + gap
    }
    return result
}

private const val LONG_TALL_THRESHOLD = 0.90f
private const val LONG_WIDE_THRESHOLD = 1.12f
