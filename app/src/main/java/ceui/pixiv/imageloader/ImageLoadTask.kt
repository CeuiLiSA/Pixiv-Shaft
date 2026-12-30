package ceui.pixiv.imageloader

import android.os.SystemClock
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * V3 图片加载系统里「一张图 = 一个任务」的最小单元。
 *
 * 同一个 url 在 [ImageTaskRegistry] 里只存在一个 ImageLoadTask 实例。于是详情页 B 和大图页 C
 * 只要请求同一 url(同分辨率),拿到的就是**同一个任务**:同一条 [state] 进度、同一份下载结果,不各下一次。
 * 任务由进程级 registry 持有,不随 fragment/activity 销毁,所以 B 返回列表再进 B/C,进度和结果都还在。
 *
 * 设计上刻意区别于 ui/task:
 * - **单一职责 + 依赖接缝**:只做「状态编排」,抓字节交给 [ImageFetcher],不认识 Glide/ProgressTracker(可替换、可测)。
 * - **状态单一数据源**:进度只推进 [ImageLoadState.Loading],终态只由真正拿到文件决定,杜绝
 *   ui/task 那种「进度先到 100%、文件还没就绪」的竞态。
 * - **状态无锁并发**:进度回调在 IO 线程、终态在 registry 线程,用 [MutableStateFlow.update] 原子 CAS,
 *   不再像 ui/task 那样 `LiveData.value` / `postValue` 混用踩线程。
 * - **重试是任务自己的能力**([retry]),而不是像 ui/task 那样让缓存池/控制器 remove 后重建。
 *   [start] 对已失败(Error)的任务**不自动重来**,避免列表复用时对 404 之类持久失败反复重下(retry 风暴)。
 */
class ImageLoadTask(
    val request: ImageRequest,
    private val scope: CoroutineScope,
    private val fetcher: ImageFetcher = GlideImageFetcher,
    private val elapsedRealtime: () -> Long = { SystemClock.elapsedRealtime() },
    /**
     * 这次失败该不该「断流静默重试」。默认 = 读超时 + 用户在设置里勾了
     * 「图片加载也容许一次断流超时并静默重试」；单测注入假实现。
     */
    private val shouldRetryStall: (Throwable) -> Boolean = ::shouldSilentlyRetryImageStall,
    initialFile: File? = null,
    private val throttle: OriginalImageThrottle? = null,
) {

    private val shortUrl = request.url.substringAfterLast('/')

    private val _state = MutableStateFlow<ImageLoadState>(
        if (initialFile != null && initialFile.isUsableImageFile()) {
            ImageLoadState.Success(initialFile)
        } else {
            ImageLoadState.Idle
        }
    )
    val state: StateFlow<ImageLoadState> = _state.asStateFlow()

    /** 当前已下好的文件(仅成功后非空),供占位链/缓存命中/一键保存快速取用。 */
    val currentFile: File? get() = _state.value.fileOrNull?.takeIf { it.isUsableImageFile() }

    private var job: Job? = null
    private val readPause = if (request.isOriginal) ImageReadPause() else null
    private val viewLifecycles = mutableSetOf<Lifecycle>()
    private var viewManaged = false
    private var consumers = 0
    private var viewportOwners = 0
    private var pauseTimeout: Job? = null
    private var expiringJob: Job? = null

    init {
        if (readPause != null && throttle != null) {
            readPause.attachThrottle(request.key, throttle)
        }
    }

    /** 视口内且有原图正在下载的任务不需要限速；其余任务在视口原图下载期间让出带宽。 */
    @Synchronized
    private fun syncThrottle() {
        val throttle = throttle ?: return
        if (readPause == null) return
        val loading = job?.isActive == true && _state.value is ImageLoadState.Loading
        throttle.update(request.key, viewport = viewportOwners > 0, loading = loading)
    }

    @Synchronized
    internal fun hasInFlightOriginal(): Boolean =
        readPause != null && job?.isCompleted == false

    @Synchronized
    internal fun cancelPausedTransfer(): Job? {
        val active = job ?: return null
        if (readPause?.isPaused != true || active.isCompleted) return null
        pauseTimeout?.cancel()
        pauseTimeout = null
        expiringJob = active
        active.cancel()
        return active
    }

    /** Keep the task tied to the whole page even if a row leaves the viewport or is recycled. */
    @JvmOverloads
    @Synchronized
    fun retainForView(owner: LifecycleOwner, lifecycleTracksViewport: Boolean = true) {
        if (readPause == null || owner.lifecycle.currentState == Lifecycle.State.DESTROYED) return
        if (!viewLifecycles.add(owner.lifecycle)) return
        viewManaged = true
        owner.lifecycle.addObserver(object : DefaultLifecycleObserver {
            private var retained = false
            private var resumed = false

            override fun onStart(owner: LifecycleOwner) {
                retained = true
                retain()
                start()
            }

            override fun onResume(owner: LifecycleOwner) {
                if (!lifecycleTracksViewport || resumed) return
                resumed = true
                updateViewport(true)
            }

            override fun onPause(owner: LifecycleOwner) {
                if (!resumed) return
                resumed = false
                updateViewport(false)
            }

            override fun onStop(owner: LifecycleOwner) {
                if (retained) {
                    retained = false
                    release()
                }
            }

            override fun onDestroy(owner: LifecycleOwner) {
                onPause(owner)
                onStop(owner)
                viewLifecycles.remove(owner.lifecycle)
                owner.lifecycle.removeObserver(this)
            }
        })
    }

    @Synchronized
    internal fun updateViewport(visible: Boolean) {
        viewportOwners = (viewportOwners + if (visible) 1 else -1).coerceAtLeast(0)
        syncThrottle()
    }

    @Synchronized
    private fun retain() {
        consumers++
        pauseTimeout?.cancel()
        pauseTimeout = null
        readPause?.setPaused(false)
        syncThrottle()
    }

    @Synchronized
    private fun release() {
        consumers--
        val pause = readPause ?: return
        if (consumers != 0 || job?.isActive != true) return
        pause.setPaused(true)
        syncThrottle()
        pauseTimeout = scope.launch {
            delay(PAUSED_IMAGE_GRACE_MS)
            cancelPausedTransfer()
        }
    }

    /**
     * 幂等启动:正在下载/已成功/已失败都不重复触发。B、C 各自 start() 时,只有第一个真正拉起下载,
     * 其余附着到同一条 [state]。失败任务只能靠 [retry] 显式重来。
     */
    @Synchronized
    fun start() {
        if (job?.isActive == true || expiringJob != null || readPause?.isPaused == true) return
        if (viewManaged && consumers == 0) return
        when (val current = _state.value) {
            // 磁盘缓存文件还在就直接复用;被清了(exists=false)才落到下面重抓。
            is ImageLoadState.Success -> {
                if (current.file.isUsableImageFile()) return
                // 磁盘缓存可能被系统/用户清掉。必须先离开旧 Success,否则 awaitFile()
                // 会立刻读到 stale terminal state,把不存在的 File 交给保存/AI 流程。
                _state.value = ImageLoadState.Loading(0)
            }
            // 终态失败不自动重来,交给 retry(),避免复用触发 retry 风暴。
            is ImageLoadState.Error -> return
            else -> Unit
        }
        Timber.d("[ImgV3] task start url=$shortUrl")
        val next = scope.launch(start = CoroutineStart.LAZY) { runDownload() }
        job = next
        next.invokeOnCompletion {
            synchronized(this) {
                if (expiringJob === next) {
                    expiringJob = null
                    job = null
                    if (_state.value is ImageLoadState.Loading) _state.value = ImageLoadState.Idle
                    syncThrottle()
                    if (consumers > 0) start()
                } else {
                    syncThrottle()
                }
            }
        }
        next.start()
        syncThrottle()
    }

    /** 失败/需要重来时重置状态并重新下载。 */
    @Synchronized
    fun retry() {
        if (expiringJob != null) return
        Timber.d("[ImgV3] task retry url=$shortUrl")
        job?.cancel()
        job = null
        _state.value = ImageLoadState.Idle
        start()
    }

    /**
     * 挂起直到成功拿到文件;已成功则立即返回,失败则抛出原因。
     * 供「保存到相册」等下游用例复用**同一个**共享任务的结果,不重复下载。
     */
    suspend fun awaitFile(
        onDetailedProgress: ((ImageLoadState.Loading) -> Unit)? = null,
        onProgress: (Int) -> Unit = {},
    ): File {
        retain()
        try {
            return awaitResult(onDetailedProgress, onProgress)
        } finally {
            release()
        }
    }

    /**
     * 后台预取该图片直至终态（不重试已落入 [ImageLoadState.Error] 的任务，避免预加载引发重试风暴）。
     *
     * 与 [awaitFile] 一样持有一次 consumer 计数，从而在预取被取消（快速滑走 / 退后台）且无其他
     * 视图消费者时，立即经 [ImageReadPause] 暂停原图读取并在宽限期后回收传输；同时不增加
     * `viewportOwners`，前台视口原图加载期间自动受 [OriginalImageThrottle] 让流。
     */
    suspend fun prefetch(): File? {
        val current = _state.value
        if (current is ImageLoadState.Success && current.file.isUsableImageFile()) {
            return current.file
        }
        if (current is ImageLoadState.Error) {
            return null
        }
        retain()
        try {
            start()
            return when (val terminal = state.first { it.isTerminal }) {
                is ImageLoadState.Success -> terminal.file.takeIf { it.isUsableImageFile() }
                is ImageLoadState.Error -> throw terminal.cause
                else -> null
            }
        } finally {
            release()
        }
    }

    private suspend fun awaitResult(
        onDetailedProgress: ((ImageLoadState.Loading) -> Unit)?,
        onProgress: (Int) -> Unit,
    ): File {
        // 上一次失败就重来一次(对齐旧 TaskPool「取到 errored 任务即换新重下」的行为);否则幂等启动。
        // 这是显式「我要这个文件」的取用点(保存/AI),不是列表滚动,重试一次不会造成风暴。
        if (_state.value is ImageLoadState.Error) retry() else start()
        return when (
            val terminal = state.onEach {
                if (it is ImageLoadState.Loading) {
                    onProgress(it.percent)
                    onDetailedProgress?.invoke(it)
                }
            }.first { it.isTerminal }
        ) {
            is ImageLoadState.Success -> {
                // Cache eviction can race Success delivery. It will not produce another state,
                // so rejecting Success in first's predicate would leave a save waiting forever.
                if (!terminal.file.isUsableImageFile()) {
                    throw IOException("image cache disappeared before use: ${terminal.file.path}")
                }
                terminal.file
            }
            is ImageLoadState.Error -> throw terminal.cause
            else -> error("unreachable non-terminal state: $terminal")
        }
    }

    private suspend fun runDownload() {
        val startMs = elapsedRealtime()
        _state.value = ImageLoadState.Loading(0)
        syncThrottle()
        // 「图片加载也容许一次断流超时并静默重试」：读超时（对端沉默）不落 Error，静默重来一次 ——
        // 与下载侧同一套额度口径（每条任务只给一次，避免对端真挂了时无限重下）。
        // 重试期间状态一直停在 Loading（进度从 0 重走），外部观察者看不到失败，对用户是「没发生过」。
        var stallRetryUsed = false
        while (true) {
            try {
                val file = fetcher.fetchWithProgress(request.url, readPause) { progress ->
                    // 只在下载中推进百分比,原子 CAS 避免覆盖已到来的终态。
                    _state.update {
                        if (it is ImageLoadState.Loading) {
                            ImageLoadState.Loading(progress.percent, progress.bytesRead, progress.totalBytes)
                        } else {
                            it
                        }
                    }
                }
                // Success 的契约是「文件可用」:空文件(镜像站回 200 空 body 之类)若也进 Success,
                // awaitFile() 的可用性谓词永远等不到终态、保存/AI/壁纸流程会无声挂死。这里改走 Error,可 retry。
                if (!file.isUsableImageFile()) {
                    throw IOException("fetched file is missing or empty: ${file.path}")
                }
                _state.value = ImageLoadState.Success(file)
                syncThrottle()
                Timber.d("[ImgV3] task SUCCESS url=$shortUrl totalMs=${elapsedRealtime() - startMs} size=${file.length()}")
                return
            } catch (ce: CancellationException) {
                Timber.d("[ImgV3] task CANCELLED url=$shortUrl")
                throw ce
            } catch (ex: Exception) {
                currentCoroutineContext().ensureActive()
                if (!stallRetryUsed && shouldRetryStall(ex)) {
                    stallRetryUsed = true
                    Timber.w("[ImgV3] task STALL retry url=$shortUrl cause=${ex.javaClass.simpleName}")
                    _state.value = ImageLoadState.Loading(0)
                    continue
                }
                _state.value = ImageLoadState.Error(ex)
                syncThrottle()
                Timber.e(ex, "[ImgV3] task ERROR url=$shortUrl totalMs=${elapsedRealtime() - startMs}")
                return
            }
        }
    }

    companion object {
        private const val PAUSED_IMAGE_GRACE_MS = 30_000L
        internal fun File.isUsableImageFile(): Boolean = exists() && length() > 0
    }
}

/**
 * 默认的「断流静默重试」判定：**读超时**（对端沉默）+ 用户在设置里勾了
 * 「图片加载也容许一次断流超时并静默重试」。
 *
 * 与下载侧的读超时静默重连（{@code Manager.shouldSilentlyRetryAfterReadTimeout}）同源 —— 都用
 * [ceui.lisa.http.isReadTimeoutFailure]，所以连接超时 / HTTP 4xx / 磁盘错一律不重试。区别是**不要求
 * 阈值非默认**：下载侧是「调小阈值即自动生效」，图片侧是显式勾选，勾了就该生效。
 *
 * 设置值每次失败时现取，所以开关改完立即生效、不用重启。
 *
 * 读超时要从异常包装里找（见 [GlideImageFetcher.isReadTimeout]），不能只沿 cause 链。
 */
internal fun shouldSilentlyRetryImageStall(error: Throwable): Boolean =
    GlideImageFetcher.isReadTimeout(error) &&
        ceui.lisa.activities.Shaft.sSettings?.isImageLoadRetryOnStall == true
