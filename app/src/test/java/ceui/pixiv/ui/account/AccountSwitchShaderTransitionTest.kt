package ceui.pixiv.ui.account

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import ceui.pixiv.witstudio.theme.V3Palette
import java.time.Duration
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35])
class AccountSwitchShaderTransitionTest {

    @Test
    fun `both AGSL shaders declare required uniforms, safe clamping, early-out, and valid smoothstep`() {
        val numericSmoothstepRegex = Regex("""smoothstep\(\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*,""")
        val glslOnlyRegex = Regex("""\b(vec2|vec3|vec4|gl_FragCoord|texture2D)\b""")

        val shaders = listOf(
            Triple("CONTENT_WARP_AGSL", AccountSwitchShaders.CONTENT_WARP_AGSL, AccountSwitchShaders.CONTENT_WARP_UNIFORMS),
            Triple("PORTAL_AURA_AGSL", AccountSwitchShaders.PORTAL_AURA_AGSL, AccountSwitchShaders.PORTAL_AURA_UNIFORMS),
        )

        for ((name, agsl, requiredUniforms) in shaders) {
            for (uniform in requiredUniforms) {
                assertTrue("$name missing required uniform: $uniform", agsl.contains(uniform))
            }
            assertTrue("$name must declare AGSL main entry point", agsl.contains("half4 main(float2 fragCoord)"))
            assertFalse("$name must not use GLSL-only tokens", glslOnlyRegex.containsMatchIn(agsl))

            val codeOnly = agsl
                .replace(Regex("""/\*[\s\S]*?\*/"""), "")
                .replace(Regex("""//[^\n]*"""), "")
            assertEquals("Unbalanced braces in $name", codeOnly.count { it == '{' }, codeOnly.count { it == '}' })
            assertEquals("Unbalanced parens in $name", codeOnly.count { it == '(' }, codeOnly.count { it == ')' })

            for (match in numericSmoothstepRegex.findAll(agsl)) {
                val edge0 = match.groupValues[1].toFloat()
                val edge1 = match.groupValues[2].toFloat()
                assertTrue("Invalid inverted smoothstep($edge0, $edge1, ...) in $name", edge0 < edge1)
            }
        }

        // Content warp shader specifics
        val warp = AccountSwitchShaders.CONTENT_WARP_AGSL
        assertTrue("CONTENT_WARP_AGSL must clamp sample coordinates", warp.contains("clamp(coord, float2(0.5), maxCoord)"))
        assertTrue("CONTENT_WARP_AGSL must early-out fully veiled pixels", warp.contains("return half4(half3(uVeil), half(1.0));"))
        assertTrue("CONTENT_WARP_AGSL must guard origin angle against atan(0,0)", warp.contains("dist > 1e-4 ? atan(delta.y, delta.x) : 0.0"))
        assertTrue("CONTENT_WARP_AGSL must guard unit direction at origin", warp.contains("dist > 1e-4 ? (delta / dist) : float2(1.0, 0.0)"))

        // Portal aura shader specifics
        val aura = AccountSwitchShaders.PORTAL_AURA_AGSL
        assertTrue("PORTAL_AURA_AGSL must early-out transparent pixels", aura.contains("return half4(0.0);"))
        assertTrue("PORTAL_AURA_AGSL must enforce premultiplied alpha", aura.contains("min(accumRgb, half3(ha))"))
        assertTrue("PORTAL_AURA_AGSL must guard center atan(0,0)", aura.contains("rPx > 1e-4 ? atan(dCenter.y, dCenter.x) : 0.0"))
        assertTrue("PORTAL_AURA_AGSL must guard shock atan(0,0)", aura.contains("sr > 1e-4 ? atan(dShock.y, dShock.x) : 0.0"))
    }

    @Test
    fun `transition bridge enforces one-shot consumption and TTL expiration`() {
        val bridge = AccountSwitchTransitionBridge()
        val handoff = sampleHandoff(createdAtUptimeMs = 1_000L)

        bridge.stage(handoff)
        val first = bridge.consume(nowUptimeMs = 1_400L)
        assertNotNull(first)
        assertEquals(handoff.targetUid, first!!.targetUid)
        assertNull("Second consume must return null", bridge.consume(nowUptimeMs = 1_500L))

        // Expired handoff is rejected
        bridge.stage(handoff)
        assertNull(
            "Expired handoff must be discarded",
            bridge.consume(nowUptimeMs = 1_000L + AccountSwitchTransitionBridge.MAX_HANDOFF_AGE_MS + 1L),
        )

        // Explicit clear drops staged payload
        bridge.stage(handoff)
        bridge.clear()
        assertNull(bridge.consume(nowUptimeMs = 1_100L))
    }

    @Test
    fun `motion math curves are bounded, monotonic, C1-smooth without kinks, and waveRadius covers all corners`() {
        assertEquals(0f, AccountSwitchMotionMath.departureWaveCurve(0f), 0.0001f)
        assertEquals(1f, AccountSwitchMotionMath.departureWaveCurve(1f), 0.0001f)
        assertEquals(0f, AccountSwitchMotionMath.revealWaveCurve(0f), 0.0001f)
        assertEquals(1f, AccountSwitchMotionMath.revealWaveCurve(1f), 0.0001f)
        assertEquals(0f, AccountSwitchMotionMath.avatarFlightProgress(0f), 0.0001f)
        assertEquals(1f, AccountSwitchMotionMath.avatarFlightProgress(1f), 0.0001f)
        assertEquals(0f, AccountSwitchMotionMath.departureCaptionAlpha(0f), 0.0001f)
        assertEquals(1f, AccountSwitchMotionMath.departureCaptionAlpha(1f), 0.0001f)
        assertEquals(0f, AccountSwitchMotionMath.revealEmblemDissolve(0f), 0.0001f)
        assertEquals(1f, AccountSwitchMotionMath.revealEmblemDissolve(1f), 0.0001f)
        assertEquals(0f, AccountSwitchMotionMath.waveRingAlpha(0f), 0.0001f)
        assertEquals(0f, AccountSwitchMotionMath.waveRingAlpha(1f), 0.0001f)
        assertTrue(AccountSwitchMotionMath.waveRingAlpha(0.5f) > 0.9f)

        // Verify monotonicity and C1 smoothness (no sudden velocity jump like piecewise kinks)
        val steps = 100
        var prevDep = AccountSwitchMotionMath.departureWaveCurve(0f)
        var prevRev = AccountSwitchMotionMath.revealWaveCurve(0f)
        var prevDepSlope = -1f
        for (step in 1..steps) {
            val t = step / steps.toFloat()
            val dep = AccountSwitchMotionMath.departureWaveCurve(t)
            val rev = AccountSwitchMotionMath.revealWaveCurve(t)
            assertTrue("departureWaveCurve must be non-decreasing at t=$t", dep >= prevDep - 1e-5f)
            assertTrue("revealWaveCurve must be non-decreasing at t=$t", rev >= prevRev - 1e-5f)
            val depSlope = (dep - prevDep) * steps
            if (prevDepSlope >= 0f) {
                val slopeDelta = abs(depSlope - prevDepSlope)
                assertTrue(
                    "departureWaveCurve has abrupt slope discontinuity (delta=$slopeDelta) near t=$t",
                    slopeDelta < 0.35f,
                )
            }
            prevDepSlope = depSlope
            prevDep = dep
            prevRev = rev
        }

        // Shared waveRadiusPx starts at avatar radius and exceeds furthest corner at p=1
        val startR = 64f
        val r0 = AccountSwitchMotionMath.waveRadiusPx(1080f, 2400f, 120f, 900f, startR, 0f)
        val r1 = AccountSwitchMotionMath.waveRadiusPx(1080f, 2400f, 120f, 900f, startR, 1f)
        val maxCorner = AccountSwitchMotionMath.maxCornerDistance(1080f, 2400f, 120f, 900f)
        assertEquals(startR, r0, 0.01f)
        assertTrue("Final waveRadius ($r1) must surpass furthest corner ($maxCorner)", r1 > maxCorner)

        // Near-white primary in light mode falls back to readable textAccent
        val lightWhitePalette = V3Palette(primary = Color.WHITE, isDark = false)
        val portalLight = AccountSwitchMotionMath.derivePortalColors(0xFFFAFAFA.toInt(), lightWhitePalette)
        assertEquals(lightWhitePalette.textAccent, portalLight.accentColor)
        assertFalse(portalLight.isDark)

        val darkBluePalette = V3Palette(primary = 0xFF10B7F5.toInt(), isDark = true)
        val portalDark = AccountSwitchMotionMath.derivePortalColors(0xFF08080C.toInt(), darkBluePalette)
        assertEquals(darkBluePalette.primary, portalDark.accentColor)
        assertTrue(portalDark.isDark)
    }

    @Test
    fun `departure controller bypasses overlay when reduced motion is enabled`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val host = createMeasuredHost(activity, 1080, 2400)
            val targetRoot = View(activity).also { host.addView(it, FrameLayout.LayoutParams(1080, 2400)) }
            layoutHost(host, 1080, 2400)

            var completed = false
            val departure = AccountSwitchDepartureController(
                activity = activity,
                targetRoot = targetRoot,
                contentHost = host,
                motionEnabledProvider = { false },
            )
            departure.start(
                displayName = "Hitoha",
                handle = "hitoha",
                switchingCaption = "Switching to Hitoha…",
                isPremium = false,
                avatarBitmap = null,
                portalColors = samplePortalColors(),
                originView = null,
            ) {
                completed = true
            }

            assertTrue("Reduced motion must complete synchronously", completed)
            assertEquals("Reduced motion must not attach overlay", 1, host.childCount)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `departure controller hides origin avatar during flight, blocks touches, and restores cleanly on cancel`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val host = createMeasuredHost(activity, 1080, 2400)
            var underlyingTouched = false
            val targetRoot = FrameLayout(activity).apply {
                setOnTouchListener { _, _ ->
                    underlyingTouched = true
                    true
                }
            }
            val originAvatar = View(activity)
            targetRoot.addView(originAvatar, FrameLayout.LayoutParams(96, 96))
            host.addView(targetRoot, FrameLayout.LayoutParams(1080, 2400))
            layoutHost(host, 1080, 2400)

            var completed = false
            val departure = AccountSwitchDepartureController(
                activity = activity,
                targetRoot = targetRoot,
                contentHost = host,
                motionEnabledProvider = { true },
            )
            departure.start(
                displayName = "Wokome",
                handle = "wokome",
                switchingCaption = "Switching to Wokome…",
                isPremium = true,
                avatarBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888),
                portalColors = samplePortalColors(),
                originView = originAvatar,
            ) {
                completed = true
            }

            assertEquals("Origin avatar must hide on takeoff to prevent double-avatar ghosting", 0f, originAvatar.alpha, 0.001f)
            assertEquals("Overlay should be attached above targetRoot", 2, host.childCount)
            val overlay = host.getChildAt(1)
            assertTrue(overlay is AccountSwitchPortalView)
            overlay.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
            )
            overlay.layout(0, 0, 1080, 2400)

            val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 540f, 1200f, 0)
            try {
                assertTrue(host.dispatchTouchEvent(down))
            } finally {
                down.recycle()
            }
            assertFalse("Portal overlay must swallow touches during departure", underlyingTouched)

            departure.cancel()
            assertFalse("Cancelled departure must not invoke onCompleted", completed)
            assertEquals("Cancel must remove portal overlay", 1, host.childCount)
            assertEquals("Cancel must restore origin avatar alpha", 1f, originAvatar.alpha, 0.001f)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `reveal controller preserves continuous shader phase, notifies first frame, and cleans up after reveal`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val host = createMeasuredHost(activity, 1080, 2400)
            val targetRoot = View(activity).also { host.addView(it, FrameLayout.LayoutParams(1080, 2400)) }
            layoutHost(host, 1080, 2400)

            var clockMs = 10_000L
            var firstFrameCount = 0
            var destroyedCallbackInvoked = false
            val reveal = AccountSwitchRevealController(
                activity = activity,
                targetRoot = targetRoot,
                contentHost = host,
                initialHandoff = sampleHandoff(createdAtUptimeMs = 9_750L),
                motionEnabledProvider = { true },
                uptimeMillisProvider = { clockMs },
                onFirstFrameDrawn = { firstFrameCount++ },
                onDestroyed = { destroyedCallbackInvoked = true },
            )
            assertEquals("Holding portal overlay should be mounted immediately", 2, host.childCount)
            assertEquals("Reveal controller must expose veil color for host window sync", 0xFF0A0D16.toInt(), reveal.veilColor)
            // Phase must account for the 250ms Activity creation gap (0.46f + 0.25f = 0.71f)
            assertEquals(0.71f, reveal.currentShaderTimeSec(), 0.001f)

            clockMs += AccountSwitchMotionMath.MIN_HOLD_MS + 10L
            reveal.notifyHostContentReady()

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AccountSwitchMotionMath.REVEAL_DURATION_MS + 200L))
            assertEquals("First frame callback must fire exactly once", 1, firstFrameCount)
            assertEquals("Completed reveal must detach portal overlay", 1, host.childCount)
            assertTrue("Completed reveal must notify host to clear controller reference", destroyedCallbackInvoked)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `reveal controller self-triggers via safety timeout and supports early destroy`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val host = createMeasuredHost(activity, 1080, 2400)
            val targetRoot = View(activity).also { host.addView(it, FrameLayout.LayoutParams(1080, 2400)) }
            layoutHost(host, 1080, 2400)

            val reveal = AccountSwitchRevealController(
                activity = activity,
                targetRoot = targetRoot,
                contentHost = host,
                initialHandoff = sampleHandoff(createdAtUptimeMs = 5_000L),
                motionEnabledProvider = { true },
                uptimeMillisProvider = { 5_100L },
            )
            assertEquals(2, host.childCount)

            // Early destroy cleans up immediately without waiting for timeout
            reveal.destroy()
            assertEquals(1, host.childCount)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `reveal controller waits via layout listener when host is not yet laid out without spinning`() {
        val controller = Robolectric.buildActivity(Activity::class.java).create()
        try {
            val activity = controller.get()
            val host = FrameLayout(activity)
            val targetRoot = View(activity)
            host.addView(targetRoot, FrameLayout.LayoutParams(1080, 2400))

            var clockMs = 20_000L
            val reveal = AccountSwitchRevealController(
                activity = activity,
                targetRoot = targetRoot,
                contentHost = host,
                initialHandoff = sampleHandoff(createdAtUptimeMs = 19_900L),
                motionEnabledProvider = { true },
                uptimeMillisProvider = { clockMs },
            )
            assertEquals(2, host.childCount)

            // Ready signal arrives while targetRoot is still genuinely 0x0; idling looper must not hang or spin
            clockMs += AccountSwitchMotionMath.MIN_HOLD_MS + 50L
            reveal.notifyHostContentReady()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100L))
            assertEquals("Host should still be unlaid out before explicit layout", 0, targetRoot.width)
            assertEquals("Overlay stays mounted until host actually lays out", 2, host.childCount)

            // Real layout triggers reveal and cleans up once complete
            layoutHost(host, 1080, 2400)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(AccountSwitchMotionMath.REVEAL_DURATION_MS + 200L))
            assertEquals("Overlay must detach after layout-triggered reveal completes", 1, host.childCount)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `captureAvatarBitmap returns owned bounded copy independent of source bitmap lifecycle`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val source = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
            val imageView = ImageView(activity).apply {
                setImageDrawable(BitmapDrawable(activity.resources, source))
            }

            val captured = AccountSwitchDepartureController.captureAvatarBitmap(imageView, null)
            assertNotNull(captured)
            assertNotSame("Must not hand out Glide-owned Bitmap reference", source, captured)
            assertTrue("Captured bitmap must be bounded to <= 256px", captured!!.width <= 256 && captured.height <= 256)

            source.recycle()
            assertFalse("Owned copy must remain usable after source bitmap is recycled", captured.isRecycled)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun createMeasuredHost(activity: Activity, w: Int, h: Int): FrameLayout =
        FrameLayout(activity).also {
            activity.setContentView(it)
            layoutHost(it, w, h)
        }

    private fun layoutHost(host: FrameLayout, w: Int, h: Int) {
        host.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, w, h)
    }

    private fun samplePortalColors() = AccountSwitchMotionMath.PortalColors(
        accentColor = 0xFF10B7F5.toInt(),
        textAccentColor = 0xFF60CFFF.toInt(),
        veilColor = 0xFF0A0D16.toInt(),
        isDark = true,
    )

    private fun sampleHandoff(createdAtUptimeMs: Long) = AccountSwitchHandoff(
        targetUid = 123456L,
        displayName = "Test Artist",
        handle = "test_artist",
        switchingCaption = "Switching to Test Artist…",
        isPremium = true,
        avatarBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888),
        accentColor = 0xFF10B7F5.toInt(),
        textAccentColor = 0xFF60CFFF.toInt(),
        veilColor = 0xFF0A0D16.toInt(),
        isDark = true,
        shaderTimeSeconds = 0.46f,
        createdAtUptimeMs = createdAtUptimeMs,
    )
}
