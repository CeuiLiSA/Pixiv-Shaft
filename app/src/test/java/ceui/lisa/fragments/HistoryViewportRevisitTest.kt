package ceui.lisa.fragments

import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.room.Room
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.databinding.CellHistoryIllustV3Binding
import ceui.lisa.databinding.CellHistoryNovelV3Binding
import ceui.lisa.helper.StaggeredManager
import ceui.lisa.utils.Settings
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.auth.HistoryV2Credentials
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.feeds.FeedAdapter
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.FeedViewModel
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.ui.history.HistorySync
import ceui.pixiv.ui.history.HistoryV2Origin
import ceui.pixiv.ui.history.HistoryV2Transport
import com.google.gson.Gson
import dagger.Lazy
import java.text.SimpleDateFormat
import java.util.Locale
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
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
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HistoryViewportRevisitTest.TestApplication::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HistoryViewportRevisitTest {
    class TestApplication : Shaft() {
        override fun onCreate() = Unit
    }

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private lateinit var db: AppDatabase
    private lateinit var history: BrowseHistory
    private lateinit var sync: HistorySync
    private lateinit var settings: Settings
    private var activityController: ActivityController<FragmentActivity>? = null

    @Before
    fun setUp() {
        app.setTheme(R.style.AppTheme)
        settings = Settings().apply {
            isSaveViewHistory = true
            isCloudHistorySync = false
            isCloudHistoryConsentShown = false
        }
        Shaft.sSettings = settings
        Shaft.sGson = Gson()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dbLazy = Lazy { db }
        val settingsProvider = SettingsProvider { settings }
        lateinit var historySync: HistorySync
        history = BrowseHistory(
            dbLazy,
            settingsProvider,
            Lazy { historySync },
            { 0L },
            emptyFlow(),
        )
        val origin = HistoryV2Origin({ error("Offline unit test") }, { false })
        val credentials = HistoryV2Credentials(history, origin) { error("Offline unit test") }
        historySync = HistorySync(
            dbLazy,
            history,
            settingsProvider,
            HistoryV2Transport(credentials, origin),
            Lazy { error("Offline unit test") },
        )
        sync = historySync
    }

    @After
    fun tearDown() {
        activityController?.pause()?.stop()?.destroy()
        activityController = null
        db.close()
    }

    @Test
    fun `unattached illust and novel renderers update visitTime via payload without throwing`() {
        val formatter = SimpleDateFormat(app.getString(R.string.string_350), Locale.getDefault())
        val updatedTime = 1_700_000_123_000L

        val illustFragment = FragmentHistoryList.newInstance(0)
        val illustAdapter = FeedAdapter(listOf(illustFragment.historyIllustRenderer()))
        val illustItem = HistoryIllustFeedItem(
            HistoryRecord(0L, "illust", 101L, 1_700_000_000_000L, "Art", "{}"),
            Illust(id = 101L, type = "illust", title = "Art", visible = true),
            visitTime = updatedTime,
        )
        illustAdapter.submitList(listOf(illustItem))
        shadowOf(Looper.getMainLooper()).idle()
        val illustCell = illustAdapter.createViewHolder(FrameLayout(app), 0)
        val illustBinding = illustCell.binding as CellHistoryIllustV3Binding
        val illustSentinel = Any()
        illustBinding.illustImage.tag = illustSentinel
        illustAdapter.onBindViewHolder(illustCell, 0, mutableListOf(PAYLOAD_HISTORY_SELECTION))
        assertEquals(formatter.format(updatedTime), illustBinding.time.text.toString())
        assertSame(illustSentinel, illustBinding.illustImage.tag)

        val novelFragment = FragmentHistoryList.newInstance(1)
        val novelAdapter = FeedAdapter(listOf(novelFragment.historyNovelRenderer()))
        val novelItem = HistoryNovelFeedItem(
            HistoryRecord(0L, "novel", 202L, 1_700_000_000_000L, "Story", "{}"),
            Novel(id = 202L, title = "Story"),
            visitTime = updatedTime,
        )
        novelAdapter.submitList(listOf(novelItem))
        shadowOf(Looper.getMainLooper()).idle()
        val novelCell = novelAdapter.createViewHolder(FrameLayout(app), 0)
        val novelBinding = novelCell.binding as CellHistoryNovelV3Binding
        val novelSentinel = Any()
        novelBinding.illustImage.tag = novelSentinel
        novelAdapter.onBindViewHolder(novelCell, 0, mutableListOf(PAYLOAD_HISTORY_SELECTION))
        assertEquals(formatter.format(updatedTime), novelBinding.time.text.toString())
        assertSame(novelSentinel, novelBinding.illustImage.tag)
    }

    @Test
    fun `burst local writes never suspend writer and track dropped sequence gaps`() = runBlocking {
        val pausedCollector = async(start = CoroutineStart.UNDISPATCHED) {
            // Subscribed, then waits after receiving one event so subsequent writes fill the 64-slot buffer.
            history.localChanges.first()
        }
        val firstEvent = history.latestChangeSeq(0L, listOf("illust", "manga"))
        assertEquals(0L, firstEvent)

        // Emit 80 device records while no active consumer drains the buffer; must never deadlock or suspend.
        val records = (1L..80L).map { id ->
            HistoryRecord(0L, "illust", id, 10_000L + id, "Art $id", """{"id":$id,"type":"illust","title":"Art $id"}""")
        }
        withTimeout(5_000) {
            for (record in records) {
                history.recordIllust(Illust(id = record.targetId, type = "illust", title = record.title))
            }
            waitUntil { db.localHistoryDao().countByUid(0L) == 80 }
        }
        val firstReceived = withTimeout(5_000) { pausedCollector.await() }
        assertTrue(firstReceived.seq >= 1L)
        val illustSeq = history.latestChangeSeq(0L, listOf("illust", "manga"))
        assertEquals(80L, illustSeq)
        assertEquals(0L, history.latestChangeSeq(0L, listOf("user")))
    }

    @Test
    fun `recreating viewport catches missed illust writes even after later user writes`() {
        val baseTime = 1_700_000_000_000L
        db.localHistoryDao().record(illustRecord(1L, baseTime + 100L), null)
        db.localHistoryDao().record(illustRecord(2L, baseTime + 200L), null)

        val harness = createHarness(tab = 0, spanCount = 2)
        harness.loadInitial()
        assertEquals(listOf(2L, 1L), harness.loadedIds())

        // Simulate ViewPager destroying tab 0's view while switching to tab 2 (user).
        harness.destroyViewport()

        // An unrelated user visit must not mark the illust tab dirty on recreation.
        history.recordUser(User(id = 500L, name = "Artist 500"))
        waitUntil { history.latestChangeSeq(0L, listOf("user")) > 0L }
        harness.recreateViewport()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(2L, 1L), harness.loadedIds())

        // Destroy tab 0 again, view a new illust, then follow it with a user visit (which would overwrite replay=1).
        harness.destroyViewport()
        history.recordIllust(Illust(id = 3L, type = "illust", title = "Fresh art 3"))
        waitUntil { db.localHistoryDao().countByUid(0L) == 4 }
        history.recordUser(User(id = 501L, name = "Artist 501"))
        waitUntil { db.localHistoryDao().countByUid(0L) == 5 }

        harness.recreateViewport()
        waitUntil { harness.loadedIds() == listOf(3L, 2L, 1L) }
    }

    @Test
    fun `revisited placeholder hydrates full metadata at original position and preserves cross-device time`() {
        val baseTime = 1_700_000_000_000L
        db.localHistoryDao().record(illustRecord(10L, baseTime + 300L), null)
        // Second entry is a placeholder summary without a full JSON payload.
        db.localHistoryDao().record(
            HistoryRecord(0L, "illust", 20L, baseTime + 200L, "Placeholder 20", ""),
            null,
        )

        val harness = createHarness(tab = 0, spanCount = 2)
        harness.loadInitial()
        assertEquals(listOf(10L, 20L), harness.loadedIds())
        val initialSecond = harness.items()[1] as HistoryIllustFeedItem
        assertTrue(initialSecond.isPlaceholder)
        assertEquals(baseTime + 200L, initialSecond.entity.viewedAt)

        // Revisiting the placeholder writes the full illust snapshot to Room.
        history.recordIllust(
            Illust(id = 20L, type = "illust", title = "Hydrated 20", page_count = 4, width = 600, height = 900),
        )
        waitUntil {
            val items = harness.items()
            items.size == 2 &&
                items[0].entity.targetId == 10L &&
                items[1].entity.targetId == 20L &&
                !(items[1] as HistoryIllustFeedItem).isPlaceholder
        }

        val hydrated = harness.items()[1] as HistoryIllustFeedItem
        assertEquals(baseTime + 200L, hydrated.entity.viewedAt)
        assertTrue(hydrated.visitTime > hydrated.entity.viewedAt)
        assertEquals(4, hydrated.illust.page_count)
        assertEquals("Hydrated 20", hydrated.illust.title)

        // Direct check on withUpdatedRecord: keeps selection state, takes higher cross-device time, and keeps identity when unchanged.
        val selected = hydrated.copy(isSelectionMode = true, isSelected = true)
        val crossDeviceRow = hydrated.entity.copy(viewedAt = hydrated.visitTime + 5_000L)
        val unchangedMetadata = selected.withUpdatedRecord(crossDeviceRow) as HistoryIllustFeedItem
        assertSame(selected.entity, unchangedMetadata.entity)
        assertEquals(crossDeviceRow.viewedAt, unchangedMetadata.visitTime)
        assertTrue(unchangedMetadata.isSelectionMode)
        assertTrue(unchangedMetadata.isSelected)

        val updatedMetadataRow = crossDeviceRow.copy(
            title = "Edited 20",
            payload = """{"id":20,"type":"illust","title":"Edited 20","page_count":5}""",
        )
        val updatedMetadata = selected.withUpdatedRecord(updatedMetadataRow) as HistoryIllustFeedItem
        assertEquals(selected.entity.viewedAt, updatedMetadata.entity.viewedAt)
        assertEquals(crossDeviceRow.viewedAt, updatedMetadata.visitTime)
        assertEquals(5, updatedMetadata.illust.page_count)
        assertTrue(updatedMetadata.isSelectionMode)
        assertTrue(updatedMetadata.isSelected)
    }

    @Test
    fun `deferred head insert applies on return to top and keeps staggered columns balanced`() {
        val baseTime = 1_700_000_000_000L
        for (id in 1L..12L) {
            db.localHistoryDao().record(illustRecord(id, baseTime + id * 100L), null)
        }

        val harness = createHarness(tab = 0, spanCount = 2)
        harness.loadInitial()
        assertEquals((12L downTo 1L).toList(), harness.loadedIds())
        harness.assertTopTwoColumnsBalanced()

        // Scroll down away from top.
        harness.list.scrollBy(0, 320)
        harness.layout()
        assertTrue("Expected list to be scrolled away from top", harness.list.canScrollVertically(-1))

        // Revisit an already loaded item (id=5): updates time in place without moving it to the top.
        history.recordIllust(Illust(id = 5L, type = "illust", title = "Art 5"))
        waitUntil {
            val item = harness.items().first { it.entity.targetId == 5L }
            item.visitTime > item.entity.viewedAt
        }
        assertEquals((12L downTo 1L).toList(), harness.loadedIds())

        // Insert a brand-new record (id=99) not in the loaded list: must stay deferred while scrolled down.
        history.recordIllust(Illust(id = 99L, type = "illust", title = "Fresh 99"))
        waitUntil { db.localHistoryDao().countByUid(0L) == 13 }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals((12L downTo 1L).toList(), harness.loadedIds())

        // Scroll back to top and settle: deferred head insert applies, item 5 stays at its original index,
        // and staggered columns 0 and 1 both align flush with the top edge.
        harness.manager.scrollToPositionWithOffset(0, 0)
        harness.layout()
        assertFalse(harness.list.canScrollVertically(-1))
        waitUntil { harness.loadedIds().firstOrNull() == 99L }

        val expectedOrder = listOf(99L) + (12L downTo 1L).toList()
        assertEquals(expectedOrder, harness.loadedIds())
        harness.layout()
        harness.assertTopTwoColumnsBalanced()
    }

    private fun illustRecord(id: Long, viewedAt: Long): HistoryRecord = HistoryRecord(
        viewerUid = 0L,
        targetType = "illust",
        targetId = id,
        viewedAt = viewedAt,
        title = "Art $id",
        payload = """{"id":$id,"type":"illust","title":"Art $id","width":400,"height":${400 + (id % 3) * 120}}""",
    )

    private fun createHarness(tab: Int, spanCount: Int): ViewportHarness {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        activityController = controller
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        controller.setup()
        return ViewportHarness(activity, tab, spanCount)
    }

    private fun waitUntil(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for history viewport state", predicate())
    }

    private class TestLifecycleOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private class TestItemBinding(private val rootView: View) : ViewBinding {
        override fun getRoot(): View = rootView
    }

    private inner class ViewportHarness(
        private val activity: FragmentActivity,
        private val tab: Int,
        spanCount: Int,
    ) {
        val search = HistorySearchSharedViewModel()
        val model = FeedViewModel(HistoryFeedSource(tab, search, history, sync), autoLoad = false)
        val manager = StaggeredManager(spanCount, RecyclerView.VERTICAL)
        val list = RecyclerView(activity).apply {
            layoutManager = manager
            itemAnimator = null
        }
        val adapter = FeedAdapter(
            listOf(
                feedRenderer<HistoryIllustFeedItem, TestItemBinding>(
                    inflate = { _, parent, _ ->
                        TestItemBinding(
                            View(parent.context).apply {
                                layoutParams = RecyclerView.LayoutParams(300, 120)
                            },
                        )
                    },
                ) { cell ->
                    val height = 100 + (cell.item.entity.targetId.toInt() % 3) * 60
                    cell.binding.root.layoutParams = RecyclerView.LayoutParams(300, height)
                },
            ),
        )
        private var owner: TestLifecycleOwner? = null
        private var viewport: HistoryViewport? = null
        private var syncedLocalSeq: Long? = null
        private var lastCommittedState: FeedUiState? = null

        init {
            list.adapter = adapter
            activity.setContentView(list)
            recreateViewport()
            // Drive adapter submissions from FeedViewModel state like FeedFragment.
            activity.lifecycleScope.launch {
                model.uiState.collect { state ->
                    adapter.submitList(state.items) {
                        lastCommittedState = state
                        viewport?.onCommitted(state)
                    }
                }
            }
        }

        fun loadInitial() {
            model.refresh()
            waitUntil { lastCommittedState?.hasLoadedOnce == true }
            layout()
        }

        fun destroyViewport() {
            owner?.registry?.currentState = Lifecycle.State.DESTROYED
            owner = null
            viewport = null
            list.clearOnScrollListeners()
        }

        fun recreateViewport() {
            destroyViewport()
            val nextOwner = TestLifecycleOwner()
            owner = nextOwner
            viewport = HistoryViewport(
                nextOwner,
                list,
                model,
                search,
                history,
                sync,
                tab,
                onRestorePermission = {},
                readSyncedLocalSeq = { syncedLocalSeq },
                writeSyncedLocalSeq = { syncedLocalSeq = it },
            )
            nextOwner.registry.currentState = Lifecycle.State.RESUMED
        }

        fun items(): List<HistoryFeedItem> =
            model.uiState.value.items.filterIsInstance<HistoryFeedItem>()

        fun loadedIds(): List<Long> = items().map { it.entity.targetId }

        fun layout() {
            shadowOf(Looper.getMainLooper()).idle()
            list.measure(
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(280, View.MeasureSpec.EXACTLY),
            )
            list.layout(0, 0, 640, 280)
        }

        fun assertTopTwoColumnsBalanced() {
            val first = manager.findViewByPosition(0)
            val second = manager.findViewByPosition(1)
            assertNotNull("Expected item 0 to be laid out", first)
            assertNotNull("Expected item 1 to be laid out", second)
            assertEquals(0, manager.getDecoratedTop(first!!) - list.paddingTop)
            assertEquals(0, manager.getDecoratedTop(second!!) - list.paddingTop)
            val firstSpan = (first.layoutParams as StaggeredGridLayoutManager.LayoutParams).spanIndex
            val secondSpan = (second.layoutParams as StaggeredGridLayoutManager.LayoutParams).spanIndex
            assertNotEquals("Top two cards must occupy distinct columns", firstSpan, secondSpan)
        }
    }
}
