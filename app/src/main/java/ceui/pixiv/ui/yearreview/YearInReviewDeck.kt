package ceui.pixiv.ui.yearreview

import ceui.pixiv.shaftapi.YearInReviewActions
import ceui.pixiv.shaftapi.YearInReviewArtist
import ceui.pixiv.shaftapi.YearInReviewBrowsing
import ceui.pixiv.shaftapi.YearInReviewItem
import ceui.pixiv.shaftapi.YearInReviewMonth
import ceui.pixiv.shaftapi.YearInReviewOverlap
import ceui.pixiv.shaftapi.YearInReviewPreferences
import ceui.pixiv.shaftapi.YearInReviewReport
import ceui.pixiv.shaftapi.YearInReviewSource
import ceui.pixiv.shaftapi.YearInReviewTag

internal enum class ChapterTone {
    COVER,
    BROWSING,
    REVISITED,
    ACTIONS,
    OVERLAP,
    TASTE,
    MONTHLY,
    FINALE,
}

internal enum class TasteSourceTab {
    ACTIONS,
    BROWSING,
}

internal data class PrefetchTargets(
    val illustIds: List<Long>,
    val novelIds: List<Long>,
    val userIds: List<Long>,
)

internal sealed interface YearInReviewPage {
    val id: String
    val tone: ChapterTone

    data class Cover(
        val year: Int,
        val asOf: Long?,
        val heroItems: List<YearInReviewItem>,
        val totalPages: Int,
    ) : YearInReviewPage {
        override val id: String = "cover"
        override val tone: ChapterTone = ChapterTone.COVER
    }

    data class Browsing(
        val browsing: YearInReviewBrowsing?,
        val source: YearInReviewSource?,
    ) : YearInReviewPage {
        override val id: String = "browsing"
        override val tone: ChapterTone = ChapterTone.BROWSING
    }

    data class Revisited(
        val leadItem: YearInReviewItem,
        val secondaryItems: List<YearInReviewItem>,
        val latestItem: YearInReviewItem?,
    ) : YearInReviewPage {
        override val id: String = "revisited"
        override val tone: ChapterTone = ChapterTone.REVISITED
    }

    data class Actions(
        val actions: YearInReviewActions?,
        val source: YearInReviewSource?,
        val firstBookmark: YearInReviewItem?,
        val latestBookmark: YearInReviewItem?,
    ) : YearInReviewPage {
        override val id: String = "actions"
        override val tone: ChapterTone = ChapterTone.ACTIONS
    }

    data class Overlap(
        val overlap: YearInReviewOverlap,
        val browsingRecords: Int,
        val totalBookmarks: Int,
        val totalDownloads: Int,
        val totalFollows: Int,
    ) : YearInReviewPage {
        override val id: String = "overlap"
        override val tone: ChapterTone = ChapterTone.OVERLAP
    }

    data class Taste(
        val browsingArtists: List<YearInReviewArtist>,
        val browsingTags: List<YearInReviewTag>,
        val actionArtists: List<YearInReviewArtist>,
        val actionTags: List<YearInReviewTag>,
        val defaultTab: TasteSourceTab,
    ) : YearInReviewPage {
        override val id: String = "taste"
        override val tone: ChapterTone = ChapterTone.TASTE

        val hasBrowsing: Boolean get() = browsingArtists.isNotEmpty() || browsingTags.isNotEmpty()
        val hasActions: Boolean get() = actionArtists.isNotEmpty() || actionTags.isNotEmpty()
        val hasBothTabs: Boolean get() = hasBrowsing && hasActions
    }

    data class Monthly(
        val year: Int,
        val months: List<YearInReviewMonth>,
        val peakMonth: YearInReviewMonth?,
        val peakBrowsingMonth: YearInReviewMonth?,
        val peakBookmarkMonth: YearInReviewMonth?,
        val hasBrowsingSeries: Boolean,
        val hasBookmarkSeries: Boolean,
    ) : YearInReviewPage {
        override val id: String = "monthly"
        override val tone: ChapterTone = ChapterTone.MONTHLY
    }

    data class Finale(
        val year: Int,
        val asOf: Long?,
        val records: Int?,
        val activeDays: Int?,
        val longestStreak: Int?,
        val bookmarks: Int?,
        val downloads: Int?,
        val follows: Int?,
        val topArtist: YearInReviewArtist?,
        val topTag: YearInReviewTag?,
        val peakMonth: Int?,
    ) : YearInReviewPage {
        override val id: String = "finale"
        override val tone: ChapterTone = ChapterTone.FINALE
    }
}

internal fun YearInReviewItem?.isValidItem(): Boolean = this != null && id > 0L

internal fun YearInReviewItem.sameTargetAs(other: YearInReviewItem?): Boolean =
    other != null && id == other.id && type == other.type

internal fun buildYearInReviewDeck(report: YearInReviewReport): List<YearInReviewPage> {
    val pages = mutableListOf<YearInReviewPage>()

    val browsing = report.browsing
    val actions = report.actions
    val revisited = browsing?.mostRevisited.orEmpty().filter { it.isValidItem() }.take(3)
    val latestView = browsing?.latest?.takeIf { it.isValidItem() }
    val firstBookmark = actions?.firstBookmark?.takeIf { it.isValidItem() }
    val latestBookmark = actions?.latestBookmark
        ?.takeIf { it.isValidItem() && !it.sameTargetAs(firstBookmark) }

    val heroItems = buildList {
        revisited.forEach { add(it) }
        latestBookmark?.let { candidate ->
            if (none { it.sameTargetAs(candidate) }) add(candidate)
        }
        firstBookmark?.let { candidate ->
            if (none { it.sameTargetAs(candidate) }) add(candidate)
        }
        latestView?.let { candidate ->
            if (none { it.sameTargetAs(candidate) }) add(candidate)
        }
    }.take(2)

    val browsingArtists = validArtists(browsing?.preferences)
    val browsingTags = validTags(browsing?.preferences)
    val actionArtists = validArtists(actions?.preferences)
    val actionTags = validTags(actions?.preferences)

    val validMonths = report.months.orEmpty()
        .filter { it.month in 1..12 && (it.browsing != null || it.actions != null) }
        .sortedBy { it.month }
    val peakMonth = findPeakMonth(validMonths)

    // Placeholder for cover, patched with final page count at the end.
    pages += YearInReviewPage.Cover(
        year = report.year,
        asOf = report.period?.asOf,
        heroItems = heroItems,
        totalPages = 1,
    )

    if (browsing != null || report.sources?.browsing != null) {
        pages += YearInReviewPage.Browsing(
            browsing = browsing,
            source = report.sources?.browsing,
        )
    }

    val leadRevisited = revisited.firstOrNull() ?: latestView
    if (leadRevisited != null) {
        val secondary = revisited.drop(1)
        val distinctLatest = latestView?.takeUnless { candidate ->
            candidate.sameTargetAs(leadRevisited) || secondary.any { it.sameTargetAs(candidate) }
        }
        pages += YearInReviewPage.Revisited(
            leadItem = leadRevisited,
            secondaryItems = secondary,
            latestItem = distinctLatest,
        )
    }

    if (actions?.totals != null || report.sources?.actions != null) {
        pages += YearInReviewPage.Actions(
            actions = actions,
            source = report.sources?.actions,
            firstBookmark = firstBookmark,
            latestBookmark = latestBookmark,
        )
    }

    report.overlap?.let { overlap ->
        val totalOverlap = overlap.browsedAndBookmarkedWorks +
            overlap.browsedAndDownloadedWorks +
            overlap.browsedAndFollowedCreators
        if (totalOverlap > 0) {
            val totals = actions?.totals
            pages += YearInReviewPage.Overlap(
                overlap = overlap,
                browsingRecords = browsing?.records ?: 0,
                totalBookmarks = totals?.bookmark ?: 0,
                totalDownloads = totals?.download ?: 0,
                totalFollows = totals?.follow ?: 0,
            )
        }
    }

    val hasBrowsingTaste = browsingArtists.isNotEmpty() || browsingTags.isNotEmpty()
    val hasActionTaste = actionArtists.isNotEmpty() || actionTags.isNotEmpty()
    if (hasBrowsingTaste || hasActionTaste) {
        val defaultTab = when {
            hasActionTaste && !hasBrowsingTaste -> TasteSourceTab.ACTIONS
            hasBrowsingTaste && !hasActionTaste -> TasteSourceTab.BROWSING
            (actionArtists.size + actionTags.size) >= (browsingArtists.size + browsingTags.size) ->
                TasteSourceTab.ACTIONS
            else -> TasteSourceTab.BROWSING
        }
        pages += YearInReviewPage.Taste(
            browsingArtists = browsingArtists,
            browsingTags = browsingTags,
            actionArtists = actionArtists,
            actionTags = actionTags,
            defaultTab = defaultTab,
        )
    }

    if (validMonths.isNotEmpty()) {
        val peakBrowsing = validMonths
            .maxByOrNull { (it.browsing ?: 0).coerceAtLeast(0) }
            ?.takeIf { (it.browsing ?: 0) > 0 }
        val peakBookmark = validMonths
            .maxByOrNull { (it.actions?.bookmark ?: 0).coerceAtLeast(0) }
            ?.takeIf { (it.actions?.bookmark ?: 0) > 0 }
        pages += YearInReviewPage.Monthly(
            year = report.year,
            months = validMonths,
            peakMonth = peakMonth,
            peakBrowsingMonth = peakBrowsing,
            peakBookmarkMonth = peakBookmark,
            hasBrowsingSeries = peakBrowsing != null,
            hasBookmarkSeries = peakBookmark != null,
        )
    }

    val topArtist = actionArtists.firstOrNull() ?: browsingArtists.firstOrNull()
    val topTag = actionTags.firstOrNull() ?: browsingTags.firstOrNull()
    pages += YearInReviewPage.Finale(
        year = report.year,
        asOf = report.period?.asOf,
        records = browsing?.records,
        activeDays = browsing?.activeDays,
        longestStreak = browsing?.longestStreak,
        bookmarks = actions?.totals?.bookmark,
        downloads = actions?.totals?.download,
        follows = actions?.totals?.follow,
        topArtist = topArtist,
        topTag = topTag,
        peakMonth = peakMonth?.month,
    )

    val count = pages.size
    pages[0] = (pages[0] as YearInReviewPage.Cover).copy(totalPages = count)
    return pages
}

internal fun collectPrefetchTargets(report: YearInReviewReport): PrefetchTargets {
    val items = buildList {
        report.browsing?.mostRevisited.orEmpty().take(3).forEach { add(it) }
        report.browsing?.latest?.let { add(it) }
        report.actions?.firstBookmark?.let { add(it) }
        report.actions?.latestBookmark?.let { add(it) }
    }.filter { it.isValidItem() }

    val illustIds = LinkedHashSet<Long>()
    val novelIds = LinkedHashSet<Long>()
    val userIds = LinkedHashSet<Long>()

    for (item in items) {
        when (item.type) {
            "illust", "manga" -> if (illustIds.size < MAX_PREFETCH_WORKS) illustIds.add(item.id)
            "novel" -> if (novelIds.size < MAX_PREFETCH_WORKS) novelIds.add(item.id)
            "user" -> if (userIds.size < MAX_PREFETCH_USERS) userIds.add(item.id)
        }
    }

    validArtists(report.actions?.preferences).forEach {
        if (userIds.size < MAX_PREFETCH_USERS) userIds.add(it.id)
    }
    validArtists(report.browsing?.preferences).forEach {
        if (userIds.size < MAX_PREFETCH_USERS) userIds.add(it.id)
    }

    return PrefetchTargets(
        illustIds = illustIds.toList(),
        novelIds = novelIds.toList(),
        userIds = userIds.toList(),
    )
}

internal fun findPeakMonth(months: List<YearInReviewMonth>): YearInReviewMonth? {
    val valid = months.filter { it.month in 1..12 }
    if (valid.isEmpty()) return null
    val bestByActivity = valid.maxByOrNull { monthScore(it) }
    return bestByActivity?.takeIf { monthScore(it) > 0 }
}

private fun monthScore(month: YearInReviewMonth): Long {
    val browsing = (month.browsing ?: 0).coerceAtLeast(0).toLong()
    val actions = month.actions
    val actionTotal = if (actions == null) {
        0L
    } else {
        (actions.bookmark.coerceAtLeast(0) + actions.download.coerceAtLeast(0) + actions.follow.coerceAtLeast(0)).toLong()
    }
    return browsing * 1000L + actionTotal
}

private fun validArtists(preferences: YearInReviewPreferences?): List<YearInReviewArtist> =
    preferences?.topArtists.orEmpty()
        .filter { it.id > 0L && !it.name.isNullOrBlank() }
        .distinctBy { it.id }
        .take(5)

private fun validTags(preferences: YearInReviewPreferences?): List<YearInReviewTag> =
    preferences?.topTags.orEmpty()
        .filter { !it.name.isNullOrBlank() || !it.translation.isNullOrBlank() }
        .distinctBy { (it.name ?: it.translation).orEmpty() }
        .take(8)

internal fun YearInReviewTag.displayLabel(): String =
    translation?.takeIf { it.isNotBlank() } ?: name?.takeIf { it.isNotBlank() }.orEmpty()

internal fun YearInReviewTag.searchKeyword(): String =
    name?.takeIf { it.isNotBlank() } ?: translation?.takeIf { it.isNotBlank() }.orEmpty()

private const val MAX_PREFETCH_WORKS = 6
private const val MAX_PREFETCH_USERS = 8
