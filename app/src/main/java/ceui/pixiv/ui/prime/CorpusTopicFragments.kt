package ceui.pixiv.ui.prime

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.activities.SearchActivity
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.activities.UActivity
import ceui.lisa.databinding.FragmentToolbarFeedBinding
import ceui.lisa.utils.DensityUtil
import ceui.lisa.utils.Params
import ceui.lisa.view.SpacesItemWithOptionalHeadDecoration
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.db.mirror.BookmarkMirrorService
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.databinding.ItemFeedAppendFooterBinding
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.CorpusTopicUpdatesQuery
import ceui.pixiv.ui.common.IllustDetailFeedPagination
import ceui.pixiv.ui.common.IllustFeedFragment
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.JustifiedItemDecoration
import ceui.pixiv.ui.common.JustifiedLayoutManager
import ceui.pixiv.ui.common.UserFeedFragment
import ceui.pixiv.ui.common.UserFeedItem
import ceui.pixiv.ui.common.setUpToolbar
import ceui.pixiv.ui.common.tintMenuIconsWhite
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.common.withMirroredBookmarks
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.DiscoverRankPolicy
import ceui.pixiv.ui.recommend.RankUpgradeSheet
import ceui.pixiv.ui.recommend.applyRankPreviewGate
import ceui.pixiv.ui.recommend.isRankPreviewGated
import ceui.pixiv.ui.recommend.observeRankEntitlement
import ceui.pixiv.ui.recommend.rankUpgradeFooterRenderer
import ceui.pixiv.ui.recommend.showRankUpgradeSheet
import ceui.pixiv.ui.recommend.trackRankGateActionBlock
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.shape
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.IOException
import javax.inject.Inject
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import timber.log.Timber

private suspend fun <T> loadTopic(
    request: suspend () -> T,
    waitingForFirstItems: (T) -> Boolean,
    waits: List<Long> = listOf(1500L, 3000L, 5500L),
): T {
    var page: T? = null
    var lastError: Throwable? = null
    var retryAfterUsed = false
    for (attempt in 0..waits.size) {
        try {
            val loaded = request()
            page = loaded
            lastError = null
            if (!waitingForFirstItems(loaded)) return loaded
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val retryAfterMs = FirstPartyApiSupport.parseRetryAfterMs(t, default503Ms = 15_000L)
            // 仅对极短的限流退避（≤5s）保守重试一次；长等待（如 503 默认 15s）直接交由 UI 提示稍后重试，避免长阻塞。
            if (retryAfterMs == null || retryAfterUsed || retryAfterMs > 5_000L || attempt >= waits.size) throw t
            retryAfterUsed = true
            lastError = t
            delay(retryAfterMs)
            continue
        }
        if (attempt < waits.size) {
            delay(waits[attempt])
        }
    }
    return page ?: throw (lastError ?: IOException("Corpus topic unavailable"))
}

private data object PartialTopicUpdates : FeedItem {
    override val feedKey: Any get() = this
}

private data object TopicContinuationDividerItem : FeedItem {
    override val feedKey: Any get() = "topic_continuation_divider"
}

private data object TopicPartialBannerItem : FeedItem {
    override val feedKey: Any get() = "topic_partial_banner"
}

object CorpusTopicNavigation {
    const val MAX_TAGS = 12
    const val TAGS = "corpusTopicTags"
    const val ARG_TITLE = "corpusTopicTitle"
    const val ARG_SUBTITLE = "corpusTopicSubtitle"
    const val ARG_EXCLUDE_AI_OVERRIDE = "corpusTopicExcludeAi"

    @JvmStatic
    fun openAuthors(context: Context, tag: String) {
        val cleanTag = CorpusTopicSupport.normalizeSingleTopicTag(tag) ?: return
        context.startActivity(
            Intent(context, TemplateActivity::class.java)
                .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.CORPUS_TOPIC_AUTHORS.key)
                .putExtra(CorpusTagsFragment.ARG_TAG, cleanTag),
        )
    }

    @JvmStatic
    @JvmOverloads
    fun openUpdates(
        context: Context,
        tags: List<String>,
        title: String? = null,
        subtitle: String? = null,
        excludeAiOverride: Boolean? = null,
    ) {
        val cleanTags = CorpusTopicSupport.collectCleanTags(tags, emptyList(), MAX_TAGS)
        if (cleanTags.isEmpty()) return
        context.startActivity(
            Intent(context, TemplateActivity::class.java)
                .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.CORPUS_TOPIC_UPDATES.key)
                .putStringArrayListExtra(TAGS, ArrayList(cleanTags))
                .apply {
                    if (!title.isNullOrBlank()) putExtra(ARG_TITLE, title)
                    if (!subtitle.isNullOrBlank()) putExtra(ARG_SUBTITLE, subtitle)
                    if (excludeAiOverride != null) putExtra(ARG_EXCLUDE_AI_OVERRIDE, excludeAiOverride)
                },
        )
    }
}

/**
 * 统一执行「题材作者 / 标签精选」的 MAX 门控：
 * - 已拥有 MAX 权限（或远端急停关闭门控）：直接打开目标页；
 * - 未解锁：弹出 [RankUpgradeSheet]（[RankUpgradeSheet.Trigger.TOPIC_ACTION]）并记 `rank_gate_block`。
 */
object CorpusTopicGate {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    internal interface CorpusTopicGateEntryPoint {
        fun planEntitlements(): PlanEntitlements
        fun analytics(): Analytics
    }

    @JvmStatic
    @JvmOverloads
    fun openAuthors(
        fragment: Fragment,
        entitlements: PlanEntitlements,
        analytics: Analytics,
        tag: String,
        gateRoute: TemplateRoute = TemplateRoute.CORPUS_LIBRARY,
    ) {
        if (!fragment.isAdded) return
        val ctx = fragment.context ?: return
        if (!entitlements.hasAccess(MembershipTier.MAX)) {
            if (fragment.showRankUpgradeSheet(gateRoute, RankUpgradeSheet.Trigger.TOPIC_ACTION)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = gateRoute,
                    trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
                    method = Analytics.RankGateBlockMethod.TOPIC_AUTHORS,
                )
            }
            return
        }
        CorpusTopicNavigation.openAuthors(ctx, tag)
    }

    @JvmStatic
    @JvmOverloads
    fun openUpdates(
        fragment: Fragment,
        entitlements: PlanEntitlements,
        analytics: Analytics,
        tags: List<String>,
        title: String? = null,
        subtitle: String? = null,
        gateRoute: TemplateRoute = TemplateRoute.CORPUS_LIBRARY,
        excludeAiOverride: Boolean? = null,
    ) {
        if (!fragment.isAdded) return
        val ctx = fragment.context ?: return
        if (!entitlements.hasAccess(MembershipTier.MAX)) {
            if (fragment.showRankUpgradeSheet(gateRoute, RankUpgradeSheet.Trigger.TOPIC_ACTION)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = gateRoute,
                    trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
                    method = Analytics.RankGateBlockMethod.TOPIC_UPDATES,
                )
            }
            return
        }
        CorpusTopicNavigation.openUpdates(ctx, tags, title, subtitle, excludeAiOverride)
    }

    /** 供自定义 View（仅持有 Context，无 Fragment 实例）使用，通过 Hilt SingletonComponent EntryPoint 校验 MAX。 */
    @JvmStatic
    @JvmOverloads
    fun openAuthorsFromContext(
        context: Context,
        tag: String,
        gateRoute: TemplateRoute = TemplateRoute.CORPUS_LIBRARY,
    ) {
        val entry = runCatching {
            EntryPointAccessors.fromApplication(
                context.applicationContext,
                CorpusTopicGateEntryPoint::class.java,
            )
        }.getOrNull()
        val entitlements = entry?.planEntitlements()
        val analytics = entry?.analytics()
        if (entitlements == null || !entitlements.hasAccess(MembershipTier.MAX)) {
            val activity = context.findFragmentActivity()
            if (activity != null &&
                RankUpgradeSheet.show(
                    activity.supportFragmentManager,
                    gateRoute,
                    RankUpgradeSheet.Trigger.TOPIC_ACTION,
                ) &&
                entitlements != null &&
                analytics != null
            ) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = gateRoute,
                    trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
                    method = Analytics.RankGateBlockMethod.TOPIC_AUTHORS,
                )
            }
            return
        }
        CorpusTopicNavigation.openAuthors(context, tag)
    }

    private fun Context.findFragmentActivity(): FragmentActivity? {
        var current: Context? = this
        while (current is ContextWrapper) {
            if (current is FragmentActivity) return current
            current = current.baseContext
        }
        return current as? FragmentActivity
    }
}

@AndroidEntryPoint
class CorpusTopicAuthorsFragment : UserFeedFragment(
    R.layout.fragment_toolbar_feed,
    fadePreviewImagesOnLoad = true,
    requireKnownFollowState = true,
) {
    @Inject lateinit var bookmarkMirror: BookmarkMirrorService

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val binding by viewBinding(FragmentToolbarFeedBinding::bind)
    private val feedResultReporter = CorpusFeedResultReporter()

    private val topicTag: String
        get() = requireArguments().getString(CorpusTagsFragment.ARG_TAG).orEmpty().trim()

    override val emptyStateText: CharSequence
        get() = if (!entitlements.hasAccess(MembershipTier.MAX)) {
            getString(R.string.rank_gate_headline_max, getString(R.string.corpus_topic_authors))
        } else {
            getString(R.string.corpus_topic_authors_empty)
        }

    override val emptyStateAction: Pair<CharSequence, () -> Unit>?
        get() {
            if (!entitlements.hasAccess(MembershipTier.MAX)) {
                return getString(R.string.rank_gate_footer_cta_max) to {
                    if (showRankUpgradeSheet(TemplateRoute.CORPUS_LIBRARY, RankUpgradeSheet.Trigger.TOPIC_ACTION)) {
                        trackRankGateActionBlock(
                            analytics = analytics,
                            entitlements = entitlements,
                            route = TemplateRoute.CORPUS_LIBRARY,
                            trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
                            method = Analytics.RankGateBlockMethod.TOPIC_AUTHORS,
                        )
                    }
                }
            }
            val tag = CorpusTopicSupport.normalizeSingleTopicTag(topicTag) ?: return null
            return getString(R.string.corpus_topic_authors_empty_action) to {
                analytics.corpusArtistAction(
                    scope = Analytics.CorpusScope.TOPIC_AUTHORS,
                    action = Analytics.CorpusArtistAction.OPEN_TAG_SEARCH,
                    method = Analytics.CorpusInteractionMethod.EMPTY_STATE,
                    currentTier = entitlements.currentCorpusUserTier(),
                )
                openTagSearch(tag)
            }
        }

    override val feedViewModel by feedViewModels<String> {
        val rawTag = requireArguments().getString(CorpusTagsFragment.ARG_TAG).orEmpty()
        val mirror = bookmarkMirror
        val planEntitlements = entitlements
        FeedSource {
            if (!planEntitlements.hasAccess(MembershipTier.MAX)) {
                return@FeedSource FeedPage(emptyList(), null)
            }
            val tag = CorpusTopicSupport.normalizeSingleTopicTagOffMain(rawTag)
                ?: return@FeedSource FeedPage(emptyList(), null)
            val r18 = corpusMaxRestrict()
            val page = loadTopic(
                request = {
                    Client.pixshaft.corpusTopicAuthors(
                        tag = tag,
                        r18 = r18,
                        limit = FirstPartyApiSupport.TOPIC_AUTHORS_PAGE_LIMIT,
                    )
                },
                waitingForFirstItems = { it.pending && it.authors.isEmpty() },
            )
            // Positive matches are useful even while the local mirror is incomplete.
            val viewer = SessionManager.loggedInUid
            val authorIds = page.authors.mapNotNull { it.user?.id }
            val followed = mirror
                .bookmarkedAmong(MirrorContentType.USER, authorIds)
                .takeIf { SessionManager.loggedInUid == viewer }.orEmpty()
            val items = withContext(Dispatchers.Default) {
                page.authors.mapNotNull { preview ->
                    val user = preview.user ?: return@mapNotNull null
                    val visible = preview.illusts.filter { IllustFeedItem.of(it) != null }
                    if (user.id <= 0 || visible.isEmpty()) return@mapNotNull null
                    val state = true.takeIf { user.id in followed }
                    UserFeedItem(preview.copy(user = user.copy(is_followed = state), illusts = visible))
                }
            }
            if (items.isEmpty() && (page.pending || page.incomplete)) throw IOException("Corpus topic is still preparing")
            FeedPage(items, null)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        feedResultReporter.restoreState(savedInstanceState)
        setUpToolbar(binding, feedBinding.feedListView)
        val tag = topicTag
        binding.toolbarTitle.text = getString(R.string.corpus_topic_authors)
        if (tag.isNotBlank()) {
            binding.toolbarSubtitle.isVisible = true
            binding.toolbarSubtitle.text = CorpusTopicSupport.formatTagSummary(requireContext(), listOf(tag))
            CorpusTopicSupport.withNormalizedSingleTopicTag(viewLifecycleOwner.lifecycleScope, tag) { cleanTag ->
                if (cleanTag != null) {
                    binding.toolbar.menu.add(R.string.search).apply {
                        setIcon(R.drawable.ic_search_black_24dp)
                        setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                        setOnMenuItemClickListener {
                            analytics.corpusArtistAction(
                                scope = Analytics.CorpusScope.TOPIC_AUTHORS,
                                action = Analytics.CorpusArtistAction.OPEN_TAG_SEARCH,
                                method = Analytics.CorpusInteractionMethod.TOOLBAR,
                                currentTier = entitlements.currentCorpusUserTier(),
                            )
                            openTagSearch(cleanTag)
                            true
                        }
                    }
                    binding.toolbar.tintMenuIconsWhite()
                }
            }
        }
        var wasLocked = !entitlements.hasAccess(MembershipTier.MAX)
        if (wasLocked && savedInstanceState == null) {
            if (showRankUpgradeSheet(TemplateRoute.CORPUS_LIBRARY, RankUpgradeSheet.Trigger.TOPIC_ACTION)) {
                trackRankGateActionBlock(
                    analytics = analytics,
                    entitlements = entitlements,
                    route = TemplateRoute.CORPUS_LIBRARY,
                    trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
                    method = Analytics.RankGateBlockMethod.TOPIC_AUTHORS,
                )
            }
        }
        observeRankEntitlement(entitlements) { snapshot ->
            val nowLocked = !snapshot.hasRankAccess(MembershipTier.MAX)
            if (wasLocked && !nowLocked) {
                feedViewModel.refresh()
            } else if (wasLocked != nowLocked) {
                rerenderFeedState()
            }
            wasLocked = nowLocked
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        feedResultReporter.saveState(outState)
    }

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        val authorCount = state.visibleItems.count { it is UserFeedItem }
        feedResultReporter.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.TOPIC_AUTHORS,
            submode = Analytics.CorpusSearchSubmode.TOPIC_AUTHORS,
            state = state,
            contentCount = authorCount,
            isLocked = !entitlements.hasAccess(MembershipTier.MAX),
            previewLimit = null,
            currentTier = entitlements.currentCorpusUserTier(),
        )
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
                        scope = Analytics.CorpusScope.TOPIC_AUTHORS,
                        action = Analytics.CorpusArtistAction.CARD_MENU_WORKS,
                        method = Analytics.CorpusInteractionMethod.LONG_CLICK,
                        currentTier = tier,
                    )
                    analytics.corpusEntry(
                        entry = Analytics.CorpusEntry.ARTIST_CARD_MENU,
                        scope = Analytics.CorpusScope.ARTIST_WORKS,
                        currentTier = tier,
                    )
                    // 按接入指南：点选作者后用 user.id 查 works?artist=…，不能继续同时传 tag。
                    CorpusNavigation.openArtistWorks(
                        context = ctx,
                        artistId = user.id,
                        artistName = user.name,
                        artistAvatarUrl = user.profile_image_urls?.medium,
                    )
                } else {
                    analytics.corpusArtistAction(
                        scope = Analytics.CorpusScope.TOPIC_AUTHORS,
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

    private fun openTagSearch(tag: String) {
        startActivity(
            Intent(requireContext(), SearchActivity::class.java)
                .putExtra(Params.KEY_WORD, tag)
                .putExtra(Params.INDEX, 0),
        )
    }

    companion object {
        fun newInstance(tag: String) = CorpusTopicAuthorsFragment().apply {
            arguments = bundleOf(CorpusTagsFragment.ARG_TAG to tag)
        }
    }
}

@AndroidEntryPoint
class CorpusTopicUpdatesFragment : IllustFeedFragment(R.layout.fragment_toolbar_feed) {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val binding by viewBinding(FragmentToolbarFeedBinding::bind)
    private val feedResultReporter = CorpusFeedResultReporter()

    private val rawTags: List<String>
        get() = requireArguments().getStringArrayList(CorpusTopicNavigation.TAGS).orEmpty()

    override val emptyStateText: CharSequence
        get() = if (!entitlements.hasAccess(MembershipTier.MAX)) {
            getString(R.string.rank_gate_headline_max, getString(R.string.corpus_topic_updates))
        } else {
            getString(R.string.corpus_topic_updates_empty)
        }

    override val emptyStateAction: Pair<CharSequence, () -> Unit>?
        get() = if (!entitlements.hasAccess(MembershipTier.MAX)) {
            getString(R.string.rank_gate_footer_cta_max) to {
                if (showRankUpgradeSheet(TemplateRoute.CORPUS_LIBRARY, RankUpgradeSheet.Trigger.TOPIC_ACTION)) {
                    trackRankGateActionBlock(
                        analytics = analytics,
                        entitlements = entitlements,
                        route = TemplateRoute.CORPUS_LIBRARY,
                        trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
                        method = Analytics.RankGateBlockMethod.TOPIC_UPDATES,
                    )
                }
            }
        } else {
            null
        }

    override val feedViewModel by feedViewModels<String> {
        val raw = requireArguments().getStringArrayList(CorpusTopicNavigation.TAGS).orEmpty()
        val excludeAiArg = if (requireArguments().containsKey(CorpusTopicNavigation.ARG_EXCLUDE_AI_OVERRIDE)) {
            requireArguments().getBoolean(CorpusTopicNavigation.ARG_EXCLUDE_AI_OVERRIDE)
        } else {
            null
        }
        val planEntitlements = entitlements
        var generation = 0L
        var step = 0L
        var lastTopicSeed: Int? = null
        var pendingHeader: List<FeedItem> = emptyList()
        var continuationDividerEmitted = false
        val cursorStore = LinkedHashMap<String, CorpusTopicCursor>()

        fun storeCursor(cursor: CorpusTopicCursor?): String? {
            if (cursor == null || !cursor.hasMore) return null
            val token = "corpus_topic:$generation:${++step}"
            cursorStore[token] = cursor
            while (cursorStore.size > CURSOR_CACHE_LIMIT) {
                val oldest = cursorStore.keys.firstOrNull() ?: break
                cursorStore.remove(oldest)
            }
            return token
        }

        FeedSource { cursorToken ->
            val hasMax = planEntitlements.hasAccess(MembershipTier.MAX)
            val r18 = corpusMaxRestrict()
            if (!hasMax) {
                if (cursorToken != null) return@FeedSource FeedPage(emptyList(), null)
                generation++
                step = 0L
                pendingHeader = emptyList()
                continuationDividerEmitted = false
                cursorStore.clear()
                val cleanTags = withContext(Dispatchers.Default) {
                    CorpusTopicSupport.collectCleanTags(raw, emptyList(), CorpusTopicNavigation.MAX_TAGS)
                }
                if (cleanTags.isEmpty()) return@FeedSource FeedPage(emptyList(), null)
                // 免费 / PRO 预览态走公开的首屏预览接口（不请求无预览额度的 topic-updates / topic-authors），
                // 首屏底部由统一 applyRankPreviewGate 挂载与发现页一致的升级引导卡。
                val previewStartLane = FirstPartyApiSupport.nextRoamSeed(lastTopicSeed).also { lastTopicSeed = it }
                val (previewItems, nextCursor) = CorpusTopicMultiTagPager.collectFiltered(
                    startCursor = CorpusTopicCursor.initial(cleanTags, emptySet(), startLaneIndex = previewStartLane),
                    r18 = r18,
                    excludeAi = false,
                    targetCount = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
                    maxRounds = 1,
                    transform = { batch ->
                        withContext(Dispatchers.Default) {
                            batch.mapNotNull { IllustFeedItem.of(it) }
                        }
                    },
                )
                val works = previewItems.withMirroredBookmarks()
                val header: List<FeedItem> = if (works.isNotEmpty() && cleanTags.size > 1) {
                    listOf(TopicTagsHeaderItem(cleanTags))
                } else {
                    emptyList()
                }
                return@FeedSource FeedPage(header + works, storeCursor(nextCursor))
            }
            val excludeAi = excludeAiArg ?: CorpusTopicSupport.shouldExcludeAiOnServerForFeed()
            if (cursorToken == null) {
                generation++
                step = 0L
                pendingHeader = emptyList()
                continuationDividerEmitted = false
                cursorStore.clear()
                val cleanTags = withContext(Dispatchers.Default) {
                    CorpusTopicSupport.collectCleanTags(raw, emptyList(), CorpusTopicNavigation.MAX_TAGS)
                }
                if (cleanTags.isEmpty()) return@FeedSource FeedPage(emptyList(), null)
                val roamSeed = FirstPartyApiSupport.nextRoamSeed(lastTopicSeed).also { lastTopicSeed = it }
                val singleTag = cleanTags.singleOrNull()
                val (updatesResult, stripAuthors) = coroutineScope {
                    val authorsDeferred = if (singleTag != null) {
                        async { CorpusTopicSupport.fetchTopicAuthorsForStrip(singleTag, r18, hasMaxAccess = true) }
                    } else {
                        null
                    }
                    val updatesOutcome = try {
                        val page = loadTopic(
                            request = {
                                Client.pixshaft.corpusTopicUpdates(
                                    CorpusTopicUpdatesQuery(
                                        tags = cleanTags,
                                        r18 = r18,
                                        limit = TOPIC_UPDATES_PAGE_LIMIT,
                                        excludeAi = excludeAi.takeIf { it },
                                        seed = roamSeed,
                                    ),
                                )
                            },
                            waitingForFirstItems = { page ->
                                page.pending && page.illusts.size < INITIAL_MIN_TARGET
                            },
                            waits = listOf(1200L, 2000L),
                        )
                        Result.success(page)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Timber.d(t, "corpusTopicUpdates failed; falling back to corpusWorks")
                        Result.failure(t)
                    }
                    updatesOutcome to authorsDeferred?.await().orEmpty()
                }

                val updatesPage = updatesResult.getOrNull()
                val rawUpdates = updatesPage?.illusts.orEmpty()
                val seenIds = LinkedHashSet<Long>(rawUpdates.size).apply {
                    for (illust in rawUpdates) {
                        if (illust.id > 0L) add(illust.id)
                    }
                }
                val initialItems = withContext(Dispatchers.Default) {
                    rawUpdates.mapNotNull { IllustFeedItem.of(it) }
                }

                var multiCursor = CorpusTopicCursor.initial(cleanTags, seenIds, startLaneIndex = roamSeed)
                val allItems = ArrayList<IllustFeedItem>(initialItems.size + INITIAL_MIN_TARGET).apply {
                    addAll(initialItems)
                }
                var backfillError: Throwable? = null
                if (allItems.size < INITIAL_MIN_TARGET && multiCursor.hasMore) {
                    try {
                        val (extra, nextCursor) = CorpusTopicMultiTagPager.collectFiltered(
                            startCursor = multiCursor,
                            r18 = r18,
                            excludeAi = excludeAi,
                            targetCount = INITIAL_MIN_TARGET - allItems.size,
                            maxRounds = INITIAL_BACKFILL_ROUNDS,
                            transform = { batch ->
                                withContext(Dispatchers.Default) {
                                    batch.mapNotNull { IllustFeedItem.of(it) }
                                }
                            },
                        )
                        allItems += extra
                        multiCursor = nextCursor
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        backfillError = t
                        Timber.d(t, "corpusTopicUpdates initial backfill failed")
                    }
                }

                val incomplete = updatesPage?.let { it.pending || it.incomplete } == true
                if (allItems.isEmpty()) {
                    val failure = updatesResult.exceptionOrNull() ?: backfillError
                    if (failure != null) throw failure
                    if (incomplete && !multiCursor.hasMore) {
                        throw IOException("Corpus topic is still preparing")
                    }
                }

                val works = allItems.withMirroredBookmarks()
                val resolvedHeader: List<FeedItem> = when {
                    singleTag != null && stripAuthors.isNotEmpty() ->
                        listOf(TopicAuthorsStripItem(tag = singleTag, authors = stripAuthors))
                    cleanTags.size > 1 ->
                        listOf(TopicTagsHeaderItem(cleanTags))
                    else -> emptyList()
                }
                val header: List<FeedItem> = if (works.isNotEmpty()) {
                    pendingHeader = emptyList()
                    resolvedHeader
                } else {
                    pendingHeader = resolvedHeader
                    emptyList()
                }
                val nextToken = storeCursor(multiCursor)
                val partialBanner = if (incomplete && works.isNotEmpty() && nextToken != null) {
                    listOf(TopicPartialBannerItem)
                } else {
                    emptyList()
                }
                val body: List<FeedItem> = if (nextToken == null && incomplete) works + PartialTopicUpdates else works
                return@FeedSource FeedPage(header + partialBanner + body, nextToken)
            }

            val snapshot = cursorStore[cursorToken] ?: return@FeedSource FeedPage(emptyList(), null)
            val (extra, nextCursor) = CorpusTopicMultiTagPager.collectFiltered(
                startCursor = snapshot,
                r18 = r18,
                excludeAi = excludeAi,
                targetCount = APPEND_MIN_TARGET,
                maxRounds = APPEND_MAX_ROUNDS,
                transform = { batch ->
                    withContext(Dispatchers.Default) {
                        batch.mapNotNull { IllustFeedItem.of(it) }
                    }
                },
            )
            val works = extra.withMirroredBookmarks()
            val header = if (works.isNotEmpty() && pendingHeader.isNotEmpty()) {
                val toEmit = pendingHeader
                pendingHeader = emptyList()
                toEmit
            } else {
                emptyList()
            }
            val divider = if (works.isNotEmpty() && !continuationDividerEmitted) {
                continuationDividerEmitted = true
                listOf(TopicContinuationDividerItem)
            } else {
                emptyList()
            }
            FeedPage(header + divider + works, storeCursor(nextCursor))
        }
    }

    override val detailContinuationCursor: String? get() = null

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(TemplateRoute.CORPUS_LIBRARY, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> {
        val gated = isRankPreviewGated(TemplateRoute.CORPUS_LIBRARY, entitlements)
        val sanitized = if (gated) {
            visibleItems.filterNot { it.isCorpusContinueItem() }
        } else {
            visibleItems
        }
        return applyRankPreviewGate(
            route = TemplateRoute.CORPUS_LIBRARY,
            entitlements = entitlements,
            analytics = analytics,
            visibleItems = sanitized,
            state = state,
            isAuxiliaryItem = { it !is IllustFeedItem },
        )
    }

    override fun createDetailFeedPagination(): IllustDetailFeedPagination? =
        if (!isRankPreviewGated(TemplateRoute.CORPUS_LIBRARY, entitlements)) {
            IllustDetailFeedPagination(feedViewModel) { feedViewModel.continueCorpusPaging() }
        } else {
            null
        }

    override fun poolableBeansOf(item: FeedItem): List<Illust> = emptyList()

    override fun onListReady(listView: RecyclerView) {
        val manager = listView.layoutManager
        listView.addItemDecoration(
            if (manager is JustifiedLayoutManager) {
                JustifiedItemDecoration(manager, edgeHeaderAtTop = true)
            } else {
                SpacesItemWithOptionalHeadDecoration(DensityUtil.dp2px(8.0f))
            }
        )
    }

    override fun onCreateRenderers() = super.onCreateRenderers() +
        topicAuthorsStripRenderer(illustGlide) { topicTag ->
            analytics.corpusFeedAction(
                scope = Analytics.CorpusScope.TOPIC_UPDATES,
                action = Analytics.CorpusFeedAction.TOPIC_OPEN_AUTHORS,
                currentTier = entitlements.currentCorpusUserTier(),
                method = Analytics.CorpusInteractionMethod.HERO,
            )
            CorpusTopicGate.openAuthors(this, entitlements, analytics, topicTag)
        } +
        topicTagsHeaderRenderer() +
        feedRenderer<TopicPartialBannerItem, ItemFeedAppendFooterBinding>(
            inflate = ItemFeedAppendFooterBinding::inflate,
            fullSpan = true,
            create = { cell ->
                val footer = cell.binding
                footer.feedFooterProgress.isVisible = false
                footer.feedFooterPaused.isVisible = true
                footer.feedFooterPaused.setText(R.string.corpus_channel_partial_banner)
                footer.root.setOnClickListener {
                    analytics.corpusFeedAction(
                        scope = Analytics.CorpusScope.TOPIC_UPDATES,
                        action = Analytics.CorpusFeedAction.PARTIAL_REFRESH,
                        currentTier = entitlements.currentCorpusUserTier(),
                        method = Analytics.CorpusInteractionMethod.BANNER,
                    )
                    feedViewModel.refresh()
                }
            },
        ) { } +
        feedRenderer<TopicContinuationDividerItem, ItemFeedAppendFooterBinding>(
            inflate = ItemFeedAppendFooterBinding::inflate,
            fullSpan = true,
            create = { cell ->
                val footer = cell.binding
                footer.feedFooterProgress.isVisible = false
                footer.feedFooterPaused.isVisible = true
                footer.feedFooterPaused.setText(R.string.corpus_channel_continuation_divider)
                footer.root.isClickable = false
            },
        ) { } +
        feedViewModel.corpusPagingContinuationRenderer {
            val loadedCount = feedViewModel.uiState.value.visibleItems.count { it is IllustFeedItem }
            analytics.corpusFeedAction(
                scope = Analytics.CorpusScope.TOPIC_UPDATES,
                action = Analytics.CorpusFeedAction.CONTINUE_PAGING,
                currentTier = entitlements.currentCorpusUserTier(),
                method = Analytics.CorpusInteractionMethod.ILLUST,
                itemCount = loadedCount,
            )
        } +
        rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        } +
        feedRenderer<PartialTopicUpdates, ItemFeedAppendFooterBinding>(
            inflate = ItemFeedAppendFooterBinding::inflate,
            fullSpan = true,
            create = { cell ->
                val footer = cell.binding
                footer.feedFooterProgress.isVisible = false
                footer.feedFooterPaused.isVisible = true
                footer.feedFooterPaused.setText(R.string.corpus_topic_updates_partial)
                footer.root.setOnClickListener {
                    analytics.corpusFeedAction(
                        scope = Analytics.CorpusScope.TOPIC_UPDATES,
                        action = Analytics.CorpusFeedAction.PARTIAL_REFRESH,
                        currentTier = entitlements.currentCorpusUserTier(),
                        method = Analytics.CorpusInteractionMethod.FOOTER,
                    )
                    feedViewModel.refresh()
                }
            },
        ) { }

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        val previewLimit = activeCorpusPreviewLimit(TemplateRoute.CORPUS_LIBRARY, entitlements)
        val illustCount = state.visibleItems.count { it is IllustFeedItem }
        val hasPartial = state.visibleItems.any { it === TopicPartialBannerItem || it === PartialTopicUpdates }
        feedResultReporter.onStateCommitted(
            analytics = analytics,
            scope = Analytics.CorpusScope.TOPIC_UPDATES,
            submode = Analytics.CorpusSearchSubmode.TOPIC_UPDATES,
            state = state,
            contentCount = illustCount,
            isLocked = false,
            previewLimit = previewLimit,
            isIncomplete = hasPartial,
            currentTier = entitlements.currentCorpusUserTier(),
        )
        if (previewLimit == null) {
            feedViewModel.offerCorpusPagingContinuation()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        feedResultReporter.restoreState(savedInstanceState)
        setUpToolbar(binding, feedBinding.feedListView)
        val args = requireArguments()
        val customTitle = args.getString(CorpusTopicNavigation.ARG_TITLE)?.takeIf { it.isNotBlank() }
        val customSubtitle = args.getString(CorpusTopicNavigation.ARG_SUBTITLE)?.takeIf { it.isNotBlank() }

        binding.toolbarTitle.text = customTitle ?: getString(R.string.corpus_topic_updates)
        if (customSubtitle != null) {
            binding.toolbarSubtitle.isVisible = true
            binding.toolbarSubtitle.text = customSubtitle
        }

        CorpusTopicSupport.withCleanTags(viewLifecycleOwner.lifecycleScope, rawTags) { cleanTags ->
            if (customSubtitle == null) {
                val resolvedSubtitle = CorpusTopicSupport.formatTagSummary(requireContext(), cleanTags)
                binding.toolbarSubtitle.isVisible = resolvedSubtitle.isNotBlank()
                if (binding.toolbarSubtitle.isVisible) {
                    binding.toolbarSubtitle.text = resolvedSubtitle
                }
            }
            val singleTag = cleanTags.singleOrNull()
            if (CorpusTopicSupport.isAvailable() && singleTag != null) {
                binding.toolbar.menu.add(R.string.corpus_topic_authors).apply {
                    setIcon(R.drawable.ic_setcat_person)
                    setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    setOnMenuItemClickListener {
                        analytics.corpusFeedAction(
                            scope = Analytics.CorpusScope.TOPIC_UPDATES,
                            action = Analytics.CorpusFeedAction.TOPIC_OPEN_AUTHORS,
                            currentTier = entitlements.currentCorpusUserTier(),
                            method = Analytics.CorpusInteractionMethod.TOOLBAR,
                        )
                        CorpusTopicGate.openAuthors(this@CorpusTopicUpdatesFragment, entitlements, analytics, singleTag)
                        true
                    }
                }
            }
            if (CorpusTopicSupport.isAvailable() && cleanTags.isNotEmpty()) {
                binding.toolbar.menu.add(R.string.corpus_channel_save_from_topic).apply {
                    setIcon(R.drawable.ic_add_black_24dp)
                    setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                    setOnMenuItemClickListener {
                        analytics.corpusFeedAction(
                            scope = Analytics.CorpusScope.TOPIC_UPDATES,
                            action = Analytics.CorpusFeedAction.SAVE_TOPIC_CHANNEL,
                            currentTier = entitlements.currentCorpusUserTier(),
                            method = Analytics.CorpusInteractionMethod.TOOLBAR,
                            itemCount = cleanTags.size,
                        )
                        CorpusChannelEditorSheet.showCreate(
                            fm = childFragmentManager,
                            initialTags = cleanTags,
                            initialName = customTitle,
                            entry = Analytics.CorpusChannelEntry.TOPIC_UPDATES,
                        )
                        true
                    }
                }
                binding.toolbar.tintMenuIconsWhite()
            }
        }
        var wasLocked = isRankPreviewGated(TemplateRoute.CORPUS_LIBRARY, entitlements)
        observeRankEntitlement(entitlements, TemplateRoute.CORPUS_LIBRARY, analytics) { snapshot ->
            val nowLocked = !snapshot.hasRankAccess(MembershipTier.MAX)
            if (wasLocked != nowLocked) {
                feedViewModel.refresh()
            }
            wasLocked = nowLocked
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        feedResultReporter.saveState(outState)
    }

    companion object {
        private const val TOPIC_UPDATES_PAGE_LIMIT = 60
        private const val INITIAL_MIN_TARGET = 24
        private const val INITIAL_BACKFILL_ROUNDS = 2
        private const val APPEND_MIN_TARGET = 20
        private const val APPEND_MAX_ROUNDS = 2
        private const val CURSOR_CACHE_LIMIT = 8

        fun newInstance(
            tags: ArrayList<String>,
            title: String? = null,
            subtitle: String? = null,
            excludeAiOverride: Boolean? = null,
        ) = CorpusTopicUpdatesFragment().apply {
            arguments = bundleOf(
                CorpusTopicNavigation.TAGS to tags,
                CorpusTopicNavigation.ARG_TITLE to title,
                CorpusTopicNavigation.ARG_SUBTITLE to subtitle,
            ).apply {
                if (excludeAiOverride != null) {
                    putBoolean(CorpusTopicNavigation.ARG_EXCLUDE_AI_OVERRIDE, excludeAiOverride)
                }
            }
        }
    }
}
