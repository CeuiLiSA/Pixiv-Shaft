package ceui.pixiv.ui.artlist

import android.animation.ValueAnimator
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.TextUtils
import android.text.method.ScrollingMovementMethod
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.lisa.activities.UActivity
import ceui.lisa.databinding.FragmentArtlistsBinding
import ceui.lisa.utils.Common
import ceui.lisa.utils.Params
import ceui.pixiv.community.CommunityCenter
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.feeds.updateItems
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.IllustMuteStore
import ceui.pixiv.ui.common.styleFeedStateViews
import ceui.pixiv.ui.notification.CommunityBellActionView
import ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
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
import ceui.pixiv.witstudio.theme.v3Font
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import ceui.pixiv.witstudio.widget.WitLiquidGlassView
import com.bumptech.glide.Glide
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

@AndroidEntryPoint
class ArtlistsFragment : FeedFragment(R.layout.fragment_artlists) {
    @Inject lateinit var communityCenter: CommunityCenter

    @Inject lateinit var settingsProvider: SettingsProvider

    @Inject lateinit var folderRepository: ceui.pixiv.db.folder.UserFolderRepository

    private val model: ArtlistModel by viewModels()
    override val feedViewModel by feedViewModels<String>(autoLoad = false) { model.lists }

    private var chromeBinding: FragmentArtlistsBinding? = null
    private var scopeTabBar: ArtlistScopeTabBar? = null
    private var subFilterRow: LinearLayout? = null
    private var subFilterStartHost: FrameLayout? = null
    private var subFilterEndHost: LinearLayout? = null
    private var subFilterLayoutKey: String? = null
    private var activeRatingSegment: ArtlistRatingSegmentedControl? = null
    private var activeSortTrigger: ArtlistDropdownTrigger? = null
    private var activeRatingTrigger: ArtlistDropdownTrigger? = null
    private var activeSearchCountView: TextView? = null
    private var personalGroupsStrip: LinearLayout? = null
    private var activeDropdownMenu: WitLiquidGlassMenu? = null
    private var groupManagerSheet: ArtlistGroupManagerSheet? = null
    private var groupAssignSheet: ArtlistGroupAssignSheet? = null
    private var searchDebounceJob: Job? = null
    private var searchBackCallback: OnBackPressedCallback? = null
    private var searchTransition: ArtlistSearchTransitionController? = null
    private var suppressSearchTextEvent = false
    private var searchResultsVisible = false
    private var preSearchBrowseSnapshot: BrowseFeedSnapshot? = null
    private var searchExecutedSinceEnter = false
    private var pendingShowKeyboard: Runnable? = null
    private val scopes = listOf("all", "recommended", "mine", "saved")
    private val accentCache = LruCache<String, Int>(96)

    private var navigationBarInset = 0
    private var topChromeHeightPx = 0
    private var appliedFeedTopInsetChromePx = 0
    private var dockHiddenByScroll = false
    private var dockShown = false
    private var pendingLayoutSync: Runnable? = null
    private var subFilterCollapsePx = 0f
    private var subFilterCollapseAnimator: ValueAnimator? = null
    private val subFilterClipRect = Rect()
    private var lastScrollDy = 0

    private data class BrowseFeedSnapshot(
        val scope: String,
        val ratingFilter: String,
        val sortOrder: String,
        val selectedGroupId: Long?,
        val repositoryRevision: Long,
        val hadItems: Boolean,
    )

    override val emptyStateText: CharSequence
        get() {
            val q = model.searchQuery.value.trim()
            return when {
                model.searchActive.value && q.isNotEmpty() -> getString(R.string.artlist_search_empty, q)
                model.hasActiveListFilter() -> getString(R.string.artlist_group_empty_filtered)
                model.scope == "saved" -> getString(R.string.artlist_saved_empty)
                else -> getString(R.string.artlist_empty)
            }
        }

    override val emptyStateAction: Pair<CharSequence, () -> Unit>
        get() = when {
            model.searchActive.value && model.searchQuery.value.isNotBlank() ->
                getString(R.string.artlist_search_clear) to { clearSearchInput() }
            model.hasActiveListFilter() ->
                getString(R.string.artlist_group_reset_filter) to { resetFiltersAndRefresh() }
            model.scope == "saved" ->
                getString(R.string.artlist_explore) to { selectScope("all") }
            else ->
                getString(R.string.artlist_create) to { create() }
        }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out androidx.viewbinding.ViewBinding>> =
        listOf(
            feedRenderer<ArtlistCardItem, ArtlistViewBinding>(
                inflate = { inflater, _, _ ->
                    ArtlistViewBinding(
                        ArtlistCardView(
                            context = inflater.context,
                            glide = Glide.with(this),
                            accentCache = accentCache,
                        ),
                    )
                },
                recycle = { it.binding.root.recycle() },
                changePayload = { _, _ -> Unit },
            ) { cell ->
                val item = cell.item.list
                val picking = model.picking
                val viewerUid = SessionManager.loggedInUid
                val isOwner = viewerUid > 0L && item.uid == viewerUid
                val canOrganize = !picking && viewerUid > 0L && (isOwner || item.saved)
                val saveBusy = item.id in model.savingIds.value
                val quickAction: (() -> Unit)? = when {
                    picking -> null
                    isOwner -> {
                        {
                            if (!model.busy.value) ArtlistNavigation.edit(requireContext(), item.id)
                        }
                    }
                    viewerUid > 0L -> {
                        {
                            if (!model.busy.value) model.toggleSaveInList(item, communityCenter)
                        }
                    }
                    else -> null
                }
                val ownerClick: (() -> Unit)? = if (!picking && item.uid > 0L) {
                    { openUserProfile(item.uid) }
                } else {
                    null
                }
                val longClick: (() -> Unit)? = if (!picking && viewerUid > 0L) {
                    {
                        if (canOrganize) {
                            WitLiquidGlassMenu.show(cell.binding.root) {
                                item(getString(R.string.artlist_group_assign_title), R.drawable.ic_local_folder) {
                                    openQuickAssignGroup(item)
                                }
                                item(getString(R.string.folders_add_to_folder), R.drawable.ic_v3_folder_add_24) {
                                    ceui.pixiv.ui.folder.showItemFolderPickerSheet(
                                        context = requireContext(),
                                        lifecycleScope = viewLifecycleOwner.lifecycleScope,
                                        repository = folderRepository,
                                        snapshot = ceui.pixiv.db.folder.FolderItemSnapshot.fromArtlist(item, viewerUid),
                                    )
                                }
                            }
                        } else {
                            ceui.pixiv.ui.folder.showItemFolderPickerSheet(
                                context = requireContext(),
                                lifecycleScope = viewLifecycleOwner.lifecycleScope,
                                repository = folderRepository,
                                snapshot = ceui.pixiv.db.folder.FolderItemSnapshot.fromArtlist(item, viewerUid),
                            )
                        }
                    }
                } else {
                    null
                }
                val activeQuery = if (model.searchActive.value) model.searchQuery.value.trim().takeIf { it.isNotEmpty() } else null
                cell.binding.root.bind(
                    item = item,
                    picker = picking,
                    isOwner = isOwner,
                    saveBusy = saveBusy,
                    showCuratorRow = !picking,
                    ownerAvatarUrl = if (picking) null else resolveCachedCuratorAvatar(item, viewerUid),
                    highlightQuery = activeQuery,
                    onQuickActionClick = quickAction,
                    onOwnerClick = ownerClick,
                    onLongClick = longClick,
                ) {
                    if (model.busy.value) return@bind
                    if (!picking) {
                        ArtlistNavigation.open(requireContext(), item.id)
                    } else if (!item.containsWork) {
                        if (model.batchPicking) confirmBatchAdd(item) else model.addTo(item)
                    }
                }
            },
        )

    override fun onCreateSkeletonView(layoutManager: RecyclerView.LayoutManager): FeedSkeletonView =
        ArtlistSkeleton(requireContext(), picker = model.picking)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = FragmentArtlistsBinding.bind(view)
        chromeBinding = b
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val picking = model.picking

        // Status bar icons match the light/dark V3 surface directly beneath the frosted top chrome.
        activity?.window?.let { window ->
            WindowInsetsControllerCompat(window, view).isAppearanceLightStatusBars = !palette.isDark
        }

        // Top navigation header:
        // Browse mode: clean borderless back + full-span recessed search capsule + borderless bell (no redundant title)
        // Picker mode: clean borderless back + "加入画单" title
        val surfaceBg = ctx.color(R.color.v3_bg)
        val fgColor = ctx.color(R.color.v3_text_1)
        val mutedColor = ctx.color(R.color.v3_text_2)
        b.navBackContainer.background = ZeroPaddingInsetDrawable(
            RippleDrawable(
                ColorStateList.valueOf(palette.alpha15),
                null,
                shape(ctx.dpF(999f), Color.WHITE),
            ),
            ctx.dp(4),
            ctx.dp(4),
            ctx.dp(4),
            ctx.dp(4),
        )
        b.navBackIcon.imageTintList = ColorStateList.valueOf(fgColor)
        b.navBackContainer.pressScale(0.92f)
        b.navBackContainer.setOnClickListener { v ->
            WitHaptics.tick(v)
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }
        b.topBarTitle.isVisible = picking
        if (picking) {
            b.topBarTitle.text = getString(R.string.artlist_add)
            b.topBarTitle.updateLayoutParams<LinearLayout.LayoutParams> {
                width = 0
                weight = 1f
                marginEnd = ctx.dp(12)
            }
        }

        // Inline recessed search capsule & expanded glass search bar (browse mode only)
        val showBell = !picking && !BuildConfig.IS_LITE
        b.topSearchContainer.isVisible = !picking
        if (!picking) {
            b.topSearchContainer.updateLayoutParams<LinearLayout.LayoutParams> {
                marginStart = ctx.dp(4)
                marginEnd = if (showBell) ctx.dp(4) else ctx.dp(12)
            }
            val searchFill = ColorUtils.compositeColors(palette.alpha08, surfaceBg)
            b.topSearchPill.background = ctx.ripple(
                shape(ctx.dpF(999f), searchFill, palette.cardHairline, ctx.hairlinePx()),
                shape(ctx.dpF(999f), Color.WHITE),
            )
            b.topSearchIcon.imageTintList = ColorStateList.valueOf(mutedColor)
            b.topSearchHint.typeface = ctx.v3Font(500)
            b.topSearchContainer.pressScale(0.97f)
            b.topSearchContainer.setOnClickListener { v ->
                WitHaptics.tick(v)
                enterSearchMode(focusKeyboard = true)
            }
            setupSearchBar(b, palette)
            searchTransition = ArtlistSearchTransitionController(b, palette)
        }

        val bellAction = if (showBell) {
            CommunityBellActionView(ctx).also { bell ->
                bell.applyBorderlessStyle(fgColor, palette.alpha15)
                b.topBellHost.isVisible = true
                b.topBellHost.removeAllViews()
                b.topBellHost.addView(bell, FrameLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
            }
        } else {
            b.topBellHost.isVisible = false
            null
        }

        // Editorial primary destination tab bar (browse) vs sleek V3 status banner (picker)
        b.artlistFilters.isVisible = !picking
        b.artlistPickerBannerHost.isVisible = picking
        if (!picking) {
            scopeTabBar = ArtlistScopeTabBar(
                context = ctx,
                labels = listOf(
                    R.string.artlist_explore,
                    R.string.artlist_recommended,
                    R.string.artlist_created,
                    R.string.artlist_saved,
                ).map(::getString),
                showDivider = true,
                onSelect = { selectScope(scopes[it]) },
                onReselect = {
                    resetSubFilterCollapse(animate = true)
                    feedBinding.feedListView.smoothScrollToPosition(0)
                },
            ).also {
                b.artlistFilters.removeAllViews()
                b.artlistFilters.addView(it, FrameLayout.LayoutParams(-1, -2))
                it.select(scopes.indexOf(model.scope), animate = false)
            }
        } else {
            b.artlistPickerBanner.background = shape(ctx.dpF(16f), palette.alpha08, palette.cardHairline, ctx.hairlinePx())
            b.artlistPickerHint.apply {
                typeface = ctx.v3Font(400)
                lineHeightRatio(1.48f)
                movementMethod = ScrollingMovementMethod.getInstance()
                isVerticalScrollBarEnabled = true
            }
            b.artlistBatchProgressBar.progressTintList =
                ColorStateList.valueOf(artlistThemeAccentColor(palette, surfaceBg))
            b.artlistBatchProgressBar.progressBackgroundTintList = ColorStateList.valueOf(palette.alpha15)
        }

        // Split contextual utility bar (Left = rating segmented control / groups / result count, Right = pinned menus)
        val startHost = FrameLayout(ctx)
        val endHost = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(44)
            setPaddingRelative(ctx.dp(16), ctx.dp(1), ctx.dp(16), ctx.dp(3))
            addView(startHost, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(
                endHost,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = ctx.dp(8)
                },
            )
        }
        subFilterRow = row
        subFilterStartHost = startHost
        subFilterEndHost = endHost
        subFilterLayoutKey = null
        b.artlistSubFilters.removeAllViews()
        b.artlistSubFilters.addView(
            row,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL),
        )

        // Primary Create Action: floating Liquid Glass pill in browse mode, docked bar in picker mode.
        val pickerCreateBtn = if (picking) {
            b.artlistActions.isVisible = true
            b.createDockGlass.isVisible = false
            ctx.artlistButton(getString(R.string.artlist_create), primary = true) { create() }.apply {
                setTextWithIcon(getString(R.string.artlist_create), R.drawable.ic_add_black_24dp, sizeDp = 18, gapDp = 6)
                b.artlistActionsInner.removeAllViews()
                b.artlistActionsInner.addView(this, FrameLayout.LayoutParams(-1, -2))
            }
        } else {
            b.artlistActions.isVisible = false
            b.createDockBtn.apply {
                setTextColor(palette.onPrimary)
                background = ctx.ripple(
                    palette.pillPrimary(ctx.dpF(999f)),
                    shape(ctx.dpF(999f), Color.WHITE),
                )
                val plus = ContextCompat.getDrawable(ctx, R.drawable.ic_add_black_24dp)?.mutate()?.apply {
                    setTint(palette.onPrimary)
                    setBounds(0, 0, ctx.dp(18), ctx.dp(18))
                }
                setCompoundDrawablesRelative(plus, null, null, null)
                compoundDrawablePadding = ctx.dp(6)
                pressScale(0.95f)
                setOnClickListener { v ->
                    WitHaptics.selection(v)
                    create()
                }
            }
            null
        }

        // Back button & Android 14+ predictive back gesture smoothly scrub and exit search mode.
        val backCb = object : OnBackPressedCallback(model.searchActive.value) {
            override fun handleOnBackStarted(backEvent: BackEventCompat) {
                if (!model.searchActive.value || model.picking) return
                dismissActiveDropdownMenu(animated = false)
                searchTransition?.onBackStarted(
                    wasShowingLanding = showingSearchLandingPanel(),
                    showBrowseSubFilters = willBrowseShowSubFilters(),
                    dockShouldShowInBrowse = shouldShowCreateDockInBrowse(),
                )
            }

            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                if (!model.searchActive.value || model.picking) return
                searchTransition?.onBackProgressed(backEvent.progress)
            }

            override fun handleOnBackCancelled() {
                if (!model.searchActive.value || model.picking) return
                searchTransition?.onBackCancelled {
                    view?.let(::scheduleChromeLayoutSync)
                }
            }

            override fun handleOnBackPressed() {
                exitSearchMode()
            }
        }
        searchBackCallback = backCb
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCb)

        syncGlassQuality()
        styleFeedStateViews(
            requireContext(),
            feedBinding.feedStateText,
            feedBinding.feedStateAction,
            horizontalPaddingDp = 22,
        )

        val listView = feedBinding.feedListView
        listView.itemAnimator = null
        listView.clipToPadding = false

        b.topScrollEdge.hairlineAlpha = REST_HAIRLINE_ALPHA
        listView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                updateScrollHairline(recyclerView)
                handleSubFilterScroll(recyclerView, dy)
                if (!picking) {
                    when {
                        !recyclerView.canScrollVertically(-1) -> dockHiddenByScroll = false
                        dy > DOCK_SCROLL_SLOP_PX -> dockHiddenByScroll = true
                        dy < -DOCK_SCROLL_SLOP_PX -> dockHiddenByScroll = false
                    }
                    updateCreateDockVisibility()
                }
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    snapSubFilterCollapse(recyclerView)
                }
            }
        })

        // Coalesce post-layout metric updates outside the active layout pass to avoid nested requestLayout().
        val onChromeMetricsChanged = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            scheduleChromeLayoutSync(view)
        }
        b.topChromeContainer.addOnLayoutChangeListener(onChromeMetricsChanged)
        view.addOnLayoutChangeListener(onChromeMetricsChanged)
        b.artlistActions.addOnLayoutChangeListener(onChromeMetricsChanged)

        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            navigationBarInset = bars.bottom
            b.topChromeContainer.updatePadding(top = bars.top)
            b.createDockGlass.updateLayoutParams<FrameLayout.LayoutParams> {
                bottomMargin = bars.bottom + ctx.dp(16)
            }
            b.artlistActions.updatePadding(bottom = bars.bottom)
            updateListBottomPadding()
            updateStateContainerPadding()
            updateSearchPanelPadding()
            insets
        }
        ViewCompat.requestApplyInsets(view)

        IllustMuteStore.revisionLive.observe(viewLifecycleOwner) {
            feedAdapter?.let { adapter ->
                adapter.currentList.forEachIndexed { position, item ->
                    if (item is ArtlistCardItem) adapter.notifyItemChanged(position, Unit)
                }
            }
        }
        SessionManager.loggedInAccount.observe(viewLifecycleOwner) {
            if (model.accountChanged()) {
                if (picking) {
                    requireActivity().finish()
                } else {
                    dockHiddenByScroll = false
                    preSearchBrowseSnapshot = null
                    model.loadGroups(force = true)
                    feedViewModel.mutateItems { emptyList() }
                    feedViewModel.refresh()
                }
            }
        }

        // Initial chrome sync + load groups if relevant
        searchResultsVisible = model.searchActive.value && model.searchQuery.value.isNotBlank()
        syncSearchChrome(focusKeyboard = model.searchActive.value && model.searchQuery.value.isBlank())
        rebuildSubFilters()
        if (savedInstanceState == null && model.searchActive.value && showingSearchLandingPanel()) {
            searchTransition?.playInitialSearchLandingEntrance()
        }
        if (shouldLoadGroupsForCurrentMode()) {
            model.loadGroups()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(model.busy, model.batchProgress) { busy, progress -> busy to progress }
                        .collect { (busy, progress) ->
                            pickerCreateBtn?.isEnabled = !busy
                            b.createDockBtn.isEnabled = !busy
                            feedBinding.feedListView.isEnabled = !busy
                            if (picking) {
                                val workIsNsfw = (model.work?.x_restrict ?: 0) > 0
                                b.artlistPickerHint.text = buildString {
                                    if (progress != null) {
                                        append(
                                            getString(
                                                R.string.artlist_bulk_progress,
                                                progress.completed,
                                                progress.total,
                                                progress.name,
                                            ),
                                        )
                                        progress.error?.let { append("\n").append(it) }
                                        if (busy) append("\n").append(getString(R.string.artlist_bulk_running_hint))
                                        if (!busy && progress.completed < progress.total) {
                                            append("\n").append(getString(R.string.artlist_bulk_retry))
                                        }
                                        append("\n\n")
                                    } else if (workIsNsfw) {
                                        append(getString(R.string.artlist_picker_nsfw_hint))
                                        append("\n")
                                    }
                                    append(getString(R.string.artlist_public_hint))
                                }
                                val hasErr = progress?.error != null
                                val danger = ctx.color(R.color.v3_danger)
                                b.artlistPickerHint.setTextColor(
                                    when {
                                        hasErr -> danger
                                        workIsNsfw -> ArtlistRoseAccent.textColor(palette)
                                        else -> ctx.color(R.color.v3_text_2)
                                    },
                                )
                                b.artlistPickerBanner.background = when {
                                    hasErr -> shape(
                                        ctx.dpF(16f),
                                        V3Palette.withAlpha(danger, 0.12f),
                                        V3Palette.withAlpha(danger, 0.34f),
                                        ctx.hairlinePx(),
                                    )
                                    workIsNsfw -> shape(
                                        ctx.dpF(16f),
                                        ArtlistRoseAccent.badgeFill(palette),
                                        ArtlistRoseAccent.badgeStroke(palette),
                                        ctx.hairlinePx(),
                                    )
                                    else -> shape(ctx.dpF(16f), palette.alpha08, palette.cardHairline, ctx.hairlinePx())
                                }
                                val showProgress = progress != null && progress.total > 0
                                b.artlistBatchProgressBar.isVisible = showProgress
                                if (showProgress) {
                                    b.artlistBatchProgressBar.max = progress.total
                                    b.artlistBatchProgressBar.progress = progress.completed.coerceIn(0, progress.total)
                                }
                            }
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
                    var lastSavingIds = emptySet<Long>()
                    model.savingIds.collect { current ->
                        val changed = (lastSavingIds - current) + (current - lastSavingIds)
                        lastSavingIds = current
                        if (changed.isNotEmpty()) {
                            feedAdapter?.let { adapter ->
                                adapter.currentList.forEachIndexed { pos, item ->
                                    if (item is ArtlistCardItem && item.list.id in changed) {
                                        adapter.notifyItemChanged(pos, Unit)
                                    }
                                }
                            }
                        }
                    }
                }
                launch {
                    model.quickSaved.collect { updates ->
                        if (updates.isEmpty()) return@collect
                        feedViewModel.updateItems<ArtlistCardItem> { item ->
                            val updated = updates[item.list.id]
                            if (updated != null) {
                                val preserved = updated.copy(
                                    overlapCount = item.list.overlapCount,
                                    containsWork = item.list.containsWork,
                                )
                                if (preserved != item.list) ArtlistCardItem(preserved) else item
                            } else {
                                item
                            }
                        }
                        model.consumeQuickSaved(updates)
                    }
                }
                launch {
                    combine(
                        model.groups,
                        model.selectedGroupId,
                        model.ratingFilter,
                        model.sortOrder,
                        model.searchTotalCount,
                    ) { _, _, _, _, _ -> Unit }.collect {
                        rebuildSubFilters()
                        val loadedGroups = model.groups.value.groups
                        groupManagerSheet?.render(loadedGroups)
                        groupAssignSheet?.render(loadedGroups)
                    }
                }
                launch {
                    combine(ArtlistRepository.revision, model.busy) { revision, busy -> revision to busy }
                        .collect { (revision, busy) ->
                            // Each successful batch item invalidates the repository. Refresh once after
                            // the batch stops, rather than reloading the picker for every added work.
                            if (!busy && model.consumeRevisionChange(revision)) {
                                if (shouldLoadGroupsForCurrentMode()) model.loadGroups(force = true)
                                if (!showingSearchLandingPanel()) {
                                    feedViewModel.refresh()
                                }
                            }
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
            }
        }
    }

    override fun onResume() {
        super.onResume()
        syncGlassQuality()
        updateCreateDockVisibility()
    }

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        updateCreateDockVisibility(state)
        view?.let { updateScrollHairline(feedBinding.feedListView) }
    }

    private fun setupSearchBar(b: FragmentArtlistsBinding, palette: V3Palette) {
        val ctx = requireContext()
        val searchFill = ColorUtils.compositeColors(palette.alpha08, ctx.color(R.color.v3_bg))
        b.searchInputPill.background = shape(
            ctx.dpF(999f),
            searchFill,
            palette.alpha30,
            ctx.hairlinePx(),
        )
        b.searchLeadingIcon.imageTintList = ColorStateList.valueOf(palette.textAccent)
        b.searchClearIcon.imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_2))
        b.searchCancelBtn.setTextColor(palette.textAccent)
        b.searchCancelBtn.pressScale(0.95f)
        b.searchCancelBtn.setOnClickListener { v ->
            WitHaptics.tick(v)
            exitSearchMode()
        }
        b.searchClearBtn.pressScale(0.90f)
        b.searchClearBtn.setOnClickListener { v ->
            WitHaptics.tick(v)
            clearSearchInput()
        }
        b.searchInputEdit.typeface = ctx.v3Font(500)
        b.searchInputEdit.doAfterTextChanged { editable ->
            if (suppressSearchTextEvent) return@doAfterTextChanged
            val text = editable?.toString().orEmpty()
            val transition = searchTransition
            if (transition != null) {
                transition.animateClearButtonVisibility(text.isNotEmpty())
            } else {
                b.searchClearBtn.isVisible = text.isNotEmpty()
            }
            model.setSearchQuery(text)
            searchDebounceJob?.cancel()
            val trimmed = text.trim()
            if (trimmed.isEmpty()) {
                searchResultsVisible = false
                syncSearchLandingVisibility(animate = true)
                rebuildSubFilters()
                return@doAfterTextChanged
            }
            if (model.sortOrder.value == "recent") {
                model.setSortOrder("relevance")
            }
            rebuildSubFilters()
            searchDebounceJob = viewLifecycleOwner.lifecycleScope.launch {
                delay(SEARCH_DEBOUNCE_MS)
                triggerSearchRefresh()
            }
        }
        b.searchInputEdit.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                val term = b.searchInputEdit.text?.toString().orEmpty().trim()
                searchDebounceJob?.cancel()
                if (term.isNotEmpty()) {
                    ArtlistSearchHistoryStore.record(ctx, term)
                    hideKeyboard(b.searchInputEdit)
                    if (model.sortOrder.value == "recent") {
                        model.setSortOrder("relevance")
                    }
                    model.setSearchQuery(term)
                    syncSearchLandingVisibility(animate = true)
                    rebuildSubFilters()
                    triggerSearchRefresh()
                }
                true
            } else {
                false
            }
        }
    }

    private fun enterSearchMode(focusKeyboard: Boolean) {
        val b = chromeBinding ?: return
        if (model.picking) return
        val wasSearching = model.searchActive.value
        val transition = searchTransition
        if (wasSearching && transition?.isActive != true) return

        dismissActiveDropdownMenu(animated = false)
        subFilterCollapseAnimator?.cancel()
        subFilterCollapseAnimator = null
        val activeCollapsePx = subFilterCollapsePx

        if (!wasSearching) {
            preSearchBrowseSnapshot = BrowseFeedSnapshot(
                scope = model.scope,
                ratingFilter = model.ratingFilter.value,
                sortOrder = model.sortOrder.value,
                selectedGroupId = model.selectedGroupId.value,
                repositoryRevision = ArtlistRepository.revision.value,
                hadItems = feedViewModel.uiState.value.items.isNotEmpty(),
            )
            searchExecutedSinceEnter = false
        }

        val dockWasVisible = b.createDockGlass.isVisible || shouldShowCreateDockInBrowse()
        searchResultsVisible = model.searchQuery.value.isNotBlank()
        model.setSearchActive(true)
        searchBackCallback?.isEnabled = true

        val currentQ = model.searchQuery.value
        if (b.searchInputEdit.text?.toString().orEmpty() != currentQ) {
            suppressSearchTextEvent = true
            b.searchInputEdit.setText(currentQ)
            b.searchInputEdit.setSelection(currentQ.length)
            suppressSearchTextEvent = false
        }
        b.searchClearBtn.isVisible = currentQ.isNotEmpty()

        val showLanding = showingSearchLandingPanel()
        if (showLanding) {
            populateSearchLandingPanel()
            updateSearchPanelPadding()
        }

        if (transition == null) {
            resetSubFilterCollapse(animate = false)
            syncSearchChrome(focusKeyboard = focusKeyboard)
            rebuildSubFilters()
            updateCreateDockVisibility()
            return
        }

        dockShown = false
        transition.animateToSearch(
            showLanding = showLanding,
            dockWasVisible = dockWasVisible,
            currentSubFilterCollapsePx = activeCollapsePx,
            onBeforeStart = {
                if (focusKeyboard) {
                    showKeyboard(b.searchInputEdit)
                }
            },
            onSettled = {
                if (view == null) return@animateToSearch
                subFilterCollapsePx = 0f
                if (model.searchActive.value) {
                    rebuildSubFilters()
                    updateCreateDockVisibility()
                    view?.let(::scheduleChromeLayoutSync)
                }
            },
        )
    }

    private fun exitSearchMode() {
        val b = chromeBinding ?: return
        val wasShowingLanding = showingSearchLandingPanel()
        dismissActiveDropdownMenu(animated = false)
        subFilterCollapseAnimator?.cancel()
        subFilterCollapseAnimator = null
        subFilterCollapsePx = 0f
        searchDebounceJob?.cancel()
        searchResultsVisible = false
        hideKeyboard(b.searchInputEdit)
        model.setSearchActive(false)
        searchBackCallback?.isEnabled = false
        suppressSearchTextEvent = true
        b.searchInputEdit.setText("")
        suppressSearchTextEvent = false
        b.searchClearBtn.isVisible = false

        val snap = preSearchBrowseSnapshot
        val needsBrowseReload = searchExecutedSinceEnter ||
            snap == null ||
            !snap.hadItems ||
            snap.scope != model.scope ||
            snap.ratingFilter != model.ratingFilter.value ||
            snap.sortOrder != model.sortOrder.value ||
            snap.selectedGroupId != model.selectedGroupId.value ||
            snap.repositoryRevision != ArtlistRepository.revision.value
        preSearchBrowseSnapshot = null
        searchExecutedSinceEnter = false

        if (shouldLoadGroupsForCurrentMode()) {
            model.loadGroups()
        }

        val transition = searchTransition
        if (transition == null) {
            syncSearchChrome(focusKeyboard = false)
            rebuildSubFilters()
            if (needsBrowseReload) {
                feedViewModel.mutateItems { emptyList() }
                feedViewModel.refresh()
            }
            updateCreateDockVisibility()
            return
        }

        // Rebuild Browse sub-filters BEFORE pre-draw so their exact height & widgets unfurl cleanly.
        rebuildSubFilters()
        val showBrowseSubFilters = b.artlistSubFilters.isVisible
        if (needsBrowseReload) {
            feedViewModel.mutateItems { emptyList() }
            feedViewModel.refresh()
        }
        val dockShouldShow = shouldShowCreateDockInBrowse()

        transition.animateToBrowse(
            wasShowingLanding = wasShowingLanding,
            showBrowseSubFilters = showBrowseSubFilters,
            dockShouldShowInBrowse = dockShouldShow,
            feedWillReload = needsBrowseReload,
            onBrowseChromeMeasured = { browseChromeH ->
                if (view != null && browseChromeH > 0 && browseChromeH != appliedFeedTopInsetChromePx) {
                    appliedFeedTopInsetChromePx = browseChromeH
                    setTopContentInset(browseChromeH + requireContext().dp(4))
                    updateStateContainerPadding()
                }
            },
            onSettled = {
                if (view == null) return@animateToBrowse
                dockShown = b.createDockGlass.isVisible
                if (!model.searchActive.value) {
                    updateCreateDockVisibility()
                    updateScrollHairline(feedBinding.feedListView)
                    view?.let(::scheduleChromeLayoutSync)
                }
            },
        )
    }

    private fun clearSearchInput() {
        val b = chromeBinding ?: return
        searchDebounceJob?.cancel()
        searchResultsVisible = false
        model.setSearchQuery("")
        suppressSearchTextEvent = true
        b.searchInputEdit.setText("")
        suppressSearchTextEvent = false
        val transition = searchTransition
        if (transition != null) {
            transition.animateClearButtonVisibility(false)
        } else {
            b.searchClearBtn.isVisible = false
        }
        syncSearchLandingVisibility(animate = true)
        rebuildSubFilters()
        showKeyboard(b.searchInputEdit)
    }

    private fun applySearchTerm(term: String) {
        val b = chromeBinding ?: return
        val cleaned = term.trim()
        if (cleaned.isEmpty()) return
        searchDebounceJob?.cancel()
        ArtlistSearchHistoryStore.record(requireContext(), cleaned)
        model.setSearchQuery(cleaned)
        if (model.sortOrder.value == "recent") {
            model.setSortOrder("relevance")
        }
        suppressSearchTextEvent = true
        b.searchInputEdit.setText(cleaned)
        b.searchInputEdit.setSelection(cleaned.length)
        suppressSearchTextEvent = false
        val transition = searchTransition
        if (transition != null) {
            transition.animateClearButtonVisibility(true)
        } else {
            b.searchClearBtn.isVisible = true
        }
        hideKeyboard(b.searchInputEdit)
        syncSearchLandingVisibility(animate = true)
        rebuildSubFilters()
        triggerSearchRefresh()
    }

    private fun triggerSearchRefresh() {
        searchExecutedSinceEnter = true
        searchResultsVisible = model.searchActive.value && model.searchQuery.value.isNotBlank()
        syncSearchLandingVisibility(animate = true)
        dockHiddenByScroll = false
        feedViewModel.mutateItems { emptyList() }
        feedViewModel.refresh()
    }

    private fun syncSearchChrome(focusKeyboard: Boolean) {
        val b = chromeBinding ?: return
        val searching = model.searchActive.value && !model.picking
        searchBackCallback?.isEnabled = searching
        val showLanding = showingSearchLandingPanel()

        if (searching) {
            val currentQ = model.searchQuery.value
            if (b.searchInputEdit.text?.toString().orEmpty() != currentQ) {
                suppressSearchTextEvent = true
                b.searchInputEdit.setText(currentQ)
                b.searchInputEdit.setSelection(currentQ.length)
                suppressSearchTextEvent = false
            }
            b.searchClearBtn.isVisible = currentQ.isNotEmpty()
        }

        if (showLanding) {
            populateSearchLandingPanel()
            updateSearchPanelPadding()
        }

        val transition = searchTransition
        if (transition != null) {
            transition.snapTo(
                searching = searching,
                picking = model.picking,
                showLanding = showLanding,
                dockShouldShowInBrowse = shouldShowCreateDockInBrowse(),
            )
            dockShown = b.createDockGlass.isVisible
        } else {
            b.topHeaderRow.isVisible = !searching
            b.topSearchBarRow.isVisible = searching
            b.artlistFilters.isVisible = !model.picking && !searching
            b.artlistSearchPanel.isVisible = showLanding
        }

        if (searching && focusKeyboard) {
            showKeyboard(b.searchInputEdit)
        }
        updateCreateDockVisibility()
        view?.let(::scheduleChromeLayoutSync)
    }

    private fun showingSearchLandingPanel(): Boolean =
        model.searchActive.value && !model.picking && (model.searchQuery.value.isBlank() || !searchResultsVisible)

    private fun syncSearchLandingVisibility(animate: Boolean = false) {
        val b = chromeBinding ?: return
        val showLanding = showingSearchLandingPanel()
        if (showLanding) {
            populateSearchLandingPanel()
            updateSearchPanelPadding()
        }
        val transition = searchTransition
        if (animate && transition != null) {
            transition.animateLandingPanelVisibility(showLanding)
        } else {
            b.artlistSearchPanel.isVisible = showLanding
        }
        updateCreateDockVisibility()
    }

    private fun populateSearchLandingPanel() {
        val b = chromeBinding ?: return
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val container = b.artlistSearchPanelInner
        container.removeAllViews()

        // Prompt banner card
        val promptCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(14), ctx.dp(13), ctx.dp(14), ctx.dp(13))
            background = shape(ctx.dpF(18f), palette.alpha08, palette.cardHairline, ctx.hairlinePx())

            addView(
                ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_search_black_24dp)
                    imageTintList = ColorStateList.valueOf(palette.textAccent)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(ctx.dp(20), ctx.dp(20)),
            )
            addView(
                ctx.label(
                    getString(R.string.artlist_search_empty_prompt),
                    13.5f,
                    400,
                    ctx.color(R.color.v3_text_2),
                ).apply { lineHeightRatio(1.48f) },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.dp(10) },
            )
        }
        container.addView(promptCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(10) })

        // Recent Search History
        val recent = ArtlistSearchHistoryStore.list(ctx)
        if (recent.isNotEmpty()) {
            val headerRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    ctx.label(getString(R.string.artlist_search_recent), 15f, 700, ctx.color(R.color.v3_text_1)),
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                addView(
                    ctx.label(getString(R.string.artlist_search_clear_history), 12.5f, 600, ctx.color(R.color.v3_text_2)).apply {
                        minHeight = ctx.dp(40)
                        gravity = Gravity.CENTER
                        setPadding(ctx.dp(10), ctx.dp(4), ctx.dp(6), ctx.dp(4))
                        isClickable = true
                        isFocusable = true
                        pressScale(0.95f)
                        setOnClickListener { v ->
                            WitHaptics.tick(v)
                            ArtlistSearchHistoryStore.clear(ctx)
                            populateSearchLandingPanel()
                        }
                    },
                    LinearLayout.LayoutParams(-2, -2),
                )
            }
            container.addView(headerRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(20) })

            val wrap = ArtlistWrapLayout(ctx, hGapPx = ctx.dp(8), vGapPx = ctx.dp(8))
            recent.forEach { term ->
                val chip = ctx.label(term, 13.5f, 500, ctx.color(R.color.v3_text_1)).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minHeight = ctx.dp(36)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(ctx.dp(14), ctx.dp(7), ctx.dp(14), ctx.dp(7))
                    background = ctx.ripple(
                        shape(ctx.dpF(999f), palette.cardFill, palette.cardHairline, ctx.hairlinePx()),
                        shape(ctx.dpF(999f), Color.WHITE),
                    )
                    isClickable = true
                    isFocusable = true
                    pressScale(0.95f)
                    setOnClickListener { v ->
                        WitHaptics.selection(v)
                        applySearchTerm(term)
                    }
                    setOnLongClickListener { v ->
                        WitHaptics.prepareLongClick(v)
                        ArtlistSearchHistoryStore.remove(ctx, term)
                        populateSearchLandingPanel()
                        true
                    }
                }
                wrap.addView(chip, ViewGroup.LayoutParams(-2, -2))
            }
            container.addView(wrap, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) })
        }
    }

    private fun shouldLoadGroupsForCurrentMode(): Boolean {
        if (SessionManager.loggedInUid <= 0L) return false
        return model.picking || model.scope == "mine" || model.scope == "saved"
    }

    private fun rebuildSubFilters() {
        val b = chromeBinding ?: return
        val startHost = subFilterStartHost ?: return
        val endHost = subFilterEndHost ?: return
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)

        val searching = model.searchActive.value && !model.picking
        val picking = model.picking
        val scope = model.scope
        val allowR18 = ArtlistRepository.r18 > 0
        val personalMode = !searching && (picking || scope == "mine" || scope == "saved")
        val rating = model.ratingFilter.value
        val sort = model.sortOrder.value
        val selectedGid = model.selectedGroupId.value
        val groupsPayload = model.groups.value
        val signedIn = SessionManager.loggedInUid > 0L

        fun resetHosts(newKey: String) {
            subFilterLayoutKey = newKey
            startHost.removeAllViews()
            endHost.removeAllViews()
            activeRatingSegment = null
            activeSortTrigger = null
            activeRatingTrigger = null
            activeSearchCountView = null
            personalGroupsStrip = null
        }

        fun wrapOverflowSafe(child: View): HorizontalScrollView = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(ctx.dp(16))
            addView(
                child,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }

        fun ratingOptions(): List<ArtlistRatingSegmentedControl.Option> = listOf(
            ArtlistRatingSegmentedControl.Option("all", getString(R.string.artlist_rating_all), roseAccent = false),
            ArtlistRatingSegmentedControl.Option("sfw", getString(R.string.artlist_rating_sfw), roseAccent = false),
            ArtlistRatingSegmentedControl.Option("nsfw", getString(R.string.artlist_rating_nsfw), roseAccent = true),
        )

        fun renderRatingDropdown(trigger: ArtlistDropdownTrigger, currentRating: String) {
            val (labelRes, tone) = when (currentRating) {
                "sfw" -> R.string.artlist_rating_sfw to ArtlistDropdownTrigger.Tone.ACCENT
                "nsfw" -> R.string.artlist_rating_nsfw to ArtlistDropdownTrigger.Tone.ROSE
                else -> R.string.artlist_rating_all to ArtlistDropdownTrigger.Tone.NEUTRAL
            }
            trigger.render(
                label = getString(labelRes),
                tone = tone,
                contentDescriptionText = getString(labelRes),
            )
        }

        fun renderSortDropdown(trigger: ArtlistDropdownTrigger, currentSort: String, isSearch: Boolean) {
            val defaultKey = if (isSearch) "relevance" else "recent"
            val effective = when {
                isSearch && currentSort in listOf("relevance", "popular", "recent", "updated") -> currentSort
                !isSearch && currentSort in listOf("recent", "popular", "updated") -> currentSort
                else -> defaultKey
            }
            val labelRes = when (effective) {
                "relevance" -> R.string.artlist_sort_relevance
                "popular" -> R.string.artlist_sort_popular
                "updated" -> R.string.artlist_sort_updated
                else -> R.string.artlist_sort_recent
            }
            val tone = if (effective == defaultKey) {
                ArtlistDropdownTrigger.Tone.NEUTRAL
            } else {
                ArtlistDropdownTrigger.Tone.ACCENT
            }
            trigger.render(
                label = getString(labelRes),
                tone = tone,
                leadingIconRes = R.drawable.ic_v3_sort_24,
                contentDescriptionText = getString(labelRes),
            )
        }

        fun buildPersonalGroupChip(
            text: CharSequence,
            selected: Boolean,
            roseDot: Boolean = false,
            onClick: () -> Unit,
        ): View {
            val surfaceBg = ctx.color(R.color.v3_bg)
            val fg = when {
                selected && roseDot -> ArtlistRoseAccent.textColor(palette)
                selected -> palette.textAccent
                else -> ctx.color(R.color.v3_text_2)
            }
            val fill = when {
                selected && roseDot -> ColorUtils.compositeColors(ArtlistRoseAccent.badgeFill(palette), surfaceBg)
                selected -> ColorUtils.compositeColors(palette.alpha15, surfaceBg)
                else -> ColorUtils.compositeColors(palette.alpha08, surfaceBg)
            }
            val stroke = when {
                selected && roseDot -> ArtlistRoseAccent.badgeStroke(palette)
                selected -> palette.alpha30
                else -> palette.cardHairline
            }
            val pill = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isDuplicateParentStateEnabled = true
                minimumHeight = ctx.dp(32)
                setPadding(ctx.dp(11), ctx.dp(5), ctx.dp(11), ctx.dp(5))
                background = ctx.ripple(
                    shape(ctx.dpF(999f), fill, stroke, ctx.hairlinePx()),
                    shape(ctx.dpF(999f), Color.WHITE),
                )
                if (roseDot) {
                    val dot = View(ctx).apply {
                        background = shape(ctx.dpF(99f), ArtlistRoseAccent.dotColor(palette))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    addView(
                        dot,
                        LinearLayout.LayoutParams(ctx.dp(6), ctx.dp(6)).apply {
                            marginEnd = ctx.dp(6)
                        },
                    )
                }
                addView(
                    ctx.label(text, 12.5f, if (selected) 700 else 500, fg).apply {
                        fontFeatureSettings = "tnum"
                        isSingleLine = true
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
            }
            return FrameLayout(ctx).apply {
                minimumHeight = ctx.dp(44)
                isClickable = true
                isFocusable = true
                isSelected = selected
                pressScale(0.95f)
                addView(
                    pill,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER_VERTICAL,
                    ),
                )
                setOnClickListener { v ->
                    WitHaptics.selection(v)
                    onClick()
                }
            }
        }

        fun buildGroupManageAction(compactIconOnly: Boolean): View {
            val surfaceBg = ctx.color(R.color.v3_bg)
            val fill = ColorUtils.compositeColors(palette.alpha08, surfaceBg)
            val fg = ctx.color(R.color.v3_text_2)
            val desc = getString(R.string.artlist_group_manage_short)
            val pill = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isDuplicateParentStateEnabled = true
                background = ctx.ripple(
                    shape(ctx.dpF(999f), fill, palette.cardHairline, ctx.hairlinePx()),
                    shape(ctx.dpF(999f), Color.WHITE),
                )
                val icon = ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_local_folder)
                    imageTintList = ColorStateList.valueOf(fg)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                if (compactIconOnly) {
                    addView(icon, LinearLayout.LayoutParams(ctx.dp(16), ctx.dp(16)))
                } else {
                    minimumHeight = ctx.dp(32)
                    setPadding(ctx.dp(10), ctx.dp(5), ctx.dp(11), ctx.dp(5))
                    addView(
                        icon,
                        LinearLayout.LayoutParams(ctx.dp(15), ctx.dp(15)).apply {
                            marginEnd = ctx.dp(5)
                        },
                    )
                    addView(
                        ctx.label(desc, 12.5f, 600, ctx.color(R.color.v3_text_1)).apply {
                            isSingleLine = true
                            maxLines = 1
                        },
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                    )
                }
            }
            return FrameLayout(ctx).apply {
                minimumWidth = ctx.dp(40)
                minimumHeight = ctx.dp(44)
                contentDescription = desc
                TooltipCompat.setTooltipText(this, desc)
                isClickable = true
                isFocusable = true
                pressScale(0.94f)
                addView(
                    pill,
                    FrameLayout.LayoutParams(
                        if (compactIconOnly) ctx.dp(34) else ViewGroup.LayoutParams.WRAP_CONTENT,
                        if (compactIconOnly) ctx.dp(32) else ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER,
                    ),
                )
                setOnClickListener { v ->
                    WitHaptics.tick(v)
                    openGroupManager()
                }
            }
        }

        fun updateVisibility(visible: Boolean) {
            val wasVisible = b.artlistSubFilters.isVisible
            b.artlistSubFilters.isVisible = visible
            scopeTabBar?.setDividerVisible(visible)
            if (!visible || !wasVisible) {
                resetSubFilterCollapse(animate = false)
            }
            view?.let(::scheduleChromeLayoutSync)
        }

        if (searching) {
            if (model.searchQuery.value.isBlank()) {
                // Keep Browse sub-filters intact while the Enter spring is collapsing them away.
                if (searchTransition?.isActive == true) return
                subFilterLayoutKey = null
                startHost.removeAllViews()
                endHost.removeAllViews()
                updateVisibility(false)
                return
            }
            val wasVisible = b.artlistSubFilters.isVisible
            val layoutKey = "search:$allowR18"
            if (subFilterLayoutKey != layoutKey) {
                resetHosts(layoutKey)
                val countView = ctx.label("", 12.5f, 500, ctx.color(R.color.v3_text_2)).apply {
                    fontFeatureSettings = "tnum"
                    isSingleLine = true
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_VERTICAL
                }
                activeSearchCountView = countView
                startHost.addView(
                    countView,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL),
                )

                if (allowR18) {
                    val ratingTrigger = ArtlistDropdownTrigger(ctx).apply {
                        setOnClickListener { v ->
                            WitHaptics.tick(v)
                            showRatingDropdownMenu(this, forSearch = true)
                        }
                    }
                    activeRatingTrigger = ratingTrigger
                    endHost.addView(ratingTrigger, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }

                val sortTrigger = ArtlistDropdownTrigger(ctx).apply {
                    setOnClickListener { v ->
                        WitHaptics.tick(v)
                        showSortDropdownMenu(this, isSearch = true)
                    }
                }
                activeSortTrigger = sortTrigger
                endHost.addView(
                    sortTrigger,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        if (endHost.childCount > 0) marginStart = ctx.dp(6)
                    },
                )
            }
            val total = model.searchTotalCount.value
            activeSearchCountView?.let { tv ->
                tv.text = if (total != null) getString(R.string.artlist_search_result_count, total) else ""
                tv.isVisible = total != null
            }
            activeRatingTrigger?.let { renderRatingDropdown(it, rating) }
            activeSortTrigger?.let { renderSortDropdown(it, sort, isSearch = true) }
            endHost.isVisible = endHost.childCount > 0
            updateVisibility(true)
            if (!wasVisible) {
                searchTransition?.animateSearchSubFiltersReveal()
            }
            return
        }

        if (personalMode) {
            val hasCustomGroups = signedIn && groupsPayload.groups.isNotEmpty()
            val showRating = allowR18 || groupsPayload.nsfwCount > 0 || groupsPayload.groups.any { it.isNsfw } || rating != "all"
            if (!hasCustomGroups && !showRating && !signedIn) {
                subFilterLayoutKey = null
                startHost.removeAllViews()
                endHost.removeAllViews()
                updateVisibility(false)
                return
            }

            if (hasCustomGroups) {
                val layoutKey = "personal_groups:$showRating"
                if (subFilterLayoutKey != layoutKey) {
                    resetHosts(layoutKey)
                    val groupStrip = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val groupScroll = HorizontalScrollView(ctx).apply {
                        isHorizontalScrollBarEnabled = false
                        overScrollMode = View.OVER_SCROLL_NEVER
                        isHorizontalFadingEdgeEnabled = true
                        setFadingEdgeLength(ctx.dp(20))
                        addView(
                            groupStrip,
                            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                        )
                    }
                    personalGroupsStrip = groupStrip
                    startHost.addView(
                        groupScroll,
                        FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL),
                    )
                    if (showRating) {
                        val ratingTrigger = ArtlistDropdownTrigger(ctx).apply {
                            setOnClickListener { v ->
                                WitHaptics.tick(v)
                                showRatingDropdownMenu(this, forSearch = false)
                            }
                        }
                        activeRatingTrigger = ratingTrigger
                        endHost.addView(ratingTrigger, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    }
                    endHost.addView(
                        buildGroupManageAction(compactIconOnly = true),
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            if (endHost.childCount > 0) marginStart = ctx.dp(6)
                        },
                    )
                }

                // Populate personal group pills inside the scrollable start strip
                personalGroupsStrip?.let { strip ->
                    strip.removeAllViews()
                    fun addGroupPill(view: View) {
                        strip.addView(
                            view,
                            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                if (strip.childCount > 0) marginStart = ctx.dp(6)
                            },
                        )
                    }
                    addGroupPill(
                        buildPersonalGroupChip(
                            text = getString(R.string.artlist_rating_all),
                            selected = selectedGid == null && rating == "all",
                        ) {
                            applyPersonalFilter(rating = "all", groupId = null)
                        },
                    )
                    groupsPayload.groups.forEach { group ->
                        val labelText = if (group.artlistCount > 0) "${group.name} · ${group.artlistCount}" else group.name
                        addGroupPill(
                            buildPersonalGroupChip(
                                text = labelText,
                                selected = selectedGid == group.id,
                                roseDot = group.isNsfw,
                            ) {
                                val nextGroup = if (selectedGid == group.id) null else group.id
                                applyPersonalFilter(rating = "all", groupId = nextGroup)
                            },
                        )
                    }
                    if (groupsPayload.ungroupedCount > 0 || selectedGid == 0L) {
                        val ungroupedLabel = if (groupsPayload.ungroupedCount > 0) {
                            "${getString(R.string.artlist_group_ungrouped)} · ${groupsPayload.ungroupedCount}"
                        } else {
                            getString(R.string.artlist_group_ungrouped)
                        }
                        addGroupPill(
                            buildPersonalGroupChip(
                                text = ungroupedLabel,
                                selected = selectedGid == 0L,
                            ) {
                                val nextGroup = if (selectedGid == 0L) null else 0L
                                applyPersonalFilter(rating = "all", groupId = nextGroup)
                            },
                        )
                    }
                }
                activeRatingTrigger?.let { renderRatingDropdown(it, rating) }
            } else {
                val layoutKey = "personal_simple:$signedIn:$showRating"
                if (subFilterLayoutKey != layoutKey) {
                    resetHosts(layoutKey)
                    if (showRating) {
                        val seg = ArtlistRatingSegmentedControl(ctx, ratingOptions()) { key ->
                            applyPersonalFilter(rating = key, groupId = null)
                        }
                        activeRatingSegment = seg
                        startHost.addView(
                            wrapOverflowSafe(seg),
                            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL),
                        )
                    }
                    if (signedIn) {
                        endHost.addView(
                            buildGroupManageAction(compactIconOnly = false),
                            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                        )
                    }
                }
                activeRatingSegment?.selectKey(rating, animate = true)
            }
            endHost.isVisible = endHost.childCount > 0
            updateVisibility(true)
            return
        }

        if (scope == "all") {
            val layoutKey = "all:$allowR18"
            if (subFilterLayoutKey != layoutKey) {
                resetHosts(layoutKey)
                if (allowR18) {
                    val seg = ArtlistRatingSegmentedControl(ctx, ratingOptions()) { key ->
                        if (model.ratingFilter.value != key) {
                            model.setRatingFilter(key)
                            refreshWithReset()
                        }
                    }
                    activeRatingSegment = seg
                    startHost.addView(
                        wrapOverflowSafe(seg),
                        FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL),
                    )
                }
                val sortTrigger = ArtlistDropdownTrigger(ctx).apply {
                    setOnClickListener { v ->
                        WitHaptics.tick(v)
                        showSortDropdownMenu(this, isSearch = false)
                    }
                }
                activeSortTrigger = sortTrigger
                endHost.addView(sortTrigger, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            activeRatingSegment?.selectKey(rating, animate = true)
            activeSortTrigger?.let { renderSortDropdown(it, sort, isSearch = false) }
            endHost.isVisible = true
            updateVisibility(true)
            return
        }

        if (scope == "recommended" && allowR18) {
            val layoutKey = "recommended:true"
            if (subFilterLayoutKey != layoutKey) {
                resetHosts(layoutKey)
                val seg = ArtlistRatingSegmentedControl(ctx, ratingOptions()) { key ->
                    if (model.ratingFilter.value != key) {
                        model.setRatingFilter(key)
                        refreshWithReset()
                    }
                }
                activeRatingSegment = seg
                startHost.addView(
                    wrapOverflowSafe(seg),
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL),
                )
            }
            activeRatingSegment?.selectKey(rating, animate = true)
            endHost.isVisible = false
            updateVisibility(true)
            return
        }

        subFilterLayoutKey = null
        startHost.removeAllViews()
        endHost.removeAllViews()
        endHost.isVisible = false
        updateVisibility(false)
    }

    private fun showSortDropdownMenu(trigger: ArtlistDropdownTrigger, isSearch: Boolean) {
        val ctx = context ?: return
        resetSubFilterCollapse(animate = false)
        val currentSort = model.sortOrder.value
        val options = if (isSearch) {
            listOf(
                "relevance" to R.string.artlist_sort_relevance,
                "popular" to R.string.artlist_sort_popular,
                "recent" to R.string.artlist_sort_recent,
                "updated" to R.string.artlist_sort_updated,
            )
        } else {
            listOf(
                "recent" to R.string.artlist_sort_recent,
                "popular" to R.string.artlist_sort_popular,
                "updated" to R.string.artlist_sort_updated,
            )
        }
        val effective = currentSort.takeIf { key -> options.any { it.first == key } } ?: options.first().first
        var openedMenu: WitLiquidGlassMenu? = null
        val menu = WitLiquidGlassMenu.show(trigger.anchorSurface) {
            borderless = true
            startPlatterColor = trigger.platterColor
            palette = V3Palette.from(ctx)
            onDismiss = {
                if (activeDropdownMenu === openedMenu) {
                    activeDropdownMenu = null
                }
                if (view != null) trigger.setExpanded(false)
            }
            options.forEach { (key, res) ->
                item(
                    label = getString(res),
                    checked = effective == key,
                ) {
                    if (model.sortOrder.value != key) {
                        model.setSortOrder(key)
                        if (isSearch) triggerSearchRefresh() else refreshWithReset()
                    }
                }
            }
        }
        openedMenu = menu
        activeDropdownMenu = menu
        trigger.setExpanded(menu != null)
    }

    private fun showRatingDropdownMenu(trigger: ArtlistDropdownTrigger, forSearch: Boolean) {
        val ctx = context ?: return
        resetSubFilterCollapse(animate = false)
        val currentRating = model.ratingFilter.value
        val options = listOf(
            "all" to R.string.artlist_rating_all,
            "sfw" to R.string.artlist_rating_sfw,
            "nsfw" to R.string.artlist_rating_nsfw,
        )
        var openedMenu: WitLiquidGlassMenu? = null
        val menu = WitLiquidGlassMenu.show(trigger.anchorSurface) {
            borderless = true
            startPlatterColor = trigger.platterColor
            palette = V3Palette.from(ctx)
            onDismiss = {
                if (activeDropdownMenu === openedMenu) {
                    activeDropdownMenu = null
                }
                if (view != null) trigger.setExpanded(false)
            }
            options.forEach { (key, res) ->
                item(
                    label = getString(res),
                    checked = currentRating == key,
                ) {
                    if (forSearch) {
                        if (model.ratingFilter.value != key) {
                            model.setRatingFilter(key)
                            triggerSearchRefresh()
                        }
                    } else {
                        applyPersonalFilter(rating = key, groupId = null)
                    }
                }
            }
        }
        openedMenu = menu
        activeDropdownMenu = menu
        trigger.setExpanded(menu != null)
    }

    private fun dismissActiveDropdownMenu(animated: Boolean) {
        activeDropdownMenu?.dismiss(animated = animated)
        activeDropdownMenu = null
        activeSortTrigger?.setExpanded(false)
        activeRatingTrigger?.setExpanded(false)
    }

    private fun canCollapseSubFilters(): Boolean {
        val b = chromeBinding ?: return false
        return !model.picking &&
            !model.searchActive.value &&
            searchTransition?.isActive != true &&
            activeDropdownMenu == null &&
            b.artlistSubFilters.isVisible &&
            b.artlistSubFilters.height > 0
    }

    private fun handleSubFilterScroll(recyclerView: RecyclerView, dy: Int) {
        val b = chromeBinding ?: return
        if (!canCollapseSubFilters()) return
        val maxCollapse = b.artlistSubFilters.height.toFloat()
        if (maxCollapse <= 0f) return
        if (dy != 0) lastScrollDy = dy
        if (recyclerView.scrollState == RecyclerView.SCROLL_STATE_DRAGGING) {
            subFilterCollapseAnimator?.cancel()
            subFilterCollapseAnimator = null
        }

        val firstChild = recyclerView.getChildAt(0)
        val firstPos = if (firstChild != null) recyclerView.getChildAdapterPosition(firstChild) else 0
        val scrolledFromTop = when {
            firstChild == null -> 0f
            firstPos > 0 -> Float.MAX_VALUE
            else -> (recyclerView.paddingTop - firstChild.top).coerceAtLeast(0).toFloat()
        }
        val cap = minOf(maxCollapse, scrolledFromTop)
        val next = (subFilterCollapsePx + dy).coerceIn(0f, cap)
        if (next != subFilterCollapsePx) {
            subFilterCollapsePx = next
            applySubFilterCollapse()
        }
    }

    private fun snapSubFilterCollapse(recyclerView: RecyclerView) {
        val b = chromeBinding ?: return
        if (!canCollapseSubFilters()) return
        val maxCollapse = b.artlistSubFilters.height.toFloat()
        if (maxCollapse <= 0f || subFilterCollapsePx <= 0f || subFilterCollapsePx >= maxCollapse) return
        val target = when {
            !recyclerView.canScrollVertically(-1) -> 0f
            lastScrollDy > 0 && subFilterCollapsePx >= maxCollapse * 0.35f && recyclerView.canScrollVertically(1) -> maxCollapse
            lastScrollDy < 0 && subFilterCollapsePx <= maxCollapse * 0.65f -> 0f
            subFilterCollapsePx >= maxCollapse * 0.5f && recyclerView.canScrollVertically(1) -> maxCollapse
            else -> 0f
        }
        animateSubFilterCollapseTo(target)
    }

    private fun resetSubFilterCollapse(animate: Boolean) {
        if (animate && motionEnabled() && subFilterCollapsePx > 0f) {
            animateSubFilterCollapseTo(0f)
        } else {
            subFilterCollapseAnimator?.cancel()
            subFilterCollapseAnimator = null
            subFilterCollapsePx = 0f
            applySubFilterCollapse()
        }
    }

    private fun animateSubFilterCollapseTo(target: Float) {
        subFilterCollapseAnimator?.cancel()
        subFilterCollapseAnimator = null
        if (!motionEnabled()) {
            subFilterCollapsePx = target
            applySubFilterCollapse()
            return
        }
        val start = subFilterCollapsePx
        if (start == target) return
        subFilterCollapseAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = 180L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                subFilterCollapsePx = anim.animatedValue as Float
                applySubFilterCollapse()
            }
            start()
        }
    }

    private fun applySubFilterCollapse() {
        if (searchTransition?.isActive == true) return
        val b = chromeBinding ?: return
        val sub = b.artlistSubFilters
        val row = subFilterRow
        val h = sub.height
        if (!sub.isVisible || h <= 0) {
            sub.translationY = 0f
            sub.alpha = 1f
            sub.clipBounds = null
            row?.visibility = View.VISIBLE
            b.topScrollEdge.visualAnchorHeightPx = -1
            return
        }
        val offset = subFilterCollapsePx.coerceIn(0f, h.toFloat())
        val progress = (offset / h.toFloat()).coerceIn(0f, 1f)
        sub.translationY = -offset
        sub.alpha = (1f - progress * 1.15f).coerceIn(0f, 1f)
        if (offset <= 0.5f) {
            sub.clipBounds = null
            row?.visibility = View.VISIBLE
            b.topScrollEdge.visualAnchorHeightPx = -1
        } else {
            val clipTop = offset.toInt().coerceIn(0, h)
            subFilterClipRect.set(0, clipTop, sub.width, h)
            sub.clipBounds = subFilterClipRect
            row?.visibility = if (progress >= 0.98f) View.INVISIBLE else View.VISIBLE
            val baseChrome = topChromeHeightPx.takeIf { it > 0 } ?: b.topChromeContainer.height
            b.topScrollEdge.visualAnchorHeightPx = (baseChrome - clipTop).coerceAtLeast(0)
        }
    }

    private fun applyPersonalFilter(rating: String, groupId: Long?) {
        val changed = model.ratingFilter.value != rating || model.selectedGroupId.value != groupId
        model.setRatingFilter(rating)
        model.setSelectedGroupId(groupId)
        if (changed) {
            refreshWithReset()
        }
    }

    private fun resetFiltersAndRefresh() {
        model.resetListFilters()
        rebuildSubFilters()
        refreshWithReset()
    }

    private fun refreshWithReset() {
        dockHiddenByScroll = false
        feedViewModel.mutateItems { emptyList() }
        feedViewModel.refresh()
    }

    private fun openGroupManager() {
        if (model.busy.value) return
        groupManagerSheet?.dismiss()
        val manager = ArtlistGroupManagerSheet(
            context = requireContext(),
            onCreateGroup = { name, isNsfw, onDone, onError ->
                model.createGroup(name, isNsfw, onDone = { onDone() }, onError = onError)
            },
            onCreateStarterGroups = { sfwName, nsfwName, onDone, onError ->
                model.createStarterGroups(sfwName, nsfwName, onDone = onDone, onError = onError)
            },
            onUpdateGroup = { groupId, name, isNsfw, onDone, onError ->
                model.updateGroup(groupId, name, isNsfw, onDone = { onDone() }, onError = onError)
            },
            onDeleteGroup = { groupId, onDone, onError ->
                model.deleteGroup(groupId, onDone = onDone, onError = onError)
            },
        )
        groupManagerSheet = manager
        model.loadGroups(force = true)
        manager.show(model.groups.value.groups)
    }

    private fun openQuickAssignGroup(list: Artlist) {
        if (model.busy.value) return
        groupAssignSheet?.dismiss()
        model.loadGroups(force = model.groups.value.groups.isEmpty())
        groupAssignSheet = showArtlistGroupAssignSheet(
            context = requireContext(),
            targetList = list,
            currentGroupId = list.groupId,
            groups = model.groups.value.groups,
            onSelectGroup = { picked ->
                model.assignGroupInList(list, picked?.id)
            },
            onCreateGroup = { name, isNsfw, onCreated, onError ->
                model.createGroup(name, isNsfw, onDone = onCreated, onError = onError)
            },
        )
    }

    private fun syncGlassQuality() {
        val b = chromeBinding ?: return
        val settings = if (::settingsProvider.isInitialized) settingsProvider.current() else null
        val quality = WitLiquidGlassQuality.fromOrdinal(settings?.liquidGlassQuality ?: 0)
        b.artlistGlassRoot.quality = quality
        b.topScrollEdge.quality = quality
        b.topScrollEdge.tone = WitLiquidGlassView.Tone.THEME
    }

    private fun updateScrollHairline(listView: RecyclerView) {
        val b = chromeBinding ?: return
        val firstChild = listView.getChildAt(0)
        val firstPos = if (firstChild != null) listView.getChildAdapterPosition(firstChild) else 0
        val scrolledPx = when {
            firstChild == null -> 0
            firstPos > 0 -> requireContext().dp(32)
            else -> (listView.paddingTop - firstChild.top).coerceAtLeast(0)
        }
        val span = requireContext().dp(24).coerceAtLeast(1).toFloat()
        val t = (scrolledPx / span).coerceIn(0f, 1f)
        b.topScrollEdge.hairlineAlpha = REST_HAIRLINE_ALPHA + (1f - REST_HAIRLINE_ALPHA) * t
    }

    private fun updateListBottomPadding() {
        val b = chromeBinding ?: return
        val listView = view?.let { feedBinding.feedListView } ?: return
        val ctx = requireContext()
        val desiredBottom = if (model.picking) {
            val barHeight = b.artlistActions.height.takeIf { it > 0 } ?: (navigationBarInset + ctx.dp(76))
            barHeight + ctx.dp(8)
        } else {
            navigationBarInset + ctx.dp(92)
        }
        if (listView.paddingBottom != desiredBottom) {
            listView.updatePadding(bottom = desiredBottom)
        }
    }

    private fun updateSearchPanelPadding() {
        val b = chromeBinding ?: return
        val ctx = context ?: return
        val headerH = b.topHeaderHost.height.takeIf { it > 0 } ?: ctx.dp(52)
        val headerChromeH = b.topChromeContainer.paddingTop + headerH
        val topPad = headerChromeH + ctx.dp(4)
        val bottomPad = navigationBarInset + ctx.dp(24)
        if (b.artlistSearchPanel.paddingTop != topPad || b.artlistSearchPanel.paddingBottom != bottomPad) {
            b.artlistSearchPanel.updatePadding(top = topPad, bottom = bottomPad)
        }
    }

    private fun scheduleChromeLayoutSync(rootView: View) {
        if (pendingLayoutSync != null) return
        val task = Runnable {
            pendingLayoutSync = null
            syncChromeLayoutMetrics()
        }
        pendingLayoutSync = task
        rootView.post(task)
    }

    private fun syncChromeLayoutMetrics() {
        val b = chromeBinding ?: return
        val root = view ?: return
        val ctx = context ?: return

        val transitioning = searchTransition?.isActive == true
        val chromeH = b.topChromeContainer.height.coerceAtLeast(0)
        if (!transitioning && chromeH > 0) {
            val landingOverlay = showingSearchLandingPanel()
            val chromeChanged = chromeH != topChromeHeightPx
            if (chromeChanged) {
                topChromeHeightPx = chromeH
                // Keep WitScrollEdgeBlurView's allocated blur height intact while the opaque Search
                // Landing panel covers it, preventing an extra FBO reallocation & layout pass on exit.
                if (!landingOverlay || chromeH > b.topScrollEdge.anchorHeightPx) {
                    b.topScrollEdge.anchorHeightPx = chromeH
                }
                applySubFilterCollapse()
                updateSearchPanelPadding()
            }
            if (!landingOverlay && chromeH != appliedFeedTopInsetChromePx) {
                appliedFeedTopInsetChromePx = chromeH
                setTopContentInset(chromeH + ctx.dp(4))
                updateStateContainerPadding()
            }
        }

        val w = root.width
        if (w > 0) {
            val maxCol = ctx.dp(720)
            val targetWidth = if (w > maxCol) maxCol else ViewGroup.LayoutParams.MATCH_PARENT
            if (b.topHeaderHost.layoutParams.width != targetWidth) {
                b.topHeaderHost.updateLayoutParams { width = targetWidth }
            }
            if (b.artlistPickerBannerHost.layoutParams.width != targetWidth) {
                b.artlistPickerBannerHost.updateLayoutParams { width = targetWidth }
            }
            if (b.artlistActionsInner.layoutParams.width != targetWidth) {
                b.artlistActionsInner.updateLayoutParams { width = targetWidth }
            }
            if (b.artlistSearchPanelInner.layoutParams.width != targetWidth) {
                b.artlistSearchPanelInner.updateLayoutParams { width = targetWidth }
            }
            subFilterRow?.let { row ->
                if (row.layoutParams.width != targetWidth) {
                    row.updateLayoutParams { width = targetWidth }
                }
            }
            val capped = minOf(w, maxCol)
            if (!model.picking && !transitioning) {
                val searchAvail = b.topSearchContainer.width
                if (searchAvail > 0) {
                    val showHint = searchAvail >= ctx.dp(112)
                    if (b.topSearchHint.isVisible != showHint) {
                        b.topSearchHint.isVisible = showHint
                        b.topSearchPill.updateLayoutParams<FrameLayout.LayoutParams> {
                            width = if (showHint) ViewGroup.LayoutParams.MATCH_PARENT else ctx.dp(36)
                            gravity = if (showHint) Gravity.CENTER_VERTICAL else Gravity.CENTER_VERTICAL or Gravity.END
                        }
                        b.topSearchPill.gravity = if (showHint) Gravity.CENTER_VERTICAL else Gravity.CENTER
                        val padH = if (showHint) ctx.dp(12) else 0
                        b.topSearchPill.setPadding(padH, 0, padH, 0)
                    }
                }
            }
            val edgeMargin = (w - capped) / 2 + ctx.dp(16)
            val dockLp = b.createDockGlass.layoutParams as FrameLayout.LayoutParams
            if (dockLp.marginEnd != edgeMargin) {
                dockLp.marginEnd = edgeMargin
                b.createDockGlass.layoutParams = dockLp
            }
        }

        if (model.picking) {
            val limit = root.height / 3
            if (limit > 0 && b.artlistPickerHint.maxHeight != limit) {
                b.artlistPickerHint.maxHeight = limit
            }
            updateListBottomPadding()
            updateStateContainerPadding()
        }

        updateScrollHairline(feedBinding.feedListView)
    }

    private fun updateStateContainerPadding() {
        val b = chromeBinding ?: return
        val stateBox = view?.let { feedBinding.feedStateContainer } ?: return
        val bottomInset = if (model.picking) {
            b.artlistActions.height.takeIf { it > 0 } ?: (navigationBarInset + requireContext().dp(76))
        } else {
            navigationBarInset
        }
        if (stateBox.paddingTop != topChromeHeightPx || stateBox.paddingBottom != bottomInset) {
            stateBox.updatePadding(top = topChromeHeightPx, bottom = bottomInset)
        }
    }

    private fun shouldShowCreateDockInBrowse(state: FeedUiState = feedViewModel.uiState.value): Boolean {
        if (model.picking) return false
        val emptyHasCreateCta = state.showEmptyState && model.scope != "saved" && !model.hasActiveListFilter()
        return !dockHiddenByScroll && !state.showFullscreenLoading && !state.showFullscreenError && !emptyHasCreateCta
    }

    private fun willBrowseShowSubFilters(): Boolean {
        if (model.picking) return false
        val scope = model.scope
        val allowR18 = ArtlistRepository.r18 > 0
        val signedIn = SessionManager.loggedInUid > 0L
        val groupsPayload = model.groups.value
        val rating = model.ratingFilter.value
        return when (scope) {
            "mine", "saved" -> {
                val hasCustomGroups = signedIn && groupsPayload.groups.isNotEmpty()
                val showRating = allowR18 ||
                    groupsPayload.nsfwCount > 0 ||
                    groupsPayload.groups.any { it.isNsfw } ||
                    rating != "all"
                hasCustomGroups || showRating || signedIn
            }
            "all" -> true
            "recommended" -> allowR18
            else -> false
        }
    }

    private fun updateCreateDockVisibility(state: FeedUiState = feedViewModel.uiState.value) {
        val dock = chromeBinding?.createDockGlass ?: return
        val transition = searchTransition
        if (transition != null && transition.isActive) {
            // Defer dock animation to the shared search transition controller while in flight.
            transition.updateDockBrowseEligibility(shouldShowCreateDockInBrowse(state))
            return
        }
        if (model.picking || model.searchActive.value) {
            dock.animate().cancel()
            dock.isVisible = false
            dockShown = false
            return
        }
        // Avoid duplicating the primary "Create artlist" CTA when the empty state already displays it.
        val show = shouldShowCreateDockInBrowse(state)
        if (show == dockShown && dock.isVisible == show) return
        dockShown = show
        dock.animate().cancel()
        if (!motionEnabled()) {
            dock.alpha = if (show) 1f else 0f
            dock.translationY = 0f
            dock.scaleX = 1f
            dock.scaleY = 1f
            dock.isVisible = show
            return
        }
        val offset = requireContext().dpF(24f)
        if (show) {
            if (!dock.isVisible) {
                dock.alpha = 0f
                dock.translationY = offset
                dock.scaleX = 0.94f
                dock.scaleY = 0.94f
                dock.isVisible = true
            }
            dock.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(200).start()
        } else {
            dock.animate().alpha(0f).translationY(offset).scaleX(0.94f).scaleY(0.94f).setDuration(180)
                .withEndAction { if (!dockShown) dock.isVisible = false }
                .start()
        }
    }

    private fun selectScope(scope: String) {
        if (scope == model.scope) return
        dismissActiveDropdownMenu(animated = false)
        resetSubFilterCollapse(animate = false)
        val wasPersonal = model.scope == "mine" || model.scope == "saved"
        val isPersonal = scope == "mine" || scope == "saved"
        model.scope = scope
        model.setSelectedGroupId(null)
        if (wasPersonal != isPersonal || (ArtlistRepository.r18 <= 0 && model.ratingFilter.value != "all")) {
            model.setRatingFilter("all")
        }
        if (scope != "all" && model.sortOrder.value != "recent") {
            model.setSortOrder("recent")
        }
        dockHiddenByScroll = false
        scopeTabBar?.select(scopes.indexOf(scope), animate = true)
        if (shouldLoadGroupsForCurrentMode()) {
            model.loadGroups(force = true)
        }
        rebuildSubFilters()
        feedViewModel.mutateItems { emptyList() }
        feedViewModel.refresh()
        updateCreateDockVisibility()
    }

    private fun showKeyboard(target: View) {
        cancelPendingKeyboardShow(target)
        target.requestFocus()
        val task = Runnable {
            pendingShowKeyboard = null
            if (!isAdded || !target.isShown || !model.searchActive.value) return@Runnable
            val imm = context?.getSystemService(InputMethodManager::class.java)
            imm?.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
        }
        pendingShowKeyboard = task
        target.post(task)
    }

    private fun hideKeyboard(target: View) {
        cancelPendingKeyboardShow(target)
        target.clearFocus()
        val imm = context?.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(target.windowToken, 0)
    }

    private fun cancelPendingKeyboardShow(target: View?) {
        pendingShowKeyboard?.let { task ->
            target?.removeCallbacks(task)
            view?.removeCallbacks(task)
        }
        pendingShowKeyboard = null
    }

    private fun openUserProfile(uid: Long) {
        if (uid <= 0L) return
        startActivity(Intent(requireContext(), UActivity::class.java).putExtra(Params.USER_ID, uid))
    }

    private fun confirmBatchAdd(list: Artlist) {
        WitDialog.MessageDialogBuilder(requireContext())
            .setTitle(R.string.artlist_add)
            .setMessage(getString(R.string.artlist_bulk_confirm, list.name) + "\n\n" + getString(R.string.artlist_public_hint))
            .addAction(R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .addAction(0, R.string.artlist_add, WitDialogAction.ACTION_PROP_POSITIVE) { dialog, _ ->
                dialog.dismiss()
                if (isAdded) model.addTo(list)
            }.show()
    }

    private fun create() {
        if (!model.busy.value) {
            ArtlistNavigation.edit(requireContext(), work = model.work, returnToPicker = model.batchPicking)
        }
    }

    override fun onDestroyView() {
        cancelPendingKeyboardShow(chromeBinding?.searchInputEdit)
        searchTransition?.destroy()
        searchTransition = null
        searchDebounceJob?.cancel()
        searchDebounceJob = null
        searchBackCallback?.remove()
        searchBackCallback = null
        preSearchBrowseSnapshot = null
        searchExecutedSinceEnter = false
        dismissActiveDropdownMenu(animated = false)
        subFilterCollapseAnimator?.cancel()
        subFilterCollapseAnimator = null
        subFilterCollapsePx = 0f
        lastScrollDy = 0
        groupManagerSheet?.dismiss()
        groupManagerSheet = null
        groupAssignSheet?.dismiss()
        groupAssignSheet = null
        pendingLayoutSync?.let { view?.removeCallbacks(it) }
        pendingLayoutSync = null
        scopeTabBar = null
        subFilterRow = null
        subFilterStartHost = null
        subFilterEndHost = null
        subFilterLayoutKey = null
        activeRatingSegment = null
        activeSortTrigger = null
        activeRatingTrigger = null
        activeSearchCountView = null
        personalGroupsStrip = null
        chromeBinding = null
        topChromeHeightPx = 0
        appliedFeedTopInsetChromePx = 0
        dockShown = false
        dockHiddenByScroll = false
        super.onDestroyView()
    }

    companion object {
        private const val DOCK_SCROLL_SLOP_PX = 8
        private const val REST_HAIRLINE_ALPHA = 0.35f
        private const val SEARCH_DEBOUNCE_MS = 320L
    }
}
