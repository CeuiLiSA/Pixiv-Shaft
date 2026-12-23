package ceui.pixiv.ui.novel.reader.render

import android.app.Application
import android.view.View
import android.view.textclassifier.TextClassifier
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import ceui.lisa.R
import ceui.pixiv.ui.novel.reader.model.ContentToken
import ceui.pixiv.ui.novel.reader.model.FlipMode
import ceui.pixiv.ui.novel.reader.model.ImagePlacement
import ceui.pixiv.ui.novel.reader.model.ImageScaleMode
import ceui.pixiv.ui.novel.reader.model.PageGeometry
import ceui.pixiv.ui.novel.reader.paginate.TypeStyle
import ceui.pixiv.ui.novel.reader.settings.ReaderSettings
import ceui.pixiv.ui.novel.reader.settings.ReaderTheme
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = Application::class)
class NovelReaderSmartSelectGuardTest {

    private val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)

    private fun settings() = ReaderSettings.Snapshot(
        fontSizeSp = 18,
        lineSpacing = 1.6f,
        paragraphSpacingLines = 1f,
        horizontalMarginDp = 16,
        verticalMarginDp = 16,
        firstLineIndent = 2,
        letterSpacing = 0f,
        boldText = false,
        fontId = "system",
        fontWeight = 400,
        themeId = "preset_white",
        customThemeId = 0,
        followSystemDarkMode = false,
        lightThemeMemoryId = "preset_white",
        backgroundImagePath = null,
        flipMode = FlipMode.None,
        imagePlacement = ImagePlacement.Center,
        imageScaleMode = ImageScaleMode.Fit,
    )

    @Test
    fun `scroll and paged novel text views stay selectable while disabling smart select animation`() {
        val style = TypeStyle.from(context, settings(), ReaderTheme.WHITE)
        val scrollView = NovelScrollReaderView(context)
        val tokens = listOf(ContentToken.Paragraph(0, 12, "这是一段可供选中的小说正文", 0))
        scrollView.bind(tokens, style, PageGeometry(320, 480, 16f, 16f, 16f, 16f)) { null }
        scrollView.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
        )
        scrollView.layout(0, 0, 320, 480)

        val paragraphView = scrollView.getChildAt(0) as TextView
        assertTrue(paragraphView.isTextSelectable)
        assertSame(TextClassifier.NO_OP, paragraphView.textClassifier)

        val pagedBlock = ReaderTextBlockView(context)
        assertTrue(pagedBlock.isTextSelectable)
        assertSame(TextClassifier.NO_OP, pagedBlock.textClassifier)
    }
}
