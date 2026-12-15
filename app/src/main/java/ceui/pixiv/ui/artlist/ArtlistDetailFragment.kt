package ceui.pixiv.ui.artlist

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import ceui.pixiv.witstudio.haptic.WitHaptics
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.lisa.activities.SearchActivity
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.activities.UActivity
import ceui.lisa.activities.VActivity
import ceui.lisa.core.Container
import ceui.lisa.core.PageData
import ceui.lisa.databinding.FragmentArtlistDetailBinding
import ceui.lisa.utils.Common
import ceui.lisa.utils.Params
import ceui.pixiv.api.model.Illust
import ceui.pixiv.chat.ui.chatComposerSurface
import ceui.pixiv.chat.ui.chatPalette
import ceui.pixiv.community.CommunityCenter
import ceui.pixiv.communication.EventSource
import ceui.pixiv.events.ContentReactionChanged
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.FeedViewModel
import ceui.pixiv.feeds.LoadState
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.feeds.host.ShaftFeedHost
import ceui.pixiv.panel.WindowSoftInputModeLease
import ceui.pixiv.plaza.PlazaPost
import ceui.pixiv.plaza.ui.CommentThreadCallbacks
import ceui.pixiv.plaza.ui.PlazaImageViewer
import ceui.pixiv.plaza.ui.PlazaReplyBar
import ceui.pixiv.plaza.ui.PlazaRepository
import ceui.pixiv.plaza.ui.PlazaStateView
import ceui.pixiv.plaza.ui.showPlazaError
import ceui.pixiv.plaza.ui.withPlazaPolicy
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.IllustListLayout
import ceui.pixiv.ui.common.IllustMuteStore
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.settings.IllustListLayoutPicker
import ceui.pixiv.ui.slideshow.SlideshowLauncher
import ceui.pixiv.utils.pinHostGlide
import ceui.pixiv.utils.playToggleHaptic
import ceui.pixiv.widgets.applyV3RefreshTheme
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.motion.WitMotionCurves
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import dagger.hilt.android.AndroidEntryPoint
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

@AndroidEntryPoint
class ArtlistDetailFragment : Fragment(R.layout.fragment_artlist_detail) {
    @Inject lateinit var communityCenter: CommunityCenter

    @Inject lateinit var settingsProvider: SettingsProvider

    @Inject lateinit var contentReactions: EventSource<ContentReactionChanged>

    internal val model: ArtlistModel by viewModels()
    internal val worksFeedViewModel: FeedViewModel<String> by feedViewModels<String>(autoLoad = false) { model.works }

    private val glide: RequestManager by lazy { Glide.with(this) }

    private var chromeBinding: FragmentArtlistDetailBinding? = null
    private var heroView: ArtlistHeroView? = null
    private var stickyTabBar: ArtlistStickyTabBarView? = null
    private var tabMediator: TabLayoutMediator? = null
    private var pageChangeCallback: ViewPager2.OnPageChangeCallback? = null
    private var tabSelectedListener: TabLayout.OnTabSelectedListener? = null
    private var initialSkeletonView: ArtlistDetailSkeletonView? = null
    private var initialErrorView: PlazaStateView? = null
    private var commentBar: PlazaReplyBar? = null
    private var groupAssignSheet: ArtlistGroupAssignSheet? = null
    private var groupAssignJob: Job? = null
    private var softInputLease: WindowSoftInputModeLease.Handle? = null
    private var imageViewerOpen = false
    private val imageViewer =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            imageViewerOpen = false
        }

    private val mutableFollowBusy = MutableStateFlow(false)
    internal val followBusyState: StateFlow<Boolean> = mutableFollowBusy.asStateFlow()

    private var statusBarInset = 0
    private var navigationBarInset = 0
    private var imeBottomInset = 0
    private var appliedToolbarHeightPx = -1
    private var lastAppBarOffset = 0
    private var viewPagerScrollState = ViewPager2.SCROLL_STATE_IDLE
    private var topChromeOverHero: Boolean? = null
    private var dockHiddenByScroll = false
    private var dockShown = false
    private var revealedDetailContent = false
    private var commentComposerShown = false
    private var commentComposerAnimatingOut = false
    private var detailRevealSpring: SpringAnimation? = null

    private var cachedInsightsServer: ArtlistServerInsights? = null
    private var cachedInsightsIds: List<Long>? = null
    private var cachedInsightsMuteRev: Int = -1
    private var cachedInsights: ArtlistDetailInsights = ArtlistDetailInsights.EMPTY

    internal val currentList: Artlist?
        get() = worksFeedViewModel.uiState.value.visibleItems
            .filterIsInstance<ArtlistHeaderItem>()
            .firstOrNull()
            ?.list

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        pinHostGlide(glide)
        val b = FragmentArtlistDetailBinding.bind(view)
        chromeBinding = b
        val ctx = requireContext()

        setupInitialStateViews(b)
        setupAppBar(b)
        setupViewPager(b)
        setupRefresh(b)
        setupChromeButtons(b)
        setupCommentComposer(b)
        syncGlassQuality()

        b.topBarContainer.addOnLayoutChangeListener { v, _, top, _, bottom, _, _, _, _ ->
            val h = bottom - top
            if (h > 0 && h != appliedToolbarHeightPx) {
                v.post { syncToolbarMetrics() }
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            statusBarInset = bars.top
            navigationBarInset = bars.bottom
            imeBottomInset = ime.bottom

            b.topBarContainer.updatePadding(top = bars.top)
            b.bottomDockGlass.updateLayoutParams<FrameLayout.LayoutParams> {
                bottomMargin = bars.bottom + ctx.dp(16)
            }
            b.commentComposerHost.updatePadding(bottom = maxOf(bars.bottom, ime.bottom))
            syncToolbarMetrics()
            dispatchTabBottomPaddings()
            insets
        }
        ViewCompat.requestApplyInsets(view)

        IllustMuteStore.revisionLive.observe(viewLifecycleOwner) {
            cachedInsightsMuteRev = -1
            if (currentList != null) {
                rebindHeroAndTabs()
                updateDockAndChrome()
            }
        }
        SessionManager.loggedInAccount.observe(viewLifecycleOwner) {
            if (model.accountChanged()) {
                worksFeedViewModel.mutateItems { emptyList() }
                worksFeedViewModel.refresh()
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

        ShaftFeedHost.observeNetworkRestored(this) {
            val state = worksFeedViewModel.uiState.value
            when {
                state.showFullscreenError -> worksFeedViewModel.refresh()
                state.append is LoadState.Error -> worksFeedViewModel.retryAppend()
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    worksFeedViewModel.uiState.collect { state ->
                        renderFeedState(state)
                    }
                }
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
                            worksFeedViewModel.refresh()
                        }
                    }
                }
                launch {
                    combine(
                        model.ownerAvatarUrl,
                        model.ownerCommunity,
                        communityCenter.followStates,
                        model.commentCount,
                        followBusyState,
                    ) { _, _, _, _, _ -> Unit }.collect {
                        if (currentList != null) {
                            rebindHeroAndTabs()
                            updateDockAndChrome()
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
                            rebindTabsOnly()
                            updateRefreshSpinner()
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
        worksFeedViewModel.ensureLoaded()
        syncGlassQuality()
        syncSoftInputLease()
        syncAppBarCollapse(lastAppBarOffset)
    }

    override fun onPause() {
        softInputLease?.release()
        softInputLease = null
        super.onPause()
    }

    override fun onDestroyView() {
        groupAssignJob?.cancel()
        groupAssignJob = null
        groupAssignSheet?.dismiss()
        groupAssignSheet = null
        cancelDetailRevealMotion()
        chromeBinding?.commentComposerHost?.animate()?.cancel()
        softInputLease?.release()
        softInputLease = null
        tabMediator?.detach()
        tabMediator = null
        pageChangeCallback?.let { chromeBinding?.artlistViewPager?.unregisterOnPageChangeCallback(it) }
        pageChangeCallback = null
        tabSelectedListener?.let { stickyTabBar?.tabLayout?.removeOnTabSelectedListener(it) }
        tabSelectedListener = null
        chromeBinding?.artlistViewPager?.adapter = null
        heroView?.recycle()
        heroView = null
        stickyTabBar = null
        initialSkeletonView = null
        initialErrorView = null
        commentBar = null
        chromeBinding = null
        topChromeOverHero = null
        dockShown = false
        dockHiddenByScroll = false
        revealedDetailContent = false
        commentComposerShown = false
        commentComposerAnimatingOut = false
        appliedToolbarHeightPx = -1
        lastAppBarOffset = 0
        viewPagerScrollState = ViewPager2.SCROLL_STATE_IDLE
        super.onDestroyView()
    }

    private fun setupInitialStateViews(b: FragmentArtlistDetailBinding) {
        val ctx = requireContext()
        val skeleton = ArtlistDetailSkeletonView(
            ctx,
            model.activeTab.value,
            IllustListLayout.current(),
            settingsProvider.current()?.lineCount ?: 2,
        )
        val errorView = PlazaStateView(ctx).apply { isVisible = false }
        initialSkeletonView = skeleton
        initialErrorView = errorView
        b.initialStateHost.removeAllViews()
        b.initialStateHost.addView(
            skeleton,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        b.initialStateHost.addView(
            errorView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
    }

    private fun setupAppBar(b: FragmentArtlistDetailBinding) {
        val ctx = requireContext()
        val hero = ArtlistHeroView(ctx, glide)
        val tabBar = ArtlistStickyTabBarView(ctx)
        heroView = hero
        stickyTabBar = tabBar

        b.artlistAppBar.removeAllViews()
        b.artlistAppBar.addView(
            hero,
            AppBarLayout.LayoutParams(
                AppBarLayout.LayoutParams.MATCH_PARENT,
                AppBarLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                scrollFlags = AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or
                    AppBarLayout.LayoutParams.SCROLL_FLAG_EXIT_UNTIL_COLLAPSED
            },
        )
        b.artlistAppBar.addView(
            tabBar,
            AppBarLayout.LayoutParams(
                AppBarLayout.LayoutParams.MATCH_PARENT,
                AppBarLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                scrollFlags = 0
                topMargin = -ctx.dp(ARTLIST_SHEET_OVERLAP_DP)
            },
        )

        syncToolbarMetrics()

        b.artlistAppBar.addOnOffsetChangedListener { _, verticalOffset ->
            syncAppBarCollapse(verticalOffset)
        }
        b.artlistAppBar.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (top != oldTop || bottom != oldBottom) {
                syncAppBarCollapse(lastAppBarOffset)
            }
        }
    }

    private fun setupViewPager(b: FragmentArtlistDetailBinding) {
        val tabBar = stickyTabBar ?: return
        val pager = b.artlistViewPager
        pager.isUserInputEnabled = true
        pager.offscreenPageLimit = ViewPager2.OFFSCREEN_PAGE_LIMIT_DEFAULT
        pager.adapter = ArtlistPagerAdapter(this)

        val mediator = TabLayoutMediator(tabBar.tabLayout, pager) { tab, position ->
            tabBar.configureTab(tab, position)
        }
        mediator.attach()
        tabMediator = mediator

        // Restore the target tab before registering page callbacks so initial attachment never
        // overwrites deep-linked COMMENTS / rotated state back to WORKS.
        val initialTab = model.activeTab.value
        pager.setCurrentItem(initialTab.ordinal, false)
        dockHiddenByScroll = initialTab == ArtlistDetailTab.COMMENTS

        val cb = object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                val tab = ArtlistDetailTab.entries.getOrElse(position) { ArtlistDetailTab.WORKS }
                onTabSelected(tab)
            }

            override fun onPageScrollStateChanged(state: Int) {
                viewPagerScrollState = state
                updateRefreshEnabled()
            }
        }
        pageChangeCallback = cb
        pager.registerOnPageChangeCallback(cb)

        val reselectListener = object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = Unit
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) {
                b.artlistAppBar.setExpanded(true, true)
                activeTabFragment()?.scrollTabToTop()
            }
        }
        tabSelectedListener = reselectListener
        tabBar.tabLayout.addOnTabSelectedListener(reselectListener)
    }

    private fun setupRefresh(b: FragmentArtlistDetailBinding) {
        b.artlistRefreshLayout.applyV3RefreshTheme()
        b.artlistRefreshLayout.setOnChildScrollUpCallback { _, _ ->
            lastAppBarOffset < 0 ||
                viewPagerScrollState != ViewPager2.SCROLL_STATE_IDLE ||
                activeTabCanScrollUp()
        }
        b.artlistRefreshLayout.setOnRefreshListener {
            if (model.activeTab.value == ArtlistDetailTab.COMMENTS || model.commentsStore.state.value.loadedOnce) {
                model.commentsStore.refresh()
            }
            model.resetRelatedIfFailed()
            worksFeedViewModel.refresh()
        }
    }

    private fun effectiveToolbarHeightPx(): Int {
        val measured = chromeBinding?.topBarContainer?.height ?: 0
        return if (measured > 0) measured else statusBarInset + requireContext().dp(TOOLBAR_ROW_HEIGHT_DP)
    }

    private fun syncToolbarMetrics() {
        val b = chromeBinding ?: return
        val ctx = requireContext()
        val toolbarH = effectiveToolbarHeightPx()
        heroView?.applyTopToolbarHeight(toolbarH)
        initialSkeletonView?.applyTopToolbarHeight(toolbarH)
        if (b.topBarScrim.layoutParams.height != toolbarH) {
            b.topBarScrim.updateLayoutParams { height = toolbarH }
        }
        if (toolbarH != appliedToolbarHeightPx) {
            appliedToolbarHeightPx = toolbarH
            b.artlistRefreshLayout.setProgressViewOffset(
                false,
                toolbarH + ctx.dp(8),
                toolbarH + ctx.dp(72),
            )
            syncAppBarCollapse(lastAppBarOffset)
        }
    }

    private fun renderFeedState(state: FeedUiState) {
        val b = chromeBinding ?: return
        val list = state.visibleItems.filterIsInstance<ArtlistHeaderItem>().firstOrNull()?.list

        if (list == null) {
            cancelDetailRevealMotion()
            revealedDetailContent = false
            b.artlistCoordinator.visibility = View.INVISIBLE
            b.initialStateHost.isVisible = true
            b.initialStateHost.alpha = 1f
            b.initialStateHost.isClickable = true
            val isError = state.showFullscreenError
            initialSkeletonView?.isVisible = !isError
            if (isError) {
                val err = (state.refresh as LoadState.Error).throwable
                val msg = runCatching { ShaftFeedHost.humanReadableError(requireContext(), err) }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.artlist_network_error)
                initialErrorView?.show(
                    ceui.pixiv.feeds.R.drawable.ic_feed_error,
                    msg,
                    getString(R.string.plaza_retry),
                ) { worksFeedViewModel.refresh() }
            } else {
                initialErrorView?.hide()
            }
            updateDockAndChrome()
            updateRefreshSpinner()
            updateRefreshEnabled()
            return
        }

        initialErrorView?.hide()
        revealDetailContentIfNeeded(b)

        val allWorks = state.visibleItems.filterIsInstance<IllustFeedItem>()
        model.ensureEnrichmentLoaded(list, communityCenter, allWorks)
        rebindHeroAndTabs(state)
        syncServerFilterIfNeeded(state = state)
        updateDockAndChrome()
        updateRefreshSpinner()
        updateRefreshEnabled()

        if (model.activeTab.value == ArtlistDetailTab.OVERVIEW) {
            model.ensureRelatedLoaded(list.id)
        }

        val refreshError = state.refresh as? LoadState.Error
        if (refreshError != null && state.items.isNotEmpty() &&
            worksFeedViewModel.shouldNotifyRefreshError(refreshError)
        ) {
            val ctx = requireContext()
            val msg = runCatching { ShaftFeedHost.humanReadableError(ctx, refreshError.throwable) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: getString(R.string.artlist_network_error)
            ShaftFeedHost.showMessage(ctx, msg)
        }
    }

    private fun revealDetailContentIfNeeded(b: FragmentArtlistDetailBinding) {
        if (revealedDetailContent) {
            if (b.artlistCoordinator.visibility != View.VISIBLE) {
                b.artlistCoordinator.visibility = View.VISIBLE
            }
            return
        }
        revealedDetailContent = true
        val hadInitialOverlay = b.initialStateHost.isVisible && b.artlistCoordinator.visibility != View.VISIBLE
        if (!hadInitialOverlay || !motionEnabled()) {
            cancelDetailRevealMotion()
            b.initialStateHost.isVisible = false
            b.initialStateHost.alpha = 1f
            b.initialStateHost.isClickable = true
            b.artlistCoordinator.visibility = View.VISIBLE
            b.artlistCoordinator.alpha = 1f
            b.artlistCoordinator.translationY = 0f
            return
        }

        cancelDetailRevealMotion()
        val travelPx = requireContext().dpF(DETAIL_REVEAL_TRAVEL_DP)
        b.artlistCoordinator.alpha = 0f
        b.artlistCoordinator.translationY = travelPx
        b.artlistCoordinator.visibility = View.VISIBLE

        b.initialStateHost.isClickable = false
        b.initialStateHost.animate()
            .alpha(0f)
            .setDuration(DETAIL_SKELETON_FADE_MS)
            .withEndAction {
                val binding = chromeBinding ?: return@withEndAction
                if (currentList != null) {
                    binding.initialStateHost.isVisible = false
                    binding.initialStateHost.alpha = 1f
                    binding.initialStateHost.isClickable = true
                }
            }
            .start()

        val holder = FloatValueHolder(0f)
        detailRevealSpring = SpringAnimation(holder).apply {
            spring = SpringForce(WitMotionCurves.SPRING_SCALE).apply {
                stiffness = WitMotionCurves.REVEAL_STIFFNESS
                dampingRatio = WitMotionCurves.REVEAL_DAMPING
            }
            minimumVisibleChange = WitMotionCurves.SPRING_MIN_VISIBLE_CHANGE
            addUpdateListener { _, value, _ ->
                val binding = chromeBinding ?: return@addUpdateListener
                val p = (value / WitMotionCurves.SPRING_SCALE).coerceIn(0f, 1f)
                binding.artlistCoordinator.alpha = WitMotionCurves.smoothstep(
                    WitMotionCurves.segmentProgress(p, 0f, 0.72f),
                )
                binding.artlistCoordinator.translationY = travelPx * (1f - p)
            }
            addEndListener { _, _, _, _ ->
                chromeBinding?.artlistCoordinator?.let {
                    it.alpha = 1f
                    it.translationY = 0f
                }
                detailRevealSpring = null
            }
            start()
        }
    }

    private fun cancelDetailRevealMotion() {
        detailRevealSpring?.cancel()
        detailRevealSpring = null
        chromeBinding?.let { b ->
            b.initialStateHost.animate().cancel()
            b.initialStateHost.alpha = 1f
            b.initialStateHost.isClickable = true
            b.artlistCoordinator.alpha = 1f
            b.artlistCoordinator.translationY = 0f
        }
    }

    internal fun onWorksListCommitted(state: FeedUiState) {
        syncServerFilterIfNeeded(state = state)
        rebindHeroAndTabs(state)
        updateDockAndChrome()
    }

    internal fun onWorksScrolled(recyclerView: RecyclerView, dy: Int) {
        if (model.activeTab.value != ArtlistDetailTab.WORKS) return
        when {
            !recyclerView.canScrollVertically(-1) -> dockHiddenByScroll = false
            dy > DOCK_SCROLL_SLOP_PX -> dockHiddenByScroll = true
            dy < -DOCK_SCROLL_SLOP_PX -> dockHiddenByScroll = false
        }
        setDockVisible(!dockHiddenByScroll)
        updateRefreshEnabled()
    }

    internal fun shouldUseServerFilter(list: Artlist, unfilteredReachedEnd: Boolean): Boolean =
        model.hasActiveFilter() && list.insights != null && !unfilteredReachedEnd

    internal fun syncServerFilterIfNeeded(
        state: FeedUiState = worksFeedViewModel.uiState.value,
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
        worksTabFragment()?.refreshDisplay()
        updateDockAndChrome()
    }

    internal fun onClearFiltersFromWorks() {
        model.clearFilters()
        onFilterChanged()
    }

    private fun selectTab(tab: ArtlistDetailTab, smoothScroll: Boolean = true) {
        val pager = chromeBinding?.artlistViewPager
        if (pager != null && pager.currentItem != tab.ordinal) {
            pager.setCurrentItem(tab.ordinal, smoothScroll)
        }
        onTabSelected(tab)
    }

    private fun onTabSelected(tab: ArtlistDetailTab) {
        val changed = model.activeTab.value != tab
        if (changed) {
            model.setActiveTab(tab)
        }
        dockHiddenByScroll = tab == ArtlistDetailTab.COMMENTS
        when (tab) {
            ArtlistDetailTab.WORKS -> worksTabFragment()?.scheduleMaybeLoadRelated()
            ArtlistDetailTab.OVERVIEW -> currentList?.let { model.ensureRelatedLoaded(it.id) }
            ArtlistDetailTab.COMMENTS -> model.commentsStore.ensureLoaded()
        }
        rebindTabsOnly()
        syncSoftInputLease()
        updateDockAndChrome()
        dispatchTabBottomPaddings()
        updateRefreshSpinner()
        updateRefreshEnabled()
    }

    private fun rebindHeroAndTabs(state: FeedUiState = worksFeedViewModel.uiState.value) {
        val list = state.visibleItems.filterIsInstance<ArtlistHeaderItem>().firstOrNull()?.list ?: return
        val allWorks = state.visibleItems.filterIsInstance<IllustFeedItem>()
        val insights = computeCachedInsights(list, allWorks)
        val viewerUid = SessionManager.loggedInUid
        val isOwner = list.uid == viewerUid
        val canFollowOwner = !BuildConfig.IS_LITE && viewerUid > 0L && list.uid > 0L && !isOwner
        val followingOwner = if (canFollowOwner) {
            communityCenter.isFollowingCached(list.uid) ?: false
        } else {
            null
        }
        heroView?.bind(
            state = ArtlistHeroState(
                list = list,
                insights = insights,
                isOwner = isOwner,
                ownerAvatarUrl = model.ownerAvatarUrl.value,
                ownerCommunity = model.ownerCommunity.value,
                followingOwner = followingOwner,
                followBusy = mutableFollowBusy.value,
            ),
            callbacks = heroCallbacks,
        )
        rebindTabsOnly(state)
    }

    private fun rebindTabsOnly(state: FeedUiState = worksFeedViewModel.uiState.value) {
        val list = state.visibleItems.filterIsInstance<ArtlistHeaderItem>().firstOrNull()?.list ?: return
        val hasWorks = state.visibleItems.any { it is IllustFeedItem }
        val cState = model.commentsStore.state.value
        val liveCommentCount = if (cState.loadedOnce) {
            cState.totalCount
        } else {
            maxOf(model.commentCount.value, list.commentCount)
        }
        stickyTabBar?.bind(
            state = ArtlistStickyTabState(
                workCount = list.workCount,
                commentCount = liveCommentCount,
                activeTab = model.activeTab.value,
                hasWorks = hasWorks,
            ),
            onSlideshowClick = ::launchSlideshow,
        )
    }

    private fun setupChromeButtons(b: FragmentArtlistDetailBinding) {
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
        host.addView(
            bar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL,
            ),
        )
        host.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val capped = minOf(r - l, ctx.dp(720))
            if (capped > 0 && bar.layoutParams.width != capped) {
                bar.updateLayoutParams<FrameLayout.LayoutParams> { width = capped }
            }
            dispatchTabBottomPaddings()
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
        setCommentComposerVisible(b, showComposer)
        dispatchTabBottomPaddings()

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

    private fun setCommentComposerVisible(b: FragmentArtlistDetailBinding, show: Boolean) {
        val host = b.commentComposerHost
        if (show == commentComposerShown && (host.isVisible == show || (!show && commentComposerAnimatingOut))) return
        commentComposerShown = show
        commentComposerAnimatingOut = false
        host.animate().cancel()
        if (!motionEnabled()) {
            host.alpha = 1f
            host.translationY = 0f
            host.isVisible = show
            return
        }
        val offset = requireContext().dpF(16f)
        if (show) {
            if (!host.isVisible) {
                host.alpha = 0f
                host.translationY = offset
                host.isVisible = true
            }
            host.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(190L)
                .start()
        } else {
            if (!host.isVisible) return
            commentComposerAnimatingOut = true
            host.animate()
                .alpha(0f)
                .translationY(offset)
                .setDuration(140L)
                .withEndAction {
                    commentComposerAnimatingOut = false
                    if (!commentComposerShown && chromeBinding === b) {
                        host.isVisible = false
                        host.alpha = 1f
                        host.translationY = 0f
                        dispatchTabBottomPaddings()
                    }
                }
                .start()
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

    internal fun currentTabBottomPaddingPx(tab: ArtlistDetailTab): Int {
        val ctx = context ?: return 0
        val b = chromeBinding
        return if (tab == ArtlistDetailTab.COMMENTS && commentComposerShown && b?.commentComposerHost?.isVisible == true) {
            val composerHeight = b.commentComposerHost.height.takeIf { it > 0 }
                ?: (maxOf(navigationBarInset, imeBottomInset) + ctx.dp(72))
            composerHeight + ctx.dp(8)
        } else {
            navigationBarInset + ctx.dp(96)
        }
    }

    private fun dispatchTabBottomPaddings() {
        for (fragment in childFragmentManager.fragments) {
            when (fragment) {
                is ArtlistWorksTabFragment -> fragment.applyBottomPadding(currentTabBottomPaddingPx(ArtlistDetailTab.WORKS))
                is ArtlistOverviewTabFragment -> fragment.applyBottomPadding(currentTabBottomPaddingPx(ArtlistDetailTab.OVERVIEW))
                is ArtlistCommentsTabFragment -> fragment.applyBottomPadding(currentTabBottomPaddingPx(ArtlistDetailTab.COMMENTS))
            }
        }
    }

    private fun syncGlassQuality() {
        val b = chromeBinding ?: return
        val settings = if (::settingsProvider.isInitialized) settingsProvider.current() else null
        val quality = WitLiquidGlassQuality.fromOrdinal(settings?.liquidGlassQuality ?: 0)
        b.artlistGlassRoot.quality = quality
    }

    private fun updateRefreshSpinner() {
        val b = chromeBinding ?: return
        val hasContent = currentList != null
        val worksLoading = worksFeedViewModel.uiState.value.refresh is LoadState.Loading
        val cState = model.commentsStore.state.value
        val commentsRefreshing = model.activeTab.value == ArtlistDetailTab.COMMENTS && cState.loading && cState.loadedOnce
        b.artlistRefreshLayout.isRefreshing = hasContent && (worksLoading || commentsRefreshing)
    }

    private fun updateRefreshEnabled() {
        val b = chromeBinding ?: return
        val enabled = currentList != null &&
            lastAppBarOffset >= 0 &&
            viewPagerScrollState == ViewPager2.SCROLL_STATE_IDLE &&
            !activeTabCanScrollUp()
        if (b.artlistRefreshLayout.isEnabled != enabled) {
            b.artlistRefreshLayout.isEnabled = enabled
        }
    }

    private fun activeTabCanScrollUp(): Boolean =
        activeTabFragment()?.canScrollVerticallyUp() == true

    private fun worksTabFragment(): ArtlistWorksTabFragment? =
        childFragmentManager.fragments.filterIsInstance<ArtlistWorksTabFragment>().firstOrNull { it.view != null }

    private fun activeTabFragment(): ArtlistScrollableTab? = when (model.activeTab.value) {
        ArtlistDetailTab.WORKS -> childFragmentManager.fragments.filterIsInstance<ArtlistWorksTabFragment>().firstOrNull()
        ArtlistDetailTab.OVERVIEW -> childFragmentManager.fragments.filterIsInstance<ArtlistOverviewTabFragment>().firstOrNull()
        ArtlistDetailTab.COMMENTS -> childFragmentManager.fragments.filterIsInstance<ArtlistCommentsTabFragment>().firstOrNull()
    }

    private fun updateDockAndChrome() {
        val b = chromeBinding ?: return
        val list = currentList
        if (list == null) {
            b.bottomDockGlass.isVisible = false
            dockShown = false
            renderCommentComposer()
            syncAppBarCollapse(lastAppBarOffset)
            return
        }

        b.topBarTitle.text = list.name
        b.topBarSubtitle.text = getString(R.string.artlist_counts, list.workCount, list.saveCount)

        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val state = worksFeedViewModel.uiState.value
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

            // Secondary: Quick add from bookmarks (owner) or Collect/Saved (visitor)
            b.dockSecondaryBtn.isVisible = true
            if (isOwner) {
                b.dockSecondaryBtn.text = getString(R.string.artlist_quick_add_short)
                b.dockSecondaryBtn.setTextColor(palette.textAccent)
                b.dockSecondaryBtn.background = ctx.ripple(
                    palette.pillSecondary(ctx.dpF(999f), ctx.hairlinePx()),
                    shape(ctx.dpF(999f), Color.WHITE),
                )
                val plusIcon = ContextCompat.getDrawable(ctx, R.drawable.ic_add_black_24dp)?.mutate()?.apply {
                    setTint(palette.textAccent)
                    setBounds(0, 0, ctx.dp(17), ctx.dp(17))
                }
                b.dockSecondaryBtn.setCompoundDrawablesRelative(plusIcon, null, null, null)
                b.dockSecondaryBtn.compoundDrawablePadding = ctx.dp(4)
                b.dockSecondaryBtn.setOnClickListener { openBookmarkPicker() }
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
                    playToggleHaptic(it, !saved)
                    toggleSaveArtlist(list)
                }
            }
        } else {
            // No visible works: elevate Quick Add from Bookmarks (owner) or Collect (visitor) to primary CTA.
            if (isOwner) {
                b.dockPrimaryBtn.text = getString(R.string.artlist_quick_add_bookmarks)
                b.dockPrimaryBtn.setTextColor(palette.onPrimary)
                b.dockPrimaryBtn.background = ctx.ripple(
                    palette.pillPrimary(ctx.dpF(999f)),
                    shape(ctx.dpF(999f), Color.WHITE),
                )
                val plus = ContextCompat.getDrawable(ctx, R.drawable.ic_add_black_24dp)?.mutate()?.apply {
                    setTint(palette.onPrimary)
                    setBounds(0, 0, ctx.dp(18), ctx.dp(18))
                }
                b.dockPrimaryBtn.setCompoundDrawablesRelative(plus, null, null, null)
                b.dockPrimaryBtn.compoundDrawablePadding = ctx.dp(5)
                b.dockPrimaryBtn.setOnClickListener { openBookmarkPicker() }

                b.dockSecondaryBtn.isVisible = true
                b.dockSecondaryBtn.text = getString(R.string.artlist_edit)
                b.dockSecondaryBtn.setTextColor(palette.textAccent)
                b.dockSecondaryBtn.background = ctx.ripple(
                    palette.pillSecondary(ctx.dpF(999f), ctx.hairlinePx()),
                    shape(ctx.dpF(999f), Color.WHITE),
                )
                b.dockSecondaryBtn.setCompoundDrawablesRelative(null, null, null, null)
                b.dockSecondaryBtn.setOnClickListener { ArtlistNavigation.edit(ctx, list.id) }
            } else {
                b.dockSecondaryBtn.isVisible = false
                b.dockPrimaryBtn.setCompoundDrawablesRelative(null, null, null, null)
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
                    playToggleHaptic(it, !saved)
                    toggleSaveArtlist(list)
                }
            }
        }

        val showDock = !dockHiddenByScroll && model.activeTab.value != ArtlistDetailTab.COMMENTS
        setDockVisible(showDock)
        renderCommentComposer()
        syncAppBarCollapse(lastAppBarOffset)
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

    private fun syncAppBarCollapse(verticalOffset: Int) {
        lastAppBarOffset = verticalOffset
        val b = chromeBinding ?: return
        val hasHeader = currentList != null
        val totalRange = b.artlistAppBar.totalScrollRange

        val progress = if (!hasHeader) {
            0f
        } else if (totalRange > 0) {
            (-verticalOffset.toFloat() / totalRange.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        val scrimProgress = ((progress - 0.45f) / 0.55f).coerceIn(0f, 1f)
        val overHero = hasHeader && scrimProgress < 0.55f

        heroView?.setCollapseVisualProgress(progress)
        stickyTabBar?.setCornerCollapseProgress(progress)
        b.topBarScrim.alpha = scrimProgress
        b.topTitleGroup.alpha = scrimProgress
        applyTopChromeStyle(overHero)
        updateRefreshEnabled()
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

    internal fun computeCachedInsights(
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

    private fun toggleSaveArtlist(list: Artlist) {
        model.mutate { uid ->
            ArtlistRepository.save(uid, list.id, !list.saved)
            communityCenter.invalidateUserCommunity(list.uid)
            null
        }
    }

    private fun toggleFollowOwner(ownerUid: Long, currentlyFollowing: Boolean) {
        if (mutableFollowBusy.value || ownerUid <= 0L) return
        mutableFollowBusy.value = true
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                communityCenter.setCommunityFollow(ownerUid, !currentlyFollowing)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (isAdded) Common.showToast(getString(R.string.community_follow_failed))
            } finally {
                mutableFollowBusy.value = false
            }
        }
    }

    internal fun currentIllustItems(): List<IllustFeedItem> =
        worksTabFragment()?.currentIllustItems()
            ?: worksFeedViewModel.uiState.value.visibleItems.filterIsInstance<IllustFeedItem>()

    private fun openFirstDisplayedWork() {
        val worksTab = worksTabFragment()
        if (worksTab != null && worksTab.openFirstWork()) return
        val first = worksFeedViewModel.uiState.value.visibleItems.filterIsInstance<IllustFeedItem>().firstOrNull()
            ?: return
        openWorkFallback(first.illust)
    }

    private fun openWork(illust: Illust) {
        val worksTab = worksTabFragment()
        if (worksTab != null) {
            worksTab.openWork(illust)
            return
        }
        openWorkFallback(illust)
    }

    private fun openWorkFallback(illust: Illust) {
        val items = worksFeedViewModel.uiState.value.visibleItems.filterIsInstance<IllustFeedItem>()
        val position = items.indexOfFirst { it.illust.id == illust.id }
        val sessionUuid = UUID.randomUUID().toString()
        val pageData = if (position >= 0) {
            val cursor = if (model.hasActiveFilter()) null else worksFeedViewModel.currentCursor
            PageData(sessionUuid, cursor, items.map { it.illust })
        } else {
            PageData(sessionUuid, null, listOf(illust))
        }
        Container.get().addPageToMap(pageData)
        startActivity(
            Intent(requireContext(), VActivity::class.java).apply {
                putExtra(Params.POSITION, position.coerceAtLeast(0))
                putExtra(Params.PAGE_UUID, sessionUuid)
            },
        )
    }

    private fun launchSlideshow() {
        val works = currentIllustItems().map { it.illust }
            .ifEmpty { worksFeedViewModel.uiState.value.visibleItems.filterIsInstance<IllustFeedItem>().map { it.illust } }
        if (works.isEmpty()) return
        SlideshowLauncher.launchFromIllusts(requireContext(), ArrayList(works), 0, false)
    }

    private fun openUserProfile(uid: Long) {
        if (uid <= 0L) return
        UActivity.open(requireContext(), uid)
    }

    private fun openTagSearch(tagName: String) {
        if (tagName.isBlank()) return
        startActivity(
            Intent(requireContext(), SearchActivity::class.java).apply {
                putExtra(Params.KEY_WORD, tagName)
                putExtra(Params.INDEX, 0)
            },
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
        val hasWorks = worksFeedViewModel.uiState.value.visibleItems.any { it is IllustFeedItem }
        WitLiquidGlassMenu.show(anchor) {
            borderless = true
            transparentBackground = true
            anchorIconRes = ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert
            item(getString(R.string.artlist_share), R.drawable.ic_share_black_24dp) { share() }
            item(getString(R.string.artlist_detail_copy_link), R.drawable.chat_ic_content_copy) { copyShareLink(list.id) }
            if (hasWorks) {
                item(getString(R.string.slideshow_play), R.drawable.ic_baseline_play_arrow_24) { launchSlideshow() }
            }
            item(getString(R.string.illust_list_layout), R.drawable.ic_baseline_grid_view_24) {
                IllustListLayoutPicker.show(requireContext()) { layout ->
                    val worksTab = worksTabFragment()
                    if (view == null || worksTab == null) {
                        IllustListLayout.save(layout)
                    } else {
                        val anchorId = currentIllustItems().firstOrNull()?.illust?.id ?: 0L
                        worksTab.changeLayout(layout, anchorId)
                    }
                }
            }
            val isOwner = list.uid == SessionManager.loggedInUid
            if (isOwner) {
                item(getString(R.string.artlist_quick_add_bookmarks), R.drawable.ic_baseline_bookmark_24) {
                    openBookmarkPicker()
                }
            }
            if (isOwner || list.saved) {
                item(getString(R.string.artlist_group_assign_title), R.drawable.ic_local_folder) {
                    openGroupAssign()
                }
            }
            item(getString(R.string.artlist_more_add), R.drawable.ic_add_black_24dp) {
                startActivity(
                    Intent(requireContext(), TemplateActivity::class.java)
                        .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.SEARCH.key),
                )
            }
            if (isOwner) {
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

    private val heroCallbacks = object : ArtlistHeroCallbacks {
        override fun onCoverClick() {
            val cover = currentList?.cover
            if (cover != null && worksFeedViewModel.uiState.value.visibleItems.any { it is IllustFeedItem && it.illust.id == cover.id }) {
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

        override fun onGroupClick() {
            openGroupAssign()
        }
    }

    internal val worksHeaderCallbacks = object : ArtlistWorksHeaderCallbacks {
        override fun onToggleDescription() {
            model.toggleDescriptionExpanded()
            worksTabFragment()?.rebindWorksHeaderOnly()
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
            selectTab(ArtlistDetailTab.OVERVIEW)
        }

        override fun onQuickAddBookmarks() {
            openBookmarkPicker()
        }
    }

    internal val overviewCallbacks = object : ArtlistOverviewCallbacks {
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
            selectTab(ArtlistDetailTab.WORKS)
            onFilterChanged()
        }

        override fun onSearchTag(tagName: String) = openTagSearch(tagName)

        override fun onOpenArtistProfile(uid: Long) = openUserProfile(uid)

        override fun onFilterByArtist(artist: ArtlistArtistStat) {
            model.selectArtistAndShowWorks(artist.uid)
            dockHiddenByScroll = false
            selectTab(ArtlistDetailTab.WORKS)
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

    internal val commentCallbacks = object : CommentThreadCallbacks {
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

    internal fun openBookmarkPicker() {
        val list = currentList ?: return
        if (list.uid != SessionManager.loggedInUid || childFragmentManager.isStateSaved) return
        if (childFragmentManager.findFragmentByTag(ArtlistBookmarkPickerDialogFragment.TAG) != null) return
        val loadedIds = worksFeedViewModel.uiState.value.visibleItems
            .filterIsInstance<IllustFeedItem>()
            .map { it.illust.id }
        ArtlistBookmarkPickerDialogFragment.newInstance(
            listId = list.id,
            listName = list.name,
            listIsNsfw = list.isNsfw || list.groupNsfw,
            knownWorkIds = loadedIds,
        ).show(childFragmentManager, ArtlistBookmarkPickerDialogFragment.TAG)
    }

    internal fun openGroupAssign() {
        val list = currentList ?: return
        val uid = SessionManager.loggedInUid
        if (uid <= 0L || (list.uid != uid && !list.saved)) return
        val appCtx = requireContext().applicationContext
        groupAssignJob?.cancel()
        groupAssignJob = viewLifecycleOwner.lifecycleScope.launch {
            val groups = try {
                ArtlistRepository.groups(uid, if (list.uid == uid) "mine" else "saved").groups
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                model.groups.value.groups
            }
            if (!isAdded || view == null || currentList?.id != list.id) return@launch
            groupAssignSheet?.dismiss()
            groupAssignSheet = showArtlistGroupAssignSheet(
                context = requireContext(),
                targetList = list,
                currentGroupId = list.groupId,
                groups = groups,
                onSelectGroup = { picked ->
                    val targetId = list.id
                    val pickedId = picked?.id
                    model.mutate { actorUid ->
                        val updated = ArtlistRepository.assignGroup(actorUid, targetId, pickedId)
                        if (updated.groupName != null) {
                            appCtx.getString(R.string.artlist_group_assign_done, updated.groupName)
                        } else {
                            appCtx.getString(R.string.artlist_group_unassign_done)
                        }
                    }
                },
                onCreateGroup = { name, isNsfw, onCreated, onErr ->
                    model.createGroup(name, isNsfw, onDone = onCreated, onError = onErr)
                },
            )
        }
    }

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

    private class ArtlistPagerAdapter(
        host: Fragment,
    ) : FragmentStateAdapter(host) {
        override fun getItemCount(): Int = ArtlistDetailTab.entries.size

        override fun getItemId(position: Int): Long =
            ArtlistDetailTab.entries[position].ordinal.toLong()

        override fun containsItem(itemId: Long): Boolean =
            itemId in 0L until ArtlistDetailTab.entries.size

        override fun createFragment(position: Int): Fragment = when (ArtlistDetailTab.entries[position]) {
            ArtlistDetailTab.WORKS -> ArtlistWorksTabFragment()
            ArtlistDetailTab.OVERVIEW -> ArtlistOverviewTabFragment()
            ArtlistDetailTab.COMMENTS -> ArtlistCommentsTabFragment()
        }
    }

    companion object {
        private const val TOOLBAR_ROW_HEIGHT_DP = 52
        private const val DOCK_SCROLL_SLOP_PX = 8
        private const val DETAIL_REVEAL_TRAVEL_DP = 12f
        private const val DETAIL_SKELETON_FADE_MS = 160L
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
