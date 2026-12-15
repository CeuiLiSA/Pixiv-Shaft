package ceui.pixiv.ui.discovery

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import ceui.lisa.R
import ceui.pixiv.api.model.Illust
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.DiscoverRankPolicy

/** Semantic tabs grouping all Shaft rankings into clear, browsable collections. */
enum class DiscoverRankCategory(@param:StringRes @get:StringRes val labelRes: Int) {
    FEATURED(R.string.discover_rank_tab_featured),
    WORKS(R.string.discover_rank_tab_works),
    ARTISTS(R.string.discover_rank_tab_artists),
    TAGS(R.string.discover_rank_tab_tags),
    TIME(R.string.discover_rank_tab_time),
}

/** Four soft semantic palettes for the high-frequency quick-access tiles. */
enum class QuickTileTone {
    ROSE,
    BLUE,
    VIOLET,
    EMERALD,
}

/** Distinct miniature visual badge artwork style for each ranking card. */
enum class RankArtStyle {
    EYE_SPARK,
    SINGLE_FRAME,
    GALLERY_STACK,
    CONSISTENT_STEPS,
    WALLPAPER_DUAL,
    UGOIRA_FRAMES,
    SERIES_SPINE,
    NOVEL_PAGES,
    AI_PRISM,
    ARTIST_CROWN,
    TRENDING_FLAME,
    AVG_STAR,
    TAG_LAYERS,
    CORPUS_RADAR,
    NEW_BLOOM,
    YEAR_ARCHIVE,
}

data class QuickRankEntry(
    val route: TemplateRoute,
    @param:StringRes @get:StringRes val titleRes: Int,
    @param:DrawableRes @get:DrawableRes val iconRes: Int,
    val tone: QuickTileTone,
)

data class RankCardEntry(
    val route: TemplateRoute,
    @param:StringRes @get:StringRes val titleRes: Int,
    @param:StringRes @get:StringRes val subtitleRes: Int,
    @param:DrawableRes @get:DrawableRes val iconRes: Int,
    val artStyle: RankArtStyle,
)

data class DiscoverRankCategoryTab(
    val category: DiscoverRankCategory,
    val items: List<RankCardEntry>,
)

/**
 * Single source of truth for the modernized Shaft rankings module on the Discovery tab.
 *
 * Covers every ranking previously crowded into the 20-chip Flexbox wall plus the live Hero
 * ("Current Hot") and quick-access tiles ("Monthly Bookmarks"), grouped by browsing intent.
 * Channel availability still delegates strictly to [DiscoverRankPolicy.isAvailable].
 */
object DiscoverRankingsCatalog {

    val heroRoute: TemplateRoute = TemplateRoute.DAILY_RECOMMENDATIONS

    private val allQuickEntries: List<QuickRankEntry> = listOf(
        QuickRankEntry(
            route = TemplateRoute.BOOKMARK_RANK,
            titleRes = R.string.discover_rank_quick_bookmark,
            iconRes = R.drawable.ic_like_heart_fill,
            tone = QuickTileTone.ROSE,
        ),
        QuickRankEntry(
            route = TemplateRoute.VIEW_RANK,
            titleRes = R.string.discover_rank_quick_view,
            iconRes = R.drawable.ic_baseline_remove_red_eye_24,
            tone = QuickTileTone.BLUE,
        ),
        QuickRankEntry(
            route = TemplateRoute.ARTIST_RANK,
            titleRes = R.string.discover_rank_quick_artist,
            iconRes = R.drawable.ic_setcat_person,
            tone = QuickTileTone.VIOLET,
        ),
        QuickRankEntry(
            route = TemplateRoute.SFW_RANK,
            titleRes = R.string.sfw_rank,
            iconRes = R.drawable.ic_check_circle_black_24dp,
            tone = QuickTileTone.EMERALD,
        ),
    )

    private val entriesByCategory: Map<DiscoverRankCategory, List<RankCardEntry>> = linkedMapOf(
        DiscoverRankCategory.FEATURED to listOf(
            RankCardEntry(
                route = TemplateRoute.CONVERSION_WORKS,
                titleRes = R.string.conversion_works_rank,
                subtitleRes = R.string.discover_rank_desc_conversion,
                iconRes = R.drawable.ic_setcat_sparkle,
                artStyle = RankArtStyle.EYE_SPARK,
            ),
            RankCardEntry(
                route = TemplateRoute.SINGLE_WORKS,
                titleRes = R.string.single_works_rank,
                subtitleRes = R.string.discover_rank_desc_single,
                iconRes = R.drawable.ic_baseline_wallpaper_24,
                artStyle = RankArtStyle.SINGLE_FRAME,
            ),
            RankCardEntry(
                route = TemplateRoute.GALLERY_WORKS,
                titleRes = R.string.gallery_works_rank,
                subtitleRes = R.string.discover_rank_desc_gallery,
                iconRes = R.drawable.ic_baseline_grid_view_24,
                artStyle = RankArtStyle.GALLERY_STACK,
            ),
            RankCardEntry(
                route = TemplateRoute.CONSISTENT_ARTISTS,
                titleRes = R.string.consistent_artists_rank,
                subtitleRes = R.string.discover_rank_desc_consistent_artists,
                iconRes = R.drawable.ic_baseline_how_to_reg_24,
                artStyle = RankArtStyle.CONSISTENT_STEPS,
            ),
        ),
        DiscoverRankCategory.WORKS to listOf(
            RankCardEntry(
                route = TemplateRoute.WALLPAPER_RANK,
                titleRes = R.string.wallpaper_rank,
                subtitleRes = R.string.discover_rank_desc_wallpaper,
                iconRes = R.drawable.ic_setcat_photo,
                artStyle = RankArtStyle.WALLPAPER_DUAL,
            ),
            RankCardEntry(
                route = TemplateRoute.UGOIRA_RANK,
                titleRes = R.string.ugoira_rank,
                subtitleRes = R.string.discover_rank_desc_ugoira,
                iconRes = R.drawable.ic_baseline_play_arrow_24,
                artStyle = RankArtStyle.UGOIRA_FRAMES,
            ),
            RankCardEntry(
                route = TemplateRoute.SERIES_RANK,
                titleRes = R.string.series_rank,
                subtitleRes = R.string.discover_rank_desc_series,
                iconRes = R.drawable.ic_baseline_list_24,
                artStyle = RankArtStyle.SERIES_SPINE,
            ),
            RankCardEntry(
                route = TemplateRoute.NOVEL_LENGTH_RANK,
                titleRes = R.string.novel_length_rank,
                subtitleRes = R.string.discover_rank_desc_novel_length,
                iconRes = R.drawable.ic_baseline_menu_book_24,
                artStyle = RankArtStyle.NOVEL_PAGES,
            ),
            RankCardEntry(
                route = TemplateRoute.AI_RANK,
                titleRes = R.string.ai_rank,
                subtitleRes = R.string.discover_rank_desc_ai,
                iconRes = R.drawable.baseline_auto_awesome_24,
                artStyle = RankArtStyle.AI_PRISM,
            ),
        ),
        DiscoverRankCategory.ARTISTS to listOf(
            RankCardEntry(
                route = TemplateRoute.ARTIST_RANK,
                titleRes = R.string.artist_rank,
                subtitleRes = R.string.discover_rank_desc_artist,
                iconRes = R.drawable.ic_setcat_person,
                artStyle = RankArtStyle.ARTIST_CROWN,
            ),
            RankCardEntry(
                route = TemplateRoute.TRENDING_ARTISTS,
                titleRes = R.string.trending_artists,
                subtitleRes = R.string.discover_rank_desc_trending_artists,
                iconRes = R.drawable.outline_whatshot_24,
                artStyle = RankArtStyle.TRENDING_FLAME,
            ),
            RankCardEntry(
                route = TemplateRoute.ARTIST_AVG_RANK,
                titleRes = R.string.artist_avg_rank,
                subtitleRes = R.string.discover_rank_desc_artist_avg,
                iconRes = R.drawable.ic_baseline_star_24,
                artStyle = RankArtStyle.AVG_STAR,
            ),
            RankCardEntry(
                route = TemplateRoute.CONSISTENT_ARTISTS,
                titleRes = R.string.consistent_artists_rank,
                subtitleRes = R.string.discover_rank_desc_consistent_artists,
                iconRes = R.drawable.ic_baseline_how_to_reg_24,
                artStyle = RankArtStyle.CONSISTENT_STEPS,
            ),
        ),
        DiscoverRankCategory.TAGS to listOf(
            RankCardEntry(
                route = TemplateRoute.TAG_RANK,
                titleRes = R.string.tag_rank,
                subtitleRes = R.string.discover_rank_desc_tag,
                iconRes = R.drawable.ic_loyalty_black_24dp,
                artStyle = RankArtStyle.TAG_LAYERS,
            ),
            RankCardEntry(
                route = TemplateRoute.CORPUS_LIBRARY,
                titleRes = R.string.corpus_library,
                subtitleRes = R.string.discover_rank_desc_corpus,
                iconRes = R.drawable.ic_setcat_search,
                artStyle = RankArtStyle.CORPUS_RADAR,
            ),
        ),
        DiscoverRankCategory.TIME to listOf(
            RankCardEntry(
                route = TemplateRoute.MONTH_RANK,
                titleRes = R.string.month_rank,
                subtitleRes = R.string.discover_rank_desc_month,
                iconRes = R.drawable.ic_fiber_new_black_24dp,
                artStyle = RankArtStyle.NEW_BLOOM,
            ),
            RankCardEntry(
                route = TemplateRoute.YEAR_RANK,
                titleRes = R.string.year_rank,
                subtitleRes = R.string.discover_rank_desc_year,
                iconRes = R.drawable.ic_date_range_black_24dp,
                artStyle = RankArtStyle.YEAR_ARCHIVE,
            ),
        ),
    )

    fun quickEntries(
        isAvailable: (TemplateRoute) -> Boolean = DiscoverRankPolicy::isAvailable,
    ): List<QuickRankEntry> = allQuickEntries.filter { isAvailable(it.route) }

    fun categoryTabs(
        isAvailable: (TemplateRoute) -> Boolean = DiscoverRankPolicy::isAvailable,
    ): List<DiscoverRankCategoryTab> = entriesByCategory.mapNotNull { (category, items) ->
        val filtered = items.filter { isAvailable(it.route) }
        if (filtered.isEmpty()) null else DiscoverRankCategoryTab(category, filtered)
    }

    /**
     * Picks the best safe artwork from already-loaded discovery shelves for the Hero backdrop.
     *
     * Rules:
     * - Strictly SFW (`!isR18File()` and `sanity_level < 6`, allowing standard Pixiv SFW level 2/4)
     *   and available (`!isUnavailable`).
     * - Must carry a non-blank preview image URL (`large` or `medium`).
     * - Respects caller-supplied [isAllowed] predicate (muted works / users / AI filter).
     * - Prefers landscape artwork (`width > height`) to fit the wide Hero aspect ratio; falls back
     *   to the first eligible artwork if none is landscape.
     */
    fun pickHeroArtwork(
        candidates: List<Illust>?,
        isAllowed: (Illust) -> Boolean = { true },
    ): Illust? {
        if (candidates.isNullOrEmpty()) return null
        val eligible = candidates.filter { illust ->
            !illust.isUnavailable &&
                !illust.isR18File() &&
                (illust.sanity_level ?: 0) < 6 &&
                hasHeroImageUrl(illust) &&
                isAllowed(illust)
        }
        if (eligible.isEmpty()) return null
        return eligible.firstOrNull { it.width > 0 && it.height > 0 && it.width > it.height }
            ?: eligible.first()
    }

    private fun hasHeroImageUrl(illust: Illust): Boolean {
        val urls = illust.image_urls ?: return false
        return !urls.large.isNullOrBlank() || !urls.medium.isNullOrBlank()
    }
}
