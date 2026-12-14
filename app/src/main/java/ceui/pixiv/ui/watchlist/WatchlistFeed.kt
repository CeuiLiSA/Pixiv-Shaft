package ceui.pixiv.ui.watchlist

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.activities.UActivity
import ceui.lisa.databinding.CellSeriesV3Binding
import ceui.lisa.utils.Params
import ceui.lisa.utils.PixivOperate
import ceui.lisa.view.LinearItemDecoration
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.WatchlistResponse
import ceui.pixiv.api.model.WatchlistSeries
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.feeds.pixiv.pixivFeedSource
import ceui.pixiv.feeds.pixiv.replayNextUrl
import ceui.pixiv.ui.detail.IllustSeriesFragment
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.novel.NovelSeriesFragment
import ceui.pixiv.ui.series.SeriesCard
import ceui.pixiv.ui.series.SeriesCardModel
import ceui.pixiv.utils.clearGlideOnRecycle
import ceui.pixiv.utils.ppppx
import ceui.pixiv.utils.setOnClick
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import com.bumptech.glide.Glide
import com.google.gson.Gson
import com.hjq.toast.Toaster
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale

/**
 * 「追更列表」的漫画 / 小说条目。持不可变的 [WatchlistSeries]。
 *
 * 漫画与小说分成两个类而不是共用一个带 flag 的类：[ceui.pixiv.feeds.FeedItem] 的身份是
 * (具体类型, feedKey)，两边的系列 id 各自独立、可能重号，共用一个类会让它们在同一张列表里撞身份。
 * 虽然当前两个 tab 各自一张列表、撞不到，但这条约束不该靠「碰巧没混排」维系。
 */
data class WatchlistMangaFeedItem(val series: WatchlistSeries) : FeedItem {
    override val feedKey: Any get() = series.id
}

data class WatchlistNovelFeedItem(val series: WatchlistSeries) : FeedItem {
    override val feedKey: Any get() = series.id
}

/**
 * 追更列表两个 tab 的共享基类（feeds 框架版，替代 legacy FragmentWatchlistManga /
 * FragmentWatchlistNovel + NetListFragment + WatchlistMangaAdapter / WatchlistNovelAdapter）。
 *
 * 宿主是 [ceui.lisa.fragments.FragmentCollection]（type 3）的 pager，两个 tab 各一个实例。
 * 无 toolbar（对齐 legacy 的 `showToolbar() = false`，标题由宿主的 TabLayout 给）。
 *
 * 懒加载：`autoLoad = false` + 宿主 pager 的 BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT。
 * 这两个页曾是 FragmentCollection 里最后一对 legacy BaseLazyFragment，逼得那边的 pagerBehavior
 * 必须为 type 3 留一个 USER_VISIBLE_HINT 特例；迁完即可拆掉那个特例。
 */
abstract class WatchlistFeedFragment : FeedFragment() {

    private val filterViewModel: WatchlistFilterViewModel by viewModels({ parentFragment ?: this })

    private var fullSeries: List<WatchlistSeries> = emptyList()
    private var capturedGeneration: Int = 0
    private var drainedGeneration: Int = -1
    private var drainJob: Job? = null
    private val unfollowingIds = mutableSetOf<Long>()

    protected abstract suspend fun deleteWatchlist(seriesId: Int)

    protected abstract fun toFeedItem(series: WatchlistSeries): FeedItem

    protected abstract fun itemSeries(item: FeedItem): WatchlistSeries?

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        capturedGeneration = feedViewModel.uiState.value.refreshGeneration
        if (savedInstanceState != null && filterViewModel.state.value.isActive) {
            feedViewModel.refresh()
        } else {
            fullSeries = feedViewModel.uiState.value.items.mapNotNull(::itemSeries)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                feedViewModel.uiState.collect { onFeedState(it) }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                filterViewModel.state.collect { onFilterState(it) }
            }
        }
    }

    override fun onDestroyView() {
        drainJob?.cancel()
        drainJob = null
        super.onDestroyView()
    }

    /**
     * 卡片间距：cell_series_v3 不自带 margin，全靠 decoration 撑开
     *（legacy 是 ListFragment.verticalRecyclerView() 默认挂的 12dp，feeds 的 onListReady 默认
     * 什么都不挂，得自己来）。12dp 与同族的 NovelFeedFragment / UserFeedFragment 一致。
     */
    override fun onListReady(listView: RecyclerView) {
        listView.addItemDecoration(LinearItemDecoration(12.ppppx))
    }

    /** 空态文案：过滤态与空列表分开提示，避免误以为追更列表全空。 */
    override val emptyStateText: CharSequence
        get() = getString(
            if (filterViewModel.state.value.isActive) {
                R.string.watchlist_filter_empty
            } else {
                R.string.watchlist_empty
            }
        )

    private fun onFeedState(state: FeedUiState) {
        if (state.refreshGeneration != capturedGeneration) {
            capturedGeneration = state.refreshGeneration
            drainedGeneration = -1
            drainJob?.cancel()
            fullSeries = state.items.mapNotNull(::itemSeries)
            val filter = filterViewModel.state.value
            if (filter.isActive) {
                applyLocalFilter(filter)
                startDrainIfNeeded()
            }
        } else if (!filterViewModel.state.value.isActive) {
            fullSeries = state.items.mapNotNull(::itemSeries)
        }
    }

    private fun onFilterState(filter: WatchlistFilterState) {
        if (filter.isActive) {
            setRefreshEnabled(false)
            applyLocalFilter(filter)
            startDrainIfNeeded()
        } else {
            drainJob?.cancel()
            setRefreshEnabled(true)
            feedViewModel.mutateItems { fullSeries.map(::toFeedItem) }
        }
    }

    private fun applyLocalFilter(filter: WatchlistFilterState) {
        val filtered = fullSeries
            .filter { it.matchesWatchlistFilter(filter) }
            .map(::toFeedItem)
        feedViewModel.mutateItems { filtered }
    }

    private fun startDrainIfNeeded() {
        val generation = capturedGeneration
        if (drainedGeneration == generation || drainJob?.isActive == true) return
        val startCursor = feedViewModel.currentCursor as? String ?: run {
            drainedGeneration = generation
            return
        }
        drainJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                var next: String? = startCursor
                var pageCount = 0
                while (next != null && pageCount < MAX_DRAIN_PAGES) {
                    val resp = replayNextUrl(drainGson, next, WatchlistResponse::class.java)
                    if (generation != capturedGeneration) return@launch
                    fullSeries = mergeUniqueSeries(fullSeries, resp.series)
                    next = resp.next_url?.takeIf { it.isNotEmpty() }
                    pageCount++
                    val currentFilter = filterViewModel.state.value
                    if (currentFilter.isActive) {
                        applyLocalFilter(currentFilter)
                    }
                }
                if (next == null) {
                    drainedGeneration = generation
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Throwable) {
                Timber.w(ex, "watchlist: 本地筛选拉取剩余分页失败")
            }
        }
    }

    internal fun unfollowSeries(series: WatchlistSeries) {
        if (series.id <= 0L || !unfollowingIds.add(series.id)) return
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                deleteWatchlist(series.id.toInt())
                fullSeries = fullSeries.filterNot { it.id == series.id }
                feedViewModel.mutateItems { items -> items.filterNot { it.feedKey == series.id } }
                Toaster.showShort(R.string.reader_watchlist_removed_toast)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Throwable) {
                Timber.w(ex, "watchlist: 取消追更失败 seriesId=%d", series.id)
                Toaster.showShort(R.string.reader_watchlist_toggle_failed)
            } finally {
                unfollowingIds.remove(series.id)
            }
        }
    }

    internal fun confirmUnfollowSeries(series: WatchlistSeries) {
        if (series.id <= 0L) return
        val label = if (series.isMasked) series.mask_text.orEmpty() else series.title
        WitDialog.MessageDialogBuilder(requireContext())
            .setTitle(R.string.reader_menu_watchlist_remove)
            .setMessage(getString(R.string.watchlist_unfollow_confirm_message, label))
            .addAction(R.string.cancel) { d, _ -> d.dismiss() }
            .addAction(0, R.string.reader_menu_watchlist_remove, WitDialogAction.ACTION_PROP_NEGATIVE) { d, _ ->
                d.dismiss()
                unfollowSeries(series)
            }
            .show()
    }

    companion object {
        private const val MAX_DRAIN_PAGES = 50
        private val drainGson = Gson()
    }
}

/**
 * 追更「漫画」tab。
 *
 * 端点 `v1/watchlist/manga`（[ceui.pixiv.api.API.getWatchlistManga]，与 legacy
 * `API.getWatchlistManga` 逐字对齐：路径之外不带任何 query），翻页走响应自带的 nextUrl。
 */
class WatchlistMangaFeedFragment : WatchlistFeedFragment() {

    override val feedViewModel by feedViewModels(autoLoad = false) {
        pixivFeedSource({ Client.appApi.getWatchlistManga() }) { resp, _ ->
            resp.series.map { WatchlistMangaFeedItem(it) }
        }
    }

    override suspend fun deleteWatchlist(seriesId: Int) {
        Client.appApi.postWatchlistMangaDelete(seriesId)
    }

    override fun toFeedItem(series: WatchlistSeries): FeedItem = WatchlistMangaFeedItem(series)

    override fun itemSeries(item: FeedItem): WatchlistSeries? =
        (item as? WatchlistMangaFeedItem)?.series

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> {
        return listOf(watchlistMangaRenderer())
    }
}

/**
 * 追更「小说」tab。端点 `v1/watchlist/novel`，其余同漫画 tab。
 */
class WatchlistNovelFeedFragment : WatchlistFeedFragment() {

    override val feedViewModel by feedViewModels(autoLoad = false) {
        pixivFeedSource({ Client.appApi.getWatchlistNovel() }) { resp, _ ->
            resp.series.map { WatchlistNovelFeedItem(it) }
        }
    }

    override suspend fun deleteWatchlist(seriesId: Int) {
        Client.appApi.postWatchlistNovelDelete(seriesId)
    }

    override fun toFeedItem(series: WatchlistSeries): FeedItem = WatchlistNovelFeedItem(series)

    override fun itemSeries(item: FeedItem): WatchlistSeries? =
        (item as? WatchlistNovelFeedItem)?.series

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> {
        return listOf(watchlistNovelRenderer())
    }
}

/**
 * 追更漫画卡:共用的 V3 系列卡([ceui.lisa.R.layout.cell_series_v3],与系列榜同一张)。
 *
 * 点卡片 / 点「查看最新话」都进漫画系列详情 —— 这不是我合并的,legacy WatchlistMangaAdapter
 * 两个监听器本就跳同一处(只有小说侧的「阅读最新话」才真去开最新一话)。
 */
internal fun WatchlistFeedFragment.watchlistMangaRenderer():
        FeedRenderer<WatchlistMangaFeedItem, CellSeriesV3Binding> =
    feedRenderer<WatchlistMangaFeedItem, CellSeriesV3Binding>(
        inflate = CellSeriesV3Binding::inflate,
        create = { cell ->
            SeriesCard.setup(cell.binding)
            cell.binding.root.setOnClick { openMangaSeries(cell.item.series) }
            cell.binding.root.setOnLongClickListener {
                ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                if (cell.item.series.id > 0L) {
                    confirmUnfollowSeries(cell.item.series)
                    true
                } else {
                    false
                }
            }
            cell.binding.action.setOnClick {
                val series = cell.item.series
                if (series.isMasked) unfollowSeries(series) else openMangaSeries(series)
            }
            cell.binding.author.setOnClick { openSeriesAuthor(cell.item.series) }
            cell.binding.userHead.setOnClick { openSeriesAuthor(cell.item.series) }
        },
        recycle = { cell ->
            cell.binding.cover.clearGlideOnRecycle()
            cell.binding.userHead.clearGlideOnRecycle()
        },
    ) { cell ->
        SeriesCard.bind(
            cell.binding,
            cell.item.series.toCardModel(requireContext(), R.string.view_latest_episode),
            Glide.with(this),
        )
    }

/**
 * 追更小说卡(同一张 V3 系列卡)。
 *
 * 与漫画卡的唯一差别:「阅读最新话」按 [WatchlistSeries.latest_content_id] 直接开最新一话
 * (那是**作品** id,不是系列 id),点卡片才进系列页。
 */
internal fun WatchlistFeedFragment.watchlistNovelRenderer():
        FeedRenderer<WatchlistNovelFeedItem, CellSeriesV3Binding> =
    feedRenderer<WatchlistNovelFeedItem, CellSeriesV3Binding>(
        inflate = CellSeriesV3Binding::inflate,
        create = { cell ->
            SeriesCard.setup(cell.binding)
            cell.binding.root.setOnClick { openNovelSeries(cell.item.series) }
            cell.binding.root.setOnLongClickListener {
                ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                if (cell.item.series.id > 0L) {
                    confirmUnfollowSeries(cell.item.series)
                    true
                } else {
                    false
                }
            }
            cell.binding.action.setOnClick {
                val series = cell.item.series
                if (series.isMasked) {
                    unfollowSeries(series)
                    return@setOnClick
                }
                // legacy 在 latest_content_id 为 null 时会 NPE(`target.latest_content_id!!`);
                // 这里静默忽略——非屏蔽态缺这个字段是服务端的边角,没有「最新一话」可开,不值得崩。
                val latest = series.latest_content_id ?: return@setOnClick
                PixivOperate.getNovelByID(latest, requireContext(), null)
            }
            cell.binding.author.setOnClick { openSeriesAuthor(cell.item.series) }
            cell.binding.userHead.setOnClick { openSeriesAuthor(cell.item.series) }
        },
        recycle = { cell ->
            cell.binding.cover.clearGlideOnRecycle()
            cell.binding.userHead.clearGlideOnRecycle()
        },
    ) { cell ->
        SeriesCard.bind(
            cell.binding,
            cell.item.series.toCardModel(requireContext(), R.string.read_latest_episode),
            Glide.with(this),
        )
    }

/**
 * pixiv 追更条目 → 系列卡显示模型。屏蔽态([WatchlistSeries.isMasked])只带 mask_text,
 * 卡片按 legacy 语义只显示那句话。ISO 时间串只取日期部分(legacy 是在模型 getter 里
 * substring(0,10),那份 getter 还会对 null 串抛 NPE;这里改成读时安全截取)。
 */
private fun WatchlistSeries.toCardModel(context: Context, actionRes: Int): SeriesCardModel {
    if (isMasked) {
        return SeriesCardModel(
            title = "", coverUrl = null, countText = "", subtitle = "", subtitleAccent = false,
            authorName = "", authorHeadUrl = null,
            actionText = if (id > 0L) context.getString(R.string.reader_menu_watchlist_remove) else null,
            maskText = mask_text,
        )
    }
    val date = last_published_content_datetime?.take(10)
    return SeriesCardModel(
        title = title,
        coverUrl = url,
        countText = context.getString(R.string.episode_number, published_content_count),
        subtitle = if (date.isNullOrEmpty()) "" else context.getString(R.string.series_updated_at, date),
        subtitleAccent = false,
        authorName = user?.name ?: "",
        authorHeadUrl = user?.profile_image_urls?.medium,
        actionText = context.getString(actionRes),
    )
}

private fun WatchlistFeedFragment.openMangaSeries(series: WatchlistSeries) {
    if (series.isMasked) return
    startActivity(Intent(requireContext(), TemplateActivity::class.java).apply {
        putExtra(IllustSeriesFragment.ARG_SERIES_ID, series.id)
        putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.MANGA_SERIES_DETAIL.key)
    })
}

private fun WatchlistFeedFragment.openNovelSeries(series: WatchlistSeries) {
    if (series.isMasked) return
    startActivity(Intent(requireContext(), TemplateActivity::class.java).apply {
        putExtra(NovelSeriesFragment.ARG_SERIES_ID, series.id)
        putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.NOVEL_SERIES.key)
    })
}

private fun WatchlistFeedFragment.openSeriesAuthor(series: WatchlistSeries) {
    if (series.isMasked) return
    val userId = series.user?.id ?: return
    startActivity(Intent(requireContext(), UActivity::class.java).apply {
        putExtra(Params.USER_ID, userId)
    })
}

internal fun WatchlistSeries.matchesWatchlistFilter(filter: WatchlistFilterState): Boolean {
    if (filter.onlyInvalid && !isMasked) return false
    val q = filter.query.trim()
    if (q.isEmpty()) return true
    val lower = q.lowercase(Locale.getDefault())
    if (title.lowercase(Locale.getDefault()).contains(lower)) return true
    if (user?.name?.lowercase(Locale.getDefault())?.contains(lower) == true) return true
    if (mask_text?.lowercase(Locale.getDefault())?.contains(lower) == true) return true
    return false
}

internal fun mergeUniqueSeries(
    existing: List<WatchlistSeries>,
    incoming: List<WatchlistSeries>,
): List<WatchlistSeries> {
    if (incoming.isEmpty()) return existing
    val seen = HashSet<Long>(existing.size + incoming.size)
    val merged = ArrayList<WatchlistSeries>(existing.size + incoming.size)
    for (item in existing) {
        if (seen.add(item.id)) merged.add(item)
    }
    for (item in incoming) {
        if (seen.add(item.id)) merged.add(item)
    }
    return merged
}
