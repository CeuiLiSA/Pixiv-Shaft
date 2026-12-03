package ceui.pixiv.ui.yearreview

import android.view.View
import android.widget.FrameLayout
import androidx.appcompat.view.ContextThemeWrapper
import ceui.lisa.R
import ceui.pixiv.shaftapi.YearInReviewActionCounts
import ceui.pixiv.shaftapi.YearInReviewActions
import ceui.pixiv.shaftapi.YearInReviewArtist
import ceui.pixiv.shaftapi.YearInReviewBrowsing
import ceui.pixiv.shaftapi.YearInReviewItem
import ceui.pixiv.shaftapi.YearInReviewMonth
import ceui.pixiv.shaftapi.YearInReviewOverlap
import ceui.pixiv.shaftapi.YearInReviewPeriod
import ceui.pixiv.shaftapi.YearInReviewPreferences
import ceui.pixiv.shaftapi.YearInReviewReport
import ceui.pixiv.shaftapi.YearInReviewSource
import ceui.pixiv.shaftapi.YearInReviewSources
import ceui.pixiv.shaftapi.YearInReviewTag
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
