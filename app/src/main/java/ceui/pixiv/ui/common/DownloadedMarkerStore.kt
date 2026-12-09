package ceui.pixiv.ui.common

import android.content.Context
import androidx.room.InvalidationTracker
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadedIllustSummary
import ceui.lisa.utils.Params
import ceui.pixiv.api.model.Illust
import ceui.pixiv.db.mirror.DownloadFilter
import dagger.Lazy
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import timber.log.Timber

/** 作品卡片的本地下载状态角标。 */
enum class DownloadBadgeState {
    NONE,
    PARTIAL,
    FULL,
    ;

    fun matchesFilter(filter: DownloadFilter): Boolean = when (filter) {
        DownloadFilter.ANY -> true
        DownloadFilter.DOWNLOADED -> this == FULL
        DownloadFilter.PARTIAL -> this == PARTIAL
        DownloadFilter.NOT_DOWNLOADED -> this == NONE
    }
}

/**
 * 作品列表「已下载 / 部分下载」角标的状态中枢。
 *
 * - 绑定热路径**零 IO**：卡片 `bind` 时仅从内存快照做 O(1) 判定；
 * - 后台 IO 线程通过 `(illustId, page)` 覆盖索引预热（零回表、零临时 B-tree），
 *   仅在扫出 `page < 0` 存量行时才按需回表过滤小说；
 * - 无活跃订阅者时挂起刷新，待列表回到前台调用 [ensureStarted] 再补刷；
 * - 记录每次变更的 `illustId` 历史，供收藏库判断「无关下载」并跳过无谓整表刷新。
 */
@Singleton
class DownloadedMarkerStore internal constructor(
    private val loadIndexedPages: () -> List<DownloadedIllustSummary>,
    private val loadLegacyIllustIds: (List<Long>) -> List<Long>,
    private val registerObserver: ((onInvalidated: () -> Unit) -> Unit)? = null,
    private val coalesceDelayMs: Long = REFRESH_COALESCE_MS,
    private val scope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, t -> Timber.tag(TAG).w(t, "已下载标记中枢后台任务异常") },
    ),
) {

    @Inject
    constructor(
        databaseLazy: Lazy<AppDatabase>,
    ) : this(
        loadIndexedPages = {
            databaseLazy.get().downloadDao().getDownloadedIllustPages()
        },
        loadLegacyIllustIds = { candidateIds ->
            val dao = databaseLazy.get().downloadDao()
            if (candidateIds.size <= LEGACY_QUERY_CHUNK) {
                dao.getLegacyDownloadedIllustIds(candidateIds, Params.NOVEL_KEY)
            } else {
                candidateIds.chunked(LEGACY_QUERY_CHUNK).flatMap { chunk ->
                    dao.getLegacyDownloadedIllustIds(chunk, Params.NOVEL_KEY)
                }
            }
        },
        registerObserver = { onInvalidated ->
            databaseLazy.get().invalidationTracker.addObserver(
                object : InvalidationTracker.Observer("illust_download_table") {
                    override fun onInvalidated(tables: Set<String>) = onInvalidated()
                },
            )
        },
    )

    internal class IllustDownloadEntry {
        private var mask64: Long = 0L
        private var extraPages: MutableSet<Int>? = null
        var hasLegacy: Boolean = false

        fun addPage(page: Int) {
            if (page in 0..63) {
                mask64 = mask64 or (1L shl page)
            } else if (page >= 64) {
                val set = extraPages ?: HashSet<Int>().also { extraPages = it }
                set.add(page)
            }
        }

        fun countInRange(totalPages: Int): Int {
            if (totalPages <= 0) return 0
            val lowMask = if (totalPages >= 64) -1L else (1L shl totalPages) - 1L
            var count = java.lang.Long.bitCount(mask64 and lowMask)
            val extra = extraPages
            if (totalPages > 64 && extra != null) {
                for (p in extra) {
                    if (p < totalPages) count++
                }
            }
            return count
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is IllustDownloadEntry) return false
            return mask64 == other.mask64 && hasLegacy == other.hasLegacy && extraPages == other.extraPages
        }

        override fun hashCode(): Int {
            var result = mask64.hashCode()
            result = 31 * result + (extraPages?.hashCode() ?: 0)
            result = 31 * result + hasLegacy.hashCode()
            return result
        }
    }

    private val started = AtomicBoolean(false)
    private val refreshQueued = AtomicBoolean(false)
    private val refreshRunning = AtomicBoolean(false)
    private val dirtyWhileIdle = AtomicBoolean(false)
    private val revisionCounter = AtomicLong(0L)

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    @Volatile
    private var snapshot: Map<Long, IllustDownloadEntry> = emptyMap()

    /** 最近若干个版本号对应的变更前后状态（用于精确判断是否跨越当前下载筛选边界）。 */
    private val changeHistoryLock = Any()
    private val changeHistory =
        ArrayDeque<Pair<Long, Map<Long, Pair<IllustDownloadEntry?, IllustDownloadEntry?>>>>()

    /** 供生命周期收集方订阅：确保订阅者计数生效后再消费脏标记，消除重订阅窗口漏刷。 */
    fun observeRevision(): Flow<Long> = _revision.onSubscription { ensureStarted() }

    /** 幂等启动后台预热与数据库表失效监听；先置脏再原子消费，消除回调与重订阅交错漏刷。 */
    fun ensureStarted() {
        if (started.compareAndSet(false, true)) {
            scope.launch {
                registerObserver?.let { register ->
                    runCatching { register(::onTableInvalidated) }
                        .onFailure { Timber.tag(TAG).w(it, "注册下载表监听失败") }
                }
                dirtyWhileIdle.set(false)
                scheduleRefresh(debounce = false)
            }
            return
        }
        consumeDirtyIfActive(debounce = false)
    }

    private fun onTableInvalidated() {
        dirtyWhileIdle.set(true)
        consumeDirtyIfActive(debounce = true)
    }

    private fun consumeDirtyIfActive(debounce: Boolean) {
        if (_revision.subscriptionCount.value > 0 && dirtyWhileIdle.getAndSet(false)) {
            scheduleRefresh(debounce = debounce)
        }
    }

    /**
     * 返回从 [sinceRevision] 之后到 [throughRevision]（含）发生过变更的作品 ID；
     * 若历史已被淘汰或跨度过大则返回 `null`（调用方按全量可能受影响处理）。
     */
    fun changedIdsBetween(sinceRevision: Long, throughRevision: Long): Set<Long>? =
        entryChangesBetween(sinceRevision, throughRevision)?.flatMapTo(HashSet()) { it.keys }

    /**
     * 返回指定版本区间内发生过变更的作品的 `(变更前状态, 变更后状态)`；
     * 跨多个版本合并时保留最早的 `before` 与最新的 `after`。
     */
    internal fun changedEntriesBetween(
        sinceRevision: Long,
        throughRevision: Long,
    ): Map<Long, Pair<IllustDownloadEntry?, IllustDownloadEntry?>>? {
        val changes = entryChangesBetween(sinceRevision, throughRevision) ?: return null
        val merged = HashMap<Long, Pair<IllustDownloadEntry?, IllustDownloadEntry?>>()
        for (diffs in changes) {
            for ((id, pair) in diffs) {
                val existing = merged[id]
                merged[id] = if (existing == null) pair else existing.first to pair.second
            }
        }
        return merged
    }

    private fun entryChangesBetween(
        sinceRevision: Long,
        throughRevision: Long,
    ): List<Map<Long, Pair<IllustDownloadEntry?, IllustDownloadEntry?>>>? {
        if (sinceRevision >= throughRevision) return emptyList()
        return synchronized(changeHistoryLock) {
            val oldest = changeHistory.firstOrNull()?.first ?: return null
            if (sinceRevision + 1L < oldest) return null
            changeHistory.mapNotNull { (rev, diffs) ->
                diffs.takeIf { rev > sinceRevision && rev <= throughRevision }
            }
        }
    }

    /** 判断某作品当前的本地下载角标状态（纯内存 O(1)，零 IO，与 SQL 筛选同口径）。 */
    fun stateOf(illust: Illust): DownloadBadgeState =
        stateOf(snapshot[illust.id], illust.page_count)

    internal fun stateOf(entry: IllustDownloadEntry?, pageCount: Int): DownloadBadgeState {
        if (entry == null) return DownloadBadgeState.NONE
        val totalPages = pageCount.coerceAtLeast(1)
        val validCount = entry.countInRange(totalPages)
        if (totalPages <= 1) {
            return if (validCount >= 1 || entry.hasLegacy) DownloadBadgeState.FULL else DownloadBadgeState.NONE
        }
        return when {
            validCount >= totalPages -> DownloadBadgeState.FULL
            validCount > 0 || entry.hasLegacy -> DownloadBadgeState.PARTIAL
            else -> DownloadBadgeState.NONE
        }
    }

    private fun scheduleRefresh(debounce: Boolean) {
        refreshQueued.set(true)
        if (!refreshRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (refreshQueued.getAndSet(false)) {
                    if (debounce && coalesceDelayMs > 0L) {
                        delay(coalesceDelayMs)
                        refreshQueued.set(false)
                    }
                    refreshSnapshotNow()
                }
            } finally {
                refreshRunning.set(false)
                if (refreshQueued.get()) {
                    scheduleRefresh(debounce = false)
                }
            }
        }
    }

    internal fun refreshSnapshotNow() {
        try {
            val pages = loadIndexedPages()
            val next = HashMap<Long, IllustDownloadEntry>(pages.size / 2 + 16)
            val legacyCandidates = HashSet<Long>()
            for (row in pages) {
                if (row.illustId <= 0L) continue
                if (row.page >= 0) {
                    next.getOrPut(row.illustId) { IllustDownloadEntry() }.addPage(row.page)
                } else {
                    legacyCandidates.add(row.illustId)
                }
            }
            if (legacyCandidates.isNotEmpty()) {
                for (id in loadLegacyIllustIds(legacyCandidates.toList())) {
                    if (id > 0L) {
                        next.getOrPut(id) { IllustDownloadEntry() }.hasLegacy = true
                    }
                }
            }
            val prev = snapshot
            if (next != prev) {
                val diffs = computeEntryDiffs(prev, next)
                val nextRev = revisionCounter.incrementAndGet()
                synchronized(changeHistoryLock) {
                    changeHistory.addLast(nextRev to diffs)
                    while (changeHistory.size > MAX_CHANGE_HISTORY) {
                        changeHistory.removeFirst()
                    }
                }
                snapshot = next
                _revision.value = nextRev
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "刷新已下载作品索引失败")
        }
    }

    private fun computeEntryDiffs(
        prev: Map<Long, IllustDownloadEntry>,
        next: Map<Long, IllustDownloadEntry>,
    ): Map<Long, Pair<IllustDownloadEntry?, IllustDownloadEntry?>> {
        val diffs = HashMap<Long, Pair<IllustDownloadEntry?, IllustDownloadEntry?>>()
        for ((id, nextEntry) in next) {
            val prevEntry = prev[id]
            if (prevEntry != nextEntry) {
                diffs[id] = prevEntry to nextEntry
            }
        }
        for ((id, prevEntry) in prev) {
            if (!next.containsKey(id)) {
                diffs[id] = prevEntry to null
            }
        }
        return diffs
    }

    private companion object {
        const val TAG = "DownloadedMarker"
        const val REFRESH_COALESCE_MS = 500L
        const val LEGACY_QUERY_CHUNK = 500
        const val MAX_CHANGE_HISTORY = 32
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface DownloadedMarkerEntryPoint {
    fun downloadedMarkerStore(): DownloadedMarkerStore
}

internal fun Context.downloadedMarkerStoreOrNull(): DownloadedMarkerStore? = runCatching {
    EntryPointAccessors.fromApplication(
        applicationContext,
        DownloadedMarkerEntryPoint::class.java,
    ).downloadedMarkerStore()
}.getOrNull()
