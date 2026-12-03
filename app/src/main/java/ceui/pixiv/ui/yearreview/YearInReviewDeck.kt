package ceui.pixiv.ui.yearreview

import ceui.pixiv.shaftapi.YearInReviewActions
import ceui.pixiv.shaftapi.YearInReviewActivitySummary
import ceui.pixiv.shaftapi.YearInReviewAppVersion
import ceui.pixiv.shaftapi.YearInReviewArtist
import ceui.pixiv.shaftapi.YearInReviewArtlistsPlatform
import ceui.pixiv.shaftapi.YearInReviewBrowsing
import ceui.pixiv.shaftapi.YearInReviewCommunityPlatform
import ceui.pixiv.shaftapi.YearInReviewItem
import ceui.pixiv.shaftapi.YearInReviewMembershipPlatform
import ceui.pixiv.shaftapi.YearInReviewMonth
import ceui.pixiv.shaftapi.YearInReviewOverlap
import ceui.pixiv.shaftapi.YearInReviewPreferences
import ceui.pixiv.shaftapi.YearInReviewPresence
import ceui.pixiv.shaftapi.YearInReviewReport
import ceui.pixiv.shaftapi.YearInReviewSearchPlatform
import ceui.pixiv.shaftapi.YearInReviewSource
import ceui.pixiv.shaftapi.YearInReviewTag
import ceui.pixiv.shaftapi.YearInReviewTasteComparison
import ceui.pixiv.shaftapi.YearInReviewTranslatePlatform

internal enum class ChapterTone {
    COVER,
    BROWSING,
    RHYTHM,
    REVISITED,
    ACTIONS,
    OVERLAP,
    TASTE,
    SPECTRUM,
    MONTHLY,
    COMMUNITY,
    PLATFORM,
    LIBRARY,
    READING,
    FINALE,
}

internal enum class TasteSourceTab {
    ACTIONS,
    BROWSING,
}

internal enum class RhythmSourceTab {
    BROWSING,
    ACTIONS,
}

internal enum class MonthlySeriesMode {
    BROWSING,
    BOOKMARKS,
    DOWNLOADS,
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
        val availableYears: List<Int> = emptyList(),
        val hasLocalData: Boolean = false,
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

    data class Rhythm(
        val year: Int,
        val browsingActivity: YearInReviewActivitySummary?,
        val actionActivity: YearInReviewActivitySummary?,
        val presence: YearInReviewPresence?,
        val defaultTab: RhythmSourceTab,
    ) : YearInReviewPage {
        override val id: String = "rhythm"
        override val tone: ChapterTone = ChapterTone.RHYTHM

        val hasBrowsing: Boolean get() = browsingActivity != null && browsingActivity.hasRhythmSignal()
        val hasActions: Boolean get() = actionActivity != null && actionActivity.hasRhythmSignal()
        val hasBothTabs: Boolean get() = hasBrowsing && hasActions
    }

    data class Revisited(
        val leadItem: YearInReviewItem,
        val secondaryItems: List<YearInReviewItem>,
        val latestItem: YearInReviewItem?,
        val revisitedCreators: List<YearInReviewItem> = emptyList(),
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
        val tasteComparison: YearInReviewTasteComparison? = null,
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

    data class Spectrum(
        val browsingPrefs: YearInReviewPreferences?,
        val actionPrefs: YearInReviewPreferences?,
        val defaultTab: TasteSourceTab,
        val hideR18: Boolean = false,
    ) : YearInReviewPage {
        override val id: String = "spectrum"
        override val tone: ChapterTone = ChapterTone.SPECTRUM

        val hasBrowsing: Boolean get() = browsingPrefs != null && browsingPrefs.hasSpectrumData(hideR18)
        val hasActions: Boolean get() = actionPrefs != null && actionPrefs.hasSpectrumData(hideR18)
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
        val peakDownloadMonth: YearInReviewMonth? = null,
        val hasDownloadSeries: Boolean = false,
    ) : YearInReviewPage {
        override val id: String = "monthly"
        override val tone: ChapterTone = ChapterTone.MONTHLY
    }

    data class Community(
        val community: YearInReviewCommunityPlatform,
    ) : YearInReviewPage {
        override val id: String = "community"
        override val tone: ChapterTone = ChapterTone.COMMUNITY
    }

    data class Platform(
        val year: Int,
        val presence: YearInReviewPresence?,
        val search: YearInReviewSearchPlatform?,
        val translate: YearInReviewTranslatePlatform?,
        val artlists: YearInReviewArtlistsPlatform?,
        val membership: YearInReviewMembershipPlatform?,
        val appVersions: List<YearInReviewAppVersion>,
    ) : YearInReviewPage {
        override val id: String = "platform"
        override val tone: ChapterTone = ChapterTone.PLATFORM
    }

    data class Library(
        val library: LocalLibraryStats?,
        val following: LocalFollowingStats?,
        val hideR18: Boolean = false,
    ) : YearInReviewPage {
        override val id: String = "library"
        override val tone: ChapterTone = ChapterTone.LIBRARY
    }

    data class Reading(
        val year: Int,
        val reading: LocalReadingStats?,
        val downloads: LocalDownloadStats?,
        val habits: LocalHabitsStats?,
    ) : YearInReviewPage {
        override val id: String = "reading"
        override val tone: ChapterTone = ChapterTone.READING
    }

    data class Finale(
        val year: Int,
        val asOf: Long?,
        val records: Int?,
        val activeDays: Int?,
        val activeDaysFromBrowsing: Boolean = true,
        val longestStreak: Int?,
        val bookmarks: Int?,
        val downloads: Int?,
        val follows: Int?,
        val topArtist: YearInReviewArtist?,
        val topTag: YearInReviewTag?,
        val peakMonth: Int?,
        val peakHour: Int? = null,
        val earlyDiscoveryPct: Int? = null,
        val searchFlows: Int? = null,
        val localLibraryWorks: Int? = null,
        val readingDurationMs: Long? = null,
    ) : YearInReviewPage {
        override val id: String = "finale"
        override val tone: ChapterTone = ChapterTone.FINALE
    }
}

internal fun YearInReviewItem?.isValidItem(): Boolean = this != null && id > 0L

internal fun YearInReviewItem.sameTargetAs(other: YearInReviewItem?): Boolean =
    other != null && id == other.id && type == other.type

internal fun YearInReviewActivitySummary.hasRhythmSignal(): Boolean =
    !daily.isNullOrEmpty() ||
        byHour.orEmpty().any { it > 0 } ||
        byWeekday.orEmpty().any { it > 0 } ||
        quarters.orEmpty().any { it > 0 } ||
        (timeSlots != null && (timeSlots.dawn + timeSlots.morning + timeSlots.afternoon + timeSlots.evening) > 0)

internal fun YearInReviewPreferences.hasSpectrumData(hideR18: Boolean): Boolean {
    val formats = workFormats
    val hasFormats = formats != null && (formats.illust + formats.manga + formats.ugoira + formats.novel) > 0
    val orient = orientationSplit
    val hasOrient = orient != null && (orient.portrait + orient.landscape + orient.square) > 0
    val ai = aiSplit
    val hasAi = ai != null && (ai.handDrawn + ai.aiGenerated) > 0
    val rating = ratingSplit
    val hasRating = !hideR18 && rating != null && (rating.allAges + rating.r18 + rating.r18g) > 0
    val hasPages = pages != null && (pages.singlePage + pages.multiPage > 0 || pages.totalPages > 0)
    val hasNovels = novels != null && novels.count > 0
    val hasPop = popularity != null && popularity.sampled > 0
    val hasEra = era != null && (era.oldestYear != null || era.currentYearWorks > 0 || era.classicWorks > 0)
    val hasTools = !topTools.isNullOrEmpty()
    val hasSeries = !topSeries.isNullOrEmpty()
    val hasPubYears = !publicationYears.isNullOrEmpty()
    return hasFormats || hasOrient || hasAi || hasRating || hasPages || hasNovels ||
        hasPop || hasEra || hasTools || hasSeries || hasPubYears
}

private fun YearInReviewCommunityPlatform?.hasCommunityHighlights(): Boolean {
    if (this == null) return false
    return earlyDiscoveryWork.isValidItem() ||
        mostResonantWork.isValidItem() ||
        rareGemWork.isValidItem() ||
        matchedWorks > 0
}

private fun YearInReviewPresence?.hasData(): Boolean =
    this != null && (activeDays > 0 || bookmarkedDays > 0 || longestStreak > 0)

private fun YearInReviewSearchPlatform?.hasData(): Boolean =
    this != null && (totalRequests > 0 || totalFlows > 0 || !topQueries.isNullOrEmpty())

private fun YearInReviewTranslatePlatform?.hasData(): Boolean =
    this != null && (requests > 0 || totalChars > 0L)

private fun YearInReviewArtlistsPlatform?.hasData(): Boolean =
    this != null && (createdCount > 0 || curatedWorks > 0 || savedOthersCount > 0 || savesReceived > 0)

private fun YearInReviewMembershipPlatform?.hasData(): Boolean =
    this != null && (
        !plan.isNullOrBlank() ||
            afdianOrdersInYear > 0 ||
            sharedPoolDispatches > 0 ||
            sharedPoolBorrows > 0 ||
            referralInvited > 0 ||
            referralRewardDays > 0 ||
            hasCloudBackup
        )

internal fun buildYearInReviewDeck(
    report: YearInReviewReport,
    localStats: YearInReviewLocalStats? = null,
    hideR18: Boolean = false,
    availableYears: List<Int> = emptyList(),
): List<YearInReviewPage> {
    val pages = mutableListOf<YearInReviewPage>()

    val browsing = report.browsing
    val actions = report.actions
    val platform = report.platform
    val community = platform?.community
    val revisited = browsing?.mostRevisited.orEmpty().filter { it.isValidItem() }.take(3)
    val revisitedCreators = browsing?.mostRevisitedCreators.orEmpty().filter { it.isValidItem() }.take(4)
    val latestView = browsing?.latest?.takeIf { it.isValidItem() }
    val firstBookmark = actions?.firstBookmark?.takeIf { it.isValidItem() }
    val latestBookmark = actions?.latestBookmark
        ?.takeIf { it.isValidItem() && !it.sameTargetAs(firstBookmark) }

    val heroItems = buildList {
        revisited.forEach { add(it) }
        community?.earlyDiscoveryWork?.takeIf { it.isValidItem() }?.let { candidate ->
            if (none { it.sameTargetAs(candidate) }) add(candidate)
        }
        community?.mostResonantWork?.takeIf { it.isValidItem() }?.let { candidate ->
            if (none { it.sameTargetAs(candidate) }) add(candidate)
        }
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
        availableYears = availableYears,
        hasLocalData = localStats?.hasAnyData == true,
    )

    if (browsing != null || report.sources?.browsing != null) {
        pages += YearInReviewPage.Browsing(
            browsing = browsing,
            source = report.sources?.browsing,
        )
    }

    val browsingAct = browsing?.asActivity()?.takeIf { it.hasRhythmSignal() }
    val actionAct = actions?.asActivity()?.takeIf { it.hasRhythmSignal() }
    val presence = platform?.presence?.takeIf { it.hasData() }
    if (browsingAct != null || actionAct != null) {
        val defaultRhythmTab = when {
            browsingAct != null && actionAct == null -> RhythmSourceTab.BROWSING
            actionAct != null && browsingAct == null -> RhythmSourceTab.ACTIONS
            (browsingAct?.daily?.size ?: 0) >= (actionAct?.daily?.size ?: 0) -> RhythmSourceTab.BROWSING
            else -> RhythmSourceTab.ACTIONS
        }
        pages += YearInReviewPage.Rhythm(
            year = report.year,
            browsingActivity = browsingAct,
            actionActivity = actionAct,
            presence = presence,
            defaultTab = defaultRhythmTab,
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
            revisitedCreators = revisitedCreators,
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
                tasteComparison = report.tasteComparison,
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

    val browsingSpectrum = browsing?.preferences?.takeIf { it.hasSpectrumData(hideR18) }
    val actionSpectrum = actions?.preferences?.takeIf { it.hasSpectrumData(hideR18) }
    if (browsingSpectrum != null || actionSpectrum != null) {
        val defaultSpectrumTab = when {
            actionSpectrum != null && browsingSpectrum == null -> TasteSourceTab.ACTIONS
            browsingSpectrum != null && actionSpectrum == null -> TasteSourceTab.BROWSING
            (actionSpectrum?.sampledWorks ?: 0) >= (browsingSpectrum?.sampledWorks ?: 0) -> TasteSourceTab.ACTIONS
            else -> TasteSourceTab.BROWSING
        }
        pages += YearInReviewPage.Spectrum(
            browsingPrefs = browsingSpectrum,
            actionPrefs = actionSpectrum,
            defaultTab = defaultSpectrumTab,
            hideR18 = hideR18,
        )
    }

    if (validMonths.isNotEmpty()) {
        val peakBrowsing = validMonths
            .maxByOrNull { (it.browsing ?: 0).coerceAtLeast(0) }
            ?.takeIf { (it.browsing ?: 0) > 0 }
        val peakBookmark = validMonths
            .maxByOrNull { (it.actions?.bookmark ?: 0).coerceAtLeast(0) }
            ?.takeIf { (it.actions?.bookmark ?: 0) > 0 }
        val peakDownload = validMonths
            .maxByOrNull { (it.actions?.download ?: 0).coerceAtLeast(0) }
            ?.takeIf { (it.actions?.download ?: 0) > 0 }
        pages += YearInReviewPage.Monthly(
            year = report.year,
            months = validMonths,
            peakMonth = peakMonth,
            peakBrowsingMonth = peakBrowsing,
            peakBookmarkMonth = peakBookmark,
            hasBrowsingSeries = peakBrowsing != null,
            hasBookmarkSeries = peakBookmark != null,
            peakDownloadMonth = peakDownload,
            hasDownloadSeries = peakDownload != null,
        )
    }

    if (community != null && community.hasCommunityHighlights()) {
        pages += YearInReviewPage.Community(community = community)
    }

    val searchPlatform = platform?.search?.takeIf { it.hasData() }
    val translatePlatform = platform?.translate?.takeIf { it.hasData() }
    val artlistsPlatform = platform?.artlists?.takeIf { it.hasData() }
    val membershipPlatform = platform?.membership?.takeIf { it.hasData() }
    val appVersions = report.appVersions.orEmpty().filter { it.version.isNotBlank() && it.count > 0 }.take(6)
    if (presence != null || searchPlatform != null || translatePlatform != null ||
        artlistsPlatform != null || membershipPlatform != null || appVersions.isNotEmpty()
    ) {
        pages += YearInReviewPage.Platform(
            year = report.year,
            presence = presence,
            search = searchPlatform,
            translate = translatePlatform,
            artlists = artlistsPlatform,
            membership = membershipPlatform,
            appVersions = appVersions,
        )
    }

    val localLibrary = localStats?.library?.takeIf { it.totalWorks > 0 }
    val localFollowing = localStats?.following?.takeIf { it.totalFollowing > 0 }
    if (localLibrary != null || localFollowing != null) {
        pages += YearInReviewPage.Library(
            library = localLibrary,
            following = localFollowing,
            hideR18 = hideR18,
        )
    }

    val localReading = localStats?.reading?.takeIf { it.novel != null || it.comic != null }
    val localDownloads = localStats?.downloads?.takeIf { it.totalFiles > 0 }
    val localHabits = localStats?.habits?.takeIf { h ->
        h.searchesInYear > 0 || h.pinnedQueriesCount > 0 || h.watchLaterIllusts > 0 ||
            h.watchLaterNovels > 0 || h.pinnedUsers > 0 || h.mutedTags > 0 ||
            h.mutedWorks > 0 || h.mutedUsers > 0 || h.synonymTargets > 0 ||
            h.localHistoryInYear > 0 || h.chatMessagesSent > 0
    }
    if (localReading != null || localDownloads != null || localHabits != null) {
        pages += YearInReviewPage.Reading(
            year = report.year,
            reading = localReading,
            downloads = localDownloads,
            habits = localHabits,
        )
    }

    val topArtist = actionArtists.firstOrNull() ?: browsingArtists.firstOrNull()
    val topTag = actionTags.firstOrNull() ?: browsingTags.firstOrNull()
    val peakHour = browsing?.busiestHour ?: actions?.busiestHour ?: searchPlatform?.busiestHour
    val earlyPct = community?.earlyDiscoveryWork?.earlierThanPct?.takeIf { it > 0 }
    val readingDurationMs = (
        (localReading?.novel?.totalDurationMs ?: 0L) +
            (localReading?.comic?.totalDurationMs ?: 0L)
        ).takeIf { it > 0L }
    pages += YearInReviewPage.Finale(
        year = report.year,
        asOf = report.period?.asOf,
        records = browsing?.records,
        activeDays = browsing?.activeDays ?: presence?.activeDays,
        activeDaysFromBrowsing = browsing != null,
        longestStreak = browsing?.longestStreak ?: presence?.longestStreak,
        bookmarks = actions?.totals?.bookmark,
        downloads = actions?.totals?.download ?: localDownloads?.totalFiles,
        follows = actions?.totals?.follow,
        topArtist = topArtist,
        topTag = topTag,
        peakMonth = peakMonth?.month,
        peakHour = peakHour,
        earlyDiscoveryPct = earlyPct,
        searchFlows = searchPlatform?.totalFlows?.takeIf { it > 0 },
        localLibraryWorks = localLibrary?.totalWorks,
        readingDurationMs = readingDurationMs,
    )

    val count = pages.size
    pages[0] = (pages[0] as YearInReviewPage.Cover).copy(totalPages = count)
    return pages
}

internal fun collectPrefetchTargets(
    report: YearInReviewReport,
    localStats: YearInReviewLocalStats? = null,
): PrefetchTargets {
    val items = buildList {
        report.browsing?.mostRevisited.orEmpty().take(3).forEach { add(it) }
        report.platform?.community?.earlyDiscoveryWork?.let { add(it) }
        report.platform?.community?.mostResonantWork?.let { add(it) }
        report.platform?.community?.rareGemWork?.let { add(it) }
        report.browsing?.latest?.let { add(it) }
        report.actions?.firstBookmark?.let { add(it) }
        report.actions?.latestBookmark?.let { add(it) }
        report.browsing?.mostRevisitedCreators.orEmpty().take(4).forEach { add(it) }
        listOf(report.actions?.preferences, report.browsing?.preferences).forEach { prefs ->
            prefs?.popularity?.mostPopularWork?.let { add(it) }
            prefs?.era?.oldestWork?.let { add(it) }
            prefs?.pages?.longestWork?.let { add(it) }
            prefs?.novels?.longestNovel?.let { add(it) }
        }
        localStats?.library?.let { lib ->
            lib.mostPopularWork?.let { add(it) }
            lib.longestWork?.let { add(it) }
            lib.longestNovel?.let { add(it) }
        }
        localStats?.reading?.novel?.topNovelId?.takeIf { it > 0L }?.let {
            add(YearInReviewItem(type = "novel", id = it))
        }
        localStats?.reading?.comic?.topComicId?.takeIf { it > 0L }?.let {
            add(YearInReviewItem(type = "manga", id = it))
        }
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
    localStats?.library?.topArtists.orEmpty().take(5).forEach {
        if (it.id > 0L && userIds.size < MAX_PREFETCH_USERS) userIds.add(it.id)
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
        .distinctBy { it.displayLabel().trim().lowercase(java.util.Locale.ROOT) }
        .take(8)

internal fun YearInReviewTag.displayLabel(): String =
    translation?.takeIf { it.isNotBlank() } ?: name?.takeIf { it.isNotBlank() }.orEmpty()

internal fun YearInReviewTag.searchKeyword(): String =
    name?.takeIf { it.isNotBlank() } ?: translation?.takeIf { it.isNotBlank() }.orEmpty()

private const val MAX_PREFETCH_WORKS = 12
private const val MAX_PREFETCH_USERS = 12
