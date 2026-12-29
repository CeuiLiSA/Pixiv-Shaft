package ceui.pixiv.ui.prime

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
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
import androidx.lifecycle.viewModelScope
import ceui.lisa.R
import ceui.lisa.activities.SearchActivity
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.UActivity
import ceui.lisa.databinding.FragmentCorpusShowcaseBinding
import ceui.lisa.utils.Common
import ceui.lisa.utils.GlideUtil
import ceui.lisa.utils.Params
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.UserPreview
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.TagGraphRelatedItem
import ceui.pixiv.ui.artlist.ARTLIST_SHEET_OVERLAP_DP
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.RankUpgradeSheet
import ceui.pixiv.ui.recommend.isRankPreviewGated
import ceui.pixiv.ui.recommend.showRankUpgradeSheet
import ceui.pixiv.ui.recommend.trackRankGateActionBlock
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.utils.pinHostGlide
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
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
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@HiltViewModel
class CorpusTagDetailViewModel @Inject constructor() : ViewModel() {

    private val _query = MutableStateFlow(CorpusWorksQuery())
    val query: StateFlow<CorpusWorksQuery> = _query.asStateFlow()

    private val _topicAuthors = MutableStateFlow<List<UserPreview>>(emptyList())
    val topicAuthors: StateFlow<List<UserPreview>> = _topicAuthors.asStateFlow()

    private val _relatedTags = MutableStateFlow<List<TagGraphRelatedItem>>(emptyList())
    val relatedTags: StateFlow<List<TagGraphRelatedItem>> = _relatedTags.asStateFlow()

    private val _heroCoverUrl = MutableStateFlow<String?>(null)
    val heroCoverUrl: StateFlow<String?> = _heroCoverUrl.asStateFlow()

    private var initialized = false
    private var authorsLoadedForMax: Boolean? = null
    private var relatedTagsLoadedForMax: Boolean? = null
    private var relatedTagsLoadedFor: String? = null

    fun initialize(tag: String, initialKind: CorpusWorkKind) {
        if (initialized) return
        initialized = true
        _query.value = CorpusWorksQuery(
            selector = CorpusSelector.Tag(tag),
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

    fun ensureRelatedTagsLoaded(tag: String, hasMaxAccess: Boolean) {
        val clean = tag.trim()
        if (!hasMaxAccess || !CorpusTopicSupport.isAvailable() || clean.isEmpty()) {
            relatedTagsLoadedForMax = false
            _relatedTags.value = emptyList()
            return
        }
        if (relatedTagsLoadedForMax == true && relatedTagsLoadedFor == clean) return
        relatedTagsLoadedForMax = true
        relatedTagsLoadedFor = clean
        viewModelScope.launch {
            val items = try {
                withTimeoutOrNull(2_000L) {
                    withContext(Dispatchers.IO) {
                        Client.pixshaft.tagRelated(
                            tag = clean,
                            r18 = corpusMaxRestrict(),
                            limit = 16,
                        ).related
                    }
                }.orEmpty()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList()
            }
            if (relatedTagsLoadedForMax == true && relatedTagsLoadedFor == clean) {
                _relatedTags.value = items
            }
        }
    }

    fun ensureAuthorsLoaded(tag: String, hasMaxAccess: Boolean) {
        if (!hasMaxAccess) {
            authorsLoadedForMax = false
            _topicAuthors.value = emptyList()
            return
        }
        if (authorsLoadedForMax == true) return
        authorsLoadedForMax = true
        viewModelScope.launch {
            val authors = CorpusTopicSupport.fetchTopicAuthorsForStrip(
                tag = tag,
                r18 = corpusMaxRestrict(),
                limit = FirstPartyApiSupport.TOPIC_AUTHORS_STRIP_LIMIT,
                timeoutMs = 2_500L,
                hasMaxAccess = true,
            )
            _topicAuthors.value = authors
        }
    }
}

/**
 * Upgraded 2026 Tag Archive Detail (`TemplateRoute.CORPUS_TAG_DETAIL`), matching `ArtlistDetailFragment`:
 * - Full-bleed atmospheric blurred Hero + `#TagName` + quick glass actions + inline representative authors strip
 * - Overlapping 26dp curved sheet morphing to 0dp on collapse + split Illust/Novel & Sort/Filter control bar
 * - Preserves MAX 30-item preview on pure default (`illust` + `popular` + no filters), and cleanly gates
 *   `novel` / `new` / `min_bookmarks` / `ai=exclude` / pagination through [RankUpgradeSheet].
 */
@AndroidEntryPoint
class CorpusTagDetailFragment :
    Fragment(R.layout.fragment_corpus_showcase),
    CorpusHeroCoverListener,
    CorpusResetFilterHost {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    @Inject lateinit var settingsProvider: SettingsProvider

    @Inject lateinit var channelStore: CorpusChannelStore

    private val model: CorpusTagDetailViewModel by viewModels()
    private val glide: RequestManager by lazy { Glide.with(this) }

    private var binding: FragmentCorpusShowcaseBinding? = null
    private var heroView: TagDetailHeroView? = null
    private var sheetHeader: CorpusCurvedSheetHeaderView? = null
    private var filterToolbar: CorpusFilterToolbarView? = null

    private var statusBarInset = 0
    private var navBarInset = 0
    private var appliedToolbarHeightPx = -1
    private var lastAppBarOffset = 0
    private var topChromeOverHero: Boolean? = null
    private var mountedKey: String? = null

    private val tagName: String
        get() = requireArguments().getString(CorpusTagsFragment.ARG_TAG).orEmpty().trim()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        pinHostGlide(glide)
        val b = FragmentCorpusShowcaseBinding.bind(view)
        binding = b
        val ctx = requireContext()

        val initialKind = CorpusWorkKind.fromApi(arguments?.getString(CorpusNavigation.ARG_INITIAL_KIND))
        val effectiveInitialKind = if (entitlements.hasAccess(MembershipTier.MAX)) initialKind else CorpusWorkKind.ILLUST
        model.initialize(tagName, effectiveInitialKind)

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
                        mountFeedIfNeeded(q)
                    }
                }
                launch {
                    model.heroCoverUrl.collect { url ->
                        heroView?.bindBackdropUrl(url)
                    }
                }
                launch {
                    model.topicAuthors.collect { authors ->
                        heroView?.bindAuthors(authors)
                    }
                }
                launch {
                    model.relatedTags.collect { related ->
                        heroView?.bindRelatedTags(related)
                    }
                }
                launch {
                    entitlements.snapshot.collect { snapshot ->
                        val hasMax = snapshot.hasRankAccess(MembershipTier.MAX)
                        model.ensureRelatedTagsLoaded(tagName, hasMax)
                        model.ensureAuthorsLoaded(tagName, hasMax)
                        if (!hasMax && !model.query.value.allowsFirstPagePreview()) {
                            model.updateQuery {
                                it.copy(
                                    kind = CorpusWorkKind.ILLUST,
                                    sort = CorpusWorkSort.POPULAR,
                                    minBookmarks = 0,
                                    excludeAi = false,
                                )
                            }
                        }
                    }
                }
                launch {
                    SessionManager.loggedInAccount.asFlow().collect {
                        mountFeedIfNeeded(model.query.value)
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
            scope = Analytics.CorpusScope.TAG_DETAIL,
            key = Analytics.CorpusFilterKey.RESET,
            value = Analytics.CorpusFilterValue.RESET,
            currentTier = entitlements.currentCorpusUserTier(),
            method = Analytics.CorpusFilterMethod.EMPTY_STATE,
        )
        model.resetFilters()
    }

    private fun setupChrome(b: FragmentCorpusShowcaseBinding) {
        val ctx = requireContext()
        b.topBarTitle.text = getString(R.string.corpus_tag_detail_title_format, tagName)
        b.navBackContainer.pressScale(0.92f)
        b.navBackContainer.setOnClickListener { v ->
            WitHaptics.tick(v)
            activity?.onBackPressedDispatcher?.onBackPressed()
        }
        if (CorpusTopicSupport.isAvailable()) {
            CorpusTopicSupport.withNormalizedSingleTopicTag(viewLifecycleOwner.lifecycleScope, tagName) { topicTag ->
                if (topicTag != null && binding != null) {
                    b.navActionContainer.isVisible = true
                    b.navActionContainer.contentDescription = getString(R.string.corpus_topic_authors)
                    b.navActionIcon.setImageResource(R.drawable.ic_setcat_person)
                    b.navActionContainer.pressScale(0.92f)
                    b.navActionContainer.setOnClickListener { v ->
                        WitHaptics.tick(v)
                        analytics.corpusTagAction(
                            scope = Analytics.CorpusScope.TAG_DETAIL,
                            action = Analytics.CorpusTagAction.SEE_ALL_AUTHORS,
                            currentTier = entitlements.currentCorpusUserTier(),
                            method = Analytics.CorpusInteractionMethod.TOOLBAR,
                        )
                        openTopicAuthorsOrGate(topicTag)
                    }
                    topChromeOverHero?.let { over ->
                        styleFloatingChromeButton(ctx, V3Palette.from(ctx), b.navActionPill, b.navActionIcon, over)
                    }
                }
            }
        }
    }

    private fun setupAppBar(b: FragmentCorpusShowcaseBinding) {
        val ctx = requireContext()
        val hero = TagDetailHeroView(
            context = ctx,
            glide = glide,
            tagName = tagName,
            onPixivSearch = {
                analytics.corpusTagAction(
                    scope = Analytics.CorpusScope.TAG_DETAIL,
                    action = Analytics.CorpusTagAction.PIXIV_SEARCH,
                    currentTier = entitlements.currentCorpusUserTier(),
                    method = Analytics.CorpusInteractionMethod.HERO_PILL,
                )
                startActivity(
                    Intent(ctx, SearchActivity::class.java)
                        .putExtra(Params.KEY_WORD, tagName)
                        .putExtra(Params.INDEX, 0),
                )
            },
            onSaveChannel = {
                analytics.corpusTagAction(
                    scope = Analytics.CorpusScope.TAG_DETAIL,
                    action = Analytics.CorpusTagAction.SAVE_CHANNEL,
                    currentTier = entitlements.currentCorpusUserTier(),
                    method = Analytics.CorpusInteractionMethod.HERO_PILL,
                )
                showAddTagToChannelDialog(
                    channelStore = channelStore,
                    tag = tagName,
                    analytics = analytics,
                    entitlements = entitlements,
                    entry = Analytics.CorpusChannelEntry.TAG_DETAIL,
                )
            },
            onCopyTag = {
                analytics.corpusTagAction(
                    scope = Analytics.CorpusScope.TAG_DETAIL,
                    action = Analytics.CorpusTagAction.COPY_TAG,
                    currentTier = entitlements.currentCorpusUserTier(),
                    method = Analytics.CorpusInteractionMethod.HERO_PILL,
                )
                Common.copy(ctx, tagName)
            },
            onAuthorClick = { uid ->
                analytics.corpusTagAction(
                    scope = Analytics.CorpusScope.TAG_DETAIL,
                    action = Analytics.CorpusTagAction.AUTHOR_PROFILE,
                    currentTier = entitlements.currentCorpusUserTier(),
                    method = Analytics.CorpusInteractionMethod.AVATAR,
                )
                startActivity(Intent(ctx, UActivity::class.java).putExtra(Params.USER_ID, uid))
            },
            onAuthorLongClick = { user ->
                val tier = entitlements.currentCorpusUserTier()
                analytics.corpusTagAction(
                    scope = Analytics.CorpusScope.TAG_DETAIL,
                    action = Analytics.CorpusTagAction.AUTHOR_WORKS,
                    currentTier = tier,
                    method = Analytics.CorpusInteractionMethod.LONG_CLICK,
                )
                analytics.corpusEntry(
                    entry = Analytics.CorpusEntry.TAG_DETAIL_AUTHOR,
                    scope = Analytics.CorpusScope.ARTIST_WORKS,
                    currentTier = tier,
                )
                CorpusNavigation.openArtistWorks(
                    context = ctx,
                    artistId = user.id,
                    artistName = user.name,
                    artistAvatarUrl = user.profile_image_urls?.medium,
                )
            },
            onSeeAllAuthors = {
                analytics.corpusTagAction(
                    scope = Analytics.CorpusScope.TAG_DETAIL,
                    action = Analytics.CorpusTagAction.SEE_ALL_AUTHORS,
                    currentTier = entitlements.currentCorpusUserTier(),
                    method = Analytics.CorpusInteractionMethod.HERO,
                )
                openTopicAuthorsOrGate(tagName)
            },
            onRelatedTagClick = { related ->
                CorpusNavigation.openTagDetail(
                    context = ctx,
                    tag = related.name,
                    initialKind = model.query.value.kind,
                )
            },
            onOpenConstellation = {
                CorpusNavigation.openConstellation(ctx, tagName)
            },
        ).also { heroView = it }

        val sheet = CorpusCurvedSheetHeaderView(ctx).also { sheetHeader = it }
        val toolbar = CorpusFilterToolbarView(
            context = ctx,
            allowShelfSort = false,
            onSelectKind = { kind ->
                applyFilterOrGate(
                    filterKey = Analytics.CorpusFilterKey.KIND,
                    filterValue = kind.toFilterValue(),
                    method = Analytics.CorpusFilterMethod.CONTROL,
                ) { it.copy(kind = kind) }
            },
            onSelectSort = { sort ->
                applyFilterOrGate(
                    filterKey = Analytics.CorpusFilterKey.SORT,
                    filterValue = sort.toFilterValue(),
                    method = Analytics.CorpusFilterMethod.MENU,
                ) { it.copy(sort = sort) }
            },
            onSelectMinBookmarks = { min ->
                applyFilterOrGate(
                    filterKey = Analytics.CorpusFilterKey.MIN_BOOKMARKS,
                    filterValue = minBookmarksToFilterValue(min),
                    method = Analytics.CorpusFilterMethod.MENU,
                ) { it.copy(minBookmarks = min) }
            },
            onToggleExcludeAi = { noAi ->
                applyFilterOrGate(
                    filterKey = Analytics.CorpusFilterKey.EXCLUDE_AI,
                    filterValue = if (noAi) Analytics.CorpusFilterValue.ON else Analytics.CorpusFilterValue.OFF,
                    method = Analytics.CorpusFilterMethod.MENU,
                ) { it.copy(excludeAi = noAi) }
            },
            onResetFilters = {
                analytics.corpusFilter(
                    scope = Analytics.CorpusScope.TAG_DETAIL,
                    key = Analytics.CorpusFilterKey.RESET,
                    value = Analytics.CorpusFilterValue.RESET,
                    currentTier = entitlements.currentCorpusUserTier(),
                    method = Analytics.CorpusFilterMethod.CONTROL,
                )
                model.resetFilters()
            },
            readExcludeAi = { model.query.value.excludeAi },
            onRemoveMinBookmarksChip = {
                applyFilterOrGate(
                    filterKey = Analytics.CorpusFilterKey.MIN_BOOKMARKS,
                    filterValue = Analytics.CorpusFilterValue.BM_ANY,
                    method = Analytics.CorpusFilterMethod.CHIP_REMOVE,
                ) { it.copy(minBookmarks = 0) }
            },
            onRemoveExcludeAiChip = {
                applyFilterOrGate(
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

    private fun applyFilterOrGate(
        filterKey: Analytics.CorpusFilterKey,
        filterValue: Analytics.CorpusFilterValue,
        method: Analytics.CorpusFilterMethod,
        transform: (CorpusWorksQuery) -> CorpusWorksQuery,
    ) {
        val current = model.query.value
        val candidate = transform(current)
        if (candidate == current) return
        if (!entitlements.hasAccess(MembershipTier.MAX) && !candidate.allowsFirstPagePreview()) {
            if (showRankUpgradeSheet(TemplateRoute.CORPUS_TAG_DETAIL, RankUpgradeSheet.Trigger.PICKER)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = TemplateRoute.CORPUS_TAG_DETAIL,
                    trigger = Analytics.RankGateTrigger.PICKER,
                    method = Analytics.RankGateBlockMethod.PICKER,
                )
            }
            // Keep UI snapped to current valid query
            filterToolbar?.bind(current, animate = true)
            return
        }
        analytics.corpusFilter(
            scope = Analytics.CorpusScope.TAG_DETAIL,
            key = filterKey,
            value = filterValue,
            currentTier = entitlements.currentCorpusUserTier(),
            method = method,
        )
        model.updateQuery { candidate }
    }

    private fun mountFeedIfNeeded(query: CorpusWorksQuery) {
        val b = binding ?: return
        val uid = SessionManager.loggedInUid
        val key = "$uid:$tagName:${query.kind}:${query.effectiveSort}:${query.minBookmarks}:${query.excludeAi}"
        val existing = currentFeedChild()
        if (existing != null && (mountedKey == key || existing.tag == key)) {
            mountedKey = key
            (existing as? CorpusScrollablePage)?.applyBottomPadding(navBarInset + requireContext().dp(20))
            return
        }
        mountedKey = key

        val child: Fragment = when (query.kind) {
            CorpusWorkKind.ILLUST -> CorpusWorksIllustFeedFragment.newInstance(
                query = query,
                gateRoute = TemplateRoute.CORPUS_TAG_DETAIL,
                innerRefreshEnabled = true,
            )
            CorpusWorkKind.NOVEL -> CorpusWorksNovelFeedFragment.newInstance(
                query = query,
                gateRoute = TemplateRoute.CORPUS_TAG_DETAIL,
                innerRefreshEnabled = true,
            )
        }
        if (isAdded && !childFragmentManager.isStateSaved) {
            childFragmentManager.beginTransaction()
                .replace(b.showcaseContentHost.id, child, key)
                .commit()
            b.showcaseContentHost.post {
                (currentFeedChild() as? CorpusScrollablePage)
                    ?.applyBottomPadding(navBarInset + requireContext().dp(20))
            }
        }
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
            if (b.navActionContainer.isVisible) {
                styleFloatingChromeButton(ctx, palette, b.navActionPill, b.navActionIcon, overHero)
            }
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

    private fun openTopicAuthorsOrGate(topicTag: String) {
        if (isRankPreviewGated(TemplateRoute.CORPUS_TAG_DETAIL, entitlements)) {
            if (showRankUpgradeSheet(TemplateRoute.CORPUS_TAG_DETAIL, RankUpgradeSheet.Trigger.TOPIC_ACTION)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = TemplateRoute.CORPUS_TAG_DETAIL,
                    trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
                    method = Analytics.RankGateBlockMethod.TOPIC_AUTHORS,
                )
            }
        } else {
            CorpusTopicNavigation.openAuthors(requireContext(), topicTag)
        }
    }

    private fun syncGlassQuality() {
        val settings = if (::settingsProvider.isInitialized) settingsProvider.current() else null
        binding?.showcaseGlassRoot?.quality = WitLiquidGlassQuality.fromOrdinal(settings?.liquidGlassQuality ?: 0)
    }

    companion object {
        fun newInstance(
            tag: String,
            initialKind: CorpusWorkKind = CorpusWorkKind.ILLUST,
        ): CorpusTagDetailFragment = CorpusTagDetailFragment().apply {
            arguments = bundleOf(
                CorpusTagsFragment.ARG_TAG to tag,
                CorpusNavigation.ARG_INITIAL_KIND to initialKind.apiValue,
            )
        }
    }
}

private class TagDetailHeroView(
    context: Context,
    glide: RequestManager,
    tagName: String,
    onPixivSearch: () -> Unit,
    onSaveChannel: () -> Unit,
    onCopyTag: () -> Unit,
    private val onAuthorClick: (Long) -> Unit,
    private val onAuthorLongClick: (ceui.loxia.User) -> Unit,
    onSeeAllAuthors: () -> Unit,
    private val onRelatedTagClick: (TagGraphRelatedItem) -> Unit,
    onOpenConstellation: () -> Unit,
) : CorpusAtmosphericHeroBase(context, glide) {

    private val relatedContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isVisible = false
    }
    private val relatedStrip = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val authorsContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isVisible = false
    }
    private val authorsStrip = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val trackedAvatars = ArrayList<ImageView>()
    private val trackedRelatedThumbs = ArrayList<ImageView>()

    init {
        val title = context.label("#$tagName", 24f, 700, Color.WHITE).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(context.dpF(5f), 0f, context.dpF(1.5f), 0x55000000)
        }
        val eyebrow = context.label(
            context.getString(R.string.corpus_tag_detail_eyebrow),
            10.5f,
            700,
            0xE6FFFFFF.toInt(),
        ).apply {
            letterSpacing = 0.08f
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

        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                buildGlassPill(context.getString(R.string.tag_constellation_open_from_tag), R.drawable.ic_setcat_sparkle, onOpenConstellation),
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(8) },
            )
            addView(
                buildGlassPill(context.getString(R.string.corpus_tag_detail_pixiv_search), R.drawable.ic_search_black_24dp, onPixivSearch),
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(8) },
            )
            addView(
                buildGlassPill(context.getString(R.string.corpus_tag_detail_save_channel), R.drawable.ic_add_black_24dp, onSaveChannel),
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(8) },
            )
            addView(
                buildGlassPill(context.getString(R.string.v3_tag_menu_copy_original), R.drawable.chat_ic_content_copy, onCopyTag),
                LinearLayout.LayoutParams(-2, -2),
            )
        }
        val actionScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(actionRow, LayoutParams(-2, -2))
        }
        heroContent.addView(actionScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(14) })

        // Inline Co-occurrence Related Tags Strip (zero Pixiv calls via /v1/tags/related)
        val relatedHeader = context.label(
            context.getString(R.string.corpus_tag_detail_related_heading),
            12f,
            600,
            0xD9FFFFFF.toInt(),
        )
        val relatedScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(relatedStrip, LayoutParams(-2, -2))
        }
        relatedContainer.addView(relatedHeader, LinearLayout.LayoutParams(-1, -2))
        relatedContainer.addView(relatedScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
        heroContent.addView(relatedContainer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(14) })

        // Inline Representative Authors Strip inside the Hero
        val authorsHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                context.label(
                    context.getString(R.string.corpus_tag_detail_authors_heading),
                    12f,
                    600,
                    0xD9FFFFFF.toInt(),
                ),
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            val allBtn = context.label(
                context.getString(R.string.corpus_tag_detail_authors_all),
                12f,
                700,
                Color.WHITE,
            ).apply {
                setPadding(context.dp(8), context.dp(4), context.dp(4), context.dp(4))
                background = context.ripple(null, shape(context.dpF(10f), Color.WHITE))
                isClickable = true
                isFocusable = true
                pressScale(0.95f)
                setOnClickListener { v ->
                    WitHaptics.tick(v)
                    onSeeAllAuthors()
                }
            }
            addView(allBtn, LinearLayout.LayoutParams(-2, -2))
        }
        val stripScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(authorsStrip, LayoutParams(-2, -2))
        }
        authorsContainer.addView(authorsHeader, LinearLayout.LayoutParams(-1, -2))
        authorsContainer.addView(stripScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
        heroContent.addView(authorsContainer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(14) })
    }

    fun bindRelatedTags(items: List<TagGraphRelatedItem>) {
        trackedRelatedThumbs.forEach { glide.clear(it) }
        trackedRelatedThumbs.clear()
        relatedStrip.removeAllViews()
        relatedContainer.isVisible = items.isNotEmpty()
        if (items.isEmpty()) return

        items.forEachIndexed { idx, item ->
            val translated = item.translated_name?.trim()?.takeIf { it.isNotEmpty() && it != item.name }
            val thumbUrl = item.preview.firstOrNull()?.trim()?.takeIf { it.startsWith("https://") }
            val pill = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = context.dp(34)
                setPadding(
                    if (thumbUrl != null) context.dp(5) else context.dp(12),
                    context.dp(4),
                    context.dp(12),
                    context.dp(4),
                )
                background = context.ripple(
                    shape(context.dpF(999f), 0x26FFFFFF, 0x3DFFFFFF, context.hairlinePx()),
                    shape(context.dpF(999f), Color.WHITE),
                )
                isClickable = true
                isFocusable = true
                pressScale(0.94f)
                setOnClickListener { v ->
                    WitHaptics.tick(v)
                    onRelatedTagClick(item)
                }
            }

            if (thumbUrl != null) {
                val thumb = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = shape(context.dpF(999f), 0x33FFFFFF)
                    clipToOutline = true
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                trackedRelatedThumbs.add(thumb)
                glide.load(GlideUtil.getUrl(thumbUrl))
                    .placeholder(R.color.v3_surface_2)
                    .into(thumb)
                pill.addView(
                    thumb,
                    LinearLayout.LayoutParams(context.dp(24), context.dp(24)).apply {
                        marginEnd = context.dp(7)
                    },
                )
            }

            val titleCol = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleCol.addView(
                context.label("#${item.name}", 12f, 700, Color.WHITE).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(-2, -2),
            )
            if (translated != null) {
                titleCol.addView(
                    context.label(" · $translated", 11f, 500, 0xCCFFFFFF.toInt()).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(-2, -2),
                )
            }
            pill.addView(titleCol, LinearLayout.LayoutParams(-2, -2))

            // Subtle staggered entrance for the visible first wave of pills
            if (idx < 8) {
                pill.alpha = 0f
                pill.translationX = context.dpF(10f)
                pill.animate()
                    .alpha(1f)
                    .translationX(0f)
                    .setStartDelay((idx * 24L).coerceAtMost(160L))
                    .setDuration(220L)
                    .start()
            }
            relatedStrip.addView(pill, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(8) })
        }
    }

    fun bindAuthors(authors: List<UserPreview>) {
        trackedAvatars.forEach { glide.clear(it) }
        trackedAvatars.clear()
        authorsStrip.removeAllViews()
        authorsContainer.isVisible = authors.isNotEmpty()
        if (authors.isEmpty()) return

        authors.forEach { preview ->
            val user = preview.user ?: return@forEach
            val tile = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(context.dp(4), context.dp(2), context.dp(4), context.dp(2))
                background = context.ripple(null, shape(context.dpF(14f), Color.WHITE))
                isClickable = true
                isFocusable = true
                pressScale(0.94f)
                setOnClickListener { v ->
                    WitHaptics.tick(v)
                    onAuthorClick(user.id)
                }
                setOnLongClickListener { v ->
                    WitHaptics.prepareLongClick(v)
                    onAuthorLongClick(user)
                    true
                }
            }
            val ring = FrameLayout(context).apply {
                background = shape(context.dpF(999f), 0x26FFFFFF, 0x70FFFFFF, context.dp(1).coerceAtLeast(2))
                setPadding(context.dp(2), context.dp(2), context.dp(2), context.dp(2))
            }
            val avatar = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = shape(context.dpF(999f), 0x33FFFFFF)
                clipToOutline = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            ring.addView(avatar, FrameLayout.LayoutParams(-1, -1))
            trackedAvatars.add(avatar)
            glide.load(GlideUtil.getUrl(user.profile_image_urls?.medium))
                .placeholder(R.color.v3_surface_2)
                .error(R.drawable.no_profile)
                .into(avatar)

            tile.addView(ring, LinearLayout.LayoutParams(context.dp(44), context.dp(44)))
            tile.addView(
                context.label(user.name.orEmpty(), 11f, 500, 0xEBFFFFFF.toInt()).apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(context.dp(60), -2).apply { topMargin = context.dp(4) },
            )
            authorsStrip.addView(tile, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(6) })
        }
    }

    override fun onDetachedFromWindow() {
        trackedAvatars.forEach { glide.clear(it) }
        trackedAvatars.clear()
        trackedRelatedThumbs.forEach { glide.clear(it) }
        trackedRelatedThumbs.clear()
        super.onDetachedFromWindow()
    }
}

internal fun corpusMaxRestrict(): Int = if (Shaft.sSettings?.isR18FilterTempEnable == true) 0 else 2
