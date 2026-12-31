package ceui.lisa.activities

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import ceui.lisa.R
import ceui.lisa.utils.DensityUtil
import ceui.lisa.utils.SystemBarMetrics
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.SkeletonBlock
import ceui.pixiv.ui.common.IllustListLayout
import ceui.pixiv.ui.common.appendJustifiedSkeletonBlocks
import ceui.pixiv.ui.common.justifiedColumnsFor
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx

/**
 * 方案 A「画廊浮岛 · Editorial Bento」首屏 1:1 像素对齐骨架视图：
 * 各区块坐标严格按真实 `activity_user_v3.xml` + `UserV3WorkTabFragment` 实测布局对齐
 * （含右上角毛玻璃双圆钮、196dp 画廊幕布、170dp 起点 28dp 浮岛、72dp 头像、44dp 主题浅底关注胶囊与
 * 描边私信/文件夹卡钮、334..400dp 4 格 Bento 卡片、411..499dp 简介与外链快条、509..555dp 下划线 Tab、
 * 555..625dp 紧凑 24dp 双行标签流，以及 633dp 起步的 8dp 圆角自适应瀑布流/网格）。
 */
class UserProfileSkeletonView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FeedSkeletonView(context, attrs) {

    private val palette = V3Palette.from(context)
    private val bgColor = context.color(R.color.v3_bg)
    private val bannerPlaceholder: Drawable = palette.bannerPlaceholder()
    private val topScrim: Drawable? = ContextCompat.getDrawable(context, R.drawable.bg_v3_banner_top_scrim)
    private val bottomScrim: Drawable? = ContextCompat.getDrawable(context, R.drawable.bg_v3_banner_bottom_scrim)
    private val floatingSheet: Drawable = UserProfileV3Helper.floatingSheetBackground(context, palette, bgColor)
    private val strokePx: Int = context.hairlinePx()
    private val bentoCard: Drawable = palette.settingsCardBg(context.dpF(20f), strokePx)
    private val iconCardBg: Drawable = palette.settingsCardBg(context.dpF(14f), strokePx)
    private val socialCardBg: Drawable = palette.settingsCardBg(context.dpF(9f), strokePx)
    private val followTintBg: Drawable = UserProfileV3Helper.pillDrawable(
        context.dpF(999f),
        palette.alpha15,
        palette.alpha30,
        strokePx,
    )
    private val topGlassPill: Drawable = UserProfileV3Helper.pillDrawable(
        context.dpF(999f),
        0x5512111A,
        0x30FFFFFF,
        strokePx,
    )

    private val pagePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor }
    private val hairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.cardHairline }
    private val indicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.textAccent }
    private val avatarRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = palette.alpha50
    }

    private val topRightPills = ArrayList<RectF>(2)
    private val followRect = RectF()
    private val iconCardRects = ArrayList<RectF>(2)
    private val socialCardRects = ArrayList<RectF>(2)
    private val bentoRect = RectF()
    private val avatarCenter = FloatArray(2)
    private val indicatorRect = RectF()
    private var tabDividerY = 0f
    private var statusBarHeightPx = runCatching { SystemBarMetrics.statusBarHeight(context) }.getOrDefault(0)
    private var isSelfProfile = false

    init {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = true
        isFocusable = false
    }

    fun setSelfProfile(isSelf: Boolean) {
        if (isSelfProfile == isSelf) return
        isSelfProfile = isSelf
        rebuildBlocks()
        invalidate()
    }

    fun setStatusBarHeight(heightPx: Int) {
        val clamped = heightPx.coerceAtLeast(0)
        if (statusBarHeightPx == clamped) return
        statusBarHeightPx = clamped
        rebuildBlocks()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        // 1. Page base + 196dp Banner stage
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), pagePaint)
        val bannerH = dp(196).toInt()
        bannerPlaceholder.setBounds(0, 0, w, bannerH)
        bannerPlaceholder.draw(canvas)
        topScrim?.let {
            it.setBounds(0, 0, w, dp(96).toInt())
            it.draw(canvas)
        }
        bottomScrim?.let {
            it.setBounds(0, (bannerH - dp(56).toInt()).coerceAtLeast(0), w, bannerH)
            it.draw(canvas)
        }

        // Top-right glass action placeholders matching search_tag_action + more_action
        for (rect in topRightPills) {
            topGlassPill.setBounds(
                rect.left.toInt(),
                rect.top.toInt(),
                rect.right.toInt(),
                rect.bottom.toInt(),
            )
            topGlassPill.draw(canvas)
        }

        // 2. 28dp Overlapping floating identity sheet (starts at 170dp)
        val sheetTop = dp(170).toInt()
        floatingSheet.setBounds(0, sheetTop, w, h)
        floatingSheet.draw(canvas)

        // 3. Soft primary-tinted Follow capsule & bordered Mail / Folder icon cards
        if (!followRect.isEmpty) {
            followTintBg.setBounds(
                followRect.left.toInt(),
                followRect.top.toInt(),
                followRect.right.toInt(),
                followRect.bottom.toInt(),
            )
            followTintBg.draw(canvas)
        }
        for (rect in iconCardRects) {
            iconCardBg.setBounds(
                rect.left.toInt(),
                rect.top.toInt(),
                rect.right.toInt(),
                rect.bottom.toInt(),
            )
            iconCardBg.draw(canvas)
        }

        // 4. Recessed 4-cell Bento card surface + 3 vertical hairlines
        if (!bentoRect.isEmpty) {
            bentoCard.setBounds(
                bentoRect.left.toInt(),
                bentoRect.top.toInt(),
                bentoRect.right.toInt(),
                bentoRect.bottom.toInt(),
            )
            bentoCard.draw(canvas)
            val cellW = bentoRect.width() / 4f
            val divH = dp(26)
            val divTop = bentoRect.centerY() - divH / 2f
            val stroke = strokePx.toFloat()
            for (i in 1..3) {
                val x = bentoRect.left + cellW * i
                canvas.drawRect(x, divTop, x + stroke, divTop + divH, hairlinePaint)
            }
        }

        // 5. Bordered quick social icon tiles
        for (rect in socialCardRects) {
            socialCardBg.setBounds(
                rect.left.toInt(),
                rect.top.toInt(),
                rect.right.toInt(),
                rect.bottom.toInt(),
            )
            socialCardBg.draw(canvas)
        }

        // 6. Subtle avatar ring + active tab indicator + tab bottom hairline
        if (avatarCenter[0] > 0f) {
            canvas.drawCircle(avatarCenter[0], avatarCenter[1], dp(36.75f), avatarRingPaint)
        }
        if (!indicatorRect.isEmpty) {
            val r = indicatorRect.height() * 0.5f
            canvas.drawRoundRect(indicatorRect, r, r, indicatorPaint)
        }
        if (tabDividerY > 0f) {
            canvas.drawRect(0f, tabDividerY, w.toFloat(), tabDividerY + strokePx.toFloat(), hairlinePaint)
        }

        // 7. Shimmer blocks drawn on top via FeedSkeletonView GPU LinearGradient
        super.onDraw(canvas)
    }

    override fun buildBlocks(w: Float, h: Float, out: MutableList<SkeletonBlock>) {
        topRightPills.clear()
        followRect.setEmpty()
        iconCardRects.clear()
        socialCardRects.clear()
        bentoRect.setEmpty()
        indicatorRect.setEmpty()
        avatarCenter[0] = 0f
        avatarCenter[1] = 0f
        tabDividerY = 0f

        // Top-right 38dp glass circles aligned identically with toolbar (paddingHorizontal=8dp, 48dp touch frames)
        val toolbarCenterY = statusBarHeightPx + dp(26)
        val pillR = dp(19)
        val moreCx = w - dp(8) - dp(24)
        val searchCx = moreCx - dp(48)
        topRightPills.add(RectF(searchCx - pillR, toolbarCenterY - pillR, searchCx + pillR, toolbarCenterY + pillR))
        topRightPills.add(RectF(moreCx - pillR, toolbarCenterY - pillR, moreCx + pillR, toolbarCenterY + pillR))

        val maxCol = dp(720)
        val basePad = dp(18)
        val left = maxOf(basePad, (w - maxCol) / 2f + basePad)
        val right = w - left
        val contentW = right - left
        if (contentW <= dp(120)) return

        val sheetTop = dp(170)

        // Row 1: 72dp circle avatar (centered in 78dp slot at sheetTop+16dp) + display name + @handle + UID pill
        val avatarTop = sheetTop + dp(19)
        val avatarLeft = left + dp(3)
        val avatarSize = dp(72)
        out.add(block(avatarLeft, avatarTop, avatarSize, avatarSize, avatarSize / 2f))
        avatarCenter[0] = avatarLeft + avatarSize / 2f
        avatarCenter[1] = avatarTop + avatarSize / 2f

        val textLeft = left + dp(92)
        val textAvail = (right - textLeft).coerceAtLeast(dp(80))
        val nameTop = sheetTop + dp(30) // matches real user_name optical cap-height (dp 195.8..228.2)
        out.add(block(textLeft, nameTop, minOf(dp(132), textAvail * 0.56f), dp(23), dp(7)))

        val uidTop = sheetTop + dp(62.5f) // matches real uid_copy_pill (dp 232.4..253.7)
        val handleW = minOf(dp(82), textAvail * 0.38f)
        out.add(block(textLeft, uidTop + dp(3), handleW, dp(14), dp(5)))
        val uidLeft = textLeft + handleW + dp(7)
        val uidAvail = (right - uidLeft).coerceAtLeast(0f)
        if (uidAvail >= dp(56)) {
            out.add(block(uidLeft, uidTop, minOf(dp(92), uidAvail), dp(21), dp(8)))
        }

        // Row 2: Action row (dp 275.8..320.0 -> sheetTop+106dp, height 44dp)
        val actionTop = sheetTop + dp(106)
        val btnH = dp(44)
        if (isSelfProfile) {
            followRect.set(left, actionTop, right, actionTop + btnH)
            out.add(block(left + contentW * 0.32f, actionTop + dp(15), contentW * 0.36f, dp(14), dp(5)))
        } else {
            val sqSize = dp(44)
            // Exact alignment with msg_btn_wrap(48dp, marginStart=6dp) + folder_btn_wrap(48dp, marginStart=4dp)
            val followRight = (right - dp(106)).coerceAtLeast(left + dp(100))
            followRect.set(left, actionTop, followRight, actionTop + btnH)
            val followCenter = (left + followRight) / 2f
            out.add(block(followCenter - dp(24), actionTop + dp(15), dp(48), dp(14), dp(6)))

            val msgLeft = right - dp(98)
            val folderLeft = right - dp(46)
            iconCardRects.add(RectF(msgLeft, actionTop, msgLeft + sqSize, actionTop + sqSize))
            iconCardRects.add(RectF(folderLeft, actionTop, folderLeft + sqSize, actionTop + sqSize))
            out.add(block(msgLeft + dp(13), actionTop + dp(13), dp(18), dp(18), dp(5)))
            out.add(block(folderLeft + dp(13), actionTop + dp(13), dp(18), dp(18), dp(5)))
        }

        // Row 3: 4-cell symmetric Bento metrics card (dp 334.1..400.0 -> sheetTop+164dp, height 66dp)
        val bentoTop = sheetTop + dp(164)
        val bentoH = dp(66)
        bentoRect.set(left, bentoTop, right, bentoTop + bentoH)
        val cellW = contentW / 4f
        val numW = minOf(dp(34), cellW * 0.48f)
        val lblW = minOf(dp(26), cellW * 0.40f)
        for (i in 0..3) {
            val cx = left + cellW * i + cellW / 2f
            out.add(block(cx - numW / 2f, bentoTop + dp(15), numW, dp(16), dp(5)))
            out.add(block(cx - lblW / 2f, bentoTop + dp(39), lblW, dp(11), dp(4)))
        }

        // Row 4: Bio preview + micro pills + social icon tiles (matches real 411..499dp)
        val bioTop = bentoRect.bottom + dp(15)
        out.add(block(left, bioTop, contentW * 0.78f, dp(13), dp(5)))
        out.add(block(left, bioTop + dp(21), contentW * 0.46f, dp(12), dp(5)))

        val toolTop = bentoRect.bottom + dp(66.5f) // matches real header_bio_toolbar visual pills (dp 466.5..494.5)
        out.add(block(left, toolTop, dp(45), dp(28), dp(14)))
        out.add(block(left + dp(51), toolTop, dp(64), dp(28), dp(14)))

        val socialSize = dp(28)
        val social1Left = right - dp(31)
        val social2Left = social1Left - dp(34)
        socialCardRects.add(RectF(social1Left, toolTop, social1Left + socialSize, toolTop + socialSize))
        socialCardRects.add(RectF(social2Left, toolTop, social2Left + socialSize, toolTop + socialSize))
        out.add(block(social1Left + dp(7), toolTop + dp(7), dp(14), dp(14), dp(4)))
        out.add(block(social2Left + dp(7), toolTop + dp(7), dp(14), dp(14), dp(4)))

        // Row 5: Editorial underline Tab bar (exact dp 508.6..554.7 -> sheetTop+338.5dp, height 46dp)
        val tabsTop = sheetTop + dp(338.5f)
        val tabsH = dp(46)
        tabDividerY = tabsTop + tabsH
        val tabWidths = floatArrayOf(dp(74), dp(46), dp(64))
        var tabX = (left - dp(6)).coerceAtLeast(dp(12))
        tabWidths.forEachIndexed { idx, tw ->
            if (tabX + tw <= right) {
                val ty = tabsTop + (tabsH - dp(15)) / 2f
                out.add(block(tabX, ty, tw, dp(15), dp(6)))
                if (idx == 0) {
                    indicatorRect.set(tabX, tabDividerY - dp(4), tabX + tw, tabDividerY - dp(1))
                }
                tabX += tw + dp(24)
            }
        }

        // Row 6: Compact 2-row V3TagFlowView filter strip (exact dp 555..625, 24dp delicate pills, paddingStart=20dp)
        val tagStartX = maxOf(dp(20), left + dp(2))
        val tagRight = w - tagStartX
        val tagH = dp(24)
        val tagGap = dp(7)
        val tagRow1Top = tabDividerY + dp(9)
        val row1Widths = floatArrayOf(dp(46), dp(54), dp(64), dp(60), dp(74))
        var tx = tagStartX
        for (tw in row1Widths) {
            if (tx + tw > tagRight) break
            out.add(block(tx, tagRow1Top, tw, tagH, tagH / 2f))
            tx += tw + tagGap
        }
        val tagRow2Top = tagRow1Top + tagH + dp(7)
        val row2Widths = floatArrayOf(dp(68), dp(72), dp(58), dp(76))
        tx = tagStartX
        for (tw in row2Widths) {
            if (tx + tw > tagRight) break
            out.add(block(tx, tagRow2Top, tw, tagH, tagH / 2f))
            tx += tw + tagGap
        }

        // Row 7: Adaptive artwork waterfall grid matching UserIllustFeedFragment (starts ~633dp, 8dp corner radius)
        val gridTop = tabDividerY + dp(78)
        if (gridTop < h) {
            buildWorkGridBlocks(w, h, gridTop, out)
        }
    }

    private fun buildWorkGridBlocks(w: Float, h: Float, startTop: Float, out: MutableList<SkeletonBlock>) {
        val layout = runCatching { IllustListLayout.current() }.getOrDefault(IllustListLayout.MASONRY)
        val baseColumns = runCatching { Shaft.sSettings.lineCount.coerceAtLeast(2) }.getOrDefault(2)
        val space = DensityUtil.dp2px(8f).coerceAtLeast(dp(8).toInt())
        val corner = dp(8)
        if (layout == IllustListLayout.JUSTIFIED) {
            appendJustifiedSkeletonBlocks(w, h, startTop, baseColumns, space, corner, out)
            return
        }
        val columns = if (layout == IllustListLayout.SINGLE_COLUMN) {
            1
        } else {
            justifiedColumnsFor(resources, w.toInt(), baseColumns)
        }
        val spanWidth = w / columns
        val half = space / 2f
        for (col in 0 until columns) {
            val leading = if (col == 0) space.toFloat() else half
            val trailing = if (col == columns - 1) space.toFloat() else half
            val tileW = (spanWidth - leading - trailing).coerceAtLeast(0f)
            if (tileW <= 0f) continue
            val x = col * spanWidth + leading
            var y = startTop
            var idx = col
            while (y < h) {
                val ratio = if (layout == IllustListLayout.GRID) {
                    1f
                } else {
                    WORK_RATIOS[idx % WORK_RATIOS.size]
                }
                val tileH = tileW * ratio
                out.add(block(x, y, tileW, tileH, corner))
                y += tileH + space
                idx += columns
            }
        }
    }

    private fun dp(value: Int): Float = value * density
    private fun dp(value: Float): Float = value * density

    private companion object {
        val WORK_RATIOS = floatArrayOf(1.36f, 0.98f, 0.88f, 1.28f, 1.04f, 1.20f)
    }
}
