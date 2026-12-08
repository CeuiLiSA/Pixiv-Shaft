package ceui.pixiv.ui.recommend

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.widget.TextView
import androidx.annotation.ColorInt
import ceui.lisa.R
import ceui.pixiv.ui.usage.EntitlementSnapshot
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.v3Font
import kotlin.math.roundToInt

/**
 * 行内 `PRO` / `MAX` 品牌微胶囊（供发现页 chip 与榜单筛选条共用）。
 *
 * 字号跟随宿主 `paint.textSize` 等比缩放（0.74x），保证系统 200% 字体放大时与正文比例协调、
 * 不裁切；配色严格复用 [ceui.pixiv.ui.usage.PlanBrand]（蓝 PRO / 金 MAX），日夜双模对比度均 ≥ 4.5:1。
 */
internal class TierBadgeSpan(
    private val label: String,
    private val typeface: Typeface,
    @param:ColorInt private val fillColor: Int,
    @param:ColorInt private val textColor: Int,
    @param:ColorInt private val strokeColor: Int?,
    private val startGapPx: Float,
    private val padHPx: Float,
    private val padVPx: Float,
    private val strokePx: Float,
) : ReplacementSpan() {

    private val rect = RectF()
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun prepareTextPaint(source: Paint) {
        badgePaint.set(source)
        badgePaint.typeface = typeface
        badgePaint.textSize = source.textSize * TEXT_SCALE
        badgePaint.letterSpacing = 0.06f
        badgePaint.style = Paint.Style.FILL
    }

    override fun getSize(
        paint: Paint,
        text: CharSequence?,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?,
    ): Int {
        prepareTextPaint(paint)
        val textWidth = badgePaint.measureText(label)
        return (startGapPx + textWidth + padHPx * 2f).roundToInt()
    }

    override fun draw(
        canvas: Canvas,
        text: CharSequence?,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint,
    ) {
        prepareTextPaint(paint)
        val textWidth = badgePaint.measureText(label)
        val badgeFm = badgePaint.fontMetrics
        val badgeTextHeight = badgeFm.descent - badgeFm.ascent
        val pillHeight = badgeTextHeight + padVPx * 2f
        val pillWidth = textWidth + padHPx * 2f

        val hostFm = paint.fontMetrics
        val centerY = y + (hostFm.ascent + hostFm.descent) / 2f
        val left = x + startGapPx
        val pillTop = centerY - pillHeight / 2f
        rect.set(left, pillTop, left + pillWidth, pillTop + pillHeight)
        val radius = pillHeight / 2f

        badgePaint.style = Paint.Style.FILL
        badgePaint.color = fillColor
        canvas.drawRoundRect(rect, radius, radius, badgePaint)

        if (strokeColor != null && strokePx > 0f) {
            badgePaint.style = Paint.Style.STROKE
            badgePaint.strokeWidth = strokePx
            badgePaint.color = strokeColor
            val half = strokePx / 2f
            rect.inset(half, half)
            canvas.drawRoundRect(rect, radius, radius, badgePaint)
            badgePaint.style = Paint.Style.FILL
        }

        badgePaint.color = textColor
        val baseline = centerY - (badgeFm.ascent + badgeFm.descent) / 2f
        canvas.drawText(label, left + padHPx, baseline, badgePaint)
    }

    companion object {
        private const val TEXT_SCALE = 0.74f

        fun create(
            context: Context,
            tier: MembershipTier,
            unlocked: Boolean,
        ): TierBadgeSpan? {
            val label = tier.badgeLabel ?: return null
            val brand = tier.brand ?: return null
            val isDark = V3Palette.from(context).isDark
            return TierBadgeSpan(
                label = label,
                typeface = context.v3Font(700),
                fillColor = if (unlocked) brand.tonalBadgeFill(isDark) else brand.solidFill,
                textColor = if (unlocked) brand.text(isDark) else Color.WHITE,
                strokeColor = if (unlocked) brand.tonalBadgeStroke(isDark) else null,
                startGapPx = context.dpF(6f),
                padHPx = context.dpF(5.5f),
                padVPx = context.dpF(1.8f),
                strokePx = context.dpF(0.75f).coerceAtLeast(1f),
            )
        }
    }
}

/**
 * 发现页 chip 权益微标渲染器（Java 友好静态入口）。
 *
 * - 远端关闭门控或免费榜：还原纯文案，无角标；
 * - 未解锁付费榜：实心品牌微胶囊（蓝 PRO / 金 MAX），一眼区分档位；
 * - 已解锁付费榜：浅底描边微胶囊，确认属于当前方案权益但不再抢戏。
 */
object RankChipBadges {

    @JvmStatic
    fun apply(
        chip: TextView,
        baseLabel: CharSequence,
        requiredTier: MembershipTier,
        snapshot: EntitlementSnapshot,
    ) {
        val ctx = chip.context
        if (requiredTier == MembershipTier.FREE || !snapshot.rankGateEnabled) {
            chip.text = baseLabel
            chip.contentDescription = baseLabel
            return
        }
        val unlocked = snapshot.hasRankAccess(requiredTier)
        val span = TierBadgeSpan.create(ctx, requiredTier, unlocked)
        if (span == null) {
            chip.text = baseLabel
            chip.contentDescription = baseLabel
            return
        }
        chip.text = SpannableStringBuilder(baseLabel).apply {
            val start = length
            append(' ')
            setSpan(span, start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val tierName = requiredTier.badgeLabel.orEmpty()
        chip.contentDescription = if (unlocked) {
            ctx.getString(R.string.rank_chip_a11y_unlocked, baseLabel, tierName)
        } else {
            ctx.getString(R.string.rank_chip_a11y_locked, baseLabel, tierName)
        }
    }

    /** 榜单年份/月份选择条：未解锁时在末尾附一枚实心 PRO/MAX 胶囊提示，已解锁保持干净纯文本。 */
    @JvmStatic
    fun formatSelectorLabel(
        context: Context,
        baseText: CharSequence,
        requiredTier: MembershipTier,
        unlocked: Boolean,
    ): CharSequence {
        if (unlocked || requiredTier == MembershipTier.FREE) return baseText
        val span = TierBadgeSpan.create(context, requiredTier, unlocked = false) ?: return baseText
        return SpannableStringBuilder(baseText).apply {
            val start = length
            append(' ')
            setSpan(span, start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}
