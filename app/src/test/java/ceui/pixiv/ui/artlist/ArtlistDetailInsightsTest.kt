package ceui.pixiv.ui.artlist

import android.app.Application
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.graphics.ColorUtils
import androidx.viewpager2.widget.ViewPager2
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Settings
import ceui.loxia.ImageUrls
import ceui.loxia.Tag
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.ObjectType
import ceui.pixiv.community.UserCommunitySummary
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dp
import com.bumptech.glide.Glide
import com.google.android.material.appbar.AppBarLayout
import com.google.gson.Gson
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ArtlistDetailInsightsTest {
    private var oldSettings: Settings? = null

    @Before
    fun setUp() {
        oldSettings = Shaft.sSettings
        Shaft.sSettings = Settings()
    }

    @After
    fun tearDown() {
        Shaft.sSettings = oldSettings
    }

    private fun sampleWork(
        id: Long,
        type: String = ObjectType.ILLUST,
        artistId: Long = 10L,
        artistName: String = "ArtistA",
        bookmarks: Int = 100,
        pages: Int = 1,
        tags: List<Tag> = emptyList(),
        coverUrl: String? = "https://i.pximg.net/$id.jpg",
    ): Illust = Illust(
        id = id,
        title = "Work $id",
        type = type,
        page_count = pages,
        total_bookmarks = bookmarks,
        tags = tags,
        user = User(
            id = artistId,
            name = artistName,
            profile_image_urls = ImageUrls(medium = "https://i.pximg.net/u/$artistId.jpg"),
        ),
        image_urls = coverUrl?.let { ImageUrls(medium = it, large = "$it?large=1") },
    )

    @Test
    fun `artlist json parses createdAt and updatedAt while defaulting missing timestamps to zero`() {
        val gson = Gson()
        val legacy = gson.fromJson(
            """{"id":1,"uid":2,"name":"Summer","description":"desc","ownerName":"A","workCount":3,"saveCount":1,"saved":false,"cover":null}""",
            Artlist::class.java,
        )
        assertEquals(0L, legacy.createdAt)
        assertEquals(0L, legacy.updatedAt)

        val modern = gson.fromJson(
            """{"id":2,"uid":3,"name":"Winter","description":"","ownerName":"B","workCount":8,"saveCount":5,"saved":true,"cover":null,"createdAt":1731360000000,"updatedAt":1733702400000}""",
            Artlist::class.java,
        )
        assertEquals(1731360000000L, modern.createdAt)
        assertEquals(1733702400000L, modern.updatedAt)
    }

    @Test
    fun `computeArtlistInsights aggregates artists tags types spotlight and respects cover masking`() {
        val w1 = sampleWork(
            id = 1L,
            type = ObjectType.ILLUST,
            artistId = 101L,
            artistName = "Hana",
            bookmarks = 5000,
            pages = 1,
            tags = listOf(Tag("風景", "scenery"), Tag("Summer", "夏日")),
        )
        val w2 = sampleWork(
            id = 2L,
            type = ObjectType.MANGA,
            artistId = 101L,
            artistName = "Hana",
            bookmarks = 1200,
            pages = 8,
            tags = listOf(Tag("summer", null), Tag("漫画", "manga")),
        )
        val w3 = sampleWork(
            id = 3L,
            type = ObjectType.GIF,
            artistId = 202L,
            artistName = "Sora",
            bookmarks = 9999, // Highest bookmarks, but masked below!
            pages = 1,
            tags = listOf(Tag("うごイラ", "ugoira")),
        )

        val insights = computeArtlistInsights(
            illusts = listOf(w1, w2, w3),
            coverUrlProvider = { if (it.id == 3L) null else it.image_urls?.medium },
            spotlightCoverProvider = { if (it.id == 3L) null else it.image_urls?.large },
        )

        assertEquals(3, insights.loadedCount)
        assertEquals(1, insights.illustCount)
        assertEquals(1, insights.mangaCount)
        assertEquals(1, insights.ugoiraCount)
        assertTrue(insights.hasMultipleTypes)
        assertEquals(2, insights.distinctArtistCount)
        assertEquals(10, insights.totalPages)
        assertEquals(16199L, insights.totalBookmarks)

        // Artist with 2 works ranks first
        assertEquals(101L, insights.topArtists.first().uid)
        assertEquals(2, insights.topArtists.first().workCount)
        assertEquals(2, insights.topArtists.first().previewUrls.size)

        // Case-insensitive tag deduplication keeps translated label
        assertEquals("Summer", insights.topTags.first().name)
        assertEquals("夏日", insights.topTags.first().displayLabel)
        assertEquals(2, insights.topTags.first().count)

        // Masked work #3 must never enter spotlight or mosaic covers
        assertEquals(listOf(1L, 2L), insights.spotlightWorks.map { it.illust.id })
        assertEquals(listOf("https://i.pximg.net/1.jpg", "https://i.pximg.net/2.jpg"), insights.mosaicCovers)
    }

    @Test
    fun `filterArtlistWorks filters by type tag artist and combined predicates`() {
        val items = listOf(
            IllustFeedItem(sampleWork(1L, ObjectType.ILLUST, 10L, "A", tags = listOf(Tag("Sky", "天空")))),
            IllustFeedItem(sampleWork(2L, ObjectType.MANGA, 10L, "A", tags = listOf(Tag("sky", "天空")))),
            IllustFeedItem(sampleWork(3L, ObjectType.GIF, 20L, "B", tags = listOf(Tag("Sea", "大海")))),
        )

        assertEquals(listOf(1L), filterArtlistWorks(items, ArtlistWorkTypeFilter.ILLUST, null, null).map { it.illust.id })
        assertEquals(listOf(2L), filterArtlistWorks(items, ArtlistWorkTypeFilter.MANGA, null, null).map { it.illust.id })
        assertEquals(listOf(3L), filterArtlistWorks(items, ArtlistWorkTypeFilter.UGOIRA, null, null).map { it.illust.id })
        assertEquals(listOf(1L, 2L), filterArtlistWorks(items, ArtlistWorkTypeFilter.ALL, "SKY", null).map { it.illust.id })
        assertEquals(listOf(3L), filterArtlistWorks(items, ArtlistWorkTypeFilter.ALL, null, 20L).map { it.illust.id })
        assertEquals(listOf(2L), filterArtlistWorks(items, ArtlistWorkTypeFilter.MANGA, "sky", 10L).map { it.illust.id })
        assertTrue(filterArtlistWorks(items, ArtlistWorkTypeFilter.UGOIRA, "sky", 10L).isEmpty())
    }

    @Test
    fun `formatCompactMetric formats thousands and millions cleanly`() {
        assertEquals("0", formatCompactMetric(-5))
        assertEquals("999", formatCompactMetric(999))
        assertEquals("1.2k", formatCompactMetric(1240))
        assertEquals("15.4k", formatCompactMetric(15400))
        assertEquals("125k", formatCompactMetric(125000))
        assertEquals("1.5M", formatCompactMetric(1_500_000))
        assertEquals("12M", formatCompactMetric(12_400_000))
    }

    @Test
    fun `artlistTagChipColors guarantees WCAG AA contrast across light dark and extreme themes`() {
        val themePrimaries = intArrayOf(
            0xFF686BDD.toInt(), // Indigo
            0xFFFEE65E.toInt(), // Bright yellow
            0xFF03D0BF.toInt(), // Teal
            0xFFFFFFFF.toInt(), // White custom theme
            0xFF1A1A1A.toInt(), // Near-black custom theme
        )
        for (dark in listOf(false, true)) {
            val pageBg = if (dark) 0xFF08080C.toInt() else 0xFFFAFAFA.toInt()
            for (primary in themePrimaries) {
                val palette = V3Palette(primary, isDark = dark)
                for (index in 0 until 6) {
                    for (selected in listOf(false, true)) {
                        val chip = artlistTagChipColors(palette, pageBg, index, selected)
                        val bg = ColorUtils.compositeColors(chip.fill, pageBg)
                        val textContrast = ColorUtils.calculateContrast(chip.textColor, bg)
                        val hashContrast = ColorUtils.calculateContrast(chip.hashColor, bg)
                        assertTrue(
                            "text contrast too low ($textContrast) dark=$dark primary=${Integer.toHexString(primary)} idx=$index sel=$selected",
                            textContrast >= 4.5,
                        )
                        assertTrue(
                            "hash contrast too low ($hashContrast) dark=$dark primary=${Integer.toHexString(primary)} idx=$index sel=$selected",
                            hashContrast >= 4.5,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `extractCoverAccentColor picks vivid cover hue and falls back for gray or null bitmaps`() {
        val fallback = 0xFF686BDD.toInt()
        assertEquals(fallback, extractCoverAccentColor(null, fallback))

        val gray = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        assertEquals(fallback, extractCoverAccentColor(gray, fallback))
        gray.recycle()

        val cyan = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF00BCD4.toInt()) }
        val extracted = extractCoverAccentColor(cyan, fallback)
        cyan.recycle()
        assertFalse(extracted == fallback)
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(extracted, hsl)
        assertTrue("Expected cyan-ish hue near 187 deg, got ${hsl[0]}", hsl[0] in 165f..210f)
    }

    @Test
    fun `header and overview views bind measure and layout cleanly across day night narrow tablet and large font`() {
        val app = RuntimeEnvironment.getApplication()
        val works = listOf(
            sampleWork(1L, ObjectType.ILLUST, 101L, "画师甲", 14200, 1, listOf(Tag("風景", "风景"), Tag("夏", "夏日"))),
            sampleWork(2L, ObjectType.MANGA, 101L, "画师甲", 3800, 12, listOf(Tag("夏", "夏日"), Tag("日常", "日常"))),
            sampleWork(3L, ObjectType.GIF, 202L, "画师乙", 8900, 1, listOf(Tag("オリジナル", "原创"))),
        )
        val insights = computeArtlistInsights(
            illusts = works,
            coverUrlProvider = { it.image_urls?.medium },
            spotlightCoverProvider = { it.image_urls?.large },
        )
        val artlist = Artlist(
            id = 42L,
            uid = 999L,
            name = "想住进画里的夏天：海风、晚霞和回家的路",
            description = "把喜欢的夏季光影和风景插画整理在一起。\n持续更新，欢迎同好收藏和交流。",
            ownerName = "一个名字比较长的策展创作者",
            workCount = 48,
            saveCount = 126,
            saved = true,
            cover = works.first(),
            createdAt = 1731360000000L,
            updatedAt = 1733702400000L,
        )
        val summary = UserCommunitySummary(
            uid = 999L,
            artlistCount = 7,
            artlistSaveTotal = 530,
            followerCount = 42,
            following = false,
        )

        val noopHeroCallbacks = object : ArtlistHeroCallbacks {
            override fun onCoverClick() {}
            override fun onCopyLinkClick() {}
            override fun onQuickActionClick() {}
            override fun onCuratorClick() {}
            override fun onFollowCuratorClick() {}
        }
        val noopWorksHeaderCallbacks = object : ArtlistWorksHeaderCallbacks {
            override fun onToggleDescription() {}
            override fun onArtistClick(artist: ArtlistArtistStat) {}
            override fun onArtistLongClick(artist: ArtlistArtistStat) {}
            override fun onOpenArtistProfile(uid: Long) {}
            override fun onTagClick(tag: ArtlistTagStat) {}
            override fun onTagLongClick(tag: ArtlistTagStat) {}
            override fun onSearchTagClick(tagName: String) {}
            override fun onSelectTypeFilter(filter: ArtlistWorkTypeFilter) {}
            override fun onClearFilters() {}
            override fun onSeeAllOverview() {}
        }
        val noopOverviewCallbacks = object : ArtlistOverviewCallbacks {
            override fun onSpotlightWorkClick(illust: Illust) {}
            override fun onCopyDescription(text: String) {}
            override fun onEditArtlist() {}
            override fun onFilterByTag(tag: ArtlistTagStat) {}
            override fun onSearchTag(tagName: String) {}
            override fun onOpenArtistProfile(uid: Long) {}
            override fun onFilterByArtist(artist: ArtlistArtistStat) {}
            override fun onCopyArtlistId(id: Long) {}
            override fun onCopyShareLink(id: Long) {}
            override fun onShareArtlist() {}
            override fun onOpenCuratorProfile() {}
            override fun onFollowCurator() {}
        }

        val configs = listOf(
            Triple(false, 320, 1.6f),
            Triple(true, 412, 1.0f),
            Triple(false, 840, 1.0f),
        )
        for ((dark, widthDp, fontScale) in configs) {
            val cfg = Configuration(app.resources.configuration).apply {
                densityDpi = 160
                this.fontScale = fontScale
                uiMode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            }
            val ctx = ContextThemeWrapper(app.createConfigurationContext(cfg), R.style.AppTheme)
            val glide = Glide.with(app)

            for (followingOwner in listOf(null, false)) {
                val hero = ArtlistHeroView(ctx, glide)
                hero.applyTopToolbarHeight(ctx.dp(76))
                hero.bind(
                    state = ArtlistHeroState(
                        list = artlist,
                        insights = insights,
                        isOwner = followingOwner == null,
                        ownerAvatarUrl = null,
                        ownerCommunity = summary,
                        followingOwner = followingOwner,
                        followBusy = false,
                    ),
                    callbacks = noopHeroCallbacks,
                )
                hero.measure(
                    View.MeasureSpec.makeMeasureSpec(widthDp, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                )
                hero.layout(0, 0, widthDp, hero.measuredHeight)
                assertTrue(hero.measuredHeight > 180)
                assertEquals(widthDp, hero.measuredWidth)
                assertVisibleLabelsHaveWidth(hero)

                // Regression check (A): curator role badge ("创建者") must be vertically centered in curatorStrip.
                val strip = hero.curatorStrip
                val badge = hero.curatorRoleBadge
                assertEquals(strip, badge.parent)
                assertEquals(Gravity.CENTER, badge.gravity)
                val stripContentMidY = strip.paddingTop + (strip.height - strip.paddingTop - strip.paddingBottom) / 2f
                val badgeMidY = (badge.top + badge.bottom) / 2f
                assertTrue(
                    "curatorRoleBadge must be vertically centered in curatorStrip (badgeMidY=$badgeMidY, stripContentMidY=$stripContentMidY)",
                    abs(badgeMidY - stripContentMidY) <= 1.5f,
                )
                hero.recycle()
            }

            val tabBar = ArtlistStickyTabBarView(ctx)
            for (pos in ArtlistDetailTab.entries.indices) {
                val tab = tabBar.tabLayout.newTab()
                tabBar.configureTab(tab, pos)
                tabBar.tabLayout.addTab(tab, pos == 0)
            }
            tabBar.bind(
                state = ArtlistStickyTabState(
                    workCount = artlist.workCount,
                    commentCount = 3,
                    activeTab = ArtlistDetailTab.WORKS,
                    hasWorks = true,
                ),
                onSlideshowClick = {},
            )
            tabBar.measure(
                View.MeasureSpec.makeMeasureSpec(widthDp, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            tabBar.layout(0, 0, widthDp, tabBar.measuredHeight)
            assertEquals(3, tabBar.tabLayout.tabCount)
            assertEquals(widthDp, tabBar.measuredWidth)
            assertTrue(tabBar.measuredHeight >= ctx.dp(48))
            assertVisibleLabelsHaveWidth(tabBar)

            val worksHeader = ArtlistWorksHeaderView(ctx, glide)
            worksHeader.bind(
                state = ArtlistWorksHeaderState(
                    list = artlist,
                    insights = insights,
                    displayedWorkCount = 3,
                    typeFilter = ArtlistWorkTypeFilter.ALL,
                    selectedTag = "夏",
                    selectedArtistId = null,
                    descriptionExpanded = false,
                ),
                callbacks = noopWorksHeaderCallbacks,
            )
            worksHeader.measure(
                View.MeasureSpec.makeMeasureSpec(widthDp, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            worksHeader.layout(0, 0, widthDp, worksHeader.measuredHeight)
            assertTrue(worksHeader.measuredHeight > 120)
            assertEquals(widthDp, worksHeader.measuredWidth)
            assertVisibleLabelsHaveWidth(worksHeader)
            worksHeader.recycle()

            val overview = ArtlistOverviewView(ctx, glide)
            overview.bind(
                item = ArtlistOverviewItem(
                    list = artlist,
                    insights = insights,
                    ownerAvatarUrl = null,
                    ownerCommunity = summary,
                    followingOwner = false,
                    followBusy = false,
                ),
                isOwner = false,
                callbacks = noopOverviewCallbacks,
            )
            overview.measure(
                View.MeasureSpec.makeMeasureSpec(widthDp, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            overview.layout(0, 0, widthDp, overview.measuredHeight)
            assertTrue(overview.measuredHeight > 400)
            assertVisibleLabelsHaveWidth(overview)
            overview.recycle()
        }
    }

    @Test
    fun `detail layout omits bottom slideshow button B, provides ViewPager2, and pins TabLayout flush to toolbar C`() {
        val app = RuntimeEnvironment.getApplication()
        val cfg = Configuration(app.resources.configuration).apply {
            densityDpi = 160
            fontScale = 1.0f
            uiMode = Configuration.UI_MODE_NIGHT_NO
        }
        val ctx = ContextThemeWrapper(app.createConfigurationContext(cfg), R.style.AppTheme)
        val glide = Glide.with(app)

        val root = LayoutInflater.from(ctx).inflate(R.layout.fragment_artlist_detail, null)

        // Regression check (B): bottom dock only keeps primary + secondary actions (no play/slideshow button).
        val dockContent = root.findViewById<LinearLayout>(R.id.bottom_dock_content)
        assertEquals(2, dockContent.childCount)
        assertEquals(R.id.dock_primary_btn, dockContent.getChildAt(0).id)
        assertEquals(R.id.dock_secondary_btn, dockContent.getChildAt(1).id)

        val coordinator = root.findViewById<CoordinatorLayout>(R.id.artlist_coordinator)
        val appBar = root.findViewById<AppBarLayout>(R.id.artlist_app_bar)
        val viewPager = root.findViewById<ViewPager2>(R.id.artlist_view_pager)
        assertTrue(viewPager.isUserInputEnabled)

        val hero = ArtlistHeroView(ctx, glide)
        val tabBar = ArtlistStickyTabBarView(ctx)
        appBar.addView(
            hero,
            AppBarLayout.LayoutParams(
                AppBarLayout.LayoutParams.MATCH_PARENT,
                AppBarLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                scrollFlags = AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or
                    AppBarLayout.LayoutParams.SCROLL_FLAG_EXIT_UNTIL_COLLAPSED
            },
        )
        appBar.addView(
            tabBar,
            AppBarLayout.LayoutParams(
                AppBarLayout.LayoutParams.MATCH_PARENT,
                AppBarLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                scrollFlags = 0
                topMargin = -ctx.dp(ARTLIST_SHEET_OVERLAP_DP)
            },
        )

        val artlist = Artlist(
            id = 59L,
            uid = 10L,
            name = "桌面端壁纸",
            description = "精选高清桌面端壁纸合集",
            ownerName = "meppoi",
            workCount = 199,
            saveCount = 0,
            saved = false,
            cover = null,
        )
        hero.bind(
            state = ArtlistHeroState(
                list = artlist,
                insights = ArtlistDetailInsights.EMPTY,
                isOwner = true,
                ownerAvatarUrl = null,
                ownerCommunity = null,
                followingOwner = null,
                followBusy = false,
            ),
            callbacks = object : ArtlistHeroCallbacks {
                override fun onCoverClick() {}
                override fun onCopyLinkClick() {}
                override fun onQuickActionClick() {}
                override fun onCuratorClick() {}
                override fun onFollowCuratorClick() {}
            },
        )
        for (pos in ArtlistDetailTab.entries.indices) {
            val tab = tabBar.tabLayout.newTab()
            tabBar.configureTab(tab, pos)
            tabBar.tabLayout.addTab(tab, pos == 0)
        }

        // Regression check (C): across different status bar + toolbar heights, fully collapsing
        // AppBarLayout must pin stickyTabBar.top to the EXACT bottom of toolbar C (0px drift).
        val screenW = 412
        val screenH = 892
        for (toolbarHeightDp in listOf(52, 76, 100)) {
            val toolbarH = ctx.dp(toolbarHeightDp)
            hero.applyTopToolbarHeight(toolbarH)

            coordinator.measure(
                View.MeasureSpec.makeMeasureSpec(screenW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(screenH, View.MeasureSpec.EXACTLY),
            )
            coordinator.layout(0, 0, screenW, screenH)

            val scrollRange = appBar.totalScrollRange
            assertTrue("AppBarLayout must be scrollable", scrollRange > 0)
            val pinnedTabTopY = tabBar.top - scrollRange
            assertEquals(
                "Sticky TabLayout top when collapsed must equal exact toolbar bottom (toolbarH=$toolbarH)",
                toolbarH,
                pinnedTabTopY,
            )
            assertEquals(
                "ViewPager2 height must fill exact space below pinned toolbar + TabLayout",
                screenH - toolbarH - tabBar.measuredHeight,
                viewPager.measuredHeight,
            )
        }

        // Curved sheet top corners flatten smoothly to 0dp as TabLayout docks at toolbar C.
        tabBar.setCornerCollapseProgress(0f)
        assertTrue(tabBar.currentCornerRadiusPx > 0f)
        tabBar.setCornerCollapseProgress(1f)
        assertEquals(0f, tabBar.currentCornerRadiusPx, 0.001f)
        hero.recycle()
    }

    private fun assertVisibleLabelsHaveWidth(root: View) {
        if (root.visibility != View.VISIBLE) return
        if (root is TextView && root.text.isNotEmpty()) {
            assertTrue("Visible label '${root.text}' must have width > 0", root.width > 0)
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                assertVisibleLabelsHaveWidth(root.getChildAt(i))
            }
        }
    }
}
