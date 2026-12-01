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
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.databinding.ItemFeedAppendFooterBinding
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.services.appServices
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.CorpusTopicUpdatesQuery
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
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private suspend fun <T> loadTopic(
    request: suspend () -> T,
    waitingForFirstItems: (T) -> Boolean,
): T {
    var page = request()
    for (wait in listOf(1500L, 3000L, 5500L)) {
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

class CorpusTopicAuthorsFragment : UserFeedFragment(
    R.layout.fragment_toolbar_feed,
    fadePreviewImagesOnLoad = true,
    requireKnownFollowState = true,
) {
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
            val followed = Shaft.getContext().appServices().bookmarkMirror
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
        FeedSource {
            val cleanTags = withContext(Dispatchers.Default) {
                CorpusTopicSupport.collectCleanTags(raw, emptyList(), CorpusTopicNavigation.MAX_TAGS)
            }
            if (cleanTags.isEmpty()) return@FeedSource FeedPage(emptyList(), null)
            val r18 = corpusMaxRestrict()
            val singleTag = cleanTags.singleOrNull()
            val (page, stripAuthors) = coroutineScope {
                val authorsDeferred = if (singleTag != null) {
                    async { CorpusTopicSupport.fetchTopicAuthorsForStrip(singleTag, r18) }
                } else {
                    null
                }
                val updatesPage = loadTopic(
                    request = { Client.pixshaft.corpusTopicUpdates(CorpusTopicUpdatesQuery(cleanTags, r18)) },
                    waitingForFirstItems = { it.pending && it.illusts.isEmpty() },
                )
                updatesPage to authorsDeferred?.await().orEmpty()
            }
            val items = withContext(Dispatchers.Default) {
                page.illusts.mapNotNull { IllustFeedItem.of(it) }
            }
            val incomplete = page.pending || page.incomplete
            if (items.isEmpty() && incomplete) throw IOException("Corpus topic is still preparing")
            val works = items.withMirroredBookmarks()
            val header: List<FeedItem> = when {
                works.isEmpty() -> emptyList()
                singleTag != null && stripAuthors.isNotEmpty() ->
                    listOf(TopicAuthorsStripItem(tag = singleTag, authors = stripAuthors))
                cleanTags.size > 1 ->
                    listOf(TopicTagsHeaderItem(cleanTags))
                else -> emptyList()
            }
            val body: List<FeedItem> = if (incomplete) works + PartialTopicUpdates else works
            FeedPage(header + body, null)
        }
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
        topicAuthorsStripRenderer(illustGlide) +
        topicTagsHeaderRenderer() +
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
