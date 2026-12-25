package ceui.pixiv.ui.settings

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import android.text.Spanned
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.utils.Settings
import ceui.pixiv.download.DownloadConcurrencyOption
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.TierBadgeSpan
import ceui.pixiv.ui.usage.MembershipTier
import ceui.pixiv.ui.usage.Nana7miUsageFragment
import ceui.pixiv.witstudio.dialog.WitDialog
import com.google.gson.Gson
import com.hjq.toast.Toaster
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DownloadConcurrencyDialogTest {

    private lateinit var controller: ActivityController<FragmentActivity>
    private var previousSettings: Settings? = null
    private var previousGson: Gson? = null
    private var previousPrefs: SharedPreferences? = null
    private var previousContext: Context? = null

    @Before
    fun setUp() {
        controller = Robolectric.buildActivity(FragmentActivity::class.java)
        controller.get().setTheme(R.style.AppTheme)
        controller.setup()

        previousSettings = Shaft.sSettings
        previousGson = Shaft.sGson
        previousPrefs = Shaft.sPreferences
        previousContext = Shaft.getContext()

        val app = controller.get().applicationContext
        Toaster.init(controller.get().application)
        Shaft.sSettings = Settings()
        Shaft.sGson = Gson()
        Shaft.sPreferences = app.getSharedPreferences("test_download_concurrency", Context.MODE_PRIVATE)
        Shaft.sPreferences.edit().clear().commit()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
    }

    @After
    fun tearDown() {
        ShadowDialog.getShownDialogs().forEach { dialog ->
            if (dialog.isShowing) dialog.dismiss()
        }
        Shaft.sSettings = previousSettings
        Shaft.sGson = previousGson
        Shaft.sPreferences = previousPrefs
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", previousContext)
        if (::controller.isInitialized) {
            controller.pause().stop().destroy()
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun activity(): FragmentActivity = controller.get()

    private fun collectViews(root: View?): List<View> {
        if (root == null) return emptyList()
        val out = mutableListOf(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                out += collectViews(root.getChildAt(i))
            }
        }
        return out
    }

    private fun findRowByText(dialog: WitDialog, containsText: String): View {
        val textView = collectViews(dialog.window?.decorView)
            .filterIsInstance<TextView>()
            .firstOrNull { it.text.toString().contains(containsText) }
        assertNotNull("Expected row containing '$containsText'", textView)
        var current: View? = textView
        while (current != null && !current.isClickable) {
            current = current.parent as? View
        }
        return requireNotNull(current) { "Expected clickable ancestor for '$containsText'" }
    }

    private fun rowTextViews(dialog: WitDialog): List<TextView> =
        collectViews(dialog.window?.decorView)
            .filterIsInstance<TextView>()
            .filter { it.visibility == View.VISIBLE && it.text.isNotEmpty() }

    private fun hasVisibleCheckmark(row: View): Boolean =
        collectViews(row)
            .filterIsInstance<ImageView>()
            .any { it.visibility == View.VISIBLE }

    @Test
    fun `formatOptionLabel attaches TierBadgeSpan only for PRO and MAX options`() {
        val ctx = activity()
        val freeLabel = DownloadConcurrencyDialog.formatOptionLabel(
            ctx,
            DownloadConcurrencyOption(3, MembershipTier.FREE),
            unlocked = true,
        )
        assertFalse(freeLabel is Spanned)

        val proLocked = DownloadConcurrencyDialog.formatOptionLabel(
            ctx,
            DownloadConcurrencyOption(8, MembershipTier.PRO),
            unlocked = false,
        )
        assertTrue(proLocked is Spanned)
        assertTrue(proLocked.toString().contains("PRO"))
        assertEquals(
            1,
            (proLocked as Spanned).getSpans(0, proLocked.length, TierBadgeSpan::class.java).size,
        )

        val maxUnlocked = DownloadConcurrencyDialog.formatOptionLabel(
            ctx,
            DownloadConcurrencyOption(16, MembershipTier.MAX),
            unlocked = true,
        )
        assertTrue(maxUnlocked is Spanned)
        assertTrue(maxUnlocked.toString().contains("MAX"))
        assertEquals(
            1,
            (maxUnlocked as Spanned).getSpans(0, maxUnlocked.length, TierBadgeSpan::class.java).size,
        )
    }

    @Test
    fun `formatSummary reflects tier-clamped effective concurrency`() {
        val ctx = activity()
        assertEquals(
            ctx.getString(R.string.setting_max_concurrent_downloads_n, 3),
            DownloadConcurrencyDialog.formatSummary(ctx, 16, MembershipTier.FREE, isLite = false),
        )
        assertEquals(
            ctx.getString(R.string.setting_max_concurrent_downloads_n, 8),
            DownloadConcurrencyDialog.formatSummary(ctx, 16, MembershipTier.PRO, isLite = false),
        )
        assertEquals(
            ctx.getString(R.string.setting_max_concurrent_downloads_n, 16),
            DownloadConcurrencyDialog.formatSummary(ctx, 16, MembershipTier.MAX, isLite = false),
        )
    }

    @Test
    fun `free user sees 5 options and tapping 8 PRO opens upgrade prompt without changing setting`() {
        Shaft.sSettings.maxConcurrentDownloads = 16
        var changedCount = 0
        val picker = DownloadConcurrencyDialog.show(
            context = activity(),
            settingsProvider = { Shaft.sSettings },
            currentTier = MembershipTier.FREE,
            isLite = false,
            onChanged = { changedCount++ },
        )

        val texts = rowTextViews(picker).map { it.text.toString() }
        assertEquals(5, texts.size)
        assertTrue(texts[3].contains("PRO"))
        assertTrue(texts[4].contains("MAX"))
        assertTrue("Effective concurrency 3 should be checked", hasVisibleCheckmark(findRowByText(picker, "3")))

        val proRow = findRowByText(picker, "PRO")
        proRow.performClick()

        assertFalse("Picker should dismiss when tapping locked tier", picker.isShowing)
        assertFalse("Locked PRO row must not receive checkmark", hasVisibleCheckmark(proRow))
        assertEquals("Stored setting must remain unchanged", 16, Shaft.sSettings.maxConcurrentDownloads)
        assertEquals(0, changedCount)

        val upgradeDialog = ShadowDialog.getLatestDialog() as WitDialog
        assertTrue(upgradeDialog.isShowing)
        val ctaText = activity().getString(R.string.setting_max_concurrent_downloads_tier_cta, "PRO")
        findRowByText(upgradeDialog, ctaText).performClick()

        val startedIntent = shadowOf(activity()).nextStartedActivity
        assertNotNull(startedIntent)
        assertEquals(TemplateActivity::class.java.name, startedIntent.component?.className)
        assertEquals(TemplateRoute.NANA7MI_USAGE.key, startedIntent.getStringExtra(TemplateActivity.EXTRA_FRAGMENT))
        assertEquals(
            DownloadConcurrencyDialog.CHECKOUT_ENTRY,
            startedIntent.getStringExtra(Nana7miUsageFragment.EXTRA_CHECKOUT_ENTRY),
        )
        assertEquals(
            MembershipTier.PRO.planKey,
            startedIntent.getStringExtra(Nana7miUsageFragment.EXTRA_FOCUS_TIER),
        )
    }

    @Test
    fun `pro user can select 8 and is prompted to upgrade MAX on 16`() {
        Shaft.sSettings.maxConcurrentDownloads = 1
        var changedCount = 0
        val picker = DownloadConcurrencyDialog.show(
            context = activity(),
            settingsProvider = { Shaft.sSettings },
            currentTier = MembershipTier.PRO,
            isLite = false,
            onChanged = { changedCount++ },
        )

        findRowByText(picker, "PRO").performClick()

        assertFalse(picker.isShowing)
        assertEquals(8, Shaft.sSettings.maxConcurrentDownloads)
        assertEquals(1, changedCount)

        val secondPicker = DownloadConcurrencyDialog.show(
            context = activity(),
            settingsProvider = { Shaft.sSettings },
            currentTier = MembershipTier.PRO,
            isLite = false,
            onChanged = { changedCount++ },
        )
        findRowByText(secondPicker, "MAX").performClick()

        assertEquals(8, Shaft.sSettings.maxConcurrentDownloads)
        assertEquals(1, changedCount)

        val upgradeDialog = ShadowDialog.getLatestDialog() as WitDialog
        val dialogTexts = rowTextViews(upgradeDialog).map { it.text.toString() }
        assertTrue(
            dialogTexts.any {
                it == activity().getString(R.string.setting_max_concurrent_downloads_tier_msg_max_from_pro)
            },
        )
    }

    @Test
    fun `max user can select 16 and lite build only renders 1 2 3`() {
        Shaft.sSettings.maxConcurrentDownloads = 1
        var changedCount = 0
        val maxPicker = DownloadConcurrencyDialog.show(
            context = activity(),
            settingsProvider = { Shaft.sSettings },
            currentTier = MembershipTier.MAX,
            isLite = false,
            onChanged = { changedCount++ },
        )
        findRowByText(maxPicker, "MAX").performClick()

        assertEquals(16, Shaft.sSettings.maxConcurrentDownloads)
        assertEquals(1, changedCount)

        val litePicker = DownloadConcurrencyDialog.show(
            context = activity(),
            settingsProvider = { Shaft.sSettings },
            currentTier = MembershipTier.FREE,
            isLite = true,
            onChanged = { changedCount++ },
        )
        assertEquals(3, rowTextViews(litePicker).size)
        litePicker.dismiss()
    }
}
