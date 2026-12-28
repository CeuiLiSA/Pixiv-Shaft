package ceui.pixiv.ui.discovery

import ceui.pixiv.session.SessionManager
import com.tencent.mmkv.MMKV

/** 网页的收藏状态必须属于执行收藏操作的 App 账号。只约束官网发现，不改变其他网页功能。 */
internal object WebDiscoverySession {
    private val loggedInSession = Regex("""(\d+)_.+""")

    val isCurrentAccount: Boolean
        get() = matchesAccount(
            MMKV.defaultMMKV().getString(SessionManager.COOKIE_KEY, ""),
            SessionManager.loggedInUid,
        )

    fun matchesAccount(cookie: String?, appUid: Long): Boolean {
        if (appUid <= 0L) return false
        val session = sessionOf(cookie) ?: return false
        val webUid = loggedInSession.matchEntire(session)?.groupValues?.get(1)?.toLongOrNull()
        return webUid == appUid
    }

    /**
     * 两份 cookie 是否属于同一次登录。只比 PHPSESSID：整串里还有统计、Cloudflare 等随页面加载
     * 不断变化的值，按整串比会把同一份会话误当成换了登录。
     */
    fun isSameSession(first: String?, second: String?): Boolean {
        val session = sessionOf(first) ?: return false
        return session == sessionOf(second)
    }

    // 与 WebHeaderInterceptor 发出的 cookie 完全一致，避免重复 PHPSESSID 的判断分歧。
    private fun sessionOf(cookie: String?): String? =
        SessionManager.normalizeWebCookie(cookie).split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("PHPSESSID=") }
            ?.substringAfter('=')
}
