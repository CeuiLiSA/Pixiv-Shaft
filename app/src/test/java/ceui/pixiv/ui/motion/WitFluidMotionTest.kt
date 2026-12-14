package ceui.pixiv.ui.motion

import android.app.Application
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.pixiv.feeds.host.ShaftFeedHost
import ceui.pixiv.ui.v3.V3FilterPillBar
import ceui.pixiv.witstudio.motion.WitMorphPillView
import ceui.pixiv.witstudio.motion.WitStaggerReveal
import ceui.pixiv.witstudio.theme.V3Palette
import java.time.Duration
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class WitFluidMotionTest {

    @After
    fun tearDown() {
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(64))
    }

    private fun themedContext(dark: Boolean = false, rtl: Boolean = false): ContextThemeWrapper {
        val app = RuntimeEnvironment.getApplication()
        val cfg = Configuration(app.resources.configuration).apply {
            densityDpi = 160
            uiMode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        return ContextThemeWrapper(app.createConfigurationContext(cfg), R.style.AppTheme).also {
            if (rtl) {
                it.resources.configuration.setLayoutDirection(Locale.forLanguageTag("ar"))
            }
        }
    }

    @Test
    fun `WitStaggerReveal applies pre-draw initial pose, cascades, settles, and cancels cleanly`() {
        val ctx = themedContext()
        val container = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val children = List(4) { idx ->
            View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(400, 120)
                container.addView(this)
                tag = idx
            }
        }
        container.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        container.layout(0, 0, 400, 800)

        var finished = false
        val handle = WitStaggerReveal.playOnNextPreDraw(
            container = container,
            motionEnabledProvider = { true },
            onFinished = { finished = true },
        )
        assertTrue(handle.isActive)

        // Dispatch pre-draw -> frame 0 pose must be applied immediately so cards never flash un-animated,
        // with staggered vertical displacement growing down the reading order.
        container.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(0f, children[0].alpha, 0.01f)
        assertTrue(children[0].translationY > 10f)
        assertTrue(children[0].scaleX < 0.99f)
        assertTrue(children[3].translationY > children[0].translationY)

        // Settle completely -> every card must reset cleanly to identity.
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
        assertTrue(finished)
        assertFalse(handle.isActive)
        for (c in children) {
            assertEquals(1f, c.alpha, 0.001f)
            assertEquals(0f, c.translationY, 0.001f)
            assertEquals(1f, c.scaleX, 0.001f)
            assertEquals(1f, c.scaleY, 0.001f)
        }

        // Mid-flight cancel immediately resets all transforms.
        val cancelHandle = WitStaggerReveal.playOnNextPreDraw(container, motionEnabledProvider = { true })
        container.viewTreeObserver.dispatchOnPreDraw()
        assertTrue(children[0].translationY > 10f)
        cancelHandle.cancel(resetViews = true)
        assertFalse(cancelHandle.isActive)
        for (c in children) {
            assertEquals(1f, c.alpha, 0.001f)
            assertEquals(0f, c.translationY, 0.001f)
            assertEquals(1f, c.scaleX, 0.001f)
        }
    }

    @Test
    fun `WitStaggerReveal respects reduced motion with zero view mutation`() {
        val ctx = themedContext()
        val container = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val child = View(ctx).also {
            container.addView(it, LinearLayout.LayoutParams(400, 120))
        }
        container.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
        )
        container.layout(0, 0, 400, 400)

        var finished = false
        val handle = WitStaggerReveal.playOnNextPreDraw(
            container = container,
            motionEnabledProvider = { false },
            onFinished = { finished = true },
        )
        assertTrue(finished)
        assertFalse(handle.isActive)
        assertEquals(1f, child.alpha, 0.001f)
        assertEquals(0f, child.translationY, 0.001f)
    }

    @Test
    fun `WitMorphPillView never inflates a wrap_content FrameLayout under AT_MOST viewport height`() {
        val ctx = themedContext(dark = true)
        val headerHost = FrameLayout(ctx)
        val morphPill = WitMorphPillView(ctx, defaultHeightDp = 52f)
        val headerRow = View(ctx)
        val tabsRow = View(ctx)

        // Intentionally use MATCH_PARENT on morphPill to verify onMeasure guards against inflation.
        headerHost.addView(
            morphPill,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        headerHost.addView(headerRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 52))

        val chrome = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(headerHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(tabsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 48))
        }

        morphPill.isVisible = true
        chrome.measure(
            View.MeasureSpec.makeMeasureSpec(412, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.AT_MOST),
        )
        chrome.layout(0, 0, 412, chrome.measuredHeight)

        assertEquals("headerHost must stay 52px, never explode to 2400px", 52, headerHost.height)
        assertEquals("Sibling tabs row must keep full 48px height", 48, tabsRow.height)
        assertEquals(100, chrome.height)

        val palette = V3Palette.from(ctx)
        morphPill.configurePalette(
            browseFill = Color.DKGRAY,
            searchFill = Color.GRAY,
            browseStroke = palette.cardHairline,
            searchStroke = palette.alpha30,
            glow = palette.primary,
            sheen = palette.textAccent,
            dark = true,
            strokePx = 1f,
        )
        val bmp = Bitmap.createBitmap(412, 52, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        try {
            morphPill.render(RectF(56f, 8f, 356f, 44f), RectF(12f, 7f, 340f, 45f), 0.5f, entering = true, isRtl = false)
            morphPill.draw(canvas)
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun `V3FilterPillBar glides selection highlight smoothly with spring and honors reduced motion`() {
        val ctx = themedContext()
        val bar = V3FilterPillBar(
            context = ctx,
            labels = listOf("全部", "评论", "点赞", "关注"),
        ) {}
        bar.motionEnabledProvider = { true }
        bar.measure(
            View.MeasureSpec.makeMeasureSpec(412, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.AT_MOST),
        )
        bar.layout(0, 0, 412, bar.measuredHeight)

        bar.select(0)
        val initialBounds = bar.activePillBoundsForTest()
        assertTrue("Selected pill bounds must be positive", initialBounds.width() > 20f)

        bar.select(2)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
        val targetBounds = bar.activePillBoundsForTest()
        assertTrue("Gliding pill should travel right to tab 2", targetBounds.left > initialBounds.right)

        // Reduced motion snaps immediately without waiting for spring ticks.
        bar.motionEnabledProvider = { false }
        bar.select(0)
        val snapped = bar.activePillBoundsForTest()
        assertEquals(initialBounds.left, snapped.left, 1f)
    }

    @Test
    fun `ShaftFeedHost animateFeedReveal resets cards immediately on cancel`() {
        val ctx = themedContext()
        val rv = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                    val v = TextView(parent.context).apply {
                        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 140)
                        text = "Card"
                    }
                    return object : RecyclerView.ViewHolder(v) {}
                }

                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit

                override fun getItemCount(): Int = 3
            }
        }
        rv.measure(
            View.MeasureSpec.makeMeasureSpec(412, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
        )
        rv.layout(0, 0, 412, 600)
        assertEquals(3, rv.childCount)

        val handle = ShaftFeedHost.animateFeedReveal(rv, isFullSwap = false)
        rv.viewTreeObserver.dispatchOnPreDraw()
        assertTrue(rv.getChildAt(0).translationY > 5f)
        handle.cancel(resetViews = true)
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            assertEquals(1f, child.alpha, 0.001f)
            assertEquals(0f, child.translationY, 0.001f)
            assertEquals(1f, child.scaleX, 0.001f)
        }
    }
}
