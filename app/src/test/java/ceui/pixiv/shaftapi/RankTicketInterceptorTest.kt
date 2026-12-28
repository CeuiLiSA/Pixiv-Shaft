package ceui.pixiv.shaftapi

import ceui.pixiv.analytics.Analytics
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.usage.MembershipTier
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.BufferedSink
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
    fun `route matcher maps every paid ranking to its exact required tier and skips free routes`() {
        val maxUrls = listOf(
            "https://pixshaft.com/v1/discover/tag-rank",
            "https://pixshaft.com/v1/discover/tag-rank?cursor=abc&r18=0",
            "https://pixshaft.com/v1/discover/consistent-artists",
            "https://pixshaft.com/v1/discover/consistent-artists?sort=hit_rate&r18=2&cursor=abc",
            "https://pixshaft.com/v1/discover/conversion-works",
            "https://pixshaft.com/v1/discover/conversion-works?scope=gem&r18=2&cursor=abc",
            "https://pixshaft.com/v1/discover/single-works",
            "https://pixshaft.com/v1/discover/single-works?scope=recent&r18=2&cursor=abc",
            "https://pixshaft.com/v1/discover/gallery-works",
            "https://pixshaft.com/v1/discover/gallery-works?tier=15p&r18=2&cursor=abc",
            "https://pixshaft.com/v1/discover/ugoira-works?scope=recent",
            "https://pixshaft.com/v1/discover/rising-works?window=90d",
            "https://pixshaft.com/v1/discover/series-works?kind=novel",
            "https://pixshaft.com/v1/discover/novel-works?length=long",
            "https://pixshaft.com/v1/corpus/tags?limit=200&min_works=30",
            "https://pixshaft.com/v1/corpus/works?tag=test",
            "https://pixshaft.com/v1/corpus/works?tag=test&cursor=abc",
            "https://pixshaft.com/v1/corpus/works/batch",
            "https://pixshaft.com/v1/corpus/topic-authors?tag=test",
            "https://pixshaft.com/v1/corpus/topic-updates",
            "https://pixshaft.com/v1/tags/related?tag=miku",
            "https://pixshaft.com/v1/artists/directory?tab=request",
            "https://pixshaft.com/v1/artists/search?q=mika",
            "https://pixshaft.com/v1/artists/6662895",
            "https://pixshaft.com/v1/artists/6662895?r18=2",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust&year=2020&offset=60",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust&year=2020&month=2020-05",
            "http://36.138.103.18:30009/api/v1/discover/artists?sort=avg",
            "http://36.138.103.18:30009/api/v1/discover/artists?sort=avg&offset=30",
        )
        for (raw in maxUrls) {
            assertEquals("Expected MAX: $raw", MembershipTier.MAX, RankTicketRoutes.requiredTier(raw.toHttpUrl(), v2Base))
        }

        val proUrls = listOf(
            "https://pixshaft.com/v1/corpus/work?kind=illust&id=63120410",
            "https://pixshaft.com/v1/tags/suggest?q=miku",
            "https://pixshaft.com/v1/tags/translate",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust&month=2026-11",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust&month=2026-11&offset=30",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust&tag=%E3%81%86%E3%81%94%E3%82%A4%E3%83%A9",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=novel&length=long",
            "http://36.138.103.18:30009/api/v1/discover/series?type=manga",
            "http://36.138.103.18:30009/api/v1/discover/wallpapers?screen=phone&offset=30",
            "http://36.138.103.18:30009/api/v1/trending/users?window=week&offset=30",
        )
        for (raw in proUrls) {
            assertEquals("Expected PRO: $raw", MembershipTier.PRO, RankTicketRoutes.requiredTier(raw.toHttpUrl(), v2Base))
        }

        val unprotectedUrls = listOf(
            "https://pixshaft.com/v1/entitlement/rank-ticket",
            "https://pixshaft.com/v1/config",
            "https://pixshaft.com/v1/artists/stats",
            "https://pixshaft.com/v1/artists/0",
            "https://pixshaft.com/v1/artists/abc",
            "http://pixshaft.com/v1/corpus/work?kind=illust&id=1",
            "http://pixshaft.com/v1/tags/suggest?q=miku",
            "http://pixshaft.com/v1/artists/directory",
            "http://pixshaft.com/v1/discover/tag-rank",
            "http://pixshaft.com/v1/discover/consistent-artists",
            "http://pixshaft.com/v1/discover/conversion-works",
            "http://pixshaft.com/v1/discover/single-works",
            "http://pixshaft.com/v1/discover/gallery-works",
            "http://pixshaft.com/v1/corpus/works?tag=test",
            "https://api.pixshaft.com/v1/discover/tag-rank",
            "https://pixshaft.com:8443/v1/discover/tag-rank",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust&ai=only",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust&restrict=sfw",
            "http://36.138.103.18:30009/api/v1/discover/most-bookmarked?type=illust&month=%20",
            "http://36.138.103.18:30009/api/v1/discover/artists?sort=total",
            "http://36.138.103.18:30009/api/v1/discover/artists",
            "http://36.138.103.18:30009/api/v1/discover/months?type=illust",
            "http://36.138.103.18:30009/api/v1/discover/years?type=illust",
            "http://36.138.103.18:30009/api/v1/discover/most-viewed?type=illust",
            "https://36.138.103.18:30009/api/v1/discover/wallpapers",
            "http://36.138.103.18:30010/api/v1/discover/wallpapers",
            "https://evil.example/api/v1/discover/wallpapers",
        )
        for (raw in unprotectedUrls) {
            assertNull("Expected unprotected: $raw", RankTicketRoutes.requiredTier(raw.toHttpUrl(), v2Base))
            assertFalse("Expected unprotected: $raw", RankTicketRoutes.isProtected(raw.toHttpUrl(), v2Base))
        }

        val prefixed = "https://proxy.example/shaft/".toHttpUrl()
        assertEquals(
            MembershipTier.PRO,
            RankTicketRoutes.requiredTier("https://proxy.example/shaft/api/v1/discover/series".toHttpUrl(), prefixed),
        )
        assertNull(
            RankTicketRoutes.requiredTier("https://proxy.example/api/v1/discover/series".toHttpUrl(), prefixed),
        )

        // Exact route mapping for all 17 server-protected endpoints
        assertEquals(TemplateRoute.TAG_RANK, RankTicketRoutes.routeFor("https://pixshaft.com/v1/discover/tag-rank".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.CONSISTENT_ARTISTS, RankTicketRoutes.routeFor("https://pixshaft.com/v1/discover/consistent-artists".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.CONVERSION_WORKS, RankTicketRoutes.routeFor("https://pixshaft.com/v1/discover/conversion-works".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.SINGLE_WORKS, RankTicketRoutes.routeFor("https://pixshaft.com/v1/discover/single-works".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.GALLERY_WORKS, RankTicketRoutes.routeFor("https://pixshaft.com/v1/discover/gallery-works".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.UGOIRA_WORKS, RankTicketRoutes.routeFor("https://pixshaft.com/v1/discover/ugoira-works".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.RISING_WORKS, RankTicketRoutes.routeFor("https://pixshaft.com/v1/discover/rising-works".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.SERIES_WORKS, RankTicketRoutes.routeFor("https://pixshaft.com/v1/discover/series-works".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.NOVEL_WORKS, RankTicketRoutes.routeFor("https://pixshaft.com/v1/discover/novel-works".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.CORPUS_SEARCH, RankTicketRoutes.routeFor("https://pixshaft.com/v1/tags/suggest?q=miku".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.CORPUS_SEARCH, RankTicketRoutes.routeFor("https://pixshaft.com/v1/tags/translate".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.CORPUS_SEARCH, RankTicketRoutes.routeFor("https://pixshaft.com/v1/corpus/work?kind=illust&id=1".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.CORPUS_TAG_DETAIL, RankTicketRoutes.routeFor("https://pixshaft.com/v1/tags/related?tag=miku".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.CORPUS_LIBRARY, RankTicketRoutes.routeFor("https://pixshaft.com/v1/corpus/works/batch".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.ARTIST_HUB, RankTicketRoutes.routeFor("https://pixshaft.com/v1/artists/11".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.CORPUS_LIBRARY, RankTicketRoutes.routeFor("https://pixshaft.com/v1/corpus/tags".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.CORPUS_TAG_DETAIL, RankTicketRoutes.routeFor("https://pixshaft.com/v1/corpus/works?tag=test".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.CORPUS_ARTIST_WORKS, RankTicketRoutes.routeFor("https://pixshaft.com/v1/corpus/works?artist=12345".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.CORPUS_LIBRARY, RankTicketRoutes.routeFor("https://pixshaft.com/v1/corpus/works?keyword=miku".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.CORPUS_LIBRARY, RankTicketRoutes.routeFor("https://pixshaft.com/v1/corpus/works?kind=illust&sort=popular".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.CORPUS_TOPIC_AUTHORS, RankTicketRoutes.routeFor("https://pixshaft.com/v1/corpus/topic-authors?tag=test".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.CORPUS_TOPIC_UPDATES, RankTicketRoutes.routeFor("https://pixshaft.com/v1/corpus/topic-updates".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.ARTIST_HUB, RankTicketRoutes.routeFor("https://pixshaft.com/v1/artists/directory?tab=request".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.ARTIST_HUB, RankTicketRoutes.routeFor("https://pixshaft.com/v1/artists/search?q=mika".toHttpUrl(), v2Base))
        assertNull(RankTicketRoutes.routeFor("https://pixshaft.com/v1/artists/stats".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.YEAR_RANK, RankTicketRoutes.routeFor("http://36.138.103.18:30009/api/v1/discover/most-bookmarked?year=2020".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.MONTH_RANK, RankTicketRoutes.routeFor("http://36.138.103.18:30009/api/v1/discover/most-bookmarked?month=2026-11".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.UGOIRA_RANK, RankTicketRoutes.routeFor("http://36.138.103.18:30009/api/v1/discover/most-bookmarked?tag=ugoira".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.NOVEL_LENGTH_RANK, RankTicketRoutes.routeFor("http://36.138.103.18:30009/api/v1/discover/most-bookmarked?length=long".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.SERIES_RANK, RankTicketRoutes.routeFor("http://36.138.103.18:30009/api/v1/discover/series".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.WALLPAPER_RANK, RankTicketRoutes.routeFor("http://36.138.103.18:30009/api/v1/discover/wallpapers".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.TRENDING_ARTISTS, RankTicketRoutes.routeFor("http://36.138.103.18:30009/api/v1/trending/users".toHttpUrl(), v2Base))
        assertEquals(TemplateRoute.ARTIST_AVG_RANK, RankTicketRoutes.routeFor("http://36.138.103.18:30009/api/v1/discover/artists?sort=avg".toHttpUrl(), v2Base))
        assertNull(RankTicketRoutes.routeFor("http://36.138.103.18:30009/api/v1/discover/artists?sort=total".toHttpUrl(), v2Base))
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
    fun `attaches ticket with exact required tier and skips unprotected routes completely`() {
        MockWebServer().use { server ->
            val seenTiers = mutableListOf<MembershipTier>()
            val source = object : RankTicketSource {
                override fun currentTicket(required: MembershipTier): String {
                    seenTiers += required
                    return "rt1.valid.sig"
                }

                override fun renewAfterRejection(required: MembershipTier, rejected: String?): String? = null
            }
            val base = server.url("/")
            val http = client(
                RankTicketInterceptor(
                    requiredTier = { RankTicketRoutes.requiredTier(it, base) },
                    ticketSource = { source },
                ),
            )

            // Free route: zero source calls, no header
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            http.newCall(
                Request.Builder().url(server.url("/api/v1/discover/most-bookmarked?type=illust")).build(),
            ).execute().use { assertEquals(200, it.code) }
            assertNull(server.takeRequest().getHeader(RankTicketRoutes.HEADER))
            assertTrue(seenTiers.isEmpty())

            // MAX route: asks source for MAX
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            http.newCall(
                Request.Builder().url(server.url("/api/v1/discover/most-bookmarked?type=illust&year=2020")).build(),
            ).execute().use { assertEquals(200, it.code) }
            assertEquals("rt1.valid.sig", server.takeRequest().getHeader(RankTicketRoutes.HEADER))
            assertEquals(listOf(MembershipTier.MAX), seenTiers)
        }
    }

    @Test
    fun `strips caller-supplied ticket header when source throws`() {
        MockWebServer().use { server ->
            val base = server.url("/")
            val http = client(
                RankTicketInterceptor(
                    requiredTier = { RankTicketRoutes.requiredTier(it, base) },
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
    fun `retries once on 403 plan_required and on 200 preview when a ticket was attached`() {
        MockWebServer().use { server ->
            val renewCalls = AtomicInteger()
            var currentTicket: String? = "rt1.stale.sig"
            var renewResult: String? = "rt1.fresh.sig"
            val source = object : RankTicketSource {
                override fun currentTicket(required: MembershipTier): String? = currentTicket
                override fun renewAfterRejection(required: MembershipTier, rejected: String?): String? {
                    renewCalls.incrementAndGet()
                    assertEquals(currentTicket, rejected)
                    return renewResult
                }
            }
            val base = server.url("/")
            val http = client(
                RankTicketInterceptor(
                    requiredTier = { RankTicketRoutes.requiredTier(it, base) },
                    ticketSource = { source },
                ),
            )

            // 1) Paging 403 plan_required → renews and succeeds on single retry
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

            // 2) First-page 200 with X-Shaft-Rank-Preview: 1 despite sending a ticket (e.g. key rotation) → renews & retries once
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .addHeader(RankTicketRoutes.PREVIEW_HEADER, "1")
                    .setBody("""{"items":[],"preview":true}"""),
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"items":[1,2,3]}"""))
            http.newCall(Request.Builder().url(server.url("/api/v1/discover/wallpapers")).build())
                .execute()
                .use {
                    assertEquals(200, it.code)
                    assertEquals("""{"items":[1,2,3]}""", it.body!!.string())
                }
            assertEquals("rt1.stale.sig", server.takeRequest().getHeader(RankTicketRoutes.HEADER))
            assertEquals("rt1.fresh.sig", server.takeRequest().getHeader(RankTicketRoutes.HEADER))
            assertEquals(2, renewCalls.get())

            // 3) First-page 200 preview when NO ticket was attached (free user or PRO on MAX rank) → never calls renew
            currentTicket = null
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .addHeader(RankTicketRoutes.PREVIEW_HEADER, "1")
                    .setBody("""{"items":[],"preview":true}"""),
            )
            http.newCall(Request.Builder().url(server.url("/api/v1/discover/artists?sort=avg")).build())
                .execute()
                .use {
                    assertEquals(200, it.code)
                    assertEquals("""{"items":[],"preview":true}""", it.body!!.string())
                }
            assertNull(server.takeRequest().getHeader(RankTicketRoutes.HEADER))
            assertEquals(2, renewCalls.get())

            // 4) 403 plan_required when renew returns null → no retry, original 403 body intact
            currentTicket = "rt1.stale.sig"
            renewResult = null
            val forbiddenBody = """{"error":"plan_required","requiredTier":"max"}"""
            server.enqueue(MockResponse().setResponseCode(403).setBody(forbiddenBody))
            http.newCall(Request.Builder().url(server.url("/api/v1/discover/artists?sort=avg&offset=20")).build())
                .execute()
                .use {
                    assertEquals(403, it.code)
                    assertEquals(forbiddenBody, it.body!!.string())
                }
            server.takeRequest()
            assertEquals(3, renewCalls.get())

            // 5) 403 non-plan_required (e.g. Cloudflare HTML) and 426 → never calls renew
            renewResult = "rt1.should-not-use.sig"
            server.enqueue(MockResponse().setResponseCode(403).setBody("<html>Just a moment...</html>"))
            http.newCall(Request.Builder().url(server.url("/api/v1/trending/users?offset=20")).build())
                .execute()
                .use { assertEquals(403, it.code) }
            server.takeRequest()
            server.enqueue(MockResponse().setResponseCode(426).setBody("""{"error":"upgrade_required"}"""))
            http.newCall(Request.Builder().url(server.url("/api/v1/discover/wallpapers?offset=20")).build())
                .execute()
                .use { assertEquals(426, it.code) }
            server.takeRequest()
            assertEquals(3, renewCalls.get())
        }
    }

    @Test
    fun `emits telemetry events for renewed recovery, final 403, preview downgrade, and 426`() {
        MockWebServer().use { server ->
            val events = mutableListOf<RankTicketEvent>()
            var ticket: String? = "rt1.old.sig"
            var renewed: String? = "rt1.new.sig"
            val source = object : RankTicketSource {
                override fun currentTicket(required: MembershipTier): String? = ticket
                override fun renewAfterRejection(required: MembershipTier, rejected: String?): String? = renewed
            }
            val base = server.url("/")
            val http = client(
                RankTicketInterceptor(
                    requiredTier = { RankTicketRoutes.requiredTier(it, base) },
                    ticketSource = { source },
                    routeFor = { RankTicketRoutes.routeFor(it, base) },
                    onEvent = { events += it },
                ),
            )

            // 1) 403 → renewed → 200 emits RENEWED_OK
            server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"plan_required"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            http.newCall(Request.Builder().url(server.url("/api/v1/discover/series?offset=20")).build()).execute().close()

            // 2) 403 with no renewal emits PLAN_REQUIRED
            renewed = null
            server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"plan_required"}"""))
            http.newCall(Request.Builder().url(server.url("/api/v1/discover/artists?sort=avg&offset=20")).build()).execute().close()

            // 3) 200 preview with ticket and no renewal emits PREVIEW_DOWNGRADE
            server.enqueue(MockResponse().setResponseCode(200).addHeader(RankTicketRoutes.PREVIEW_HEADER, "1").setBody("{}"))
            http.newCall(Request.Builder().url(server.url("/api/v1/discover/wallpapers")).build()).execute().close()

            // 4) 426 emits UPGRADE_REQUIRED
            ticket = null
            server.enqueue(MockResponse().setResponseCode(426).setBody("""{"error":"upgrade_required"}"""))
            http.newCall(Request.Builder().url(server.url("/api/v1/discover/most-bookmarked?year=2020&offset=20")).build()).execute().close()

            assertEquals(
                listOf(
                    RankTicketEvent(TemplateRoute.SERIES_RANK, MembershipTier.PRO, Analytics.RankServerDenyResult.RENEWED_OK, true),
                    RankTicketEvent(TemplateRoute.ARTIST_AVG_RANK, MembershipTier.MAX, Analytics.RankServerDenyResult.PLAN_REQUIRED, true),
                    RankTicketEvent(TemplateRoute.WALLPAPER_RANK, MembershipTier.PRO, Analytics.RankServerDenyResult.PREVIEW_DOWNGRADE, true),
                    RankTicketEvent(TemplateRoute.YEAR_RANK, MembershipTier.MAX, Analytics.RankServerDenyResult.UPGRADE_REQUIRED, false),
                ),
                events,
            )
        }
    }

    @Test
    fun `ignores 426 and 403 responses after cross-origin redirect to unprotected host`() {
        MockWebServer().use { protectedServer ->
            MockWebServer().use { externalServer ->
                val events = mutableListOf<RankTicketEvent>()
                val renewCalls = AtomicInteger()
                val source = object : RankTicketSource {
                    override fun currentTicket(required: MembershipTier): String = "rt1.valid.sig"
                    override fun renewAfterRejection(required: MembershipTier, rejected: String?): String? {
                        renewCalls.incrementAndGet()
                        return "rt1.fresh.sig"
                    }
                }
                val base = protectedServer.url("/")
                val http = client(
                    RankTicketInterceptor(
                        requiredTier = { RankTicketRoutes.requiredTier(it, base) },
                        ticketSource = { source },
                        routeFor = { RankTicketRoutes.routeFor(it, base) },
                        onEvent = { events += it },
                    ),
                )

                // Redirect to another origin that returns 426
                protectedServer.enqueue(
                    MockResponse().setResponseCode(302)
                        .addHeader("Location", externalServer.url("/captive-portal").toString()),
                )
                externalServer.enqueue(MockResponse().setResponseCode(426).setBody("""{"error":"upgrade_required"}"""))
                http.newCall(Request.Builder().url(protectedServer.url("/api/v1/discover/wallpapers?offset=20")).build())
                    .execute()
                    .use { assertEquals(426, it.code) }

                assertTrue(events.isEmpty())
                assertEquals(0, renewCalls.get())
            }
        }
    }

    @Test
    fun `retries repeatable POST body intact and skips retry on one-shot POST body`() {
        MockWebServer().use { server ->
            val events = mutableListOf<RankTicketEvent>()
            val renewCalls = AtomicInteger()
            val source = object : RankTicketSource {
                override fun currentTicket(required: MembershipTier): String = "rt1.stale.sig"
                override fun renewAfterRejection(required: MembershipTier, rejected: String?): String {
                    renewCalls.incrementAndGet()
                    return "rt1.fresh.sig"
                }
            }
            val http = client(
                RankTicketInterceptor(
                    requiredTier = { url ->
                        if (url.encodedPath == "/v1/corpus/topic-updates") MembershipTier.MAX else null
                    },
                    ticketSource = { source },
                    routeFor = { url ->
                        if (url.encodedPath == "/v1/corpus/topic-updates") TemplateRoute.CORPUS_TOPIC_UPDATES else null
                    },
                    onEvent = { events += it },
                ),
            )
            val jsonType = "application/json; charset=utf-8".toMediaType()
            val payload = """{"tags":["miku"],"r18":0,"limit":20}"""

            // 1) Repeatable POST body (same as Retrofit GsonRequestBodyConverter): renews and re-sends exact JSON
            server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"plan_required","requiredTier":"max"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"illusts":[]}"""))
            val repeatableReq = Request.Builder()
                .url(server.url("/v1/corpus/topic-updates"))
                .post(payload.toRequestBody(jsonType))
                .build()
            http.newCall(repeatableReq).execute().use { assertEquals(200, it.code) }
            val first = server.takeRequest()
            val retry = server.takeRequest()
            assertEquals("rt1.stale.sig", first.getHeader(RankTicketRoutes.HEADER))
            assertEquals(payload, first.body.readUtf8())
            assertEquals("rt1.fresh.sig", retry.getHeader(RankTicketRoutes.HEADER))
            assertEquals(payload, retry.body.readUtf8())
            assertEquals(1, renewCalls.get())

            // 2) One-shot POST body: does not retry or consume renew budget, emits PLAN_REQUIRED
            val oneShotBody = object : RequestBody() {
                override fun contentType() = jsonType
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) {
                    sink.writeUtf8(payload)
                }
            }
            server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"plan_required","requiredTier":"max"}"""))
            val oneShotReq = Request.Builder()
                .url(server.url("/v1/corpus/topic-updates"))
                .post(oneShotBody)
                .build()
            http.newCall(oneShotReq).execute().use { assertEquals(403, it.code) }
            server.takeRequest()
            assertEquals(1, renewCalls.get())
            assertEquals(
                listOf(
                    RankTicketEvent(TemplateRoute.CORPUS_TOPIC_UPDATES, MembershipTier.MAX, Analytics.RankServerDenyResult.RENEWED_OK, true),
                    RankTicketEvent(TemplateRoute.CORPUS_TOPIC_UPDATES, MembershipTier.MAX, Analytics.RankServerDenyResult.PLAN_REQUIRED, true),
                ),
                events,
            )
        }
    }
}
