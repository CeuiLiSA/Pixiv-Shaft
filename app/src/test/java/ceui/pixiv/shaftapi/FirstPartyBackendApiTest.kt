package ceui.pixiv.shaftapi

import ceui.lisa.network.ShaftApiV2
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class FirstPartyBackendApiTest {

    @Test
    fun `corpusWorks sends artist, kind=novel, min_bookmarks and decodes novels without illusts`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(
                json(
                    """
                    {
                      "novels": [{"id": 7788, "title": "Winter Tale", "total_bookmarks": 5200}],
                      "limit": 30,
                      "next_cursor": "cur_2"
                    }
                    """,
                ),
            )

            val page = pixshaftApi(server).corpusWorks(
                limit = 30,
                r18 = 0,
                artist = 123456L,
                kind = "novel",
                sort = "popular",
                ai = "exclude",
                minBookmarks = 5000,
            )
            val req = server.takeRequest()
            assertEquals("/v1/corpus/works", req.requestUrl!!.encodedPath)
            assertEquals("123456", req.requestUrl!!.queryParameter("artist"))
            assertEquals("novel", req.requestUrl!!.queryParameter("kind"))
            assertEquals("popular", req.requestUrl!!.queryParameter("sort"))
            assertEquals("exclude", req.requestUrl!!.queryParameter("ai"))
            assertEquals("5000", req.requestUrl!!.queryParameter("min_bookmarks"))
            assertNull(req.requestUrl!!.queryParameter("tag"))
            assertNull(req.requestUrl!!.queryParameter("keyword"))

            assertTrue(page.safeIllusts().isEmpty())
            assertEquals(1, page.safeNovels().size)
            assertEquals(7788L, page.safeNovels().single().id)
            assertEquals("cur_2", page.next_cursor)
        }
    }

    @Test
    fun `corpusTopicAuthors passes optional limit parameter`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(json("""{"authors":[],"pending":false,"incomplete":false}"""))
            pixshaftApi(server).corpusTopicAuthors(tag = "雪ミク", r18 = 0, limit = 8)
            val req = server.takeRequest()
            assertEquals("/v1/corpus/topic-authors", req.requestUrl!!.encodedPath)
            assertEquals("雪ミク", req.requestUrl!!.queryParameter("tag"))
            assertEquals("8", req.requestUrl!!.queryParameter("limit"))
        }
    }

    @Test
    fun `corpusTopicUpdates omits null excludeAi and serializes true when enabled`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(json("""{"illusts":[],"pending":false,"incomplete":false}"""))
            server.enqueue(json("""{"illusts":[],"pending":false,"incomplete":false}"""))

            pixshaftApi(server).corpusTopicUpdates(
                CorpusTopicUpdatesQuery(tags = listOf("原神"), r18 = 0, limit = 30, excludeAi = null),
            )
            val reqOmitted = server.takeRequest()
            val bodyOmitted = reqOmitted.body.readUtf8()
            assertEquals("/v1/corpus/topic-updates", reqOmitted.requestUrl!!.encodedPath)
            assertFalse("null excludeAi would trigger 400 bad_query on pixshaft-api", bodyOmitted.contains("excludeAi"))

            pixshaftApi(server).corpusTopicUpdates(
                CorpusTopicUpdatesQuery(tags = listOf("原神"), r18 = 0, limit = 30, excludeAi = true),
            )
            val reqTrue = server.takeRequest()
            val bodyTrue = reqTrue.body.readUtf8()
            assertTrue(bodyTrue.contains("\"excludeAi\":true"))
        }
    }

    @Test
    fun `v2 discoverArtists sends q and decodes avg_bookmarks`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(
                json(
                    """
                    {
                      "user_previews": [
                        {
                          "user_id": 999,
                          "user": {"id": 999, "name": "Yoneyama"},
                          "illusts": [],
                          "work_count": 48,
                          "total_bookmarks": 500000,
                          "avg_bookmarks": 10416.5
                        }
                      ],
                      "next_url": null
                    }
                    """,
                ),
            )
            val resp = v2Api(server).discoverArtists(sort = "avg", q = "米山")
            val req = server.takeRequest()
            assertEquals("/api/v1/discover/artists", req.requestUrl!!.encodedPath)
            assertEquals("avg", req.requestUrl!!.queryParameter("sort"))
            assertEquals("米山", req.requestUrl!!.queryParameter("q"))
            val item = resp.user_previews.single()
            assertEquals(999L, item.user_id)
            assertEquals(48, item.work_count)
            assertEquals(500000L, item.total_bookmarks)
            assertEquals(10416.5, item.avg_bookmarks!!, 0.01)
        }
    }

    @Test
    fun `v2 trendingStats decodes rolling day week month windows`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(
                json(
                    """
                    {
                      "last_aggregate_at": 1765789200000,
                      "windows": {
                        "day": {"total_events": 12000, "active_clients": 3200},
                        "week": {"total_events": 98000, "active_clients": 14500},
                        "month": {"total_events": 420000, "active_clients": 41000}
                      }
                    }
                    """,
                ),
            )
            val stats = v2Api(server).trendingStats()
            val req = server.takeRequest()
            assertEquals("/api/v1/trending/stats", req.requestUrl!!.encodedPath)
            assertEquals(1765789200000L, stats.last_aggregate_at)
            assertEquals(12000L, stats.windows?.day?.total_events)
            assertEquals(3200L, stats.windows?.day?.active_clients)
            assertEquals(98000L, stats.windows?.week?.total_events)
            assertEquals(41000L, stats.windows?.month?.active_clients)
        }
    }

    @Test
    fun `v2 mostBookmarked omits ai for novel and decodes complete=false separately from preview`() = runTest {
        MockWebServer().use { server ->
            server.enqueue(
                json(
                    """
                    {
                      "type": "novel",
                      "limit": 30,
                      "items": [],
                      "complete": false,
                      "preview": false
                    }
                    """,
                ),
            )
            val resp = v2Api(server).mostBookmarked(
                type = "novel",
                q = "旅",
                length = "long",
                restrict = "sfw",
            )
            val req = server.takeRequest()
            assertEquals("novel", req.requestUrl!!.queryParameter("type"))
            assertEquals("旅", req.requestUrl!!.queryParameter("q"))
            assertEquals("long", req.requestUrl!!.queryParameter("length"))
            assertNull(req.requestUrl!!.queryParameter("ai"))
            assertEquals(false, resp.complete)
            assertFalse(resp.preview == true)
        }
    }

    private fun pixshaftApi(server: MockWebServer): PixshaftApi = Retrofit.Builder()
        .baseUrl(server.url("/"))
        .addConverterFactory(GsonConverterFactory.create())
        .build()
        .create(PixshaftApi::class.java)

    private fun v2Api(server: MockWebServer): ShaftApiV2 = Retrofit.Builder()
        .baseUrl(server.url("/"))
        .addConverterFactory(GsonConverterFactory.create())
        .build()
        .create(ShaftApiV2::class.java)

    private fun json(body: String): MockResponse =
        MockResponse().setHeader("Content-Type", "application/json").setBody(body.trimIndent())
}
