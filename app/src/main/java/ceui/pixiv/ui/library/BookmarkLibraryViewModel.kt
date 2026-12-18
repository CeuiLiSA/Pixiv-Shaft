package ceui.pixiv.ui.library

import android.database.sqlite.SQLiteException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ceui.pixiv.db.mirror.BookmarkAuthorFacet
import ceui.pixiv.db.mirror.BookmarkFilter
import ceui.pixiv.db.mirror.BookmarkMirrorStateEntity
import ceui.pixiv.db.mirror.BookmarkShelf
import ceui.pixiv.db.mirror.BookmarkShelfStats
import ceui.pixiv.db.mirror.BookmarkSort
import ceui.pixiv.db.mirror.BookmarkTagFacet
import ceui.pixiv.db.mirror.BookmarkYearFacet
import ceui.pixiv.db.mirror.DownloadFilter
import ceui.pixiv.db.mirror.FollowingArtistCacheCoverage
import ceui.pixiv.db.mirror.FollowingFolderFilter
import ceui.pixiv.db.mirror.MirrorContentType
import java.util.Locale
import ceui.pixiv.ui.common.DownloadedMarkerStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * 收藏库页的状态中枢。
 *
 * **筛选条件归 VM**（对齐 `LikeIllustFilterViewModel` 的约定）：旋转 / 视图重建后
 * 用户辛苦调出来的筛选不丢，[BookmarkLibraryFeedSource] 也只从这里读，
 * 不必捕获 Fragment。
 *
 * 计数与 facet 是**独立于列表**的查询：它们要回答的是「这套条件一共命中多少件」
 * 和「还能往下钻哪些标签」，而列表只加载看得见的那几十条。分开跑，列表才不会
 * 为了显示一个总数去把三万行全捞出来。
 */
class BookmarkLibraryViewModel : ViewModel() {

    /** 已经绑定过书架没有。sheet 用它防御「VM 还没 bind 就被恢复出来」的时序（见那边）。 */
    var bound = false
        private set

    lateinit var shelf: BookmarkShelf
        private set

    /** 关注库「全部（公开+悄悄）」全局检索模式；非关注库恒 false。 */
    var allFollowingShelves: Boolean = false
        private set

    /** 关注库全部模式下额外联合查询的书架键（如悄悄关注）。 */
    private var extraShelfKeys: List<String> = emptyList()

    private val _followingCoverage = MutableStateFlow<FollowingArtistCacheCoverage?>(null)
    val followingCoverage: StateFlow<FollowingArtistCacheCoverage?> = _followingCoverage.asStateFlow()

    private val _filter = MutableStateFlow(BookmarkFilter(shelfKey = ""))
    val filter: StateFlow<BookmarkFilter> = _filter.asStateFlow()

    /** 当前筛选命中的件数；null = 还在算。 */
    private val _resultCount = MutableStateFlow<Int?>(null)
    val resultCount: StateFlow<Int?> = _resultCount.asStateFlow()

    /** 行数与首尾边界一起发射：取消旧收藏 + 回填新页可能恰好不改变总数。 */
    private val _shelfStats = MutableStateFlow<BookmarkShelfStats?>(null)
    val shelfStats: StateFlow<BookmarkShelfStats?> = _shelfStats.asStateFlow()

    /** 后台镜像的同步状态（进度条 / 「还在补齐」提示）。 */
    private val _mirrorState = MutableStateFlow<BookmarkMirrorStateEntity?>(null)
    val mirrorState: StateFlow<BookmarkMirrorStateEntity?> = _mirrorState.asStateFlow()
    /** 增量维护滑窗对账/重扫真正发生删减的版本号。只由增量工作触发；本地取消收藏不改变此项。 */
    private val _reconcilePruneVersion = MutableStateFlow(0L)
    val reconcilePruneVersion: StateFlow<Long> = _reconcilePruneVersion.asStateFlow()

    fun updateReconcilePruneVersion(version: Long) {
        _reconcilePruneVersion.value = version
    }

    fun notifyIncrementalPrune() {
        _reconcilePruneVersion.value++
    }

    private var loadedFilter: BookmarkFilter? = null
    private var loadedOffset = 0
    private var loadedTailSeq: Long? = null
    private var loadedHeadSeq: Long? = null
    private var headCheckedAt: BookmarkShelfStats? = null
    private var exhaustedAt: BookmarkShelfStats? = null

    /** SQL 已消费的行数，包含被屏蔽或无法解析的行，不能用可见卡片数代替。 */
    internal val consumedRows: Int?
        get() = loadedOffset.takeIf { loadedFilter == _filter.value }

    internal fun recordLoadedPage(
        filter: BookmarkFilter,
        offset: Int,
        lastBookmarkSeq: Long?,
        firstBookmarkSeq: Long?,
        firstPage: Boolean,
        queriedStats: BookmarkShelfStats?,
        exhaustedAt: BookmarkShelfStats?,
    ) {
        if (firstPage || loadedFilter != filter) {
            loadedHeadSeq = null
            headCheckedAt = queriedStats
        }
        if (loadedHeadSeq == null) loadedHeadSeq = firstBookmarkSeq
        loadedTailSeq = lastBookmarkSeq ?: loadedTailSeq.takeIf { loadedFilter == filter && offset > 0 }
        loadedFilter = filter
        loadedOffset = offset
        this.exhaustedAt = exhaustedAt
    }

    /** 未读旧页不代表只有尾部回填；表头新增应在用户停在顶部时刷新。 */
    internal val hasNewHead: Boolean
        get() {
            if (consumedRows == null || _filter.value.isMultiShelf ||
                _filter.value.sort != BookmarkSort.BOOKMARK_NEWEST
            ) {
                return false
            }
            val head = loadedHeadSeq ?: return false
            val stats = _shelfStats.value ?: return false
            return stats != headCheckedAt && (stats.newestBookmarkSeq ?: return false) > head
        }

    /** 即使最后一批回填同时把状态改成已完成，也要续上读取时尚未补齐的尾页。 */
    internal fun growingTailCursor(): String? {
        val current = _filter.value
        if (current.isMultiShelf) return null
        val consumed = consumedRows ?: return null
        val stats = _shelfStats.value ?: return null
        val oldest = stats.oldestBookmarkSeq ?: return null
        val tail = loadedTailSeq
        return BookmarkLibraryCursor(consumed, tail).toString().takeIf {
            // 同步完成或初始状态尚未返回时，也按真实排序边界判断，不能把表头新增当成尾部回填。
            (tail == null || oldest < tail) &&
                // 相同首尾边界下已读到不足一页：等存储快照变化，避免过期统计驱动空页死循环。
                stats != exhaustedAt &&
                current.sort == BookmarkSort.BOOKMARK_NEWEST && !current.hasAnyCondition
        }
    }

    private val _tagFacets = MutableStateFlow<List<BookmarkTagFacet>>(emptyList())
    val tagFacets: StateFlow<List<BookmarkTagFacet>> = _tagFacets.asStateFlow()

    private val _authorFacets = MutableStateFlow<List<BookmarkAuthorFacet>>(emptyList())
    val authorFacets: StateFlow<List<BookmarkAuthorFacet>> = _authorFacets.asStateFlow()

    private val _yearFacets = MutableStateFlow<List<BookmarkYearFacet>>(emptyList())
    val yearFacets: StateFlow<List<BookmarkYearFacet>> = _yearFacets.asStateFlow()

    /** 单飞：筛选条件连着改（用户在 sheet 里一路点）时只留最后一次的查询。 */
    private var countJob: Job? = null
    private var facetJob: Job? = null

    // 与保留的列表同寿，视图重建后仍从上一次已处理的版本续上。
    private var lastDownloadRevision: Long? = null

    internal fun trackDownloadRevision(revision: Long) {
        if (lastDownloadRevision == null) lastDownloadRevision = revision
    }

    internal suspend fun onDownloadRevision(store: DownloadedMarkerStore, revision: Long): Boolean {
        val previousRevision = lastDownloadRevision ?: revision
        if (revision <= previousRevision) return false
        val current = _filter.value
        val affectsResult = current.download != DownloadFilter.ANY &&
            downloadChangeAffectsFilter(store, previousRevision, revision, current)
        // 如果查询期间换了筛选，换筛选时发起的新查询已经能看到这批下载记录。
        val refresh = affectsResult && _filter.value === current
        if (refresh) {
            refreshCounts()
            refreshFacets()
        }
        lastDownloadRevision = revision
        return refresh
    }

    private suspend fun downloadChangeAffectsFilter(
        store: DownloadedMarkerStore,
        previousRevision: Long,
        revision: Long,
        filter: BookmarkFilter,
    ): Boolean = withContext(Dispatchers.Default) {
        val changes = store.changedEntriesBetween(previousRevision, revision) ?: return@withContext true
        if (changes.isEmpty()) return@withContext false
        val pageCounts = try {
            BookmarkLibraryRepo.matchingTargetPageCounts(filter, changes.keys)
        } catch (e: SQLiteException) {
            Timber.tag(TAG).w(e, "检查下载筛选边界失败，重新查询当前筛选")
            return@withContext true
        }
        pageCounts.any { (id, pageCount) ->
            val (before, after) = changes.getValue(id)
            store.stateOf(before, pageCount).matchesFilter(filter.download) !=
                store.stateOf(after, pageCount).matchesFilter(filter.download)
        }
    }

    private var pendingInitialTag: String? = null
    private var pendingInitialFolderFilter: FollowingFolderFilter? = null

    /** 幂等绑定：Fragment 与 FeedSource 都会调，谁先谁后都行。 */
    fun bind(
        shelf: BookmarkShelf,
        initialTag: String? = null,
        initialFolderFilter: FollowingFolderFilter? = null,
    ) {
        if (!initialTag.isNullOrBlank() && pendingInitialTag == null) {
            pendingInitialTag = initialTag.trim().lowercase(Locale.ROOT)
        }
        if (initialFolderFilter != null && pendingInitialFolderFilter == null) {
            pendingInitialFolderFilter = initialFolderFilter
        }
        if (bound) return
        bound = true
        this.shelf = shelf
        allFollowingShelves = false
        extraShelfKeys = emptyList()
        _filter.value = BookmarkFilter(shelfKey = shelf.key)
        Timber.tag(TAG).d("绑定书架 %s", shelf.label)
        refreshCounts()
        refreshFacets()
        refreshYearFacets()
        refreshFollowingCoverage()
    }

    fun switchShelf(next: BookmarkShelf): Boolean {
        if (bound && !allFollowingShelves && shelf == next) return false
        bound = true
        shelf = next
        allFollowingShelves = false
        extraShelfKeys = emptyList()
        _mirrorState.value = null
        _reconcilePruneVersion.value = 0L
        loadedFilter = null
        _filter.value = BookmarkFilter(
            shelfKey = next.key,
            sort = _filter.value.sort,
            randomSeed = _filter.value.randomSeed,
        )
        Timber.tag(TAG).d("切换到书架 %s", next.label)
        _resultCount.value = null
        _shelfStats.value = null
        _tagFacets.value = emptyList()
        _authorFacets.value = emptyList()
        _yearFacets.value = emptyList()
        refreshCounts()
        refreshFacets()
        refreshYearFacets()
        refreshFollowingCoverage()
        return true
    }

    /**
     * 关注库切换到「全部（公开 + 悄悄）」全局检索模式（#1418）。
     * 只联合查询本地已有的公开/悄悄书架，不额外向 Pixiv 发起未请求过的批量接口。
     */
    fun switchToAllFollowingShelves(primaryShelf: BookmarkShelf, additionalKeys: List<String>): Boolean {
        val cleaned = additionalKeys.filter { it.isNotBlank() && it != primaryShelf.key }.distinct()
        if (bound && allFollowingShelves && shelf == primaryShelf && extraShelfKeys == cleaned) return false
        bound = true
        shelf = primaryShelf
        allFollowingShelves = true
        extraShelfKeys = cleaned
        _mirrorState.value = null
        _reconcilePruneVersion.value = 0L
        loadedFilter = null
        _filter.value = BookmarkFilter(
            shelfKey = primaryShelf.key,
            extraShelfKeys = cleaned,
            sort = _filter.value.sort,
            randomSeed = _filter.value.randomSeed,
        )
        Timber.tag(TAG).d("切换到全部关注检索 primary=%s extra=%s", primaryShelf.label, cleaned)
        _resultCount.value = null
        _shelfStats.value = null
        _tagFacets.value = emptyList()
        _authorFacets.value = emptyList()
        _yearFacets.value = emptyList()
        refreshCounts()
        refreshFacets()
        refreshYearFacets()
        refreshFollowingCoverage()
        return true
    }

    /** 改筛选条件。返回 true 表示真的变了。 */
    fun updateFilter(transform: (BookmarkFilter) -> BookmarkFilter): Boolean {
        val old = _filter.value
        val next = if (_mirrorState.value?.isFirstSyncDone == true) {
            transform(old).copy(shelfKey = old.shelfKey, extraShelfKeys = old.extraShelfKeys)
        } else {
            BookmarkFilter(shelfKey = old.shelfKey, extraShelfKeys = old.extraShelfKeys)
        }
        if (next == old) return false
        _filter.value = next
        loadedFilter = null
        Timber.tag(TAG).d(
            "筛选变更 sort=%s kw='%s' scope=%s attrs=%d tags=%d 排除=%d 作者=%d 类型=%s 状态=%s",
            next.sort, next.keyword, next.followingSearchScope, next.followingAttributes.size,
            next.tagNames.size, next.excludedTagNames.size, next.authorIds.size, next.workTypes, next.validity,
        )
        refreshCounts()
        refreshFacets()
        return true
    }

    /** 清空全部条件，只留书架、排序与检索范围。 */
    fun clearConditions(): Boolean = updateFilter { current ->
        BookmarkFilter(
            shelfKey = current.shelfKey,
            extraShelfKeys = current.extraShelfKeys,
            followingSearchScope = current.followingSearchScope,
            sort = current.sort,
            randomSeed = current.randomSeed,
        )
    }

    /** 返回是否因未补齐或应用初始预设筛选而更新了条件；调用方据此重查列表。 */
    fun setMirrorState(state: BookmarkMirrorStateEntity?): Boolean {
        val wasComplete = _mirrorState.value?.isFirstSyncDone == true
        _mirrorState.value = state
        if (!wasComplete && state?.isFirstSyncDone == true) {
            refreshFacets()
        }
        if (state?.isFirstSyncDone == true) {
            val tag = pendingInitialTag
            val folderFilter = pendingInitialFolderFilter
            if (tag != null || folderFilter != null) {
                pendingInitialTag = null
                pendingInitialFolderFilter = null
                return updateFilter { current ->
                    current.copy(
                        tagNames = if (tag != null) listOf(tag) else current.tagNames,
                        folderFilter = folderFilter ?: current.folderFilter,
                    )
                }
            }
        }
        return state?.isFirstSyncDone != true && updateFilter { it }
    }

    /**
     * 后台又镜像进来一批：命中数、总数、年份分布都得跟着变。
     * 这是**唯一**该重算年份分布的时机（见 [refreshYearFacets]）。
     */
    fun onMirrorChanged() {
        refreshCounts()
        refreshYearFacets()
        refreshFollowingCoverage()
    }

    /** 只重算「当前条件命中多少 / 库里一共多少」。筛选变更走这条，年份分布不掺进来。 */
    fun refreshCounts() {
        val current = _filter.value
        if (current.shelfKey.isEmpty()) return
        countJob?.cancel()
        countJob = viewModelScope.launch {
            try {
                _resultCount.value = BookmarkLibraryRepo.count(current)
                _shelfStats.value = BookmarkLibraryRepo.shelfStats(current.allShelfKeys)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                // 计数只服务标题栏上的一个数字，失败了显示「—」就够，不该把页面搞崩
                Timber.tag(TAG).w(t, "计数失败")
                _resultCount.value = null
            }
        }
    }

    /**
     * 年份分布。**刻意不放进 [refreshCounts]**：它是 `strftime` + GROUP BY 的全书架扫描，
     * 却只跟「库里有哪些年份的作品」有关，跟当前筛选条件毫无关系 —— 挂在筛选路径上的话，
     * 用户在面板里每点一下 chip 都要白扫一遍全表。只在绑定时和镜像行数变化时跑。
     */
    private var yearJob: Job? = null
    private fun refreshYearFacets() {
        val shelfKeys = _filter.value.allShelfKeys
        if (shelfKeys.isEmpty() || shelfKeys.first().isEmpty()) return
        yearJob?.cancel()
        yearJob = viewModelScope.launch {
            try {
                _yearFacets.value = BookmarkLibraryRepo.yearFacets(shelfKeys)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "年份分布统计失败")
            }
        }
    }

    private var coverageJob: Job? = null
    fun refreshFollowingCoverage() {
        if (!bound || shelf.contentType != MirrorContentType.USER) return
        val uid = shelf.ownerUid
        if (uid <= 0L) return
        coverageJob?.cancel()
        coverageJob = viewModelScope.launch {
            try {
                _followingCoverage.value = BookmarkLibraryRepo.followingCacheCoverage(uid)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "关注画师缓存统计失败")
            }
        }
    }

    private fun refreshFacets() {
        val current = _filter.value
        if (current.shelfKey.isEmpty()) return
        facetJob?.cancel()
        facetJob = viewModelScope.launch {
            try {
                _tagFacets.value = BookmarkLibraryRepo.tagFacets(current)
                _authorFacets.value = BookmarkLibraryRepo.authorFacets(current)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "facet 统计失败")
            }
        }
    }

    private companion object {
        const val TAG = "BookmarkLibrary"
    }
}
