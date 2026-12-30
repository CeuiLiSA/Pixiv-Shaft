package ceui.pixiv.ui.download

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.activities.VActivity
import ceui.lisa.core.Container
import ceui.lisa.core.DownloadItem
import ceui.lisa.core.JavaAsync
import ceui.lisa.core.Manager
import ceui.lisa.core.ManagerReactive
import ceui.lisa.core.PageData
import ceui.lisa.download.FileSizeUtil
import ceui.pixiv.api.model.Illust
import ceui.lisa.utils.GlideUtil
import ceui.lisa.utils.Params
import ceui.pixiv.db.DbCallTracker
import ceui.pixiv.db.queue.DownloadQueueDao
import ceui.pixiv.ui.bulk.UgoiraInFlight
import ceui.pixiv.ui.bulk.UgoiraPhase
import com.bumptech.glide.Glide
import com.hjq.toast.Toaster
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import timber.log.Timber
import ceui.pixiv.ui.bulk.QueueDownloadManager
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * V3 风格 "正在下载" —— 订阅 [ManagerReactive.contentFlow]。
 *
 * 数据源是 reactive 的：Manager 任何 mutation（addTask / state 翻转 /
 * progress 1% / complete / clearAll / pumpAvailableSlots / ...）后都会
 * `invalidate()`，本 fragment 的 collector 立刻拿到当前 snapshot。
 * 完全替代旧的 1s 轮询 + DOWNLOAD_ING 广播 + tickle channel 三层架构 ——
 * 0 timer、0 broadcast。
 *
 * 并发下载（Settings.maxConcurrentDownloads，默认 1，上限 Settings.MAX_CONCURRENT_DOWNLOADS=16）：
 *   - 任意时刻 DOWNLOADING 数量 ≤ 用户配置的并发数
 *   - 其余可下载的 page 处于 INIT（等待）
 *   - 「不自动下载」入列的项是 PAUSED：没有任何自动唤醒源，只能由用户点播放键 / 「继续」启动
 *     （见 [ceui.lisa.utils.DownloadLimitTypeUtil.enqueueAsPaused]）；等待态（INIT）只属于仅 Wi-Fi 的网络暂缓
 *   - DOWNLOADING 卡：完整不透明 + 蓝色进度条 + 实时大小/百分比
 *   - INIT 卡：半透明 0.55 + 隐藏进度条/大小 + 文字 "等待中…"
 *   - PAUSED 卡：半透明 0.55 + 隐藏进度条/大小 + 文字 "已暂停" + 播放键
 *   - 顶部状态行明确写 "N 正在 · M 等待 · K 已暂停"
 *   - 运行时 invariant：snapshot 里 DOWNLOADING > 配置上限 直接 warn 到日志
 */
@AndroidEntryPoint
class ActiveListV3Fragment : Fragment() {

    /**
     * 注入一次而不是每次 `requireContext()` 去取:清空/重试这类操作跑在 IO 协程里,
     * 阻塞的 DB 调用返回时 Fragment 可能已 detach,再 requireContext 就崩。
     * 实例是应用级的,拿住没有泄漏问题。
     */
    @Inject lateinit var queueDownloadManager: QueueDownloadManager
    @Inject lateinit var imagePageSaver: ceui.pixiv.download.ImagePageSaver
    @Inject lateinit var queueDaoLazy: dagger.Lazy<DownloadQueueDao>

    private val adapter = ActiveAdapterV3()
    private var statusHeader: TextView? = null
    private val queueDao: DownloadQueueDao get() = queueDaoLazy.get()

    /**
     * 1s 采样的整体下载速度（B/s）。0 表示当前没有可观测的字节增量（空闲 / 暂停 / 全失败）。
     *
     * 由 [SpeedSampler] 每 1s 计算一次，driver coroutine 写、status 渲染 collector
     * 读，所以是 [MutableStateFlow] 而不是普通字段 —— [combine] 让"内容变更"和
     * "速度更新"任一发生时 status header 都会刷新。
     */
    private val speedBpsFlow = MutableStateFlow(0L)

    /**
     * 逐条断流秒数（uuid → 已连续无字节进展的秒数），由 [StallSampler] 每
     * [STALL_SAMPLE_INTERVAL_MS] 刷一次。
     *
     * 值 = 断流时长（`now − DownloadItem.lastByteAtMs`）**四舍五入**到整秒；起点是 **IO 线程**
     * 打的时间戳（见该字段），所以主线程忙不忙都不影响这个数。>0 时行内 sizeText 换成
     * 「已断流N/10s」。
     *
     * [MutableStateFlow] 的相等短路 + 下游 combine 的 conflate：主线程忙时中间那几秒可能整帧
     * 被跳过（直接 1 → 3）。**这是允许的 —— 显示允许跳秒，但值不会因为跳过而变小。**
     */
    private val stallSecondsFlow = MutableStateFlow(emptyMap<String, Int>())

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_download_list_v3, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val list = view.findViewById<RecyclerView>(R.id.download_list)
        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = adapter
        // RV 自身高度由父布局固定（fragment 内全屏 match_parent），跟 adapter 内容
        // 多少无关。setHasFixedSize(true) 跳过每次 notifyItem* 重测自身。
        list.setHasFixedSize(true)

        adapter.imagePageSaver = imagePageSaver
        adapter.onCancelItem = { uuid ->
            JavaAsync.appScope.launch(DbCallTracker.pageContextElement(this@ActiveListV3Fragment)) {
                withContext(Dispatchers.IO) {
                    try {
                        Manager.get().clearOne(uuid)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Timber.tag(TAG).w(t, "clearOne failed")
                    }
                }
            }
        }

        // 断流文案「已断流N/10s」的分母：下载 client 的读超时秒数，运行时取、不硬编码。
        adapter.readTimeoutSeconds = downloadReadTimeoutSeconds()

        // 点击 row → VActivity 看一级详情。把整段 currentList 的 Illust 一起
        // 拼 PageData，让用户在详情里能左右滑切到列表里相邻 item（illust 拿
        // DownloadItem.illust，ugoira 拿 UgoiraEntry.bean）。
        adapter.onItemClick = onItemClick@{ snap, all ->
            val ctx = context ?: return@onItemClick
            val clicked: Illust = when (snap) {
                is ActiveSnapshot.IllustEntry -> snap.item.illust ?: run {
                    Toaster.showShort(R.string.dlmgr_queue_open_unavailable)
                    return@onItemClick
                }
                is ActiveSnapshot.UgoiraEntry -> snap.bean
                is ActiveSnapshot.SinglePageEntry -> snap.illust
            }
            val beans = all.mapNotNull { entry ->
                when (entry) {
                    is ActiveSnapshot.IllustEntry -> entry.item.illust
                    is ActiveSnapshot.UgoiraEntry -> entry.bean
                    is ActiveSnapshot.SinglePageEntry -> entry.illust
                }
            }
            val index = beans.indexOfFirst { it.id == clicked.id }.coerceAtLeast(0)
            val pageData = PageData(beans)
            Container.get().addPageToMap(pageData)
            startActivity(Intent(ctx, VActivity::class.java).apply {
                putExtra(Params.POSITION, index)
                putExtra(Params.PAGE_UUID, pageData.uuid)
            })
        }
        // 完全去掉 ItemAnimator —— 试过 sample 节流 + 调 moveDuration 后仍然 choppy，
        // OnePlus / 这套 layout 上 DefaultItemAnimator 的预测式 move 动画就是不健康。
        // 直接 null 化：item 完成 → 瞬间消失；2/3 上滑 → 瞬间 snap；4 进入 → 瞬间显示。
        // 没有动画就没有"被打断的动画"。代价：完成事件不再被视觉庆祝（aria2 / Chrome
        // 下载列表也是这风格，可以接受）。进度条 / 数字 / 速度仍然实时跟手刷新。
        list.itemAnimator = null

        val empty = view.findViewById<View>(R.id.emptyState)
        view.findViewById<TextView>(R.id.emptyTitle).text = getString(R.string.dlmgr_active_empty_title)
        view.findViewById<TextView>(R.id.emptyHint).text = getString(R.string.dlmgr_active_empty_hint)

        // 顶部状态行(占用 btn3 这个空位 button 改为只读 TextView 风格)。
        // singleLine + ellipsize 兜底:btn1/btn2 已经搬去 toolbar menu 让出了大半
        // 横向空间,但极端长度的状态串 (4 counts + 速度) 仍可能挤超宽,直接末尾省略。
        statusHeader = view.findViewById<Button>(R.id.btn3).apply {
            text = "—"
            isEnabled = false
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            // 视觉去按钮化
            setTextColor(Color.parseColor("#7CB668"))
        }

        // btn1 (Resume) / btn2 (Pause) 已合一为 host toolbar 的 action_pause_toggle
        // (见 [DownloadManagerV3Fragment.applyMenuVisibility], pos==1 时可见)。
        // 卡片底部不再渲染这两个按钮 — 给 statusHeader (btn3) 让出宽度,
        // 「正在 N · 等待 M · 暂停 K · 失败 L · 1.2 MB/s」就不会再换行。
        // pause/resume 是 Manager + QueueDownloadManager 全局动作,host 直接调,
        // 不再绕 SharedVM,本 fragment 不需要订阅。
        view.findViewById<Button>(R.id.btn1).visibility = View.GONE
        view.findViewById<Button>(R.id.btn2).visibility = View.GONE
        val btnClear = view.findViewById<Button>(R.id.btn4).apply {
            text = getString(R.string.dlmgr_active_action_clear)
            // 联动：清空 active 同时把批量队列 DB 也清掉，避免用户清完 active 又被
            // 队列消费者重新填回去，看起来"清不掉"。
            //
            // 加确认 dialog：destructive 操作不应一键直行 —— 用户误点损失大。
            setOnClickListener {
                showClearConfirmDialog {
                    val dao = queueDao
                    val qdm = queueDownloadManager
                    JavaAsync.appScope.launch(DbCallTracker.pageContextElement(this@ActiveListV3Fragment)) {
                        val failed = withContext(Dispatchers.IO) {
                            var anyFailed = false
                            try {
                                Manager.get().clearAll()
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                anyFailed = true
                                Timber.tag(TAG).w(t, "clearAll failed")
                            }
                            // 跟 QueueListV3Fragment 一致：同步取消 ugoira workers，否则
                            // 用户清完仍有 ugoira 正在跑、跑完还往用户图库写 GIF（违反"全清"）
                            try {
                                qdm.cancelOngoingUgoiraWorkers()
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                anyFailed = true
                                Timber.tag(TAG).w(t, "cancelOngoingUgoiraWorkers failed")
                            }
                            try {
                                dao.deleteAll()
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                anyFailed = true
                                Timber.tag(TAG).w(t, "queueDao.deleteAll failed")
                            }
                            qdm.queueListInvalidations.tryEmit(Unit)
                            anyFailed
                        }
                        if (failed) {
                            Toaster.showShort(R.string.clear_bulk_download_cache_failed)
                        }
                    }
                }
            }
        }

        // Reactive: ManagerReactive.contentFlow 在 Manager 任何 mutation 后
        // 自动推一帧（progress / state / add / remove / clearAll 全覆盖）。
        // 0 timer，0 broadcast，纯事件驱动。
        //
        // 没有 ItemAnimator 后不再需要 sample 节流（之前是为了保护动画时间窗口）。
        // conflate() 兜 backpressure：collector 慢的时候上游高频 emit 会被合并成
        // "最后一帧"，不会堆积。combine 上游的 contentFlow 本身就是 replay=1 +
        // DROP_OLDEST 的 SharedFlow，已经天然 conflate；这里再 conflate 一次双保险。
        //
        // flowOn(Default)：snapshot copy + count 计算放后台线程，UI 不挡帧。
        // combine speedBpsFlow / stallSecondsFlow：让"内容变更"和"1s 采样"任一发生时
        // status header 与断流倒数都会刷新。
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                kotlinx.coroutines.flow.combine(
                    ManagerReactive.contentFlow,
                    queueDownloadManager.ugoiraInFlightFlow,
                    speedBpsFlow,
                    stallSecondsFlow,
                    imagePageSaver.states,
                ) { snapshot, ugoiras, speedBps, stalledSeconds, singleStates ->
                    ActiveFrame(snapshot, ugoiras, speedBps, stalledSeconds, singleStates)
                }
                    .conflate()
                    .flowOn(Dispatchers.Default)
                    .collect { frame ->
                        val snapshot = frame.snapshot
                        val ugoiras = frame.ugoiras
                        val speedBps = frame.speedBps
                        val singlePages = frame.singleStates.values.toList()
                        val downloadingCount = snapshot.count { it.state == DownloadItem.DownloadState.DOWNLOADING }
                        val initCount = snapshot.count { it.state == DownloadItem.DownloadState.INIT }
                        val pausedCount = snapshot.count { it.state == DownloadItem.DownloadState.PAUSED }
                        val failedCount = snapshot.count { it.state == DownloadItem.DownloadState.FAILED }
                        val ugoiraCount = ugoiras.size

                        // 运行时不变量：DOWNLOADING 数量永远不应该超过绝对上限（Settings.MAX_CONCURRENT_DOWNLOADS）。
                        // 注意不要拿当前 maxConcurrent 比 —— 用户把并发调小后已经在传的不会立即被掐，
                        // 会自然消化，期间 downloadingCount > 当前设置值是正常现象，不能误报。
                        val maxConcurrentLimit = ceui.lisa.utils.Settings.MAX_CONCURRENT_DOWNLOADS
                        if (downloadingCount > maxConcurrentLimit) {
                            Timber.tag(TAG).w(
                                "INVARIANT: $downloadingCount DOWNLOADING > absolute max $maxConcurrentLimit! " +
                                    snapshot.filter { it.state == DownloadItem.DownloadState.DOWNLOADING }
                                        .joinToString { "${it.uuid}/${it.illust?.id}" }
                            )
                        }

                        // 顶部状态行：N 正在 · M 等待 · ... · 1.2 MB/s
                        // 速度只在 downloadingCount > 0 且采样到非零时显示，避免暂停 / 空闲态
                        // 显示一个"陈旧"的速度值。
                        // ugoira 跟 illust 都计入"正在"——用户视角它们都在跑，分两段反而困惑；
                        // ugoira 走自己 Semaphore 不挤 illust 并发槽是实现细节，不暴露给用户。
                        val activeTotal = downloadingCount + ugoiraCount
                        val parts = buildList {
                            if (activeTotal > 0) add(getString(R.string.dlmgr_active_status_downloading_n, activeTotal))
                            if (initCount > 0) add(getString(R.string.dlmgr_active_status_waiting_n, initCount))
                            if (pausedCount > 0) add(getString(R.string.dlmgr_active_status_paused_n, pausedCount))
                            if (failedCount > 0) add(getString(R.string.dlmgr_active_status_failed_n, failedCount))
                            if (activeTotal > 0 && speedBps > 0) add(formatSpeed(speedBps))
                        }
                        statusHeader?.text = if (parts.isEmpty()) "—" else parts.joinToString(" · ")

                        val anyWork = snapshot.isNotEmpty() || ugoiras.isNotEmpty() || singlePages.isNotEmpty()
                        empty.visibility = if (anyWork) View.GONE else View.VISIBLE
                        // 没有任何活跃任务时把"清空"按钮置灰,避免用户在空列表上反复点。
                        // 单图保存不参与清空全部，也不受清空影响。
                        val hasActiveBulk = snapshot.isNotEmpty() || ugoiras.isNotEmpty()
                        btnClear.isEnabled = hasActiveBulk
                        btnClear.alpha = if (hasActiveBulk) 1f else 0.4f
                        // 挂起到本轮 DiffUtil 真正 latch 完再收下一帧，让上游 conflate() 对 AsyncListDiffer
                        // 形成背压：高频进度流下后台无界队列不再堆积全量 ActiveSnapshot 导致 OOM。
                        adapter.submitAndAwait(snapshot, ugoiras, frame.stalledSeconds, singlePages)
                    }
            }
        }

        // 速度采样：每 1s 算一次整体网速。和内容流是独立 coroutine，通过 [speedBpsFlow]
        // 解耦 —— driver 写、内容流的 combine 读。
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val speedSampler = SpeedSampler()
                while (isActive) {
                    speedBpsFlow.value = speedSampler.sample(Manager.get().contentSnapshot())
                    delay(SPEED_SAMPLE_INTERVAL_MS)
                }
            }
        }

        // 断流采样：比速度采样密（[STALL_SAMPLE_INTERVAL_MS]）。断流要在读超时前那几秒里
        // 尽早显示出来，1s 一跳会晚整整一拍 —— 加上进度回调本身 500ms 的节流，"最后一帧
        // 进度" 与 "确认不再涨" 之间要多等一个 tick，用户要 ~2s 才看到，太迟。这里独立跑
        // 250ms，配合 [StallSampler] 按真实时间戳算，亮得早、倒数也跟手。
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val stallSampler = StallSampler()
                while (isActive) {
                    stallSecondsFlow.value = stallSampler.sample(
                        Manager.get().contentSnapshot(),
                        SystemClock.elapsedRealtime(),
                    )
                    delay(STALL_SAMPLE_INTERVAL_MS)
                }
            }
        }
    }

    /**
     * 下载 client 的读超时（秒）—— 断流文案「已断流N/10s」的分母。
     *
     * 值由 `Manager.getDownloadReadTimeoutMillis()` 提供：读的是**下载那条 client**（全局 client
     * 派生，超时同源）。非直连 = OkHttp 默认 10s，直连 = `Shaft.buildOkHttpClient` 显式设的 30s。
     * **不硬编码** —— 后续把读超时改小做「断流立即重连」时，这里自动跟随。
     */
    private fun downloadReadTimeoutSeconds(): Int {
        val millis = runCatching { Manager.get().downloadReadTimeoutMillis }.getOrDefault(0L)
        return (millis / 1000L).toInt().coerceAtLeast(1)
    }

    private fun showClearConfirmDialog(onConfirm: () -> Unit) {
        val act = activity ?: return
        if (act.isFinishing || act.isDestroyed) return
        WitDialog.MessageDialogBuilder(act)
            .setTitle(R.string.dlmgr_clear_active_queue_title)
            .setMessage(R.string.dlmgr_clear_active_queue_message)
            .addAction(R.string.cancel) { d, _ -> d.dismiss() }
            .addAction(0, R.string.sure, WitDialogAction.ACTION_PROP_NEGATIVE) { d, _ ->
                d.dismiss()
                onConfirm()
            }
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        // ⚠️ 不调 Manager.clearCallback() —— 那会清掉别的页面（如 ArtworkV3Fragment）的回调。
        //    我们 setCallback 用的 key=item.uuid，新 bind 会覆盖旧的，无需主动清。
    }

    companion object {
        private const val TAG = "ActiveListV3"
        /** 整体下载速度采样间隔（毫秒）。1s 比较接近用户对"实时网速"的预期 */
        private const val SPEED_SAMPLE_INTERVAL_MS = 1000L

        /**
         * 断流采样间隔（毫秒）。比速度采样密 —— 断流要尽早亮出来，1s 一跳会晚整整一拍。
         * 250ms 下从"最后一次字节"到显示「已断流1/10s」只差 ~1s（1s 是"断流 1 秒"的本义），
         * 而不是原先的 ~2s。
         */
        private const val STALL_SAMPLE_INTERVAL_MS = 250L
    }
}

/**
 * 内容流的一帧：把三条来源（内容快照 / ugoira 在飞 / 1s 采样出的速度与断流秒数）打包，
 * 让 [combine] 的 4 参重载能用一个具名类型交付，collector 里不用拆 Triple。
 */
private data class ActiveFrame(
    val snapshot: List<DownloadItem>,
    val ugoiras: List<UgoiraInFlight>,
    val speedBps: Long,
    val stalledSeconds: Map<String, Int>,
    val singleStates: Map<ceui.pixiv.download.ImagePageSaver.PageKey, ceui.pixiv.download.ImagePageSaver.PageState>,
)

/** 无字节进展满这么久才算断流 —— 不足 1s 的间隙是正常抖动，不算。 */
private const val STALL_THRESHOLD_MS = 1000L

/**
 * 无字节进展 [elapsedMs] 毫秒时该显示「已断流几秒」；不足 [STALL_THRESHOLD_MS] 返回 null（不算断流）。
 *
 * 抽成顶层 internal 与 [formatActiveStallText] 同理：让「门槛 1s + 读秒四舍五入」这条口径能被
 * 单测钉住，而不是只能靠读代码 —— 被误改回 floor 就等于把「10/10s」弄没了。四舍五入的原因见
 * [StallSampler] 的 KDoc。
 */
internal fun stallSecondsFor(elapsedMs: Long): Int? =
    if (elapsedMs < STALL_THRESHOLD_MS) null
    else ((elapsedMs + 500L) / 1000L).toInt()

/**
 * 逐条「断流」读秒器 —— 只观察、不改下载链路。
 *
 * **起点不在这边**：每条 [DownloadItem.lastByteAtMs] 由 `Manager.pumpBytes` 在 **IO 线程**
 * 每次真正读到字节时打戳（见该字段注释）。这里只做减法 —— 当前时刻减去那个戳，就是真实的断流
 * 时长。这就是把「判定」和「读秒」拆开：判定（对端还在不在吐数据）交给下载侧，UI 只负责读秒显示。
 *
 * 为什么不能靠 UI 自己盯 [DownloadItem.currentSize] 涨没涨：currentSize 的更新要等主线程处理完
 * `postMain` 的进度回调（上报本身还有 500ms 节流）。主线程被进度流刷满时，UI 看到"最后一次涨"
 * 的时刻会整体后飘，读秒就偏小 —— 实测过 UI 才 7s、OkHttp 读超时已经 10s。起点钉在源头后，
 * 主线程忙不忙都不影响这条计时。
 *
 * 判据：
 *  - `state == DOWNLOADING && lastByteAtMs > 0`。`lastByteAtMs == 0` 表示本次传输还没读到首字节
 *    （建连 / 等响应头阶段），那不算断流，免得把正常的慢建连误报。
 *  - 无字节进展不足 [STALL_THRESHOLD_MS] 不报（正常抖动）。
 *
 * 读秒用**四舍五入**而不是 floor：读超时恰好在无字节进展满 10s 那刻结束这一发，floor 下「10」只
 * 存在于超时到标 FAILED 之间那几十毫秒、基本看不到；四舍五入让「10/10s」在 9.5s 起就显示（可见
 * 0.5s），提前量 ≤0.5s。
 *
 * 返回 `uuid → 已断流秒数`（只含 ≥ 1 的项）。
 */
private class StallSampler {
    fun sample(snapshot: List<DownloadItem>, nowMs: Long): Map<String, Int> {
        val out = HashMap<String, Int>()
        for (item in snapshot) {
            if (item.state != DownloadItem.DownloadState.DOWNLOADING) continue
            val lastAt = item.lastByteAtMs
            if (lastAt <= 0L) continue
            stallSecondsFor(nowMs - lastAt)?.let { out[item.uuid] = it }
        }
        return out
    }
}

/**
 * 整体下载速度采样器 —— 不修改 Manager.java 的字节计数路径，纯靠 fragment 端
 * 对 [DownloadItem.currentSize] 做差分。
 *
 * # 算法
 * 每次 [sample] 拍一张 (uuid → currentSize/totalSize) 表，跟上次对比：
 *   - 还在的 uuid：增量 = 当前 currentSize - 上次 currentSize
 *   - 上次有本次消失的 uuid：**仅当上次 currentSize 接近 totalSize**（视为自然完成）
 *     才补 totalSize - 上次 currentSize；否则视为用户 clearOne / clearAll 取消，
 *     不补差，避免取消瞬间速度虚假飙到 GB/s。
 *   - 本次新出现的 uuid：增量 = 0（首次见到，没有基线可比）
 *
 * 速度 = 总增量 / 时间差。负数截到 0。
 *
 * # 为什么不在 Manager 里加全局字节计数
 * 1. 改 Manager.java 的下载内核是高频热路径（每 ~8KB 一次），AtomicLong 虽然便宜
 *    但要新加 import + 暴露 getter，跨 Java/Kotlin 边界。
 * 2. 这里 1s 采样足够：UI 刷新本身就是 1s 量级，没必要追字节级精度。
 * 3. 跳过 cache hit / SAF skip 等无字节传输路径自然不计入 —— item 直接 currentSize=0
 *    然后 disappear，按下面的"完成阈值"判定也不会误算（currentSize=0 不达 0.95×total）。
 */
private class SpeedSampler {
    private data class Sample(val currentSize: Long, val totalSize: Long)

    private var prevByUuid: Map<String, Sample> = emptyMap()
    private var prevTimeMs: Long = 0L

    /**
     * 拍一帧并返回当前速度（B/s）。snapshot 不需要按状态过滤 —— 非
     * DOWNLOADING 的 currentSize 不会涨，差分自然 0；省一次 filter。
     */
    fun sample(snapshot: List<ceui.lisa.core.DownloadItem>): Long {
        val now = System.currentTimeMillis()
        val cur: Map<String, Sample> = snapshot.associate { it.uuid to Sample(it.currentSize, it.totalSize) }

        // 第一次采样：只记录基线，不算速度（没有 prev 时间点可比）
        if (prevTimeMs == 0L) {
            prevByUuid = cur
            prevTimeMs = now
            return 0L
        }

        var deltaBytes = 0L
        for ((uuid, s) in cur) {
            val prev = prevByUuid[uuid]
            // 新出现的 uuid：prev?.currentSize ?: 0 → 增量 = currentSize
            val inc = s.currentSize - (prev?.currentSize ?: 0L)
            if (inc > 0) deltaBytes += inc
        }
        for ((uuid, s) in prevByUuid) {
            if (cur.containsKey(uuid)) continue
            // 消失的 item —— 仅当上次进度已经过门槛（接近 totalSize）才视为自然完成
            // 补差。门槛 95% 既能覆盖 progress 回调粗粒度（每 1% 一次）让最后一档没
            // 上报满格的情况，又能把"早早就被用户 clearOne 掉"的取消挡在外面（取消
            // 通常在 currentSize 远小于 totalSize 时发生）。
            if (s.totalSize > 0 && s.currentSize >= (s.totalSize * 95L / 100L)) {
                val inc = s.totalSize - s.currentSize
                if (inc > 0) deltaBytes += inc
            }
        }

        val deltaMs = (now - prevTimeMs).coerceAtLeast(1L)
        val speedBps = (deltaBytes * 1000L / deltaMs).coerceAtLeast(0L)

        prevByUuid = cur
        prevTimeMs = now
        return speedBps
    }
}

/** 把 B/s 整数格式化成人类可读 —— 跟 [FileSizeUtil.formatFileSize] 一样的进位规则，再追加 "/s" */
private fun formatSpeed(bps: Long): String =
    if (bps <= 0) "0B/s" else "${ceui.lisa.download.FileSizeUtil.formatFileSize(bps)}/s"

/**
 * 活跃下载行的「已下 / 总长」文案。
 *
 * 响应没带 `Content-Length`（chunked / okhttp 透明解压 gzip）时总长是真不知道：上游用
 * `totalSize <= 0` 表达未知（staging 路径传 -1、直写路径传 0）。这里**如实写「未知大小」**，
 * 而不是只留一个 `—` —— 斜杠后面那个占位符既不像数字也不像话，用户看不出是"没渲染出来"
 * 还是"总长确实不知道"。
 *
 * 未知不是终局：续传 / 重试的下一个请求一旦带回 `Content-Length`（或 206 的
 * `Content-Range` 总长），进度回调会把真实 `totalSize` 写回 item，下一次 bind 重算本函数
 * 就换成真实大小。所以这里按入参无条件重算，绝不缓存"未知"这个结论。
 *
 * 抽成顶层 internal（而不是留在 adapter 私有方法里）是为了让这三条分支能被单测钉住，
 * 与 `Manager.isSlowTransfer` 同一个理由。
 */
internal fun formatActiveSizeText(currentSize: Long, totalSize: Long, unknownLabel: String): String =
    when {
        totalSize > 0 -> String.format(
            "%s / %s",
            FileSizeUtil.formatFileSize(currentSize),
            FileSizeUtil.formatFileSize(totalSize)
        )
        currentSize > 0 -> String.format(
            "%s / %s",
            FileSizeUtil.formatFileSize(currentSize),
            unknownLabel
        )
        else -> "—"
    }

/**
 * 活跃下载行的「断流」文案：`已断流{已卡秒数}/{读超时秒数}s`（「断流」是给用户看的说法）。
 *
 * 一条正在下载的项连续整秒没有字节增量（见 [StallSampler]）时，sizeText 从「已下 / 总长」换成
 * 这句，向用户说清是**对端不再吐数据了**（这张图在链路上沉默了）—— 不是这条下载死了，也不是
 * 客户端卡了：串行下它会表现成整条队列阻塞，多并行下别的行照常刷刷地下完，实测常常过一会儿就
 * 自己恢复。
 *
 * 分母是**运行时**取到的下载 client 读超时（[downloadReadTimeoutSeconds]），不写死 10：
 * 非直连是 OkHttp 默认 10s、直连是 30s，后续做「断流立即重连」把读超时改小时这里自动跟随。
 *
 * 抽成顶层 internal 与 [formatActiveSizeText] 同理：让模板与两个入参的顺序能被单测钉住。
 */
internal fun formatActiveStallText(
    template: String,
    stalledSeconds: Int,
    readTimeoutSeconds: Int,
): String = String.format(template, stalledSeconds, readTimeoutSeconds)

/**
 * 关键陷阱：[Manager] 原地修改 [DownloadItem]（setNonius / setPaused / ...），
 * 不会创建新对象。如果 ListAdapter 直接拿 DownloadItem 做 DiffUtil 元素，旧
 * snapshot 列表和新 snapshot 列表持有**同一份对象引用**，DiffUtil 调
 * areContentsTheSame 时 a 和 b 是同一个 obj，所有字段比较恒等 → 永不发现变化
 * → 进度条视觉上冻死。这是 ListAdapter + 可变模型的经典 aliasing 陷阱。
 *
 * 修法：每次 submit 时把数据拍进 immutable snapshot 再交给 ListAdapter。data
 * class auto equals 让 DiffUtil 拿到的新旧元素之间字段比较真实反映变化。
 *
 * sealed 让一份 adapter / 一份 cell layout 同时容纳两类活跃任务：
 *   - [IllustEntry]：来自 [Manager.content] 的 page-level 图片下载（带 nonius）
 *   - [UgoiraEntry]：来自 [QueueDownloadManager.ugoiraInFlightFlow] 的 ugoira 全
 *     链路任务（无字节级 % 进度，按 phase 显示当前在哪一步）
 */
internal sealed class ActiveSnapshot {
    data class IllustEntry(
        /** 持有原 DownloadItem 引用，让 click handler 能拿到 uuid 给 Manager 调命令 */
        val item: DownloadItem,
        val state: Int,
        val isPaused: Boolean,
        val nonius: Int,
        val currentSize: Long,
        val totalSize: Long,
        val name: String?,
        val showUrl: String?,
        /** 已连续无字节进展的秒数；0 = 正常。>0 时 sizeText 换成「已断流N/10s」。 */
        val stalledSeconds: Int,
    ) : ActiveSnapshot() {
        companion object {
            fun of(d: DownloadItem, stalledSeconds: Int) = IllustEntry(
                item = d,
                state = d.state,
                isPaused = d.isPaused,
                nonius = d.nonius,
                currentSize = d.currentSize,
                totalSize = d.totalSize,
                name = d.name,
                showUrl = d.showUrl,
                stalledSeconds = stalledSeconds,
            )
        }
    }

    data class UgoiraEntry(
        val rowId: Long,
        /** 完整 bean 而非只存 id —— row click → VActivity 需要 Illust 拼 PageData */
        val bean: Illust,
        val title: String,
        val showUrl: String?,
        val phase: UgoiraPhase,
    ) : ActiveSnapshot() {
        companion object {
            fun of(u: UgoiraInFlight) = UgoiraEntry(
                rowId = u.rowId,
                bean = u.bean,
                title = u.bean.title.orEmpty().ifEmpty { "ugoira " + u.bean.id },
                // 跟 illust 行一致:64dp 方 thumb 用 square_medium 减网络体积,
                // 缺时降级 medium → large
                showUrl = u.bean.image_urls?.let {
                    it.square_medium ?: it.medium ?: it.large
                },
                phase = u.phase,
            )
        }
    }

    /** 大图页发起的单张保存子卡片（#1316），排在正在下载队列尾部，完成后自动移出 */
    data class SinglePageEntry(
        val pageKey: ceui.pixiv.download.ImagePageSaver.PageKey,
        val illust: Illust,
        val page: Int,
        val state: ceui.pixiv.download.ImagePageSaver.PageState,
    ) : ActiveSnapshot()
}

/**
 * DiffUtil 让"看起来没变"的 item 不重 bind。
 *  - 标识相同 + 内容完全一致 → 不 bind
 *  - 仅进度/状态变化 → 走 payload，仅刷新进度条/百分比/大小/徽章
 *  - 缩略图 URL 没变就根本不调 Glide.load
 *
 * 直接按具体子类字段判等，不在高频 Myers Diff 循环里拼接 `"i:" + uuid` 临时字符串。
 */
internal object ActiveDiff : DiffUtil.ItemCallback<ActiveSnapshot>() {
    override fun areItemsTheSame(a: ActiveSnapshot, b: ActiveSnapshot): Boolean =
        when {
            a is ActiveSnapshot.IllustEntry && b is ActiveSnapshot.IllustEntry ->
                a.item.uuid == b.item.uuid
            a is ActiveSnapshot.UgoiraEntry && b is ActiveSnapshot.UgoiraEntry ->
                a.rowId == b.rowId
            a is ActiveSnapshot.SinglePageEntry && b is ActiveSnapshot.SinglePageEntry ->
                a.pageKey == b.pageKey
            else -> false
        }
    override fun areContentsTheSame(a: ActiveSnapshot, b: ActiveSnapshot): Boolean = a == b
    override fun getChangePayload(oldItem: ActiveSnapshot, newItem: ActiveSnapshot): Any = PROGRESS_PAYLOAD
}

/**
 * 提交列表并挂起到本轮 [androidx.recyclerview.widget.AsyncListDiffer] diff 完成并 latch。
 *
 * [ListAdapter.submitList] 默认 fire-and-forget：高频进度更新下每次调用都会把新的全量列表快照
 * 塞进共享 2 线程无界队列并递增 generation，前序 diff 来不及 latch 就被淘汰，导致 `mList` 停滞、
 * 编辑距离膨胀、快照堆积直至 OOM。挂起等 commitCallback 后上游 [conflate] 才能真正施加背压：
 * 任意时刻最多 1 轮 diff 在飞，期间到达的新帧自动合并。
 */
internal suspend fun <T> ListAdapter<T, *>.submitListAndAwait(list: List<T>) {
    suspendCancellableCoroutine { cont ->
        submitList(list) {
            if (cont.isActive) {
                cont.resume(Unit)
            }
        }
    }
}

private const val PROGRESS_PAYLOAD = "progress"

private class ActiveAdapterV3 : ListAdapter<ActiveSnapshot, ActiveAdapterV3.VH>(ActiveDiff) {

    /**
     * 点击 row → VActivity 看一级详情。fragment 端注册，把整段 currentList 的
     * Illust 一起传出去拼 PageData，让用户在详情里能左右滑切到列表里相邻的 illust。
     * 跟 [ceui.pixiv.ui.download.QueueListV3Fragment] 的行为一致。
     */
    var onItemClick: ((snap: ActiveSnapshot, all: List<ActiveSnapshot>) -> Unit)? = null

    /**
     * 下载 client 的读超时（秒），断流文案「已断流N/10s」的分母。fragment 在 onViewCreated
     * 用 [downloadReadTimeoutSeconds] 从真实 client 取一次写进来；默认 10 只是 OkHttp 默认值
     * 的兜底，正常路径不会用到。
     */
    var readTimeoutSeconds: Int = 10

    var imagePageSaver: ceui.pixiv.download.ImagePageSaver? = null

    /** 点击单条取消：DB/Gson 清理交给 fragment 切到 IO。 */
    var onCancelItem: ((String) -> Unit)? = null

    companion object {
        private const val VIEW_TYPE_ACTIVE = 0
        private const val VIEW_TYPE_SINGLE = 1
    }

    override fun getItemViewType(pos: Int): Int =
        when (getItem(pos)) {
            is ActiveSnapshot.SinglePageEntry -> VIEW_TYPE_SINGLE
            else -> VIEW_TYPE_ACTIVE
        }

    /** 单图保存排在整个正在下载的列尾；平时无任务时不可见（#1316） */
    suspend fun submitAndAwait(
        illusts: List<DownloadItem>,
        ugoiras: List<UgoiraInFlight>,
        stalledSeconds: Map<String, Int>,
        singlePages: List<ceui.pixiv.download.ImagePageSaver.PageState>,
    ) {
        val combined = ArrayList<ActiveSnapshot>(illusts.size + ugoiras.size + singlePages.size)
        ugoiras.mapTo(combined) { ActiveSnapshot.UgoiraEntry.of(it) }
        illusts.mapTo(combined) { ActiveSnapshot.IllustEntry.of(it, stalledSeconds[it.uuid] ?: 0) }
        singlePages.mapTo(combined) {
            ActiveSnapshot.SinglePageEntry(
                pageKey = ceui.pixiv.download.ImagePageSaver.PageKey(it.illust.id, it.page),
                illust = it.illust,
                page = it.page,
                state = it,
            )
        }
        submitListAndAwait(combined)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val layoutRes = if (viewType == VIEW_TYPE_SINGLE) {
            R.layout.cell_download_single_save_v3
        } else {
            R.layout.cell_download_active_v3
        }
        val v = LayoutInflater.from(parent.context).inflate(layoutRes, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(h: VH, pos: Int) {
        when (val it = getItem(pos)) {
            is ActiveSnapshot.IllustEntry -> bindFullIllust(h, it)
            is ActiveSnapshot.UgoiraEntry -> bindFullUgoira(h, it)
            is ActiveSnapshot.SinglePageEntry -> bindFullSinglePage(h, it)
        }
    }

    override fun onBindViewHolder(h: VH, pos: Int, payloads: List<Any>) {
        if (payloads.isEmpty()) {
            onBindViewHolder(h, pos)
            return
        }
        // payload-only：进度/状态/phase 变了，但缩略图、标题没变
        when (val it = getItem(pos)) {
            is ActiveSnapshot.IllustEntry -> bindIllustStateAndProgress(h, it)
            is ActiveSnapshot.UgoiraEntry -> bindUgoiraStateAndProgress(h, it)
            is ActiveSnapshot.SinglePageEntry -> bindSinglePageStateAndProgress(h, it)
        }
    }

    private fun bindFullIllust(h: VH, snap: ActiveSnapshot.IllustEntry) {
        h.taskName.text = snap.name
        bindIllustStateAndProgress(h, snap)
        bindThumb(h, snap.showUrl)

        // row click → VActivity（用 bindingAdapterPosition 取最新 currentList，避免
        // 闭包捕获过期的 snap.item）
        h.itemView.setOnClickListener {
            val p = h.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) {
                onItemClick?.invoke(getItem(p), currentList)
            }
        }

        // 暂停/继续 + 取消（每次 full bind 重设，保证 lambda 引用最新 item）
        h.pauseBtn.visibility = View.VISIBLE
        h.cancelBtn.visibility = View.VISIBLE
        h.pauseBtn.setOnClickListener {
            // 即时反馈：snapshot 列表是 immutable，无法靠 notifyItemChanged 让
            // payload-bind 看到新状态（snapshot 还是旧的）。直接操作 view —
            // 下一轮 polling 来重 snapshot 时 DiffUtil 会再 reconcile 一次。
            val live = snap.item
            val effectiveState = if (snap.state == DownloadItem.DownloadState.FAILED) snap.state else live.state
            val action = resolveActiveRowAction(effectiveState, live.isPaused)
            when (action) {
                ActiveRowAction.RETRY,
                ActiveRowAction.RESUME -> {
                    Manager.get().startOne(live.uuid)
                    h.pauseBtn.setImageResource(ActiveRowAction.PAUSE.iconRes)
                    h.pauseBtn.contentDescription = h.itemView.context.getString(ActiveRowAction.PAUSE.contentDescriptionRes)
                }
                ActiveRowAction.PAUSE -> {
                    Manager.get().stopOne(live.uuid)
                    h.pauseBtn.setImageResource(ActiveRowAction.RESUME.iconRes)
                    h.pauseBtn.contentDescription = h.itemView.context.getString(ActiveRowAction.RESUME.contentDescriptionRes)
                }
            }
        }
        h.cancelBtn.setOnClickListener {
            onCancelItem?.invoke(snap.item.uuid)
        }
    }

    private fun bindFullUgoira(h: VH, snap: ActiveSnapshot.UgoiraEntry) {
        h.taskName.text = snap.title
        bindUgoiraStateAndProgress(h, snap)
        bindThumb(h, snap.showUrl)
        h.itemView.setOnClickListener {
            val p = h.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) {
                onItemClick?.invoke(getItem(p), currentList)
            }
        }
        // ugoira 没有 per-item pause/cancel —— 全局靠批量队列 tab 的暂停 / 清空。
        // 隐藏按钮避免误点；后续若要做 per-row cancel 再上。
        h.pauseBtn.visibility = View.GONE
        h.cancelBtn.visibility = View.GONE
    }

    private fun bindFullSinglePage(h: VH, snap: ActiveSnapshot.SinglePageEntry) {
        val title = snap.illust.title.orEmpty().ifEmpty { snap.illust.id.toString() }
        // page 是 0 起的下标；标签与大图页「第 N/M P」一致按 1 起显示
        h.taskName.text = "${title} · P${snap.page + 1}"
        bindSinglePageStateAndProgress(h, snap)

        val metaPage = snap.illust.meta_pages?.getOrNull(snap.page)
        val urls = buildList {
            metaPage?.image_urls?.let {
                add(it.square_medium)
                add(it.medium)
                add(it.large)
            }
            if (snap.page == 0) {
                snap.illust.image_urls?.let {
                    add(it.square_medium)
                    add(it.medium)
                    add(it.large)
                }
            }
        }.filterNotNull().filter { it.isNotBlank() }.distinct()
        bindCachedThumb(h, urls)

        h.itemView.setOnClickListener {
            val p = h.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) {
                onItemClick?.invoke(getItem(p), currentList)
            }
        }

        h.helpBtn?.setOnClickListener {
            val ctx = h.itemView.context
            WitDialog.MessageDialogBuilder(ctx)
                .setTitle(R.string.single_image_save_title)
                .setMessage(R.string.single_image_save_help_desc)
                .addAction(R.string.sure) { d, _ -> d.dismiss() }
                .show()
        }

        h.cancelBtn.setOnClickListener {
            imagePageSaver?.cancel(snap.pageKey)
        }
    }

    private fun bindSinglePageStateAndProgress(h: VH, snap: ActiveSnapshot.SinglePageEntry) {
        when (val state = snap.state) {
            is ceui.pixiv.download.ImagePageSaver.PageState.Saving -> {
                h.itemView.alpha = 1.0f
                h.progress.visibility = View.VISIBLE
                h.progress.isIndeterminate = state.totalBytes <= 0
                h.percentText.visibility = if (state.totalBytes > 0) View.VISIBLE else View.GONE
                h.progress.progress = state.percent
                h.percentText.text = "${state.percent}%"
                h.sizeText.text = formatSinglePageSizeText(h.sizeText, state.bytesRead, state.totalBytes)
                h.stateBadge.text = "SAVING"
                h.stateBadge.setTextColor(Color.parseColor("#4CAF50"))

                h.pauseBtn.setImageResource(R.drawable.ic_baseline_pause_24)
                h.pauseBtn.contentDescription = h.itemView.context.getString(R.string.dlmgr_queue_action_pause)
                h.pauseBtn.setOnClickListener {
                    imagePageSaver?.pause(snap.pageKey)
                }
            }
            is ceui.pixiv.download.ImagePageSaver.PageState.Paused -> {
                h.itemView.alpha = 0.55f
                h.progress.visibility = if (state.totalBytes > 0) View.VISIBLE else View.GONE
                h.progress.isIndeterminate = false
                h.percentText.visibility = if (state.totalBytes > 0) View.VISIBLE else View.GONE
                h.progress.progress = state.percent
                h.percentText.text = "${state.percent}%"
                h.sizeText.text = formatSinglePageSizeText(h.sizeText, state.bytesRead, state.totalBytes)
                h.stateBadge.text = "PAUSED"
                h.stateBadge.setTextColor(Color.parseColor("#FFB454"))

                h.pauseBtn.setImageResource(R.drawable.ic_baseline_play_arrow_24)
                h.pauseBtn.contentDescription = h.itemView.context.getString(R.string.dlmgr_queue_action_resume)
                h.pauseBtn.setOnClickListener {
                    imagePageSaver?.resume(snap.pageKey)
                }
            }
            is ceui.pixiv.download.ImagePageSaver.PageState.Failed -> {
                h.itemView.alpha = 1.0f
                h.progress.visibility = View.GONE
                h.percentText.visibility = View.GONE
                h.sizeText.text = state.errorMsg ?: h.itemView.context.getString(R.string.single_image_save_failed_desc)
                h.stateBadge.text = "FAILED"
                h.stateBadge.setTextColor(Color.parseColor("#FF8B8B"))

                h.pauseBtn.setImageResource(R.drawable.ic_v3_restart)
                h.pauseBtn.contentDescription = h.itemView.context.getString(R.string.retry)
                h.pauseBtn.setOnClickListener {
                    imagePageSaver?.retry(snap.pageKey)
                }
            }
        }
    }

    /** 单图卡只尝试 Glide 已有缓存，按本页 square → medium → large 依次回退。 */
    private fun bindCachedThumb(h: VH, urls: List<String>) {
        val cacheKey = "cache:" + urls.joinToString("|")
        if (cacheKey == h.lastLoadedUrl) return
        if (urls.isEmpty()) {
            Glide.with(h.thumb).clear(h.thumb)
            h.thumb.setImageDrawable(null)
        } else {
            val glide = Glide.with(h.thumb)
            var request = glide.load(GlideUtil.getUrl(urls.last())).onlyRetrieveFromCache(true)
            for (url in urls.dropLast(1).asReversed()) {
                request = glide.load(GlideUtil.getUrl(url))
                    .onlyRetrieveFromCache(true)
                    .error(request)
            }
            request.placeholder(android.R.color.transparent).into(h.thumb)
        }
        h.lastLoadedUrl = cacheKey
    }

    private fun formatSinglePageSizeText(view: TextView, bytesRead: Long, totalBytes: Long): String {
        val unknown = view.context.getString(R.string.dlmgr_active_size_unknown)
        return when {
            totalBytes > 0 -> "${FileSizeUtil.formatFileSize(bytesRead.coerceAtLeast(0))} / ${FileSizeUtil.formatFileSize(totalBytes)}"
            bytesRead >= 0 -> "${FileSizeUtil.formatFileSize(bytesRead)} / $unknown"
            else -> unknown
        }
    }

    /** 缩略图：URL 没变就不 Glide.load —— 这是消除闪烁的关键。 */
    private fun bindThumb(h: VH, showUrl: String?) {
        val newShowUrl = showUrl?.takeIf { !TextUtils.isEmpty(it) }
        if (newShowUrl != h.lastLoadedUrl) {
            if (!newShowUrl.isNullOrEmpty()) {
                Glide.with(h.thumb)
                    .load(GlideUtil.getUrl(newShowUrl))
                    .placeholder(android.R.color.transparent)
                    .into(h.thumb)
            } else {
                Glide.with(h.thumb).clear(h.thumb)
                h.thumb.setImageDrawable(null)
            }
            h.lastLoadedUrl = newShowUrl
        }
    }

    private fun bindIllustStateAndProgress(h: VH, snap: ActiveSnapshot.IllustEntry) {
        // —— 状态分类决定视觉权重 ——
        val isActive = snap.state == DownloadItem.DownloadState.DOWNLOADING
        val isWaiting = snap.state == DownloadItem.DownloadState.INIT
        val isPaused = snap.isPaused || snap.state == DownloadItem.DownloadState.PAUSED
        val isFailed = snap.state == DownloadItem.DownloadState.FAILED

        h.itemView.alpha = if (isActive || isFailed) 1.0f else 0.55f

        h.progress.visibility = if (isActive) View.VISIBLE else View.GONE
        h.percentText.visibility = if (isActive) View.VISIBLE else View.GONE
        if (isActive) {
            h.progress.progress = snap.nonius
            h.percentText.text = "${snap.nonius}%"
        }

        when {
            isActive -> {
                h.sizeText.text = if (snap.stalledSeconds > 0) {
                    // 对端不再吐数据（这张图在链路上沉默了）：如实报「已断流N/10s」，让用户知道
                    // 是对端没数据、不是客户端卡了。见 StallSampler / formatActiveStallText。
                    formatActiveStallText(
                        h.sizeText.context.getString(R.string.dlmgr_active_size_stalled),
                        snap.stalledSeconds,
                        readTimeoutSeconds,
                    )
                } else {
                    // 总长未知（响应没带 Content-Length）时如实写「未知大小」，见 formatActiveSizeText。
                    formatActiveSizeText(
                        snap.currentSize,
                        snap.totalSize,
                        h.sizeText.context.getString(R.string.dlmgr_active_size_unknown)
                    )
                }
            }
            isWaiting -> h.sizeText.setText(R.string.dlmgr_active_size_waiting)
            isPaused -> h.sizeText.setText(R.string.dlmgr_active_size_paused)
            isFailed -> h.sizeText.setText(R.string.dlmgr_active_size_failed)
            else -> h.sizeText.text = "—"
        }

        // DOWNLOADING 用稍鲜亮的绿（活跃感），跟 DONE 的 #7CB668（柔和"已完成"绿）
        // 区分开 —— 都用绿但深浅有别：在跑的更亮，结束的更收。
        val (label, color) = when {
            isActive -> "DOWNLOADING" to "#4CAF50"
            isPaused -> "PAUSED" to "#FFB454"
            isFailed -> "FAILED" to "#FF8B8B"
            isWaiting -> "QUEUED" to "#9DA3AB"
            snap.state == DownloadItem.DownloadState.SUCCESS -> "DONE" to "#7CB668"
            else -> "—" to "#9DA3AB"
        }
        h.stateBadge.text = label
        h.stateBadge.setTextColor(Color.parseColor(color))

        val action = resolveActiveRowAction(snap.state, snap.isPaused)
        h.pauseBtn.setImageResource(action.iconRes)
        h.pauseBtn.contentDescription = h.itemView.context.getString(action.contentDescriptionRes)
    }

    /**
     * Ugoira 状态展示：进度条 / 百分比都隐藏，phase label 直接当 size 文字。
     *
     * 没有字节级 % 进度可报（zip 一次性下载 + 同步编码），50% 占位条视觉上像"卡死"，
     * indeterminate 又会跟 illust 行的 determinate 样式割裂；干脆都隐了，phase 文字
     * 已经能说清"在哪一步"。
     */
    private fun bindUgoiraStateAndProgress(h: VH, snap: ActiveSnapshot.UgoiraEntry) {
        h.itemView.alpha = 1.0f
        h.progress.visibility = View.GONE
        h.percentText.visibility = View.GONE

        val phaseLabel = when (snap.phase) {
            UgoiraPhase.QUEUED -> "QUEUED"
            UgoiraPhase.FETCH_META -> "FETCH META"
            UgoiraPhase.DOWNLOAD_ZIP -> "DOWNLOAD ZIP"
            UgoiraPhase.EXTRACT -> "EXTRACT"
            UgoiraPhase.INTERPOLATE -> "RIFE 2X"
            UgoiraPhase.ENCODE -> "ENCODE GIF"
        }
        h.sizeText.text = phaseLabel

        // 紫色标识 ugoira，跟绿色的图片下载 / 暂停黄 / 失败红 颜色空间错开
        h.stateBadge.text = "UGOIRA"
        h.stateBadge.setTextColor(Color.parseColor("#B388FF"))
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val taskName: TextView = v.findViewById(R.id.taskName)
        val sizeText: TextView = v.findViewById(R.id.sizeText)
        val progress: ProgressBar = v.findViewById(R.id.progress)
        val stateBadge: TextView = v.findViewById(R.id.stateBadge)
        val percentText: TextView = v.findViewById(R.id.percentText)
        val pauseBtn: ImageView = v.findViewById(R.id.pauseBtn)
        val cancelBtn: ImageView = v.findViewById(R.id.cancelBtn)
        val helpBtn: ImageView? = v.findViewById(R.id.helpBtn)
        /** 上次 Glide.load 的 URL（含 referer 拼接后）；URL 不变就跳过加载，消除闪烁 */
        var lastLoadedUrl: String? = null
    }
}
