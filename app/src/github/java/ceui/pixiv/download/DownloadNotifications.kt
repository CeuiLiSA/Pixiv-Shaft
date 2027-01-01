package ceui.pixiv.download

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.core.DownloadItem
import ceui.pixiv.ui.download.DownloadManagerV3Fragment
import ceui.pixiv.ui.navigation.TemplateRoute

internal data class DownloadProgress(
    val completed: Long,
    val remaining: Int,
    val singlePercent: Int? = null,
) {
    val total: Long get() = completed + remaining
    val percent: Int get() = singlePercent ?: (100 * completed / total).toInt()
}

internal fun downloadProgress(
    completed: Long,
    queuedWorks: Int,
    pages: List<DownloadItem>,
    singles: Collection<ImagePageSaver.PageState>,
): DownloadProgress? {
    // 批量静图的所有页和动图均已包含在队列行数中。普通下载和单页保存各按一页计。
    // 整队暂停后用户可单独继续某页，此时没有队列行参与计数，按实际放行的页显示。
    val direct = if (queuedWorks == 0) pages else pages.filterNot { it.isSilent }
    val saving = singles.filterIsInstance<ImagePageSaver.PageState.Saving>()
    val remaining = queuedWorks + direct.size + saving.size
    if (remaining == 0) return null

    // 只有整个任务是单文件时才显示文件进度，防止并发数降到 1 时进度条跳回页内进度。
    val percent = if (completed == 0L && remaining == 1) {
        val file = direct.singleOrNull() ?: pages.singleOrNull()?.takeIf { queuedWorks == 1 && it.illust.page_count == 1 }
        file?.let { item -> item.nonius.takeIf { it > 0 || item.totalSize > 0 } }
            ?: saving.singleOrNull()?.let { page -> page.percent.takeIf { it > 0 || page.totalBytes > 0 } }
    } else {
        null
    }
    return DownloadProgress(completed, remaining, percent?.coerceIn(0, 100))
}

/** 服务通知与独立进度通知各自使用固定 ID，切换保活时可以安全清理已退出的通知。 */
internal class DownloadNotifications(private val context: Context) {
    private val manager = DownloadNotificationSettings.registerDownloadChannel(context)
    private val startedAt = System.currentTimeMillis()
    private var lastProgress: DownloadProgress? = null
    private var lastPostedAt = 0L
    private val open = PendingIntent.getActivity(
        context,
        ID,
        Intent(context, TemplateActivity::class.java)
            .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.DOWNLOAD_MANAGER.key)
            .putExtra(DownloadManagerV3Fragment.EXTRA_SHOW_ACTIVE, true)
            .putExtra("hideStatusBar", true),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    private val pause by lazy {
        PendingIntent.getService(
            context,
            ID,
            Intent(context, DownloadService::class.java).setAction(DownloadService.PAUSE),
            PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun base() = NotificationCompat.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_file_download_black_24dp)
        .setContentTitle(context.getString(R.string.now_downloading))
        .setContentIntent(open)
        .setOngoing(true)
        .setWhen(startedAt)
        .setShowWhen(false)
        .setOnlyAlertOnce(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)

    fun summary(progress: DownloadProgress? = null, showProgress: Boolean = true, ordinary: Boolean = false): Notification {
        val builder = base()
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (!showProgress) {
            return builder.setContentTitle(context.getString(R.string.download_foreground_status))
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setSilent(true)
                .build()
        }
        if (progress != null) {
            // Android 折叠进度通知时会隐藏正文，三个数字都放在标题里。
            val title = if (progress.singlePercent != null) {
                context.getString(R.string.download_progress_single, progress.percent, 100 - progress.percent)
            } else {
                context.getString(R.string.download_progress_items, progress.total, progress.completed, progress.remaining)
            }
            builder.setContentTitle(title)
                .setContentText(context.getString(R.string.now_downloading))
                .setPublicVersion(base().build())
        }
        if (ordinary) {
            builder.setTimeoutAfter(30_000L)
        } else {
            builder.addAction(R.drawable.ic_v3_pause_all_24, context.getString(R.string.dlmgr_active_action_pause_all), pause)
        }
        return builder.setProgress(100, progress?.percent ?: 0, false).build()
    }

    fun update(progress: DownloadProgress?, id: Int = ID) {
        // 独立通知带有效期，进程被系统结束也会消失。传输仍在进行时只低频续期。
        val ordinary = id == ORDINARY_ID
        val now = SystemClock.elapsedRealtime()
        if (progress == null || (progress == lastProgress && (!ordinary || now - lastPostedAt < 10_000L))) return
        post(id, summary(progress, ordinary = ordinary))
        lastProgress = progress
        lastPostedAt = now
    }

    fun showServiceStatus() {
        resetProgress()
        post(ID, summary(showProgress = false))
    }

    fun resetProgress() {
        lastProgress = null
    }

    fun cancelOrdinary() = manager.cancel(ORDINARY_ID)

    @SuppressLint("MissingPermission") // 调用端只在已缓存的通知状态可用时发布更新。
    private fun post(id: Int, notification: Notification) {
        manager.notify(id, notification)
    }

    companion object {
        const val ID = 0x444C00
        const val ORDINARY_ID = ID + 1
        private const val CHANNEL = DownloadNotificationSettings.CHANNEL_ID
    }
}
