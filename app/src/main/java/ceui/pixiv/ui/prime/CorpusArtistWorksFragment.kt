package ceui.pixiv.ui.prime

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.os.bundleOf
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
import ceui.lisa.R
import ceui.lisa.activities.UActivity
import ceui.lisa.databinding.FragmentCorpusShowcaseBinding
import ceui.lisa.utils.GlideUtil
import ceui.lisa.utils.Params
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.artlist.ARTLIST_SHEET_OVERLAP_DP
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.RankUpgradeSheet
import ceui.pixiv.ui.recommend.showRankUpgradeSheet
import ceui.pixiv.ui.recommend.trackRankGateActionBlock
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.utils.pinHostGlide
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.google.android.material.appbar.AppBarLayout
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@HiltViewModel
class CorpusArtistWorksViewModel @Inject constructor() : ViewModel() {

    private val _query = MutableStateFlow(CorpusWorksQuery())
    val query: StateFlow<CorpusWorksQuery> = _query.asStateFlow()

    private val _heroCoverUrl = MutableStateFlow<String?>(null)
    val heroCoverUrl: StateFlow<String?> = _heroCoverUrl.asStateFlow()

    private var initialized = false

    fun initialize(artistId: Long, initialKind: CorpusWorkKind) {
        if (initialized) return
        initialized = true
        _query.value = CorpusWorksQuery(
            selector = CorpusSelector.Artist(artistId),
            kind = initialKind,
            sort = CorpusWorkSort.POPULAR,
        )
    }

    fun updateQuery(transform: (CorpusWorksQuery) -> CorpusWorksQuery) {
        _query.value = transform(_query.value)
    }

    fun resetFilters() {
        _query.value = _query.value.copy(
            sort = CorpusWorkSort.POPULAR,
            minBookmarks = 0,
            excludeAi = false,
        )
    }

    fun offerHeroCover(url: String?) {
        val clean = url?.trim().takeIf { !it.isNullOrEmpty() } ?: return
        if (_heroCoverUrl.value == null) _heroCoverUrl.value = clean
    }
}

/**
 * Artist High-Bookmark Archive Showcase (`TemplateRoute.CORPUS_ARTIST_WORKS`):
 * backed by `GET /v1/corpus/works?artist=<uid>&kind=illust|novel&sort=popular|new&min_bookmarks=...&ai=exclude`.
 *
 * Uses the same Artlist-Detail atmospheric Hero + overlapping 26dp curved sheet recipe.
 */
@AndroidEntryPoint
class CorpusArtistWorksFragment :
    Fragment(R.layout.fragment_corpus_showcase),
    CorpusHeroCoverListener,
    CorpusResetFilterHost {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    @Inject lateinit var settingsProvider: SettingsProvider

    private val model: CorpusArtistWorksViewModel by viewModels()
    private val glide: RequestManager by lazy { Glide.with(this) }

    private var binding: FragmentCorpusShowcaseBinding? = null
    private var heroView: ArtistArchiveHeroView? = null
    private var sheetHeader: CorpusCurvedSheetHeaderView? = null
    private var filterToolbar: CorpusFilterToolbarView? = null

    private var statusBarInset = 0
    private var navBarInset = 0
    private var appliedToolbarHeightPx = -1
    private var lastAppBarOffset = 0
    private var topChromeOverHero: Boolean? = null
    private var mountedKey: String? = null

    private val artistId: Long
        get() = requireArguments().getLong(CorpusNavigation.ARG_ARTIST_ID, 0L)

    private val artistName: String
        get() = requireArguments().getString(CorpusNavigation.ARG_ARTIST_NAME)?.takeIf { it.isNotBlank() }
            ?: "UID $artistId"

    private val artistAvatarUrl: String?
        get() = requireArguments().getString(CorpusNavigation.ARG_ARTIST_AVATAR)?.takeIf { it.isNotBlank() }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (FirstPartyApiSupport.validateArtistId(artistId) == null) {
            activity?.finish()
            return
        }
        pinHostGlide(glide)
        val b = FragmentCorpusShowcaseBinding.bind(view)
        binding = b
        val ctx = requireContext()

        val initialKind = CorpusWorkKind.fromApi(arguments?.getString(CorpusNavigation.ARG_INITIAL_KIND))
        val effectiveInitialKind = if (entitlements.hasAccess(MembershipTier.MAX)) initialKind else CorpusWorkKind.ILLUST
        model.initialize(artistId, effectiveInitialKind)

        setupChrome(b)
        setupAppBar(b)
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
            syncToolbarMetrics()
            (currentFeedChild() as? CorpusScrollablePage)?.applyBottomPadding(navBarInset + ctx.dp(20))
            insets
        }
        ViewCompat.requestApplyInsets(view)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    model.query.collect { q ->
                        filterToolbar?.bind(q)
                        syncContent(q)
                    }
                }
                launch {
                    model.heroCoverUrl.collect { url ->
                        heroView?.bindBackdropUrl(url)
                    }
                }
                launch {
                    entitlements.snapshot.collect { snapshot ->
                        val cur = model.query.value
                        if (!snapshot.hasRankAccess(MembershipTier.MAX) && !cur.allowsFirstPagePreview()) {
                            model.updateQuery {
                                it.copy(
                                    kind = CorpusWorkKind.ILLUST,
                                    sort = CorpusWorkSort.POPULAR,
                                    minBookmarks = 0,
                                    excludeAi = false,
                                )
                            }
                        } else {
                            syncContent(cur)
                        }
                    }
                }
                launch {
                    SessionManager.loggedInAccount.asFlow().collect {
                        syncContent(model.query.value)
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
        filterToolbar?.dismissMenus()
        filterToolbar = null
        sheetHeader = null
        heroView?.recycleBackdrop()
        heroView = null
        binding = null
        topChromeOverHero = null
        appliedToolbarHeightPx = -1
        lastAppBarOffset = 0
        mountedKey = null
        super.onDestroyView()
    }

    override fun onCorpusHeroCoverCandidate(url: String) {
        model.offerHeroCover(url)
    }

    override fun onResetCorpusFilters() {
        analytics.corpusFilter(
            scope = Analytics.CorpusScope.ARTIST_WORKS,
            key = Analytics.CorpusFilterKey.RESET,
            value = Analytics.CorpusFilterValue.RESET,
            currentTier = entitlements.currentCorpusUserTier(),
            method = Analytics.CorpusFilterMethod.EMPTY_STATE,
        )
        model.resetFilters()
    }

    private fun setupChrome(b: FragmentCorpusShowcaseBinding) {
        b.topBarTitle.text = artistName
        b.topBarSubtitle.text = getString(R.string.corpus_artist_works_title)
        b.topBarSubtitle.isVisible = true
        b.navBackContainer.pressScale(0.92f)
        b.navBackContainer.setOnClickListener { v ->
            WitHaptics.tick(v)
            activity?.onBackPressedDispatcher?.onBackPressed()
        }
        b.navActionContainer.isVisible = true
        b.navActionContainer.contentDescription = getString(R.string.corpus_artist_works_open_profile)
        b.navActionIcon.setImageResource(R.drawable.ic_setcat_person)
        b.navActionContainer.pressScale(0.92f)
        b.navActionContainer.setOnClickListener { v ->
            WitHaptics.tick(v)
            openArtistProfile(Analytics.CorpusInteractionMethod.TOOLBAR)
        }
    }

    private fun setupAppBar(b: FragmentCorpusShowcaseBinding) {
        val ctx = requireContext()
        val hero = ArtistArchiveHeroView(
            context = ctx,
            glide = glide,
            artistId = artistId,
            artistName = artistName,
            avatarUrl = artistAvatarUrl,
            onOpenProfile = { method -> openArtistProfile(method) },
            onSearchByName = {
                val tier = entitlements.currentCorpusUserTier()
                analytics.corpusArtistAction(
                    scope = Analytics.CorpusScope.ARTIST_WORKS,
                    action = Analytics.CorpusArtistAction.SEARCH_WORKS,
                    method = Analytics.CorpusInteractionMethod.HERO_PILL,
                    currentTier = tier,
                )
                analytics.corpusEntry(
                    entry = Analytics.CorpusEntry.ARTIST_WORKS_SEARCH,
                    scope = Analytics.CorpusScope.WORKS,
                    currentTier = tier,
                )
                val query = arguments?.getString(CorpusNavigation.ARG_ARTIST_NAME)?.trim()
                CorpusNavigation.openSearch(
                    context = ctx,
                    initialTab = CorpusNavigation.SEARCH_TAB_WORKS,
                    initialQuery = query,
                )
            },
        ).also { heroView = it }

        val sheet = CorpusCurvedSheetHeaderView(ctx).also { sheetHeader = it }
        val toolbar = CorpusFilterToolbarView(
            context = ctx,
            allowShelfSort = false,
            onSelectKind = { kind ->
                updateOrGate(
                    filterKey = Analytics.CorpusFilterKey.KIND,
                    filterValue = kind.toFilterValue(),
                    method = Analytics.CorpusFilterMethod.CONTROL,
                ) { it.copy(kind = kind) }
            },
            onSelectSort = { sort ->
                updateOrGate(
                    filterKey = Analytics.CorpusFilterKey.SORT,
                    filterValue = sort.toFilterValue(),
                    method = Analytics.CorpusFilterMethod.MENU,
                ) { it.copy(sort = sort) }
            },
            onSelectMinBookmarks = { min ->
                updateOrGate(
                    filterKey = Analytics.CorpusFilterKey.MIN_BOOKMARKS,
                    filterValue = minBookmarksToFilterValue(min),
                    method = Analytics.CorpusFilterMethod.MENU,
                ) { it.copy(minBookmarks = min) }
            },
            onToggleExcludeAi = { noAi ->
                updateOrGate(
                    filterKey = Analytics.CorpusFilterKey.EXCLUDE_AI,
                    filterValue = if (noAi) Analytics.CorpusFilterValue.ON else Analytics.CorpusFilterValue.OFF,
                    method = Analytics.CorpusFilterMethod.MENU,
                ) { it.copy(excludeAi = noAi) }
            },
            onResetFilters = {
                analytics.corpusFilter(
                    scope = Analytics.CorpusScope.ARTIST_WORKS,
                    key = Analytics.CorpusFilterKey.RESET,
                    value = Analytics.CorpusFilterValue.RESET,
                    currentTier = entitlements.currentCorpusUserTier(),
                    method = Analytics.CorpusFilterMethod.CONTROL,
                )
                model.resetFilters()
            },
            readExcludeAi = { model.query.value.excludeAi },
            onRemoveMinBookmarksChip = {
                updateOrGate(
                    filterKey = Analytics.CorpusFilterKey.MIN_BOOKMARKS,
                    filterValue = Analytics.CorpusFilterValue.BM_ANY,
                    method = Analytics.CorpusFilterMethod.CHIP_REMOVE,
                ) { it.copy(minBookmarks = 0) }
            },
            onRemoveExcludeAiChip = {
                updateOrGate(
                    filterKey = Analytics.CorpusFilterKey.EXCLUDE_AI,
                    filterValue = Analytics.CorpusFilterValue.OFF,
                    method = Analytics.CorpusFilterMethod.CHIP_REMOVE,
                ) { it.copy(excludeAi = false) }
            },
        ).also { filterToolbar = it }
        sheet.addView(toolbar, LinearLayout.LayoutParams(-1, -2))

        b.showcaseAppBar.removeAllViews()
        b.showcaseAppBar.addView(
            hero,
            AppBarLayout.LayoutParams(-1, -2).apply {
                scrollFlags = AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or
                    AppBarLayout.LayoutParams.SCROLL_FLAG_EXIT_UNTIL_COLLAPSED
            },
        )
        b.showcaseAppBar.addView(
            sheet,
            AppBarLayout.LayoutParams(-1, -2).apply {
                scrollFlags = 0
                topMargin = -ctx.dp(ARTLIST_SHEET_OVERLAP_DP)
            },
        )
        syncToolbarMetrics()
        b.showcaseAppBar.addOnOffsetChangedListener { _, verticalOffset ->
            syncAppBarCollapse(verticalOffset)
        }
    }

    private fun updateOrGate(
        filterKey: Analytics.CorpusFilterKey,
        filterValue: Analytics.CorpusFilterValue,
        method: Analytics.CorpusFilterMethod,
        transform: (CorpusWorksQuery) -> CorpusWorksQuery,
    ) {
        val current = model.query.value
        val candidate = transform(current)
        if (candidate == current) return
        if (!entitlements.hasAccess(MembershipTier.MAX) && !candidate.allowsFirstPagePreview()) {
            if (showRankUpgradeSheet(TemplateRoute.CORPUS_ARTIST_WORKS, RankUpgradeSheet.Trigger.PICKER)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = TemplateRoute.CORPUS_ARTIST_WORKS,
                    trigger = Analytics.RankGateTrigger.PICKER,
                    method = Analytics.RankGateBlockMethod.PICKER,
                )
            }
            filterToolbar?.bind(current, animate = true)
            return
        }
        analytics.corpusFilter(
            scope = Analytics.CorpusScope.ARTIST_WORKS,
            key = filterKey,
            value = filterValue,
            currentTier = entitlements.currentCorpusUserTier(),
            method = method,
        )
        model.updateQuery(transform)
    }

    private fun syncContent(query: CorpusWorksQuery) {
        val b = binding ?: return
        val ctx = requireContext()
        val uid = SessionManager.loggedInUid
        val key = "$uid:$artistId:${query.kind}:${query.effectiveSort}:${query.minBookmarks}:${query.excludeAi}"
        val existing = currentFeedChild()
        if (existing != null && (mountedKey == key || existing.tag == key)) {
            mountedKey = key
            (existing as? CorpusScrollablePage)?.applyBottomPadding(navBarInset + ctx.dp(20))
            return
        }
        mountedKey = key
        b.showcaseContentHost.removeAllViews()

        val child: Fragment = when (query.kind) {
            CorpusWorkKind.ILLUST -> CorpusWorksIllustFeedFragment.newInstance(
                query = query,
                gateRoute = TemplateRoute.CORPUS_ARTIST_WORKS,
                innerRefreshEnabled = true,
            )
            CorpusWorkKind.NOVEL -> CorpusWorksNovelFeedFragment.newInstance(
                query = query,
                gateRoute = TemplateRoute.CORPUS_ARTIST_WORKS,
                innerRefreshEnabled = true,
            )
        }
        if (isAdded && !childFragmentManager.isStateSaved) {
            childFragmentManager.beginTransaction()
                .replace(b.showcaseContentHost.id, child, key)
                .commit()
            b.showcaseContentHost.post {
                (currentFeedChild() as? CorpusScrollablePage)
                    ?.applyBottomPadding(navBarInset + ctx.dp(20))
            }
        }
    }

    private fun openArtistProfile(method: Analytics.CorpusInteractionMethod) {
        val ctx = context ?: return
        analytics.corpusArtistAction(
            scope = Analytics.CorpusScope.ARTIST_WORKS,
            action = Analytics.CorpusArtistAction.OPEN_PROFILE,
            method = method,
            currentTier = entitlements.currentCorpusUserTier(),
        )
        startActivity(Intent(ctx, UActivity::class.java).putExtra(Params.USER_ID, artistId))
    }

    private fun currentFeedChild(): Fragment? =
        binding?.showcaseContentHost?.id?.let { childFragmentManager.findFragmentById(it) }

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
        val total = b.showcaseAppBar.totalScrollRange
        val fraction = if (total > 0) (abs(verticalOffset).toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f

        sheetHeader?.updateCollapseFraction(fraction)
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

    private fun syncGlassQuality() {
        val settings = if (::settingsProvider.isInitialized) settingsProvider.current() else null
        binding?.showcaseGlassRoot?.quality = WitLiquidGlassQuality.fromOrdinal(settings?.liquidGlassQuality ?: 0)
    }

    companion object {
        fun newInstance(
            artistId: Long,
            artistName: String? = null,
            artistAvatarUrl: String? = null,
            initialKind: CorpusWorkKind = CorpusWorkKind.ILLUST,
        ): CorpusArtistWorksFragment = CorpusArtistWorksFragment().apply {
            arguments = bundleOf(
                CorpusNavigation.ARG_ARTIST_ID to artistId,
                CorpusNavigation.ARG_ARTIST_NAME to artistName,
                CorpusNavigation.ARG_ARTIST_AVATAR to artistAvatarUrl,
                CorpusNavigation.ARG_INITIAL_KIND to initialKind.apiValue,
            )
        }
    }
}

private class ArtistArchiveHeroView(
    context: Context,
    glide: RequestManager,
    artistId: Long,
    artistName: String,
    avatarUrl: String?,
    onOpenProfile: (Analytics.CorpusInteractionMethod) -> Unit,
    onSearchByName: () -> Unit,
) : CorpusAtmosphericHeroBase(context, glide) {

    private val avatarView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = shape(context.dpF(999f), 0x33FFFFFF)
        clipToOutline = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        val identityRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val avatarRing = FrameLayout(context).apply {
            background = shape(context.dpF(999f), 0x26FFFFFF, 0x80FFFFFF.toInt(), context.dp(2))
            setPadding(context.dp(3), context.dp(3), context.dp(3), context.dp(3))
            isClickable = true
            isFocusable = true
            pressScale(0.94f)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                onOpenProfile(Analytics.CorpusInteractionMethod.AVATAR)
            }
            addView(avatarView, FrameLayout.LayoutParams(-1, -1))
        }
        glide.load(GlideUtil.getUrl(avatarUrl))
            .placeholder(R.color.v3_surface_2)
            .error(R.drawable.no_profile)
            .into(avatarView)
        identityRow.addView(avatarRing, LinearLayout.LayoutParams(context.dp(62), context.dp(62)))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                context.label(
                    context.getString(R.string.corpus_artist_works_eyebrow),
                    10.5f,
                    700,
                    0xD9FFFFFF.toInt(),
                ).apply { letterSpacing = 0.08f },
                LinearLayout.LayoutParams(-2, -2),
            )
            addView(
                context.label(artistName, 21f, 700, Color.WHITE).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setShadowLayer(context.dpF(4f), 0f, context.dpF(1.5f), 0x55000000)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(3) },
            )
            addView(
                context.label("UID $artistId", 12f, 500, 0xCCFFFFFF.toInt()).apply {
                    fontFeatureSettings = "tnum"
                },
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(2) },
            )
        }
        identityRow.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(14) })
        heroContent.addView(identityRow, LinearLayout.LayoutParams(-1, -2))

        heroContent.addView(
            context.label(
                context.getString(R.string.corpus_artist_works_subtitle),
                12.5f,
                500,
                0xD9FFFFFF.toInt(),
            ).apply { lineHeightRatio(1.38f) },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(12) },
        )

        val pills = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                buildGlassPill(
                    context.getString(R.string.corpus_artist_works_open_profile),
                    R.drawable.ic_setcat_person,
                ) { onOpenProfile(Analytics.CorpusInteractionMethod.HERO_PILL) },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(8) },
            )
            addView(
                buildGlassPill(context.getString(R.string.corpus_search_tab_works), R.drawable.ic_search_black_24dp, onSearchByName),
                LinearLayout.LayoutParams(-2, -2),
            )
        }
        val pillScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(pills, LayoutParams(-2, -2))
        }
        heroContent.addView(pillScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(12) })
    }

    override fun onDetachedFromWindow() {
        glide.clear(avatarView)
        super.onDetachedFromWindow()
    }
}
