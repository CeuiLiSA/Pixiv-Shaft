package ceui.pixiv.shaftapi

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import ceui.lisa.model.ListTrendingtag
import ceui.loxia.ImageUrls
import ceui.loxia.User
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.ui.recommend.RankType
import ceui.pixiv.ui.recommend.SeriesWorksFeedSource
import ceui.pixiv.ui.search.SearchHintViewModel
import ceui.pixiv.utils.CorpusArchiveFallback
import com.google.gson.JsonParser
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class WorkHarvestClientIntegrationTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun httpException(code: Int): HttpException =
        HttpException(
            Response.error<Unit>(
                code,
                """{"error":"err"}""".toResponseBody("application/json".toMediaType()),
            ),
        )

    @Test
    fun `archive fallback eligibility allows 400 403 404 and null but rejects network 429 and 5xx`() {
        assertTrue(CorpusArchiveFallback.isEligibleError(null))
        assertTrue(CorpusArchiveFallback.isEligibleError(httpException(400)))
        assertTrue(CorpusArchiveFallback.isEligibleError(httpException(403)))
        assertTrue(CorpusArchiveFallback.isEligibleError(httpException(404)))

        assertFalse(CorpusArchiveFallback.isEligibleError(httpException(429)))
        assertFalse(CorpusArchiveFallback.isEligibleError(httpException(500)))
        assertFalse(CorpusArchiveFallback.isEligibleError(httpException(503)))
        assertFalse(CorpusArchiveFallback.isEligibleError(IOException("offline")))
    }

    @Test
    fun `parseArchivedIllust validates id and image_urls and clears viewer state to unknown`() {
        val raw = JsonParser.parseString(
            """
            {
              "id": 71395495,
              "title": "Thunder",
              "type": "illust",
              "visible": false,
              "is_bookmarked": true,
              "user": {
                "id": 91001,
                "name": "Author",
                "is_followed": false
              },
              "image_urls": {
                "square_medium": "https://i.pximg.net/c/540x540_10_webp/71395495_p0_square1200.jpg",
                "medium": "https://i.pximg.net/c/540x540_70/71395495_p0_master1200.jpg",
                "large": "https://i.pximg.net/c/600x1200_90_webp/71395495_p0_master1200.jpg"
              }
            }
            """.trimIndent(),
        )
        val parsed = CorpusArchiveFallback.parseArchivedIllust(raw, expectedId = 71395495L)
        assertNotNull(parsed)
        assertEquals(71395495L, parsed!!.id)
        assertEquals("Thunder", parsed.title)
        assertEquals(true, parsed.visible)
        assertNull(parsed.is_bookmarked)
        assertNull(parsed.user?.is_followed)

        // Mismatched ID must be rejected
        assertNull(CorpusArchiveFallback.parseArchivedIllust(raw, expectedId = 999L))

        // Missing image_urls must be rejected
        val noImg = JsonParser.parseString("""{"id":71395495,"title":"Broken"}""")
        assertNull(CorpusArchiveFallback.parseArchivedIllust(noImg, expectedId = 71395495L))
    }

    @Test
    fun `archived illust novel and artist never clobber existing ObjectPool follow or bookmark state`() {
        val authorId = 987654321L
        ObjectPool.updateUser(User(id = authorId, name = "FollowedArtist", is_followed = true))

        val illustRaw = JsonParser.parseString(
            """
            {
              "id": 888001,
              "title": "Archived Illust",
              "type": "illust",
              "is_bookmarked": false,
              "user": { "id": $authorId, "name": "FollowedArtist", "is_followed": false },
              "image_urls": { "large": "https://i.pximg.net/888001.jpg" }
            }
            """.trimIndent(),
        )
        val archivedIllust = CorpusArchiveFallback.parseArchivedIllust(illustRaw, expectedId = 888001L)!!
        ObjectPool.seedUntrusted(archivedIllust)
        assertEquals(true, ObjectPool.current<User>(authorId)?.is_followed)

        val novelRaw = JsonParser.parseString(
            """
            {
              "id": 888002,
              "title": "Archived Novel",
              "is_bookmarked": false,
              "user": { "id": $authorId, "name": "FollowedArtist", "is_followed": false }
            }
            """.trimIndent(),
        )
        val archivedNovel = CorpusArchiveFallback.parseArchivedNovel(novelRaw, expectedId = 888002L)!!
        assertNull(archivedNovel.is_bookmarked)
        assertNull(archivedNovel.user?.is_followed)
        CorpusArchiveFallback.seedUntrustedNovel(archivedNovel)
        assertEquals(true, ObjectPool.current<User>(authorId)?.is_followed)

        val archivedArtist = CorpusArchiveFallback.mapArtistArchiveToUserDetail(
            ArtistHubItem(user = User(id = authorId, name = "FollowedArtist", is_followed = false)),
            expectedUserId = authorId,
        )!!
        assertNull(archivedArtist.user.is_followed)
        ObjectPool.updateUser(archivedArtist.user)
        assertEquals(true, ObjectPool.current<User>(authorId)?.is_followed)
    }

    @Test
    fun `unentitled callers short-circuit archive fallbacks and first-party tag suggest without hitting network`() =
        runTest(testDispatcher) {
            assertNull(CorpusArchiveFallback.fetchArchivedIllust(71395495L, r18 = 0, hasProAccess = false))
            assertNull(CorpusArchiveFallback.fetchArchivedNovel(71395495L, r18 = 0, hasProAccess = false))
            assertNull(CorpusArchiveFallback.fetchArchivedArtistDetail(8001L, r18 = 0, hasMaxAccess = false))
            assertEquals(emptyList<ListTrendingtag.TrendTagsBean>(), SearchHintViewModel.queryTagGraphSuggestions("miku", hasProAccess = false))
        }

    @Test
    fun `mapArtistArchiveToUserDetail preserves profile stats and workspace hardware`() {
        val item = ArtistHubItem(
            user = User(
                id = 8001L,
                name = "HubArtist",
                account = "hub_artist",
                is_followed = true,
                profile_image_urls = ImageUrls(medium = "https://i.pximg.net/user-profile/8001.jpg"),
            ),
            profile = ArtistHubProfile(
                has_profile = true,
                is_accept_request = true,
                is_premium = true,
                background_image_url = "https://i.pximg.net/bg/8001.jpg",
                comment_snippet = "Open for commissions",
                twitter_url = "https://x.com/hub_artist",
                webpage = "https://hub.example.com",
                tool = "Clip Studio Paint",
                tablet = "Wacom Cintiq 16",
                total_illusts = 42,
                total_manga = 3,
                total_novels = 5,
                total_follow_users = 120,
                illust_series = 2,
                novel_series = 1,
            ),
            workspace = mapOf(
                "pc" to "Mac Studio",
                "monitor" to "Pro Display XDR",
                "tool" to "CLIP STUDIO PAINT EX",
                "tablet" to "Wacom Cintiq Pro 24",
                "music" to "Lo-fi",
            ),
        )

        val detail = CorpusArchiveFallback.mapArtistArchiveToUserDetail(item, expectedUserId = 8001L)
        assertNotNull(detail)
        assertEquals(8001L, detail!!.userId)
        assertNull(detail.user.is_followed)
        assertEquals(true, detail.user.is_accept_request)
        assertEquals("Open for commissions", detail.user.comment)
        assertEquals("https://i.pximg.net/bg/8001.jpg", detail.profile.background_image_url)
        assertEquals(42, detail.profile.total_illusts)
        assertEquals(2, detail.profile.total_illust_series)
        assertEquals("Mac Studio", detail.workspace.pc)
        assertEquals("CLIP STUDIO PAINT EX", detail.workspace.tool)
        assertEquals("Wacom Cintiq Pro 24", detail.workspace.tablet)
        assertEquals("Lo-fi", detail.workspace.music)

        assertNull(CorpusArchiveFallback.mapArtistArchiveToUserDetail(item, expectedUserId = 9999L))
    }

    @Test
    fun `SearchHintViewModel uses first-party tagSuggest and makes ZERO Pixiv calls on hit`() = runTest(testDispatcher) {
        val pixivCalls = AtomicInteger(0)
        val firstPartyCalls = AtomicInteger(0)
        val vm = SearchHintViewModel(
            shouldWithholdWord = { false },
            shouldWithholdWhenWarm = { null },
            fetchFirstPartySuggestions = { word ->
                firstPartyCalls.incrementAndGet()
                assertEquals("初音未来", word)
                SearchHintViewModel.mapTagGraphItemsToHints(
                    listOf(
                        TagGraphItem(name = "初音ミク", translated_name = "初音未来", work_count = 45400),
                    ),
                )
            },
            fetchPixivSuggestions = {
                pixivCalls.incrementAndGet()
                emptyList()
            },
            debounceMs = 0L,
            backgroundDispatcher = testDispatcher,
        )

        vm.onTextChanged("初音未来")
        advanceUntilIdle()

        assertEquals(1, firstPartyCalls.get())
        assertEquals(0, pixivCalls.get())
        assertEquals(true, vm.hintsVisible.value)
        val hints = vm.hints.value.orEmpty()
        assertEquals(1, hints.size)
        assertEquals("初音ミク", hints[0].name)
        assertEquals("初音未来", hints[0].translated_name)
        assertEquals(45400, SearchHintViewModel.workCountForTag("初音ミク"))
    }

    @Test
    fun `SearchHintViewModel falls back sequentially to Pixiv only when first-party returns empty`() = runTest(testDispatcher) {
        val callOrder = mutableListOf<String>()
        val vm = SearchHintViewModel(
            shouldWithholdWord = { false },
            shouldWithholdWhenWarm = { null },
            fetchFirstPartySuggestions = {
                callOrder.add("pixshaft")
                emptyList()
            },
            fetchPixivSuggestions = { word ->
                callOrder.add("pixiv")
                listOf(
                    ListTrendingtag.TrendTagsBean().apply {
                        name = word
                        tag = word
                    },
                )
            },
            debounceMs = 0L,
            backgroundDispatcher = testDispatcher,
        )

        vm.onTextChanged("ultra_niche_tag")
        advanceUntilIdle()

        assertEquals(listOf("pixshaft", "pixiv"), callOrder)
        assertEquals(true, vm.hintsVisible.value)
        assertEquals("ultra_niche_tag", vm.hints.value?.firstOrNull()?.name)
    }

    @Test
    fun `SeriesWorksFeedSource maps manga and novel series items with cover URL extraction`() {
        val rawBean = JsonParser.parseString(
            """
            {
              "id": 69753894,
              "image_urls": {
                "medium": "https://i.pximg.net/c/540x540_70/69753894_p0_master1200.jpg",
                "square_medium": "https://i.pximg.net/c/540x540_10_webp/69753894_p0_square1200.jpg"
              }
            }
            """.trimIndent(),
        )
        val mapped = SeriesWorksFeedSource.mapSeriesWorkItem(
            SeriesWorkItem(
                series_id = 39075L,
                kind = "manga",
                position = 1,
                title = "Sample Manga Series",
                user = User(id = 30522256L, name = "ArtistA"),
                work_count = 78,
                total_bookmarks = 3064578,
                bean = rawBean,
            ),
            fallbackRank = 9,
        )
        assertNotNull(mapped)
        assertEquals(RankType.MANGA, mapped!!.type)
        assertEquals(39075L, mapped.seriesId)
        assertEquals(1, mapped.rank)
        assertEquals(78, mapped.workCount)
        assertEquals(3064578, mapped.totalBookmarks)
        assertEquals("https://i.pximg.net/c/540x540_70/69753894_p0_master1200.jpg", mapped.coverUrl)
        // Missing x_restrict is rejected as non-SFW hero cover; explicit x_restrict=0 without R-18 tags is accepted.
        assertNull(SeriesWorksFeedSource.extractSfwHeroCoverUrl(rawBean))

        val sfwBean = JsonParser.parseString(
            """
            {
              "id": 69753895,
              "x_restrict": 0,
              "tags": [{ "name": "漫画" }],
              "image_urls": { "medium": "https://i.pximg.net/c/540x540_70/69753895_p0.jpg" }
            }
            """.trimIndent(),
        )
        assertEquals(
            "https://i.pximg.net/c/540x540_70/69753895_p0.jpg",
            SeriesWorksFeedSource.extractSfwHeroCoverUrl(sfwBean),
        )

        val r18Bean = JsonParser.parseString(
            """
            {
              "id": 69753896,
              "x_restrict": 1,
              "image_urls": { "medium": "https://i.pximg.net/c/540x540_70/69753896_p0.jpg" }
            }
            """.trimIndent(),
        )
        assertNull(SeriesWorksFeedSource.extractSfwHeroCoverUrl(r18Bean))

        val r18TaggedBean = JsonParser.parseString(
            """
            {
              "id": 69753897,
              "x_restrict": 0,
              "tags": [{ "name": "R-18" }],
              "image_urls": { "medium": "https://i.pximg.net/c/540x540_70/69753897_p0.jpg" }
            }
            """.trimIndent(),
        )
        assertNull(SeriesWorksFeedSource.extractSfwHeroCoverUrl(r18TaggedBean))
    }
}
