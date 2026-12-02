package ceui.pixiv.shaftapi

data class YearInReviewReport(
    val version: Int,
    val year: Int,
    val period: YearInReviewPeriod?,
    val sources: YearInReviewSources?,
    val browsing: YearInReviewBrowsing?,
    val actions: YearInReviewActions?,
    val overlap: YearInReviewOverlap?,
    val months: List<YearInReviewMonth>?,
)

data class YearInReviewPeriod(val asOf: Long)

data class YearInReviewSources(
    val browsing: YearInReviewSource?,
    val actions: YearInReviewSource?,
)

data class YearInReviewSource(
    val status: String?,
    val truncated: Boolean,
    val countedSince: Long?,
)

data class YearInReviewBrowsing(
    val records: Int,
    val activeDays: Int,
    val longestStreak: Int,
    val latest: YearInReviewItem?,
    val mostRevisited: List<YearInReviewItem>?,
    val preferences: YearInReviewPreferences?,
)

data class YearInReviewActions(
    val totals: YearInReviewActionCounts?,
    val firstBookmark: YearInReviewItem?,
    val latestBookmark: YearInReviewItem?,
    val preferences: YearInReviewPreferences?,
)

data class YearInReviewActionCounts(
    val bookmark: Int,
    val unbookmark: Int,
    val download: Int,
    val follow: Int,
    val unfollow: Int,
)

data class YearInReviewItem(
    val type: String?,
    val id: Long,
    val title: String?,
    val name: String?,
    val retainedViewCount: Int?,
)

data class YearInReviewPreferences(
    val topArtists: List<YearInReviewArtist>?,
    val topTags: List<YearInReviewTag>?,
)

data class YearInReviewArtist(val id: Long, val name: String?)
data class YearInReviewTag(val name: String?, val translation: String?)

data class YearInReviewOverlap(
    val browsedAndBookmarkedWorks: Int,
    val browsedAndDownloadedWorks: Int,
    val browsedAndFollowedCreators: Int,
)

data class YearInReviewMonth(
    val month: Int,
    val browsing: Int?,
    val actions: YearInReviewActionCounts?,
)
