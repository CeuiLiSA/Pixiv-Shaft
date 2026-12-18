package ceui.pixiv.ui.novel.reader.tts

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.content.ContextCompat

internal fun startNovelTtsService(appContext: Context, intent: Intent) {
    ContextCompat.startForegroundService(appContext, intent)
}

internal fun promoteNovelTtsForeground(
    service: Service,
    notificationId: Int,
    notification: Notification,
): Boolean {
    if (Build.VERSION.SDK_INT >= 29) {
        service.startForeground(
            notificationId,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
    } else {
        service.startForeground(notificationId, notification)
    }
    return true
}

internal fun demoteNovelTtsForeground(service: Service) {
    service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
}
