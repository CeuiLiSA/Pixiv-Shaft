package ceui.pixiv.download

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.core.DownloadItem
import ceui.pixiv.api.model.Illust
import ceui.pixiv.ui.download.DownloadManagerV3Fragment
import ceui.pixiv.ui.navigation.TemplateRoute
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class DownloadForegroundTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `start immediately and stay foreground between pages but stop when idle`() = runTest {
        val work = MutableStateFlow(false)
        val events = mutableListOf<Boolean>()
        backgroundScope.launch { work.keepAcrossHandoff().collect { events.add(it) } }
        runCurrent()
        work.value = true
        runCurrent()
        assertEquals(listOf(true), events)
        work.value = false
        advanceTimeBy(1_000)
        work.value = true
        advanceTimeBy(2_000)
        assertEquals(listOf(true), events)
        work.value = false
        advanceTimeBy(1_501)
        assertEquals(listOf(true, false), events)
    }

    @Test
    fun `queue counts works including animations once and saves count only while running`() {
        val illust = Illust(id = 1500L, title = "Artwork", type = "illust", page_count = 2)
        val batch = List(2) { DownloadItem(illust, it).apply { isSilent = true } }
        val direct = DownloadItem(illust, 0).apply { nonius = 37 }
        val target = ImagePageSaver.Target.Original("url")
        val states = listOf(
            ImagePageSaver.PageState.Saving(target, illust, 0, 54),
            ImagePageSaver.PageState.Paused(target, illust, 1, 22),
            ImagePageSaver.PageState.Failed(target, illust, 2),
        )
        val mixed = downloadProgress(12, 6, batch + direct, states)!!
        assertEquals(DownloadProgress(12, 8), mixed)
        assertEquals(20L, mixed.total)
        assertEquals(60, mixed.percent)
        assertEquals(DownloadProgress(12, 9), downloadProgress(12, 7, batch + direct, states))
        assertEquals(DownloadProgress(19, 1), downloadProgress(19, 0, listOf(direct), emptyList()))
        assertEquals(DownloadProgress(0, 1, 37), downloadProgress(0, 0, listOf(direct), emptyList()))
        assertEquals(DownloadProgress(0, 1, 54), downloadProgress(0, 0, emptyList(), states))
        assertNull(downloadProgress(20, 0, emptyList(), states.drop(1)))
    }

    @Test
    fun `a single released page shows file progress without counting the paused batch`() {
        val illust = Illust(id = 1500L, title = "Artwork", type = "illust", page_count = 2)
        val page = DownloadItem(illust, 0).apply {
            isSilent = true
            nonius = 47
        }
        assertEquals(DownloadProgress(0, 1, 47), downloadProgress(0, 0, listOf(page), emptyList()))
        assertEquals(DownloadProgress(0, 1), downloadProgress(0, 1, listOf(page), emptyList()))
        val single = DownloadItem(illust.copy(page_count = 1), 0).apply {
            isSilent = true
            nonius = 52
        }
        assertEquals(DownloadProgress(0, 1, 52), downloadProgress(0, 1, listOf(single), emptyList()))
    }

    @Test
    fun `one stable notification shows total completed and remaining and opens active tab`() {
        val app = RuntimeEnvironment.getApplication()
        val notifications = DownloadNotifications(app)
        val manager = app.getSystemService(NotificationManager::class.java)!!
        notifications.update(DownloadProgress(12, 8))
        val batch = manager.activeNotifications.single()
        assertNull(batch.tag)
        assertNull(batch.notification.group)
        assertEquals(DownloadNotifications.ID, batch.id)
        assertTrue(batch.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(60, batch.notification.extras.getInt(Notification.EXTRA_PROGRESS))
        val title = app.getString(R.string.download_progress_items, 20, 12, 8)
        assertEquals(title, batch.notification.extras.getCharSequence(Notification.EXTRA_TITLE))
        notifications.update(null)
        assertEquals(title, manager.activeNotifications.single().notification.extras.getCharSequence(Notification.EXTRA_TITLE))
        notifications.update(DownloadProgress(19, 1))
        val last = manager.activeNotifications.single()
        assertEquals(batch.key, last.key)
        assertEquals(batch.notification.`when`, last.notification.`when`)
        assertEquals(95, last.notification.extras.getInt(Notification.EXTRA_PROGRESS))
        notifications.update(DownloadProgress(0, 1, 68))
        val single = manager.activeNotifications.single().notification
        assertEquals(68, single.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(app.getString(R.string.download_progress_single, 68, 32), single.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertFalse(single.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertEquals(app.getString(R.string.now_downloading), single.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE))
        val open = shadowOf(single.contentIntent).savedIntent
        assertEquals(TemplateActivity::class.java.name, open.component?.className)
        assertEquals(TemplateRoute.DOWNLOAD_MANAGER.key, open.getStringExtra(TemplateActivity.EXTRA_FRAGMENT))
        assertTrue(open.getBooleanExtra(DownloadManagerV3Fragment.EXTRA_SHOW_ACTIVE, false))
        assertEquals(DownloadService.PAUSE, shadowOf(single.actions.single().actionIntent).savedIntent.action)
    }
}
