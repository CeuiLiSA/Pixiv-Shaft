package ceui.pixiv.ui.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebLoginRedirectGuardTest {

    @Test
    fun `same url repeated within window triggers once until reset`() {
        val guard = WebLoginRedirectGuard(
            windowMs = 10_000L,
            sameUrlThreshold = 4,
            totalRedirectThreshold = 10,
        )
        assertFalse(guard.recordNavigation("https://accounts.pixiv.net/login?a=1", 0L))
        assertFalse(guard.recordNavigation("https://accounts.pixiv.net/login?a=2", 1_000L))
        assertFalse(guard.recordNavigation("https://accounts.pixiv.net/login?a=3", 2_000L))
        assertTrue(guard.recordNavigation("https://accounts.pixiv.net/login?a=4", 3_000L))
        // 触发后不重复返回 true
        assertFalse(guard.recordNavigation("https://accounts.pixiv.net/login?a=5", 4_000L))

        guard.reset()
        assertFalse(guard.recordNavigation("https://accounts.pixiv.net/login?a=6", 5_000L))
    }

    @Test
    fun `events outside window do not accumulate`() {
        val guard = WebLoginRedirectGuard(
            windowMs = 5_000L,
            sameUrlThreshold = 4,
            totalRedirectThreshold = 10,
        )
        assertFalse(guard.recordNavigation("https://accounts.pixiv.net/login", 0L))
        assertFalse(guard.recordNavigation("https://accounts.pixiv.net/login", 2_000L))
        assertFalse(guard.recordNavigation("https://accounts.pixiv.net/login", 4_000L))
        assertFalse(guard.recordNavigation("https://accounts.pixiv.net/login", 6_000L))
        assertFalse(guard.recordNavigation("https://accounts.pixiv.net/login", 8_000L))
    }

    @Test
    fun `alternating urls hit total threshold`() {
        val guard = WebLoginRedirectGuard(
            windowMs = 10_000L,
            sameUrlThreshold = 4,
            totalRedirectThreshold = 6,
        )
        assertFalse(guard.recordNavigation("https://accounts.pixiv.net/login", 0L))
        assertFalse(guard.recordNavigation("https://www.pixiv.net/", 500L))
        assertFalse(guard.recordNavigation("https://accounts.pixiv.net/oauth/1", 1_000L))
        assertFalse(guard.recordNavigation("https://accounts.pixiv.net/oauth/2", 1_500L))
        assertFalse(guard.recordNavigation("https://www.pixiv.net/en", 2_000L))
        assertTrue(guard.recordNavigation("https://accounts.pixiv.net/oauth/3", 2_500L))
    }

    @Test
    fun `normalizeUrl strips query fragment and trailing slash`() {
        assertEquals(
            "https://accounts.pixiv.net/login",
            WebLoginRedirectGuard.normalizeUrl("https://ACCOUNTS.PIXIV.NET/login/?return_to=abc#top"),
        )
        assertNull(WebLoginRedirectGuard.normalizeUrl("about:blank"))
        assertNull(WebLoginRedirectGuard.normalizeUrl("javascript:void(0)"))
        assertNull(WebLoginRedirectGuard.normalizeUrl(null))
    }

    @Test
    fun `isPixivWebUrl matches host instead of return_to parameter`() {
        assertTrue(isPixivWebUrl("https://www.pixiv.net/"))
        assertTrue(isPixivWebUrl("https://www.pixiv.net"))
        assertTrue(isPixivWebUrl("https://www.pixiv.net/en/?from=login"))
        assertFalse(isPixivWebUrl("https://accounts.pixiv.net/post-redirect?return_to=https%3A%2F%2Fwww.pixiv.net%2F"))
        assertFalse(isPixivWebUrl("https://www.pixiv.net.example.com/"))
        assertFalse(isPixivWebUrl(null))
    }
}
