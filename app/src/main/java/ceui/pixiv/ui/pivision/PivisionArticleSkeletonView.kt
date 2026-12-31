package ceui.pixiv.ui.pivision

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import ceui.lisa.R
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.SkeletonBlock
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx

/**
 * 与 `UserProfileSkeletonView` 同源的 1:1 像素对齐特辑详情骨架视图：
 * 用于深链/无预置信息进入（`LoadingCold`）时的全屏加载占位。
 * 坐标严格按 Pixel 8 实测 `item_pivision_hero.xml` + `item_pivision_artwork_card.xml` 渲染几何对齐：
 * - 232dp 画廊幕布 + 左下 `PIXIVISION` 毛玻璃微标（顶栏按钮由悬浮 Toolbar 直接绘制，不重复叠画）
 * - 204dp 起点 28dp 重叠浮岛纸片
 * - 222..247dp 淡底分类胶囊 + 226..243dp 发布日期
 * - 257..330dp 22sp 双行标题
 * - 344..412dp 3 格对称 Bento 概览卡（含 2 条 1px 竖线）
 * - 428..586dp 4 行编辑导语（含 3dp 主题竖条）+ 28dp「翻译」微胶囊
 * - 604dp 起步 22dp 作品展陈卡（顶圆角平底全出血画布 + 左上 `01` 毛玻璃序号微标 + 68dp 画师底条）
 */
class PivisionArticleSkeletonView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FeedSkeletonView(context, attrs) {

    private val palette = V3Palette.from(context)
    private val bgColor = context.color(R.color.v3_bg)
    private val surface2Color = context.color(R.color.v3_surface_2)
    private val bannerPlaceholder: Drawable = palette.bannerPlaceholder()
    private val topScrim: Drawable? = ContextCompat.getDrawable(context, R.drawable.bg_v3_banner_top_scrim)
    private val bottomScrim: Drawable? = ContextCompat.getDrawable(context, R.drawable.bg_v3_banner_bottom_scrim)
    private val floatingSheet: Drawable = PivisionArticleV3Helper.floatingSheetBackground(context, palette, bgColor)
    private val strokePx: Int = context.hairlinePx()
    private val bentoCard: Drawable = palette.settingsCardBg(context.dpF(20f), strokePx)
    private val artworkCard: Drawable = palette.settingsCardBg(context.dpF(22f), strokePx)
    private val glassBadgeDrawable: Drawable = PivisionArticleV3Helper.pillDrawable(
        context.dpF(999f),
        0x5512111A,
        0x33FFFFFF,
        strokePx,
    )
    private val categoryPillBg: Drawable = PivisionArticleV3Helper.pillDrawable(
        context.dpF(999f),
        palette.alpha15,
        palette.alpha30,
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

    private val pagePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor }
    private val hairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.cardHairline }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.alpha50 }
    private val glassInnerBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x52FFFFFF }
    private val avatarRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = palette.alpha50
    }

    private val brandBadgeRect = RectF()
    private val categoryPillRect = RectF()
    private val bentoRect = RectF()
    private val leadRailRect = RectF()
    private val translatePillRect = RectF()
    private val artworkCardRect = RectF()
    private val artworkIndexRect = RectF()
    private val heartCircleRect = RectF()
    private val avatarCenter = FloatArray(2)

    init {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = true
        isFocusable = false
    }

    fun setStatusBarHeight(@Suppress("UNUSED_PARAMETER") heightPx: Int) {
        // 顶部返回/分享/更多圆钮由悬浮 Toolbar 直接渲染，全屏骨架不再重复绘制避免双层叠灰。
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), pagePaint)

        // 1. 232dp 画廊幕布 + 上下护字渐变 + 左下 PIXIVISION 毛玻璃徽标
        val bannerH = dp(232).toInt()
        bannerPlaceholder.setBounds(0, 0, w, bannerH)
        bannerPlaceholder.draw(canvas)
        topScrim?.let {
            it.setBounds(0, 0, w, dp(96).toInt())
            it.draw(canvas)
        }
        bottomScrim?.let {
            it.setBounds(0, (bannerH - dp(68).toInt()).coerceAtLeast(0), w, bannerH)
            it.draw(canvas)
        }
        if (!brandBadgeRect.isEmpty) {
            glassBadgeDrawable.setBounds(
                brandBadgeRect.left.toInt(),
                brandBadgeRect.top.toInt(),
                brandBadgeRect.right.toInt(),
                brandBadgeRect.bottom.toInt(),
            )
            glassBadgeDrawable.draw(canvas)
            val padX = dp(12)
            val padY = dp(7)
            canvas.drawRoundRect(
                brandBadgeRect.left + padX,
                brandBadgeRect.top + padY,
                brandBadgeRect.right - padX,
                brandBadgeRect.bottom - padY,
                dp(4),
                dp(4),
                glassInnerBarPaint,
            )
        }

        // 2. 204dp 起步的 28dp 重叠浮岛纸片
        val sheetTop = dp(204).toInt()
        floatingSheet.setBounds(0, sheetTop, w, h)
        floatingSheet.draw(canvas)

        // 3. 分类语义胶囊底
        if (!categoryPillRect.isEmpty) {
            categoryPillBg.setBounds(
                categoryPillRect.left.toInt(),
                categoryPillRect.top.toInt(),
                categoryPillRect.right.toInt(),
                categoryPillRect.bottom.toInt(),
            )
            categoryPillBg.draw(canvas)
        }

        // 4. 3 格对称 Bento 卡片 + 2 条竖向 hairline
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

        // 5. 编辑导语左侧 3dp 主题竖条 + 底部「翻译」微胶囊底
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

        // 6. 22dp 作品展陈卡底板 + 收藏心形圆底（画布与头像/标题均由 super.onDraw 统一扫光）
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

        // 7. 闪烁骨架块（FeedSkeletonView GPU 扫光）
        super.onDraw(canvas)

        // 8. 顶层精致细节：压在作品画布之上的 01 玻璃序号微标与画师头像描边环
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
        brandBadgeRect.setEmpty()
        categoryPillRect.setEmpty()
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

        // 幕布左下角 PIXIVISION 毛玻璃徽标（实测 y=170.7..193.9dp, w=88dp）
        brandBadgeRect.set(dp(18), dp(171), dp(18) + dp(88), dp(194))

        val sheetTop = dp(204)

        // Row 1: 分类胶囊（实测 y=222..247dp, w=44dp）+ 发布日期（实测 x=left+54dp, y=226..243dp）
        val catTop = sheetTop + dp(18)
        val catW = dp(44)
        val catH = dp(25)
        categoryPillRect.set(left, catTop, left + catW, catTop + catH)
        out.add(block(left + dp(10), catTop + dp(7), dp(24), dp(11), dp(4)))
        out.add(block(left + catW + dp(10), catTop + dp(5), dp(76), dp(14), dp(5)))

        // Row 2: 22sp 双行特辑标题（实测 y=257..330dp, 两行 24dp + 12dp 间距）
        val titleTop = catTop + catH + dp(10)
        out.add(block(left, titleTop + dp(4), contentW * 0.94f, dp(24), dp(7)))
        out.add(block(left, titleTop + dp(40), contentW * 0.56f, dp(24), dp(7)))

        // Row 3: 3 格对称 Bento 概览卡（实测 y=344..412dp, h=68.5dp）
        val bentoTop = titleTop + dp(86)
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

        // Row 4: 4 行编辑导语（实测 y=428..541dp）+ 「翻译」28dp 微胶囊（实测 y=554..582dp）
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

        // Row 5: 首张 22dp 作品展陈卡（实测 y=604dp 起步，顶圆角平底画布撑满视口下缘）
        val cardTop = translatePillRect.bottom + dp(22)
        if (cardTop < h) {
            val imgH = maxOf(dp(340), minOf(contentW * 1.12f, dp(420)))
            val footerH = dp(68)
            artworkCardRect.set(left, cardTop, right, cardTop + imgH + footerH)

            val inset = strokePx.toFloat()
            val imgW = (right - left - inset * 2f).coerceAtLeast(0f)
            val topR = (dp(22) - inset).coerceAtLeast(0f)
            // feed_skeleton_* 为完全不透明渐变，顶圆角主体 + 底部平直补条零 clipPath 拼出顶圆角平底扫光画布
            out.add(block(left + inset, cardTop + inset, imgW, imgH - inset, topR))
            out.add(block(left + inset, cardTop + imgH - topR, imgW, topR, 0f))
            artworkIndexRect.set(left + dp(12), cardTop + dp(12), left + dp(46), cardTop + dp(34))

            val footerTop = cardTop + imgH
            if (footerTop < h) {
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
        }
    }

    private fun dp(value: Int): Float = value * density
    private fun dp(value: Float): Float = value * density
}
