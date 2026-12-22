package ceui.pixiv.snapshot

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.helper.StaggeredManager
import ceui.lisa.view.SpacesItemDecoration
import ceui.pixiv.ui.common.JustifiedItemDecoration
import ceui.pixiv.ui.common.JustifiedItemSource
import ceui.pixiv.ui.common.JustifiedLayoutManager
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
