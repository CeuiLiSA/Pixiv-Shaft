package ceui.pixiv.ui.novel.reader.tts

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent

/** Google Play (Lite) 渠道不声明前台服务权限，TTS 仅在阅读页前台运行。 */
internal fun startNovelTtsService(appContext: Context, intent: Intent) {
    appContext.startService(intent)
}

internal fun promoteNovelTtsForeground(
    @Suppress("UNUSED_PARAMETER") service: Service,
    @Suppress("UNUSED_PARAMETER") notificationId: Int,
    @Suppress("UNUSED_PARAMETER") notification: Notification,
): Boolean = false

internal fun demoteNovelTtsForeground(@Suppress("UNUSED_PARAMETER") service: Service) = Unit
