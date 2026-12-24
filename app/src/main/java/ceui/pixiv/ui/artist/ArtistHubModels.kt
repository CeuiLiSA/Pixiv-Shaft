package ceui.pixiv.ui.artist

import android.content.Context
import ceui.lisa.R
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.shaftapi.ArtistHubItem
import ceui.pixiv.shaftapi.ArtistHubStatsResponse
import ceui.pixiv.ui.common.realCoverUrl
import ceui.pixiv.ui.prime.FirstPartyApiSupport

data class ArtistHubViewerKey(
    val uid: Long,
    val r18: Int,
)

/** Narrowing content rating (e.g. R-18 -> SFW) must drop tag selections so R-18 tags never stick in SFW mode. */
internal fun shouldResetTagsOnRatingChange(previousR18: Int, nextR18: Int): Boolean =
    nextR18 < previousR18

/** Shared helper ensuring preview binding and tile clicks index the exact same novel list. */
internal fun ArtistHubItem.displayablePreviewNovels(): List<Novel> =
    if (illusts.size >= 3) emptyList() else novels.filter { !it.realCoverUrl.isNullOrBlank() }

/**
 * Formats localized artist summary metrics from structured [ArtistHubItem.stats] and
 * [ArtistHubItem.profile], avoiding hardcoded server language and redundant "约稿中" text
 * (the emerald Request badge is already displayed separately on the card).
 */
internal fun formatArtistHubMetricsSummary(
    context: Context,
    item: ArtistHubItem,
): String? {
    val stats = item.stats ?: return item.badge_text?.takeIf { it.isNotBlank() }
    val profile = item.profile
    val parts = ArrayList<String>(3)
    if (stats.p50_bookmarks >= 500) {
        parts += context.getString(
            R.string.artist_hub_metric_p50,
            FirstPartyApiSupport.formatCompactBookmark(stats.p50_bookmarks.toDouble()),
        )
    }
    val siteTotal = (profile?.total_illusts ?: 0) + (profile?.total_manga ?: 0) + (profile?.total_novels ?: 0)
    if (profile?.has_profile == true && siteTotal > 0) {
        parts += context.getString(R.string.artist_hub_metric_archive_ratio, stats.corpus_works, siteTotal)
    } else if (stats.corpus_works > 0) {
        parts += context.getString(R.string.artist_hub_metric_archive_only, stats.corpus_works)
    }
    if ((profile?.illust_series ?: 0) > 0 || (profile?.novel_series ?: 0) > 0) {
        parts += context.getString(R.string.artist_hub_metric_series)
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

enum class ArtistHubTab(val argKey: String) {
    EXPLORE(ArtistHubNavigation.TAB_EXPLORE),
    REQUEST(ArtistHubNavigation.TAB_REQUEST),
    TAGS(ArtistHubNavigation.TAB_TAGS),
    ARCHIVE(ArtistHubNavigation.TAB_ARCHIVE),
    ;

    companion object {
        fun fromArg(raw: String?): ArtistHubTab =
            entries.firstOrNull { it.argKey == raw } ?: EXPLORE
    }
}

enum class ArtistHubKind(val apiValue: String) {
    ALL("all"),
    ILLUST("illust"),
    MANGA("manga"),
    NOVEL("novel"),
    ;

    companion object {
        fun fromApi(raw: String?): ArtistHubKind =
            entries.firstOrNull { it.apiValue == raw } ?: ALL
    }
}

enum class ArtistHubSort(val apiValue: String) {
    POPULAR("popular"),
    P50("p50"),
    RECENT("recent"),
    PROLIFIC("prolific"),
    ;

    companion object {
        fun fromApi(raw: String?): ArtistHubSort =
            entries.firstOrNull { it.apiValue == raw } ?: POPULAR
    }
}

enum class ArtistHubArchiveLens {
    PROLIFIC,
    SERIES,
    TOOL,
}

/**
 * Immutable directory query spec for `GET /v1/artists/directory`.
 * Mirrors `CorpusWorksQuery` so gating and feed mounting stay strictly deterministic.
 */
data class ArtistHubQuery(
    val apiTab: String = "all",
    val kind: ArtistHubKind = ArtistHubKind.ALL,
    val sort: ArtistHubSort = ArtistHubSort.POPULAR,
    val tag: String? = null,
    val tool: String? = null,
    val acceptRequest: Boolean = false,
    val hasProfile: Boolean = false,
    val excludeAi: Boolean = false,
) {
    fun hasActiveExploreFilters(): Boolean =
        acceptRequest || hasProfile || excludeAi

    /**
     * When `RANK_GATE_ENABLED=true` (currently OFF in production), free users can preview
     * the default Explore page 1 (`tab=all&kind=all&sort=popular` without advanced filters).
     */
    fun allowsFirstPagePreview(): Boolean =
        apiTab == "all" &&
            kind == ArtistHubKind.ALL &&
            sort == ArtistHubSort.POPULAR &&
            tag.isNullOrBlank() &&
            tool.isNullOrBlank() &&
            !acceptRequest &&
            !hasProfile &&
            !excludeAi

    fun mountKey(uid: Long, r18: Int): String =
        "$uid:$r18:$apiTab:${kind.apiValue}:${sort.apiValue}:${tag.orEmpty()}:${tool.orEmpty()}:$acceptRequest:$hasProfile:$excludeAi"
}

sealed interface ArtistHubStatsState {
    data object Loading : ArtistHubStatsState
    data class Ready(val stats: ArtistHubStatsResponse) : ArtistHubStatsState
    data object Error : ArtistHubStatsState
}

/** Feed item wrapper for [ArtistHubItem] with stable `feedKey` and follow-state copy support. */
data class ArtistHubFeedItem(
    val artist: ArtistHubItem,
) : FeedItem {
    val user: User? get() = artist.user
    val userId: Long get() = artist.user?.id ?: 0L

    override val feedKey: Any get() = userId

    fun withFollowed(followed: Boolean): ArtistHubFeedItem {
        val u = artist.user ?: return this
        if (u.is_followed == followed) return this
        return copy(artist = artist.copy(user = u.copy(is_followed = followed)))
    }
}
