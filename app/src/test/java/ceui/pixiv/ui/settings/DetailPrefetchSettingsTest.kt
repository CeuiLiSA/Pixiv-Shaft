package ceui.pixiv.ui.settings

import android.app.Application
import ceui.lisa.R
import ceui.lisa.utils.Settings
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DetailPrefetchSettingsTest {

    @Test
    fun `settings gson defaults and range clamping stay within safe bounds`() {
        val defaults = Gson().fromJson("{}", Settings::class.java)
        assertEquals(Settings.DETAIL_PREFETCH_FORWARD_DEFAULT, defaults.detailPrefetchForwardCount)
        assertEquals(Settings.DETAIL_PREFETCH_BACKWARD_DEFAULT, defaults.detailPrefetchBackwardCount)
        assertEquals(Settings.DETAIL_PREFETCH_CONCURRENCY_DEFAULT, defaults.detailPrefetchConcurrency)

        defaults.detailPrefetchForwardCount = 50
        defaults.detailPrefetchBackwardCount = 50
        defaults.detailPrefetchConcurrency = 10
        assertEquals(Settings.DETAIL_PREFETCH_FORWARD_MAX, defaults.detailPrefetchForwardCount)
        assertEquals(Settings.DETAIL_PREFETCH_BACKWARD_MAX, defaults.detailPrefetchBackwardCount)
        assertEquals(Settings.DETAIL_PREFETCH_CONCURRENCY_MAX, defaults.detailPrefetchConcurrency)

        defaults.detailPrefetchForwardCount = -3
        defaults.detailPrefetchBackwardCount = -1
        defaults.detailPrefetchConcurrency = 0
        assertEquals(0, defaults.detailPrefetchForwardCount)
        assertEquals(0, defaults.detailPrefetchBackwardCount)
        assertEquals(1, defaults.detailPrefetchConcurrency)
    }

    @Test
    fun `dialog summary formats off state and active counts`() {
        val context = RuntimeEnvironment.getApplication()
        val settings = Settings()
        assertEquals(
            context.getString(R.string.detail_prefetch_summary, 2, 1, 1),
            DetailPrefetchDialog.formatSummary(context, settings),
        )

        settings.detailPrefetchForwardCount = 0
        settings.detailPrefetchBackwardCount = 0
        assertEquals(
            context.getString(R.string.detail_prefetch_summary_off),
            DetailPrefetchDialog.formatSummary(context, settings),
        )
    }
}
