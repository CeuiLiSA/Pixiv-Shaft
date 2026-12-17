package ceui.lisa.transformer

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.viewpager.widget.ViewPager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35])
class MorphSliderPageTransformerTest {

    @Test
    fun `resting and offscreen pages clear transforms and offsets`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val page = createMeasuredPage(activity, 1080, 2400)
            val transformer = MorphSliderPageTransformer(
                backdropColor = Color.BLACK,
                isNightMode = true,
                motionEnabledProvider = { true },
            )

            // First put page into an active mid-swipe state
            transformer.transformPage(page, 0.4f)
            assertEquals(-1080f * 0.4f, page.translationX, 0.01f)
            assertEquals(MorphSliderPageTransformer.TOP_PAGE_TRANSLATION_Z, page.translationZ, 0.001f)

            // Settle to resting current page
            transformer.transformPage(page, 0f)
            assertEquals(0f, page.translationX, 0.001f)
            assertEquals(0f, page.translationZ, 0.001f)
            assertEquals(1f, page.scaleX, 0.001f)
            assertEquals(1f, page.scaleY, 0.001f)
            assertEquals(1f, page.alpha, 0.001f)

            // Verify 1px-2px scroll on a wide 2400px tablet stays locked in place without snapping
            val tabletPage = createMeasuredPage(activity, 2400, 1600)
            val twoPxPos = -2f / 2400f
            transformer.transformPage(tabletPage, twoPxPos)
            assertEquals(2f, tabletPage.translationX, 0.01f)
            assertEquals(1f, tabletPage.alpha, 0.001f)

            // Move completely offscreen
            transformer.transformPage(page, 1f)
            assertEquals(0f, page.translationX, 0.001f)
            assertEquals(0f, page.translationZ, 0.001f)
            assertEquals(1f, page.scaleX, 0.001f)
            assertEquals(1f, page.scaleY, 0.001f)
            assertEquals(0f, page.alpha, 0.001f)

            transformer.transformPage(page, -1f)
            assertEquals(0f, page.translationX, 0.001f)
            assertEquals(0f, page.translationZ, 0.001f)
            assertEquals(0f, page.alpha, 0.001f)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `mid-swipe stacks left and right pages in place with deterministic z order`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val leftPage = createMeasuredPage(activity, 1000, 2000)
            val rightPage = createMeasuredPage(activity, 1000, 2000)
            val transformer = MorphSliderPageTransformer(
                backdropColor = Color.WHITE,
                isNightMode = false,
                motionEnabledProvider = { true },
                uptimeMillisProvider = { 10_000L },
            )
            transformer.updateScrollPhase(leftPageIndex = 2)

            // Swipe 40% from leftPage to rightPage: leftPos = -0.4, rightPos = +0.6
            transformer.transformPage(leftPage, -0.4f)
            transformer.transformPage(rightPage, 0.6f)

            assertEquals(400f, leftPage.translationX, 0.01f)
            assertEquals(-600f, rightPage.translationX, 0.01f)
            assertEquals(0f, leftPage.translationZ, 0.001f)
            assertEquals(MorphSliderPageTransformer.TOP_PAGE_TRANSLATION_Z, rightPage.translationZ, 0.001f)
            assertEquals(1f, leftPage.alpha, 0.001f)

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                // Pre-RenderEffect fallback uses smoothstep crossfade + subtle scale breath
                val expectedAlpha = MorphSliderPageTransformer.smoothstep(0.4f)
                assertEquals(expectedAlpha, rightPage.alpha, 0.001f)
                assertTrue(leftPage.scaleX > 1f)
                assertTrue(rightPage.scaleX > 1f)
            } else {
                // API 31+ either applies AGSL shader (alpha=1, scale=1) or blur/crossfade fallback
                assertTrue(rightPage.alpha in 0f..1f)
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `reduced motion uses clean in-place smoothstep crossfade without scaling`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val leftPage = createMeasuredPage(activity, 800, 1600)
            val rightPage = createMeasuredPage(activity, 800, 1600)
            val transformer = MorphSliderPageTransformer(
                backdropColor = Color.BLACK,
                isNightMode = true,
                motionEnabledProvider = { false },
            )

            transformer.transformPage(leftPage, -0.5f)
            transformer.transformPage(rightPage, 0.5f)

            assertEquals(400f, leftPage.translationX, 0.01f)
            assertEquals(-400f, rightPage.translationX, 0.01f)
            assertEquals(1f, leftPage.scaleX, 0.001f)
            assertEquals(1f, rightPage.scaleX, 0.001f)
            assertEquals(1f, leftPage.alpha, 0.001f)
            assertEquals(0.5f, rightPage.alpha, 0.001f)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `non-finite positions and zero-size views reset safely`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val zeroPage = View(activity)
            val sizedPage = createMeasuredPage(activity, 600, 800)
            val transformer = MorphSliderPageTransformer(
                backdropColor = Color.BLACK,
                isNightMode = true,
                motionEnabledProvider = { true },
            )

            transformer.transformPage(zeroPage, 0.5f)
            assertEquals(0f, zeroPage.translationX, 0.001f)
            assertEquals(0f, zeroPage.alpha, 0.001f)

            transformer.transformPage(sizedPage, Float.NaN)
            assertEquals(0f, sizedPage.translationX, 0.001f)
            assertEquals(0f, sizedPage.alpha, 0.001f)

            transformer.transformPage(sizedPage, Float.POSITIVE_INFINITY)
            assertEquals(0f, sizedPage.translationX, 0.001f)
            assertEquals(0f, sizedPage.alpha, 0.001f)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `offscreen pages never intercept touches from the visible resting page`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val host = FrameLayout(activity)
            val touches = mutableListOf<Int>()
            fun page(id: Int) = FrameLayout(activity).apply {
                addView(
                    View(activity).apply {
                        setOnTouchListener { _, event ->
                            if (event.action == MotionEvent.ACTION_DOWN) touches += id
                            true
                        }
                    },
                    FrameLayout.LayoutParams(600, 800),
                )
                host.addView(this, FrameLayout.LayoutParams(600, 800))
            }
            val current = page(0)
            val next = page(1)
            activity.setContentView(host)
            host.measure(
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            )
            host.layout(0, 0, 600, 800)
            next.layout(600, 0, 1200, 800)

            val transformer = MorphSliderPageTransformer(
                backdropColor = Color.BLACK,
                isNightMode = true,
                motionEnabledProvider = { true },
            )

            transformer.transformPage(current, 0f)
            transformer.transformPage(next, 1f)
            tap(host)
            assertEquals(listOf(0), touches)

            // Mid-swipe then settle to next page
            transformer.transformPage(current, -0.5f)
            transformer.transformPage(next, 0.5f)
            transformer.transformPage(current, -1f)
            transformer.transformPage(next, 0f)
            current.layout(-600, 0, 0, 800)
            next.layout(0, 0, 600, 800)
            tap(host)
            assertEquals(listOf(0, 1), touches)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `attachTo cleans up on scroll idle and detach restores child views`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val pager = ViewPager(activity)
            val page0 = View(activity)
            val page1 = View(activity)
            pager.addView(page0, ViewPager.LayoutParams())
            pager.addView(page1, ViewPager.LayoutParams())
            activity.setContentView(pager)
            pager.measure(
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            )
            pager.layout(0, 0, 600, 800)
            page0.layout(0, 0, 600, 800)
            page1.layout(600, 0, 1200, 800)

            val transformer = MorphSliderPageTransformer.attachTo(pager)
            transformer.transformPage(page0, -0.3f)
            transformer.transformPage(page1, 0.7f)
            assertEquals(180f, page0.translationX, 0.01f)
            assertEquals(-420f, page1.translationX, 0.01f)

            transformer.onScrollIdle()
            assertEquals(0f, page0.translationX, 0.001f)
            assertEquals(1f, page0.alpha, 0.001f)
            assertEquals(0f, page1.translationX, 0.001f)
            assertEquals(0f, page1.alpha, 0.001f)

            transformer.detach()
            assertEquals(1f, page1.alpha, 0.001f)
            // After detach, further transformPage calls safely reset instead of applying morph effects
            transformer.transformPage(page0, -0.4f)
            assertEquals(0f, page0.translationX, 0.001f)
            assertEquals(0f, page0.translationZ, 0.001f)
            assertEquals(1f, page0.alpha, 0.001f)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `agsl source declares all required uniforms and spec-compliant smoothstep`() {
        val source = MorphSliderPageTransformer.AGSL_SOURCE
        val requiredUniforms = listOf(
            "uniform shader content;",
            "uniform float2 uResolution;",
            "uniform float uProgress;",
            "uniform float uRole;",
            "uniform float uPhase;",
            "uniform float uIntensity;",
            "uniform float uScale;",
            "uniform float uAberration;",
            "uniform float uVignette;",
            "uniform float3 uOverlay;",
            "uniform float3 uBackdrop;",
        )
        requiredUniforms.forEach { uniform ->
            assertTrue("Missing AGSL uniform: $uniform", source.contains(uniform))
        }
        assertFalse(
            "AGSL smoothstep must have edge0 < edge1 per SkSL spec",
            source.contains("smoothstep(1.25, 0.25"),
        )
    }

    private fun createMeasuredPage(activity: Activity, width: Int, height: Int): View = View(activity).apply {
        measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        layout(0, 0, width, height)
    }

    private fun tap(host: View) {
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(0, 0, action, 300f, 400f, 0)
            try {
                host.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
    }
}
