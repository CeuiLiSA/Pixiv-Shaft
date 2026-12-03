package ceui.pixiv.ui.yearreview

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import ceui.pixiv.witstudio.theme.v3Font
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 将年度总结当前展示的核心卡片或终章票券卡合成一张 1080px 宽的精美分享海报（PNG），
 * 仅在主线程做一次轻量视图绘制，压缩与 IO 全部落到后台线程。
 */
internal object YearInReviewShareExporter {

    private const val EXPORT_WIDTH_PX = 1080

    fun capturePosterBitmap(
        context: Context,
        cardView: View,
        colors: YearInReviewChapterColors,
        year: Int,
    ): Bitmap? {
        val srcW = cardView.width
        val srcH = cardView.height
        if (srcW <= 0 || srcH <= 0) return null

        val padH = 68f
        val padTop = 84f
        val padBottom = 112f
        val maxTotalH = 3840f
        val targetCardW = EXPORT_WIDTH_PX - padH * 2f
        val maxContentH = maxTotalH - padTop - padBottom
        val widthScale = (targetCardW / srcW.toFloat()).coerceIn(0.5f, 3.5f)
        val scale = if (srcH * widthScale > maxContentH) {
            (maxContentH / srcH.toFloat()).coerceAtLeast(0.25f)
        } else {
            widthScale
        }
        val scaledW = srcW * scale
        val scaledH = srcH * scale
        val totalH = (padTop + scaledH + padBottom).roundToInt().coerceIn(720, maxTotalH.toInt())
        val contentAreaH = totalH - padTop - padBottom
        val cardOffsetX = (EXPORT_WIDTH_PX - scaledW) / 2f
        val cardOffsetY = padTop + ((contentAreaH - scaledH) / 2f).coerceAtLeast(0f)

        val bitmap = try {
            Bitmap.createBitmap(EXPORT_WIDTH_PX, totalH, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            return null
        }
        val canvas = Canvas(bitmap)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(
            0f,
            0f,
            EXPORT_WIDTH_PX * 0.25f,
            totalH.toFloat(),
            colors.bgTop,
            colors.bgBottom,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, EXPORT_WIDTH_PX.toFloat(), totalH.toFloat(), paint)

        drawOrb(canvas, paint, EXPORT_WIDTH_PX * 0.16f, totalH * 0.14f, max(EXPORT_WIDTH_PX, totalH) * 0.48f, colors.orbPrimary)
        drawOrb(canvas, paint, EXPORT_WIDTH_PX * 0.86f, totalH * 0.82f, max(EXPORT_WIDTH_PX, totalH) * 0.50f, colors.orbSecondary)
        paint.shader = null

        val save = canvas.save()
        canvas.clipRect(0f, padTop, EXPORT_WIDTH_PX.toFloat(), totalH - padBottom)
        canvas.translate(cardOffsetX, cardOffsetY)
        canvas.scale(scale, scale)
        cardView.draw(canvas)
        canvas.restoreToCount(save)

        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colors.inkSecondary
            textSize = 26f
            typeface = context.v3Font(600)
            textAlign = Paint.Align.CENTER
            letterSpacing = 0.14f
        }
        canvas.drawText(
            "PIXIV-SHAFT  ·  $year",
            EXPORT_WIDTH_PX / 2f,
            totalH - 44f,
            footerPaint,
        )
        return bitmap
    }

    suspend fun writeShareUri(context: Context, bitmap: Bitmap, year: Int, pageId: String): Uri =
        withContext(Dispatchers.IO) {
            try {
                val dir = File(context.externalCacheDir ?: context.cacheDir, "images").apply { mkdirs() }
                val file = File(dir, "year_review_${year}_${pageId}_${System.currentTimeMillis()}.png")
                FileOutputStream(file).buffered().use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG encode failed" }
                }
                FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }

    suspend fun saveToGallery(context: Context, bitmap: Bitmap, year: Int, pageId: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val fileName = "PixivShaft_${year}_${pageId}_${System.currentTimeMillis()}.png"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val resolver = context.contentResolver
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Pixiv-Shaft")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        ?: return@withContext false
                    val ok = try {
                        resolver.openOutputStream(uri)?.buffered()?.use { out ->
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                        } == true
                    } catch (_: Exception) {
                        false
                    }
                    if (ok) {
                        val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                        resolver.update(uri, done, null, null)
                    } else {
                        runCatching { resolver.delete(uri, null, null) }
                    }
                    ok
                } else {
                    @Suppress("DEPRECATION")
                    val picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
                    val targetDir = File(picturesDir, "Pixiv-Shaft").apply { mkdirs() }
                    val file = File(targetDir, fileName)
                    val ok = try {
                        FileOutputStream(file).buffered().use { out ->
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                    } catch (_: Exception) {
                        file.delete()
                        false
                    }
                    if (ok) {
                        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("image/png"), null)
                    }
                    ok
                }
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }

    private fun drawOrb(canvas: Canvas, paint: Paint, cx: Float, cy: Float, radius: Float, color: Int) {
        val mid = ColorUtils.setAlphaComponent(color, (android.graphics.Color.alpha(color) * 0.4f).toInt())
        val clear = ColorUtils.setAlphaComponent(color, 0)
        paint.shader = RadialGradient(
            cx,
            cy,
            radius,
            intArrayOf(color, mid, clear),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, radius, paint)
    }
}
