package ceui.pixiv.ui.library

import android.app.Application
import android.content.res.Configuration
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import android.widget.ImageButton
import androidx.appcompat.widget.ActionMenuView
import androidx.appcompat.widget.Toolbar
import androidx.core.view.children
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.viewModels
import androidx.recyclerview.widget.RecyclerView
import androidx.room.Room
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.databinding.FragmentBookmarkLibraryBinding
import ceui.lisa.utils.DensityUtil
import ceui.lisa.utils.Settings
import ceui.pixiv.db.mirror.BookmarkShelf
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.db.mirror.MirrorRestrict
import ceui.pixiv.feeds.FeedViewModel
import ceui.pixiv.witstudio.theme.dp
import com.google.gson.Gson
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

/**
 * 回归覆盖 #1481：收藏库 / 关注库顶栏分段控件在 360dp 窄屏及含文件夹入口双操作图标时，
 * 各段保持单行完整显示、水平平衡、垂直对齐，且极端超长文案/大字体下正常中段省略而不折行或静默截词。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BookmarkLibraryShelfSwitchLayoutTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var db: AppDatabase
    private lateinit var controller: ActivityController<FragmentActivity>
    private lateinit var activity: FragmentActivity

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val app = RuntimeEnvironment.getApplication()
        Shaft.sSettings = Settings()
        Shaft.sGson = Gson()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries().build()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)
        controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        activity = controller.get()
        activity.setTheme(R.style.AppTheme)
    }

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
        AppDatabase.destroyInstance()
        db.close()
        Dispatchers.resetMain()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `illust shelf switch stays single line and vertically aligned on 360dp toolbar`() {
        val (ui, binding) = installToolbarUi(MirrorContentType.ILLUST)
        try {
            layoutToolbar(binding.toolbar, widthDp = 360)

            assertEquals(0, binding.toolbar.contentInsetStartWithNavigation)
            assertEquals(View.GONE, binding.shelfAll.visibility)
            assertEquals(2, actionMenuView(binding.toolbar).childCount)

            val pub = binding.shelfPublic
            val priv = binding.shelfPrivate
            assertEquals(1, pub.lineCount)
            assertEquals(1, priv.lineCount)
            assertEquals(0, pub.layout.getEllipsisCount(0))
            assertEquals(0, priv.layout.getEllipsisCount(0))
            assertEquals(pub.top, priv.top)
            assertEquals(pub.height, priv.height)
            assertTrue(
                "public=${pub.width}, private=${priv.width}",
                abs(pub.width - priv.width) <= 1,
            )
            assertFitsBetweenNavAndMenu(binding.toolbar, binding.shelfSwitch)
        } finally {
            ui.destroy()
        }
    }

    @Test
    fun `novel shelf switch stays single line and balanced on 360dp toolbar`() {
        val (ui, binding) = installToolbarUi(MirrorContentType.NOVEL)
        try {
            layoutToolbar(binding.toolbar, widthDp = 360)

            val pub = binding.shelfPublic
            val priv = binding.shelfPrivate
            assertEquals(1, pub.lineCount)
            assertEquals(1, priv.lineCount)
            assertEquals(pub.top, priv.top)
            assertEquals(pub.height, priv.height)
            assertTrue(
                "public=${pub.width}, private=${priv.width}",
                abs(pub.width - priv.width) <= 1,
            )
            assertFitsBetweenNavAndMenu(binding.toolbar, binding.shelfSwitch)
        } finally {
            ui.destroy()
        }
    }

    @Test
    fun `following three-tab shelf switch shrinks minimumWidth and stays balanced on 360dp`() {
        val (ui, binding) = installToolbarUi(MirrorContentType.USER)
        try {
            layoutToolbar(binding.toolbar, widthDp = 360)

            val compactMinW = DensityUtil.dp2px(68f)
            val tabs = listOf(binding.shelfAll, binding.shelfPublic, binding.shelfPrivate)
            tabs.forEach { tab ->
                assertEquals(View.VISIBLE, tab.visibility)
                assertEquals(compactMinW, tab.minimumWidth)
                assertEquals(compactMinW, tab.minWidth)
                assertEquals(1, tab.lineCount)
                assertEquals(0, tab.layout.getEllipsisCount(0))
            }
            assertEquals(tabs[0].top, tabs[1].top)
            assertEquals(tabs[0].top, tabs[2].top)
            assertEquals(tabs[0].height, tabs[1].height)
            assertEquals(tabs[0].height, tabs[2].height)
            val maxW = tabs.maxOf { it.width }
            val minW = tabs.minOf { it.width }
            assertTrue("widths=${tabs.map { it.width }}", maxW - minW <= 1)
            assertFitsBetweenNavAndMenu(binding.toolbar, binding.shelfSwitch)
        } finally {
            ui.destroy()
        }
    }

    @Test
    fun `multi-word long labels ellipsize in single line instead of wrapping or silently dropping`() {
        val (ui, binding) = installToolbarUi(
            contentType = MirrorContentType.ILLUST,
            locale = Locale.ENGLISH,
            fontScale = 1.5f,
        )
        try {
            layoutToolbar(binding.toolbar, widthDp = 320)

            val pub = binding.shelfPublic
            val priv = binding.shelfPrivate
            assertEquals("Public Bookmarkes", pub.text.toString())
            assertEquals("Private Bookmarkes", priv.text.toString())
            assertEquals(1, pub.lineCount)
            assertEquals(1, priv.lineCount)
            assertEquals(pub.top, priv.top)
            assertEquals(pub.height, priv.height)
            assertTrue(
                "expected middle ellipsis on overflowing public label (w=${pub.width}, text=${pub.layout.text})",
                pub.layout.getEllipsisCount(0) > 0,
            )
            assertTrue(
                "expected middle ellipsis on overflowing private label (w=${priv.width}, text=${priv.layout.text})",
                priv.layout.getEllipsisCount(0) > 0,
            )
            assertFitsBetweenNavAndMenu(binding.toolbar, binding.shelfSwitch)
        } finally {
            ui.destroy()
        }
    }

    private fun installToolbarUi(
        contentType: MirrorContentType,
        locale: Locale? = null,
        fontScale: Float = 1f,
    ): Pair<BookmarkLibraryUi, FragmentBookmarkLibraryBinding> {
        val shelf = BookmarkShelf(123L, contentType, MirrorRestrict.PUBLIC)
        val host = TestHostFragment()
        activity.supportFragmentManager.beginTransaction().add(android.R.id.content, host).commitNow()
        host.libraryViewModel.bind(shelf)
        val vm = host.libraryViewModel
        val feed = FeedViewModel(BookmarkLibraryFeedSource(vm, contentType), autoLoad = false)

        val baseContext = if (locale != null || fontScale != 1f) {
            val config = Configuration(activity.resources.configuration).apply {
                if (locale != null) setLocale(locale)
                this.fontScale = fontScale
            }
            activity.createConfigurationContext(config)
        } else {
            activity
        }
        val themed = ContextThemeWrapper(baseContext, R.style.AppTheme)
        val binding = FragmentBookmarkLibraryBinding.inflate(LayoutInflater.from(themed))
        activity.findViewById<FrameLayout>(android.R.id.content).addView(binding.root)

        val ui = BookmarkLibraryUi(
            fragment = host,
            binding = binding,
            listView = RecyclerView(themed),
            viewModel = vm,
            feedViewModel = feed,
            contentType = contentType,
            itemCount = { 0 },
        )
        ReflectionHelpers.callInstanceMethod<Unit>(ui, "setUpMenu")
        ReflectionHelpers.callInstanceMethod<Unit>(ui, "setUpShelfSwitch")
        shadowOf(Looper.getMainLooper()).idle()
        return ui to binding
    }

    private fun layoutToolbar(toolbar: Toolbar, widthDp: Int) {
        val widthPx = toolbar.context.dp(widthDp)
        toolbar.measure(
            MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        toolbar.layout(0, 0, toolbar.measuredWidth, toolbar.measuredHeight)
    }

    private fun actionMenuView(toolbar: Toolbar): ActionMenuView =
        toolbar.children.filterIsInstance<ActionMenuView>().single()

    private fun assertFitsBetweenNavAndMenu(toolbar: Toolbar, shelfSwitch: View) {
        val navButton = toolbar.children.filterIsInstance<ImageButton>().first()
        val menuView = actionMenuView(toolbar)
        assertTrue("navButton should have positive width", navButton.width > 0)
        assertTrue("menuView should have positive width", menuView.width > 0)
        assertTrue(
            "shelfSwitch.left=${shelfSwitch.left} overlaps navButton.right=${navButton.right}",
            shelfSwitch.left >= navButton.right,
        )
        assertTrue(
            "shelfSwitch.right=${shelfSwitch.right} overlaps menuView.left=${menuView.left}",
            shelfSwitch.right <= menuView.left,
        )
    }

    class TestHostFragment : Fragment(android.R.layout.simple_list_item_1) {
        val libraryViewModel: BookmarkLibraryViewModel by viewModels()
    }
}
