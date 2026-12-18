package ceui.pixiv.ui.folder

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import ceui.pixiv.db.folder.FolderMaterial
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF

/**
 * 轻量单 Canvas 拟物微缩文件夹图标（用于选择面板、筛选条与新建邀请条）。
 *
 * 与 [SkeuomorphicFolderView] 共享同一套有机贝塞尔标签轮廓、基色派生与
 * Solid / Glass / Matte 材质语汇，渲染开销极低。
 */
class MiniSkeuomorphicFolderIcon @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var colorHex: String = ""
    private var material: FolderMaterial = FolderMaterial.SOLID
    private var hasItems: Boolean = true
    private var palette: FolderColorPalette = derivePalette()

    private val backPath = Path()
    private val frontPath = Path()
    private val paperRect = RectF()
    private val frontRect = RectF()

    private val backPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val paperPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFAFBFD.toInt()
    }
    private val frontPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(1f)
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = context.dpF(1f)
    }

    private var shadersDirty = true

    fun bind(colorHex: String, material: FolderMaterial, hasItems: Boolean = true) {
        this.colorHex = colorHex
        this.material = material
        this.hasItems = hasItems
        palette = derivePalette()
        shadersDirty = true
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultSide = context.dp(36)
        val w = resolveSize(defaultSide, widthMeasureSpec)
        val h = resolveSize(defaultSide, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildGeometry(w, h)
    }

    private fun rebuildGeometry(w: Int, h: Int) {
        val pad = context.dpF(2f)
        val availW = (w - pad * 2).coerceAtLeast(8f)
        val availH = (h - pad * 2).coerceAtLeast(8f)
        val ratio = FolderGeometry.BASE_TOTAL_HEIGHT / FolderGeometry.BASE_WIDTH
        val fw = minOf(availW, availH / ratio)
        val fh = fw * ratio
        val left = (w - fw) * 0.5f
        val top = (h - fh) * 0.5f

        val g = FolderGeometry.compute(left, top, fw)
        val r = g.cornerR
        val tabRight = g.tabX + g.tabW
        val shoulderRight = (tabRight + g.shoulder).coerceAtMost(g.right - r)

        backPath.reset()
        backPath.moveTo(g.left + r, g.bodyTopY)
        backPath.cubicTo(g.tabX, g.bodyTopY, g.tabX, g.top, g.tabX + g.shoulder, g.top)
        backPath.lineTo((tabRight - g.shoulder * 0.25f).coerceAtLeast(g.tabX + g.shoulder), g.top)
        backPath.cubicTo(tabRight, g.top, tabRight, g.bodyTopY, shoulderRight, g.bodyTopY)
        backPath.lineTo(g.right - r, g.bodyTopY)
        backPath.quadTo(g.right, g.bodyTopY, g.right, g.bodyTopY + r)
        backPath.lineTo(g.right, g.bottomY - r)
        backPath.quadTo(g.right, g.bottomY, g.right - r, g.bottomY)
        backPath.lineTo(g.left + r, g.bottomY)
        backPath.quadTo(g.left, g.bottomY, g.left, g.bottomY - r)
        backPath.lineTo(g.left, g.bodyTopY + r)
        backPath.quadTo(g.left, g.bodyTopY, g.left + r, g.bodyTopY)
        backPath.close()

        paperRect.set(
            g.left + g.bodyW * 0.14f,
            g.bodyTopY + g.bodyH * 0.08f,
            g.right - g.bodyW * 0.14f,
            g.bottomY - g.bodyH * 0.16f,
        )

        frontRect.set(g.left, g.frontTopY, g.right, g.bottomY)
        frontPath.reset()
        frontPath.addRoundRect(frontRect, r * 0.9f, r * 0.9f, Path.Direction.CW)
        shadersDirty = true
    }

    override fun onDraw(canvas: Canvas) {
        if (shadersDirty) {
            shadersDirty = false
            val p = palette
            backPaint.color = p.insideTop
            when (material) {
                FolderMaterial.SOLID -> {
                    frontPaint.shader = LinearGradient(
                        frontRect.left,
                        frontRect.top,
                        frontRect.right,
                        frontRect.bottom,
                        p.frontTop,
                        p.frontBottom,
                        Shader.TileMode.CLAMP,
                    )
                    strokePaint.color = p.solidBorderStroke
                    highlightPaint.color = p.solidTopHighlight
                }

                FolderMaterial.GLASS -> {
                    frontPaint.shader = LinearGradient(
                        frontRect.left,
                        frontRect.top,
                        frontRect.right,
                        frontRect.bottom,
                        p.glassFillTop,
                        p.glassFillBottom,
                        Shader.TileMode.CLAMP,
                    )
                    strokePaint.color = p.glassRimStroke
                    highlightPaint.color = FolderColorPalette.withAlpha(Color.WHITE, 0.72f)
                }

                FolderMaterial.MATTE -> {
                    frontPaint.shader = null
                    frontPaint.color = p.frontMatte
                    strokePaint.color = FolderColorPalette.withAlpha(Color.BLACK, 0.08f)
                    highlightPaint.color = FolderColorPalette.withAlpha(Color.WHITE, 0.16f)
                }
            }
        }

        canvas.drawPath(backPath, backPaint)
        if (hasItems) {
            val r = context.dpF(3f)
            canvas.drawRoundRect(paperRect, r, r, paperPaint)
        }
        canvas.drawPath(frontPath, frontPaint)
        val inset = context.dpF(4f)
        canvas.drawLine(
            frontRect.left + inset,
            frontRect.top + context.dpF(0.75f),
            frontRect.right - inset,
            frontRect.top + context.dpF(0.75f),
            highlightPaint,
        )
        canvas.drawPath(frontPath, strokePaint)
    }

    private fun derivePalette(): FolderColorPalette {
        val v3 = V3Palette.from(context)
        val base = FolderColorPresets.parseHexOrNull(colorHex) ?: v3.primary
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return FolderColorPalette.derive(base, isDark)
    }
}
