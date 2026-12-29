package ceui.pixiv.ui.discovery

import android.app.Application
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import ceui.lisa.R
import ceui.loxia.ImageUrls
import ceui.pixiv.api.model.Illust
import ceui.pixiv.shaftapi.RankTicketRoutes
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.DiscoverRankPolicy
import ceui.pixiv.witstudio.theme.dp
import com.bumptech.glide.Glide
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DiscoverRankingsSectionTest {

    private fun context(
        locale: String = "zh-CN",
        fontScale: Float = 1f,
        dark: Boolean = false,
        theme: Int = R.style.AppTheme_Index0,
    ): ContextThemeWrapper {
        val app = RuntimeEnvironment.getApplication()
        val config = Configuration(app.resources.configuration).apply {
            setLocale(Locale.forLanguageTag(locale))
            this.fontScale = fontScale
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        return ContextThemeWrapper(app.createConfigurationContext(config), theme)
    }

    private fun measure(view: View, widthDp: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(view.context.dp(widthDp), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    private fun View.descendants(): List<View> = listOf(this) +
        if (this is ViewGroup) (0 until childCount).flatMap { getChildAt(it).descendants() } else emptyList()

    @Test
    fun `catalog covers all 20 Shaft rankings without duplicating top hot or monthly shelves`() {
        val quickRoutes = DiscoverRankingsCatalog.quickEntries { true }.map { it.route }
        val tabRoutes = DiscoverRankingsCatalog.categoryTabs { true }.flatMap { tab -> tab.items.map { it.route } }
        val allCovered = buildSet {
            add(DiscoverRankingsCatalog.heroRoute)
            addAll(quickRoutes)
            addAll(tabRoutes)
        }

        val expectedShaftRoutes = setOf(
            TemplateRoute.DAILY_RECOMMENDATIONS,
            TemplateRoute.BOOKMARK_RANK,
            TemplateRoute.VIEW_RANK,
            TemplateRoute.ARTIST_RANK,
            TemplateRoute.SFW_RANK,
            TemplateRoute.AI_RANK,
            TemplateRoute.MONTH_RANK,
            TemplateRoute.SERIES_RANK,
            TemplateRoute.WALLPAPER_RANK,
            TemplateRoute.UGOIRA_RANK,
            TemplateRoute.NOVEL_LENGTH_RANK,
            TemplateRoute.TRENDING_ARTISTS,
            TemplateRoute.TAG_RANK,
            TemplateRoute.TAG_CONSTELLATION,
            TemplateRoute.CORPUS_LIBRARY,
            TemplateRoute.ARTIST_HUB,
            TemplateRoute.ARTIST_AVG_RANK,
            TemplateRoute.YEAR_RANK,
            TemplateRoute.CONSISTENT_ARTISTS,
            TemplateRoute.CONVERSION_WORKS,
            TemplateRoute.RISING_WORKS,
            TemplateRoute.SINGLE_WORKS,
            TemplateRoute.GALLERY_WORKS,
            TemplateRoute.UGOIRA_WORKS,
            TemplateRoute.SERIES_WORKS,
            TemplateRoute.NOVEL_WORKS,
        )
        assertEquals(expectedShaftRoutes, allCovered)
        assertFalse(TemplateRoute.RECENT_RECOMMEND in allCovered)
        assertFalse(TemplateRoute.SITE_RECOMMEND in allCovered)
        assertEquals(TemplateRoute.DAILY_RECOMMENDATIONS, DiscoverRankingsCatalog.heroRoute)
        assertEquals(
            listOf(
                TemplateRoute.BOOKMARK_RANK,
                TemplateRoute.VIEW_RANK,
                TemplateRoute.ARTIST_RANK,
                TemplateRoute.SFW_RANK,
            ),
            quickRoutes,
        )

        val byCategory = DiscoverRankingsCatalog.categoryTabs { true }.associate { tab ->
            tab.category to tab.items.map { it.route }
        }
        assertEquals(
            listOf(
                TemplateRoute.CONVERSION_WORKS,
                TemplateRoute.UGOIRA_WORKS,
                TemplateRoute.SERIES_WORKS,
                TemplateRoute.NOVEL_WORKS,
            ),
            byCategory[DiscoverRankCategory.FEATURED],
        )
        assertTrue(TemplateRoute.CONSISTENT_ARTISTS in byCategory[DiscoverRankCategory.ARTISTS].orEmpty())
        assertFalse(TemplateRoute.CONSISTENT_ARTISTS in byCategory[DiscoverRankCategory.FEATURED].orEmpty())
        assertEquals(
            listOf(
                TemplateRoute.TAG_CONSTELLATION,
                TemplateRoute.TAG_RANK,
                TemplateRoute.CORPUS_LIBRARY,
                TemplateRoute.SINGLE_WORKS,
                TemplateRoute.GALLERY_WORKS,
            ),
            byCategory[DiscoverRankCategory.TAGS],
        )
        assertEquals(
            listOf(
                TemplateRoute.RISING_WORKS,
                TemplateRoute.MONTH_RANK,
                TemplateRoute.YEAR_RANK,
            ),
            byCategory[DiscoverRankCategory.TIME],
        )
    }

    @Test
    fun `lite channel availability keeps only free rankings and drops empty categories`() {
        val liteFilter: (TemplateRoute) -> Boolean = { route -> DiscoverRankPolicy.isAvailable(route, isLite = true) }
        val tabs = DiscoverRankingsCatalog.categoryTabs(liteFilter)
        val categories = tabs.map { it.category }
        assertFalse(DiscoverRankCategory.FEATURED in categories)
        assertFalse(DiscoverRankCategory.TAGS in categories)
        assertFalse(DiscoverRankCategory.TIME in categories)
        assertEquals(listOf(DiscoverRankCategory.WORKS, DiscoverRankCategory.ARTISTS), categories)
        tabs.flatMap { it.items }.forEach { entry ->
            assertTrue("Lite leaked gated route ${entry.route}", liteFilter(entry.route))
        }
    }

    @Test
    fun `hero artwork picker enforces SFW, availability, custom filter, and prefers landscape`() {
        fun illust(
            id: Long,
            width: Int = 800,
            height: Int = 1200,
            xRestrict: Int = 0,
            sanityLevel: Int = 2,
            visible: Boolean = true,
            url: String? = "https://example.com/$id.jpg",
        ) = Illust(
            id = id,
            width = width,
            height = height,
            x_restrict = xRestrict,
            sanity_level = sanityLevel,
            visible = visible,
            image_urls = url?.let { ImageUrls(large = it, medium = it) },
        )

        val picked = DiscoverRankingsCatalog.pickHeroArtwork(
            candidates = listOf(
                illust(1, width = 1600, height = 900, xRestrict = 1), // R18 skipped
                illust(2, width = 1600, height = 900, sanityLevel = 6), // high-sanity skipped
                illust(3, width = 1600, height = 900, visible = false), // unavailable skipped
                illust(4, width = 1600, height = 900, url = null), // no image skipped
                illust(5, width = 900, height = 1400, sanityLevel = 4), // eligible SFW level-4 portrait
                illust(6, width = 1600, height = 900, sanityLevel = 4), // eligible SFW level-4 landscape (preferred)
            ),
        )
        assertEquals(6L, picked?.id)

        // Falls back to first eligible portrait when landscape is muted by caller filter
        val fallback = DiscoverRankingsCatalog.pickHeroArtwork(
            candidates = listOf(
                illust(5, width = 900, height = 1400),
                illust(6, width = 1600, height = 900),
            ),
            isAllowed = { it.id != 6L },
        )
        assertEquals(5L, fallback?.id)

        // Returns null cleanly if nothing passes
        assertNull(
            DiscoverRankingsCatalog.pickHeroArtwork(
                candidates = listOf(illust(1, xRestrict = 1)),
            ),
        )
    }

    @Test
    fun `clicking hero, quick tiles, and every category tab card dispatches exact routes`() {
        val section = DiscoverRankingsSection(context(), routeAvailability = { true })
        val clicked = mutableListOf<TemplateRoute>()
        section.setOnRankClickListener { route -> clicked += route }
        measure(section, 390)

        val hero = section.findViewById<View>(R.id.discover_rank_hero)
        assertEquals(Button::class.java.name, hero.accessibilityClassName)
        hero.performClick()
        assertEquals(listOf(TemplateRoute.DAILY_RECOMMENDATIONS), clicked)

        clicked.clear()
        val quickTiles = section.descendants().filterIsInstance<QuickRankTile>()
        assertEquals(4, quickTiles.size)
        quickTiles.forEach { tile ->
            assertEquals(Button::class.java.name, tile.accessibilityClassName)
            assertTrue(tile.width >= tile.context.dp(48) && tile.height >= tile.context.dp(48))
            tile.performClick()
        }
        assertEquals(section.quickTileRoutes(), clicked)

        for (category in DiscoverRankCategory.entries) {
            section.selectCategory(category, animateContent = false)
            measure(section, 390)
            assertEquals(category, section.currentCategory())
            val expectedRoutes = section.visibleCardRoutes()
            assertTrue(expectedRoutes.isNotEmpty())
            clicked.clear()
            section.descendants().filterIsInstance<RankingItemCard>().forEach { card ->
                assertEquals(Button::class.java.name, card.accessibilityClassName)
                assertTrue(card.height >= card.context.dp(48))
                card.performClick()
            }
            assertEquals(expectedRoutes, clicked)
        }
    }

    @Test
    fun `responsive layout switches to two columns on tablets and 2x2 quick tiles on narrow large font`() {
        val wideSection = DiscoverRankingsSection(context(fontScale = 1f), routeAvailability = { true })
        measure(wideSection, 800)
        val wideCards = wideSection.descendants().filterIsInstance<RankingItemCard>()
        assertTrue(wideCards.size >= 2)
        assertEquals(wideCards[0].top, wideCards[1].top)
        assertEquals(wideCards[0].height, wideCards[1].height)
        assertTrue(wideCards[1].left > wideCards[0].right)

        val narrowBigSection = DiscoverRankingsSection(context(fontScale = 2f), routeAvailability = { true })
        measure(narrowBigSection, 320)
        val quickTiles = narrowBigSection.descendants().filterIsInstance<QuickRankTile>()
        assertEquals(4, quickTiles.size)
        assertEquals(quickTiles[0].top, quickTiles[1].top)
        assertTrue("Expected 2x2 quick grid on 320dp 2x font", quickTiles[2].top >= quickTiles[0].bottom)
        val narrowCards = narrowBigSection.descendants().filterIsInstance<RankingItemCard>()
        assertTrue(narrowCards[1].top >= narrowCards[0].bottom)
    }

    @Test
    fun `all 8 locales render without clipping or overlap across narrow, phone, tablet, and 2x font`() {
        for (locale in listOf("zh-CN", "zh-TW", "en", "ja", "ko", "ru", "tr", "id")) {
            for (width in listOf(320, 390, 800)) {
                for (scale in listOf(1f, 2f)) {
                    val ctx = context(locale = locale, fontScale = scale)
                    val section = DiscoverRankingsSection(ctx, routeAvailability = { true })
                    measure(section, width)
                    val scenario = "$locale ${width}dp font=$scale"

                    // Verify Hero text fits without clipping
                    val hero = section.findViewById<DiscoverRankingHeroCard>(R.id.discover_rank_hero)
                    assertNotNull(hero)
                    assertTextViewsContained(hero, scenario)

                    // Verify 4 quick tiles fit without clipping or sibling overlap
                    val tiles = section.descendants().filterIsInstance<QuickRankTile>()
                    tiles.forEach { tile -> assertTextViewsContained(tile, scenario) }

                    // Verify cards across all 5 categories fit cleanly without clipping
                    for (category in DiscoverRankCategory.entries) {
                        section.selectCategory(category, animateContent = false)
                        measure(section, width)
                        val cards = section.descendants().filterIsInstance<RankingItemCard>()
                        cards.forEach { card ->
                            assertTextViewsContained(card, "$scenario $category")
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `all 11 native theme presets meet WCAG AA contrast in both light and dark modes`() {
        val themes = listOf(
            R.style.AppTheme_Index0,
            R.style.AppTheme_Index1,
            R.style.AppTheme_Index2,
            R.style.AppTheme_Index3,
            R.style.AppTheme_Index4,
            R.style.AppTheme_Index5,
            R.style.AppTheme_Index6,
            R.style.AppTheme_Index7,
            R.style.AppTheme_Index8,
            R.style.AppTheme_Index9,
            R.style.AppTheme_Index10,
        )
        for (dark in listOf(false, true)) {
            for (theme in themes) {
                val ctx = context(dark = dark, theme = theme)
                val colors = DiscoverRankingsColors(ctx)
                val label = "dark=$dark theme=$theme"

                assertTrue(label, ColorUtils.calculateContrast(colors.pageInk, colors.pageBg) >= 4.5)
                assertTrue(label, ColorUtils.calculateContrast(colors.pageSecondary, colors.pageBg) >= 4.5)
                assertTrue(label, ColorUtils.calculateContrast(colors.tabActiveInk, colors.pageBg) >= 4.5)
                assertTrue(label, ColorUtils.calculateContrast(colors.cardInk, colors.cardFill) >= 4.5)
                assertTrue(label, ColorUtils.calculateContrast(colors.cardSecondary, colors.cardFill) >= 4.5)
                assertTrue(label, ColorUtils.calculateContrast(colors.heroLiveAccent, colors.heroStageDark) >= 7.0)
                assertTrue(label, ColorUtils.calculateContrast(colors.heroTitleColor, colors.heroStageDark) >= 7.0)
                assertTrue(label, ColorUtils.calculateContrast(colors.heroSubtitleColor, colors.heroStageDark) >= 7.0)

                for (tone in QuickTileTone.entries) {
                    val tp = colors.quickTilePalette(tone)
                    assertEquals(255, Color.alpha(tp.fill))
                    assertTrue("$label $tone", ColorUtils.calculateContrast(tp.iconTint, tp.fill) >= 4.5)
                }
            }
        }
    }

    @Test
    fun `cover key mapping covers every L4 ranking card route and rank-covers URLs stay outside RankTicketRoutes`() {
        val expectedKeys = listOf(
            "conversion_works" to TemplateRoute.CONVERSION_WORKS,
            "rising_works" to TemplateRoute.RISING_WORKS,
            "single_works" to TemplateRoute.SINGLE_WORKS,
            "gallery_works" to TemplateRoute.GALLERY_WORKS,
            "ugoira_works" to TemplateRoute.UGOIRA_WORKS,
            "series_works" to TemplateRoute.SERIES_WORKS,
            "novel_works" to TemplateRoute.NOVEL_WORKS,
            "consistent_artists" to TemplateRoute.CONSISTENT_ARTISTS,
            "wallpaper_rank" to TemplateRoute.WALLPAPER_RANK,
            "ugoira_rank" to TemplateRoute.UGOIRA_RANK,
            "series_rank" to TemplateRoute.SERIES_RANK,
            "novel_length_rank" to TemplateRoute.NOVEL_LENGTH_RANK,
            "ai_rank" to TemplateRoute.AI_RANK,
            "artist_rank" to TemplateRoute.ARTIST_RANK,
            "trending_artists" to TemplateRoute.TRENDING_ARTISTS,
            "artist_avg_rank" to TemplateRoute.ARTIST_AVG_RANK,
            "tag_rank" to TemplateRoute.TAG_RANK,
            "tag_constellation" to TemplateRoute.TAG_CONSTELLATION,
            "corpus_library" to TemplateRoute.CORPUS_LIBRARY,
            "artist_hub" to TemplateRoute.ARTIST_HUB,
            "month_rank" to TemplateRoute.MONTH_RANK,
            "year_rank" to TemplateRoute.YEAR_RANK,
        )
        val mapped = expectedKeys.map { (key, expectedRoute) ->
            val route = DiscoverRankingsCatalog.routeForCoverKey(key)
            assertEquals("Key $key mismatch", expectedRoute, route)
            route!!
        }.toSet()
        assertEquals(DiscoverRankingsCatalog.allCardRoutesOrdered().toSet(), mapped)
        assertNull(DiscoverRankingsCatalog.routeForCoverKey("unknown_rank"))

        // Public SFW cover endpoints must never trigger paid rank ticket auth
        val v2Base = "https://events.example.com/".toHttpUrl()
        assertFalse(
            RankTicketRoutes.isProtected("https://pixshaft.com/v1/discover/rank-covers".toHttpUrl(), v2Base),
        )
        assertFalse(
            RankTicketRoutes.isProtected("https://events.example.com/api/v1/discover/rank-covers".toHttpUrl(), v2Base),
        )
    }

    @Test
    fun `resolveRankCovers filters placeholders, deduplicates across routes, and respects caller filter`() {
        val shared = RankCoverCandidate(
            id = 1001L,
            userId = 501L,
            squareMedium = "https://i.pximg.net/c/540x540_10_webp/img-master/img/2026/01/01/00/00/00/1001_p0_square1200.jpg",
            aiType = 1,
        )
        val uniqueSingle = RankCoverCandidate(
            id = 1002L,
            userId = 502L,
            squareMedium = "https://i.pximg.net/c/540x540_10_webp/img-master/img/2026/01/01/00/00/00/1002_p0_square1200.jpg",
            aiType = 1,
        )
        val placeholder = RankCoverCandidate(
            id = 1003L,
            userId = 503L,
            squareMedium = "https://s.pximg.net/common/images/limit_r18_360.png",
            aiType = 1,
        )
        val aiWork = RankCoverCandidate(
            id = 1004L,
            userId = 504L,
            squareMedium = "https://i.pximg.net/c/540x540_10_webp/img-master/img/2026/01/01/00/00/00/1004_p0_square1200.jpg",
            aiType = 2,
        )
        val nonAiGallery = RankCoverCandidate(
            id = 1005L,
            userId = 505L,
            squareMedium = "https://i.pximg.net/c/540x540_10_webp/img-master/img/2026/01/01/00/00/00/1005_p0_square1200.jpg",
            aiType = 1,
        )

        val resolved = DiscoverRankingsCatalog.resolveRankCovers(
            candidatesByRoute = mapOf(
                TemplateRoute.CONVERSION_WORKS to listOf(placeholder, shared),
                // Shares #1 with CONVERSION_WORKS -> should pick unique #2 (1002)
                TemplateRoute.SINGLE_WORKS to listOf(shared, uniqueSingle),
                // Only has shared -> falls back to shared rather than dropping cover
                TemplateRoute.WALLPAPER_RANK to listOf(shared),
                // AI filtered out for non-AI route -> picks nonAiGallery
                TemplateRoute.GALLERY_WORKS to listOf(aiWork, nonAiGallery),
                // AI allowed for AI_RANK
                TemplateRoute.AI_RANK to listOf(aiWork),
            ),
            isAllowed = { route, c -> route == TemplateRoute.AI_RANK || c.aiType != 2 },
        )

        assertEquals(shared.squareMedium, resolved[TemplateRoute.CONVERSION_WORKS])
        assertEquals(uniqueSingle.squareMedium, resolved[TemplateRoute.SINGLE_WORKS])
        assertEquals(shared.squareMedium, resolved[TemplateRoute.WALLPAPER_RANK])
        assertEquals(nonAiGallery.squareMedium, resolved[TemplateRoute.GALLERY_WORKS])
        assertEquals(aiWork.squareMedium, resolved[TemplateRoute.AI_RANK])
    }

    @Test
    fun `DiscoverRankingsSection binds square_medium covers across tab switches and filter refreshes`() {
        var mutedId = 0L
        val ctx = context()
        val section = DiscoverRankingsSection(
            context = ctx,
            routeAvailability = { true },
            heroArtworkFilter = { true },
            rankCoverFilter = { _, candidate -> candidate.id != mutedId },
        )
        val conv1 = RankCoverCandidate(
            id = 2001L,
            squareMedium = "https://i.pximg.net/c/540x540_10_webp/img-master/img/2026/01/01/00/00/00/2001_p0_square1200.jpg",
        )
        val conv2 = RankCoverCandidate(
            id = 2002L,
            squareMedium = "https://i.pximg.net/c/540x540_10_webp/img-master/img/2026/01/01/00/00/00/2002_p0_square1200.jpg",
        )
        val wall1 = RankCoverCandidate(
            id = 2003L,
            squareMedium = "https://i.pximg.net/c/540x540_10_webp/img-master/img/2026/01/01/00/00/00/2003_p0_square1200.jpg",
        )

        // Bind before Glide is attached (simulates fast ViewModel replay before attachGlide)
        section.bindRankCoverCandidates(
            mapOf(
                TemplateRoute.CONVERSION_WORKS to listOf(conv1, conv2),
                TemplateRoute.WALLPAPER_RANK to listOf(wall1),
            ),
        )
        assertEquals(conv1.squareMedium, section.resolvedRankCoverUrl(TemplateRoute.CONVERSION_WORKS))
        assertEquals(wall1.squareMedium, section.resolvedRankCoverUrl(TemplateRoute.WALLPAPER_RANK))

        // Attach Glide -> currently visible FEATURED card receives conv1
        section.attachGlide(Glide.with(ctx))
        assertEquals(conv1.squareMedium, section.visibleCardCoverUrl(TemplateRoute.CONVERSION_WORKS))

        // Switch to WORKS tab -> WALLPAPER_RANK card receives persisted wall1 cover
        section.selectCategory(DiscoverRankCategory.WORKS, animateContent = false)
        assertEquals(wall1.squareMedium, section.visibleCardCoverUrl(TemplateRoute.WALLPAPER_RANK))

        // Switch back to FEATURED and mute conv1 -> refreshRankCovers promotes conv2 cleanly
        section.selectCategory(DiscoverRankCategory.FEATURED, animateContent = false)
        assertEquals(conv1.squareMedium, section.visibleCardCoverUrl(TemplateRoute.CONVERSION_WORKS))
        mutedId = 2001L
        section.refreshRankCovers()
        assertEquals(conv2.squareMedium, section.resolvedRankCoverUrl(TemplateRoute.CONVERSION_WORKS))
        assertEquals(conv2.squareMedium, section.visibleCardCoverUrl(TemplateRoute.CONVERSION_WORKS))

        section.clearOnDestroyView()
        assertNull(section.visibleCardCoverUrl(TemplateRoute.CONVERSION_WORKS))
    }

    @Test
    fun `refreshHeroArtwork keeps in-flight hero load undisturbed on resume and switches when muted`() {
        var mutedId = 0L
        val ctx = context()
        val section = DiscoverRankingsSection(
            context = ctx,
            routeAvailability = { true },
            heroArtworkFilter = { illust -> illust.id != mutedId },
        )
        val first = Illust(
            id = 3001L,
            width = 1600,
            height = 900,
            x_restrict = 0,
            sanity_level = 2,
            visible = true,
            image_urls = ImageUrls(large = "https://i.pximg.net/3001_large.jpg"),
        )
        val second = Illust(
            id = 3002L,
            width = 1600,
            height = 900,
            x_restrict = 0,
            sanity_level = 2,
            visible = true,
            image_urls = ImageUrls(large = "https://i.pximg.net/3002_large.jpg"),
        )

        section.attachGlide(Glide.with(ctx))
        section.bindHeroArtworks(listOf(first, second), "latest")
        val heroCard = section.findViewById<DiscoverRankingHeroCard>(R.id.discover_rank_hero)
        assertEquals(1, heroCard.bindRequestCount)
        assertFalse(heroCard.artworkLoadFailed)

        // Calling refreshHeroArtwork while load is still in-flight (hasLoadedArtwork == false)
        // must not cancel/restart the Glide request; muting first swaps cleanly to second.
        section.refreshHeroArtwork()
        assertEquals(1, heroCard.bindRequestCount)
        mutedId = 3001L
        section.refreshHeroArtwork()
        assertEquals(2, heroCard.bindRequestCount)
    }

    private fun assertTextViewsContained(container: ViewGroup, scenario: String) {
        val containerRect = Rect(0, 0, container.width, container.height)
        for (text in container.descendants().filterIsInstance<TextView>()) {
            val bounds = Rect(0, 0, text.width, text.height)
            container.offsetDescendantRectToMyCoords(text, bounds)
            assertTrue("$scenario bounds=$bounds container=$containerRect '${text.text}'", containerRect.contains(bounds))
            val layout = requireNotNull(text.layout) { "$scenario missing layout for '${text.text}'" }
            assertTrue(
                "$scenario height overflow '${text.text}': layout=${layout.height} avail=${text.height - text.totalPaddingTop - text.totalPaddingBottom}",
                layout.height <= text.height - text.totalPaddingTop - text.totalPaddingBottom + 1,
            )
            for (line in 0 until layout.lineCount) {
                assertEquals("$scenario ellipsized '${text.text}'", 0, layout.getEllipsisCount(line))
                assertTrue(
                    "$scenario line $line overflow '${text.text}': max=${layout.getLineMax(line)} width=${layout.width}",
                    layout.getLineMax(line) <= layout.width + 1.5f,
                )
            }
        }
    }
}
