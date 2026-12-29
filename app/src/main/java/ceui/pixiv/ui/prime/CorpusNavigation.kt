package ceui.pixiv.ui.prime

import android.content.Context
import android.content.Intent
import ceui.lisa.activities.TemplateActivity
import ceui.pixiv.ui.navigation.TemplateRoute

/**
 * 第一方作品库、极速搜索、标签墙、画师精选与兴趣频道的统一路由入口（对齐 [ceui.pixiv.ui.artlist.ArtlistNavigation]）。
 */
object CorpusNavigation {

    const val ARG_HUB_TAB = "corpus_hub_tab"
    const val ARG_SEARCH_TAB = "corpus_search_tab"
    const val ARG_SEARCH_QUERY = "corpus_search_query"
    const val ARG_SEARCH_TYPE = "corpus_search_type"
    const val ARG_SEARCH_AI = "corpus_search_ai"
    const val ARG_SEARCH_RESTRICT = "corpus_search_restrict"
    const val ARG_SEARCH_ARTIST_SORT = "corpus_search_artist_sort"

    const val ARG_ARTIST_ID = "corpus_artist_id"
    const val ARG_ARTIST_NAME = "corpus_artist_name"
    const val ARG_ARTIST_AVATAR = "corpus_artist_avatar"
    const val ARG_INITIAL_KIND = "corpus_initial_kind"

    const val HUB_TAB_EXPLORE = "explore"
    const val HUB_TAB_CHANNELS = "channels"
    const val HUB_TAB_TAGS = "tags"
    const val HUB_TAB_STATS = "stats"

    const val SEARCH_TAB_WORKS = "works"
    const val SEARCH_TAB_ARTISTS = "artists"
    const val SEARCH_TAB_CORPUS = "corpus"

    @JvmStatic
    @JvmOverloads
    fun openHub(context: Context, initialTab: String? = null) {
        if (!CorpusTopicSupport.isAvailable()) return
        context.startActivity(
            Intent(context, TemplateActivity::class.java)
                .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.CORPUS_LIBRARY.key)
                .apply {
                    if (!initialTab.isNullOrBlank()) putExtra(ARG_HUB_TAB, initialTab)
                },
        )
    }

    @JvmStatic
    @JvmOverloads
    fun openSearch(
        context: Context,
        initialTab: String = SEARCH_TAB_WORKS,
        initialQuery: String? = null,
        workType: String? = null,
        aiFilter: String? = null,
        restrict: String? = null,
        artistSort: String? = null,
    ) {
        if (!CorpusTopicSupport.isAvailable()) return
        context.startActivity(
            Intent(context, TemplateActivity::class.java)
                .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.CORPUS_SEARCH.key)
                .putExtra(ARG_SEARCH_TAB, initialTab)
                .apply {
                    if (!initialQuery.isNullOrBlank()) putExtra(ARG_SEARCH_QUERY, initialQuery.trim())
                    if (!workType.isNullOrBlank()) putExtra(ARG_SEARCH_TYPE, workType)
                    if (!aiFilter.isNullOrBlank()) putExtra(ARG_SEARCH_AI, aiFilter)
                    if (!restrict.isNullOrBlank()) putExtra(ARG_SEARCH_RESTRICT, restrict)
                    if (!artistSort.isNullOrBlank()) putExtra(ARG_SEARCH_ARTIST_SORT, artistSort)
                },
        )
    }

    @JvmStatic
    @JvmOverloads
    fun openTagDetail(
        context: Context,
        tag: String,
        initialKind: CorpusWorkKind = CorpusWorkKind.ILLUST,
    ) {
        if (!CorpusTopicSupport.isAvailable()) return
        val clean = tag.trim()
        if (clean.isEmpty()) return
        context.startActivity(
            Intent(context, TemplateActivity::class.java)
                .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.CORPUS_TAG_DETAIL.key)
                .putExtra(CorpusTagsFragment.ARG_TAG, clean)
                .putExtra(ARG_INITIAL_KIND, initialKind.apiValue),
        )
    }

    @JvmStatic
    @JvmOverloads
    fun openConstellation(
        context: Context,
        initialTag: String? = null,
    ) {
        if (!CorpusTopicSupport.isAvailable()) return
        context.startActivity(
            Intent(context, TemplateActivity::class.java)
                .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.TAG_CONSTELLATION.key)
                .apply {
                    val clean = initialTag?.trim().orEmpty()
                    if (clean.isNotEmpty()) {
                        putExtra(ceui.pixiv.ui.constellation.TagConstellationFragment.ARG_INITIAL_TAG, clean)
                    }
                },
        )
    }

    @JvmStatic
    @JvmOverloads
    fun openArtistWorks(
        context: Context,
        artistId: Long,
        artistName: String? = null,
        artistAvatarUrl: String? = null,
        initialKind: CorpusWorkKind = CorpusWorkKind.ILLUST,
    ) {
        if (!CorpusTopicSupport.isAvailable() || artistId <= 0L) return
        context.startActivity(
            Intent(context, TemplateActivity::class.java)
                .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.CORPUS_ARTIST_WORKS.key)
                .putExtra(ARG_ARTIST_ID, artistId)
                .apply {
                    if (!artistName.isNullOrBlank()) putExtra(ARG_ARTIST_NAME, artistName.trim())
                    if (!artistAvatarUrl.isNullOrBlank()) putExtra(ARG_ARTIST_AVATAR, artistAvatarUrl.trim())
                    putExtra(ARG_INITIAL_KIND, initialKind.apiValue)
                },
        )
    }
}
