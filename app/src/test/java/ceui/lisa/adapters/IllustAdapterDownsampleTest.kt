package ceui.lisa.adapters

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.databinding.RecyIllustDetailBinding
import ceui.lisa.transformer.BoundedCenterInsideDownsampleStrategy
import ceui.lisa.utils.Settings
import ceui.lisa.view.DynamicHeightImageView
import ceui.pixiv.api.model.Illust
import ceui.pixiv.config.RemoteAppConfigPlanTest
import com.bumptech.glide.Glide
import com.bumptech.glide.GlideBuilder
import com.bumptech.glide.RequestBuilder
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy
import com.bumptech.glide.load.resource.bitmap.Downsampler
import com.bumptech.glide.request.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [24, 35],
    application = IllustAdapterDownsampleTest.TestApplication::class,
    shadows = [RemoteAppConfigPlanTest.MemoryMMKV::class],
    instrumentedPackages = ["com.tencent.mmkv"],
)
class IllustAdapterDownsampleTest {
    class TestApplication : Shaft() {
        private val client by lazy { OkHttpClient() }
        override fun onCreate() = Unit
        override fun getOkHttpClient() = client
    }

    private lateinit var host: FragmentActivity
    private lateinit var owner: Fragment
    private val adapters = mutableListOf<IllustAdapter>()

    @Before
    fun setUp() {
        RemoteAppConfigPlanTest.MemoryMMKV.values.clear()
        val app = RuntimeEnvironment.getApplication()
        Shaft.sSettings = Settings()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        Glide.init(app, GlideBuilder())
        host = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()
        host.setTheme(R.style.AppTheme)
        owner = Fragment()
        host.supportFragmentManager.beginTransaction().add(owner, "owner").commitNow()
    }

    @After
    fun tearDown() {
        adapters.forEach { it.release() }
        host.finish()
        Glide.tearDown()
        RemoteAppConfigPlanTest.MemoryMMKV.values.clear()
    }

    @Test
    fun `detail request preserves hardware bitmap decoding and bounded center-inside downsampling`() {
        // 3840x2160 (16:9): landscape artwork that pads to maxHeight on phone without entering panorama mode.
        val singleLandscape = Illust(id = 3344L, type = "illust", page_count = 1, width = 3840, height = 2160)
        val adapter = createAdapter(singleLandscape)
        val holder = bindPage(adapter)
        holder.baseBind.illust.layout(0, 0, 1080, 1680)

        val localReq = configureRequest(adapter, holder, "file:///x.jpg", 0, holder.baseBind.illust, localSource = true)
        assertFalse(
            "must disable custom transforms so Glide does not force CENTER_OUTSIDE",
            localReq.isTransformationAllowed,
        )
        assertTrue(
            "must keep isScaleOnlyOrNoTransform=true so API 29+ enables Bitmap.Config.HARDWARE",
            ReflectionHelpers.getField<Boolean>(localReq, "isScaleOnlyOrNoTransform"),
        )
        assertEquals(
            BoundedCenterInsideDownsampleStrategy.INSTANCE,
            localReq.options.get(DownsampleStrategy.OPTION),
        )
        assertEquals(
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
            localReq.options.get(Downsampler.ALLOW_HARDWARE_CONFIG),
        )
        assertEquals(1080, localReq.overrideWidth)
        assertEquals(BoundedCenterInsideDownsampleStrategy.DEFAULT_MAX_EDGE, localReq.overrideHeight)
        assertEquals(DiskCacheStrategy.NONE, localReq.diskCacheStrategy)

        val networkReq =
            configureRequest(adapter, holder, "https://img.test/a.jpg", 0, holder.baseBind.illust, localSource = false)
        assertEquals(DiskCacheStrategy.AUTOMATIC, networkReq.diskCacheStrategy)
    }

    @Test
    fun `fit viewport setting opts manga into viewport fit and bounds decode height without tablet layout`() {
        val manga = Illust(id = 3346L, type = "manga", page_count = 1, width = 1000, height = 2000)

        Shaft.sSettings.isTabletLayout = false
        Shaft.sSettings.isIllustDetailFitViewport = false
        val defaultAdapter = createAdapter(manga)
        val defaultHolder = bindPage(defaultAdapter)
        assertFalse(ReflectionHelpers.getField<Boolean>(defaultHolder.baseBind.illust, "fitPortraitInViewport"))
        assertFalse(ReflectionHelpers.getField<Boolean>(defaultHolder.baseBind.illustHd, "fitPortraitInViewport"))

        Shaft.sSettings.isIllustDetailFitViewport = true
        val fitAdapter = createAdapter(manga)
        val fitHolder = bindPage(fitAdapter)
        assertTrue(ReflectionHelpers.getField<Boolean>(fitHolder.baseBind.illust, "fitPortraitInViewport"))
        assertTrue(ReflectionHelpers.getField<Boolean>(fitHolder.baseBind.illustHd, "fitPortraitInViewport"))

        fitHolder.itemView.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        val list = RecyclerView(host).apply {
            layoutManager = LinearLayoutManager(host)
            setPadding(0, 0, 0, 100)
            adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun getItemCount() = 1
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = fitHolder
                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
            }
        }
        host.setContentView(list, ViewGroup.LayoutParams(1600, 2400))
        repeat(2) {
            list.measure(
                View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
            )
            list.layout(0, 0, 1600, 2400)
            shadowOf(Looper.getMainLooper()).idle()
        }

        val fitReq =
            configureRequest(fitAdapter, fitHolder, "file:///m.jpg", 0, fitHolder.baseBind.illust, localSource = true)
        assertEquals(1600, fitReq.overrideWidth)
        assertEquals(2300, fitReq.overrideHeight)
    }

    @Test
    fun `hardware bitmap is gated by observed gpu max texture edge for panoramas and tall strips`() {
        val panorama = Illust(id = 3345L, type = "illust", page_count = 1, width = 17300, height = 1750)
        val adapter = createAdapter(panorama)
        val holder = bindPage(adapter)

        // Before any hardware draw, max texture edge falls back to 4096 -> 8192px panorama stays software.
        val beforeDrawReq =
            configureRequest(adapter, holder, "file:///p.jpg", 0, holder.baseBind.illust, localSource = true)
        assertEquals(8192, beforeDrawReq.overrideWidth)
        assertEquals(ReflectionHelpers.getField<Int>(adapter, "panoramaBoxHeight"), beforeDrawReq.overrideHeight)
        assertEquals(false, beforeDrawReq.options.get(Downsampler.ALLOW_HARDWARE_CONFIG))

        // On a 4096-capped GPU, 8192px panorama must remain software so Skia can tile safely.
        ReflectionHelpers.setField(holder.baseBind.illust, "hardwareCanvasMaxEdge", 4096)
        val smallGpuReq =
            configureRequest(adapter, holder, "file:///p.jpg", 0, holder.baseBind.illust, localSource = true)
        assertEquals(false, smallGpuReq.options.get(Downsampler.ALLOW_HARDWARE_CONFIG))

        // On modern 8192/16384 GPUs (e.g. Pixel 8), 8192px panorama enables HARDWARE on API 29+.
        ReflectionHelpers.setField(holder.baseBind.illust, "hardwareCanvasMaxEdge", 16384)
        val largeGpuReq =
            configureRequest(adapter, holder, "file:///p.jpg", 0, holder.baseBind.illust, localSource = true)
        assertEquals(
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
            largeGpuReq.options.get(Downsampler.ALLOW_HARDWARE_CONFIG),
        )
    }

    @Test
    fun `occluded base image clears after original overlay settles and cancels in-flight base request`() {
        val work = Illust(id = 1144L, type = "illust", page_count = 2, width = 600, height = 800)
        val adapter = createAdapter(work)
        val holder = bindPage(adapter)
        val original = ColorDrawable(Color.BLUE)
        holder.baseBind.illustHd.setImageDrawable(original)
        holder.baseBind.illustHd.visibility = View.VISIBLE

        ReflectionHelpers.callInstanceMethod<Void>(
            adapter,
            "scheduleClearOccludedBase",
            ReflectionHelpers.ClassParameter.from(ViewHolder::class.java, holder),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 0),
            ReflectionHelpers.ClassParameter.from(String::class.java, "preview-0"),
            ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, 350L),
        )
        assertNotNull(holder.baseBind.illust.drawable)

        shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
        assertNull("occluded base drawable must be released after crossfade", holder.baseBind.illust.drawable)
        assertEquals(View.VISIBLE, holder.baseBind.illust.visibility)
        assertEquals("preview-0", holder.baseBind.illust.getTag(R.id.tag_image_url))
        assertSame(original, holder.baseBind.illustHd.drawable)

        // Even when base drawable is still null (in-flight async load), scheduled clear must still clear Glide target.
        holder.baseBind.illust.setImageDrawable(null)
        Glide.with(owner).asBitmap().load("https://img.test/inflight.jpg").into(holder.baseBind.illust)
        assertNotNull(holder.baseBind.illust.getTag(com.bumptech.glide.R.id.glide_custom_view_target_tag))
        ReflectionHelpers.callInstanceMethod<Void>(
            adapter,
            "scheduleClearOccludedBase",
            ReflectionHelpers.ClassParameter.from(ViewHolder::class.java, holder),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 0),
            ReflectionHelpers.ClassParameter.from(String::class.java, "preview-0"),
            ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, 0L),
        )
        shadowOf(Looper.getMainLooper()).idle()
        val clearedRequest =
            holder.baseBind.illust.getTag(com.bumptech.glide.R.id.glide_custom_view_target_tag) as? Request
        assertTrue(
            "in-flight base request must be cleared once overlay is visible",
            clearedRequest == null || clearedRequest.isCleared,
        )

        // Rebinding another page cancels any pending delayed base clear from the previous page.
        val replacementBase = ColorDrawable(Color.GREEN)
        holder.baseBind.illust.setImageDrawable(replacementBase)
        ReflectionHelpers.callInstanceMethod<Void>(
            adapter,
            "scheduleClearOccludedBase",
            ReflectionHelpers.ClassParameter.from(ViewHolder::class.java, holder),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 0),
            ReflectionHelpers.ClassParameter.from(String::class.java, "preview-0"),
            ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, 350L),
        )
        adapter.onBindViewHolder(holder, 1)
        holder.baseBind.illust.setImageDrawable(replacementBase)
        shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
        assertSame(replacementBase, holder.baseBind.illust.drawable)
    }

    @Test
    fun `rememberDecodedRatio reloads non-original panorama but skips redundant reload in original mode`() {
        val viewFragment = ViewBackedFragment()
        host.supportFragmentManager.beginTransaction().add(android.R.id.content, viewFragment).commitNow()
        val unknownDims = Illust(id = 4455L, type = "illust", page_count = 1, width = 0, height = 0)
        val panoramaBitmap = Bitmap.createBitmap(600, 60, Bitmap.Config.ARGB_8888)
        try {
            // 1) Original mode already active -> must NOT post redundant loadIllust reload.
            Shaft.sSettings.isShowOriginalPreviewImage = true
            val origAdapter = createAdapter(unknownDims, viewFragment)
            ReflectionHelpers.setField(origAdapter, "initialLocalScanPending", false)
            ReflectionHelpers.getField<MutableMap<Int, Boolean>>(origAdapter, "destinationChecks")[0] = true
            val origHolder = bindPage(origAdapter)
            (viewFragment.requireView() as FrameLayout).addView(origHolder.baseBind.root)
            origHolder.baseBind.illust.setTag(R.id.tag_image_url, "https://img.test/p0-orig.jpg")
            origHolder.baseBind.reload.visibility = View.GONE
            ReflectionHelpers.callInstanceMethod<Void>(
                origAdapter,
                "rememberDecodedRatio",
                ReflectionHelpers.ClassParameter.from(ViewHolder::class.java, origHolder),
                ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 0),
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true),
                ReflectionHelpers.ClassParameter.from(Bitmap::class.java, panoramaBitmap),
            )
            assertTrue(origHolder.baseBind.illust.isPanorama)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.GONE, origHolder.baseBind.reload.visibility)

            // 2) Non-original mode -> newly discovered panorama MUST post loadIllust upgrade.
            Shaft.sSettings.isShowOriginalPreviewImage = false
            val largeAdapter = createAdapter(unknownDims, viewFragment)
            ReflectionHelpers.setField(largeAdapter, "initialLocalScanPending", false)
            ReflectionHelpers.getField<MutableMap<Int, Boolean>>(largeAdapter, "destinationChecks")[0] = true
            val largeHolder = bindPage(largeAdapter)
            (viewFragment.requireView() as FrameLayout).addView(largeHolder.baseBind.root)
            largeHolder.baseBind.illust.setTag(R.id.tag_image_url, "https://img.test/p0-large.jpg")
            largeHolder.baseBind.reload.visibility = View.GONE
            ReflectionHelpers.callInstanceMethod<Void>(
                largeAdapter,
                "rememberDecodedRatio",
                ReflectionHelpers.ClassParameter.from(ViewHolder::class.java, largeHolder),
                ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 0),
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true),
                ReflectionHelpers.ClassParameter.from(Bitmap::class.java, panoramaBitmap),
            )
            shadowOf(Looper.getMainLooper()).idle()
            // Work has no URLs, so the posted loadIllust() upgrade enters loadFromNetwork and reveals reload.
            assertEquals(View.VISIBLE, largeHolder.baseBind.reload.visibility)
        } finally {
            panoramaBitmap.recycle()
        }
    }

    @Test
    fun `renderOverlay decodes original image bounds off main thread and ignores released adapter`() {
        val work = Illust(id = 5566L, type = "illust", page_count = 2, width = 100, height = 100)
        val adapter = createAdapter(work)
        val holder = bindPage(adapter)
        val guardUrl = "https://img.test/p1-orig.png"
        holder.baseBind.illust.setTag(R.id.tag_image_url, guardUrl)

        val pngFile = File.createTempFile("illust_bounds_", ".png", RuntimeEnvironment.getApplication().cacheDir)
        val bmp = Bitmap.createBitmap(200, 400, Bitmap.Config.ARGB_8888)
        try {
            FileOutputStream(pngFile).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val sizedPages = ReflectionHelpers.getField<MutableSet<Int>>(adapter, "overlaySizedPages")
            val pageRatio = ReflectionHelpers.getField<MutableMap<Int, Float>>(adapter, "pageRatio")

            ReflectionHelpers.callInstanceMethod<Void>(
                adapter,
                "renderOverlay",
                ReflectionHelpers.ClassParameter.from(ViewHolder::class.java, holder),
                ReflectionHelpers.ClassParameter.from(File::class.java, pngFile),
                ReflectionHelpers.ClassParameter.from(String::class.java, guardUrl),
                ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 0),
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false),
            )

            // Synchronous return before main looper drains: bounds decode is dispatched off-main.
            assertFalse("overlay bounds decode must run asynchronously off main thread", sizedPages.contains(0))

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!sizedPages.contains(0)) {
                check(System.nanoTime() < deadline) { "Timed out waiting for async bounds decode" }
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals(2.0f, pageRatio[0] ?: 0f, 0.01f)

            // Releasing adapter before async callback runs must be a safe no-op.
            val releasedAdapter = createAdapter(work)
            val releasedHolder = bindPage(releasedAdapter)
            releasedHolder.baseBind.illust.setTag(R.id.tag_image_url, guardUrl)
            ReflectionHelpers.callInstanceMethod<Void>(
                releasedAdapter,
                "renderOverlay",
                ReflectionHelpers.ClassParameter.from(ViewHolder::class.java, releasedHolder),
                ReflectionHelpers.ClassParameter.from(File::class.java, pngFile),
                ReflectionHelpers.ClassParameter.from(String::class.java, guardUrl),
                ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 0),
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false),
            )
            releasedAdapter.release()
            Thread.sleep(50)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(
                ReflectionHelpers.getField<MutableSet<Int>>(releasedAdapter, "overlaySizedPages").contains(0),
            )
        } finally {
            bmp.recycle()
            pngFile.delete()
        }
    }

    class ViewBackedFragment : Fragment() {
        override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?,
        ): View = FrameLayout(requireContext())
    }

    private fun configureRequest(
        adapter: IllustAdapter,
        holder: ViewHolder<RecyIllustDetailBinding>,
        model: String,
        position: Int,
        targetView: DynamicHeightImageView,
        localSource: Boolean,
    ): RequestBuilder<Bitmap> = ReflectionHelpers.callInstanceMethod(
        adapter,
        "configureDetailRequest",
        ReflectionHelpers.ClassParameter.from(
            RequestBuilder::class.java,
            Glide.with(owner).asBitmap().load(model),
        ),
        ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, position),
        ReflectionHelpers.ClassParameter.from(RecyIllustDetailBinding::class.java, holder.baseBind),
        ReflectionHelpers.ClassParameter.from(DynamicHeightImageView::class.java, targetView),
        ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, localSource),
    )

    private fun createAdapter(illust: Illust, fragment: Fragment = owner): IllustAdapter =
        object : IllustAdapter(host, fragment, illust, 600, false) {
            override fun scanLocalDownloads() = Unit
        }.also {
            it.setKeepPinnedPages(true)
            adapters += it
        }

    private fun bindPage(adapter: IllustAdapter, page: Int = 0): ViewHolder<RecyIllustDetailBinding> {
        val holder = ViewHolder(RecyIllustDetailBinding.inflate(LayoutInflater.from(host)))
        adapter.onBindViewHolder(holder, page)
        holder.baseBind.illust.setImageDrawable(ColorDrawable(Color.RED))
        holder.baseBind.illust.setTag(R.id.tag_image_url, "preview-$page")
        holder.baseBind.reload.visibility = View.GONE
        return holder
    }
}
