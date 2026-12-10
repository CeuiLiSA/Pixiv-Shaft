package ceui.pixiv.ui.artlist

import ceui.pixiv.api.model.Illust
import ceui.pixiv.ui.common.IllustFeedItem
import java.util.Locale

internal enum class ArtlistDetailTab(val key: String) {
    WORKS("works"),
    OVERVIEW("overview"),
    COMMENTS("comments"),
    ;

    companion object {
        fun fromKey(raw: String?): ArtlistDetailTab =
            entries.firstOrNull { it.key == raw } ?: WORKS
    }
}

internal enum class ArtlistWorkTypeFilter(val key: String) {
    ALL("all"),
    ILLUST("illust"),
    MANGA("manga"),
    UGOIRA("ugoira"),
    ;

    val apiParam: String?
        get() = if (this == ALL) null else key

    companion object {
        fun fromKey(raw: String?): ArtlistWorkTypeFilter =
            entries.firstOrNull { it.key == raw } ?: ALL
    }
}

internal data class ArtlistArtistStat(
    val uid: Long,
    val name: String,
    val avatarUrl: String?,
    val workCount: Int,
    val totalBookmarks: Long,
    val previewUrls: List<String>,
)

internal data class ArtlistTagStat(
    val name: String,
    val translatedName: String?,
    val count: Int,
) {
    val displayLabel: String
        get() = translatedName?.takeIf { it.isNotBlank() } ?: name
}

internal data class ArtlistSpotlightWork(
    val illust: Illust,
    val coverUrl: String,
    val rank: Int,
)

internal data class ArtlistDetailInsights(
    val loadedCount: Int = 0,
    val illustCount: Int = 0,
    val mangaCount: Int = 0,
    val ugoiraCount: Int = 0,
    val distinctArtistCount: Int = 0,
    val totalPages: Int = 0,
    val totalBookmarks: Long = 0L,
    val topArtists: List<ArtlistArtistStat> = emptyList(),
    val topTags: List<ArtlistTagStat> = emptyList(),
    val spotlightWorks: List<ArtlistSpotlightWork> = emptyList(),
    val mosaicCovers: List<String> = emptyList(),
    val isServerFull: Boolean = false,
) {
    val hasMultipleTypes: Boolean
        get() {
            var active = 0
            if (illustCount > 0) active++
            if (mangaCount > 0) active++
            if (ugoiraCount > 0) active++
            return active >= 2
        }

    companion object {
        val EMPTY = ArtlistDetailInsights()
    }
}

private class ArtistAccumulator(
    val uid: Long,
    var name: String,
    var avatarUrl: String?,
) {
    var workCount: Int = 0
    var totalBookmarks: Long = 0L
    val previewUrls = ArrayList<String>(3)
}

private class TagAccumulator(
    val name: String,
    var translatedName: String?,
) {
    var count: Int = 0
}

/**
 * Resolves insights preferring server-computed full-artlist aggregates (so artist counts, tags,
 * and composition stay fixed regardless of pagination progress), falling back to client-side
 * aggregation when the server omits [server].
 */
internal fun resolveArtlistInsights(
    server: ArtlistServerInsights?,
    illusts: List<Illust>,
    coverUrlProvider: (Illust) -> String? = { artlistCoverUrl(it, skipAiFilter = true) },
    spotlightCoverProvider: (Illust) -> String? = { artlistSpotlightUrl(it, skipAiFilter = true) },
    maxSpotlight: Int = 6,
): ArtlistDetailInsights {
    if (server == null) {
        return computeArtlistInsights(
            illusts = illusts,
            coverUrlProvider = coverUrlProvider,
            spotlightCoverProvider = spotlightCoverProvider,
            maxSpotlight = maxSpotlight,
        )
    }

    val mosaic = ArrayList<String>(3)
    val spotlightCandidates = ArrayList<Pair<Illust, String>>()
    for (work in illusts) {
        val safeMedium = coverUrlProvider(work)
        if (safeMedium != null && mosaic.size < 3) {
            mosaic.add(safeMedium)
        }
        val safeSpotlight = spotlightCoverProvider(work)
        if (safeSpotlight != null) {
            spotlightCandidates.add(work to safeSpotlight)
        }
    }
    val spotlight = spotlightCandidates
        .sortedWith(
            compareByDescending<Pair<Illust, String>> { it.first.total_bookmarks ?: 0 }
                .thenByDescending { it.first.total_view ?: 0 }
        )
        .take(maxSpotlight)
        .mapIndexed { idx, (work, url) ->
            ArtlistSpotlightWork(illust = work, coverUrl = url, rank = idx + 1)
        }

    val topArtists = server.artists
        .orEmpty()
        .filter { it.uid > 0L && it.workCount > 0 }
        .map { a ->
            ArtlistArtistStat(
                uid = a.uid,
                name = a.name.ifBlank { "#${a.uid}" },
                avatarUrl = a.avatarUrl?.takeIf { it.isNotBlank() },
                workCount = a.workCount,
                totalBookmarks = a.totalBookmarks.coerceAtLeast(0L),
                previewUrls = a.previewUrls.orEmpty().filter { it.isNotBlank() }.take(3),
            )
        }

    val topTags = server.topTags
        .orEmpty()
        .filter { it.name.isNotBlank() && it.count > 0 }
        .map { t ->
            ArtlistTagStat(
                name = t.name,
                translatedName = t.translatedName?.takeIf { it.isNotBlank() },
                count = t.count,
            )
        }

    return ArtlistDetailInsights(
        loadedCount = server.totalWorks.coerceAtLeast(0),
        illustCount = server.illustCount.coerceAtLeast(0),
        mangaCount = server.mangaCount.coerceAtLeast(0),
        ugoiraCount = server.ugoiraCount.coerceAtLeast(0),
        distinctArtistCount = server.distinctArtistCount.coerceAtLeast(topArtists.size),
        totalPages = server.totalPages.coerceAtLeast(0),
        totalBookmarks = server.totalBookmarks.coerceAtLeast(0L),
        topArtists = topArtists,
        topTags = topTags,
        spotlightWorks = spotlight,
        mosaicCovers = mosaic,
        isServerFull = true,
    )
}

/**
 * Pure aggregation of loaded artworks in an artlist: extracts featured artists,
 * frequent tags, content composition, total pages/bookmarks, and masked-safe spotlight works.
 */
internal fun computeArtlistInsights(
    illusts: List<Illust>,
    coverUrlProvider: (Illust) -> String? = { artlistCoverUrl(it, skipAiFilter = true) },
    spotlightCoverProvider: (Illust) -> String? = { artlistSpotlightUrl(it, skipAiFilter = true) },
    maxArtists: Int = 16,
    maxTags: Int = 18,
    maxSpotlight: Int = 6,
): ArtlistDetailInsights {
    if (illusts.isEmpty()) return ArtlistDetailInsights.EMPTY

    var illustCount = 0
    var mangaCount = 0
    var ugoiraCount = 0
    var totalPages = 0
    var totalBookmarks = 0L

    val artists = LinkedHashMap<Long, ArtistAccumulator>()
    val tags = LinkedHashMap<String, TagAccumulator>()
    val mosaic = ArrayList<String>(3)
    val spotlightCandidates = ArrayList<Pair<Illust, String>>()

    for (work in illusts) {
        when {
            work.isGif() -> ugoiraCount++
            work.isManga() -> mangaCount++
            else -> illustCount++
        }
        totalPages += work.page_count.coerceAtLeast(1)
        val bookmarks = (work.total_bookmarks ?: 0).coerceAtLeast(0).toLong()
        totalBookmarks += bookmarks

        val safeMedium = coverUrlProvider(work)
        if (safeMedium != null && mosaic.size < 3) {
            mosaic.add(safeMedium)
        }
        val safeSpotlight = spotlightCoverProvider(work)
        if (safeSpotlight != null) {
            spotlightCandidates.add(work to safeSpotlight)
        }

        val user = work.user
        val uid = user?.id ?: 0L
        if (uid > 0L) {
            val acc = artists.getOrPut(uid) {
                ArtistAccumulator(
                    uid = uid,
                    name = user?.name.orEmpty().ifBlank { "#$uid" },
                    avatarUrl = user?.profile_image_urls?.findMaxSizeUrl(),
                )
            }
            if (acc.avatarUrl.isNullOrBlank()) {
                acc.avatarUrl = user?.profile_image_urls?.findMaxSizeUrl()
            }
            if (acc.name.startsWith("#") && !user?.name.isNullOrBlank()) {
                acc.name = user!!.name!!
            }
            acc.workCount++
            acc.totalBookmarks += bookmarks
            if (safeMedium != null && acc.previewUrls.size < 3) {
                acc.previewUrls.add(safeMedium)
            }
        }

        val seenInWork = HashSet<String>()
        for (tag in work.tags.orEmpty()) {
            val rawName = tag.name?.trim().orEmpty()
            if (rawName.isEmpty()) continue
            val key = rawName.lowercase(Locale.ROOT)
            if (!seenInWork.add(key)) continue
            val acc = tags.getOrPut(key) {
                TagAccumulator(rawName, tag.translated_name?.trim()?.takeIf { it.isNotEmpty() })
            }
            if (acc.translatedName.isNullOrBlank() && !tag.translated_name.isNullOrBlank()) {
                acc.translatedName = tag.translated_name?.trim()
            }
            acc.count++
        }
    }

    val topArtists = artists.values
        .sortedWith(
            compareByDescending<ArtistAccumulator> { it.workCount }
                .thenByDescending { it.totalBookmarks }
                .thenBy { it.uid }
        )
        .take(maxArtists)
        .map {
            ArtlistArtistStat(
                uid = it.uid,
                name = it.name,
                avatarUrl = it.avatarUrl,
                workCount = it.workCount,
                totalBookmarks = it.totalBookmarks,
                previewUrls = it.previewUrls.toList(),
            )
        }

    val topTags = tags.values
        .sortedWith(compareByDescending<TagAccumulator> { it.count }.thenBy { it.name })
        .take(maxTags)
        .map { ArtlistTagStat(it.name, it.translatedName, it.count) }

    val spotlight = spotlightCandidates
        .sortedWith(
            compareByDescending<Pair<Illust, String>> { it.first.total_bookmarks ?: 0 }
                .thenByDescending { it.first.total_view ?: 0 }
        )
        .take(maxSpotlight)
        .mapIndexed { idx, (work, url) ->
            ArtlistSpotlightWork(illust = work, coverUrl = url, rank = idx + 1)
        }

    return ArtlistDetailInsights(
        loadedCount = illusts.size,
        illustCount = illustCount,
        mangaCount = mangaCount,
        ugoiraCount = ugoiraCount,
        distinctArtistCount = artists.size,
        totalPages = totalPages,
        totalBookmarks = totalBookmarks,
        topArtists = topArtists,
        topTags = topTags,
        spotlightWorks = spotlight,
        mosaicCovers = mosaic,
    )
}

internal fun filterArtlistWorks(
    works: List<IllustFeedItem>,
    typeFilter: ArtlistWorkTypeFilter,
    selectedTag: String?,
    selectedArtistId: Long?,
): List<IllustFeedItem> {
    if (typeFilter == ArtlistWorkTypeFilter.ALL && selectedTag.isNullOrBlank() && selectedArtistId == null) {
        return works
    }
    val tagKey = selectedTag?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    return works.filter { item ->
        val work = item.illust
        val typeOk = when (typeFilter) {
            ArtlistWorkTypeFilter.ALL -> true
            ArtlistWorkTypeFilter.ILLUST -> !work.isManga() && !work.isGif()
            ArtlistWorkTypeFilter.MANGA -> work.isManga()
            ArtlistWorkTypeFilter.UGOIRA -> work.isGif()
        }
        if (!typeOk) return@filter false
        if (selectedArtistId != null && work.user?.id != selectedArtistId) return@filter false
        if (tagKey != null) {
            val matchesTag = work.tags.orEmpty().any { tag ->
                tag.name?.trim()?.equals(tagKey, ignoreCase = true) == true
            }
            if (!matchesTag) return@filter false
        }
        true
    }
}

internal fun formatCompactMetric(value: Long): String {
    val safe = value.coerceAtLeast(0L)
    return when {
        safe >= 1_000_000L -> {
            val m = safe / 1_000_000.0
            String.format(Locale.US, if (m >= 10.0) "%.0fM" else "%.1fM", m)
        }
        safe >= 10_000L -> {
            val k = safe / 1_000.0
            String.format(Locale.US, if (k >= 100.0) "%.0fk" else "%.1fk", k)
        }
        safe >= 1_000L -> {
            val k = safe / 1_000.0
            String.format(Locale.US, "%.1fk", k)
        }
        else -> safe.toString()
    }
}
