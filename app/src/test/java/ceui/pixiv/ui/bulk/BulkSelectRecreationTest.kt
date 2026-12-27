package ceui.pixiv.ui.bulk

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.core.GlideConfiguration
import ceui.lisa.database.DownloadedIllustSummary
import ceui.loxia.Novel
import ceui.pixiv.api.model.Illust
import ceui.pixiv.ui.common.DownloadedMarkerStore
import com.bumptech.glide.Glide
import com.bumptech.glide.Registry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.text.NumberFormat
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "en",
    shadows = [BulkSelectRecreationTest.NoNetworkGlideModule::class])
class BulkSelectRecreationTest {
    private lateinit var controller: ActivityController<HostActivity>

    @Before
    fun setUp() {
        controller = Robolectric.buildActivity(HostActivity::class.java).setup()
    }

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
        Glide.tearDown()
    }

    @Test
    fun `illustration selection survives repeated activity recreation`() {
        val key = IllustBulkSelectHandoff.put(listOf(Illust(id = 1L), Illust(id = 2L)))
        show(BulkSelectV3Fragment.newInstance(key))
        row(0).itemView.performClick()

        repeat(2) {
            controller.recreate()
            awaitItems()
            assertEquals(2, list().adapter!!.itemCount)
            assertEquals(View.VISIBLE, row(0).itemView.findViewById<View>(R.id.checkBadge).visibility)
            assertEquals(View.GONE, row(1).itemView.findViewById<View>(R.id.checkBadge).visibility)
        }
    }

    @Test
    fun `illustration bulk select shows downloaded badges and refreshes on store updates`() {
        var pages = listOf(
            pageRow(id = 1L, page = 0),
            pageRow(id = 2L, page = 0),
        )
        var invalidateCallback: (() -> Unit)? = null
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = DownloadedMarkerStore(
                loadIndexedPages = { pages },
                loadLegacyIllustIds = { emptyList() },
                registerObserver = { cb -> invalidateCallback = cb },
                coalesceDelayMs = 0L,
                scope = storeScope,
            )
            val key = IllustBulkSelectHandoff.put(
                listOf(
                    Illust(id = 1L, page_count = 1),
                    Illust(id = 2L, page_count = 3),
                    Illust(id = 3L, page_count = 2),
                ),
            )
            val fragment = BulkSelectV3Fragment.newInstance(key).apply {
                downloadedMarkerStoreOverride = store
            }
            show(fragment)

            val activity = controller.get()
            val downloadedLabel = activity.getString(R.string.illust_badge_downloaded)
            val partialLabel = activity.getString(R.string.illust_badge_partially_downloaded)

            val badge0 = row(0).itemView.findViewById<TextView>(R.id.downloadedBadge)
            val badge1 = row(1).itemView.findViewById<TextView>(R.id.downloadedBadge)
            val badge2 = row(2).itemView.findViewById<TextView>(R.id.downloadedBadge)
            assertEquals(View.VISIBLE, badge0.visibility)
            assertEquals(downloadedLabel, badge0.text.toString())
            assertEquals(View.VISIBLE, badge1.visibility)
            assertEquals(partialLabel, badge1.text.toString())
            assertEquals(View.GONE, badge2.visibility)

            // 选中已下载作品后，选中态与已下载角标共存
            row(0).itemView.performClick()
            assertEquals(View.VISIBLE, row(0).itemView.findViewById<View>(R.id.checkBadge).visibility)
            assertEquals(View.VISIBLE, row(0).itemView.findViewById<TextView>(R.id.downloadedBadge).visibility)

            // 后台下载完成并触发数据库表失效：2 号从部分下载变为已下载，3 号从未下载变为部分下载，且保留既有勾选
            pages = listOf(
                pageRow(id = 1L, page = 0),
                pageRow(id = 2L, page = 0),
                pageRow(id = 2L, page = 1),
                pageRow(id = 2L, page = 2),
                pageRow(id = 3L, page = 0),
            )
            checkNotNull(invalidateCallback).invoke()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(View.VISIBLE, row(0).itemView.findViewById<View>(R.id.checkBadge).visibility)
            assertEquals(View.VISIBLE, row(0).itemView.findViewById<TextView>(R.id.downloadedBadge).visibility)
            assertEquals(downloadedLabel, row(0).itemView.findViewById<TextView>(R.id.downloadedBadge).text.toString())
            assertEquals(View.VISIBLE, row(1).itemView.findViewById<TextView>(R.id.downloadedBadge).visibility)
            assertEquals(downloadedLabel, row(1).itemView.findViewById<TextView>(R.id.downloadedBadge).text.toString())
            assertEquals(View.VISIBLE, row(2).itemView.findViewById<TextView>(R.id.downloadedBadge).visibility)
            assertEquals(partialLabel, row(2).itemView.findViewById<TextView>(R.id.downloadedBadge).text.toString())
        } finally {
            storeScope.cancel()
        }
    }

    private fun pageRow(id: Long, page: Int) = DownloadedIllustSummary().apply {
        illustId = id
        this.page = page
    }

    @Test
    fun `novel selection survives repeated activity recreation`() {
        val key = NovelBulkSelectHandoff.put(listOf(Novel(id = 1L), Novel(id = 2L)))
        show(NovelBulkSelectV3Fragment.newInstance(key))
        row(0).itemView.performClick()

        repeat(2) {
            controller.recreate()
            awaitItems()
            assertEquals(2, list().adapter!!.itemCount)
            assertTrue(row(0).itemView.isSelected)
            assertFalse(row(1).itemView.isSelected)
        }
    }

    @Test
    fun `novel locale change rebuilds metadata and preserves selection`() {
        val key = NovelBulkSelectHandoff.put(listOf(
            Novel(id = 1L, text_length = 12345, is_bookmarked = true),
            Novel(id = 2L, text_length = 6789),
        ))
        show(NovelBulkSelectV3Fragment.newInstance(key))
        row(0).itemView.performClick()
        val oldMeta = row(0).itemView.findViewById<TextView>(R.id.meta).text.toString()

        val configuration = Configuration(controller.get().resources.configuration).apply {
            setLocale(Locale.JAPANESE)
        }
        controller.configurationChange(configuration)
        awaitItems()

        val activity = controller.get()
        val words = activity.getString(
            R.string.v3_novel_word_count, NumberFormat.getIntegerInstance(Locale.JAPANESE).format(12345),
        )
        val expected = activity.getString(R.string.bulk_select_novel_meta_bookmarked, words)
        val restored = row(0).itemView
        assertTrue("The locale change must use different resources", expected != oldMeta)
        assertEquals(expected, restored.findViewById<TextView>(R.id.meta).text.toString())
        assertTrue(restored.isSelected)
        assertFalse(row(1).itemView.isSelected)
        assertEquals(2, list().adapter!!.itemCount)
    }

    private fun show(fragment: Fragment) {
        controller.get().supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment, "bulk").commitNow()
        awaitItems()
    }

    private fun list(): RecyclerView {
        val view = controller.get().supportFragmentManager.findFragmentByTag("bulk")!!.requireView()
        return view.findViewById<RecyclerView>(R.id.list) ?: view.findViewById(R.id.grid)
    }

    private fun awaitItems() {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (list().adapter!!.itemCount == 0 && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Bulk preparation did not complete", list().adapter!!.itemCount > 0)
    }

    private fun row(position: Int): RecyclerView.ViewHolder {
        val list = list()
        list.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
        )
        list.layout(0, 0, 1080, 1920)
        shadowOf(Looper.getMainLooper()).idle()
        return requireNotNull(list.findViewHolderForAdapterPosition(position))
    }

    class HostActivity : FragmentActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.AppTheme)
            super.onCreate(savedInstanceState)
            setContentView(FrameLayout(this))
        }
    }

    // Exercise real row binding without initializing Shaft's application-wide network client.
    @Implements(GlideConfiguration::class, isInAndroidSdk = false)
    class NoNetworkGlideModule {
        @Implementation
        fun registerComponents(context: Context, glide: Glide, registry: Registry) = Unit
    }
}
