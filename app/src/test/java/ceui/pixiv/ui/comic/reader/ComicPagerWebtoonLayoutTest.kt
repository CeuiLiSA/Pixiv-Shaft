package ceui.pixiv.ui.comic.reader

import android.app.Application
import android.graphics.Bitmap
import android.media.ExifInterface
import android.net.Uri
import android.view.ContextThemeWrapper
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import ceui.lisa.R
import ceui.pixiv.imageloader.PageImageSource
import com.github.panpf.zoomimage.zoom.ContentScaleCompat
import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ComicPagerWebtoonLayoutTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class TestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply {
            currentState = Lifecycle.State.RESUMED
        }

        override val lifecycle: Lifecycle get() = registry
    }

    private fun themedParent(): FrameLayout =
        FrameLayout(ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme))

    private fun newAdapter(
        fillHeight: Boolean,
        initialPageSizeProvider: ((Int) -> Pair<Int, Int>?)? = null,
    ): ComicPagerAdapter = ComicPagerAdapter(
        lifecycleOwner = TestLifecycleOwner(),
        urlResolver = { it.originalUrl },
        pageSourceResolver = { _, _ -> PageImageSource.Unavailable },
        contentScaleProvider = { ContentScaleCompat.FillWidth },
        onSingleTap = {},
        initialPageSizeProvider = initialPageSizeProvider,
    ).apply {
        this.fillHeight = fillHeight
    }

    @Test
    fun `webtoon mode sets root container height to WRAP_CONTENT so pages stack without screen-sized gaps`() {
        val parent = themedParent()
        val adapter = newAdapter(fillHeight = false)

        val holder = adapter.onCreateViewHolder(parent, 0)

        assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, holder.binding.root.layoutParams.height)
    }

    @Test
    fun `paged mode keeps root container and image height as MATCH_PARENT for ViewPager2`() {
        val parent = themedParent()
        val adapter = newAdapter(
            fillHeight = true,
            initialPageSizeProvider = { 2000 to 1200 },
        )

        val holder = adapter.onCreateViewHolder(parent, 0)
        holder.bind(
            ComicReaderV3ViewModel.ComicPage(
                index = 0,
                previewUrl = "https://example.com/p0_preview.jpg",
                originalUrl = "https://example.com/p0_orig.jpg",
            ),
        )

        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, holder.binding.root.layoutParams.height)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, holder.binding.image.layoutParams.height)
    }

    @Test
    fun `computeWebtoonImageHeight scales proportionally to container width across aspect ratios`() {
        // Landscape 2000x1200 in 1080px viewport -> 648px
        assertEquals(
            648,
            ComicPagerAdapter.computeWebtoonImageHeight(1080, 2000, 1200, ContentScaleCompat.FillWidth),
        )
        // Small image 600x400 in 1080px viewport:
        // FillWidth stretches to 720px; Inside keeps original 400px.
        assertEquals(
            720,
            ComicPagerAdapter.computeWebtoonImageHeight(1080, 600, 400, ContentScaleCompat.FillWidth),
        )
        assertEquals(
            400,
            ComicPagerAdapter.computeWebtoonImageHeight(1080, 600, 400, ContentScaleCompat.Inside),
        )
        // Tall webtoon strip 1000x5000 in 1080px viewport -> 5400px
        assertEquals(
            5400,
            ComicPagerAdapter.computeWebtoonImageHeight(1080, 1000, 5000, ContentScaleCompat.FillWidth),
        )
    }

    @Test
    fun `computeWebtoonDecodeOverride caps preview bitmap height only for ultra-tall strips`() {
        assertNull(ComicPagerAdapter.computeWebtoonDecodeOverride(1080, 2400))
        assertNull(
            ComicPagerAdapter.computeWebtoonDecodeOverride(
                1080,
                ComicPagerAdapter.MAX_WEBTOON_DECODE_EDGE,
            ),
        )
        assertEquals(
            1080 to ComicPagerAdapter.MAX_WEBTOON_DECODE_EDGE,
            ComicPagerAdapter.computeWebtoonDecodeOverride(1080, 8000),
        )
    }

    @Test
    fun `resolveWebtoonContentScale upgrades Inside to Fit only when decode override caps height`() {
        assertEquals(
            ContentScaleCompat.Fit,
            ComicPagerAdapter.resolveWebtoonContentScale(
                ContentScaleCompat.Inside,
                1080 to ComicPagerAdapter.MAX_WEBTOON_DECODE_EDGE,
            ),
        )
        assertEquals(
            ContentScaleCompat.Inside,
            ComicPagerAdapter.resolveWebtoonContentScale(ContentScaleCompat.Inside, null),
        )
        assertEquals(
            ContentScaleCompat.FillWidth,
            ComicPagerAdapter.resolveWebtoonContentScale(
                ContentScaleCompat.FillWidth,
                1080 to ComicPagerAdapter.MAX_WEBTOON_DECODE_EDGE,
            ),
        )
    }

    @Test
    fun `resolveSyncedDrawableSize uses relative drift so tall strips are not overwritten by floored thumbnails`() {
        // 1000x20000 strip capped at 4096 -> Glide floors width to 204 (ratio 20.078 vs 20.0, 0.39% drift)
        assertNull(
            ComicPagerAdapter.resolveSyncedDrawableSize(
                cachedSize = 1000 to 20000,
                drawableWidth = 204,
                drawableHeight = 4096,
            ),
        )
        // Wide panorama 4000x200 vs mismatched 400x40 (100% relative drift) should still trigger update
        assertEquals(
            400 to 40,
            ComicPagerAdapter.resolveSyncedDrawableSize(
                cachedSize = 4000 to 200,
                drawableWidth = 400,
                drawableHeight = 40,
            ),
        )
        // EXIF 90-degree fallback swaps cached dimensions while preserving original pixel scale
        assertEquals(
            1000 to 4000,
            ComicPagerAdapter.resolveSyncedDrawableSize(
                cachedSize = 4000 to 1000,
                drawableWidth = 270,
                drawableHeight = 1080,
            ),
        )
    }

    @Test
    fun `applyExifOrientation swaps dimensions for quarter-turn orientations only`() {
        assertEquals(1000 to 4000, ComicPagerAdapter.applyExifOrientation(4000, 1000, ExifInterface.ORIENTATION_ROTATE_90))
        assertEquals(1000 to 4000, ComicPagerAdapter.applyExifOrientation(4000, 1000, ExifInterface.ORIENTATION_ROTATE_270))
        assertEquals(1000 to 4000, ComicPagerAdapter.applyExifOrientation(4000, 1000, ExifInterface.ORIENTATION_TRANSPOSE))
        assertEquals(1000 to 4000, ComicPagerAdapter.applyExifOrientation(4000, 1000, ExifInterface.ORIENTATION_TRANSVERSE))
        assertEquals(4000 to 1000, ComicPagerAdapter.applyExifOrientation(4000, 1000, ExifInterface.ORIENTATION_NORMAL))
        assertEquals(4000 to 1000, ComicPagerAdapter.applyExifOrientation(4000, 1000, ExifInterface.ORIENTATION_ROTATE_180))
    }

    @Test
    fun `webtoon size cache distinguishes preview and original URLs when loadOriginal toggles`() {
        val previewFile = writePng("preview.png", width = 120, height = 160)
        val originalFile = writePng("original.png", width = 600, height = 800)
        var loadOriginal = false
        val parent = themedParent().apply {
            layout(0, 0, 400, 800)
        }
        val page = ComicReaderV3ViewModel.ComicPage(
            index = 1,
            previewUrl = "https://example.com/p1_preview.png",
            originalUrl = "https://example.com/p1_original.png",
        )
        val adapter = ComicPagerAdapter(
            lifecycleOwner = TestLifecycleOwner(),
            urlResolver = { if (loadOriginal) it.originalUrl else it.previewUrl },
            pageSourceResolver = { _, url ->
                val file = if (url == page.originalUrl) originalFile else previewFile
                PageImageSource.Local(Uri.fromFile(file), file, PageImageSource.Origin.Cached)
            },
            contentScaleProvider = { ContentScaleCompat.Inside },
            onSingleTap = {},
        ).apply {
            fillHeight = false
        }

        val holder = adapter.onCreateViewHolder(parent, 0)
        holder.bind(page)
        awaitHeight(holder, expected = 160)

        loadOriginal = true
        holder.bind(page)
        // Original 600x800 > 400px container width -> scales down to 400 * 800 / 600 = 533px
        awaitHeight(holder, expected = 533)
    }

    @Test
    fun `webtoon translated page computes exact height from translated file instead of staying at placeholder`() {
        val translatedFile = writePng("translated.png", width = 800, height = 1600)
        val parent = themedParent().apply {
            layout(0, 0, 400, 800)
        }
        val page = ComicReaderV3ViewModel.ComicPage(
            index = 2,
            previewUrl = "https://example.com/p2_preview.png",
            originalUrl = "https://example.com/p2_original.png",
        )
        val adapter = ComicPagerAdapter(
            lifecycleOwner = TestLifecycleOwner(),
            urlResolver = { it.originalUrl },
            pageSourceResolver = { _, _ -> PageImageSource.Unavailable },
            contentScaleProvider = { ContentScaleCompat.FillWidth },
            onSingleTap = {},
        ).apply {
            fillHeight = false
            updateTranslatedPaths(mapOf(2 to translatedFile.absolutePath))
        }

        val holder = adapter.onCreateViewHolder(parent, 0)
        holder.bind(page)
        // 800x1600 in 400px container -> 800px
        awaitHeight(holder, expected = 800)
    }

    private fun writePng(name: String, width: Int, height: Int): File {
        val file = tempFolder.newFile(name)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
        return file
    }

    private fun awaitHeight(holder: ComicPagerAdapter.PageHolder, expected: Int) {
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (holder.binding.image.layoutParams.height == expected) {
                return
            }
            Thread.sleep(10)
        }
        assertEquals(expected, holder.binding.image.layoutParams.height)
    }
}
