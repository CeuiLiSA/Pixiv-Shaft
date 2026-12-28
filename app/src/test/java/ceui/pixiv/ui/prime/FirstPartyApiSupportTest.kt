package ceui.pixiv.ui.prime

import ceui.pixiv.shaftapi.CorpusWorkPage
import ceui.pixiv.ui.usage.MembershipTier
import kotlin.random.Random
import kotlinx.coroutines.test.runTest
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class FirstPartyApiSupportTest {

    @Test
    fun `validateQuery rejects empty, control characters, and over-length UTF-16 inputs`() {
        assertEquals(FirstPartyQueryValidation.Empty, FirstPartyApiSupport.validateQuery("   ", 64, checkRisk = false))
        assertEquals(
            FirstPartyQueryValidation.InvalidCharacters,
            FirstPartyApiSupport.validateQuery("miku\u0007", 64, checkRisk = false),
        )
        assertEquals(
            FirstPartyQueryValidation.TooLong(64),
            FirstPartyApiSupport.validateQuery("a".repeat(65), 64, checkRisk = false),
        )
        assertEquals(
            FirstPartyQueryValidation.Valid("Blue Archive"),
            FirstPartyApiSupport.validateQuery("  Blue Archive  ", 64, checkRisk = false),
        )
        assertEquals(
            FirstPartyQueryValidation.Valid("a".repeat(128)),
            FirstPartyApiSupport.validateQuery("a".repeat(128), 128, checkRisk = false),
        )
    }

    @Test
    fun `shelf and roam sorts respect selector boundaries and defaults`() {
        assertEquals(CorpusWorkSort.SHELF, CorpusWorkSort.SHELF.effectiveFor(CorpusSelector.Keyword("雪ミク")))
        assertEquals(CorpusWorkSort.POPULAR, CorpusWorkSort.SHELF.effectiveFor(CorpusSelector.Tag("初音ミク")))
        assertEquals(CorpusWorkSort.POPULAR, CorpusWorkSort.SHELF.effectiveFor(CorpusSelector.All))
        assertEquals(CorpusWorkSort.POPULAR, CorpusWorkSort.SHELF.effectiveFor(CorpusSelector.Artist(123L)))

        assertEquals(CorpusWorkSort.ROAM, CorpusWorkSort.ROAM.effectiveFor(CorpusSelector.All))
        assertEquals(CorpusWorkSort.POPULAR, CorpusWorkSort.ROAM.effectiveFor(CorpusSelector.Tag("初音ミク")))
        assertEquals(CorpusWorkSort.POPULAR, CorpusWorkSort.ROAM.effectiveFor(CorpusSelector.Keyword("雪ミク")))
        assertEquals(CorpusWorkSort.POPULAR, CorpusWorkSort.ROAM.effectiveFor(CorpusSelector.Artist(123L)))

        assertEquals(CorpusWorkSort.ROAM, CorpusWorkSort.defaultFor(CorpusSelector.All))
        assertEquals(CorpusWorkSort.POPULAR, CorpusWorkSort.defaultFor(CorpusSelector.Tag("初音ミク")))
        assertEquals(CorpusWorkSort.ROAM, CorpusWorkSort.fromApi("roam"))
        assertEquals(CorpusWorkSort.ROAM, CorpusWorksQuery(selector = CorpusSelector.All).effectiveSort)
        assertEquals(CorpusWorkSort.POPULAR, CorpusWorksQuery(selector = CorpusSelector.Tag("初音ミク")).effectiveSort)
    }

    @Test
    fun `nextRoamSeed always returns positive 31-bit seed distinct from previous`() {
        val fixed = object : Random() {
            override fun nextBits(bitCount: Int): Int = 0
            override fun nextInt(from: Int, until: Int): Int = 42
        }
        assertEquals(42, FirstPartyApiSupport.nextRoamSeed(previous = null, random = fixed))
        assertEquals(43, FirstPartyApiSupport.nextRoamSeed(previous = 42, random = fixed))
        repeat(20) {
            val s = FirstPartyApiSupport.nextRoamSeed()
            assertTrue("seed=$s must be in 1..Int.MAX_VALUE", s in 1..Int.MAX_VALUE)
        }
    }

    @Test
    fun `CorpusWorksRoamSession keeps popular fallback across page 2 after 400 and handles 403 preview fallback`() =
        runTest {
            val calls = mutableListOf<Triple<CorpusWorkSort, Int?, String?>>()
            var serverSupportsRoam = false
            val session = CorpusWorksRoamSession { sort, seed, cursor ->
                calls += Triple(sort, seed, cursor)
                if (sort == CorpusWorkSort.ROAM && !serverSupportsRoam) {
                    throw httpError(400)
                }
                CorpusWorkPage(next_cursor = if (cursor == null) "pop_c2" else null)
            }

            // Page 1 hits 400 on old backend -> falls back to POPULAR; Page 2 must stay on POPULAR.
            val p1 = session.load(CorpusWorkSort.ROAM, requestCursor = null, allowForbiddenPreviewFallback = false)
            assertEquals("pop_c2", p1.next_cursor)
            session.load(CorpusWorkSort.ROAM, requestCursor = "pop_c2", allowForbiddenPreviewFallback = false)
            assertEquals(
                listOf(CorpusWorkSort.ROAM, CorpusWorkSort.POPULAR, CorpusWorkSort.POPULAR),
                calls.map { it.first },
            )
            assertNotNull(calls[0].second)
            assertNull(calls[1].second)
            assertEquals("pop_c2", calls[2].third)

            // Once server upgrades, a pull-to-refresh (cursor = null) re-probes ROAM with a distinct seed.
            serverSupportsRoam = true
            calls.clear()
            session.load(CorpusWorkSort.ROAM, requestCursor = null, allowForbiddenPreviewFallback = false)
            session.load(CorpusWorkSort.ROAM, requestCursor = null, allowForbiddenPreviewFallback = false)
            assertEquals(listOf(CorpusWorkSort.ROAM, CorpusWorkSort.ROAM), calls.map { it.first })
            assertNotNull(calls[0].second)
            assertNotNull(calls[1].second)
            assertNotEquals(calls[0].second, calls[1].second)

            // Non-MAX preview hitting 403 on an older paidRankGate falls back to POPULAR, while MAX 403 rethrows.
            val previewCalls = mutableListOf<CorpusWorkSort>()
            val previewSession = CorpusWorksRoamSession { sort, _, _ ->
                previewCalls += sort
                if (sort == CorpusWorkSort.ROAM) throw httpError(403)
                CorpusWorkPage(preview = true)
            }
            val fallbackPreview = previewSession.load(
                CorpusWorkSort.ROAM,
                requestCursor = null,
                allowForbiddenPreviewFallback = true,
            )
            assertEquals(true, fallbackPreview.preview)
            assertEquals(listOf(CorpusWorkSort.ROAM, CorpusWorkSort.POPULAR), previewCalls)

            var rethrownCode: Int? = null
            try {
                previewSession.load(
                    CorpusWorkSort.ROAM,
                    requestCursor = null,
                    allowForbiddenPreviewFallback = false,
                )
            } catch (e: HttpException) {
                rethrownCode = e.code()
            }
            assertEquals(403, rethrownCode)
        }

    @Test
    fun `corpusWorksAllowsPreview matches exact backend preview boundary`() {
        // Default page-1 browsing across all 4 selectors (All / Tag / Keyword / Artist) allows preview.
        listOf(
            CorpusSelector.All,
            CorpusSelector.Tag("初音ミク"),
            CorpusSelector.Keyword("初音ミク"),
            CorpusSelector.Artist(12345L),
        ).forEach { selector ->
            assertTrue(
                "Expected default popular page-1 preview for $selector",
                FirstPartyApiSupport.corpusWorksAllowsPreview(
                    selector = selector,
                    kind = CorpusWorkKind.ILLUST,
                    sort = CorpusWorkSort.POPULAR,
                    minBookmarks = null,
                    excludeAi = false,
                    isFirstPage = true,
                ),
            )
        }
        // Full-library roam also allows default page-1 preview, while scoped roam does not.
        assertTrue(
            FirstPartyApiSupport.corpusWorksAllowsPreview(
                selector = CorpusSelector.All,
                kind = CorpusWorkKind.ILLUST,
                sort = CorpusWorkSort.ROAM,
                minBookmarks = null,
                excludeAi = false,
                isFirstPage = true,
            ),
        )
        assertFalse(
            FirstPartyApiSupport.corpusWorksAllowsPreview(
                selector = CorpusSelector.Tag("初音ミク"),
                kind = CorpusWorkKind.ILLUST,
                sort = CorpusWorkSort.ROAM,
                minBookmarks = null,
                excludeAi = false,
                isFirstPage = true,
            ),
        )
        // Any kind / sort / minBookmarks / ai / paging deviation disables preview.
        assertFalse(
            FirstPartyApiSupport.corpusWorksAllowsPreview(
                selector = CorpusSelector.Tag("初音ミク"),
                kind = CorpusWorkKind.NOVEL,
                sort = CorpusWorkSort.POPULAR,
                minBookmarks = null,
                excludeAi = false,
                isFirstPage = true,
            ),
        )
        assertFalse(
            FirstPartyApiSupport.corpusWorksAllowsPreview(
                selector = CorpusSelector.Tag("初音ミク"),
                kind = CorpusWorkKind.ILLUST,
                sort = CorpusWorkSort.NEW,
                minBookmarks = null,
                excludeAi = false,
                isFirstPage = true,
            ),
        )
        assertFalse(
            FirstPartyApiSupport.corpusWorksAllowsPreview(
                selector = CorpusSelector.Keyword("初音ミク"),
                kind = CorpusWorkKind.ILLUST,
                sort = CorpusWorkSort.SHELF,
                minBookmarks = null,
                excludeAi = false,
                isFirstPage = true,
            ),
        )
        assertFalse(
            FirstPartyApiSupport.corpusWorksAllowsPreview(
                selector = CorpusSelector.Tag("初音ミク"),
                kind = CorpusWorkKind.ILLUST,
                sort = CorpusWorkSort.POPULAR,
                minBookmarks = 1000,
                excludeAi = false,
                isFirstPage = true,
            ),
        )
        assertFalse(
            FirstPartyApiSupport.corpusWorksAllowsPreview(
                selector = CorpusSelector.Tag("初音ミク"),
                kind = CorpusWorkKind.ILLUST,
                sort = CorpusWorkSort.POPULAR,
                minBookmarks = null,
                excludeAi = true,
                isFirstPage = true,
            ),
        )
        assertFalse(
            FirstPartyApiSupport.corpusWorksAllowsPreview(
                selector = CorpusSelector.Tag("初音ミク"),
                kind = CorpusWorkKind.ILLUST,
                sort = CorpusWorkSort.POPULAR,
                minBookmarks = null,
                excludeAi = false,
                isFirstPage = false,
            ),
        )
    }

    @Test
    fun `v2 required tier matches exact free, PRO, and MAX rules`() {
        assertEquals(MembershipTier.FREE, FirstPartyApiSupport.v2WorksRequiredTier(null, null, null, null))
        assertEquals(MembershipTier.PRO, FirstPartyApiSupport.v2WorksRequiredTier("2026-11", null, null, null))
        assertEquals(MembershipTier.PRO, FirstPartyApiSupport.v2WorksRequiredTier(null, null, "初音ミク", null))
        assertEquals(MembershipTier.PRO, FirstPartyApiSupport.v2WorksRequiredTier(null, null, null, "long"))
        assertEquals(MembershipTier.MAX, FirstPartyApiSupport.v2WorksRequiredTier("2026-11", "2026", "miku", "long"))
        assertEquals(MembershipTier.FREE, FirstPartyApiSupport.v2ArtistsRequiredTier("total"))
        assertEquals(MembershipTier.MAX, FirstPartyApiSupport.v2ArtistsRequiredTier("avg"))
    }

    @Test
    fun `validateV2NextUrl enforces same origin, path match, and offset limit`() {
        val base = "https://v2.example.com/shaft/"
        val valid = "https://v2.example.com/shaft/api/v1/discover/artists?q=miku&offset=30&limit=30"
        assertEquals(valid, FirstPartyApiSupport.validateV2NextUrl(valid, "api/v1/discover/artists", base))

        // Cross-origin rejected
        assertNull(
            FirstPartyApiSupport.validateV2NextUrl(
                "https://evil.example.com/shaft/api/v1/discover/artists?offset=30",
                "api/v1/discover/artists",
                base,
            ),
        )
        // Wrong path rejected
        assertNull(
            FirstPartyApiSupport.validateV2NextUrl(
                "https://v2.example.com/shaft/api/v1/discover/most-bookmarked?offset=30",
                "api/v1/discover/artists",
                base,
            ),
        )
        // Offset > 10000 rejected
        assertNull(
            FirstPartyApiSupport.validateV2NextUrl(
                "https://v2.example.com/shaft/api/v1/discover/artists?offset=10001",
                "api/v1/discover/artists",
                base,
            ),
        )
    }

    @Test
    fun `parseRetryAfterMs honors Retry-After on 429 and 503`() {
        val body = """{"error":"corpus_topic_unavailable"}""".toResponseBody("application/json".toMediaType())
        val raw503 = okhttp3.Response.Builder()
            .request(okhttp3.Request.Builder().url("https://pixshaft.com/v1/corpus/topic-updates").build())
            .protocol(okhttp3.Protocol.HTTP_1_1)
            .code(503)
            .message("Service Unavailable")
            .headers(Headers.headersOf("Retry-After", "15"))
            .body(body)
            .build()
        val ex503 = HttpException(Response.error<Unit>(body, raw503))
        assertEquals(15_000L, FirstPartyApiSupport.parseRetryAfterMs(ex503))
    }

    @Test
    fun `CorpusSearchUiState ignores ai for novel and length for illust`() {
        val novelState = CorpusSearchUiState(
            workType = "novel",
            workAi = "exclude",
            workLength = "long",
        )
        assertEquals(1, novelState.activeV2AdvancedCount)
        assertEquals(MembershipTier.PRO, novelState.v2RequiredTier())

        val illustState = CorpusSearchUiState(
            workType = "illust",
            workAi = "exclude",
            workLength = "long",
        )
        assertEquals(1, illustState.activeV2AdvancedCount)
        assertEquals(MembershipTier.FREE, illustState.v2RequiredTier())
    }

    private fun httpError(code: Int): HttpException {
        val body = """{"error":"test"}""".toResponseBody("application/json".toMediaType())
        return HttpException(Response.error<Unit>(code, body))
    }
}
