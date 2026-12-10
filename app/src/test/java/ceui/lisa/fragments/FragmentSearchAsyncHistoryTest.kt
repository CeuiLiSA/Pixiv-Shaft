package ceui.lisa.fragments

import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.room.Room
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.SearchEntity
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.model.ListTrendingtag
import ceui.lisa.utils.Settings
import ceui.pixiv.config.RemoteAppConfigPlanTest
import ceui.pixiv.testing.HiltRobolectricTestApplication
import ceui.pixiv.testing.HiltTestHostActivity
import com.google.gson.Gson
import com.hjq.toast.Toaster
import com.hjq.toast.config.IToastInterceptor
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
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.Executors

/**
 * 验证 [FragmentSearch] 的 `onResume`（`loadHistory` + `bindHotTags`）不再在主线程访问 Room：
 * 用**不开启 `allowMainThreadQueries()`** 的内存数据库，只要主线程触发一次查询，Room 会立刻抛
 * `IllegalStateException: Cannot access database on the main thread`。
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = HiltRobolectricTestApplication::class,
    shadows = [RemoteAppConfigPlanTest.MemoryMMKV::class],
    instrumentedPackages = ["com.tencent.mmkv"],
)
class FragmentSearchAsyncHistoryTest {

    private var prevSettings: Settings? = null
    private var prevContext: Context? = null
    private var prevGson: Gson? = null
    private var prevToastInterceptor: IToastInterceptor? = null
    private var hostController: ActivityController<HiltTestHostActivity>? = null
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        RemoteAppConfigPlanTest.MemoryMMKV.values.clear()
        val app = RuntimeEnvironment.getApplication()
        Toaster.init(app)
        prevToastInterceptor = Toaster.getInterceptor()
        Toaster.setInterceptor { true }
        prevSettings = Shaft.sSettings
        prevContext = Shaft.getContext()
        prevGson = Shaft.sGson
        Shaft.sSettings = Settings()
        Shaft.sGson = Gson()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        IllustNovelFilter.invalidateMutedTags()

        // 刻意不调 allowMainThreadQueries()：强断言主线程零 Room 访问。
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val io = Executors.newSingleThreadExecutor()
        try {
            io.submit {
                db.searchDao().insert(SearchEntity().apply {
                    id = 1
                    keyword = "pinned_tag"
                    searchType = 0
                    isPinned = true
                    searchTime = 100L
                })
                db.searchDao().insert(SearchEntity().apply {
                    id = 2
                    keyword = "recent_tag"
                    searchType = 0
                    isPinned = false
                    searchTime = 200L
                })
            }.get()
        } finally {
            io.shutdown()
        }
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)
    }

    @After
    fun tearDown() {
        hostController?.let {
            it.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
        hostController = null
        RemoteAppConfigPlanTest.MemoryMMKV.values.clear()
        Toaster.setInterceptor(prevToastInterceptor)
        IllustNovelFilter.invalidateMutedTags()
        AppDatabase.destroyInstance()
        db.close()
        Shaft.sSettings = prevSettings
        Shaft.sGson = prevGson
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", prevContext)
    }

    @Test
    fun `loadHistory and bindHotTags query Room off main thread and bind sections on main thread`() {
        val controller = Robolectric.buildActivity(HiltTestHostActivity::class.java).setup()
        hostController = controller
        val host = controller.get()
        host.setTheme(R.style.AppTheme)
        val container = FrameLayout(host).apply { id = View.generateViewId() }
        host.setContentView(container)

        val fragment = FragmentSearch()
        // 跳过 predictSearchType 的剪贴板/MMKV 分支，聚焦验证 onResume 里的 Room 异步读。
        ReflectionHelpers.setField(fragment, "hasSwitchSearchType", true)
        host.supportFragmentManager.beginTransaction()
            .add(container.id, fragment, "search")
            .commitNow()

        val pinnedSection = fragment.requireView().findViewById<View>(R.id.pinned_section)
        val historySection = fragment.requireView().findViewById<View>(R.id.history_section)

        drainMainUntil {
            pinnedSection.visibility == View.VISIBLE && historySection.visibility == View.VISIBLE
        }
        assertEquals(View.VISIBLE, pinnedSection.visibility)
        assertEquals(View.VISIBLE, historySection.visibility)

        // 再验证 bindHotTags() 在冷缓存下同样 off-main 读取屏蔽标签列表并绑定热门标签。
        IllustNovelFilter.invalidateMutedTags()
        val trend = ListTrendingtag.TrendTagsBean().apply {
            tag = "landscape"
            translated_name = "风景"
        }
        ReflectionHelpers.setField(fragment, "hotTagSource", listOf(trend))
        ReflectionHelpers.callInstanceMethod<Void>(fragment, "bindHotTags")

        val hotTags = fragment.requireView().findViewById<ceui.pixiv.widgets.V3TagFlowView>(R.id.hot_tags)
        drainMainUntil { hotTags.childCount > 0 }
        assertTrue("expected hot tags to bind asynchronously", hotTags.childCount > 0)
    }

    private fun drainMainUntil(predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!predicate() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }
}
