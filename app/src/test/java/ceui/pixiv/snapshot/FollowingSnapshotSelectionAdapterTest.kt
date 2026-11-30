package ceui.pixiv.snapshot

import android.app.Application
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import ceui.lisa.R
import ceui.lisa.fragments.PAYLOAD_HISTORY_SELECTION
import ceui.pixiv.witstudio.theme.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class FollowingSnapshotSelectionAdapterTest {
    @Test
    fun `snapshot rows show original account and select the entire record`() {
        val app = RuntimeEnvironment.getApplication()
        for (night in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            val config = Configuration(app.resources.configuration).apply {
                fontScale = 2f
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
                setLocale(Locale.ENGLISH)
            }
            val context = ContextThemeWrapper(app.createConfigurationContext(config), R.style.AppTheme)
            val record = FollowingSnapshotRecord("archive", 123L, 456L, imported = true)
            val summary = FollowingSnapshotSummary(record, automatic = true, publicCount = 2, privateCount = null)
            val clicks = mutableListOf<String>()
            var timeFormatCalls = 0
            val adapter = FollowingSnapshotSelectionAdapter({
                timeFormatCalls++
                "Time $it"
            }) { clicks += it }
            adapter.submitList(listOf(FollowingSnapshotSelectionAdapter.Item(summary, selected = false)))
            val holder = adapter.onCreateViewHolder(FrameLayout(context), 0)
            adapter.onBindViewHolder(holder, 0)
            holder.itemView.measure(MeasureSpec.makeMeasureSpec(context.dp(288), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))

            assertEquals("Time 123", holder.title.text.toString())
            assertTrue(holder.source.text.contains(context.getString(R.string.snapshot_following_source_uid, 456L)))
            assertTrue(holder.source.text.contains(context.getString(R.string.snapshot_following_imported)))
            assertTrue(holder.details.text.contains(context.getString(R.string.snapshot_following_selection_unsynced)))
            assertTrue(holder.itemView.measuredHeight >= context.dp(48))
            assertFalse(holder.check.isChecked)
            assertTrue(holder.itemView.performClick())
            assertEquals(listOf("archive"), clicks)

            for (selected in listOf(true, false)) {
                adapter.submitList(null)
                adapter.submitList(listOf(FollowingSnapshotSelectionAdapter.Item(summary, selected)))
                adapter.onBindViewHolder(holder, 0, listOf(PAYLOAD_HISTORY_SELECTION))
                assertEquals(selected, holder.check.isChecked)
            }
            assertEquals(1, timeFormatCalls)
        }
    }
}
