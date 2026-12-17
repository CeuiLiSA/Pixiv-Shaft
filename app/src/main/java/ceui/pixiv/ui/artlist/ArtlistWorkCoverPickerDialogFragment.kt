package ceui.pixiv.ui.artlist

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.api.model.Illust
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.SkeletonBlock
import ceui.pixiv.ui.common.canLoadNextPage
import ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.iconTile
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ArtlistCoverCandidatePage(
    val pageIndex: Int,
    val pageCount: Int,
    val thumbUrl: String,
    val primaryUrl: String,
    val fallbackUrl: String?,
)

internal data class ArtlistCoverWorkCandidate(
    val illust: Illust,
    val thumbUrl: String,
    val pages: List<ArtlistCoverCandidatePage>,
) {
    val hasMultiplePages: Boolean get() = pages.size > 1
}

/**
 * Pure URL extraction for picking an artlist cover from an artwork (including multi-page works).
 * Prefers `large` (master1200) for fast high-quality 1:1 cropping with `medium` fallback.
 */
internal fun mapCoverWorkCandidate(illust: Illust): ArtlistCoverWorkCandidate? {
    val baseUrls = illust.image_urls
    val workThumb = baseUrls?.square_medium?.takeIf { it.isNotBlank() }
        ?: baseUrls?.medium?.takeIf { it.isNotBlank() }
        ?: baseUrls?.large?.takeIf { it.isNotBlank() }

    val metaPages = illust.meta_pages.orEmpty()
    val mappedMetaPages = if (illust.page_count > 1 && metaPages.isNotEmpty()) {
        val rawPages = metaPages.mapNotNull { page ->
            val urls = page.image_urls ?: return@mapNotNull null
            val primary = urls.large?.takeIf { it.isNotBlank() }
                ?: urls.medium?.takeIf { it.isNotBlank() }
                ?: urls.original?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val fallback = urls.medium?.takeIf { it.isNotBlank() && it != primary }
                ?: urls.square_medium?.takeIf { it.isNotBlank() && it != primary }
            val thumb = urls.square_medium?.takeIf { it.isNotBlank() }
                ?: urls.medium?.takeIf { it.isNotBlank() }
                ?: primary
            Triple(thumb, primary, fallback)
        }
        rawPages.mapIndexed { idx, (thumb, primary, fallback) ->
            ArtlistCoverCandidatePage(
                pageIndex = idx,
                pageCount = rawPages.size,
                thumbUrl = thumb,
                primaryUrl = primary,
                fallbackUrl = fallback,
            )
        }
    } else {
        emptyList()
    }

    if (mappedMetaPages.isNotEmpty()) {
        return ArtlistCoverWorkCandidate(
            illust = illust,
            thumbUrl = workThumb ?: mappedMetaPages.first().thumbUrl,
            pages = mappedMetaPages,
        )
    }

    val primary = baseUrls?.large?.takeIf { it.isNotBlank() }
        ?: baseUrls?.medium?.takeIf { it.isNotBlank() }
        ?: baseUrls?.square_medium?.takeIf { it.isNotBlank() }
        ?: return null
    val fallback = baseUrls?.medium?.takeIf { it.isNotBlank() && it != primary }
        ?: baseUrls?.square_medium?.takeIf { it.isNotBlank() && it != primary }
    val thumb = workThumb ?: primary
    return ArtlistCoverWorkCandidate(
        illust = illust,
        thumbUrl = thumb,
        pages = listOf(
            ArtlistCoverCandidatePage(
                pageIndex = 0,
                pageCount = 1,
                thumbUrl = thumb,
                primaryUrl = primary,
                fallbackUrl = fallback,
            ),
        ),
    )
}

internal fun filterAndMapCoverWorkCandidates(
    illusts: List<Illust>,
    existingIds: Set<Long>,
): List<ArtlistCoverWorkCandidate> {
    if (illusts.isEmpty()) return emptyList()
    val seen = existingIds.toMutableSet()
    val result = ArrayList<ArtlistCoverWorkCandidate>(illusts.size)
    for (illust in illusts) {
        if (!seen.add(illust.id)) continue
        if (illust.toArtlistFeedItem() == null) continue
        if (artlistCoverUrl(illust) == null) continue
        mapCoverWorkCandidate(illust)?.let(result::add)
    }
    return result
}

internal data class ArtlistWorkCoverPickerState(
    val items: List<ArtlistCoverWorkCandidate> = emptyList(),
    val loadingInitial: Boolean = true,
    val loadingMore: Boolean = false,
    val hasMore: Boolean = false,
    val initialError: Boolean = false,
    val initialErrorMessage: String? = null,
    val loadMoreError: Boolean = false,
    val selectedWork: ArtlistCoverWorkCandidate? = null,
)

internal class ArtlistWorkCoverPickerModel internal constructor(
    saved: SavedStateHandle,
    private val filterCandidates: (List<Illust>, Set<Long>) -> List<ArtlistCoverWorkCandidate>,
    private val filterDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    @Suppress("unused")
    constructor(saved: SavedStateHandle) : this(saved, ::filterAndMapCoverWorkCandidates, Dispatchers.Default)

    val listId: Long = saved[ArtlistWorkCoverPickerDialogFragment.ARG_LIST_ID] ?: 0L
    val uid: Long = saved[ArtlistWorkCoverPickerDialogFragment.ARG_UID] ?: 0L
    val expectedWorkCount: Int = saved[ArtlistWorkCoverPickerDialogFragment.ARG_WORK_COUNT] ?: 0

    private val mutableState = MutableStateFlow(ArtlistWorkCoverPickerState())
    val state = mutableState.asStateFlow()

    private var nextCursor: String? = null
    private var fetchJob: Job? = null

    init {
        if (listId > 0L) {
            loadInitial()
        } else {
            mutableState.value = ArtlistWorkCoverPickerState(loadingInitial = false)
        }
    }

    fun loadInitial() {
        if (listId <= 0L) return
        fetchJob?.cancel()
        nextCursor = null
        mutableState.value = ArtlistWorkCoverPickerState(loadingInitial = true)
        fetchJob = viewModelScope.launch {
            fetchBatch(reset = true)
        }
    }

    fun loadMore(fromScroll: Boolean = false) {
        val current = mutableState.value
        val cursor = nextCursor
        if (
            !canLoadNextPage(
                hasNextPage = cursor != null,
                loading = current.loadingInitial,
                loadingMore = current.loadingMore,
                hasError = current.loadMoreError,
                retry = !fromScroll,
            )
        ) {
            return
        }
        mutableState.value = current.copy(loadingMore = true, loadMoreError = false)
        fetchJob = viewModelScope.launch {
            fetchBatch(reset = false)
        }
    }

    fun selectWork(candidate: ArtlistCoverWorkCandidate) {
        if (candidate.hasMultiplePages) {
            mutableState.value = mutableState.value.copy(selectedWork = candidate)
        }
    }

    fun clearSelectedWork(): Boolean {
        if (mutableState.value.selectedWork == null) return false
        mutableState.value = mutableState.value.copy(selectedWork = null)
        return true
    }

    private suspend fun fetchBatch(reset: Boolean) {
        val baseItems = if (reset) emptyList() else mutableState.value.items
        val seenIds = baseItems.mapTo(HashSet(baseItems.size)) { it.illust.id }
        val added = ArrayList<ArtlistCoverWorkCandidate>()
        var cursor = if (reset) null else nextCursor
        try {
            var attempts = 0
            do {
                val page = ArtlistRepository.works(uid, listId, cursor)
                cursor = page.nextUrl
                val mapped = withContext(filterDispatcher) {
                    filterCandidates(page.illusts.orEmpty(), seenIds)
                }
                for (candidate in mapped) {
                    seenIds.add(candidate.illust.id)
                    added.add(candidate)
                }
                attempts++
            } while (added.size < MIN_BATCH_ITEMS && cursor != null && attempts < MAX_AUTO_SKIP_EMPTY_PAGES)

            nextCursor = cursor
            val combined = if (reset) added else baseItems + added
            mutableState.value = mutableState.value.copy(
                items = combined,
                loadingInitial = false,
                loadingMore = false,
                hasMore = cursor != null,
                initialError = false,
                initialErrorMessage = null,
                loadMoreError = false,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (added.isNotEmpty()) {
                nextCursor = cursor
                mutableState.value = mutableState.value.copy(
                    items = if (reset) added else baseItems + added,
                    loadingInitial = false,
                    loadingMore = false,
                    hasMore = cursor != null,
                    initialError = false,
                    initialErrorMessage = null,
                    loadMoreError = true,
                )
            } else if (reset) {
                mutableState.value = mutableState.value.copy(
                    loadingInitial = false,
                    loadingMore = false,
                    initialError = true,
                    initialErrorMessage = e.message?.takeIf { it.isNotBlank() },
                )
            } else {
                mutableState.value = mutableState.value.copy(
                    loadingMore = false,
                    loadMoreError = true,
                )
            }
        }
    }

    companion object {
        private const val MIN_BATCH_ITEMS = 12
        private const val MAX_AUTO_SKIP_EMPTY_PAGES = 4
    }
}

/**
 * Full-screen V3 picker allowing the user to pick an illustration (or any page of a multi-page
 * work) directly from the artlist and immediately crop it 1:1 without manually downloading it.
 *
 * Hosts [ArtlistCoverCropDialogFragment] via [getChildFragmentManager] so cancelling a crop returns
 * straight back to the same scroll position in the works/pages grid.
 */
internal class ArtlistWorkCoverPickerDialogFragment : DialogFragment() {
    private val model: ArtlistWorkCoverPickerModel by viewModels()
    private val pickerGlide: RequestManager by lazy { Glide.with(this) }

    private var worksRecycler: RecyclerView? = null
    private var pagesRecycler: RecyclerView? = null
    private var worksAdapter: WorkGridAdapter? = null
    private var pagesAdapter: PageGridAdapter? = null
    private var switchingToGallery = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NO_TITLE, android.R.style.Theme_NoTitleBar)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val dialog = ComponentDialog(ctx, theme)
        dialog.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(ctx.color(R.color.v3_bg)))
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
        val callback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!model.clearSelectedWork()) {
                    isEnabled = false
                    dismissAllowingStateLoss()
                }
            }
        }
        dialog.onBackPressedDispatcher.addCallback(this, callback)
        return dialog
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ctx.color(R.color.v3_bg))
            layoutParams = ViewGroup.LayoutParams(-1, -1)
        }

        // ── Top bar ──
        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(12), ctx.dp(8))
        }
        val navIcon = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_close_black_24dp)
            imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_1))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val navButton = FrameLayout(ctx).apply {
            isClickable = true
            isFocusable = true
            contentDescription = ctx.getString(R.string.cancel)
            background = ctx.ripple(
                shape(ctx.dpF(999f), Color.TRANSPARENT),
                shape(ctx.dpF(999f), Color.WHITE),
            )
            addView(navIcon, FrameLayout.LayoutParams(ctx.dp(24), ctx.dp(24), Gravity.CENTER))
            pressScale()
            setOnClickListener {
                if (!model.clearSelectedWork()) {
                    dismissAllowingStateLoss()
                }
            }
        }
        val titleColumn = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(8), 0, ctx.dp(8), 0)
        }
        val titleView = ctx.label(
            ctx.getString(R.string.artlist_cover_pick_work_title),
            18f,
            700,
            ctx.color(R.color.v3_text_1),
        ).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            ViewCompat.setAccessibilityHeading(this, true)
        }
        val subtitleView = ctx.label(
            "",
            12.5f,
            400,
            ctx.color(R.color.v3_text_2),
        ).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            fontFeatureSettings = "tnum"
        }
        titleColumn.addView(titleView, LinearLayout.LayoutParams(-1, -2))
        titleColumn.addView(
            subtitleView,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) },
        )

        val galleryButton = ctx.label(
            ctx.getString(R.string.artlist_cover_pick_gallery_short),
            13f,
            600,
            palette.textAccent,
        ).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(48)
            setPadding(ctx.dp(14), ctx.dp(4), ctx.dp(14), ctx.dp(4))
            background = ZeroPaddingInsetDrawable(
                palette.pillSecondary(),
                0,
                ctx.dp(8),
                0,
                ctx.dp(8),
            )
            maxLines = 1
            isClickable = true
            isFocusable = true
            pressScale()
            setOnClickListener { switchToGallery() }
        }

        topBar.addView(navButton, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
        topBar.addView(titleColumn, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(
            galleryButton,
            LinearLayout.LayoutParams(-2, ctx.dp(48)).apply { marginStart = ctx.dp(6) },
        )
        root.addView(topBar, LinearLayout.LayoutParams(-1, -2))

        val divider = View(ctx).apply {
            setBackgroundColor(palette.cardHairline)
        }
        root.addView(divider, LinearLayout.LayoutParams(-1, ctx.hairlinePx()))

        // ── Main content stage (capped to 720dp on tablets) ──
        val stageHost = FrameLayout(ctx)
        val stageColumn = FrameLayout(ctx)
        stageHost.addView(stageColumn, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER_HORIZONTAL))
        stageHost.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = minOf(right - left, ctx.dp(720))
            if (width > 0 && stageColumn.layoutParams.width != width) {
                stageColumn.layoutParams = FrameLayout.LayoutParams(width, -1, Gravity.CENTER_HORIZONTAL)
            }
        }
        root.addView(stageHost, LinearLayout.LayoutParams(-1, 0, 1f))

        val workAdapter = WorkGridAdapter(
            glide = pickerGlide,
            onWorkClick = { candidate ->
                if (candidate.hasMultiplePages) {
                    model.selectWork(candidate)
                } else {
                    openCropper(candidate.pages.first())
                }
            },
            onRetryLoadMore = { model.loadMore(fromScroll = false) },
        )
        worksAdapter = workAdapter

        val workGridLayout = GridLayoutManager(ctx, WORK_GRID_SPAN).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int =
                    if (workAdapter.isFooterPosition(position)) WORK_GRID_SPAN else 1
            }
        }
        val workGrid = RecyclerView(ctx).apply {
            layoutManager = workGridLayout
            adapter = workAdapter
            itemAnimator = null
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(24))
            addItemDecoration(SquareGridSpacingDecoration(WORK_GRID_SPAN, ctx.dp(6)))
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0) return
                    val total = workAdapter.workCount
                    if (total == 0) return
                    val lastVisible = workGridLayout.findLastVisibleItemPosition()
                    if (lastVisible >= total - PREFETCH_THRESHOLD) {
                        model.loadMore(fromScroll = true)
                    }
                }
            })
        }
        worksRecycler = workGrid

        val pageAdapter = PageGridAdapter(
            glide = pickerGlide,
            onPageClick = { page -> openCropper(page) },
        )
        pagesAdapter = pageAdapter
        val pageSpan = if (resources.configuration.screenWidthDp >= 560) 3 else 2
        val pageGrid = RecyclerView(ctx).apply {
            layoutManager = GridLayoutManager(ctx, pageSpan)
            adapter = pageAdapter
            itemAnimator = null
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(24))
            addItemDecoration(SquareGridSpacingDecoration(pageSpan, ctx.dp(8)))
            isVisible = false
        }
        pagesRecycler = pageGrid

        val skeleton = ArtlistWorkCoverSkeletonView(ctx)

        val statePanel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(ctx.dp(32), ctx.dp(36), ctx.dp(32), ctx.dp(36))
            isVisible = false
        }
        val stateIcon = ctx.iconTile(R.drawable.ic_collections_black_24dp, size = 56)
        val stateMessage = ctx.label("", 14f, 400, ctx.color(R.color.v3_text_2)).apply {
            gravity = Gravity.CENTER
            lineHeightRatio(1.55f)
        }
        val statePrimaryBtn = ctx.artlistButton("", primary = true) {}
        val stateSecondaryBtn = ctx.artlistButton(
            ctx.getString(R.string.artlist_cover_source_gallery_title),
            primary = false,
        ) { switchToGallery() }
        statePanel.addView(stateIcon, LinearLayout.LayoutParams(ctx.dp(56), ctx.dp(56)))
        statePanel.addView(
            stateMessage,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(14) },
        )
        statePanel.addView(
            statePrimaryBtn,
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = ctx.dp(18) },
        )
        statePanel.addView(
            stateSecondaryBtn,
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = ctx.dp(10) },
        )

        stageColumn.addView(workGrid, FrameLayout.LayoutParams(-1, -1))
        stageColumn.addView(pageGrid, FrameLayout.LayoutParams(-1, -1))
        stageColumn.addView(skeleton, FrameLayout.LayoutParams(-1, -1))
        stageColumn.addView(statePanel, FrameLayout.LayoutParams(-1, -1))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sys = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            topBar.setPadding(
                ctx.dp(8) + sys.left,
                ctx.dp(8) + sys.top,
                ctx.dp(12) + sys.right,
                ctx.dp(8),
            )
            workGrid.setPadding(
                ctx.dp(12) + sys.left,
                ctx.dp(12),
                ctx.dp(12) + sys.right,
                ctx.dp(24) + sys.bottom,
            )
            pageGrid.setPadding(
                ctx.dp(12) + sys.left,
                ctx.dp(12),
                ctx.dp(12) + sys.right,
                ctx.dp(24) + sys.bottom,
            )
            insets
        }

        childFragmentManager.setFragmentResultListener(
            ArtlistCoverCropDialogFragment.REQUEST_KEY,
            viewLifecycleOwner,
        ) { _, bundle ->
            val path = bundle.getString(ArtlistCoverCropDialogFragment.RESULT_CROPPED_PATH)
            if (!path.isNullOrBlank()) {
                parentFragmentManager.setFragmentResult(
                    REQUEST_KEY,
                    bundleOf(RESULT_CROPPED_PATH to path),
                )
                dismissAllowingStateLoss()
            }
        }

        var lastSelectedWorkId: Long? = null
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.state.collect { state ->
                    val selected = state.selectedWork
                    val inPages = selected != null

                    navIcon.setImageResource(
                        if (inPages) R.drawable.ic_toolbar_back_24 else R.drawable.ic_close_black_24dp,
                    )
                    navButton.contentDescription = ctx.getString(
                        if (inPages) R.string.artlist_detail_back else R.string.cancel,
                    )
                    galleryButton.isVisible = !inPages

                    if (inPages) {
                        val safeTitle = selected.illust.title?.trim().orEmpty()
                        titleView.text = safeTitle.ifEmpty {
                            ctx.getString(R.string.artlist_cover_pick_page_title)
                        }
                        subtitleView.text = ctx.getString(
                            R.string.artlist_cover_pick_page_subtitle,
                            selected.pages.size,
                        )
                        if (lastSelectedWorkId != selected.illust.id) {
                            lastSelectedWorkId = selected.illust.id
                            pageAdapter.submit(selected.pages)
                            pageGrid.scrollToPosition(0)
                        }
                        skeleton.isVisible = false
                        statePanel.isVisible = false
                        workGrid.isVisible = false
                        pageGrid.isVisible = true
                    } else {
                        lastSelectedWorkId = null
                        titleView.text = ctx.getString(R.string.artlist_cover_pick_work_title)
                        val countHint = maxOf(model.expectedWorkCount, state.items.size)
                        subtitleView.text = if (countHint > 0) {
                            ctx.getString(R.string.artlist_cover_pick_work_subtitle_count, countHint)
                        } else {
                            ctx.getString(R.string.artlist_cover_pick_work_subtitle)
                        }
                        pageGrid.isVisible = false

                        when {
                            state.loadingInitial && state.items.isEmpty() -> {
                                skeleton.isVisible = true
                                workGrid.isVisible = false
                                statePanel.isVisible = false
                            }
                            state.initialError && state.items.isEmpty() -> {
                                skeleton.isVisible = false
                                workGrid.isVisible = false
                                statePanel.isVisible = true
                                stateMessage.text = state.initialErrorMessage
                                    ?: ctx.getString(R.string.artlist_network_error)
                                statePrimaryBtn.setText(R.string.retry)
                                statePrimaryBtn.setOnClickListener { model.loadInitial() }
                                stateSecondaryBtn.isVisible = true
                            }
                            state.items.isEmpty() -> {
                                skeleton.isVisible = false
                                workGrid.isVisible = false
                                statePanel.isVisible = true
                                stateMessage.text = ctx.getString(R.string.artlist_cover_pick_work_empty)
                                statePrimaryBtn.setText(R.string.artlist_cover_source_gallery_title)
                                statePrimaryBtn.setOnClickListener { switchToGallery() }
                                stateSecondaryBtn.isVisible = false
                            }
                            else -> {
                                skeleton.isVisible = false
                                statePanel.isVisible = false
                                workGrid.isVisible = true
                                val footer = when {
                                    state.loadingMore -> FooterMode.LOADING
                                    state.loadMoreError -> FooterMode.ERROR
                                    else -> FooterMode.NONE
                                }
                                workAdapter.submit(state.items, footer)
                            }
                        }
                    }
                }
            }
        }

        return root
    }

    private fun openCropper(page: ArtlistCoverCandidatePage) {
        if (childFragmentManager.isStateSaved) return
        if (childFragmentManager.findFragmentByTag(ArtlistCoverCropDialogFragment.TAG) != null) return
        ArtlistCoverCropDialogFragment.newInstanceFromRemote(
            primaryUrl = page.primaryUrl,
            fallbackUrl = page.fallbackUrl,
        ).show(childFragmentManager, ArtlistCoverCropDialogFragment.TAG)
    }

    private fun switchToGallery() {
        if (switchingToGallery || !isAdded) return
        switchingToGallery = true
        parentFragmentManager.setFragmentResult(
            REQUEST_KEY,
            bundleOf(RESULT_OPEN_GALLERY to true),
        )
        dismissAllowingStateLoss()
    }

    override fun onDestroyView() {
        worksRecycler?.adapter = null
        pagesRecycler?.adapter = null
        worksRecycler = null
        pagesRecycler = null
        worksAdapter = null
        pagesAdapter = null
        super.onDestroyView()
    }

    private enum class FooterMode { NONE, LOADING, ERROR }

    private class WorkGridAdapter(
        private val glide: RequestManager,
        private val onWorkClick: (ArtlistCoverWorkCandidate) -> Unit,
        private val onRetryLoadMore: () -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var items: List<ArtlistCoverWorkCandidate> = emptyList()
        private var footer: FooterMode = FooterMode.NONE

        val workCount: Int get() = items.size

        fun isFooterPosition(position: Int): Boolean =
            footer != FooterMode.NONE && position == items.size

        fun submit(newItems: List<ArtlistCoverWorkCandidate>, newFooter: FooterMode) {
            val oldItems = items
            val oldFooter = footer
            if (oldItems == newItems && oldFooter == newFooter) return
            val isPureAppend = oldItems.isNotEmpty() &&
                newItems.size >= oldItems.size &&
                oldItems.indices.all { oldItems[it].illust.id == newItems[it].illust.id }
            items = newItems
            footer = newFooter
            if (!isPureAppend) {
                notifyDataSetChanged()
                return
            }
            val oldHadFooter = oldFooter != FooterMode.NONE
            val newHasFooter = newFooter != FooterMode.NONE
            val appended = newItems.size - oldItems.size
            if (appended > 0) {
                if (oldHadFooter) {
                    notifyItemRemoved(oldItems.size)
                }
                notifyItemRangeInserted(oldItems.size, appended)
                if (newHasFooter) {
                    notifyItemInserted(newItems.size)
                }
            } else {
                when {
                    oldHadFooter && !newHasFooter -> notifyItemRemoved(oldItems.size)
                    !oldHadFooter && newHasFooter -> notifyItemInserted(newItems.size)
                    oldHadFooter && newHasFooter && oldFooter != newFooter -> notifyItemChanged(newItems.size)
                }
            }
        }

        override fun getItemCount(): Int = items.size + if (footer != FooterMode.NONE) 1 else 0

        override fun getItemViewType(position: Int): Int =
            if (isFooterPosition(position)) VIEW_TYPE_FOOTER else VIEW_TYPE_WORK

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            if (viewType == VIEW_TYPE_FOOTER) {
                FooterHolder(FooterView(parent.context, onRetryLoadMore))
            } else {
                TileHolder(SquareCoverTileView(parent.context, glide))
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (holder) {
                is TileHolder -> {
                    val candidate = items[position]
                    val badge = if (candidate.hasMultiplePages) "${candidate.pages.size}P" else null
                    val desc = candidate.illust.title?.takeIf { it.isNotBlank() }
                        ?: holder.tile.context.getString(R.string.artlist_cover_pick_work_title)
                    holder.tile.bind(candidate.thumbUrl, badge, desc) {
                        onWorkClick(candidate)
                    }
                }
                is FooterHolder -> holder.footerView.bind(footer)
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is TileHolder) {
                holder.tile.recycle()
            }
        }

        private class TileHolder(val tile: SquareCoverTileView) : RecyclerView.ViewHolder(tile)
        private class FooterHolder(val footerView: FooterView) : RecyclerView.ViewHolder(footerView)

        companion object {
            private const val VIEW_TYPE_WORK = 0
            private const val VIEW_TYPE_FOOTER = 1
        }
    }

    private class PageGridAdapter(
        private val glide: RequestManager,
        private val onPageClick: (ArtlistCoverCandidatePage) -> Unit,
    ) : RecyclerView.Adapter<PageGridAdapter.PageHolder>() {
        private var pages: List<ArtlistCoverCandidatePage> = emptyList()

        fun submit(newPages: List<ArtlistCoverCandidatePage>) {
            pages = newPages
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = pages.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder =
            PageHolder(SquareCoverTileView(parent.context, glide))

        override fun onBindViewHolder(holder: PageHolder, position: Int) {
            val page = pages[position]
            val badge = "${page.pageIndex + 1} / ${page.pageCount}"
            val desc = holder.tile.context.getString(
                R.string.artlist_cover_pick_page_badge_desc,
                page.pageIndex + 1,
                page.pageCount,
            )
            holder.tile.bind(page.thumbUrl, badge, desc) {
                onPageClick(page)
            }
        }

        override fun onViewRecycled(holder: PageHolder) {
            holder.tile.recycle()
        }

        class PageHolder(val tile: SquareCoverTileView) : RecyclerView.ViewHolder(tile)
    }

    private class SquareCoverTileView(
        context: Context,
        private val glide: RequestManager,
    ) : FrameLayout(context) {
        private val palette = V3Palette.from(context)
        private var boundUrl: String? = null
        private val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val badge = context.label("", 11f, 600, Color.WHITE).apply {
            fontFeatureSettings = "tnum"
            setPadding(context.dp(7), context.dp(3), context.dp(7), context.dp(3))
            background = shape(context.dpF(99f), Color.parseColor("#A6000000"))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isVisible = false
        }

        init {
            layoutParams = RecyclerView.LayoutParams(-1, -2)
            background = shape(
                context.dpF(12f),
                context.color(R.color.v3_surface_2),
                palette.cardHairline,
                context.hairlinePx(),
            )
            clipToOutline = true
            isClickable = true
            isFocusable = true
            pressScale()

            addView(image, LayoutParams(-1, -1))
            addView(
                badge,
                LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
                    topMargin = context.dp(6)
                    marginEnd = context.dp(6)
                },
            )
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            // Exact 1:1 square tile so the user previews square framing while picking.
            super.onMeasure(widthMeasureSpec, widthMeasureSpec)
        }

        fun bind(thumbUrl: String, badgeText: String?, contentDesc: String, onClick: () -> Unit) {
            contentDescription = contentDesc
            badge.isVisible = !badgeText.isNullOrBlank()
            if (badgeText != null) badge.text = badgeText
            if (boundUrl != thumbUrl) {
                boundUrl = thumbUrl
                glide.load(GlideUtil.getUrl(thumbUrl))
                    .centerCrop()
                    .placeholder(ColorDrawable(context.color(R.color.v3_surface_2)))
                    .into(image)
            }
            setOnClickListener { onClick() }
        }

        fun recycle() {
            boundUrl = null
            glide.clear(image)
            image.setImageDrawable(null)
            setOnClickListener(null)
        }
    }

    private class FooterView(
        context: Context,
        onRetry: () -> Unit,
    ) : FrameLayout(context) {
        private val palette = V3Palette.from(context)
        private val spinner = ProgressBar(context).apply {
            indeterminateTintList = ColorStateList.valueOf(palette.primary)
        }
        private val retryPill = context.artlistButton(
            context.getString(R.string.artlist_cover_pick_load_more_retry),
            primary = false,
            action = onRetry,
        )

        init {
            layoutParams = RecyclerView.LayoutParams(-1, -2)
            setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(12))
            addView(spinner, LayoutParams(context.dp(28), context.dp(28), Gravity.CENTER))
            addView(retryPill, LayoutParams(-2, -2, Gravity.CENTER))
        }

        fun bind(mode: FooterMode) {
            spinner.isVisible = mode == FooterMode.LOADING
            retryPill.isVisible = mode == FooterMode.ERROR
        }
    }

    private class SquareGridSpacingDecoration(
        private val spanCount: Int,
        private val spacingPx: Int,
    ) : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(
            outRect: Rect,
            view: View,
            parent: RecyclerView,
            state: RecyclerView.State,
        ) {
            val lp = view.layoutParams as? GridLayoutManager.LayoutParams ?: return
            if (lp.spanSize == spanCount) return
            val column = lp.spanIndex
            outRect.left = column * spacingPx / spanCount
            outRect.right = spacingPx - (column + 1) * spacingPx / spanCount
            outRect.bottom = spacingPx
        }
    }

    private class ArtlistWorkCoverSkeletonView(context: Context) : FeedSkeletonView(context) {
        override fun buildBlocks(w: Float, h: Float, out: MutableList<SkeletonBlock>) {
            val pad = 12 * density
            val gap = 6 * density
            val avail = w - pad * 2
            if (avail <= 0f) return
            val tile = (avail - gap * (WORK_GRID_SPAN - 1)) / WORK_GRID_SPAN
            val radius = 12 * density
            var top = pad
            var row = 0
            while (top < h && row < 6) {
                for (col in 0 until WORK_GRID_SPAN) {
                    val left = pad + col * (tile + gap)
                    out.add(block(left, top, tile, tile, radius))
                }
                top += tile + gap
                row++
            }
        }
    }

    companion object {
        const val TAG = "artlist_work_cover_picker"
        const val REQUEST_KEY = "artlist_work_cover_picker_result"
        const val RESULT_CROPPED_PATH = "cropped_path"
        const val RESULT_OPEN_GALLERY = "open_gallery"

        internal const val ARG_LIST_ID = "list_id"
        internal const val ARG_UID = "uid"
        internal const val ARG_WORK_COUNT = "work_count"

        private const val WORK_GRID_SPAN = 3
        private const val PREFETCH_THRESHOLD = 9

        fun newInstance(
            listId: Long,
            uid: Long,
            expectedWorkCount: Int,
        ): ArtlistWorkCoverPickerDialogFragment =
            ArtlistWorkCoverPickerDialogFragment().apply {
                arguments = bundleOf(
                    ARG_LIST_ID to listId,
                    ARG_UID to uid,
                    ARG_WORK_COUNT to expectedWorkCount,
                )
            }
    }
}
