package ceui.pixiv.plaza.ui

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.lisa.utils.Common
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.community.CommunityCenter
import ceui.pixiv.community.CommunityFollowKind
import ceui.pixiv.community.ui.CommunityFollowsFragment
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.LoadState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.feeds.updateItems
import ceui.pixiv.plaza.PlazaPost
import ceui.pixiv.plaza.PlazaPostCacheEntry
import ceui.pixiv.plaza.PlazaTopic
import ceui.pixiv.plaza.PlazaTopics
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.BottomDividerDecoration
import ceui.pixiv.ui.common.ToolbarThemeColors
import ceui.pixiv.ui.common.tintMenuIconsWhite
import ceui.pixiv.ui.notification.CommunityBellActionView
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.theme.*
import ceui.pixiv.ui.common.highlightItemAt
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Plaza feed on the feeds framework. The framework owns paging, pull-to-refresh, the disk
 * first page on cold start, the skeleton, empty / error states and network-restored retries;
 * [PlazaFeedController] owns the all / mine scope, the resume policy, mutations and their busy
 * marker. The page keeps the same shell as before the migration: the standard app toolbar with
 * the connected all / mine segments, edge-to-edge hairline rows, the extended "post" FAB, and
 * plaza's own error copy and alert dialogs.
 */
@AndroidEntryPoint
class PlazaFragment : FeedFragment(R.layout.fragment_plaza_feed) {
    @Inject lateinit var communityCenter: CommunityCenter

    private val controller: PlazaFeedController by viewModels()
    private val busyFollowUids = MutableStateFlow<Set<Long>>(emptySet())
    private var syncScopeSegments: (() -> Unit)? = null
    private var seenFollowRevision: Long = -1L

    // The source captures only the controller ViewModel, never this Fragment or its views.
    override val feedViewModel by feedViewModels { controller.source }

    private var imageViewerOpen = false
    private val imageViewer =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            imageViewerOpen = false
        }

    /** True between the user's pull and the end of that refresh; only then does the ring spin. */
    private var userPulled = false

    /** True while the list restarts for another scope (all / mine / account); shows the skeleton. */
    private var switchingScope = false
    private var alertedAppendError: LoadState.Error? = null

    /** The just-published post waiting to be seen at the top; see [onResume] / [onListCommitted]. */
    private var pendingHighlightPostId: Long? = null
    private var observers = mutableMapOf<Long, Observer<PlazaPostCacheEntry>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        controller.initFilters(
            arguments?.getString(ARG_TOPIC),
            arguments?.getLong(ARG_OBJECT_ID, 0L)?.takeIf { it > 0L },
            arguments?.getString(ARG_OBJECT_TYPE),
        )
        super.onCreate(savedInstanceState)
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out androidx.viewbinding.ViewBinding>> =
        listOf(
            feedRenderer<PlazaPostItem, PostViewBinding>(
                inflate = { _, parent, _ -> PostViewBinding(PostView(parent.context)) },
                recycle = { it.binding.root.clear() },
                // Rebind in place; a non-null payload also keeps any change cross-fade away.
                changePayload = { _, _ -> Unit },
            ) { cell ->
                val item = cell.item
                controller.ensureFreshImages(item.post)
                val cachedFollow = communityCenter.isFollowingCached(item.post.uid)
                val isFollowing = cachedFollow ?: item.followingAuthor
                cell.binding.root.bind(
                    item.post,
                    item.busy,
                    false,
                    controller::like,
                    ::confirmDelete,
                    ::preview,
                    controller::react,
                    onTopicClick = { selected -> selectTopic(selected) },
                    followingAuthor = isFollowing,
                    followBusy = item.followBusy,
                    onFollowClick = if (!BuildConfig.IS_LITE) {
                        { post, currentlyFollowing ->
                            toggleFollowAuthor(post.uid, currentlyFollowing)
                        }
                    } else null,
                )
            }
        )

    override fun onCreateLayoutManager(): RecyclerView.LayoutManager =
        LinearLayoutManager(requireContext())

    override fun onCreateSkeletonView(layoutManager: RecyclerView.LayoutManager): FeedSkeletonView =
        PlazaSkeletonView(requireContext())

    override fun onListReady(listView: RecyclerView) {
        val ctx = requireContext()
        // Rows are edge-to-edge; only a full-bleed hairline separates them, drawn by the
        // decoration so prepends and appends never miss a line. No item animator: like the
        // download lists, updates snap instead of cross-fading or sliding.
        listView.addItemDecoration(BottomDividerDecoration(ctx, R.drawable.hairline_divider))
        listView.itemAnimator = null
        listView.clipToPadding = false
        listView.setPadding(0, 0, 0, ctx.dp(96))
        listView.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
    }

    override val emptyStateText: CharSequence
        get() = when (controller.scope) {
            PlazaScope.MINE ->
                getString(R.string.plaza_mine_empty) + "\n" + getString(R.string.plaza_mine_empty_desc)
            PlazaScope.FOLLOWING ->
                getString(R.string.plaza_following_empty_title) + "\n" + getString(R.string.plaza_following_empty_desc)
            PlazaScope.ALL ->
                getString(R.string.plaza_empty_title) + "\n" + getString(R.string.plaza_empty_desc)
        }

    override val emptyStateAction: Pair<CharSequence, () -> Unit>
        get() = if (controller.scope == PlazaScope.FOLLOWING) {
            getString(R.string.plaza_following_empty_action) to {
                if (controller.selectScope(PlazaScope.ALL)) {
                    syncScopeSegments?.invoke()
                    view?.let(::renderFollowingBar)
                    feedBinding.feedListView.scrollToPosition(0)
                    restartScope()
                }
            }
        } else {
            getString(R.string.plaza_compose_title) to {
                requireContext().openComposer(
                    topic = controller.topic,
                    objectId = controller.filterObjectId,
                    objectType = controller.filterObjectType,
                )
            }
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        val center = communityCenter
        controller.onPostsLoadedCallback = { posts, viewerUid ->
            val seeds = buildMap {
                for (post in posts) {
                    if (post.uid > 0L && post.uid != viewerUid) {
                        put(post.uid, post.authorFollowing)
                    }
                }
            }
            if (seeds.isNotEmpty()) center.seedFollowStates(seeds, viewerUid)
        }
        val toolbar = setupPlazaToolbar(view, ctx.getString(R.string.plaza_title))
        installFilter(toolbar)
        val bellAction = if (!BuildConfig.IS_LITE) {
            CommunityBellActionView(ctx).also { bell ->
                toolbar.addView(
                    bell,
                    Toolbar.LayoutParams(ctx.dp(48), ctx.dp(48), Gravity.END or Gravity.CENTER_VERTICAL),
                )
            }
        } else null
        toolbar.menu.add(Menu.NONE, R.id.action_more, Menu.NONE, R.string.more_actions).apply {
            setIcon(ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        toolbar.tintMenuIconsWhite()
        toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_more) {
                val anchor = toolbar.findViewById<View>(R.id.action_more) ?: toolbar
                val barBg = ToolbarThemeColors.background(ctx)
                WitLiquidGlassMenu.show(anchor) {
                    borderless = true
                    startPlatterColor = barBg
                    anchorIconRes = ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert
                    if (!BuildConfig.IS_LITE) {
                        item(getString(R.string.community_follows_entry)) {
                            CommunityFollowsFragment.open(ctx, CommunityFollowKind.FOLLOWING)
                        }
                    }
                    item(getString(R.string.plaza_blocked_users)) {
                        ctx.showPlazaModeration(0, 0, "blocks")
                    }
                }
                true
            } else {
                false
            }
        }
        styleStateViews()
        renderTopicsBar(view, controller.topics.value)
        renderObjectFilterBar(view)
        renderFollowingBar(view)
        if (seenFollowRevision < 0L) {
            seenFollowRevision = communityCenter.followRevision.value
        }
        controller.loadTopics()
        // Every refresh entry point goes through the controller so it waits for a mutation.
        feedBinding.feedRefreshLayout.setOnRefreshListener {
            userPulled = true
            refreshNow()
        }
        feedBinding.feedStateText.setOnClickListener { refreshNow() }

        val content = view.findViewById<FrameLayout>(R.id.plaza_content)
        val column = view.findViewById<View>(R.id.plaza_column)
        val fab = installComposeFab(content, feedBinding.feedListView)
        // Keep text and media readable on wide panes without changing toolbar geometry.
        content.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val width = minOf(r - l, ctx.dp(720))
            if (column.layoutParams.width != width) {
                column.layoutParams =
                    FrameLayout.LayoutParams(width, -1, Gravity.CENTER_HORIZONTAL)
            }
            val margin = (r - l - width) / 2 + ctx.dp(16)
            val lp = fab.layoutParams as FrameLayout.LayoutParams
            if (lp.marginEnd != margin) {
                lp.marginEnd = margin
                fab.layoutParams = lp
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Subscribes after FeedFragment's own collector, so every emission reaches
                // syncPlazaState once the framework has finished painting that same state.
                launch { feedViewModel.uiState.collect(::syncPlazaState) }
                launch { controller.refreshRequests.collect { feedViewModel.refresh() } }
                launch {
                    var seen = PlazaRepository.safetyRevision.value
                    PlazaRepository.safetyRevision.collect { revision ->
                        if (revision != seen) { seen = revision; refreshNow() }
                    }
                }
                launch {
                    controller.busyIds.collect { busy ->
                        feedViewModel.updateItems<PlazaPostItem> { item ->
                            val b = item.post.id in busy
                            if (item.busy == b) item else item.copy(busy = b)
                        }
                    }
                }
                launch {
                    controller.topics.collect { items -> renderTopicsBar(view, items) }
                }
                launch {
                    controller.error.collect {
                        controller.takeErrorForAlert()?.let(ctx::showPlazaError)
                    }
                }
                if (bellAction != null) {
                    launch {
                        communityCenter.unread.collect { summary ->
                            bellAction.updateUnread(summary.unreadCount)
                        }
                    }
                    launch { communityCenter.refreshUnread(force = false) }
                }
                launch {
                    communityCenter.followStates.collect { map ->
                        if (map.isEmpty()) return@collect
                        feedViewModel.updateItems<PlazaPostItem> { item ->
                            val updated = map[item.post.uid]
                            if (updated != null && updated != item.followingAuthor) {
                                item.copy(followingAuthor = updated)
                            } else item
                        }
                    }
                }
                launch {
                    busyFollowUids.collect { busySet ->
                        feedViewModel.updateItems<PlazaPostItem> { item ->
                            val busy = item.post.uid in busySet
                            if (item.followBusy == busy) item else item.copy(followBusy = busy)
                        }
                    }
                }
                launch {
                    communityCenter.followRevision.collect { rev ->
                        if (rev != seenFollowRevision) {
                            seenFollowRevision = rev
                            if (controller.scope == PlazaScope.FOLLOWING) {
                                refreshNow()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun toggleFollowAuthor(targetUid: Long, currentlyFollowing: Boolean) {
        if (targetUid <= 0L || targetUid in busyFollowUids.value) return
        busyFollowUids.update { it + targetUid }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                communityCenter.setCommunityFollow(targetUid, !currentlyFollowing)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (isAdded) Common.showToast(getString(R.string.community_follow_failed))
            } finally {
                busyFollowUids.update { it - targetUid }
            }
        }
    }

    /** Runs a refresh now unless a mutation is in flight; then the controller replays it. */
    private fun refreshNow() {
        if (controller.requestRefresh()) feedViewModel.refresh()
    }

    /**
     * Restart the list for another scope: the old rows leave at once, the scope's disk
     * snapshot shows while the network first page loads, exactly as before the migration.
     *
     * Deliberately not routed through [refreshNow]: a scope restart must not be deferred behind
     * an in-flight mutation, because the list has already been emptied and a deferred refresh
     * would leave the page sitting on the "no posts yet" empty state until that mutation
     * finishes. A stale page still cannot overwrite the mutation — [PlazaFeedSource] refetches
     * any page whose revision moved while it was in flight.
     */
    private fun restartScope() {
        val vm = feedViewModel
        switchingScope = true
        vm.refresh()
        vm.adoptCursorAndMutateItems(null) { emptyList() }
        viewLifecycleOwner.lifecycleScope.launch {
            val restored =
                try {
                    controller.source.loadFromCache()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                } ?: return@launch
            val state = vm.uiState.value
            // Never let a late snapshot replace a network page that already arrived.
            if (state.items.isEmpty() && (switchingScope || state.refresh is LoadState.Error)) {
                vm.adoptCursorAndMutateItems(restored.nextCursor) { restored.items }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        view?.let(::renderFollowingBar)
        showSentPost()
        when (controller.enter()) {
            PlazaFeedController.Entry.SWITCH_SCOPE -> {
                controller.loadTopics()
                restartScope()
            }
            PlazaFeedController.Entry.REFRESH -> {
                controller.loadTopics()
                refreshNow()
            }
            PlazaFeedController.Entry.NONE -> Unit
        }
    }

    /**
     * The composer's response is the complete post, so it goes to the top of the list right
     * away (the refresh that [controller] schedules for the moved revision only reconciles).
     * Scrolling waits for [onListCommitted]: mutateItems only changes the StateFlow, and the
     * adapter reflects it after the diff commit, so scrolling now would target stale content.
     */
    private fun showSentPost() {
        val post = PlazaRepository.consumeSent(SessionManager.loggedInUid) ?: return
        if (controller.scope == PlazaScope.FOLLOWING) return
        val topicOk = controller.topic == null || post.normalizedTopic == controller.topic
        val objOk = controller.filterObjectId == null ||
            (post.objectId == controller.filterObjectId && post.objectType == (controller.filterObjectType ?: "illust"))
        if (!topicOk || !objOk) return
        pendingHighlightPostId = post.id
        feedViewModel.mutateItems { items ->
            listOf(PlazaPostItem(post)) + items.filterNot { (it as? PlazaPostItem)?.post?.id == post.id }
        }
    }

    override fun onListCommitted(state: FeedUiState) {
        val targetId = pendingHighlightPostId ?: return
        val top = state.items.firstOrNull() as? PlazaPostItem
        if (top?.post?.id != targetId) return
        // The diff commits on a later frame; the user may have left the page by then. Keep the
        // pending id so a recreated view still gets its scroll and bounce.
        if (view == null) return
        pendingHighlightPostId = null
        val list = feedBinding.feedListView
        // Deep in the feed a smooth scroll would crawl through every row; jump instead and let
        // the bounce alone say "here it is".
        val first = (list.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition() ?: 0
        if (first > SMOOTH_SCROLL_MAX_ROWS) list.scrollToPosition(0) else list.smoothScrollToPosition(0)
        list.highlightItemAt(0, HIGHLIGHT_MAX_RETRIES)
    }

    override fun onNetworkRestored() {
        val state = feedViewModel.uiState.value
        when {
            state.showFullscreenError -> refreshNow()
            state.append is LoadState.Error -> feedViewModel.retryAppend()
        }
    }

    override fun onRefreshFailedWithContent(throwable: Throwable) {
        requireContext().showPlazaError(throwable.plazaMessage())
    }

    /**
     * The ring belongs to the user's pull gesture. Cold-start cache refreshes, resume refreshes,
     * network-restored retries and scope switches load silently, as they did before the
     * migration (docs/plaza-design-review.md, 2026-09-16).
     */
    override fun shouldShowRefreshSpinner(state: FeedUiState): Boolean =
        userPulled && super.shouldShowRefreshSpinner(state)

    /**
     * The page's last word on each state, applied after the framework's `render` has painted it.
     *
     * This deliberately does not hang off `onListCommitted`: that callback rides
     * `AsyncListDiffer.submitList`, which runs synchronously — before `render` touches any view —
     * whenever the submitted list is the same instance as the current one. A plain refresh is
     * exactly that case (only `refresh` flips to Loading, `items` keeps its instance), so
     * corrections made there would be overwritten in the same pass, and the callback can also
     * arrive after `onDestroyView` for an async diff.
     */
    private fun syncPlazaState(state: FeedUiState) {
        val ctx = requireContext()
        val binding = feedBinding
        if (state.refresh !is LoadState.Loading) {
            userPulled = false
            switchingScope = false
        }
        // A scope restart empties the list on purpose. Keep the first-screen skeleton instead of
        // the framework's empty state, which would claim this account has no posts.
        if (switchingScope && state.items.isEmpty()) {
            binding.feedSkeleton.isVisible = true
            binding.feedStateContainer.isVisible = false
        }
        // Plaza's own status-code copy: the host's shared mapping falls back to printing the
        // Tokyo API's raw error body when it carries no user_message.
        if (state.showFullscreenError) {
            binding.feedStateText.text =
                (state.refresh as LoadState.Error).throwable.plazaMessage().resolve(ctx) + "\n" +
                    getString(ceui.pixiv.feeds.R.string.feed_error_tap_retry)
        }
        val appendError = state.append as? LoadState.Error
        if (appendError != null && appendError !== alertedAppendError) {
            alertedAppendError = appendError
            ctx.showPlazaError(appendError.throwable.plazaMessage())
        }
        syncObservers(state.items)
    }

    /** Observe the same ObjectPool entries as the detail page; edits land in the feed rows. */
    private fun syncObservers(items: List<FeedItem>) {
        val ids = items.mapNotNullTo(HashSet()) { (it as? PlazaPostItem)?.post?.id }
        (observers.keys - ids).forEach { id ->
            observers.remove(id)?.let { ObjectPool.get<PlazaPostCacheEntry>(id).removeObserver(it) }
        }
        (ids - observers.keys).forEach { id ->
            val observer = Observer<PlazaPostCacheEntry> { entry -> onPooledEntry(id, entry) }
            observers[id] = observer
            ObjectPool.get<PlazaPostCacheEntry>(id).observe(viewLifecycleOwner, observer)
        }
    }

    private fun onPooledEntry(id: Long, entry: PlazaPostCacheEntry) {
        val uid = controller.account
        if (entry.viewerUid != uid || uid != SessionManager.loggedInUid) return
        feedViewModel.mutateItems { list ->
            val index = list.indexOfFirst { it is PlazaPostItem && it.post.id == id }
            if (index < 0) return@mutateItems list
            val item = list[index] as PlazaPostItem
            val post = entry.post
            when {
                post == null -> list.filterIndexed { i, _ -> i != index }
                item.post === post -> list
                else -> ArrayList(list).also { it[index] = item.copy(post = post) }
            }
        }
    }

    /** The framework's state views in plaza's V3 type and pill, as the pages looked before. */
    private fun styleStateViews() {
        val ctx = requireContext()
        val p = V3Palette.from(ctx)
        feedBinding.feedStateText.apply {
            typeface = ctx.v3Font(400)
            textSize = 14f
            setTextColor(ctx.color(R.color.v3_text_2))
            lineHeightRatio(1.6f)
        }
        feedBinding.feedStateAction.apply {
            typeface = ctx.v3Font(600)
            textSize = 14f
            setTextColor(p.onPrimary)
            background = ctx.ripple(p.pillPrimary(999f), shape(999f, Color.WHITE))
            minHeight = ctx.dp(48)
            setPadding(ctx.dp(20), ctx.dp(10), ctx.dp(20), ctx.dp(10))
            pressScale()
        }
    }

    /** MD3-E connected segments on the coloured toolbar: 全部 / 关注 / 我的. */
    private fun installFilter(toolbar: Toolbar) {
        val ctx = requireContext()
        toolbar.findViewById<TextView>(R.id.toolbar_title).isVisible = false
        val track =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundResource(R.drawable.bg_toolbar_segment_track)
                setPadding(ctx.dp(3), ctx.dp(3), ctx.dp(3), ctx.dp(3))
            }
        val options = mutableListOf<Pair<TextView, PlazaScope>>()
        fun sync() = options.forEach { (option, s) -> option.isSelected = s == controller.scope }
        syncScopeSegments = ::sync
        val segmentItems = buildList {
            add(R.string.plaza_filter_all to PlazaScope.ALL)
            if (!BuildConfig.IS_LITE) add(R.string.plaza_filter_following to PlazaScope.FOLLOWING)
            add(R.string.plaza_filter_mine to PlazaScope.MINE)
        }
        segmentItems.forEach { (res, targetScope) ->
            val option =
                ctx.label(ctx.getString(res), 12.5f, 600).apply {
                    setTextColor(ContextCompat.getColorStateList(ctx, R.color.toolbar_segment_text))
                    setBackgroundResource(R.drawable.bg_toolbar_segment_option)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    minWidth = ctx.dp(48)
                    minHeight = ctx.dp(36)
                    setPadding(ctx.dp(10), ctx.dp(7), ctx.dp(10), ctx.dp(7))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        if (!controller.selectScope(targetScope)) return@setOnClickListener
                        sync()
                        view?.let(::renderFollowingBar)
                        feedBinding.feedListView.scrollToPosition(0)
                        restartScope()
                    }
                }
            options += option to targetScope
            track.addView(option, LinearLayout.LayoutParams(-2, -2))
        }
        sync()
        toolbar.addView(track, Toolbar.LayoutParams(-2, -2, Gravity.CENTER))
    }

    private fun selectTopic(topicId: String?) {
        val next = topicId?.takeUnless { it == controller.topic }
        if (!controller.selectTopic(next)) return
        view?.let { renderTopicsBar(it, controller.topics.value) }
        feedBinding.feedListView.scrollToPosition(0)
        restartScope()
    }

    private fun renderTopicsBar(root: View, topics: List<PlazaTopic>) {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val container = root.findViewById<LinearLayout>(R.id.plaza_topics_container) ?: return
        container.removeAllViews()

        val activeTopic = controller.topic
        val entries = mutableListOf<Triple<String?, String, Boolean>>()
        entries += Triple(null, ctx.getString(R.string.plaza_topic_all), activeTopic == null)
        topics.forEach { t ->
            val label = buildString {
                append(PlazaTopics.pillText(ctx, t.id))
                if (t.postCount > 0) append(" · ").append(t.postCount)
            }
            entries += Triple(t.id, label, activeTopic == t.id)
        }
        if (activeTopic != null && topics.none { it.id == activeTopic }) {
            entries += Triple(activeTopic, PlazaTopics.pillText(ctx, activeTopic), true)
        }

        entries.forEachIndexed { index, (topicId, label, selected) ->
            val chip = ctx.label(
                label,
                13f,
                if (selected) 700 else 500,
                if (selected) palette.textAccent else ctx.color(R.color.v3_text_2),
            ).apply {
                typeface = ctx.v3Font(if (selected) 600 else 500)
                gravity = Gravity.CENTER
                minHeight = ctx.dp(34)
                setPadding(ctx.dp(12), ctx.dp(6), ctx.dp(12), ctx.dp(6))
                background = if (selected) {
                    shape(ctx.dpF(99f), palette.alpha20, palette.alpha30, ctx.hairlinePx())
                } else {
                    shape(ctx.dpF(99f), palette.alpha08, palette.alpha15, ctx.hairlinePx())
                }
                isClickable = true
                isFocusable = true
                pressScale()
                setOnClickListener {
                    if (topicId == null) {
                        if (controller.selectTopic(null)) {
                            renderTopicsBar(root, controller.topics.value)
                            feedBinding.feedListView.scrollToPosition(0)
                            restartScope()
                        }
                    } else {
                        selectTopic(topicId)
                    }
                }
            }
            container.addView(
                chip,
                LinearLayout.LayoutParams(-2, -2).apply {
                    if (index > 0) marginStart = ctx.dp(8)
                },
            )
        }
    }

    private fun renderFollowingBar(root: View) {
        val bar = root.findViewById<LinearLayout>(R.id.plaza_following_bar) ?: return
        val visible = !BuildConfig.IS_LITE && controller.scope == PlazaScope.FOLLOWING
        bar.isVisible = visible
        if (!visible || bar.childCount > 0) return

        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val surfaceBg = ColorUtils.compositeColors(palette.alpha08, ctx.color(R.color.v3_bg))
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(48)
            setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(12), ctx.dp(10))
            background = ctx.ripple(ColorDrawable(surfaceBg), ColorDrawable(Color.WHITE))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                CommunityFollowsFragment.open(ctx, CommunityFollowKind.FOLLOWING)
            }
        }
        val icon = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_supervisor_account_black_24dp)
            setColorFilter(palette.textAccent)
        }
        val title = ctx.label(
            ctx.getString(R.string.plaza_following_manage_entry),
            13.5f,
            600,
            ctx.color(R.color.v3_text_1),
        ).apply {
            lineHeightRatio(1.35f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val action = ctx.label(
            ctx.getString(R.string.plaza_following_manage_action),
            12.5f,
            600,
            palette.textAccent,
        ).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val chevron = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_v3_chevron_24)
            setColorFilter(palette.textAccent)
        }
        row.addView(icon, LinearLayout.LayoutParams(ctx.dp(20), ctx.dp(20)))
        row.addView(
            title,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = ctx.dp(10)
                marginEnd = ctx.dp(8)
            },
        )
        row.addView(action, LinearLayout.LayoutParams(-2, -2))
        row.addView(
            chevron,
            LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)).apply {
                marginStart = ctx.dp(2)
            },
        )
        bar.addView(row, LinearLayout.LayoutParams(-1, -2))
        bar.addView(
            View(ctx).apply { setBackgroundResource(R.drawable.hairline_divider) },
            LinearLayout.LayoutParams(-1, 1),
        )
    }

    private fun renderObjectFilterBar(root: View) {
        val bar = root.findViewById<LinearLayout>(R.id.plaza_object_filter_bar) ?: return
        bar.removeAllViews()
        val objId = controller.filterObjectId
        if (objId == null) {
            bar.isVisible = false
            return
        }
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        bar.isVisible = true
        val objLabel = "${ctx.getString(R.string.plaza_object_filter_title)} · ${ctx.objectLabel(controller.filterObjectType)} #$objId"
        val badge = ctx.label("$objLabel   ✕", 12f, 600, palette.textAccent).apply {
            typeface = ctx.v3Font(600)
            setPadding(ctx.dp(12), ctx.dp(6), ctx.dp(12), ctx.dp(6))
            background = shape(ctx.dpF(99f), palette.alpha08, palette.alpha15, ctx.hairlinePx())
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (controller.clearObjectFilter()) {
                    renderObjectFilterBar(root)
                    feedBinding.feedListView.scrollToPosition(0)
                    restartScope()
                }
            }
        }
        bar.addView(badge, LinearLayout.LayoutParams(-2, -2))
    }

    /** Extended FAB: the feed's single strongest action, retreating while the user reads. */
    private fun installComposeFab(frame: FrameLayout, list: RecyclerView): View {
        val ctx = requireContext()
        val fab =
            ctx.pillButton(
                ctx.getString(R.string.plaza_compose_title),
                primary = true,
                icon = R.drawable.ic_add_black_24dp,
            ) {
                ctx.openComposer(
                    topic = controller.topic,
                    objectId = controller.filterObjectId,
                    objectType = controller.filterObjectType,
                )
            }
                .apply {
                    minHeight = ctx.dp(52)
                    setPadding(ctx.dp(20), 0, ctx.dp(24), 0)
                    elevation = ctx.dpF(4f)
                    outlineProvider = ViewOutlineProvider.BACKGROUND
                }
        frame.addView(
            fab,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(16))
            },
        )
        var shown = true
        fun setShown(value: Boolean) {
            if (shown == value) return
            shown = value
            fab.animate().cancel()
            if (!motionEnabled()) {
                fab.isVisible = value
                fab.scaleX = 1f
                fab.scaleY = 1f
                fab.alpha = 1f
                return
            }
            if (value) fab.isVisible = true
            fab.animate()
                .scaleX(if (value) 1f else .8f)
                .scaleY(if (value) 1f else .8f)
                .alpha(if (value) 1f else 0f)
                .setDuration(200)
                .withEndAction { if (!value) fab.isVisible = false }
                .start()
        }
        list.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dy > ctx.dp(8)) setShown(false)
                    else if (dy < -ctx.dp(8) || !rv.canScrollVertically(-1)) setShown(true)
                }
            }
        )
        return fab
    }

    override fun onDestroyView() {
        // Lifecycle-bound observers are already detached; only the bookkeeping remains.
        observers.clear()
        syncScopeSegments = null
        controller.onPostsLoadedCallback = { _, _ -> }
        super.onDestroyView()
    }

    private fun confirmDelete(post: PlazaPost) {
        WitDialog.MessageDialogBuilder(requireContext())
            .setMessage(getString(R.string.plaza_delete_confirm))
            .addAction(getString(R.string.cancel)) { d, _ -> d.dismiss() }
            .addAction(0, R.string.plaza_delete_confirm_yes, WitDialogAction.ACTION_PROP_NEGATIVE) { d, _ ->
                d.dismiss()
                controller.delete(post)
            }
            .show()
    }

    private fun preview(post: PlazaPost, index: Int, thumbnail: View) {
        if (imageViewerOpen || index !in post.images.indices) return
        imageViewerOpen = true
        imageViewer.launch(PlazaImageViewer.intent(requireContext(), post, index, thumbnail))
    }

    companion object {
        const val ARG_OBJECT_ID = "plaza_object_id"
        const val ARG_OBJECT_TYPE = "plaza_object_type"
        const val ARG_TOPIC = "plaza_topic"
        /** Beyond this many rows above the viewport, jump to the top instead of smooth-scrolling. */
        private const val SMOOTH_SCROLL_MAX_ROWS = 12
        /** Covers a full smooth scroll plus the next layout pass, at 100ms per retry. */
        private const val HIGHLIGHT_MAX_RETRIES = 30
    }

}

/** feeds hands over a Throwable; plaza's mapping wants the Exception it usually is. */
internal fun Throwable.plazaMessage() = plazaError(this as? Exception ?: Exception(this))
