package ceui.pixiv.ui.artlist

import android.content.Context
import android.content.Intent
import ceui.lisa.BuildConfig
import ceui.lisa.activities.TemplateActivity
import ceui.pixiv.api.model.Illust
import ceui.pixiv.ui.navigation.TemplateRoute
import com.google.gson.Gson

object ArtlistNavigation {
    const val ID = "artlist_id"
    const val SCOPE = "artlist_scope"
    const val TAB = "artlist_tab"
    const val WORK = "artlist_work"
    const val START_SEARCH = "artlist_start_search"
    internal const val WORK_IDS = "artlist_work_ids"
    internal const val RETURN_TO_PICKER = "artlist_return_to_picker"

    /** 画单功能在当前渠道是否可用；Lite（Google Play）渠道不展示画单。 */
    @JvmStatic
    @JvmOverloads
    fun isAvailable(isLite: Boolean = BuildConfig.IS_LITE): Boolean = !isLite

    @JvmStatic fun mine(context: Context) {
        openScope(context, "mine")
    }

    @JvmStatic fun openScope(context: Context, scope: String = "all") {
        if (!isAvailable()) return
        context.startActivity(intent(context, TemplateRoute.ARTLISTS).putExtra(SCOPE, scope))
    }

    @JvmStatic @JvmOverloads fun search(context: Context, scope: String = "all") {
        if (!isAvailable()) return
        context.startActivity(
            intent(context, TemplateRoute.ARTLISTS)
                .putExtra(SCOPE, scope)
                .putExtra(START_SEARCH, true),
        )
    }

    @JvmStatic @JvmOverloads fun open(context: Context, id: Long, initialTab: String? = null) {
        if (!isAvailable() || id <= 0) return
        context.startActivity(
            intent(context, TemplateRoute.ARTLIST_DETAIL)
                .putExtra(ID, id)
                .apply { if (!initialTab.isNullOrBlank()) putExtra(TAB, initialTab) },
        )
    }

    fun add(context: Context, illust: Illust) {
        if (!isAvailable()) return
        // A small card projection survives process recreation without Binder-sized multi-page data.
        val preview = illust.copy(caption = null, meta_pages = null, meta_single_page = null, tools = null,
            tags = illust.tags?.take(40), title = illust.title?.take(256))
        context.startActivity(intent(context, TemplateRoute.ARTLISTS)
            .putExtra(SCOPE, "mine").putExtra(WORK, Gson().toJson(preview)))
    }

    fun add(context: Context, works: List<Illust>) {
        if (!isAvailable()) return
        val ids = works.map { it.id }.distinct().toLongArray()
        require(ids.isNotEmpty() && ids.size <= 1000)
        // IDs keep the selection restorable without sending full multi-page works through Binder.
        context.startActivity(intent(context, TemplateRoute.ARTLISTS)
            .putExtra(SCOPE, "mine").putExtra(WORK_IDS, ids))
    }

    @JvmStatic @JvmOverloads fun edit(context: Context, id: Long = 0, work: Illust? = null, returnToPicker: Boolean = false) {
        if (!isAvailable()) return
        context.startActivity(intent(context, TemplateRoute.ARTLIST_EDIT).putExtra(ID, id)
            .putExtra(RETURN_TO_PICKER, returnToPicker)
            .apply { if (work != null) putExtra(WORK, Gson().toJson(work)) })
    }

    private fun intent(context: Context, route: TemplateRoute) =
        Intent(context, TemplateActivity::class.java).putExtra(TemplateActivity.EXTRA_FRAGMENT, route.key)
}
