package ceui.pixiv.shaftapi

import com.google.gson.JsonParser
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class PixshaftCorpusTopicApiTest {

    @Test
    fun topicAuthorsCarriesTheOriginalTagAndDecodesAuthorPreviews() = runTest {
        MockWebServer().use { server ->
            server.enqueue(json("""
                {"authors":[{"user":{"id":51,"name":"Artist"},
                  "illusts":[{"id":42,"type":"illust","x_restrict":1}]}],
                  "pending":false,"incomplete":false}
            """))

            val page = api(server).corpusTopicAuthors(tag = "フリーナ", r18 = 2)
            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals("/v1/corpus/topic-authors", request.requestUrl!!.encodedPath)
            assertEquals("フリーナ", request.requestUrl!!.queryParameter("tag"))
            assertEquals("2", request.requestUrl!!.queryParameter("r18"))
            assertEquals(51L, page.authors.single().user?.id)
            assertEquals(42L, page.authors.single().illusts.single().id)
            assertFalse(page.pending)
            assertFalse(page.incomplete)
        }
    }

    @Test
    fun topicUpdatesPostsNumericGradeAndDecodesPartialResults() = runTest {
        MockWebServer().use { server ->
            server.enqueue(json("""
                {"illusts":[{"id":42,"type":"illust","x_restrict":1}],
                 "pending":true,"incomplete":true}
            """))

            val tags = listOf("フリーナ", "初音ミク")
            val page = api(server).corpusTopicUpdates(
                CorpusTopicUpdatesQuery(tags, 2, limit = 60, excludeAi = true),
            )
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/v1/corpus/topic-updates", request.path)
            val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
            assertEquals(tags, body.getAsJsonArray("tags").map { it.asString })
            assertTrue(body.getAsJsonPrimitive("r18").isNumber)
            assertEquals(2, body["r18"].asInt)
            assertEquals(60, body["limit"].asInt)
            assertTrue(body["excludeAi"].asBoolean)
            assertEquals(42L, page.illusts.single().id)
            assertTrue(page.pending)
            assertTrue(page.incomplete)
        }
    }

    @Test
    fun corpusWorksSupportsKeywordSortAndAiExcludeParams() = runTest {
        MockWebServer().use { server ->
            server.enqueue(json("""{"illusts":[{"id":99}],"limit":15,"next_cursor":"abc"}"""))
            val page = api(server).corpusWorks(
                limit = 15,
                cursor = "prev",
                r18 = 2,
                keyword = "芙宁娜",
                sort = "popular",
                ai = "exclude",
            )
            val request = server.takeRequest()
            assertEquals("/v1/corpus/works", request.requestUrl!!.encodedPath)
            assertEquals("15", request.requestUrl!!.queryParameter("limit"))
            assertEquals("prev", request.requestUrl!!.queryParameter("cursor"))
            assertEquals("2", request.requestUrl!!.queryParameter("r18"))
            assertEquals("芙宁娜", request.requestUrl!!.queryParameter("keyword"))
            assertEquals("popular", request.requestUrl!!.queryParameter("sort"))
            assertEquals("exclude", request.requestUrl!!.queryParameter("ai"))
            assertEquals(99L, page.illusts.single().id)
            assertEquals("abc", page.next_cursor)
            assertEquals(null, page.preview)
        }
    }

    @Test
    fun corpusWorksDecodesPreviewFlagAndNullCursor() = runTest {
        MockWebServer().use { server ->
            server.enqueue(json("""{"illusts":[{"id":101}],"limit":20,"next_cursor":null,"preview":true}"""))
            val page = api(server).corpusWorks(limit = 30, r18 = 0, tag = "miku")
            assertEquals(101L, page.illusts.single().id)
            assertEquals(20, page.limit)
            assertEquals(null, page.next_cursor)
            assertEquals(true, page.preview)
        }
    }

    private fun api(server: MockWebServer): PixshaftApi = Retrofit.Builder()
        .baseUrl(server.url("/"))
        .addConverterFactory(GsonConverterFactory.create())
        .build()
        .create(PixshaftApi::class.java)

    private fun json(body: String): MockResponse =
        MockResponse().setHeader("Content-Type", "application/json").setBody(body.trimIndent())
}
