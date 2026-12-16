package ceui.lisa.fragments

import android.content.Intent
import android.graphics.Rect
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.viewpager.widget.ViewPager
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.database.AppDatabase
import ceui.lisa.utils.Local
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.history.HistoryDeviceDialog
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.witstudio.dialog.WitDialog
import com.google.android.material.snackbar.BaseTransientBottomBar
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistoryLocalFirstUiTest {
    @Test
    fun deviceTimelineRendersWorkSearchAndUserTabFromRoom() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dao = AppDatabase.getAppDatabase(context).localHistoryDao()
        val time = System.currentTimeMillis() + 60_000
        val illust = HistoryRecord(0, "illust", 9_876_543_210_001L, time, "Fixture artwork", """{"id":9876543210001,"type":"illust","title":"Fixture artwork"}""")
        val user = HistoryRecord(0, "user", 9_876_543_210_002L, time, "Fixture artist", """{"id":9876543210002,"name":"Fixture artist"}""")
        val works = listOf(illust) + (1..35).map { offset ->
            val id = illust.targetId - offset
            val title = "Fixture artwork page $offset"
            illust.copy(targetId = id, title = title, payload = """{"id":$id,"type":"illust","title":"$title"}""")
        }
        works.forEach { dao.record(it, null) }
        dao.record(user, null)
        val intent = Intent(context, TemplateActivity::class.java)
            .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.HISTORY.key)
        try {
            ActivityScenario.launch<TemplateActivity>(intent).use { scenario ->
                scenario.onActivity { activity ->
                    val search = ViewModelProvider(activity)[HistorySearchSharedViewModel::class.java]
                    if (!search.deviceMode.value) search.switchDeviceMode()
                }
                awaitText(scenario, "Fixture artwork")
                scenario.onActivity { activity ->
                    assertHistoryListAnimation(historyTab(activity, 0))
                    artworkList(activity).scrollToPosition(29)
                }
                awaitAdapterCount(scenario, 36)
                scenario.onActivity { activity -> artworkList(activity).scrollToPosition(35) }
                awaitText(scenario, "Fixture artwork page 35")
                scenario.onActivity { activity ->
                    ViewModelProvider(activity)[HistorySearchSharedViewModel::class.java].setQuery("unmatched fixture")
                }
                awaitText(scenario, "Fixture artwork", present = false)
                scenario.onActivity { activity ->
                    ViewModelProvider(activity)[HistorySearchSharedViewModel::class.java].setQuery(null)
                    activity.findViewById<ViewPager>(R.id.view_pager).setCurrentItem(2, false)
                }
                awaitText(scenario, "Fixture artist")
                scenario.onActivity { activity -> assertHistoryListAnimation(historyTab(activity, 2)) }
            }
        } finally {
            works.forEach { dao.delete(0, it.targetType, it.targetId) }
            dao.delete(0, user.targetType, user.targetId)
        }
    }

    @Test
    fun cloudHistorySwitchStaysOffWithoutAnAccount() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Use a disposable test installation", SessionManager.loggedInUid == 0L)
        val settings = Shaft.sSettings
        val originallyEnabled = settings.isCloudHistorySync
        val originallyShown = settings.isCloudHistoryConsentShown
        instrumentation.runOnMainSync {
            settings.isCloudHistorySync = true
            settings.isCloudHistoryConsentShown = false
        }
        val context = instrumentation.targetContext
        val intent = Intent(context, TemplateActivity::class.java)
            .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.SETTINGS_CATEGORY.key)
            .putExtra(SettingsCatalog.EXTRA_CATEGORY, SettingsCatalog.BROWSING.key)
        try {
            ActivityScenario.launch<TemplateActivity>(intent).use { scenario ->
                scenario.onActivity { activity ->
                    val toggle = activity.findViewById<SwitchCompat>(R.id.cloud_history_sync)
                    assertFalse(toggle.isChecked)
                    assertFalse(settings.isCloudHistoryConsentShown)
                    toggle.performClick()
                    assertFalse(toggle.isChecked)
                    assertFalse(settings.isCloudHistoryConsentShown)
                }
            }
        } finally {
            instrumentation.runOnMainSync {
                settings.isCloudHistorySync = originallyEnabled
                settings.isCloudHistoryConsentShown = originallyShown
                Local.setSettings(settings)
            }
        }
    }

    @Test
    fun deviceDialogOffersCodeEntryAndClosesOnAccountSwitch() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Use a disposable test installation", SessionManager.loggedInUid == 0L)
        val syntheticUid = 48_730_011L
        val context = instrumentation.targetContext
        val intent = Intent(context, TemplateActivity::class.java)
            .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.HISTORY.key)
        instrumentation.runOnMainSync {
            SessionManager.updateSession(AccountResponse(user = User(id = syntheticUid)))
        }
        try {
            ActivityScenario.launch<TemplateActivity>(intent).use { scenario ->
                scenario.onActivity { activity ->
                    showDeviceDialog(activity, syntheticUid)
                }

                awaitDeviceDialog(scenario) { dialog ->
                    dialog.findViewById<TextView>(R.id.history_device_primary)?.text?.toString() ==
                        context.getString(R.string.history_device_enter_pair)
                }
                scenario.onActivity { activity ->
                    val dialog = requireNotNull(deviceDialog(activity))
                    val windowDialog = dialog.requireDialog()
                    assertTrue(windowDialog is WitDialog)
                    assertTrue(windowDialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                    val footer = requireNotNull(windowDialog.findViewById<TextView>(R.id.history_device_back))
                    assertEquals(AppCompatButton::class.java, footer.javaClass)
                    assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, footer.layoutParams.width)
                    assertEquals(context.getString(R.string.history_device_close), footer.text.toString())
                    // This server supports saved codes but does not advertise email recovery.
                    assertFalse(windowDialog.findViewById<View>(R.id.history_device_email_recovery).isShown)
                    val help = windowDialog.findViewById<View>(R.id.history_device_admin_recovery_toggle)
                    val hint = windowDialog.findViewById<TextView>(R.id.history_device_admin_recovery_hint)
                    assertTrue(help.isShown)
                    assertFalse(hint.isShown)
                    help.performClick()
                    assertTrue(hint.isShown)
                    assertTrue(hint.text.contains(syntheticUid.toString()))
                    help.performClick()
                    assertFalse(hint.isShown)
                    assertFalse(dialog.isCancelable)
                    val outside = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_OUTSIDE, 0f, 0f, 0)
                    try {
                        windowDialog.onTouchEvent(outside)
                    } finally {
                        outside.recycle()
                    }
                    assertTrue(windowDialog.isShowing)
                }
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                awaitDeviceDialog(scenario) { dialog ->
                    dialog.findViewById<View>(R.id.history_device_primary)?.isShown == true
                }
                scenario.onActivity { activity ->
                    requireNotNull(deviceDialog(activity)).requireDialog()
                        .findViewById<View>(R.id.history_device_primary).performClick()
                }
                awaitDeviceDialog(scenario) { dialog ->
                    dialog.findViewById<EditText>(R.id.history_device_input)?.isShown == true
                }
                scenario.onActivity { activity ->
                    val dialog = requireNotNull(deviceDialog(activity)).requireDialog()
                    dialog.findViewById<EditText>(R.id.history_device_input).setText("123")
                    dialog.findViewById<View>(R.id.history_device_primary).performClick()
                }
                awaitDeviceDialog(scenario) { dialog ->
                    dialog.findViewById<TextView>(R.id.history_device_error)?.text?.toString() ==
                        context.getString(R.string.history_device_check_input)
                }
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                awaitDeviceDialog(scenario) { dialog ->
                    val input = dialog.findViewById<EditText>(R.id.history_device_input)
                    input?.isShown == true && input.text.toString() == "123" &&
                        dialog.findViewById<TextView>(R.id.history_device_input_label)?.text?.toString() ==
                        context.getString(R.string.history_device_pair_label) &&
                        dialog.findViewById<TextView>(R.id.history_device_back)?.text?.toString() ==
                        context.getString(R.string.history_device_back)
                }
                scenario.onActivity { activity ->
                    requireNotNull(deviceDialog(activity)).requireDialog()
                        .findViewById<View>(R.id.history_device_back).performClick()
                }
                awaitDeviceDialog(scenario) { dialog ->
                    dialog.findViewById<View>(R.id.history_device_secondary)?.isShown == true
                }
                scenario.onActivity { activity ->
                    requireNotNull(deviceDialog(activity)).requireDialog()
                        .findViewById<View>(R.id.history_device_secondary).performClick()
                }
                awaitDeviceDialog(scenario) { dialog ->
                    val input = dialog.findViewById<EditText>(R.id.history_device_input)
                    input != null && input.hint?.toString() == context.getString(R.string.history_device_recovery_label) &&
                        input.text.isNullOrEmpty() &&
                        dialog.findViewById<TextView>(R.id.history_device_primary)?.text?.toString() ==
                        context.getString(R.string.history_device_restore_action)
                }
                scenario.onActivity { activity ->
                    val dialog = requireNotNull(deviceDialog(activity)).requireDialog()
                    dialog.findViewById<EditText>(R.id.history_device_input).setText("12345678")
                    dialog.findViewById<View>(R.id.history_device_primary).performClick()
                }
                awaitDeviceDialog(scenario) { dialog ->
                    dialog.findViewById<TextView>(R.id.history_device_error)?.text?.toString() ==
                        context.getString(R.string.history_device_check_input)
                }
                scenario.onActivity { activity ->
                    requireNotNull(deviceDialog(activity)).requireDialog()
                        .findViewById<View>(R.id.history_device_back).performClick()
                }
                awaitDeviceDialog(scenario) { dialog ->
                    dialog.findViewById<TextView>(R.id.history_device_back)?.text?.toString() ==
                        context.getString(R.string.history_device_close)
                }
                scenario.onActivity { activity ->
                    requireNotNull(deviceDialog(activity)).requireDialog()
                        .findViewById<View>(R.id.history_device_back).performClick()
                }
                awaitDeviceDialogClosed(scenario)
                scenario.onActivity { activity -> showDeviceDialog(activity, syntheticUid) }
                awaitDeviceDialog(scenario) { dialog ->
                    dialog.findViewById<View>(R.id.history_device_primary)?.isShown == true
                }
                instrumentation.runOnMainSync {
                    SessionManager.updateSession(AccountResponse(user = User(id = syntheticUid + 1)))
                }
                awaitDeviceDialogClosed(scenario)
            }
        } finally {
            instrumentation.runOnMainSync { SessionManager.updateSession(null) }
        }
    }

    @Test
    fun cloudUnavailableBarWrapsAndSeparatesCloseDetailsAndRetry() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val intent = Intent(context, TemplateActivity::class.java)
            .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.HISTORY.key)
        val attempts = AtomicInteger()
        ActivityScenario.launch<TemplateActivity>(intent).use { scenario ->
            lateinit var bar: HistoryUnavailableBar
            var timesShown = 0
            scenario.onActivity { activity ->
                val parent = activity.findViewById<ViewGroup>(android.R.id.content)
                bar = HistoryUnavailableBar(parent, HistoryNoticeReason.Service, onAction = { attempts.incrementAndGet() })
                    .addCallback(object : BaseTransientBottomBar.BaseCallback<HistoryUnavailableBar>() {
                        override fun onShown(bar: HistoryUnavailableBar) {
                            timesShown += 1
                        }
                    })
                val message = bar.view.findViewById<TextView>(R.id.history_cloud_notice_message)
                assertEquals(activity.getString(R.string.history_cloud_retry), message.text.toString())
                message.text = List(5) { message.text }.joinToString(" ")
                bar.show()
            }
            awaitUi { timesShown == 1 }
            scenario.onActivity {
                val message = bar.view.findViewById<TextView>(R.id.history_cloud_notice_message)
                val details = bar.view.findViewById<View>(R.id.history_cloud_notice_details)
                val close = bar.view.findViewById<View>(R.id.history_cloud_notice_close)
                assertTrue("Long messages should wrap", message.lineCount > 1)
                val messageBounds = Rect()
                val detailBounds = Rect()
                val closeBounds = Rect()
                assertTrue(message.getGlobalVisibleRect(messageBounds))
                assertTrue(details.getGlobalVisibleRect(detailBounds))
                assertTrue(close.getGlobalVisibleRect(closeBounds))
                assertFalse(Rect.intersects(messageBounds, closeBounds))
                assertFalse(Rect.intersects(detailBounds, closeBounds))
                assertFalse(Rect.intersects(messageBounds, detailBounds))
                details.performClick()
            }

            val explanation = context.getString(R.string.history_cloud_retry_details)
            val explainAction = context.getString(R.string.history_cloud_what_happened)
            val closeAction = context.getString(R.string.history_device_close)
            val retryAction = context.getString(R.string.history_cloud_retry_action)
            awaitWindowText(explanation)
            awaitWindowText(closeAction, click = true)
            awaitUi { !bar.isExplaining && bar.view.isShown }
            assertEquals(0, attempts.get())

            awaitWindowText(explainAction, click = true)
            awaitWindowText(explanation)
            awaitWindowText(retryAction, click = true)
            awaitUi { !bar.view.isShown && attempts.get() == 1 }

            scenario.onActivity { bar.show() }
            awaitUi { timesShown == 2 }
            scenario.onActivity {
                bar.view.findViewById<View>(R.id.history_cloud_notice_close).performClick()
            }
            awaitUi { !bar.view.isShown }
            assertEquals(1, attempts.get())
        }
    }

    @Test
    fun historyPermissionNoticeExplainsRecoveryAndOpensDeviceAccess() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, TemplateActivity::class.java)
            .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.HISTORY.key)
        ActivityScenario.launch<TemplateActivity>(intent).use { scenario ->
            lateinit var bar: HistoryUnavailableBar
            var openedRecovery = false
            scenario.onActivity { activity ->
                val parent = activity.findViewById<ViewGroup>(android.R.id.content)
                bar = HistoryUnavailableBar(parent, HistoryNoticeReason.Permission, onAction = { openedRecovery = true })
                assertEquals(
                    activity.getString(R.string.history_cloud_permission_required),
                    bar.view.findViewById<TextView>(R.id.history_cloud_notice_message).text.toString()
                )
                bar.show()
            }
            awaitUi { bar.view.isShown }
            scenario.onActivity { bar.view.findViewById<View>(R.id.history_cloud_notice_details).performClick() }
            awaitWindowText(context.getString(R.string.history_cloud_permission_details))
            val retryLabel = context.getString(R.string.history_cloud_retry_action)
            val root = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow)
            assertTrue(root.findAccessibilityNodeInfosByText(retryLabel).isEmpty())
            awaitWindowText(context.getString(R.string.history_device_access), click = true)
            awaitUi { openedRecovery && !bar.isExplaining }
        }
    }

    private fun awaitWindowText(text: String, click: Boolean = false) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        repeat(100) {
            val nodes = automation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text).orEmpty()
            if (nodes.any {
                    it.text?.toString() == text && it.isVisibleToUser &&
                        (!click || it.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                }
            ) {
                return
            }
            Thread.sleep(50)
        }
        throw AssertionError("Expected window text: $text")
    }

    private fun awaitUi(predicate: () -> Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        repeat(100) {
            var ready = false
            instrumentation.runOnMainSync { ready = predicate() }
            if (ready) return
            Thread.sleep(50)
        }
        throw AssertionError("Expected the history notice to reach its next state")
    }

    private fun showDeviceDialog(activity: TemplateActivity, uid: Long) {
        val tabs = activity.supportFragmentManager.fragments.filterIsInstance<FragmentHistoryTabs>().single()
        val owner = tabs.history.viewer.value
        assertEquals(uid, owner.uid)
        HistoryDeviceDialog.newInstance(owner, recovery = true)
            .showNow(tabs.childFragmentManager, HistoryDeviceDialog.TAG)
    }

    private fun awaitDeviceDialogClosed(scenario: ActivityScenario<TemplateActivity>) {
        repeat(100) {
            var closed = false
            scenario.onActivity { closed = deviceDialog(it) == null }
            if (closed) return
            Thread.sleep(50)
        }
        assertTrue("Expected the history device dialog to close", false)
    }

    private fun deviceDialog(activity: TemplateActivity): HistoryDeviceDialog? =
        activity.supportFragmentManager.fragments.filterIsInstance<FragmentHistoryTabs>().single()
            .childFragmentManager.findFragmentByTag(HistoryDeviceDialog.TAG) as? HistoryDeviceDialog

    private fun awaitDeviceDialog(
        scenario: ActivityScenario<TemplateActivity>,
        predicate: (android.app.Dialog) -> Boolean,
    ) {
        repeat(100) {
            var ready = false
            scenario.onActivity { activity ->
                ready = deviceDialog(activity)?.dialog?.let(predicate) == true
            }
            if (ready) return
            Thread.sleep(50)
        }
        assertTrue("Expected the history device dialog action to render", false)
    }

    private fun historyTab(activity: TemplateActivity, position: Int): FeedFragment {
        val tabs = activity.supportFragmentManager.fragments.filterIsInstance<FragmentHistoryTabs>().single()
        return tabs.childFragmentManager.findFragmentByTag("android:switcher:${R.id.view_pager}:$position") as FeedFragment
    }

    private fun FeedFragment.historyList(): RecyclerView =
        requireView().findViewById(ceui.pixiv.feeds.R.id.feed_list_view)

    private fun artworkList(activity: TemplateActivity): RecyclerView =
        historyTab(activity, 0).historyList()

    private fun assertHistoryListAnimation(fragment: FeedFragment) {
        assertNotNull("History list must retain item animations", fragment.historyList().itemAnimator)
        val reset = FeedFragment::class.java.getDeclaredMethod("getResetScrollOnRefresh")
        reset.isAccessible = true
        assertTrue("History list must reset scroll on refresh", reset.invoke(fragment) as Boolean)
    }

    private fun awaitAdapterCount(scenario: ActivityScenario<TemplateActivity>, limit: Int) {
        repeat(100) {
            var ready = false
            scenario.onActivity { activity -> ready = (artworkList(activity).adapter?.itemCount ?: 0) >= limit }
            if (ready) return
            Thread.sleep(50)
        }
        assertTrue("Expected Room to append a second page", false)
    }

    private fun awaitText(scenario: ActivityScenario<TemplateActivity>, text: String, present: Boolean = true) {
        repeat(100) {
            var matches = false
            scenario.onActivity { activity ->
                matches = containsText(activity.window.decorView, text) == present
            }
            if (matches) return
            Thread.sleep(50)
        }
        assertTrue("Expected visible=$present for $text", false)
    }

    private fun containsText(view: View, text: String): Boolean {
        if (view is TextView && view.isShown && view.text.toString() == text) return true
        if (view !is ViewGroup) return false
        return (0 until view.childCount).any { containsText(view.getChildAt(it), text) }
    }
}
