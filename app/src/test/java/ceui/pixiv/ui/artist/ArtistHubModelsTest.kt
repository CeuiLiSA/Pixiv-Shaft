package ceui.pixiv.ui.artist

import ceui.loxia.ImageUrls
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.shaftapi.ArtistHubDirectoryResponse
import ceui.pixiv.shaftapi.ArtistHubItem
import ceui.pixiv.shaftapi.ArtistHubStatsResponse
import ceui.pixiv.ui.recommend.DiscoverRankPolicy
import ceui.pixiv.ui.recommend.RankPreviewPaging
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtistHubModelsTest {

    private val gson = Gson()

    @Test
    fun `enum arg parsers fall back safely on unknown values`() {
        assertEquals(ArtistHubTab.EXPLORE, ArtistHubTab.fromArg(null))
        assertEquals(ArtistHubTab.REQUEST, ArtistHubTab.fromArg("request"))
        assertEquals(ArtistHubTab.TAGS, ArtistHubTab.fromArg("tags"))
        assertEquals(ArtistHubTab.ARCHIVE, ArtistHubTab.fromArg("archive"))
        assertEquals(ArtistHubTab.EXPLORE, ArtistHubTab.fromArg("bogus"))

        assertEquals(ArtistHubKind.ALL, ArtistHubKind.fromApi(null))
        assertEquals(ArtistHubKind.MANGA, ArtistHubKind.fromApi("manga"))
        assertEquals(ArtistHubSort.P50, ArtistHubSort.fromApi("p50"))
        assertEquals(ArtistHubSort.POPULAR, ArtistHubSort.fromApi("unknown"))
    }

    @Test
    fun `query preview rules allow default explore page 1 and gate advanced lenses`() {
        val defaultQuery = ArtistHubQuery()
        assertTrue(defaultQuery.allowsFirstPagePreview())
        assertFalse(defaultQuery.hasActiveExploreFilters())

        assertFalse(defaultQuery.copy(apiTab = "request").allowsFirstPagePreview())
        assertFalse(defaultQuery.copy(kind = ArtistHubKind.ILLUST).allowsFirstPagePreview())
        assertFalse(defaultQuery.copy(sort = ArtistHubSort.P50).allowsFirstPagePreview())
        assertFalse(defaultQuery.copy(tag = "オリジナル").allowsFirstPagePreview())
        assertFalse(defaultQuery.copy(tool = "csp").allowsFirstPagePreview())
        assertFalse(defaultQuery.copy(acceptRequest = true).allowsFirstPagePreview())
        assertFalse(defaultQuery.copy(hasProfile = true).allowsFirstPagePreview())
        assertFalse(defaultQuery.copy(excludeAi = true).allowsFirstPagePreview())

        assertTrue(defaultQuery.copy(acceptRequest = true).hasActiveExploreFilters())
        assertTrue(defaultQuery.copy(hasProfile = true).hasActiveExploreFilters())
        assertTrue(defaultQuery.copy(excludeAi = true).hasActiveExploreFilters())
    }

    @Test
    fun `ArtistHubFeedItem withFollowed preserves identity and avoids redundant copy`() {
        val item = ArtistHubFeedItem(
            ArtistHubItem(user = User(id = 99L, name = "Mika", is_followed = false)),
        )
        assertEquals(99L, item.feedKey)
        assertSame(item, item.withFollowed(false))

        val followed = item.withFollowed(true)
        assertEquals(99L, followed.feedKey)
        assertEquals(true, followed.user?.is_followed)
    }

    @Test
    fun `Gson deserializes live artist-hub stats and directory payloads cleanly`() {
        val statsJson = """
            {
              "ok": true,
              "built_at": 1798081526076,
              "total_artists": 64777,
              "corpus_total_artists": 668830,
              "profiled_artists": 4777,
              "accept_request_artists": 379,
              "series_artists": 1107,
              "prolific_artists": 12737,
              "hero_banners": ["https://i.pximg.net/bg1.jpg"],
              "tool_buckets": [{"key": "csp", "label": "Clip Studio Paint", "count": 182}],
              "hot_tags": [{"name": "オリジナル", "artist_count": 5120, "request_count": 88}]
            }
        """.trimIndent()
        val stats = gson.fromJson(statsJson, ArtistHubStatsResponse::class.java)
        assertTrue(stats.ok)
        assertEquals(64777, stats.total_artists)
        assertEquals(379, stats.accept_request_artists)
        assertEquals("csp", stats.tool_buckets.single().key)
        assertEquals(88, stats.hot_tags.single().request_count)

        val dirJson = """
            {
              "tab": "request",
              "total": 379,
              "next_cursor": "cursor123",
              "artists": [
                {
                  "user": {"id": 35363347, "name": "狐猫", "account": "kitsune-neko", "is_followed": false, "is_accept_request": true},
                  "illusts": [],
                  "novels": [],
                  "profile": {
                    "has_profile": true,
                    "is_accept_request": true,
                    "background_image_url": "https://i.pximg.net/bg.jpg",
                    "comment_snippet": "Commissions open!",
                    "tool": "CLIP STUDIO PAINT EX",
                    "tool_group": "csp",
                    "total_illusts": 120
                  },
                  "stats": {"corpus_works": 42, "total_bookmarks": 500000, "p50_bookmarks": 8500},
                  "top_tags": ["オリジナル", "女の子"],
                  "badge_text": "约稿中 · 中位 8.5千藏 · 收录 42/120 作"
                }
              ]
            }
        """.trimIndent()
        val dir = gson.fromJson(dirJson, ArtistHubDirectoryResponse::class.java)
        assertEquals("request", dir.tab)
        assertEquals("cursor123", dir.next_cursor)
        val first = dir.artists.single()
        assertEquals(35363347L, first.user?.id)
        assertEquals(true, first.profile?.is_accept_request)
        assertEquals("csp", first.profile?.tool_group)
        assertEquals(listOf("オリジナル", "女の子"), first.top_tags)
    }

    @Test
    fun `displayablePreviewNovels filters out placeholder covers consistently for render and click`() {
        val noCover = Novel(id = 1L, image_urls = ImageUrls(medium = "https://s.pximg.net/common/images/novel_thumb/101.jpg"))
        val nullCover = Novel(id = 3L, image_urls = null)
        val realCover = Novel(id = 2L, image_urls = ImageUrls(medium = "https://i.pximg.net/novel/cover2.jpg"))
        val item = ArtistHubItem(
            user = User(id = 42L),
            illusts = emptyList(),
            novels = listOf(noCover, nullCover, realCover),
        )
        val previewNovels = item.displayablePreviewNovels()
        assertEquals(listOf(2L), previewNovels.map { it.id })
    }

    @Test
    fun `RankPreviewPaging emits RESUME_CURSOR for aligned 30-item artist hub preview`() {
        val cursor = RankPreviewPaging.nextCursor(
            serverNext = null,
            preview = true,
            itemCount = 30,
            previewLimit = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
            resumed = false,
        )
        assertEquals(RankPreviewPaging.RESUME_CURSOR, cursor)
    }

    @Test
    fun `narrowing r18 tier resets tag selections while widening preserves them`() {
        assertTrue(shouldResetTagsOnRatingChange(previousR18 = 2, nextR18 = 0))
        assertTrue(shouldResetTagsOnRatingChange(previousR18 = 2, nextR18 = 1))
        assertTrue(shouldResetTagsOnRatingChange(previousR18 = 1, nextR18 = 0))
        assertFalse(shouldResetTagsOnRatingChange(previousR18 = 0, nextR18 = 0))
        assertFalse(shouldResetTagsOnRatingChange(previousR18 = 0, nextR18 = 2))
        assertFalse(shouldResetTagsOnRatingChange(previousR18 = 1, nextR18 = 2))
    }

    @Test
    fun `mountKey isolates viewer uid and r18 tier cleanly`() {
        val q = ArtistHubQuery(apiTab = "all", tag = "女の子")
        assertTrue(q.mountKey(uid = 100L, r18 = 0) != q.mountKey(uid = 100L, r18 = 2))
        assertTrue(q.mountKey(uid = 100L, r18 = 0) != q.mountKey(uid = 200L, r18 = 0))
    }
}
