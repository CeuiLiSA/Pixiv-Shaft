package ceui.pixiv.ui.pivision

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import java.net.URI
import java.util.Locale

internal data class PivisionSemanticPillPalette(
    @ColorInt val fill: Int,
    @ColorInt val stroke: Int,
    @ColorInt val text: Int,
)

/**
 * 与 `UserProfileV3Helper` 同源的 V3「画廊浮岛 · Editorial Bento」纯逻辑与视觉辅助：
 * 负责 3 格对称 Bento 指标编排、WCAG AA (>= 4.5:1) 日夜双模分类徽标配色、
 * 28dp 顶圆角重叠浮岛背景、竖条强调分节头与日期/序号格式化。
 */
internal object PivisionArticleV3Helper {

    private val PAIRED_DASH_SUBTITLE_REGEX = Regex(
        """^(.*)(?:^|\s+|(?<=[^A-Za-z0-9\s]))[-－–—]\s*(.+?)\s*[-－–—]$""",
    )

    /**
     * 展示层标题规范化：Pixivision 官方标题常采用「主标题 -副标题 -」命名，
     * 将成对的短线副标题转为更整洁的中点分隔「主标题 · 副标题」，不影响原始模型数据。
     */
    fun formatDisplayTitle(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val match = PAIRED_DASH_SUBTITLE_REGEX.matchEntire(trimmed) ?: return trimmed
        val main = match.groupValues[1].trim()
        val sub = match.groupValues[2].trim()
        if (sub.isEmpty()) return trimmed
        return if (main.isEmpty()) sub else "$main · $sub"
    }

    fun formatArtworkIndex(ordinalIndex: Int): String =
        String.format(Locale.US, "%02d", ordinalIndex.coerceAtLeast(1))

    fun formatDisplayDate(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val datePart = trimmed.take(10)
        return datePart.replace('-', '.')
    }

    fun extractHostHint(rawUrl: String): String {
        if (rawUrl.isBlank()) return ""
        return runCatching {
            val uri = URI(rawUrl.trim())
            val host = uri.host?.removePrefix("www.") ?: ""
            val path = uri.path?.trimEnd('/') ?: ""
            when {
                host.isBlank() -> rawUrl.removePrefix("https://").removePrefix("http://").trimEnd('/')
                path.isNotBlank() && path.length <= 28 -> "$host$path"
                else -> host
            }
        }.getOrElse {
            rawUrl.removePrefix("https://").removePrefix("http://").trimEnd('/')
        }
    }

    /**
     * 构筑对称 3 格 Editorial Bento 概览指标条：
     * - 含插画/漫画收录作品时：收录作品 | 参与画师 | 预计阅读（或标签）
     * - 纯编辑图文/访谈/专题页时：图文配图 | 相关特辑 | 预计阅读
     */
    fun buildBentoMetrics(detail: PivisionArticleDetail): List<PivisionBentoMetric> {
        val worksCount = detail.artworkBlocks.size
        val artistsCount = detail.distinctArtistCount
        val readMinutes = detail.estimatedReadMinutes.coerceAtLeast(1)
        val relatedCount = detail.relatedSections.sumOf { it.articles.size } +
            detail.blocks.count { it is PivisionBlock.EmbeddedArticle }
        val tagsCount = detail.tags.size

        return if (worksCount > 0) {
            listOf(
                PivisionBentoMetric(PivisionBentoMetricKind.WORKS, worksCount),
                PivisionBentoMetric(
                    if (artistsCount > 0) PivisionBentoMetricKind.ARTISTS else PivisionBentoMetricKind.TAGS,
                    if (artistsCount > 0) artistsCount else tagsCount,
                ),
                PivisionBentoMetric(PivisionBentoMetricKind.READ_MINUTES, readMinutes),
            )
        } else {
            val firstMetric = if (detail.editorialImageCount > 0) {
                PivisionBentoMetric(PivisionBentoMetricKind.IMAGES, detail.editorialImageCount)
            } else {
                PivisionBentoMetric(PivisionBentoMetricKind.TAGS, tagsCount)
            }
            val secondMetric = if (relatedCount > 0) {
                PivisionBentoMetric(PivisionBentoMetricKind.RELATED, relatedCount)
            } else {
                PivisionBentoMetric(PivisionBentoMetricKind.TAGS, tagsCount)
            }
            listOf(
                firstMetric,
                secondMetric,
                PivisionBentoMetric(PivisionBentoMetricKind.READ_MINUTES, readMinutes),
            )
        }
    }

    /**
     * 分类语义徽标配色（日夜双模合成对比度均严格满足 WCAG AA >= 4.5:1）。
     */
    fun categoryPillPalette(categorySlug: String?, isDark: Boolean): PivisionSemanticPillPalette =
        when (categorySlug?.trim()?.lowercase(Locale.US)) {
            "illust", "illustration", "spotlight" -> if (isDark) {
                PivisionSemanticPillPalette(
                    fill = 0x2E4EA8FF,
                    stroke = 0x4A4EA8FF,
                    text = 0xFFA2D5FF.toInt(),
                )
            } else {
                PivisionSemanticPillPalette(
                    fill = 0xFFE3F2FF.toInt(),
                    stroke = 0xFFBCDDFB.toInt(),
                    text = 0xFF0057A3.toInt(),
                )
            }
            "manga" -> if (isDark) {
                PivisionSemanticPillPalette(
                    fill = 0x2E2DD4A8,
                    stroke = 0x4A2DD4A8,
                    text = 0xFF8FF2D5.toInt(),
                )
            } else {
                PivisionSemanticPillPalette(
                    fill = 0xFFE6F5EE.toInt(),
                    stroke = 0xFFBAE2CE.toInt(),
                    text = 0xFF176944.toInt(),
                )
            }
            "inspiration", "tutorial", "howto" -> if (isDark) {
                PivisionSemanticPillPalette(
                    fill = 0x2EFFC845,
                    stroke = 0x4AFFC845,
                    text = 0xFFFFE291.toInt(),
                )
            } else {
                PivisionSemanticPillPalette(
                    fill = 0xFFFFF4D6.toInt(),
                    stroke = 0xFFEBD292.toInt(),
                    text = 0xFF7A5000.toInt(),
                )
            }
            "interview", "news", "event" -> if (isDark) {
                PivisionSemanticPillPalette(
                    fill = 0x2EF472B6,
                    stroke = 0x4AF472B6,
                    text = 0xFFFFB8DC.toInt(),
                )
            } else {
                PivisionSemanticPillPalette(
                    fill = 0xFFFCE9F3.toInt(),
                    stroke = 0xFFF5C2DC.toInt(),
                    text = 0xFF9D1C5B.toInt(),
                )
            }
            else -> if (isDark) {
                PivisionSemanticPillPalette(
                    fill = 0x2EA78BFA,
                    stroke = 0x4AA78BFA,
                    text = 0xFFD9CCFF.toInt(),
                )
            } else {
                PivisionSemanticPillPalette(
                    fill = 0xFFEEE8FF.toInt(),
                    stroke = 0xFFD5C8FA.toInt(),
                    text = 0xFF4B32A3.toInt(),
                )
            }
        }

    fun pillDrawable(
        radiusPx: Float,
        @ColorInt fill: Int,
        @ColorInt stroke: Int,
        strokePx: Int,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(fill)
        if (strokePx > 0 && Color.alpha(stroke) > 0) {
            setStroke(strokePx, stroke)
        }
    }

    /**
     * 与 `UserActivityV3` 一致的 28dp 顶圆角重叠浮岛纸片背景：
     * 底部承接 `v3_bg`，顶缘铺柔和主题环境晕染与 1px hairline 弧线。
     */
    fun floatingSheetBackground(
        context: Context,
        palette: V3Palette,
        @ColorInt bgColor: Int,
    ): LayerDrawable {
        val topR = context.dpF(28f)
        val radii = floatArrayOf(topR, topR, topR, topR, 0f, 0f, 0f, 0f)
        val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = radii
            setColor(bgColor)
        }
        val tintTop = ColorUtils.compositeColors(
            V3Palette.withAlpha(palette.primary, if (palette.isDark) 0.08f else 0.06f),
            bgColor,
        )
        val wash = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(tintTop, ColorUtils.setAlphaComponent(bgColor, 0)),
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = radii
        }
        val border = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = radii
            setColor(Color.TRANSPARENT)
            setStroke(context.hairlinePx(), palette.cardHairline)
        }
        return LayerDrawable(arrayOf(base, wash, border)).apply {
            setLayerInset(2, -context.hairlinePx(), 0, -context.hairlinePx(), -context.hairlinePx())
        }
    }

    /** 3.5dp × 14dp 主题竖条分节强调标（同 UserV3InfoFragment）。 */
    fun sectionAccentBar(context: Context, palette: V3Palette): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dpF(999f)
            setColor(palette.textAccent)
        }

    /** 17/17/17/7 非对称圆角类别图标容器（遵循 docs/v3-design-philosophy.md）。 */
    fun asymmetricIconContainer(context: Context, palette: V3Palette): GradientDrawable {
        val r = context.dpF(17f)
        val rSmall = context.dpF(7f)
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(r, r, r, r, rSmall, rSmall, r, r)
            setColor(palette.alpha15)
            setStroke(context.hairlinePx(), palette.alpha30)
        }
    }
}
