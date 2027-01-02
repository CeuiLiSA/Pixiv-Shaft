package ceui.pixiv.ui.bulk

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.core.DownloadItem
import ceui.lisa.core.Manager
import ceui.lisa.core.ManagerReactive
import ceui.lisa.database.AppDatabase
import ceui.lisa.download.IllustDownload
import ceui.lisa.utils.DownloadLimitTypeUtil
import ceui.pixiv.api.model.Illust
import ceui.pixiv.db.DbCallTracker
import ceui.pixiv.db.queue.DownloadQueueDao
import ceui.pixiv.db.queue.DownloadQueueEntity
import ceui.pixiv.db.queue.QueueStatus
import ceui.pixiv.db.queue.WorkType
import ceui.pixiv.download.DownloadConcurrencyPolicy
import ceui.pixiv.download.DownloadMetadata
import ceui.pixiv.download.IllustCaptionExporter
import ceui.pixiv.download.RecordedPageProbe
import ceui.pixiv.download.StageStore
import ceui.pixiv.download.StorageSpaceGuard
import ceui.pixiv.download.maintenance.MediaStoreOrphanCleaner
import ceui.pixiv.download.toast.DownloadToastKind
import ceui.pixiv.download.toast.DownloadToasts
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.PlanEntitlements
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * 批量下载持久化队列消费者 —— 页级并发流水线。
 *
 * # 设计要点（对比旧版"illust 串行 + awaitIllustSettled"）
 *
 *   旧：拿一条 download_queue 行 → 把这个 illust 全部 P 一股脑 [Manager.addTask]
 *       → suspend 等所有 P 从 Manager.content 消失 → 标 SUCCESS → 取下一条。
 *       缺点：多 P illust 会让 [Manager.content] 同时塞 N 条（N >> 并发数），
 *       "下载中" tab 可视行数远超用户配置的并发数；多 illust 永远不会同框。
 *
 *   新：事件驱动主循环，按页粒度补槽。同时刻可以有多条 illust 在飞，
 *       [Manager.content] 里的"活跃 P 数（INIT+DOWNLOADING、未暂停）"严格不超过
 *       [Shaft.sSettings.getMaxConcurrentDownloads]。
 *
 * # 不变量
 *
 *   1. 任何时刻 Manager.content 内 (state=INIT || state=DOWNLOADING) && !paused
 *      的元素数 ≤ maxConcurrentDownloads（[fillSlots] 唯一负责加 P，加之前查 footprint）
 *   2. 一条 download_queue 行最多对应一个 [InFlightIllust]；inflight 在 settle 时移除
 *   3. illust 全部 P 都 settle（成功被 remove / 失败留下 FAILED）后才标 SUCCESS / FAILED
 *   4. 自动闸门关闭（且用户未手动放行）时 consumer 只睡，不 pull / addTask / 不标 DOWNLOADING
 *   5. cold start: [DownloadQueueDao.resurrectInProgress] 把残留 DOWNLOADING 复位 PENDING；
 *      Manager.restore 带回的 P 会在 fillSlots 拉它对应行时走"retry path"被认领回来
 *
 * # 主循环结构
 *
 *   ```
 *   ManagerReactive.queueWorkFlow ─┐
 *   tickle channel                ─┤── ticker (CONFLATED) ──→ withTimeoutOrNull(POLL_INTERVAL)
 *                                  │
 *                                  ▼
 *   while (!paused && (userForced || autoStartAllowed)) {
 *     settleCompleted()    // inflight 全部 P 都没了 → 标 SUCCESS / FAILED
 *     fillSlots()           // 按 maxConc 补 P：先补现有 inflight 剩余 P，再 pull 新行
 *     Manager.triggerPump() // 真新增 page 时触发下载泵
 *     ticker.receive(timeout = POLL_INTERVAL)  // 等下一次事件或兜底超时
 *   }
 *   ```
 */
@Singleton
class QueueDownloadManager internal constructor(
    app: Context,
    private val currentTierProvider: () -> MembershipTier,
    private val ugoiraScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val downloadMetadata: dagger.Lazy<DownloadMetadata>? = null,
) {
    /**
     * [entitlements] 用 Lazy：本类随 Application 注入，构造期不能提前触碰登录态与远程配置。
     */
    @Inject
    constructor(
        @ApplicationContext app: Context,
        entitlements: dagger.Lazy<PlanEntitlements>,
        downloadMetadata: dagger.Lazy<DownloadMetadata>,
    ) : this(app, { entitlements.get().currentTier() }, downloadMetadata = downloadMetadata)

    internal constructor(app: Context) : this(app, { MembershipTier.FREE })

    /** 由 Hilt 以 @Singleton 构造并经 ServicesProvider 暴露；构造只存 context，不碰 DB。 */
    private val appContext: Context = app.applicationContext

    /**
     * **必须自带 [CoroutineExceptionHandler]**：SupervisorJob 只隔离兄弟协程、不吞异常，没有
     * handler 时主循环或桥的漏网异常会冒到默认处理器上直接崩进程，[onLoopFinished] 的暂停与
     * 提示根本来不及生效。这个 scope 全进程不 cancel。
     */
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + DbCallTracker.backgroundContextElement() +
            CoroutineExceptionHandler { _, t -> Timber.tag(TAG).e(t, "[QUEUE-CONSUMER] scope coroutine crashed") },
    )

    /** 外部触发的"队列内容变了，再看一眼"信号；和 ManagerReactive 共同喂给主循环 */
    private val tickle = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var loopJob: Job? = null

    /**
     * queueWorkFlow → [tickle] 的桥。与 [loopJob] 互为兄弟（都挂在 [scope] 下），见 [startBridge]。
     */
    @Volatile private var bridgeJob: Job? = null

    /**
     * 冷启动的一次性恢复是否已经跑过。泵重启时跳过它 —— 那里面会弹「恢复下载」确认框，
     * 重跑等于重复弹。见 [start]。
     */
    @Volatile private var coldStartDone: Boolean = false

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** 泵死提示的防抖时间戳，只在主线程读写。 */
    private var lastDiedNoticeAt: Long = 0L

    @Volatile private var paused: Boolean = false

    /**
     * 用户手动放行标记：用户在「下载管理」里点了继续 / 重试失败时置 true，让主循环
     * 这一次不再走自动闸门 —— 口径是「用户触发的操作忽略网络状态」。
     *
     * 生命周期刻意收得很短 —— [pause] 或队列跑空即收回，避免一次手动恢复把网络限制
     * 永久放宽到后续所有自动入列。主线程（UI 点击）写、[loopJob] 读，故 @Volatile。
     */
    @Volatile private var userForced: Boolean = false

    /**
     * Reactive 暂停状态：UI 端 collect 这个 StateFlow 让"暂停 / 继续"按钮文案
     * 自动跟随真实状态；任何 tab 调 pause() / resume() 都会即时同步。
     */
    private val _pausedFlow = MutableStateFlow(false)
    val pausedFlow: StateFlow<Boolean> get() = _pausedFlow

    /**
     * 队列当前是否会推进：`!paused && (userForced || 自动闸门放行)`。
     *
     * 批量队列 tab 的「暂停 / 继续」按钮用它判方向 —— 只看 [pausedFlow] 不够：模式 2
     * 「不自动下载」下队列是被自动闸门 hold（paused=false），并不代表它在跑，只看
     * pausedFlow 会让按钮一直显示「暂停」，点一下还是 no-op 的 pause()。
     *
     * 任何会改变 paused / userForced / 网络闸门的点都要调一次 [refreshRunning]。
     * 设置里切换「下载方式」不发任何事件，由主循环每轮评估闸门时顺带发布（见 [runMainLoop]）。
     */
    private val _queueRunningFlow = MutableStateFlow(false)
    val queueRunningFlow: StateFlow<Boolean> get() = _queueRunningFlow

    // 结算上一行、拉取下一条作品详情时上一页可能已经移出了 Manager。这个阶段仍有真实的下载工作，
    // 不能只凭空的页列表结束前台服务，也不能用空闲时仍可能为 true 的 queueRunningFlow 续命。
    private val preparingRowState = MutableStateFlow(false)
    internal val preparingRow: StateFlow<Boolean> get() = preparingRowState

    /**
     * 现算 [queueRunningFlow]。paused / userForced 是 @Volatile，value 写入线程安全。
     * [gateOpen] 由已经算过闸门的调用方（主循环）传入，避免再查一次网络。
     */
    private fun refreshRunning(
        gateOpen: Boolean = userForced || DownloadLimitTypeUtil.autoStartAllowed(),
    ) {
        _queueRunningFlow.value = !paused && gateOpen
    }

    /**
     * 队列脏标记 SharedFlow。任何会改变 download_queue 表内容的操作
     * （consumer 的 dao.updateStatus / LegacyBatchEnqueue 的 appendBatch /
     * 用户手动 deleteAll）都 tryEmit(Unit)，UI 端 collect 后用 suspend 的
     * dao.pageActive 拿最新行。
     *
     * 为什么不直接用 Room 的 `Flow<List<...>>`：实测 Room InvalidationTracker
     * 在 ~10 次/秒的连续 UPDATE 序列下**不可靠** —— 首次 emit 之后静默不再
     * 重新 emit，导致 queue tab list 卡在初始状态。这个 SharedFlow 是
     * belt-and-suspenders 兜底，不依赖 Room InvalidationTracker。
     *
     * replay=1 + DROP_OLDEST：新 collector 立刻拿一帧；高频 tick 自动合并。
     * 初始 tryEmit 让首个 collector 不用等 mutation 就有数据。
     */
    val queueListInvalidations: MutableSharedFlow<Unit> = MutableSharedFlow<Unit>(
        replay = 1,
        extraBufferCapacity = 0,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    ).also { it.tryEmit(Unit) }

    /**
     * 懒加载 dao —— 必须延后到 [loopJob] 协程（IO 线程）首次使用时才触发 DB 打开 + migration，
     * 否则 [start] 会被 [Shaft.onCreate] 在 Main 线程上拖住（v33 首次升级时 ~数百 ms）。
     */
    private val dao: DownloadQueueDao by lazy {
        AppDatabase.getAppDatabase(appContext).downloadQueueDao()
    }

    internal suspend fun remainingWorks(): Int = if (queueRunningFlow.value) dao.countRemaining() else 0

    /**
     * 当前在飞的 illust 跟踪表。键 = download_queue.id，按 seq 顺序插入
     * （[LinkedHashMap] 保留迭代顺序）。
     *
     * 多 illust 同时在飞时，[fillSlots] 优先把"当前 inflight 中下一页未加"的 P 喂给
     * Manager；都加完了才拉 [DownloadQueueDao.nextByStatusExcluding] 的下一条 PENDING。
     *
     * 该 map 只在 [loopJob] 单一协程内读写，不需要同步。
     */
    private val inFlight: LinkedHashMap<Long, InFlightIllust> = LinkedHashMap()

    /** 在飞任务结束后恢复遗留状态一次；只由主循环和它调用的派发函数访问。 */
    private var idleRecoveryPending = false

    /** 有在飞页或待消费行时才转发 Manager 事件；由主循环写，桥接协程只读。 */
    @Volatile private var queueNeedsManagerEvents: Boolean = false

    /**
     * 断点续传进度看门狗的跨尝试状态，键 = download_queue.id。inFlight 每次 pull 都会
     * 重建，装不下「历史最好进度」；这个 map 独立于 inFlight 存活，直到该行 SUCCESS /
     * 终态 FAILED 才移除。只在 [loopJob] 单协程内读写，无需同步。
     */
    private val retryStates: HashMap<Long, RetryState> = HashMap()

    private class RetryState(
        /** 历史见过的最好 [progressScore]。 */
        var bestScore: Long = 0L,
        /** 总失败尝试次数（永不清零，用于 [ABSOLUTE_MAX_RETRY] 硬顶）。 */
        var attempts: Int = 0,
    )

    /** 断点续传的 stage 落点目录，跟 Manager 用同一个（cacheDir/staging_dl）。 */
    private val stageDir: java.io.File by lazy {
        java.io.File(appContext.cacheDir, StageStore.STAGE_DIR_NAME)
    }

    /** 见 [durableBytesOf]：优先 stage 文件长度，退回 currentSize。 */
    private fun durableBytes(p: DownloadItem): Long =
        durableBytesOf(stageDir, p.url, p.currentSize)

    /**
     * 一条 illust 的当前进度评分：已完成 page 数 * [PAGE_SCORE_UNIT] + 在飞 page 的已下
     * 字节和。单调代理「往前走了没」——某页下完被移出 content 会让 page 项 +1（远大于
     * 字节项），单页 illust 的续传前沿推进则体现在字节项。用于判断该不该清零重试计数。
     */
    private fun progressScore(inf: InFlightIllust, remaining: List<DownloadItem>): Long {
        val completed = (inf.totalPages - remaining.size).coerceAtLeast(0)
        var bytes = 0L
        for (p in remaining) bytes += durableBytes(p)
        return completed * PAGE_SCORE_UNIT + bytes
    }

    /**
     * Ugoira encode 步骤的串行许可。zip 下载 / 解压都是 IO-bound，让它们 maxConc
     * 个同时跑没问题；ENCODE 内部（Rust rayon 并行编码 / MediaCodec 硬件压制）本身会
     * 吃满多核并控内存预算，串行执行既避免多条争抢核心与峰值内存，又让首条更快出片。
     */
    private val ugoiraEncodeSem = Semaphore(1)

    /**
     * 已派给 [ugoiraScope] 但还没收尾的 row.id 集合。
     *
     *  - [dispatchUgoira] add，worker finally remove
     *  - [fillSlots] 拉行时把这部分加进 nextByStatusExcluding 的 excludeIds，
     *    避免主循环把同一条 ugoira 反复 launch
     *  - synchronizedSet：worker 在 [ugoiraScope] 多线程 IO 上写，主循环在
     *    [scope] 上读，需要互斥
     */
    private val ugoiraInFlightRowIds: MutableSet<Long> =
        java.util.Collections.synchronizedSet(mutableSetOf())

    /**
     * 本轮批量的收口计数（issue #950）：队列产生的 page 不逐条弹 Toast（DownloadItem.silent），
     * 改为整批跑空时弹一条「成功 x / 失败 y」汇总。illust 在主循环单协程记账，ugoira 在
     * [ugoiraScope] 多线程记账，所以用 Atomic。通知和 Toast 各自取差值，互不清零。
     */
    private val batchSuccessCount = java.util.concurrent.atomic.AtomicLong(0)
    private var reportedSuccesses = 0L
    internal val completedWorks: Long get() = batchSuccessCount.get()
    private val batchFailedCount = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * 队列真正跑空（无 PENDING、无 illust/ugoira inflight）时弹汇总 Toast 并清零计数。
     * 逐张的完成 / 失败已被 DownloadItem.silent 压掉（#950），这条是整批唯一的完成反馈；
     * 要更安静就去「设置 → 下载 → 下载相关提示消息」关掉「批量下载汇总」。
     */
    private fun maybeToastBatchSummary() {
        val completed = completedWorks
        val success = (completed - reportedSuccesses).toInt()
        reportedSuccesses = completed
        val failed = batchFailedCount.getAndSet(0)
        if (success == 0 && failed == 0) return
        DownloadToasts.show(
            DownloadToastKind.BULK_SUMMARY,
            appContext.getString(R.string.bulk_download_summary, success + failed, success, failed),
        )
    }

    // [UgoiraPhase] / [UgoiraInFlight] 已移到 UgoiraTypes.kt（同包，引用方式不变：直接写名字）

    /**
     * 当前在 [ugoiraScope] 里的 ugoira 任务详情。
     * [ActiveListV3Fragment] 把这条 flow 跟 [ManagerReactive.contentFlow] combine 起来，
     * 让 ugoira 跟 illust 并排出现在"正在下载" tab，UX 跟普通图片下载一致。
     *
     * 内部用 LinkedHashMap 保持入队顺序（先进先排前面），加 synchronized 包裹。
     */
    private val ugoiraInFlightDetails = LinkedHashMap<Long, UgoiraInFlight>()
    private val _ugoiraInFlightFlow = MutableStateFlow<List<UgoiraInFlight>>(emptyList())
    val ugoiraInFlightFlow: StateFlow<List<UgoiraInFlight>> get() = _ugoiraInFlightFlow

    private fun setUgoiraPhase(rowId: Long, bean: Illust, phase: UgoiraPhase) {
        synchronized(ugoiraInFlightDetails) {
            ugoiraInFlightDetails[rowId] = UgoiraInFlight(rowId, bean, phase)
            _ugoiraInFlightFlow.value = ugoiraInFlightDetails.values.toList()
        }
    }
    private fun clearUgoiraDetail(rowId: Long) {
        synchronized(ugoiraInFlightDetails) {
            ugoiraInFlightDetails.remove(rowId)
            _ugoiraInFlightFlow.value = ugoiraInFlightDetails.values.toList()
        }
    }

    private data class InFlightIllust(
        val queueRowId: Long,
        val illustId: Long,
        val bean: Illust,
        val totalPages: Int,
        /**
         * 还没被 [Manager.addTask] 喂出去的**页索引队列**。
         *
         * 用队列而不是"下一个要派的页号"计数器：计数器只能表达"派到第几页"，
         * 表达不了"到底哪几页还缺"。一旦派发不是从 0 连续推进（重试补页、命中已完成
         * 记录而跳过），计数器就会把缺的页算成已派发 → 漏页；或反过来把已下好的页
         * 再派一次 → 重复下。
         */
        val pendingPages: ArrayDeque<Int>,
        /** 入队时 download_queue.retryCount 的快照；finalize 时决定是 bumpRetry 还是 FAILED */
        val retryCountAtPull: Int,
        /** 停滞检测：上一轮 settle 看到的 (uuid:state:已落字节) 拼接签名 */
        var lastSignature: String = "",
        /** 上一次 signature 发生变化的墙钟时间 */
        var lastChangeAt: Long = System.currentTimeMillis(),
    )

    /**
     * 启动冷启动恢复 + 消费循环。幂等。[Shaft.onCreate] 同步调（不能放进延迟批，
     * 见那边注释：promptResumeOnFirstActivity 要赶在首个 Activity 的 onResume 之前注册）。
     *
     * 泵意外终止后由 [ensureRunning] 再进来一次 —— 那时 [coldStartDone] 已为 true，
     * 只重启主循环，不重跑冷启动（那里面会弹「恢复下载」确认框，重跑就是重复弹）。
     *
     * [ensureRunning] 可能从多个线程同时进来，「检查 + 启动」必须是一个原子操作：两条主循环
     * 并存会把同一行 PENDING 派发两次。
     */
    @Synchronized
    fun start() {
        // 桥放在主循环判活之前：桥单独死掉时也要能被拉起来。
        startBridge()
        if (loopJob?.isActive == true) return
        // 注意：这里不要触碰 dao；首次 dao 访问发生在下面的 launch 协程（IO 线程）里。
        val job = scope.launch {
            if (!coldStartDone) {
                coldStartDone = true
                runColdStart()
            }
            runMainLoop()
        }
        loopJob = job
        // 死即置空：否则 start() 的幂等闸（loopJob != null）会把泵永久锁死。
        job.invokeOnCompletion { cause -> onLoopFinished(job, cause) }
        Timber.tag(TAG).d("QueueDownloadManager started")
    }

    /**
     * 冷启动的一次性恢复：崩溃残留归位、孤儿文件清理、以及是否需要让用户决定继续。
     * 只在进程内第一次 [start] 时跑。
     */
    private suspend fun runColdStart() {
        // 冷启动：上次崩溃残留的 DOWNLOADING 全部归位为 PENDING
        idleRecoveryPending = runCatching { dao.resurrectInProgress() }
            .onFailure { Timber.tag(TAG).e(it, "resurrectInProgress failed") }
            .isFailure

        // issue #857：清理上一次会话遗留的 IS_PENDING=1 行（4.6.0~4.6.4 版本
        // 在网络抖动时下载失败留下的 0 字节 `.pending-NNNN` 文件）。这一时刻
        // 没有任何下载在进行，所以查到的全是孤儿，删除安全。
        runCatching {
            MediaStoreOrphanCleaner.cleanupPendingOrphans(appContext)
        }.onFailure { Timber.tag(TAG).w(it, "cleanupPendingOrphans failed") }

        // 断点续传的 stage 落点（cacheDir/staging_dl/*.part[.meta]）回收：永久失败 /
        // 清空队列 / 崩溃残留的孤儿 .part 会一直占 cacheDir。正在下载的 .part 会被高频
        // write 顶新 lastModified，只有真被遗弃的才老到被扫走，纯按年龄回收即安全。
        runCatching {
            val stageDir = java.io.File(appContext.cacheDir, StageStore.STAGE_DIR_NAME)
            val swept = StageStore.sweepOrphans(stageDir, STAGE_MAX_AGE_MS, System.currentTimeMillis())
            if (swept > 0) Timber.tag(TAG).i("[QUEUE-CONSUMER] swept $swept orphan stage files")
        }.onFailure { Timber.tag(TAG).w(it, "stage sweep failed") }

        // 检查是否有需要恢复的批量下载 —— 不无脑继续，让用户决定
        val pending = runCatching { dao.countByStatus(QueueStatus.PENDING) }.getOrDefault(0)
        if (pending > 0) {
            paused = true // 默认暂停；等用户在第一个 Activity 弹窗里决定
            _pausedFlow.value = true
            (appContext as? Application)?.let { app ->
                promptResumeOnFirstActivity(app, pending) { resumeByUser() }
            }
            Timber.tag(TAG).i("cold start: $pending pending items, awaiting user decision")
        } else {
            paused = false
            _pausedFlow.value = false
        }
        val task = currentCoroutineContext()
        try {
            if ((downloadMetadata?.get()?.recoverPendingDownloads(appContext) { task.ensureActive() } ?: 0) > 0) {
                ManagerReactive.pokeDoneTable()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Download metadata journal replay deferred")
        }
        refreshRunning()
    }

    /**
     * 队列有在飞页或待消费行时，把 ManagerReactive.queueWorkFlow 桥到 [tickle]。
     * 进度数值只更新 UI；任务增删、状态切换仍立即唤醒消费者。批量入列由
     * [resume] / [notifyNewItems] 显式唤醒。
     *
     * 桥必须挂在 [scope] 下，与 [loopJob] 互为兄弟；意外异常不能连坐主循环。
     */

    private fun startBridge() {
        if (bridgeJob?.isActive == true) return
        val job = scope.launch {
            ManagerReactive.queueWorkFlow.collect {
                if (queueNeedsManagerEvents) tickle.trySend(Unit)
            }
        }
        bridgeJob = job
        job.invokeOnCompletion {
            synchronized(this@QueueDownloadManager) { if (bridgeJob === job) bridgeJob = null }
        }
    }

    /**
     * 确保消费循环还活着。任意线程可调。
     *
     * 泵只在 [Shaft.onCreate] 启动一次，而 [loopJob] 异常终止后没有任何人会再拉它。
     * 更麻烦的是 [tickle] 是 CONFLATED Channel：没人消费时 `trySend` 照样返回成功，
     * 于是 `resume()` / `notifyNewItems()` 的日志看起来完全正常，队列却一动不动。
     *
     * 所以把「重启」挂在这几个「有人想让队列动起来」的入口上 —— 死掉的泵在用户下一次
     * 操作时复活，不需要额外的轮询看门狗。
     */
    private fun ensureRunning() {
        if (loopJob?.isActive == true && bridgeJob?.isActive == true) return
        Timber.tag(TAG).w("[QUEUE-CONSUMER] consumer not running, restarting")
        start()
    }

    /**
     * 消费循环结束。正常取消（进程退出 / scope 取消）不打扰用户；异常终止则**暂停队列
     * 并告知用户**。
     *
     * 为什么不静默自动重启：泵死说明有没预料到的问题，偷偷重试会把现场掩盖掉，用户也会
     * 看到「队列自己在动」这种更费解的现象。恢复路径是用户点「继续」→ [resume] →
     * [ensureRunning] 把泵重新拉起来。
     */
    private fun onLoopFinished(job: Job, cause: Throwable?) {
        synchronized(this) { if (loopJob === job) loopJob = null }
        // cause == null：正常完成（主循环是 while(true)，实际走不到）。
        // [scope] 全进程不 cancel，所以 CancellationException 也不是正常退出 —— 漏网的取消
        // 不走 CoroutineExceptionHandler，是唯一能让泵无声死掉的路径，不能放过。
        if (cause == null || !scope.isActive) return

        Timber.tag(TAG).e(cause, "[QUEUE-CONSUMER] main loop died")
        mainHandler.post {
            // 这期间可能已经被 ensureRunning 重新拉起来了（用户手快点了继续），那就别再
            // 把它按回暂停 —— 状态一致性优先，死亡记录已经留在日志里。
            if (loopJob?.isActive == true) return@post
            // 与 pause() 同语义地置暂停，但不 cancel ugoira workers —— 泵死不是用户主动
            // 暂停，在飞的那几条让它们自然收尾，恢复时不用重下。
            paused = true
            _pausedFlow.value = true
            userForced = false
            refreshRunning()

            val now = SystemClock.elapsedRealtime()
            if (lastDiedNoticeAt != 0L && now - lastDiedNoticeAt < DIED_NOTICE_DEBOUNCE_MS) return@post
            lastDiedNoticeAt = now
            DownloadToasts.showLong(
                DownloadToastKind.QUEUE_CONSUMER_DIED,
                appContext.getString(R.string.download_queue_stopped_paused),
            )
        }
    }

    /**
     * 主循环。在 IO 线程协程内运行。
     */
    private suspend fun runMainLoop() {
        Timber.tag(TAG).i("[QUEUE-CONSUMER] main loop start")
        while (true) {
            if (paused) {
                tickle.receive() // 阻塞直到 resume() 触发 tickle
                continue
            }
            // 网络闸门只守「自动启动」。用户在下载管理里点过继续（[userForced]）属于
            // 用户触发，忽略网络状态 —— 哪怕当前无网络也放行，下不动是用户自己的选择。
            val gateOpen = userForced || DownloadLimitTypeUtil.autoStartAllowed()
            // 运行中切换「下载方式」不会触发任何回调，这里是唯一会重新评估闸门的地方：
            // 每轮把结果发布出去，按钮方向最迟一个 NETWORK_GATE_SLEEP_MS 就跟上真实状态。
            refreshRunning(gateOpen)
            if (!gateOpen) {
                Timber.tag(TAG).i("[QUEUE-CONSUMER] auto-start gated, holding (userForced=false)")
                withTimeoutOrNull(NETWORK_GATE_SLEEP_MS) { tickle.receive() }
                continue
            }

            try {
                settleCompleted()
                val didAdd = fillSlots()
                // 只在真加了 P 时才 trigger pump —— 状态事件与兜底轮询唤醒后
                // 没有新增 page 时直接跳过，避免重复扫描整个 content 并触发 pump。
                // 进度数值更新只走 UI，不会逐个进度点唤醒队列。
                //
                // triggerPump() 而不是 startAll()：startAll 会对 content 每条跑
                // resurrectIfStranded，对刚 setState(DOWNLOADING) 但 handles.put 还在
                // Schedulers.io→mainThread 异步队列里的 in-flight item 误判 stranded
                // → 翻 INIT + nonius=0 → pump 又再 dispatch 一次（双 chain 抢同
                // stage / UI 进度闪烁回弹）。
                if (didAdd) {
                    runCatching { Manager.get().triggerPump() }
                        .onFailure { Timber.tag(TAG).w(it, "[QUEUE-CONSUMER] triggerPump failed") }
                }
            } catch (t: kotlinx.coroutines.CancellationException) {
                throw t
            } catch (t: Throwable) {
                // 主循环最外层兜底：单轮异常不能让 consumer 死掉
                Timber.tag(TAG).e(t, "[QUEUE-CONSUMER] tick threw")
            } finally {
                preparingRowState.value = false
            }

            queueNeedsManagerEvents = inFlight.isNotEmpty()

            // inflight 空且没有 PENDING 了：纯空闲态，停下来等下一次 tickle（不再忙等）
            if (inFlight.isEmpty()) {
                // illust/ugoira 在飞任务全部结束后，才恢复残留的 DOWNLOADING。
                // dao.updateStatus 的失败可能留下幽灵行，所以收口后检查一次。
                // 动图由独立 worker 管理，不在 inFlight 里；运行中不能重置为 PENDING。
                // worker finally 会 tickle，届时再执行恢复。
                if (idleRecoveryPending && ugoiraInFlightRowIds.isEmpty()) {
                    val recovered = runCatching { dao.resurrectInProgress() }
                        .onFailure { Timber.tag(TAG).w(it, "[QUEUE-CONSUMER] idle resurrect failed") }
                    if (recovered.isSuccess) idleRecoveryPending = false
                }
                val hasPending = runCatching { dao.countByStatus(QueueStatus.PENDING) > 0 }
                    .onFailure { Timber.tag(TAG).w(it, "[QUEUE-CONSUMER] pending count failed") }
                    .getOrDefault(true) // 查询失败代表状态未知，保留事件唤醒与兜底轮询。
                queueNeedsManagerEvents = hasPending
                // 恢复失败时仍有收尾工作，不能释放本批手动放行或进入无限等待。
                // 运行中的动图由 worker finally 唤醒；等待它时不做周期性空转。
                val recoveryNeedsRetry = idleRecoveryPending && ugoiraInFlightRowIds.isEmpty()
                if (!hasPending && !recoveryNeedsRetry) {
                    // ugoira 行在 DB 里是 DOWNLOADING、也不在 inFlight，得单独确认没在飞
                    if (ugoiraInFlightRowIds.isEmpty()) {
                        maybeToastBatchSummary()
                        // 队列真正跑空 → 这次「用户手动放行」的使命结束，收回 override，
                        // 否则一次强制恢复会把网络限制永久放宽到后续所有自动入列。
                        // 必须连 ugoira 也跑空：批次末尾的 ugoira 失败会回退 PENDING 重试，
                        // 提前收回会让它卡在闸门上。worker 收尾会 tickle，这里会再走一遍。
                        userForced = false
                        // 放行收回 → 队列可能重新落回闸门后，按钮方向要跟着变。
                        refreshRunning()
                    }
                    Timber.tag(TAG).i("[QUEUE-CONSUMER] idle, awaiting next tickle")
                    tickle.receive()
                    continue
                }
            }

            // 有 inflight 在跑：等下一个事件（content 变化 / tickle）或 polling 兜底
            withTimeoutOrNull(POLL_INTERVAL_MS) { tickle.receive() }
        }
    }

    /**
     * 扫一遍 [inFlight] 看哪些 illust 已经全部 P 都 settle 了：
     *   - 该 illust 已无待派发的页（[InFlightIllust.pendingPages] 为空）
     *   - 当前 Manager.content 内对应该 illust 的 page 全是 FAILED（其他状态都 settle 完）
     *
     * 然后据此标 SUCCESS / FAILED / 触发重试。同时做停滞检测，避免下载内核卡死时
     * 永远不出来。
     */
    private suspend fun settleCompleted() {
        if (inFlight.isEmpty()) return

        val snapshot = snapshotManagerContent()
        val byIllust: Map<Long, List<DownloadItem>> = snapshot.groupBy { it.illust?.id ?: -1L }

        val now = System.currentTimeMillis()
        val toFinalize = mutableListOf<Pair<InFlightIllust, FinalizeKind>>()

        val iter = inFlight.entries.iterator()
        while (iter.hasNext()) {
            val inf = iter.next().value
            val pages = byIllust[inf.illustId] ?: emptyList()

            // 停滞检测：以 (uuid:state:nonius:已落字节) 列表为签名。
            // 字节数走 durableBytes（stage 文件真实长度），不依赖主线程有没有把进度回调
            // 跑完 —— 否则主线程一忙，明明在动的下载也会被判成"签名没变" → 误报停滞。
            // nonius 不能省：join 共享图片加载（ImageLoaderV3.awaitExistingFile）期间只有
            // 百分比在动，.part 还没开写、currentSize 恒为 0，只看字节会把慢速原图误判停滞。
            // 只有 DOWNLOADING 页有写方在推 .part；其余状态字节不会变，state 已在签名里。
            // 这里每次 progress 都会跑一遍，不对几十上百个残留 FAILED/INIT 页逐个 stat。
            val signature = pages.joinToString("|") {
                val bytes = if (it.state == DownloadItem.DownloadState.DOWNLOADING) durableBytes(it) else 0L
                it.uuid + ":" + it.state + ":" + it.nonius + ":" + bytes
            }
            if (signature != inf.lastSignature) {
                inf.lastSignature = signature
                inf.lastChangeAt = now
            } else if (now - inf.lastChangeAt > STALL_TIMEOUT_MS) {
                Timber.tag(TAG).w(
                    "[QUEUE-CONSUMER] stall detected illust=${inf.illustId} " +
                        "remaining=${pages.size} totalPages=${inf.totalPages} → finalize as failed"
                )
                toFinalize += inf to FinalizeKind.STALLED
                iter.remove()
                continue
            }

            // 还有页没派发出去 —— 后面 fillSlots 会继续推进，这里先跳过
            if (inf.pendingPages.isNotEmpty()) continue

            if (pages.isEmpty()) {
                // 所有 P 都成功被 remove 了
                toFinalize += inf to FinalizeKind.SUCCESS
                iter.remove()
                continue
            }

            // 只有"每一页都确定 FAILED"才算整条失败。
            //
            // 不能反过来判"没有未完成的就算失败"：一页下载成功后 state 立刻置 SUCCESS，
            // 但它从 Manager.content 移除是投递到主线程的异步动作，主线程一忙就晚几十到
            // 几百毫秒。这段窗口里快照看到的 SUCCESS 页既不是 INIT/DOWNLOADING/PAUSED，
            // 就会让整条被误判成失败 → 行回退 PENDING → 重拉重派 → 同一页被反复下载。
            // SUCCESS 页只是"还没被摘掉"，必须继续等它 remove。
            if (!allPagesFailed(pages.map { it.state })) continue

            toFinalize += inf to FinalizeKind.FAILED
            iter.remove()
        }

        if (toFinalize.isEmpty()) return

        preparingRowState.value = true
        for ((inf, kind) in toFinalize) {
            // 复用顶部的 snapshot：每个 illust 的 page 集合互不影响，clearOne illust A
            // 不会改 illust B 的 byIllust[B.id] 视图。省掉每个 finalize 分支再各自
            // snapshotManagerContent() 的同步开销。
            val remainingForThis = byIllust[inf.illustId] ?: emptyList()
            when (kind) {
                FinalizeKind.SUCCESS -> {
                    retryStates.remove(inf.queueRowId) // 进度看门狗状态随行终结
                    val updated = runCatching {
                        dao.markSuccess(
                            inf.queueRowId,
                            finishedAt = System.currentTimeMillis()
                        )
                    }.onFailure {
                        // 关键 DB 失败必须 ERROR 级 —— 这条行会卡 DOWNLOADING，幸好
                        // [runMainLoop] idle 路径里有 resurrectInProgress 兜底。
                        Timber.tag(TAG).e(it, "[QUEUE-CONSUMER] mark SUCCESS failed id=${inf.queueRowId}")
                    }.getOrDefault(0)
                    // 只有行还真实存在（没被「清空全部」删掉）才计入批量汇总，
                    // 否则清空后队列跑空会弹一条幽灵「批量下载完成」。
                    if (updated > 0) batchSuccessCount.incrementAndGet()
                    queueListInvalidations.tryEmit(Unit)
                    Timber.tag(TAG).i(
                        "[QUEUE-CONSUMER] illust=${inf.illustId} SUCCESS (db=${if (updated > 0) "ok" else "miss"})"
                    )
                }

                FinalizeKind.FAILED, FinalizeKind.STALLED -> {
                    // —— 断点续传的进度看门狗 ——
                    // 有了续传，每次尝试只把字节前沿往前推、不再从头来。所以「重试上限」的
                    // 语义从"总尝试次数"改成"连续无进展次数"：本轮若比历史最好进度更前，就
                    // 把重试计数清零，让抖动线路（十几 M 的图断了几十次）只要每次都往前挪
                    // 就能一直续下去，而不是 MAX_RETRY 次后放弃。ABSOLUTE_MAX_RETRY 是防
                    // 病态无限循环（每次只吐 1 字节又断）的硬顶。
                    val st = retryStates.getOrPut(inf.queueRowId) { RetryState() }
                    st.attempts++
                    val score = progressScore(inf, remainingForThis)
                    val madeProgress = score > st.bestScore
                    if (madeProgress) st.bestScore = score
                    val hardCapHit = st.attempts >= ABSOLUTE_MAX_RETRY
                    val canRetry = !hardCapHit && (madeProgress || inf.retryCountAtPull + 1 < MAX_RETRY)
                    if (canRetry) {
                        // 标回 PENDING —— 失败的 page 留在 Manager.content 里让下一轮 fillSlots
                        // 走 retry path（FAILED→INIT 后继续跑）。STALLED 例外：先把"卡住"的
                        // page 强制 clearOne 让下一轮干净启动。
                        if (kind == FinalizeKind.STALLED) {
                            for (p in remainingForThis) {
                                runCatching { Manager.get().clearOne(p.uuid) }
                                    .onFailure { Timber.tag(TAG).w(it, "clearOne stalled p=${p.uuid}") }
                            }
                        }
                        // 有进展 → 清零重试计数（下次从 0 起算），seq 不动：这一轮字节前沿
                        //   在往前推，优先把同一张图续完，不浪费已下好的部分。
                        // 无进展 → 重试计数 +1 逼近 MAX_RETRY，并把 seq 推到队尾：否则下一轮
                        //   nextByStatus 按 seq 升序立刻又拿到这一行，后面的作品一直轮不到。
                        if (madeProgress) {
                            runCatching { dao.resetRetry(inf.queueRowId) }
                                .onFailure { Timber.tag(TAG).e(it, "[QUEUE-CONSUMER] resetRetry failed id=${inf.queueRowId}") }
                            runCatching {
                                dao.updateStatus(
                                    inf.queueRowId,
                                    QueueStatus.PENDING,
                                    err = if (kind == FinalizeKind.STALLED) "stalled" else null
                                )
                            }.onFailure {
                                Timber.tag(TAG).e(it, "[QUEUE-CONSUMER] mark PENDING failed id=${inf.queueRowId}")
                            }
                        } else {
                            val tail = (runCatching { dao.maxSeq() }.getOrNull() ?: 0L) + 1
                            runCatching {
                                dao.retryPending(
                                    inf.queueRowId,
                                    if (kind == FinalizeKind.STALLED) "stalled" else null,
                                    tail,
                                )
                            }.onFailure {
                                Timber.tag(TAG).e(it, "[QUEUE-CONSUMER] retryPending failed id=${inf.queueRowId}")
                            }
                        }
                        queueListInvalidations.tryEmit(Unit)
                        Timber.tag(TAG).i(
                            "[QUEUE-CONSUMER] illust=${inf.illustId} retry kind=$kind " +
                                "progress=$madeProgress attempts=${st.attempts} score=$score"
                        )
                    } else {
                        retryStates.remove(inf.queueRowId)
                        // 终态失败：把残留的 FAILED P 从 content 清掉，免得长期下载活动后
                        // "下载中" tab 堆一堆 FAILED 行 / Manager.startAll 又把它们翻 INIT。
                        for (p in remainingForThis) {
                            runCatching { Manager.get().clearOne(p.uuid) }
                                .onFailure { Timber.tag(TAG).w(it, "clearOne terminal-fail p=${p.uuid}") }
                        }
                        val updated = runCatching {
                            dao.updateStatus(
                                inf.queueRowId,
                                QueueStatus.FAILED,
                                err = if (kind == FinalizeKind.STALLED) "stalled" else "all pages failed",
                                finishedAt = System.currentTimeMillis(),
                            )
                        }.onFailure {
                            Timber.tag(TAG).e(it, "[QUEUE-CONSUMER] mark FAILED failed id=${inf.queueRowId}")
                        }.getOrDefault(0)
                        // 同 SUCCESS 分支：行已被清空时不计入汇总
                        if (updated > 0) batchFailedCount.incrementAndGet()
                        queueListInvalidations.tryEmit(Unit)
                        Timber.tag(TAG).w(
                            "[QUEUE-CONSUMER] illust=${inf.illustId} permanently FAILED kind=$kind"
                        )
                    }
                }
            }
        }
    }

    private enum class FinalizeKind { SUCCESS, FAILED, STALLED }

    /**
     * 按 maxConc 补 P 进 Manager.content：
     *   - 优先填现有 inflight illust 还没派发出去的页（[InFlightIllust.pendingPages]）
     *   - 都填满了再 pull 下一条 PENDING（排除已在 inflight 的）
     *
     * 每轮迭代实时重算 footprint —— addTask 之后 [Manager.content] 已经同步变长，
     * 拿最新 snapshot 重算最稳妥。
     *
     * @return 本轮是否真的把至少一个 P 添进了 [Manager.content]。给主循环判断
     *         "需不需要调 startAll 触发 pump" 用，避免空转的 startAll 风暴。
     */
    private suspend fun fillSlots(): Boolean {
        val maxConcRaw = runCatching { Shaft.sSettings.getMaxConcurrentDownloads() }.getOrDefault(1)
        val maxConc = DownloadConcurrencyPolicy.effectiveConcurrency(maxConcRaw, currentTierProvider())

        // 防御性迭代上限。正常 budget = maxConc 次"添加"+ 至多 maxConc 次"拉行"
        // = 2*maxConc；+8 给 retry path 偶发返回 false 重拉的余量。命中说明上面
        // 的逻辑出 bug 了，超出就停 + 警告，等下一 tick。
        var didAdd = false
        var safety = maxConc * 2 + 8

        while (safety-- > 0) {
            if ((!userForced && !DownloadLimitTypeUtil.autoStartAllowed()) || paused) return didAdd

            val snapshot = snapshotManagerContent()
            val illustActive = snapshot.count {
                !it.isPaused && (
                    it.state == DownloadItem.DownloadState.INIT ||
                        it.state == DownloadItem.DownloadState.DOWNLOADING
                    )
            }
            // ugoira 跟 illust 共享 maxConc 槽位 —— 用户视角"最大并行数"包含所有
            // 正在跑的活儿（illust page + ugoira），不区分类型。否则 maxConc=3 时
            // 用户实际看到 3 illust + 1 ugoira = 4 条在跑，违反"设置=上限"的直觉。
            // ugoira 内部的 encode 步骤靠 [ugoiraEncodeSem] 串行，meta/download/extract
            // 可以 maxConc 条同时跑，pipeline 满负荷。
            val ugoiraExcl = synchronized(ugoiraInFlightRowIds) {
                ArrayList(ugoiraInFlightRowIds)
            }
            val activeFootprint = illustActive + ugoiraExcl.size
            if (activeFootprint >= maxConc) return didAdd

            // 1) 现有 inflight illust 还有待派发的 P → 添一个
            val infNeedingPage = inFlight.values.firstOrNull { it.pendingPages.isNotEmpty() }
            if (infNeedingPage != null) {
                val i = infNeedingPage.pendingPages.removeFirst()
                val ok = runCatching {
                    val di = DownloadItem(infNeedingPage.bean, i)
                    di.url = IllustDownload.getUrl(
                        infNeedingPage.bean,
                        i,
                        IllustDownload.defaultImageResolution()
                    )
                    di.showUrl = IllustDownload.getShowUrl(infNeedingPage.bean, i)
                    di.isSilent = true // 批量 page 不逐条弹 Toast，跑空时统一弹汇总（issue #950）
                    Manager.get().addTask(di)
                }.onFailure {
                    Timber.tag(TAG).w(
                        it,
                        "[QUEUE-CONSUMER] addTask failed illust=${infNeedingPage.illustId} page=$i"
                    )
                }.isSuccess
                if (ok) didAdd = true
                continue
            }

            // 2) inflight 都满了 P，拉下一条 PENDING。
            //    excludeIds = illust inflight + ugoira inflight。
            val excludeIds = if (inFlight.isEmpty() && ugoiraExcl.isEmpty()) {
                emptyList()
            } else {
                ArrayList<Long>(inFlight.size + ugoiraExcl.size).apply {
                    addAll(inFlight.keys)
                    addAll(ugoiraExcl)
                }
            }
            val row = runCatching {
                if (excludeIds.isEmpty()) {
                    dao.nextByStatus(QueueStatus.PENDING)
                } else {
                    dao.nextByStatusExcluding(QueueStatus.PENDING, excludeIds)
                }
            }.getOrNull() ?: return didAdd // 没有更多 PENDING 可拉

            // pullRowToInFlight 返回 false 时该行已就地 SUCCESS / FAILED / PENDING 处理；
            // 下一轮 while 自然继续尝试。retry path 进 inflight 后 footprint 会被
            // existing pages 顶起，下一轮 footprint 检查就 break。
            preparingRowState.value = true
            pullRowToInFlight(row)
        }
        if (safety <= 0) {
            Timber.tag(TAG).w("[QUEUE-CONSUMER] fillSlots safety exhausted (maxConc=$maxConc)")
        }
        return didAdd
    }

    /**
     * 把 [row] 转成 inflight 入口；对 GIF / API 解析失败 / 已在 content 的 retry path
     * 各自处理。返回 true 表示成功放入 inflight，false 表示这条已就地处理（GIF skip /
     * 错误已记账），调用方应该 continue 拉下一条。
     */
    private suspend fun pullRowToInFlight(row: DownloadQueueEntity): Boolean {
        val bean = try {
            resolveIllust(row)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "[QUEUE-CONSUMER] resolveBean failed illust=${row.illustId}")
            if (row.retryCount + 1 < MAX_RETRY) {
                // 解析失败也把行挪到队尾：不然解析不出来的这一条会一直占着队首，
                // 后面的作品全被它挡住。
                val tail = (runCatching { dao.maxSeq() }.getOrNull() ?: 0L) + 1
                runCatching { dao.retryPending(row.id, e.message, tail) }
                delay(SOFT_ERROR_BACKOFF_MS)
            } else {
                runCatching {
                    dao.updateStatus(
                        row.id,
                        QueueStatus.FAILED,
                        err = e.message,
                        finishedAt = System.currentTimeMillis()
                    )
                }
            }
            queueListInvalidations.tryEmit(Unit)
            return false
        }

        if (bean.isGif()) {
            // ugoira 走独立管线（getGifPackage → zip → 解压 → encodeGif → 写用户目录），
            // 不进 Manager.content 的页级并发模型 —— [downloadUgoira] 用单独的
            // [ugoiraScope] 串行跑，跟 illust 并发互不挤占。
            //
            // 标 DOWNLOADING 后立刻 launch 一个 background job：主循环不被阻塞，
            // 继续 pull 别的 illust。job 自己写终态（SUCCESS / FAILED / bumpRetry）。
            //
            // dispatchUgoira 同时维护 ugoiraInFlightRowIds，避免主循环把同一行重复
            // launch。row.id 必然唯一（PRIMARY KEY），用作幂等 key。
            //
            // 剩余空间（pixez#1361）：插画页进 Manager 时逐页查（aria2 转发的不查），动图不进
            // Manager，只能在这里拦。此刻行还是 PENDING，直接返回即原样留在队列里。先同步
            // pause() —— fillSlots 下一轮顶部就停手，不会趁主线程那次暂停还没落地把同一行再拉一遍。
            if (!StorageSpaceGuard.hasRoomForDownload(appContext)) {
                pause()
                StorageSpaceGuard.pauseDownloadsForLowStorage(appContext)
                return false
            }
            dispatchUgoira(row, bean)
            return false
        }

        val pageCount = if (bean.page_count <= 0) 1 else bean.page_count

        // 标 DOWNLOADING（入 inflight 之前 —— 这样 nextByStatusExcluding 排除生效）
        runCatching { dao.updateStatus(row.id, QueueStatus.DOWNLOADING) }
        queueListInvalidations.tryEmit(Unit)

        // Retry path 检测：Manager.content 里残留这个 illust 的 P
        // （来源：上轮 bumpRetry → PENDING；或冷启动 Manager.restore 带回的）
        val target = row.illustId
        val existing = snapshotManagerContent().filter { it.illust?.id == target }

        if (existing.isNotEmpty()) {
            // 把所有非 INIT 状态翻 INIT，让 pumpAvailableSlots 重新挑选：
            //   - FAILED：上轮真失败的 P
            //   - DOWNLOADING：**冷启动 Manager.restore 带回的 stranded 状态**——
            //     原传输句柄已随进程消失，pump 又把 DOWNLOADING 算进 activeCount
            //     但 getFirstReady 只挑 INIT，不翻就永远占着槽位卡死整队
            //   - PAUSED：之前用户手动暂停过，现在重新接管要抹掉
            // SUCCESS 不会出现（complete 时已 content.remove）；INIT 已经 ready，跳过。
            //
            // 直接改 DownloadItem 字段不走 synchronized：跟 Manager.startAll 内部循环
            // 同源做法（state 是 volatile-style 单值，顺序不强）；只在 IO 线程做。
            for (p in existing) {
                // 真在跑的 page（handles 里有 uuid）跳过 —— 否则把状态翻 INIT 会让
                // 下一轮 pumpAvailableSlots 再 dispatch 一条传输，跟原 chain 抢同一个
                // stage 文件 + targetUri（实测出过同 uuid 两次 read-start）。
                // 冷启动 stranded DOWNLOADING 的句柄已随进程消失，不会被这条 continue 误伤。
                if (Manager.get().isRunningHandle(p.uuid)) continue
                val s = p.state
                if (s == DownloadItem.DownloadState.FAILED ||
                    s == DownloadItem.DownloadState.DOWNLOADING ||
                    s == DownloadItem.DownloadState.PAUSED
                ) {
                    p.setState(DownloadItem.DownloadState.INIT)
                }
                if (p.isPaused) p.setPaused(false)
            }
            ManagerReactive.invalidate()
        }

        // 按 page index 精确算出"还缺哪几页"：缺的补上，已下好的不再重派。
        //   - presentIdx：content 里已经在的页（本轮由它们继续跑，不重复登记）
        //   - doneByThisRow：本行入队（createdAt）之后落盘、且文件确实还能打开的页 → 跳过。
        //     只认入队之后的记录：入队前就有的旧文件要交给 Manager.downloadOne 按覆盖策略
        //     处理 —— Rename / Replace 的用户重新批量下载就是要新落一份，不能被旧记录短路。
        //     探测会验一次 fd，用户在文件管理器里删掉图之后仍会正常重下；判不准时返回
        //     空集（照常下载），宁可多下一次也不错误跳过。
        val presentIdx = existing.map { it.index }.toSet()
        val doneByThisRow = RecordedPageProbe.usablePagesSince(appContext, target, row.createdAt)
        val pendingPages = pagesToDispatch(pageCount, presentIdx, doneByThisRow)

        idleRecoveryPending = true
        inFlight[row.id] = InFlightIllust(
            queueRowId = row.id,
            illustId = row.illustId,
            bean = bean,
            totalPages = pageCount,
            pendingPages = pendingPages,
            retryCountAtPull = row.retryCount,
        )
        Timber.tag(TAG).i(
            "[QUEUE-CONSUMER] TAKE id=${row.id} illustId=${row.illustId} " +
                "pageCount=$pageCount existing=${existing.size} " +
                "pending=${pendingPages.size} retry=${row.retryCount}"
        )
        // 只在"本行一页都还没处理过"时导出简介 —— 这是真正首次拉入。任何一页已由本行
        // 落盘、或 content 里已有残留 P，都说明这条作品之前处理过，再导一次在 Rename
        // 策略下会多出一份 `xxx (1).txt`。
        if (pendingPages.size == pageCount) IllustCaptionExporter.export(bean)
        return true
    }

    // [promptResumeOnFirstActivity] / [showResumePrompt] 已移到 QueueColdStartPrompt.kt

    // —— 公共 API（被 Fragment / 其他 enqueue 入口调用） ——

    fun notifyNewItems() {
        // 泵可能已经异常终止（见 onLoopFinished）—— 有新的入队就得把它拉起来，
        // 否则这次 tickle 有去无回。
        ensureRunning()
        tickle.trySend(Unit)
    }
    fun pause() {
        paused = true
        _pausedFlow.value = true
        // 用户主动暂停 → 收回手动放行
        userForced = false
        refreshRunning()
        // 联动：illust 走 Manager.stopAll() 立刻停 disposables；ugoira 这边等价做法
        // 是 cancel 已派出去的 worker —— 否则一条 50MB zip + ~1s 编码会跑完才理睬
        // 用户的暂停意图。worker 的 catch CancellationException 会把行翻回 PENDING，
        // resume 时主循环重新 pull。
        cancelOngoingUgoiraWorkers()
        Timber.tag(TAG).i("[QUEUE-CONSUMER] pause() called")
    }
    fun resume() {
        paused = false
        _pausedFlow.value = false
        refreshRunning()
        // 泵异常终止时 onLoopFinished 会把队列置暂停并弹提示，用户点「继续」就是要它接着
        // 跑 —— 先把泵拉起来，再唤醒。
        ensureRunning()
        val sent = tickle.trySend(Unit).isSuccess
        Timber.tag(TAG).i("[QUEUE-CONSUMER] resume() called, tickle.trySend=$sent")
    }

    /**
     * 用户在「下载管理」里主动点继续 / 重试失败 —— 用户触发的操作忽略网络状态。
     *
     * 与自动路径的 [resume] 刻意分开：自动路径受网络闸门约束，用户触发的路径不受 ——
     * 哪怕当前无网络、哪怕设置是"仅 Wi-Fi"或"不自动下载"，用户点了就执行。
     * 放行只在本次批次内有效 —— [pause] 或队列跑空即收回，见 [userForced]。
     */
    fun resumeByUser() {
        userForced = true
        Timber.tag(TAG).i("[QUEUE-CONSUMER] resumeByUser() — 用户触发，忽略网络状态，本次不走自动闸门")
        resume()
    }

    fun isPaused(): Boolean = paused

    /**
     * 网络恢复到「可自动下载」的状态（自动闸门重新打开）时由 NetWorkStateReceiver 调用：
     * 唤醒可能正卡在闸门 [NETWORK_GATE_SLEEP_MS] 轮询里的主循环，让等待中的队列行立刻重新评估。
     *
     * 只发 tickle、不动 [paused] —— 用户主动暂停的不该被网络变化恢复；是否真的开始下载
     * 仍由主循环里的自动闸门决定。
     */
    fun onNetworkGateOpened() {
        refreshRunning()
        ensureRunning()
        val sent = tickle.trySend(Unit).isSuccess
        Timber.tag(TAG).i("[QUEUE-CONSUMER] onNetworkGateOpened, tickle.trySend=$sent")
    }

    /**
     * 「仅 Wi-Fi」离开 Wi-Fi（自动闸门关上）时由 NetWorkStateReceiver 调用：收回 [userForced]。
     *
     * 用户的手动放行只针对点击那一刻的网络。不收回的话，Manager 那边刚 parkForNetwork
     * 退回等待态，这边主循环仍按放行继续 settle / 拉行 / triggerPump —— 停滞检测 90s 后
     * 重拉一次就会把整批在蜂窝上重新跑起来。不动 [paused]：网络回来后照常自动接续。
     */
    fun onNetworkGateClosed() {
        userForced = false
        refreshRunning()
        Timber.tag(TAG).i("[QUEUE-CONSUMER] onNetworkGateClosed, userForced revoked")
    }

    /**
     * 给"清空全部"用：取消所有正在跑 / 等 Semaphore 的 ugoira worker。row 已经在
     * 调用方 `dao.deleteAll()` 删掉，worker 的 cancellation cleanup 会尝试把行翻
     * PENDING 但 row 不存在，dao 静默 no-op，不会异常。
     */
    @Synchronized
    fun cancelOngoingUgoiraWorkers() {
        ugoiraScope.coroutineContext.cancelChildren()
    }

    // —— ugoira 派发 ——

    /**
     * 把 ugoira [row] 派给 [ugoiraScope] 跑。**不阻塞 [loopJob]**，主循环继续 pull
     * 别的 illust。
     *
     * 状态机（与 illust 路径独立）：
     *   - 派出去：[ugoiraInFlightRowIds] 加 row.id（fillSlots 排它），status 仍是 PENDING
     *   - worker 拿 [ugoiraSem] 后才翻 DOWNLOADING（UI 上只有真正在跑的那条显示
     *     DOWNLOADING；其余 ugoira 行排队期间是 PENDING，不会出现"100 条同时
     *     DOWNLOADING 但只有 1 条在动"的假象）
     *   - 完成：SUCCESS / 失败重试 PENDING (bumpRetry) / 终态 FAILED
     *   - 完成回调：移除 [ugoiraInFlightRowIds]，tryEmit 列表脏标，trySend tickle
     *     让主循环立刻再 pull 下一行（不必等 POLL_INTERVAL_MS）
     */
    @VisibleForTesting
    @Synchronized
    internal fun dispatchUgoira(row: DownloadQueueEntity, bean: Illust) {
        // 解析作品详情期间可能从通知栏暂停。检查和登记必须与 cancelChildren 互斥。
        if (paused) return
        if (!ugoiraInFlightRowIds.add(row.id)) {
            Timber.tag(TAG).w("[QUEUE-CONSUMER] ugoira already dispatched row=${row.id}")
            return
        }
        idleRecoveryPending = true
        // 一进派发就 push 到 ugoiraInFlightFlow，UI 能立刻看到 QUEUED 行
        setUgoiraPhase(row.id, bean, UgoiraPhase.QUEUED)
        queueListInvalidations.tryEmit(Unit)
        Timber.tag(TAG).i("[QUEUE-CONSUMER] ugoira queued illust=${row.illustId} row=${row.id}")

        ugoiraScope.launch {
            try {
                // 不再外层 withPermit —— ENCODE 步骤的串行已经下放到 [downloadUgoira]
                // 内部，meta/download/extract 三步可以 maxConc 条同时跑。
                runCatching { dao.updateStatus(row.id, QueueStatus.DOWNLOADING) }
                queueListInvalidations.tryEmit(Unit)
                Timber.tag(TAG).i("[QUEUE-CONSUMER] ugoira start illust=${row.illustId}")
                downloadUgoira(bean, ugoiraEncodeSem) { phase ->
                    setUgoiraPhase(row.id, bean, phase)
                }
                val updated = runCatching {
                    dao.markSuccess(
                        row.id,
                        finishedAt = System.currentTimeMillis()
                    )
                }.getOrDefault(0)
                // 行已被「清空全部」删掉（deleteAll 赛跑赢了 encode）时不计入批量汇总
                if (updated > 0) batchSuccessCount.incrementAndGet()
                Timber.tag(TAG).i("[QUEUE-CONSUMER] ugoira success illust=${row.illustId}")
            } catch (cancellation: kotlinx.coroutines.CancellationException) {
                // pause / clearAll 路径：把行翻回 PENDING，让 resume 时主循环再 pull。
                // clearAll 已 deleteAll，updateStatus 命中不存在的 id，Room 静默 no-op。
                withContext(NonCancellable) {
                    runCatching { dao.updateStatus(row.id, QueueStatus.PENDING) }
                }
                throw cancellation
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "[QUEUE-CONSUMER] ugoira failed illust=${row.illustId}")
                if (row.retryCount + 1 < MAX_RETRY) {
                    // 同 illust 路径：无进展的失败把行挪到队尾，不占着队首反复重试。
                    val tail = (runCatching { dao.maxSeq() }.getOrNull() ?: 0L) + 1
                    runCatching { dao.retryPending(row.id, e.message, tail) }
                } else {
                    val updated = runCatching {
                        dao.updateStatus(
                            row.id,
                            QueueStatus.FAILED,
                            err = e.message,
                            finishedAt = System.currentTimeMillis()
                        )
                    }.getOrDefault(0)
                    if (updated > 0) batchFailedCount.incrementAndGet()
                }
            }
        }.invokeOnCompletion {
            // 首次调度前就被暂停时协程体不会执行，仍要释放并发槽、通知和唤醒锁。
            clearUgoiraDetail(row.id)
            ugoiraInFlightRowIds.remove(row.id)
            queueListInvalidations.tryEmit(Unit)
            tickle.trySend(Unit)
        }
    }

    // [snapshotManagerContent] / [resolveIllust] 已移到 QueueConsumerHelpers.kt

    private companion object {
        private const val TAG = "QueueDownloadManager"

        // —— 调度参数 ——

        /**
         * 「连续无进展」的最大重试次数（对应 download_queue.retryCount）。有断点续传后，
         * 只要一次尝试推进了字节前沿就会 [DownloadQueueDao.resetRetry] 清零，所以这个上限
         * 只在**完全下不动**（404 / 一直 0 字节）时才生效 —— 快速失败一条真下不了的。
         */
        private const val MAX_RETRY = 3

        /**
         * 绝对重试硬顶：防止病态场景（服务器每次只吐几字节又断，进度看门狗永远判"有进展"）
         * 把一条 illust 无限重试下去。正常抖动线路远到不了这个数就续完了。
         */
        private const val ABSOLUTE_MAX_RETRY = 50

        /**
         * 进度评分单位：完成一个 page 记 1 个单位（1TB，远超任何单文件字节数），page 内
         * 已下字节直接累加。这样「某页下完被移出 content」也稳稳算作前进（page 项占主导），
         * 单页 illust 的续传前沿推进也能被识别。见 [progressScore]。
         */
        private const val PAGE_SCORE_UNIT = 1_000_000_000_000L

        /** 孤儿 stage 文件（.part / .part.meta）的最大存活期，冷启动扫一次回收，见 [StageStore.sweepOrphans]。 */
        private const val STAGE_MAX_AGE_MS = 48L * 60 * 60 * 1000

        /** 主循环兜底 polling：即使 ticker 没动，也每隔一段时间复查一次 */
        private const val POLL_INTERVAL_MS = 800L

        /** 自动闸门关闭（且用户未手动放行）时挂起的 sleep 周期 */
        private const val NETWORK_GATE_SLEEP_MS = 30_000L

        /** 一条 inflight illust 持续无任何 P 状态变化的"停滞"上限；超过则强制按失败收口 */
        private const val STALL_TIMEOUT_MS = 90_000L

        /** resolveIllust 失败 / addTask 异常等"软错误"后的退避 */
        private const val SOFT_ERROR_BACKOFF_MS = 1500L

        /** 泵死提示的防抖窗口：短时间内反复死（用户连点继续）只弹一次。 */
        private const val DIED_NOTICE_DEBOUNCE_MS = 2_000L
    }
}
