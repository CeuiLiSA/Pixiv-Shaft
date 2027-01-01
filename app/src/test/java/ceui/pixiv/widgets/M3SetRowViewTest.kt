package ceui.pixiv.widgets

import android.app.Application
import android.content.res.Configuration
import android.os.Parcelable
import android.util.SparseArray
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.appcompat.widget.SwitchCompat
import ceui.lisa.R
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = Application::class)
class M3SetRowViewTest {

    private fun themedContext() = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)

    private fun <T : View> collectViews(root: View, clazz: Class<T>): List<T> {
        val result = mutableListOf<T>()
        fun walk(v: View) {
            if (clazz.isInstance(v)) result += clazz.cast(v)!!
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return result
    }

    @Test
    fun `inflates only needed children without dead switches or redundant wrappers`() {
        val inflater = LayoutInflater.from(themedContext())
        val aboutRoot = inflater.inflate(R.layout.fragment_about, null)
        assertEquals(
            "fragment_about has no toggle rows and must inflate zero SwitchCompat instances",
            0,
            collectViews(aboutRoot, SwitchCompat::class.java).size,
        )

        val accountRoot = inflater.inflate(R.layout.fragment_settings_account, null)
        assertEquals(
            "fragment_settings_account has exactly 1 toggle row (app_lock)",
            1,
            collectViews(accountRoot, SwitchCompat::class.java).size,
        )

        // Arrow row without desc: title directly + arrow TextView (no LinearLayout wrapper, no SwitchCompat)
        val userManage = accountRoot.findViewById<M3SetRowView>(R.id.user_manage)
        assertEquals(2, userManage.childCount)
        assertEquals(0, collectViews(userManage, LinearLayout::class.java).size)
        assertEquals(0, collectViews(userManage, SwitchCompat::class.java).size)
        assertEquals(2, collectViews(userManage, TextView::class.java).size)

        // Toggle row with desc: LinearLayout(title + desc) + SwitchCompat (no value/arrow TextView)
        val appLock = accountRoot.findViewById<M3SetRowView>(R.id.app_lock)
        assertEquals(2, appLock.childCount)
        assertEquals(1, collectViews(appLock, LinearLayout::class.java).size)
        assertEquals(1, collectViews(appLock, SwitchCompat::class.java).size)
        assertEquals(2, collectViews(appLock, TextView::class.java).filterNot { it is SwitchCompat }.size)
    }

    @Test
    fun `setText accepts null safely and supports programmatic rows and string resources`() {
        val ctx = themedContext()
        val accountRoot = LayoutInflater.from(ctx).inflate(R.layout.fragment_settings_account, null)
        val timeoutRow = accountRoot.findViewById<M3SetRowView>(R.id.app_lock_timeout)
        timeoutRow.setText(R.string.app_lock_timeout_title)
        assertEquals(ctx.getString(R.string.app_lock_timeout_title), timeoutRow.text.toString())

        timeoutRow.text = null
        assertEquals("", timeoutRow.text.toString())

        val programmatic = M3SetRowView(ctx)
        programmatic.text = "…"
        assertEquals("…", programmatic.text.toString())
        programmatic.text = null
        assertEquals("", programmatic.text.toString())
    }

    @Test
    fun `toggle row click respects disabled state and custom OnClickListener`() {
        val root = LayoutInflater.from(themedContext()).inflate(R.layout.fragment_settings_browsing, null)
        val row = root.findViewById<M3SetRowView>(R.id.save_history)
        var callbackCount = 0
        row.setOnCheckedChangeListener { _, _ -> callbackCount++ }

        assertFalse(row.isChecked)
        assertTrue(row.performClick())
        assertTrue(row.isChecked)
        assertEquals(1, callbackCount)

        // Disabling the row must disable its inner SwitchCompat and block performClick().
        row.isEnabled = false
        assertFalse(row.toggleButton().isEnabled)
        assertFalse(row.performClick())
        assertTrue(row.isChecked)
        assertEquals(1, callbackCount)

        // Re-enabling restores both row and toggle.
        row.isEnabled = true
        assertTrue(row.toggleButton().isEnabled)

        // Installing a custom OnClickListener (as CloudHistoryConsent does) must be respected without double-toggling.
        val cloudRow = root.findViewById<M3SetRowView>(R.id.cloud_history_sync)
        var customClicks = 0
        cloudRow.setOnClickListener {
            customClicks++
            if (cloudRow.toggleButton().isEnabled) {
                cloudRow.toggleButton().performClick()
            }
        }
        assertFalse(cloudRow.isChecked)
        assertTrue(cloudRow.performClick())
        assertEquals(1, customClicks)
        assertTrue(cloudRow.isChecked)
    }

    @Test
    fun `hierarchy state save and restore does not cross-contaminate toggle rows or trigger listeners`() {
        val inflater = LayoutInflater.from(themedContext())
        val original = inflater.inflate(R.layout.fragment_settings_bookmarks, null)
        val originalRows = collectViews(original, M3SetRowView::class.java)
        assertTrue("Expected multiple toggle rows in bookmarks settings", originalRows.size >= 5)
        val expected = originalRows.indices.map { it % 2 == 0 }
        originalRows.forEachIndexed { idx, row -> row.isChecked = expected[idx] }

        val saved = SparseArray<Parcelable>()
        original.saveHierarchyState(saved)

        val restored = inflater.inflate(R.layout.fragment_settings_bookmarks, null)
        val restoredRows = collectViews(restored, M3SetRowView::class.java)
        val listenerCalls = mutableListOf<Pair<Int, Boolean>>()
        restoredRows.forEachIndexed { idx, row ->
            row.isChecked = expected[idx]
            row.setOnCheckedChangeListener { _, checked -> listenerCalls += idx to checked }
        }
        restored.restoreHierarchyState(saved)

        assertEquals(expected, restoredRows.map { it.isChecked })
        assertTrue("Restoring hierarchy state must not fire checked listeners: $listenerCalls", listenerCalls.isEmpty())
    }

    @Test
    fun `download notification rows follow download notices and permission copy keeps its line breaks`() {
        val app = RuntimeEnvironment.getApplication()
        val configuration = Configuration(app.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
        val context = ContextThemeWrapper(app.createConfigurationContext(configuration), R.style.AppTheme)
        val root = LayoutInflater.from(context).inflate(R.layout.fragment_settings_download, null)
        val notices = root.findViewById<View>(R.id.download_toasts_summary)
        val group = root.findViewById<ViewGroup>(R.id.download_notification_settings)
        val parent = notices.parent as ViewGroup

        assertEquals(parent.indexOfChild(notices) + 1, parent.indexOfChild(group))
        assertEquals(R.id.download_progress_notification, group.getChildAt(0).id)
        assertEquals(R.id.download_foreground_keep_alive, group.getChildAt(1).id)

        val action = context.getString(R.string.download_progress_notification_request_button)
        val lines = context.getString(R.string.download_notification_revoked_message, action).lines()
        assertEquals(3, lines.size)
        assertEquals("如果是您的意志可以忽略这条弹窗；", lines[1])
        assertEquals("如果不是您的意志可以点击「$action」恢复。", lines[2])
    }

    @Test
    fun `notification permission label replaces the toggle and description can be hidden`() {
        val app = RuntimeEnvironment.getApplication()
        val configuration = Configuration(app.resources.configuration).apply {
            fontScale = 2f
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
        }
        val context = ContextThemeWrapper(app.createConfigurationContext(configuration), R.style.AppTheme)
        val root = LayoutInflater.from(context).inflate(R.layout.fragment_settings_download, null)
        val row = root.findViewById<M3SetRowView>(R.id.download_progress_notification)
        row.setToggleStatus(R.string.download_progress_notification_no_permission)
        row.setDescription(R.string.download_progress_notification_request_description)
        assertEquals(View.GONE, row.toggleButton().visibility)
        assertEquals(context.getString(R.string.download_progress_notification_no_permission), row.text)
        val hint = collectViews(row, TextView::class.java).single {
            it.text == context.getString(R.string.download_progress_notification_request_description)
        }
        assertEquals(View.VISIBLE, hint.visibility)

        val width = (320 * context.resources.displayMetrics.density).toInt()
        row.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        row.layout(0, 0, width, row.measuredHeight)
        val status = collectViews(row, TextView::class.java).single { it.text == row.text }
        assertTrue((hint.parent as View).right <= status.left)

        row.setToggleStatus(0)
        row.setDescription(0)
        assertEquals(View.VISIBLE, row.toggleButton().visibility)
        assertEquals(View.GONE, hint.visibility)
    }
}
