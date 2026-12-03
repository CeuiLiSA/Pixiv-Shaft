package ceui.pixiv.ui.yearreview

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.ViewGroupCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import ceui.lisa.R
import ceui.lisa.activities.SearchActivity
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.utils.Common
import ceui.lisa.utils.Params
import ceui.pixiv.shaftapi.YearInReviewItem
import ceui.pixiv.ui.artlist.ArtlistNavigation
import ceui.pixiv.ui.common.openNovelDetail
import ceui.pixiv.ui.common.openUserActivity
import ceui.pixiv.ui.detail.IllustSeriesFragment
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.novel.NovelSeriesFragment
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.setTextWithIcon
import ceui.pixiv.witstudio.theme.shape
import dagger.hilt.android.AndroidEntryPoint
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import timber.log.Timber

@AndroidEntryPoint
class YearInReviewFragment : Fragment(R.layout.fragment_year_in_review) {

    private val model by viewModels<YearInReviewViewModel>()

    private lateinit var palette: V3Palette
    private lateinit var backdrop: YearInReviewBackdropView
    private lateinit var pager: ViewPager2
    private lateinit var stateHost: FrameLayout
    private lateinit var topChrome: LinearLayout
    private lateinit var bottomChrome: FrameLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var progressBar: YearInReviewProgressBarView
    private lateinit var headerBar: LinearLayout
    private lateinit var counterPill: TextView
    private lateinit var shareBtn: FrameLayout
    private lateinit var shareIcon: ImageView
    private lateinit var closeBtn: FrameLayout
    private lateinit var closeIcon: ImageView
    private lateinit var prevBtn: FrameLayout
    private lateinit var prevIcon: ImageView
    private lateinit var swipeHint: TextView
    private lateinit var primaryBtn: TextView

    private lateinit var adapter: YearInReviewStoryAdapter
    private var renderedReadyState: YearInReviewState.Ready? = null
    private var currentPages: List<YearInReviewPage> = emptyList()
    private var currentColors: List<YearInReviewChapterColors> = emptyList()
    private var currentYear: Int = 2026
    private var exporting: Boolean = false
    private var restoringPage: Boolean = false
    private var pendingLegacySave: Pair<View, YearInReviewPage>? = null
    private var topBasePaddingPx: Int = 0
    private var bottomBasePaddingPx: Int = 0

    private val legacyStoragePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val pending = pendingLegacySave
        pendingLegacySave = null
        if (!isAdded || pending == null) return@registerForActivityResult
        if (granted) {
            savePoster(pending.first, pending.second)
        } else {
            Common.showToast(getString(R.string.year_review_share_failed))
        }
    }

    private val pageCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageScrolled(position: Int, positionOffset: Float, positionOffsetPixels: Int) {
            backdrop.setScrollProgress(position, positionOffset)
        }

        override fun onPageSelected(position: Int) {
            if (currentPages.isEmpty() || restoringPage) return
            val clamped = position.coerceIn(0, currentPages.lastIndex)
            model.setCurrentPage(clamped)
            if (motionEnabled()) {
                pager.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            updateChromeForPage(clamped, animateProgress = true)
            triggerEntranceForPage(clamped)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        palette = V3Palette.from(requireContext())

        backdrop = view.findViewById(R.id.year_review_backdrop)
        pager = view.findViewById(R.id.year_review_pager)
        stateHost = view.findViewById(R.id.year_review_state_host)
        topChrome = view.findViewById(R.id.year_review_top_chrome)
        bottomChrome = view.findViewById(R.id.year_review_bottom_chrome)
        bottomBar = view.findViewById(R.id.year_review_bottom_bar)
        progressBar = view.findViewById(R.id.year_review_progress)
        headerBar = view.findViewById(R.id.year_review_header_bar)
        counterPill = view.findViewById(R.id.year_review_counter_pill)
        shareBtn = view.findViewById(R.id.year_review_share_btn)
        shareIcon = view.findViewById(R.id.year_review_share_icon)
        closeBtn = view.findViewById(R.id.year_review_close_btn)
        closeIcon = view.findViewById(R.id.year_review_close_icon)
        prevBtn = view.findViewById(R.id.year_review_prev_btn)
        prevIcon = view.findViewById(R.id.year_review_prev_icon)
        swipeHint = view.findViewById(R.id.year_review_swipe_hint)
        primaryBtn = view.findViewById(R.id.year_review_primary_btn)

        topBasePaddingPx = topChrome.paddingTop
        bottomBasePaddingPx = bottomChrome.paddingBottom

        setupSystemBars(view)
        setupResponsiveChromeWidth()
        setupPager()
        setupControls()

        val initialColors = YearInReviewChapterColors.forChapter(palette, ChapterTone.COVER)
        backdrop.setChapterPalettes(listOf(initialColors))
        applyChromeColors(initialColors)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.state.collect(::renderState) }
                launch { model.media.collect { adapter.updateMedia(it) } }
                launch { model.profile.collect { adapter.updateProfile(it) } }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::backdrop.isInitialized) {
            backdrop.setAnimationPaused(false)
        }
    }

    override fun onPause() {
        if (::backdrop.isInitialized) {
            backdrop.setAnimationPaused(true)
        }
        super.onPause()
    }

    override fun onDestroyView() {
        backdrop.setAnimationPaused(true)
        pager.unregisterOnPageChangeCallback(pageCallback)
        pager.adapter = null
        pendingLegacySave = null
        exporting = false
        renderedReadyState = null
        super.onDestroyView()
    }

    private fun setupSystemBars(root: View) {
        val window = requireActivity().window
        WindowInsetsControllerCompat(window, root).apply {
            isAppearanceLightStatusBars = !palette.isDark
            isAppearanceLightNavigationBars = !palette.isDark
        }
        ViewGroupCompat.installCompatInsetsDispatch(root as ViewGroup)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            topChrome.setPadding(
                topChrome.paddingLeft,
                topBasePaddingPx + bars.top,
                topChrome.paddingRight,
                topChrome.paddingBottom,
            )
            bottomChrome.setPadding(
                bottomChrome.paddingLeft,
                bottomChrome.paddingTop,
                bottomChrome.paddingRight,
                bottomBasePaddingPx + bars.bottom,
            )
            syncPageSafePadding()
            insets
        }
        topChrome.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncPageSafePadding() }
        bottomChrome.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncPageSafePadding() }
        root.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if ((right - left) != (oldRight - oldLeft)) {
                setupResponsiveChromeWidth()
            }
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun syncPageSafePadding() {
        val ctx = context ?: return
        if (!::adapter.isInitialized) return
        val topPad = (topChrome.height + ctx.dp(6)).coerceAtLeast(ctx.dp(96))
        val bottomPad = (bottomChrome.height + ctx.dp(10)).coerceAtLeast(ctx.dp(96))
        adapter.updateSafePadding(topPad, bottomPad)
    }

    private fun setupResponsiveChromeWidth() {
        val ctx = context ?: return
        val maxChromeW = ctx.dp(540)
        val hostW = (view?.width ?: 0).takeIf { it > 0 } ?: ctx.resources.displayMetrics.widthPixels
        val targetW = minOf(hostW - ctx.dp(32), maxChromeW).coerceAtLeast(ctx.dp(240))
        val targetBottomW = minOf(hostW - ctx.dp(40), ctx.dp(520)).coerceAtLeast(ctx.dp(240))
        val progLp = progressBar.layoutParams as LinearLayout.LayoutParams
        if (progLp.width != targetW) {
            progLp.width = targetW
            progressBar.layoutParams = progLp
        }
        val headLp = headerBar.layoutParams as LinearLayout.LayoutParams
        if (headLp.width != targetW) {
            headLp.width = targetW
            headerBar.layoutParams = headLp
        }
        val botLp = bottomBar.layoutParams as FrameLayout.LayoutParams
        if (botLp.width != targetBottomW) {
            botLp.width = targetBottomW
            bottomBar.layoutParams = botLp
        }
    }

    private fun setupPager() {
        adapter = YearInReviewStoryAdapter(
            context = requireContext(),
            callbacks = object : YearInReviewStoryCallbacks {
                override fun onRetry() = model.retry()
                override fun onItemClick(item: YearInReviewItem) = openItem(item)
                override fun onArtistClick(artistId: Long) = openUserActivity(artistId)
                override fun onTagClick(keyword: String) = openTagSearch(keyword)
                override fun onSavePoster(cardView: View, page: YearInReviewPage) = savePoster(cardView, page)
                override fun onYearSelected(year: Int) = model.selectYear(year)
                override fun onSeriesClick(seriesId: Long, type: String?) = openSeries(seriesId, type)
                override fun onArtlistClick(artlistId: Long) = ArtlistNavigation.open(requireContext(), artlistId)
            },
        )
        pager.adapter = adapter
        pager.offscreenPageLimit = 1
        pager.registerOnPageChangeCallback(pageCallback)
        pager.setPageTransformer { pageView, position ->
            if (!motionEnabled()) {
                pageView.alpha = 1f
                pageView.scaleX = 1f
                pageView.scaleY = 1f
                pageView.translationX = 0f
                return@setPageTransformer
            }
            val absPos = abs(position).coerceIn(0f, 1.5f)
            val scale = 1f - 0.06f * absPos.coerceAtMost(1f)
            pageView.scaleX = scale
            pageView.scaleY = scale
            pageView.alpha = (1f - 0.52f * absPos).coerceIn(0.25f, 1f)
        }
    }

    private fun setupControls() {
        closeBtn.pressScale()
        closeBtn.setOnClickListener { requireActivity().finish() }

        shareBtn.pressScale()
        shareBtn.setOnClickListener { shareCurrentPage() }

        prevBtn.pressScale()
        prevBtn.setOnClickListener {
            val idx = pager.currentItem
            val isLast = currentPages.isNotEmpty() && idx == currentPages.lastIndex
            if (isLast && currentPages.size > 1) {
                pager.setCurrentItem(0, motionEnabled())
            } else if (idx > 0) {
                pager.setCurrentItem(idx - 1, motionEnabled())
            }
        }

        primaryBtn.pressScale()
        primaryBtn.setOnClickListener {
            val idx = pager.currentItem
            if (currentPages.isEmpty()) return@setOnClickListener
            if (idx < currentPages.lastIndex) {
                pager.setCurrentItem(idx + 1, motionEnabled())
            } else {
                shareCurrentPage()
            }
        }

        progressBar.setOnSegmentSelectedListener { targetIndex ->
            if (targetIndex in currentPages.indices) {
                pager.setCurrentItem(targetIndex, motionEnabled())
            }
        }
    }

    private fun renderState(state: YearInReviewState) {
        when (state) {
            YearInReviewState.Loading -> showNonReadyState(
                buildLoadingStateView(YearInReviewChapterColors.forChapter(palette, ChapterTone.COVER)),
            )
            YearInReviewState.SignedOut -> showNonReadyState(
                buildActionStateView(
                    colors = YearInReviewChapterColors.forChapter(palette, ChapterTone.COVER),
                    eyebrow = "YEAR IN REVIEW",
                    title = getString(R.string.year_review_title),
                    message = getString(R.string.year_review_sign_in),
                    actionText = getString(R.string.go_to_login),
                    action = { openRoute(TemplateRoute.LOGIN) },
                ),
            )
            is YearInReviewState.Failed -> showNonReadyState(
                buildActionStateView(
                    colors = YearInReviewChapterColors.forChapter(palette, ChapterTone.COVER),
                    eyebrow = "YEAR IN REVIEW",
                    title = getString(R.string.year_review_title),
                    message = getString(state.message),
                    actionText = getString(R.string.retry),
                    action = model::retry,
                ),
            )
            is YearInReviewState.Ready -> showReadyState(state)
        }
    }

    private fun showNonReadyState(content: View) {
        renderedReadyState = null
        currentPages = emptyList()
        currentColors = emptyList()
        val coverColors = YearInReviewChapterColors.forChapter(palette, ChapterTone.COVER)
        backdrop.setChapterPalettes(listOf(coverColors))
        backdrop.setScrollProgress(0, 0f)
        applyChromeColors(coverColors)

        pager.isVisible = false
        progressBar.visibility = View.INVISIBLE
        counterPill.visibility = View.INVISIBLE
        shareBtn.isVisible = false
        bottomChrome.isVisible = false

        stateHost.isVisible = true
        stateHost.removeAllViews()
        stateHost.addView(
            content,
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER),
        )
    }

    private fun showReadyState(state: YearInReviewState.Ready) {
        if (renderedReadyState === state && currentPages.isNotEmpty()) return
        renderedReadyState = state

        val pages = state.pages
        val colors = pages.map { YearInReviewChapterColors.forChapter(palette, it.tone) }
        currentPages = pages
        currentColors = colors
        currentYear = state.report.year

        backdrop.setChapterPalettes(colors)
        stateHost.isVisible = false
        stateHost.removeAllViews()
        pager.isVisible = true
        progressBar.visibility = View.VISIBLE
        counterPill.visibility = View.VISIBLE
        shareBtn.isVisible = true
        bottomChrome.isVisible = true

        adapter.submit(pages, colors, model.profile.value, model.media.value)

        val targetIndex = model.savedPageIndex.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        restoringPage = true
        try {
            pager.setCurrentItem(targetIndex, false)
        } finally {
            restoringPage = false
        }
        backdrop.setScrollProgress(targetIndex, 0f)
        updateChromeForPage(targetIndex, animateProgress = false)
        pager.post { triggerEntranceForPage(targetIndex) }
    }

    private fun updateChromeForPage(index: Int, animateProgress: Boolean) {
        val total = currentPages.size
        if (total == 0) return
        val c = currentColors[index]
        applyChromeColors(c)

        progressBar.configure(total, index, animateCurrent = animateProgress)
        counterPill.text = String.format(Locale.US, "%02d / %02d", index + 1, total)
        counterPill.fontFeatureSettings = "tnum"

        val isFirst = index == 0
        val isLast = index == total - 1

        val primaryLp = primaryBtn.layoutParams as LinearLayout.LayoutParams
        when {
            isFirst && total > 1 -> {
                prevBtn.isVisible = false
                swipeHint.isVisible = false
                primaryLp.width = MATCH_PARENT
                primaryLp.weight = 0f
                primaryLp.marginStart = 0
                primaryBtn.layoutParams = primaryLp
                primaryBtn.setTextWithIcon(getString(R.string.year_review_start_journey), R.drawable.baseline_arrow_forward_24)
            }
            isLast -> {
                prevBtn.isVisible = total > 1
                prevIcon.setImageResource(R.drawable.ic_v3_restart)
                prevBtn.contentDescription = getString(R.string.year_review_replay)
                swipeHint.isVisible = false
                primaryLp.width = 0
                primaryLp.weight = 1f
                primaryLp.marginStart = if (total > 1) requireContext().dp(12) else 0
                primaryBtn.layoutParams = primaryLp
                primaryBtn.setTextWithIcon(getString(R.string.year_review_share_card), R.drawable.ic_share_black_24dp)
            }
            else -> {
                prevBtn.isVisible = true
                prevIcon.setImageResource(R.drawable.ic_v3_chevron_left_24)
                prevBtn.contentDescription = getString(R.string.year_review_prev_page)
                swipeHint.isVisible = true
                swipeHint.text = if (index == 1) getString(R.string.year_review_swipe_hint) else ""
                primaryLp.width = WRAP_CONTENT
                primaryLp.weight = 0f
                primaryLp.marginStart = 0
                primaryBtn.layoutParams = primaryLp
                primaryBtn.setTextWithIcon(getString(R.string.year_review_next_page), R.drawable.baseline_arrow_forward_24)
            }
        }
    }

    private fun applyChromeColors(c: YearInReviewChapterColors) {
        val ctx = context ?: return
        val stroke = ctx.hairlinePx()
        progressBar.setColors(c.accent, c.chartTrack)

        counterPill.setTextColor(c.inkPrimary)
        counterPill.background = shape(999f, c.chromeFill, c.chromeStroke, stroke)

        val circleFill = shape(999f, c.chromeFill, c.chromeStroke, stroke)
        shareBtn.background = ctx.ripple(circleFill.constantState?.newDrawable()?.mutate() ?: circleFill, shape(999f, Color.WHITE))
        shareIcon.imageTintList = ColorStateList.valueOf(c.chromeIcon)

        val closeFill = shape(999f, c.chromeFill, c.chromeStroke, stroke)
        closeBtn.background = ctx.ripple(closeFill, shape(999f, Color.WHITE))
        closeIcon.imageTintList = ColorStateList.valueOf(c.chromeIcon)

        val prevFill = shape(999f, c.chromeFill, c.chromeStroke, stroke)
        prevBtn.background = ctx.ripple(prevFill, shape(999f, Color.WHITE))
        prevIcon.imageTintList = ColorStateList.valueOf(c.chromeIcon)

        swipeHint.setTextColor(c.inkSecondary)

        primaryBtn.setTextColor(c.onAccentFill)
        primaryBtn.background = ctx.ripple(shape(999f, c.accentFill), shape(999f, Color.WHITE))
    }

    private fun triggerEntranceForPage(position: Int) {
        val holder = findPageHolder(position)
        if (holder != null) {
            holder.playEntrance()
        } else {
            pager.post { findPageHolder(position)?.playEntrance() }
        }
    }

    private fun findPageHolder(position: Int): YearInReviewStoryAdapter.PageHolder? {
        val rv = pager.getChildAt(0) as? RecyclerView ?: return null
        return rv.findViewHolderForAdapterPosition(position) as? YearInReviewStoryAdapter.PageHolder
    }

    private fun shareCurrentPage() {
        if (exporting || currentPages.isEmpty()) return
        val index = pager.currentItem.coerceIn(0, currentPages.lastIndex)
        val page = currentPages[index]
        val colors = currentColors[index]
        val holder = findPageHolder(index) ?: return
        val ctx = context ?: return
        val appContext = ctx.applicationContext

        holder.finishEntranceImmediately()
        val bitmap = YearInReviewShareExporter.capturePosterBitmap(ctx, holder.exportTarget, colors, currentYear)
        if (bitmap == null) {
            Common.showToast(getString(R.string.year_review_share_failed))
            return
        }

        exporting = true
        val job = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val uri = YearInReviewShareExporter.writeShareUri(appContext, bitmap, currentYear, page.id)
                if (!isAdded) return@launch
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri(null, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(shareIntent, getString(R.string.share)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ActivityNotFoundException) {
                Timber.w(e, "[yearReview] no share receiver found")
                if (isAdded) Common.showToast(getString(R.string.year_review_share_failed))
            } catch (e: Exception) {
                Timber.w(e, "[yearReview] share card failed")
                if (isAdded) Common.showToast(getString(R.string.year_review_share_failed))
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
                exporting = false
            }
        }
        job.invokeOnCompletion {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun savePoster(cardView: View, page: YearInReviewPage) {
        if (exporting || currentPages.isEmpty()) return
        val index = pager.currentItem.coerceIn(0, currentPages.lastIndex)
        val colors = currentColors[index]
        val ctx = context ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingLegacySave = cardView to page
            legacyStoragePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        val appContext = ctx.applicationContext

        findPageHolder(index)?.finishEntranceImmediately()
        val bitmap = YearInReviewShareExporter.capturePosterBitmap(ctx, cardView, colors, currentYear)
        if (bitmap == null) {
            Common.showToast(getString(R.string.year_review_share_failed))
            return
        }

        exporting = true
        val job = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val saved = YearInReviewShareExporter.saveToGallery(appContext, bitmap, currentYear, page.id)
                if (isAdded) {
                    Common.showToast(
                        getString(if (saved) R.string.year_review_card_saved else R.string.year_review_share_failed),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "[yearReview] save card failed")
                if (isAdded) Common.showToast(getString(R.string.year_review_share_failed))
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
                exporting = false
            }
        }
        job.invokeOnCompletion {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun buildLoadingStateView(c: YearInReviewChapterColors): View {
        val ctx = requireContext()
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(
                ProgressBar(ctx).apply {
                    indeterminateTintList = ColorStateList.valueOf(c.accent)
                    contentDescription = getString(R.string.loading_text)
                },
                LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)),
            )
            addView(
                ctx.label(getString(R.string.year_review_loading), 14f, 500, c.inkSecondary).apply {
                    gravity = Gravity.CENTER
                },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = ctx.dp(14) },
            )
        }
    }

    private fun buildActionStateView(
        colors: YearInReviewChapterColors,
        eyebrow: String,
        title: String,
        message: String,
        actionText: String,
        action: () -> Unit,
    ): View {
        val ctx = requireContext()
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(ctx.dpF(26f), colors.cardElevatedFill, colors.cardStroke, ctx.hairlinePx())
            setPadding(ctx.dp(24), ctx.dp(24), ctx.dp(24), ctx.dp(24))
        }
        card.addView(
            ctx.label(eyebrow, 11.5f, 700, colors.accent).apply { letterSpacing = 0.14f },
        )
        card.addView(
            ctx.label(title, 26f, 800, colors.inkPrimary).apply {
                lineHeightRatio(1.25f)
                ViewCompat.setAccessibilityHeading(this, true)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = ctx.dp(8) },
        )
        card.addView(
            ctx.label(message, 14.5f, 400, colors.inkSecondary).apply { lineHeightRatio(1.55f) },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = ctx.dp(10) },
        )
        val btn = ctx.label(actionText, 14.5f, 700, colors.onAccentFill).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(50)
            setPadding(ctx.dp(24), ctx.dp(12), ctx.dp(24), ctx.dp(12))
            background = ctx.ripple(shape(999f, colors.accentFill), shape(999f, Color.WHITE))
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
            pressScale()
        }
        card.addView(
            btn,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = ctx.dp(20) },
        )

        return FrameLayout(ctx).apply {
            val maxW = ctx.dp(440)
            val avail = (resources.displayMetrics.widthPixels - ctx.dp(48)).coerceAtLeast(ctx.dp(260))
            addView(card, FrameLayout.LayoutParams(minOf(avail, maxW), WRAP_CONTENT, Gravity.CENTER))
        }
    }

    private fun openItem(item: YearInReviewItem) {
        when (item.type) {
            "illust", "manga" -> openRoute(TemplateRoute.PLAZA_OPEN_ILLUST) {
                putExtra(Params.ILLUST_ID, item.id)
            }
            "novel" -> openNovelDetail(item.id)
            "user" -> openUserActivity(item.id)
        }
    }

    private fun openTagSearch(keyword: String) {
        startActivity(
            Intent(requireContext(), SearchActivity::class.java)
                .putExtra(Params.KEY_WORD, keyword)
                .putExtra(Params.INDEX, 0),
        )
    }

    private fun openSeries(seriesId: Long, type: String?) {
        if (seriesId <= 0L) return
        if (type == "novel") {
            openRoute(TemplateRoute.NOVEL_SERIES) {
                putExtra(NovelSeriesFragment.ARG_SERIES_ID, seriesId)
            }
        } else {
            openRoute(TemplateRoute.MANGA_SERIES_DETAIL) {
                putExtra(IllustSeriesFragment.ARG_SERIES_ID, seriesId)
            }
        }
    }

    private fun openRoute(route: TemplateRoute, extras: Intent.() -> Unit = {}) {
        startActivity(
            Intent(requireContext(), TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, route.key)
                extras()
            },
        )
    }
}
