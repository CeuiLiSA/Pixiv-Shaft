package ceui.pixiv.ui.artist

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asFlow
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import ceui.lisa.R
import ceui.lisa.databinding.FragmentArtistHubBinding
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.ArtistHubStatsResponse
import ceui.pixiv.shaftapi.PixshaftApi
import ceui.pixiv.ui.artlist.ARTLIST_SHEET_OVERLAP_DP
import ceui.pixiv.ui.common.observeR18FilterChanges
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.prime.CorpusAtmosphericHeroBase
import ceui.pixiv.ui.prime.CorpusHeroCoverListener
import ceui.pixiv.ui.prime.CorpusScrollablePage
import ceui.pixiv.ui.prime.CorpusStickyTabBarView
import ceui.pixiv.ui.prime.FirstPartyApiSupport
import ceui.pixiv.ui.prime.corpusMaxRestrict
import ceui.pixiv.ui.prime.styleFloatingChromeButton
import ceui.pixiv.ui.recommend.RankUpgradeSheet
import ceui.pixiv.ui.recommend.isRankPreviewGated
import ceui.pixiv.ui.recommend.showRankUpgradeSheet
import ceui.pixiv.ui.recommend.trackRankGateActionBlock
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.utils.pinHostGlide
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.google.android.flexbox.AlignItems
import com.google.android.flexbox.FlexWrap
import com.google.android.flexbox.FlexboxLayout
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import javax.inject.Provider
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

@HiltViewModel
class ArtistHubViewModel @Inject constructor(
    private val pixshaftApiProvider: Provider<PixshaftApi>,
) : ViewModel() {

    private val _viewerKey = MutableStateFlow(
        ArtistHubViewerKey(uid = SessionManager.loggedInUid, r18 = corpusMaxRestrict()),
    )
    val viewerKey: StateFlow<ArtistHubViewerKey> = _viewerKey.asStateFlow()

    private val _activeTab = MutableStateFlow(ArtistHubTab.EXPLORE)
    val activeTab: StateFlow<ArtistHubTab> = _activeTab.asStateFlow()

    private val _exploreQuery = MutableStateFlow(ArtistHubQuery())
    val exploreQuery: StateFlow<ArtistHubQuery> = _exploreQuery.asStateFlow()

    private val _requestTag = MutableStateFlow<String?>(null)
    val requestTag: StateFlow<String?> = _requestTag.asStateFlow()

    private val _requestSort = MutableStateFlow(ArtistHubSort.POPULAR)
    val requestSort: StateFlow<ArtistHubSort> = _requestSort.asStateFlow()

    private val _selectedTag = MutableStateFlow<String?>(null)
    val selectedTag: StateFlow<String?> = _selectedTag.asStateFlow()

    private val _tagRequestOnly = MutableStateFlow(false)
    val tagRequestOnly: StateFlow<Boolean> = _tagRequestOnly.asStateFlow()

    private val _archiveLens = MutableStateFlow(ArtistHubArchiveLens.PROLIFIC)
    val archiveLens: StateFlow<ArtistHubArchiveLens> = _archiveLens.asStateFlow()

    private val _selectedTool = MutableStateFlow<String?>(null)
    val selectedTool: StateFlow<String?> = _selectedTool.asStateFlow()

    private val _heroCoverUrl = MutableStateFlow<String?>(null)
    val heroCoverUrl: StateFlow<String?> = _heroCoverUrl.asStateFlow()

    private val _statsState = MutableStateFlow<ArtistHubStatsState>(ArtistHubStatsState.Loading)
    val statsState: StateFlow<ArtistHubStatsState> = _statsState.asStateFlow()

    private var statsJob: Job? = null
    private var loadedStatsR18: Int? = null
    private var initialApplied = false

    fun applyInitialArgsIfUnset(tab: ArtistHubTab, initialTag: String?, initialTool: String?) {
        if (initialApplied) return
        initialApplied = true
        _activeTab.value = tab
        if (!initialTag.isNullOrBlank()) {
            _selectedTag.value = initialTag.trim()
        }
        if (!initialTool.isNullOrBlank()) {
            _archiveLens.value = ArtistHubArchiveLens.TOOL
            _selectedTool.value = initialTool.trim()
        }
    }

    fun selectTab(tab: ArtistHubTab) {
        _activeTab.value = tab
    }

    fun updateExploreQuery(transform: (ArtistHubQuery) -> ArtistHubQuery) {
        _exploreQuery.value = transform(_exploreQuery.value)
    }

    fun resetExploreFilters() {
        _exploreQuery.value = ArtistHubQuery()
    }

    fun selectRequestTag(tag: String?) {
        _requestTag.value = tag
    }

    fun selectRequestSort(sort: ArtistHubSort) {
        _requestSort.value = sort
    }

    fun selectTag(tag: String?) {
        _selectedTag.value = tag
    }

    fun toggleTagRequestOnly() {
        _tagRequestOnly.value = !_tagRequestOnly.value
    }

    fun selectArchiveLens(lens: ArtistHubArchiveLens) {
        _archiveLens.value = lens
    }

    fun selectArchiveTool(toolKey: String) {
        _archiveLens.value = ArtistHubArchiveLens.TOOL
        _selectedTool.value = toolKey
    }

    fun offerHeroCover(url: String?) {
        val clean = url?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (_heroCoverUrl.value == null) {
            _heroCoverUrl.value = clean
        }
    }

    fun syncViewer(uid: Long, r18: Int) {
        val prev = _viewerKey.value
        val next = ArtistHubViewerKey(uid = uid, r18 = r18)
        if (prev != next) {
            if (shouldResetTagsOnRatingChange(prev.r18, next.r18)) {
                _selectedTag.value = null
                _requestTag.value = null
            }
            _viewerKey.value = next
        }
        ensureStatsLoaded(r18)
    }

    fun ensureStatsLoaded(r18: Int = _viewerKey.value.r18) {
        if (loadedStatsR18 == r18 && (_statsState.value is ArtistHubStatsState.Ready || statsJob?.isActive == true)) {
            return
        }
        statsJob?.cancel()
        loadedStatsR18 = r18
        _statsState.value = ArtistHubStatsState.Loading
        statsJob = viewModelScope.launch {
            try {
                val stats = pixshaftApiProvider.get().artistHubStats(r18 = r18)
                _statsState.value = ArtistHubStatsState.Ready(stats)
                stats.hero_banners.firstOrNull { it.startsWith("https://") }?.let { banner ->
                    _heroCoverUrl.value = banner
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.w(t, "artistHubStats failed")
                loadedStatsR18 = null
                _statsState.value = ArtistHubStatsState.Error
            }
        }
    }
}

/**
 * Flagship «画师专区» (Artist Hub) destination (`TemplateRoute.ARTIST_HUB`).
 *
 * Crafted in the exact 2026 V3 visual language of [ceui.pixiv.ui.prime.CorpusHubFragment]:
 * - Full-bleed atmospheric blurred Hero backed by real profiled artist banners + live stats pulse
 *   + embedded frosted Search Pill (instant UID / nickname / @account search)
 * - Overlapping 26dp curved sticky tab bar morphing smoothly to 0dp on collapse
 * - Four curated workspaces: Explore (`发现`) · Request Plaza (`约稿广场`) · By Tag (`题材`) ·
 *   Spotlight Profiles & Drawing Tools (`特色档案`)
 *
 * Gate-ready via [isRankPreviewGated] (`TemplateRoute.ARTIST_HUB`, MAX tier) while remaining 100%
 * freely accessible whenever server `RANK_GATE_ENABLED=false` (current production state).
 */
@AndroidEntryPoint
class ArtistHubFragment :
    Fragment(R.layout.fragment_artist_hub),
    CorpusHeroCoverListener,
    ArtistHubTagSelectListener {

    @Inject lateinit var settingsProvider: SettingsProvider

    @Inject lateinit var analytics: Analytics

    @Inject lateinit var entitlements: PlanEntitlements

    internal val hubModel: ArtistHubViewModel by viewModels()

    private val glide: RequestManager by lazy { Glide.with(this) }
    private var binding: FragmentArtistHubBinding? = null
    private var heroView: ArtistHubHeroView? = null
    private var stickyTabBar: CorpusStickyTabBarView? = null
    private var tabMediator: TabLayoutMediator? = null
    private var pageCallback: ViewPager2.OnPageChangeCallback? = null
    private var tabSelectedListener: TabLayout.OnTabSelectedListener? = null

    private var statusBarInset = 0
    private var navBarInset = 0
    private var appliedToolbarHeightPx = -1
    private var lastAppBarOffset = 0
    private var topChromeOverHero: Boolean? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        pinHostGlide(glide)
        val b = FragmentArtistHubBinding.bind(view)
        binding = b

        val initialTab = ArtistHubTab.fromArg(arguments?.getString(ArtistHubNavigation.ARG_INITIAL_TAB))
        val initialTag = arguments?.getString(ArtistHubNavigation.ARG_INITIAL_TAG)
        val initialTool = arguments?.getString(ArtistHubNavigation.ARG_INITIAL_TOOL)
        val gatedInitial = if (isRankPreviewGated(TemplateRoute.ARTIST_HUB, entitlements)) {
            ArtistHubTab.EXPLORE
        } else {
            initialTab
        }
        hubModel.applyInitialArgsIfUnset(gatedInitial, initialTag, initialTool)
        hubModel.syncViewer(SessionManager.loggedInUid, corpusMaxRestrict())

        setupChrome(b)
        setupAppBar(b)
        setupViewPager(b)
        syncGlassQuality()

        viewLifecycleOwner.observeR18FilterChanges(requireContext()) {
            hubModel.syncViewer(SessionManager.loggedInUid, corpusMaxRestrict())
        }

        b.topBarContainer.addOnLayoutChangeListener { v, _, top, _, bottom, _, _, _, _ ->
            val h = bottom - top
            if (h > 0 && h != appliedToolbarHeightPx) {
                v.post { syncToolbarMetrics() }
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            statusBarInset = bars.top
            navBarInset = bars.bottom
            b.topBarContainer.updatePadding(top = bars.top)
            syncToolbarMetrics()
            dispatchTabBottomPaddings()
            insets
        }
        ViewCompat.requestApplyInsets(view)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    SessionManager.loggedInAccount.asFlow().collect {
                        hubModel.syncViewer(SessionManager.loggedInUid, corpusMaxRestrict())
                    }
                }
                launch {
                    entitlements.snapshot.collect {
                        if (hubModel.activeTab.value != ArtistHubTab.EXPLORE &&
                            isRankPreviewGated(TemplateRoute.ARTIST_HUB, entitlements)
                        ) {
                            binding?.artistHubViewPager?.setCurrentItem(ArtistHubTab.EXPLORE.ordinal, false)
                            stickyTabBar?.setActiveTab(ArtistHubTab.EXPLORE.ordinal)
                            hubModel.selectTab(ArtistHubTab.EXPLORE)
                        }
                    }
                }
                launch {
                    hubModel.heroCoverUrl.collect { url ->
                        heroView?.bindBackdropUrl(url)
                    }
                }
                launch {
                    hubModel.statsState.collect { state ->
                        heroView?.bindStats(state)
                        updateCollapsedSubtitle(state)
                    }
                }
                launch {
                    hubModel.activeTab.collect { tab ->
                        stickyTabBar?.setActiveTab(tab.ordinal)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        hubModel.syncViewer(SessionManager.loggedInUid, corpusMaxRestrict())
        syncGlassQuality()
        syncAppBarCollapse(lastAppBarOffset)
        applyStatusBarAppearance(topChromeOverHero ?: true)
    }

    override fun onDestroyView() {
        tabMediator?.detach()
        tabMediator = null
        pageCallback?.let { binding?.artistHubViewPager?.unregisterOnPageChangeCallback(it) }
        pageCallback = null
        tabSelectedListener?.let { stickyTabBar?.tabLayout?.removeOnTabSelectedListener(it) }
        tabSelectedListener = null
        binding?.artistHubViewPager?.adapter = null
        heroView?.recycleBackdrop()
        heroView = null
        stickyTabBar = null
        binding = null
        topChromeOverHero = null
        appliedToolbarHeightPx = -1
        lastAppBarOffset = 0
        super.onDestroyView()
    }

    override fun onCorpusHeroCoverCandidate(url: String) {
        hubModel.offerHeroCover(url)
    }

    override fun onArtistHubTagSelected(tag: String) {
        if (isRankPreviewGated(TemplateRoute.ARTIST_HUB, entitlements)) {
            if (showRankUpgradeSheet(TemplateRoute.ARTIST_HUB, RankUpgradeSheet.Trigger.PICKER)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = TemplateRoute.ARTIST_HUB,
                    trigger = Analytics.RankGateTrigger.PICKER,
                    method = Analytics.RankGateBlockMethod.PICKER,
                )
            }
            return
        }
        hubModel.selectTag(tag)
        selectTab(ArtistHubTab.TAGS)
    }

    private fun openSearchOrGate() {
        if (isRankPreviewGated(TemplateRoute.ARTIST_HUB, entitlements)) {
            if (showRankUpgradeSheet(TemplateRoute.ARTIST_HUB, RankUpgradeSheet.Trigger.PICKER)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = TemplateRoute.ARTIST_HUB,
                    trigger = Analytics.RankGateTrigger.PICKER,
                    method = Analytics.RankGateBlockMethod.PICKER,
                )
            }
            return
        }
        ArtistHubSearchDialog.show(childFragmentManager)
    }

    private fun setupChrome(b: FragmentArtistHubBinding) {
        b.topBarTitle.text = getString(R.string.artist_hub_title)

        b.navBackContainer.pressScale(0.92f)
        b.navBackContainer.setOnClickListener { v ->
            WitHaptics.tick(v)
            activity?.onBackPressedDispatcher?.onBackPressed()
        }
        b.navActionContainer.pressScale(0.92f)
        b.navActionContainer.setOnClickListener { v ->
            WitHaptics.tick(v)
            openSearchOrGate()
        }
    }

    private fun setupAppBar(b: FragmentArtistHubBinding) {
        val ctx = requireContext()
        val hero = ArtistHubHeroView(
            context = ctx,
            glide = glide,
            onSearchClick = { openSearchOrGate() },
            onPulseClick = { selectTab(ArtistHubTab.REQUEST) },
        )
        val tabBar = CorpusStickyTabBarView(
            context = ctx,
            labels = listOf(
                ctx.getString(R.string.artist_hub_tab_explore),
                ctx.getString(R.string.artist_hub_tab_request),
                ctx.getString(R.string.artist_hub_tab_tags),
                ctx.getString(R.string.artist_hub_tab_archive),
            ),
        )
        heroView = hero
        stickyTabBar = tabBar

        b.artistHubAppBar.removeAllViews()
        b.artistHubAppBar.addView(
            hero,
            AppBarLayout.LayoutParams(
                AppBarLayout.LayoutParams.MATCH_PARENT,
                AppBarLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                scrollFlags = AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or
                    AppBarLayout.LayoutParams.SCROLL_FLAG_EXIT_UNTIL_COLLAPSED
            },
        )
        b.artistHubAppBar.addView(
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

        b.artistHubAppBar.addOnOffsetChangedListener { _, verticalOffset ->
            syncAppBarCollapse(verticalOffset)
        }
    }

    private fun setupViewPager(b: FragmentArtistHubBinding) {
        val tabBar = stickyTabBar ?: return
        val pager = b.artistHubViewPager
        pager.isUserInputEnabled = true
        pager.offscreenPageLimit = 1
        pager.adapter = object : FragmentStateAdapter(this) {
            override fun getItemCount(): Int = ArtistHubTab.entries.size
            override fun createFragment(position: Int): Fragment = when (ArtistHubTab.entries[position]) {
                ArtistHubTab.EXPLORE -> ArtistHubExploreTabFragment()
                ArtistHubTab.REQUEST -> ArtistHubRequestTabFragment()
                ArtistHubTab.TAGS -> ArtistHubTagsTabFragment()
                ArtistHubTab.ARCHIVE -> ArtistHubArchiveTabFragment()
            }
        }
        val mediator = TabLayoutMediator(tabBar.tabLayout, pager) { tab, position ->
            tabBar.configureTab(tab, position)
        }
        mediator.attach()
        tabMediator = mediator

        val startTab = hubModel.activeTab.value
        pager.setCurrentItem(startTab.ordinal, false)
        tabBar.setActiveTab(startTab.ordinal)

        val cb = object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                val tab = ArtistHubTab.entries.getOrElse(position) { ArtistHubTab.EXPLORE }
                if (tab != ArtistHubTab.EXPLORE && isRankPreviewGated(TemplateRoute.ARTIST_HUB, entitlements)) {
                    pager.setCurrentItem(ArtistHubTab.EXPLORE.ordinal, false)
                    tabBar.setActiveTab(ArtistHubTab.EXPLORE.ordinal)
                    if (showRankUpgradeSheet(TemplateRoute.ARTIST_HUB, RankUpgradeSheet.Trigger.PICKER)) {
                        trackRankGateActionBlock(
                            analytics = analytics,
                            entitlements = entitlements,
                            route = TemplateRoute.ARTIST_HUB,
                            trigger = Analytics.RankGateTrigger.PICKER,
                            method = Analytics.RankGateBlockMethod.PICKER,
                        )
                    }
                    return
                }
                hubModel.selectTab(tab)
            }
        }
        pageCallback = cb
        pager.registerOnPageChangeCallback(cb)

        val listener = object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = Unit
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) {
                b.artistHubAppBar.setExpanded(true, true)
                activeTabScrollable()?.scrollPageToTop()
            }
        }
        tabSelectedListener = listener
        tabBar.tabLayout.addOnTabSelectedListener(listener)
    }

    internal fun selectTab(tab: ArtistHubTab) {
        if (tab != ArtistHubTab.EXPLORE && isRankPreviewGated(TemplateRoute.ARTIST_HUB, entitlements)) {
            if (showRankUpgradeSheet(TemplateRoute.ARTIST_HUB, RankUpgradeSheet.Trigger.PICKER)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = TemplateRoute.ARTIST_HUB,
                    trigger = Analytics.RankGateTrigger.PICKER,
                    method = Analytics.RankGateBlockMethod.PICKER,
                )
            }
            return
        }
        val pager = binding?.artistHubViewPager
        if (pager != null && pager.currentItem != tab.ordinal) {
            pager.setCurrentItem(tab.ordinal, true)
        } else {
            hubModel.selectTab(tab)
        }
    }

    private fun effectiveToolbarHeightPx(): Int {
        val measured = binding?.topBarContainer?.height ?: 0
        return if (measured > 0) measured else statusBarInset + requireContext().dp(52)
    }

    private fun syncToolbarMetrics() {
        val b = binding ?: return
        val toolbarH = effectiveToolbarHeightPx()
        heroView?.applyTopToolbarHeight(toolbarH)
        if (b.topBarScrim.layoutParams.height != toolbarH) {
            b.topBarScrim.updateLayoutParams { height = toolbarH }
        }
        if (toolbarH != appliedToolbarHeightPx) {
            appliedToolbarHeightPx = toolbarH
            syncAppBarCollapse(lastAppBarOffset)
        }
    }

    private fun syncAppBarCollapse(verticalOffset: Int) {
        lastAppBarOffset = verticalOffset
        val b = binding ?: return
        val total = b.artistHubAppBar.totalScrollRange
        val fraction = if (total > 0) (abs(verticalOffset).toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f

        stickyTabBar?.updateCollapseFraction(fraction)
        val chromeAlpha = ((fraction - 0.52f) / 0.48f).coerceIn(0f, 1f)
        b.topBarScrim.alpha = chromeAlpha
        b.topTitleGroup.alpha = chromeAlpha

        val overHero = fraction < 0.72f
        if (topChromeOverHero != overHero) {
            topChromeOverHero = overHero
            val ctx = requireContext()
            val palette = V3Palette.from(ctx)
            styleFloatingChromeButton(ctx, palette, b.navBackPill, b.navBackIcon, overHero)
            styleFloatingChromeButton(ctx, palette, b.navActionPill, b.navActionIcon, overHero)
            applyStatusBarAppearance(overHero)
        }
    }

    private fun applyStatusBarAppearance(overHero: Boolean) {
        val ctx = context ?: return
        val palette = V3Palette.from(ctx)
        activity?.window?.let { window ->
            val useLightIcons = overHero || palette.isDark
            WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = !useLightIcons
        }
    }

    private fun updateCollapsedSubtitle(state: ArtistHubStatsState) {
        val b = binding ?: return
        val stats = (state as? ArtistHubStatsState.Ready)?.stats
        if (stats != null && stats.total_artists > 0) {
            b.topBarSubtitle.text = getString(
                R.string.artist_hub_hero_pulse_simple,
                FirstPartyApiSupport.formatCompactCount(stats.total_artists.toLong()),
                FirstPartyApiSupport.formatCompactCount(stats.accept_request_artists.toLong()),
            )
            b.topBarSubtitle.isVisible = true
        } else {
            b.topBarSubtitle.isVisible = false
        }
    }

    internal fun currentBottomPaddingPx(): Int {
        val ctx = context ?: return navBarInset
        return navBarInset + ctx.dp(18)
    }

    private fun dispatchTabBottomPaddings() {
        val bottomPx = currentBottomPaddingPx()
        childFragmentManager.fragments.forEach { fragment ->
            if (fragment is CorpusScrollablePage) {
                fragment.applyBottomPadding(bottomPx)
            }
        }
    }

    private fun activeTabScrollable(): CorpusScrollablePage? {
        val pos = hubModel.activeTab.value.ordinal
        return childFragmentManager.findFragmentByTag("f$pos") as? CorpusScrollablePage
    }

    private fun syncGlassQuality() {
        val settings = if (::settingsProvider.isInitialized) settingsProvider.current() else null
        binding?.artistHubGlassRoot?.quality = WitLiquidGlassQuality.fromOrdinal(settings?.liquidGlassQuality ?: 0)
    }

    companion object {
        fun newInstance(
            initialTab: String? = null,
            initialTag: String? = null,
            initialTool: String? = null,
        ): ArtistHubFragment = ArtistHubFragment().apply {
            arguments = Bundle().apply {
                if (!initialTab.isNullOrBlank()) putString(ArtistHubNavigation.ARG_INITIAL_TAB, initialTab)
                if (!initialTag.isNullOrBlank()) putString(ArtistHubNavigation.ARG_INITIAL_TAG, initialTag)
                if (!initialTool.isNullOrBlank()) putString(ArtistHubNavigation.ARG_INITIAL_TOOL, initialTool)
            }
        }
    }
}

private class ArtistHubHeroView(
    context: Context,
    glide: RequestManager,
    onSearchClick: () -> Unit,
    onPulseClick: () -> Unit,
) : CorpusAtmosphericHeroBase(context, glide) {

    private val pulseText = context.label("", 11.5f, 600, 0xF0FFFFFF.toInt()).apply {
        fontFeatureSettings = "tnum"
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val pulsePill = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(11), context.dp(5), context.dp(11), context.dp(5))
        background = context.ripple(
            shape(context.dpF(999f), 0x26FFFFFF, 0x38FFFFFF, context.hairlinePx()),
            shape(context.dpF(999f), Color.WHITE),
        )
        isClickable = true
        isFocusable = true
        pressScale(0.96f)
        setOnClickListener { v ->
            WitHaptics.tick(v)
            onPulseClick()
        }
        val dot = View(context).apply {
            background = shape(context.dpF(99f), 0xFF34D399.toInt())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(dot, LinearLayout.LayoutParams(context.dp(6), context.dp(6)).apply { marginEnd = context.dp(7) })
        addView(pulseText, LinearLayout.LayoutParams(-2, -2))
        addView(
            ImageView(context).apply {
                setImageResource(R.drawable.ic_v3_chevron_24)
                imageTintList = ColorStateList.valueOf(0xCCFFFFFF.toInt())
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(context.dp(14), context.dp(14)).apply { marginStart = context.dp(3) },
        )
        isVisible = false
    }

    init {
        val title = context.label(context.getString(R.string.artist_hub_title), 26f, 700, Color.WHITE).apply {
            letterSpacing = -0.02f
            setShadowLayer(context.dpF(5f), 0f, context.dpF(1.5f), 0x55000000)
        }
        val eyebrow = context.label(
            context.getString(R.string.artist_hub_eyebrow),
            10.5f,
            700,
            0xE6FFFFFF.toInt(),
        ).apply {
            letterSpacing = 0.10f
            setPadding(context.dp(9), context.dp(3), context.dp(9), context.dp(3))
            background = shape(context.dpF(999f), 0x26FFFFFF, 0x33FFFFFF, context.hairlinePx())
        }
        val titleRow = FlexboxLayout(context).apply {
            flexWrap = FlexWrap.WRAP
            alignItems = AlignItems.CENTER
            addView(title, FlexboxLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(10) })
            addView(eyebrow, FlexboxLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(2) })
        }
        heroContent.addView(titleRow, LinearLayout.LayoutParams(-1, -2))

        val subtitle = context.label(
            context.getString(R.string.artist_hub_subtitle),
            13f,
            500,
            0xD9FFFFFF.toInt(),
        ).apply {
            lineHeightRatio(1.38f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        heroContent.addView(subtitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) })

        val searchCapsule = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(46)
            setPadding(context.dp(15), context.dp(10), context.dp(15), context.dp(10))
            background = context.ripple(
                shape(context.dpF(999f), 0x30FFFFFF, 0x48FFFFFF, context.hairlinePx()),
                shape(context.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.97f)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                onSearchClick()
            }
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_search_black_24dp)
                    imageTintList = ColorStateList.valueOf(0xEBFFFFFF.toInt())
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(context.dp(18), context.dp(18)).apply { marginEnd = context.dp(10) },
            )
            addView(
                context.label(
                    context.getString(R.string.artist_hub_search_placeholder),
                    13.5f,
                    500,
                    0xEBFFFFFF.toInt(),
                ).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
        }
        heroContent.addView(searchCapsule, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(16) })
        heroContent.addView(pulsePill, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(12) })
    }

    fun bindStats(state: ArtistHubStatsState) {
        val stats: ArtistHubStatsResponse? = (state as? ArtistHubStatsState.Ready)?.stats
        if (stats != null && stats.total_artists > 0) {
            pulseText.text = context.getString(
                R.string.artist_hub_hero_pulse_line,
                FirstPartyApiSupport.formatCompactCount(stats.total_artists.toLong()),
                FirstPartyApiSupport.formatCompactCount(stats.profiled_artists.toLong()),
                FirstPartyApiSupport.formatCompactCount(stats.accept_request_artists.toLong()),
            )
            pulsePill.isVisible = true
        } else {
            pulsePill.isVisible = false
        }
    }
}
