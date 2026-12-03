package ceui.pixiv.shaftapi

data class YearInReviewReport(
    val version: Int = 0,
    val year: Int = 0,
    val period: YearInReviewPeriod? = null,
    val sources: YearInReviewSources? = null,
    val browsing: YearInReviewBrowsing? = null,
    val actions: YearInReviewActions? = null,
    val overlap: YearInReviewOverlap? = null,
    val months: List<YearInReviewMonth>? = null,
    val tasteComparison: YearInReviewTasteComparison? = null,
    val platform: YearInReviewPlatform? = null,
    val appVersions: List<YearInReviewAppVersion>? = null,
)

data class YearInReviewPeriod(
    val asOf: Long = 0L,
    val timeZone: String? = null,
    val startAt: Long = 0L,
    val endAtExclusive: Long = 0L,
)

data class YearInReviewSources(
    val browsing: YearInReviewSource? = null,
    val actions: YearInReviewSource? = null,
    val platform: YearInReviewSource? = null,
)

data class YearInReviewSource(
    val status: String? = null,
    val truncated: Boolean = false,
    val countedSince: Long? = null,
    val basis: String? = null,
    val availableSince: Long? = null,
    val includedInstallations: Int? = null,
    val excludedSharedInstallations: Int? = null,
)

data class YearInReviewDayCount(
    val date: String = "",
    val count: Int = 0,
)

data class YearInReviewTimeSlots(
    val dawn: Int = 0,
    val morning: Int = 0,
    val afternoon: Int = 0,
    val evening: Int = 0,
)

data class YearInReviewTypeCounts(
    val illust: Int = 0,
    val manga: Int = 0,
    val novel: Int = 0,
    val user: Int = 0,
)

data class YearInReviewWorkFormats(
    val illust: Int = 0,
    val manga: Int = 0,
    val ugoira: Int = 0,
    val novel: Int = 0,
)

data class YearInReviewAiSplit(
    val handDrawn: Int = 0,
    val aiGenerated: Int = 0,
    val unknown: Int = 0,
)

data class YearInReviewRatingSplit(
    val allAges: Int = 0,
    val r18: Int = 0,
    val r18g: Int = 0,
    val unknown: Int = 0,
)

data class YearInReviewOrientationSplit(
    val portrait: Int = 0,
    val landscape: Int = 0,
    val square: Int = 0,
    val unknown: Int = 0,
)

data class YearInReviewPageStats(
    val singlePage: Int = 0,
    val multiPage: Int = 0,
    val totalPages: Int = 0,
    val maxPages: Int = 0,
    val longestWork: YearInReviewItem? = null,
)

data class YearInReviewNovelStats(
    val count: Int = 0,
    val totalChars: Long = 0L,
    val maxChars: Int = 0,
    val longestNovel: YearInReviewItem? = null,
)

data class YearInReviewPopularityBuckets(
    val under100: Int = 0,
    val b100to999: Int = 0,
    val b1kTo9k: Int = 0,
    val over10k: Int = 0,
)

data class YearInReviewPopularity(
    val sampled: Int = 0,
    val buckets: YearInReviewPopularityBuckets? = null,
    val medianBookmarks: Int = 0,
    val avgBookmarks: Int = 0,
    val mostPopularWork: YearInReviewItem? = null,
    val mostNicheWork: YearInReviewItem? = null,
)

data class YearInReviewEra(
    val oldestYear: Int? = null,
    val newestYear: Int? = null,
    val currentYearWorks: Int = 0,
    val classicWorks: Int = 0,
    val oldestWork: YearInReviewItem? = null,
)

data class YearInReviewNamedCount(
    val name: String = "",
    val works: Int = 0,
)

data class YearInReviewSeriesStat(
    val id: Long = 0L,
    val title: String? = null,
    val type: String? = null,
    val works: Int = 0,
)

data class YearInReviewYearCount(
    val year: Int = 0,
    val works: Int = 0,
)

data class YearInReviewActivitySummary(
    val activeDays: Int = 0,
    val longestStreak: Int = 0,
    val longestStreakStart: String? = null,
    val longestStreakEnd: String? = null,
    val busiestDay: YearInReviewDayCount? = null,
    val firstDay: String? = null,
    val lastDay: String? = null,
    val busiestHour: Int? = null,
    val byHour: List<Int>? = null,
    val byWeekday: List<Int>? = null,
    val timeSlots: YearInReviewTimeSlots? = null,
    val weekdayTotal: Int = 0,
    val weekendTotal: Int = 0,
    val weekdayDays: Int = 0,
    val weekendDays: Int = 0,
    val quarters: List<Int>? = null,
    val avgPerActiveDay: Double = 0.0,
    val medianPerActiveDay: Int = 0,
    val burstDays: Int = 0,
    val daily: List<YearInReviewDayCount>? = null,
)

data class YearInReviewBrowsing(
    val records: Int = 0,
    val activeDays: Int = 0,
    val longestStreak: Int = 0,
    val latest: YearInReviewItem? = null,
    val mostRevisited: List<YearInReviewItem>? = null,
    val preferences: YearInReviewPreferences? = null,
    val distinctWorks: Int = 0,
    val distinctCreatorsViewed: Int = 0,
    val totalRetainedViews: Int = 0,
    val revisitedWorksCount: Int = 0,
    val byType: YearInReviewTypeCounts? = null,
    val longestStreakStart: String? = null,
    val longestStreakEnd: String? = null,
    val busiestDay: YearInReviewDayCount? = null,
    val firstDay: String? = null,
    val lastDay: String? = null,
    val busiestHour: Int? = null,
    val byHour: List<Int>? = null,
    val byWeekday: List<Int>? = null,
    val timeSlots: YearInReviewTimeSlots? = null,
    val weekdayTotal: Int = 0,
    val weekendTotal: Int = 0,
    val weekdayDays: Int = 0,
    val weekendDays: Int = 0,
    val quarters: List<Int>? = null,
    val avgPerActiveDay: Double = 0.0,
    val medianPerActiveDay: Int = 0,
    val burstDays: Int = 0,
    val daily: List<YearInReviewDayCount>? = null,
    val mostRevisitedCreators: List<YearInReviewItem>? = null,
) {
    fun asActivity(): YearInReviewActivitySummary = YearInReviewActivitySummary(
        activeDays = activeDays,
        longestStreak = longestStreak,
        longestStreakStart = longestStreakStart,
        longestStreakEnd = longestStreakEnd,
        busiestDay = busiestDay,
        firstDay = firstDay,
        lastDay = lastDay,
        busiestHour = busiestHour,
        byHour = byHour,
        byWeekday = byWeekday,
        timeSlots = timeSlots,
        weekdayTotal = weekdayTotal,
        weekendTotal = weekendTotal,
        weekdayDays = weekdayDays,
        weekendDays = weekendDays,
        quarters = quarters,
        avgPerActiveDay = avgPerActiveDay,
        medianPerActiveDay = medianPerActiveDay,
        burstDays = burstDays,
        daily = daily,
    )
}

data class YearInReviewActions(
    val totals: YearInReviewActionCounts? = null,
    val firstBookmark: YearInReviewItem? = null,
    val latestBookmark: YearInReviewItem? = null,
    val preferences: YearInReviewPreferences? = null,
    val bookmarkTypes: YearInReviewTypeCounts? = null,
    val distinctBookmarkedWorks: Int = 0,
    val distinctTargets: YearInReviewActionCounts? = null,
    val bookmarkedAndDownloadedWorks: Int = 0,
    val activeDays: Int = 0,
    val longestStreak: Int = 0,
    val longestStreakStart: String? = null,
    val longestStreakEnd: String? = null,
    val busiestDay: YearInReviewDayCount? = null,
    val firstDay: String? = null,
    val lastDay: String? = null,
    val busiestHour: Int? = null,
    val byHour: List<Int>? = null,
    val byWeekday: List<Int>? = null,
    val timeSlots: YearInReviewTimeSlots? = null,
    val weekdayTotal: Int = 0,
    val weekendTotal: Int = 0,
    val weekdayDays: Int = 0,
    val weekendDays: Int = 0,
    val quarters: List<Int>? = null,
    val avgPerActiveDay: Double = 0.0,
    val medianPerActiveDay: Int = 0,
    val burstDays: Int = 0,
    val daily: List<YearInReviewDayCount>? = null,
    val bookmarkActivity: YearInReviewActivitySummary? = null,
) {
    fun asActivity(): YearInReviewActivitySummary = YearInReviewActivitySummary(
        activeDays = activeDays,
        longestStreak = longestStreak,
        longestStreakStart = longestStreakStart,
        longestStreakEnd = longestStreakEnd,
        busiestDay = busiestDay,
        firstDay = firstDay,
        lastDay = lastDay,
        busiestHour = busiestHour,
        byHour = byHour,
        byWeekday = byWeekday,
        timeSlots = timeSlots,
        weekdayTotal = weekdayTotal,
        weekendTotal = weekendTotal,
        weekdayDays = weekdayDays,
        weekendDays = weekendDays,
        quarters = quarters,
        avgPerActiveDay = avgPerActiveDay,
        medianPerActiveDay = medianPerActiveDay,
        burstDays = burstDays,
        daily = daily,
    )
}

data class YearInReviewActionCounts(
    val bookmark: Int = 0,
    val unbookmark: Int = 0,
    val download: Int = 0,
    val follow: Int = 0,
    val unfollow: Int = 0,
)

data class YearInReviewItem(
    val type: String? = null,
    val id: Long = 0L,
    val title: String? = null,
    val name: String? = null,
    val retainedViewCount: Int? = null,
    val thumbnailUrl: String? = null,
    val at: Long? = null,
    val pageCount: Int? = null,
    val textLength: Int? = null,
    val totalBookmarks: Int? = null,
    val createDate: String? = null,
    val communityBookmarks: Int? = null,
    val earlierThanPct: Int? = null,
    val userAt: Long? = null,
)

data class YearInReviewPreferences(
    val topArtists: List<YearInReviewArtist>? = null,
    val topTags: List<YearInReviewTag>? = null,
    val sampledWorks: Int = 0,
    val worksWithArtist: Int = 0,
    val taggedWorks: Int = 0,
    val publicationYears: List<YearInReviewYearCount>? = null,
    val workFormats: YearInReviewWorkFormats? = null,
    val aiSplit: YearInReviewAiSplit? = null,
    val ratingSplit: YearInReviewRatingSplit? = null,
    val orientationSplit: YearInReviewOrientationSplit? = null,
    val hdWorks: Int = 0,
    val pages: YearInReviewPageStats? = null,
    val novels: YearInReviewNovelStats? = null,
    val popularity: YearInReviewPopularity? = null,
    val era: YearInReviewEra? = null,
    val topTools: List<YearInReviewNamedCount>? = null,
    val topSeries: List<YearInReviewSeriesStat>? = null,
)

data class YearInReviewArtist(
    val id: Long = 0L,
    val name: String? = null,
    val works: Int = 0,
)

data class YearInReviewTag(
    val name: String? = null,
    val translation: String? = null,
    val works: Int = 0,
)

data class YearInReviewOverlap(
    val browsedAndBookmarkedWorks: Int = 0,
    val browsedAndDownloadedWorks: Int = 0,
    val browsedAndFollowedCreators: Int = 0,
)

data class YearInReviewSharedArtist(
    val id: Long = 0L,
    val name: String? = null,
    val browsedWorks: Int = 0,
    val bookmarkedWorks: Int = 0,
)

data class YearInReviewSharedTag(
    val name: String? = null,
    val translation: String? = null,
    val browsedWorks: Int = 0,
    val bookmarkedWorks: Int = 0,
)

data class YearInReviewTasteComparison(
    val sharedTopArtists: List<YearInReviewSharedArtist>? = null,
    val sharedTopTags: List<YearInReviewSharedTag>? = null,
    val browsedOnlyTags: List<YearInReviewTag>? = null,
    val bookmarkedOnlyTags: List<YearInReviewTag>? = null,
)

data class YearInReviewPlatform(
    val presence: YearInReviewPresence? = null,
    val search: YearInReviewSearchPlatform? = null,
    val translate: YearInReviewTranslatePlatform? = null,
    val artlists: YearInReviewArtlistsPlatform? = null,
    val membership: YearInReviewMembershipPlatform? = null,
    val community: YearInReviewCommunityPlatform? = null,
)

data class YearInReviewPresence(
    val activeDays: Int = 0,
    val bookmarkedDays: Int = 0,
    val longestStreak: Int = 0,
    val longestStreakStart: String? = null,
    val longestStreakEnd: String? = null,
    val firstDay: String? = null,
    val lastDay: String? = null,
    val byWeekday: List<Int>? = null,
    val byMonth: List<Int>? = null,
    val countedSince: Long? = null,
)

data class YearInReviewQueryCount(
    val query: String = "",
    val count: Int = 0,
)

data class YearInReviewSearchContentCounts(
    val illust: Int = 0,
    val novel: Int = 0,
)

data class YearInReviewSearchPlatform(
    val status: String? = null,
    val truncated: Boolean = false,
    val countedSince: Long? = null,
    val totalRequests: Int = 0,
    val totalFlows: Int = 0,
    val successRequests: Int = 0,
    val cacheHits: Int = 0,
    val borrowedRequests: Int = 0,
    val firstPages: Int = 0,
    val nextPages: Int = 0,
    val maxFlowPages: Int = 0,
    val avgDurationMs: Int? = null,
    val byContent: YearInReviewSearchContentCounts? = null,
    val activeDays: Int = 0,
    val busiestHour: Int? = null,
    val byHour: List<Int>? = null,
    val byWeekday: List<Int>? = null,
    val topQueries: List<YearInReviewQueryCount>? = null,
)

data class YearInReviewTranslatePlatform(
    val requests: Int = 0,
    val successRequests: Int = 0,
    val totalChars: Long = 0L,
    val totalItems: Int = 0,
    val maxCharsInOne: Int = 0,
    val activeDays: Int = 0,
    val topModel: String? = null,
    val truncated: Boolean = false,
    val countedSince: Long? = null,
)

data class YearInReviewTopArtlist(
    val id: Long = 0L,
    val name: String = "",
    val workCount: Int = 0,
    val saveCount: Int = 0,
)

data class YearInReviewArtlistsPlatform(
    val createdCount: Int = 0,
    val createdInYear: Int = 0,
    val curatedWorks: Int = 0,
    val curatedInYear: Int = 0,
    val savesReceived: Int = 0,
    val savedOthersCount: Int = 0,
    val savedInYear: Int = 0,
    val topArtlist: YearInReviewTopArtlist? = null,
)

data class YearInReviewMembershipPlatform(
    val plan: String? = null,
    val planStartedAt: Long? = null,
    val planExpiresAt: Long? = null,
    val afdianOrdersInYear: Int = 0,
    val afdianMonthsInYear: Int = 0,
    val sharedPoolDispatches: Int = 0,
    val sharedPoolBorrows: Int = 0,
    val referralInvited: Int = 0,
    val referralQualified: Int = 0,
    val referralRetained: Int = 0,
    val referralRewardDays: Int = 0,
    val hasCloudBackup: Boolean = false,
    val backupUpdatedAt: Long? = null,
)

data class YearInReviewCommunityPlatform(
    val sampledWorks: Int = 0,
    val matchedWorks: Int = 0,
    val totalCommunityBookmarks: Int = 0,
    val mostResonantWork: YearInReviewItem? = null,
    val earlyDiscoveryWork: YearInReviewItem? = null,
    val rareGemWork: YearInReviewItem? = null,
)

data class YearInReviewAppVersion(
    val version: String = "",
    val count: Int = 0,
)

data class YearInReviewMonth(
    val month: Int = 0,
    val browsing: Int? = null,
    val actions: YearInReviewActionCounts? = null,
)
