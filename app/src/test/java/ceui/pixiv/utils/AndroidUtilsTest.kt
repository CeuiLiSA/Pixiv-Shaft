package ceui.pixiv.utils

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Environment
import androidx.fragment.app.FragmentActivity
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = AndroidUtilsTest.TestApplication::class)
class AndroidUtilsTest {

    class TestApplication : Shaft() {
        override fun onCreate() = Unit
    }

    @Test
    fun `SystemBars returns non-negative bar heights`() {
        assertTrue(SystemBars.statusBarHeight() >= 0)
        assertTrue(SystemBars.navBarHeight() >= 0)
    }

    @Test
    fun `AppPaths handles null context safely and resolves Robolectric paths`() {
        val app = RuntimeEnvironment.getApplication()
        assertEquals("", AppPaths.internalAppCachePath(null))
        assertEquals("", AppPaths.externalAppCachePath(null))
        assertEquals(app.cacheDir.absolutePath, AppPaths.internalAppCachePath(app))

        val prevState = Environment.getExternalStorageState()
        try {
            ShadowEnvironment.setExternalStorageState(Environment.MEDIA_REMOVED)
            assertEquals("", AppPaths.externalAppCachePath(app))
            assertEquals("", AppPaths.externalPicturesPath())
            assertEquals("", AppPaths.externalDownloadsPath())

            ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
            assertTrue(AppPaths.externalPicturesPath().isNotEmpty())
            assertTrue(AppPaths.externalDownloadsPath().isNotEmpty())
        } finally {
            ShadowEnvironment.setExternalStorageState(prevState)
        }
    }

    @Test
    fun `deleteAllInDir clears nested children while keeping root directory`() {
        val root = createTempDir("delete-all-test")
        try {
            val nestedDir = File(root, "sub/deep").apply { mkdirs() }
            val fileA = File(root, "a.txt").apply { writeText("hello") }
            val fileB = File(nestedDir, "b.txt").apply { writeText("world") }
            assertTrue(fileA.exists() && fileB.exists())

            assertTrue(AppFileUtils.deleteAllInDir(root))
            assertTrue("root directory must remain", root.exists() && root.isDirectory)
            assertEquals(0, root.listFiles()?.size ?: -1)

            assertFalse(AppFileUtils.deleteAllInDir(null))
            assertTrue(AppFileUtils.deleteAllInDir(File(root, "does-not-exist")))
            val single = File(root, "single.txt").apply { writeText("x") }
            assertFalse(AppFileUtils.deleteAllInDir(single))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `formatBytes and formatSize compute recursive totals`() {
        assertEquals("0.000B", AppFileUtils.formatBytes(0L))
        assertEquals("512.000B", AppFileUtils.formatBytes(512L))
        assertEquals("2.000KB", AppFileUtils.formatBytes(2L * 1024L))
        assertEquals("1.500MB", AppFileUtils.formatBytes(1536L * 1024L))
        assertEquals("1.000GB", AppFileUtils.formatBytes(1024L * 1024L * 1024L))

        val root = createTempDir("size-test")
        try {
            File(root, "a.bin").writeBytes(ByteArray(1024))
            File(File(root, "nested").apply { mkdirs() }, "b.bin").writeBytes(ByteArray(1024))
            assertEquals(2048L, AppFileUtils.byteLength(root))
            assertEquals("2.000KB", AppFileUtils.formatSize(root))
            assertEquals("0.000B", AppFileUtils.formatSize(null))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `writeStreamToFile creates parent directories and writes exact bytes`() {
        val root = createTempDir("write-stream-test")
        try {
            val target = File(root, "a/b/output.bin")
            val payload = byteArrayOf(1, 2, 3, 4, 5)
            assertTrue(AppFileUtils.writeStreamToFile(target, ByteArrayInputStream(payload)))
            assertArrayEquals(payload, target.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `unzipFile extracts valid archive and blocks zip slip traversal`() {
        val root = createTempDir("unzip-test")
        try {
            val validZip = File(root, "valid.zip")
            ZipOutputStream(FileOutputStream(validZip)).use { zos ->
                zos.putNextEntry(ZipEntry("frames/"))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("frames/000000.jpg"))
                zos.write("frame0".toByteArray())
                zos.closeEntry()
            }
            val outDir = File(root, "extracted")
            val files = AppFileUtils.unzipFile(validZip, outDir)
            assertEquals(2, files.size)
            assertEquals("frame0", File(outDir, "frames/000000.jpg").readText())

            val maliciousZip = File(root, "evil.zip")
            ZipOutputStream(FileOutputStream(maliciousZip)).use { zos ->
                zos.putNextEntry(ZipEntry("../escaped.txt"))
                zos.write("pwn".toByteArray())
                zos.closeEntry()
            }
            val safeDir = File(root, "safe")
            try {
                AppFileUtils.unzipFile(maliciousZip, safeDir)
                fail("Expected IOException for zip slip entry")
            } catch (_: IOException) {
                // expected
            }
            assertFalse(File(root, "escaped.txt").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `uriToCacheFile resolves file uri and copies readable content uri`() {
        val app = RuntimeEnvironment.getApplication()
        val root = createTempDir("uri-file-test")
        try {
            val rawFile = File(root, "sample.png").apply { writeBytes(byteArrayOf(9, 8, 7)) }
            val resolved = AppFileUtils.uriToCacheFile(app, Uri.fromFile(rawFile))
            assertEquals(rawFile.absolutePath, resolved?.absolutePath)

            val contentUri = Uri.parse("content://test.provider/avatar.png")
            shadowOf(app.contentResolver).registerInputStream(
                contentUri,
                ByteArrayInputStream(byteArrayOf(42, 43, 44)),
            )
            val copied = AppFileUtils.uriToCacheFile(app, contentUri)
            assertNotNull(copied)
            assertArrayEquals(byteArrayOf(42, 43, 44), copied!!.readBytes())
            copied.delete()

            val missingUri = Uri.parse("content://test.provider/missing")
            assertNull(AppFileUtils.uriToCacheFile(app, missingUri))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `isWifiConnected reflects active network transport capabilities`() {
        val app = RuntimeEnvironment.getApplication()
        assertFalse(AppNetworkUtils.isWifiConnected(null))

        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val activeNetwork = cm.activeNetwork
        assertNotNull(activeNetwork)

        val wifiCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(wifiCaps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(activeNetwork, wifiCaps)
        assertTrue(AppNetworkUtils.isWifiConnected(app))

        val cellCaps = ShadowNetworkCapabilities.newInstance()
        shadowOf(cellCaps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
        shadowOf(cm).setNetworkCapabilities(activeNetwork, cellCaps)
        assertFalse(AppNetworkUtils.isWifiConnected(app))
    }

    @Test
    fun `AppProcessUtils reflects foreground lifecycle state of current activity`() {
        val app = RuntimeEnvironment.getApplication() as Shaft
        val prevContext = ReflectionHelpers.getStaticField<Context?>(Shaft::class.java, "sContext")
        val prevActivity = ReflectionHelpers.getField<Activity?>(app, "currentActivity")
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        controller.get().setTheme(R.style.AppTheme)
        try {
            ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
            controller.setup()
            ReflectionHelpers.setField(app, "currentActivity", controller.get())

            assertSame(controller.get(), AppProcessUtils.topActivity())
            assertTrue(AppProcessUtils.isAppForeground())

            controller.pause().stop()
            assertFalse(AppProcessUtils.isAppForeground())

            controller.destroy()
            assertNull(AppProcessUtils.topActivity())
        } finally {
            ReflectionHelpers.setField(app, "currentActivity", prevActivity)
            ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", prevContext)
        }
    }

    private fun createTempDir(prefix: String): File =
        File(System.getProperty("java.io.tmpdir"), "$prefix-${System.nanoTime()}").apply { mkdirs() }
}
