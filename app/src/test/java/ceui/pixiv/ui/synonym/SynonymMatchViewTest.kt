package ceui.pixiv.ui.synonym

import android.content.res.Configuration
import android.provider.Settings as AndroidSettings
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.utils.Settings
import ceui.pixiv.db.synonym.SynonymMatcher
import ceui.pixiv.db.synonym.SynonymTagEntity
import ceui.pixiv.db.synonym.SynonymTargetEntity
import ceui.pixiv.testing.HiltRobolectricTestApplication
import ceui.pixiv.testing.HiltTestHostActivity
import ceui.pixiv.ui.navigation.TemplateRoute
import com.tencent.mmkv.MMKV
import java.util.Locale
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [28, 35],
    application = HiltRobolectricTestApplication::class,
    shadows = [SynonymMatchViewTest.MemoryMMKV::class],
    instrumentedPackages = ["com.tencent.mmkv"],
)
class SynonymMatchViewTest {

    private lateinit var host: HiltTestHostActivity

    @Before
    fun setUp() {
        MemoryMMKV.values.clear()
        val app = RuntimeEnvironment.getApplication()
        Shaft.sSettings = Settings()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        AndroidSettings.Global.putFloat(
            app.contentResolver,
            AndroidSettings.Global.ANIMATOR_DURATION_SCALE,
            0f,
        )
        host = Robolectric.buildActivity(HiltTestHostActivity::class.java).setup().get()
        host.setTheme(R.style.AppTheme)
    }

    @Test
    fun `defaults to collapsed lazily, persists toggle state, and restores on new instances`() {
        val first = SynonymMatchView(host)
        first.renderResults(sampleMatched(), unmatchedCount = 42)

        assertEquals(View.VISIBLE, first.visibility)
        val firstContent = requireNotNull(first.contentContainer)
        assertEquals(View.GONE, firstContent.visibility)
        assertEquals("Collapsed view must lazily skip building chips", 0, firstContent.childCount)
        assertEquals(0f, requireNotNull(first.chevronView).rotation)

        // 点击标题行展开：延迟构建内容区并落盘记住展开态
        assertTrue(requireNotNull(first.toggleRow).performClick())
        assertEquals(View.VISIBLE, firstContent.visibility)
        assertTrue(firstContent.childCount > 0)
        assertEquals(90f, requireNotNull(first.chevronView).rotation)
        assertEquals(true, MemoryMMKV.values[SynonymMatchView.KEY_MATCH_EXPANDED])

        // 新详情页实例打开时直接沿用上次的展开态
        val second = SynonymMatchView(host)
        second.renderResults(sampleMatched(), unmatchedCount = 10)
        val secondContent = requireNotNull(second.contentContainer)
        assertEquals(View.VISIBLE, secondContent.visibility)
        assertTrue(secondContent.childCount > 0)
        assertEquals(90f, requireNotNull(second.chevronView).rotation)

        // 再次点击收起并落盘记住折叠态
        assertTrue(requireNotNull(second.toggleRow).performClick())
        assertEquals(View.GONE, secondContent.visibility)
        assertEquals(0f, requireNotNull(second.chevronView).rotation)
        assertEquals(false, MemoryMMKV.values[SynonymMatchView.KEY_MATCH_EXPANDED])

        // 第三个实例打开时恢复折叠态
        val third = SynonymMatchView(host)
        third.renderResults(sampleMatched(), unmatchedCount = 10)
        val thirdContent = requireNotNull(third.contentContainer)
        assertEquals(View.GONE, thirdContent.visibility)
        assertEquals(0, thirdContent.childCount)
    }

    @Test
    fun `preloaded view syncs remembered state when host lifecycle transitions to RESUMED`() {
        val owner = FakeLifecycleOwner().apply { moveTo(Lifecycle.State.STARTED) }
        val container = FrameLayout(host).apply {
            setViewTreeLifecycleOwner(owner)
        }
        host.setContentView(container)

        val preloaded = SynonymMatchView(host)
        container.addView(preloaded)
        preloaded.renderResults(sampleMatched(), unmatchedCount = 5)
        assertEquals(View.GONE, requireNotNull(preloaded.contentContainer).visibility)
        assertEquals(0, requireNotNull(preloaded.contentContainer).childCount)

        // 模拟用户在当前页点开，持久化为展开态后横滑到已预加载的相邻页
        val active = SynonymMatchView(host)
        active.renderResults(sampleMatched(), unmatchedCount = 5)
        assertTrue(requireNotNull(active.toggleRow).performClick())
        assertEquals(true, MemoryMMKV.values[SynonymMatchView.KEY_MATCH_EXPANDED])

        owner.moveTo(Lifecycle.State.RESUMED)
        assertEquals(View.VISIBLE, requireNotNull(preloaded.contentContainer).visibility)
        assertTrue(requireNotNull(preloaded.contentContainer).childCount > 0)
        assertEquals(90f, requireNotNull(preloaded.chevronView).rotation)

        // 反向同步：切回 STARTED、在别页收起、再次 RESUMED 时同步收起
        owner.moveTo(Lifecycle.State.STARTED)
        assertTrue(requireNotNull(active.toggleRow).performClick())
        assertEquals(false, MemoryMMKV.values[SynonymMatchView.KEY_MATCH_EXPANDED])

        owner.moveTo(Lifecycle.State.RESUMED)
        assertEquals(View.GONE, requireNotNull(preloaded.contentContainer).visibility)
        assertEquals(0f, requireNotNull(preloaded.chevronView).rotation)
    }

    @Test
    fun `manage dictionary button opens dict page without toggling collapse state`() {
        val view = SynonymMatchView(host)
        view.renderResults(sampleMatched(), unmatchedCount = 3)
        assertEquals(View.GONE, requireNotNull(view.contentContainer).visibility)

        assertTrue(requireNotNull(view.manageButton).performClick())
        val intent = shadowOf(host).nextStartedActivity
        assertNotNull(intent)
        assertEquals(TemplateActivity::class.java.name, intent.component?.className)
        assertEquals(TemplateRoute.SYNONYM_DICT.key, intent.getStringExtra(TemplateActivity.EXTRA_FRAGMENT))
        assertEquals(View.GONE, requireNotNull(view.contentContainer).visibility)
        assertNull(MemoryMMKV.values[SynonymMatchView.KEY_MATCH_EXPANDED])
    }

    @Test
    fun `detaching mid-collapse animation snaps content and chevron to final collapsed state`() {
        val app = RuntimeEnvironment.getApplication()
        AndroidSettings.Global.putFloat(
            app.contentResolver,
            AndroidSettings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        val container = FrameLayout(host)
        host.setContentView(container)

        val view = SynonymMatchView(host)
        container.addView(view)
        view.renderResults(sampleMatched(), unmatchedCount = 4)

        // 先展开，再触发带动画收起：收起动画尚未结束前 contentContainer 仍为 VISIBLE
        assertTrue(requireNotNull(view.toggleRow).performClick())
        val content = requireNotNull(view.contentContainer)
        val chevron = requireNotNull(view.chevronView)
        assertEquals(View.VISIBLE, content.visibility)

        assertTrue(requireNotNull(view.toggleRow).performClick())
        // 模拟收起动画进行到一半时被 RecyclerView 滚出视野 detach
        container.removeView(view)

        assertEquals(View.GONE, content.visibility)
        assertEquals(1f, content.alpha)
        assertEquals(0f, content.translationY)
        assertEquals(0f, chevron.rotation)
    }

    @Test
    fun `steady-state remeasure does not re-request layout on header text views`() {
        val widthPx = (360 * host.resources.displayMetrics.density).toInt()
        val view = SynonymMatchView(host)
        view.renderResults(sampleMatched(), unmatchedCount = 4)

        val wSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        // 首轮 measure + layout 完成初始化约束并清除 PFLAG_FORCE_LAYOUT
        view.measure(wSpec, hSpec)
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)

        val toggle = requireNotNull(view.toggleRow) as ViewGroup
        val title = toggle.getChildAt(0) as TextView
        val manage = requireNotNull(view.manageButton)
        assertFalse(title.isLayoutRequested)
        assertFalse(manage.isLayoutRequested)

        // 同宽度二次测量不应再调用 setMaxWidth() 触发多余的 requestLayout()
        view.measure(wSpec, hSpec)
        assertFalse("titleView should not requestLayout on steady-state remeasure", title.isLayoutRequested)
        assertFalse("manageButton should not requestLayout on steady-state remeasure", manage.isLayoutRequested)
    }

    @Test
    fun `empty match hides view completely`() {
        val view = SynonymMatchView(host)
        view.renderResults(emptyList(), unmatchedCount = 100)
        assertEquals(View.GONE, view.visibility)
        assertEquals(0, view.childCount)
        assertNull(view.toggleRow)
        assertNull(view.contentContainer)
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `header fits narrow screens across themes, font scales, and all locales without clipping`() {
        val widthPx = (320 * host.resources.displayMetrics.density).toInt()
        for (night in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            for (scale in listOf(1f, 1.3f, 2f)) {
                for (language in listOf("zh", "en", "ja", "ko", "ru", "tr", "id", "zh-TW")) {
                    val config = Configuration(host.resources.configuration).apply {
                        uiMode = Configuration.UI_MODE_TYPE_NORMAL or night
                        fontScale = scale
                        setLocale(Locale.forLanguageTag(language))
                    }
                    val themedCtx = ContextThemeWrapper(host, R.style.AppTheme).apply {
                        applyOverrideConfiguration(config)
                    }
                    val view = SynonymMatchView(themedCtx)
                    view.renderResults(sampleMatched(), unmatchedCount = 12)
                    view.measure(
                        View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    )
                    view.layout(0, 0, view.measuredWidth, view.measuredHeight)

                    val toggle = requireNotNull(view.toggleRow) as ViewGroup
                    val chevron = requireNotNull(view.chevronView)
                    val manage = requireNotNull(view.manageButton)
                    val label = "$language, night=$night, scale=$scale"

                    assertTrue("$label: toggle width <= 0", toggle.width > 0)
                    assertTrue("$label: manage width <= 0", manage.width > 0)
                    assertTrue("$label: toggle overlaps manage", toggle.right <= manage.left)
                    assertTrue(
                        "$label: chevron clipped inside toggle (right=${chevron.right}, toggle=${toggle.width})",
                        chevron.left >= 0 && chevron.right <= toggle.width,
                    )
                    assertTrue(
                        "$label: manage overflows header (right=${manage.right}, parent=${(manage.parent as View).width})",
                        manage.right <= (manage.parent as View).width,
                    )
                    val badge = toggle.descendants.filterIsInstance<TextView>()
                        .first { it.text.toString() == "2" }
                    assertTrue(
                        "$label: badge clipped inside toggle (right=${badge.right}, toggle=${toggle.width})",
                        badge.left >= 0 && badge.right <= toggle.width,
                    )
                    assertFalse("$label: collapsed content should stay hidden", view.contentContainer?.visibility == View.VISIBLE)
                }
            }
        }
    }

    private fun sampleMatched(): List<SynonymMatcher.TargetResult> {
        val t1 = SynonymTargetEntity(id = 1L, name = "初音未来", createdAt = 1L, lastUsedAt = 1L)
        val s1a = SynonymTagEntity(id = 11L, targetId = 1L, name = "初音ミク", remark = "Hatsune Miku", createdAt = 1L)
        val s1b = SynonymTagEntity(id = 12L, targetId = 1L, name = "Miku", remark = null, createdAt = 2L)
        val t2 = SynonymTargetEntity(id = 2L, name = "蔚蓝档案", createdAt = 2L, lastUsedAt = 2L)
        val s2a = SynonymTagEntity(id = 21L, targetId = 2L, name = "ブルーアーカイブ", remark = "Blue Archive", createdAt = 3L)
        return listOf(
            SynonymMatcher.TargetResult(
                target = t1,
                matched = true,
                matchedSynonyms = listOf(SynonymMatcher.MatchItem(s1a, workTagIndex = 0)),
                unmatchedSynonyms = listOf(SynonymMatcher.MatchItem(s1b, workTagIndex = Int.MAX_VALUE)),
            ),
            SynonymMatcher.TargetResult(
                target = t2,
                matched = true,
                matchedSynonyms = listOf(SynonymMatcher.MatchItem(s2a, workTagIndex = 1)),
                unmatchedSynonyms = emptyList(),
            ),
        )
    }

    private class FakeLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        fun moveTo(state: Lifecycle.State) {
            registry.currentState = state
        }
    }

    @Implements(MMKV::class, isInAndroidSdk = false)
    class MemoryMMKV {
        @Implementation
        fun decodeBool(key: String, defaultValue: Boolean): Boolean =
            values[key] as? Boolean ?: defaultValue

        @Implementation
        fun encode(key: String, value: Boolean): Boolean {
            values[key] = value
            return true
        }

        companion object {
            val values = mutableMapOf<String, Any>()

            @JvmStatic
            @Implementation
            fun defaultMMKV(): MMKV = ReflectionHelpers.callConstructor(
                MMKV::class.java,
                ClassParameter.from(Long::class.javaPrimitiveType, 0L),
            )
        }
    }
}
