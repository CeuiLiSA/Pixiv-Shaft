package ceui.pixiv.ui.artlist

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Rect
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.viewbinding.ViewBinding
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.lisa.utils.DensityUtil
import ceui.pixiv.api.model.Illust
import ceui.pixiv.feeds.FeedIndexedLayoutManager
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.FeedViewModel
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.plaza.ui.CommentListSkeletonView
import ceui.pixiv.plaza.ui.CommentSectionHeaderView
import ceui.pixiv.plaza.ui.CommentThreadView
import ceui.pixiv.plaza.ui.PlazaStateView
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.IllustFeedFragment
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.IllustListLayout
import ceui.pixiv.ui.common.IllustMuteStore
import ceui.pixiv.ui.common.JustifiedItemDecoration
import ceui.pixiv.ui.common.JustifiedLayoutManager
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.pillButton
import com.bumptech.glide.Glide
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Common scroll/padding contract implemented by all 3 Artlist Detail ViewPager2 tabs. */
internal interface ArtlistScrollableTab {
    fun canScrollVerticallyUp(): Boolean
    fun applyBottomPadding(bottomPx: Int)
    fun scrollTabToTop()
}

/**
 * Page 0 of Artlist Detail's ViewPager2: Works showcase modules + Masonry/Justified artwork grid
 * + server/local filtering + related artlists footer.
 *
 * Shares the parent [ArtlistDetailFragment]'s [FeedViewModel] and [ArtlistModel] so detail + page 1
 * works remain a single concurrent request with zero duplicate loads.
 */
internal class ArtlistWorksTabFragment : IllustFeedFragment(), ArtlistScrollableTab {

    override val skipAiFilter: Boolean = true

    private val parentDetail: ArtlistDetailFragment?
        get() = parentFragment as? ArtlistDetailFragment

    override val feedViewModel: FeedViewModel<String>
        get() = checkNotNull(parentDetail) {
            "ArtlistWorksTabFragment must be hosted inside ArtlistDetailFragment"
        }.worksFeedViewModel

    // Pull-to-refresh is hosted by the outer ArtlistSwipeRefreshLayout wrapping CoordinatorLayout.
    // Disabling the inner SwipeRefreshLayout also lets RecyclerView dispatch nested touch & fling
    // scrolling directly to CoordinatorLayout/AppBarLayout without SwipeRefreshLayout interception.
    override val refreshEnabled: Boolean = false

    override fun shouldShowRefreshSpinner(state: FeedUiState): Boolean = false

    override fun onCreateSkeletonView(layoutManager: RecyclerView.LayoutManager): FeedSkeletonView? = null

    // Public previews must not replace the current viewer's bookmark/follow state or full detail.
    override fun poolableBeansOf(item: FeedItem): List<Illust> = emptyList()

    // Filtered results must not hand off nextUrl to VActivity: IllustFeedDetailSync unconditionally
    // appends returned pages and adopts the cursor into the unfiltered feedViewModel.
    override val detailContinuationCursor: String?
        get() = if (parentDetail?.model?.hasActiveFilter() == true) null else feedViewModel.currentCursor

    override fun canLoadMore(state: FeedUiState): Boolean {
        val parent = parentDetail ?: return false
        return shouldAllowArtlistLoadMore(
            activeTab = parent.model.activeTab.value,
            hasActiveFilter = parent.model.hasActiveFilter(),
            adapterItems = feedAdapter?.currentList,
        )
    }

    override fun onListReady(listView: RecyclerView) {
        listView.itemAnimator = null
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
        val parent = parentDetail ?: return emptyList()
        val header = visibleItems.filterIsInstance<ArtlistHeaderItem>().firstOrNull() ?: return emptyList()
        val allWorks = visibleItems.filterIsInstance<IllustFeedItem>()
        val model = parent.model
        val related = model.relatedLists.value
        val worksHeader = ArtlistWorksHeaderItem(header.list)

        val useServerFilter = parent.shouldUseServerFilter(header.list, state.reachedEnd)
        if (useServerFilter) {
            val fState = model.filteredWorks.value
            val keyMatches = fState.key == model.currentFilterKey(header.list.id, state.refreshGeneration)
            val out = ArrayList<FeedItem>(fState.items.size + 3)
            out.add(worksHeader)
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
        out.add(worksHeader)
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
            val isOwnerEmpty = header.list.workCount == 0 && header.list.uid == SessionManager.loggedInUid
            out.add(ArtlistEmptyItem(message = emptyMsg, canResetFilter = false, showQuickAdd = isOwnerEmpty))
        }
        if (state.reachedEnd && related.isNotEmpty() && !model.hasActiveFilter()) {
            out.add(ArtlistRelatedItem(header.list.id, related))
        }
        return out
    }

    override fun onCreateRenderers() = listOf(
        feedRenderer<ArtlistWorksHeaderItem, ArtlistWorksHeaderBinding>(
            inflate = { inflater, _, _ ->
                ArtlistWorksHeaderBinding(ArtlistWorksHeaderView(inflater.context, illustGlide))
            },
            fullSpan = true,
            recycle = { it.binding.root.recycle() },
        ) { cell ->
            val parent = parentDetail ?: return@feedRenderer
            val list = cell.item.list
            val feedState = feedViewModel.uiState.value
            val allWorks = feedState.visibleItems.filterIsInstance<IllustFeedItem>()
            val insights = parent.computeCachedInsights(list, allWorks)
            val model = parent.model
            val displayedWorkCount = if (parent.shouldUseServerFilter(list, feedState.reachedEnd)) {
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
            cell.binding.root.bind(
                state = ArtlistWorksHeaderState(
                    list = list,
                    insights = insights,
                    displayedWorkCount = displayedWorkCount,
                    typeFilter = model.typeFilter.value,
                    selectedTag = model.selectedTag.value,
                    selectedArtistId = model.selectedArtistId.value,
                    descriptionExpanded = model.descriptionExpanded.value,
                    isOwner = list.uid == SessionManager.loggedInUid,
                ),
                callbacks = parent.worksHeaderCallbacks,
            )
        },
        feedRenderer<ArtlistFilterStateItem, ArtlistFilterStateBinding>(
            inflate = { inflater, _, _ ->
                ArtlistFilterStateBinding(ArtlistFilterStateView(inflater.context))
            },
            fullSpan = true,
        ) { cell ->
            cell.binding.root.bind(cell.item) {
                val parent = parentDetail ?: return@bind
                if (cell.item.hasItems) parent.model.loadMoreFilteredWorks(retry = true)
                else parent.syncServerFilterIfNeeded(force = true)
            }
        },
        feedRenderer<ArtlistEmptyItem, ArtlistDetailEmptyBinding>(
            inflate = { inflater, _, _ ->
                ArtlistDetailEmptyBinding(ArtlistDetailEmptyView(inflater.context))
            },
            fullSpan = true,
        ) { cell ->
            cell.binding.root.bind(
                text = cell.item.message,
                canResetFilter = cell.item.canResetFilter,
                primaryActionText = if (cell.item.showQuickAdd) getString(R.string.artlist_quick_add_bookmarks) else null,
                onPrimaryAction = if (cell.item.showQuickAdd) {
                    { parentDetail?.openBookmarkPicker() }
                } else {
                    null
                },
            ) {
                parentDetail?.onClearFiltersFromWorks()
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
        val parent = parentDetail ?: return
        feedBinding.feedRoot.setBackgroundColor(requireContext().color(R.color.v3_bg))

        val listView = feedBinding.feedListView
        listView.itemAnimator = null
        listView.clipToPadding = false
        applyBottomPadding(parent.currentTabBottomPaddingPx(ArtlistDetailTab.WORKS))

        listView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                parent.onWorksScrolled(recyclerView, dy)
                if (dy >= 0) {
                    if (parent.model.hasActiveFilter()) {
                        maybeLoadMoreFilteredWorks()
                    } else {
                        maybeLoadRelatedOnWorks()
                    }
                }
            }
        })

        IllustMuteStore.revisionLive.observe(viewLifecycleOwner) {
            rebindWorksHeaderOnly()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    parent.model.relatedLists.collect { related ->
                        if (related.isNotEmpty() && parent.currentList != null) {
                            rerenderFeedState()
                        }
                    }
                }
                launch {
                    parent.model.filteredWorks.collect {
                        if (parent.currentList != null && parent.model.hasActiveFilter()) {
                            rerenderFeedState()
                        }
                    }
                }
            }
        }
    }

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        parentDetail?.onWorksListCommitted(state)
        scheduleMaybeLoadMoreFiltered(state)
        scheduleMaybeLoadRelated()
    }

    internal fun refreshDisplay() {
        if (view != null) {
            rerenderFeedState()
        }
    }

    internal fun rebindWorksHeaderOnly() {
        val listView = view?.let { feedBinding.feedListView } ?: return
        val notify = {
            val adapter = feedAdapter
            if (adapter != null && isAdded) {
                val position = adapter.currentList.indexOfFirst { it is ArtlistWorksHeaderItem }
                if (position >= 0) adapter.notifyItemChanged(position)
            }
        }
        if (listView.isComputingLayout) {
            listView.post(notify)
        } else {
            notify()
        }
    }

    internal fun openFirstWork(): Boolean {
        val first = currentIllustItems().firstOrNull()
            ?: feedViewModel.uiState.value.visibleItems.filterIsInstance<IllustFeedItem>().firstOrNull()
            ?: return false
        openDetail(first)
        return true
    }

    internal fun openWork(illust: Illust) {
        val target = feedViewModel.uiState.value.visibleItems
            .filterIsInstance<IllustFeedItem>()
            .firstOrNull { it.illust.id == illust.id }
        openDetail(target ?: IllustFeedItem(illust = illust))
    }

    internal fun changeLayout(layout: IllustListLayout, anchorIllustId: Long) {
        changeIllustListLayout(layout, anchorIllustId)
    }

    override fun canScrollVerticallyUp(): Boolean =
        view?.let { feedBinding.feedListView.canScrollVertically(-1) } == true

    override fun applyBottomPadding(bottomPx: Int) {
        val listView = view?.let { feedBinding.feedListView } ?: return
        if (listView.paddingBottom != bottomPx) {
            listView.updatePadding(top = 0, bottom = bottomPx)
        }
    }

    override fun scrollTabToTop() {
        scrollToTop()
    }

    private fun scheduleMaybeLoadMoreFiltered(state: FeedUiState) {
        val parent = parentDetail ?: return
        val list = parent.currentList ?: return
        if (!parent.shouldUseServerFilter(list, state.reachedEnd)) return
        val fState = parent.model.filteredWorks.value
        if (fState.key != parent.model.currentFilterKey(list.id, state.refreshGeneration) ||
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
        val parent = parentDetail ?: return
        if (view == null || parent.model.activeTab.value != ArtlistDetailTab.WORKS) return
        val list = parent.currentList ?: return
        val state = feedViewModel.uiState.value
        if (!parent.shouldUseServerFilter(list, state.reachedEnd)) return
        val fState = parent.model.filteredWorks.value
        if (fState.key != parent.model.currentFilterKey(list.id, state.refreshGeneration) ||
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
            parent.model.loadMoreFilteredWorks()
        }
    }

    internal fun scheduleMaybeLoadRelated() {
        val parent = parentDetail ?: return
        val list = parent.currentList ?: return
        if (parent.model.activeTab.value != ArtlistDetailTab.WORKS) return
        val state = feedViewModel.uiState.value
        if (!state.reachedEnd || parent.model.hasActiveFilter()) return
        val listView = view?.let { feedBinding.feedListView } ?: return
        if (listView.isLayoutRequested || listView.childCount == 0) {
            listView.doOnNextLayout { maybeLoadRelatedOnWorks() }
        } else {
            maybeLoadRelatedOnWorks()
        }
    }

    private fun maybeLoadRelatedOnWorks() {
        val parent = parentDetail ?: return
        if (view == null || parent.model.activeTab.value != ArtlistDetailTab.WORKS) return
        val list = parent.currentList ?: return
        val state = feedViewModel.uiState.value
        if (!state.reachedEnd || parent.model.hasActiveFilter()) return
        val listView = feedBinding.feedListView
        val adapter = feedAdapter ?: return
        val total = adapter.itemCount
        if (total <= 0 || listView.childCount == 0) return
        val lastVisible = lastVisibleAdapterPosition(listView)
        val nearBottom = !listView.canScrollVertically(1) ||
            (lastVisible != RecyclerView.NO_POSITION && lastVisible >= total - RELATED_PREFETCH_THRESHOLD)
        if (nearBottom) {
            parent.model.ensureRelatedLoaded(list.id)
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

    companion object {
        private const val RELATED_PREFETCH_THRESHOLD = 4
    }
}

/**
 * Page 1 of Artlist Detail's ViewPager2: Overview showcase (Spotlight carousel, Insights Bento,
 * Full Description, Tags Cloud, Ranked Artists, Archive Info) + Related Artlists carousel.
 */
internal class ArtlistOverviewTabFragment : Fragment(), ArtlistScrollableTab {

    private val parentDetail: ArtlistDetailFragment?
        get() = parentFragment as? ArtlistDetailFragment

    private var recyclerView: RecyclerView? = null
    private var adapter: OverviewAdapter? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = RecyclerView(inflater.context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        setBackgroundColor(context.color(R.color.v3_bg))
        clipToPadding = false
        itemAnimator = null
        overScrollMode = View.OVER_SCROLL_NEVER
        layoutManager = LinearLayoutManager(context)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val rv = view as RecyclerView
        recyclerView = rv
        val parent = parentDetail ?: return
        val glide = Glide.with(this)

        val ovAdapter = OverviewAdapter(glide, parent.overviewCallbacks)
        adapter = ovAdapter
        rv.adapter = ovAdapter
        applyBottomPadding(parent.currentTabBottomPaddingPx(ArtlistDetailTab.OVERVIEW))

        fun refresh() {
            val state = parent.worksFeedViewModel.uiState.value
            val list = state.visibleItems.filterIsInstance<ArtlistHeaderItem>().firstOrNull()?.list
            if (list == null) {
                ovAdapter.submit(null, emptyList(), false)
                return
            }
            val allWorks = state.visibleItems.filterIsInstance<IllustFeedItem>()
            val insights = parent.computeCachedInsights(list, allWorks)
            val viewerUid = SessionManager.loggedInUid
            val isOwner = list.uid == viewerUid
            val canFollow = !BuildConfig.IS_LITE && viewerUid > 0L && list.uid > 0L && !isOwner
            val following = if (canFollow) parent.communityCenter.isFollowingCached(list.uid) ?: false else null
            val item = ArtlistOverviewItem(
                list = list,
                insights = insights,
                ownerAvatarUrl = parent.model.ownerAvatarUrl.value,
                ownerCommunity = parent.model.ownerCommunity.value,
                followingOwner = following,
                followBusy = parent.followBusyState.value,
            )
            ovAdapter.submit(item, parent.model.relatedLists.value, isOwner)
        }

        IllustMuteStore.revisionLive.observe(viewLifecycleOwner) { refresh() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    parent.worksFeedViewModel.uiState,
                    parent.model.ownerAvatarUrl,
                    parent.model.ownerCommunity,
                    parent.communityCenter.followStates,
                    parent.followBusyState,
                ) { _, _, _, _, _ -> Unit }.collect { refresh() }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                parent.model.relatedLists.collect { refresh() }
            }
        }
    }

    override fun onDestroyView() {
        recyclerView?.adapter = null
        adapter = null
        recyclerView = null
        super.onDestroyView()
    }

    override fun canScrollVerticallyUp(): Boolean =
        recyclerView?.canScrollVertically(-1) == true

    override fun applyBottomPadding(bottomPx: Int) {
        val rv = recyclerView ?: return
        if (rv.paddingBottom != bottomPx) {
            rv.updatePadding(top = 0, bottom = bottomPx)
        }
    }

    override fun scrollTabToTop() {
        recyclerView?.smoothScrollToPosition(0)
    }

    private class OverviewAdapter(
        private val glide: com.bumptech.glide.RequestManager,
        private val callbacks: ArtlistOverviewCallbacks,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var overviewItem: ArtlistOverviewItem? = null
        private var relatedLists: List<Artlist> = emptyList()
        private var isOwner: Boolean = false

        fun submit(item: ArtlistOverviewItem?, related: List<Artlist>, owner: Boolean) {
            if (overviewItem == item && relatedLists == related && isOwner == owner) return
            overviewItem = item
            relatedLists = related
            isOwner = owner
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int {
            if (overviewItem == null) return 0
            return if (relatedLists.isNotEmpty()) 2 else 1
        }

        override fun getItemViewType(position: Int): Int = if (position == 0) TYPE_OVERVIEW else TYPE_RELATED

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            when (viewType) {
                TYPE_OVERVIEW -> OverviewHolder(ArtlistOverviewView(parent.context, glide))
                else -> RelatedHolder(ArtlistRelatedView(parent.context))
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (holder) {
                is OverviewHolder -> overviewItem?.let { holder.view.bind(it, isOwner, callbacks) }
                is RelatedHolder -> holder.view.bind(relatedLists)
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is OverviewHolder) holder.view.recycle()
        }

        private class OverviewHolder(val view: ArtlistOverviewView) : RecyclerView.ViewHolder(view)
        private class RelatedHolder(val view: ArtlistRelatedView) : RecyclerView.ViewHolder(view)

        companion object {
            private const val TYPE_OVERVIEW = 0
            private const val TYPE_RELATED = 1
        }
    }
}

/**
 * Page 2 of Artlist Detail's ViewPager2: 2-level threaded comments with infinite pagination,
 * skeleton/empty/error states, and bottom padding synced to the docked comment composer + IME.
 */
internal class ArtlistCommentsTabFragment : Fragment(), ArtlistScrollableTab {

    private val parentDetail: ArtlistDetailFragment?
        get() = parentFragment as? ArtlistDetailFragment

    private var recyclerView: RecyclerView? = null
    private var adapter: CommentsAdapter? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = RecyclerView(inflater.context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        setBackgroundColor(context.color(R.color.v3_bg))
        clipToPadding = false
        itemAnimator = null
        overScrollMode = View.OVER_SCROLL_NEVER
        layoutManager = LinearLayoutManager(context)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val rv = view as RecyclerView
        recyclerView = rv
        val parent = parentDetail ?: return
        val glide = Glide.with(this)

        val commentsAdapter = CommentsAdapter(
            glide = glide,
            callbacks = parent.commentCallbacks,
            onRetry = { item ->
                if (item.hasItems) parent.model.commentsStore.loadMore(retry = true)
                else parent.model.commentsStore.refresh()
            },
        )
        adapter = commentsAdapter
        rv.adapter = commentsAdapter
        applyBottomPadding(parent.currentTabBottomPaddingPx(ArtlistDetailTab.COMMENTS))

        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val lastChild = recyclerView.getChildAt(recyclerView.childCount - 1)
                val lastPos = if (lastChild != null) recyclerView.getChildAdapterPosition(lastChild) else RecyclerView.NO_POSITION
                val total = recyclerView.adapter?.itemCount ?: 0
                if (dy >= 0 && total > 0 && lastPos >= total - 4) {
                    parent.model.commentsStore.loadMore()
                }
            }
        })

        fun renderComments() {
            val list = parent.currentList ?: return
            val cState = parent.model.commentsStore.state.value
            val liveCount = if (cState.loadedOnce) {
                cState.totalCount
            } else {
                maxOf(parent.model.commentCount.value, list.commentCount)
            }
            val out = ArrayList<FeedItem>(cState.items.size + 3)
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
            commentsAdapter.submitList(out)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    parent.worksFeedViewModel.uiState,
                    parent.model.commentsStore.state,
                    parent.model.commentCount,
                ) { _, _, _ -> Unit }.collect { renderComments() }
            }
        }
    }

    override fun onDestroyView() {
        recyclerView?.adapter = null
        adapter = null
        recyclerView = null
        super.onDestroyView()
    }

    override fun canScrollVerticallyUp(): Boolean =
        recyclerView?.canScrollVertically(-1) == true

    override fun applyBottomPadding(bottomPx: Int) {
        val rv = recyclerView ?: return
        if (rv.paddingBottom != bottomPx) {
            rv.updatePadding(top = 0, bottom = bottomPx)
        }
    }

    override fun scrollTabToTop() {
        recyclerView?.smoothScrollToPosition(0)
    }

    private class CommentsAdapter(
        private val glide: com.bumptech.glide.RequestManager,
        private val callbacks: ceui.pixiv.plaza.ui.CommentThreadCallbacks,
        private val onRetry: (ArtlistCommentsStateItem) -> Unit,
    ) : ListAdapter<FeedItem, RecyclerView.ViewHolder>(DIFF) {

        override fun getItemViewType(position: Int): Int = when (getItem(position)) {
            is ArtlistCommentsHeaderItem -> TYPE_HEADER
            is ArtlistCommentThreadItem -> TYPE_THREAD
            else -> TYPE_STATE
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            when (viewType) {
                TYPE_HEADER -> HeaderHolder(CommentSectionHeaderView(parent.context))
                TYPE_THREAD -> ThreadHolder(CommentThreadView(parent.context, glide))
                else -> StateHolder(ArtlistCommentsStateView(parent.context))
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = getItem(position)) {
                is ArtlistCommentsHeaderItem -> (holder as HeaderHolder).view.bind(item.totalCount)
                is ArtlistCommentThreadItem -> (holder as ThreadHolder).view.bind(
                    root = item.comment,
                    targetOwnerUid = item.targetOwnerUid,
                    expansion = item.expansion,
                    busyIds = item.busyIds,
                    callbacks = callbacks,
                )
                is ArtlistCommentsStateItem -> (holder as StateHolder).view.bind(item) { onRetry(item) }
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is ThreadHolder) holder.view.clear()
        }

        private class HeaderHolder(val view: CommentSectionHeaderView) : RecyclerView.ViewHolder(view)
        private class ThreadHolder(val view: CommentThreadView) : RecyclerView.ViewHolder(view)
        private class StateHolder(val view: ArtlistCommentsStateView) : RecyclerView.ViewHolder(view)

        companion object {
            private const val TYPE_HEADER = 0
            private const val TYPE_THREAD = 1
            private const val TYPE_STATE = 2

            private val DIFF = object : DiffUtil.ItemCallback<FeedItem>() {
                override fun areItemsTheSame(oldItem: FeedItem, newItem: FeedItem): Boolean =
                    oldItem.feedKey == newItem.feedKey

                @SuppressLint("DiffUtilEquals")
                override fun areContentsTheSame(oldItem: FeedItem, newItem: FeedItem): Boolean =
                    oldItem == newItem
            }
        }
    }
}

/** Adds standard 8dp spacing only to artwork grid tiles; full-span headers/related bleed edge-to-edge. */
internal class ArtlistFullBleedSpaceDecoration(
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

internal class ArtlistFilterStateBinding(
    private val view: ArtlistFilterStateView,
) : ViewBinding {
    override fun getRoot(): ArtlistFilterStateView = view
}

internal class ArtlistFilterStateView(context: Context) : FrameLayout(context) {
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
    private var footerRetryBtn: TextView? = null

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

internal class ArtlistCommentsStateView(context: Context) : FrameLayout(context) {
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
    private var footerRetryBtn: TextView? = null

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
