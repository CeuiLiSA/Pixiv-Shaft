package ceui.lisa.fragments

import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.View
import android.widget.FrameLayout
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Settings
import ceui.pixiv.testing.HiltTestHostActivity
import ceui.pixiv.download.repairablePngBytes
import ceui.pixiv.imageloader.ImageFetcher
import ceui.pixiv.imageloader.ImageLoadTask
import ceui.pixiv.imageloader.ImageRequest
import ceui.pixiv.imageloader.ImageTaskRegistry
import com.bumptech.glide.Glide
import com.bumptech.glide.GlideBuilder
import com.bumptech.glide.Priority
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.data.DataFetcher
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.model.ModelLoader
import com.bumptech.glide.load.model.ModelLoaderFactory
import com.bumptech.glide.load.model.MultiModelLoaderFactory
import com.bumptech.glide.request.Request
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.bumptech.glide.signature.ObjectKey
import com.github.panpf.zoomimage.GlideZoomImageView
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = ImageDetailRecoveryTest.TestApplication::class)
class ImageDetailRecoveryTest {
    class TestApplication : Shaft() {
        override fun onCreate() = Unit
    }

    private lateinit var host: ActivityController<HiltTestHostActivity>
    private lateinit var fragment: FragmentImageDetail
    private lateinit var image: GlideZoomImageView
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val files = mutableListOf<File>()
    private val urls = mutableListOf<String>()
    private val fetches = AtomicInteger()
    private val allowFetch = CompletableDeferred<Unit>()

    @Before
    fun setUp() {
        host = Robolectric.buildActivity(HiltTestHostActivity::class.java)
        host.get().setTheme(R.style.AppTheme)
        Glide.init(host.get().application, GlideBuilder())
        Shaft.sSettings = Settings()
        host.setup()
        val container = FrameLayout(host.get()).apply { id = View.generateViewId() }
        host.get().setContentView(container)
        fragment = FragmentImageDetail.newInstance("content://recovery/placeholder")
        host.get().supportFragmentManager.beginTransaction().add(container.id, fragment).commitNow()
        image = fragment.requireView().findViewById(R.id.image)
    }

    @After
    fun tearDown() {
        scope.cancel()
        urls.forEach(ImageTaskRegistry::remove)
        host.pause().stop().destroy()
        Glide.tearDown()
        files.forEach { it.delete() }
    }

    @Test
    fun `persistent decode errors redownload at most once then expose manual retry`() {
        val file = seed("https://example.test/persistent.jpg")
        val firstRequest = currentRequest()
        failCurrentRequest()
        await { fetches.get() == 1 }
        shadowOf(Looper.getMainLooper()).idle()
        allowFetch.complete(Unit)
        // Deliver the next decoder failure only after the new Success has rendered a request.
        await { currentRequest() !== firstRequest }
        failCurrentRequest()
        await { errorVisible() || fetches.get() > 1 }

        assertEquals(1, fetches.get())
        assertTrue(file.exists())
        assertTrue(errorVisible())
    }

    @Test
    fun `snapshot decode errors preserve the archived file without retrying its task`() {
        val file = seed("shaftsnap://recovery/pages/0.jpg")
        val original = file.readBytes()
        failCurrentRequest()
        await { errorVisible() || !file.exists() || fetches.get() > 0 }

        assertTrue(file.exists())
        assertArrayEquals(original, file.readBytes())
        assertEquals(0, fetches.get())
    }

    @Test
    fun `late local decoder error after destroying the view is ignored`() {
        ReflectionHelpers.callInstanceMethod<Void>(fragment, "loadFromLocal",
            ClassParameter.from(Uri::class.java, Uri.parse("content://recovery/local")),
            ClassParameter.from(String::class.java, "https://example.test/local.png"),
            ClassParameter.from(Boolean::class.javaPrimitiveType, false),
            ClassParameter.from(Boolean::class.javaPrimitiveType, false))
        val request = requireNotNull(currentRequest())
        host.get().supportFragmentManager.beginTransaction().remove(fragment).commitNow()

        deliverLoadFailed(request)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `another decoder error after successful ECC repair still offers manual retry`() {
        val requests = AtomicInteger()
        // Fail at the Glide loader boundary; no native decoder is needed for this recovery test.
        val registry = Glide.get(host.get()).registry
        registry.replace(File::class.java, ByteBuffer::class.java, FailingFileLoaderFactory(ByteBuffer::class.java, requests))
        registry.replace(File::class.java, InputStream::class.java, DisabledFileLoaderFactory())
        registry.replace(File::class.java, ParcelFileDescriptor::class.java, DisabledFileLoaderFactory())
        image.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        image.layout(0, 0, 400, 600)
        val (healthy, damaged) = repairablePngBytes()
        val file = seed("https://example.test/healable.png", damaged)
        await { errorVisible() }

        assertArrayEquals(healthy, file.readBytes())
        assertEquals(2, requests.get())
        assertEquals(0, fetches.get())
    }

    private fun seed(url: String, payload: ByteArray = ByteArray(200).apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xD8.toByte()
            this[2] = 0xFF.toByte()
            this[198] = 0xFF.toByte()
            this[199] = 0xD9.toByte()
        }): File {
        val file = File.createTempFile("recovery", ".jpg", host.get().cacheDir).also {
            it.writeBytes(payload)
            files += it
        }
        val task = ImageLoadTask(ImageRequest(url), scope, object : ImageFetcher {
            override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
                fetches.incrementAndGet()
                allowFetch.await()
                file.writeBytes(payload)
                file
            }
        }, initialFile = file, shouldRetryStall = { false })
        val tasks = ReflectionHelpers.getField<MutableMap<String, ImageLoadTask>>(ImageTaskRegistry, "taskMap")
        tasks[url] = task
        urls += url
        ReflectionHelpers.callInstanceMethod<Void>(fragment, "loadFromNetwork",
            ClassParameter.from(String::class.java, url),
            ClassParameter.from(Boolean::class.javaPrimitiveType, false))
        shadowOf(Looper.getMainLooper()).idle()
        return file
    }

    private fun failCurrentRequest() {
        deliverLoadFailed(requireNotNull(currentRequest()))
    }

    @Suppress("UNCHECKED_CAST")
    private fun deliverLoadFailed(request: Request) {
        val target = ReflectionHelpers.getField<Target<Drawable>>(request, "target")
        val model = ReflectionHelpers.getField<Any?>(request, "model")
        val listeners = ReflectionHelpers.getField<List<RequestListener<Drawable>>?>(request, "requestListeners").orEmpty()
        val error = GlideException("decode error", listOf(IOException("decode error")))
        listeners.forEach { it.onLoadFailed(error, model, target, true) }
    }

    // Capture the real Glide request bound to the view so late decoder errors can be delivered deterministically.
    private fun currentRequest(): Request? =
        image.getTag(com.bumptech.glide.R.id.glide_custom_view_target_tag) as? Request

    private class DisabledFileLoaderFactory<Data> : ModelLoaderFactory<File, Data> {
        override fun build(multiFactory: MultiModelLoaderFactory): ModelLoader<File, Data> =
            object : ModelLoader<File, Data> {
                override fun buildLoadData(model: File, width: Int, height: Int, options: Options) = null
                override fun handles(model: File): Boolean = false
            }
        override fun teardown() = Unit
    }

    private class FailingFileLoaderFactory<Data>(
        private val targetClass: Class<Data>,
        private val counter: AtomicInteger?,
    ) : ModelLoaderFactory<File, Data> {
        override fun build(multiFactory: MultiModelLoaderFactory): ModelLoader<File, Data> =
            object : ModelLoader<File, Data> {
                override fun buildLoadData(model: File, width: Int, height: Int, options: Options) =
                    ModelLoader.LoadData(
                        ObjectKey(model),
                        object : DataFetcher<Data> {
                            override fun loadData(priority: Priority, callback: DataFetcher.DataCallback<in Data>) {
                                counter?.incrementAndGet()
                                callback.onLoadFailed(IOException("decode error"))
                            }
                            override fun cleanup() = Unit
                            override fun cancel() = Unit
                            override fun getDataClass(): Class<Data> = targetClass
                            override fun getDataSource(): DataSource = DataSource.LOCAL
                        },
                    )
                override fun handles(model: File): Boolean = true
            }
        override fun teardown() = Unit
    }

    private fun errorVisible() =
        fragment.requireView().findViewById<View>(R.id.empty_frame).visibility == View.VISIBLE

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            Thread.sleep(5)
        }
        assertTrue("recovery did not settle", condition())
    }
}
