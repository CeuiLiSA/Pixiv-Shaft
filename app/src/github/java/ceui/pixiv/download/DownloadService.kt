package ceui.pixiv.download

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.SQLException
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import ceui.lisa.core.Manager
import ceui.pixiv.ui.bulk.QueueDownloadManager
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/** 服务仅跟随已有下载，绝不 startAll 或重新入队，避免覆盖用户暂停、Wi-Fi 限制和冷启动确认。 */
@AndroidEntryPoint
class DownloadService : Service() {
    @Inject lateinit var foreground: DownloadForeground

    @Inject lateinit var queue: QueueDownloadManager

    @Inject lateinit var saver: ImagePageSaver

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notifications by lazy { DownloadNotifications(this) }
    private var wakeLock: PowerManager.WakeLock? = null
    private var promoted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == PAUSE) {
            foreground.pauseAll()
            if (!promoted) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (promoted) return START_NOT_STICKY

        // 即使很小的文件在服务创建前已下载完，也必须先履行 startForegroundService 的提升约定。
        try {
            ServiceCompat.startForeground(
                this,
                DownloadNotifications.ID,
                notifications.summary(),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
            )
        } catch (error: IllegalStateException) {
            foreground.promotionDenied(error)
            stopSelf(startId)
            return START_NOT_STICKY
        } catch (error: SecurityException) {
            foreground.promotionDenied(error)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        promoted = true
        scope.launch {
            foreground.active.collect { active ->
                if (!active) stopSelf()
            }
        }
        if (!foreground.active.value) return START_NOT_STICKY

        // 前台服务本身不阻止熄屏后 CPU 休眠。仅传输期间持有，带超时并在服务退出时立即释放。
        val lock = getSystemService(PowerManager::class.java)!!
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Shaft:ArtworkDownload")
            .apply { setReferenceCounted(false) }
        wakeLock = lock
        scope.launch {
            while (isActive) {
                lock.acquire(10 * 60_000L)
                delay(9 * 60_000L)
            }
        }
        scope.launch {
            // 高并发时可有每秒数百个进度回调。只在服务活跃期间按秒取一份快照。
            while (isActive) {
                try {
                    val completed = foreground.completed
                    val queuedWorks = withContext(Dispatchers.IO) { queue.remainingWorks() }
                    val pages = withContext(Dispatchers.Default) { Manager.get().foregroundPages() }
                    // 采样期间恰好完成了一项时，避免把旧的完成数和新的剩余数拼在一起。
                    if (completed == foreground.completed) {
                        notifications.update(downloadProgress(completed, queuedWorks, pages, saver.states.value.values))
                    }
                } catch (error: SQLException) {
                    Timber.w(error, "Cannot read remaining download count")
                }
                delay(1_000L)
            }
        }
        return START_NOT_STICKY
    }

    // Android 15+ 的 dataSync 后台额度耗尽。保留断点，等用户回到前台手动继续。
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        foreground.pauseAll()
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        if (promoted) stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val PAUSE = "ceui.pixiv.download.PAUSE_ALL"
    }
}
