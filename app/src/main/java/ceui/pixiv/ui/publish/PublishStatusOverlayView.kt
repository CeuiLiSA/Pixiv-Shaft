package ceui.pixiv.ui.publish

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import ceui.lisa.R
import ceui.lisa.utils.Common
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pillButton
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.setTextWithIcon
import ceui.pixiv.witstudio.theme.shape
import com.bumptech.glide.Glide

/**
 * 投稿执行态与完成态全屏视图：
 * - 执行中（Preparing / Uploading / Processing）：展示封面预览、三阶段状态轨、实时传输进度与字节读数；
 * - 完成后（Succeeded）：展示 86dp V3 异形成功徽章、作品 ID 复制胶囊、已发布作品卡与直达详情主操作。
 */
internal class PublishStatusOverlayView(
    context: Context,
    private val kit: PublishStudioKit,
    private val onViewPublished: () -> Unit,
    private val onPublishAnother: () -> Unit,
    private val onClose: () -> Unit,
) : NestedScrollView(context) {

    private val palette = kit.palette
    private var playedSuccessPop = false
    private var currentProgressRatio = 0.04f

    // ── Progress mode views ──
    private val progressRoot: LinearLayout
    private val progressCover: ImageView
    private val progressHeadline: TextView
    private val progressDetail: TextView
    private val progressPercent: TextView
    private val progressTrack: FrameLayout
    private val progressFill: View
    private val indeterminateSpinner: ProgressBar
    private val step1View: StepRow
    private val step2View: StepRow
    private val step3View: StepRow

    // ── Success mode views ──
    private val successRoot: LinearLayout
    private val successBadge: PublishSuccessBadgeView
    private val successSubtitle: TextView
    private val successIdPill: TextView
    private val successCover: ImageView
    private val successWorkTitle: TextView
    private val successWorkMeta: TextView
    private val viewWorkButton: TextView

    init {
        isFillViewport = true
        clipToPadding = false
        setBackgroundColor(kit.bgColor)

        val host = FrameLayout(context)
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(context.dp(20), context.dp(28), context.dp(20), context.dp(32))
        }
        host.addView(column, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        host.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val maxW = minOf(r - l, context.dp(560))
            if (column.layoutParams.width != maxW) {
                column.layoutParams = FrameLayout.LayoutParams(maxW, -2, Gravity.CENTER)
            }
        }
        addView(host, LayoutParams(-1, -1))

        // ═══════════════ 1. In-Flight Progress View ═══════════════
        progressRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val coverFrame = FrameLayout(context).apply {
            background = shape(
                context.dpF(24f),
                palette.cardFill,
                palette.cardHairline,
                context.hairlinePx(),
            )
            clipToOutline = true
        }
        progressCover = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        coverFrame.addView(progressCover, FrameLayout.LayoutParams(-1, -1))
        progressRoot.addView(coverFrame, LinearLayout.LayoutParams(context.dp(136), context.dp(136)))

        progressHeadline = context.label("", 22f, 700, kit.text1).apply {
            gravity = Gravity.CENTER
        }
        progressRoot.addView(
            progressHeadline,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(20) },
        )

        progressDetail = context.label("", 13.5f, 400, kit.text2).apply {
            gravity = Gravity.CENTER
            lineHeightRatio(1.45f)
        }
        progressRoot.addView(
            progressDetail,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) },
        )

        val progressCard = kit.studioCard(18)
        val metricRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        indeterminateSpinner = ProgressBar(context).apply {
            indeterminateTintList = ColorStateList.valueOf(palette.primary)
            isVisible = false
        }
        progressPercent = context.label("0%", 26f, 700, kit.text1).apply {
            fontFeatureSettings = "tnum"
        }
        metricRow.addView(
            indeterminateSpinner,
            LinearLayout.LayoutParams(context.dp(22), context.dp(22)).apply { marginEnd = context.dp(10) },
        )
        metricRow.addView(progressPercent, LinearLayout.LayoutParams(0, -2, 1f))
        progressCard.addView(metricRow, LinearLayout.LayoutParams(-1, -2))

        progressTrack = FrameLayout(context).apply {
            background = shape(context.dpF(99f), context.getColor(R.color.v3_progress_track))
        }
        progressFill = View(context).apply {
            background = shape(context.dpF(99f), palette.primary)
        }
        progressTrack.addView(progressFill, FrameLayout.LayoutParams(0, -1))
        progressTrack.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
            val newW = r - l
            if (newW > 0 && newW != oldR - oldL) {
                applyProgressBarWidth(newW)
            }
        }
        progressCard.addView(
            progressTrack,
            LinearLayout.LayoutParams(-1, context.dp(6)).apply { topMargin = context.dp(12) },
        )

        step1View = StepRow(context.getString(R.string.publish_step_prepare))
        step2View = StepRow(context.getString(R.string.publish_step_upload))
        step3View = StepRow(context.getString(R.string.publish_step_convert))
        progressCard.addView(step1View.root, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(18) })
        progressCard.addView(step2View.root, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) })
        progressCard.addView(step3View.root, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) })

        progressRoot.addView(
            progressCard,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(22) },
        )

        val keepHint = context.label(
            context.getString(R.string.publish_progress_keep_open_hint),
            12.5f,
            400,
            kit.text2,
        ).apply {
            gravity = Gravity.CENTER
            lineHeightRatio(1.4f)
        }
        progressRoot.addView(
            keepHint,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(14) },
        )

        // ═══════════════ 2. Celebratory Success View ═══════════════
        successRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isVisible = false
        }

        successBadge = PublishSuccessBadgeView(context)
        successRoot.addView(successBadge, LinearLayout.LayoutParams(context.dp(92), context.dp(92)))

        val successTitle = context.label(
            context.getString(R.string.publish_success_title),
            26f,
            700,
            kit.text1,
        ).apply { gravity = Gravity.CENTER }
        successRoot.addView(
            successTitle,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(18) },
        )

        successSubtitle = context.label(
            context.getString(R.string.publish_success_subtitle),
            14f,
            400,
            kit.text2,
        ).apply {
            gravity = Gravity.CENTER
            lineHeightRatio(1.45f)
        }
        successRoot.addView(
            successSubtitle,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) },
        )

        successIdPill = context.label("", 13f, 600, palette.textAccent).apply {
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            minHeight = context.dp(36)
            setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(6))
            val fill = ColorUtils.compositeColors(palette.alpha15, kit.bgColor)
            background = context.ripple(
                shape(context.dpF(999f), fill, palette.alpha30, context.hairlinePx()),
                shape(context.dpF(999f), Color.WHITE),
            )
            setTextColor(kit.contrastText(palette.textAccent, fill))
            isClickable = true
            isFocusable = true
            pressScale()
        }
        successRoot.addView(
            successIdPill,
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(14) },
        )

        // Published work preview card
        val summaryCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = shape(
                context.dpF(22f),
                palette.cardFill,
                palette.cardHairline,
                context.hairlinePx(),
            )
            setPadding(context.dp(14), context.dp(14), context.dp(16), context.dp(14))
        }
        val thumbFrame = FrameLayout(context).apply {
            background = shape(context.dpF(14f), kit.surfaceIdleOnCard)
            clipToOutline = true
        }
        successCover = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        thumbFrame.addView(successCover, FrameLayout.LayoutParams(-1, -1))
        summaryCard.addView(thumbFrame, LinearLayout.LayoutParams(context.dp(72), context.dp(72)))

        val summaryCopy = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        successWorkTitle = context.label("", 16f, 600, kit.text1).apply { maxLines = 2 }
        successWorkMeta = context.label("", 12.5f, 400, kit.text2).apply {
            fontFeatureSettings = "tnum"
            lineHeightRatio(1.4f)
        }
        summaryCopy.addView(successWorkTitle, LinearLayout.LayoutParams(-1, -2))
        summaryCopy.addView(
            successWorkMeta,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(4) },
        )
        summaryCard.addView(
            summaryCopy,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(14) },
        )
        successRoot.addView(
            summaryCard,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(22) },
        )

        viewWorkButton = context.label("", 15.5f, 600, palette.onPrimary).apply {
            kit.stylePrimaryDockButton(this, enabled = true)
            setTextWithIcon(context.getString(R.string.publish_success_view_work), R.drawable.ic_baseline_remove_red_eye_24)
            pressScale()
            setOnClickListener {
                WitHaptics.selection(it)
                onViewPublished()
            }
        }
        successRoot.addView(
            viewWorkButton,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(24) },
        )

        val anotherBtn = context.pillButton(
            text = context.getString(R.string.publish_success_another),
            primary = false,
            icon = R.drawable.ic_add_black_24dp,
        ) {
            WitHaptics.tick(this)
            onPublishAnother()
        }
        successRoot.addView(
            anotherBtn,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) },
        )

        val closeBtn = context.label(context.getString(R.string.publish_success_done), 14f, 600, kit.text2).apply {
            gravity = Gravity.CENTER
            minHeight = context.dp(48)
            setPadding(context.dp(24), context.dp(10), context.dp(24), context.dp(10))
            background = context.ripple(null, shape(999f, Color.WHITE))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                WitHaptics.tick(it)
                onClose()
            }
        }
        successRoot.addView(
            closeBtn,
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(6) },
        )

        column.addView(progressRoot, LinearLayout.LayoutParams(-1, -2))
        column.addView(successRoot, LinearLayout.LayoutParams(-1, -2))
    }

    fun render(state: PublishUiState) {
        val stage = state.stage
        val coverUri = state.draft.media.firstOrNull()?.uriString

        when (stage) {
            is PublishStage.Preparing,
            is PublishStage.Uploading,
            is PublishStage.Processing,
            -> {
                playedSuccessPop = false
                isVisible = true
                progressRoot.isVisible = true
                successRoot.isVisible = false
                loadCover(progressCover, coverUri)

                when (stage) {
                    is PublishStage.Preparing -> {
                        progressHeadline.text = context.getString(R.string.publish_progress_preparing_title)
                        progressDetail.text = context.getString(
                            R.string.publish_progress_preparing_detail,
                            stage.currentIndex,
                            stage.total,
                        )
                        indeterminateSpinner.isVisible = true
                        progressPercent.text = "${stage.currentIndex} / ${stage.total}"
                        updateProgressBar(0.12f)
                        step1View.setState(StepState.ACTIVE)
                        step2View.setState(StepState.PENDING)
                        step3View.setState(StepState.PENDING)
                    }
                    is PublishStage.Uploading -> {
                        progressHeadline.text = context.getString(R.string.publish_progress_uploading_title)
                        progressDetail.text = context.getString(
                            R.string.publish_progress_uploading_detail,
                            PublishFormatters.formatFileSize(stage.bytesSent),
                            PublishFormatters.formatFileSize(stage.totalBytes),
                        )
                        indeterminateSpinner.isVisible = stage.percent >= 100
                        progressPercent.text = "${stage.percent}%"
                        val ratio = (0.15f + (stage.percent / 100f) * 0.70f).coerceIn(0.15f, 0.85f)
                        updateProgressBar(ratio)
                        step1View.setState(StepState.DONE)
                        step2View.setState(StepState.ACTIVE)
                        step3View.setState(StepState.PENDING)
                    }
                    is PublishStage.Processing -> {
                        progressHeadline.text = context.getString(R.string.publish_progress_processing_title)
                        progressDetail.text = context.getString(
                            R.string.publish_progress_processing_detail,
                            stage.elapsedSeconds,
                        )
                        indeterminateSpinner.isVisible = true
                        progressPercent.text = context.getString(R.string.publish_progress_processing_badge)
                        updateProgressBar(0.92f)
                        step1View.setState(StepState.DONE)
                        step2View.setState(StepState.DONE)
                        step3View.setState(StepState.ACTIVE)
                    }
                    else -> Unit
                }
            }
            is PublishStage.Succeeded -> {
                isVisible = true
                progressRoot.isVisible = false
                successRoot.isVisible = true
                if (!playedSuccessPop) {
                    playedSuccessPop = true
                    successBadge.playPopIn()
                }
                loadCover(successCover, coverUri)
                val idText = if (stage.illustId > 0L) "#${stage.illustId}" else ""
                successIdPill.isVisible = idText.isNotEmpty()
                successIdPill.text = context.getString(R.string.publish_success_id_copy, idText)
                successIdPill.setOnClickListener {
                    if (stage.illustId > 0L) {
                        WitHaptics.tick(it)
                        Common.copy(context, stage.illustId.toString())
                    }
                }
                val isManga = stage.illust?.type?.equals(PublishWorkType.MANGA.apiValue, ignoreCase = true)
                    ?: (state.draft.workType == PublishWorkType.MANGA)
                successSubtitle.text = context.getString(
                    if (isManga) R.string.publish_success_subtitle_manga else R.string.publish_success_subtitle,
                )
                successWorkTitle.text = stage.illust?.title?.takeIf { it.isNotBlank() }
                    ?: state.draft.title.trim()
                val pageCount = stage.illust?.page_count?.takeIf { it > 0 } ?: state.draft.media.size
                val tagCount = stage.illust?.tags?.size?.takeIf { it > 0 } ?: state.draft.tags.size
                successWorkMeta.text = context.getString(
                    if (isManga) R.string.publish_success_work_meta_manga else R.string.publish_success_work_meta,
                    pageCount,
                    tagCount,
                )
                viewWorkButton.isVisible = stage.illustId > 0L
            }
            else -> {
                playedSuccessPop = false
                isVisible = false
            }
        }
    }

    private fun loadCover(target: ImageView, uriString: String?) {
        if (uriString.isNullOrBlank()) return
        if (target.tag == uriString) return
        target.tag = uriString
        Glide.with(this)
            .load(Uri.parse(uriString))
            .centerCrop()
            .into(target)
    }

    private fun updateProgressBar(ratio: Float) {
        currentProgressRatio = ratio.coerceIn(0.04f, 1f)
        applyProgressBarWidth(progressTrack.width)
    }

    private fun applyProgressBarWidth(trackWidth: Int) {
        if (trackWidth <= 0) return
        val targetW = (trackWidth * currentProgressRatio).toInt()
        if (progressFill.layoutParams.width != targetW) {
            progressFill.layoutParams = FrameLayout.LayoutParams(targetW, -1)
        }
    }

    private enum class StepState { PENDING, ACTIVE, DONE }

    private inner class StepRow(labelText: CharSequence) {
        val dot = FrameLayout(context)
        val dotCheck = ImageView(context).apply {
            setImageResource(R.drawable.ic_check_24dp)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            isVisible = false
        }
        val textView = context.label(labelText, 13.5f, 500, kit.text2)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            dot.addView(dotCheck, FrameLayout.LayoutParams(context.dp(13), context.dp(13), Gravity.CENTER))
            addView(dot, LinearLayout.LayoutParams(context.dp(22), context.dp(22)))
            addView(textView, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(10) })
        }

        fun setState(state: StepState) {
            when (state) {
                StepState.PENDING -> {
                    dot.background = shape(999f, kit.surfaceIdleOnCard)
                    dotCheck.isVisible = false
                    textView.setTextColor(kit.text2)
                    textView.alpha = 0.65f
                }
                StepState.ACTIVE -> {
                    dot.background = shape(999f, palette.primary)
                    dotCheck.isVisible = false
                    textView.setTextColor(kit.text1)
                    textView.alpha = 1f
                }
                StepState.DONE -> {
                    dot.background = shape(999f, kit.green)
                    dotCheck.isVisible = true
                    textView.setTextColor(kit.text1)
                    textView.alpha = 1f
                }
            }
        }
    }
}
