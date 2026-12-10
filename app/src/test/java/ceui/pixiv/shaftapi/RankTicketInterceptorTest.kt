package ceui.pixiv.shaftapi

import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RankTicketInterceptorTest {

    private val v2Base = "http://36.138.103.18:30009/".toHttpUrl()

    private fun client(interceptor: RankTicketInterceptor) = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .dns(object : Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
        })
        .addInterceptor(interceptor)
        .build()

    @Test
    fun `route matcher protects all paid rankings and skips free routes and foreign hosts`() {
        val protectedUrls = listOf(
            "https://pixshaft.com/v1/discover/tag-rank",
            "https://pixshaft.com/v1/discover/tag-rank?cursor=abc&r18=0",
            "https://pixshaft.com/v1/corpus/tags?limit=200&min_works=30",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust&month=2026-11",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust&month=2026-11&offset=30",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust&tag=%E3%81%86%E3%81%94%E3%82%A4%E3%83%A9",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=novel&length=long",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust&year=2020&offset=60",
            "http://36.138.103.18:30009/api/v1/discover/series?type=manga",
            "http://36.138.103.18:30009/api/v1/discover/wallpapers?screen=phone&offset=30",
            "http://36.138.103.18:30009/api/v1/trending/users?window=week&offset=30",
            "http://36.138.103.18:30009/api/v1/discover/artists?sort=avg",
            "http://36.138.103.18:30009/api/v1/discover/artists?sort=avg&offset=30",
        )
        for (raw in protectedUrls) {
            assertTrue("Expected protected: $raw", RankTicketRoutes.isProtected(raw.toHttpUrl(), v2Base))
        }

        val unprotectedUrls = listOf(
            // Ticket issuer itself must never be intercepted (avoids recursion)
            "https://pixshaft.com/v1/entitlement/rank-ticket",
            "https://pixshaft.com/v1/corpus/works?tag=test",
            "https://pixshaft.com/v1/corpus/topic-authors?tag=test",
            "https://pixshaft.com/v1/config",
            // Plain HTTP or wrong port/host for pixshaft.com
            "http://pixshaft.com/v1/discover/tag-rank",
            "https://api.pixshaft.com/v1/discover/tag-rank",
            "https://pixshaft.com:8443/v1/discover/tag-rank",
            // Free rankings on shared v2 routes must not fetch or transmit bearer tickets over HTTP
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust&ai=only",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust&restrict=sfw",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust&month=%20",
            "http://36.138.103.18:30009/api/v1/discover/artists?sort=total",
            "http://36.138.103.18:30009/api/v1/discover/artists",
            // Metadata selectors & other free v2 routes
            "http://36.138.103.18:30009/api/v1/discover/months?type=illust",
            "http://36.138.103.18:30009/api/v1/discover/years?type=illust",
            "http://36.138.103.18:30009/api/v1/discover/most-viewed?type=illust",
            // Foreign v2 host / wrong scheme / wrong port
            "https://36.138.103.18:30009/api/v1/discover/wallpapers",
            "http://36.138.103.18:30010/api/v1/discover/wallpapers",
            "https://evil.example/api/v1/discover/wallpapers",
        )
        for (raw in unprotectedUrls) {
            assertFalse("Expected unprotected: $raw", RankTicketRoutes.isProtected(raw.toHttpUrl(), v2Base))
        }

        // Custom v2 base URL with path prefix
        val prefixed = "https://proxy.example/shaft/".toHttpUrl()
        assertTrue(
            RankTicketRoutes.isProtected("https://proxy.example/shaft/api/v1/discover/series".toHttpUrl(), prefixed),
        )
        assertFalse(
            RankTicketRoutes.isProtected("https://proxy.example/api/v1/discover/series".toHttpUrl(), prefixed),
        )
    }

    @Test
    fun `parses both pixshaft flat and v2 nested plan_required bodies`() {
        assertEquals("max", RankTicketRoutes.parsePlanRequired("""{"error":"plan_required","requiredTier":"max"}"""))
        assertEquals(
            "pro",
            RankTicketRoutes.parsePlanRequired(
                """{"error":{"code":"plan_required","user_message":"需要 PRO"},"requiredTier":"pro"}""",
            ),
        )
        assertEquals("", RankTicketRoutes.parsePlanRequired("""{"error":"plan_required"}"""))
        assertTrue(RankTicketRoutes.isPlanRequired("""{"error":"plan_required"}"""))

        for (other in listOf(
            null,
            "",
            "<html>403 Forbidden</html>",
            "{}",
            """{"error":"forbidden"}""",
            """{"error":{"code":"upgrade_required"}}""",
            """{"error":123}""",
        )) {
            assertNull("Should not match: $other", RankTicketRoutes.parsePlanRequired(other))
            assertFalse(RankTicketRoutes.isPlanRequired(other))
        }
    }

    @Test
    fun `attaches ticket on protected routes and skips unprotected routes completely`() {
        MockWebServer().use { server ->
            val sourceCalls = AtomicInteger()
            val source = object : RankTicketSource {
                override fun currentTicket(): String {
                    sourceCalls.incrementAndGet()
                    return "rt1.valid.sig"
                }

                override fun renewAfterRejection(rejected: String?): String? = null
            }
            val base = server.url("/")
            val http = client(
                RankTicketInterceptor(
                    isProtected = { RankTicketRoutes.isProtected(it, base) },
                    ticketSource = { source },
                ),
            )

            // Unprotected free ranking: zero source calls, no header
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            http.newCall(
                Request.Builder().url(server.url("/api/v1/discover/most-bookmarked?type=illust")).build(),
            ).execute().use { assertEquals(200, it.code) }
            assertNull(server.takeRequest().getHeader(RankTicketRoutes.HEADER))
            assertEquals(0, sourceCalls.get())

            // Protected paid ranking: attaches ticket
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            http.newCall(
                Request.Builder().url(server.url("/api/v1/discover/most-bookmarked?type=illust&year=2020")).build(),
            ).execute().use { assertEquals(200, it.code) }
            assertEquals("rt1.valid.sig", server.takeRequest().getHeader(RankTicketRoutes.HEADER))
            assertEquals(1, sourceCalls.get())
        }
    }

    @Test
    fun `strips caller-supplied ticket header when source yields null or throws`() {
        MockWebServer().use { server ->
            val base = server.url("/")
            val http = client(
                RankTicketInterceptor(
                    isProtected = { RankTicketRoutes.isProtected(it, base) },
                    ticketSource = { error("not initialized") },
                ),
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            val req = Request.Builder()
                .url(server.url("/api/v1/discover/wallpapers"))
                .header(RankTicketRoutes.HEADER, "rt1.forged.header")
                .build()
            http.newCall(req).execute().use { assertEquals(200, it.code) }
            assertNull(server.takeRequest().getHeader(RankTicketRoutes.HEADER))
        }
    }

    @Test
    fun `retries once with renewed ticket on 403 plan_required and preserves response on no-retry cases`() {
        MockWebServer().use { server ->
            val renewCalls = AtomicInteger()
            var renewResult: String? = "rt1.fresh.sig"
            val source = object : RankTicketSource {
                override fun currentTicket(): String = "rt1.stale.sig"
                override fun renewAfterRejection(rejected: String?): String? {
                    renewCalls.incrementAndGet()
                    assertEquals("rt1.stale.sig", rejected)
                    return renewResult
                }
            }
            val base = server.url("/")
            val http = client(
                RankTicketInterceptor(
                    isProtected = { RankTicketRoutes.isProtected(it, base) },
                    ticketSource = { source },
                ),
            )

            // 1) 403 plan_required → renews and succeeds on single retry
            server.enqueue(
                MockResponse().setResponseCode(403)
                    .setBody("""{"error":{"code":"plan_required","user_message":"PRO"},"requiredTier":"pro"}"""),
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            http.newCall(Request.Builder().url(server.url("/api/v1/discover/series?offset=20")).build())
                .execute()
                .use {
                    assertEquals(200, it.code)
                    assertEquals("""{"ok":true}""", it.body!!.string())
                }
            assertEquals("rt1.stale.sig", server.takeRequest().getHeader(RankTicketRoutes.HEADER))
            assertEquals("rt1.fresh.sig", server.takeRequest().getHeader(RankTicketRoutes.HEADER))
            assertEquals(1, renewCalls.get())

            // 2) 403 plan_required when renew returns null → no retry, original 403 body intact
            renewResult = null
            val forbiddenBody = """{"error":"plan_required","requiredTier":"max"}"""
            server.enqueue(MockResponse().setResponseCode(403).setBody(forbiddenBody))
            http.newCall(Request.Builder().url(server.url("/api/v1/discover/artists?sort=avg&offset=20")).build())
                .execute()
                .use {
                    assertEquals(403, it.code)
                    assertEquals(forbiddenBody, it.body!!.string())
                }
            assertEquals(1, server.requestCount - 2)
            server.takeRequest()
            assertEquals(2, renewCalls.get())

            // 3) 403 non-plan_required (e.g. Cloudflare HTML) → does not even call renewAfterRejection
            renewResult = "rt1.should-not-use.sig"
            server.enqueue(MockResponse().setResponseCode(403).setBody("<html>Just a moment...</html>"))
            http.newCall(Request.Builder().url(server.url("/api/v1/trending/users?offset=20")).build())
                .execute()
                .use { assertEquals(403, it.code) }
            server.takeRequest()
            assertEquals(2, renewCalls.get())

            // 4) 426 upgrade_required → passes straight through without renew
            server.enqueue(MockResponse().setResponseCode(426).setBody("""{"error":"upgrade_required"}"""))
            http.newCall(Request.Builder().url(server.url("/api/v1/discover/wallpapers?offset=20")).build())
                .execute()
                .use { assertEquals(426, it.code) }
            server.takeRequest()
            assertEquals(2, renewCalls.get())
        }
    }
}
