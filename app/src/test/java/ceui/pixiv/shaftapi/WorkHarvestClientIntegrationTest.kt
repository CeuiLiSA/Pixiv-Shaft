package ceui.pixiv.shaftapi

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import ceui.lisa.model.ListTrendingtag
import ceui.loxia.ImageUrls
import ceui.loxia.User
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
    fun `parseArchivedIllust validates id and image_urls and resets viewer state`() {
        val raw = JsonParser.parseString(
            """
            {
              "id": 71395495,
              "title": "Thunder",
              "type": "illust",
              "visible": false,
              "is_bookmarked": true,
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
        assertEquals(false, parsed.is_bookmarked)

        // Mismatched ID must be rejected
        assertNull(CorpusArchiveFallback.parseArchivedIllust(raw, expectedId = 999L))

        // Missing image_urls must be rejected
        val noImg = JsonParser.parseString("""{"id":71395495,"title":"Broken"}""")
        assertNull(CorpusArchiveFallback.parseArchivedIllust(noImg, expectedId = 71395495L))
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
        assertEquals(false, detail.user.is_followed)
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
    }
}
