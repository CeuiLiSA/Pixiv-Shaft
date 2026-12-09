package ceui.pixiv.ui.artlist

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.viewbinding.ViewBinding
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.lisa.activities.SearchActivity
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.activities.UActivity
import ceui.lisa.databinding.FragmentArtlistDetailBinding
import ceui.lisa.utils.Common
import ceui.lisa.utils.DensityUtil
import ceui.lisa.utils.Params
import ceui.pixiv.api.model.Illust
import ceui.pixiv.chat.ui.chatComposerSurface
import ceui.pixiv.chat.ui.chatPalette
import ceui.pixiv.community.CommunityCenter
import ceui.pixiv.communication.EventSource
import ceui.pixiv.events.ContentReactionChanged
import ceui.pixiv.feeds.FeedCell
import ceui.pixiv.feeds.FeedIndexedLayoutManager
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.panel.WindowSoftInputModeLease
import ceui.pixiv.plaza.PlazaPost
import ceui.pixiv.plaza.ui.CommentListSkeletonView
import ceui.pixiv.plaza.ui.CommentSectionHeaderView
import ceui.pixiv.plaza.ui.CommentThreadCallbacks
import ceui.pixiv.plaza.ui.CommentThreadView
import ceui.pixiv.plaza.ui.PlazaImageViewer
import ceui.pixiv.plaza.ui.PlazaReplyBar
import ceui.pixiv.plaza.ui.PlazaRepository
import ceui.pixiv.plaza.ui.PlazaStateView
import ceui.pixiv.plaza.ui.showPlazaError
import ceui.pixiv.plaza.ui.withPlazaPolicy
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.IllustFeedFragment
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.IllustListLayout
import ceui.pixiv.ui.common.IllustMuteStore
import ceui.pixiv.ui.common.JustifiedItemDecoration
import ceui.pixiv.ui.common.JustifiedLayoutManager
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.settings.IllustListLayoutPicker
import ceui.pixiv.ui.slideshow.SlideshowLauncher
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pillButton
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import ceui.pixiv.witstudio.widget.WitLiquidGlassView
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

@AndroidEntryPoint
class ArtlistDetailFragment : IllustFeedFragment(R.layout.fragment_artlist_detail) {
    @Inject lateinit var communityCenter: CommunityCenter

    @Inject lateinit var settingsProvider: SettingsProvider

    @Inject lateinit var contentReactions: EventSource<ContentReactionChanged>

    private val model: ArtlistModel by viewModels()
    override val feedViewModel by feedViewModels<String>(autoLoad = false) { model.works }

    private var chromeBinding: FragmentArtlistDetailBinding? = null
    private var commentBar: PlazaReplyBar? = null
    private var softInputLease: WindowSoftInputModeLease.Handle? = null
    private var imageViewerOpen = false
    private val imageViewer =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            imageViewerOpen = false
        }
    private var followBusy = false
    private var statusBarInset = 0
    private var navigationBarInset = 0
    private var imeBottomInset = 0
    private var appliedRefreshTop = -1
    private var topChromeOverHero: Boolean? = null
    private var dockHiddenByScroll = false
    private var dockShown = false

    private var cachedInsightsServer: ArtlistServerInsights? = null
    private var cachedInsightsIds: List<Long>? = null
    private var cachedInsightsMuteRev: Int = -1
    private var cachedInsights: ArtlistDetailInsights = ArtlistDetailInsights.EMPTY

    private val currentList: Artlist?
        get() = feedViewModel.uiState.value.items.filterIsInstance<ArtlistHeaderItem>().firstOrNull()?.list

    // Public previews must not replace the current viewer's bookmark/follow state or full detail.
    override fun poolableBeansOf(item: FeedItem): List<Illust> = emptyList()

    // Filtered results must not hand off nextUrl to VActivity: IllustFeedDetailSync unconditionally
    // appends returned pages and adopts the cursor into the unfiltered feedViewModel.
    override val detailContinuationCursor: String?
        get() = if (model.hasActiveFilter()) null else feedViewModel.currentCursor

    override fun canLoadMore(state: FeedUiState): Boolean =
        shouldAllowArtlistLoadMore(
            activeTab = model.activeTab.value,
            hasActiveFilter = model.hasActiveFilter(),
            adapterItems = feedAdapter?.currentList,
        )

    override fun onCreateSkeletonView(layoutManager: RecyclerView.LayoutManager): FeedSkeletonView =
        ArtlistDetailSkeletonView(requireContext())

    override fun onListReady(listView: RecyclerView) {
        listView.clipToPadding = false
        val manager = listView.layoutManager
        listView.addItemDecoration(
            if (manager is JustifiedLayoutManager) {
                JustifiedItemDecoration(manager, fullBleedFullSpan = true)
            } else {
                ArtlistFullBleedSpaceDecoration(DensityUtil.dp2px(8.0f))
            },
        )
    }

    override fun transformDisplayItems(
        visibleItems: List<FeedItem>,
        state: FeedUiState,
    ): List<FeedItem> {
        val header = visibleItems.filterIsInstance<ArtlistHeaderItem>().firstOrNull() ?: return visibleItems
        val allWorks = visibleItems.filterIsInstance<IllustFeedItem>()
        val insights = computeCachedInsights(header.list, allWorks)
        val related = model.relatedLists.value

        return when (model.activeTab.value) {
            ArtlistDetailTab.WORKS -> {
                val useServerFilter = shouldUseServerFilter(header.list, state.reachedEnd)
                if (useServerFilter) {
                    val fState = model.filteredWorks.value
                    val keyMatches = fState.key == model.currentFilterKey(header.list.id, state.refreshGeneration)
                    val out = ArrayList<FeedItem>(fState.items.size + 3)
                    out.add(header)
                    if (!keyMatches || (fState.loading && fState.items.isEmpty())) {
                        out.add(ArtlistFilterStateItem(loading = true))
                    } else if (fState.items.isNotEmpty()) {
                        out.addAll(fState.items)
                        if (fState.loadingMore || fState.error != null) {
                            out.add(
                                ArtlistFilterStateItem(
                                    loadingMore = fState.loadingMore,
                                    error = fState.error,
                                    hasItems = true,
                                ),
                            )
                        }
                    } else if (fState.error != null) {
                        out.add(ArtlistFilterStateItem(error = fState.error, hasItems = false))
                    } else {
                        out.add(
                            ArtlistEmptyItem(
                                message = getString(R.string.artlist_detail_local_filter_empty),
                                canResetFilter = true,
                            ),
                        )
                    }
                    return out
                }

                val filtered = filterArtlistWorks(
                    works = allWorks,
                    typeFilter = model.typeFilter.value,
                    selectedTag = model.selectedTag.value,
                    selectedArtistId = model.selectedArtistId.value,
                )
                val out = ArrayList<FeedItem>(filtered.size + 3)
                out.add(header)
                if (filtered.isNotEmpty()) {
                    out.addAll(filtered)
                } else if (allWorks.isNotEmpty() && model.hasActiveFilter()) {
                    out.add(
                        ArtlistEmptyItem(
                            message = getString(R.string.artlist_detail_local_filter_empty),
                            canResetFilter = true,
                        ),
                    )
                } else if (state.reachedEnd) {
                    val emptyMsg = getString(
                        if (header.list.workCount == 0) R.string.artlist_works_empty else R.string.artlist_filtered_empty,
                    )
                    out.add(ArtlistEmptyItem(message = emptyMsg, canResetFilter = false))
                }
                if (state.reachedEnd && related.isNotEmpty() && !model.hasActiveFilter()) {
                    out.add(ArtlistRelatedItem(header.list.id, related))
                }
                out
            }

            ArtlistDetailTab.OVERVIEW -> {
                val list = header.list
                val viewerUid = SessionManager.loggedInUid
                val canFollow = !BuildConfig.IS_LITE && viewerUid > 0L && list.uid > 0L && list.uid != viewerUid
                val following = if (canFollow) communityCenter.isFollowingCached(list.uid) ?: false else null
                val out = ArrayList<FeedItem>(3)
                out.add(header)
                out.add(
                    ArtlistOverviewItem(
                        list = list,
                        insights = insights,
                        ownerAvatarUrl = model.ownerAvatarUrl.value,
                        ownerCommunity = model.ownerCommunity.value,
                        followingOwner = following,
                        followBusy = followBusy,
                    ),
                )
                if (related.isNotEmpty()) {
                    out.add(ArtlistRelatedItem(list.id, related))
                }
                out
            }

            ArtlistDetailTab.COMMENTS -> {
                val list = header.list
                val cState = model.commentsStore.state.value
                val liveCount = if (cState.loadedOnce) cState.totalCount else maxOf(model.commentCount.value, list.commentCount)
                val out = ArrayList<FeedItem>(cState.items.size + 4)
                out.add(header)
                out.add(ArtlistCommentsHeaderItem(liveCount))
                if (cState.items.isNotEmpty()) {
                    cState.items.forEach { comment ->
                        out.add(
                            ArtlistCommentThreadItem(
                                comment = comment,
                                targetOwnerUid = list.uid,
                                expansion = cState.expansions[comment.id],
                                busyIds = cState.busyIds,
                            ),
                        )
                    }
                    if (cState.loadingMore || cState.error != null) {
                        out.add(
                            ArtlistCommentsStateItem(
                                loadingMore = cState.loadingMore,
                                error = cState.error,
                                hasItems = true,
                            ),
                        )
                    }
                } else {
                    val isFirstLoading = cState.loading || (!cState.loadedOnce && cState.error == null)
                    out.add(
                        ArtlistCommentsStateItem(
                            loading = isFirstLoading,
                            empty = !isFirstLoading && cState.error == null,
                            error = if (isFirstLoading) null else cState.error,
                            hasItems = false,
                        ),
                    )
                }
                out
            }
        }
    }

    override fun onCreateRenderers() = listOf(
        feedRenderer<ArtlistHeaderItem, ArtlistDetailHeaderBinding>(
            inflate = { inflater, _, _ ->
                ArtlistDetailHeaderBinding(ArtlistDetailHeaderView(inflater.context, illustGlide))
            },
            fullSpan = true,
            recycle = { it.binding.root.recycle() },
        ) { cell ->
            val list = cell.item.list
            val headerView = cell.binding.root
            headerView.applyStatusBarInset(statusBarInset)

            val feedState = feedViewModel.uiState.value
            val allWorks = feedState.visibleItems.filterIsInstance<IllustFeedItem>()
            model.ensureEnrichmentLoaded(list, communityCenter, allWorks)
            val insights = computeCachedInsights(list, allWorks)
            val displayedWorkCount = if (shouldUseServerFilter(list, feedState.reachedEnd)) {
                val fState = model.filteredWorks.value
                if (fState.key == model.currentFilterKey(list.id, feedState.refreshGeneration)) fState.items.size else 0
            } else {
                filterArtlistWorks(
                    works = allWorks,
                    typeFilter = model.typeFilter.value,
                    selectedTag = model.selectedTag.value,
                    selectedArtistId = model.selectedArtistId.value,
                ).size
            }
            val viewerUid = SessionManager.loggedInUid
            val isOwner = list.uid == viewerUid
            val canFollowOwner = !BuildConfig.IS_LITE && viewerUid > 0L && list.uid > 0L && !isOwner
            val followingOwner = if (canFollowOwner) {
                communityCenter.isFollowingCached(list.uid) ?: false
            } else {
                null
            }

            val cState = model.commentsStore.state.value
            val liveCommentCount = if (cState.loadedOnce) {
                cState.totalCount
            } else {
                maxOf(model.commentCount.value, list.commentCount)
            }
            headerView.bind(
                state = ArtlistDetailHeaderState(
                    list = list,
                    insights = insights,
                    isOwner = isOwner,
                    hasWorks = allWorks.isNotEmpty(),
                    displayedWorkCount = displayedWorkCount,
                    activeTab = model.activeTab.value,
                    typeFilter = model.typeFilter.value,
                    selectedTag = model.selectedTag.value,
                    selectedArtistId = model.selectedArtistId.value,
                    descriptionExpanded = model.descriptionExpanded.value,
                    ownerAvatarUrl = model.ownerAvatarUrl.value,
                    ownerCommunity = model.ownerCommunity.value,
                    followingOwner = followingOwner,
                    followBusy = followBusy,
                    commentCount = liveCommentCount,
                ),
                callbacks = headerCallbacks,
            )
        },
        feedRenderer<ArtlistOverviewItem, ArtlistOverviewBinding>(
            inflate = { inflater, _, _ ->
                ArtlistOverviewBinding(ArtlistOverviewView(inflater.context, illustGlide))
            },
            fullSpan = true,
            recycle = { it.binding.root.recycle() },
        ) { cell ->
            val isOwner = cell.item.list.uid == SessionManager.loggedInUid
            cell.binding.root.bind(cell.item, isOwner, overviewCallbacks)
        },
        feedRenderer<ArtlistCommentsHeaderItem, ArtlistCommentsHeaderBinding>(
            inflate = { inflater, _, _ ->
                ArtlistCommentsHeaderBinding(CommentSectionHeaderView(inflater.context))
            },
            fullSpan = true,
        ) { cell ->
            cell.binding.root.bind(cell.item.totalCount)
        },
        feedRenderer<ArtlistCommentThreadItem, ArtlistCommentThreadBinding>(
            inflate = { inflater, _, _ ->
                ArtlistCommentThreadBinding(CommentThreadView(inflater.context, illustGlide))
            },
            fullSpan = true,
            recycle = { it.binding.root.clear() },
        ) { cell ->
            cell.binding.root.bind(
                root = cell.item.comment,
                targetOwnerUid = cell.item.targetOwnerUid,
                expansion = cell.item.expansion,
                busyIds = cell.item.busyIds,
                callbacks = commentCallbacks,
            )
        },
        feedRenderer<ArtlistCommentsStateItem, ArtlistCommentsStateBinding>(
            inflate = { inflater, _, _ ->
                ArtlistCommentsStateBinding(ArtlistCommentsStateView(inflater.context))
            },
            fullSpan = true,
        ) { cell ->
            cell.binding.root.bind(cell.item) {
                if (cell.item.hasItems) model.commentsStore.loadMore(retry = true)
                else model.commentsStore.refresh()
            }
        },
        feedRenderer<ArtlistFilterStateItem, ArtlistFilterStateBinding>(
            inflate = { inflater, _, _ ->
                ArtlistFilterStateBinding(ArtlistFilterStateView(inflater.context))
            },
            fullSpan = true,
        ) { cell ->
            cell.binding.root.bind(cell.item) {
                if (cell.item.hasItems) model.loadMoreFilteredWorks(retry = true)
                else syncServerFilterIfNeeded(force = true)
            }
        },
        feedRenderer<ArtlistEmptyItem, ArtlistDetailEmptyBinding>(
            inflate = { inflater, _, _ ->
                ArtlistDetailEmptyBinding(ArtlistDetailEmptyView(inflater.context))
            },
            fullSpan = true,
        ) { cell ->
            cell.binding.root.bind(cell.item.message, cell.item.canResetFilter) {
                model.clearFilters()
                onFilterChanged()
            }
        },
        feedRenderer<ArtlistRelatedItem, ArtlistRelatedBinding>(
            inflate = ArtlistRelatedBinding::inflate,
            fullSpan = true,
        ) { cell ->
            cell.binding.root.bind(cell.item.lists)
        },
    ) + super.onCreateRenderers()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = FragmentArtlistDetailBinding.bind(view)
        chromeBinding = b
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)

        setupChromeButtons(b, palette)
        setupCommentComposer(b)
        syncGlassQuality()

        feedBinding.feedRefreshLayout.setOnRefreshListener {
            if (model.activeTab.value == ArtlistDetailTab.COMMENTS) {
                model.commentsStore.refresh()
            }
            model.resetRelatedIfFailed()
            feedViewModel.refresh()
        }

        val listView = feedBinding.feedListView
        listView.itemAnimator = null
        listView.clipToPadding = false
        listView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                when (model.activeTab.value) {
                    ArtlistDetailTab.WORKS -> {
                        when {
                            !recyclerView.canScrollVertically(-1) -> dockHiddenByScroll = false
                            dy > DOCK_SCROLL_SLOP_PX -> dockHiddenByScroll = true
                            dy < -DOCK_SCROLL_SLOP_PX -> dockHiddenByScroll = false
                        }
                        if (dy >= 0) {
                            if (model.hasActiveFilter()) {
                                maybeLoadMoreFilteredWorks()
                            } else {
                                maybeLoadRelatedOnWorks()
                            }
                        }
                    }
                    ArtlistDetailTab.OVERVIEW -> {
                        dockHiddenByScroll = false
                    }
                    ArtlistDetailTab.COMMENTS -> {
                        dockHiddenByScroll = true
                        val lastChild = recyclerView.getChildAt(recyclerView.childCount - 1)
                        val lastPos = if (lastChild != null) recyclerView.getChildAdapterPosition(lastChild) else RecyclerView.NO_POSITION
                        val total = recyclerView.adapter?.itemCount ?: 0
                        if (dy >= 0 && total > 0 && lastPos >= total - 4) {
                            model.commentsStore.loadMore()
                        }
                    }
                }
                updateScrollChrome()
            }
        })

        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            statusBarInset = bars.top
            navigationBarInset = bars.bottom
            imeBottomInset = ime.bottom

            b.topBarContainer.updatePadding(top = bars.top)
            b.topScrollEdge.updateLayoutParams { height = bars.top + ctx.dp(72) }
            b.bottomDockGlass.updateLayoutParams<FrameLayout.LayoutParams> {
                bottomMargin = bars.bottom + ctx.dp(16)
            }
            b.commentComposerHost.updatePadding(bottom = maxOf(bars.bottom, ime.bottom))
            updateListBottomPadding()
            activeHeaderView()?.applyStatusBarInset(bars.top)

            if (bars.top != appliedRefreshTop) {
                appliedRefreshTop = bars.top
                feedBinding.feedRefreshLayout.setProgressViewOffset(
                    false,
                    bars.top + ctx.dp(8),
                    bars.top + ctx.dp(72),
                )
            }
            insets
        }
        ViewCompat.requestApplyInsets(view)

        IllustMuteStore.revisionLive.observe(viewLifecycleOwner) {
            cachedInsightsMuteRev = -1
            rebindHeaderAndOverview()
        }
        SessionManager.loggedInAccount.observe(viewLifecycleOwner) {
            if (model.accountChanged()) {
                feedViewModel.mutateItems { emptyList() }
                feedViewModel.refresh()
                if (model.activeTab.value == ArtlistDetailTab.COMMENTS) {
                    model.commentsStore.refresh()
                }
            }
        }

        if (model.activeTab.value == ArtlistDetailTab.COMMENTS) {
            model.commentsStore.ensureLoaded()
        }

        // Stay subscribed while STOPPED behind VActivity (matching FeedLikeSync) so bookmark
        // changes made in the detail viewer are not dropped before returning to filtered results.
        if (::contentReactions.isInitialized) {
            viewLifecycleOwner.lifecycleScope.launch {
                contentReactions.events.collect { event ->
                    if (event is ContentReactionChanged.IllustBookmark) {
                        model.applyFilteredBookmark(event.id, event.active)
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    model.notice.collect { notice ->
                        notice ?: return@collect
                        model.consumeNotice()
                        notice.message?.let(Common::showToast)
                        if (notice.finish) requireActivity().finish()
                    }
                }
                launch {
                    ArtlistRepository.revision.collect { revision ->
                        if (model.consumeRevisionChange(revision)) {
                            feedViewModel.refresh()
                        }
                    }
                }
                launch {
                    combine(
                        model.ownerAvatarUrl,
                        model.ownerCommunity,
                        communityCenter.followStates,
                        model.commentCount,
                    ) { _, _, _, _ -> Unit }.collect {
                        if (currentList != null) rebindHeaderAndOverview()
                    }
                }
                launch {
                    model.relatedLists.collect { related ->
                        if (related.isNotEmpty() && currentList != null) {
                            rerenderFeedState()
                        }
                    }
                }
                launch {
                    model.filteredWorks.collect {
                        if (currentList != null && model.activeTab.value == ArtlistDetailTab.WORKS && model.hasActiveFilter()) {
                            rerenderFeedState()
                        }
                    }
                }
                launch {
                    model.commentsStore.state.collect {
                        if (model.commentsStore.consumeSent() != null) {
                            model.commentDraft = ""
                            commentBar?.composer?.etInput?.text?.clear()
                        }
                        renderCommentComposer()
                        if (currentList != null) {
                            if (model.activeTab.value == ArtlistDetailTab.COMMENTS) {
                                rerenderFeedState()
                            }
                            rebindHeaderOnly()
                        }
                    }
                }
                launch {
                    model.commentsStore.alert.collect { msg ->
                        msg ?: return@collect
                        model.commentsStore.consumeAlert()
                        requireContext().showPlazaError(msg)
                    }
                }
                launch {
                    var seenSafety = PlazaRepository.safetyRevision.value
                    PlazaRepository.safetyRevision.collect { rev ->
                        if (seenSafety != rev) {
                            seenSafety = rev
                            if (model.commentsStore.state.value.loadedOnce || model.activeTab.value == ArtlistDetailTab.COMMENTS) {
                                model.commentsStore.refresh()
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        syncGlassQuality()
        syncSoftInputLease()
        updateScrollChrome()
    }

    override fun onPause() {
        softInputLease?.release()
        softInputLease = null
        super.onPause()
    }

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        syncServerFilterIfNeeded(state = state)
        updateDockAndChrome()
        rebindHeaderOnly()
        scheduleMaybeLoadMoreFiltered(state)
        scheduleMaybeLoadRelated()
    }

    private fun shouldUseServerFilter(list: Artlist, unfilteredReachedEnd: Boolean): Boolean =
        model.hasActiveFilter() && list.insights != null && !unfilteredReachedEnd

    private fun syncServerFilterIfNeeded(
        state: FeedUiState = feedViewModel.uiState.value,
        force: Boolean = false,
    ) {
        model.syncFilteredWorks(
            list = currentList,
            unfilteredReachedEnd = state.reachedEnd,
            refreshGeneration = state.refreshGeneration,
            force = force,
        )
    }

    private fun onFilterChanged() {
        syncServerFilterIfNeeded()
        rerenderFeedState()
        updateDockAndChrome()
    }

    private fun scheduleMaybeLoadMoreFiltered(state: FeedUiState) {
        val list = currentList ?: return
        if (model.activeTab.value != ArtlistDetailTab.WORKS || !shouldUseServerFilter(list, state.reachedEnd)) return
        val fState = model.filteredWorks.value
        if (fState.key != model.currentFilterKey(list.id, state.refreshGeneration) ||
            fState.items.isEmpty() || fState.nextUrl == null ||
            fState.loading || fState.loadingMore || fState.error != null
        ) {
            return
        }
        val listView = view?.let { feedBinding.feedListView } ?: return
        if (listView.isLayoutRequested || listView.childCount == 0) {
            listView.doOnNextLayout { maybeLoadMoreFilteredWorks() }
        } else {
            maybeLoadMoreFilteredWorks()
        }
    }

    private fun maybeLoadMoreFilteredWorks() {
        if (view == null || model.activeTab.value != ArtlistDetailTab.WORKS) return
        val list = currentList ?: return
        val state = feedViewModel.uiState.value
        if (!shouldUseServerFilter(list, state.reachedEnd)) return
        val fState = model.filteredWorks.value
        if (fState.key != model.currentFilterKey(list.id, state.refreshGeneration) ||
            fState.items.isEmpty() || fState.nextUrl == null
        ) {
            return
        }
        val listView = feedBinding.feedListView
        val adapter = feedAdapter ?: return
        val total = adapter.itemCount
        if (total <= 0 || listView.childCount == 0) return
        val lastVisible = lastVisibleAdapterPosition(listView)
        val nearBottom = !listView.canScrollVertically(1) ||
            (lastVisible != RecyclerView.NO_POSITION && lastVisible >= total - RELATED_PREFETCH_THRESHOLD)
        if (nearBottom) {
            model.loadMoreFilteredWorks()
        }
    }

    private fun scheduleMaybeLoadRelated() {
        val list = currentList ?: return
        when (model.activeTab.value) {
            ArtlistDetailTab.OVERVIEW -> model.ensureRelatedLoaded(list.id)
            ArtlistDetailTab.WORKS -> {
                val state = feedViewModel.uiState.value
                if (!state.reachedEnd || model.hasActiveFilter()) return
                val listView = view?.let { feedBinding.feedListView } ?: return
                if (listView.isLayoutRequested || listView.childCount == 0) {
                    listView.doOnNextLayout { maybeLoadRelatedOnWorks() }
                } else {
                    maybeLoadRelatedOnWorks()
                }
            }
            ArtlistDetailTab.COMMENTS -> Unit
        }
    }

    private fun maybeLoadRelatedOnWorks() {
        if (view == null || model.activeTab.value != ArtlistDetailTab.WORKS) return
        val list = currentList ?: return
        val state = feedViewModel.uiState.value
        if (!state.reachedEnd || model.hasActiveFilter()) return
        val listView = feedBinding.feedListView
        val adapter = feedAdapter ?: return
        val total = adapter.itemCount
        if (total <= 0 || listView.childCount == 0) return
        val lastVisible = lastVisibleAdapterPosition(listView)
        val nearBottom = !listView.canScrollVertically(1) ||
            (lastVisible != RecyclerView.NO_POSITION && lastVisible >= total - RELATED_PREFETCH_THRESHOLD)
        if (nearBottom) {
            model.ensureRelatedLoaded(list.id)
        }
    }

    private fun lastVisibleAdapterPosition(listView: RecyclerView): Int =
        when (val manager = listView.layoutManager) {
            is FeedIndexedLayoutManager -> manager.findLastVisibleFeedPosition()
            is StaggeredGridLayoutManager ->
                manager.findLastVisibleItemPositions(null).maxOrNull() ?: RecyclerView.NO_POSITION
            is LinearLayoutManager -> manager.findLastVisibleItemPosition()
            else -> RecyclerView.NO_POSITION
        }

    override fun onDestroyView() {
        softInputLease?.release()
        softInputLease = null
        commentBar = null
        chromeBinding = null
        topChromeOverHero = null
        dockShown = false
        dockHiddenByScroll = false
        appliedRefreshTop = -1
        super.onDestroyView()
    }

    private fun setupChromeButtons(b: FragmentArtlistDetailBinding, palette: V3Palette) {
        val ctx = requireContext()
        b.navBackContainer.pressScale(0.92f)
        b.navBackContainer.setOnClickListener {
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }
        b.navShare.pressScale(0.92f)
        b.navShare.setOnClickListener { share() }
        b.navMore.pressScale(0.92f)
        b.navMore.setOnClickListener { more(b.navMore) }

        b.dockPrimaryBtn.pressScale(0.95f)
        b.dockSecondaryBtn.pressScale(0.95f)
        b.dockSlideshowBtn.pressScale(0.92f)
        b.dockSlideshowBtn.background = ctx.ripple(
            palette.pillSecondary(ctx.dpF(999f), ctx.hairlinePx()),
            shape(ctx.dpF(999f), Color.WHITE),
        )
        b.dockSlideshowIcon.imageTintList = ColorStateList.valueOf(palette.textAccent)
        b.dockSlideshowBtn.setOnClickListener { launchSlideshow() }

        applyTopChromeStyle(overHero = false)
    }

    private fun setupCommentComposer(b: FragmentArtlistDetailBinding) {
        val ctx = requireContext()
        val host = b.commentComposerHost
        host.setBackgroundColor(chatPalette(ctx).chatComposerSurface())
        val bar = PlazaReplyBar(ctx).apply {
            composer.btnEmoji.isVisible = false
            emojiPanel.isVisible = false
            composer.etInput.setHint(R.string.comment_input_hint_artlist)
        }
        commentBar = bar
        host.removeAllViews()
        host.addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
        host.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val capped = minOf(r - l, ctx.dp(720))
            if (capped > 0 && bar.layoutParams.width != capped) {
                bar.updateLayoutParams<FrameLayout.LayoutParams> { width = capped }
            }
            updateListBottomPadding()
        }

        val input = bar.composer
        input.etInput.setText(model.commentDraft)
        input.etInput.setSelection(model.commentDraft.length)
        input.etInput.doAfterTextChanged {
            model.commentDraft = it?.toString().orEmpty()
            renderCommentComposer()
        }
        input.btnReplyBarClose.setOnClickListener {
            if (!model.commentsStore.state.value.sending) {
                model.commentsStore.setReplyTarget(null)
            }
        }
        input.btnSend.setOnClickListener {
            val draft = model.commentDraft.trim()
            if (draft.isEmpty() || currentList == null) return@setOnClickListener
            ctx.withPlazaPolicy {
                model.commentsStore.send(draft)
            }
        }
        renderCommentComposer()
    }

    private fun renderCommentComposer() {
        val b = chromeBinding ?: return
        val showComposer = currentList != null && model.activeTab.value == ArtlistDetailTab.COMMENTS
        b.commentComposerHost.isVisible = showComposer
        updateListBottomPadding()

        val input = commentBar?.composer ?: return
        val cState = model.commentsStore.state.value
        val signedIn = SessionManager.loggedInUid > 0L
        val available = showComposer && signedIn && !cState.sending
        input.etInput.isEnabled = available
        val draft = model.commentDraft.trim()
        input.btnSend.isEnabled = available && draft.isNotEmpty() && draft.codePointCount(0, draft.length) <= 2000
        input.btnReplyBarClose.isEnabled = !cState.sending
        val replyTarget = cState.replyTarget
        input.replyBar.isVisible = replyTarget != null
        if (replyTarget != null) {
            input.tvReplyBarName.text = getString(R.string.chat_reply_bar_title, replyTarget.displayName)
            input.tvReplyBarText.text = replyTarget.preview.replace('\n', ' ')
        }
    }

    private fun syncSoftInputLease() {
        val needResize = model.activeTab.value == ArtlistDetailTab.COMMENTS
        if (needResize && softInputLease == null && isResumed) {
            softInputLease = WindowSoftInputModeLease.acquireAdjustResize(requireActivity().window)
        } else if (!needResize && softInputLease != null) {
            softInputLease?.release()
            softInputLease = null
            hideKeyboard()
        }
    }

    private fun hideKeyboard() {
        val target = commentBar?.composer?.etInput ?: view ?: return
        target.clearFocus()
        val imm = requireContext().getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(target.windowToken, 0)
    }

    private fun showKeyboardForComment() {
        val input = commentBar?.composer?.etInput ?: return
        input.requestFocus()
        input.post {
            val imm = context?.getSystemService(InputMethodManager::class.java)
            imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun updateListBottomPadding() {
        val b = chromeBinding ?: return
        val listView = view?.let { feedBinding.feedListView } ?: return
        val ctx = requireContext()
        val desiredBottom = if (model.activeTab.value == ArtlistDetailTab.COMMENTS && b.commentComposerHost.isVisible) {
            val composerHeight = b.commentComposerHost.height.takeIf { it > 0 }
                ?: (maxOf(navigationBarInset, imeBottomInset) + ctx.dp(72))
            composerHeight + ctx.dp(8)
        } else {
            navigationBarInset + ctx.dp(96)
        }
        if (listView.paddingBottom != desiredBottom) {
            listView.updatePadding(top = 0, bottom = desiredBottom)
        }
    }

    private fun syncGlassQuality() {
        val b = chromeBinding ?: return
        val settings = if (::settingsProvider.isInitialized) settingsProvider.current() else null
        val quality = WitLiquidGlassQuality.fromOrdinal(settings?.liquidGlassQuality ?: 0)
        b.artlistGlassRoot.quality = quality
        b.topScrollEdge.quality = quality
        b.topScrollEdge.tone = WitLiquidGlassView.Tone.THEME
    }

    private fun updateDockAndChrome() {
        val b = chromeBinding ?: return
        val list = currentList
        if (list == null) {
            b.bottomDockGlass.isVisible = false
            dockShown = false
            renderCommentComposer()
            updateScrollChrome()
            return
        }

        b.topBarTitle.text = list.name
        b.topBarSubtitle.text = getString(R.string.artlist_counts, list.workCount, list.saveCount)

        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val state = feedViewModel.uiState.value
        val allWorks = state.visibleItems.filterIsInstance<IllustFeedItem>()
        val hasWorks = allWorks.isNotEmpty()
        val isOwner = list.uid == SessionManager.loggedInUid

        if (hasWorks) {
            // Primary: Start browsing (matches exact R.string.artlist_browse text contract)
            b.dockPrimaryBtn.text = getString(R.string.artlist_browse)
            b.dockPrimaryBtn.setTextColor(palette.onPrimary)
            b.dockPrimaryBtn.background = ctx.ripple(
                palette.pillPrimary(ctx.dpF(999f)),
                shape(ctx.dpF(999f), Color.WHITE),
            )
            val chevron = ContextCompat.getDrawable(ctx, R.drawable.ic_v3_chevron_24)?.mutate()?.apply {
                setTint(palette.onPrimary)
                setBounds(0, 0, ctx.dp(18), ctx.dp(18))
            }
            b.dockPrimaryBtn.setCompoundDrawablesRelative(null, null, chevron, null)
            b.dockPrimaryBtn.compoundDrawablePadding = ctx.dp(4)
            b.dockPrimaryBtn.setOnClickListener { openFirstDisplayedWork() }

            // Secondary: Edit (owner) or Collect/Saved (visitor)
            b.dockSecondaryBtn.isVisible = true
            if (isOwner) {
                b.dockSecondaryBtn.text = getString(R.string.artlist_edit)
                b.dockSecondaryBtn.setTextColor(palette.textAccent)
                b.dockSecondaryBtn.background = ctx.ripple(
                    palette.pillSecondary(ctx.dpF(999f), ctx.hairlinePx()),
                    shape(ctx.dpF(999f), Color.WHITE),
                )
                b.dockSecondaryBtn.setCompoundDrawablesRelative(null, null, null, null)
                b.dockSecondaryBtn.setOnClickListener { ArtlistNavigation.edit(ctx, list.id) }
            } else {
                val saved = list.saved
                b.dockSecondaryBtn.text = getString(
                    if (saved) R.string.artlist_detail_dock_saved else R.string.artlist_detail_dock_save,
                )
                val fg = if (saved) 0xFFE11D48.toInt() else palette.textAccent
                b.dockSecondaryBtn.setTextColor(fg)
                val bg = if (saved) {
                    shape(ctx.dpF(999f), 0x1FE11D48, 0x40E11D48, ctx.hairlinePx())
                } else {
                    palette.pillSecondary(ctx.dpF(999f), ctx.hairlinePx())
                }
                b.dockSecondaryBtn.background = ctx.ripple(bg, shape(ctx.dpF(999f), Color.WHITE))
                val heartIcon = ContextCompat.getDrawable(
                    ctx,
                    if (saved) R.drawable.ic_favorite_black_24dp else R.drawable.ic_favorite_border_black_24dp,
                )?.mutate()?.apply {
                    setTint(fg)
                    setBounds(0, 0, ctx.dp(17), ctx.dp(17))
                }
                b.dockSecondaryBtn.setCompoundDrawablesRelative(heartIcon, null, null, null)
                b.dockSecondaryBtn.compoundDrawablePadding = ctx.dp(5)
                b.dockSecondaryBtn.setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    toggleSaveArtlist(list)
                }
            }
            b.dockSlideshowBtn.isVisible = true
        } else {
            // No visible works: hide Browse and Slideshow, elevate Edit / Collect to primary CTA.
            b.dockSecondaryBtn.isVisible = false
            b.dockSlideshowBtn.isVisible = false
            b.dockPrimaryBtn.setCompoundDrawablesRelative(null, null, null, null)
            if (isOwner) {
                b.dockPrimaryBtn.text = getString(R.string.artlist_edit)
                b.dockPrimaryBtn.setTextColor(palette.onPrimary)
                b.dockPrimaryBtn.background = ctx.ripple(
                    palette.pillPrimary(ctx.dpF(999f)),
                    shape(ctx.dpF(999f), Color.WHITE),
                )
                b.dockPrimaryBtn.setOnClickListener { ArtlistNavigation.edit(ctx, list.id) }
            } else {
                val saved = list.saved
                b.dockPrimaryBtn.text = getString(
                    if (saved) R.string.artlist_collected else R.string.artlist_collect,
                )
                b.dockPrimaryBtn.setTextColor(if (saved) palette.textAccent else palette.onPrimary)
                val bg = if (saved) {
                    palette.pillSecondary(ctx.dpF(999f), ctx.hairlinePx())
                } else {
                    palette.pillPrimary(ctx.dpF(999f))
                }
                b.dockPrimaryBtn.background = ctx.ripple(bg, shape(ctx.dpF(999f), Color.WHITE))
                b.dockPrimaryBtn.setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    toggleSaveArtlist(list)
                }
            }
        }

        val showDock = !dockHiddenByScroll && model.activeTab.value != ArtlistDetailTab.COMMENTS
        setDockVisible(showDock)
        renderCommentComposer()
        updateScrollChrome()
    }

    private fun setDockVisible(show: Boolean) {
        val dock = chromeBinding?.bottomDockGlass ?: return
        if (currentList == null) {
            dock.isVisible = false
            dockShown = false
            return
        }
        if (show == dockShown && dock.isVisible == show) return
        dockShown = show
        dock.animate().cancel()
        if (!motionEnabled()) {
            dock.alpha = if (show) 1f else 0f
            dock.translationY = 0f
            dock.isVisible = show
            return
        }
        val offset = requireContext().dpF(24f)
        if (show) {
            if (!dock.isVisible) {
                dock.alpha = 0f
                dock.translationY = offset
                dock.isVisible = true
            }
            dock.animate().alpha(1f).translationY(0f).setDuration(200).start()
        } else {
            dock.animate().alpha(0f).translationY(offset).setDuration(180)
                .withEndAction { if (!dockShown) dock.isVisible = false }
                .start()
        }
    }

    private fun updateScrollChrome() {
        val b = chromeBinding ?: return
        val hasHeader = currentList != null
        val headerView = activeHeaderView()

        val progress: Float
        val overHero: Boolean
        if (!hasHeader) {
            progress = 0f
            overHero = false
        } else if (headerView != null) {
            val heroHeight = headerView.heroBackdropHeightPx()
            val scrolled = (-headerView.top).coerceAtLeast(0).toFloat()
            val fadeStart = (heroHeight - statusBarInset - requireContext().dp(96)).coerceAtLeast(requireContext().dp(48)).toFloat()
            val fadeSpan = requireContext().dp(64).toFloat()
            progress = ((scrolled - fadeStart * 0.45f) / fadeSpan).coerceIn(0f, 1f)
            overHero = progress < 0.55f
        } else {
            progress = 1f
            overHero = false
        }

        b.topScrollEdge.alpha = progress
        b.topTitleGroup.alpha = progress
        applyTopChromeStyle(overHero)
        setDockVisible(!dockHiddenByScroll && model.activeTab.value != ArtlistDetailTab.COMMENTS)
    }

    private fun applyTopChromeStyle(overHero: Boolean) {
        if (topChromeOverHero == overHero) return
        topChromeOverHero = overHero
        val b = chromeBinding ?: return
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)

        if (overHero) {
            val glassFill = 0x52090D16
            val glassStroke = 0x38FFFFFF
            b.navBackPill.background = shape(ctx.dpF(999f), glassFill, glassStroke, ctx.hairlinePx())
            b.navBackIcon.imageTintList = ColorStateList.valueOf(Color.WHITE)
            b.topActionsPill.background = shape(ctx.dpF(999f), glassFill, glassStroke, ctx.hairlinePx())
            b.navShareIcon.imageTintList = ColorStateList.valueOf(Color.WHITE)
            b.navMoreIcon.imageTintList = ColorStateList.valueOf(Color.WHITE)
            b.topActionsDivider.setBackgroundColor(0x38FFFFFF)
        } else {
            val pillFill = V3Palette.withAlpha(palette.cardFill, 0.88f)
            val fg = ctx.color(R.color.v3_text_1)
            b.navBackPill.background = shape(ctx.dpF(999f), pillFill, palette.cardHairline, ctx.hairlinePx())
            b.navBackIcon.imageTintList = ColorStateList.valueOf(fg)
            b.topActionsPill.background = shape(ctx.dpF(999f), pillFill, palette.cardHairline, ctx.hairlinePx())
            b.navShareIcon.imageTintList = ColorStateList.valueOf(fg)
            b.navMoreIcon.imageTintList = ColorStateList.valueOf(fg)
            b.topActionsDivider.setBackgroundColor(palette.cardHairline)
        }

        activity?.window?.let { window ->
            WindowInsetsControllerCompat(window, b.root).isAppearanceLightStatusBars =
                if (overHero) false else !palette.isDark
        }
    }

    private fun activeHeaderView(): ArtlistDetailHeaderView? {
        val listView = view?.let { feedBinding.feedListView } ?: return null
        for (i in 0 until listView.childCount) {
            val holder = listView.getChildViewHolder(listView.getChildAt(i)) as? FeedCell<*, *> ?: continue
            (holder.binding as? ArtlistDetailHeaderBinding)?.let { return it.root }
        }
        return null
    }

    private fun computeCachedInsights(
        list: Artlist,
        allWorks: List<IllustFeedItem>,
    ): ArtlistDetailInsights {
        val ids = allWorks.map { it.illust.id }
        val muteRev = IllustMuteStore.revision
        if (cachedInsightsServer == list.insights && cachedInsightsIds == ids && cachedInsightsMuteRev == muteRev) {
            return cachedInsights
        }
        cachedInsightsServer = list.insights
        cachedInsightsIds = ids
        cachedInsightsMuteRev = muteRev
        cachedInsights = resolveArtlistInsights(list.insights, allWorks.map { it.illust })
        return cachedInsights
    }

    private fun rebindHeaderOnly() {
        val listView = view?.let { feedBinding.feedListView } ?: return
        val notify = {
            val adapter = feedAdapter
            if (adapter != null && isAdded) {
                val position = adapter.currentList.indexOfFirst { it is ArtlistHeaderItem }
                if (position >= 0) adapter.notifyItemChanged(position)
            }
        }
        if (listView.isComputingLayout) {
            listView.post(notify)
        } else {
            notify()
        }
    }

    private fun rebindHeaderAndOverview() {
        if (model.activeTab.value == ArtlistDetailTab.OVERVIEW) {
            rerenderFeedState()
        } else {
            rebindHeaderOnly()
        }
        updateDockAndChrome()
    }

    private fun toggleSaveArtlist(list: Artlist) {
        model.mutate { uid ->
            ArtlistRepository.save(uid, list.id, !list.saved)
            communityCenter.invalidateUserCommunity(list.uid)
            null
        }
    }

    private fun toggleFollowOwner(ownerUid: Long, currentlyFollowing: Boolean) {
        if (followBusy || ownerUid <= 0L) return
        followBusy = true
        rebindHeaderAndOverview()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                communityCenter.setCommunityFollow(ownerUid, !currentlyFollowing)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (isAdded) Common.showToast(getString(R.string.community_follow_failed))
            } finally {
                followBusy = false
                if (isAdded) rebindHeaderAndOverview()
            }
        }
    }

    private fun openFirstDisplayedWork() {
        currentIllustItems().firstOrNull()?.let(::openDetail)
            ?: feedViewModel.uiState.value.visibleItems.filterIsInstance<IllustFeedItem>().firstOrNull()?.let(::openDetail)
    }

    private fun openWork(illust: Illust) {
        val target = feedViewModel.uiState.value.visibleItems
            .filterIsInstance<IllustFeedItem>()
            .firstOrNull { it.illust.id == illust.id }
        if (target != null) {
            openDetail(target)
        } else {
            openDetail(IllustFeedItem(illust = illust))
        }
    }

    private fun launchSlideshow() {
        val works = currentIllustItems().map { it.illust }
            .ifEmpty { feedViewModel.uiState.value.visibleItems.filterIsInstance<IllustFeedItem>().map { it.illust } }
        if (works.isEmpty()) return
        SlideshowLauncher.launchFromIllusts(requireContext(), ArrayList(works), 0, false)
    }

    private fun openUserProfile(uid: Long) {
        if (uid <= 0L) return
        startActivity(Intent(requireContext(), UActivity::class.java).putExtra(Params.USER_ID, uid))
    }

    private fun openTagSearch(tagName: String) {
        if (tagName.isBlank()) return
        startActivity(
            Intent(requireContext(), SearchActivity::class.java).apply {
                putExtra(Params.KEY_WORD, tagName)
                putExtra(Params.INDEX, 0)
            }
        )
    }

    private fun copyShareLink(listId: Long) {
        Common.copy(requireContext(), "https://pixshaft.com/artlists/$listId")
    }

    private fun share() {
        val list = currentList ?: return
        startActivity(
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(
                        Intent.EXTRA_TEXT,
                        getString(R.string.artlist_share_text, list.name, "https://pixshaft.com/artlists/${list.id}"),
                    )
                },
                getString(R.string.artlist_share),
            ),
        )
    }

    private fun more(anchor: View) {
        val list = currentList ?: return
        val hasWorks = feedViewModel.uiState.value.visibleItems.any { it is IllustFeedItem }
        WitLiquidGlassMenu.show(anchor) {
            borderless = true
            anchorIconRes = ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert
            item(getString(R.string.artlist_share), R.drawable.ic_share_black_24dp) { share() }
            item(getString(R.string.artlist_detail_copy_link), R.drawable.chat_ic_content_copy) { copyShareLink(list.id) }
            if (hasWorks) {
                item(getString(R.string.slideshow_play), R.drawable.ic_baseline_play_arrow_24) { launchSlideshow() }
            }
            item(getString(R.string.illust_list_layout), R.drawable.ic_baseline_grid_view_24) {
                IllustListLayoutPicker.show(requireContext()) { layout ->
                    if (view == null) {
                        IllustListLayout.save(layout)
                    } else {
                        val anchorId = currentIllustItems().firstOrNull()?.illust?.id ?: 0L
                        changeIllustListLayout(layout, anchorId)
                    }
                }
            }
            item(getString(R.string.artlist_more_add), R.drawable.ic_add_black_24dp) {
                startActivity(
                    Intent(requireContext(), TemplateActivity::class.java)
                        .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.SEARCH.key),
                )
            }
            if (list.uid == SessionManager.loggedInUid) {
                item(getString(R.string.artlist_edit), R.drawable.ic_collections_black_24dp) {
                    ArtlistNavigation.edit(requireContext(), list.id)
                }
                item(getString(R.string.artlist_delete), R.drawable.ic_delete_black_24dp) {
                    confirm(getString(R.string.artlist_delete), getString(R.string.artlist_delete_confirm, list.name)) {
                        model.mutate(finish = true) { uid ->
                            ArtlistRepository.delete(uid, list.id)
                            communityCenter.invalidateUserCommunity(list.uid)
                            null
                        }
                    }
                }
            }
        }
    }

    private val headerCallbacks = object : ArtlistDetailHeaderCallbacks {
        override fun onCoverClick() {
            val cover = currentList?.cover
            if (cover != null && feedViewModel.uiState.value.visibleItems.any { it is IllustFeedItem && it.illust.id == cover.id }) {
                openWork(cover)
            } else {
                openFirstDisplayedWork()
            }
        }

        override fun onCopyLinkClick() {
            currentList?.let { copyShareLink(it.id) }
        }

        override fun onQuickActionClick() {
            val list = currentList ?: return
            if (list.uid == SessionManager.loggedInUid) {
                ArtlistNavigation.edit(requireContext(), list.id)
            } else {
                toggleSaveArtlist(list)
            }
        }

        override fun onCuratorClick() {
            currentList?.let { openUserProfile(it.uid) }
        }

        override fun onFollowCuratorClick() {
            val list = currentList ?: return
            val following = communityCenter.isFollowingCached(list.uid) ?: false
            toggleFollowOwner(list.uid, following)
        }

        override fun onSelectTab(tab: ArtlistDetailTab) {
            if (model.activeTab.value == tab) return
            model.setActiveTab(tab)
            dockHiddenByScroll = tab == ArtlistDetailTab.COMMENTS
            if (tab == ArtlistDetailTab.COMMENTS) {
                model.commentsStore.ensureLoaded()
            } else if (tab == ArtlistDetailTab.OVERVIEW) {
                currentList?.let { model.ensureRelatedLoaded(it.id) }
            }
            syncSoftInputLease()
            rerenderFeedState()
            updateDockAndChrome()
        }

        override fun onSlideshowClick() = launchSlideshow()

        override fun onToggleDescription() {
            model.toggleDescriptionExpanded()
            rebindHeaderOnly()
        }

        override fun onArtistClick(artist: ArtlistArtistStat) {
            model.toggleArtistFilter(artist.uid)
            onFilterChanged()
        }

        override fun onArtistLongClick(artist: ArtlistArtistStat) {
            openUserProfile(artist.uid)
        }

        override fun onOpenArtistProfile(uid: Long) = openUserProfile(uid)

        override fun onTagClick(tag: ArtlistTagStat) {
            model.toggleTagFilter(tag.name)
            onFilterChanged()
        }

        override fun onTagLongClick(tag: ArtlistTagStat) {
            openTagSearch(tag.name)
        }

        override fun onSearchTagClick(tagName: String) = openTagSearch(tagName)

        override fun onSelectTypeFilter(filter: ArtlistWorkTypeFilter) {
            model.setTypeFilter(filter)
            onFilterChanged()
        }

        override fun onClearFilters() {
            model.clearFilters()
            onFilterChanged()
        }

        override fun onSeeAllOverview() {
            model.setActiveTab(ArtlistDetailTab.OVERVIEW)
            currentList?.let { model.ensureRelatedLoaded(it.id) }
            dockHiddenByScroll = false
            rerenderFeedState()
            updateDockAndChrome()
        }
    }

    private val overviewCallbacks = object : ArtlistOverviewCallbacks {
        override fun onSpotlightWorkClick(illust: Illust) = openWork(illust)

        override fun onCopyDescription(text: String) {
            Common.copy(requireContext(), text)
        }

        override fun onEditArtlist() {
            currentList?.let { ArtlistNavigation.edit(requireContext(), it.id) }
        }

        override fun onFilterByTag(tag: ArtlistTagStat) {
            model.selectTagAndShowWorks(tag.name)
            dockHiddenByScroll = false
            onFilterChanged()
        }

        override fun onSearchTag(tagName: String) = openTagSearch(tagName)

        override fun onOpenArtistProfile(uid: Long) = openUserProfile(uid)

        override fun onFilterByArtist(artist: ArtlistArtistStat) {
            model.selectArtistAndShowWorks(artist.uid)
            dockHiddenByScroll = false
            onFilterChanged()
        }

        override fun onCopyArtlistId(id: Long) {
            Common.copy(requireContext(), id.toString())
        }

        override fun onCopyShareLink(id: Long) = copyShareLink(id)

        override fun onShareArtlist() = share()

        override fun onOpenCuratorProfile() {
            currentList?.let { openUserProfile(it.uid) }
        }

        override fun onFollowCurator() {
            val list = currentList ?: return
            val following = communityCenter.isFollowingCached(list.uid) ?: false
            toggleFollowOwner(list.uid, following)
        }
    }

    private val commentCallbacks = object : CommentThreadCallbacks {
        override fun onLike(comment: PlazaPost) {
            model.commentsStore.like(comment)
        }

        override fun onReact(comment: PlazaPost, emoji: String) {
            model.commentsStore.react(comment, emoji)
        }

        override fun onReply(comment: PlazaPost) {
            model.commentsStore.setReplyTarget(comment)
            showKeyboardForComment()
        }

        override fun onDelete(comment: PlazaPost) {
            confirm(getString(R.string.plaza_delete_post), getString(R.string.plaza_delete_confirm)) {
                model.commentsStore.delete(comment)
            }
        }

        override fun onImage(comment: PlazaPost, index: Int, view: View) {
            if (imageViewerOpen || index !in comment.images.indices) return
            imageViewerOpen = true
            imageViewer.launch(PlazaImageViewer.intent(requireContext(), comment, index, view))
        }

        override fun onExpandThread(rootComment: PlazaPost) {
            model.commentsStore.loadMoreReplies(rootComment)
        }

        override fun onAuthorClick(uid: Long) = openUserProfile(uid)
    }

    internal fun canEdit(): Boolean = currentList?.uid == SessionManager.loggedInUid

    internal fun setCover(illust: Illust) {
        model.mutate { uid ->
            ArtlistRepository.edit(uid, model.listId, ArtlistEdit(coverId = illust.id))
            null
        }
    }

    internal fun remove(illust: Illust) {
        confirm(getString(R.string.artlist_remove), getString(R.string.artlist_remove_confirm, illust.title.orEmpty())) {
            model.mutate { uid ->
                ArtlistRepository.remove(uid, model.listId, illust.id)
                null
            }
        }
    }

    private fun confirm(title: String, message: String, action: () -> Unit) {
        WitDialog.MessageDialogBuilder(requireContext()).setTitle(title).setMessage(message)
            .addAction(R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .addAction(0, title, WitDialogAction.ACTION_PROP_NEGATIVE) { dialog, _ ->
                dialog.dismiss()
                action()
            }
            .show()
    }

    /** Adds standard 8dp spacing only to artwork grid tiles; full-span Hero/Overview/Related bleed edge-to-edge. */
    private class ArtlistFullBleedSpaceDecoration(
        private val space: Int,
    ) : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(
            outRect: Rect,
            view: View,
            parent: RecyclerView,
            state: RecyclerView.State,
        ) {
            val lp = view.layoutParams
            if (lp !is StaggeredGridLayoutManager.LayoutParams || lp.isFullSpan) return
            val spanCount = (parent.layoutManager as? StaggeredGridLayoutManager)?.spanCount ?: 1
            outRect.bottom = space
            val spanIndex = lp.spanIndex
            outRect.left = if (spanIndex == 0) space else space / 2
            outRect.right = if (spanIndex == spanCount - 1) space else space / 2
        }
    }

    companion object {
        private const val DOCK_SCROLL_SLOP_PX = 8
        private const val RELATED_PREFETCH_THRESHOLD = 4
    }
}

internal fun shouldAllowArtlistLoadMore(
    activeTab: ArtlistDetailTab,
    hasActiveFilter: Boolean,
    adapterItems: List<FeedItem>?,
): Boolean {
    if (activeTab != ArtlistDetailTab.WORKS || hasActiveFilter) return false
    if (adapterItems.isNullOrEmpty()) return false
    return adapterItems.none {
        it is ArtlistOverviewItem ||
            it is ArtlistCommentsHeaderItem ||
            it is ArtlistCommentThreadItem ||
            it is ArtlistCommentsStateItem ||
            it is ArtlistFilterStateItem ||
            it is ArtlistEmptyItem
    }
}

private class ArtlistFilterStateBinding(
    private val view: ArtlistFilterStateView,
) : ViewBinding {
    override fun getRoot(): ArtlistFilterStateView = view
}

private class ArtlistFilterStateView(context: android.content.Context) : FrameLayout(context) {
    private val palette = V3Palette.from(context)
    private val container = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
    }
    private val progress = ProgressBar(context).apply {
        indeterminateTintList = ColorStateList.valueOf(palette.primary)
        isVisible = false
    }
    private val stateView = PlazaStateView(context).apply {
        minimumHeight = context.dp(180)
        isVisible = false
    }
    private var footerRetryBtn: android.widget.TextView? = null

    init {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        container.addView(progress, LinearLayout.LayoutParams(context.dp(26), context.dp(26)))
        container.addView(stateView, LinearLayout.LayoutParams(-2, -2))
        addView(container, LayoutParams(-1, -2, Gravity.CENTER))
    }

    fun bind(item: ArtlistFilterStateItem, onRetry: () -> Unit) {
        footerRetryBtn?.let(container::removeView)
        footerRetryBtn = null

        if (item.hasItems) {
            stateView.hide()
            container.setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
            progress.isVisible = item.loadingMore
            if (!item.loadingMore && item.error != null) {
                footerRetryBtn = context.pillButton(context.getString(R.string.plaza_retry), primary = false) {
                    onRetry()
                }.also { container.addView(it, LinearLayout.LayoutParams(-2, -2)) }
            }
            return
        }

        if (item.loading) {
            stateView.hide()
            container.setPadding(context.dp(16), context.dp(48), context.dp(16), context.dp(48))
            progress.isVisible = true
        } else if (item.error != null) {
            progress.isVisible = false
            container.setPadding(context.dp(24), context.dp(20), context.dp(24), context.dp(20))
            stateView.show(
                ceui.pixiv.feeds.R.drawable.ic_feed_error,
                item.error,
                context.getString(R.string.plaza_retry),
                onRetry,
            )
        } else {
            progress.isVisible = false
            stateView.hide()
        }
    }
}

private class ArtlistCommentsHeaderBinding(
    private val view: CommentSectionHeaderView,
) : ViewBinding {
    override fun getRoot(): CommentSectionHeaderView = view
}

private class ArtlistCommentThreadBinding(
    private val view: CommentThreadView,
) : ViewBinding {
    override fun getRoot(): CommentThreadView = view
}

private class ArtlistCommentsStateBinding(
    private val view: ArtlistCommentsStateView,
) : ViewBinding {
    override fun getRoot(): ArtlistCommentsStateView = view
}

private class ArtlistCommentsStateView(context: android.content.Context) : FrameLayout(context) {
    private val palette = V3Palette.from(context)
    private val skeleton = CommentListSkeletonView(context).apply { isVisible = false }
    private val stateView = PlazaStateView(context).apply {
        minimumHeight = context.dp(260)
        isVisible = false
    }
    private val footerRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
        isVisible = false
    }
    private val footerProgress = ProgressBar(context).apply {
        indeterminateTintList = ColorStateList.valueOf(palette.primary)
        isVisible = false
    }
    private var footerRetryBtn: android.widget.TextView? = null

    init {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        addView(skeleton, LayoutParams(-1, context.dp(320)))
        addView(
            stateView,
            LayoutParams(-2, -2, Gravity.CENTER).apply {
                setMargins(context.dp(24), context.dp(20), context.dp(24), context.dp(20))
            },
        )
        footerRow.addView(footerProgress, LinearLayout.LayoutParams(context.dp(24), context.dp(24)))
        addView(footerRow, LayoutParams(-1, -2))
    }

    fun bind(item: ArtlistCommentsStateItem, onRetry: () -> Unit) {
        footerRetryBtn?.let(footerRow::removeView)
        footerRetryBtn = null

        if (item.hasItems) {
            skeleton.isVisible = false
            stateView.hide()
            footerRow.isVisible = item.loadingMore || item.error != null
            footerProgress.isVisible = item.loadingMore
            if (!item.loadingMore && item.error != null) {
                footerRetryBtn = context.pillButton(context.getString(R.string.plaza_retry), primary = false) {
                    onRetry()
                }.also { footerRow.addView(it, LinearLayout.LayoutParams(-2, -2)) }
            }
            return
        }

        footerRow.isVisible = false
        skeleton.isVisible = item.loading
        when {
            item.loading -> stateView.hide()
            item.error != null -> stateView.show(
                ceui.pixiv.feeds.R.drawable.ic_feed_error,
                context.getString(R.string.plaza_load_error_title) + "\n" + item.error.resolve(context),
                context.getString(R.string.plaza_retry),
                onRetry,
            )
            item.empty -> stateView.show(
                R.mipmap.empty_img,
                context.getString(R.string.comment_empty_artlist),
            )
            else -> stateView.hide()
        }
    }
}
