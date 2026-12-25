package ceui.pixiv.ui.navigation.drawer

import ceui.lisa.BuildConfig
import ceui.pixiv.config.RemoteAppConfig
import ceui.pixiv.db.discovery.ProfileManager
import ceui.pixiv.session.SessionManager
import javax.inject.Inject

/**
 * 决定一个入口「有没有资格出现」的渠道 / 账号 / 服务端开关。
 *
 * 与用户自定义是两层：这里挡掉的入口在编辑态里也看不到（功能本身不存在），
 * 用户隐藏的入口则随时能从「已隐藏」里找回来。
 */
data class DrawerGates(
    val isLite: Boolean,
    val isDebug: Boolean,
    val discoveryReady: Boolean,
    val referralEnabled: Boolean,
    val feedbackEnabled: Boolean,
) {
    /** google play 渠道的 release 包为合规起见整段隐藏试验性入口。 */
    private val experimentalAllowed: Boolean get() = !isLite || isDebug

    fun allows(entry: DrawerEntry): Boolean = when (entry) {
        DrawerEntry.PUBLISH_ILLUST,
        DrawerEntry.ARTLISTS,
        DrawerEntry.COMMUNITY_FOLLOWS,
        DrawerEntry.EVENT_HISTORY,
        // 借号搜索在 google flavor 里整个不存在，Lite debug 也不能留一个查不到东西的入口
        DrawerEntry.USAGE,
        DrawerEntry.LOGIN_INVITE -> !isLite
        DrawerEntry.REFERRAL -> !isLite && referralEnabled
        DrawerEntry.NOTIFICATIONS,
        DrawerEntry.LOCAL_NOVEL,
        DrawerEntry.NETWORK_TEST -> experimentalAllowed
        DrawerEntry.DISCOVERY -> experimentalAllowed && discoveryReady
        DrawerEntry.LIQUID_GLASS_DEBUG -> isDebug
        DrawerEntry.DEVELOPER_FEEDBACK -> feedbackEnabled
        else -> true
    }
}

/** 读当前进程里各开关的即时值；什么时候该重读由宿主决定（回前台、换号、配置落地）。 */
class DrawerGatesSource @Inject constructor(
    private val sessionManager: SessionManager,
    private val remoteAppConfig: RemoteAppConfig,
    private val profileManager: ProfileManager,
) {
    fun current(): DrawerGates = DrawerGates(
        isLite = BuildConfig.IS_LITE,
        isDebug = BuildConfig.DEBUG,
        discoveryReady = profileManager.cached()?.isReady() == true,
        referralEnabled = remoteAppConfig.referralEnabled,
        feedbackEnabled = canMessageDeveloper(),
    )

    /** 与个人主页的私聊入口保持一致，单聊协议不允许向自己发消息。 */
    fun canMessageDeveloper(): Boolean {
        val uid = sessionManager.loggedInUid
        return !BuildConfig.IS_LITE && sessionManager.isLoggedIn && uid > 0L && uid != DEVELOPER_UID
    }

    companion object {
        /** meppoi */
        const val DEVELOPER_UID = 31660292L
    }
}
