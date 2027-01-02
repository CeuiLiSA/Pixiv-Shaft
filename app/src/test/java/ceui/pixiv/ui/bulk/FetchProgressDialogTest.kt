package ceui.pixiv.ui.bulk

import android.app.Application
import android.net.Uri
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class FetchProgressDialogTest {

    @Test
    fun `done event arriving after dialog detach does not require a fragment context`() {
        val dialog = FetchProgressDialog()
        dialog.handleEvent(FetchEvent.Done(total = 42, elapsedMs = 1500L, pageCount = 2))
        dialog.handleEvent(
            FetchEvent.Done(
                total = 3,
                elapsedMs = 800L,
                pageCount = 3,
                export = FetchEvent.ExportedFile(
                    uri = Uri.parse("file:///tmp/series.txt"),
                    filename = "series.txt",
                    mimeType = "text/plain",
                    reused = false,
                    partial = false,
                ),
            ),
        )
    }
}
