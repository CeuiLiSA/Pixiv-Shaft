package ceui.pixiv.download

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import ceui.lisa.core.Manager
import ceui.lisa.core.ManagerReactive
import ceui.pixiv.ui.bulk.QueueDownloadManager
import ceui.pixiv.utils.AppProcessUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber

/** 在用户开始下载时立即提升进程优先级。等 Activity.onStop 再启动，Android 12+ 可能已经不允许了。 */
@Singleton
class DownloadForeground @Inject constructor(
    @param:ApplicationContext private val app: Context,
    private val queue: QueueDownloadManager,
    private val saver: ImagePageSaver,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observing = false
    private var retryOnResume = false

    // 用本轮开始前的累计值作基准，首帧前已完成的快速下载也能计入，空闲后重新计数。
    private val successes: Long get() = Manager.get().completedPages + queue.completedWorks + saver.completedPages
    private var previousSuccesses = 0L
    private var previousBatchPages = 0L
    internal val completed: Long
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
                    if (running) {
                        start()
                    } else {
                        previousSuccesses = successes
                        previousBatchPages = Manager.get().completedBatchPages
                    }
                }
            }
        } else if (active.value && retryOnResume) {
            start()
        }
    }

    private fun start() {
        retryOnResume = false
        try {
            ContextCompat.startForegroundService(app, Intent(app, DownloadService::class.java))
        } catch (error: IllegalStateException) {
            // 例如 Wi-Fi 在后台恢复。保留原下载，用户回到前台时再试。
            promotionDenied(error)
            return
        } catch (error: SecurityException) {
            promotionDenied(error)
            return
        }
        requestNotificationsOnce()
    }

    internal fun promotionDenied(error: RuntimeException) {
        Timber.w(error, "Cannot start download foreground service")
        retryOnResume = true
    }

    // POST_NOTIFICATIONS 只影响通知栏展示。拒绝授权不取消下载，也不在每一批重新弹窗。
    private fun requestNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33) return
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED) return
        val activity = AppProcessUtils.topActivity() ?: return
        if ((activity as? LifecycleOwner)?.lifecycle?.currentState != Lifecycle.State.RESUMED) return
        val prefs = app.getSharedPreferences("download_notifications", Context.MODE_PRIVATE)
        if (prefs.getBoolean("requested", false)) return
        prefs.edit { putBoolean("requested", true) }
        activity.requestPermissions(arrayOf(permission), 1500)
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
