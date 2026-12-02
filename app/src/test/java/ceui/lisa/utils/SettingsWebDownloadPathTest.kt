package ceui.lisa.utils

import ceui.lisa.activities.Shaft
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 35], application = SettingsWebDownloadPathTest.TestApplication::class)
class SettingsWebDownloadPathTest {
    class TestApplication : Shaft() {
        override fun onCreate() = Unit
    }

    @Test
    fun `defaults to WEB_DOWNLOAD_PATH when webDownloadPath is unset`() {
        val settings = Settings()
        assertEquals(Settings.WEB_DOWNLOAD_PATH, settings.webDownloadPath)
        assertTrue(settings.webDownloadPath.endsWith("/ShaftWeb"))
    }

    @Test
    fun `falls back to WEB_DOWNLOAD_PATH when set to empty or null`() {
        val settings = Settings()

        settings.webDownloadPath = ""
        assertEquals(Settings.WEB_DOWNLOAD_PATH, settings.webDownloadPath)

        settings.webDownloadPath = null
        assertEquals(Settings.WEB_DOWNLOAD_PATH, settings.webDownloadPath)
    }

    @Test
    fun `returns configured webDownloadPath instead of hardcoded field name`() {
        val settings = Settings()
        val customPath = "/storage/emulated/0/Pictures/CustomWeb"

        settings.webDownloadPath = customPath

        assertEquals(customPath, settings.webDownloadPath)
        assertNotEquals("webDownloadPath", settings.webDownloadPath)
    }

    @Test
    fun `Gson serialization and deserialization round-trip webDownloadPath`() {
        val gson = Gson()
        val customPath = "/storage/emulated/0/Download/PixivWeb"

        val fromJson = gson.fromJson("""{"webDownloadPath":"$customPath"}""", Settings::class.java)
        assertEquals(customPath, fromJson.webDownloadPath)

        val emptyJson = gson.fromJson("{}", Settings::class.java)
        assertEquals(Settings.WEB_DOWNLOAD_PATH, emptyJson.webDownloadPath)

        val roundTripped = gson.fromJson(gson.toJson(fromJson), Settings::class.java)
        assertEquals(customPath, roundTripped.webDownloadPath)
    }
}
