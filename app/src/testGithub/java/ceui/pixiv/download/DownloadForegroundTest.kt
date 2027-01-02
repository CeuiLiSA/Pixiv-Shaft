package ceui.pixiv.download

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.core.DownloadItem
import ceui.pixiv.api.model.Illust
import ceui.pixiv.ui.download.DownloadManagerV3Fragment
import ceui.pixiv.ui.navigation.TemplateRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
        val pause = shadowOf(single.actions.single().actionIntent).savedIntent
        assertEquals(DownloadService.PAUSE, pause.action)
        assertEquals(DownloadService::class.java.name, pause.component?.className)
    }

    @Test
    fun `silent service status removes details and independent progress can be cancelled separately`() {
        val app = RuntimeEnvironment.getApplication()
        val notifications = DownloadNotifications(app)
        val manager = app.getSystemService(NotificationManager::class.java)!!
        notifications.update(DownloadProgress(0, 1, 48))
        notifications.showServiceStatus()

        val status = manager.activeNotifications.single().notification
        assertEquals(app.getString(R.string.download_foreground_status), status.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals(Notification.CATEGORY_SERVICE, status.category)
        assertEquals(0, status.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertFalse(status.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertTrue(status.actions.isNullOrEmpty())

        DownloadNotifications(app).run {
            update(DownloadProgress(0, 1, 51), DownloadNotifications.ORDINARY_ID)
            val ordinary = manager.activeNotifications.single { it.id == DownloadNotifications.ORDINARY_ID }.notification
            assertEquals(51, ordinary.extras.getInt(Notification.EXTRA_PROGRESS))
            assertEquals(30_000L, ordinary.timeoutAfter)
            assertTrue(ordinary.actions.isNullOrEmpty())
            cancelOrdinary()
        }
        assertEquals(DownloadNotifications.ID, manager.activeNotifications.single().id)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `app permission loss survives restart and dismissing it does not affect download preferences`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
            val notifications = app.getSystemService(NotificationManager::class.java)!!
            val manager = shadowOf(notifications)
            manager.setNotificationsEnabled(false)
            val settings = DownloadNotificationSettings(app)
            assertFalse(settings.state.first { it.ready }.showProgress)
            assertFalse(settings.hasPendingLossNotice())
            // Android settings can list the channel before a download or permission request.
            val channel = requireNotNull(notifications.getNotificationChannel(DownloadNotificationSettings.CHANNEL_ID))
            assertEquals(app.getString(R.string.dlmgr_title), channel.name)
            assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)

            manager.setNotificationsEnabled(true)
            settings.refresh()
            assertTrue(settings.state.first { it.showProgress }.keepAlive)

            settings.setKeepAlive(false)
            assertTrue(settings.state.value.showProgress)
            settings.setProgressEnabled(false)
            settings.setKeepAlive(true)
            assertFalse(settings.state.value.showProgress)
            notifications.createNotificationChannel(
                NotificationChannel(
                    DownloadNotificationSettings.CHANNEL_ID,
                    "Downloads",
                    NotificationManager.IMPORTANCE_NONE,
                ),
            )
            settings.refresh()
            settings.state.first { it.access == DownloadNotificationSettings.Access.CHANNEL_SETTINGS }
            assertFalse(settings.hasPendingLossNotice())

            manager.setNotificationsEnabled(false)
            settings.refresh()
            val blocked = settings.state.first { it.access == DownloadNotificationSettings.Access.APP_SETTINGS }
            assertTrue(blocked.keepAlive)
            assertTrue(settings.hasPendingLossNotice())

            val restarted = DownloadNotificationSettings(app)
            assertTrue(restarted.state.first { it.ready }.keepAlive)
            assertTrue(restarted.hasPendingLossNotice())
            restarted.finishLossNotice()
            assertFalse(restarted.hasPendingLossNotice())

            manager.setNotificationsEnabled(true)
            restarted.onPermissionResult(
                granted = true,
                rationaleBefore = false,
                rationaleAfter = false,
                enableProgressOnGrant = false,
            )
            val restored = restarted.state.first { it.access == DownloadNotificationSettings.Access.CHANNEL_SETTINGS }
            assertTrue(restored.keepAlive)
            assertFalse(restored.progressEnabled)
            assertFalse(restarted.hasPendingLossNotice())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Config(sdk = [33])
    @Test
    fun `android 13 revocation routes to app settings and user fixed denials break out of request loop`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val app = RuntimeEnvironment.getApplication()
            val notifications = app.getSystemService(NotificationManager::class.java)!!
            shadowOf(notifications).setNotificationsEnabled(true)
            shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

            val settings = DownloadNotificationSettings(app)
            assertEquals(
                DownloadNotificationSettings.Access.REQUEST,
                settings.state.first { it.ready }.access,
            )
            assertFalse(settings.hasPendingLossNotice())

            // First swipe-away from intro dialog keeps one retry chance in download settings.
            settings.onPermissionResult(
                granted = false,
                rationaleBefore = false,
                rationaleAfter = false,
                enableProgressOnGrant = true,
                allowRetryOnDismiss = true,
            )
            runCurrent()
            assertEquals(DownloadNotificationSettings.Access.REQUEST, settings.state.value.access)

            // First explicit denial (rationale becomes true) still allows requesting once more.
            settings.onPermissionResult(
                granted = false,
                rationaleBefore = false,
                rationaleAfter = true,
                enableProgressOnGrant = true,
                allowRetryOnDismiss = false,
            )
            runCurrent()
            assertEquals(DownloadNotificationSettings.Access.REQUEST, settings.state.value.access)

            // Silent USER_FIXED denial from download settings (rationale false -> false) must switch to app settings.
            settings.onPermissionResult(
                granted = false,
                rationaleBefore = false,
                rationaleAfter = false,
                enableProgressOnGrant = true,
                allowRetryOnDismiss = false,
            )
            assertEquals(
                DownloadNotificationSettings.Access.APP_SETTINGS,
                settings.state.first { it.access == DownloadNotificationSettings.Access.APP_SETTINGS }.access,
            )

            // Granting permission clears OPEN_SETTINGS and records authorization.
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            settings.refresh()
            assertEquals(
                DownloadNotificationSettings.Access.AVAILABLE,
                settings.state.first { it.access == DownloadNotificationSettings.Access.AVAILABLE }.access,
            )
            assertFalse(settings.hasPendingLossNotice())

            // Revoking permission in system settings immediately routes to APP_SETTINGS across restarts.
            shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            settings.refresh()
            assertEquals(
                DownloadNotificationSettings.Access.APP_SETTINGS,
                settings.state.first { it.access == DownloadNotificationSettings.Access.APP_SETTINGS }.access,
            )
            assertTrue(settings.hasPendingLossNotice())

            val restarted = DownloadNotificationSettings(app)
            assertEquals(
                DownloadNotificationSettings.Access.APP_SETTINGS,
                restarted.state.first { it.ready }.access,
            )
            assertTrue(restarted.hasPendingLossNotice())

            // Restoring permission clears loss notice and returns to AVAILABLE.
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            restarted.refresh()
            assertEquals(
                DownloadNotificationSettings.Access.AVAILABLE,
                restarted.state.first { it.access == DownloadNotificationSettings.Access.AVAILABLE }.access,
            )
            assertFalse(restarted.hasPendingLossNotice())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `openSystemSettings falls back across channel app and details intents without crashing`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
            val settings = DownloadNotificationSettings(app)

            val triedChannel = mutableListOf<String?>()
            val channelFallbackHost = object : Activity() {
                override fun startActivity(intent: Intent) {
                    triedChannel.add(intent.action)
                    if (intent.action == Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS) {
                        throw ActivityNotFoundException("No channel settings")
                    }
                }
            }
            settings.openSystemSettings(channelFallbackHost, DownloadNotificationSettings.Access.CHANNEL_SETTINGS)
            assertEquals(
                listOf(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, Settings.ACTION_APP_NOTIFICATION_SETTINGS),
                triedChannel,
            )

            val triedDetails = mutableListOf<Intent>()
            val detailsFallbackHost = object : Activity() {
                override fun startActivity(intent: Intent) {
                    triedDetails.add(intent)
                    if (intent.action != Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
                        throw ActivityNotFoundException("No notification settings")
                    }
                }
            }
            settings.openSystemSettings(detailsFallbackHost, DownloadNotificationSettings.Access.CHANNEL_SETTINGS)
            assertEquals(
                listOf(
                    Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS,
                    Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                ),
                triedDetails.map { it.action },
            )
            assertEquals("package:${app.packageName}", triedDetails.last().data?.toString())

            val unavailableHost = object : Activity() {
                override fun startActivity(intent: Intent) = throw ActivityNotFoundException("Unavailable")
            }
            settings.openSystemSettings(unavailableHost, DownloadNotificationSettings.Access.APP_SETTINGS)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
