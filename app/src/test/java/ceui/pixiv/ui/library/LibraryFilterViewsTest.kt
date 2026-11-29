package ceui.pixiv.ui.library

import android.app.Application
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.ContextThemeWrapper
import android.view.View.MeasureSpec
import android.widget.LinearLayout
import android.widget.TextView
import ceui.lisa.R
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class LibraryFilterViewsTest {

    @Test
    fun `following shelves keep rounded outer corners and smaller inner corners in both states`() {
        val app = RuntimeEnvironment.getApplication()
        for (nightMode in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            for (scale in listOf(1f, 2f)) {
                val configuration = Configuration(app.resources.configuration).apply {
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
                    fontScale = scale
                    setLocale(Locale.ENGLISH)
                }
                val context = ContextThemeWrapper(app.createConfigurationContext(configuration), R.style.AppTheme)
                val labels = listOf(context.getString(R.string.public_like_user), context.getString(R.string.private_like_user))
                val group = LibraryFilterViews(context).connectedGroup(labels, keepSegmentShape = true) {}
                val row = group.view as LinearLayout

                for (selected in labels.indices) {
                    group.select(selected)
                    row.measure(MeasureSpec.makeMeasureSpec(context.dp(288), MeasureSpec.EXACTLY), MeasureSpec.UNSPECIFIED)
                    val buttons = labels.indices.map { index -> row.getChildAt(index) as TextView }

                    buttons.forEachIndexed { index, button ->
                        button.jumpDrawablesToCurrentState()
                        val ripple = (button.background as InsetDrawable).drawable as RippleDrawable
                        val fill = (ripple.getDrawable(0) as StateListDrawable).current as GradientDrawable
                        val mask = ripple.findDrawableByLayerId(android.R.id.mask) as GradientDrawable
                        assertEquals(index == selected, button.isSelected)
                        val outer = context.dpF(20f)
                        val inner = context.dpF(8f)
                        val left = if (index == 0) outer else inner
                        val right = if (index == 0) inner else outer
                        val corners = floatArrayOf(left, left, right, right, right, right, left, left)
                        assertArrayEquals(corners, fill.cornerRadii, 0f)
                        assertArrayEquals(corners, mask.cornerRadii, 0f)
                        assertTrue(button.measuredHeight >= context.dp(48))
                    }
                    assertNotEquals(buttons[0].currentTextColor, buttons[1].currentTextColor)
                }
            }
        }
    }
}
