package ceui.lisa.repo

import ceui.lisa.model.ListIllust
import ceui.lisa.model.ListNovel
import ceui.pixiv.nana7mi.host.ShaftBorrowSource
import ceui.pixiv.nana7mi.session.RequestIdGenerator
import ceui.pixiv.nana7mi.session.SearchCacheKind
import ceui.pixiv.nana7mi.session.SearchCacheProtocol
import ceui.pixiv.ui.search.v3.DurationBucket
import ceui.pixiv.shaftapi.Nana7miSearchCacheLookupReq
import ceui.pixiv.shaftapi.Nana7miSearchCacheLookupResp
import ceui.pixiv.shaftapi.Nana7miSearchCacheStoreReq
import ceui.pixiv.shaftapi.Nana7miSearchTelemetryReq
import ceui.pixiv.shaftapi.PixshaftApi
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.time.LocalDate

class Nana7miSearchCacheTest {

    private lateinit var server: MockWebServer
    private lateinit var api: PixshaftApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create(Gson()))
            .build()
            .create(PixshaftApi::class.java)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ── key：同一 UID 复用的前提是「同一个请求 → 同一个 key」 ──

    @Test
    fun `same request from two callers yields the same key`() {
        val a = SearchCacheProtocol.firstPageKey(
            SearchCacheKind.ILLUST,
            listOf("word" to "原神", "sort" to "popular_desc", "bookmark_num_min" to 1000),
        )
        val b = SearchCacheProtocol.firstPageKey(
            SearchCacheKind.ILLUST,
            listOf("word" to "原神", "sort" to "popular_desc", "bookmark_num_min" to 1000),
        )
        assertEquals(a, b)
        assertTrue(a.matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun `any differing parameter, kind or page cursor is a different key`() {
        val base = listOf("word" to "原神", "sort" to "popular_desc", "search_ai_type" to 0)
        val key = SearchCacheProtocol.firstPageKey(SearchCacheKind.ILLUST, base)
        assertNotEquals(
            key,
            SearchCacheProtocol.firstPageKey(SearchCacheKind.ILLUST, base.map { if (it.first == "search_ai_type") it.first to 1 else it }),
        )
        assertNotEquals(
            key,
            SearchCacheProtocol.firstPageKey(SearchCacheKind.ILLUST, base.map { if (it.first == "sort") it.first to "date_desc" else it }),
        )
        assertNotEquals(key, SearchCacheProtocol.firstPageKey(SearchCacheKind.NOVEL, base))
        assertNotEquals(
            key,
            SearchCacheProtocol.nextPageKey(SearchCacheKind.ILLUST, "https://example.invalid/v1/search/illust?word=原神&offset=30"),
        )
    }

    @Test
    fun `a null parameter is absent, not an empty string, and values cannot collide across names`() {
        val absent = SearchCacheProtocol.firstPageKey(SearchCacheKind.ILLUST, listOf("word" to "a", "tool" to null))
        val empty = SearchCacheProtocol.firstPageKey(SearchCacheKind.ILLUST, listOf("word" to "a", "tool" to ""))
        assertNotEquals(absent, empty)
        // 值里带分隔符也不能拼出另一组参数的规范串。
        val smuggled = SearchCacheProtocol.firstPageKey(SearchCacheKind.ILLUST, listOf("word" to "a|tool=x"))
        val honest = SearchCacheProtocol.firstPageKey(SearchCacheKind.ILLUST, listOf("word" to "a", "tool" to "x"))
        assertNotEquals(smuggled, honest)
    }

    @Test
    fun `popular sort tolerance shrinks as the window reaches closer to today`() {
        val today = LocalDate.of(2026, 9, 28)
        fun popular(start: String?, end: String?, sort: String = "popular_desc") =
            SearchCacheProtocol.maxAgeMsFor(sort, start, end, today)
        val hour = 3_600_000L
        // 点 tag 进搜索页的默认档：不限期间
        assertEquals(7 * 24 * hour, popular(null, null))
        assertEquals(7 * 24 * hour, popular(null, null, sort = "popular_male_desc"))
        assertEquals("only an end bound is still all-time", 7 * 24 * hour, popular(null, "2026-09-28"))
        // 相对档，按 DurationBucket.toDateRange 的实际输出
        val range = { b: DurationBucket -> b.toDateRange(today) }
        assertEquals(30 * 60_000L, range(DurationBucket.Last24Hours).let { popular(it.first, it.second) })
        assertEquals(2 * hour, range(DurationBucket.LastWeek).let { popular(it.first, it.second) })
        assertEquals(12 * hour, range(DurationBucket.LastMonth).let { popular(it.first, it.second) })
        assertEquals(24 * hour, range(DurationBucket.LastHalfYear).let { popular(it.first, it.second) })
        assertEquals(24 * hour, range(DurationBucket.LastYear).let { popular(it.first, it.second) })
        // 自定义期间
        assertEquals(30 * 60_000L, popular("2026-09-28", "2026-09-28"))
        assertEquals(7 * 24 * hour, popular("2020-01-01", "2026-09-28"))
        assertEquals("a window that closed a month ago is settled", 7 * 24 * hour, popular("2026-08-01", "2026-08-10"))
        assertEquals(2 * hour, popular("2026-09-22", "2026-09-24"))
        // 解析不了就最严
        assertEquals(30 * 60_000L, popular("garbage", "2026-09-28"))
        assertEquals(30 * 60_000L, popular(null, "garbage"))
    }

    @Test
    fun `date sorts stay fresh unless the whole window ended over a week ago`() {
        val today = LocalDate.of(2026, 9, 28)
        val fresh = 30 * 60_000L
        assertEquals(fresh, SearchCacheProtocol.maxAgeMsFor("date_desc", null, null, today))
        assertEquals(fresh, SearchCacheProtocol.maxAgeMsFor("date_asc", "2020-01-01", null, today))
        assertEquals(fresh, SearchCacheProtocol.maxAgeMsFor("date_desc", "2026-09-01", "2026-09-21", today))
        assertEquals(24 * 3_600_000L, SearchCacheProtocol.maxAgeMsFor("date_desc", "2026-09-01", "2026-09-20", today))
        assertEquals(fresh, SearchCacheProtocol.maxAgeMsFor(null, null, null, today))
    }

    // ── decode：命中页要能原样变回 Retrofit 会给的模型 ──

    @Test
    fun `a hit decodes into the same model a live search would produce`() {
        val body = Nana7miSearchCacheLookupResp(
            hit = true,
            page = JsonParser.parseString(
                """{"illusts":[{"id":101,"title":"one"},{"id":102,"title":"two"}],"next_url":"https://app-api.pixiv.net/v1/search/illust?offset=30"}""",
            ),
            storedAt = 1L,
            ageMs = 5L,
        )
        val page = Nana7miSearchCache.decode(body, ListIllust::class.java)!!
        assertEquals(2, page.illusts.size)
        assertEquals(102L, page.illusts[1].id)
        assertEquals("https://app-api.pixiv.net/v1/search/illust?offset=30", page.next_url)

        val novel = Nana7miSearchCache.decode(
            Nana7miSearchCacheLookupResp(hit = true, page = JsonParser.parseString("""{"novels":[{"id":7}],"next_url":null}""")),
            ListNovel::class.java,
        )!!
        assertEquals(1, novel.novels.size)
        assertNull(novel.nextUrl)
    }

    @Test
    fun `anything that is not a clean hit is a miss`() {
        assertNull(Nana7miSearchCache.decode(null, ListIllust::class.java))
        assertNull(Nana7miSearchCache.decode(Nana7miSearchCacheLookupResp(hit = false), ListIllust::class.java))
        assertNull(Nana7miSearchCache.decode(Nana7miSearchCacheLookupResp(hit = true, page = null), ListIllust::class.java))
        assertNull(
            Nana7miSearchCache.decode(
                Nana7miSearchCacheLookupResp(hit = true, page = JsonParser.parseString("[1,2]")),
                ListIllust::class.java,
            ),
        )
        assertNull(
            Nana7miSearchCache.decode(
                Nana7miSearchCacheLookupResp(hit = true, page = JsonParser.parseString("""{"illusts":"nope"}""")),
                ListIllust::class.java,
            ),
        )
        // 列表字段缺失：解析得出来，但交给 Mapper 会 NPE，所以也是 miss。
        assertNull(
            Nana7miSearchCache.decode(
                Nana7miSearchCacheLookupResp(hit = true, page = JsonParser.parseString("""{"next_url":"n"}""")),
                ListIllust::class.java,
            ),
        )
        assertNull(
            Nana7miSearchCache.decode(
                Nana7miSearchCacheLookupResp(
                    hit = true,
                    page = JsonParser.parseString(
                        """{"illusts":[{"id":1}],"next_url":"https://attacker.example/steal"}""",
                    ),
                ),
                ListIllust::class.java,
            ),
        )
    }

    // ── wire：请求体字段名和服务端 src/search-cache.js 一致 ──

    @Test
    fun `bypass and zero R18 refill use the same page identity for both kinds`() = runBlocking {
        for ((kind, works) in listOf("illust" to "illusts", "novel" to "novels")) {
            server.enqueue(MockResponse().setBody("""{"hit":false,"storeToken":"bypass.$kind"}"""))
            server.enqueue(MockResponse().setBody("""{"stored":true}"""))
            val query = Nana7miSearchCacheLookupReq(
                uid = 42L,
                kind = kind,
                key = "a".repeat(64),
                maxAgeMs = null,
                page = "first",
                requestId = RequestIdGenerator.UUID.nextId(),
                keyword = "風景",
            )
            val bypass = Nana7miSearchCache.requestPage(api, query, ShaftBorrowSource.current, bypassCache = true)
            assertEquals(false, bypass.body()?.hit)

            val page = JsonParser.parseString("""{"$works":[{"id":1,"x_restrict":0}]}""")
            val fill = Nana7miSearchCacheStoreReq(
                query.uid,
                query.kind,
                query.key,
                page,
                requireNotNull(bypass.body()?.storeToken),
            )
            assertEquals(true, Nana7miSearchCache.submitFill(api, fill, null).body()?.stored)
            val bypassCall = server.takeRequest()
            assertEquals("/v1/account/nana7mi/search-cache/bypass", bypassCall.path)
            val requested = JsonParser.parseString(bypassCall.body.readUtf8()).asJsonObject
            assertEquals(query.requestId, requested["requestId"].asString)
            assertEquals(kind, requested["kind"].asString)
            assertEquals("first", requested["page"].asString)
            assertEquals("風景", requested["keyword"].asString)
            assertFalse(requested.has("maxAgeMs"))
            val fillCall = server.takeRequest()
            assertEquals("/v1/account/nana7mi/search-cache/store", fillCall.path)
            val submitted = JsonParser.parseString(fillCall.body.readUtf8()).asJsonObject
            assertEquals(query.key, submitted["key"].asString)
            assertEquals("bypass.$kind", submitted["storeToken"].asString)
            assertEquals(page, submitted["page"])
        }
    }

    @Test
    fun `bypass next page retries the same receipt after acknowledged telemetry`() = runBlocking {
        val requestId = RequestIdGenerator.UUID.nextId()
        server.enqueue(MockResponse().setBody("""{"stored":false,"reason":"borrow_unverified"}"""))
        server.enqueue(MockResponse().setBody("""{"ok":true,"eventId":"$requestId","duplicate":false}"""))
        server.enqueue(MockResponse().setBody("""{"stored":true}"""))
        val fill = Nana7miSearchCacheStoreReq(
            42L,
            "novel",
            "b".repeat(64),
            JsonParser.parseString("""{"novels":[{"id":2,"x_restrict":0}]}"""),
            "next.receipt",
        )
        val response = Nana7miSearchCache.submitFill(api, fill) {
            val ack = api.reportNana7miSearchTelemetry(
                body = Nana7miSearchTelemetryReq(
                    eventId = requestId,
                    flowId = RequestIdGenerator.UUID.nextId(),
                    eventType = "request",
                    occurredAt = 1L,
                    requesterUid = 42L,
                    borrowedUid = 99L,
                    query = "test",
                    contentType = "novel",
                    page = "next",
                    route = "borrowed_official",
                    outcome = "success",
                    flowOutcome = null,
                    reason = null,
                    errorType = null,
                    httpStatus = null,
                    durationMs = null,
                    appVersion = "4.9.9",
                    appChannel = "github",
                ),
            )
            ack.ok && ack.eventId == requestId
        }
        assertEquals(true, response.body()?.stored)
        val first = server.takeRequest()
        val report = server.takeRequest()
        val second = server.takeRequest()
        assertEquals("/v1/account/nana7mi/telemetry", report.path)
        assertEquals(requestId, JsonParser.parseString(report.body.readUtf8()).asJsonObject["eventId"].asString)
        assertEquals("/v1/account/nana7mi/search-cache/store", first.path)
        assertEquals(first.path, second.path)
        assertEquals(first.body.readUtf8(), second.body.readUtf8())
    }

    @Test
    fun `lookup posts uid, kind, key, maxAgeMs, page and requestId, and parses the page`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"hit":true,"page":{"illusts":[{"id":1}],"next_url":"https://app-api.pixiv.net/v1/search/illust?offset=30"},"storedAt":10,"ageMs":3,"serverTime":13}"""),
        )
        val key = "a".repeat(64)
        val requestId = "823e4567-e89b-42d3-a456-426614174010"
        val resp = api.searchCacheLookupRaw(
            Nana7miSearchCacheLookupReq(
                uid = 42L,
                kind = "illust",
                key = key,
                maxAgeMs = 60_000L,
                page = "first",
                requestId = requestId,
            ),
        )
        val recorded = server.takeRequest()
        assertEquals("/v1/account/nana7mi/search-cache/lookup", recorded.path)
        val sent = JsonParser.parseString(recorded.body.readUtf8()).asJsonObject
        assertEquals(42L, sent["uid"].asLong)
        assertEquals("illust", sent["kind"].asString)
        assertEquals(key, sent["key"].asString)
        assertEquals(60_000L, sent["maxAgeMs"].asLong)
        assertEquals("first", sent["page"].asString)
        assertEquals(requestId, sent["requestId"].asString)

        assertTrue(resp.isSuccessful)
        val page = Nana7miSearchCache.decode(resp.body(), ListIllust::class.java)!!
        assertEquals(1L, page.illusts[0].id)
        assertEquals("https://app-api.pixiv.net/v1/search/illust?offset=30", page.next_url)
    }

    @Test
    fun `legacy capability omits requestId from cache lookup body`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"hit":false}"""),
        )

        api.searchCacheLookupRaw(
            Nana7miSearchCacheLookupReq(
                uid = 42L,
                kind = "illust",
                key = "b".repeat(64),
                maxAgeMs = 60_000L,
                page = "first",
                requestId = null,
            ),
        )

        val sent = JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject
        assertFalse(sent.has("requestId"))
        assertFalse(sent.has("source"))
        assertFalse(sent.has("app"))
    }

    @Test
    fun `cache lookup carries borrow origin headers and optional body fields`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"hit":false}"""),
        )
        api.searchCacheLookupRaw(
            body = Nana7miSearchCacheLookupReq(
                uid = 42L,
                kind = "illust",
                key = "d".repeat(64),
                maxAgeMs = 60_000L,
                page = "first",
                requestId = "823e4567-e89b-42d3-a456-426614174011",
                source = "shaft-github-release",
                app = "shaft",
            ),
            borrowSource = "shaft-github-release",
            borrowApp = "shaft",
        )
        val recorded = server.takeRequest()
        assertEquals("shaft-github-release", recorded.getHeader("X-Borrow-Source"))
        assertEquals("shaft", recorded.getHeader("X-Borrow-App"))
        val sent = JsonParser.parseString(recorded.body.readUtf8()).asJsonObject
        assertEquals("shaft-github-release", sent["source"].asString)
        assertEquals("shaft", sent["app"].asString)
    }

    @Test
    fun `store echoes the opaque one-time receipt from a miss`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"stored":true}"""),
        )
        val token = "opaque.server.receipt"
        val page = JsonParser.parseString("""{"illusts":[{"id":1}],"next_url":null}""")

        val response = api.searchCacheStoreRaw(
            Nana7miSearchCacheStoreReq(
                uid = 42L,
                kind = "illust",
                key = "c".repeat(64),
                page = page,
                storeToken = token,
            ),
        )

        assertTrue(response.isSuccessful)
        assertTrue(response.body()?.stored == true)
        val sent = JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject
        assertEquals(token, sent["storeToken"].asString)
        assertEquals(1L, sent["page"].asJsonObject["illusts"].asJsonArray[0].asJsonObject["id"].asLong)
    }
}
