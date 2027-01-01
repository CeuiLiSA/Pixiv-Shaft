package ceui.pixiv.download

import android.content.Context
import android.content.Intent
import android.database.SQLException
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import ceui.lisa.core.Manager
import ceui.lisa.core.ManagerReactive
import ceui.pixiv.ui.bulk.QueueDownloadManager
import ceui.pixiv.utils.AppProcessUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.internal.GeneratedComponentManager
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/** 在用户开始下载时立即提升进程优先级。等 Activity.onStop 再启动，Android 12+ 可能已经不允许了。 */
@Singleton
class DownloadForeground @Inject constructor(
    @param:ApplicationContext private val app: Context,
    private val queue: QueueDownloadManager,
    private val saver: ImagePageSaver,
    private val notificationSettings: DownloadNotificationSettings,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observing = false
    private var retryOnResume = false
    private val serviceRequested = MutableStateFlow(false)
    private var ordinaryNotifications: DownloadNotifications? = null

    // 用本轮开始前的累计值作基准，首帧前已完成的快速下载也能计入，空闲后重新计数。
    private val successes: Long get() = Manager.get().completedPages + queue.completedWorks + saver.completedPages
    private var previousSuccesses = 0L
    private var previousBatchPages = 0L
    private val completed: Long
        get() {
            // 整队运行时按作品结算。闸门关闭后只统计用户单独放行的页，不带入之前的批量页。
            val released = if (queue.queueRunningFlow.value) 0L else Manager.get().completedBatchPages - previousBatchPages
            return successes - previousSuccesses + released
        }

    // 只对状态变化扫描 Manager。泵已放行的下一页也算工作，冷启动恢复和仅 Wi-Fi 等待不算。
    internal val active = combine(
        ManagerReactive.queueWorkFlow.map {
            Manager.get().hasForegroundWork()
        }.distinctUntilChanged(),
        queue.ugoiraInFlightFlow,
        queue.preparingRow,
        queue.queueRunningFlow,
        saver.states.map { pages -> pages.values.any { it is ImagePageSaver.PageState.Saving } }.distinctUntilChanged(),
    ) { downloading, animations, preparing, allowed, saving ->
        downloading || animations.isNotEmpty() || (preparing && allowed) || saving
    }.flowOn(Dispatchers.Default)
        .keepAcrossHandoff()
        .stateIn(scope, SharingStarted.Eagerly, false)

    fun onAppForegrounded() {
        notificationSettings.refresh()
    }

    fun onActivityResumed() {
        if (!observing) {
            observing = true
            scope.launch {
                queue.queueRunningFlow.collect { running ->
                    if (!running) previousBatchPages = Manager.get().completedBatchPages
                }
            }
            scope.launch {
                active.collect { running ->
                    if (!running) {
                        previousSuccesses = successes
                        previousBatchPages = Manager.get().completedBatchPages
                    }
                }
            }
            val keepAlive = notificationSettings.state.map { it.ready && it.keepAlive }.distinctUntilChanged()
            scope.launch {
                combine(active, keepAlive) { running, enabled -> running && enabled }
                    .distinctUntilChanged().collect { needed ->
                        if (needed) start() else retryOnResume = false
                    }
            }
            scope.launch {
                combine(active, notificationSettings.state, serviceRequested) { running, settings, service ->
                    running && settings.showProgress && !service
                }.distinctUntilChanged().collectLatest { show ->
                    if (!show) return@collectLatest
                    val notifications = DownloadNotifications(app)
                    ordinaryNotifications = notifications
                    try {
                        progressSnapshots().collect { progress ->
                            if (!serviceRequested.value && notificationSettings.state.value.showProgress) {
                                notifications.update(progress, DownloadNotifications.ORDINARY_ID)
                            }
                        }
                    } finally {
                        notifications.cancelOrdinary()
                        ordinaryNotifications = null
                    }
                }
            }
            scope.launch {
                combine(active, notificationSettings.state) { _, _ -> Unit }.collect {
                    showNotificationFeedback()
                }
            }
        } else if (wantsService() && retryOnResume) {
            start()
        }
        showNotificationFeedback()
    }

    private fun wantsService(): Boolean = active.value && notificationSettings.state.value.let { it.ready && it.keepAlive }

    private fun start() {
        if (serviceRequested.value || !wantsService()) return
        retryOnResume = false
        serviceRequested.value = true
        ordinaryNotifications?.cancelOrdinary()
        try {
            ContextCompat.startForegroundService(app, Intent(app, DownloadService::class.java))
        } catch (error: IllegalStateException) {
            // 例如 Wi-Fi 在后台恢复。保留原下载，用户回到前台时再试。
            promotionDenied(error)
            serviceRequested.value = false
        } catch (error: SecurityException) {
            promotionDenied(error)
            serviceRequested.value = false
        }
    }

    internal fun promotionDenied(error: RuntimeException) {
        Timber.w(error, "Cannot start download foreground service")
        retryOnResume = true
    }

    internal fun serviceDestroyed(restartIfNeeded: Boolean) {
        serviceRequested.value = false
        if (restartIfNeeded && !retryOnResume) start()
    }

    private fun showNotificationFeedback() = scope.launch(Dispatchers.Main) {
        val activity = AppProcessUtils.topActivity() as? FragmentActivity ?: return@launch
        if (activity.lifecycle.currentState != Lifecycle.State.RESUMED || activity !is GeneratedComponentManager<*>) {
            return@launch
        }
        val prompt = when {
            notificationSettings.hasPendingLossNotice() -> DownloadNotificationPrompt.permissionRevoked(
                notificationSettings.state.value,
            )
            active.value && notificationSettings.shouldShowIntroduction() -> DownloadNotificationPrompt()
            else -> return@launch
        }
        val fragments = activity.supportFragmentManager
        val tag = DownloadNotificationPrompt::class.java.name
        if (!fragments.isStateSaved && fragments.findFragmentByTag(tag) == null) {
            prompt.showNow(fragments, tag)
        }
    }

    internal fun progressSnapshots(): Flow<DownloadProgress?> = flow {
        // 高并发时仍只按秒取一份快照。没有可见进度时不收集这条流。
        while (true) {
            try {
                val done = completed
                val queuedWorks = withContext(Dispatchers.IO) { queue.remainingWorks() }
                val pages = withContext(Dispatchers.Default) { Manager.get().foregroundPages() }
                if (done == completed) emit(downloadProgress(done, queuedWorks, pages, saver.states.value.values))
            } catch (error: SQLException) {
                Timber.w(error, "Cannot read remaining download count")
            }
            delay(1_000L)
        }
    }

    internal fun pauseAll() {
        queue.pause()
        Manager.get().stopAll()
        // 写盘已经开始的单张不可取消，交给 ImagePageSaver 自己收尾。
        saver.states.value.keys.forEach { saver.pause(it) }
    }
}

// 页完成到下一次派发之间会短暂没有 DOWNLOADING。只延迟停止，避免后台换页需要再次启动服务。
@OptIn(FlowPreview::class)
internal fun Flow<Boolean>.keepAcrossHandoff(): Flow<Boolean> =
    distinctUntilChanged().debounce { if (it) 0L else 1_500L }.distinctUntilChanged()
