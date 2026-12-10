package ceui.pixiv.ui.artlist

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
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
import ceui.pixiv.ui.v3.V3FilterPillBar
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.setTextWithIcon
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import ceui.pixiv.witstudio.widget.WitLiquidGlassView
import com.bumptech.glide.Glide
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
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
    private val scopes = listOf("all", "recommended", "mine", "saved")
    private val accentCache = LruCache<String, Int>(96)

    private var navigationBarInset = 0
    private var topChromeHeightPx = 0
    private var dockHiddenByScroll = false
    private var dockShown = false
    private var pendingLayoutSync: Runnable? = null

    override val emptyStateText: CharSequence
        get() = getString(
            if (model.scope == "saved") R.string.artlist_saved_empty else R.string.artlist_empty,
        )

    override val emptyStateAction: Pair<CharSequence, () -> Unit>
        get() = if (model.scope == "saved") {
            getString(R.string.artlist_explore) to { selectScope("all") }
        } else {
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
                cell.binding.root.bind(
                    item = item,
                    picker = picking,
                    isOwner = isOwner,
                    saveBusy = saveBusy,
                    showCuratorRow = !picking,
                    ownerAvatarUrl = if (picking) null else resolveCachedCuratorAvatar(item, viewerUid),
                    onQuickActionClick = quickAction,
                    onOwnerClick = ownerClick,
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

        // Top navigation header (frosted circular back pill + editorial title + optional bell pill)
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

        // Coalesce post-layout metric updates (scroll edge blur, top inset, 720dp tablet column,
        // and picker banner height) outside the active layout pass to avoid nested requestLayout().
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
                    feedViewModel.mutateItems { emptyList() }
                    feedViewModel.refresh()
                }
            }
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
                                    }
                                    append(getString(R.string.artlist_public_hint))
                                }
                                val hasErr = progress?.error != null
                                val danger = ctx.color(R.color.v3_danger)
                                b.artlistPickerHint.setTextColor(if (hasErr) danger else ctx.color(R.color.v3_text_2))
                                b.artlistPickerBanner.background = if (hasErr) {
                                    shape(
                                        ctx.dpF(16f),
                                        V3Palette.withAlpha(danger, 0.12f),
                                        V3Palette.withAlpha(danger, 0.34f),
                                        ctx.hairlinePx(),
                                    )
                                } else {
                                    shape(ctx.dpF(16f), palette.alpha08, palette.cardHairline, ctx.hairlinePx())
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
                    combine(ArtlistRepository.revision, model.busy) { revision, busy -> revision to busy }
                        .collect { (revision, busy) ->
                            // Each successful batch item invalidates the repository. Refresh once after
                            // the batch stops, rather than reloading the picker for every added work.
                            if (!busy && model.consumeRevisionChange(revision)) feedViewModel.refresh()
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
        }

        val w = root.width
        if (w > 0) {
            val maxCol = ctx.dp(720)
            val targetWidth = if (w > maxCol) maxCol else ViewGroup.LayoutParams.MATCH_PARENT
            if (b.topHeaderRow.layoutParams.width != targetWidth) {
                b.topHeaderRow.updateLayoutParams { width = targetWidth }
            }
            if (b.artlistPickerBannerHost.layoutParams.width != targetWidth) {
                b.artlistPickerBannerHost.updateLayoutParams { width = targetWidth }
            }
            if (b.artlistActionsInner.layoutParams.width != targetWidth) {
                b.artlistActionsInner.updateLayoutParams { width = targetWidth }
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
        // Padding on a Gravity.CENTER FrameLayout child places its inner content at the exact
        // vertical midpoint of [topChromeHeightPx .. height - bottomInset] and prevents clipping
        // beneath the frosted top chrome in compact landscape/split-screen heights.
        if (stateBox.paddingTop != topChromeHeightPx || stateBox.paddingBottom != bottomInset) {
            stateBox.updatePadding(top = topChromeHeightPx, bottom = bottomInset)
        }
    }

    private fun updateCreateDockVisibility(state: FeedUiState = feedViewModel.uiState.value) {
        val dock = chromeBinding?.createDockGlass ?: return
        if (model.picking) {
            dock.isVisible = false
            dockShown = false
            return
        }
        // Avoid duplicating the primary "Create artlist" CTA when the empty state already displays it.
        val emptyHasCreateCta = state.showEmptyState && model.scope != "saved"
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
        model.scope = scope
        dockHiddenByScroll = false
        filters?.select(scopes.indexOf(scope))
        feedViewModel.mutateItems { emptyList() }
        feedViewModel.refresh()
        updateCreateDockVisibility()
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
        pendingLayoutSync?.let { view?.removeCallbacks(it) }
        pendingLayoutSync = null
        filters = null
        chromeBinding = null
        topChromeHeightPx = 0
        dockShown = false
        dockHiddenByScroll = false
        super.onDestroyView()
    }

    companion object {
        private const val DOCK_SCROLL_SLOP_PX = 8
        private const val REST_HAIRLINE_ALPHA = 0.35f
    }
}
