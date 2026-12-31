package ceui.pixiv.download

import android.app.Notification
import android.app.NotificationManager
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ceui.lisa.R
import ceui.lisa.core.DownloadItem
import ceui.lisa.core.Manager
import ceui.lisa.core.ManagerReactive
import ceui.pixiv.api.model.Illust
import ceui.pixiv.testing.HiltTestHostActivity
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 用可控的页状态驱动真实系统服务，不需要登录、访问 Pixiv 或向相册写文件。 */
@RunWith(AndroidJUnit4::class)
class DownloadServiceTest {
    @Test
    fun notificationFollowsBackgroundHandoffAndPause() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val notifications = context.getSystemService(NotificationManager::class.java)!!
        assumeTrue(notifications.areNotificationsEnabled())
        val manager = Manager.get()
        assumeTrue(manager.content.isEmpty())
        val work = Illust(id = 1500L, title = "Test download", type = "illust", page_count = 2)
        val first = DownloadItem(work, 0)
        val next = DownloadItem(work, 1)
        fun current(): Notification? {
            val active = notifications.activeNotifications.filter { it.id == DownloadNotifications.ID }
            assertTrue("Unexpected child notifications", active.size <= 1 && active.all { it.tag == null })
            return active.singleOrNull()?.notification
        }

        fun show(item: DownloadItem, percent: Int) {
            item.nonius = percent
            item.state = DownloadItem.DownloadState.DOWNLOADING
            if (item !in manager.content) manager.content.add(item)
            ManagerReactive.invalidate()
        }

        ActivityScenario.launch(HiltTestHostActivity::class.java).use { scenario ->
            try {
                scenario.onActivity {
                    show(first, 25)
                    manager.triggerPump()
                }
                await { current()?.extras?.getInt(Notification.EXTRA_PROGRESS) == 25 }
                assertTrue(current()!!.flags and Notification.FLAG_FOREGROUND_SERVICE != 0)
                val started = current()!!.`when`
                scenario.onActivity { show(next, 10) }
                val title = context.getString(R.string.download_progress_items, 2, 0, 2)
                await { current()?.extras?.getCharSequence(Notification.EXTRA_TITLE) == title }
                assertTrue(current()!!.`when` == started)
                scenario.onActivity { assertTrue(it.moveTaskToBack(true)) }
                // 上一页移出后，写下载记录 / EXIF 仍可能占用数秒，下一页已排队但还没派发。
                next.state = DownloadItem.DownloadState.INIT
                next.nonius = 0
                manager.content.remove(first)
                ManagerReactive.invalidate()
                SystemClock.sleep(2_500)
                assertTrue("Pending page lost its foreground service", current() != null)
                show(next, 75)
                await { current()?.extras?.getInt(Notification.EXTRA_PROGRESS) == 75 }
                assertTrue(current()!!.`when` == started)
                current()!!.actions.single().actionIntent.send()
                await { next.isPaused && current() == null }
            } finally {
                manager.content.removeAll(listOf(first, next))
                manager.pumpAvailableSlots()
                ManagerReactive.invalidate()
            }
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
        assertTrue(condition())
    }
}
