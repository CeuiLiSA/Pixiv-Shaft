package ceui.pixiv.session

import ceui.pixiv.login.PixivOAuthUser
import ceui.pixiv.nana7mi.session.MembershipPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 上报给借号池的 `is_premium` 该听谁的。
 *
 * 背景：这个值原本是**登录那一刻冻下来的**，之后没有任何一条路径会再读一次 ——
 * `applyTokenRefresh` 明说保留旧 metadata，静默同步只合并 user/detail 的 `user` 对象
 * （那里面根本没有 is_premium，真值在同一份响应的 `profile` 里），而 TokenInterceptor
 * 上报的又是 [ceui.lisa.utils.Local] 那份连静默同步都收不到的 SharedPreferences 副本。
 * 于是会员过期后一直报「有会员」——号继续被派发出去，借到的人白花一次额度，然后降级；
 * 登录后才买的会员一直报「没有会员」——自己的号进不了池子。
 */
class SessionPremiumReportTest {

    /**
     * 刷新响应只能替它自己指名的那个账号说话 —— 和借号那支共用 `pixiv-premium-session` 的
     * [MembershipPolicy.attribute]，两处不会漂移。
     */
    @Test
    fun `a refresh only speaks for the account it names`() {
        val uid = 31660292L
        fun freshMembership(user: PixivOAuthUser?, expectedUid: Long): Boolean? =
            MembershipPolicy.attribute(user?.id, expectedUid, user?.isPremium)

        assertEquals(true, freshMembership(PixivOAuthUser(uid, "n", "a", isPremium = true), uid))
        assertNull(freshMembership(PixivOAuthUser(999L, "n", "a", isPremium = false), uid))
        // id 缺失/非数字时 pixiv-login 填 0，绑不到本账号
        assertNull(freshMembership(PixivOAuthUser(0L, "n", "a", isPremium = false), uid))
        // expectedUid <= 0（未登录/会话未加载完）也由 MembershipPolicy.attribute 直接拒绝，不会 0 == 0 误判
        assertNull(freshMembership(PixivOAuthUser(0L, "n", "a", isPremium = false), 0L))
    }
}
