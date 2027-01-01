package ceui.pixiv.download

import javax.inject.Inject

/** Lite 不注册下载前台服务，也不订阅下载进度或申请通知权限。 */
class DownloadForeground @Inject constructor() {
    fun onAppForegrounded() = Unit
    fun onActivityResumed() = Unit
}
