package ceui.pixiv.pdf

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import ceui.lisa.R
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.MetaSinglePage
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivity.IntentForResult

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PdfExportLauncherTest {
    @Test
    fun `picker cancellation after activity recreation removes restored draft`() {
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        try {
            val host = controller.get()
            val fragment = ExportFragment()
            host.supportFragmentManager.beginTransaction().add(fragment, "export").commitNow()
            val originalUrl = "https://img.test/original.jpg"
            fragment.export.start(
                Illust(id = 1, page_count = 1, meta_single_page = MetaSinglePage(originalUrl)),
                originalQuality = true,
            )

            var picker: IntentForResult? = null
            await { shadowOf(host).nextStartedActivityForResult?.also { picker = it } != null }
            val result = checkNotNull(picker)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, result.intent.action)
            val inputFile = host.noBackupFilesDir.listFiles().orEmpty().single { it.name.startsWith("pdf-urls-") }
            assertEquals(originalUrl, inputFile.readText())

            controller.recreate()
            controller.get().cancelPicker(result.requestCode)
            await { !inputFile.exists() }
            assertFalse(inputFile.exists())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `lite build disables foreground service and skips expedited pdf work request`() {
        assertFalse(PdfExport.usesForegroundService(isLite = true))
        assertTrue(PdfExport.usesForegroundService(isLite = false))

        val uri = Uri.parse("content://example.provider/doc/1")
        val inputFile = File("pdf-urls-test.txt")
        val liteRequest = PdfExport.buildWorkRequest(
            uri = uri,
            urlsFile = inputFile,
            originalQuality = false,
            releasePermission = false,
            useForegroundService = false,
        )
        val fullRequest = PdfExport.buildWorkRequest(
            uri = uri,
            urlsFile = inputFile,
            originalQuality = true,
            releasePermission = true,
            useForegroundService = true,
        )

        assertFalse(liteRequest.workSpec.expedited)
        assertTrue(fullRequest.workSpec.expedited)
    }

    private fun await(complete: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!complete()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for PDF picker state" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
    }

    class HostActivity : FragmentActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.AppTheme)
            super.onCreate(savedInstanceState)
        }

        fun cancelPicker(requestCode: Int) {
            @Suppress("DEPRECATION")
            super.onActivityResult(requestCode, Activity.RESULT_CANCELED, null)
        }
    }

    class ExportFragment : Fragment() {
        val export = PdfExportLauncher(this)
    }
}
