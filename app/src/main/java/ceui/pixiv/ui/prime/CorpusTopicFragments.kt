package ceui.pixiv.ui.prime

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.activities.SearchActivity
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.databinding.FragmentToolbarFeedBinding
import ceui.lisa.utils.DensityUtil
import ceui.lisa.utils.Params
import ceui.lisa.view.SpacesItemWithOptionalHeadDecoration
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
import dagger.hilt.android.AndroidEntryPoint
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

private suspend fun <T> loadTopic(
    request: suspend () -> T,
    waitingForFirstItems: (T) -> Boolean,
    waits: List<Long> = listOf(1500L, 3000L, 5500L),
): T {
    var page = request()
    for (wait in waits) {
        if (!waitingForFirstItems(page)) break
        delay(wait)
        page = request()
    }
    return page
}

private data object PartialTopicUpdates : FeedItem {
    override val feedKey: Any get() = this
}

object CorpusTopicNavigation {
    const val MAX_TAGS = 12
    const val TAGS = "corpusTopicTags"
    const val ARG_TITLE = "corpusTopicTitle"
    const val ARG_SUBTITLE = "corpusTopicSubtitle"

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
                },
        )
    }
}

@AndroidEntryPoint
class CorpusTopicAuthorsFragment : UserFeedFragment(
    R.layout.fragment_toolbar_feed,
    fadePreviewImagesOnLoad = true,
    requireKnownFollowState = true,
) {
    @Inject lateinit var bookmarkMirror: BookmarkMirrorService

    private val binding by viewBinding(FragmentToolbarFeedBinding::bind)

    private val topicTag: String
        get() = requireArguments().getString(CorpusTagsFragment.ARG_TAG).orEmpty().trim()

    override val emptyStateText: CharSequence
        get() = getString(R.string.corpus_topic_authors_empty)

    override val emptyStateAction: Pair<CharSequence, () -> Unit>?
        get() {
            val tag = CorpusTopicSupport.normalizeSingleTopicTag(topicTag) ?: return null
            return getString(R.string.corpus_topic_authors_empty_action) to { openTagSearch(tag) }
        }

    override val feedViewModel by feedViewModels<String> {
        val rawTag = requireArguments().getString(CorpusTagsFragment.ARG_TAG).orEmpty()
        val mirror = bookmarkMirror
        FeedSource {
            val tag = CorpusTopicSupport.normalizeSingleTopicTagOffMain(rawTag)
                ?: return@FeedSource FeedPage(emptyList(), null)
            val r18 = corpusMaxRestrict()
            val page = loadTopic(
                request = { Client.pixshaft.corpusTopicAuthors(tag, r18) },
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
                            openTagSearch(cleanTag)
                            true
                        }
                    }
                    binding.toolbar.tintMenuIconsWhite()
                }
            }
        }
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

class CorpusTopicUpdatesFragment : IllustFeedFragment(R.layout.fragment_toolbar_feed) {
    private val binding by viewBinding(FragmentToolbarFeedBinding::bind)

    private val rawTags: List<String>
        get() = requireArguments().getStringArrayList(CorpusTopicNavigation.TAGS).orEmpty()

    override val emptyStateText: String get() = getString(R.string.corpus_topic_updates_empty)

    override val feedViewModel by feedViewModels<String> {
        val raw = requireArguments().getStringArrayList(CorpusTopicNavigation.TAGS).orEmpty()
        var generation = 0L
        var step = 0L
        var pendingHeader: List<FeedItem> = emptyList()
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
            val r18 = corpusMaxRestrict()
            val excludeAi = CorpusTopicSupport.shouldExcludeAiOnServerForFeed()
            if (cursorToken == null) {
                generation++
                step = 0L
                pendingHeader = emptyList()
                cursorStore.clear()
                val cleanTags = withContext(Dispatchers.Default) {
                    CorpusTopicSupport.collectCleanTags(raw, emptyList(), CorpusTopicNavigation.MAX_TAGS)
                }
                if (cleanTags.isEmpty()) return@FeedSource FeedPage(emptyList(), null)
                val singleTag = cleanTags.singleOrNull()
                val (updatesResult, stripAuthors) = coroutineScope {
                    val authorsDeferred = if (singleTag != null) {
                        async { CorpusTopicSupport.fetchTopicAuthorsForStrip(singleTag, r18) }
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

                var multiCursor = CorpusTopicCursor.initial(cleanTags, seenIds)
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
                val body: List<FeedItem> = if (nextToken == null && incomplete) works + PartialTopicUpdates else works
                return@FeedSource FeedPage(header + body, nextToken)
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
            FeedPage(header + works, storeCursor(nextCursor))
        }
    }

    override val detailContinuationCursor: String? get() = null

    override fun createDetailFeedPagination() =
        IllustDetailFeedPagination(feedViewModel) { feedViewModel.continueCorpusPaging() }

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
        topicAuthorsStripRenderer(illustGlide) +
        topicTagsHeaderRenderer() +
        feedViewModel.corpusPagingContinuationRenderer() +
        feedRenderer<PartialTopicUpdates, ItemFeedAppendFooterBinding>(
            inflate = ItemFeedAppendFooterBinding::inflate,
            fullSpan = true,
            create = { cell ->
                val footer = cell.binding
                footer.feedFooterProgress.isVisible = false
                footer.feedFooterPaused.isVisible = true
                footer.feedFooterPaused.setText(R.string.corpus_topic_updates_partial)
                footer.root.setOnClickListener { feedViewModel.refresh() }
            },
        ) { }

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        feedViewModel.offerCorpusPagingContinuation()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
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
                        CorpusTopicNavigation.openAuthors(requireContext(), singleTag)
                        true
                    }
                }
                binding.toolbar.tintMenuIconsWhite()
            }
        }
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
        ) = CorpusTopicUpdatesFragment().apply {
            arguments = bundleOf(
                CorpusTopicNavigation.TAGS to tags,
                CorpusTopicNavigation.ARG_TITLE to title,
                CorpusTopicNavigation.ARG_SUBTITLE to subtitle,
            )
        }
    }
}
