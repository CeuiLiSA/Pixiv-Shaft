package ceui.pixiv.ui.detail

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.ResultReceiver
import android.os.SystemClock
import androidx.core.content.IntentCompat
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.activities.ImageDetailActivity
import ceui.pixiv.snapshot.AutoSnapshotEngine
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

/**
 * 详情页自动快照计时凭证的生命周期规则。这些规则只有真机旋屏 / 横滑才碰得到，
 * 回归了也不会崩，只会悄悄多触发或漏触发自动快照。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ArtworkAutoSnapshotTrackerTest {

    private class FakeEngine : ArtworkAutoSnapshotTracker.Engine {
        val calls = mutableListOf<String>()
        var lastVisit: AutoSnapshotEngine.ArtworkVisit? = null

        override fun visible(illustId: Long, type: String?, pageCount: Int, countAsEntry: Boolean) =
            AutoSnapshotEngine.ArtworkVisit(illustId, SystemClock.elapsedRealtime()).also {
                lastVisit = it
                calls += "visible(entry=$countAsEntry)"
            }

        override fun suspended(visit: AutoSnapshotEngine.ArtworkVisit) {
            calls += "suspended"
        }

        override fun resumed(visit: AutoSnapshotEngine.ArtworkVisit) {
            calls += "resumed"
        }

        override fun left(visit: AutoSnapshotEngine.ArtworkVisit, evaluate: Boolean) {
            calls += "left(evaluate=$evaluate)"
        }
    }

    private val engine = FakeEngine()
    private val tracker = ArtworkAutoSnapshotTracker(engine)

    @Test
    fun `进二级大图页再回来不重开表也不重复计进入`() {
        tracker.onResume(1L, null)
        tracker.onPause(hostStillResumed = false) // 宿主自己先 paused:被半透明层盖住
        tracker.onResume(1L, null)
        assertEquals(listOf("visible(entry=true)"), engine.calls)
    }

    @Test
    fun `切后台结算并评估, 回来重开表但不再计进入`() {
        tracker.onResume(1L, null)
        tracker.onPause(hostStillResumed = false)
        tracker.onStop(changingConfigurations = false)
        tracker.onResume(1L, null)
        assertEquals(
            listOf("visible(entry=true)", "left(evaluate=true)", "visible(entry=false)"),
            engine.calls,
        )
    }

    @Test
    fun `旋屏只结算不评估, 重建后的新实例也不再计进入`() {
        tracker.onResume(1L, null)
        tracker.onPause(hostStillResumed = false)
        tracker.onStop(changingConfigurations = true)
        val saved = Bundle().also { tracker.save(it) }

        val rebuilt = ArtworkAutoSnapshotTracker(engine).apply { restore(saved) }
        rebuilt.onResume(1L, null)
        assertEquals(
            listOf("visible(entry=true)", "left(evaluate=false)", "visible(entry=false)"),
            engine.calls,
        )
    }

    @Test
    fun `横滑降级的页旋屏照样评估`() {
        tracker.onResume(1L, null)
        tracker.onPause(hostStillResumed = true) // 宿主还 RESUMED:本页被横滑降级
        tracker.onStop(changingConfigurations = true)
        assertEquals(
            listOf("visible(entry=true)", "suspended", "left(evaluate=true)"),
            engine.calls,
        )
    }

    @Test
    fun `滑回来后降级标记清掉, 旋屏回到只结算`() {
        tracker.onResume(1L, null)
        tracker.onPause(hostStillResumed = true)
        tracker.onResume(1L, null)
        tracker.onStop(changingConfigurations = true)
        assertEquals("left(evaluate=false)", engine.calls.last())
    }

    @Test
    fun `凭证只结算一次, onStop 之后的 onDestroyView 是空操作`() {
        tracker.onResume(1L, null)
        tracker.onStop(changingConfigurations = false)
        tracker.onDestroyView()
        assertEquals(1, engine.calls.count { it.startsWith("left") })
    }

    @Test
    fun `视口同步只在 RESUMED 时生效, 且没有凭证时不去遍历视口`() {
        var probed = 0
        tracker.syncViewport(isResumed = true) { probed++; true }
        assertEquals(0, probed)

        tracker.onResume(1L, null)
        tracker.syncViewport(isResumed = false) { probed++; false }
        tracker.syncViewport(isResumed = true) { probed++; false }
        tracker.syncViewport(isResumed = true) { probed++; true }
        assertEquals(2, probed)
        assertEquals(listOf("visible(entry=true)", "suspended", "resumed"), engine.calls)
    }

    @Test
    fun `二级大图出图状态驱动一级凭证权重, 返回一级后忽略迟到回调`() {
        val mainLooper = shadowOf(Looper.getMainLooper())
        tracker.onResume(1L, null)
        val visit = checkNotNull(engine.lastVisit)

        val intent = Intent()
        tracker.attachViewerVisit(intent)
        val receiver = IntentCompat.getParcelableExtra(
            intent,
            ImageDetailActivity.EXTRA_SNAPSHOT_VIEWER_VISIBILITY,
            ResultReceiver::class.java,
        )
        assertNotNull(receiver)

        // Robolectric 的 ShadowResultReceiver 会绕过跨 Parcel 反序列化后的 mReceiver；
        // 直接走框架真实实现，验证 Parcel 往返与旧回调丢弃。
        @Suppress("DEPRECATION")
        val realReceiver = Shadow.directlyOn(receiver!!, ResultReceiver::class.java)
        realReceiver.send(Activity.RESULT_CANCELED, null)
        mainLooper.idle()
        mainLooper.idleFor(Duration.ofSeconds(4))

        realReceiver.send(Activity.RESULT_OK, null)
        mainLooper.idle()
        mainLooper.idleFor(Duration.ofSeconds(6))

        // 返回一级后旧 receiver 作废，迟到的 RESULT_CANCELED 不再改写权重。
        tracker.onResume(1L, null)
        realReceiver.send(Activity.RESULT_CANCELED, null)
        mainLooper.idle()
        mainLooper.idleFor(Duration.ofSeconds(2))

        val dwell = checkNotNull(visit.finish(SystemClock.elapsedRealtime()))
        assertEquals(12_000L, dwell.elapsedMs)
        assertEquals(8_000L, dwell.effectiveMs)
    }

    @Test
    fun `无可见页图时按调用方指定的空权重回退`() {
        val recyclerView = RecyclerView(RuntimeEnvironment.getApplication())
        assertEquals(1f, recyclerView.visiblePageWeight { null }, 0f)
        assertEquals(0f, recyclerView.visiblePageWeight(emptyWeight = 0f) { null }, 0f)
    }
}
