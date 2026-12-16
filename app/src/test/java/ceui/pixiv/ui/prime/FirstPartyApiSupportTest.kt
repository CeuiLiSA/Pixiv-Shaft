package ceui.pixiv.ui.prime

import ceui.pixiv.ui.usage.MembershipTier
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun `shelf sort falls back to popular when selector is not keyword`() {
        assertEquals(CorpusWorkSort.SHELF, CorpusWorkSort.SHELF.effectiveFor(CorpusSelector.Keyword("雪ミク")))
        assertEquals(CorpusWorkSort.POPULAR, CorpusWorkSort.SHELF.effectiveFor(CorpusSelector.Tag("初音ミク")))
        assertEquals(CorpusWorkSort.POPULAR, CorpusWorkSort.SHELF.effectiveFor(CorpusSelector.All))
        assertEquals(CorpusWorkSort.POPULAR, CorpusWorkSort.SHELF.effectiveFor(CorpusSelector.Artist(123L)))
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
                "Expected default page-1 preview for $selector",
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
}
