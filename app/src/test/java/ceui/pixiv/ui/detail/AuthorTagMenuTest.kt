package ceui.pixiv.ui.detail

import android.app.Dialog
import android.content.res.Configuration
import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewStub
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.descendants
import androidx.appcompat.view.ContextThemeWrapper
import androidx.lifecycle.Lifecycle
import androidx.room.Room
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.database.AppDatabase
import ceui.lisa.databinding.CellNovelTagsBinding
import ceui.lisa.databinding.FragmentIllustBinding
import ceui.lisa.databinding.SectionV3TagsBinding
import ceui.lisa.fragments.FragmentIllust
import ceui.lisa.utils.Params
import ceui.lisa.utils.Settings
import ceui.loxia.Tag
import ceui.loxia.User
import ceui.loxia.Novel
import ceui.pixiv.api.API
import ceui.pixiv.api.Client
import ceui.pixiv.api.PixivWebApi
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.feeds.FeedAdapter
import ceui.pixiv.snapshot.SnapshotManagerFragment
import ceui.pixiv.testing.HiltRobolectricTestApplication
import ceui.pixiv.testing.HiltTestHostActivity
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.novel.NovelTagsFeedItem
import ceui.pixiv.ui.novel.novelTagsRenderer
import ceui.pixiv.ui.synonym.SynonymMatchView
import ceui.pixiv.widgets.V3TagFlowView
import ceui.pixiv.utils.pinnedTagTranslation
import ceui.lisa.utils.LocalRuleDb
import ceui.lisa.utils.PixivOperate
import ceui.lisa.utils.SearchTypeUtil
import java.lang.reflect.Proxy
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

/** Use the real detail renderer and menu; fail on any app/web API call before navigation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = HiltRobolectricTestApplication::class)
class AuthorTagMenuTest {
    private lateinit var host: HiltTestHostActivity
    private lateinit var fragment: ArtworkV3Fragment
    private var db: AppDatabase? = null
    private var oldAppApi: API? = null
    private var oldWebApi: PixivWebApi? = null
    private val requests = mutableListOf<String>()

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        Shaft.sSettings = Settings()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries().build()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)
        oldAppApi = ReflectionHelpers.getField(Client, "_appApi")
        oldWebApi = ReflectionHelpers.getField(Client, "_webApi")
        ReflectionHelpers.setField(Client, "_appApi", rejectRequests(API::class.java))
        ReflectionHelpers.setField(Client, "_webApi", rejectRequests(PixivWebApi::class.java))
        host = Robolectric.buildActivity(HiltTestHostActivity::class.java).setup().get()
        host.setTheme(R.style.AppTheme)
        fragment = ArtworkV3Fragment().apply { arguments = Bundle() }
        // Attach for navigation/resources, but render only the tag section under test.
        host.supportFragmentManager.beginTransaction()
            .add(fragment, "detail")
            .setMaxLifecycle(fragment, Lifecycle.State.CREATED)
            .commitNow()
    }

    @After
    fun tearDown() {
        ShadowDialog.getLatestDialog()?.dismiss()
        ReflectionHelpers.setField(Client, "_appApi", oldAppApi)
        ReflectionHelpers.setField(Client, "_webApi", oldWebApi)
        AppDatabase.destroyInstance()
        db?.close()
    }

    @Test
    fun `binding rebinding opening and dismissing menus make zero requests`() {
        val adapter = FeedAdapter(listOf(fragment.tagsRenderer()))
        adapter.submitList(listOf(ArtworkTagsItem(work("illust"))))
        val cell = adapter.createViewHolder(FrameLayout(host), 0)
        repeat(3) {
            adapter.bindViewHolder(cell, 0)
            val flow = (cell.binding as SectionV3TagsBinding).tagsFlow
            val dialog = openMenu(flow)
            assertNotNull(authorAction(dialog))
            assertNull(shadowOf(host).nextStartedActivity)
            dialog.dismiss()
        }
        idle()
        assertTrue(requests.isEmpty())
        assertNull(shadowOf(host).nextStartedActivity)
    }

    @Test
    fun `only selecting the author action navigates with original tag long uid and correct category`() {
        for ((type, route) in listOf(
            "illust" to TemplateRoute.USER_ILLUSTS_BY_TAG,
            "ugoira" to TemplateRoute.USER_ILLUSTS_BY_TAG,
            "manga" to TemplateRoute.USER_MANGA_BY_TAG,
        )) {
            val dialog = openMenu(render(work(type)))
            assertNull(shadowOf(host).nextStartedActivity)
            assertTrue(authorAction(dialog)!!.performClick())
            val intent = shadowOf(host).nextStartedActivity
            assertEquals(TemplateActivity::class.java.name, intent.component!!.className)
            assertEquals(3_000_000_001L, intent.getLongExtra(Params.USER_ID, 0L))
            assertEquals("初音 ミク", intent.getStringExtra(Params.KEY_WORD))
            assertEquals(route.key, intent.getStringExtra(TemplateActivity.EXTRA_FRAGMENT))
            assertFalse(dialog.isShowing)
            assertTrue(requests.isEmpty())
        }
    }

    @Test
    fun `missing authors and non-detail tag rows do not offer author search`() {
        for (user in listOf(null, User(id = 0L))) {
            val dialog = openMenu(render(work("illust").copy(user = user)))
            assertNull(authorAction(dialog))
            dialog.dismiss()
        }
        val flow = V3TagFlowView(host).apply { setTagNames(listOf("初音 ミク")) }
        assertNull(authorAction(openMenu(flow)))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `search and novel feed menus include full tag actions and persist pin translation`() {
        com.hjq.toast.Toaster.init(RuntimeEnvironment.getApplication())
        val flow = V3TagFlowView(host).apply {
            searchIndex = 1
            showTranslation = false
            setTags(listOf(Tag(name = "menu-1146", translated_name = "官方译名")))
        }
        assertFalse((flow.getChildAt(0) as TextView).text.contains("官方译名"))
        var dialog = openMenu(flow)
        for (label in listOf(R.string.v3_tag_menu_copy_original, R.string.v3_tag_menu_copy_translation,
            R.string.string_translate_caption, R.string.v3_tag_menu_mute, R.string.string_442)) {
            assertNotNull(menuAction(dialog, label))
        }
        assertNull(authorAction(dialog))
        menuAction(dialog, R.string.string_442)!!.performClick()
        awaitCondition {
            PixivOperate.getSearchHistory("menu-1146", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD)?.isPinned == true
        }
        val pinned = PixivOperate.getSearchHistory("menu-1146", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD)
        assertTrue(pinned.isPinned)
        assertEquals("官方译名", pinnedTagTranslation(pinned.previewIllustsJson))
        dialog = openMenu(flow)
        assertNotNull(menuAction(dialog, R.string.string_443))
        menuAction(dialog, R.string.string_443)!!.performClick()
        awaitCondition {
            PixivOperate.getSearchHistory("menu-1146", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD)?.isPinned == false
        }
        assertFalse(PixivOperate.getSearchHistory("menu-1146", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD).isPinned)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `detail tag pin commits even when fragment view is absent`() {
        com.hjq.toast.Toaster.init(RuntimeEnvironment.getApplication())
        val flow = render(work("illust"))
        val dialog = openMenu(flow)
        assertNotNull(menuAction(dialog, R.string.string_442))
        assertTrue(menuAction(dialog, R.string.string_442)!!.performClick())
        awaitCondition {
            PixivOperate.getSearchHistory("初音 ミク", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD)?.isPinned == true
        }
        assertTrue(PixivOperate.getSearchHistory("初音 ミク", SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD).isPinned)
    }

    @Test
    fun `tag menu skips showing when host finishes during db lookup and cancels superseded lookup`() {
        val flow = V3TagFlowView(host).apply {
            setTagNames(listOf("tag-a", "tag-b"))
        }
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        LocalRuleDb.submit {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            flow.showTagActionMenu("tag-a", null)
            flow.showTagActionMenu("tag-b", null)
        } finally {
            release.countDown()
        }

        val shown = awaitShowingDialog()
        val titles = (shown.window!!.decorView as ViewGroup).descendants
            .filterIsInstance<TextView>()
            .map { it.text.toString() }
            .toList()
        assertTrue("expected latest tag menu 'tag-b', got $titles", titles.any { it.contains("tag-b") })
        assertFalse("superseded menu 'tag-a' must not win", titles.any { it.contains("tag-a") })
        shown.dismiss()

        val finishStarted = CountDownLatch(1)
        val finishRelease = CountDownLatch(1)
        LocalRuleDb.submit {
            finishStarted.countDown()
            finishRelease.await(5, TimeUnit.SECONDS)
        }
        try {
            assertTrue(finishStarted.await(5, TimeUnit.SECONDS))
            flow.showTagActionMenu("tag-a", null)
            host.finish()
        } finally {
            finishRelease.countDown()
        }

        val drained = CountDownLatch(1)
        LocalRuleDb.submit { drained.countDown() }
        assertTrue(drained.await(5, TimeUnit.SECONDS))
        idle()
        val latest = ShadowDialog.getLatestDialog()
        assertTrue(latest == null || !latest.isShowing)
    }

    @Test
    fun `discovery translation uses preference while original text follows palette`() {
        Shaft.sSettings.tagTranslationColorIndex = 5
        val flow = V3TagFlowView(host).apply {
            setTags(listOf(Tag(name = "original-1146", translated_name = "官方译文")))
        }
        val label = flow.getChildAt(0) as TextView
        val text = label.text as android.text.Spanned
        val span = text.getSpans(0, text.length, android.text.style.ForegroundColorSpan::class.java).single()
        val palette = ceui.pixiv.witstudio.theme.V3Palette.from(host)
        assertEquals(palette.textTag, label.currentTextColor)
        assertEquals(ceui.pixiv.widgets.resolveTagTranslationColor(palette), span.foregroundColor)
        assertEquals("官方译文", text.subSequence(text.getSpanStart(span), text.getSpanEnd(span)).toString().trim())
        Shaft.sSettings.setTagTranslationColorFollowTheme()
        flow.setTags(listOf(Tag(name = "original-1146", translated_name = "官方译文")))
        val refreshed = flow.getChildAt(0) as TextView
        val refreshedText = refreshed.text as android.text.Spanned
        assertEquals(refreshed.currentTextColor, refreshedText.getSpans(0, refreshedText.length,
            android.text.style.ForegroundColorSpan::class.java).single().foregroundColor)
    }

    private fun menuAction(dialog: Dialog, label: Int): View? =
        (dialog.window!!.decorView as ViewGroup).descendants.filterIsInstance<TextView>()
            .firstOrNull { it.text.toString() == host.getString(label) }
            ?.clickableRow()

    @Test
    fun `independent translation colors stay readable on the host theme`() {
        val failures = mutableListOf<String>()
        for (dark in listOf(false, true)) {
            for (theme in ceui.pixiv.ui.settings.ThemeColorCatalog.entries) {
                val palette = ceui.pixiv.witstudio.theme.V3Palette(android.graphics.Color.parseColor(theme.hex), dark)
                val background = androidx.core.graphics.ColorUtils.compositeColors(palette.alpha08,
                    if (dark) 0xFF2A2A2A.toInt() else 0xFFFFFFFF.toInt())
                for (translationIndex in ceui.pixiv.ui.settings.ThemeColorCatalog.entries.indices) {
                    Shaft.sSettings.tagTranslationColorIndex = translationIndex
                    val color = ceui.pixiv.widgets.resolveTagTranslationColor(palette)
                    val contrast = androidx.core.graphics.ColorUtils.calculateContrast(color, background)
                    if (contrast < 4.5) failures += "${theme.hex}, dark=$dark, translation=$translationIndex: $contrast"
                }
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun `snapshot tags preserve their copy-only long press`() {
        fragment.requireArguments().putString(SnapshotManagerFragment.ARG_SNAPSHOT_ID, "local")
        val flow = render(work("illust"))
        assertNull(flow.onViewAuthorWorks)
        assertNotNull(flow.onTagLongClick)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `legacy detail menu also defers navigation and uses the current work type`() {
        val legacy = FragmentIllust().apply { arguments = Bundle() }
        host.supportFragmentManager.beginTransaction().add(legacy, "legacy")
            .setMaxLifecycle(legacy, Lifecycle.State.CREATED).commitNow()
        val binding = FragmentIllustBinding.inflate(LayoutInflater.from(host))
        ReflectionHelpers.setField(legacy, "baseBind", binding)
        // 信息区（标签 / 同义词）是 ViewStub，生产路径由 setupInfoSection 先 inflate 再 setupTags。
        binding.root.findViewById<ViewStub>(R.id.second_linear_stub).inflate()
        val synonymMatch = binding.root.findViewById<SynonymMatchView>(R.id.synonym_match)
        val illustTag = binding.root.findViewById<V3TagFlowView>(R.id.illust_tag)
        var initialMatchGeneration: Int? = null
        for ((type, route) in listOf(
            "illust" to TemplateRoute.USER_ILLUSTS_BY_TAG,
            "manga" to TemplateRoute.USER_MANGA_BY_TAG,
        )) {
            ReflectionHelpers.callInstanceMethod<Void>(legacy, "setupTags",
                ReflectionHelpers.ClassParameter.from(Illust::class.java, work(type)))
            // 收藏状态 / 作品类型回流不该重新匹配同一批标签，重绘会丢失同义词展开状态。
            val matchGeneration = ReflectionHelpers.getField<Int>(synonymMatch, "renderSeq")
            if (initialMatchGeneration == null) initialMatchGeneration = matchGeneration
            else assertEquals(initialMatchGeneration, matchGeneration)
            assertTrue(illustTag.getChildAt(0).performLongClick())
            val dialog = awaitShowingDialog()
            assertTrue(requests.isEmpty())
            assertNull(shadowOf(host).nextStartedActivity)
            assertTrue(authorAction(dialog)!!.performClick())
            val intent = shadowOf(host).nextStartedActivity
            assertEquals(route.key, intent.getStringExtra(TemplateActivity.EXTRA_FRAGMENT))
            assertEquals(3_000_000_001L, intent.getLongExtra(Params.USER_ID, 0L))
            assertEquals("初音 ミク", intent.getStringExtra(Params.KEY_WORD))
        }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `novel menu reads the current pooled author without fetching detail`() {
        val novel = Novel(id = 1102L, tags = work("illust").tags)
        val adapter = FeedAdapter(listOf(novelTagsRenderer(host)))
        adapter.submitList(listOf(NovelTagsFeedItem(novel.id)))
        val cell = adapter.createViewHolder(FrameLayout(host), 0)
        adapter.bindViewHolder(cell, 0)
        for (userId in listOf(3_000_000_001L, 3_000_000_002L)) {
            ObjectPool.update(novel.copy(user = User(id = userId)))
            val dialog = openMenu((cell.binding as CellNovelTagsBinding).tagsFlow)
            assertNull(shadowOf(host).nextStartedActivity)
            assertTrue(authorAction(dialog)!!.performClick())
            val intent = shadowOf(host).nextStartedActivity
            assertEquals(TemplateRoute.USER_NOVELS_BY_TAG.key,
                intent.getStringExtra(TemplateActivity.EXTRA_FRAGMENT))
            assertEquals(userId, intent.getLongExtra(Params.USER_ID, 0L))
            assertEquals("初音 ミク", intent.getStringExtra(Params.KEY_WORD))
        }
        adapter.onViewRecycled(cell)
        assertTrue(requests.isEmpty())
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `author menu label fits narrow screens in both themes with larger fonts and long tags`() {
        for (night in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            for (scale in listOf(1f, 1.3f, 2f)) {
                for (language in listOf("zh", "en", "ja", "ko", "ru", "tr", "id", "zh-TW")) {
                    val config = Configuration(host.resources.configuration).apply {
                        uiMode = Configuration.UI_MODE_TYPE_NORMAL or night
                        fontScale = scale
                        setLocale(Locale.forLanguageTag(language))
                    }
                    val context = ContextThemeWrapper(host, R.style.AppTheme).apply {
                        applyOverrideConfiguration(config)
                    }
                    val flow = V3TagFlowView(context).apply {
                        onViewAuthorWorks = {}
                        setTagNames(listOf("初音ミクと巡音ルカの長いタグ ".repeat(3)))
                    }
                    val dialog = openMenu(flow)
                    val text = (dialog.window!!.decorView as ViewGroup).descendants
                        .filterIsInstance<TextView>().first {
                            it.text == context.getString(R.string.tag_menu_author_works)
                        }
                    val row = text.clickableRow()!!
                    assertTrue("$language, night=$night, scale=$scale: row outside menu",
                        row.left >= 0 && row.right <= (row.parent as View).width)
                    assertTrue("$language, night=$night, scale=$scale: text clipped",
                        text.layout.height <= text.height - text.paddingTop - text.paddingBottom)
                    assertTrue(row.performClick())
                    assertFalse(dialog.isShowing)
                }
            }
        }
        assertTrue(requests.isEmpty())
    }

    private fun render(work: Illust): V3TagFlowView {
        val adapter = FeedAdapter(listOf(fragment.tagsRenderer()))
        adapter.submitList(listOf(ArtworkTagsItem(work)))
        val cell = adapter.createViewHolder(FrameLayout(host), 0)
        adapter.bindViewHolder(cell, 0)
        return (cell.binding as SectionV3TagsBinding).tagsFlow
    }

    private fun openMenu(flow: V3TagFlowView): Dialog {
        assertTrue(flow.getChildAt(0).performLongClick())
        val dialog = awaitShowingDialog()
        assertTrue(requests.isEmpty())
        return dialog
    }

    private fun awaitShowingDialog(): Dialog {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            idle()
            val dialog = ShadowDialog.getLatestDialog()
            if (dialog != null && dialog.isShowing) return dialog
            Thread.sleep(10)
        }
        idle()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("menu dialog did not appear", dialog)
        return dialog!!
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition() && System.currentTimeMillis() < deadline) {
            idle()
            Thread.sleep(10)
        }
        idle()
    }

    /** 菜单行是文字的最近可点击祖先；文字与行之间可能隔着副标题列，不能写死 `parent`。 */
    private fun View.clickableRow(): View? =
        generateSequence(this) { it.parent as? View }.firstOrNull { it.isClickable }

    private fun authorAction(dialog: Dialog): View? =
        (dialog.window!!.decorView as ViewGroup).descendants
            .filterIsInstance<TextView>()
            .firstOrNull { it.text == host.getString(R.string.tag_menu_author_works) }
            ?.clickableRow()

    private fun work(type: String) = Illust(
        id = 1102L, type = type, user = User(id = 3_000_000_001L),
        tags = listOf(Tag(name = "初音 ミク", translated_name = "Hatsune Miku")),
    )

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun <T : Any> rejectRequests(api: Class<T>): T = requireNotNull(api.cast(
        Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { _, method, _ ->
            requests += method.name
            error("Unexpected API request from detail tags: ${method.name}")
        }
    ))
}
