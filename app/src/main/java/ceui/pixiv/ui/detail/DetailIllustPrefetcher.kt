package ceui.pixiv.ui.detail

import android.content.Context
import android.os.SystemClock
import androidx.viewpager.widget.ViewPager
import ceui.lisa.download.IllustDownload
import ceui.lisa.utils.Params
import ceui.lisa.utils.Settings
import ceui.pixiv.api.model.Illust
import ceui.pixiv.download.DownloadedPageIndex
import ceui.pixiv.imageloader.ImageLoadState
import ceui.pixiv.imageloader.ImageLoaderV3
import ceui.pixiv.imageloader.ImageTaskRegistry
import ceui.pixiv.imageloader.PageImageSourceResolver
import ceui.pixiv.imageloader.isTerminal
import ceui.pixiv.services.SettingsProvider
import java.util.HashSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

internal data class DetailPrefetchConfig(
    val forwardCount: Int,
    val backwardCount: Int,
    val concurrency: Int,
    val loadOriginal: Boolean,
) {
    val isEnabled: Boolean get() = forwardCount > 0 || backwardCount > 0
}

internal sealed interface PrefetchTarget {
    data object Skip : PrefetchTarget
    data class JoinInFlight(val url: String, val isOriginal: Boolean) : PrefetchTarget
    data class Fetch(val url: String, val isOriginal: Boolean) : PrefetchTarget
}

/**
 * 插画一级详情页（[ceui.lisa.activities.VActivity]）左右滑动时的首图预加载协调器。
 *
 * 设计约束（issue #1499 + 防 Pixiv 429）：
 * - 仅缓存首图（page 0），不创建额外 Fragment，不计入浏览历史；
 * - 严格遵循「详情页面显示原图」设置，并与详情页共用 [ImageLoaderV3] / Glide 磁盘缓存；
 * - 停留防抖（[settleDelayMs]）+ 仅在 ViewPager 静止时启动，点开即关或快速连滑零额外请求；
 * - 当前作品首图绝对优先（等待当前页就绪/超时后再启动邻居预取，原图通道仍受
 *   [ceui.pixiv.imageloader.OriginalImageThrottle] 让流保护）；
 * - 距离由近及远（同距离先向后、再向前），受并发上限（1..3）与发车最小间隔（[minRequestIntervalMs]）双约束；
 * - 任一请求触发 HTTP 429 立即中止整轮预取并激活进程级指数退避冷却（[DetailPrefetchCooldown]）。
 */
class DetailIllustPrefetcher internal constructor(
    private val scope: CoroutineScope,
    private val cooldown: DetailPrefetchCooldown,
    private val itemsProvider: () -> List<Illust>,
    private val configProvider: () -> DetailPrefetchConfig,
    private val currentImageWaiter: suspend (Illust, Boolean) -> Unit,
    private val targetResolver: suspend (Illust, Boolean) -> PrefetchTarget,
    private val networkFetcher: suspend (String, Boolean) -> Unit,
    private val settleDelayMs: Long = DEFAULT_SETTLE_DELAY_MS,
    private val minRequestIntervalMs: Long = DEFAULT_MIN_REQUEST_INTERVAL_MS,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {

    private var hostStarted = false
    private var scrollState = ViewPager.SCROLL_STATE_IDLE
    private var currentPosition = -1
    private var prefetchJob: Job? = null
    private var activeScheduleKey: ScheduleKey? = null
    private var lastNetworkLaunchMs: Long? = null

    private data class ScheduleKey(
        val position: Int,
        val currentIllustId: Long,
        val candidateIllustIds: List<Long>,
        val config: DetailPrefetchConfig,
    )

    fun onHostStarted(position: Int) {
        hostStarted = true
        // 拖拽/回弹中途退后台再回来时 ViewPager 未必补发 SCROLL_STATE_IDLE；复位为 IDLE 避免卡死。
        scrollState = ViewPager.SCROLL_STATE_IDLE
        currentPosition = position
        scheduleIfReady()
    }

    fun onHostStopped() {
        hostStarted = false
        scrollState = ViewPager.SCROLL_STATE_IDLE
        cancelActiveRound()
    }

    fun onPageSelected(position: Int) {
        currentPosition = position
        scheduleIfReady()
    }

    fun onScrollStateChanged(state: Int, position: Int) {
        scrollState = state
        currentPosition = position
        if (state != ViewPager.SCROLL_STATE_IDLE) {
            cancelActiveRound()
        } else {
            scheduleIfReady()
        }
    }

    fun onListUpdated(position: Int) {
        currentPosition = position
        scheduleIfReady()
    }

    private fun cancelActiveRound() {
        prefetchJob?.cancel()
        prefetchJob = null
        activeScheduleKey = null
    }

    private fun scheduleIfReady() {
        if (!hostStarted || scrollState != ViewPager.SCROLL_STATE_IDLE) {
            return
        }
        val items = itemsProvider()
        val position = currentPosition
        if (position !in items.indices) {
            cancelActiveRound()
            return
        }
        val config = configProvider()
        if (!config.isEnabled) {
            cancelActiveRound()
            return
        }
        if (cooldown.isCoolingDown()) {
            cancelActiveRound()
            Timber.tag(TAG).d(
                "skip prefetch at pos=%d during 429 cooldown (%dms left)",
                position,
                cooldown.remainingMs(),
            )
            return
        }
        val currentIllust = items[position]
        val candidates = collectCandidates(items, position, config)
        if (candidates.isEmpty()) {
            cancelActiveRound()
            return
        }
        val key = ScheduleKey(
            position = position,
            currentIllustId = currentIllust.id,
            candidateIllustIds = candidates.map { it.id },
            config = config,
        )
        if (key == activeScheduleKey) {
            return
        }

        cancelActiveRound()
        activeScheduleKey = key
        prefetchJob = scope.launch {
            runPrefetchRound(currentIllust, candidates, config, key)
        }
    }

    private fun collectCandidates(
        items: List<Illust>,
        position: Int,
        config: DetailPrefetchConfig,
    ): List<Illust> {
        val candidateIndices = buildPrefetchOrder(
            currentPosition = position,
            listSize = items.size,
            forwardCount = config.forwardCount,
            backwardCount = config.backwardCount,
        )
        if (candidateIndices.isEmpty()) return emptyList()
        val seenIllustIds = HashSet<Long>(candidateIndices.size + 1)
        seenIllustIds.add(items[position].id)
        val candidates = ArrayList<Illust>(candidateIndices.size)
        for (idx in candidateIndices) {
            val illust = items[idx]
            if (illust.id > 0L && seenIllustIds.add(illust.id)) {
                candidates.add(illust)
            }
        }
        return candidates
    }

    private suspend fun runPrefetchRound(
        currentIllust: Illust,
        candidates: List<Illust>,
        config: DetailPrefetchConfig,
        key: ScheduleKey,
    ) {
        if (settleDelayMs > 0L) {
            delay(settleDelayMs)
        }
        if (cooldown.isCoolingDown()) {
            clearScheduleKeyIfCurrent(key)
            return
        }

        try {
            currentImageWaiter(currentIllust, config.loadOriginal)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (isHttpRateLimited(t)) {
                cooldown.recordRateLimit()
                clearScheduleKeyIfCurrent(key)
                return
            }
            Timber.tag(TAG).d(t, "current image wait failed for illust=%d", currentIllust.id)
        }
        if (cooldown.isCoolingDown()) {
            clearScheduleKeyIfCurrent(key)
            return
        }

        val concurrency = config.concurrency.coerceIn(
            Settings.DETAIL_PREFETCH_CONCURRENCY_MIN,
            Settings.DETAIL_PREFETCH_CONCURRENCY_MAX,
        )
        val semaphore = Semaphore(concurrency)
        try {
            coroutineScope {
                for (illust in candidates) {
                    ensureActive()
                    if (cooldown.isCoolingDown()) break
                    val target = try {
                        targetResolver(illust, config.loadOriginal)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Timber.tag(TAG).d(t, "resolve target failed for illust=%d", illust.id)
                        PrefetchTarget.Skip
                    }
                    when (target) {
                        PrefetchTarget.Skip -> continue
                        is PrefetchTarget.JoinInFlight -> {
                            semaphore.acquire()
                            var launched = false
                            try {
                                if (cooldown.isCoolingDown()) {
                                    break
                                }
                                launch {
                                    try {
                                        networkFetcher(target.url, target.isOriginal)
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (t: Throwable) {
                                        handleWorkerError(t, target.url, this@coroutineScope)
                                    } finally {
                                        semaphore.release()
                                    }
                                }
                                launched = true
                            } finally {
                                if (!launched) semaphore.release()
                            }
                        }
                        is PrefetchTarget.Fetch -> {
                            semaphore.acquire()
                            var launched = false
                            try {
                                if (cooldown.isCoolingDown()) {
                                    break
                                }
                                awaitPacingSlot()
                                if (cooldown.isCoolingDown()) {
                                    break
                                }
                                lastNetworkLaunchMs = clockMs()
                                launch {
                                    try {
                                        networkFetcher(target.url, target.isOriginal)
                                        cooldown.recordSuccess()
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (t: Throwable) {
                                        handleWorkerError(t, target.url, this@coroutineScope)
                                    } finally {
                                        semaphore.release()
                                    }
                                }
                                launched = true
                            } finally {
                                if (!launched) semaphore.release()
                            }
                        }
                    }
                }
            }
        } catch (abort: RateLimitAbortException) {
            clearScheduleKeyIfCurrent(key)
            Timber.tag(TAG).w("aborted prefetch round due to HTTP 429: %s", abort.message)
        }
        if (cooldown.isCoolingDown()) {
            clearScheduleKeyIfCurrent(key)
        }
    }

    private fun clearScheduleKeyIfCurrent(key: ScheduleKey) {
        if (activeScheduleKey == key) {
            activeScheduleKey = null
        }
    }

    private suspend fun awaitPacingSlot() {
        if (minRequestIntervalMs <= 0L) return
        val last = lastNetworkLaunchMs ?: return
        val elapsed = clockMs() - last
        val remaining = minRequestIntervalMs - elapsed
        if (remaining > 0L) {
            delay(remaining)
        }
    }

    private fun handleWorkerError(error: Throwable, url: String, roundScope: CoroutineScope) {
        if (isHttpRateLimited(error)) {
            cooldown.recordRateLimit()
            roundScope.cancel(RateLimitAbortException(url.substringAfterLast('/')))
            return
        }
        Timber.tag(TAG).d(error, "prefetch failed url=%s", url.substringAfterLast('/'))
    }

    private class RateLimitAbortException(shortUrl: String) :
        CancellationException("HTTP 429 while prefetching $shortUrl")

    companion object {
        private const val TAG = "DetailPrefetch"
        internal const val DEFAULT_SETTLE_DELAY_MS = 450L
        internal const val DEFAULT_MIN_REQUEST_INTERVAL_MS = 350L
        private const val CURRENT_TASK_APPEAR_TIMEOUT_MS = 600L
        private const val CURRENT_TASK_POLL_INTERVAL_MS = 100L
        private const val CURRENT_ORIGINAL_WAIT_TIMEOUT_MS = 12_000L
        private const val CURRENT_LARGE_WAIT_TIMEOUT_MS = 4_000L
        private const val CURRENT_LARGE_POLL_INTERVAL_MS = 250L

        /**
         * 生成按距离由近及远排序的候选下标；同距离优先向后（+d），再向前（-d）。
         */
        internal fun buildPrefetchOrder(
            currentPosition: Int,
            listSize: Int,
            forwardCount: Int,
            backwardCount: Int,
        ): List<Int> {
            if (currentPosition !in 0 until listSize) return emptyList()
            val maxForward = forwardCount.coerceAtLeast(0)
            val maxBackward = backwardCount.coerceAtLeast(0)
            val maxDistance = maxOf(maxForward, maxBackward)
            if (maxDistance == 0) return emptyList()
            val result = ArrayList<Int>(maxForward + maxBackward)
            for (distance in 1..maxDistance) {
                if (distance <= maxForward) {
                    val next = currentPosition + distance
                    if (next < listSize) result.add(next)
                }
                if (distance <= maxBackward) {
                    val prev = currentPosition - distance
                    if (prev >= 0) result.add(prev)
                }
            }
            return result
        }

        @JvmStatic
        fun create(
            context: Context,
            scope: CoroutineScope,
            settingsProvider: SettingsProvider,
            cooldown: DetailPrefetchCooldown,
            itemsProvider: () -> List<Illust>,
        ): DetailIllustPrefetcher {
            val appContext = context.applicationContext
            return DetailIllustPrefetcher(
                scope = scope,
                cooldown = cooldown,
                itemsProvider = itemsProvider,
                configProvider = { readConfig(settingsProvider) },
                currentImageWaiter = { illust, loadOriginal ->
                    withContext(Dispatchers.IO) {
                        waitForCurrentArtworkFirstPage(appContext, illust, loadOriginal, cooldown)
                    }
                },
                targetResolver = { illust, loadOriginal ->
                    withContext(Dispatchers.IO) {
                        resolveFirstPageTarget(appContext, illust, loadOriginal)
                    }
                },
                networkFetcher = { url, isOriginal ->
                    val task = withContext(Dispatchers.IO) {
                        ImageLoaderV3.obtain(url, isOriginal = isOriginal, autoStart = false)
                    }
                    task.prefetch()
                },
            )
        }

        private fun readConfig(settingsProvider: SettingsProvider): DetailPrefetchConfig {
            val settings = settingsProvider.current()
            return DetailPrefetchConfig(
                forwardCount = settings?.detailPrefetchForwardCount
                    ?: Settings.DETAIL_PREFETCH_FORWARD_DEFAULT,
                backwardCount = settings?.detailPrefetchBackwardCount
                    ?: Settings.DETAIL_PREFETCH_BACKWARD_DEFAULT,
                concurrency = settings?.detailPrefetchConcurrency
                    ?: Settings.DETAIL_PREFETCH_CONCURRENCY_DEFAULT,
                loadOriginal = settings?.isShowOriginalPreviewImage == true,
            )
        }

        private fun isStaticPrefetchable(illust: Illust): Boolean =
            illust.id > 0L && illust.visible == true && !illust.isGif()

        private suspend fun waitForCurrentArtworkFirstPage(
            appContext: Context,
            illust: Illust,
            loadOriginal: Boolean,
            cooldown: DetailPrefetchCooldown,
        ) {
            if (!isStaticPrefetchable(illust)) return
            val resolution = if (loadOriginal) Params.IMAGE_RESOLUTION_ORIGINAL else Params.IMAGE_RESOLUTION_LARGE
            val targetUrl = IllustDownload.getUrl(illust, 0, resolution) ?: return
            if (PageImageSourceResolver.resolveCheap(targetUrl, loadOriginal) != null) return
            if (!loadOriginal) {
                val originalUrl = IllustDownload.getUrl(illust, 0, Params.IMAGE_RESOLUTION_ORIGINAL)
                if (originalUrl != null && ImageLoaderV3.peekFile(originalUrl, true) != null) return
                if (ImageLoaderV3.peekCachedFile(targetUrl, false) != null) return
                if (DownloadedPageIndex.page(appContext, illust, 0) != null) return
                withTimeoutOrNull(CURRENT_LARGE_WAIT_TIMEOUT_MS) {
                    while (true) {
                        delay(CURRENT_LARGE_POLL_INTERVAL_MS)
                        if (ImageLoaderV3.peekCachedFile(targetUrl, false) != null) return@withTimeoutOrNull
                    }
                }
                return
            }

            if (DownloadedPageIndex.page(appContext, illust, 0) != null) return
            var task = ImageTaskRegistry.peekTask(targetUrl)
            if (task == null) {
                task = withTimeoutOrNull(CURRENT_TASK_APPEAR_TIMEOUT_MS) {
                    while (true) {
                        ImageTaskRegistry.peekTask(targetUrl)?.let { return@withTimeoutOrNull it }
                        if (ImageLoaderV3.peekFile(targetUrl, true) != null) return@withTimeoutOrNull null
                        delay(CURRENT_TASK_POLL_INTERVAL_MS)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    null
                }
            }
            if (task == null) return
            val currentState = task.state.value
            val terminal = if (currentState.isTerminal) {
                currentState
            } else {
                withTimeoutOrNull(CURRENT_ORIGINAL_WAIT_TIMEOUT_MS) {
                    task.state.first { it.isTerminal }
                }
            }
            if (terminal is ImageLoadState.Error && isHttpRateLimited(terminal.cause)) {
                cooldown.recordRateLimit()
            }
        }

        private suspend fun resolveFirstPageTarget(
            appContext: Context,
            illust: Illust,
            loadOriginal: Boolean,
        ): PrefetchTarget {
            if (!isStaticPrefetchable(illust)) return PrefetchTarget.Skip
            val originalUrl = IllustDownload.getUrl(illust, 0, Params.IMAGE_RESOLUTION_ORIGINAL)
            val targetUrl = if (loadOriginal) {
                originalUrl
            } else {
                IllustDownload.getUrl(illust, 0, Params.IMAGE_RESOLUTION_LARGE)
            }
            if (targetUrl.isNullOrEmpty()) return PrefetchTarget.Skip

            if (PageImageSourceResolver.resolveCheap(targetUrl, loadOriginal) != null) {
                return PrefetchTarget.Skip
            }
            // 关闭原图模式时，若原图已在缓存池里，详情页会直接展示缓存原图而不请求 large。
            if (!loadOriginal && originalUrl != null && ImageLoaderV3.peekFile(originalUrl, true) != null) {
                return PrefetchTarget.Skip
            }

            val existing = ImageTaskRegistry.peekTask(targetUrl)
            if (existing != null) {
                when (existing.state.value) {
                    is ImageLoadState.Success -> {
                        if (existing.currentFile != null) return PrefetchTarget.Skip
                    }
                    is ImageLoadState.Error -> return PrefetchTarget.Skip
                    is ImageLoadState.Loading -> return PrefetchTarget.JoinInFlight(targetUrl, loadOriginal)
                    ImageLoadState.Idle -> Unit
                }
            }

            if (!loadOriginal && ImageLoaderV3.peekCachedFile(targetUrl, false) != null) {
                return PrefetchTarget.Skip
            }
            if (DownloadedPageIndex.page(appContext, illust, 0) != null) {
                return PrefetchTarget.Skip
            }
            return PrefetchTarget.Fetch(targetUrl, loadOriginal)
        }
    }
}
