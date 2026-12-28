package ceui.lisa.transformer

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.viewpager.widget.ViewPager
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.fragments.SettingsCatalog
import ceui.lisa.utils.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35])
class IllustDetailPageTransformerTest {

    @Test
    fun `resting and offscreen pages clear transforms and offsets across all shader styles`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val page = createMeasuredPage(activity, 1080, 2400)
            val tabletPage = createMeasuredPage(activity, 2400, 1600)

            for (style in IllustDetailTransitionStyle.entries.filter { it.usesShader }) {
                val transformer = IllustDetailPageTransformer(
                    backdropColor = Color.BLACK,
                    isNightMode = true,
                    initialStyle = style,
                    motionEnabledProvider = { true },
                )

                // Mid-swipe state
                val activePos = if (style.leftOnTop) -0.4f else 0.4f
                transformer.transformPage(page, activePos)
                assertEquals(-1080f * activePos, page.translationX, 0.01f)
                assertEquals(
                    "Top page for $style should lift translationZ",
                    IllustDetailPageTransformer.TOP_PAGE_TRANSLATION_Z,
                    page.translationZ,
                    0.001f,
                )

                // Settle to resting current page
                transformer.transformPage(page, 0f)
                assertEquals(0f, page.translationX, 0.001f)
                assertEquals(0f, page.translationZ, 0.001f)
                assertEquals(1f, page.scaleX, 0.001f)
                assertEquals(1f, page.scaleY, 0.001f)
                assertEquals(1f, page.alpha, 0.001f)

                // Subpixel tolerance on wide 2400px tablet
                val twoPxPos = -2f / 2400f
                transformer.transformPage(tabletPage, twoPxPos)
                assertEquals(2f, tabletPage.translationX, 0.01f)

                // Completely offscreen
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
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `mid-swipe stacks left and right pages with style-specific deterministic z order`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val leftPage = createMeasuredPage(activity, 1000, 2000)
            val rightPage = createMeasuredPage(activity, 1000, 2000)

            for (style in IllustDetailTransitionStyle.entries.filter { it.usesShader }) {
                val transformer = IllustDetailPageTransformer(
                    backdropColor = Color.WHITE,
                    isNightMode = false,
                    initialStyle = style,
                    motionEnabledProvider = { true },
                    uptimeMillisProvider = { 10_000L },
                )
                transformer.updateScrollPhase(leftPageIndex = 2)

                // Swipe 40% from leftPage to rightPage: leftPos = -0.4, rightPos = +0.6
                transformer.transformPage(leftPage, -0.4f)
                transformer.transformPage(rightPage, 0.6f)

                assertEquals(400f, leftPage.translationX, 0.01f)
                assertEquals(-600f, rightPage.translationX, 0.01f)

                val topPage = if (style.leftOnTop) leftPage else rightPage
                val bottomPage = if (style.leftOnTop) rightPage else leftPage

                assertEquals(
                    "Bottom page z for $style",
                    0f,
                    bottomPage.translationZ,
                    0.001f,
                )
                assertEquals(
                    "Top page z for $style",
                    IllustDetailPageTransformer.TOP_PAGE_TRANSLATION_Z,
                    topPage.translationZ,
                    0.001f,
                )
                assertEquals(1f, bottomPage.alpha, 0.001f)

                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                    val expectedTopAlpha = if (style.leftOnTop) {
                        1f - IllustDetailPageTransformer.smoothstep(0.4f)
                    } else {
                        IllustDetailPageTransformer.smoothstep(0.4f)
                    }
                    assertEquals(expectedTopAlpha, topPage.alpha, 0.001f)
                    assertTrue(leftPage.scaleX > 1f)
                    assertTrue(rightPage.scaleX > 1f)
                } else {
                    assertTrue(topPage.alpha in 0f..1f)
                }
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `none style keeps native ViewPager slide without translation override or alpha hiding`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val page = createMeasuredPage(activity, 1080, 2400)
            val transformer = IllustDetailPageTransformer(
                backdropColor = Color.BLACK,
                isNightMode = true,
                initialStyle = IllustDetailTransitionStyle.NONE,
                motionEnabledProvider = { true },
            )

            for (pos in listOf(-1f, -0.5f, 0f, 0.5f, 1f)) {
                transformer.transformPage(page, pos)
                assertEquals(0f, page.translationX, 0.001f)
                assertEquals(0f, page.translationY, 0.001f)
                assertEquals(0f, page.translationZ, 0.001f)
                assertEquals(1f, page.scaleX, 0.001f)
                assertEquals(1f, page.scaleY, 0.001f)
                assertEquals(1f, page.alpha, 0.001f)
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `reduced motion uses clean in-place smoothstep crossfade for both stacking orders`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val leftPage = createMeasuredPage(activity, 800, 1600)
            val rightPage = createMeasuredPage(activity, 800, 1600)

            // Right-on-top style
            val rightTopTransformer = IllustDetailPageTransformer(
                backdropColor = Color.BLACK,
                isNightMode = true,
                initialStyle = IllustDetailTransitionStyle.PRISM,
                motionEnabledProvider = { false },
            )
            rightTopTransformer.transformPage(leftPage, -0.3f)
            rightTopTransformer.transformPage(rightPage, 0.7f)
            assertEquals(240f, leftPage.translationX, 0.01f)
            assertEquals(-560f, rightPage.translationX, 0.01f)
            assertEquals(1f, leftPage.scaleX, 0.001f)
            assertEquals(1f, rightPage.scaleX, 0.001f)
            assertEquals(1f, leftPage.alpha, 0.001f)
            assertEquals(IllustDetailPageTransformer.smoothstep(0.3f), rightPage.alpha, 0.001f)

            // Left-on-top style (PAGE_CURL)
            val leftTopTransformer = IllustDetailPageTransformer(
                backdropColor = Color.BLACK,
                isNightMode = true,
                initialStyle = IllustDetailTransitionStyle.PAGE_CURL,
                motionEnabledProvider = { false },
            )
            leftTopTransformer.transformPage(leftPage, -0.3f)
            leftTopTransformer.transformPage(rightPage, 0.7f)
            assertEquals(1f, rightPage.alpha, 0.001f)
            assertEquals(1f - IllustDetailPageTransformer.smoothstep(0.3f), leftPage.alpha, 0.001f)
            assertEquals(1f, leftPage.scaleX, 0.001f)
            assertEquals(1f, rightPage.scaleX, 0.001f)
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
            val transformer = IllustDetailPageTransformer(
                backdropColor = Color.BLACK,
                isNightMode = true,
                initialStyle = IllustDetailTransitionStyle.RIPPLE,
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

            val transformer = IllustDetailPageTransformer(
                backdropColor = Color.BLACK,
                isNightMode = true,
                initialStyle = IllustDetailTransitionStyle.PAGE_CURL,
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
    fun `attachTo supports live setStyle, cleans up on scroll idle, and detach restores views`() {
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

            val transformer = IllustDetailPageTransformer.attachTo(pager, IllustDetailTransitionStyle.PRISM)
            transformer.transformPage(page0, -0.3f)
            transformer.transformPage(page1, 0.7f)
            assertEquals(180f, page0.translationX, 0.01f)
            assertEquals(-420f, page1.translationX, 0.01f)

            // Hot-switch to NONE clears offsets and restores alpha for native sliding
            transformer.setStyle(IllustDetailTransitionStyle.NONE)
            assertEquals(IllustDetailTransitionStyle.NONE, transformer.style)
            assertEquals(0f, page0.translationX, 0.001f)
            assertEquals(1f, page0.alpha, 0.001f)
            assertEquals(0f, page1.translationX, 0.001f)
            assertEquals(1f, page1.alpha, 0.001f)

            // Hot-switch to PAGE_CURL and settle on scroll idle
            transformer.setStyle(IllustDetailTransitionStyle.PAGE_CURL)
            transformer.transformPage(page0, -0.3f)
            transformer.transformPage(page1, 0.7f)
            assertEquals(IllustDetailPageTransformer.TOP_PAGE_TRANSLATION_Z, page0.translationZ, 0.001f)

            transformer.onScrollIdle()
            assertEquals(0f, page0.translationX, 0.001f)
            assertEquals(1f, page0.alpha, 0.001f)
            assertEquals(0f, page1.translationX, 0.001f)
            assertEquals(0f, page1.alpha, 0.001f)

            transformer.detach()
            assertEquals(1f, page1.alpha, 0.001f)
            transformer.transformPage(page0, -0.4f)
            assertEquals(0f, page0.translationX, 0.001f)
            assertEquals(0f, page0.translationZ, 0.001f)
            assertEquals(1f, page0.alpha, 0.001f)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `mid-swipe live setStyle reapplies new style without blanking visible pages`() {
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
            // Simulate active mid-swipe scroll between page0 (pos = -0.4) and page1 (pos = +0.6)
            pager.scrollTo(240, 0)

            val transformer = IllustDetailPageTransformer.attachTo(pager, IllustDetailTransitionStyle.MELT)
            transformer.transformPage(page0, -0.4f)
            transformer.transformPage(page1, 0.6f)
            assertEquals(0f, page0.translationZ, 0.001f)
            assertEquals(IllustDetailPageTransformer.TOP_PAGE_TRANSLATION_Z, page1.translationZ, 0.001f)

            // Switch to PAGE_CURL (leftOnTop = true) mid-swipe: pages stay visible and swap Z order immediately
            transformer.setStyle(IllustDetailTransitionStyle.PAGE_CURL)
            assertEquals(240f, page0.translationX, 0.01f)
            assertEquals(-360f, page1.translationX, 0.01f)
            assertEquals(IllustDetailPageTransformer.TOP_PAGE_TRANSLATION_Z, page0.translationZ, 0.001f)
            assertEquals(0f, page1.translationZ, 0.001f)
            assertTrue("Bottom page must remain visible during mid-swipe style switch", page1.alpha == 1f)
            assertTrue("Top page must remain visible during mid-swipe style switch", page0.alpha > 0f)

            // Switch back to right-on-top style mid-swipe
            transformer.setStyle(IllustDetailTransitionStyle.PRISM)
            assertEquals(0f, page0.translationZ, 0.001f)
            assertEquals(IllustDetailPageTransformer.TOP_PAGE_TRANSLATION_Z, page1.translationZ, 0.001f)
            assertTrue("Bottom page must remain visible", page0.alpha == 1f)
            assertTrue("Top page must remain visible", page1.alpha > 0f)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `every AGSL shader declares required uniforms, early-out, clamping, and valid smoothstep`() {
        val numericSmoothstepRegex = Regex("""smoothstep\(\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*,""")

        for (style in IllustDetailTransitionStyle.entries) {
            val source = IllustDetailShaders.sourceFor(style)
            if (!style.usesShader) {
                assertNull("Non-shader style $style should not define AGSL source", source)
                continue
            }

            assertNotNull("Shader style $style must provide AGSL source", source)
            val agsl = source!!

            // Required uniforms match what Kotlin binds via setFloatUniform
            for (uniform in IllustDetailShaders.requiredUniformsFor(style)) {
                assertTrue("Style $style missing AGSL uniform: $uniform", agsl.contains(uniform))
            }

            assertTrue("Style $style must declare main entry point", agsl.contains("half4 main(float2 fragCoord)"))
            assertTrue("Style $style must clamp sample coordinates", agsl.contains("clamp(coord, float2(0.5), maxCoord)"))
            assertTrue("Style $style must early-out transparent top pixels", agsl.contains("return half4(0.0);"))
            assertTrue(
                "Style $style must early-out fully occluded bottom pixels",
                agsl.contains("return half4(uBackdrop, half(1.0));"),
            )

            // Strip line/block comments before delimiter balance check so comment markers like "1)" don't skew counts
            val codeOnly = agsl
                .replace(Regex("""/\*[\s\S]*?\*/"""), "")
                .replace(Regex("""//[^\n]*"""), "")
            assertEquals("Unbalanced braces in $style", codeOnly.count { it == '{' }, codeOnly.count { it == '}' })
            assertEquals("Unbalanced parens in $style", codeOnly.count { it == '(' }, codeOnly.count { it == ')' })

            // SkSL requires smoothstep(edge0, edge1, x) with edge0 < edge1
            for (match in numericSmoothstepRegex.findAll(agsl)) {
                val edge0 = match.groupValues[1].toFloat()
                val edge1 = match.groupValues[2].toFloat()
                assertTrue(
                    "Invalid inverted smoothstep($edge0, $edge1, ...) in $style",
                    edge0 < edge1,
                )
            }
        }
    }

    @Test
    fun `transition style IDs and Settings persistence round-trip safely`() {
        val styles = IllustDetailTransitionStyle.entries
        assertEquals(6, styles.size)
        assertEquals(IllustDetailTransitionStyle.MELT, IllustDetailTransitionStyle.DEFAULT)
        assertEquals(0, IllustDetailTransitionStyle.MELT.id)
        assertEquals(styles.indices.toList(), styles.map { it.id })

        val settings = Settings()
        assertEquals(IllustDetailTransitionStyle.DEFAULT.id, settings.detailPageTransformerType)

        for (style in styles) {
            settings.detailPageTransformerType = style.id
            assertEquals(style.id, settings.detailPageTransformerType)
            assertEquals(style, IllustDetailTransitionStyle.fromId(settings.detailPageTransformerType))
            assertEquals(style, IllustDetailTransitionStyle.fromIndex(IllustDetailTransitionStyle.indexOfId(style.id)))
        }

        // Out-of-range values gracefully fall back to DEFAULT (MELT)
        settings.detailPageTransformerType = -1
        assertEquals(IllustDetailTransitionStyle.DEFAULT.id, settings.detailPageTransformerType)
        settings.detailPageTransformerType = 999
        assertEquals(IllustDetailTransitionStyle.DEFAULT.id, settings.detailPageTransformerType)

        // next() cycles deterministically through all styles and wraps back to MELT
        var cursor = IllustDetailTransitionStyle.MELT
        val visited = mutableListOf<IllustDetailTransitionStyle>()
        repeat(styles.size) {
            visited += cursor
            cursor = cursor.next()
        }
        assertEquals(styles, visited)
        assertEquals(IllustDetailTransitionStyle.MELT, cursor)
    }

    @Test
    fun `settings catalog indexes detail page transition row under viewing category`() {
        val context = RuntimeEnvironment.getApplication()
        for (query in listOf("一级详情", "棱镜", "卷页", "shader", "胶片光融", "液态溶变", "棱镜折光", "水波涟漪", "默认平移", "转场动画")) {
            val hits = SettingsCatalog.search(context, query)
            assertTrue(
                "Expected SettingsCatalog.search(\"$query\") to hit detail_transform_type",
                hits.any { it.rowId == R.id.detail_transform_type && it.category === SettingsCatalog.VIEWING },
            )
        }
    }

    @Test
    fun `menuItemLabel reflects currently configured detail transition style`() {
        val context = RuntimeEnvironment.getApplication()
        val prev = Shaft.sSettings
        try {
            val settings = Settings()
            Shaft.sSettings = settings
            for (style in IllustDetailTransitionStyle.entries) {
                settings.detailPageTransformerType = style.id
                val label = DetailTransitionPickerDialog.menuItemLabel(context)
                val expectedStyleTitle = context.getString(style.titleRes)
                assertTrue(
                    "Expected menuItemLabel \"$label\" to include \"$expectedStyleTitle\"",
                    label.contains(expectedStyleTitle),
                )
            }
        } finally {
            Shaft.sSettings = prev
        }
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
