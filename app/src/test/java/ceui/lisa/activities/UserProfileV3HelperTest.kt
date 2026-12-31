package ceui.lisa.activities

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.ContextThemeWrapper
import androidx.core.graphics.ColorUtils
import ceui.lisa.R
import ceui.lisa.models.ProfileBean
import ceui.pixiv.api.model.WebSocialLink
import ceui.pixiv.api.model.WebUserDetail
import ceui.pixiv.community.UserCommunitySummary
import ceui.pixiv.ui.user.UserTagSearchSheet
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class UserProfileV3HelperTest {

    @Test
    fun `formatCompactShort formats counts without awkward trailing zero`() {
        assertEquals("0", UserProfileV3Helper.formatCompactShort(-5))
        assertEquals("0", UserProfileV3Helper.formatCompactShort(0))
        assertEquals("747", UserProfileV3Helper.formatCompactShort(747))
        assertEquals("1k", UserProfileV3Helper.formatCompactShort(1_000))
        assertEquals("1.6k", UserProfileV3Helper.formatCompactShort(1_642))
        assertEquals("2k", UserProfileV3Helper.formatCompactShort(2_050))
        assertEquals("9.9k", UserProfileV3Helper.formatCompactShort(9_999))
        assertEquals("12k", UserProfileV3Helper.formatCompactShort(12_480))
    }

    @Test
    fun `formatMetricValue groups below 10k and compacts at 10k+`() {
        assertEquals("2,719", UserProfileV3Helper.formatMetricValue(2_719, Locale.US))
        assertEquals("9,999", UserProfileV3Helper.formatMetricValue(9_999, Locale.US))
        assertEquals("10k", UserProfileV3Helper.formatMetricValue(10_000, Locale.US))
        assertEquals("12.4k", UserProfileV3Helper.formatMetricValue(12_480, Locale.US))
    }

    @Test
    fun `buildBentoMetrics preserves all business metrics across self and community states`() {
        val noCommunity = UserProfileV3Helper.buildBentoMetrics(
            isSelf = false,
            totalWorks = 2_719,
            totalFollowing = 296,
            totalMypixiv = 18,
            totalPublicBookmarks = 1_280,
            community = null,
        )
        assertEquals(
            listOf(
                UserBentoMetric(UserBentoMetricKind.WORKS, 2_719),
                UserBentoMetric(UserBentoMetricKind.FOLLOWING, 296),
                UserBentoMetric(UserBentoMetricKind.MYPIXIV, 18),
                UserBentoMetric(UserBentoMetricKind.PUBLIC_BOOKMARKS, 1_280),
            ),
            noCommunity,
        )

        val withCommunity = UserProfileV3Helper.buildBentoMetrics(
            isSelf = false,
            totalWorks = 2_719,
            totalFollowing = 296,
            totalMypixiv = 18,
            totalPublicBookmarks = 1_280,
            community = UserCommunitySummary(uid = 1L, followerCount = 1_482, artlistCount = 3),
        )
        assertEquals(
            listOf(
                UserBentoMetric(UserBentoMetricKind.WORKS, 2_719),
                UserBentoMetric(UserBentoMetricKind.FOLLOWING, 296),
                UserBentoMetric(UserBentoMetricKind.MYPIXIV, 18),
                UserBentoMetric(UserBentoMetricKind.COMMUNITY_FOLLOWERS, 1_482),
            ),
            withCommunity,
        )

        val selfWithCommunity = UserProfileV3Helper.buildBentoMetrics(
            isSelf = true,
            totalWorks = 26,
            totalFollowing = 512,
            totalMypixiv = 9,
            totalPublicBookmarks = 2_490,
            community = UserCommunitySummary(uid = 2L, followingCount = 128, followerCount = 3_290),
        )
        assertEquals(
            listOf(
                UserBentoMetric(UserBentoMetricKind.FOLLOWING, 512),
                UserBentoMetric(UserBentoMetricKind.MYPIXIV, 9),
                UserBentoMetric(UserBentoMetricKind.COMMUNITY_FOLLOWING, 128),
                UserBentoMetric(UserBentoMetricKind.COMMUNITY_FOLLOWERS, 3_290),
            ),
            selfWithCommunity,
        )
    }

    @Test
    fun `pickTagSearchCategory follows active tab and falls back to non-empty work type`() {
        assertEquals(
            UserTagSearchSheet.CATEGORY_MANGA,
            UserProfileV3Helper.pickTagSearchCategory("MANGA_SERIES", 100, 10, 5),
        )
        assertEquals(
            UserTagSearchSheet.CATEGORY_NOVELS,
            UserProfileV3Helper.pickTagSearchCategory("NOVEL", 100, 10, 5),
        )
        assertEquals(
            UserTagSearchSheet.CATEGORY_NOVELS,
            UserProfileV3Helper.pickTagSearchCategory("INFO", 0, 0, 48),
        )
        assertEquals(
            UserTagSearchSheet.CATEGORY_MANGA,
            UserProfileV3Helper.pickTagSearchCategory("COLLECTION", 0, 12, 48),
        )
    }

    @Test
    fun `collectSocialLinks merges and deduplicates App and Web links cleanly`() {
        val profile = ProfileBean().apply {
            twitter_account = "aotsuki_minato"
            twitter_url = "https://twitter.com/aotsuki_minato"
            webpage = "https://aotsuki.studio/"
            pawoo_url = "https://pawoo.net/@aotsuki"
        }
        val web = WebUserDetail(
            webpage = "https://aotsuki.studio",
            social = linkedMapOf(
                "twitter" to WebSocialLink("https://twitter.com/aotsuki_minato/"),
                "youtube" to WebSocialLink("https://www.youtube.com/@aotsuki"),
                "instagram" to WebSocialLink("https://www.instagram.com/aotsuki.illust"),
            ),
        )
        val links = UserProfileV3Helper.collectSocialLinks(profile, web)
        assertEquals(5, links.size)
        assertEquals(listOf("twitter", "webpage", "pawoo", "youtube", "instagram"), links.map { it.platformKey })
        assertEquals("@aotsuki_minato", links[0].label)
        assertEquals("aotsuki.studio", links[1].label)
        assertEquals("youtube.com/@aotsuki", links[3].hostHint)
    }

    @Test
    fun `semantic pill palettes satisfy WCAG AA 4_5 contrast in both light and dark modes`() {
        val bgLight = 0xFFFAFAFA.toInt()
        val bgDark = 0xFF08080C.toInt()

        for (isDark in listOf(false, true)) {
            val baseBg = if (isDark) bgDark else bgLight
            val palettes = listOf(
                "official" to UserProfileV3Helper.officialPillPalette(isDark),
                "premium" to UserProfileV3Helper.premiumPillPalette(isDark),
                "request" to UserProfileV3Helper.requestPillPalette(isDark),
                "danger" to UserProfileV3Helper.dangerBannerPalette(isDark),
            )
            for ((name, p) in palettes) {
                val compositedBg = ColorUtils.compositeColors(p.fill, baseBg)
                val ratio = ColorUtils.calculateContrast(p.text, compositedBg)
                assertTrue(
                    "Contrast too low for $name (isDark=$isDark): $ratio",
                    ratio >= 4.5,
                )
            }
        }
    }

    @Test
    fun `UserProfileSkeletonView lays out and draws cleanly on standard and narrow screens`() {
        val themed = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme_Index0)
        val skeleton = UserProfileSkeletonView(themed)
        for (widthPx in listOf(1080, 720, 320)) {
            skeleton.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(widthPx, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(2200, android.view.View.MeasureSpec.EXACTLY),
            )
            skeleton.layout(0, 0, widthPx, 2200)
            val bmp = Bitmap.createBitmap(widthPx, 2200, Bitmap.Config.ARGB_8888)
            skeleton.draw(Canvas(bmp))
            bmp.recycle()
        }
        skeleton.setSelfProfile(true)
        assertEquals(320, skeleton.width)
    }
}
