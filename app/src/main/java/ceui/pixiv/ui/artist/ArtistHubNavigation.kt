package ceui.pixiv.ui.artist

import android.content.Context
import android.content.Intent
import ceui.lisa.activities.TemplateActivity
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.DiscoverRankPolicy

/** Unified navigation entry point for Artist Hub («画师专区»). */
object ArtistHubNavigation {

    const val ARG_INITIAL_TAB = "artist_hub_initial_tab"
    const val ARG_INITIAL_TAG = "artist_hub_initial_tag"
    const val ARG_INITIAL_TOOL = "artist_hub_initial_tool"

    const val TAB_EXPLORE = "explore"
    const val TAB_REQUEST = "request"
    const val TAB_TAGS = "tags"
    const val TAB_ARCHIVE = "archive"

    @JvmStatic
    @JvmOverloads
    fun openHub(
        context: Context,
        initialTab: String? = null,
        initialTag: String? = null,
        initialTool: String? = null,
    ) {
        if (!DiscoverRankPolicy.isAvailable(TemplateRoute.ARTIST_HUB)) return
        context.startActivity(
            Intent(context, TemplateActivity::class.java)
                .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.ARTIST_HUB.key)
                .apply {
                    if (!initialTab.isNullOrBlank()) putExtra(ARG_INITIAL_TAB, initialTab)
                    if (!initialTag.isNullOrBlank()) putExtra(ARG_INITIAL_TAG, initialTag.trim())
                    if (!initialTool.isNullOrBlank()) putExtra(ARG_INITIAL_TOOL, initialTool.trim())
                },
        )
    }
}
