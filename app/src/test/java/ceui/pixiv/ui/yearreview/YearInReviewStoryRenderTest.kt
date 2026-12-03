package ceui.pixiv.ui.yearreview

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import ceui.lisa.R
import ceui.pixiv.shaftapi.YearInReviewActionCounts
import ceui.pixiv.shaftapi.YearInReviewActions
import ceui.pixiv.shaftapi.YearInReviewAiSplit
import ceui.pixiv.shaftapi.YearInReviewAppVersion
import ceui.pixiv.shaftapi.YearInReviewArtist
import ceui.pixiv.shaftapi.YearInReviewArtlistsPlatform
import ceui.pixiv.shaftapi.YearInReviewBrowsing
import ceui.pixiv.shaftapi.YearInReviewCommunityPlatform
import ceui.pixiv.shaftapi.YearInReviewDayCount
import ceui.pixiv.shaftapi.YearInReviewEra
import ceui.pixiv.shaftapi.YearInReviewItem
import ceui.pixiv.shaftapi.YearInReviewMembershipPlatform
import ceui.pixiv.shaftapi.YearInReviewMonth
import ceui.pixiv.shaftapi.YearInReviewNamedCount
import ceui.pixiv.shaftapi.YearInReviewNovelStats
import ceui.pixiv.shaftapi.YearInReviewOrientationSplit
import ceui.pixiv.shaftapi.YearInReviewOverlap
import ceui.pixiv.shaftapi.YearInReviewPageStats
import ceui.pixiv.shaftapi.YearInReviewPeriod
import ceui.pixiv.shaftapi.YearInReviewPlatform
import ceui.pixiv.shaftapi.YearInReviewPopularity
import ceui.pixiv.shaftapi.YearInReviewPopularityBuckets
import ceui.pixiv.shaftapi.YearInReviewPreferences
import ceui.pixiv.shaftapi.YearInReviewPresence
import ceui.pixiv.shaftapi.YearInReviewQueryCount
import ceui.pixiv.shaftapi.YearInReviewRatingSplit
import ceui.pixiv.shaftapi.YearInReviewReport
import ceui.pixiv.shaftapi.YearInReviewSearchContentCounts
import ceui.pixiv.shaftapi.YearInReviewSearchPlatform
import ceui.pixiv.shaftapi.YearInReviewSeriesStat
import ceui.pixiv.shaftapi.YearInReviewSharedArtist
import ceui.pixiv.shaftapi.YearInReviewSharedTag
import ceui.pixiv.shaftapi.YearInReviewSource
import ceui.pixiv.shaftapi.YearInReviewSources
import ceui.pixiv.shaftapi.YearInReviewTag
import ceui.pixiv.shaftapi.YearInReviewTasteComparison
import ceui.pixiv.shaftapi.YearInReviewTimeSlots
import ceui.pixiv.shaftapi.YearInReviewTopArtlist
import ceui.pixiv.shaftapi.YearInReviewTranslatePlatform
import ceui.pixiv.shaftapi.YearInReviewWorkFormats
import ceui.pixiv.witstudio.theme.V3Palette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class YearInReviewStoryRenderTest {

    @Test
    fun allEightChaptersBindMeasureLayoutAndExportPosterCleanly() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme_Index0)
        val palette = V3Palette(0xFF6A4BC5.toInt(), isDark = true)
        val report = sampleReport()
        val pages = buildYearInReviewDeck(report)
        val colors = pages.map { YearInReviewChapterColors.forChapter(palette, it.tone) }
        assertEquals(8, pages.size)

        val callbacks = object : YearInReviewStoryCallbacks {
            override fun onRetry() = Unit
            override fun onItemClick(item: YearInReviewItem) = Unit
            override fun onArtistClick(artistId: Long) = Unit
            override fun onTagClick(keyword: String) = Unit
            override fun onSavePoster(cardView: View, page: YearInReviewPage) = Unit
        }
        val adapter = YearInReviewStoryAdapter(context, callbacks)
        adapter.submit(
            newPages = pages,
            newColors = colors,
            newProfile = YearInReviewViewerProfile("Soxia", null),
            newMedia = YearInReviewMediaMap(),
        )

        val parent = FrameLayout(context)
        val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(2200, View.MeasureSpec.EXACTLY)

        for (index in pages.indices) {
            val holder = adapter.onCreateViewHolder(parent, adapter.getItemViewType(index))
            adapter.onBindViewHolder(holder, index)
            holder.itemView.measure(wSpec, hSpec)
            holder.itemView.layout(0, 0, 1080, 2200)
            holder.playEntrance()

            assertTrue("page $index should have rendered height", holder.column.height > 0)
            if (pages[index] is YearInReviewPage.Finale) {
                holder.finishEntranceImmediately()
                for (i in 0 until holder.column.childCount) {
                    val child = holder.column.getChildAt(i)
                    assertEquals(1f, child.alpha, 0.001f)
                    assertEquals(0f, child.translationY, 0.001f)
                }
                assertTrue(holder.exportTarget is YearInReviewTicketCardView)
                val poster = YearInReviewShareExporter.capturePosterBitmap(
                    context,
                    holder.exportTarget,
                    colors[index],
                    report.year,
                )
                assertNotNull(poster)
                assertEquals(1080, poster!!.width)
                assertTrue(poster.height >= 720)
                poster.recycle()
            }
            holder.cancelAnimations()
            holder.clearImages()
        }
    }

    @Test
    fun backdropAndProgressBarDrawAcrossScrollInterpolation() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme_Index0)
        val palette = V3Palette(0xFF03D0BF.toInt(), isDark = false)
        val colors = ChapterTone.entries.map { YearInReviewChapterColors.forChapter(palette, it) }

        val backdrop = YearInReviewBackdropView(context)
        backdrop.setChapterPalettes(colors)
        backdrop.setScrollProgress(2, 0.5f)
        backdrop.setAnimationPaused(true)
        backdrop.setAnimationPaused(false)
        backdrop.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
        )
        backdrop.layout(0, 0, 1080, 1920)
        val bmp = android.graphics.Bitmap.createBitmap(108, 192, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        canvas.scale(0.1f, 0.1f)
        backdrop.draw(canvas)
        bmp.recycle()

        val progress = YearInReviewProgressBarView(context)
        progress.setColors(colors[0].accent, colors[0].chartTrack)
        progress.configure(count = 8, index = 3, animateCurrent = false)
        progress.measure(
            View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(72, View.MeasureSpec.EXACTLY),
        )
        progress.layout(0, 0, 900, 72)
        assertTrue(progress.contentDescription.toString().contains("4"))
    }

    @Test
    fun warpShaderSourcePreservesUpstreamLicenseAndUniformContract() {
        val src = YearInReviewWarpShader.AGSL_SOURCE
        assertTrue(src.contains("Copyright (c) 2026 David Haz"))
        assertTrue(src.contains("uniform float2 resolution;"))
        assertTrue(src.contains("uniform float pixelRatio;"))
        assertTrue(src.contains("uniform float time;"))
        assertTrue(src.contains("uniform float3 tint;"))
        assertTrue(src.contains("uniform float dark;"))
        assertTrue(src.contains("half4 main(float2 pixel)"))
        assertTrue(!src.contains("vec2(") && !src.contains("vec3(") && !src.contains("vec4("))
    }

    @Test
    fun allFourteenRichChaptersBindMeasureLayoutAndExportCleanly() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme_Index0)
        val palette = V3Palette(0xFF6A4BC5.toInt(), isDark = false)
        val richReport = sampleRichReport()
        val localStats = sampleLocalStats()
        val pages = buildYearInReviewDeck(richReport, localStats = localStats, hideR18 = false, availableYears = listOf(2026))
        val colors = pages.map { YearInReviewChapterColors.forChapter(palette, it.tone) }
        assertEquals(14, pages.size)

        val callbacks = object : YearInReviewStoryCallbacks {
            override fun onRetry() = Unit
            override fun onItemClick(item: YearInReviewItem) = Unit
            override fun onArtistClick(artistId: Long) = Unit
            override fun onTagClick(keyword: String) = Unit
            override fun onSavePoster(cardView: View, page: YearInReviewPage) = Unit
        }
        val adapter = YearInReviewStoryAdapter(context, callbacks)
        adapter.submit(pages, colors, YearInReviewViewerProfile("Soxia", null), YearInReviewMediaMap())

        val parent = FrameLayout(context)
        val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(2200, View.MeasureSpec.EXACTLY)

        for (index in pages.indices) {
            val holder = adapter.onCreateViewHolder(parent, adapter.getItemViewType(index))
            adapter.onBindViewHolder(holder, index)
            holder.itemView.measure(wSpec, hSpec)
            holder.itemView.layout(0, 0, 1080, 2200)
            holder.playEntrance()
            holder.finishEntranceImmediately()

            assertTrue("rich page $index (${pages[index].id}) should render height", holder.column.height > 0)
            collectAllText(holder.column).forEach { rendered ->
                val lower = rendered.lowercase(java.util.Locale.ROOT)
                assertTrue("must not expose pool/borrow concepts: $rendered", !rendered.contains("号池") && !rendered.contains("號池") && !rendered.contains("借号") && !rendered.contains("借號") && !lower.contains("shared pool"))
            }
            if (pages[index] is YearInReviewPage.Actions || pages[index] is YearInReviewPage.Browsing) {
                for (cIdx in 0 until holder.column.childCount) {
                    val child = holder.column.getChildAt(cIdx)
                    if (child.visibility == View.VISIBLE) {
                        assertTrue(
                            "child $cIdx on ${pages[index].id} should not collapse to 0px",
                            child.height > 0,
                        )
                    }
                }
            }
            if (pages[index] is YearInReviewPage.Finale) {
                val ticket = holder.exportTarget as android.view.ViewGroup
                for (cIdx in 0 until ticket.childCount) {
                    val child = ticket.getChildAt(cIdx)
                    if (child.visibility == View.VISIBLE) {
                        assertTrue("finale ticket child $cIdx should not collapse to 0px", child.height > 0)
                    }
                }
            }
            val poster = YearInReviewShareExporter.capturePosterBitmap(
                context,
                holder.exportTarget,
                colors[index],
                richReport.year,
            )
            assertNotNull("poster for ${pages[index].id} should not be null", poster)
            poster!!.recycle()
            holder.cancelAnimations()
            holder.clearImages()
        }

        // Tall views exceeding max export height must scale uniformly instead of overflowing into the footer.
        val tallDummy = View(context)
        tallDummy.measure(
            View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(5000, View.MeasureSpec.EXACTLY),
        )
        tallDummy.layout(0, 0, 900, 5000)
        val tallPoster = YearInReviewShareExporter.capturePosterBitmap(context, tallDummy, colors[0], 2026)
        assertNotNull(tallPoster)
        assertEquals(1080, tallPoster!!.width)
        assertTrue("tall poster should clamp within 3840px, got ${tallPoster.height}", tallPoster.height <= 3840)
        tallPoster.recycle()
    }

    @Test
    fun pendingActionsCardUsesActionsCopyInsteadOfBrowsingSyncCopy() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme_Index0)
        val palette = V3Palette(0xFF6A4BC5.toInt(), isDark = false)
        val report = sampleReport().copy(
            sources = YearInReviewSources(
                browsing = YearInReviewSource("pending", false, null),
                actions = YearInReviewSource("pending", false, null),
            ),
            browsing = null,
            actions = null,
            overlap = null,
        )
        val pages = buildYearInReviewDeck(report)
        val colors = pages.map { YearInReviewChapterColors.forChapter(palette, it.tone) }
        val callbacks = object : YearInReviewStoryCallbacks {
            override fun onRetry() = Unit
            override fun onItemClick(item: YearInReviewItem) = Unit
            override fun onArtistClick(artistId: Long) = Unit
            override fun onTagClick(keyword: String) = Unit
            override fun onSavePoster(cardView: View, page: YearInReviewPage) = Unit
        }
        val adapter = YearInReviewStoryAdapter(context, callbacks)
        adapter.submit(pages, colors, YearInReviewViewerProfile("Soxia", null), YearInReviewMediaMap())

        val parent = FrameLayout(context)
        val browsingIdx = pages.indexOfFirst { it is YearInReviewPage.Browsing }
        val actionsIdx = pages.indexOfFirst { it is YearInReviewPage.Actions }
        assertTrue(browsingIdx >= 0 && actionsIdx >= 0)

        val browsingHolder = adapter.onCreateViewHolder(parent, adapter.getItemViewType(browsingIdx))
        adapter.onBindViewHolder(browsingHolder, browsingIdx)
        val browsingTexts = collectAllText(browsingHolder.column)
        assertTrue(browsingTexts.contains(context.getString(R.string.year_review_source_pending)))
        assertTrue(browsingTexts.contains(context.getString(R.string.retry)))

        val actionsHolder = adapter.onCreateViewHolder(parent, adapter.getItemViewType(actionsIdx))
        adapter.onBindViewHolder(actionsHolder, actionsIdx)
        val actionsTexts = collectAllText(actionsHolder.column)
        assertTrue(actionsTexts.contains(context.getString(R.string.year_review_source_actions_pending)))
        assertTrue(!actionsTexts.contains(context.getString(R.string.year_review_source_pending)))
        assertTrue(actionsTexts.contains(context.getString(R.string.retry)))
    }

    private fun sampleRichReport(): YearInReviewReport = sampleReport().copy(
        browsing = sampleReport().browsing!!.copy(
            distinctCreatorsViewed = 88,
            revisitedWorksCount = 45,
            avgPerActiveDay = 10.2,
            burstDays = 4,
            longestStreakStart = "2026-04-01",
            longestStreakEnd = "2026-05-12",
            busiestDay = YearInReviewDayCount("2026-08-14", 98),
            busiestHour = 23,
            byHour = (0 until 24).map { it + 5 },
            byWeekday = listOf(40, 52, 48, 60, 75, 110, 95),
            timeSlots = YearInReviewTimeSlots(dawn = 120, morning = 40, afternoon = 90, evening = 240),
            weekdayTotal = 275,
            weekendTotal = 205,
            quarters = listOf(420, 610, 820, 690),
            daily = listOf(
                YearInReviewDayCount("2026-01-12", 12),
                YearInReviewDayCount("2026-05-21", 45),
                YearInReviewDayCount("2026-08-14", 98),
            ),
            mostRevisitedCreators = listOf(YearInReviewItem("user", 301L, null, "Artist A", 18)),
            preferences = YearInReviewPreferences(
                sampledWorks = 400,
                topArtists = listOf(YearInReviewArtist(302L, "Artist B", 24)),
                topTags = listOf(YearInReviewTag("original", "原创", 88)),
                workFormats = YearInReviewWorkFormats(illust = 300, manga = 50, ugoira = 20, novel = 30),
                aiSplit = YearInReviewAiSplit(handDrawn = 360, aiGenerated = 25, unknown = 15),
                ratingSplit = YearInReviewRatingSplit(allAges = 340, r18 = 55, r18g = 5, unknown = 0),
                orientationSplit = YearInReviewOrientationSplit(portrait = 240, landscape = 110, square = 20, unknown = 0),
                hdWorks = 180,
                pages = YearInReviewPageStats(260, 110, 980, 48, YearInReviewItem("manga", 501L, "Long Manga", null, null, pageCount = 48)),
                novels = YearInReviewNovelStats(30, 185000L, 28000, YearInReviewItem("novel", 502L, "Long Novel", null, null, textLength = 28000)),
                popularity = YearInReviewPopularity(
                    sampled = 370,
                    buckets = YearInReviewPopularityBuckets(12, 85, 190, 83),
                    medianBookmarks = 2400,
                    avgBookmarks = 6800,
                    mostPopularWork = YearInReviewItem("illust", 503L, "Viral Work", null, null, totalBookmarks = 88000),
                    mostNicheWork = YearInReviewItem("illust", 504L, "Hidden Gem", null, null, totalBookmarks = 18),
                ),
                era = YearInReviewEra(2016, 2026, 210, 45, YearInReviewItem("illust", 505L, "Classic 2016", null, null, createDate = "2016-03-01")),
                topTools = listOf(YearInReviewNamedCount("CLIP STUDIO PAINT", 142)),
                topSeries = listOf(YearInReviewSeriesStat(88L, "Sky Chronicles", "novel", 6)),
            ),
        ),
        tasteComparison = YearInReviewTasteComparison(
            sharedTopArtists = listOf(YearInReviewSharedArtist(302L, "Artist B", 24, 15)),
            sharedTopTags = listOf(YearInReviewSharedTag("original", "原创", 88, 52)),
            browsedOnlyTags = listOf(YearInReviewTag("sketch", "涂鸦", 12)),
            bookmarkedOnlyTags = listOf(YearInReviewTag("cyberpunk", "赛博朋克", 19)),
        ),
        platform = YearInReviewPlatform(
            presence = YearInReviewPresence(activeDays = 180, bookmarkedDays = 96, longestStreak = 30, byMonth = (1..12).map { it * 2 }),
            search = YearInReviewSearchPlatform(
                totalRequests = 420,
                totalFlows = 160,
                cacheHits = 190,
                maxFlowPages = 8,
                avgDurationMs = 145,
                byContent = YearInReviewSearchContentCounts(140, 20),
                activeDays = 90,
                busiestHour = 22,
                topQueries = listOf(YearInReviewQueryCount("オリジナル", 25)),
            ),
            translate = YearInReviewTranslatePlatform(requests = 32, successRequests = 31, totalChars = 48000L, topModel = "gpt-5.4-mini"),
            artlists = YearInReviewArtlistsPlatform(
                createdCount = 3,
                curatedWorks = 84,
                savesReceived = 19,
                topArtlist = YearInReviewTopArtlist(77L, "Night Glow", 42, 14),
            ),
            membership = YearInReviewMembershipPlatform(
                plan = "pro",
                afdianMonthsInYear = 6,
                referralInvited = 3,
                referralRewardDays = 45,
                hasCloudBackup = true,
            ),
            community = YearInReviewCommunityPlatform(
                sampledWorks = 200,
                matchedWorks = 140,
                totalCommunityBookmarks = 4800,
                earlyDiscoveryWork = YearInReviewItem("illust", 601L, "Early Gem", null, null, communityBookmarks = 60, earlierThanPct = 95, userAt = 1_779_321_600_000L),
                mostResonantWork = YearInReviewItem("illust", 602L, "Resonant Hit", null, null, communityBookmarks = 820),
                rareGemWork = YearInReviewItem("illust", 603L, "Rare Gem", null, null, communityBookmarks = 3),
            ),
        ),
        appVersions = listOf(YearInReviewAppVersion("4.9.5", 220), YearInReviewAppVersion("4.9.4", 110)),
    )

    private fun sampleLocalStats(): YearInReviewLocalStats = YearInReviewLocalStats(
        library = LocalLibraryStats(
            totalWorks = 420,
            publicCount = 300,
            privateCount = 120,
            illustCount = 320,
            mangaCount = 50,
            ugoiraCount = 15,
            novelCount = 35,
            handDrawnCount = 380,
            aiCount = 20,
            allAgesCount = 360,
            r18Count = 55,
            r18gCount = 5,
            portraitCount = 260,
            landscapeCount = 100,
            squareCount = 25,
            hdCount = 190,
            singlePageCount = 290,
            multiPageCount = 95,
            totalPages = 1120L,
            maxPages = 36,
            longestWork = YearInReviewItem("manga", 701L, "Local Long Manga", null, null, pageCount = 36),
            totalNovelChars = 240000L,
            maxNovelChars = 35000,
            longestNovel = YearInReviewItem("novel", 702L, "Local Long Novel", null, null, textLength = 35000),
            seriesWorksCount = 24,
            invisibleCount = 6,
            popularityUnder100 = 20,
            popularity100To999 = 100,
            popularity1kTo9k = 200,
            popularityOver10k = 100,
            avgBookmarks = 4200,
            mostPopularWork = YearInReviewItem("illust", 703L, "Local Top", null, null, totalBookmarks = 52000),
            mostNicheWork = null,
            oldestYear = 2015,
            currentYearWorks = 140,
            classicWorks = 80,
            publicationYears = emptyList(),
            topArtists = listOf(YearInReviewArtist(301L, "Artist A", 18)),
            topTags = listOf(YearInReviewTag("original", "原创", 95)),
        ),
        following = LocalFollowingStats(
            totalFollowing = 165,
            publicFollowing = 140,
            privateFollowing = 25,
            invalidFollowing = 2,
            cachedProfiles = 120,
            illustArtists = 100,
            mangaArtists = 12,
            ugoiraArtists = 3,
            novelArtists = 5,
            handDrawnArtists = 115,
            aiArtists = 5,
            topTags = listOf(YearInReviewTag("landscape", "风景", 40)),
        ),
        reading = LocalReadingStats(
            novel = LocalNovelReadingStats(
                totalDurationMs = 7_500_000L,
                totalCharsRead = 142000L,
                totalFlips = 420L,
                activeDays = 28,
                longestStreak = 7,
                busiestDay = YearInReviewDayCount("2026-07-04", 12),
                daily = emptyList(),
                novelsOpened = 14,
                novelsCompleted = 6,
                totalOpens = 42,
                topNovelId = 801L,
                topNovelDurationMs = 2_400_000L,
                topNovelChars = 45000L,
                bookmarksInYear = 12,
                annotationsInYear = 8,
                notesInYear = 4,
            ),
            comic = LocalComicReadingStats(
                comicsOpened = 9,
                comicsCompleted = 5,
                totalDurationMs = 1_800_000L,
                totalFlips = 260L,
                totalOpens = 18,
                topComicId = 802L,
                topComicDurationMs = 600_000L,
                bookmarksInYear = 3,
            ),
        ),
        downloads = LocalDownloadStats(
            totalFiles = 310,
            distinctWorks = 180,
            activeDays = 44,
            longestStreak = 6,
            busiestDay = YearInReviewDayCount("2026-08-14", 24),
            busiestHour = 22,
            byHour = (0 until 24).map { it },
            byMonth = (1..12).map { it * 4 },
            truncated = false,
        ),
        habits = LocalHabitsStats(
            searchesInYear = 85,
            pinnedQueriesCount = 4,
            keywordSearches = 75,
            idSearches = 8,
            urlSearches = 2,
            searchActiveDays = 30,
            pinnedKeywords = listOf("オリジナル"),
            watchLaterIllusts = 12,
            watchLaterNovels = 3,
            pinnedUsers = 5,
            mutedTags = 4,
            mutedWorks = 2,
            mutedUsers = 1,
            synonymTargets = 6,
            synonymAliases = 14,
            localHistoryInYear = 500,
            localIllustHistory = 420,
            localNovelHistory = 50,
            localUserHistory = 30,
            chatMessagesSent = 24,
            chatWorksShared = 7,
            chatActiveDays = 8,
            chatRooms = 2,
        ),
    )

    private fun collectAllText(view: View): List<String> = buildList {
        if (view is TextView && !view.text.isNullOrBlank()) {
            add(view.text.toString())
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                addAll(collectAllText(view.getChildAt(i)))
            }
        }
    }

    private fun sampleReport(): YearInReviewReport = YearInReviewReport(
        version = 1,
        year = 2026,
        period = YearInReviewPeriod(1_796_169_600_000L),
        sources = YearInReviewSources(
            browsing = YearInReviewSource("ready", false, 1_767_225_600_000L),
            actions = YearInReviewSource("ready", true, 1_772_323_200_000L),
        ),
        browsing = YearInReviewBrowsing(
            records = 2540,
            activeDays = 248,
            longestStreak = 42,
            latest = YearInReviewItem("novel", 201L, "Midnight Story", null, null),
            mostRevisited = listOf(
                YearInReviewItem("illust", 101L, "Starlight", null, 24),
                YearInReviewItem("illust", 102L, "Morning Light", null, 13),
            ),
            preferences = YearInReviewPreferences(
                topArtists = listOf(YearInReviewArtist(302L, "Artist B")),
                topTags = listOf(YearInReviewTag("original", "原创")),
            ),
        ),
        actions = YearInReviewActions(
            totals = YearInReviewActionCounts(bookmark = 512, unbookmark = 8, download = 264, follow = 64, unfollow = 2),
            firstBookmark = YearInReviewItem("illust", 103L, "First Gem", null, null),
            latestBookmark = YearInReviewItem("illust", 104L, "Latest Gem", null, null),
            preferences = YearInReviewPreferences(
                topArtists = listOf(YearInReviewArtist(301L, "Artist A")),
                topTags = listOf(YearInReviewTag("landscape", "风景")),
            ),
        ),
        overlap = YearInReviewOverlap(
            browsedAndBookmarkedWorks = 320,
            browsedAndDownloadedWorks = 180,
            browsedAndFollowedCreators = 40,
        ),
        months = (1..12).map { m ->
            YearInReviewMonth(
                month = m,
                browsing = m * 35,
                actions = YearInReviewActionCounts(m * 10, 0, m * 5, m, 0),
            )
        },
    )
}
