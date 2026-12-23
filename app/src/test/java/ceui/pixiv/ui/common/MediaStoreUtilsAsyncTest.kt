package ceui.pixiv.ui.common

import android.app.Application
import android.net.Uri
import android.os.Looper
import ceui.pixiv.download.Downloads
import ceui.pixiv.download.backend.StorageBackend
import ceui.pixiv.download.config.ConfigPresets
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.model.RelativePath
import com.hjq.toast.Toaster
import com.hjq.toast.config.IToastInterceptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MediaStoreUtilsAsyncTest {

    private var prevToastInterceptor: IToastInterceptor? = null
    private lateinit var testScope: CoroutineScope

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        Toaster.init(app)
        prevToastInterceptor = Toaster.getInterceptor()
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    @After
    fun tearDown() {
        testScope.cancel()
        Toaster.setInterceptor(prevToastInterceptor)
    }

    @Test
    fun `saveImageToGalleryAsync runs storage backend off main thread and writes file bytes`() {
        val app = RuntimeEnvironment.getApplication()
        val tempFile = File.createTempFile("upscale_test_", ".png", app.cacheDir)
        val payload = byteArrayOf(1, 2, 3, 4, 5, 6)
        tempFile.writeBytes(payload)

        val toasts = CopyOnWriteArrayList<String>()
        val toastLatch = CountDownLatch(1)
        Toaster.setInterceptor { params ->
            toasts.add(params.text.toString())
            toastLatch.countDown()
            true
        }

        val written = ByteArrayOutputStream()
        val ranOnMain = AtomicBoolean(true)
        val finished = AtomicBoolean(false)
        val backend = object : StorageBackend {
            override fun open(relPath: RelativePath, mime: String): StorageBackend.WriteHandle {
                ranOnMain.set(Looper.myLooper() == Looper.getMainLooper())
                return StorageBackend.WriteHandle(
                    uri = Uri.parse("content://test/${relPath.joinTo()}"),
                    stream = written,
                    onFinish = { finished.set(true) },
                )
            }

            override fun exists(relPath: RelativePath): Boolean = false
            override fun delete(relPath: RelativePath): Boolean = false
        }
        val config = ConfigPresets.shaftClassic(
            imagesStorage = StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Images),
            downloadsStorage = StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Downloads),
        )
        val fakeDownloads = Downloads(config) { backend }

        try {
            saveImageToGalleryAsyncInternal(
                context = app,
                imageFile = tempFile,
                displayName = "upscaled_123.png",
                scope = testScope,
                dispatcher = Dispatchers.IO,
                downloadsProvider = { fakeDownloads },
            )

            assertTrue("toast should be emitted after IO write completes", toastLatch.await(5, TimeUnit.SECONDS))
            assertFalse("SAF/MediaStore open must not run on main thread", ranOnMain.get())
            assertTrue("handle.onFinish must be called", finished.get())
            assertArrayEquals(payload, written.toByteArray())
            assertTrue(toasts.isNotEmpty())
        } finally {
            tempFile.delete()
        }
    }
}
