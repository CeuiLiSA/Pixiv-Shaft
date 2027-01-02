package ceui.pixiv.snapshot

import android.app.Application
import android.content.res.Configuration
import android.os.Looper
import android.text.format.Formatter
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.descendants
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.databinding.FragmentSnapshotManagerBinding
import ceui.lisa.helper.StaggeredManager
import ceui.lisa.view.SpacesItemDecoration
import ceui.pixiv.db.mirror.AgeFilter
import ceui.pixiv.db.mirror.BookmarkMirrorMapper
import ceui.pixiv.db.mirror.PageFilter
import ceui.pixiv.ui.common.JustifiedItemDecoration
import ceui.pixiv.ui.common.JustifiedItemSource
import ceui.pixiv.ui.common.JustifiedLayoutManager
import com.google.android.flexbox.FlexboxLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SnapshotListUpdateTest {

    @Test
    fun `numeric search uses complete IDs and requires disambiguation when the matches differ`() {
        val work = formalCard("work", workId = 123, authorId = 45)
        val author = formalCard("author", workId = 234, authorId = 123)
        val sameId = formalCard("same", workId = 123, authorId = 123)
        val prefixOnly = formalCard("prefix", workId = 1234, authorId = 1235)
        val cards = listOf(author, prefixOnly, work, sameId)

        val search = SnapshotSearch("123")
        assertEquals(SnapshotSearchResult(listOf(author, work, sameId), ambiguousId = true), search.filter(cards))
        assertEquals(listOf(work, sameId), search.copy(idField = SnapshotIdField.WORK).filter(cards).cards)
        assertEquals(listOf(author, sameId), search.copy(idField = SnapshotIdField.AUTHOR).filter(cards).cards)
        assertEquals(SnapshotSearchResult(listOf(sameId)), search.filter(listOf(sameId, prefixOnly)))
        assertTrue(SnapshotSearch("12").filter(cards).cards.isEmpty())
    }

    @Test
    fun `author search preserves order and returns each matching snapshot of the same work`() {
        val formal = formalCard("formal", workId = 123, authorId = 4, authorName = "Artist")
        val auto = AutoSnapshotCard(
            AutoSnapshotSummary(
                AutoSnapshotManifest(snapshotId = "auto", illustId = 123, authorId = 4, authorName = "Artist"),
                fileCount = 1,
                totalSize = 10,
                coverFile = null,
            ),
        )
        val missingName = formalCard("legacy", workId = 456, authorId = 4)
        val cards = listOf(auto, missingName, formal)

        assertEquals(listOf(auto, formal), SnapshotSearch("RTI").filter(cards).cards)
        assertEquals(cards, SnapshotSearch("4").filter(cards).cards)
        assertEquals(cards, SnapshotSearch().filter(cards).cards)
    }

    @Test
    fun `title and author support the same boolean search as the bookmark library`() {
        val forest = formalCard("forest", 11, 7, "North", "Winter Forest")
        val valley = formalCard("valley", 12, 8, "South", "Winter Valley")
        val numericTitle = formalCard("numeric", 13, 9, "West", "2027")
        val cards = listOf(forest, valley, numericTitle)

        assertEquals(listOf(forest), SnapshotSearch("\"WINTER FOREST\" north").filter(cards).cards)
        assertEquals(listOf(valley), SnapshotSearch("Winter -North").filter(cards).cards)
        assertEquals(listOf(forest, valley), SnapshotSearch("forest OR valley").filter(cards).cards)
        assertEquals(listOf(numericTitle), SnapshotSearch("\"2027\"").filter(cards).cards)
        assertTrue(SnapshotSearch("2027").filter(cards).cards.isEmpty())
        assertNotNull(SnapshotSearch("(winter").queryError)
        assertTrue(SnapshotSearch("(winter").filter(cards).cards.isEmpty())
    }

    @Test
    fun `snapshot filters compose with keyword search and sort only the matching cards`() {
        val manifest = SnapshotManifest(
            snapshotId = "small",
            illustId = 1,
            type = "manga",
            title = "Winter",
            xRestrict = 0,
            pageCount = 3,
            coverWidth = 1200,
            coverHeight = 800,
            includeComments = true,
            originalPageCount = 1,
        )
        val small = FormalSnapshotCard(SnapshotSummary(manifest, 3, 12_000_000, null))
        val big = FormalSnapshotCard(SnapshotSummary(manifest.copy(snapshotId = "big", illustId = 2), 3, 55_000_000, null))
        val wrong = FormalSnapshotCard(SnapshotSummary(manifest.copy(snapshotId = "wrong", xRestrict = 1), 3, 55_000_000, null))
        val auto = AutoSnapshotCard(
            AutoSnapshotSummary(AutoSnapshotManifest(snapshotId = "auto", illustId = 3, title = "Winter"), 1, 55_000_000, null),
        )
        val filters = SnapshotFilters(
            sort = SnapshotSort.LARGEST,
            source = SnapshotSource.FORMAL,
            workTypes = setOf("manga"),
            orientations = setOf(BookmarkMirrorMapper.ORIENTATION_LANDSCAPE),
            age = AgeFilter.ALL_AGES,
            pages = PageFilter.MULTI_PAGE,
            minimumBytes = 10_000_000,
            hasOriginal = true,
            hasComments = true,
        )
        val cards = listOf(small, wrong, auto, big)

        assertEquals(listOf(big, small), SnapshotSearch("winter", filters = filters).filter(cards).cards)
        assertEquals(
            listOf(big),
            SnapshotSearch("winter", filters = filters.copy(minimumBytes = 50_000_000)).filter(cards).cards,
        )
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    fun `filter sheet updates the list live and clears the query in both themes at large font scale`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setTheme(R.style.AppTheme)
            val host = FragmentSnapshotManagerBinding.inflate(activity.layoutInflater)
            activity.setContentView(host.root)
            host.root.setPadding(0, 24, 0, 0)
            val decor = activity.window.decorView
            val width = activity.resources.displayMetrics.widthPixels
            val height = activity.resources.displayMetrics.heightPixels
            layoutAtSize(decor, width, height)
            val windowTop = IntArray(2).also(decor::getLocationOnScreen)[1]
            val toolbarBottom = IntArray(2).also(host.toolbar::getLocationOnScreen)[1] + host.toolbar.height - windowTop
            assertTrue(toolbarBottom in 1 until height)
            // The search row remains reachable after the AppBar scrolls; keep the expanded toolbar boundary.
            host.appBar.offsetTopAndBottom(-host.toolbar.height / 2)
            val ordinary = formalCard("ordinary", 1, 7, title = "Winter")
            val original = formalCard("original", 2, 8, title = "Winter").let { card ->
                card.copy(summary = card.summary.copy(manifest = card.summary.manifest.copy(includeOriginal = true)))
            }
            for (mode in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
                val context = ContextThemeWrapper(activity, R.style.AppTheme).apply {
                    applyOverrideConfiguration(
                        Configuration(activity.resources.configuration).apply {
                            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
                            fontScale = 2f
                        },
                    )
                }
                var applied: SnapshotSearch? = null
                val dialog = SnapshotFilterSheet(context, SnapshotSearch("winter"), listOf(ordinary, original)).show(
                    toolbar = host.toolbar,
                    onChange = { applied = it },
                    onDismiss = {},
                )
                try {
                    val coordinator = checkNotNull(dialog.findViewById<View>(com.google.android.material.R.id.coordinator))
                    val surface = checkNotNull(dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet))
                    layoutAtSize(coordinator, width, height)
                    assertEquals(toolbarBottom, surface.top)
                    assertEquals(height - toolbarBottom, surface.height)
                    val apply = checkNotNull(dialog.findViewById<TextView>(R.id.apply_button))
                    val reset = checkNotNull(dialog.findViewById<TextView>(R.id.reset_button))
                    val options = checkNotNull(dialog.findViewById<ViewGroup>(R.id.sections_container))
                    val originals = options.descendants.filterIsInstance<TextView>()
                        .first { it.text == context.getString(R.string.snapshot_filter_has_original) }
                        .parent as View

                    assertEquals(context.getString(R.string.snapshot_filter_show_results, "2"), apply.text)
                    assertTrue(originals.performClick())
                    assertEquals(SnapshotSearch("winter", filters = SnapshotFilters(hasOriginal = true)), applied)
                    assertEquals(context.getString(R.string.snapshot_filter_show_results, "1"), apply.text)
                    layoutAtSize(coordinator, width, height)
                    assertEquals(toolbarBottom, surface.top)
                    assertEquals(height - toolbarBottom, surface.height)
                    assertTrue(reset.performClick())
                    assertEquals(SnapshotSearch(), applied)
                    assertEquals(context.getString(R.string.snapshot_filter_show_results, "2"), apply.text)
                    assertTrue(originals.performClick())
                    assertTrue(apply.performClick())
                    assertFalse(dialog.isShowing)
                    assertEquals(SnapshotSearch(filters = SnapshotFilters(hasOriginal = true)), applied)
                } finally {
                    dialog.dismiss()
                }
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    fun `capacity chips keep the amount and unit together on narrow screens`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setTheme(R.style.AppTheme)
            val host = FragmentSnapshotManagerBinding.inflate(activity.layoutInflater)
            activity.setContentView(host.root)
            val width = activity.resources.displayMetrics.widthPixels
            val height = activity.resources.displayMetrics.heightPixels
            layoutAtSize(activity.window.decorView, width, height)

            for (scale in listOf(1f, 2f)) {
                val context = ContextThemeWrapper(activity, R.style.AppTheme).apply {
                    applyOverrideConfiguration(Configuration(activity.resources.configuration).apply { fontScale = scale })
                }
                var applied = SnapshotSearch()
                val dialog = SnapshotFilterSheet(context, applied, emptyList()).show(
                    toolbar = host.toolbar,
                    onChange = { applied = it },
                    onDismiss = {},
                )
                try {
                    val coordinator = checkNotNull(dialog.findViewById<View>(com.google.android.material.R.id.coordinator))
                    layoutAtSize(coordinator, width, height)
                    val options = checkNotNull(dialog.findViewById<ViewGroup>(R.id.sections_container))
                    val labels = listOf(10_000_000L, 50_000_000L, 100_000_000L).map {
                        "≥ ${Formatter.formatShortFileSize(context, it)}"
                    }
                    val capacities = labels.map { label ->
                        options.descendants.filterIsInstance<TextView>().single { it.text == label }
                    }
                    assertTrue(capacities.all { it.parent is FlexboxLayout })
                    assertTrue(capacities.last().performClick())
                    assertEquals(100_000_000L, applied.filters.minimumBytes)
                    layoutAtSize(coordinator, width, height)
                    for (chip in capacities) {
                        assertEquals(1, chip.lineCount)
                        assertEquals(0, chip.layout.getEllipsisCount(0))
                    }
                } finally {
                    dialog.dismiss()
                }
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `clearing conditions keeps the current sort and random order`() {
        val cards = (1L..8L).map { formalCard("work-$it", it, 7, title = "Winter") }
        val filters = SnapshotFilters(sort = SnapshotSort.RANDOM, randomSeed = 24L, source = SnapshotSource.FORMAL)
        val search = SnapshotSearch("winter", filters = filters)
        val cleared = search.clearConditions()

        assertEquals(1, filters.activeCount)
        assertEquals(2, search.activeConditionCount)
        assertFalse(cleared.hasConditions)
        assertEquals(SnapshotSort.RANDOM, cleared.filters.sort)
        assertEquals(24L, cleared.filters.randomSeed)
        assertEquals(search.filter(cards).cards, cleared.filter(cards).cards)
    }

    private fun formalCard(
        id: String,
        workId: Long,
        authorId: Long,
        authorName: String? = null,
        title: String? = null,
    ) =
        FormalSnapshotCard(
            SnapshotSummary(
                SnapshotManifest(snapshotId = id, illustId = workId, authorId = authorId, authorName = authorName, title = title),
                fileCount = 1,
                totalSize = 10,
                coverFile = null,
            ),
        )

    @Test
    fun `defers new head while scrolled down and keeps deletions and promotions visible`() {
        val previous = listOf(
            StubCard("s1", isAuto = true),
            StubCard("s2", isAuto = false),
            StubCard("s3", isAuto = false),
        )
        val all = listOf(
            StubCard("n1", isAuto = false),
            StubCard("s1", isAuto = false), // promoted in place
            StubCard("s3", isAuto = false), // s2 deleted
        )

        val plan = planSnapshotListUpdate(
            previous = previous,
            all = all,
            atTop = false,
            resetScroll = false,
            idOf = StubCard::id,
        )

        assertTrue(plan.deferNewHead)
        assertFalse(plan.returnToTop)
        assertEquals(
            listOf(StubCard("s1", isAuto = false), StubCard("s3", isAuto = false)),
            plan.visible,
        )
    }

    @Test
    fun `reveals new head and returns to top when already at top`() {
        val previous = listOf(StubCard("s1"), StubCard("s2"))
        val all = listOf(StubCard("n2"), StubCard("n1"), StubCard("s1"), StubCard("s2"))

        val plan = planSnapshotListUpdate(
            previous = previous,
            all = all,
            atTop = true,
            resetScroll = false,
            idOf = StubCard::id,
        )

        assertFalse(plan.deferNewHead)
        assertTrue(plan.returnToTop)
        assertEquals(all, plan.visible)
    }

    @Test
    fun `resetScroll with new head returns to top even when total size does not grow`() {
        val previous = listOf(StubCard("s1"), StubCard("s2"), StubCard("s3"))
        // e.g. 1 new head item while 1 older auto snapshot was evicted/deleted
        val all = listOf(StubCard("n1"), StubCard("s1"), StubCard("s2"))

        val plan = planSnapshotListUpdate(
            previous = previous,
            all = all,
            atTop = false,
            resetScroll = true,
            idOf = StubCard::id,
        )

        assertFalse(plan.deferNewHead)
        assertTrue(plan.returnToTop)
        assertEquals(all, plan.visible)
    }

    @Test
    fun `resetScroll with older imported item returns to top when list grows`() {
        val previous = listOf(StubCard("s1"), StubCard("s2"))
        val all = listOf(StubCard("s1"), StubCard("old-import"), StubCard("s2"))

        val plan = planSnapshotListUpdate(
            previous = previous,
            all = all,
            atTop = false,
            resetScroll = true,
            idOf = StubCard::id,
        )

        assertFalse(plan.deferNewHead)
        assertTrue(plan.returnToTop)
        assertEquals(all, plan.visible)
    }

    @Test
    fun `justified layout stays at top with top spacing after resetSnapshotListToTop`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        try {
            val spacePx = 16
            val list = RecyclerView(controller.get())
            controller.get().setContentView(list)
            val manager = JustifiedLayoutManager(controller.get(), 2, spacePx)
            val adapter = TestCardAdapter()
            list.layoutManager = manager
            list.addItemDecoration(JustifiedItemDecoration(manager))
            list.adapter = adapter

            val initial = (1..20).map { TestCard("s$it", heightRatio = if (it % 2 == 0) 1.4f else 0.9f) }
            submitAndLayout(list, adapter, initial)

            // Scroll away from top, then reset to top (also covers initial reload(resetScroll = true)).
            list.scrollBy(0, 300)
            layout(list)
            assertTrue("precondition: list must be scrolled", list.canScrollVertically(-1))

            resetSnapshotListToTop(list)
            layout(list)

            assertFalse(
                "justified list must report atTop after resetSnapshotListToTop so subsequent backfill cards are not deferred",
                list.canScrollVertically(-1),
            )
            val first = manager.findViewByPosition(0)
            assertNotNull(first)
            assertEquals(spacePx, first!!.top)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `staggered layout aligns both top columns flush after head insert and partial scroll reset`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        try {
            val spacePx = 16
            val list = RecyclerView(controller.get())
            controller.get().setContentView(list)
            val manager = StaggeredManager(2, RecyclerView.VERTICAL)
            val adapter = TestCardAdapter()
            list.layoutManager = manager
            list.addItemDecoration(SpacesItemDecoration(spacePx))
            list.adapter = adapter

            val initial = (1..16).map { TestCard("s$it", heightRatio = 0.8f + (it % 3) * 0.45f) }
            submitAndLayout(list, adapter, initial)

            // Case 1: at top + 1 new head item inserted
            val withNewHead = listOf(TestCard("n1", heightRatio = 1.5f)) + initial
            submitAndLayout(list, adapter, withNewHead) {
                resetSnapshotListToTop(list)
            }

            assertFalse(list.canScrollVertically(-1))
            val first = manager.findViewByPosition(0)
            val second = manager.findViewByPosition(1)
            assertNotNull(first)
            assertNotNull(second)
            assertEquals(0, manager.getDecoratedTop(first!!))
            assertEquals(0, manager.getDecoratedTop(second!!))

            // Case 2: position 0 partially scrolled off top + reset to top
            list.scrollBy(0, 40)
            layout(list)
            assertTrue(list.canScrollVertically(-1))

            resetSnapshotListToTop(list)
            layout(list)

            assertFalse(list.canScrollVertically(-1))
            assertEquals(0, manager.getDecoratedTop(manager.findViewByPosition(0)!!))
            assertEquals(0, manager.getDecoratedTop(manager.findViewByPosition(1)!!))
            assertNotNull("itemAnimator should be restored after reset", list.itemAnimator)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun submitAndLayout(
        list: RecyclerView,
        adapter: TestCardAdapter,
        items: List<TestCard>,
        onCommitted: () -> Unit = {},
    ) {
        var committed = false
        adapter.submitList(items) {
            onCommitted()
            committed = true
        }
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!committed) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.nanoTime() < deadline) { "ListAdapter commit timed out" }
            Thread.sleep(10)
        }
        layout(list)
    }

    private fun layoutAtSize(view: View, width: Int, height: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
    }

    private fun layout(list: RecyclerView) {
        shadowOf(Looper.getMainLooper()).idle()
        list.measure(
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY),
        )
        list.layout(0, 0, 600, 500)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private data class StubCard(val id: String, val isAuto: Boolean = false)

    private data class TestCard(val id: String, val heightRatio: Float)

    private class TestCardAdapter :
        ListAdapter<TestCard, TestCardHolder>(
            object : DiffUtil.ItemCallback<TestCard>() {
                override fun areItemsTheSame(oldItem: TestCard, newItem: TestCard) = oldItem.id == newItem.id
                override fun areContentsTheSame(oldItem: TestCard, newItem: TestCard) = oldItem == newItem
            },
        ),
        JustifiedItemSource {

        override fun aspectRatioAt(position: Int): Float = 1f / currentList[position].heightRatio

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TestCardHolder {
            val view = RatioView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            return TestCardHolder(view)
        }

        override fun onBindViewHolder(holder: TestCardHolder, position: Int) {
            holder.ratioView.ratio = getItem(position).heightRatio
        }
    }

    private class TestCardHolder(val ratioView: RatioView) : RecyclerView.ViewHolder(ratioView)

    private class RatioView(context: android.content.Context) : View(context) {
        var ratio: Float = 1f

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            setMeasuredDimension(width, (width * ratio).toInt().coerceAtLeast(1))
        }
    }
}
