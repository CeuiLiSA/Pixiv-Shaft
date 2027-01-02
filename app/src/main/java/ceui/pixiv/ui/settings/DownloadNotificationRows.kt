package ceui.pixiv.ui.settings

import android.app.Activity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.pixiv.download.DownloadNotificationSettings
import ceui.pixiv.download.DownloadNotificationSettings.Access
import ceui.pixiv.widgets.M3SetRowView
import kotlinx.coroutines.launch

object DownloadNotificationRows {
    @JvmStatic
    fun bind(
        owner: LifecycleOwner,
        activity: Activity,
        progress: M3SetRowView,
        keepAlive: M3SetRowView,
        settings: DownloadNotificationSettings,
        requestPermission: Runnable,
    ) {
        progress.isEnabled = false
        keepAlive.isEnabled = false
        progress.setOnClickListener {
            when (val access = settings.state.value.access) {
                Access.AVAILABLE -> progress.toggleButton().performClick()
                Access.REQUEST -> requestPermission.run()
                Access.APP_SETTINGS, Access.CHANNEL_SETTINGS -> settings.openSystemSettings(activity, access)
                Access.CHECKING -> Unit
            }
        }

        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                settings.state.collect { state ->
                    // 渲染检查结果不回写用户偏好。
                    progress.setOnCheckedChangeListener(null)
                    keepAlive.setOnCheckedChangeListener(null)
                    progress.isChecked = state.progressEnabled
                    keepAlive.isChecked = state.keepAlive
                    progress.setOnCheckedChangeListener { _, checked -> settings.setProgressEnabled(checked) }
                    keepAlive.setOnCheckedChangeListener { _, checked -> settings.setKeepAlive(checked) }
                    val status = when (state.access) {
                        Access.REQUEST, Access.APP_SETTINGS -> R.string.download_progress_notification_no_permission
                        Access.CHANNEL_SETTINGS -> R.string.download_progress_notification_channel_disabled
                        else -> 0
                    }
                    val description = when (state.access) {
                        Access.REQUEST -> R.string.download_progress_notification_request_description
                        Access.APP_SETTINGS, Access.CHANNEL_SETTINGS -> R.string.download_progress_notification_settings_description
                        Access.AVAILABLE -> if (state.progressEnabled) 0 else R.string.download_progress_notification_off_description
                        Access.CHECKING -> 0
                    }
                    progress.setToggleStatus(status)
                    progress.setDescription(description)
                    progress.isEnabled = state.ready
                    keepAlive.isEnabled = state.ready
                }
            }
        }
    }
}
