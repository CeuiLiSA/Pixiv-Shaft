package ceui.pixiv.ui.detail

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.room.Room
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.adapters.IllustAdapter
import ceui.lisa.adapters.ViewHolder
import ceui.lisa.database.AppDatabase
import ceui.lisa.databinding.FragmentArtworkV3Binding
import ceui.lisa.databinding.RecyIllustDetailBinding
import ceui.lisa.utils.Settings
import ceui.loxia.ImageUrls
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.MetaPage
import ceui.pixiv.feeds.FeedAdapter
import com.blankj.utilcode.util.Utils
import com.bumptech.glide.Glide
import com.bumptech.glide.GlideBuilder
import okhttp3.OkHttpClient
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
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 35], application = ArtworkPageReuseTest.TestApplication::class)
class ArtworkPageReuseTest {
    class TestApplication : Shaft() {
        private val client by lazy { OkHttpClient() }
        override fun onCreate() = Unit
        override fun getOkHttpClient() = client
    }

    private lateinit var host: FragmentActivity
    private lateinit var owner: Fragment
    private var db: AppDatabase? = null
    private val delegates = mutableListOf<IllustAdapter>()
    private val work = Illust(id = 1144L, type = "illust", page_count = 12, width = 600, height = 800)

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        Utils.init(app)
        Shaft.sSettings = Settings()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        Glide.init(app, GlideBuilder())
        host = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()
        host.setTheme(R.style.AppTheme)
        owner = Fragment()
        host.supportFragmentManager.beginTransaction().add(owner, "owner").commitNow()
    }

    @After
    fun tearDown() {
        delegates.forEach { it.release() }
        db?.let { AppDatabase.destroyInstance(); it.close() }
        host.finish()
        Glide.tearDown()
    }

    @Test
    fun `pooled first page keeps receiving original progress and completion without rebinding`() {
        val adapter = delegate()
        val holder = boundPage(adapter)
        val progress = MutableLiveData<Int>()
        val observer = Observer<Int> { value ->
            holder.baseBind.progressLayout.donutProgress.progress = value
            if (value == 100) {
                holder.baseBind.illustHd.setImageDrawable(ColorDrawable(Color.BLUE))
                holder.baseBind.illustHd.visibility = View.VISIBLE
                holder.baseBind.progressLayout.donutProgress.visibility = View.GONE
            }
        }
        progress.observe(host, observer)
        holder.itemView.setTag(R.id.tag_task_observers, Runnable { progress.removeObserver(observer) })
        progress.value = 25

        adapter.onViewRecycled(holder)
        assertTrue("p0 must retain its sole original-load observer", progress.hasObservers())
        assertTrue(adapter.tryKeepPinnedPage(holder, 0))
        progress.value = 100
        assertEquals(View.VISIBLE, holder.baseBind.illustHd.visibility)
        assertEquals(View.GONE, holder.baseBind.progressLayout.donutProgress.visibility)

        // Repeat the pool round trip using a new thin ViewHolder shell, as the renderer does.
        val nextShell = ViewHolder(holder.baseBind)
        adapter.onViewRecycled(nextShell)
        assertTrue(adapter.tryKeepPinnedPage(nextShell, 0))
        adapter.onViewRecycled(nextShell)
        adapter.release()
        assertFalse(progress.hasObservers())
        assertNull(holder.baseBind.illust.drawable)
        assertNull(holder.baseBind.illustHd.drawable)
        assertFalse(adapter.tryKeepPinnedPage(holder, 0))
    }

    @Test
    fun `releasing for a replacement adapter keeps on-screen pages painted`() {
        val adapter = delegate()
        val first = boundPage(adapter)
        val second = boundPage(adapter, 1)
        adapter.release()
        // Force-original swaps adapters while these pages are still visible; the new adapter
        // rebinds them, and in original mode pages after p0 never paint a large placeholder.
        assertNotNull(first.baseBind.illust.drawable)
        assertNotNull(second.baseBind.illust.drawable)
    }

    @Test
    fun `ordinary pages still detach observers and clear images on recycle`() {
        val adapter = delegate()
        val holder = boundPage(adapter, 1)
        var detached = false
        holder.itemView.setTag(R.id.tag_task_observers, Runnable { detached = true })
        adapter.onViewRecycled(holder)
        assertTrue(detached)
        assertNull(holder.baseBind.illust.drawable)
        assertNull(holder.baseBind.illust.getTag(R.id.tag_image_url))
        assertFalse(adapter.tryKeepPinnedPage(holder, 1))
    }

    @Test
    fun `legacy adapter does not retain the first page`() {
        val adapter = delegate(pinned = false)
        val holder = boundPage(adapter)
        var detached = false
        holder.itemView.setTag(R.id.tag_task_observers, Runnable { detached = true })
        adapter.onViewRecycled(holder)
        assertTrue(detached)
        assertNull(holder.baseBind.illust.drawable)
        assertFalse(adapter.tryKeepPinnedPage(holder, 0))
    }

    @Test
    fun `failed original with large placeholder remains eligible for retry`() {
        val adapter = delegate()
        val holder = boundPage(adapter)
        adapter.onViewRecycled(holder)
        holder.baseBind.reload.visibility = View.VISIBLE
        assertFalse(adapter.tryKeepPinnedPage(holder, 0))
    }

    @Test
    fun `new adapter cannot reuse the previous adapters first page`() {
        val old = delegate()
        val holder = boundPage(old)
        old.onViewRecycled(holder)
        assertFalse(delegate().tryKeepPinnedPage(holder, 0))
    }

    @Test
    fun `local file arrival invalidates a pooled network preview`() {
        val adapter = delegate()
        val holder = boundPage(adapter)
        adapter.onViewRecycled(holder)
        adapter.putLocalPageUri(0, Uri.parse("file:///downloaded-original.png"))
        assertFalse(adapter.tryKeepPinnedPage(holder, 0))
    }

    @Test
    fun `recycling after local file arrival must not restore stale preview reuse`() {
        val adapter = delegate()
        val holder = boundPage(adapter)
        // The scan invalidates the image first. The resulting asynchronous diff then evicts
        // this updated holder from RecyclerView's item cache into the recycled pool.
        adapter.putLocalPageUri(0, Uri.parse("file:///downloaded-original.png"))
        adapter.onViewRecycled(holder)
        assertFalse(adapter.tryKeepPinnedPage(holder, 0))
    }

    @Test
    fun `first page bound from the current local file can still be retained`() {
        val adapter = delegate()
        adapter.putLocalPageUri(0, Uri.parse("file:///downloaded-original.png"))
        val holder = boundPage(adapter)
        adapter.onViewRecycled(holder)
        assertTrue(adapter.tryKeepPinnedPage(holder, 0))
    }

    @Test
    fun `reuse is consumed once so later explicit rebind is not swallowed`() {
        val adapter = delegate()
        val holder = boundPage(adapter)
        adapter.onViewRecycled(holder)
        assertTrue(adapter.tryKeepPinnedPage(holder, 0))
        assertFalse(adapter.tryKeepPinnedPage(holder, 0))
    }

    @Test
    fun `image refresh requires full binding while collapse only refreshes overlay`() {
        val renderer = ArtworkV3Fragment().artworkPinnedFirstPageRenderer()
        val initial = ArtworkPinnedFirstPageItem(work.id, 0)
        val collapsed = initial.withOverlayTick(1)
        assertNotNull(renderer.changePayload(initial, collapsed))
        assertNull(renderer.changePayload(initial, initial.withRebindTick(1)))
        assertNull(renderer.changePayload(initial, collapsed.withRebindTick(1)))
        assertEquals(initial.javaClass, collapsed.javaClass)
        assertEquals(initial.feedKey, collapsed.feedKey)
        assertNotEquals(initial, collapsed)
        assertEquals(1, collapsed.withRebindTick(1).overlayTick)
        assertEquals(1, initial.withRebindTick(1).withOverlayTick(1).rebindTick)
    }

    @Test
    fun `feed dispatch preserves image invalidation when merged with collapse payload`() {
        val fragment = ArtworkV3Fragment()
        val delegate = collapsibleDelegate()
        ReflectionHelpers.setField(fragment, "pageAdapter", delegate)
        val renderer = fragment.artworkPinnedFirstPageRenderer()
        val item = ArtworkPinnedFirstPageItem(work.id, 0)
        val adapter = FeedAdapter(listOf(renderer))
        adapter.submitList(listOf(item))
        val cell = adapter.createViewHolder(FrameLayout(host), 0)
        adapter.bindViewHolder(cell, 0)
        val binding = cell.binding as RecyIllustDetailBinding
        val overlayPayload = requireNotNull(renderer.changePayload(item, item.withOverlayTick(1)))
        for (payloads in listOf(mutableListOf(Any(), overlayPayload), mutableListOf(overlayPayload, Any()))) {
            binding.illust.setTag(R.id.tag_image_url, "stale-preview")
            adapter.onBindViewHolder(cell, 0, payloads)
            // Full binding reads the work's missing URL; overlay binding would leave the old tag.
            assertNull(binding.illust.getTag(R.id.tag_image_url))
        }
    }

    @Test
    fun `programmatic expand hides the cover overlay without a rebind`() {
        // #1178: page-preview jump expands while p0 sits in the view cache, which reattaches without binding.
        val adapter = collapsibleDelegate().apply { onComicReaderClick = {} }
        val cover = boundPage(adapter).baseBind.root
        assertEquals(View.VISIBLE, cover.findViewById<View>(R.id.expand_overlay).visibility)
        assertEquals(View.VISIBLE, cover.findViewById<View>(R.id.comic_reader_pill).visibility)
        adapter.expand()
        assertEquals(View.GONE, cover.findViewById<View>(R.id.expand_overlay).visibility)
        assertEquals(View.GONE, cover.findViewById<View>(R.id.comic_reader_pill).visibility)
    }

    @Test
    fun `expand pill keeps its own fade instead of snapping the overlay away`() {
        val adapter = collapsibleDelegate()
        val cover = boundPage(adapter).baseBind.root
        cover.findViewById<View>(R.id.expand_pill).performClick()
        assertTrue(adapter.isExpanded)
        assertEquals(View.VISIBLE, cover.findViewById<View>(R.id.expand_overlay).visibility)
    }

    @Test
    fun `reopening pages cancels an uncommitted collapse scroll`() {
        val fragment = ArtworkV3Fragment().apply { arguments = Bundle() }
        val chrome = FragmentArtworkV3Binding.inflate(LayoutInflater.from(host))
        ReflectionHelpers.setField(fragment, "_chromeBind", chrome)
        ReflectionHelpers.setField(fragment, "pendingCollapseResetScroll", true)
        ReflectionHelpers.callInstanceMethod<Void>(fragment, "onPagesExpandedChanged",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true))
        assertFalse(ReflectionHelpers.getField(fragment, "pendingCollapseResetScroll"))
        chrome.collapsePill.animate().cancel()
    }

    @Test
    fun `destroying the view discards its pending collapse scroll`() {
        val fragment = ArtworkV3Fragment()
        ReflectionHelpers.setField(fragment, "pendingCollapseResetScroll", true)
        fragment.onDestroyView()
        assertFalse(ReflectionHelpers.getField(fragment, "pendingCollapseResetScroll"))
    }

    private fun collapsibleDelegate(): CollapsibleIllustAdapter {
        val app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)
        return CollapsibleIllustAdapter(host, owner, work, 600, false).also { delegates += it }
    }

    @Test
    fun `rebinding another page clears the previous original overlay`() {
        val adapter = delegate()
        val holder = boundPage(adapter)
        holder.baseBind.illustHd.setImageDrawable(ColorDrawable(Color.BLUE))
        holder.baseBind.illustHd.visibility = View.VISIBLE
        adapter.onBindViewHolder(holder, 1)
        assertNull(holder.baseBind.illustHd.drawable)
        assertEquals(View.GONE, holder.baseBind.illustHd.visibility)
    }

    @Test
    fun `rebinding the same page preserves its original overlay`() {
        val adapter = delegate()
        val holder = boundPage(adapter)
        val original = ColorDrawable(Color.BLUE)
        holder.baseBind.illustHd.setImageDrawable(original)
        holder.baseBind.illustHd.visibility = View.VISIBLE
        adapter.onBindViewHolder(holder, 0)
        assertSame(original, holder.baseBind.illustHd.drawable)
        assertEquals(View.VISIBLE, holder.baseBind.illustHd.visibility)
    }

    @Test
    fun `replacement adapter cannot keep an unrelated original overlay`() {
        val holder = boundPage(delegate())
        holder.baseBind.illustHd.setImageDrawable(ColorDrawable(Color.BLUE))
        holder.baseBind.illustHd.visibility = View.VISIBLE
        delegate().onBindViewHolder(holder, 0)
        assertNull(holder.baseBind.illustHd.drawable)
    }

    @Test
    fun `replacement adapter keeps loading a page it already shows while the first scan is pending`() {
        val p1Large = "https://img.test/p1-large.jpg"
        val paged = work.copy(
            page_count = 2,
            meta_pages = listOf(
                MetaPage(ImageUrls(large = "https://img.test/p0-large.jpg")),
                MetaPage(ImageUrls(large = p1Large)),
            ),
        )
        // Force-original releases the old adapter with this page still painted, then rebinds in place.
        val shown = ViewHolder(RecyIllustDetailBinding.inflate(LayoutInflater.from(host)))
        shown.baseBind.illust.setImageDrawable(ColorDrawable(Color.RED))
        shown.baseBind.illust.setTag(R.id.tag_image_url, p1Large)
        val adapter = delegate(illust = paged)
        adapter.onBindViewHolder(shown, 1)
        // The fixture scan never returns. Parking here would wipe the page; in original mode p1
        // paints no large placeholder, so it would stay blank until the original finishes.
        assertEquals(p1Large, shown.baseBind.illust.getTag(R.id.tag_image_url))

        val fresh = ViewHolder(RecyIllustDetailBinding.inflate(LayoutInflater.from(host)))
        adapter.onBindViewHolder(fresh, 1)
        assertNull("a holder without this page's image still waits for the scan",
            fresh.baseBind.illust.getTag(R.id.tag_image_url))
    }

    @Test
    fun `destination lookup preserves fixed height for short single-page illust and ajax-raced changeSize`() {
        val viewFragment = ViewBackedFragment()
        host.supportFragmentManager.beginTransaction().add(android.R.id.content, viewFragment).commitNow()
        // 1000x800 (ratio 0.8): short enough to pad to maxHeight=1600, not wide enough to trigger panorama.
        val singleShort = Illust(id = 2233L, type = "illust", page_count = 1, width = 1000, height = 800)
        val adapter = object : IllustAdapter(host, viewFragment, singleShort, 1600, false) {
            override fun scanLocalDownloads() = Unit
        }.also { delegates += it }
        ReflectionHelpers.setField(adapter, "initialLocalScanPending", false)

        val holder = ViewHolder(RecyIllustDetailBinding.inflate(LayoutInflater.from(host)))
        adapter.onBindViewHolder(holder, 0)
        val pageRatio = ReflectionHelpers.getField<Map<Int, Float>>(adapter, "pageRatio")
        assertFalse("padded single-page illust intentionally omits pageRatio", pageRatio.containsKey(0))
        val pending = ReflectionHelpers.getField<Map<RecyIllustDetailBinding, Boolean>>(
            adapter, "pendingDestinationChangeSizes",
        )
        assertEquals(false, pending[holder.baseBind])

        drainLocalScanExecutor()
        shadowOf(Looper.getMainLooper()).idle()
        val checks = ReflectionHelpers.getField<Map<Int, Boolean>>(adapter, "destinationChecks")
        assertEquals(true, checks[0])
        assertNull(pending[holder.baseBind])
        assertEquals(0f, ReflectionHelpers.getField<Float>(holder.baseBind.illust, "mHeightRatio"))
        assertEquals(1600, holder.baseBind.illust.layoutParams.height)
        assertEquals(View.VISIBLE, holder.baseBind.reload.visibility)

        // Multi-page page 1: seedPageDimensions arriving mid-lookup must not drop pending changeSize=true.
        val multi = work.copy(page_count = 2)
        val multiAdapter = object : IllustAdapter(host, viewFragment, multi, 1600, false) {
            override fun scanLocalDownloads() = Unit
        }.also { delegates += it }
        ReflectionHelpers.setField(multiAdapter, "initialLocalScanPending", false)
        val multiHolder = ViewHolder(RecyIllustDetailBinding.inflate(LayoutInflater.from(host)))
        multiAdapter.onBindViewHolder(multiHolder, 1)
        val multiPending = ReflectionHelpers.getField<Map<RecyIllustDetailBinding, Boolean>>(
            multiAdapter, "pendingDestinationChangeSizes",
        )
        assertEquals(true, multiPending[multiHolder.baseBind])
        multiAdapter.seedPageDimensions(listOf(intArrayOf(600, 800), intArrayOf(800, 1200)))
        assertEquals(true, multiPending[multiHolder.baseBind])
        drainLocalScanExecutor()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(multiPending[multiHolder.baseBind])
    }

    @Test
    fun `destination lookup callback ignores destroyed fragment view without crashing`() {
        val adapter = delegate(illust = work.copy(page_count = 1))
        ReflectionHelpers.setField(adapter, "initialLocalScanPending", false)
        // `owner` has no view (owner.view == null), matching a Fragment after onDestroyView without release().
        val holder = ViewHolder(RecyIllustDetailBinding.inflate(LayoutInflater.from(host)))
        adapter.onBindViewHolder(holder, 0)
        drainLocalScanExecutor()
        shadowOf(Looper.getMainLooper()).idle()
        val checks = ReflectionHelpers.getField<Map<Int, Boolean>>(adapter, "destinationChecks")
        assertEquals(false, checks[0])
    }

    private fun drainLocalScanExecutor() {
        val executor = ReflectionHelpers.getStaticField<ExecutorService>(IllustAdapter::class.java, "LOCAL_SCAN_EXECUTOR")
        val barrier = CyclicBarrier(2)
        val futures = List(2) { executor.submit { barrier.await(5, TimeUnit.SECONDS) } }
        futures.forEach { it.get(5, TimeUnit.SECONDS) }
    }

    class ViewBackedFragment : Fragment() {
        override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?,
        ): View = FrameLayout(requireContext())
    }

    private fun delegate(pinned: Boolean = true, illust: Illust = work): IllustAdapter =
        object : IllustAdapter(host, owner, illust, 600, false) {
            // No DB/network fixture: the work deliberately has no URLs. Exercise real bind/recycle.
            override fun scanLocalDownloads() = Unit
        }.also { it.setKeepPinnedPages(pinned); delegates += it }

    private fun boundPage(adapter: IllustAdapter, page: Int = 0): ViewHolder<RecyIllustDetailBinding> {
        val holder = ViewHolder(RecyIllustDetailBinding.inflate(LayoutInflater.from(host)))
        adapter.onBindViewHolder(holder, page)
        holder.baseBind.illust.setImageDrawable(ColorDrawable(Color.RED))
        holder.baseBind.illust.setTag(R.id.tag_image_url, "preview-$page")
        holder.baseBind.reload.visibility = View.GONE
        return holder
    }
}
