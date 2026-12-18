package ceui.pixiv.ui.detail

import android.os.SystemClock
import android.text.Selection
import android.text.Spannable
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import ceui.lisa.R
import ceui.lisa.activities.SearchActivity
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Params
import ceui.lisa.utils.Settings
import ceui.lisa.viewmodel.SearchModel
import ceui.loxia.Series
import ceui.pixiv.api.model.Illust
import ceui.pixiv.ui.search.v3.IllustContentType
import ceui.pixiv.ui.search.v3.SearchFilterV3
import ceui.pixiv.ui.search.v3.SearchFilterV3LegacyBridge
import ceui.pixiv.ui.search.v3.SearchTarget
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ArtworkTitleSearchTest {

    private var originalSettings: Settings? = null

    @Before
    fun setUp() {
        originalSettings = Shaft.sSettings
        Shaft.sSettings = Settings()
    }

    @After
    fun tearDown() {
        Shaft.sSettings = originalSettings
    }

    private fun themedContext(): ContextThemeWrapper =
        ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)

    @Test
    fun `resolver extracts core series title from common manga episode suffixes`() {
        val cases = listOf(
            "明治深宫的塔菲 第3話" to "明治深宫的塔菲",
            "明治深宫的塔菲 第12话" to "明治深宫的塔菲",
            "星海物语 第三话" to "星海物语",
            "星海物语 第2巻" to "星海物语",
            "青春ブタ野郎 #12" to "青春ブタ野郎",
            "青春ブタ野郎 ＃3" to "青春ブタ野郎",
            "青春ブタ野郎 No.5" to "青春ブタ野郎",
            "My Comic Ep.5" to "My Comic",
            "My Comic Vol.2" to "My Comic",
            "My Comic Part 3" to "My Comic",
            "日常漫画 その3" to "日常漫画",
            "日常漫画 其の4" to "日常漫画",
            "日常漫画 (2)" to "日常漫画",
            "日常漫画（３）" to "日常漫画",
            "日常漫画 [4]" to "日常漫画",
            "日常漫画【第3話】" to "日常漫画",
            "日常漫画【完結】" to "日常漫画",
            "日常漫画 ③" to "日常漫画",
            "日常漫画 1/3" to "日常漫画",
            "日常漫画 前編" to "日常漫画",
            "日常漫画 第3話【完結】" to "日常漫画",
            "日常漫画 - 第2话" to "日常漫画",
            "日常漫画　第1話" to "日常漫画",
            "日常漫画第3話" to "日常漫画",
            "ラブストーリー第2話" to "ラブストーリー",
            "日々第4話" to "日々",
            "일상만화第1話" to "일상만화",
        )
        cases.forEach { (raw, expectedCore) ->
            val resolved = TitleSearchQueryResolver.resolve(raw)
            assertNotNull("Expected non-null for $raw", resolved)
            assertEquals("Wrong coreTitle for $raw", expectedCore, resolved!!.coreTitle)
        }
    }

    @Test
    fun `resolver does not falsely strip bare numbers or short titles`() {
        val untouched = listOf(
            "Persona 5",
            "FF14",
            "2026",
            "86",
            "第1話",
            "#1",
            "A #1",
            "星海少女",
            "Re:ゼロから始める異世界生活",
            "Fate/Grand Order",
        )
        untouched.forEach { raw ->
            val resolved = TitleSearchQueryResolver.resolve(raw)
            assertNotNull("Expected non-null for $raw", resolved)
            assertEquals(raw, resolved!!.fullTitle)
            assertNull("Should not strip $raw", resolved.coreTitle)
        }
        assertNull(TitleSearchQueryResolver.resolve(null))
        assertNull(TitleSearchQueryResolver.resolve("   \n\t "))
    }

    @Test
    fun `menu items adapt cleanly for manga with suffix, official series, and regular illust`() {
        val ctx = themedContext()

        val mangaWithSuffix = Illust(
            id = 100L,
            title = "明治深宫的塔菲 第3話",
            type = "manga",
            series = Series(id = 777L, title = "明治深宫物语"),
        )
        val mangaItems = buildTitleSearchMenuItems(ctx, mangaWithSuffix, includeSeriesShortcut = true)
        assertEquals(
            listOf(
                TitleSearchAction.SearchByTitle("明治深宫的塔菲", mangaOnly = true),
                TitleSearchAction.SearchByTitle("明治深宫的塔菲 第3話", mangaOnly = true),
                TitleSearchAction.SearchByTitle("明治深宫的塔菲", mangaOnly = false),
                TitleSearchAction.OpenSeries(777L, "明治深宫物语"),
                TitleSearchAction.CopyTitle("明治深宫的塔菲 第3話"),
            ),
            mangaItems.map { it.action },
        )

        val mangaNoShortcut = buildTitleSearchMenuItems(ctx, mangaWithSuffix, includeSeriesShortcut = false)
        assertFalse(mangaNoShortcut.any { it.action is TitleSearchAction.OpenSeries })

        val plainManga = Illust(id = 101L, title = "星海物语", type = "manga")
        assertEquals(
            listOf(
                TitleSearchAction.SearchByTitle("星海物语", mangaOnly = true),
                TitleSearchAction.SearchByTitle("星海物语", mangaOnly = false),
                TitleSearchAction.CopyTitle("星海物语"),
            ),
            buildTitleSearchMenuItems(ctx, plainManga).map { it.action },
        )

        val plainIllust = Illust(id = 102L, title = "星海少女", type = "illust")
        assertEquals(
            listOf(
                TitleSearchAction.SearchByTitle("星海少女", mangaOnly = false),
                TitleSearchAction.CopyTitle("星海少女"),
            ),
            buildTitleSearchMenuItems(ctx, plainIllust).map { it.action },
        )

        assertTrue(buildTitleSearchMenuItems(ctx, Illust(id = 103L, title = "  ", type = "manga")).isEmpty())
    }

    @Test
    fun `title search intent configures title_and_caption target and optional manga content type`() {
        val ctx = themedContext()

        val mangaIntent = buildTitleSearchIntent(ctx, "明治深宫的塔菲", mangaOnly = true)
        assertEquals(SearchActivity::class.java.name, mangaIntent.component?.className)
        assertEquals("明治深宫的塔菲", mangaIntent.getStringExtra(Params.KEY_WORD))
        assertEquals(0, mangaIntent.getIntExtra(Params.INDEX, -1))
        assertEquals(SearchTarget.TitleAndCaption.apiValue, mangaIntent.getStringExtra(Params.SEARCH_TYPE))
        assertEquals(IllustContentType.Manga.apiValue, mangaIntent.getStringExtra(Params.CONTENT_TYPE))

        val allIntent = buildTitleSearchIntent(ctx, "星海少女", mangaOnly = false)
        assertEquals("星海少女", allIntent.getStringExtra(Params.KEY_WORD))
        assertEquals(SearchTarget.TitleAndCaption.apiValue, allIntent.getStringExtra(Params.SEARCH_TYPE))
        assertNull(allIntent.getStringExtra(Params.CONTENT_TYPE))
    }

    @Test
    fun `selectable title tap helper triggers on click, ignores selection-dismiss tap, and cleans up when disabled`() {
        val ctx = themedContext()
        val tv = TextView(ctx).apply {
            text = "测试漫画 第1話"
            setTextIsSelectable(true)
        }
        var taps = 0
        bindSelectableTitleTap(tv, enabled = true) { taps++ }
        tv.performClick()
        assertEquals(1, taps)

        // Regression: tapping selected text to dismiss selection clears selection on ACTION_UP before
        // performClick(); OnClickListener must also suppress this tap instead of opening the menu.
        val spannable = tv.text as Spannable
        Selection.setSelection(spannable, 0, 4)
        assertTrue(tv.hasSelection())
        val downTime = SystemClock.uptimeMillis() + 500L
        val downEvent = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        val upEvent = MotionEvent.obtain(downTime, downTime + 20L, MotionEvent.ACTION_UP, 10f, 10f, 0)
        try {
            tv.dispatchTouchEvent(downEvent)
            Selection.removeSelection(spannable)
            tv.dispatchTouchEvent(upEvent)
            tv.performClick()
        } finally {
            downEvent.recycle()
            upEvent.recycle()
        }
        assertEquals("Dismissing text selection must not trigger title search menu", 1, taps)

        // Subsequent tap after selection is dismissed triggers normally again (after debounce window)
        ShadowSystemClock.advanceBy(Duration.ofMillis(300))
        val later = SystemClock.uptimeMillis()
        val down2 = MotionEvent.obtain(later, later, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        val up2 = MotionEvent.obtain(later, later + 20L, MotionEvent.ACTION_UP, 10f, 10f, 0)
        try {
            tv.dispatchTouchEvent(down2)
            tv.dispatchTouchEvent(up2)
        } finally {
            down2.recycle()
            up2.recycle()
        }
        assertEquals(2, taps)

        bindSelectableTitleTap(tv, enabled = false) { taps++ }
        tv.performClick()
        assertEquals(2, taps)
    }

    @Test
    fun `search filter bridge preserves user reset across re-install when searchModel already initialized`() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).create().start().resume()
        val activity = controller.get()
        val searchModel = SearchModel().apply {
            isNovel.value = false
            searchType.value = SearchTarget.TitleAndCaption.apiValue
            contentType.value = IllustContentType.Manga.apiValue
        }

        SearchFilterV3LegacyBridge.install(activity, searchModel)
        val vm = SearchFilterV3LegacyBridge.resolveSearchViewModel(activity)

        // User edits filter back to global defaults (partial_match_for_tags + all content types)
        vm.illustFilter.value = SearchFilterV3.fromGlobalDefaults()
        assertEquals(SearchTarget.PartialMatchForTags.apiValue, searchModel.searchType.value)
        assertNull(searchModel.contentType.value)
        // Guard condition used in SearchActivity.initModel(): searchType is non-null, so rotation
        // will not re-apply initial Intent extras onto the surviving SearchModel.
        assertNotNull(searchModel.searchType.value)
    }

    @Test
    fun `legacy search bridge preserves initial title_and_caption and manga contentType without novel clobbering`() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).create().start().resume()
        val activity = controller.get()
        val searchModel = SearchModel().apply {
            isNovel.value = false
            searchType.value = SearchTarget.TitleAndCaption.apiValue
            contentType.value = IllustContentType.Manga.apiValue
        }

        SearchFilterV3LegacyBridge.install(activity, searchModel)
        val vm = SearchFilterV3LegacyBridge.resolveSearchViewModel(activity)

        // Illust tab retains title_and_caption + manga; novelFilter does NOT inherit illust-only target
        assertEquals(SearchTarget.TitleAndCaption, vm.illustFilter.value?.searchTarget)
        assertEquals(IllustContentType.Manga, vm.illustFilter.value?.contentType)
        assertEquals(SearchTarget.PartialMatchForTags, vm.novelFilter.value?.searchTarget)
        assertEquals(SearchTarget.TitleAndCaption.apiValue, searchModel.searchType.value)
        assertEquals(IllustContentType.Manga.apiValue, searchModel.contentType.value)

        // Switching to novel tab applies novelFilter; switching back restores illustFilter
        searchModel.isNovel.value = true
        assertEquals(SearchTarget.PartialMatchForTags.apiValue, searchModel.searchType.value)
        assertNull(searchModel.contentType.value)

        searchModel.isNovel.value = false
        assertEquals(SearchTarget.TitleAndCaption.apiValue, searchModel.searchType.value)
        assertEquals(IllustContentType.Manga.apiValue, searchModel.contentType.value)
    }
}
