package ceui.pixiv.ui.prime

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.asFlow
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.activities.UActivity
import ceui.lisa.database.AppDatabase
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.utils.Common
import ceui.lisa.utils.Params
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.db.mirror.BookmarkMirrorService
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.artlist.ARTLIST_CONTENT_MAX_WIDTH_DP
import ceui.pixiv.ui.artlist.ArtlistDropdownTrigger
import ceui.pixiv.ui.artlist.ArtlistRatingSegmentedControl
import ceui.pixiv.ui.artlist.ArtlistScopeTabBar
import ceui.pixiv.ui.artlist.artlistSectionHeader
import ceui.pixiv.ui.common.IllustDetailFeedPagination
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.NovelFeedItem
import ceui.pixiv.ui.common.UserFeedFragment
import ceui.pixiv.ui.common.UserFeedItem
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.ArtistRankFeedSource
import ceui.pixiv.ui.recommend.BookmarkRankFeedSource
import ceui.pixiv.ui.recommend.RESTRICT_SFW
import ceui.pixiv.ui.recommend.RankType
import ceui.pixiv.ui.recommend.RankUpgradeSheet
import ceui.pixiv.ui.recommend.applyRankPreviewGate
import ceui.pixiv.ui.recommend.isRankPreviewGated
import ceui.pixiv.ui.recommend.observeRankEntitlement
import ceui.pixiv.ui.recommend.rankUpgradeFooterRenderer
import ceui.pixiv.ui.recommend.showRankUpgradeSheet
import ceui.pixiv.ui.recommend.trackRankGateActionBlock
import ceui.pixiv.ui.usage.EntitlementSnapshot
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import ceui.pixiv.witstudio.widget.WitLiquidGlassLayout
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import ceui.pixiv.witstudio.widget.WitScrollEdgeBlurView
import com.google.android.flexbox.FlexWrap
import com.google.android.flexbox.FlexboxLayout
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class CorpusSearchScope(val argKey: String) {
    WORKS(CorpusNavigation.SEARCH_TAB_WORKS),
    ARTISTS(CorpusNavigation.SEARCH_TAB_ARTISTS),
    CORPUS(CorpusNavigation.SEARCH_TAB_CORPUS),
    ;

    companion object {
        fun fromArg(raw: String?): CorpusSearchScope =
            entries.firstOrNull { it.argKey == raw } ?: WORKS
    }
}

enum class CorpusSearchSelectorMode { KEYWORD, TAG }

data class CorpusSearchUiState(
    val scope: CorpusSearchScope = CorpusSearchScope.WORKS,
    val submittedQuery: String = "",
    // V2 Works filters
    val workType: String = RankType.ILLUST,
    val workRestrict: String? = null,
    val workAi: String? = null,
    val workLength: String? = null,
    val workTag: String? = null,
    val workMonth: String? = null,
    val workYear: String? = null,
    val v2Incomplete: Boolean = false,
    // V2 Artist filters
    val artistSort: String = "total",
    // Main Corpus filters
    val corpusMode: CorpusSearchSelectorMode = CorpusSearchSelectorMode.KEYWORD,
    val corpusKind: CorpusWorkKind = CorpusWorkKind.ILLUST,
    val corpusSort: CorpusWorkSort = CorpusWorkSort.POPULAR,
    val corpusMinBookmarks: Int = 0,
    val corpusExcludeAi: Boolean = false,
) {
    val activeV2AdvancedCount: Int
        get() = listOf(
            workAi.takeIf { workType != RankType.NOVEL },
            workLength.takeIf { workType == RankType.NOVEL },
            workTag,
            workMonth,
            workYear,
        ).count { !it.isNullOrBlank() }

    fun toCorpusWorksQuery(): CorpusWorksQuery {
        val sel = when (corpusMode) {
            CorpusSearchSelectorMode.KEYWORD -> CorpusSelector.Keyword(submittedQuery)
            CorpusSearchSelectorMode.TAG -> CorpusSelector.Tag(submittedQuery)
        }
        return CorpusWorksQuery(
            selector = sel,
            kind = corpusKind,
            sort = corpusSort.effectiveFor(sel),
            minBookmarks = corpusMinBookmarks,
            excludeAi = corpusExcludeAi,
        )
    }

    fun v2RequiredTier(): MembershipTier = FirstPartyApiSupport.v2WorksRequiredTier(
        month = workMonth,
        year = workYear,
        tag = workTag,
        length = workLength.takeIf { workType == RankType.NOVEL },
    )

    fun v2GateRoute(): TemplateRoute = v2GateRouteFor(workYear)

    fun artistGateRoute(): TemplateRoute =
        if (artistSort == "avg") TemplateRoute.ARTIST_AVG_RANK else TemplateRoute.CORPUS_SEARCH

    companion object {
        fun v2GateRouteFor(year: String?): TemplateRoute =
            if (!year.isNullOrBlank()) TemplateRoute.YEAR_RANK else TemplateRoute.CORPUS_SEARCH
    }
}

@HiltViewModel
class CorpusSearchViewModel @Inject constructor() : ViewModel() {

    private val _state = MutableStateFlow(CorpusSearchUiState())
    val state: StateFlow<CorpusSearchUiState> = _state.asStateFlow()

    private var initialized = false
    private var initialQueryConsumed = false
    private var initialScopeTracked = false
    var pendingInitialQuery: String? = null
        private set

    fun consumeInitialScopeTrack(): Boolean {
        if (initialScopeTracked) return false
        initialScopeTracked = true
        return true
    }

    fun applyInitialArgs(args: Bundle?) {
        if (initialized) return
        initialized = true
        val globalR18Off = corpusMaxRestrict() == 0
        val initialScope = CorpusSearchScope.fromArg(args?.getString(CorpusNavigation.ARG_SEARCH_TAB))
        val initialType = args?.getString(CorpusNavigation.ARG_SEARCH_TYPE)
            ?.takeIf { it in RankType.ALL }
            ?: RankType.ILLUST
        val initialAi = args?.getString(CorpusNavigation.ARG_SEARCH_AI)
            ?.takeIf { initialType != RankType.NOVEL }
        val initialRestrict = when {
            globalR18Off -> RESTRICT_SFW
            else -> args?.getString(CorpusNavigation.ARG_SEARCH_RESTRICT)
        }
        val initialArtistSort = if (args?.getString(CorpusNavigation.ARG_SEARCH_ARTIST_SORT) == "avg") "avg" else "total"
        pendingInitialQuery = args?.getString(CorpusNavigation.ARG_SEARCH_QUERY)?.trim()?.takeIf { it.isNotEmpty() }
        _state.value = CorpusSearchUiState(
            scope = initialScope,
            submittedQuery = "",
            workType = initialType,
            workRestrict = initialRestrict,
            workAi = initialAi,
            artistSort = initialArtistSort,
        )
    }

    fun consumePendingInitialQuery(): String? {
        if (initialQueryConsumed) return null
        initialQueryConsumed = true
        val q = pendingInitialQuery
        pendingInitialQuery = null
        return q
    }

    fun setV2Incomplete(incomplete: Boolean) {
        _state.update { if (it.v2Incomplete == incomplete) it else it.copy(v2Incomplete = incomplete) }
    }

    fun update(transform: (CorpusSearchUiState) -> CorpusSearchUiState) {
        _state.update(transform)
    }
}

/**
 * Unified 2026 First-Party Server Search Workspace (`TemplateRoute.CORPUS_SEARCH`).
 *
 * Designed in the exact visual language of `ArtlistsFragment`:
 * - `WitLiquidGlassLayout` + `WitScrollEdgeBlurView(HARD)` frosted top chrome
 * - Recessed search capsule with explicit submit (rejects empty / overlong / withheld queries,
 *   never fires network calls per keystroke!)
 * - Pure typographic underline scope tabs (`作品` · `画师` · `词库`)
 * - Mode-aware split filter bar with sliding segmented controls & `WitLiquidGlassMenu` dropdowns
 */
@AndroidEntryPoint
class CorpusSearchFragment : Fragment(), CorpusV2FilterSheet.Host, CorpusResetFilterHost {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    @Inject lateinit var settingsProvider: SettingsProvider

    private val model: CorpusSearchViewModel by viewModels()

    private var glassRoot: WitLiquidGlassLayout? = null
    private var topEdgeBlur: WitScrollEdgeBlurView? = null
    private var topChrome: LinearLayout? = null
    private var searchInput: EditText? = null
    private var clearBtn: ImageView? = null
    private var errorLabel: TextView? = null
    private var scopeTabBar: ArtlistScopeTabBar? = null
    private var subFilterHost: FrameLayout? = null
    private var incompleteBanner: TextView? = null
    private var resultsHost: FrameLayout? = null
    private var landingScroll: NestedScrollView? = null
    private var landingSuggestionsFlow: FlexboxLayout? = null
    private var activeMenu: WitLiquidGlassMenu? = null

    private var renderedSubFilterScope: CorpusSearchScope? = null
    private var v2TypeControl: ArtlistRatingSegmentedControl? = null
    private var v2RestrictTrigger: ArtlistDropdownTrigger? = null
    private var v2MoreTrigger: ArtlistDropdownTrigger? = null
    private var artistSortControl: ArtlistRatingSegmentedControl? = null
    private var corpusModeControl: ArtlistRatingSegmentedControl? = null
    private var corpusFilterToolbar: CorpusFilterToolbarView? = null

    private var statusBarInset = 0
    private var navBarInset = 0
    private var topChromeHeightPx = 0
    private var mountedResultKey: String? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val pageBg = ctx.color(R.color.v3_bg)

        val root = WitLiquidGlassLayout(ctx).apply {
            setBackgroundColor(pageBg)
        }.also { glassRoot = it }

        // Child 0: Content stage (results / pre-search editorial landing)
        val contentStage = FrameLayout(ctx).apply {
            setBackgroundColor(pageBg)
        }
        val resContainer = FrameLayout(ctx).apply {
            id = R.id.corpus_search_results_host
            isVisible = false
        }.also { resultsHost = it }
        val landing = buildLandingView(ctx, palette).also { landingScroll = it }

        contentStage.addView(resContainer, FrameLayout.LayoutParams(-1, -1))
        contentStage.addView(landing, FrameLayout.LayoutParams(-1, -1))
        root.addView(contentStage, FrameLayout.LayoutParams(-1, -1))

        // Child 1: Hard ScrollEdgeBlur behind top chrome
        val edgeBlur = WitScrollEdgeBlurView(ctx).apply {
            style = WitScrollEdgeBlurView.Style.HARD
            scrimColor = pageBg
            isOpaqueHeaderFallback = true
        }.also { topEdgeBlur = it }
        root.addView(edgeBlur, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // Child 2: Floating Top Chrome (Search Row + Validation + Scope Tabs + Sub-Filter Bar + Incomplete Banner)
        val chrome = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
        }.also { topChrome = it }

        val searchRow = buildSearchRow(ctx, palette)
        chrome.addView(searchRow, LinearLayout.LayoutParams(-1, -2))

        val err = ctx.label("", 12f, 500, ctx.color(R.color.v3_danger)).apply {
            setPadding(ctx.dp(56), 0, ctx.dp(16), ctx.dp(6))
            isVisible = false
        }.also { errorLabel = it }
        chrome.addView(err, LinearLayout.LayoutParams(-1, -2))

        val tabs = ArtlistScopeTabBar(
            context = ctx,
            labels = listOf(
                ctx.getString(R.string.corpus_search_tab_works),
                ctx.getString(R.string.corpus_search_tab_artists),
                ctx.getString(R.string.corpus_search_tab_corpus),
            ),
            showDivider = true,
            onSelect = { idx ->
                val prev = model.state.value
                val nextScope = CorpusSearchScope.entries.getOrElse(idx) { CorpusSearchScope.WORKS }
                if (prev.scope == nextScope) return@ArtlistScopeTabBar
                val tier = entitlements.currentCorpusUserTier()
                analytics.corpusTabSelect(
                    scope = nextScope.toAnalyticsScope(),
                    trigger = Analytics.CorpusTabTrigger.SELECT,
                    currentTier = tier,
                )
                model.update { it.copy(scope = nextScope, v2Incomplete = false) }
                errorLabel?.isVisible = false
                val cur = model.state.value.submittedQuery
                if (cur.isNotBlank()) {
                    // Re-validate length when switching between Corpus (128) and V2 (64)
                    val limit = maxCharsFor(nextScope)
                    val updatedState = model.state.value
                    val submode = searchSubmodeOf(updatedState)
                    val terms = corpusQueryTermCount(cur)
                    if (cur.length > limit) {
                        analytics.corpusSearch(
                            scope = nextScope.toAnalyticsScope(),
                            trigger = Analytics.CorpusSearchTrigger.SCOPE_SWITCH,
                            outcome = Analytics.CorpusSearchOutcome.TOO_LONG,
                            currentTier = tier,
                            submode = submode,
                            termCount = terms,
                        )
                        showValidationError(ctx.getString(R.string.corpus_search_error_too_long, limit))
                    } else {
                        analytics.corpusSearch(
                            scope = nextScope.toAnalyticsScope(),
                            trigger = Analytics.CorpusSearchTrigger.SCOPE_SWITCH,
                            outcome = Analytics.CorpusSearchOutcome.SUBMITTED,
                            currentTier = tier,
                            submode = submode,
                            termCount = terms,
                        )
                    }
                }
            },
        ).also { scopeTabBar = it }
        chrome.addView(tabs, LinearLayout.LayoutParams(-1, -2))

        val subHost = FrameLayout(ctx).also { subFilterHost = it }
        chrome.addView(subHost, LinearLayout.LayoutParams(-1, -2))

        val banner = ctx.label(
            ctx.getString(R.string.corpus_search_incomplete_banner),
            11.5f,
            500,
            palette.textAccent,
        ).apply {
            setPadding(ctx.dp(16), ctx.dp(7), ctx.dp(16), ctx.dp(7))
            setBackgroundColor(ColorUtils.compositeColors(palette.alpha10, pageBg))
            isVisible = false
        }.also { incompleteBanner = it }
        chrome.addView(banner, LinearLayout.LayoutParams(-1, -2))

        root.addView(chrome, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        chrome.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val h = bottom - top
            if (h > 0 && h != topChromeHeightPx) {
                topChromeHeightPx = h
                applyTopChromeMetrics()
            }
        }
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        model.applyInitialArgs(arguments)
        sanitizeGatedFiltersIfNeeded(entitlements.currentSnapshot())
        syncGlassQuality()
        applyStatusBarAppearance()

        val initial = model.state.value
        scopeTabBar?.select(initial.scope.ordinal, animate = false)
        if (model.consumeInitialScopeTrack()) {
            analytics.corpusTabSelect(
                scope = initial.scope.toAnalyticsScope(),
                trigger = Analytics.CorpusTabTrigger.INITIAL,
                currentTier = entitlements.currentCorpusUserTier(),
            )
        }
        val initialPending = model.consumePendingInitialQuery()
        if (initialPending != null) {
            searchInput?.setText(initialPending)
            searchInput?.setSelection(initialPending.length)
            submitInputQuery(Analytics.CorpusSearchTrigger.NAVIGATION)
        } else if (initial.submittedQuery.isNotBlank()) {
            searchInput?.setText(initial.submittedQuery)
            searchInput?.setSelection(initial.submittedQuery.length)
        }

        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            statusBarInset = bars.top
            navBarInset = bars.bottom
            topChrome?.updatePadding(top = bars.top)
            applyTopChromeMetrics()
            insets
        }
        ViewCompat.requestApplyInsets(view)

        loadQuickSuggestions()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    model.state.collect { state ->
                        renderState(state)
                    }
                }
                launch {
                    entitlements.snapshot.collect { snapshot ->
                        sanitizeGatedFiltersIfNeeded(snapshot)
                        renderState(model.state.value)
                    }
                }
                launch {
                    SessionManager.loggedInAccount.asFlow().collect {
                        renderState(model.state.value)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        syncGlassQuality()
        applyStatusBarAppearance()
        if (corpusMaxRestrict() == 0 && model.state.value.workRestrict != RESTRICT_SFW) {
            model.update { it.copy(workRestrict = RESTRICT_SFW, v2Incomplete = false) }
        }
    }

    private fun applyStatusBarAppearance() {
        val ctx = context ?: return
        val palette = V3Palette.from(ctx)
        activity?.window?.let { window ->
            WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = !palette.isDark
        }
    }

    override fun onDestroyView() {
        activeMenu?.dismiss()
        activeMenu = null
        corpusFilterToolbar?.dismissMenus()
        corpusFilterToolbar = null
        v2TypeControl = null
        v2RestrictTrigger = null
        v2MoreTrigger = null
        artistSortControl = null
        corpusModeControl = null
        renderedSubFilterScope = null
        glassRoot = null
        topEdgeBlur = null
        topChrome = null
        searchInput = null
        clearBtn = null
        errorLabel = null
        scopeTabBar = null
        subFilterHost = null
        incompleteBanner = null
        resultsHost = null
        landingScroll = null
        landingSuggestionsFlow = null
        mountedResultKey = null
        super.onDestroyView()
    }

    override fun onApplyV2AdvancedFilters(
        ai: String?,
        length: String?,
        tag: String?,
        month: String?,
        year: String?,
    ) {
        val current = model.state.value
        val effectiveLength = length.takeIf { current.workType == RankType.NOVEL }
        val requiredTier = FirstPartyApiSupport.v2WorksRequiredTier(
            month = month,
            year = year,
            tag = tag,
            length = effectiveLength,
        )
        if (requiredTier != MembershipTier.FREE && !entitlements.hasAccess(requiredTier)) {
            val gateRoute = CorpusSearchUiState.v2GateRouteFor(year)
            if (showRankUpgradeSheet(gateRoute, RankUpgradeSheet.Trigger.PICKER)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = gateRoute,
                    trigger = Analytics.RankGateTrigger.PICKER,
                    method = Analytics.RankGateBlockMethod.PICKER,
                )
            }
            return
        }
        val updated = current.copy(
            workAi = ai,
            workLength = effectiveLength,
            workTag = tag,
            workMonth = month,
            workYear = year,
            v2Incomplete = false,
        )
        model.update { updated }

        val tier = entitlements.currentCorpusUserTier()
        analytics.corpusFilter(
            scope = Analytics.CorpusScope.WORKS,
            key = Analytics.CorpusFilterKey.ADVANCED_SHEET,
            value = Analytics.CorpusFilterValue.APPLY,
            currentTier = tier,
            method = Analytics.CorpusFilterMethod.SHEET,
            itemCount = updated.activeV2AdvancedCount,
        )
        if (current.workType != RankType.NOVEL && ai != current.workAi) {
            analytics.corpusFilter(
                scope = Analytics.CorpusScope.WORKS,
                key = Analytics.CorpusFilterKey.AI,
                value = v2AiToFilterValue(ai),
                currentTier = tier,
                method = Analytics.CorpusFilterMethod.SHEET,
            )
        }
        if (current.workType == RankType.NOVEL && effectiveLength != current.workLength) {
            analytics.corpusFilter(
                scope = Analytics.CorpusScope.WORKS,
                key = Analytics.CorpusFilterKey.LENGTH,
                value = v2LengthToFilterValue(effectiveLength),
                currentTier = tier,
                method = Analytics.CorpusFilterMethod.SHEET,
            )
        }
        if (tag != current.workTag) {
            analytics.corpusFilter(
                scope = Analytics.CorpusScope.WORKS,
                key = Analytics.CorpusFilterKey.TAG,
                value = if (tag.isNullOrBlank()) Analytics.CorpusFilterValue.CLEAR else Analytics.CorpusFilterValue.SET,
                currentTier = tier,
                method = Analytics.CorpusFilterMethod.SHEET,
            )
        }
        if (month != current.workMonth || year != current.workYear) {
            val timeValue = when {
                !month.isNullOrBlank() -> Analytics.CorpusFilterValue.MONTH
                !year.isNullOrBlank() -> Analytics.CorpusFilterValue.YEAR
                else -> Analytics.CorpusFilterValue.ANY
            }
            analytics.corpusFilter(
                scope = Analytics.CorpusScope.WORKS,
                key = Analytics.CorpusFilterKey.TIME,
                value = timeValue,
                currentTier = tier,
                method = Analytics.CorpusFilterMethod.SHEET,
            )
        }
    }

    private fun sanitizeGatedFiltersIfNeeded(snapshot: EntitlementSnapshot) {
        val hasPro = snapshot.hasRankAccess(MembershipTier.PRO)
        val hasMax = snapshot.hasRankAccess(MembershipTier.MAX)
        model.update { cur ->
            var next = cur
            if (!hasPro && (next.workMonth != null || next.workTag != null || next.workLength != null)) {
                next = next.copy(workMonth = null, workTag = null, workLength = null, v2Incomplete = false)
            }
            if (!hasMax) {
                if (next.workYear != null) {
                    next = next.copy(workYear = null, v2Incomplete = false)
                }
                if (next.artistSort == "avg") {
                    next = next.copy(artistSort = "total")
                }
                if (!next.toCorpusWorksQuery().allowsFirstPagePreview()) {
                    next = next.copy(
                        corpusKind = CorpusWorkKind.ILLUST,
                        corpusSort = CorpusWorkSort.POPULAR,
                        corpusMinBookmarks = 0,
                        corpusExcludeAi = false,
                    )
                }
            }
            next
        }
    }

    private fun updateCorpusFilterOrGate(
        filterKey: Analytics.CorpusFilterKey,
        filterValue: Analytics.CorpusFilterValue,
        method: Analytics.CorpusFilterMethod,
        transform: (CorpusSearchUiState) -> CorpusSearchUiState,
    ) {
        val current = model.state.value
        val candidate = transform(current)
        if (candidate == current) return
        if (!entitlements.hasAccess(MembershipTier.MAX) && !candidate.toCorpusWorksQuery().allowsFirstPagePreview()) {
            if (showRankUpgradeSheet(TemplateRoute.CORPUS_LIBRARY, RankUpgradeSheet.Trigger.PICKER)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = TemplateRoute.CORPUS_LIBRARY,
                    trigger = Analytics.RankGateTrigger.PICKER,
                    method = Analytics.RankGateBlockMethod.PICKER,
                )
            }
            corpusFilterToolbar?.bind(current.toCorpusWorksQuery(), animate = true)
            return
        }
        analytics.corpusFilter(
            scope = Analytics.CorpusScope.CORPUS,
            key = filterKey,
            value = filterValue,
            currentTier = entitlements.currentCorpusUserTier(),
            method = method,
        )
        model.update { candidate }
    }

    override fun onResetCorpusFilters() {
        resetCorpusFiltersWithAnalytics(Analytics.CorpusFilterMethod.EMPTY_STATE)
    }

    private fun resetCorpusFiltersWithAnalytics(method: Analytics.CorpusFilterMethod) {
        analytics.corpusFilter(
            scope = Analytics.CorpusScope.CORPUS,
            key = Analytics.CorpusFilterKey.RESET,
            value = Analytics.CorpusFilterValue.RESET,
            currentTier = entitlements.currentCorpusUserTier(),
            method = method,
        )
        model.update {
            it.copy(
                corpusSort = CorpusWorkSort.POPULAR,
                corpusMinBookmarks = 0,
                corpusExcludeAi = false,
            )
        }
    }

    private fun buildSearchRow(ctx: Context, palette: V3Palette): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(6), ctx.dp(6), ctx.dp(12), ctx.dp(4))
        }
        val backBtn = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_toolbar_back_24)
            imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_1))
            setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(12))
            background = ctx.ripple(null, shape(ctx.dpF(999f), Color.WHITE))
            isClickable = true
            isFocusable = true
            pressScale(0.92f)
            contentDescription = ctx.getString(R.string.artlist_detail_back)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                activity?.onBackPressedDispatcher?.onBackPressed()
            }
        }
        row.addView(backBtn, LinearLayout.LayoutParams(ctx.dp(46), ctx.dp(46)))

        val input = EditText(ctx).apply {
            background = null
            setTextColor(ctx.color(R.color.v3_text_1))
            setHintTextColor(ctx.color(R.color.v3_text_2))
            textSize = 14.5f
            typeface = ctx.v3Font(500)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(ctx.dp(6), ctx.dp(8), ctx.dp(4), ctx.dp(8))
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    submitInputQuery(Analytics.CorpusSearchTrigger.IME_ACTION)
                    true
                } else {
                    false
                }
            }
        }.also { searchInput = it }

        val clear = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_close_black_24dp)
            imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_2))
            setPadding(ctx.dp(7), ctx.dp(7), ctx.dp(7), ctx.dp(7))
            isVisible = false
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val hadQuery = !input.text.isNullOrBlank() || model.state.value.submittedQuery.isNotBlank()
                input.text?.clear()
                errorLabel?.isVisible = false
                model.update { it.copy(submittedQuery = "", v2Incomplete = false) }
                if (hadQuery) {
                    analytics.corpusFeedAction(
                        scope = model.state.value.scope.toAnalyticsScope(),
                        action = Analytics.CorpusFeedAction.CLEAR_SEARCH,
                        currentTier = entitlements.currentCorpusUserTier(),
                    )
                }
            }
        }.also { clearBtn = it }

        input.doAfterTextChanged { text ->
            clear.isVisible = !text.isNullOrEmpty()
            errorLabel?.isVisible = false
        }

        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(40)
            setPadding(ctx.dp(12), 0, ctx.dp(6), 0)
            background = shape(
                ctx.dpF(999f),
                ColorUtils.compositeColors(palette.alpha08, ctx.color(R.color.v3_bg)),
                palette.cardHairline,
                ctx.hairlinePx(),
            )
            addView(
                ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_search_black_24dp)
                    imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_2))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(ctx.dp(17), ctx.dp(17)),
            )
            addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            addView(clear, LinearLayout.LayoutParams(ctx.dp(32), ctx.dp(32)))
        }
        row.addView(pill, LinearLayout.LayoutParams(0, -2, 1f))

        val submitBtn = ctx.label(
            ctx.getString(R.string.corpus_search_submit),
            13.5f,
            700,
            palette.onPrimary,
        ).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(40)
            setPadding(ctx.dp(15), ctx.dp(8), ctx.dp(15), ctx.dp(8))
            background = ctx.ripple(
                palette.pillPrimary(ctx.dpF(999f)),
                shape(ctx.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                submitInputQuery(Analytics.CorpusSearchTrigger.SUBMIT_BUTTON)
            }
        }
        row.addView(submitBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.dp(8) })
        return row
    }

    private fun buildLandingView(ctx: Context, palette: V3Palette): NestedScrollView {
        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(20), ctx.dp(16), ctx.dp(32))
        }
        val infoCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(18), ctx.dp(18), ctx.dp(18), ctx.dp(18))
            background = shape(
                ctx.dpF(22f),
                ColorUtils.compositeColors(palette.alpha08, palette.cardFill),
                palette.cardHairline,
                ctx.hairlinePx(),
            )
            addView(
                ctx.label(ctx.getString(R.string.corpus_search_landing_title), 17f, 700, ctx.color(R.color.v3_text_1)),
                LinearLayout.LayoutParams(-1, -2),
            )
            addView(
                ctx.label(ctx.getString(R.string.corpus_search_landing_desc), 13.5f, 400, ctx.color(R.color.v3_text_2)).apply {
                    lineHeightRatio(1.45f)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(6) },
            )
        }
        column.addView(infoCard, LinearLayout.LayoutParams(-1, -2))

        column.addView(
            ctx.artlistSectionHeader(ctx.getString(R.string.corpus_search_landing_suggestions)),
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = ctx.dp(20)
                bottomMargin = ctx.dp(10)
            },
        )
        val flow = FlexboxLayout(ctx).apply { flexWrap = FlexWrap.WRAP }.also { landingSuggestionsFlow = it }
        column.addView(flow, LinearLayout.LayoutParams(-1, -2))

        val centered = object : FrameLayout(ctx) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = minOf(MeasureSpec.getSize(widthMeasureSpec), ctx.dp(ARTLIST_CONTENT_MAX_WIDTH_DP))
                if (column.layoutParams.width != capped) {
                    column.layoutParams.width = capped
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            addView(column, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
        }
        return NestedScrollView(ctx).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            addView(centered, ViewGroup.LayoutParams(-1, -2))
        }
    }

    private fun loadQuickSuggestions() {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val suggestions = withContext(Dispatchers.IO) {
                val dao = AppDatabase.getAppDatabase(appCtx).searchDao()
                val muted = runCatching { IllustNovelFilter.getMutedTags() }.getOrElse { emptyList() }
                val pinned = CorpusTopicSupport.extractTopicTagsFromPinned(dao.getAllPinned(), muted)
                val history = CorpusTopicSupport.extractTopicTagsFromHistory(dao.getRecentUnpinned(20), muted)
                CorpusChannelStore.sanitizeTags(pinned + history, muted, checkRisk = true).take(14)
            }
            if (!isAdded) return@launch
            val flow = landingSuggestionsFlow ?: return@launch
            val palette = V3Palette.from(ctx)
            flow.removeAllViews()
            suggestions.forEach { term ->
                val chip = ctx.label(term, 13f, 600, ctx.color(R.color.v3_text_1)).apply {
                    setPadding(ctx.dp(13), ctx.dp(8), ctx.dp(13), ctx.dp(8))
                    background = ctx.ripple(
                        shape(ctx.dpF(999f), palette.alpha08, palette.cardHairline, ctx.hairlinePx()),
                        shape(ctx.dpF(999f), Color.WHITE),
                    )
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    isClickable = true
                    isFocusable = true
                    pressScale(0.95f)
                    setOnClickListener { v ->
                        WitHaptics.tick(v)
                        searchInput?.setText(term)
                        searchInput?.setSelection(term.length)
                        submitInputQuery(Analytics.CorpusSearchTrigger.QUICK_SUGGESTION)
                    }
                }
                flow.addView(
                    chip,
                    FlexboxLayout.LayoutParams(-2, -2).apply {
                        marginEnd = ctx.dp(8)
                        bottomMargin = ctx.dp(8)
                    },
                )
            }
        }
    }

    private fun maxCharsFor(scope: CorpusSearchScope): Int = when (scope) {
        CorpusSearchScope.WORKS, CorpusSearchScope.ARTISTS -> FirstPartyApiSupport.V2_MAX_QUERY_CHARS
        CorpusSearchScope.CORPUS -> FirstPartyApiSupport.CORPUS_MAX_SELECTOR_CHARS
    }

    private fun searchSubmodeOf(state: CorpusSearchUiState): Analytics.CorpusSearchSubmode = when (state.scope) {
        CorpusSearchScope.WORKS -> v2WorkTypeToSubmode(state.workType)
        CorpusSearchScope.ARTISTS -> artistSortToSubmode(state.artistSort)
        CorpusSearchScope.CORPUS -> corpusModeToSubmode(state.corpusMode)
    }

    private fun submitInputQuery(trigger: Analytics.CorpusSearchTrigger) {
        val ctx = context ?: return
        val raw = searchInput?.text?.toString().orEmpty()
        val stateSnapshot = model.state.value
        val scope = stateSnapshot.scope
        val maxChars = maxCharsFor(scope)
        val tier = entitlements.currentCorpusUserTier()
        val submode = searchSubmodeOf(stateSnapshot)
        val termCount = corpusQueryTermCount(raw)
        activity?.let { Common.hideKeyboard(it) }
        viewLifecycleOwner.lifecycleScope.launch {
            when (val result = FirstPartyApiSupport.validateQueryOffMain(raw, maxChars)) {
                FirstPartyQueryValidation.Empty -> {
                    analytics.corpusSearch(
                        scope = scope.toAnalyticsScope(),
                        trigger = trigger,
                        outcome = Analytics.CorpusSearchOutcome.EMPTY,
                        currentTier = tier,
                        submode = submode,
                    )
                    showValidationError(ctx.getString(R.string.corpus_search_error_empty))
                }
                is FirstPartyQueryValidation.TooLong -> {
                    analytics.corpusSearch(
                        scope = scope.toAnalyticsScope(),
                        trigger = trigger,
                        outcome = Analytics.CorpusSearchOutcome.TOO_LONG,
                        currentTier = tier,
                        submode = submode,
                        termCount = termCount,
                    )
                    showValidationError(ctx.getString(R.string.corpus_search_error_too_long, result.maxChars))
                }
                FirstPartyQueryValidation.InvalidCharacters -> {
                    analytics.corpusSearch(
                        scope = scope.toAnalyticsScope(),
                        trigger = trigger,
                        outcome = Analytics.CorpusSearchOutcome.INVALID_CHARS,
                        currentTier = tier,
                        submode = submode,
                        termCount = termCount,
                    )
                    showValidationError(ctx.getString(R.string.corpus_search_error_invalid))
                }
                is FirstPartyQueryValidation.Withheld -> {
                    analytics.corpusSearch(
                        scope = scope.toAnalyticsScope(),
                        trigger = trigger,
                        outcome = Analytics.CorpusSearchOutcome.WITHHELD,
                        currentTier = tier,
                        submode = submode,
                        termCount = termCount,
                    )
                    showValidationError(ctx.getString(R.string.search_results_withheld_notice, result.query))
                }
                is FirstPartyQueryValidation.Valid -> {
                    errorLabel?.isVisible = false
                    analytics.corpusSearch(
                        scope = scope.toAnalyticsScope(),
                        trigger = trigger,
                        outcome = Analytics.CorpusSearchOutcome.SUBMITTED,
                        currentTier = tier,
                        submode = submode,
                        termCount = corpusQueryTermCount(result.query),
                    )
                    model.update { it.copy(submittedQuery = result.query, v2Incomplete = false) }
                }
            }
        }
    }

    private fun showValidationError(message: String) {
        errorLabel?.text = message
        errorLabel?.isVisible = true
    }

    private fun renderState(state: CorpusSearchUiState) {
        val ctx = context ?: return
        searchInput?.hint = when (state.scope) {
            CorpusSearchScope.WORKS -> ctx.getString(R.string.corpus_search_hint_works)
            CorpusSearchScope.ARTISTS -> ctx.getString(R.string.corpus_search_hint_artists)
            CorpusSearchScope.CORPUS -> ctx.getString(R.string.corpus_search_hint_corpus)
        }
        incompleteBanner?.isVisible = state.scope == CorpusSearchScope.WORKS &&
            state.submittedQuery.isNotBlank() &&
            state.v2Incomplete

        renderSubFilterBar(ctx, state)

        val query = state.submittedQuery
        val maxChars = maxCharsFor(state.scope)
        if (query.isBlank() || query.length > maxChars) {
            landingScroll?.isVisible = true
            resultsHost?.isVisible = false
            return
        }

        landingScroll?.isVisible = false
        resultsHost?.isVisible = true
        mountResultFragmentIfNeeded(state)
    }

    private fun renderSubFilterBar(ctx: Context, state: CorpusSearchUiState) {
        val host = subFilterHost ?: return
        val isNewScope = renderedSubFilterScope != state.scope
        if (isNewScope) {
            activeMenu?.dismiss()
            activeMenu = null
            corpusFilterToolbar?.dismissMenus()
            corpusFilterToolbar = null
            v2TypeControl = null
            v2RestrictTrigger = null
            v2MoreTrigger = null
            artistSortControl = null
            corpusModeControl = null
            host.removeAllViews()
            renderedSubFilterScope = state.scope
            val palette = V3Palette.from(ctx)

            when (state.scope) {
                CorpusSearchScope.WORKS -> {
                    val bar = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(ctx.dp(16), ctx.dp(6), ctx.dp(12), ctx.dp(6))
                    }
                    val typeControl = ArtlistRatingSegmentedControl(
                        context = ctx,
                        options = listOf(
                            ArtlistRatingSegmentedControl.Option(RankType.ILLUST, ctx.getString(R.string.type_illust)),
                            ArtlistRatingSegmentedControl.Option(RankType.MANGA, ctx.getString(R.string.type_manga)),
                            ArtlistRatingSegmentedControl.Option(RankType.NOVEL, ctx.getString(R.string.type_novel)),
                        ),
                        onSelect = { nextType ->
                            if (model.state.value.workType == nextType) return@ArtlistRatingSegmentedControl
                            analytics.corpusFilter(
                                scope = Analytics.CorpusScope.WORKS,
                                key = Analytics.CorpusFilterKey.WORK_TYPE,
                                value = v2WorkTypeToFilterValue(nextType),
                                currentTier = entitlements.currentCorpusUserTier(),
                                method = Analytics.CorpusFilterMethod.CONTROL,
                            )
                            model.update {
                                it.copy(
                                    workType = nextType,
                                    workAi = if (nextType == RankType.NOVEL) null else it.workAi,
                                    workLength = if (nextType == RankType.NOVEL) it.workLength else null,
                                    v2Incomplete = false,
                                )
                            }
                        },
                    ).also { v2TypeControl = it }
                    bar.addView(typeControl, LinearLayout.LayoutParams(-2, -2))
                    bar.addView(
                        View(ctx),
                        LinearLayout.LayoutParams(ctx.dp(8), 1, 1f),
                    )

                    val restrictTrigger = ArtlistDropdownTrigger(ctx).apply {
                        setOnClickListener { openRestrictMenu(this, model.state.value.workRestrict) }
                    }.also { v2RestrictTrigger = it }
                    bar.addView(restrictTrigger, LinearLayout.LayoutParams(-2, -2))

                    val moreTrigger = ArtlistDropdownTrigger(ctx).apply {
                        setOnClickListener {
                            val cur = model.state.value
                            CorpusV2FilterSheet.show(
                                fm = childFragmentManager,
                                type = cur.workType,
                                ai = cur.workAi,
                                length = cur.workLength,
                                tag = cur.workTag,
                                month = cur.workMonth,
                                year = cur.workYear,
                            )
                        }
                    }.also { v2MoreTrigger = it }
                    bar.addView(moreTrigger, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.dp(4) })

                    val barScroller = HorizontalScrollView(ctx).apply {
                        isFillViewport = true
                        isHorizontalScrollBarEnabled = false
                        overScrollMode = View.OVER_SCROLL_NEVER
                        addView(bar, FrameLayout.LayoutParams(-2, -2))
                    }
                    val wrap = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(barScroller, LinearLayout.LayoutParams(-1, -2))
                        addView(View(ctx).apply { setBackgroundColor(palette.cardHairline) }, LinearLayout.LayoutParams(-1, ctx.hairlinePx()))
                    }
                    host.addView(wrap, FrameLayout.LayoutParams(-1, -2))
                }

                CorpusSearchScope.ARTISTS -> {
                    val wrap = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                    }
                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(ctx.dp(16), ctx.dp(6), ctx.dp(16), ctx.dp(4))
                    }
                    val sortControl = ArtlistRatingSegmentedControl(
                        context = ctx,
                        options = listOf(
                            ArtlistRatingSegmentedControl.Option("total", ctx.getString(R.string.corpus_search_artist_sort_total)),
                            ArtlistRatingSegmentedControl.Option("avg", ctx.getString(R.string.corpus_search_artist_sort_avg)),
                        ),
                        onSelect = { nextSort ->
                            if (model.state.value.artistSort == nextSort) return@ArtlistRatingSegmentedControl
                            val required = FirstPartyApiSupport.v2ArtistsRequiredTier(nextSort)
                            if (required != MembershipTier.FREE && !entitlements.hasAccess(required)) {
                                if (showRankUpgradeSheet(TemplateRoute.ARTIST_AVG_RANK, RankUpgradeSheet.Trigger.PICKER)) {
                                    trackRankGateActionBlock(
                                        analytics = analytics,
                                        entitlements = entitlements,
                                        route = TemplateRoute.ARTIST_AVG_RANK,
                                        trigger = Analytics.RankGateTrigger.PICKER,
                                        method = Analytics.RankGateBlockMethod.PICKER,
                                    )
                                }
                                artistSortControl?.selectKey(model.state.value.artistSort, animate = true)
                            } else {
                                analytics.corpusFilter(
                                    scope = Analytics.CorpusScope.ARTISTS,
                                    key = Analytics.CorpusFilterKey.ARTIST_SORT,
                                    value = artistSortToFilterValue(nextSort),
                                    currentTier = entitlements.currentCorpusUserTier(),
                                    method = Analytics.CorpusFilterMethod.CONTROL,
                                )
                                model.update { it.copy(artistSort = nextSort) }
                            }
                        },
                    ).also { artistSortControl = it }
                    row.addView(sortControl, LinearLayout.LayoutParams(-2, -2))
                    wrap.addView(row, LinearLayout.LayoutParams(-1, -2))
                    wrap.addView(
                        ctx.label(ctx.getString(R.string.corpus_search_artist_alias_note), 11.5f, 400, ctx.color(R.color.v3_text_2)).apply {
                            setPadding(ctx.dp(16), 0, ctx.dp(16), ctx.dp(8))
                        },
                        LinearLayout.LayoutParams(-1, -2),
                    )
                    wrap.addView(View(ctx).apply { setBackgroundColor(palette.cardHairline) }, LinearLayout.LayoutParams(-1, ctx.hairlinePx()))
                    host.addView(wrap, FrameLayout.LayoutParams(-1, -2))
                }

                CorpusSearchScope.CORPUS -> {
                    val wrap = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                    val modeRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(ctx.dp(16), ctx.dp(6), ctx.dp(16), 0)
                    }
                    val modeControl = ArtlistRatingSegmentedControl(
                        context = ctx,
                        options = listOf(
                            ArtlistRatingSegmentedControl.Option("keyword", ctx.getString(R.string.corpus_search_corpus_mode_keyword)),
                            ArtlistRatingSegmentedControl.Option("tag", ctx.getString(R.string.corpus_search_corpus_mode_tag)),
                        ),
                        onSelect = { key ->
                            val nextMode = if (key == "tag") CorpusSearchSelectorMode.TAG else CorpusSearchSelectorMode.KEYWORD
                            if (model.state.value.corpusMode == nextMode) return@ArtlistRatingSegmentedControl
                            analytics.corpusFilter(
                                scope = Analytics.CorpusScope.CORPUS,
                                key = Analytics.CorpusFilterKey.CORPUS_MODE,
                                value = corpusModeToFilterValue(nextMode),
                                currentTier = entitlements.currentCorpusUserTier(),
                                method = Analytics.CorpusFilterMethod.CONTROL,
                            )
                            model.update {
                                it.copy(
                                    corpusMode = nextMode,
                                    corpusSort = if (nextMode == CorpusSearchSelectorMode.TAG && it.corpusSort == CorpusWorkSort.SHELF) {
                                        CorpusWorkSort.POPULAR
                                    } else {
                                        it.corpusSort
                                    },
                                )
                            }
                        },
                    ).also { corpusModeControl = it }
                    modeRow.addView(modeControl, LinearLayout.LayoutParams(-2, -2))
                    wrap.addView(modeRow, LinearLayout.LayoutParams(-1, -2))

                    val toolbar = CorpusFilterToolbarView(
                        context = ctx,
                        allowShelfSort = true,
                        onSelectKind = { kind ->
                            updateCorpusFilterOrGate(
                                filterKey = Analytics.CorpusFilterKey.KIND,
                                filterValue = kind.toFilterValue(),
                                method = Analytics.CorpusFilterMethod.CONTROL,
                            ) { it.copy(corpusKind = kind) }
                        },
                        onSelectSort = { sort ->
                            updateCorpusFilterOrGate(
                                filterKey = Analytics.CorpusFilterKey.SORT,
                                filterValue = sort.toFilterValue(),
                                method = Analytics.CorpusFilterMethod.MENU,
                            ) { it.copy(corpusSort = sort) }
                        },
                        onSelectMinBookmarks = { min ->
                            updateCorpusFilterOrGate(
                                filterKey = Analytics.CorpusFilterKey.MIN_BOOKMARKS,
                                filterValue = minBookmarksToFilterValue(min),
                                method = Analytics.CorpusFilterMethod.MENU,
                            ) { it.copy(corpusMinBookmarks = min) }
                        },
                        onToggleExcludeAi = { noAi ->
                            updateCorpusFilterOrGate(
                                filterKey = Analytics.CorpusFilterKey.EXCLUDE_AI,
                                filterValue = if (noAi) Analytics.CorpusFilterValue.ON else Analytics.CorpusFilterValue.OFF,
                                method = Analytics.CorpusFilterMethod.MENU,
                            ) { it.copy(corpusExcludeAi = noAi) }
                        },
                        onResetFilters = { resetCorpusFiltersWithAnalytics(Analytics.CorpusFilterMethod.CONTROL) },
                        readExcludeAi = { model.state.value.corpusExcludeAi },
                        onRemoveMinBookmarksChip = {
                            updateCorpusFilterOrGate(
                                filterKey = Analytics.CorpusFilterKey.MIN_BOOKMARKS,
                                filterValue = Analytics.CorpusFilterValue.BM_ANY,
                                method = Analytics.CorpusFilterMethod.CHIP_REMOVE,
                            ) { it.copy(corpusMinBookmarks = 0) }
                        },
                        onRemoveExcludeAiChip = {
                            updateCorpusFilterOrGate(
                                filterKey = Analytics.CorpusFilterKey.EXCLUDE_AI,
                                filterValue = Analytics.CorpusFilterValue.OFF,
                                method = Analytics.CorpusFilterMethod.CHIP_REMOVE,
                            ) { it.copy(corpusExcludeAi = false) }
                        },
                    ).also { corpusFilterToolbar = it }
                    wrap.addView(toolbar, LinearLayout.LayoutParams(-1, -2))
                    host.addView(wrap, FrameLayout.LayoutParams(-1, -2))
                }
            }
        }

        val animate = !isNewScope
        when (state.scope) {
            CorpusSearchScope.WORKS -> {
                v2TypeControl?.selectKey(state.workType, animate = animate)
                val restrictLabel = when (state.workRestrict) {
                    RESTRICT_SFW -> ctx.getString(R.string.corpus_search_restrict_sfw)
                    "r18" -> ctx.getString(R.string.corpus_search_restrict_r18)
                    else -> ctx.getString(R.string.corpus_search_restrict_all)
                }
                v2RestrictTrigger?.render(
                    label = restrictLabel,
                    tone = if (state.workRestrict != null) ArtlistDropdownTrigger.Tone.ACCENT else ArtlistDropdownTrigger.Tone.NEUTRAL,
                )
                val advCount = state.activeV2AdvancedCount
                v2MoreTrigger?.render(
                    label = if (advCount > 0) {
                        ctx.getString(R.string.corpus_search_more_filters_count, advCount)
                    } else {
                        ctx.getString(R.string.corpus_search_more_filters)
                    },
                    tone = if (advCount > 0) ArtlistDropdownTrigger.Tone.ACCENT else ArtlistDropdownTrigger.Tone.NEUTRAL,
                )
            }
            CorpusSearchScope.ARTISTS -> {
                artistSortControl?.selectKey(state.artistSort, animate = animate)
            }
            CorpusSearchScope.CORPUS -> {
                corpusModeControl?.selectKey(
                    if (state.corpusMode == CorpusSearchSelectorMode.TAG) "tag" else "keyword",
                    animate = animate,
                )
                corpusFilterToolbar?.bind(state.toCorpusWorksQuery(), animate = animate)
            }
        }
    }

    private fun openRestrictMenu(trigger: ArtlistDropdownTrigger, current: String?) {
        val ctx = context ?: return
        activeMenu?.dismiss()
        val globalR18Off = corpusMaxRestrict() == 0
        var opened: WitLiquidGlassMenu? = null
        val menu = WitLiquidGlassMenu.show(trigger.anchorSurface) {
            borderless = true
            startPlatterColor = trigger.platterColor
            palette = V3Palette.from(ctx)
            onDismiss = {
                trigger.setExpanded(false)
                if (activeMenu === opened) activeMenu = null
            }
            if (!globalR18Off) {
                item(ctx.getString(R.string.corpus_search_restrict_all), checked = current == null) {
                    if (current != null) {
                        analytics.corpusFilter(
                            scope = Analytics.CorpusScope.WORKS,
                            key = Analytics.CorpusFilterKey.RESTRICT,
                            value = Analytics.CorpusFilterValue.ALL,
                            currentTier = entitlements.currentCorpusUserTier(),
                            method = Analytics.CorpusFilterMethod.MENU,
                        )
                    }
                    model.update { it.copy(workRestrict = null, v2Incomplete = false) }
                }
            }
            item(ctx.getString(R.string.corpus_search_restrict_sfw), checked = current == RESTRICT_SFW) {
                if (current != RESTRICT_SFW) {
                    analytics.corpusFilter(
                        scope = Analytics.CorpusScope.WORKS,
                        key = Analytics.CorpusFilterKey.RESTRICT,
                        value = Analytics.CorpusFilterValue.SFW,
                        currentTier = entitlements.currentCorpusUserTier(),
                        method = Analytics.CorpusFilterMethod.MENU,
                    )
                }
                model.update { it.copy(workRestrict = RESTRICT_SFW, v2Incomplete = false) }
            }
            if (!globalR18Off) {
                item(ctx.getString(R.string.corpus_search_restrict_r18), checked = current == "r18") {
                    if (current != "r18") {
                        analytics.corpusFilter(
                            scope = Analytics.CorpusScope.WORKS,
                            key = Analytics.CorpusFilterKey.RESTRICT,
                            value = Analytics.CorpusFilterValue.R18,
                            currentTier = entitlements.currentCorpusUserTier(),
                            method = Analytics.CorpusFilterMethod.MENU,
                        )
                    }
                    model.update { it.copy(workRestrict = "r18", v2Incomplete = false) }
                }
            }
        }
        opened = menu
        activeMenu = menu
        trigger.setExpanded(menu != null)
    }

    private fun mountResultFragmentIfNeeded(state: CorpusSearchUiState) {
        val container = resultsHost ?: return
        val uid = SessionManager.loggedInUid
        val key = when (state.scope) {
            CorpusSearchScope.WORKS ->
                "v2w:$uid:${state.submittedQuery}:${state.workType}:${state.workRestrict}:${state.workAi}:${state.workLength}:${state.workTag}:${state.workMonth}:${state.workYear}"
            CorpusSearchScope.ARTISTS ->
                "v2a:$uid:${state.submittedQuery}:${state.artistSort}"
            CorpusSearchScope.CORPUS ->
                "cw:$uid:${state.submittedQuery}:${state.corpusMode}:${state.corpusKind}:${state.corpusSort}:${state.corpusMinBookmarks}:${state.corpusExcludeAi}"
        }
        val existing = childFragmentManager.findFragmentById(container.id)
        if (existing != null && (mountedResultKey == key || existing.tag == key)) {
            mountedResultKey = key
            applyTopChromeMetrics()
            return
        }
        mountedResultKey = key

        val fragment: Fragment = when (state.scope) {
            CorpusSearchScope.WORKS -> {
                val gateRoute = state.v2GateRoute()
                if (state.workType == RankType.NOVEL) {
                    CorpusV2NovelSearchFeedFragment.newInstance(
                        q = state.submittedQuery,
                        restrict = state.workRestrict,
                        length = state.workLength,
                        tag = state.workTag,
                        month = state.workMonth,
                        year = state.workYear,
                        gateRoute = gateRoute,
                    )
                } else {
                    CorpusV2IllustSearchFeedFragment.newInstance(
                        type = state.workType,
                        q = state.submittedQuery,
                        restrict = state.workRestrict,
                        ai = state.workAi,
                        tag = state.workTag,
                        month = state.workMonth,
                        year = state.workYear,
                        gateRoute = gateRoute,
                    )
                }
            }
            CorpusSearchScope.ARTISTS -> {
                CorpusV2ArtistSearchFeedFragment.newInstance(
                    q = state.submittedQuery,
                    sort = state.artistSort,
                    gateRoute = state.artistGateRoute(),
                )
            }
            CorpusSearchScope.CORPUS -> {
                val query = state.toCorpusWorksQuery()
                when (query.kind) {
                    CorpusWorkKind.ILLUST -> CorpusWorksIllustFeedFragment.newInstance(
                        query = query,
                        gateRoute = TemplateRoute.CORPUS_LIBRARY,
                        innerRefreshEnabled = true,
                        analyticsScope = Analytics.CorpusScope.CORPUS,
                    )
                    CorpusWorkKind.NOVEL -> CorpusWorksNovelFeedFragment.newInstance(
                        query = query,
                        gateRoute = TemplateRoute.CORPUS_LIBRARY,
                        innerRefreshEnabled = true,
                        analyticsScope = Analytics.CorpusScope.CORPUS,
                    )
                }
            }
        }

        if (fragment is ceui.pixiv.feeds.FeedFragment && topChromeHeightPx > 0) {
            fragment.setTopContentInset(topChromeHeightPx)
        }
        if (fragment is CorpusScrollablePage) {
            fragment.applyBottomPadding(navBarInset + requireContext().dp(20))
        }
        if (isAdded && !childFragmentManager.isStateSaved) {
            childFragmentManager.beginTransaction()
                .replace(container.id, fragment, key)
                .commit()
            container.post { applyTopChromeMetrics() }
        }
    }

    private fun applyTopChromeMetrics() {
        val h = topChromeHeightPx
        if (h <= 0) return
        topEdgeBlur?.anchorHeightPx = h
        landingScroll?.updatePadding(top = h, bottom = navBarInset + requireContext().dp(24))
        resultsHost?.let { host ->
            val child = childFragmentManager.findFragmentById(host.id)
            if (child is ceui.pixiv.feeds.FeedFragment) {
                child.setTopContentInset(h)
            }
            if (child is CorpusScrollablePage) {
                child.applyBottomPadding(navBarInset + requireContext().dp(20))
            }
        }
    }

    private fun syncGlassQuality() {
        val settings = if (::settingsProvider.isInitialized) settingsProvider.current() else null
        glassRoot?.quality = WitLiquidGlassQuality.fromOrdinal(settings?.liquidGlassQuality ?: 0)
    }

    companion object {
        fun newInstance(extras: Bundle?): CorpusSearchFragment = CorpusSearchFragment().apply {
            arguments = extras ?: Bundle()
        }
    }
}

/** Embedded V2 `most-bookmarked?q=` Illust/Manga search feed reporting `complete` flag cleanly to parent. */
@AndroidEntryPoint
class CorpusV2IllustSearchFeedFragment : ceui.pixiv.ui.common.IllustFeedFragment(), CorpusScrollablePage {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val gateRoute: TemplateRoute by lazy(LazyThreadSafetyMode.NONE) {
        arguments?.getString(ARG_GATE_ROUTE)
            ?.let { runCatching { TemplateRoute.valueOf(it) }.getOrNull() }
            ?: TemplateRoute.CORPUS_SEARCH
    }

    private val feedResultReporter = CorpusFeedResultReporter()
    private var pendingBottomPaddingPx = 0

    override val applyBottomSafeInset: Boolean get() = false

    override val detailContinuationCursor: String? get() = null

    override fun poolableBeansOf(item: FeedItem): List<ceui.pixiv.api.model.Illust> = emptyList()

    override val emptyStateText: CharSequence
        get() = getString(R.string.corpus_search_empty, requireArguments().getString(ARG_Q).orEmpty())

    override val feedViewModel by feedViewModels<String>(autoLoad = false) {
        val args = requireArguments()
        val type = args.getString(ARG_TYPE) ?: RankType.ILLUST
        val q = args.getString(ARG_Q)
        val restrict = args.getString(ARG_RESTRICT)
        val ai = args.getString(ARG_AI)
        val tag = args.getString(ARG_TAG)
        val month = args.getString(ARG_MONTH)
        val year = args.getString(ARG_YEAR)
        val searchVm = (parentFragment as? CorpusSearchFragment)?.let {
            ViewModelProvider(it)[CorpusSearchViewModel::class.java]
        }
        BookmarkRankFeedSource(
            type = type,
            ai = ai,
            year = year,
            tag = tag,
            restrict = restrict,
            month = month,
            q = q,
            onResponseMeta = { complete, _ ->
                searchVm?.setV2Incomplete(complete == false)
            },
        )
    }

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(gateRoute, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> =
        applyRankPreviewGate(gateRoute, entitlements, analytics, visibleItems, state)

    override fun createDetailFeedPagination(): IllustDetailFeedPagination? =
        if (isRankPreviewGated(gateRoute, entitlements)) null else super.createDetailFeedPagination()

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        super.onCreateRenderers() + rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        feedResultReporter.restoreState(savedInstanceState)
        observeRankEntitlement(entitlements, gateRoute, analytics) { rerenderFeedState() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        feedResultReporter.saveState(outState)
    }

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        val type = arguments?.getString(ARG_TYPE) ?: RankType.ILLUST
        val count = state.visibleItems.count { it is IllustFeedItem }
        val isIncomplete = (parentFragment as? CorpusSearchFragment)?.let {
            ViewModelProvider(it)[CorpusSearchViewModel::class.java].state.value.v2Incomplete
        } == true
        feedResultReporter.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.WORKS,
            submode = v2WorkTypeToSubmode(type),
            state = state,
            contentCount = count,
            isLocked = false,
            previewLimit = activeCorpusPreviewLimit(gateRoute, entitlements),
            isIncomplete = isIncomplete,
            currentTier = entitlements.currentCorpusUserTier(),
        )
    }

    override fun onListReady(listView: RecyclerView) {
        super.onListReady(listView)
        listView.clipToPadding = false
        if (pendingBottomPaddingPx > 0) listView.updatePadding(bottom = pendingBottomPaddingPx)
    }

    override fun canScrollVerticallyUp(): Boolean = view != null && feedBinding.feedListView.canScrollVertically(-1)
    override fun applyBottomPadding(bottomPx: Int) {
        pendingBottomPaddingPx = bottomPx
        if (view != null) feedBinding.feedListView.updatePadding(bottom = bottomPx)
    }
    override fun scrollPageToTop() {
        if (view != null) feedBinding.feedListView.scrollToPosition(0)
    }
    override fun triggerRefresh() = feedViewModel.refresh()

    companion object {
        private const val ARG_TYPE = "v2s_type"
        private const val ARG_Q = "v2s_q"
        private const val ARG_RESTRICT = "v2s_restrict"
        private const val ARG_AI = "v2s_ai"
        private const val ARG_TAG = "v2s_tag"
        private const val ARG_MONTH = "v2s_month"
        private const val ARG_YEAR = "v2s_year"
        private const val ARG_GATE_ROUTE = "v2s_gate_route"

        fun newInstance(
            type: String,
            q: String,
            restrict: String?,
            ai: String?,
            tag: String?,
            month: String?,
            year: String?,
            gateRoute: TemplateRoute = TemplateRoute.CORPUS_SEARCH,
        ) = CorpusV2IllustSearchFeedFragment().apply {
            arguments = bundleOf(
                ARG_TYPE to type,
                ARG_Q to q,
                ARG_RESTRICT to restrict,
                ARG_AI to ai,
                ARG_TAG to tag,
                ARG_MONTH to month,
                ARG_YEAR to year,
                ARG_GATE_ROUTE to gateRoute.name,
            )
        }
    }
}

/** Embedded V2 `most-bookmarked?type=novel&q=` search feed (strictly omits `ai`!). */
@AndroidEntryPoint
class CorpusV2NovelSearchFeedFragment : ceui.pixiv.ui.common.NovelFeedFragment(), CorpusScrollablePage {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val gateRoute: TemplateRoute by lazy(LazyThreadSafetyMode.NONE) {
        arguments?.getString(ARG_GATE_ROUTE)
            ?.let { runCatching { TemplateRoute.valueOf(it) }.getOrNull() }
            ?: TemplateRoute.CORPUS_SEARCH
    }

    private val feedResultReporter = CorpusFeedResultReporter()
    private var pendingBottomPaddingPx = 0

    override val applyBottomSafeInset: Boolean get() = false

    override val trustItemFollowState: Boolean get() = false

    override val emptyStateText: CharSequence
        get() = getString(R.string.corpus_search_empty, requireArguments().getString(ARG_Q).orEmpty())

    override val feedViewModel by feedViewModels<String>(autoLoad = false) {
        val args = requireArguments()
        val q = args.getString(ARG_Q)
        val restrict = args.getString(ARG_RESTRICT)
        val length = args.getString(ARG_LENGTH)
        val tag = args.getString(ARG_TAG)
        val month = args.getString(ARG_MONTH)
        val year = args.getString(ARG_YEAR)
        val searchVm = (parentFragment as? CorpusSearchFragment)?.let {
            ViewModelProvider(it)[CorpusSearchViewModel::class.java]
        }
        BookmarkRankFeedSource(
            type = RankType.NOVEL,
            year = year,
            tag = tag,
            restrict = restrict,
            month = month,
            length = length,
            q = q,
            onResponseMeta = { complete, _ ->
                searchVm?.setV2Incomplete(complete == false)
            },
        )
    }

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(gateRoute, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> =
        applyRankPreviewGate(gateRoute, entitlements, analytics, visibleItems, state)

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        super.onCreateRenderers() + rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        feedResultReporter.restoreState(savedInstanceState)
        observeRankEntitlement(entitlements, gateRoute, analytics) { rerenderFeedState() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        feedResultReporter.saveState(outState)
    }

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        val count = state.visibleItems.count { it is NovelFeedItem }
        val isIncomplete = (parentFragment as? CorpusSearchFragment)?.let {
            ViewModelProvider(it)[CorpusSearchViewModel::class.java].state.value.v2Incomplete
        } == true
        feedResultReporter.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.WORKS,
            submode = Analytics.CorpusSearchSubmode.NOVEL,
            state = state,
            contentCount = count,
            isLocked = false,
            previewLimit = activeCorpusPreviewLimit(gateRoute, entitlements),
            isIncomplete = isIncomplete,
            currentTier = entitlements.currentCorpusUserTier(),
        )
    }

    override fun onListReady(listView: RecyclerView) {
        super.onListReady(listView)
        listView.clipToPadding = false
        if (pendingBottomPaddingPx > 0) listView.updatePadding(bottom = pendingBottomPaddingPx)
    }

    override fun canScrollVerticallyUp(): Boolean = view != null && feedBinding.feedListView.canScrollVertically(-1)
    override fun applyBottomPadding(bottomPx: Int) {
        pendingBottomPaddingPx = bottomPx
        if (view != null) feedBinding.feedListView.updatePadding(bottom = bottomPx)
    }
    override fun scrollPageToTop() {
        if (view != null) feedBinding.feedListView.scrollToPosition(0)
    }
    override fun triggerRefresh() = feedViewModel.refresh()

    companion object {
        private const val ARG_Q = "v2n_q"
        private const val ARG_RESTRICT = "v2n_restrict"
        private const val ARG_LENGTH = "v2n_length"
        private const val ARG_TAG = "v2n_tag"
        private const val ARG_MONTH = "v2n_month"
        private const val ARG_YEAR = "v2n_year"
        private const val ARG_GATE_ROUTE = "v2n_gate_route"

        fun newInstance(
            q: String,
            restrict: String?,
            length: String?,
            tag: String?,
            month: String?,
            year: String?,
            gateRoute: TemplateRoute = TemplateRoute.CORPUS_SEARCH,
        ) = CorpusV2NovelSearchFeedFragment().apply {
            arguments = bundleOf(
                ARG_Q to q,
                ARG_RESTRICT to restrict,
                ARG_LENGTH to length,
                ARG_TAG to tag,
                ARG_MONTH to month,
                ARG_YEAR to year,
                ARG_GATE_ROUTE to gateRoute.name,
            )
        }
    }
}

/**
 * Embedded V2 `/api/v1/discover/artists?q=...` search feed (matches current & former artist names!).
 * Hydrates follow state from [BookmarkMirrorService] rather than trusting snapshot flags, and lets
 * users jump straight into either the artist's Pixiv profile or their indexed High-Bookmark Archive.
 */
@AndroidEntryPoint
class CorpusV2ArtistSearchFeedFragment :
    UserFeedFragment(
        ceui.pixiv.feeds.R.layout.fragment_feed,
        fadePreviewImagesOnLoad = true,
        requireKnownFollowState = true,
    ),
    CorpusScrollablePage {

    @Inject lateinit var bookmarkMirror: BookmarkMirrorService

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val gateRoute: TemplateRoute by lazy(LazyThreadSafetyMode.NONE) {
        arguments?.getString(ARG_GATE_ROUTE)
            ?.let { runCatching { TemplateRoute.valueOf(it) }.getOrNull() }
            ?: TemplateRoute.CORPUS_SEARCH
    }

    private val feedResultReporter = CorpusFeedResultReporter()
    private var pendingBottomPaddingPx = 0

    override val applyBottomSafeInset: Boolean get() = false

    override val emptyStateText: CharSequence
        get() = getString(R.string.corpus_search_empty, requireArguments().getString(ARG_Q).orEmpty())

    override val feedViewModel by feedViewModels<String>(autoLoad = false) {
        val args = requireArguments()
        val q = args.getString(ARG_Q).orEmpty()
        val sort = args.getString(ARG_SORT) ?: "total"
        val mirror = bookmarkMirror
        val delegate = ArtistRankFeedSource(sort = sort, q = q)
        FeedSource { cursor ->
            val page = delegate.load(cursor)
            val viewer = SessionManager.loggedInUid
            val ids = page.items.filterIsInstance<UserFeedItem>().mapNotNull { it.user?.id }
            val followed = mirror.bookmarkedAmong(MirrorContentType.USER, ids)
                .takeIf { SessionManager.loggedInUid == viewer }
                .orEmpty()
            val updated = page.items.map { item ->
                val u = (item as? UserFeedItem)?.user
                if (item is UserFeedItem && u != null) {
                    val isFollowed = true.takeIf { u.id in followed }
                    UserFeedItem(
                        preview = item.preview.copy(user = u.copy(is_followed = isFollowed)),
                        followingMeta = item.followingMeta,
                        rankBadge = item.rankBadge,
                    )
                } else {
                    item
                }
            }
            FeedPage(updated, page.nextCursor)
        }
    }

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(gateRoute, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> =
        applyRankPreviewGate(gateRoute, entitlements, analytics, visibleItems, state)

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        super.onCreateRenderers() + rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        feedResultReporter.restoreState(savedInstanceState)
        observeRankEntitlement(entitlements, gateRoute, analytics) { rerenderFeedState() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        feedResultReporter.saveState(outState)
    }

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        val sort = arguments?.getString(ARG_SORT) ?: "total"
        val count = state.visibleItems.count { it is UserFeedItem }
        feedResultReporter.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.ARTISTS,
            submode = artistSortToSubmode(sort),
            state = state,
            contentCount = count,
            isLocked = false,
            previewLimit = activeCorpusPreviewLimit(gateRoute, entitlements),
            currentTier = entitlements.currentCorpusUserTier(),
        )
    }

    override fun onListReady(listView: RecyclerView) {
        super.onListReady(listView)
        listView.clipToPadding = false
        if (pendingBottomPaddingPx > 0) listView.updatePadding(bottom = pendingBottomPaddingPx)
    }

    override val supportsUserCardLongClick: Boolean get() = true

    override fun onUserCardLongClick(item: UserFeedItem): Boolean {
        val ctx = context ?: return false
        val user = item.user ?: return false
        if (user.id <= 0L || !CorpusTopicSupport.isAvailable()) return false
        WitDialog.MenuDialogBuilder(ctx)
            .setTitle(user.name.orEmpty())
            .addItems(
                arrayOf(
                    ctx.getString(R.string.corpus_artist_card_menu_open_works),
                    ctx.getString(R.string.corpus_artist_card_menu_open_profile),
                ),
            ) { dialog, which ->
                dialog.dismiss()
                val tier = entitlements.currentCorpusUserTier()
                if (which == 0) {
                    analytics.corpusArtistAction(
                        scope = Analytics.CorpusScope.ARTISTS,
                        action = Analytics.CorpusArtistAction.CARD_MENU_WORKS,
                        method = Analytics.CorpusInteractionMethod.LONG_CLICK,
                        currentTier = tier,
                    )
                    analytics.corpusEntry(
                        entry = Analytics.CorpusEntry.ARTIST_CARD_MENU,
                        scope = Analytics.CorpusScope.ARTIST_WORKS,
                        currentTier = tier,
                    )
                    CorpusNavigation.openArtistWorks(
                        context = ctx,
                        artistId = user.id,
                        artistName = user.name,
                        artistAvatarUrl = user.profile_image_urls?.medium,
                    )
                } else {
                    analytics.corpusArtistAction(
                        scope = Analytics.CorpusScope.ARTISTS,
                        action = Analytics.CorpusArtistAction.CARD_MENU_PROFILE,
                        method = Analytics.CorpusInteractionMethod.LONG_CLICK,
                        currentTier = tier,
                    )
                    startActivity(Intent(ctx, UActivity::class.java).putExtra(Params.USER_ID, user.id))
                }
            }
            .show()
        return true
    }

    override fun canScrollVerticallyUp(): Boolean = view != null && feedBinding.feedListView.canScrollVertically(-1)
    override fun applyBottomPadding(bottomPx: Int) {
        pendingBottomPaddingPx = bottomPx
        if (view != null) feedBinding.feedListView.updatePadding(bottom = bottomPx)
    }
    override fun scrollPageToTop() {
        if (view != null) feedBinding.feedListView.scrollToPosition(0)
    }
    override fun triggerRefresh() = feedViewModel.refresh()

    companion object {
        private const val ARG_Q = "v2a_q"
        private const val ARG_SORT = "v2a_sort"
        private const val ARG_GATE_ROUTE = "v2a_gate_route"

        fun newInstance(
            q: String,
            sort: String,
            gateRoute: TemplateRoute = TemplateRoute.CORPUS_SEARCH,
        ) = CorpusV2ArtistSearchFeedFragment().apply {
            arguments = bundleOf(
                ARG_Q to q,
                ARG_SORT to sort,
                ARG_GATE_ROUTE to gateRoute.name,
            )
        }
    }
}
