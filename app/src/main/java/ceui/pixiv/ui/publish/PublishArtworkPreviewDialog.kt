package ceui.pixiv.ui.publish

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewStub
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.annotation.StringRes
import androidx.core.os.bundleOf
import androidx.core.text.HtmlCompat
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.databinding.DialogPublishArtworkPreviewBinding
import ceui.lisa.databinding.RecyIllustDetailBinding
import ceui.lisa.databinding.SectionV3ArtistBinding
import ceui.lisa.databinding.SectionV3DescriptionBinding
import ceui.lisa.databinding.SectionV3DetailPanelBinding
import ceui.lisa.databinding.SectionV3HeroBinding
import ceui.lisa.databinding.SectionV3StatsBinding
import ceui.lisa.databinding.SectionV3TagsBinding
import ceui.lisa.utils.Common
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.detail.applyDetailPanelExpanded
import ceui.pixiv.ui.user.binding_loadUserIcon
import ceui.pixiv.utils.ppppx
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import ceui.pixiv.witstudio.widget.WitLiquidGlassView
import ceui.pixiv.witstudio.widget.WitTagItem
import com.bumptech.glide.Glide
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * 纯无状态转场数学模型（对齐 Material 3 Expressive 容器展开 + iOS 物理弹簧 + Android 预测性返回）：
 * 所有曲线、圆角形变、前景编排错峰与跟手返回映射均可由 JVM 单测直接覆盖验证。
 */
internal object PublishPreviewMotionMath {
    const val SPRING_SCALE = 1000f
    const val SPRING_MIN_VISIBLE_CHANGE = 2.5f
    const val ENTER_STIFFNESS = 420f
    const val ENTER_DAMPING = 0.88f
    const val EXIT_STIFFNESS = 520f
    const val EXIT_DAMPING = 0.94f
    const val CANCEL_STIFFNESS = 460f
    const val CANCEL_DAMPING = 0.88f

    const val START_SCALE = 0.90f
    const val ENTER_LIFT_FRACTION = 0.11f
    const val EXIT_DROP_FRACTION = 0.09f
    const val MAX_CORNER_RADIUS_DP = 28f
    const val TOP_CHROME_OFFSET_DP = 10f
    const val BOTTOM_BAR_OFFSET_DP = 26f
    const val PREDICTIVE_BACK_SHIFT_DP = 24f

    fun lerp(start: Float, end: Float, fraction: Float): Float = start + (end - start) * fraction

    fun segment(p: Float, start: Float, end: Float): Float {
        if (end <= start) return if (p >= end) 1f else 0f
        return ((p.coerceIn(0f, 1f) - start) / (end - start)).coerceIn(0f, 1f)
    }

    fun smoothstep(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }

    fun easeOutCubic(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        val inv = 1f - c
        return 1f - inv * inv * inv
    }

    /** 背景暗幕：进场前段平滑压暗底层工作台，离场同步融出。 */
    fun scrimAlpha(p: Float, isDark: Boolean, entering: Boolean): Float {
        val maxAlpha = if (isDark) 0.56f else 0.36f
        val curve = if (entering) {
            smoothstep(segment(p, 0.0f, 0.55f))
        } else {
            smoothstep(segment(p, 0.05f, 0.85f))
        }
        return curve * maxAlpha
    }

    /** 主容器透明度：进场前 32% 快速实化避免半透浑浊；离场先离边缩小再在后段融隐。 */
    fun surfaceAlpha(p: Float, entering: Boolean): Float =
        if (entering) {
            smoothstep(segment(p, 0.0f, 0.32f))
        } else {
            smoothstep(segment(p, 0.04f, 0.72f))
        }

    fun surfaceScale(p: Float): Float = lerp(START_SCALE, 1f, p.coerceIn(0f, 1f))

    fun surfaceTranslationY(p: Float, containerHeightPx: Float, entering: Boolean): Float {
        val fraction = if (entering) ENTER_LIFT_FRACTION else EXIT_DROP_FRACTION
        return lerp(containerHeightPx * fraction, 0f, p.coerceIn(0f, 1f))
    }

    /** 圆角形变：运动期间保持 28dp 卡片圆角，贴近屏幕四边时无缝展平至 0dp；手势离边时立刻回圆。 */
    fun surfaceCornerRadiusPx(p: Float, maxRadiusPx: Float): Float =
        lerp(maxRadiusPx, 0f, smoothstep(segment(p, 0.45f, 1.0f)))

    /** 缩放支点轻度偏向点击的「预览」按钮 X 位置，兼顾空间指向与画面对称稳重。 */
    fun computePivotX(anchorCenterX: Float, containerWidthPx: Float): Float {
        if (containerWidthPx <= 0f) return 0f
        if (anchorCenterX < 0f) return containerWidthPx * 0.5f
        val biased = lerp(containerWidthPx * 0.5f, anchorCenterX, 0.35f)
        return biased.coerceIn(containerWidthPx * 0.25f, containerWidthPx * 0.75f)
    }

    fun computePivotY(containerHeightPx: Float): Float = containerHeightPx * 0.82f

    /** 顶栏与右上角胶囊：进场略晚于画布柔和落位，离场优先淡出。 */
    fun topChromeAlpha(p: Float, entering: Boolean): Float =
        if (entering) {
            smoothstep(segment(p, 0.24f, 0.82f))
        } else {
            smoothstep(segment(p, 0.48f, 0.95f))
        }

    fun topChromeTranslationY(p: Float, maxOffsetPx: Float): Float =
        lerp(-maxOffsetPx, 0f, smoothstep(segment(p, 0.18f, 0.90f)))

    /** 底部液态玻璃操作胶囊：紧随画布落位轻盈浮起（带微缩放），离场率先轻柔收隐。 */
    fun bottomBarAlpha(p: Float, entering: Boolean): Float =
        if (entering) {
            smoothstep(segment(p, 0.32f, 0.92f))
        } else {
            smoothstep(segment(p, 0.55f, 0.96f))
        }

    fun bottomBarTranslationY(p: Float, maxOffsetPx: Float): Float =
        lerp(maxOffsetPx, 0f, smoothstep(segment(p, 0.25f, 0.96f)))

    fun bottomBarScale(p: Float): Float =
        lerp(0.92f, 1.0f, smoothstep(segment(p, 0.25f, 0.96f)))

    /** Android 14+ 预测性返回：将 0..1 手势进度橡皮筋阻尼映射为 1.0 -> 0.58。 */
    fun predictiveBackProgress(backProgress: Float): Float =
        (1f - easeOutCubic(backProgress.coerceIn(0f, 1f)) * 0.42f).coerceIn(0.58f, 1f)

    /** 预测性返回横向跟随偏移：左缘右滑向右轻移，右缘左滑向左轻移。 */
    fun predictiveBackShiftX(backProgress: Float, swipeEdge: Int, maxShiftPx: Float): Float {
        val dir = if (swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
        return dir * easeOutCubic(backProgress.coerceIn(0f, 1f)) * maxShiftPx
    }
}

/**
 * 纯数据映射层：将当前投稿草稿整理为与一级插画详情页（ArtworkV3）完全一致的展示条目，
 * 便于单测校验标签补全（R-18/R-18G）、简介换行编码与多图折叠规则。
 */
internal object PublishArtworkPreviewMapper {

    /** 与 ArtworkV3 / CollapsibleIllustAdapter 一致：1P/2P 全展开，3P 及以上默认折叠首图。 */
    private const val MULTI_PAGE_COLLAPSE_THRESHOLD = 2

    fun shouldCollapseMultiPage(mediaCount: Int): Boolean =
        mediaCount > MULTI_PAGE_COLLAPSE_THRESHOLD

    fun displayTags(draft: PublishDraftData): List<WitTagItem> {
        val result = ArrayList<WitTagItem>(draft.tags.size + 1)
        val existingLower = draft.tags.mapTo(HashSet(draft.tags.size)) { it.name.lowercase(Locale.ROOT) }
        val autoRestrictionTag = when (draft.ageRating) {
            PublishAgeRating.R18 -> "R-18"
            PublishAgeRating.R18G -> "R-18G"
            PublishAgeRating.ALL_AGES -> null
        }
        if (autoRestrictionTag != null && autoRestrictionTag.lowercase(Locale.ROOT) !in existingLower) {
            result.add(WitTagItem(autoRestrictionTag, autoRestrictionTag, null))
        }
        draft.tags.forEach { tag ->
            result.add(WitTagItem(tag.name, tag.name, tag.translatedName))
        }
        return result
    }

    fun captionToHtml(rawCaption: String): String {
        val normalized = rawCaption.replace("\r\n", "\n").replace('\r', '\n')
        return TextUtils.htmlEncode(normalized).replace("\n", "<br>")
    }

    fun coverExtension(draft: PublishDraftData): String? =
        draft.media.firstOrNull()?.shortFormatLabel?.takeIf { it.isNotBlank() }

    fun coverResolutionText(draft: PublishDraftData): String {
        val cover = draft.media.firstOrNull()
        return if (cover != null && cover.width > 0 && cover.height > 0) {
            "${cover.width} × ${cover.height}"
        } else {
            "—"
        }
    }

    @StringRes
    fun workTypeLabelRes(workType: PublishWorkType): Int = when (workType) {
        PublishWorkType.ILLUST -> R.string.v3_type_illustration
        PublishWorkType.MANGA -> R.string.v3_type_manga
    }
}

/**
 * 全屏一级插画详情页风格预览（与 [ceui.pixiv.ui.detail.ArtworkV3Fragment] 共用同一批
 * `recy_illust_detail` / `section_v3_*` 原生布局、顶部渐进模糊层、多图折叠/页码液态玻璃胶囊
 * 与底部悬浮液态玻璃操作胶囊）。支持物理弹簧容器展开进出场与 Android 预测性返回跟手交互；
 * 全程本地渲染，零网络请求、不污染 ObjectPool、不写浏览历史。
 */
class PublishArtworkPreviewDialog : DialogFragment() {

    private var viewBinding: DialogPublishArtworkPreviewBinding? = null
    private val binding: DialogPublishArtworkPreviewBinding
        get() = checkNotNull(viewBinding)

    private var draft: PublishDraftData = PublishDraftData()
    private var anchorCenterX: Float = -1f
    private var pagesExpanded: Boolean = false
    private var descExpanded: Boolean = false
    private var detailPanelExpanded: Boolean = true
    private var fabShown: Boolean = true
    private var lastStatusBarTopPx: Int = 0
    private var formattedNow: String = ""
    private var adapter: PreviewSectionAdapter? = null

    private var isDarkPalette: Boolean = false
    private var activeSpring: SpringAnimation? = null
    private var transitionProgress: Float = 1f
    private var currentCornerRadiusPx: Float = 0f
    private var isTransitioning: Boolean = false
    private var isDismissing: Boolean = false
    private var isPredictiveBackActive: Boolean = false
    private var predictiveBackEdge: Int = BackEventCompat.EDGE_LEFT
    private var currentShiftX: Float = 0f
    private var animateFabDuringExit: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        draft = PublishDraftCodec.decode(arguments?.getString(ARG_DRAFT_JSON)) ?: PublishDraftData()
        anchorCenterX = arguments?.getFloat(ARG_ANCHOR_X, -1f) ?: -1f
        pagesExpanded = savedInstanceState?.getBoolean(STATE_PAGES_EXPANDED, false) ?: false
        descExpanded = savedInstanceState?.getBoolean(STATE_DESC_EXPANDED, false) ?: false
        detailPanelExpanded = savedInstanceState?.getBoolean(STATE_DETAIL_EXPANDED, true) ?: true
        formattedNow = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PAGES_EXPANDED, pagesExpanded)
        outState.putBoolean(STATE_DESC_EXPANDED, descExpanded)
        outState.putBoolean(STATE_DETAIL_EXPANDED, detailPanelExpanded)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val hostActivity = requireActivity()
        val palette = V3Palette.from(hostActivity)
        isDarkPalette = palette.isDark
        val dialog = ComponentDialog(hostActivity, R.style.AppTheme)
        dialog.context.theme.setTo(hostActivity.theme)
        dialog.window?.apply {
            requestFeature(Window.FEATURE_NO_TITLE)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            // 透明窗口 + 禁用系统默认突变弹窗动效，由弹簧容器展开与暗幕全程接管进出场
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setWindowAnimations(0)
            @Suppress("DEPRECATION")
            statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            navigationBarColor = Color.TRANSPARENT
            WindowCompat.setDecorFitsSystemWindows(this, false)
            WindowCompat.getInsetsController(this, decorView).apply {
                isAppearanceLightStatusBars = !palette.isDark
                isAppearanceLightNavigationBars = !palette.isDark
            }
        }
        installPredictiveBackCallback(dialog)
        return dialog
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val themedInflater = inflater.cloneInContext(dialog?.context ?: requireActivity())
        viewBinding = DialogPublishArtworkPreviewBinding.inflate(themedInflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = binding.root.context
        val palette = V3Palette.from(ctx)
        isDarkPalette = palette.isDark
        val canPublishNow = PublishValidator.validate(draft).isEmpty()

        setupRoundedSurfaceOutline()
        setupLiquidGlassQuality()
        setupToolbar()
        setupBottomGlassBar(palette, canPublishNow)
        setupRecycler(palette)
        setupTopScrollEdgeAndPills()
        applySystemInsets()

        if (pagesExpanded && PublishArtworkPreviewMapper.shouldCollapseMultiPage(draft.media.size)) {
            showCollapsePill(animate = false)
        }
        refreshPageProgressPill()

        // 仅首次打开且系统开启动效时播容器展开进场；旋转重建或系统关闭动效时直接落位终态
        if (savedInstanceState == null && motionEnabled()) {
            prepareInitialEnterFrame()
            binding.previewBackdropRoot.doOnPreDraw {
                if (viewBinding != null && !isDismissing) {
                    startEnterSpring()
                }
            }
        } else {
            applyTransitionFrame(p = 1f, entering = true, shiftX = 0f, hasDimensions = true)
        }
    }

    override fun onDestroyView() {
        activeSpring?.cancel()
        activeSpring = null
        binding.previewRecycler.adapter = null
        adapter = null
        viewBinding = null
        super.onDestroyView()
    }

    // ── Spring Container-Expand Enter / Exit & Predictive Back ──────────────

    private fun setupRoundedSurfaceOutline() {
        binding.previewGlassRoot.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                if (view.width <= 0 || view.height <= 0) return
                outline.setRoundRect(0, 0, view.width, view.height, currentCornerRadiusPx)
            }
        }
    }

    private fun installPredictiveBackCallback(dialog: ComponentDialog) {
        val callback = object : OnBackPressedCallback(true) {
            override fun handleOnBackStarted(backEvent: BackEventCompat) {
                if (isDismissing || viewBinding == null || !motionEnabled()) return
                activeSpring?.cancel()
                activeSpring = null
                isTransitioning = true
                isPredictiveBackActive = true
                predictiveBackEdge = backEvent.swipeEdge
                animateFabDuringExit = fabShown
                currentShiftX = 0f
                configureSurfacePivot()
            }

            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                if (!isPredictiveBackActive || isDismissing || viewBinding == null) return
                val ctx = binding.root.context
                val p = PublishPreviewMotionMath.predictiveBackProgress(backEvent.progress)
                val maxShift = ctx.dpF(PublishPreviewMotionMath.PREDICTIVE_BACK_SHIFT_DP)
                val shiftX = PublishPreviewMotionMath.predictiveBackShiftX(
                    backEvent.progress,
                    predictiveBackEdge,
                    maxShift,
                )
                applyTransitionFrame(p = p, entering = false, shiftX = shiftX, hasDimensions = true)
            }

            override fun handleOnBackCancelled() {
                if (!isPredictiveBackActive || isDismissing || viewBinding == null) return
                isPredictiveBackActive = false
                springRestoreFromBackScrub()
            }

            override fun handleOnBackPressed() {
                isPredictiveBackActive = false
                dismissAnimated(confirmPublish = false)
            }
        }
        dialog.onBackPressedDispatcher.addCallback(this, callback)
    }

    private fun prepareInitialEnterFrame() {
        isTransitioning = true
        transitionProgress = 0f
        currentShiftX = 0f
        binding.previewScrim.alpha = 0f
        binding.previewGlassRoot.alpha = 0f
        binding.topOverlayColumn.alpha = 0f
        binding.topEndPillRow.alpha = 0f
        binding.previewFabBar.alpha = 0f
    }

    private fun configureSurfacePivot() {
        val surface = binding.previewGlassRoot
        val w = surface.width.toFloat()
        val h = surface.height.toFloat()
        if (w > 0f && h > 0f) {
            surface.pivotX = PublishPreviewMotionMath.computePivotX(anchorCenterX, w)
            surface.pivotY = PublishPreviewMotionMath.computePivotY(h)
        }
    }

    private fun startEnterSpring() {
        if (viewBinding == null || isDismissing) return
        activeSpring?.cancel()
        isTransitioning = true
        animateFabDuringExit = true
        configureSurfacePivot()
        applyTransitionFrame(p = 0f, entering = true, shiftX = 0f, hasDimensions = true)

        val spring = SpringAnimation(FloatValueHolder(0f)).apply {
            spring = SpringForce(PublishPreviewMotionMath.SPRING_SCALE).apply {
                stiffness = PublishPreviewMotionMath.ENTER_STIFFNESS
                dampingRatio = PublishPreviewMotionMath.ENTER_DAMPING
            }
            minimumVisibleChange = PublishPreviewMotionMath.SPRING_MIN_VISIBLE_CHANGE
            addUpdateListener { _, value, _ ->
                if (viewBinding == null) return@addUpdateListener
                val p = (value / PublishPreviewMotionMath.SPRING_SCALE).coerceIn(0f, 1f)
                applyTransitionFrame(p = p, entering = true, shiftX = 0f, hasDimensions = true)
            }
            addEndListener { _, canceled, _, _ ->
                if (activeSpring === this) activeSpring = null
                if (!canceled && viewBinding != null && !isDismissing && !isPredictiveBackActive) {
                    isTransitioning = false
                    applyTransitionFrame(p = 1f, entering = true, shiftX = 0f, hasDimensions = true)
                }
            }
        }
        activeSpring = spring
        spring.start()
    }

    private fun springRestoreFromBackScrub() {
        if (viewBinding == null || isDismissing) return
        activeSpring?.cancel()
        val startP = transitionProgress.coerceIn(0f, 1f)
        val startShiftX = currentShiftX
        if (startP >= 0.999f) {
            isTransitioning = false
            applyTransitionFrame(p = 1f, entering = false, shiftX = 0f, hasDimensions = true)
            return
        }
        val spring = SpringAnimation(FloatValueHolder(startP * PublishPreviewMotionMath.SPRING_SCALE)).apply {
            spring = SpringForce(PublishPreviewMotionMath.SPRING_SCALE).apply {
                stiffness = PublishPreviewMotionMath.CANCEL_STIFFNESS
                dampingRatio = PublishPreviewMotionMath.CANCEL_DAMPING
            }
            minimumVisibleChange = PublishPreviewMotionMath.SPRING_MIN_VISIBLE_CHANGE
            addUpdateListener { _, value, _ ->
                if (viewBinding == null) return@addUpdateListener
                val p = (value / PublishPreviewMotionMath.SPRING_SCALE).coerceIn(0f, 1f)
                val ratio = ((1f - p) / (1f - startP).coerceAtLeast(0.001f)).coerceIn(0f, 1f)
                applyTransitionFrame(p = p, entering = false, shiftX = startShiftX * ratio, hasDimensions = true)
            }
            addEndListener { _, canceled, _, _ ->
                if (activeSpring === this) activeSpring = null
                if (!canceled && viewBinding != null && !isDismissing && !isPredictiveBackActive) {
                    isTransitioning = false
                    applyTransitionFrame(p = 1f, entering = false, shiftX = 0f, hasDimensions = true)
                }
            }
        }
        activeSpring = spring
        spring.start()
    }

    private fun dismissAnimated(confirmPublish: Boolean) {
        if (isDismissing) return
        isDismissing = true
        activeSpring?.cancel()
        activeSpring = null

        fun finishDismiss() {
            if (!isAdded) return
            if (confirmPublish) {
                parentFragmentManager.setFragmentResult(REQUEST_KEY, bundleOf(RESULT_CONFIRM_PUBLISH to true))
            }
            dismissAllowingStateLoss()
        }

        if (viewBinding == null || !motionEnabled()) {
            finishDismiss()
            return
        }

        isTransitioning = true
        animateFabDuringExit = fabShown
        configureSurfacePivot()
        val startP = transitionProgress.coerceIn(0.01f, 1f)
        val startShiftX = currentShiftX

        val spring = SpringAnimation(FloatValueHolder(startP * PublishPreviewMotionMath.SPRING_SCALE)).apply {
            spring = SpringForce(0f).apply {
                stiffness = PublishPreviewMotionMath.EXIT_STIFFNESS
                dampingRatio = PublishPreviewMotionMath.EXIT_DAMPING
            }
            minimumVisibleChange = PublishPreviewMotionMath.SPRING_MIN_VISIBLE_CHANGE
            addUpdateListener { _, value, _ ->
                if (viewBinding == null) return@addUpdateListener
                val p = (value / PublishPreviewMotionMath.SPRING_SCALE).coerceIn(0f, 1f)
                val shiftRatio = (p / startP).coerceIn(0f, 1f)
                applyTransitionFrame(
                    p = p,
                    entering = false,
                    shiftX = startShiftX * shiftRatio,
                    hasDimensions = true,
                )
            }
            addEndListener { _, canceled, _, _ ->
                if (activeSpring === this) activeSpring = null
                if (!canceled) {
                    finishDismiss()
                }
            }
        }
        activeSpring = spring
        spring.start()
    }

    private fun applyTransitionFrame(
        p: Float,
        entering: Boolean,
        shiftX: Float,
        hasDimensions: Boolean,
    ) {
        val b = viewBinding ?: return
        val ctx = b.root.context
        val clamped = p.coerceIn(0f, 1f)
        transitionProgress = clamped
        currentShiftX = shiftX

        b.previewScrim.alpha = PublishPreviewMotionMath.scrimAlpha(clamped, isDarkPalette, entering)

        val surface = b.previewGlassRoot
        val heightPx = if (hasDimensions && surface.height > 0) {
            surface.height.toFloat()
        } else {
            resources.displayMetrics.heightPixels.toFloat()
        }
        val scale = PublishPreviewMotionMath.surfaceScale(clamped)
        surface.scaleX = scale
        surface.scaleY = scale
        surface.translationX = shiftX
        surface.translationY = PublishPreviewMotionMath.surfaceTranslationY(clamped, heightPx, entering)
        surface.alpha = PublishPreviewMotionMath.surfaceAlpha(clamped, entering)

        val maxRadiusPx = ctx.dpF(PublishPreviewMotionMath.MAX_CORNER_RADIUS_DP)
        val radius = PublishPreviewMotionMath.surfaceCornerRadiusPx(clamped, maxRadiusPx)
        val shouldClip = radius > 0.5f
        if (abs(currentCornerRadiusPx - radius) > 0.25f || surface.clipToOutline != shouldClip) {
            currentCornerRadiusPx = if (shouldClip) radius else 0f
            surface.clipToOutline = shouldClip
            surface.invalidateOutline()
        }

        val topAlpha = PublishPreviewMotionMath.topChromeAlpha(clamped, entering)
        val topDy = PublishPreviewMotionMath.topChromeTranslationY(
            clamped,
            ctx.dpF(PublishPreviewMotionMath.TOP_CHROME_OFFSET_DP),
        )
        b.topOverlayColumn.alpha = topAlpha
        b.topOverlayColumn.translationY = topDy
        b.topEndPillRow.alpha = topAlpha
        b.topEndPillRow.translationY = topDy

        val fabBar = b.previewFabBar
        if (entering || animateFabDuringExit) {
            fabBar.animate().cancel()
            val barAlpha = PublishPreviewMotionMath.bottomBarAlpha(clamped, entering)
            val barScale = PublishPreviewMotionMath.bottomBarScale(clamped)
            val barDy = PublishPreviewMotionMath.bottomBarTranslationY(
                clamped,
                ctx.dpF(PublishPreviewMotionMath.BOTTOM_BAR_OFFSET_DP),
            )
            fabBar.visibility = View.VISIBLE
            fabBar.alpha = barAlpha
            fabBar.scaleX = barScale
            fabBar.scaleY = barScale
            fabBar.translationY = barDy
        }
    }

    // ── Chrome & Native ArtworkV3 Setup ─────────────────────────────────────

    private fun setupLiquidGlassQuality() {
        val qualityOrdinal = arguments?.getInt(ARG_LIQUID_GLASS_QUALITY, 0) ?: 0
        val quality = WitLiquidGlassQuality.fromOrdinal(qualityOrdinal)
        binding.previewGlassRoot.quality = quality
        binding.topScrollEdge.quality = quality
    }

    private val collapsePillClickListener = View.OnClickListener { anchor ->
        if (!pagesExpanded) return@OnClickListener
        WitHaptics.springLift(anchor)
        collapsePages()
    }

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener {
            dismissAnimated(confirmPublish = false)
        }
    }

    private fun setupBottomGlassBar(palette: V3Palette, canPublishNow: Boolean) {
        val fabBar = binding.previewFabBar
        fabBar.material = WitLiquidGlassView.Material.REGULAR
        fabBar.tone = WitLiquidGlassView.Tone.THEME
        val contentColor = fabBar.contentColor
        binding.previewActionBackIcon.imageTintList = ColorStateList.valueOf(contentColor)
        binding.previewActionBackText.setTextColor(contentColor)
        binding.previewFabDivider.setBackgroundColor(V3Palette.withAlpha(contentColor, 0.20f))

        val publishTint = if (canPublishNow) palette.textAccent else V3Palette.withAlpha(contentColor, 0.56f)
        binding.previewActionPublishIcon.imageTintList = ColorStateList.valueOf(publishTint)
        binding.previewActionPublishText.setTextColor(publishTint)
        binding.previewActionPublishText.text = if (canPublishNow) {
            getString(R.string.publish_preview_confirm_publish)
        } else {
            getString(R.string.publish_preview_incomplete_short)
        }

        binding.previewActionBack.pressScale()
        binding.previewActionBack.setOnClickListener {
            WitHaptics.tick(it)
            dismissAnimated(confirmPublish = false)
        }
        binding.previewActionPublish.pressScale()
        binding.previewActionPublish.setOnClickListener {
            WitHaptics.selection(it)
            dismissAnimated(confirmPublish = true)
        }
    }

    private fun setupRecycler(palette: V3Palette) {
        val rv = binding.previewRecycler
        rv.layoutManager = LinearLayoutManager(rv.context)
        rv.itemAnimator = null
        val sectionAdapter = PreviewSectionAdapter(palette)
        adapter = sectionAdapter
        rv.adapter = sectionAdapter
        sectionAdapter.submit(buildRows())

        rv.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    syncTopScrollEdgeAlpha()
                    refreshPageProgressPill()
                    if (isTransitioning || isDismissing) return
                    val reachedBottom = !recyclerView.canScrollVertically(1)
                    if (reachedBottom) {
                        showFabBar()
                    } else if (dy > 8) {
                        hideFabBar()
                    } else if (dy < -8) {
                        showFabBar()
                    }
                }
            },
        )
    }

    private fun setupTopScrollEdgeAndPills() {
        syncTopScrollEdgeAnchor()
        syncTopScrollEdgeAlpha()

        val pillGap = 8.ppppx
        binding.topOverlayColumn.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
            if (bottom == oldBottom || viewBinding == null) return@addOnLayoutChangeListener
            syncTopScrollEdgeAnchor()
            val lp = binding.topEndPillRow.layoutParams as FrameLayout.LayoutParams
            val target = bottom + pillGap
            if (lp.topMargin != target) {
                lp.topMargin = target
                binding.topEndPillRow.layoutParams = lp
            }
        }
    }

    private fun applySystemInsets() {
        val ctx = binding.root.context
        ViewCompat.setOnApplyWindowInsetsListener(binding.toolbar) { v, windowInsets ->
            val top = windowInsets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            v.setPadding(v.paddingLeft, top, v.paddingRight, v.paddingBottom)
            syncTopScrollEdgeAnchor(top)
            windowInsets
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.previewRecycler) { v, windowInsets ->
            val navBottom = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val bottomSpace = navBottom + ctx.dp(96)
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, bottomSpace)

            val fabLp = binding.previewFabBar.layoutParams as FrameLayout.LayoutParams
            val targetMargin = navBottom + ctx.dp(24)
            if (fabLp.bottomMargin != targetMargin) {
                fabLp.bottomMargin = targetMargin
                binding.previewFabBar.layoutParams = fabLp
            }
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    private fun syncTopScrollEdgeAnchor(statusBarTopPx: Int = lastStatusBarTopPx) {
        if (viewBinding == null) return
        if (statusBarTopPx > 0) lastStatusBarTopPx = statusBarTopPx
        val edge = binding.topScrollEdge
        edge.isVisible = true
        edge.tone = WitLiquidGlassView.Tone.THEME
        edge.scrimColor = edge.context.getColor(R.color.v3_bg)
        val overlayH = binding.topOverlayColumn.height
        val fallbackH = (lastStatusBarTopPx.takeIf { it > 0 } ?: 32.ppppx) + 56.ppppx
        edge.anchorHeightPx = if (overlayH > 0) overlayH else fallbackH
    }

    private fun syncTopScrollEdgeAlpha() {
        if (viewBinding == null) return
        val edge = binding.topScrollEdge
        val fadeRangePx = 40.ppppx.coerceAtLeast(1)
        val scrolledPx = computeScrolledFromTop(binding.previewRecycler, fadeRangePx)
        val targetAlpha = (scrolledPx.toFloat() / fadeRangePx.toFloat()).coerceIn(0f, 1f)
        val wasZero = edge.alpha <= 0f
        if (abs(edge.alpha - targetAlpha) > 0.004f) {
            edge.alpha = targetAlpha
            if (wasZero != (targetAlpha <= 0f)) {
                (edge.parent as? View)?.invalidate()
            }
        }
    }

    private fun computeScrolledFromTop(rv: RecyclerView, maxNeededPx: Int): Int {
        if (maxNeededPx <= 0 || !rv.canScrollVertically(-1)) return 0
        val lm = rv.layoutManager ?: return 0
        val child0 = lm.findViewByPosition(0) ?: return maxNeededPx
        val topMargin = (child0.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
        val firstStart = lm.getDecoratedTop(child0) - topMargin
        val scrolled = (lm.paddingTop - firstStart).coerceAtLeast(0)
        return scrolled.coerceAtMost(maxNeededPx)
    }

    private fun buildRows(): List<PreviewRow> {
        val rows = ArrayList<PreviewRow>()
        val media = draft.media
        if (media.isEmpty()) {
            rows.add(PreviewRow.EmptyArtwork)
        } else {
            val collapsible = PublishArtworkPreviewMapper.shouldCollapseMultiPage(media.size)
            val visibleCount = if (collapsible && !pagesExpanded) 1 else media.size
            for (i in 0 until visibleCount) {
                rows.add(PreviewRow.Page(media[i], pageIndex = i, totalPages = media.size))
            }
        }
        rows.add(PreviewRow.Hero)
        rows.add(PreviewRow.Artist)
        if (draft.caption.isNotBlank()) {
            rows.add(PreviewRow.Description(draft.caption))
        }
        rows.add(PreviewRow.Tags)
        rows.add(PreviewRow.Stats)
        rows.add(PreviewRow.DetailPanel)
        return rows
    }

    private fun expandPages() {
        if (pagesExpanded) return
        pagesExpanded = true
        showCollapsePill(animate = true)
        adapter?.submit(buildRows())
        binding.previewRecycler.post { refreshPageProgressPill() }
    }

    private fun collapsePages() {
        if (!pagesExpanded) return
        val viewingPages = isViewingPages()
        pagesExpanded = false
        val pill = binding.collapsePill
        pill.animate().cancel()
        syncTopEndPill()
        pill.animate()
            .alpha(0f)
            .setDuration(FADE_MS)
            .withEndAction {
                if (viewBinding == null) return@withEndAction
                pill.visibility = View.GONE
                pill.alpha = 1f
                syncTopEndPill()
            }
            .start()
        adapter?.submit(buildRows())
        if (viewingPages) {
            binding.previewRecycler.scrollToPosition(0)
        }
        binding.previewRecycler.post {
            syncTopScrollEdgeAlpha()
            refreshPageProgressPill()
        }
    }

    private fun isViewingPages(): Boolean {
        val rv = binding.previewRecycler
        val rows = adapter?.items ?: return true
        val lm = rv.layoutManager ?: return true
        for (i in 0 until rv.childCount) {
            if (rows.getOrNull(lm.getPosition(rv.getChildAt(i))) is PreviewRow.Page) return true
        }
        return false
    }

    private fun showCollapsePill(animate: Boolean) {
        val pill = binding.collapsePill
        pill.animate().cancel()
        pill.alpha = if (animate) 0f else 1f
        pill.visibility = View.VISIBLE
        syncTopEndPill()
        if (animate) {
            pill.animate().alpha(1f).setDuration(FADE_MS).start()
        }
    }

    private fun refreshPageProgressPill() {
        if (viewBinding == null) return
        val total = draft.media.size
        val pill = binding.pageProgressPill
        if (total <= 1) {
            pill.visibility = View.GONE
            syncTopEndPill()
            return
        }
        val rv = binding.previewRecycler
        val rows = adapter?.items ?: return
        val lm = rv.layoutManager ?: return
        val anchorY = binding.topOverlayColumn.bottom
        var current = -1
        var firstVisible = -1
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            val page = rows.getOrNull(lm.getPosition(child)) as? PreviewRow.Page ?: continue
            if (firstVisible < 0 || page.pageIndex < firstVisible) firstVisible = page.pageIndex
            if (child.top <= anchorY && page.pageIndex > current) current = page.pageIndex
        }
        val active = if (current >= 0) current else firstVisible
        if (active >= 0) {
            pill.text = "${active + 1} / $total"
            pill.visibility = View.VISIBLE
        } else {
            pill.visibility = View.GONE
        }
        syncTopEndPill()
    }

    private fun syncTopEndPill() {
        if (viewBinding == null) return
        val hasCollapse = binding.collapsePill.isVisible
        val hasProgress = binding.pageProgressPill.isVisible
        val canCollapse = hasCollapse && pagesExpanded
        binding.topEndPillGap.isVisible = hasCollapse && hasProgress
        val row = binding.topEndPillRow
        row.isVisible = hasCollapse || hasProgress
        if (canCollapse) {
            if (!row.hasOnClickListeners() || !row.isClickable) {
                row.setOnClickListener(collapsePillClickListener)
                row.isFocusable = true
            }
        } else if (row.hasOnClickListeners() || row.isClickable || row.isFocusable) {
            row.setOnClickListener(null)
            row.isClickable = false
            row.isFocusable = false
        }
    }

    private fun hideFabBar() {
        if (!fabShown || viewBinding == null) return
        fabShown = false
        val fabBar = binding.previewFabBar
        fabBar.animate().cancel()
        val hiddenTranslation = fabBar.height + 100f
        fabBar.animate()
            .translationY(hiddenTranslation)
            .alpha(0f)
            .setDuration(FAB_ANIM_MS)
            .withEndAction {
                if (viewBinding != null && !fabShown) fabBar.visibility = View.INVISIBLE
            }
            .start()
    }

    private fun showFabBar() {
        if (fabShown || viewBinding == null) return
        fabShown = true
        val fabBar = binding.previewFabBar
        fabBar.animate().cancel()
        fabBar.visibility = View.VISIBLE
        fabBar.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(FAB_ANIM_MS)
            .start()
    }

    private fun pageMaxHeight(): Int = (resources.displayMetrics.heightPixels * 0.7f).toInt()

    // ── Section Adapter reusing ArtworkV3's exact XML layouts ────────────────

    private sealed class PreviewRow {
        data object EmptyArtwork : PreviewRow()
        data class Page(val item: PublishMediaItem, val pageIndex: Int, val totalPages: Int) : PreviewRow()
        data object Hero : PreviewRow()
        data object Artist : PreviewRow()
        data class Description(val caption: String) : PreviewRow()
        data object Tags : PreviewRow()
        data object Stats : PreviewRow()
        data object DetailPanel : PreviewRow()
    }

    private inner class PreviewSectionAdapter(
        private val palette: V3Palette,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        var items: List<PreviewRow> = emptyList()
            private set

        @SuppressLint("NotifyDataSetChanged")
        fun submit(newItems: List<PreviewRow>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun getItemViewType(position: Int): Int = when (items[position]) {
            PreviewRow.EmptyArtwork -> TYPE_EMPTY_ARTWORK
            is PreviewRow.Page -> TYPE_PAGE
            PreviewRow.Hero -> TYPE_HERO
            PreviewRow.Artist -> TYPE_ARTIST
            is PreviewRow.Description -> TYPE_DESC
            PreviewRow.Tags -> TYPE_TAGS
            PreviewRow.Stats -> TYPE_STATS
            PreviewRow.DetailPanel -> TYPE_DETAIL_PANEL
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return when (viewType) {
                TYPE_EMPTY_ARTWORK -> EmptyArtworkHolder(parent.context)
                TYPE_PAGE -> PageHolder(RecyIllustDetailBinding.inflate(inflater, parent, false))
                TYPE_HERO -> HeroHolder(SectionV3HeroBinding.inflate(inflater, parent, false))
                TYPE_ARTIST -> ArtistHolder(SectionV3ArtistBinding.inflate(inflater, parent, false))
                TYPE_DESC -> DescHolder(SectionV3DescriptionBinding.inflate(inflater, parent, false))
                TYPE_TAGS -> TagsHolder(SectionV3TagsBinding.inflate(inflater, parent, false))
                TYPE_STATS -> StatsHolder(SectionV3StatsBinding.inflate(inflater, parent, false))
                TYPE_DETAIL_PANEL -> DetailPanelHolder(SectionV3DetailPanelBinding.inflate(inflater, parent, false))
                else -> error("Unknown preview section viewType=$viewType")
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = items[position]) {
                PreviewRow.EmptyArtwork -> Unit
                is PreviewRow.Page -> (holder as PageHolder).bind(row)
                PreviewRow.Hero -> (holder as HeroHolder).bind()
                PreviewRow.Artist -> (holder as ArtistHolder).bind()
                is PreviewRow.Description -> (holder as DescHolder).bind(row.caption)
                PreviewRow.Tags -> (holder as TagsHolder).bind()
                PreviewRow.Stats -> (holder as StatsHolder).bind()
                PreviewRow.DetailPanel -> (holder as DetailPanelHolder).bind()
            }
        }

        private inner class EmptyArtworkHolder(ctx: Context) : RecyclerView.ViewHolder(
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(-1, -2)

                val stage = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setBackgroundColor(ctx.color(R.color.loading_placeholder))
                    minimumHeight = ctx.dp(300)
                    setPadding(ctx.dp(24), ctx.dp(72), ctx.dp(24), ctx.dp(40))
                }
                stage.addView(
                    ImageView(ctx).apply {
                        setImageResource(R.drawable.ic_publish_illust_24)
                        imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_3))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)),
                )
                stage.addView(
                    ctx.label(getString(R.string.publish_preview_no_artwork), 14f, 600, ctx.color(R.color.v3_text_2))
                        .apply { gravity = Gravity.CENTER },
                    LinearLayout.LayoutParams(-2, -2).apply { topMargin = ctx.dp(10) },
                )
                addView(stage, LinearLayout.LayoutParams(-1, -2))
                addView(
                    View(ctx).apply { setBackgroundColor(ctx.color(R.color.divider_color)) },
                    LinearLayout.LayoutParams(-1, ctx.resources.getDimensionPixelSize(R.dimen.hair_line_width)),
                )
            },
        )

        private inner class PageHolder(
            val b: RecyIllustDetailBinding,
        ) : RecyclerView.ViewHolder(b.root) {

            private var expandOverlayRoot: FrameLayout? = null
            private var expandPill: View? = null
            private var expandLabel: TextView? = null

            @SuppressLint("ClickableViewAccessibility")
            fun bind(row: PreviewRow.Page) {
                val ctx = b.root.context
                b.illust.setFitPortraitInViewport(true)
                b.progressLayout.root.isVisible = false
                b.reload.isVisible = false
                b.illustHd.isVisible = false

                // Match IllustAdapter.applyPixelSize & CollapsibleIllustAdapter.floorCoverHeight
                val maxH = pageMaxHeight()
                val screenW = resources.displayMetrics.widthPixels
                val isCollapsible = PublishArtworkPreviewMapper.shouldCollapseMultiPage(row.totalPages)
                val w = row.item.width
                val h = row.item.height
                if (w > 0 && h > 0) {
                    val ratio = h.toFloat() / w.toFloat()
                    val naturalH = (screenW * ratio).toInt()
                    val coverFloorH = lastStatusBarTopPx + ctx.dp(120)
                    val shouldPadSingle = row.pageIndex == 0 && row.totalPages == 1 && maxH > 0 && naturalH < maxH
                    val shouldFloorCover = row.pageIndex == 0 && isCollapsible && !pagesExpanded && naturalH < coverFloorH
                    if (shouldPadSingle || shouldFloorCover) {
                        b.illust.setHeightRatio(0f)
                        val lp = b.illust.layoutParams
                        val target = if (maxH > 0) maxH else coverFloorH
                        if (lp != null && lp.height != target) {
                            lp.height = target
                            b.illust.layoutParams = lp
                        }
                    } else {
                        b.illust.setHeightRatio(ratio)
                    }
                } else {
                    b.illust.setHeightRatio(0f)
                    val lp = b.illust.layoutParams
                    val fallback = ctx.dp(280)
                    if (lp != null && lp.height != fallback) {
                        lp.height = fallback
                        b.illust.layoutParams = lp
                    }
                }

                Glide.with(this@PublishArtworkPreviewDialog)
                    .load(Uri.parse(row.item.uriString))
                    .into(b.illust)

                b.illust.setOnClickListener {
                    PublishMediaLightboxDialog.show(
                        fm = childFragmentManager,
                        items = draft.media,
                        index = row.pageIndex,
                        readOnly = true,
                    )
                }

                // Multi-page 3P+ collapse overlay matching CollapsibleIllustAdapter
                val showExpand = row.pageIndex == 0 && isCollapsible && !pagesExpanded
                if (showExpand) {
                    ensureExpandOverlay()
                    val overlay = expandOverlayRoot ?: return
                    val pill = expandPill ?: return
                    val label = expandLabel ?: return
                    overlay.animate().cancel()
                    overlay.visibility = View.VISIBLE
                    overlay.alpha = 1f
                    label.text = ctx.getString(R.string.v3_expand_all_pages_title, row.totalPages - 1)
                    pill.setOnTouchListener { v, event ->
                        when (event.action) {
                            MotionEvent.ACTION_DOWN ->
                                v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(120)
                                    .setInterpolator(DecelerateInterpolator()).start()
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                                v.animate().scaleX(1f).scaleY(1f).setDuration(160)
                                    .setInterpolator(DecelerateInterpolator()).start()
                        }
                        false
                    }
                    pill.setOnClickListener {
                        WitHaptics.selection(it)
                        overlay.animate()
                            .alpha(0f)
                            .setDuration(FADE_MS)
                            .withEndAction {
                                overlay.visibility = View.GONE
                                overlay.alpha = 1f
                            }
                            .start()
                        expandPages()
                    }
                } else {
                    expandOverlayRoot?.let { overlay ->
                        overlay.animate().cancel()
                        overlay.visibility = View.GONE
                        overlay.alpha = 1f
                    }
                }
            }

            private fun ensureExpandOverlay() {
                if (expandOverlayRoot != null) return
                val stub = b.root.findViewById<ViewStub>(R.id.expand_overlay_stub) ?: return
                stub.inflate()
                expandOverlayRoot = b.root.findViewById(R.id.expand_overlay)
                expandPill = b.root.findViewById(R.id.expand_pill)
                expandLabel = b.root.findViewById(R.id.expand_label)
                b.root.findViewById<View>(R.id.comic_reader_pill)?.isVisible = false
                b.root.findViewById<View>(R.id.ai_upscale_pill)?.isVisible = false
                b.root.findViewById<View>(R.id.ai_rembg_pill)?.isVisible = false
            }
        }

        private inner class HeroHolder(
            val b: SectionV3HeroBinding,
        ) : RecyclerView.ViewHolder(b.root) {

            fun bind() {
                val ctx = b.root.context
                b.heroTitle.text = draft.title.trim().ifEmpty { getString(R.string.publish_preview_untitled) }
                b.metaType.text = ctx.getString(PublishArtworkPreviewMapper.workTypeLabelRes(draft.workType))
                val ext = PublishArtworkPreviewMapper.coverExtension(draft)
                b.metaExt.isVisible = ext != null
                b.metaExtSep.isVisible = ext != null
                if (ext != null) b.metaExt.text = ext
                b.metaDate.text = formattedNow
                val pageCount = draft.media.size.coerceAtLeast(1)
                b.metaPages.text = if (pageCount == 1) {
                    ctx.getString(R.string.v3_page_count_one)
                } else {
                    ctx.getString(R.string.v3_page_count_many, pageCount)
                }
                b.metaTranslateContainer.isVisible = false
            }
        }

        private inner class ArtistHolder(
            val b: SectionV3ArtistBinding,
        ) : RecyclerView.ViewHolder(b.root) {

            fun bind() {
                val user = SessionManager.loggedInUser
                val name = user?.name?.takeIf { it.isNotBlank() }
                    ?: SessionManager.accountName?.takeIf { it.isNotBlank() }
                    ?: "pixiv"
                val handle = user?.account?.takeIf { it.isNotBlank() }
                    ?: SessionManager.accountName.orEmpty()
                b.artistName.text = name
                b.artistHandle.text = if (handle.isNotBlank()) "@$handle" else ""
                b.artistHandle.isVisible = handle.isNotBlank()
                if (user != null) {
                    b.artistAvatar.binding_loadUserIcon(user)
                } else {
                    b.artistAvatar.setImageResource(R.drawable.no_profile)
                }
                b.premiumBadge.isVisible = user?.is_premium == true
                b.followBtn.isVisible = false
                val bio = user?.comment?.takeIf { it.isNotBlank() }
                b.artistBio.isVisible = bio != null
                if (bio != null) b.artistBio.text = bio
            }
        }

        private inner class DescHolder(
            val b: SectionV3DescriptionBinding,
        ) : RecyclerView.ViewHolder(b.root) {

            private var fullText: CharSequence = ""

            fun bind(caption: String) {
                b.descDownload.isVisible = false
                b.descTranslateContainer.isVisible = false
                b.descRestrictedActions.isVisible = false
                fullText = HtmlCompat.fromHtml(
                    PublishArtworkPreviewMapper.captionToHtml(caption),
                    HtmlCompat.FROM_HTML_MODE_COMPACT,
                )
                applyCollapseState()
                b.descToggle.setOnClickListener {
                    descExpanded = !descExpanded
                    applyCollapseState()
                }
            }

            private fun applyCollapseState() {
                b.description.maxLines = if (descExpanded) Int.MAX_VALUE else DESC_COLLAPSED_LINES
                b.description.text = fullText
                b.description.scrollTo(0, 0)
                b.descToggle.setText(if (descExpanded) R.string.v3_desc_collapse else R.string.v3_desc_expand)
                (b.description.getTag(R.id.v3_desc_predraw_listener) as? OneShotPreDrawListener)?.removeListener()
                lateinit var req: OneShotPreDrawListener
                req = b.description.doOnPreDraw {
                    if (b.description.getTag(R.id.v3_desc_predraw_listener) !== req) return@doOnPreDraw
                    b.description.setTag(R.id.v3_desc_predraw_listener, null)
                    val layout = b.description.layout ?: return@doOnPreDraw
                    val overflow = layout.lineCount > DESC_COLLAPSED_LINES
                    b.descToggle.isVisible = overflow
                    if (!descExpanded && overflow) {
                        val end = layout.getLineEnd(DESC_COLLAPSED_LINES - 1).coerceIn(0, fullText.length)
                        b.description.text = fullText.subSequence(0, end).trimEnd()
                    }
                }
                b.description.setTag(R.id.v3_desc_predraw_listener, req)
            }
        }

        private inner class TagsHolder(
            val b: SectionV3TagsBinding,
        ) : RecyclerView.ViewHolder(b.root) {

            private var emptyHintView: TextView? = null

            init {
                // 预览态不订阅本地同义词词典数据库，直接移除该附加视图避免 attach 时启动监听。
                (b.synonymMatch.parent as? ViewGroup)?.removeView(b.synonymMatch)
            }

            fun bind() {
                val ctx = b.root.context
                val displayTags = PublishArtworkPreviewMapper.displayTags(draft)
                b.tagsFlow.overflowActionIcon = null
                b.tagsFlow.overflowActionText = null
                b.tagsFlow.onOverflowClick = null
                b.tagsFlow.onPinTag = null
                b.tagsFlow.onViewAuthorWorks = null
                b.tagsFlow.onTagClick = { name -> Common.copy(ctx, name) }
                b.tagsFlow.onTagLongClick = { name -> Common.copy(ctx, name) }

                if (displayTags.isEmpty()) {
                    b.tagsFlow.isVisible = false
                    val hint = emptyHintView ?: ctx.label(
                        getString(R.string.publish_preview_no_tags),
                        13f,
                        400,
                        ctx.color(R.color.v3_text_3),
                    ).apply {
                        lineHeightRatio(1.4f)
                        b.root.addView(this, LinearLayout.LayoutParams(-1, -2))
                        emptyHintView = this
                    }
                    hint.isVisible = true
                } else {
                    emptyHintView?.isVisible = false
                    b.tagsFlow.isVisible = true
                    b.tagsFlow.setItems(displayTags)
                }
            }
        }

        private inner class StatsHolder(
            val b: SectionV3StatsBinding,
        ) : RecyclerView.ViewHolder(b.root) {

            fun bind() {
                val fmt = NumberFormat.getNumberInstance()
                b.statViews.text = fmt.format(0)
                b.statBookmarks.text = fmt.format(0)
            }
        }

        private inner class DetailPanelHolder(
            val b: SectionV3DetailPanelBinding,
        ) : RecyclerView.ViewHolder(b.root) {

            fun bind() {
                val ctx = b.root.context
                b.detailGrid.removeAllViews()
                buildDetailChips(ctx, b)
                applyDetailPanelExpanded(b.detailGrid, b.detailArrow, detailPanelExpanded, animate = false)
                b.detailHeader.setOnClickListener {
                    detailPanelExpanded = !detailPanelExpanded
                    applyDetailPanelExpanded(b.detailGrid, b.detailArrow, detailPanelExpanded, animate = true)
                }
            }

            private fun buildDetailChips(ctx: Context, b: SectionV3DetailPanelBinding) {
                fun s(resId: Int) = ctx.getString(resId)
                val uid = SessionManager.loggedInUser?.id?.takeIf { it > 0L }?.toString()
                    ?: SessionManager.loggedInUid.takeIf { it > 0L }?.toString()
                    ?: "--"
                val visText = when (draft.visibility) {
                    PublishVisibility.PUBLIC -> s(R.string.publish_vis_public_title)
                    PublishVisibility.LOGIN_ONLY -> s(R.string.publish_vis_login_title)
                    PublishVisibility.MYPIXIV -> s(R.string.publish_vis_mypixiv_title)
                    PublishVisibility.PRIVATE -> s(R.string.publish_vis_private_title)
                }
                val interactionParts = buildList {
                    add(
                        if (draft.commentsEnabled) {
                            s(R.string.publish_adv_summary_comments_on)
                        } else {
                            s(R.string.publish_adv_summary_comments_off)
                        },
                    )
                    add(
                        if (draft.allowOthersEditTags) {
                            s(R.string.publish_adv_summary_tag_edit_on)
                        } else {
                            s(R.string.publish_adv_summary_tag_edit_off)
                        },
                    )
                }

                val chips = listOf(
                    DetailChipSpec(s(R.string.v3_detail_artwork_id), s(R.string.publish_preview_pending_id), DetailChipTone.ACCENT_MONO),
                    DetailChipSpec(s(R.string.v3_detail_user_id), uid, DetailChipTone.ACCENT_MONO),
                    DetailChipSpec(
                        s(R.string.v3_detail_type),
                        s(PublishArtworkPreviewMapper.workTypeLabelRes(draft.workType)),
                        DetailChipTone.DEFAULT,
                    ),
                    DetailChipSpec(
                        s(R.string.v3_detail_resolution),
                        PublishArtworkPreviewMapper.coverResolutionText(draft),
                        DetailChipTone.DEFAULT,
                    ),
                    DetailChipSpec(s(R.string.v3_detail_pages), draft.media.size.toString(), DetailChipTone.DEFAULT),
                    DetailChipSpec(
                        s(R.string.v3_detail_ai),
                        if (draft.aiType == PublishAiType.AI_GENERATED) s(R.string.v3_detail_ai_yes) else s(R.string.v3_detail_ai_no),
                        if (draft.aiType == PublishAiType.AI_GENERATED) DetailChipTone.AI_YES else DetailChipTone.AI_NO,
                    ),
                    DetailChipSpec(
                        s(R.string.v3_detail_restriction),
                        when (draft.ageRating) {
                            PublishAgeRating.R18 -> "R-18"
                            PublishAgeRating.R18G -> "R-18G"
                            PublishAgeRating.ALL_AGES -> s(R.string.v3_detail_all_ages)
                        },
                        if (draft.ageRating != PublishAgeRating.ALL_AGES) DetailChipTone.RESTRICTED else DetailChipTone.ALL_AGES,
                    ),
                    DetailChipSpec(s(R.string.v3_detail_published), formattedNow, DetailChipTone.DEFAULT),
                    DetailChipSpec(s(R.string.publish_preview_detail_visibility), visText, DetailChipTone.DEFAULT),
                    DetailChipSpec(
                        s(R.string.publish_preview_detail_interaction),
                        interactionParts.joinToString(" · "),
                        DetailChipTone.DEFAULT,
                    ),
                )

                for (i in chips.indices step 2) {
                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        if (i > 0) {
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply { topMargin = 8.ppppx }
                        }
                    }
                    row.addView(createDetailChip(ctx, chips[i]))
                    if (i + 1 < chips.size) {
                        row.addView(
                            View(ctx).apply {
                                layoutParams = LinearLayout.LayoutParams(8.ppppx, 1)
                            },
                        )
                        row.addView(createDetailChip(ctx, chips[i + 1]))
                    }
                    b.detailGrid.addView(row)
                }
            }

            private fun createDetailChip(ctx: Context, spec: DetailChipSpec): LinearLayout =
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.v3_detail_chip_bg)
                    setPadding(12.ppppx, 10.ppppx, 12.ppppx, 10.ppppx)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(
                        TextView(ctx).apply {
                            text = spec.label.uppercase(Locale.getDefault())
                            textSize = 9f
                            setTextColor(ctx.getColor(R.color.v3_text_3))
                            letterSpacing = 0.08f
                            alpha = 0.7f
                        },
                    )
                    addView(
                        TextView(ctx).apply {
                            text = spec.value
                            textSize = 13f
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            setTypeface(
                                if (spec.tone == DetailChipTone.ACCENT_MONO) Typeface.MONOSPACE else typeface,
                                Typeface.BOLD,
                            )
                            setTextColor(
                                when (spec.tone) {
                                    DetailChipTone.ACCENT_MONO -> palette.textAccent
                                    DetailChipTone.AI_YES -> ctx.getColor(R.color.v3_purple)
                                    DetailChipTone.AI_NO -> ctx.getColor(R.color.v3_green)
                                    DetailChipTone.RESTRICTED -> ctx.getColor(R.color.v3_pink)
                                    DetailChipTone.ALL_AGES -> ctx.getColor(R.color.v3_blue)
                                    DetailChipTone.DEFAULT -> ctx.getColor(R.color.v3_text_1)
                                },
                            )
                            alpha = if (spec.tone == DetailChipTone.ACCENT_MONO) 1f else 0.8f
                        },
                    )
                    setOnClickListener { Common.copy(ctx, spec.value) }
                }
        }
    }

    private enum class DetailChipTone {
        ACCENT_MONO,
        AI_YES,
        AI_NO,
        RESTRICTED,
        ALL_AGES,
        DEFAULT,
    }

    private data class DetailChipSpec(
        val label: String,
        val value: String,
        val tone: DetailChipTone,
    )

    companion object {
        const val TAG = "PublishArtworkPreviewDialog"
        const val REQUEST_KEY = "publish_preview_request"
        const val RESULT_CONFIRM_PUBLISH = "confirm_publish"
        private const val ARG_DRAFT_JSON = "draft_json"
        private const val ARG_ANCHOR_X = "anchor_x"
        private const val ARG_LIQUID_GLASS_QUALITY = "liquid_glass_quality"
        private const val STATE_PAGES_EXPANDED = "pages_expanded"
        private const val STATE_DESC_EXPANDED = "desc_expanded"
        private const val STATE_DETAIL_EXPANDED = "detail_expanded"
        private const val DESC_COLLAPSED_LINES = 5
        private const val FADE_MS = 220L
        private const val FAB_ANIM_MS = 200L

        private const val TYPE_EMPTY_ARTWORK = 0
        private const val TYPE_PAGE = 1
        private const val TYPE_HERO = 2
        private const val TYPE_ARTIST = 3
        private const val TYPE_DESC = 4
        private const val TYPE_TAGS = 5
        private const val TYPE_STATS = 6
        private const val TYPE_DETAIL_PANEL = 7

        fun show(
            fm: FragmentManager,
            draft: PublishDraftData,
            anchorView: View? = null,
            liquidGlassQualityOrdinal: Int = 0,
        ) {
            if (fm.isStateSaved || fm.findFragmentByTag(TAG) != null) return
            val anchorX = anchorView?.let { v ->
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                loc[0] + v.width * 0.5f
            } ?: -1f
            PublishArtworkPreviewDialog().apply {
                arguments = bundleOf(
                    ARG_DRAFT_JSON to PublishDraftCodec.encode(draft),
                    ARG_ANCHOR_X to anchorX,
                    ARG_LIQUID_GLASS_QUALITY to liquidGlassQualityOrdinal,
                )
            }.show(fm, TAG)
        }
    }
}
