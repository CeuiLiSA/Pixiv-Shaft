package ceui.pixiv.ui.download

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.AsyncDifferConfig
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.activities.Shaft
import ceui.lisa.core.DownloadItem
import ceui.lisa.utils.Settings
import ceui.pixiv.api.model.Illust
import ceui.pixiv.download.ImagePageSaver
import ceui.pixiv.ui.bulk.UgoiraInFlight
import ceui.pixiv.ui.bulk.UgoiraPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.ArrayDeque
import java.util.concurrent.Executor

/**
 * 回归测试（Crashlytics 4.9.13 issue b4faee34）：
 * 1. [ActiveDiff] 直接按子类主键判等，不同子类不碰撞且无临时字符串拼接开销；
 * 2. [submitListAndAwait] 配合上游 [conflate] 对 [androidx.recyclerview.widget.AsyncListDiffer]
 *    形成背压：高频爆发提交时后台在飞 diff 队列深度恒 ≤ 1，中间帧自动合并，最终帧必定 latch。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class ActiveListBackpressureAndDiffTest {

    private var previousSettings: Settings? = null

    @Before
    fun setUp() {
        previousSettings = Shaft.sSettings
        Shaft.sSettings = Settings()
    }

    @After
    fun tearDown() {
        Shaft.sSettings = previousSettings
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `activeDiff matches by subclass identity without cross type collisions`() {
        val illust = Illust(id = 1001L, title = "art", type = "illust", page_count = 1)
        val itemA = DownloadItem(illust, 0).apply { uuid = "1001" }
        val itemB = DownloadItem(illust, 0).apply { uuid = "1002" }

        val entryA1 = ActiveSnapshot.IllustEntry.of(itemA, stalledSeconds = 0)
        val entryA2 = entryA1.copy(nonius = 42, stalledSeconds = 2)
        val entryB = ActiveSnapshot.IllustEntry.of(itemB, stalledSeconds = 0)

        val ugoiraA = ActiveSnapshot.UgoiraEntry.of(
            UgoiraInFlight(rowId = 1001L, bean = illust, phase = UgoiraPhase.DOWNLOAD_ZIP)
        )
        val ugoiraB = ActiveSnapshot.UgoiraEntry.of(
            UgoiraInFlight(rowId = 1002L, bean = illust, phase = UgoiraPhase.ENCODE)
        )

        val pageKey = ImagePageSaver.PageKey(illustId = 1001L, page = 0)
        val singleA = ActiveSnapshot.SinglePageEntry(
            pageKey = pageKey,
            illust = illust,
            page = 0,
            state = ImagePageSaver.PageState.Saving(
                target = ImagePageSaver.Target.Original("https://example.invalid/1001_p0.png"),
                illust = illust,
                page = 0,
                percent = 12,
                bytesRead = 128L,
                totalBytes = 1024L,
            ),
        )
        val singleOther = singleA.copy(
            pageKey = ImagePageSaver.PageKey(illustId = 1001L, page = 1),
            page = 1,
        )

        assertTrue(ActiveDiff.areItemsTheSame(entryA1, entryA2))
        assertFalse(ActiveDiff.areContentsTheSame(entryA1, entryA2))
        assertFalse(ActiveDiff.areItemsTheSame(entryA1, entryB))

        assertTrue(ActiveDiff.areItemsTheSame(ugoiraA, ugoiraA.copy(phase = UgoiraPhase.ENCODE)))
        assertFalse(ActiveDiff.areItemsTheSame(ugoiraA, ugoiraB))

        assertTrue(ActiveDiff.areItemsTheSame(singleA, singleA.copy()))
        assertFalse(ActiveDiff.areItemsTheSame(singleA, singleOther))

        // 跨子类即便数字/字符串同为 1001 也绝不视为同一项
        assertFalse(ActiveDiff.areItemsTheSame(entryA1, ugoiraA))
        assertFalse(ActiveDiff.areItemsTheSame(entryA1, singleA))
        assertFalse(ActiveDiff.areItemsTheSame(ugoiraA, singleA))
    }

    @Test
    fun `conflated flow with submitListAndAwait keeps at most one diff queued`() {
        val pendingDiffs = ArrayDeque<Runnable>()
        var maxObservedQueueDepth = 0
        val manualExecutor = Executor { command ->
            pendingDiffs.add(command)
            if (pendingDiffs.size > maxObservedQueueDepth) {
                maxObservedQueueDepth = pendingDiffs.size
            }
        }
        val adapter = TestActiveListAdapter(manualExecutor)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val frames = MutableSharedFlow<List<ActiveSnapshot>>(
            replay = 1,
            extraBufferCapacity = 0,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

        try {
            scope.launch {
                frames.conflate().collect { list ->
                    adapter.submitListAndAwait(list)
                }
            }

            // 第 1 帧：mList == null 走快速路径同步 latch
            frames.tryEmit(snapshotList(progress = 1))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, pendingDiffs.size)
            assertEquals(1, (adapter.currentList.single() as ActiveSnapshot.IllustEntry).nonius)

            // 第 2 帧：触发 1 个异步 diff（滞留在 manualExecutor 中）
            frames.tryEmit(snapshotList(progress = 2))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, pendingDiffs.size)

            // 爆发式推送 48 帧高频进度：因为 collector 正在挂起等第 2 帧 latch，
            // AsyncListDiffer 后台队列深度必须严格 ≤ 1，不能堆积任何中间快照。
            for (p in 3..50) {
                frames.tryEmit(snapshotList(progress = p))
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, pendingDiffs.size)
            }

            // 放行第 2 帧的 diff → latch 完成后，合并后的最新帧（progress = 50）立刻进入下一轮 diff
            pendingDiffs.poll()!!.run()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, (adapter.currentList.single() as ActiveSnapshot.IllustEntry).nonius)
            assertEquals(1, pendingDiffs.size)

            // 放行最后一轮 diff → progress = 50 准确 latch，队列清空
            pendingDiffs.poll()!!.run()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, pendingDiffs.size)
            assertEquals(50, (adapter.currentList.single() as ActiveSnapshot.IllustEntry).nonius)
            assertEquals(1, maxObservedQueueDepth)
        } finally {
            scope.cancel()
        }
    }

    private fun snapshotList(progress: Int): List<ActiveSnapshot> {
        val illust = Illust(id = 42L, title = "batch", type = "illust", page_count = 1)
        val item = DownloadItem(illust, 0).apply {
            uuid = "item-42"
            nonius = progress
        }
        return listOf(ActiveSnapshot.IllustEntry.of(item, stalledSeconds = 0))
    }

    private class TestActiveListAdapter(
        backgroundExecutor: Executor,
    ) : ListAdapter<ActiveSnapshot, TestActiveListAdapter.VH>(
        AsyncDifferConfig.Builder(ActiveDiff)
            .setBackgroundThreadExecutor(backgroundExecutor)
            .build()
    ) {
        class VH(view: View) : RecyclerView.ViewHolder(view)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            throw UnsupportedOperationException("Not bound in diff test")

        override fun onBindViewHolder(holder: VH, position: Int) = Unit
    }
}
