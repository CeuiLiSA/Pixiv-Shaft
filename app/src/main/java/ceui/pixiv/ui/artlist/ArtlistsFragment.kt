package ceui.pixiv.ui.artlist

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.text.method.ScrollingMovementMethod
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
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
import ceui.pixiv.ui.notification.CommunityBellActionView
import ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable
import ceui.pixiv.ui.v3.V3FilterPillBar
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
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.setTextWithIcon
import ceui.pixiv.witstudio.theme.v3Font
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

    private val model: ArtlistModel by viewModels()
    override val feedViewModel by feedViewModels<String>(autoLoad = false) { model.lists }

    private var chromeBinding: FragmentArtlistsBinding? = null
    private var filters: V3FilterPillBar? = null
    private var subFilterScroll: HorizontalScrollView? = null
    private var subFilterStrip: LinearLayout? = null
    private var groupManagerSheet: ArtlistGroupManagerSheet? = null
    private var groupAssignSheet: ArtlistGroupAssignSheet? = null
    private var searchDebounceJob: Job? = null
    private var searchBackCallback: OnBackPressedCallback? = null
    private var suppressSearchTextEvent = false
    private var searchResultsVisible = false
    private val scopes = listOf("all", "recommended", "mine", "saved")
    private val accentCache = LruCache<String, Int>(96)

    private var navigationBarInset = 0
    private var topChromeHeightPx = 0
    private var dockHiddenByScroll = false
    private var dockShown = false
    private var pendingLayoutSync: Runnable? = null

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
                val longClick: (() -> Unit)? = if (canOrganize) {
                    { openQuickAssignGroup(item) }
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

        // Top navigation header (frosted circular back pill + editorial title + search pill + optional bell pill)
        val pillFill = V3Palette.withAlpha(palette.cardFill, 0.88f)
        val fgColor = ctx.color(R.color.v3_text_1)
        b.navBackPill.background = shape(ctx.dpF(999f), pillFill, palette.cardHairline, ctx.hairlinePx())
        b.navBackIcon.imageTintList = ColorStateList.valueOf(fgColor)
        b.navBackContainer.pressScale(0.92f)
        b.navBackContainer.setOnClickListener { v ->
            WitHaptics.tick(v)
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }
        b.topBarTitle.text = getString(if (picking) R.string.artlist_add else R.string.artlist_title)

        // Search trigger button & expanded glass search capsule (browse mode only)
        b.topSearchContainer.isVisible = !picking
        if (!picking) {
            b.topSearchPill.background = shape(ctx.dpF(999f), pillFill, palette.cardHairline, ctx.hairlinePx())
            b.topSearchIcon.imageTintList = ColorStateList.valueOf(fgColor)
            b.topSearchContainer.pressScale(0.92f)
            b.topSearchContainer.setOnClickListener { v ->
                WitHaptics.tick(v)
                enterSearchMode(focusKeyboard = true)
            }
            setupSearchBar(b, palette)
        }

        val bellAction = if (!picking && !BuildConfig.IS_LITE) {
            CommunityBellActionView(ctx).also { bell ->
                bell.applyFrostedPillStyle(fgColor, pillFill, palette.cardHairline, ctx.hairlinePx())
                b.topBellHost.isVisible = true
                b.topBellHost.removeAllViews()
                b.topBellHost.addView(bell, FrameLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
            }
        } else {
            b.topBellHost.isVisible = false
            null
        }

        // Scope pill bar (browse) vs sleek V3 status banner (picker)
        b.artlistFilters.isVisible = !picking
        b.artlistPickerBannerHost.isVisible = picking
        if (!picking) {
            filters = V3FilterPillBar(
                context = ctx,
                labels = listOf(
                    R.string.artlist_explore,
                    R.string.artlist_recommended,
                    R.string.artlist_created,
                    R.string.artlist_saved,
                ).map(::getString),
                showDivider = false,
            ) { selectScope(scopes[it]) }.also {
                b.artlistFilters.removeAllViews()
                b.artlistFilters.addView(it, FrameLayout.LayoutParams(-1, -2))
                it.select(scopes.indexOf(model.scope))
            }
        } else {
            b.artlistPickerBanner.background = shape(ctx.dpF(16f), palette.alpha08, palette.cardHairline, ctx.hairlinePx())
            b.artlistPickerHint.apply {
                typeface = ctx.v3Font(400)
                lineHeightRatio(1.48f)
                movementMethod = ScrollingMovementMethod.getInstance()
                isVerticalScrollBarEnabled = true
            }
            b.artlistBatchProgressBar.progressTintList = ColorStateList.valueOf(palette.primary)
            b.artlistBatchProgressBar.progressBackgroundTintList = ColorStateList.valueOf(palette.alpha15)
        }

        // Contextual sub-filter & personal group rail
        val strip = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val scroller = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(ctx.dp(16), 0, ctx.dp(16), ctx.dp(4))
            addView(strip, FrameLayout.LayoutParams(-2, -2))
        }
        subFilterStrip = strip
        subFilterScroll = scroller
        b.artlistSubFilters.removeAllViews()
        b.artlistSubFilters.addView(scroller, FrameLayout.LayoutParams(-1, -2))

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

        // Back button cleanly exits search mode before leaving the screen.
        val backCb = object : OnBackPressedCallback(model.searchActive.value) {
            override fun handleOnBackPressed() {
                exitSearchMode()
            }
        }
        searchBackCallback = backCb
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCb)

        syncGlassQuality()
        styleStateViews()

        val listView = feedBinding.feedListView
        listView.itemAnimator = null
        listView.clipToPadding = false

        b.topScrollEdge.hairlineAlpha = REST_HAIRLINE_ALPHA
        listView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                updateScrollHairline(recyclerView)
                if (!picking) {
                    when {
                        !recyclerView.canScrollVertically(-1) -> dockHiddenByScroll = false
                        dy > DOCK_SCROLL_SLOP_PX -> dockHiddenByScroll = true
                        dy < -DOCK_SCROLL_SLOP_PX -> dockHiddenByScroll = false
                    }
                    updateCreateDockVisibility()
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
        b.searchInputPill.background = shape(
            ctx.dpF(999f),
            palette.alpha08,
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
            b.searchClearBtn.isVisible = text.isNotEmpty()
            model.setSearchQuery(text)
            searchDebounceJob?.cancel()
            val trimmed = text.trim()
            if (trimmed.isEmpty()) {
                searchResultsVisible = false
                syncSearchLandingVisibility()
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
                    syncSearchLandingVisibility()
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
        if (model.picking) return
        searchResultsVisible = model.searchQuery.value.isNotBlank()
        model.setSearchActive(true)
        syncSearchChrome(focusKeyboard = focusKeyboard)
        rebuildSubFilters()
        updateCreateDockVisibility()
    }

    private fun exitSearchMode() {
        val b = chromeBinding ?: return
        searchDebounceJob?.cancel()
        searchResultsVisible = false
        hideKeyboard(b.searchInputEdit)
        model.setSearchActive(false)
        suppressSearchTextEvent = true
        b.searchInputEdit.setText("")
        suppressSearchTextEvent = false
        syncSearchChrome(focusKeyboard = false)
        rebuildSubFilters()
        if (shouldLoadGroupsForCurrentMode()) {
            model.loadGroups()
        }
        feedViewModel.mutateItems { emptyList() }
        feedViewModel.refresh()
        updateCreateDockVisibility()
    }

    private fun clearSearchInput() {
        val b = chromeBinding ?: return
        searchDebounceJob?.cancel()
        searchResultsVisible = false
        model.setSearchQuery("")
        suppressSearchTextEvent = true
        b.searchInputEdit.setText("")
        suppressSearchTextEvent = false
        b.searchClearBtn.isVisible = false
        syncSearchLandingVisibility()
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
        b.searchClearBtn.isVisible = true
        hideKeyboard(b.searchInputEdit)
        syncSearchLandingVisibility()
        rebuildSubFilters()
        triggerSearchRefresh()
    }

    private fun triggerSearchRefresh() {
        searchResultsVisible = model.searchActive.value && model.searchQuery.value.isNotBlank()
        syncSearchLandingVisibility()
        dockHiddenByScroll = false
        feedViewModel.mutateItems { emptyList() }
        feedViewModel.refresh()
    }

    private fun syncSearchChrome(focusKeyboard: Boolean) {
        val b = chromeBinding ?: return
        val searching = model.searchActive.value && !model.picking
        searchBackCallback?.isEnabled = searching
        b.topHeaderRow.isVisible = !searching
        b.topSearchBarRow.isVisible = searching
        b.artlistFilters.isVisible = !model.picking && !searching

        if (searching) {
            val currentQ = model.searchQuery.value
            if (b.searchInputEdit.text?.toString().orEmpty() != currentQ) {
                suppressSearchTextEvent = true
                b.searchInputEdit.setText(currentQ)
                b.searchInputEdit.setSelection(currentQ.length)
                suppressSearchTextEvent = false
            }
            b.searchClearBtn.isVisible = currentQ.isNotEmpty()
            if (focusKeyboard) {
                showKeyboard(b.searchInputEdit)
            }
        }
        syncSearchLandingVisibility()
        view?.let(::scheduleChromeLayoutSync)
    }

    private fun showingSearchLandingPanel(): Boolean =
        model.searchActive.value && !model.picking && (model.searchQuery.value.isBlank() || !searchResultsVisible)

    private fun syncSearchLandingVisibility() {
        val b = chromeBinding ?: return
        val showLanding = showingSearchLandingPanel()
        b.artlistSearchPanel.isVisible = showLanding
        if (showLanding) {
            populateSearchLandingPanel()
            updateSearchPanelPadding()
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
        val strip = subFilterStrip ?: return
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        strip.removeAllViews()

        val searching = model.searchActive.value && !model.picking
        val picking = model.picking
        val scope = model.scope
        val allowR18 = ArtlistRepository.r18 > 0
        val personalMode = !searching && (picking || scope == "mine" || scope == "saved")
        val rating = model.ratingFilter.value
        val sort = model.sortOrder.value
        val selectedGid = model.selectedGroupId.value
        val groupsPayload = model.groups.value

        fun addChip(
            text: CharSequence,
            selected: Boolean,
            roseAccent: Boolean = false,
            iconRes: Int? = null,
            clickable: Boolean = true,
            onClick: (() -> Unit)? = null,
        ) {
            val fg = when {
                selected && roseAccent -> ArtlistRoseAccent.textColor(palette)
                selected -> palette.textAccent
                roseAccent -> ArtlistRoseAccent.textColor(palette)
                else -> ctx.color(R.color.v3_text_2)
            }
            val fill = when {
                selected && roseAccent -> ArtlistRoseAccent.badgeFill(palette)
                selected -> palette.alpha20
                else -> palette.alpha08
            }
            val stroke = when {
                selected && roseAccent -> ArtlistRoseAccent.badgeStroke(palette)
                selected -> palette.alpha30
                roseAccent -> ArtlistRoseAccent.badgeStroke(palette)
                else -> palette.alpha15
            }
            val chip = ctx.label(text, 12.5f, if (selected) 700 else 500, fg).apply {
                fontFeatureSettings = "tnum"
                gravity = Gravity.CENTER
                isSingleLine = true
                minHeight = ctx.dp(44)
                setPadding(ctx.dp(12), ctx.dp(5), ctx.dp(12), ctx.dp(5))
                val pillBg = shape(ctx.dpF(999f), fill, stroke, ctx.hairlinePx())
                background = ZeroPaddingInsetDrawable(
                    if (clickable) ctx.ripple(pillBg, shape(ctx.dpF(999f), Color.WHITE)) else pillBg,
                    0,
                    ctx.dp(6),
                    0,
                    ctx.dp(6),
                )
                if (iconRes != null) {
                    ContextCompat.getDrawable(ctx, iconRes)?.mutate()?.let { icon ->
                        icon.setTint(fg)
                        icon.setBounds(0, 0, ctx.dp(14), ctx.dp(14))
                        setCompoundDrawablesRelative(icon, null, null, null)
                        compoundDrawablePadding = ctx.dp(4)
                    }
                }
                isClickable = clickable
                isFocusable = clickable
                if (clickable) {
                    pressScale(0.95f)
                    setOnClickListener { v ->
                        WitHaptics.selection(v)
                        onClick?.invoke()
                    }
                }
            }
            strip.addView(
                chip,
                LinearLayout.LayoutParams(-2, -2).apply {
                    if (strip.childCount > 0) marginStart = ctx.dp(7)
                },
            )
        }

        fun addThinSeparator() {
            if (strip.childCount == 0) return
            val sep = View(ctx).apply {
                setBackgroundColor(palette.cardHairline)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            strip.addView(
                sep,
                LinearLayout.LayoutParams(ctx.dp(1).coerceAtLeast(1), ctx.dp(16)).apply {
                    marginStart = ctx.dp(8)
                    marginEnd = ctx.dp(1)
                },
            )
        }

        if (searching) {
            if (model.searchQuery.value.isBlank()) {
                b.artlistSubFilters.isVisible = false
                view?.let(::scheduleChromeLayoutSync)
                return
            }
            model.searchTotalCount.value?.let { total ->
                addChip(
                    text = getString(R.string.artlist_search_result_count, total),
                    selected = false,
                    clickable = false,
                )
                addThinSeparator()
            }
            val effectiveSort = sort.takeIf { it in listOf("relevance", "popular", "recent", "updated") } ?: "relevance"
            listOf(
                "relevance" to R.string.artlist_sort_relevance,
                "popular" to R.string.artlist_sort_popular,
                "recent" to R.string.artlist_sort_recent,
                "updated" to R.string.artlist_sort_updated,
            ).forEach { (key, res) ->
                addChip(getString(res), selected = effectiveSort == key) {
                    if (model.sortOrder.value != key) {
                        model.setSortOrder(key)
                        triggerSearchRefresh()
                    }
                }
            }
            if (allowR18) {
                addThinSeparator()
                listOf(
                    Triple("all", R.string.artlist_rating_all, false),
                    Triple("sfw", R.string.artlist_rating_sfw, false),
                    Triple("nsfw", R.string.artlist_rating_nsfw, true),
                ).forEach { (key, res, rose) ->
                    addChip(getString(res), selected = rating == key, roseAccent = rose) {
                        if (model.ratingFilter.value != key) {
                            model.setRatingFilter(key)
                            triggerSearchRefresh()
                        }
                    }
                }
            }
        } else if (personalMode) {
            val signedIn = SessionManager.loggedInUid > 0L
            // 1. SFW / NSFW rating pills (instant separation even before creating custom groups)
            if (allowR18 || groupsPayload.nsfwCount > 0 || groupsPayload.groups.any { it.isNsfw } || rating != "all") {
                addChip(getString(R.string.artlist_rating_all), selected = rating == "all" && selectedGid == null) {
                    applyPersonalFilter(rating = "all", groupId = null)
                }
                addChip(getString(R.string.artlist_rating_sfw), selected = rating == "sfw") {
                    applyPersonalFilter(rating = if (rating == "sfw") "all" else "sfw", groupId = null)
                }
                addChip(getString(R.string.artlist_rating_nsfw), selected = rating == "nsfw", roseAccent = true) {
                    applyPersonalFilter(rating = if (rating == "nsfw") "all" else "nsfw", groupId = null)
                }
            }
            // 2. Personal custom groups
            if (signedIn && groupsPayload.groups.isNotEmpty()) {
                addThinSeparator()
                groupsPayload.groups.forEach { group ->
                    val labelText = if (group.artlistCount > 0) "${group.name} · ${group.artlistCount}" else group.name
                    addChip(
                        text = labelText,
                        selected = selectedGid == group.id,
                        roseAccent = group.isNsfw,
                        iconRes = R.drawable.ic_local_folder,
                    ) {
                        val nextGroup = if (selectedGid == group.id) null else group.id
                        applyPersonalFilter(rating = "all", groupId = nextGroup)
                    }
                }
                if (groupsPayload.ungroupedCount > 0 || selectedGid == 0L) {
                    val ungroupedLabel = if (groupsPayload.ungroupedCount > 0) {
                        "${getString(R.string.artlist_group_ungrouped)} · ${groupsPayload.ungroupedCount}"
                    } else {
                        getString(R.string.artlist_group_ungrouped)
                    }
                    addChip(
                        text = ungroupedLabel,
                        selected = selectedGid == 0L,
                    ) {
                        val nextGroup = if (selectedGid == 0L) null else 0L
                        applyPersonalFilter(rating = "all", groupId = nextGroup)
                    }
                }
            }
            // 3. Manage groups button
            if (signedIn) {
                addThinSeparator()
                addChip(
                    text = getString(R.string.artlist_group_manage_short),
                    selected = false,
                    iconRes = R.drawable.ic_local_folder,
                ) {
                    openGroupManager()
                }
            }
        } else if (scope == "all") {
            if (allowR18) {
                listOf(
                    Triple("all", R.string.artlist_rating_all, false),
                    Triple("sfw", R.string.artlist_rating_sfw, false),
                    Triple("nsfw", R.string.artlist_rating_nsfw, true),
                ).forEach { (key, res, rose) ->
                    addChip(getString(res), selected = rating == key, roseAccent = rose) {
                        if (model.ratingFilter.value != key) {
                            model.setRatingFilter(key)
                            refreshWithReset()
                        }
                    }
                }
                addThinSeparator()
            }
            val effectiveSort = sort.takeIf { it in listOf("recent", "popular", "updated") } ?: "recent"
            listOf(
                "recent" to R.string.artlist_sort_recent,
                "popular" to R.string.artlist_sort_popular,
                "updated" to R.string.artlist_sort_updated,
            ).forEach { (key, res) ->
                addChip(getString(res), selected = effectiveSort == key) {
                    if (model.sortOrder.value != key) {
                        model.setSortOrder(key)
                        refreshWithReset()
                    }
                }
            }
        } else if (scope == "recommended" && allowR18) {
            listOf(
                Triple("all", R.string.artlist_rating_all, false),
                Triple("sfw", R.string.artlist_rating_sfw, false),
                Triple("nsfw", R.string.artlist_rating_nsfw, true),
            ).forEach { (key, res, rose) ->
                addChip(getString(res), selected = rating == key, roseAccent = rose) {
                    if (model.ratingFilter.value != key) {
                        model.setRatingFilter(key)
                        refreshWithReset()
                    }
                }
            }
        }

        b.artlistSubFilters.isVisible = strip.childCount > 0
        view?.let(::scheduleChromeLayoutSync)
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

    private fun styleStateViews() {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        feedBinding.feedStateText.apply {
            typeface = ctx.v3Font(400)
            textSize = 14f
            setTextColor(ctx.color(R.color.v3_text_2))
            lineHeightRatio(1.6f)
        }
        feedBinding.feedStateAction.apply {
            typeface = ctx.v3Font(600)
            textSize = 14f
            setTextColor(palette.onPrimary)
            background = ctx.ripple(palette.pillPrimary(999f), shape(999f, Color.WHITE))
            minHeight = ctx.dp(48)
            setPadding(ctx.dp(22), ctx.dp(10), ctx.dp(22), ctx.dp(10))
            pressScale()
        }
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
        val topPad = topChromeHeightPx + requireContext().dp(4)
        val bottomPad = navigationBarInset + requireContext().dp(24)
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

        val chromeH = b.topChromeContainer.height.coerceAtLeast(0)
        if (chromeH > 0 && chromeH != topChromeHeightPx) {
            topChromeHeightPx = chromeH
            b.topScrollEdge.anchorHeightPx = chromeH
            setTopContentInset(chromeH + ctx.dp(4))
            updateStateContainerPadding()
            updateSearchPanelPadding()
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
            val edgePad = maxOf(ctx.dp(16), (w - maxCol) / 2 + ctx.dp(16))
            subFilterScroll?.let { scroller ->
                if (scroller.paddingStart != edgePad || scroller.paddingEnd != edgePad) {
                    scroller.setPaddingRelative(edgePad, 0, edgePad, ctx.dp(4))
                }
            }
            val capped = minOf(w, maxCol)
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

    private fun updateCreateDockVisibility(state: FeedUiState = feedViewModel.uiState.value) {
        val dock = chromeBinding?.createDockGlass ?: return
        if (model.picking || model.searchActive.value) {
            dock.isVisible = false
            dockShown = false
            return
        }
        // Avoid duplicating the primary "Create artlist" CTA when the empty state already displays it.
        val emptyHasCreateCta = state.showEmptyState && model.scope != "saved" && !model.hasActiveListFilter()
        val show = !dockHiddenByScroll && !state.showFullscreenLoading && !state.showFullscreenError && !emptyHasCreateCta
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

    private fun selectScope(scope: String) {
        if (scope == model.scope) return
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
        filters?.select(scopes.indexOf(scope))
        if (shouldLoadGroupsForCurrentMode()) {
            model.loadGroups(force = true)
        }
        rebuildSubFilters()
        feedViewModel.mutateItems { emptyList() }
        feedViewModel.refresh()
        updateCreateDockVisibility()
    }

    private fun showKeyboard(target: View) {
        target.requestFocus()
        target.post {
            val imm = context?.getSystemService(InputMethodManager::class.java)
            imm?.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideKeyboard(target: View) {
        target.clearFocus()
        val imm = context?.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(target.windowToken, 0)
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
        searchDebounceJob?.cancel()
        searchDebounceJob = null
        searchBackCallback?.remove()
        searchBackCallback = null
        groupManagerSheet?.dismiss()
        groupManagerSheet = null
        groupAssignSheet?.dismiss()
        groupAssignSheet = null
        pendingLayoutSync?.let { view?.removeCallbacks(it) }
        pendingLayoutSync = null
        filters = null
        subFilterScroll = null
        subFilterStrip = null
        chromeBinding = null
        topChromeHeightPx = 0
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
