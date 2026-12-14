package ceui.lisa.activities

import android.view.View
import android.widget.TextView
import androidx.core.view.children
import androidx.lifecycle.MutableLiveData
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.lisa.databinding.ActivityCoverBinding
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.chat.ui.DemoChatListFragment
import ceui.pixiv.config.RemoteAppConfig
import ceui.pixiv.db.discovery.ProfileManager
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.navigation.TemplateRouteFactory
import ceui.pixiv.witstudio.theme.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w320dp-notnight")
class DrawerFeedbackTest {
    private val account = ReflectionHelpers.getField<MutableLiveData<AccountResponse>>(SessionManager, "_loggedInAccount")
    private val original = account.value
    private lateinit var activity: MainActivity
    private lateinit var binding: ActivityCoverBinding

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(MainActivity::class.java).get()
        activity.setTheme(R.style.AppTheme)
        activity.sessionManager = SessionManager
        activity.profileManager = ProfileManager(activity)
        activity.remoteAppConfig = RemoteAppConfig()
        binding = ActivityCoverBinding.inflate(activity.layoutInflater)
        ReflectionHelpers.setField(activity, "baseBind", binding)
        ReflectionHelpers.setField(activity, "mContext", activity)
        ReflectionHelpers.setField(activity, "drawerMenuReady", true)
    }

    @After
    fun restoreAccount() {
        account.value = original
    }

    private fun feedbackRow(uid: Long?): View? {
        account.value = uid?.let { AccountResponse(access_token = "test", user = User(id = it)) }
        ReflectionHelpers.callInstanceMethod<Void>(activity, "buildDrawerMenu")
        return binding.drawerSections.children.singleOrNull {
            it.findViewById<TextView>(R.id.drawer_row_title)?.text == activity.getString(R.string.drawer_developer_feedback)
        }
    }

    @Test
    fun lastRowOpensDeveloperDirectMessage() {
        val row = feedbackRow(123L)
        if (BuildConfig.IS_LITE) {
            assertNull(row)
            val header = activity.getString(R.string.drawer_section_contact_developer)
            assertTrue(binding.drawerSections.children.none { it is TextView && it.text == header })
            activity.handleDrawerAction(R.id.nav_developer_feedback)
            assertNull(shadowOf(activity).nextStartedActivity)
            return
        }
        assertSame(binding.drawerSections.children.last(), row)
        assertTrue(requireNotNull(row).performClick())
        // The detached drawer does not schedule its delayed close on the main looper.
        ReflectionHelpers.getField<Runnable>(activity, "pendingDrawerLeave").run()
        val intent = shadowOf(activity).nextStartedActivity
        assertEquals(TemplateActivity::class.java.name, intent.component?.className)
        val route = TemplateRoute.fromKey(intent.getStringExtra(TemplateActivity.EXTRA_FRAGMENT))
        assertEquals(TemplateRoute.CHAT, route)
        val chat = TemplateRouteFactory.create(requireNotNull(route), intent) as DemoChatListFragment
        assertEquals(31660292L, chat.requireArguments().getLong(DemoChatListFragment.ARG_PEER_UID))
    }

    @Test
    @Config(qualifiers = "ru-w320dp-night")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun longFeedbackLabelWrapsAtDoubleFontScale() {
        if (BuildConfig.IS_LITE) return
        val oldScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            val row = requireNotNull(feedbackRow(123L))
            // 320dp screen minus drawer edge space and horizontal content padding.
            row.measure(
                View.MeasureSpec.makeMeasureSpec(activity.dp(240), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            row.layout(0, 0, row.measuredWidth, row.measuredHeight)
            val title = row.findViewById<TextView>(R.id.drawer_row_title)
            assertEquals(2f, title.resources.configuration.fontScale, 0.01f)
            assertTrue(title.lineCount > 1)
            assertTrue(title.top >= 0 && title.bottom <= row.height)
            for (line in 0 until title.lineCount) assertEquals(0, title.layout.getEllipsisCount(line))
        } finally {
            RuntimeEnvironment.setFontScale(oldScale)
        }
    }

    @Test
    fun switchingAccountsRemovesUnavailableFeedback() {
        val row = feedbackRow(123L)
        assertEquals(!BuildConfig.IS_LITE, row != null)
        row?.performClick()
        assertNull(feedbackRow(31660292L))
        if (row != null) {
            ReflectionHelpers.getField<Runnable>(activity, "pendingDrawerLeave").run()
        }
        assertNull(shadowOf(activity).nextStartedActivity)
        assertEquals(!BuildConfig.IS_LITE, feedbackRow(123L) != null)
        assertNull(feedbackRow(null))
    }
}
