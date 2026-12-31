package ceui.pixiv.download

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.core.DownloadItem
import ceui.pixiv.api.model.Illust
import ceui.pixiv.ui.bulk.UgoiraInFlight
import ceui.pixiv.ui.bulk.UgoiraPhase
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
    fun `only real transfers appear and unknown length stays indeterminate`() {
        val illust = Illust(id = 1500L, title = "Artwork", type = "illust", page_count = 2)
        val item = DownloadItem(illust, 1)
        val states = listOf(
            ImagePageSaver.PageState.Saving(ImagePageSaver.Target.Original("url"), illust, 0, 0),
            ImagePageSaver.PageState.Failed(ImagePageSaver.Target.Original("url"), illust, 1),
        )
        val animation = UgoiraInFlight(5, illust, UgoiraPhase.ENCODE)
        fun snapshot() = progressRows(listOf(item), listOf(animation), states)
        assertEquals(2, snapshot().size)
        item.state = DownloadItem.DownloadState.DOWNLOADING
        item.nonius = 37
        assertEquals(listOf(37, null, null), snapshot().map { it.percent })
        assertEquals("P2 · Artwork", snapshot().first().label)
        item.isPaused = true
        assertEquals(2, snapshot().size)
        item.isPaused = false
        item.state = DownloadItem.DownloadState.FAILED
        assertEquals(2, snapshot().size)
    }

    @Test
    fun `notification opens active tab and removes obsolete children`() {
        val app = RuntimeEnvironment.getApplication()
        val notifications = DownloadNotifications(app)
        val manager = app.getSystemService(NotificationManager::class.java)!!
        val first = TransferProgress("first", "First", 42)
        val other = TransferProgress("other", "Other", null)
        notifications.update(listOf(first, other))
        val active = manager.activeNotifications
        assertEquals(3, active.size)
        val children = active.filter { it.tag != null }.associate { it.tag to it.notification }
        assertTrue(children.getValue("other").extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertEquals(42, children.getValue("first").extras.getInt(Notification.EXTRA_PROGRESS))
        notifications.update(listOf(first.copy(percent = 68)))
        val single = manager.activeNotifications.single().notification
        assertEquals(68, single.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals("68% · First", single.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertFalse(single.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertFalse(single.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("First"))
        assertFalse(single.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("First"))
        val open = shadowOf(single.contentIntent).savedIntent
        assertEquals(TemplateActivity::class.java.name, open.component?.className)
        assertEquals(TemplateRoute.DOWNLOAD_MANAGER.key, open.getStringExtra(TemplateActivity.EXTRA_FRAGMENT))
        assertTrue(open.getBooleanExtra(DownloadManagerV3Fragment.EXTRA_SHOW_ACTIVE, false))
        assertEquals(DownloadService.PAUSE, shadowOf(single.actions.single().actionIntent).savedIntent.action)
    }
}
