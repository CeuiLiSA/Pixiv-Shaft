package ceui.pixiv.ui.prime

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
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
import ceui.lisa.databinding.FragmentCorpusHubBinding
import ceui.lisa.network.ShaftApiV2
import ceui.lisa.network.ShaftApiV2Client
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.artlist.ARTLIST_SHEET_OVERLAP_DP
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
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

enum class CorpusHubTab(val argKey: String) {
    EXPLORE(CorpusNavigation.HUB_TAB_EXPLORE),
    CHANNELS(CorpusNavigation.HUB_TAB_CHANNELS),
    TAGS(CorpusNavigation.HUB_TAB_TAGS),
    STATS(CorpusNavigation.HUB_TAB_STATS),
    ;

    companion object {
        fun fromArgOrNull(raw: String?): CorpusHubTab? =
            entries.firstOrNull { it.argKey == raw }

        fun fromArg(raw: String?): CorpusHubTab =
            fromArgOrNull(raw) ?: EXPLORE
    }
}

sealed interface StatsLoadState<out T> {
    data object Loading : StatsLoadState<Nothing>
    data class Ready<T>(val data: T) : StatsLoadState<T>
    data object Error : StatsLoadState<Nothing>
}

@HiltViewModel
class CorpusHubViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    val channelStore: CorpusChannelStore,
    private val analytics: Analytics,
    private val entitlements: PlanEntitlements,
) : ViewModel() {

    private val _activeTab = MutableStateFlow(CorpusHubTab.EXPLORE)
    val activeTab: StateFlow<CorpusHubTab> = _activeTab.asStateFlow()

    private val _exploreQuery = MutableStateFlow(CorpusWorksQuery(selector = CorpusSelector.All))
    val exploreQuery: StateFlow<CorpusWorksQuery> = _exploreQuery.asStateFlow()

    private val _heroCoverUrl = MutableStateFlow<String?>(null)
    val heroCoverUrl: StateFlow<String?> = _heroCoverUrl.asStateFlow()

    private val _trendingStats = MutableStateFlow<StatsLoadState<ShaftApiV2.TrendingStatsResponse>>(StatsLoadState.Loading)
    val trendingStats: StateFlow<StatsLoadState<ShaftApiV2.TrendingStatsResponse>> = _trendingStats.asStateFlow()

    private val _smartTopicSource = MutableStateFlow<PersonalTopicSource?>(null)
    val smartTopicSource: StateFlow<PersonalTopicSource?> = _smartTopicSource.asStateFlow()

    private val _hotSuggestedTags = MutableStateFlow<List<String>>(emptyList())
    val hotSuggestedTags: StateFlow<List<String>> = _hotSuggestedTags.asStateFlow()

    private val _catalogTagCount = MutableStateFlow(0)
    val catalogTagCount: StateFlow<Int> = _catalogTagCount.asStateFlow()

    val channels: StateFlow<List<CorpusChannel>> get() = channelStore.channels

    private var trendingStatsJob: Job? = null
    private var statsStarted = false
    private var initialTabApplied = false
    private var initialTabTracked = false

    fun applyInitialTabIfUnset(tab: CorpusHubTab) {
        if (!initialTabApplied) {
            initialTabApplied = true
            _activeTab.value = tab
        }
    }

    fun consumeInitialTabTrack(): Boolean {
        if (initialTabTracked) return false
        initialTabTracked = true
        return true
    }

    fun selectTab(tab: CorpusHubTab) {
        _activeTab.value = tab
    }

    fun updateExploreQuery(transform: (CorpusWorksQuery) -> CorpusWorksQuery) {
        _exploreQuery.value = transform(_exploreQuery.value)
    }

    fun resetExploreFilters() {
        _exploreQuery.value = _exploreQuery.value.copy(
            sort = CorpusWorkSort.ROAM,
            minBookmarks = 0,
            excludeAi = false,
        )
    }

    fun offerHeroCover(url: String?, replace: Boolean = false) {
        val clean = url?.trim().takeIf { !it.isNullOrEmpty() } ?: return
        if (replace || _heroCoverUrl.value == null) {
            _heroCoverUrl.value = clean
        }
    }

    fun publishHotSuggestedTags(tags: List<String>, totalLoadedCount: Int = tags.size) {
        if (totalLoadedCount > _catalogTagCount.value) {
            _catalogTagCount.value = totalLoadedCount
        }
        if (tags.isNotEmpty() && _hotSuggestedTags.value.isEmpty()) {
            _hotSuggestedTags.value = tags.take(16)
        }
    }

    fun ensureLoaded() {
        viewModelScope.launch {
            channelStore.ensureLoaded(SessionManager.loggedInUid)
        }
        refreshSmartTopicSource()
        if (!statsStarted) {
            statsStarted = true
            loadTrendingStats()
        }
    }

    fun onAccountChanged() {
        viewModelScope.launch {
            channelStore.ensureLoaded(SessionManager.loggedInUid)
        }
        refreshSmartTopicSource()
    }

    fun refreshSmartTopicSource() {
        viewModelScope.launch {
            _smartTopicSource.value = CorpusTopicSupport.resolvePersonalTopicSource(appContext)
        }
    }

    fun loadTrendingStats() {
        if (trendingStatsJob?.isActive == true) return
        _trendingStats.value = StatsLoadState.Loading
        trendingStatsJob = viewModelScope.launch {
            try {
                val resp = ShaftApiV2Client.service.trendingStats()
                if (resp.windows != null) {
                    _trendingStats.value = StatsLoadState.Ready(resp)
                } else {
                    _trendingStats.value = StatsLoadState.Error
                    analytics.corpusFeedAction(
                        scope = Analytics.CorpusScope.STATS,
                        action = Analytics.CorpusFeedAction.STATS_LOAD_FAIL,
                        currentTier = entitlements.currentCorpusUserTier(),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.w(t, "loadTrendingStats failed")
                _trendingStats.value = StatsLoadState.Error
                analytics.corpusFeedAction(
                    scope = Analytics.CorpusScope.STATS,
                    action = Analytics.CorpusFeedAction.STATS_LOAD_FAIL,
                    currentTier = entitlements.currentCorpusUserTier(),
                    failureCause = t,
                )
            }
        }
    }
}

/**
 * Flagship destination for Pixiv-Shaft's first-party server archive (`TemplateRoute.CORPUS_LIBRARY`).
 *
 * Crafted in the exact 2026 visual language of `ArtlistDetailFragment` + `ArtlistsFragment`:
 * - Full-bleed atmospheric blurred Hero with extracted artwork accent scrim + embedded frosted Search Pill
 * - Overlapping 26dp curved sticky tab bar morphing smoothly to 0dp as the Hero collapses
 * - Four cohesive workspaces: Works (`corpus/works`) · Channels (`topic-updates` + local store) ·
 *   Tags (`corpus/tags`) · Insights (`trending/stats` Bento Observatory + local workspace overview)
 * - Floating `WitLiquidGlassView` bottom action pill on the Channels tab
 */
@AndroidEntryPoint
class CorpusHubFragment : Fragment(R.layout.fragment_corpus_hub), CorpusHeroCoverListener {

    @Inject lateinit var settingsProvider: SettingsProvider

    @Inject lateinit var analytics: Analytics

    @Inject lateinit var entitlements: PlanEntitlements

    internal val hubModel: CorpusHubViewModel by viewModels()

    private val glide: RequestManager by lazy { Glide.with(this) }
    private var binding: FragmentCorpusHubBinding? = null
    private var heroView: CorpusHubHeroView? = null
    private var stickyTabBar: CorpusStickyTabBarView? = null
    private var tabMediator: TabLayoutMediator? = null
    private var pageCallback: ViewPager2.OnPageChangeCallback? = null
    private var tabSelectedListener: TabLayout.OnTabSelectedListener? = null
    private var pendingTabTrigger: Analytics.CorpusTabTrigger? = null

    private var statusBarInset = 0
    private var navBarInset = 0
    private var appliedToolbarHeightPx = -1
    private var lastAppBarOffset = 0
    private var topChromeOverHero: Boolean? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        pinHostGlide(glide)
        val b = FragmentCorpusHubBinding.bind(view)
        binding = b
        val ctx = requireContext()

        val explicitTab = CorpusHubTab.fromArgOrNull(arguments?.getString(CorpusNavigation.ARG_HUB_TAB))
        val initialTab = explicitTab ?: CorpusHubTab.EXPLORE
        hubModel.applyInitialTabIfUnset(initialTab)
        if (hubModel.consumeInitialTabTrack()) {
            analytics.corpusTabSelect(
                scope = hubModel.activeTab.value.toAnalyticsScope(),
                trigger = Analytics.CorpusTabTrigger.INITIAL,
                currentTier = entitlements.currentCorpusUserTier(),
            )
        }
        hubModel.ensureLoaded()

        setupChrome(b)
        setupAppBar(b)
        setupViewPager(b)
        syncGlassQuality()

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
            b.bottomFabGlass.updateLayoutParams<FrameLayout.LayoutParams> {
                bottomMargin = bars.bottom + ctx.dp(18)
            }
            syncToolbarMetrics()
            dispatchTabBottomPaddings()
            insets
        }
        ViewCompat.requestApplyInsets(view)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    SessionManager.loggedInAccount.asFlow().collect {
                        hubModel.onAccountChanged()
                    }
                }
                launch {
                    hubModel.heroCoverUrl.collect { url ->
                        heroView?.bindBackdropUrl(url)
                    }
                }
                launch {
                    hubModel.trendingStats.collect { stats ->
                        heroView?.bindPulse(stats)
                        updateCollapsedSubtitle(stats)
                    }
                }
                launch {
                    hubModel.channels.collect {
                        updateChannelFabVisibility()
                    }
                }
                launch {
                    hubModel.activeTab.collect { tab ->
                        stickyTabBar?.setActiveTab(tab.ordinal)
                        updateChannelFabVisibility()
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        syncGlassQuality()
        syncAppBarCollapse(lastAppBarOffset)
        applyStatusBarAppearance(topChromeOverHero ?: true)
    }

    override fun onDestroyView() {
        tabMediator?.detach()
        tabMediator = null
        pageCallback?.let { binding?.corpusViewPager?.unregisterOnPageChangeCallback(it) }
        pageCallback = null
        tabSelectedListener?.let { stickyTabBar?.tabLayout?.removeOnTabSelectedListener(it) }
        tabSelectedListener = null
        pendingTabTrigger = null
        binding?.corpusViewPager?.adapter = null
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

    override fun onCorpusHeroCoverCandidate(url: String, replace: Boolean) {
        hubModel.offerHeroCover(url, replace = replace)
    }

    private fun setupChrome(b: FragmentCorpusHubBinding) {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        b.topBarTitle.text = getString(R.string.corpus_hub_title)

        b.navBackContainer.pressScale(0.92f)
        b.navBackContainer.setOnClickListener { v ->
            WitHaptics.tick(v)
            activity?.onBackPressedDispatcher?.onBackPressed()
        }
        b.navActionContainer.pressScale(0.92f)
        b.navActionContainer.setOnClickListener { v ->
            WitHaptics.tick(v)
            analytics.corpusEntry(
                entry = Analytics.CorpusEntry.HUB_TOOLBAR_SEARCH,
                scope = Analytics.CorpusScope.WORKS,
                currentTier = entitlements.currentCorpusUserTier(),
            )
            CorpusNavigation.openSearch(ctx)
        }

        b.bottomFabIcon.imageTintList = ColorStateList.valueOf(palette.textAccent)
        b.bottomFabLabel.setTextColor(palette.textAccent)
        b.bottomFabBtn.pressScale(0.95f)
        b.bottomFabBtn.setOnClickListener { v ->
            WitHaptics.tick(v)
            CorpusChannelEditorSheet.showCreate(
                fm = childFragmentManager,
                suggestedTags = hubModel.hotSuggestedTags.value,
                entry = Analytics.CorpusChannelEntry.CHANNELS_FAB,
            )
        }
    }

    private fun setupAppBar(b: FragmentCorpusHubBinding) {
        val ctx = requireContext()
        val hero = CorpusHubHeroView(
            context = ctx,
            glide = glide,
            onSearchClick = {
                analytics.corpusEntry(
                    entry = Analytics.CorpusEntry.HUB_HERO_SEARCH,
                    scope = Analytics.CorpusScope.WORKS,
                    currentTier = entitlements.currentCorpusUserTier(),
                )
                CorpusNavigation.openSearch(ctx)
            },
            onStatsClick = {
                selectTab(CorpusHubTab.STATS, trigger = Analytics.CorpusTabTrigger.HERO_PULSE)
            },
            onConstellationClick = {
                CorpusNavigation.openConstellation(ctx)
            },
        )
        val tabBar = CorpusStickyTabBarView(
            context = ctx,
            labels = listOf(
                ctx.getString(R.string.corpus_hub_tab_explore),
                ctx.getString(R.string.corpus_hub_tab_channels),
                ctx.getString(R.string.corpus_hub_tab_tags),
                ctx.getString(R.string.corpus_hub_tab_stats),
            ),
        )
        heroView = hero
        stickyTabBar = tabBar

        b.corpusAppBar.removeAllViews()
        b.corpusAppBar.addView(
            hero,
            AppBarLayout.LayoutParams(
                AppBarLayout.LayoutParams.MATCH_PARENT,
                AppBarLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                scrollFlags = AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or
                    AppBarLayout.LayoutParams.SCROLL_FLAG_EXIT_UNTIL_COLLAPSED
            },
        )
        b.corpusAppBar.addView(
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

        b.corpusAppBar.addOnOffsetChangedListener { _, verticalOffset ->
            syncAppBarCollapse(verticalOffset)
        }
    }

    private fun setupViewPager(b: FragmentCorpusHubBinding) {
        val tabBar = stickyTabBar ?: return
        val pager = b.corpusViewPager
        pager.isUserInputEnabled = true
        pager.offscreenPageLimit = 1
        pager.adapter = object : FragmentStateAdapter(this) {
            override fun getItemCount(): Int = CorpusHubTab.entries.size
            override fun createFragment(position: Int): Fragment = when (CorpusHubTab.entries[position]) {
                CorpusHubTab.EXPLORE -> CorpusExploreTabFragment()
                CorpusHubTab.CHANNELS -> CorpusChannelsTabFragment()
                CorpusHubTab.TAGS -> CorpusTagsTabFragment()
                CorpusHubTab.STATS -> CorpusStatsTabFragment()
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
                val prev = hubModel.activeTab.value
                val tab = CorpusHubTab.entries.getOrElse(position) { CorpusHubTab.EXPLORE }
                val trigger = pendingTabTrigger
                pendingTabTrigger = null
                hubModel.selectTab(tab)
                if (tab != prev || trigger != null) {
                    analytics.corpusTabSelect(
                        scope = tab.toAnalyticsScope(),
                        trigger = trigger ?: Analytics.CorpusTabTrigger.SELECT,
                        currentTier = entitlements.currentCorpusUserTier(),
                    )
                }
            }
        }
        pageCallback = cb
        pager.registerOnPageChangeCallback(cb)

        val listener = object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = Unit
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) {
                analytics.corpusTabSelect(
                    scope = hubModel.activeTab.value.toAnalyticsScope(),
                    trigger = Analytics.CorpusTabTrigger.RESELECT,
                    currentTier = entitlements.currentCorpusUserTier(),
                )
                b.corpusAppBar.setExpanded(true, true)
                activeTabScrollable()?.scrollPageToTop()
            }
        }
        tabSelectedListener = listener
        tabBar.tabLayout.addOnTabSelectedListener(listener)
    }

    internal fun selectTab(
        tab: CorpusHubTab,
        trigger: Analytics.CorpusTabTrigger = Analytics.CorpusTabTrigger.SELECT,
    ) {
        val pager = binding?.corpusViewPager
        if (pager != null && pager.currentItem != tab.ordinal) {
            pendingTabTrigger = trigger
            pager.setCurrentItem(tab.ordinal, true)
        } else {
            hubModel.selectTab(tab)
            if (trigger == Analytics.CorpusTabTrigger.HERO_PULSE) {
                analytics.corpusTabSelect(
                    scope = tab.toAnalyticsScope(),
                    trigger = trigger,
                    currentTier = entitlements.currentCorpusUserTier(),
                )
            }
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
        val total = b.corpusAppBar.totalScrollRange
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

    private fun updateCollapsedSubtitle(stats: StatsLoadState<ShaftApiV2.TrendingStatsResponse>) {
        val b = binding ?: return
        val week = (stats as? StatsLoadState.Ready)?.data?.windows?.week
        val events = week?.total_events
        val clients = week?.active_clients
        if (events != null && clients != null) {
            b.topBarSubtitle.text = getString(
                R.string.corpus_hub_hero_pulse_line,
                FirstPartyApiSupport.formatCompactCount(events),
                FirstPartyApiSupport.formatCompactCount(clients),
            )
            b.topBarSubtitle.isVisible = true
        } else {
            b.topBarSubtitle.isVisible = false
        }
    }

    private fun updateChannelFabVisibility() {
        val b = binding ?: return
        val shouldShow = hubModel.activeTab.value == CorpusHubTab.CHANNELS &&
            hubModel.channels.value.isNotEmpty()
        b.bottomFabGlass.isVisible = shouldShow
        dispatchTabBottomPaddings()
    }

    internal fun currentBottomPaddingPx(): Int {
        val ctx = context ?: return navBarInset
        val fabExtra = if (binding?.bottomFabGlass?.isVisible == true) ctx.dp(80) else ctx.dp(18)
        return navBarInset + fabExtra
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
        val tag = "f$pos"
        return childFragmentManager.findFragmentByTag(tag) as? CorpusScrollablePage
    }

    private fun syncGlassQuality() {
        val settings = if (::settingsProvider.isInitialized) settingsProvider.current() else null
        binding?.corpusGlassRoot?.quality = WitLiquidGlassQuality.fromOrdinal(settings?.liquidGlassQuality ?: 0)
    }

    companion object {
        fun newInstance(initialTab: String = CorpusNavigation.HUB_TAB_EXPLORE): CorpusHubFragment =
            CorpusHubFragment().apply {
                arguments = Bundle().apply {
                    putString(CorpusNavigation.ARG_HUB_TAB, initialTab)
                }
            }
    }
}

/** Atmospheric Hero inside [CorpusHubFragment] featuring embedded Search Pill & live archive stats ticker. */
private class CorpusHubHeroView(
    context: Context,
    glide: RequestManager,
    onSearchClick: () -> Unit,
    onStatsClick: () -> Unit,
    onConstellationClick: () -> Unit,
) : CorpusAtmosphericHeroBase(context, glide) {

    private val statsPillText = context.label("", 11.5f, 600, 0xF0FFFFFF.toInt()).apply {
        fontFeatureSettings = "tnum"
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val statsPill = LinearLayout(context).apply {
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
            onStatsClick()
        }
        val pulseDot = View(context).apply {
            background = shape(context.dpF(99f), 0xFF4ADE80.toInt())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(
            pulseDot,
            LinearLayout.LayoutParams(context.dp(6), context.dp(6)).apply {
                marginEnd = context.dp(7)
            },
        )
        addView(statsPillText, LinearLayout.LayoutParams(-2, -2))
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
        // Title + SHAFT ARCHIVE badge integrated on one clean horizontal row (wraps gracefully at large font scales)
        val title = context.label(
            context.getString(R.string.corpus_hub_title),
            26f,
            700,
            Color.WHITE,
        ).apply {
            letterSpacing = -0.02f
            setShadowLayer(context.dpF(5f), 0f, context.dpF(1.5f), 0x55000000)
        }
        val eyebrow = context.label(
            context.getString(R.string.corpus_hub_eyebrow),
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
            addView(
                title,
                FlexboxLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(10) },
            )
            addView(
                eyebrow,
                FlexboxLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(2) },
            )
        }
        heroContent.addView(titleRow, LinearLayout.LayoutParams(-1, -2))

        // Editorial subtitle
        val subtitle = context.label(
            context.getString(R.string.corpus_hub_subtitle),
            13f,
            500,
            0xD9FFFFFF.toInt(),
        ).apply {
            lineHeightRatio(1.38f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        heroContent.addView(
            subtitle,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) },
        )

        // Recessed frosted search capsule directly inside the Hero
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
                LinearLayout.LayoutParams(context.dp(18), context.dp(18)).apply {
                    marginEnd = context.dp(10)
                },
            )
            addView(
                context.label(
                    context.getString(R.string.corpus_hub_search_placeholder),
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
        heroContent.addView(
            searchCapsule,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(16) },
        )

        // Compact live archive pulse ticker + Tag Constellation quick launcher
        val constellationPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(12), context.dp(5), context.dp(12), context.dp(5))
            background = context.ripple(
                shape(context.dpF(999f), 0x337DD3FC, 0x667DD3FC, context.hairlinePx()),
                shape(context.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener { v ->
                WitHaptics.selection(v)
                onConstellationClick()
            }
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_setcat_sparkle)
                    imageTintList = ColorStateList.valueOf(0xFFFEF08A.toInt())
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(context.dp(13), context.dp(13)).apply {
                    marginEnd = context.dp(6)
                },
            )
            addView(
                context.label(
                    context.getString(R.string.tag_constellation_entry_pill),
                    11.5f,
                    700,
                    Color.WHITE,
                ),
                LinearLayout.LayoutParams(-2, -2),
            )
        }
        val pillRow = FlexboxLayout(context).apply {
            flexWrap = FlexWrap.WRAP
            alignItems = AlignItems.CENTER
            addView(
                constellationPill,
                FlexboxLayout.LayoutParams(-2, -2).apply {
                    marginEnd = context.dp(8)
                    topMargin = context.dp(4)
                },
            )
            addView(
                statsPill,
                FlexboxLayout.LayoutParams(-2, -2).apply {
                    topMargin = context.dp(4)
                },
            )
        }
        heroContent.addView(
            pillRow,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) },
        )
    }

    fun bindPulse(state: StatsLoadState<ShaftApiV2.TrendingStatsResponse>) {
        val week = (state as? StatsLoadState.Ready)?.data?.windows?.week
        val events = week?.total_events
        val clients = week?.active_clients
        if (events != null && clients != null) {
            statsPillText.text = context.getString(
                R.string.corpus_hub_hero_pulse_line,
                FirstPartyApiSupport.formatCompactCount(events),
                FirstPartyApiSupport.formatCompactCount(clients),
            )
            statsPill.isVisible = true
        } else {
            statsPill.isVisible = false
        }
    }
}
