package ceui.pixiv.ui.common

import android.content.Context
import androidx.room.InvalidationTracker
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadedIllustSummary
import ceui.lisa.utils.Params
import ceui.pixiv.api.model.Illust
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

/** 作品卡片的本地下载状态角标。 */
enum class DownloadBadgeState {
    NONE,
    PARTIAL,
    FULL,
}

/**
 * 作品列表「已下载 / 部分下载」角标的状态中枢。
 *
 * - 绑定热路径**零 IO**：卡片 `bind` 时仅从内存快照做 O(1) 判定；
 * - 后台 IO 线程通过 `(illustId, page)` 索引聚合查询预热，并监听 `illust_download_table` 失效通知；
 * - 快照更新后递增 [revision]，通知活跃列表用局部 payload 重绘角标（允许角标晚一步后补）。
 */
@Singleton
class DownloadedMarkerStore internal constructor(
    private val loadSummaries: () -> List<DownloadedIllustSummary>,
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
        loadSummaries = {
            databaseLazy.get().downloadDao().getDownloadedIllustSummaries(Params.NOVEL_KEY)
        },
        registerObserver = { onInvalidated ->
            databaseLazy.get().invalidationTracker.addObserver(
                object : InvalidationTracker.Observer("illust_download_table") {
                    override fun onInvalidated(tables: Set<String>) = onInvalidated()
                },
            )
        },
    )

    private val started = AtomicBoolean(false)
    private val refreshQueued = AtomicBoolean(false)
    private val refreshRunning = AtomicBoolean(false)
    private val revisionCounter = AtomicLong(0L)

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    /**
     * illustId -> 编码状态：
     * - `> 0`：已下载的去重页数（`page >= 0`）
     * - `-1`：存在未回填页码的存量行（`page < 0`）且无已索引页，兜底按已下载处理
     */
    @Volatile
    private var snapshot: Map<Long, Int> = emptyMap()

    /** 幂等启动后台预热与数据库表失效监听。 */
    fun ensureStarted() {
        if (!started.compareAndSet(false, true)) return
        registerObserver?.let { register ->
            scope.launch {
                runCatching { register { scheduleRefresh(debounce = true) } }
                    .onFailure { Timber.tag(TAG).w(it, "注册下载表监听失败") }
            }
        }
        scheduleRefresh(debounce = false)
    }

    /** 判断某作品当前的本地下载角标状态（纯内存 O(1)，零 IO）。 */
    fun stateOf(illust: Illust): DownloadBadgeState {
        val encoded = snapshot[illust.id] ?: return DownloadBadgeState.NONE
        if (encoded < 0) return DownloadBadgeState.FULL
        val totalPages = illust.page_count.coerceAtLeast(1)
        return if (encoded >= totalPages) DownloadBadgeState.FULL else DownloadBadgeState.PARTIAL
    }

    private fun scheduleRefresh(debounce: Boolean) {
        refreshQueued.set(true)
        if (!refreshRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (refreshQueued.getAndSet(false)) {
                    if (debounce && coalesceDelayMs > 0L) {
                        delay(coalesceDelayMs)
                        // 合并窗口内如果又来了新失效事件，消费掉再查一次即可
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
            val rows = loadSummaries()
            val next = HashMap<Long, Int>(rows.size)
            for (row in rows) {
                if (row.illustId <= 0L) continue
                val value = when {
                    row.downloadedPages > 0 -> row.downloadedPages
                    row.hasLegacyPage > 0 -> -1
                    else -> continue
                }
                next[row.illustId] = value
            }
            if (next != snapshot) {
                snapshot = next
                _revision.value = revisionCounter.incrementAndGet()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "刷新已下载作品索引失败")
        }
    }

    private companion object {
        const val TAG = "DownloadedMarker"
        const val REFRESH_COALESCE_MS = 150L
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