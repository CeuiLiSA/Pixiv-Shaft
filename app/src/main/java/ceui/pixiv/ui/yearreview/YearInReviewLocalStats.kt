package ceui.pixiv.ui.yearreview

import ceui.pixiv.shaftapi.YearInReviewArtist
import ceui.pixiv.shaftapi.YearInReviewDayCount
import ceui.pixiv.shaftapi.YearInReviewItem
import ceui.pixiv.shaftapi.YearInReviewTag
import ceui.pixiv.shaftapi.YearInReviewYearCount

internal data class YearInReviewLocalStats(
    val library: LocalLibraryStats? = null,
    val following: LocalFollowingStats? = null,
    val reading: LocalReadingStats? = null,
    val downloads: LocalDownloadStats? = null,
    val habits: LocalHabitsStats? = null,
) {
    val hasAnyData: Boolean
        get() = library != null || following != null || reading != null || downloads != null || habits != null
}

internal data class LocalLibraryStats(
    val totalWorks: Int,
    val publicCount: Int,
    val privateCount: Int,
    val illustCount: Int,
    val mangaCount: Int,
    val ugoiraCount: Int,
    val novelCount: Int,
    val handDrawnCount: Int,
    val aiCount: Int,
    val allAgesCount: Int,
    val r18Count: Int,
    val r18gCount: Int,
    val portraitCount: Int,
    val landscapeCount: Int,
    val squareCount: Int,
    val hdCount: Int,
    val singlePageCount: Int,
    val multiPageCount: Int,
    val totalPages: Long,
    val maxPages: Int,
    val longestWork: YearInReviewItem?,
    val totalNovelChars: Long,
    val maxNovelChars: Int,
    val longestNovel: YearInReviewItem?,
    val seriesWorksCount: Int,
    val invisibleCount: Int,
    val popularityUnder100: Int,
    val popularity100To999: Int,
    val popularity1kTo9k: Int,
    val popularityOver10k: Int,
    val avgBookmarks: Int,
    val mostPopularWork: YearInReviewItem?,
    val mostNicheWork: YearInReviewItem?,
    val oldestYear: Int?,
    val currentYearWorks: Int,
    val classicWorks: Int,
    val publicationYears: List<YearInReviewYearCount>,
    val topArtists: List<YearInReviewArtist>,
    val topTags: List<YearInReviewTag>,
)

internal data class LocalFollowingStats(
    val totalFollowing: Int,
    val publicFollowing: Int,
    val privateFollowing: Int,
    val invalidFollowing: Int,
    val cachedProfiles: Int,
    val illustArtists: Int,
    val mangaArtists: Int,
    val ugoiraArtists: Int,
    val novelArtists: Int,
    val handDrawnArtists: Int,
    val aiArtists: Int,
    val topTags: List<YearInReviewTag>,
)

internal data class LocalNovelReadingStats(
    val totalDurationMs: Long,
    val totalCharsRead: Long,
    val totalFlips: Long,
    val activeDays: Int,
    val longestStreak: Int,
    val busiestDay: YearInReviewDayCount?,
    val daily: List<YearInReviewDayCount>,
    val novelsOpened: Int,
    val novelsCompleted: Int,
    val totalOpens: Int,
    val topNovelId: Long?,
    val topNovelDurationMs: Long,
    val topNovelChars: Long,
    val bookmarksInYear: Int,
    val annotationsInYear: Int,
    val notesInYear: Int,
)

internal data class LocalComicReadingStats(
    val comicsOpened: Int,
    val comicsCompleted: Int,
    val totalDurationMs: Long,
    val totalFlips: Long,
    val totalOpens: Int,
    val topComicId: Long?,
    val topComicDurationMs: Long,
    val bookmarksInYear: Int,
)

internal data class LocalReadingStats(
    val novel: LocalNovelReadingStats?,
    val comic: LocalComicReadingStats?,
)

internal data class LocalDownloadStats(
    val totalFiles: Int,
    val distinctWorks: Int,
    val activeDays: Int,
    val longestStreak: Int,
    val busiestDay: YearInReviewDayCount?,
    val busiestHour: Int?,
    val byHour: List<Int>,
    val byMonth: List<Int>,
    val truncated: Boolean,
)

internal data class LocalHabitsStats(
    val searchesInYear: Int,
    val pinnedQueriesCount: Int,
    val keywordSearches: Int,
    val idSearches: Int,
    val urlSearches: Int,
    val searchActiveDays: Int,
    val pinnedKeywords: List<String>,
    val watchLaterIllusts: Int,
    val watchLaterNovels: Int,
    val pinnedUsers: Int,
    val mutedTags: Int,
    val mutedWorks: Int,
    val mutedUsers: Int,
    val synonymTargets: Int,
    val synonymAliases: Int,
    val localHistoryInYear: Int,
    val localIllustHistory: Int,
    val localNovelHistory: Int,
    val localUserHistory: Int,
    val chatMessagesSent: Int,
    val chatWorksShared: Int,
    val chatActiveDays: Int,
    val chatRooms: Int,
)
