package ceui.pixiv.ui.pivision

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import ceui.lisa.R
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.SkeletonBlock
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx

/**
 * 列表/发现页货架点进特辑时的正文局部骨架（`LoadingWithPreview`）：
 * 顶部真实 `item_pivision_hero` 已 0ms 瞬显封面幕布、分类胶囊、日期与主标题（底缘留白 10dp），
 * 本视图紧接其下，按实测 1:1 像素几何衔接：
 * - +4dp 起步的 68.5dp 3 格对称 Bento 卡片（总距标题 14dp，与真实 `metrics_bento` 毫秒零跳动对齐）
 * - +16dp 起步的 4 行编辑导语（含 3dp 主题竖条）+ 28dp「翻译」微胶囊
 * - +22dp 起步的 22dp 作品展陈卡（顶圆角平底画布 + 左上 `01` 毛玻璃序号微标 + 68dp 画师底条）
 */
class PivisionBodySkeletonView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FeedSkeletonView(context, attrs) {

    private val palette = V3Palette.from(context)
    private val surface2Color = context.color(R.color.v3_surface_2)
    private val strokePx: Int = context.hairlinePx()
    private val bentoCard: Drawable = palette.settingsCardBg(context.dpF(20f), strokePx)
    private val artworkCard: Drawable = palette.settingsCardBg(context.dpF(22f), strokePx)
    private val glassBadgeDrawable: Drawable = PivisionArticleV3Helper.pillDrawable(
        context.dpF(999f),
        0x5512111A,
        0x33FFFFFF,
        strokePx,
    )
    private val microPillBg: Drawable = PivisionArticleV3Helper.pillDrawable(
        context.dpF(999f),
        surface2Color,
        0,
        0,
    )
    private val heartCircleBg: Drawable = PivisionArticleV3Helper.pillDrawable(
        context.dpF(999f),
        surface2Color,
        palette.cardHairline,
        strokePx,
    )

    private val hairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.cardHairline }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.alpha50 }
    private val glassInnerBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x52FFFFFF }
    private val avatarRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = palette.alpha50
    }

    private val bentoRect = RectF()
    private val leadRailRect = RectF()
    private val translatePillRect = RectF()
    private val artworkCardRect = RectF()
    private val artworkIndexRect = RectF()
    private val heartCircleRect = RectF()
    private val avatarCenter = FloatArray(2)

    init {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val screenH = resources.displayMetrics.heightPixels
        val desiredH = maxOf(dp(720).toInt(), (screenH - dp(320).toInt()).coerceAtLeast(dp(560).toInt()))
        setMeasuredDimension(w, resolveSize(desiredH, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        // 1. 3 格对称 Bento 卡片 + 2 条竖向 hairline
        if (!bentoRect.isEmpty) {
            bentoCard.setBounds(
                bentoRect.left.toInt(),
                bentoRect.top.toInt(),
                bentoRect.right.toInt(),
                bentoRect.bottom.toInt(),
            )
            bentoCard.draw(canvas)
            val cellW = bentoRect.width() / 3f
            val divH = dp(26)
            val divTop = bentoRect.centerY() - divH / 2f
            val stroke = strokePx.toFloat()
            for (i in 1..2) {
                val x = bentoRect.left + cellW * i
                canvas.drawRect(x, divTop, x + stroke, divTop + divH, hairlinePaint)
            }
        }

        // 2. 编辑导语 3dp 主题竖条 + 翻译微胶囊底
        if (!leadRailRect.isEmpty) {
            val r = leadRailRect.width() / 2f
            canvas.drawRoundRect(leadRailRect, r, r, accentPaint)
        }
        if (!translatePillRect.isEmpty) {
            microPillBg.setBounds(
                translatePillRect.left.toInt(),
                translatePillRect.top.toInt(),
                translatePillRect.right.toInt(),
                translatePillRect.bottom.toInt(),
            )
            microPillBg.draw(canvas)
        }

        // 3. 22dp 作品展陈卡底板 + 收藏心形圆底
        if (!artworkCardRect.isEmpty) {
            artworkCard.setBounds(
                artworkCardRect.left.toInt(),
                artworkCardRect.top.toInt(),
                artworkCardRect.right.toInt(),
                artworkCardRect.bottom.toInt(),
            )
            artworkCard.draw(canvas)
        }
        if (!heartCircleRect.isEmpty) {
            heartCircleBg.setBounds(
                heartCircleRect.left.toInt(),
                heartCircleRect.top.toInt(),
                heartCircleRect.right.toInt(),
                heartCircleRect.bottom.toInt(),
            )
            heartCircleBg.draw(canvas)
        }

        // 4. 扫光骨架块
        super.onDraw(canvas)

        // 5. 压在画布之上的 01 玻璃微标与画师头像描边环
        if (!artworkIndexRect.isEmpty) {
            glassBadgeDrawable.setBounds(
                artworkIndexRect.left.toInt(),
                artworkIndexRect.top.toInt(),
                artworkIndexRect.right.toInt(),
                artworkIndexRect.bottom.toInt(),
            )
            glassBadgeDrawable.draw(canvas)
            canvas.drawRoundRect(
                artworkIndexRect.left + dp(9),
                artworkIndexRect.top + dp(7),
                artworkIndexRect.right - dp(9),
                artworkIndexRect.bottom - dp(7),
                dp(3),
                dp(3),
                glassInnerBarPaint,
            )
        }
        if (avatarCenter[0] > 0f) {
            canvas.drawCircle(avatarCenter[0], avatarCenter[1], dp(20f), avatarRingPaint)
        }
    }

    override fun buildBlocks(w: Float, h: Float, out: MutableList<SkeletonBlock>) {
        bentoRect.setEmpty()
        leadRailRect.setEmpty()
        translatePillRect.setEmpty()
        artworkCardRect.setEmpty()
        artworkIndexRect.setEmpty()
        heartCircleRect.setEmpty()
        avatarCenter[0] = 0f
        avatarCenter[1] = 0f

        val maxCol = dp(720)
        val basePad = dp(18)
        val left = maxOf(basePad, (w - maxCol) / 2f + basePad)
        val right = w - left
        val contentW = right - left
        if (contentW <= dp(120)) return

        // Hero 底缘已有 10dp paddingBottom，这里 +4dp 恰好凑齐真实 14dp 间距
        val bentoTop = dp(4)
        val bentoH = dp(68.5f)
        bentoRect.set(left, bentoTop, right, bentoTop + bentoH)
        val cellW = contentW / 3f
        val numW = minOf(dp(34), cellW * 0.40f)
        val lblW = minOf(dp(46), cellW * 0.52f)
        for (i in 0..2) {
            val cx = left + cellW * i + cellW / 2f
            out.add(block(cx - numW / 2f, bentoTop + dp(15), numW, dp(18), dp(5)))
            out.add(block(cx - lblW / 2f, bentoTop + dp(41), lblW, dp(12), dp(4)))
        }

        // 4 行编辑导语 + 28dp 翻译微胶囊
        val leadTop = bentoRect.bottom + dp(16)
        val leadTextLeft = left + dp(14)
        val leadW = (right - leadTextLeft).coerceAtLeast(dp(80))
        leadRailRect.set(left, leadTop + dp(3), left + dp(3), leadTop + dp(112))
        val lineWidths = floatArrayOf(0.96f, 0.94f, 0.92f, 0.72f)
        lineWidths.forEachIndexed { idx, frac ->
            out.add(block(leadTextLeft, leadTop + dp(4) + idx * dp(28), leadW * frac, dp(14), dp(5)))
        }
        val translateTop = leadTop + dp(126)
        translatePillRect.set(leadTextLeft, translateTop, leadTextLeft + dp(64), translateTop + dp(28))
        out.add(block(leadTextLeft + dp(14), translateTop + dp(9), dp(36), dp(10), dp(4)))

        // 22dp 作品展陈卡（顶圆角平底画布 + 左上 01 微标 + 68dp 底条）
        val cardTop = translatePillRect.bottom + dp(22)
        val imgH = maxOf(dp(340), minOf(contentW * 1.12f, dp(420)))
        val footerH = dp(68)
        artworkCardRect.set(left, cardTop, right, cardTop + imgH + footerH)

        val inset = strokePx.toFloat()
        val imgW = (right - left - inset * 2f).coerceAtLeast(0f)
        val topR = (dp(22) - inset).coerceAtLeast(0f)
        out.add(block(left + inset, cardTop + inset, imgW, imgH - inset, topR))
        out.add(block(left + inset, cardTop + imgH - topR, imgW, topR, 0f))
        artworkIndexRect.set(left + dp(12), cardTop + dp(12), left + dp(46), cardTop + dp(34))

        val footerTop = cardTop + imgH
        val avatarSize = dp(40)
        val avatarX = left + dp(14)
        val avatarY = footerTop + (footerH - avatarSize) / 2f
        out.add(block(avatarX, avatarY, avatarSize, avatarSize, avatarSize / 2f))
        avatarCenter[0] = avatarX + avatarSize / 2f
        avatarCenter[1] = avatarY + avatarSize / 2f

        val infoX = avatarX + avatarSize + dp(10)
        val infoW = (right - infoX - dp(66)).coerceAtLeast(dp(60))
        out.add(block(infoX, footerTop + dp(16), infoW * 0.62f, dp(15), dp(5)))
        out.add(block(infoX, footerTop + dp(39), infoW * 0.36f, dp(12), dp(4)))

        val heartSize = dp(38)
        val heartX = right - dp(11) - heartSize
        val heartY = footerTop + (footerH - heartSize) / 2f
        heartCircleRect.set(heartX, heartY, heartX + heartSize, heartY + heartSize)
        out.add(block(heartX + dp(11), heartY + dp(11), dp(16), dp(16), dp(8)))
    }

    private fun dp(value: Int): Float = value * density
    private fun dp(value: Float): Float = value * density
}
