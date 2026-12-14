package ceui.pixiv.cache

import ceui.loxia.Novel
import ceui.pixiv.api.model.NovelSeriesResp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 小说系列的分页会话与共享存储，供 [SeriesCache] 委托。
 *
 * 每个系列同一时刻只有一个后台会话，并发调用方共享它；会话跑在 [scope] 里，收集方取消
 * 不影响拉取。半截前缀只经 [observe] 发出，[store] 仅在整次拉取结束后写入。
 */
internal class NovelSeriesLoader(
    private val scope: CoroutineScope,
    private val fetchPage: suspend (seriesId: Long, lastOrder: Int?) -> NovelSeriesResp,
) {

    private class Session(maxPages: Int) {
        // 缓冲覆盖整次翻页，晚订阅的观察者也能拿到全部前缀；null 表示会话结束。
        val progress = MutableSharedFlow<SeriesCache.SeriesData<Novel>?>(
            replay = maxPages + 1,
            extraBufferCapacity = maxPages + 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        val result = CompletableDeferred<SeriesCache.SeriesData<Novel>>()
    }

    private val lock = Any()
    private val store = HashMap<Long, SeriesCache.SeriesData<Novel>>()
    private val sessions = HashMap<Long, Session>()

    fun peek(seriesId: Long): SeriesCache.SeriesData<Novel>? =
        synchronized(lock) { store[seriesId] }

    fun invalidate(seriesId: Long) {
        synchronized(lock) {
            store.remove(seriesId)
            sessions.remove(seriesId)
        }
    }

    /** 等整次拉取结束（或撞页上限）；半截进度不会经此返回。 */
    suspend fun load(
        seriesId: Long,
        maxPages: Int = SeriesCache.DEFAULT_MAX_PAGES,
        forceRefresh: Boolean = false,
    ): SeriesCache.SeriesData<Novel> =
        ensureSession(seriesId, maxPages, forceRefresh).result.await()

    /** 每页到达发出当前已加载前缀，会话结束后收尾；失败时抛出会话的异常。 */
    fun observe(
        seriesId: Long,
        maxPages: Int = SeriesCache.DEFAULT_MAX_PAGES,
        forceRefresh: Boolean = false,
    ): Flow<SeriesCache.SeriesData<Novel>> = flow {
        val session = ensureSession(seriesId, maxPages, forceRefresh)
        session.progress.takeWhile { it != null }.filterNotNull().collect { emit(it) }
        session.result.await()
    }

    private fun ensureSession(seriesId: Long, maxPages: Int, forceRefresh: Boolean): Session =
        synchronized(lock) {
            if (forceRefresh) {
                store.remove(seriesId)
                sessions.remove(seriesId)
            }
            sessions[seriesId]?.let { return@synchronized it }
            val session = Session(maxPages)
            val cached = store[seriesId]
            if (cached != null) {
                session.progress.tryEmit(cached)
                session.progress.tryEmit(null)
                session.result.complete(cached)
            } else {
                sessions[seriesId] = session
                scope.launch { run(seriesId, maxPages, session) }
            }
            session
        }

    private suspend fun run(seriesId: Long, maxPages: Int, session: Session) {
        try {
            val final = paginate(seriesId, maxPages) { session.progress.tryEmit(it) }
            synchronized(lock) {
                if (sessions[seriesId] === session) {
                    store[seriesId] = final
                    sessions.remove(seriesId)
                }
            }
            session.result.complete(final)
        } catch (e: Throwable) {
            session.result.completeExceptionally(e)
            if (e is CancellationException) throw e
            Timber.e(e, "SeriesCache novel series load failed series=$seriesId")
        } finally {
            synchronized(lock) { if (sessions[seriesId] === session) sessions.remove(seriesId) }
            session.progress.tryEmit(null)
        }
    }

    private suspend fun paginate(
        seriesId: Long,
        maxPages: Int,
        onPartial: (SeriesCache.SeriesData<Novel>) -> Unit,
    ): SeriesCache.SeriesData<Novel> {
        val items = mutableListOf<Novel>()
        var lastOrder: Int? = null
        var latest = SeriesCache.SeriesData<Novel>(seriesId, null, emptyList(), 0, null, false)
        for (page in 0 until maxPages) {
            val resp = fetchPage(seriesId, lastOrder)
            if (page == 0) {
                val detail = resp.novel_series_detail
                latest = latest.copy(
                    detail = detail,
                    total = detail?.content_count ?: 0,
                    firstEpisodeId = resp.novel_series_first_novel?.id,
                )
            }
            items.addAll(resp.novels.orEmpty())
            val done = resp.next_url == null
            latest = latest.copy(items = items.toList(), fullyLoaded = done)
            onPartial(latest)
            if (done) break
            lastOrder = items.size
        }
        return latest
    }
}
