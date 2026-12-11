package ceui.pixiv.ui.settings.downloadpath

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import ceui.lisa.R
import ceui.pixiv.download.model.RelativePath
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font

/**
 * 实时目录树预览视图：把抽象路径字符串渲染成「存储根 → 逐级文件夹 → 文件名 + 扩展名胶囊」的
 * 清晰树状视图，并用平滑树线与条件微光标记降低理解门槛。
 */
internal class PathTreePreviewView(context: Context) : LinearLayout(context) {

    private val palette = V3Palette.from(context)
    private var lastSignature: String? = null
    private var lastRenderedPath: String? = null

    init {
        orientation = VERTICAL
    }

    /** 当前渲染成功的首条相对路径（供复制按钮或长按复制使用）；错误态时返回 null。 */
    fun copyablePath(): String? = lastRenderedPath

    /**
     * @param storageLabel 顶层存储卷标签（例如 "Pictures · 相册"）；传 null 时隐藏根行。
     * @param pages 同一作品渲染出的 1..N 个相对路径（多图插画传前 2 页展示并列文件效果）。
     * @param totalPages 样本总页数；大于 [pages].size 时在末行追加柔和的「…共 N 张」说明。
     * @param compact 紧凑模式（用于编辑 Sheet 顶部钉住的预览区）。
     */
    fun renderPaths(
        storageLabel: String?,
        pages: List<RelativePath>,
        totalPages: Int = pages.size,
        morePagesText: String? = null,
        compact: Boolean = false,
    ) {
        val signature = "$storageLabel|${pages.joinToString(",") { it.joinTo() }}|$totalPages|$compact"
        val isUpdate = lastSignature != null && lastSignature != signature
        if (lastSignature == signature) return
        lastSignature = signature

        removeAllViews()
        if (pages.isEmpty()) {
            lastRenderedPath = null
            return
        }

        val first = pages.first()
        lastRenderedPath = first.joinTo()
        val dirs = first.directory
        val hasStorageRoot = !storageLabel.isNullOrBlank()
        var currentDepth = 0

        if (hasStorageRoot) {
            addView(
                buildNodeRow(
                    depth = 0,
                    kind = NodeKind.STORAGE,
                    text = storageLabel!!,
                    ext = null,
                    isLastSibling = true,
                    hasConnector = false,
                    highlightTag = false,
                    dimmed = false,
                    trailingHint = null,
                    compact = compact,
                ),
            )
            currentDepth = 1
        }

        dirs.forEachIndexed { idx, segment ->
            val isConditionSegment = segment in CONDITION_HIGHLIGHT_SEGMENTS
            addView(
                buildNodeRow(
                    depth = currentDepth + idx,
                    kind = NodeKind.FOLDER,
                    text = segment,
                    ext = null,
                    isLastSibling = true,
                    hasConnector = hasStorageRoot || idx > 0,
                    highlightTag = isConditionSegment,
                    dimmed = false,
                    trailingHint = null,
                    compact = compact,
                ),
            )
        }

        val fileDepth = currentDepth + dirs.size
        pages.forEachIndexed { idx, path ->
            val (stem, ext) = splitFilenameAndExt(path.filename)
            val isLast = idx == pages.lastIndex
            val showMore = isLast && totalPages > pages.size && !morePagesText.isNullOrBlank()
            addView(
                buildNodeRow(
                    depth = fileDepth,
                    kind = NodeKind.FILE,
                    text = stem,
                    ext = ext,
                    isLastSibling = isLast,
                    hasConnector = hasStorageRoot || dirs.isNotEmpty(),
                    highlightTag = false,
                    dimmed = idx > 0,
                    trailingHint = if (showMore) morePagesText else null,
                    compact = compact,
                ),
            )
        }

        if (isUpdate && motionEnabled()) {
            alpha = 0.45f
            translationY = context.dpF(3f)
            animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(170L)
                .start()
        } else {
            alpha = 1f
            translationY = 0f
        }
    }

    fun renderError(message: String) {
        val sig = "ERR:$message"
        if (lastSignature == sig) return
        lastSignature = sig
        lastRenderedPath = null
        removeAllViews()

        val danger = context.color(R.color.v3_danger)
        val surface = context.color(R.color.v3_bg)
        val bgColor = ColorUtils.compositeColors(ColorUtils.setAlphaComponent(danger, 0x1E), surface)
        val strokeColor = ColorUtils.setAlphaComponent(danger, 0x55)

        val box = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = shape(context.dpF(14f), bgColor, strokeColor, context.hairlinePx())
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
            addView(
                context.label("!", 13f, 800, danger).apply {
                    gravity = Gravity.CENTER
                    background = shape(context.dpF(999f), ColorUtils.setAlphaComponent(danger, 0x26))
                },
                LayoutParams(context.dp(22), context.dp(22)),
            )
            addView(
                context.label(message, 13f, 500, danger).apply {
                    lineHeightRatio(1.45f)
                },
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = context.dp(10) },
            )
        }
        addView(box, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private enum class NodeKind { STORAGE, FOLDER, FILE }

    private fun buildNodeRow(
        depth: Int,
        kind: NodeKind,
        text: String,
        ext: String?,
        isLastSibling: Boolean,
        hasConnector: Boolean,
        highlightTag: Boolean,
        dimmed: Boolean,
        trailingHint: String?,
        compact: Boolean,
    ): View {
        // 窄屏下封顶缩进层级，避免深目录把文件名挤成一列单字。
        val visualDepth = depth.coerceAtMost(MAX_VISUAL_DEPTH)
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val padY = context.dp(if (compact) 3 else 4)
            setPaddingRelative(0, padY, 0, padY)
            if (dimmed) alpha = 0.78f
        }

        val indentStep = context.dp(if (compact) 12 else 14)
        if (hasConnector) {
            val connectorWidth = (visualDepth - 1).coerceAtLeast(0) * indentStep + context.dp(18)
            row.addView(
                TreeConnectorView(
                    context = context,
                    indentPx = (visualDepth - 1).coerceAtLeast(0) * indentStep,
                    isLast = isLastSibling,
                    lineColor = treeLineColor(),
                ),
                LayoutParams(connectorWidth, context.dp(if (compact) 22 else 26)),
            )
        }

        val glyphSize = context.dp(if (compact) 16 else 18)
        row.addView(
            NodeGlyphView(
                context = context,
                kind = kind,
                palette = palette,
                accent = highlightTag || kind == NodeKind.FILE,
            ),
            LayoutParams(glyphSize, glyphSize).apply {
                marginEnd = context.dp(7)
            },
        )

        val textContainer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val labelColor = when {
            kind == NodeKind.FILE -> context.color(R.color.v3_text_1)
            highlightTag -> palette.textAccent
            kind == NodeKind.STORAGE -> context.color(R.color.v3_text_2)
            else -> context.color(R.color.v3_text_2)
        }
        val labelWeight = when {
            kind == NodeKind.FILE -> 600
            highlightTag -> 600
            kind == NodeKind.STORAGE -> 600
            else -> 500
        }
        val labelSize = when {
            kind == NodeKind.FILE -> if (compact) 13f else 13.5f
            kind == NodeKind.STORAGE -> 12f
            else -> if (compact) 12.5f else 13f
        }

        val mainText = context.label(text, labelSize, labelWeight, labelColor).apply {
            fontFeatureSettings = "tnum"
            lineHeightRatio(1.3f)
            if (highlightTag) {
                background = shape(
                    context.dpF(7f),
                    palette.alpha15,
                    palette.alpha30,
                    context.hairlinePx(),
                )
                setPadding(context.dp(7), context.dp(2), context.dp(7), context.dp(2))
            }
        }

        if (kind == NodeKind.FILE) {
            val fileContent = buildFileSpannable(text, ext, trailingHint)
            mainText.text = fileContent
            mainText.maxLines = 2
            mainText.ellipsize = TextUtils.TruncateAt.MIDDLE
        } else {
            mainText.maxLines = 1
            mainText.ellipsize = TextUtils.TruncateAt.END
        }

        textContainer.addView(
            mainText,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
        )
        row.addView(
            textContainer,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
        )
        return row
    }

    private fun buildFileSpannable(stem: String, ext: String?, trailingHint: String?): CharSequence {
        val sb = SpannableStringBuilder(stem)
        if (!ext.isNullOrEmpty()) {
            val start = sb.length
            sb.append('.').append(ext)
            sb.setSpan(
                ForegroundColorSpan(palette.textAccent),
                start,
                sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            sb.setSpan(
                StyleSpan(Typeface.BOLD),
                start,
                sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        if (!trailingHint.isNullOrEmpty()) {
            val start = sb.length
            sb.append("  ").append(trailingHint)
            sb.setSpan(
                ForegroundColorSpan(context.color(R.color.v3_text_2)),
                start,
                sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        return sb
    }

    @ColorInt
    private fun treeLineColor(): Int {
        val base = context.color(R.color.v3_text_2)
        return ColorUtils.setAlphaComponent(base, if (palette.isDark) 0x4D else 0x42)
    }

    /** 单个节点的圆角树枝连接线（`└─` 或 `├─`）。 */
    private class TreeConnectorView(
        context: Context,
        private val indentPx: Int,
        private val isLast: Boolean,
        @ColorInt lineColor: Int,
    ) : View(context) {

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = lineColor
            style = Paint.Style.STROKE
            strokeWidth = context.dpF(1.4f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val x = indentPx + context.dpF(5f)
            val midY = height / 2f
            val endX = width - context.dpF(3f)
            val corner = context.dpF(5f).coerceAtMost(midY)

            path.reset()
            path.moveTo(x, 0f)
            if (isLast) {
                path.lineTo(x, midY - corner)
                path.quadTo(x, midY, x + corner, midY)
                path.lineTo(endX, midY)
            } else {
                path.lineTo(x, height.toFloat())
                canvas.drawPath(path, paint)
                path.reset()
                path.moveTo(x, midY - corner * 0.6f)
                path.quadTo(x, midY, x + corner, midY)
                path.lineTo(endX, midY)
            }
            canvas.drawPath(path, paint)
        }
    }

    /** 节点矢量小图标：存储盘 / 文件夹 / 文件页，跟随当前主题色，不依赖额外位图。 */
    private class NodeGlyphView(
        context: Context,
        private val kind: NodeKind,
        palette: V3Palette,
        accent: Boolean,
    ) : View(context) {

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (accent) palette.textAccent else context.color(R.color.v3_text_2)
            style = Paint.Style.STROKE
            strokeWidth = context.dpF(1.5f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (accent) palette.alpha20 else ColorUtils.setAlphaComponent(context.color(R.color.v3_text_2), 0x1A)
            style = Paint.Style.FILL
        }
        private val rect = RectF()
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val pad = context.dpF(1.5f)
            when (kind) {
                NodeKind.STORAGE -> {
                    rect.set(pad, h * 0.24f, w - pad, h * 0.78f)
                    val r = context.dpF(3.5f)
                    canvas.drawRoundRect(rect, r, r, fillPaint)
                    canvas.drawRoundRect(rect, r, r, strokePaint)
                    canvas.drawCircle(w * 0.74f, h * 0.51f, context.dpF(1.3f), strokePaint)
                    canvas.drawLine(w * 0.24f, h * 0.51f, w * 0.54f, h * 0.51f, strokePaint)
                }
                NodeKind.FOLDER -> {
                    val r = context.dpF(2.5f)
                    path.reset()
                    path.moveTo(pad + r, h * 0.20f)
                    path.lineTo(w * 0.44f, h * 0.20f)
                    path.lineTo(w * 0.54f, h * 0.32f)
                    path.lineTo(w - pad - r, h * 0.32f)
                    path.quadTo(w - pad, h * 0.32f, w - pad, h * 0.32f + r)
                    path.lineTo(w - pad, h * 0.80f - r)
                    path.quadTo(w - pad, h * 0.80f, w - pad - r, h * 0.80f)
                    path.lineTo(pad + r, h * 0.80f)
                    path.quadTo(pad, h * 0.80f, pad, h * 0.80f - r)
                    path.lineTo(pad, h * 0.20f + r)
                    path.quadTo(pad, h * 0.20f, pad + r, h * 0.20f)
                    path.close()
                    canvas.drawPath(path, fillPaint)
                    canvas.drawPath(path, strokePaint)
                }
                NodeKind.FILE -> {
                    val left = w * 0.16f
                    val right = w * 0.84f
                    val top = h * 0.10f
                    val bottom = h * 0.90f
                    val fold = w * 0.24f
                    val r = context.dpF(2f)
                    path.reset()
                    path.moveTo(left + r, top)
                    path.lineTo(right - fold, top)
                    path.lineTo(right, top + fold)
                    path.lineTo(right, bottom - r)
                    path.quadTo(right, bottom, right - r, bottom)
                    path.lineTo(left + r, bottom)
                    path.quadTo(left, bottom, left, bottom - r)
                    path.lineTo(left, top + r)
                    path.quadTo(left, top, left + r, top)
                    path.close()
                    canvas.drawPath(path, fillPaint)
                    canvas.drawPath(path, strokePaint)
                    // 折角线
                    canvas.drawLine(right - fold, top, right - fold, top + fold, strokePaint)
                    canvas.drawLine(right - fold, top + fold, right, top + fold, strokePaint)
                }
            }
        }
    }

    companion object {
        private const val MAX_VISUAL_DEPTH = 4
        private val CONDITION_HIGHLIGHT_SEGMENTS = setOf("R18", "SFW", "AI", "Human", "safe")

        fun splitFilenameAndExt(filename: String): Pair<String, String?> {
            val dot = filename.lastIndexOf('.')
            return if (dot in 1 until filename.length - 1) {
                filename.substring(0, dot) to filename.substring(dot + 1)
            } else {
                filename to null
            }
        }
    }
}

/**
 * 17/17/17/7 异形圆角容器内的矢量目录拓扑图标：为 11 套整理方案提供一眼可辨的视觉符号。
 */
internal class PresetTopologyIconView(
    context: Context,
    private val kind: TopologyKind,
) : View(context) {

    private val palette = V3Palette.from(context)
    private var selectedState = false

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.textAccent
        style = Paint.Style.STROKE
        strokeWidth = context.dpF(1.75f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val softFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.alpha20
        style = Paint.Style.FILL
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.textAccent
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private val workPath = Path()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        applyContainerBg(false)
    }

    fun setSelectedStyle(selected: Boolean) {
        if (selectedState == selected) return
        selectedState = selected
        applyContainerBg(selected)
        invalidate()
    }

    private fun applyContainerBg(selected: Boolean) {
        val r = context.dpF(15f)
        val cut = context.dpF(6f)
        background = GradientDrawable().apply {
            cornerRadii = floatArrayOf(r, r, r, r, r, r, cut, cut)
            setColor(if (selected) palette.alpha20 else palette.alpha15)
            if (selected) setStroke(context.hairlinePx(), palette.alpha30)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val u = minOf(w, h) / 24f // 基于 24x24 坐标系缩放

        when (kind) {
            TopologyKind.CLASSIC -> {
                // 经典单目录 + 右下角标志点
                drawMiniFolder(canvas, cx - 7f * u, cy - 5.5f * u, 14f * u, 11f * u, u)
                canvas.drawCircle(cx + 3.2f * u, cy + 1.5f * u, 1.5f * u, dotPaint)
            }
            TopologyKind.BY_AUTHOR -> {
                // 画师人像 + 底部归档线
                canvas.drawCircle(cx, cy - 3.2f * u, 2.8f * u, softFillPaint)
                canvas.drawCircle(cx, cy - 3.2f * u, 2.8f * u, strokePaint)
                rect.set(cx - 5.5f * u, cy + 1.2f * u, cx + 5.5f * u, cy + 7.2f * u)
                canvas.drawArc(rect, 180f, 180f, false, strokePaint)
                canvas.drawLine(cx - 6f * u, cy + 6.5f * u, cx + 6f * u, cy + 6.5f * u, strokePaint)
            }
            TopologyKind.MULTI_PAGE_GROUP -> {
                // 叠层多文件夹（母目录 + 子目录）
                drawMiniFolder(canvas, cx - 7f * u, cy - 6.5f * u, 11.5f * u, 8.5f * u, u * 0.85f)
                drawMiniFolder(canvas, cx - 4f * u, cy - 1.5f * u, 11.5f * u, 8.5f * u, u * 0.85f)
            }
            TopologyKind.MODERN -> {
                // 树形双分支
                canvas.drawCircle(cx - 5f * u, cy - 5f * u, 2f * u, dotPaint)
                canvas.drawLine(cx - 5f * u, cy - 3f * u, cx - 5f * u, cy + 5f * u, strokePaint)
                canvas.drawLine(cx - 5f * u, cy, cx + 1.5f * u, cy, strokePaint)
                canvas.drawLine(cx - 5f * u, cy + 5f * u, cx + 1.5f * u, cy + 5f * u, strokePaint)
                rect.set(cx + 2f * u, cy - 2f * u, cx + 7f * u, cy + 2f * u)
                canvas.drawRoundRect(rect, 1.5f * u, 1.5f * u, softFillPaint)
                canvas.drawRoundRect(rect, 1.5f * u, 1.5f * u, strokePaint)
                rect.set(cx + 2f * u, cy + 3f * u, cx + 7f * u, cy + 7f * u)
                canvas.drawRoundRect(rect, 1.5f * u, 1.5f * u, softFillPaint)
                canvas.drawRoundRect(rect, 1.5f * u, 1.5f * u, strokePaint)
            }
            TopologyKind.BY_DATE -> {
                // 日历网格
                rect.set(cx - 6.5f * u, cy - 5.5f * u, cx + 6.5f * u, cy + 6.5f * u)
                canvas.drawRoundRect(rect, 2.2f * u, 2.2f * u, softFillPaint)
                canvas.drawRoundRect(rect, 2.2f * u, 2.2f * u, strokePaint)
                canvas.drawLine(cx - 6.5f * u, cy - 1.5f * u, cx + 6.5f * u, cy - 1.5f * u, strokePaint)
                canvas.drawLine(cx - 3f * u, cy - 7.5f * u, cx - 3f * u, cy - 4.2f * u, strokePaint)
                canvas.drawLine(cx + 3f * u, cy - 7.5f * u, cx + 3f * u, cy - 4.2f * u, strokePaint)
                canvas.drawCircle(cx - 2.5f * u, cy + 2.2f * u, 1.1f * u, dotPaint)
                canvas.drawCircle(cx + 2.5f * u, cy + 2.2f * u, 1.1f * u, dotPaint)
            }
            TopologyKind.AUTHOR_AND_DATE -> {
                // 左人像 + 右日历小块
                canvas.drawCircle(cx - 3.4f * u, cy - 3.5f * u, 2.2f * u, strokePaint)
                rect.set(cx - 7f * u, cy, cx + 0.2f * u, cy + 5.5f * u)
                canvas.drawArc(rect, 180f, 180f, false, strokePaint)
                rect.set(cx + 1.2f * u, cy - 3f * u, cx + 7f * u, cy + 5.5f * u)
                canvas.drawRoundRect(rect, 1.6f * u, 1.6f * u, softFillPaint)
                canvas.drawRoundRect(rect, 1.6f * u, 1.6f * u, strokePaint)
                canvas.drawLine(cx + 1.2f * u, cy, cx + 7f * u, cy, strokePaint)
            }
            TopologyKind.R_FILTER -> {
                // 分流隔离盾牌
                workPath.reset()
                workPath.moveTo(cx, cy - 7f * u)
                workPath.lineTo(cx + 6f * u, cy - 4.2f * u)
                workPath.lineTo(cx + 6f * u, cy + 0.6f * u)
                workPath.quadTo(cx + 6f * u, cy + 5.2f * u, cx, cy + 7.2f * u)
                workPath.quadTo(cx - 6f * u, cy + 5.2f * u, cx - 6f * u, cy + 0.6f * u)
                workPath.lineTo(cx - 6f * u, cy - 4.2f * u)
                workPath.close()
                canvas.drawPath(workPath, softFillPaint)
                canvas.drawPath(workPath, strokePaint)
                canvas.drawLine(cx, cy - 5.5f * u, cx, cy + 5.5f * u, strokePaint)
            }
            TopologyKind.BY_SERIES -> {
                // 书页叠层
                rect.set(cx - 5.5f * u, cy - 6.5f * u, cx + 3.5f * u, cy + 4.5f * u)
                canvas.drawRoundRect(rect, 1.8f * u, 1.8f * u, softFillPaint)
                canvas.drawRoundRect(rect, 1.8f * u, 1.8f * u, strokePaint)
                canvas.drawLine(cx - 2.5f * u, cy - 2.5f * u, cx + 1f * u, cy - 2.5f * u, strokePaint)
                canvas.drawLine(cx - 2.5f * u, cy + 0.5f * u, cx + 1f * u, cy + 0.5f * u, strokePaint)
                workPath.reset()
                workPath.moveTo(cx + 5.5f * u, cy - 3.5f * u)
                workPath.lineTo(cx + 5.5f * u, cy + 6.5f * u)
                workPath.lineTo(cx - 2.5f * u, cy + 6.5f * u)
                canvas.drawPath(workPath, strokePaint)
            }
            TopologyKind.FLAT -> {
                // 三条平铺横栏
                for (row in -1..1) {
                    val y = cy + row * 4.2f * u
                    canvas.drawCircle(cx - 5.5f * u, y, 1.1f * u, dotPaint)
                    canvas.drawLine(cx - 2.5f * u, y, cx + 6f * u, y, strokePaint)
                }
            }
            TopologyKind.MINIMAL -> {
                // 极简 # ID
                canvas.drawLine(cx - 2.2f * u, cy - 5.5f * u, cx - 3.5f * u, cy + 5.5f * u, strokePaint)
                canvas.drawLine(cx + 3.2f * u, cy - 5.5f * u, cx + 1.9f * u, cy + 5.5f * u, strokePaint)
                canvas.drawLine(cx - 5.8f * u, cy - 2f * u, cx + 5.8f * u, cy - 2f * u, strokePaint)
                canvas.drawLine(cx - 6.2f * u, cy + 2.2f * u, cx + 5.4f * u, cy + 2.2f * u, strokePaint)
            }
            TopologyKind.DETAILED -> {
                // 详尽多字段卡片
                rect.set(cx - 6.5f * u, cy - 6f * u, cx + 6.5f * u, cy + 6f * u)
                canvas.drawRoundRect(rect, 2.2f * u, 2.2f * u, softFillPaint)
                canvas.drawRoundRect(rect, 2.2f * u, 2.2f * u, strokePaint)
                canvas.drawLine(cx - 3.8f * u, cy - 2.5f * u, cx + 3.8f * u, cy - 2.5f * u, strokePaint)
                canvas.drawLine(cx - 3.8f * u, cy + 0.5f * u, cx + 2.2f * u, cy + 0.5f * u, strokePaint)
                canvas.drawLine(cx - 3.8f * u, cy + 3.3f * u, cx + 0.8f * u, cy + 3.3f * u, strokePaint)
            }
        }
    }

    private fun drawMiniFolder(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, u: Float) {
        val r = 1.8f * u
        workPath.reset()
        workPath.moveTo(x + r, y)
        workPath.lineTo(x + w * 0.42f, y)
        workPath.lineTo(x + w * 0.54f, y + h * 0.22f)
        workPath.lineTo(x + w - r, y + h * 0.22f)
        workPath.quadTo(x + w, y + h * 0.22f, x + w, y + h * 0.22f + r)
        workPath.lineTo(x + w, y + h - r)
        workPath.quadTo(x + w, y + h, x + w - r, y + h)
        workPath.lineTo(x + r, y + h)
        workPath.quadTo(x, y + h, x, y + h - r)
        workPath.lineTo(x, y + r)
        workPath.quadTo(x, y, x + r, y)
        workPath.close()
        canvas.drawPath(workPath, softFillPaint)
        canvas.drawPath(workPath, strokePaint)
    }
}

/**
 * 将相对路径格式化为「目录淡色 / 高亮文件名 + 主题色后缀」的易读富文本，
 * 供预设卡片与单类型概览行使用，避免平淡一坨代码字。
 */
internal fun Context.formatStyledPath(path: RelativePath, palette: V3Palette): CharSequence {
    val sb = SpannableStringBuilder()
    val mutedColor = color(R.color.v3_text_2)
    val slashColor = ColorUtils.setAlphaComponent(mutedColor, if (palette.isDark) 0x80 else 0x70)
    val primaryText = color(R.color.v3_text_1)

    path.directory.forEach { dir ->
        val dirStart = sb.length
        sb.append(dir)
        sb.setSpan(ForegroundColorSpan(mutedColor), dirStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val slashStart = sb.length
        sb.append(" / ")
        sb.setSpan(ForegroundColorSpan(slashColor), slashStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    val (stem, ext) = PathTreePreviewView.splitFilenameAndExt(path.filename)
    val stemStart = sb.length
    sb.append(stem)
    sb.setSpan(ForegroundColorSpan(primaryText), stemStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    sb.setSpan(StyleSpan(Typeface.BOLD), stemStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

    if (!ext.isNullOrEmpty()) {
        val extStart = sb.length
        sb.append('.').append(ext)
        sb.setSpan(ForegroundColorSpan(palette.textAccent), extStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(StyleSpan(Typeface.BOLD), extStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    return sb
}
