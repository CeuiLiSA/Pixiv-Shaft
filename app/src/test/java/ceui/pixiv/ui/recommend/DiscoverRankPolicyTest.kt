package ceui.pixiv.ui.recommend

import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.ui.artlist.ArtlistNavigation
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.usage.MembershipTier
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoverRankPolicyTest {

    private data class DummyItem(val id: Int) : FeedItem {
        override val feedKey: Any get() = id
    }

    private data class DummyHeader(val tag: String) : FeedItem {
        override val feedKey: Any get() = "header:$tag"
    }

    @Test
    fun `discovery ranking routes match exact Free, PRO, and MAX tier assignments`() {
        val freeRoutes = listOf(
            TemplateRoute.DAILY_RECOMMENDATIONS,
            TemplateRoute.BOOKMARK_RANK,
            TemplateRoute.VIEW_RANK,
            TemplateRoute.ARTIST_RANK,
            TemplateRoute.SFW_RANK,
            TemplateRoute.AI_RANK,
            TemplateRoute.RECENT_RECOMMEND,
            TemplateRoute.SITE_RECOMMEND,
        )
        freeRoutes.forEach { route ->
            assertEquals("$route should be FREE", MembershipTier.FREE, DiscoverRankPolicy.requiredTierOf(route))
            assertEquals("$route should have no gate spec", null, DiscoverRankPolicy.specOf(route))
        }

        val proRoutes = listOf(
            TemplateRoute.MONTH_RANK,
            TemplateRoute.SERIES_RANK,
            TemplateRoute.WALLPAPER_RANK,
            TemplateRoute.UGOIRA_RANK,
            TemplateRoute.NOVEL_LENGTH_RANK,
            TemplateRoute.TRENDING_ARTISTS,
            TemplateRoute.CORPUS_SEARCH,
        )
        proRoutes.forEach { route ->
            assertEquals("$route should be PRO", MembershipTier.PRO, DiscoverRankPolicy.requiredTierOf(route))
        }

        val maxRoutes = listOf(
            TemplateRoute.TAG_RANK,
            TemplateRoute.TAG_CONSTELLATION,
            TemplateRoute.CORPUS_LIBRARY,
            TemplateRoute.CORPUS_TAG_DETAIL,
            TemplateRoute.CORPUS_ARTIST_WORKS,
            TemplateRoute.ARTIST_HUB,
            TemplateRoute.ARTIST_AVG_RANK,
            TemplateRoute.YEAR_RANK,
            TemplateRoute.CONSISTENT_ARTISTS,
            TemplateRoute.CONVERSION_WORKS,
            TemplateRoute.SINGLE_WORKS,
            TemplateRoute.GALLERY_WORKS,
            TemplateRoute.RISING_WORKS,
            TemplateRoute.UGOIRA_WORKS,
            TemplateRoute.SERIES_WORKS,
            TemplateRoute.NOVEL_WORKS,
        )
        maxRoutes.forEach { route ->
            assertEquals("$route should be MAX", MembershipTier.MAX, DiscoverRankPolicy.requiredTierOf(route))
        }

        assertEquals(proRoutes.size + maxRoutes.size, DiscoverRankPolicy.allGatedSpecs().size)
    }

    @Test
    fun `sliceForPreview caps single-page large catalog like 200 corpus tags and flags gate`() {
        val all200 = (1..200).map(::DummyItem)
        val slice = DiscoverRankPolicy.sliceForPreview(
            visibleItems = all200,
            reachedEnd = true,
            previewLimit = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
        )
        assertEquals(30, slice.items.size)
        assertEquals(30, slice.previewContentCount)
        assertTrue(slice.hasMoreBehindGate)
    }

    @Test
    fun `sliceForPreview keeps full 30-item first page and flags gate when next page exists`() {
        val page1 = (1..30).map(::DummyItem)
        val slice = DiscoverRankPolicy.sliceForPreview(
            visibleItems = page1,
            reachedEnd = false,
            previewLimit = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
        )
        assertEquals(30, slice.items.size)
        assertEquals(30, slice.previewContentCount)
        assertTrue(slice.hasMoreBehindGate)
    }

    @Test
    fun `sliceForPreview hides gate when entire sparse ranking fits within preview and reached end`() {
        val sparse = (1..8).map(::DummyItem)
        val slice = DiscoverRankPolicy.sliceForPreview(
            visibleItems = sparse,
            reachedEnd = true,
            previewLimit = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
        )
        assertEquals(8, slice.items.size)
        assertEquals(8, slice.previewContentCount)
        assertFalse(slice.hasMoreBehindGate)
    }

    @Test
    fun `sliceForPreview keeps gate when filtered page has fewer than 30 items but more pages exist`() {
        val filtered = (1..12).map(::DummyItem)
        val slice = DiscoverRankPolicy.sliceForPreview(
            visibleItems = filtered,
            reachedEnd = false,
            previewLimit = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
        )
        assertEquals(12, slice.items.size)
        assertEquals(12, slice.previewContentCount)
        assertTrue(slice.hasMoreBehindGate)
    }

    @Test
    fun `sliceForPreview excludes auxiliary headers from preview content count`() {
        val items: List<FeedItem> = listOf(DummyHeader("notice")) + (1..35).map(::DummyItem)
        val slice = DiscoverRankPolicy.sliceForPreview(
            visibleItems = items,
            reachedEnd = false,
            previewLimit = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
            isAuxiliaryItem = { it is DummyHeader },
        )
        assertEquals(31, slice.items.size)
        assertEquals(30, slice.previewContentCount)
        assertTrue(slice.items.first() is DummyHeader)
        assertTrue(slice.hasMoreBehindGate)
    }

    @Test
    fun `all gated rankings share uniform 30-item first-page preview limit`() {
        assertEquals(30, DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT)
        DiscoverRankPolicy.allGatedSpecs().forEach { spec ->
            assertEquals(
                "${spec.route} should use uniform 30-item preview limit",
                DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
                spec.previewLimit,
            )
        }
    }

    @Test
    fun `checkout entry identifiers stay within pixshaft-api 32-char clientField limit`() {
        DiscoverRankPolicy.allGatedSpecs().forEach { spec ->
            val entry = "rank_gate:${spec.route.name.lowercase(Locale.ROOT)}"
            assertTrue("checkout entry '$entry' (${entry.length}) exceeds 32 chars", entry.length <= 32)
        }
    }

    @Test
    fun `lite hides every paid ranking route while keeping free ones`() {
        DiscoverRankPolicy.allGatedSpecs().forEach { spec ->
            assertFalse("${spec.route} must be hidden in Lite", DiscoverRankPolicy.isAvailable(spec.route, isLite = true))
            assertTrue("${spec.route} must stay in full builds", DiscoverRankPolicy.isAvailable(spec.route, isLite = false))
        }
        assertEquals(23, DiscoverRankPolicy.allGatedSpecs().size)
        listOf(
            TemplateRoute.CORPUS_TOPIC_AUTHORS,
            TemplateRoute.CORPUS_TOPIC_UPDATES,
            TemplateRoute.CORPUS_SEARCH,
            TemplateRoute.CORPUS_ARTIST_WORKS,
            TemplateRoute.PUBLISH_ILLUST,
            TemplateRoute.ARTLISTS,
            TemplateRoute.ARTLIST_DETAIL,
            TemplateRoute.ARTLIST_EDIT,
        ).forEach { route ->
            assertFalse("$route must be hidden in Lite", DiscoverRankPolicy.isAvailable(route, isLite = true))
            assertTrue("$route must stay in full builds", DiscoverRankPolicy.isAvailable(route, isLite = false))
        }
        assertFalse(ArtlistNavigation.isAvailable(isLite = true))
        assertTrue(ArtlistNavigation.isAvailable(isLite = false))
        listOf(TemplateRoute.BOOKMARK_RANK, TemplateRoute.ARTIST_RANK, TemplateRoute.SEARCH).forEach { route ->
            assertTrue("$route is free", DiscoverRankPolicy.isAvailable(route, isLite = true))
        }
    }
}
