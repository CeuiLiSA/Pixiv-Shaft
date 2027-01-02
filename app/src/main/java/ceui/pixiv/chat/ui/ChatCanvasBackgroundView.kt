package ceui.pixiv.chat.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.withRotation
import androidx.core.graphics.withTranslation
import ceui.lisa.R
import ceui.pixiv.witstudio.theme.V3Palette

/**
 * Quiet, resolution-independent V3 atmospheric backdrop for the chat room.
 *
 * Replaces the stark flat `v3_bg` canvas with:
 *  1. A whisper-soft theme wash blended onto `v3_bg` so white received bubbles pop cleanly
 *     in day mode and dark surfaces feel cohesive with the brand toolbar & composer.
 *  2. A subtle top-center radial ambient bloom.
 *  3. An ultra-delicate tiled Pixiv-Shaft vector doodle motif (tiny chat bubbles, 4-point
 *     sparkles, miniature gallery frames, and tiny hearts) drawn at ~4% alpha so it gives
 *     warmth to empty chats without ever competing with message bubbles or legibility.
 *
 * All [Paint], [Path], and [Shader] objects are allocated outside [onDraw] for zero GC churn.
 */
class ChatCanvasBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var palette = chatPalette(context)
    private val density = resources.displayMetrics.density

    private var baseFillColor: Int = 0
    private var topGlowColor: Int = 0

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    // Reusable paths scaled in dp during init — zero allocations in onDraw.
    private val bubblePath = Path()
    private val heartPath = Path()
    private val sparkPath = Path()
    private val frameRect = RectF()
    private val hillPath = Path()

    private val tileWidthPx = 156f * density
    private val tileHeightPx = 156f * density

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        buildMotifGeometry()
        refreshTheme()
    }

    fun refreshTheme() {
        palette = chatPalette(context)
        val bg = ContextCompat.getColor(context, R.color.v3_bg)
        val isDark = palette.isDark

        // Whisper tint over v3_bg: enough to eliminate sterile hospital-white, subtle enough
        // to stay calm behind dense chat history.
        val washAlpha = if (isDark) 0.045f else 0.032f
        val tintBase = if (isDark) palette.primary else palette.textAccent
        baseFillColor = ColorUtils.compositeColors(
            V3Palette.withAlpha(tintBase, washAlpha),
            bg,
        )

        val glowAlpha = if (isDark) 0.095f else 0.062f
        topGlowColor = V3Palette.withAlpha(tintBase, glowAlpha)

        val motifBase = palette.textAccent
        val motifAlpha = if (isDark) 0.065f else 0.052f
        val motifColor = V3Palette.withAlpha(motifBase, motifAlpha)
        strokePaint.color = motifColor
        strokePaint.strokeWidth = 1.25f * density
        fillPaint.color = V3Palette.withAlpha(motifBase, motifAlpha * 0.72f)

        rebuildGlowShader(width, height)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildGlowShader(w, h)
    }

    private fun rebuildGlowShader(w: Int, h: Int) {
        if (w <= 0 || h <= 0) {
            glowPaint.shader = null
            return
        }
        val radius = maxOf(w * 0.78f, h * 0.42f).coerceAtLeast(1f)
        glowPaint.shader = RadialGradient(
            w * 0.5f,
            h * 0.14f,
            radius,
            intArrayOf(topGlowColor, 0x00000000),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    private fun buildMotifGeometry() {
        val d = density
        // 1) Small chat bubble (22x16dp)
        bubblePath.reset()
        val bubbleRadius = 7f * d
        val tail = 2f * d
        bubblePath.addRoundRect(
            RectF(-11f * d, -8f * d, 11f * d, 8f * d),
            floatArrayOf(
                bubbleRadius,
                bubbleRadius,
                bubbleRadius,
                bubbleRadius,
                bubbleRadius,
                bubbleRadius,
                tail,
                tail,
            ),
            Path.Direction.CW,
        )

        // 2) Small heart (14x13dp)
        heartPath.reset()
        heartPath.moveTo(0f, 6.2f * d)
        heartPath.cubicTo(-3.2f * d, 3.2f * d, -7f * d, 0.4f * d, -7f * d, -2.5f * d)
        heartPath.cubicTo(-7f * d, -5.6f * d, -3.5f * d, -6.5f * d, 0f, -3.2f * d)
        heartPath.cubicTo(3.5f * d, -6.5f * d, 7f * d, -5.6f * d, 7f * d, -2.5f * d)
        heartPath.cubicTo(7f * d, 0.4f * d, 3.2f * d, 3.2f * d, 0f, 6.2f * d)
        heartPath.close()

        // 3) 4-point sparkle star (14x14dp)
        val r = 7f * d
        val c = 1.6f * d
        sparkPath.reset()
        sparkPath.moveTo(0f, -r)
        sparkPath.quadTo(c, -c, r, 0f)
        sparkPath.quadTo(c, c, 0f, r)
        sparkPath.quadTo(-c, c, -r, 0f)
        sparkPath.quadTo(-c, -c, 0f, -r)
        sparkPath.close()

        // 4) Miniature gallery frame (18x15dp) + tiny mountain line
        frameRect.set(-9f * d, -7.5f * d, 9f * d, 7.5f * d)
        hillPath.reset()
        hillPath.moveTo(-6.5f * d, 4.5f * d)
        hillPath.lineTo(-1.8f * d, -1.2f * d)
        hillPath.lineTo(1.8f * d, 2.2f * d)
        hillPath.lineTo(4.2f * d, 0f)
        hillPath.lineTo(6.8f * d, 4.5f * d)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        canvas.drawColor(baseFillColor)
        if (glowPaint.shader != null) {
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), glowPaint)
        }

        val cols = (w / tileWidthPx).toInt() + 2
        val rows = (h / tileHeightPx).toInt() + 2
        val d = density

        for (row in 0 until rows) {
            val staggerX = if (row % 2 == 1) tileWidthPx * 0.5f else 0f
            val baseY = row * tileHeightPx
            for (col in -1 until cols) {
                val baseX = col * tileWidthPx + staggerX
                drawTile(canvas, baseX, baseY, d)
            }
        }
    }

    private fun drawTile(canvas: Canvas, ox: Float, oy: Float, d: Float) {
        // Motif A: Chat bubble with 3 tiny dots
        canvas.withTranslation(ox + 34f * d, oy + 32f * d) {
            withRotation(-10f) {
                drawPath(bubblePath, strokePaint)
                drawCircle(-4.5f * d, 0f, 1.15f * d, fillPaint)
                drawCircle(0f, 0f, 1.15f * d, fillPaint)
                drawCircle(4.5f * d, 0f, 1.15f * d, fillPaint)
            }
        }

        // Motif B: 4-point sparkle
        canvas.withTranslation(ox + 114f * d, oy + 28f * d) {
            drawPath(sparkPath, strokePaint)
        }

        // Motif C: Miniature art frame
        canvas.withTranslation(ox + 118f * d, oy + 106f * d) {
            withRotation(8f) {
                drawRoundRect(frameRect, 3.5f * d, 3.5f * d, strokePaint)
                drawPath(hillPath, strokePaint)
                drawCircle(4f * d, -3.5f * d, 1.3f * d, fillPaint)
            }
        }

        // Motif D: Soft heart
        canvas.withTranslation(ox + 44f * d, oy + 114f * d) {
            withRotation(-12f) {
                drawPath(heartPath, strokePaint)
            }
        }

        // Tiny ambient dots for rhythm
        canvas.drawCircle(ox + 80f * d, oy + 68f * d, 1.6f * d, fillPaint)
        canvas.drawCircle(ox + 12f * d, oy + 76f * d, 1.2f * d, fillPaint)
    }
}
