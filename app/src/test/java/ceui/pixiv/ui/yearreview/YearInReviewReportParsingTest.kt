package ceui.pixiv.ui.yearreview

import ceui.pixiv.shaftapi.YearInReviewReport
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YearInReviewReportParsingTest {
    private val gson = Gson()

    @Test
    fun parsesFullExpandedBackendPayload() {
        val json = """
            {
              "version": 1,
              "year": 2026,
              "period": { "timeZone": "Asia/Shanghai", "startAt": 1767196800000, "endAtExclusive": 1798732800000, "asOf": 1780000000000 },
              "sources": {
                "browsing": { "status": "ready", "truncated": false, "countedSince": 1767196800000 },
                "actions": { "status": "ready", "truncated": false, "countedSince": 1778457600000, "includedInstallations": 2, "excludedSharedInstallations": 1 },
                "platform": { "status": "ready" }
              },
              "browsing": {
                "records": 420,
                "distinctWorks": 390,
                "distinctCreatorsViewed": 30,
                "totalRetainedViews": 680,
                "revisitedWorksCount": 55,
                "byType": { "illust": 300, "manga": 60, "novel": 30, "user": 30 },
                "activeDays": 88,
                "longestStreak": 14,
                "longestStreakStart": "2026-04-01",
                "longestStreakEnd": "2026-04-14",
                "busiestDay": { "date": "2026-05-01", "count": 42 },
                "busiestHour": 23,
                "byHour": [5,2,1,0,0,0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,20,25,30],
                "byWeekday": [50,60,55,70,65,80,40],
                "quarters": [100,120,110,90],
                "avgPerActiveDay": 4.8,
                "medianPerActiveDay": 4,
                "burstDays": 3,
                "daily": [{ "date": "2026-05-01", "count": 42 }],
                "preferences": {
                  "sampledWorks": 100,
                  "worksWithArtist": 98,
                  "taggedWorks": 95,
                  "workFormats": { "illust": 70, "manga": 15, "ugoira": 5, "novel": 10 },
                  "aiSplit": { "handDrawn": 85, "aiGenerated": 10, "unknown": 5 },
                  "orientationSplit": { "portrait": 60, "landscape": 25, "square": 5, "unknown": 0 },
                  "hdWorks": 40,
                  "popularity": {
                    "sampled": 90,
                    "buckets": { "under100": 5, "b100to999": 20, "b1kTo9k": 45, "over10k": 20 },
                    "medianBookmarks": 2500,
                    "avgBookmarks": 6100
                  },
                  "topTools": [{ "name": "CLIP STUDIO PAINT", "works": 42 }],
                  "topSeries": [{ "id": 12, "title": "Series A", "type": "novel", "works": 4 }]
                }
              },
              "tasteComparison": {
                "sharedTopArtists": [{ "id": 15, "name": "Artist", "browsedWorks": 8, "bookmarkedWorks": 5 }],
                "sharedTopTags": [{ "name": "原創", "translation": "原创", "browsedWorks": 20, "bookmarkedWorks": 12 }]
              },
              "platform": {
                "presence": { "activeDays": 60, "bookmarkedDays": 40, "longestStreak": 12 },
                "search": { "totalRequests": 120, "totalFlows": 50, "cacheHits": 40, "borrowedRequests": 30, "nextPages": 70, "maxFlowPages": 6, "topQueries": [{ "query": "原創", "count": 10 }] },
                "translate": { "requests": 15, "successRequests": 14, "totalChars": 18000, "topModel": "gpt-5.4-mini" },
                "artlists": { "createdCount": 2, "curatedWorks": 45, "savesReceived": 8 },
                "membership": { "plan": "pro", "afdianMonthsInYear": 3, "sharedPoolDispatches": 12, "sharedPoolBorrows": 200, "hasCloudBackup": true },
                "community": {
                  "sampledWorks": 50,
                  "matchedWorks": 30,
                  "totalCommunityBookmarks": 1200,
                  "earlyDiscoveryWork": { "type": "illust", "id": 101, "title": "Gem", "communityBookmarks": 80, "earlierThanPct": 85 }
                }
              },
              "appVersions": [{ "version": "4.9.5", "count": 120 }]
            }
        """.trimIndent()

        val report = gson.fromJson(json, YearInReviewReport::class.java)
        assertEquals(1, report.version)
        assertEquals(2026, report.year)
        assertEquals(680, report.browsing?.totalRetainedViews)
        assertEquals(5, report.browsing?.preferences?.workFormats?.ugoira)
        assertEquals("CLIP STUDIO PAINT", report.browsing?.preferences?.topTools?.first()?.name)
        assertEquals(15L, report.tasteComparison?.sharedTopArtists?.first()?.id)
        assertEquals(40, report.platform?.search?.cacheHits)
        assertEquals(18000L, report.platform?.translate?.totalChars)
        assertEquals(85, report.platform?.community?.earlyDiscoveryWork?.earlierThanPct)
        assertEquals("4.9.5", report.appVersions?.first()?.version)
    }

    @Test
    fun legacyPoolOnlyMembershipPayloadDoesNotCreatePlatformPage() {
        val json = """
            {
              "version": 1,
              "year": 2026,
              "period": { "asOf": 1780000000000 },
              "platform": {
                "membership": { "sharedPoolDispatches": 18, "sharedPoolBorrows": 260 }
              }
            }
        """.trimIndent()
        val report = gson.fromJson(json, YearInReviewReport::class.java)
        val deck = buildYearInReviewDeck(report)
        assertTrue(deck.none { it is YearInReviewPage.Platform })
    }

    @Test
    fun parsesLegacyMinimalV1PayloadWithoutCrashing() {
        val json = """{"version":1,"year":2026,"period":{"asOf":1780000000000},"sources":{"browsing":{"status":"disabled","truncated":false}}}"""
        val report = gson.fromJson(json, YearInReviewReport::class.java)
        assertNotNull(report)
        assertEquals(2026, report.year)
        assertEquals("disabled", report.sources?.browsing?.status)
    }

    @Test
    fun epochDayAndShanghaiYearRangeAreConsistent() {
        assertEquals("2026-01-01", YearInReviewLocalStatsCollector.epochDayToIsoDate(20454))
        val (start, end) = YearInReviewViewModel.shanghaiYearRange(2026)
        assertEquals(1767196800000L, start)
        assertEquals(1798732800000L, end)
        assertTrue(end > start)
    }

    @Test
    fun balancedPercentagesSumTo100AndTagsDeduplicateByDisplayLabel() {
        assertEquals(listOf(83, 17), computeBalancedPercentages(listOf(121, 24)))
        assertEquals(listOf(97, 1, 2), computeBalancedPercentages(listOf(98, 1, 2)))
        assertEquals(100, computeBalancedPercentages(listOf(26, 34, 32, 9)).sum())

        val deduped = YearInReviewLocalStatsCollector.deduplicateTagsByLabel(
            listOf(
                ceui.pixiv.shaftapi.YearInReviewTag("オリジナル", "原创", 40),
                ceui.pixiv.shaftapi.YearInReviewTag("原创", null, 15),
                ceui.pixiv.shaftapi.YearInReviewTag("landscape", "风景", 22),
            ),
            limit = 8,
        )
        assertEquals(2, deduped.size)
        assertEquals("原创", deduped[0].displayLabel())
        assertEquals(55, deduped[0].works)
        assertEquals("风景", deduped[1].displayLabel())

        // Stacked bar widths must preserve visibility for tiny segments without exceeding usable width.
        val widths = computeStackedWidths(listOf(1051, 16, 5, 45), usableWidth = 900f, minSegmentWidth = 18f)
        assertEquals(4, widths.size)
        widths.forEach { w -> assertTrue("each segment must meet min width, got $w", w >= 17.99f) }
        assertEquals(900f, widths.sum(), 0.5f)
    }
}
