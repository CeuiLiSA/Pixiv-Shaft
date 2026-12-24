package ceui.pixiv.ui.comic.reader

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import ceui.lisa.R
import ceui.pixiv.imageloader.PageImageSource
import com.github.panpf.zoomimage.zoom.ContentScaleCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ComicPagerWebtoonLayoutTest {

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
        val adapter = newAdapter(fillHeight = true)

        val holder = adapter.onCreateViewHolder(parent, 0)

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
}
