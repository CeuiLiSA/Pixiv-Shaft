package ceui.pixiv.db

import android.app.Activity
import android.content.Context
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.pixiv.banner.BannerAction
import ceui.pixiv.banner.BannerCategory
import ceui.pixiv.banner.BannerDisplayPolicy
import ceui.pixiv.banner.BannerIcon
import ceui.pixiv.banner.BannerPriority
import ceui.pixiv.banner.BannerRequest
import ceui.pixiv.banner.host.InAppBanners
import ceui.pixiv.ui.navigation.TemplateRoute
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import timber.log.Timber

/**
 * 非当前页面引发数据库卡顿/长排队时的横幅提示（Hilt `@Singleton`）。
 *
 * 与旧版不可取消弹窗 [DbStallDialog] 不同：后台任务或已离开页面触发的慢查询不阻塞用户
 * 当前的浏览/阅读操作，改为顶部横幅提示「本地数据库耗时异常」+「发生了什么」，点击直达
 * 异常记录页 (`shaft://db-stall-logs`)。
 */
@Singleton
class DbStallBanner @Inject constructor(
    @ApplicationContext private val appContext: Context,
) {

    @Volatile
    private var pending = false

    fun show(activity: Activity?) {
        if (activity == null || isViewingRecordsPage(activity)) return
        if (!InAppBanners.isReady()) {
            pending = true
            return
        }
        enqueueNow()
    }

    fun onBannerReady() {
        if (!pending) return
        pending = false
        val current = InAppBanners.currentActivity() ?: return
        if (isViewingRecordsPage(current)) return
        enqueueNow()
    }

    fun dismissQuietly() {
        pending = false
        if (!InAppBanners.isReady()) return
        runCatching { InAppBanners.manager.dismiss(BANNER_ID) }
    }

    private fun enqueueNow() {
        runCatching {
            InAppBanners.manager.enqueue(
                BannerRequest.Text(
                    id = BANNER_ID,
                    title = appContext.getString(R.string.db_stall_banner_title),
                    icon = BannerIcon.Resource(R.mipmap.ic_launcher),
                    action = BannerAction(
                        label = appContext.getString(R.string.db_stall_banner_action),
                        deepLink = DEEP_LINK,
                    ),
                    dedupKey = BANNER_ID,
                    priority = BannerPriority.HIGH,
                    category = BannerCategory.System,
                    policy = BannerDisplayPolicy.Replace,
                    autoDismissMillis = AUTO_DISMISS_MS,
                    deepLink = DEEP_LINK,
                ),
            )
        }.onFailure {
            Timber.tag(TAG).w(it, "数据库异常 banner 入队失败")
        }
    }

    private fun isViewingRecordsPage(activity: Activity?): Boolean {
        val template = activity as? TemplateActivity ?: return false
        return template.intent?.getStringExtra(TemplateActivity.EXTRA_FRAGMENT) ==
            TemplateRoute.DB_STALL_RECORDS.key
    }

    companion object {
        private const val TAG = "DbCallTracker"
        const val BANNER_ID = "db-stall-abnormal"
        const val HOST = "db-stall-logs"
        const val DEEP_LINK = "shaft://$HOST"
        private const val AUTO_DISMISS_MS = 8_000L
    }
}
