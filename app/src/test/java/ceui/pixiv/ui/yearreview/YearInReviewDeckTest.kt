package ceui.pixiv.ui.yearreview

import ceui.pixiv.shaftapi.YearInReviewActionCounts
import ceui.pixiv.shaftapi.YearInReviewActions
import ceui.pixiv.shaftapi.YearInReviewArtist
import ceui.pixiv.shaftapi.YearInReviewArtlistsPlatform
import ceui.pixiv.shaftapi.YearInReviewBrowsing
import ceui.pixiv.shaftapi.YearInReviewItem
import ceui.pixiv.shaftapi.YearInReviewMonth
import ceui.pixiv.shaftapi.YearInReviewOverlap
import ceui.pixiv.shaftapi.YearInReviewPeriod
import ceui.pixiv.shaftapi.YearInReviewPlatform
import ceui.pixiv.shaftapi.YearInReviewPreferences
import ceui.pixiv.shaftapi.YearInReviewReport
import ceui.pixiv.shaftapi.YearInReviewSource
import ceui.pixiv.shaftapi.YearInReviewSources
import ceui.pixiv.shaftapi.YearInReviewTag
import ceui.pixiv.shaftapi.YearInReviewTranslatePlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YearInReviewDeckTest {

    @Test
    fun fullReportBuildsAllEightChaptersInOrder() {
        val report = sampleFullReport()
        val deck = buildYearInReviewDeck(report)

        assertEquals(8, deck.size)
        assertTrue(deck[0] is YearInReviewPage.Cover)
        assertEquals(8, (deck[0] as YearInReviewPage.Cover).totalPages)
        assertTrue(deck[1] is YearInReviewPage.Browsing)
        assertTrue(deck[2] is YearInReviewPage.Revisited)
        assertTrue(deck[3] is YearInReviewPage.Actions)
        assertTrue(deck[4] is YearInReviewPage.Overlap)
        assertTrue(deck[5] is YearInReviewPage.Taste)
        assertTrue(deck[6] is YearInReviewPage.Monthly)
        assertTrue(deck[7] is YearInReviewPage.Finale)

        val monthly = deck[6] as YearInReviewPage.Monthly
        assertEquals(8, monthly.peakMonth?.month)
        val finale = deck[7] as YearInReviewPage.Finale
        assertEquals(8, finale.peakMonth)
        assertEquals("Artist A", finale.topArtist?.name)
    }

    @Test
    fun sparseReportSkipsEmptyOptionalChaptersAndPreservesSourceStatus() {
        val report = YearInReviewReport(
            version = 1,
            year = 2026,
            period = YearInReviewPeriod(1_796_169_600_000L),
            sources = YearInReviewSources(
                browsing = YearInReviewSource("disabled", false, null),
                actions = null,
            ),
            browsing = null,
            actions = null,
            overlap = YearInReviewOverlap(0, 0, 0),
            months = emptyList(),
        )
        val deck = buildYearInReviewDeck(report)

        assertEquals(3, deck.size)
        assertTrue(deck[0] is YearInReviewPage.Cover)
        assertEquals(3, (deck[0] as YearInReviewPage.Cover).totalPages)
        assertTrue(deck[1] is YearInReviewPage.Browsing)
        assertEquals("disabled", (deck[1] as YearInReviewPage.Browsing).source?.status)
        assertTrue(deck[2] is YearInReviewPage.Finale)
    }

    @Test
    fun duplicateFirstAndLatestBookmarksAreDeduplicated() {
        val same = YearInReviewItem("illust", 999L, "Work", null, null)
        val report = sampleFullReport().copy(
            actions = YearInReviewActions(
                totals = YearInReviewActionCounts(5, 0, 1, 2, 0),
                firstBookmark = same,
                latestBookmark = same.copy(),
                preferences = null,
            ),
        )
        val actionsPage = buildYearInReviewDeck(report).filterIsInstance<YearInReviewPage.Actions>().single()
        assertEquals(999L, actionsPage.firstBookmark?.id)
        assertNull(actionsPage.latestBookmark)
    }

    @Test
    fun sameIdWithDifferentTypeIsNotDeduplicated() {
        val report = sampleFullReport().copy(
            actions = YearInReviewActions(
                totals = YearInReviewActionCounts(5, 0, 1, 2, 0),
                firstBookmark = YearInReviewItem("illust", 777L, "Illust", null, null),
                latestBookmark = YearInReviewItem("novel", 777L, "Novel", null, null),
                preferences = null,
            ),
        )
        val actionsPage = buildYearInReviewDeck(report).filterIsInstance<YearInReviewPage.Actions>().single()
        assertEquals("illust", actionsPage.firstBookmark?.type)
        assertEquals("novel", actionsPage.latestBookmark?.type)
    }

    @Test
    fun tastePageUsesSingleAvailableTabWithoutToggle() {
        val report = sampleFullReport().copy(
            actions = YearInReviewActions(
                totals = YearInReviewActionCounts(3, 0, 0, 0, 0),
                firstBookmark = null,
                latestBookmark = null,
                preferences = null,
            ),
        )
        val tastePage = buildYearInReviewDeck(report).filterIsInstance<YearInReviewPage.Taste>().single()
        assertFalse(tastePage.hasBothTabs)
        assertEquals(TasteSourceTab.BROWSING, tastePage.defaultTab)
    }

    @Test
    fun collectPrefetchTargetsDeduplicatesAndRespectsCaps() {
        val report = sampleFullReport()
        val targets = collectPrefetchTargets(report)

        assertTrue(targets.illustIds.contains(101L))
        assertTrue(targets.illustIds.contains(102L))
        assertTrue(targets.novelIds.contains(201L))
        assertTrue(targets.userIds.contains(301L))
        assertEquals(targets.illustIds.distinct().size, targets.illustIds.size)
        assertEquals(targets.userIds.distinct().size, targets.userIds.size)
    }

    @Test
    fun findPeakMonthReturnsNullWhenAllZero() {
        val months = listOf(
            YearInReviewMonth(1, 0, YearInReviewActionCounts(0, 0, 0, 0, 0)),
            YearInReviewMonth(2, null, null),
        )
        assertNull(findPeakMonth(months))
    }

    @Test
    fun monthlyPageTracksIndependentPeaksForBrowsingAndBookmarks() {
        val report = sampleFullReport().copy(
            months = listOf(
                YearInReviewMonth(3, 500, YearInReviewActionCounts(5, 0, 2, 1, 0)),
                YearInReviewMonth(11, 100, YearInReviewActionCounts(300, 0, 40, 10, 0)),
            ),
        )
        val monthly = buildYearInReviewDeck(report).filterIsInstance<YearInReviewPage.Monthly>().single()
        assertEquals(3, monthly.peakBrowsingMonth?.month)
        assertEquals(11, monthly.peakBookmarkMonth?.month)
        assertTrue(monthly.hasBrowsingSeries)
        assertTrue(monthly.hasBookmarkSeries)
    }

    @Test
    fun pendingRefreshRemapsSavedPageByChapterIdAndSkipsRedundantPendingEmissions() {
        val pendingReport = sampleFullReport().copy(
            sources = YearInReviewSources(
                browsing = YearInReviewSource("ready", false, 1_767_225_600_000L),
                actions = YearInReviewSource("pending", false, null),
            ),
            actions = null,
            overlap = null,
        )
        val readyReport = sampleFullReport()

        val pendingPages = buildYearInReviewDeck(pendingReport)
        val readyPages = buildYearInReviewDeck(readyReport)
        val pendingMonthlyIdx = pendingPages.indexOfFirst { it is YearInReviewPage.Monthly }
        val readyMonthlyIdx = readyPages.indexOfFirst { it is YearInReviewPage.Monthly }
        assertTrue(pendingMonthlyIdx > 0)
        assertTrue(readyMonthlyIdx > pendingMonthlyIdx)

        // When Overlap is inserted before Monthly on silent refresh, saved page index must follow Monthly.
        assertEquals(
            readyMonthlyIdx,
            YearInReviewViewModel.remapPageIndex(pendingPages, readyPages, pendingMonthlyIdx),
        )

        val pendingState = YearInReviewState.Ready(pendingReport, pendingPages)
        val stillPendingState = YearInReviewState.Ready(
            pendingReport.copy(period = YearInReviewPeriod(1_796_169_605_000L)),
            pendingPages,
        )
        val readyState = YearInReviewState.Ready(readyReport, readyPages)
        assertFalse(YearInReviewViewModel.shouldEmitPendingRefresh(pendingState, stillPendingState))
        assertTrue(YearInReviewViewModel.shouldEmitPendingRefresh(pendingState, readyState))
    }

    @Test
    fun buildYearInReviewDeckOmitsArtlistsWhenDisabledForLite() {
        val artlistStats = YearInReviewArtlistsPlatform(createdCount = 3, curatedWorks = 42, savesReceived = 9)
        val reportOnlyArtlists = sampleFullReport().copy(
            platform = YearInReviewPlatform(artlists = artlistStats),
        )
        val fullPages = buildYearInReviewDeck(reportOnlyArtlists, includeArtlists = true)
        val litePages = buildYearInReviewDeck(reportOnlyArtlists, includeArtlists = false)

        assertEquals(artlistStats, fullPages.filterIsInstance<YearInReviewPage.Platform>().single().artlists)
        assertTrue(litePages.filterIsInstance<YearInReviewPage.Platform>().isEmpty())

        val reportMixed = sampleFullReport().copy(
            platform = YearInReviewPlatform(
                translate = YearInReviewTranslatePlatform(requests = 5, totalChars = 1200L),
                artlists = artlistStats,
            ),
        )
        val liteMixedPlatform = buildYearInReviewDeck(reportMixed, includeArtlists = false)
            .filterIsInstance<YearInReviewPage.Platform>()
            .single()
        assertNull(liteMixedPlatform.artlists)
        assertEquals(5, liteMixedPlatform.translate?.requests)
    }

    private fun sampleFullReport(): YearInReviewReport = YearInReviewReport(
        version = 1,
        year = 2026,
        period = YearInReviewPeriod(1_796_169_600_000L),
        sources = YearInReviewSources(
            browsing = YearInReviewSource("ready", false, 1_767_225_600_000L),
            actions = YearInReviewSource("ready", false, 1_767_225_600_000L),
        ),
        browsing = YearInReviewBrowsing(
            records = 1280,
            activeDays = 214,
            longestStreak = 38,
            latest = YearInReviewItem("novel", 201L, "Midnight Story", null, null),
            mostRevisited = listOf(
                YearInReviewItem("illust", 101L, "Starlight", null, 19),
                YearInReviewItem("illust", 102L, "Morning Light", null, 11),
            ),
            preferences = YearInReviewPreferences(
                topArtists = listOf(YearInReviewArtist(302L, "Artist B")),
                topTags = listOf(YearInReviewTag("original", "原创")),
            ),
        ),
        actions = YearInReviewActions(
            totals = YearInReviewActionCounts(bookmark = 340, unbookmark = 12, download = 195, follow = 48, unfollow = 3),
            firstBookmark = YearInReviewItem("illust", 103L, "First Gem", null, null),
            latestBookmark = YearInReviewItem("illust", 104L, "Latest Gem", null, null),
            preferences = YearInReviewPreferences(
                topArtists = listOf(YearInReviewArtist(301L, "Artist A"), YearInReviewArtist(302L, "Artist B")),
                topTags = listOf(YearInReviewTag("landscape", "风景"), YearInReviewTag("original", "原创")),
            ),
        ),
        overlap = YearInReviewOverlap(
            browsedAndBookmarkedWorks = 220,
            browsedAndDownloadedWorks = 140,
            browsedAndFollowedCreators = 31,
        ),
        months = listOf(
            YearInReviewMonth(1, 80, YearInReviewActionCounts(20, 0, 10, 4, 0)),
            YearInReviewMonth(5, 160, YearInReviewActionCounts(42, 1, 22, 6, 0)),
            YearInReviewMonth(8, 310, YearInReviewActionCounts(78, 2, 41, 11, 0)),
        ),
    )
}
