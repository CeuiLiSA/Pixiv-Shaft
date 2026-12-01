package ceui.pixiv.ui.prime

import android.content.Context
import android.content.Intent
import android.view.View
import android.os.Bundle
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.databinding.FragmentToolbarFeedBinding
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.databinding.ItemFeedAppendFooterBinding
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.shaftapi.CorpusTopicUpdatesQuery
import ceui.pixiv.services.appServices
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.IllustFeedFragment
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.UserFeedFragment
import ceui.pixiv.ui.common.UserFeedItem
import ceui.pixiv.ui.common.setUpToolbar
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.common.withMirroredBookmarks
import ceui.pixiv.ui.navigation.TemplateRoute
import java.io.IOException
import kotlinx.coroutines.Dispatchers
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

internal object CorpusTopicNavigation {
    const val MAX_TAGS = 12
    const val TAGS = "corpusTopicTags"

    fun openAuthors(context: Context, tag: String) {
        context.startActivity(Intent(context, TemplateActivity::class.java)
            .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.CORPUS_TOPIC_AUTHORS.key)
            .putExtra(CorpusTagsFragment.ARG_TAG, tag))
    }

    fun openUpdates(context: Context, tags: List<String>) {
        context.startActivity(Intent(context, TemplateActivity::class.java)
            .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.CORPUS_TOPIC_UPDATES.key)
            .putStringArrayListExtra(TAGS, ArrayList(tags.take(MAX_TAGS))))
    }
}

class CorpusTopicAuthorsFragment : UserFeedFragment(
    R.layout.fragment_toolbar_feed,
    requireKnownFollowState = true,
) {
    private val binding by viewBinding(FragmentToolbarFeedBinding::bind)

    override val feedViewModel by feedViewModels<String> {
        val tag = requireArguments().getString(CorpusTagsFragment.ARG_TAG).orEmpty()
        FeedSource {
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
        binding.toolbarTitle.text = getString(R.string.corpus_topic_authors)
    }

    companion object {
        fun newInstance(tag: String) = CorpusTopicAuthorsFragment().apply {
            arguments = bundleOf(CorpusTagsFragment.ARG_TAG to tag)
        }
    }
}

class CorpusTopicUpdatesFragment : IllustFeedFragment(R.layout.fragment_toolbar_feed) {
    private val binding by viewBinding(FragmentToolbarFeedBinding::bind)

    override val emptyStateText: String get() = getString(R.string.corpus_topic_updates_empty)

    override val feedViewModel by feedViewModels<String> {
        val tags = requireArguments().getStringArrayList(CorpusTopicNavigation.TAGS).orEmpty()
        FeedSource {
            val query = CorpusTopicUpdatesQuery(tags, corpusMaxRestrict())
            val page = loadTopic(
                request = { Client.pixshaft.corpusTopicUpdates(query) },
                waitingForFirstItems = { it.pending && it.illusts.isEmpty() },
            )
            val items = withContext(Dispatchers.Default) {
                page.illusts.mapNotNull { IllustFeedItem.of(it) }
            }
            val incomplete = page.pending || page.incomplete
            if (items.isEmpty() && incomplete) throw IOException("Corpus topic is still preparing")
            val works = items.withMirroredBookmarks()
            FeedPage(if (incomplete) works + PartialTopicUpdates else works, null)
        }
    }

    override fun poolableBeansOf(item: FeedItem): List<Illust> = emptyList()

    override fun onCreateRenderers() = super.onCreateRenderers() +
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
        binding.toolbarTitle.text = getString(R.string.corpus_topic_updates)
    }

    companion object {
        fun newInstance(tags: ArrayList<String>) = CorpusTopicUpdatesFragment().apply {
            arguments = bundleOf(CorpusTopicNavigation.TAGS to tags)
        }
    }
}
