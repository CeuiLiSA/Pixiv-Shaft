package ceui.pixiv.download

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 服务仅跟随已有下载，绝不 startAll 或重新入队，避免覆盖用户暂停、Wi-Fi 限制和冷启动确认。 */
@AndroidEntryPoint
class DownloadService : Service() {
    @Inject lateinit var foreground: DownloadForeground

    @Inject lateinit var notificationSettings: DownloadNotificationSettings

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notifications by lazy { DownloadNotifications(this) }
    private var wakeLock: PowerManager.WakeLock? = null
    private var promoted = false
    private var restartIfNeeded = false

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
                notifications.summary(showProgress = notificationSettings.state.value.showProgress),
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
        val keepAlive = notificationSettings.state.map { it.keepAlive }.distinctUntilChanged()
        scope.launch {
            combine(foreground.active, keepAlive) { active, enabled -> active && enabled }.collect { needed ->
                if (!needed) {
                    restartIfNeeded = true
                    stopSelf()
                }
            }
        }
        if (!foreground.active.value || !notificationSettings.state.value.keepAlive) return START_NOT_STICKY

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
            notificationSettings.state.map { state ->
                state.progressEnabled.takeIf { state.access == DownloadNotificationSettings.Access.AVAILABLE }
            }.distinctUntilChanged().collectLatest { showProgress ->
                when (showProgress) {
                    true -> {
                        notifications.resetProgress()
                        foreground.progressSnapshots().collect { progress ->
                            if (notificationSettings.state.value.showProgress) notifications.update(progress)
                        }
                    }
                    false -> notifications.showServiceStatus()
                    null -> Unit
                }
            }
        }
        return START_NOT_STICKY
    }

    // Android 15+ 的 dataSync 后台额度耗尽。保留断点，等用户回到前台手动继续。
    override fun onTimeout(startId: Int, fgsType: Int) {
        restartIfNeeded = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        foreground.pauseAll()
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        if (promoted) stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
        foreground.serviceDestroyed(restartIfNeeded)
    }

    companion object {
        const val PAUSE = "ceui.pixiv.download.PAUSE_ALL"
    }
}
