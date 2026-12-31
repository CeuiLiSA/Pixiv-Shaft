package ceui.pixiv.download

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.core.DownloadItem
import ceui.pixiv.api.model.Illust
import ceui.pixiv.ui.bulk.UgoiraInFlight
import ceui.pixiv.ui.bulk.UgoiraPhase
import ceui.pixiv.ui.download.DownloadManagerV3Fragment
import ceui.pixiv.ui.navigation.TemplateRoute

internal data class TransferProgress(
    val key: String,
    val label: String,
    val percent: Int?,
    val phase: UgoiraPhase? = null,
)

private fun Illust.notificationLabel(page: Int): String {
    val prefix = if (page_count > 1) "P${page + 1} · " else ""
    return prefix + (title?.takeIf { it.isNotBlank() } ?: id.toString())
}

internal fun progressRows(
    items: List<DownloadItem>,
    animations: List<UgoiraInFlight>,
    singles: Collection<ImagePageSaver.PageState>,
): List<TransferProgress> = buildList {
    for (item in items) {
        if (item.state != DownloadItem.DownloadState.DOWNLOADING) continue
        // 共享图片加载可能只给百分比。未知长度且没收到百分比时用不定进度。
        val percent = item.nonius.takeIf { it > 0 || item.totalSize > 0 }
        add(TransferProgress(item.uuid, item.illust.notificationLabel(item.index), percent))
    }
    for (animation in animations) {
        add(TransferProgress("ugoira-${animation.rowId}", animation.bean.notificationLabel(0), null, animation.phase))
    }
    for (page in singles) {
        if (page !is ImagePageSaver.PageState.Saving) continue
        val percent = page.percent.takeIf { it > 0 || page.totalBytes > 0 }
        add(TransferProgress("save-${page.illust.id}-${page.page}", page.illust.notificationLabel(page.page), percent))
    }
}

/** 单任务直接用前台通知；并发时它变成分组摘要，每个在传文件各有一条可展开的原生进度条。 */
internal class DownloadNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)!!
    private val children = mutableMapOf<String, TransferProgress>()
    private val open = PendingIntent.getActivity(
        context,
        ID,
        Intent(context, TemplateActivity::class.java)
            .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.DOWNLOAD_MANAGER.key)
            .putExtra(DownloadManagerV3Fragment.EXTRA_SHOW_ACTIVE, true)
            .putExtra("hideStatusBar", true),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    private val pause = PendingIntent.getService(
        context,
        ID,
        Intent(context, DownloadService::class.java).setAction(DownloadService.PAUSE),
        PendingIntent.FLAG_IMMUTABLE,
    )

    init {
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.dlmgr_title), NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun base() = NotificationCompat.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_file_download_black_24dp)
        .setContentTitle(context.getString(R.string.now_downloading))
        .setContentIntent(open)
        .setOngoing(true)
        .setShowWhen(false)
        .setOnlyAlertOnce(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)

    private fun NotificationCompat.Builder.progress(row: TransferProgress): NotificationCompat.Builder {
        val phase = when (row.phase) {
            UgoiraPhase.QUEUED -> R.string.dlmgr_active_size_waiting
            UgoiraPhase.FETCH_META -> R.string.now_loading
            UgoiraPhase.EXTRACT, UgoiraPhase.ENCODE -> R.string.history_device_wait
            UgoiraPhase.INTERPOLATE -> R.string.ugoira_interpolating
            else -> R.string.now_downloading
        }
        val percent = row.percent?.coerceIn(0, 100)
        // 系统折叠进度通知时会隐藏正文，只保留标题和进度条。
        val status = context.getString(phase)
        return setContentTitle(if (percent == null) status else "$percent% · ${row.label}")
            .setContentText(if (percent == null) row.label else status)
            .setProgress(100, percent ?: 0, percent == null)
            .setPublicVersion(base().build())
    }

    fun summary(rows: List<TransferProgress>): Notification {
        val builder = base()
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(R.drawable.ic_v3_pause_all_24, context.getString(R.string.dlmgr_active_action_pause_all), pause)
        when (rows.size) {
            0 -> builder.setProgress(0, 0, true)
            1 -> builder.progress(rows.first())
            else -> builder.setGroup(CHANNEL).setGroupSummary(true)
                .setContentTitle(context.getString(R.string.dlmgr_active_status_downloading_n, rows.size))
                .setContentText(context.getString(R.string.dlmgr_title))
        }
        return builder.build()
    }

    private var lastSummary: List<TransferProgress>? = null

    fun update(rows: List<TransferProgress>) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (lastSummary?.size != rows.size || (rows.size == 1 && lastSummary != rows)) {
            manager.notify(ID, summary(rows))
            lastSummary = rows
        }
        val grouped = if (rows.size > 1) rows else emptyList()
        for (key in children.keys - grouped.map { it.key }.toSet()) {
            manager.cancel(key, ID)
            children.remove(key)
        }
        for (row in grouped) {
            if (children[row.key] == row) continue
            val notification = base().progress(row).setGroup(CHANNEL)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
                .build()
            manager.notify(row.key, ID, notification)
            children[row.key] = row
        }
    }

    fun clearChildren() {
        for (key in children.keys) manager.cancel(key, ID)
        children.clear()
    }

    companion object {
        const val ID = 0x444C00
        private const val CHANNEL = "artwork_downloads"
    }
}
