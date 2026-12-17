package ceui.pixiv.ui.developer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.drawable.DrawableCompat
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.pixiv.witstudio.R as WitR

/**
 * 使用 Android 原生 [Canvas] + 真实 Montserrat 字体 + 矢量 Shaft 蜗牛 Logo 绘制高分辨率工牌正/背面与织带纹理。
 */
internal object ShaftCardTextureFactory {

    private const val CARD_WIDTH = 1024
    private const val CARD_HEIGHT = 1440
    private const val STRAP_ACROSS = 256
    private const val STRAP_ALONG = 512

    private const val SHAFT_CYAN = 0xFF0284C7.toInt()
    private const val SHAFT_BLUE = 0xFF1D4ED8.toInt()
    private const val SHAFT_DEEP = 0xFF075985.toInt()
    private const val INK_PRIMARY = 0xFF0B1220.toInt()
    private const val INK_SECONDARY = 0xFF263449.toInt()
    private const val INK_MUTED = 0xFF475569.toInt()
    private const val CARD_PEARL = 0xFFFFFFFF.toInt()
    private const val CARD_PEARL_EDGE = 0xFFF1F5FB.toInt()

    fun createFrontBitmap(context: Context): Bitmap {
        val bmp = Bitmap.createBitmap(CARD_WIDTH, CARD_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val fonts = loadFonts(context)

        drawCardBase(canvas)

        // 顶部留出挂绳开槽区（约 0..185px），下面一行放 Shaft Logo 与 @CeuiLiSA
        drawShaftMark(context, canvas, left = 72f, top = 205f, size = 112f, tint = SHAFT_CYAN)

        val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK_PRIMARY
            textSize = 46f
            typeface = fonts.semiBold
            textAlign = Paint.Align.RIGHT
        }
        canvas.drawText("@CeuiLiSA", CARD_WIDTH - 76f, 266f, handlePaint)

        val passTagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK_MUTED
            textSize = 22f
            letterSpacing = 0.16f
            typeface = fonts.bold
            textAlign = Paint.Align.RIGHT
        }
        canvas.drawText("DEVELOPER PASS", CARD_WIDTH - 76f, 304f, passTagPaint)

        // 中央主视觉：Shaft 品牌圆角徽章 + 细架构装饰环
        val heroCx = CARD_WIDTH * 0.5f
        val heroCy = 626f
        val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                heroCx,
                heroCy,
                340f,
                intArrayOf(0x3010B7F5, 0x102563EB, 0x0010B7F5),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawCircle(heroCx, heroCy, 340f, glowPaint)

        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
            color = 0x2210B7F5
        }
        canvas.drawCircle(heroCx, heroCy, 272f, ringPaint)
        ringPaint.color = 0x140F172A
        canvas.drawCircle(heroCx, heroCy, 312f, ringPaint)

        // 圆角方徽章底座（Shadow + Cyan→Blue 渐变 + 玻璃斜切高光）
        val badgeSize = 408f
        val badgeRect = RectF(
            heroCx - badgeSize * 0.5f,
            heroCy - badgeSize * 0.5f,
            heroCx + badgeSize * 0.5f,
            heroCy + badgeSize * 0.5f,
        )
        val badgeRadius = 96f
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x220D5BD9
            setShadowLayer(44f, 0f, 22f, 0x3A0D5BD9)
        }
        canvas.drawRoundRect(badgeRect, badgeRadius, badgeRadius, shadowPaint)

        val badgeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                badgeRect.left,
                badgeRect.top,
                badgeRect.right,
                badgeRect.bottom,
                intArrayOf(0xFF0EA5E9.toInt(), SHAFT_CYAN, SHAFT_BLUE),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRoundRect(badgeRect, badgeRadius, badgeRadius, badgeFillPaint)

        // 徽章顶部柔和斜向玻璃高光
        val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                badgeRect.left,
                badgeRect.top,
                badgeRect.right,
                badgeRect.bottom * 0.85f,
                intArrayOf(0x45FFFFFF, 0x10FFFFFF, 0x00FFFFFF),
                floatArrayOf(0f, 0.42f, 0.72f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRoundRect(badgeRect, badgeRadius, badgeRadius, sheenPaint)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = 0x45FFFFFF
        }
        canvas.drawRoundRect(badgeRect, badgeRadius, badgeRadius, borderPaint)

        // 徽章内居中绘制纯白几何蜗牛 Shaft Logo
        drawShaftMark(
            context = context,
            canvas = canvas,
            left = heroCx - 168f,
            top = heroCy - 172f,
            size = 336f,
            tint = Color.WHITE,
        )

        // 角色状态胶囊（按实测字宽动态居中圆点与文案，避免高字重下圆点压到首字母）
        val pillLabel = "SHAFT CORE TEAM"
        val pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = SHAFT_DEEP
            textSize = 24f
            letterSpacing = 0.12f
            typeface = fonts.bold
            textAlign = Paint.Align.LEFT
        }
        val labelWidth = pillText.measureText(pillLabel)
        val dotRadius = 7f
        val dotGap = 18f
        val contentWidth = dotRadius * 2f + dotGap + labelWidth
        val pillWidth = contentWidth + 68f
        val pillHeight = 56f
        val pillTop = 890f
        val pillRect = RectF(
            heroCx - pillWidth * 0.5f,
            pillTop,
            heroCx + pillWidth * 0.5f,
            pillTop + pillHeight,
        )
        val pillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x220284C7 }
        val pillStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
            color = 0x580284C7
        }
        canvas.drawRoundRect(pillRect, pillHeight * 0.5f, pillHeight * 0.5f, pillBg)
        canvas.drawRoundRect(pillRect, pillHeight * 0.5f, pillHeight * 0.5f, pillStroke)

        val contentLeft = heroCx - contentWidth * 0.5f
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SHAFT_CYAN }
        canvas.drawCircle(contentLeft + dotRadius, pillRect.centerY(), dotRadius, dotPaint)

        val textBaseline = pillRect.centerY() - (pillText.ascent() + pillText.descent()) * 0.5f
        canvas.drawText(pillLabel, contentLeft + dotRadius * 2f + dotGap, textBaseline, pillText)

        // 开发者姓名与职位层级
        val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK_PRIMARY
            textSize = 90f
            letterSpacing = -0.02f
            typeface = fonts.extraBold
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("CeuiLiSA", heroCx, 1054f, namePaint)

        val rolePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK_SECONDARY
            textSize = 35f
            typeface = fonts.semiBold
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("Creator & Lead Developer", heroCx, 1114f, rolePaint)

        val stackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK_MUTED
            textSize = 26f
            letterSpacing = 0.04f
            typeface = fonts.medium
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("Pixiv-Shaft · Android · Open Source", heroCx, 1164f, stackPaint)

        // 底部证件栏：分割线 + 编号/版本号 + 极简条形码
        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFE2E8F0.toInt()
            strokeWidth = 2.5f
        }
        canvas.drawLine(76f, 1228f, CARD_WIDTH - 76f, 1228f, dividerPaint)

        val metaLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK_MUTED
            textSize = 20f
            letterSpacing = 0.14f
            typeface = fonts.bold
        }
        val metaValue = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK_PRIMARY
            textSize = 30f
            typeface = fonts.bold
        }
        canvas.drawText("BADGE NO.", 76f, 1278f, metaLabel)
        canvas.drawText("0001", 76f, 1318f, metaValue)

        canvas.drawText("BUILD", 276f, 1278f, metaLabel)
        canvas.drawText("v${BuildConfig.VERSION_NAME}", 276f, 1318f, metaValue)

        drawBarcode(canvas, left = 616f, top = 1256f, width = 332f, height = 62f)
        val domainMicro = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK_MUTED
            textSize = 19f
            letterSpacing = 0.22f
            typeface = fonts.semiBold
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("PIXSHAFT.COM", 782f, 1348f, domainMicro)

        return bmp
    }

    fun createBackBitmap(context: Context): Bitmap {
        val bmp = Bitmap.createBitmap(CARD_WIDTH, CARD_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val fonts = loadFonts(context)

        drawCardBase(canvas)

        // 顶部细品牌彩条（避开挂绳孔）
        val stripePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f,
                0f,
                CARD_WIDTH.toFloat(),
                0f,
                intArrayOf(0xFF1EC8FF.toInt(), SHAFT_CYAN, SHAFT_BLUE),
                null,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, CARD_HEIGHT - 18f, CARD_WIDTH.toFloat(), CARD_HEIGHT.toFloat(), stripePaint)

        // 中央大号 Shaft 蜗牛 Logo（呼应 React Bits 背面居中大标美学）
        val cx = CARD_WIDTH * 0.5f
        val cy = 620f
        val backGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cx,
                cy,
                320f,
                intArrayOf(0x1E10B7F5, 0x0010B7F5),
                null,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawCircle(cx, cy, 320f, backGlow)
        drawShaftMark(context, canvas, left = cx - 220f, top = cy - 220f, size = 440f, tint = SHAFT_CYAN)

        val brandWord = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK_PRIMARY
            textSize = 52f
            letterSpacing = 0.22f
            typeface = fonts.extraBold
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("SHAFT", cx, 932f, brandWord)

        val tagline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK_MUTED
            textSize = 26f
            letterSpacing = 0.14f
            typeface = fonts.semiBold
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("CRAFTED FOR PIXIV ARTWORKS", cx, 988f, tagline)

        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFE2E8F0.toInt()
            strokeWidth = 2f
        }
        canvas.drawLine(340f, 1054f, CARD_WIDTH - 340f, 1054f, dividerPaint)

        val licensePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK_MUTED
            textSize = 24f
            letterSpacing = 0.08f
            typeface = fonts.medium
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("OPEN SOURCE · GPL-3.0", cx, 1110f, licensePaint)

        // 底部域名（对齐 React Bits card-back.webp）
        val sitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK_PRIMARY
            textSize = 46f
            letterSpacing = 0.02f
            typeface = fonts.semiBold
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("pixshaft.com", cx, 1272f, sitePaint)

        val repoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK_MUTED
            textSize = 25f
            typeface = fonts.medium
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("github.com/CeuiLiSA/Pixiv-Shaft", cx, 1324f, repoPaint)

        return bmp
    }

    /** 绘制主题色编织挂绳纹理：深色包边 + 细密经纬织纹 + 缎面饰线与双排车缝走线 + 高对比度 Shaft Logo 与 SHAFT 字标。 */
    fun createStrapBitmap(context: Context, themeColors: LanyardThemeColors): Bitmap {
        val bmp = Bitmap.createBitmap(STRAP_ACROSS, STRAP_ALONG, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val fonts = loadFonts(context)

        // 横向轻微立体织带渐变（两侧织边略深，中轴带主题织物饱满色泽）
        val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f,
                0f,
                STRAP_ACROSS.toFloat(),
                0f,
                intArrayOf(themeColors.strapEdge, themeColors.strapBase, themeColors.strapBase, themeColors.strapEdge),
                floatArrayOf(0f, 0.16f, 0.84f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, STRAP_ACROSS.toFloat(), STRAP_ALONG.toFloat(), ribbonPaint)

        // 细密横向经纬纹（浅/暗交替微丝，模拟提花尼龙质感）
        val weftLightPaint = Paint().apply { color = themeColors.strapWeftLight }
        val weftDarkPaint = Paint().apply { color = themeColors.strapWeftDark }
        var y = 0
        while (y < STRAP_ALONG) {
            canvas.drawRect(0f, y.toFloat(), STRAP_ACROSS.toFloat(), (y + 1).toFloat(), weftLightPaint)
            canvas.drawRect(0f, (y + 2).toFloat(), STRAP_ACROSS.toFloat(), (y + 3).toFloat(), weftDarkPaint)
            y += 4
        }

        // 左右内侧微细缎面提花饰线
        val stripePaint = Paint().apply {
            color = (themeColors.strapStripe and 0x00FFFFFF) or 0x55000000
        }
        val leftStripeX = STRAP_ACROSS * 0.115f
        val rightStripeX = STRAP_ACROSS * 0.885f - 2.5f
        canvas.drawRect(leftStripeX, 0f, leftStripeX + 2.5f, STRAP_ALONG.toFloat(), stripePaint)
        canvas.drawRect(rightStripeX, 0f, rightStripeX + 2.5f, STRAP_ALONG.toFloat(), stripePaint)

        // 左右两侧虚线车缝走线（对齐 React Bits Lanyard.jsx，随底色自动选高对比前景色）
        val stitchPaint = Paint().apply { color = themeColors.strapStitch }
        val leftX = STRAP_ACROSS * 0.068f
        val rightX = STRAP_ACROSS * 0.932f - 3f
        var sy = 0
        while (sy < STRAP_ALONG) {
            canvas.drawRect(leftX, sy.toFloat(), leftX + 3f, (sy + 10).toFloat(), stitchPaint)
            canvas.drawRect(rightX, sy.toFloat(), rightX + 3f, (sy + 10).toFloat(), stitchPaint)
            sy += 18
        }

        // 沿挂绳竖向印制高对比度 Shaft 蜗牛 Logo + SHAFT 字标
        drawShaftMark(
            context = context,
            canvas = canvas,
            left = STRAP_ACROSS * 0.5f - 62f,
            top = 54f,
            size = 124f,
            tint = themeColors.strapInk,
        )

        canvas.save()
        canvas.translate(STRAP_ACROSS * 0.5f, 344f)
        canvas.rotate(90f)
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = themeColors.strapInkMuted
            textSize = 44f
            letterSpacing = 0.28f
            typeface = fonts.extraBold
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("SHAFT", 0f, 15f, labelPaint)
        canvas.restore()

        return bmp
    }

    private fun drawCardBase(canvas: Canvas) {
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f,
                0f,
                CARD_WIDTH.toFloat(),
                CARD_HEIGHT.toFloat(),
                intArrayOf(CARD_PEARL, 0xFFF8FAFE.toInt(), CARD_PEARL_EDGE),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, CARD_WIDTH.toFloat(), CARD_HEIGHT.toFloat(), bgPaint)

        // 极轻点阵底纹
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x100F172A }
        var gx = 32f
        while (gx < CARD_WIDTH) {
            var gy = 32f
            while (gy < CARD_HEIGHT) {
                canvas.drawCircle(gx, gy, 2.2f, dotPaint)
                gy += 40f
            }
            gx += 40f
        }

        // 卡片外圈微细描边，在浅色画廊背景下也保持利落轮廓
        val edgeFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 10f
            color = 0x261E293B
        }
        canvas.drawRoundRect(
            RectF(5f, 5f, CARD_WIDTH - 5f, CARD_HEIGHT - 5f),
            74f,
            74f,
            edgeFramePaint,
        )
    }

    private fun drawShaftMark(
        context: Context,
        canvas: Canvas,
        left: Float,
        top: Float,
        size: Float,
        tint: Int,
    ) {
        val raw = ContextCompat.getDrawable(context, R.drawable.splash_icon_shaft_night) ?: return
        val drawable = DrawableCompat.wrap(raw.mutate())
        DrawableCompat.setTint(drawable, tint)
        drawable.setBounds(
            left.toInt(),
            top.toInt(),
            (left + size).toInt(),
            (top + size).toInt(),
        )
        drawable.draw(canvas)
    }

    private fun drawBarcode(canvas: Canvas, left: Float, top: Float, width: Float, height: Float) {
        val pattern = intArrayOf(3, 1, 2, 1, 1, 3, 2, 1, 1, 2, 3, 1, 2, 2, 1, 1, 3, 1, 2, 1, 3, 2, 1, 2, 1, 3)
        val totalUnits = pattern.sum().toFloat()
        val unitW = width / totalUnits
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK_PRIMARY }
        var x = left
        for (i in pattern.indices) {
            val w = pattern[i] * unitW
            if (i % 2 == 0) {
                canvas.drawRect(x, top, x + w, top + height, paint)
            }
            x += w
        }
    }

    private data class CardFonts(
        val medium: Typeface,
        val semiBold: Typeface,
        val bold: Typeface,
        val extraBold: Typeface,
    )

    private fun loadFonts(context: Context): CardFonts {
        fun load(resId: Int, fallbackStyle: Int): Typeface = runCatching {
            ResourcesCompat.getFont(context, resId)
        }.getOrNull() ?: Typeface.create(Typeface.SANS_SERIF, fallbackStyle)

        return CardFonts(
            medium = load(WitR.font.montserrat_medium, Typeface.NORMAL),
            semiBold = load(WitR.font.montserrat_semi_bold, Typeface.BOLD),
            bold = load(WitR.font.montserrat_bold, Typeface.BOLD),
            extraBold = load(WitR.font.montserrat_extra_bold, Typeface.BOLD),
        )
    }
}
