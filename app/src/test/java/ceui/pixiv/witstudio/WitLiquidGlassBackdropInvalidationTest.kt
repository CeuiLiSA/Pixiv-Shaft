package ceui.pixiv.witstudio

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.graphics.Canvas
import android.graphics.RenderNode
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import ceui.pixiv.witstudio.widget.WitLiquidGlassCoordinatorLayout
import ceui.pixiv.witstudio.widget.WitLiquidGlassLayout
import ceui.pixiv.witstudio.widget.WitLiquidGlassQuality
import ceui.pixiv.witstudio.widget.WitScrollEdgeBlurView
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
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

/**
 * Regression test for Glide crossFade (`TransitionDrawable.draw -> invalidateSelf()`) freezing
 * mid-transition inside [WitLiquidGlassCoordinatorLayout] and [WitLiquidGlassLayout].
 *
 * When single-pass backdrop replay is active, `recordBackdrop()` must clear `backdropDirty`
 * BEFORE calling `super.drawChild(recording, source, drawingTime)`; clearing it after would wipe
 * out any re-entrant invalidation raised synchronously during `onDraw()`, freezing frame-driven
 * drawables (crossFade, ProgressBar, etc.) until an unrelated touch event invalidates the tree.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class WitLiquidGlassBackdropInvalidationTest {

    private lateinit var activity: Activity

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(Activity::class.java).create().start().resume().visible().get()
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        val am = activity.getSystemService(ActivityManager::class.java)
        val shadowAm = Shadows.shadowOf(am)
        shadowAm.setMemoryClass(256)
        shadowAm.setIsLowRamDevice(false)
    }

    @Test
    fun coordinatorLayout_preservesReentrantInvalidationDuringCrossFadeDraw() {
        val host = WitLiquidGlassCoordinatorLayout(activity).apply {
            quality = WitLiquidGlassQuality.STANDARD
        }
        val animatedChild = FrameDrivenChildView(activity, totalAnimatedFrames = 3)
        val edgeBlur = WitScrollEdgeBlurView(activity).apply {
            quality = WitLiquidGlassQuality.STANDARD
            anchorHeightPx = 100
        }
        host.addView(animatedChild, ViewGroup.LayoutParams(400, 800))
        host.addView(edgeBlur, ViewGroup.LayoutParams(400, 140))
        attachAndLayout(host, 400, 800)

        // Frames 1..3: child invalidates itself synchronously during onDraw() (like TransitionDrawable).
        for (frame in 1..3) {
            drawWithHardwareCanvas(host, 400, 800)
            assertNotNull("Live backdrop must be recorded on frame $frame", ReflectionHelpers.getField<Any?>(host, "backdrop"))
            assertEquals("Frame $frame must render animated child", frame, animatedChild.drawCount)
            assertTrue(
                "backdropDirty must stay true after re-entrant invalidation on frame $frame",
                ReflectionHelpers.getField<Boolean>(host, "backdropDirty"),
            )
        }

        // Frame 4: child draws its final frame without invalidating again -> backdrop becomes clean.
        drawWithHardwareCanvas(host, 400, 800)
        assertEquals(4, animatedChild.drawCount)
        assertFalse(
            "backdropDirty must settle to false once animation finishes",
            ReflectionHelpers.getField<Boolean>(host, "backdropDirty"),
        )

        // Frame 5: backdrop is clean; single-pass RenderNode replay skips redrawing child.
        drawWithHardwareCanvas(host, 400, 800)
        assertEquals(4, animatedChild.drawCount)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun scrollEdgeBlur_cachesPatchPlanAndDecouplesLocalOpticsFromHostRedraw() {
        val host = WitLiquidGlassCoordinatorLayout(activity).apply {
            quality = WitLiquidGlassQuality.ULTRA
        }
        val child = FrameDrivenChildView(activity, totalAnimatedFrames = 0)
        val edgeBlur = WitScrollEdgeBlurView(activity).apply {
            quality = WitLiquidGlassQuality.ULTRA
            style = WitScrollEdgeBlurView.Style.HARD
            anchorHeightPx = 140
        }
        host.addView(child, ViewGroup.LayoutParams(400, 800))
        host.addView(edgeBlur, ViewGroup.LayoutParams(400, 140))
        attachAndLayout(host, 400, 800)

        drawWithHardwareCanvas(host, 400, 800)
        assertEquals(1, child.drawCount)
        assertNotNull(ReflectionHelpers.getField<Any?>(host, "backdrop"))
        assertNotNull(ReflectionHelpers.getField<Any?>(edgeBlur, "renderer"))

        // Repeated draws with identical geometry reuse the cached PatchPlan instance (zero allocation).
        val firstPlan = ReflectionHelpers.getField<Any?>(edgeBlur, "cachedPatchPlan")
        assertNotNull(firstPlan)
        drawWithHardwareCanvas(host, 400, 800)
        val secondPlan = ReflectionHelpers.getField<Any?>(edgeBlur, "cachedPatchPlan")
        assertSame("planPatch should reuse cached PatchPlan at steady geometry", firstPlan, secondPlan)

        // Local visual-only updates during chrome collapse must NOT mark backdrop dirty or redraw child 0.
        edgeBlur.visualAnchorHeightPx = 96
        edgeBlur.hairlineAlpha = 0.4f
        assertFalse(
            "Local visualAnchorHeightPx/hairlineAlpha change must not dirty backdrop",
            ReflectionHelpers.getField<Boolean>(host, "backdropDirty"),
        )
        drawWithHardwareCanvas(host, 400, 800)
        assertEquals("Child 0 must not be redrawn on local HARD clip/hairline changes", 1, child.drawCount)

        // Collapsing HARD visualAnchorHeightPx to 0 deactivates backdrop cleanly; restoring reactivates it.
        edgeBlur.visualAnchorHeightPx = 0
        drawWithHardwareCanvas(host, 400, 800)
        assertNull("Zero visual anchor in HARD mode should release backdrop", ReflectionHelpers.getField<Any?>(host, "backdrop"))

        edgeBlur.visualAnchorHeightPx = 110
        drawWithHardwareCanvas(host, 400, 800)
        assertNotNull("Restoring positive visual anchor must re-acquire backdrop", ReflectionHelpers.getField<Any?>(host, "backdrop"))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun scrollEdgeBlur_ultraCroppedPyramidAndRuntimeStandardRenderCleanly() {
        for (q in listOf(WitLiquidGlassQuality.ULTRA, WitLiquidGlassQuality.STANDARD)) {
            val host = WitLiquidGlassLayout(activity).apply { quality = q }
            val child = FrameDrivenChildView(activity, totalAnimatedFrames = 0)
            val edgeBlur = WitScrollEdgeBlurView(activity).apply {
                quality = q
                style = WitScrollEdgeBlurView.Style.SOFT
                anchorHeightPx = 100
                featherHeightDp = 24f
            }
            host.addView(child, ViewGroup.LayoutParams(400, 800))
            host.addView(edgeBlur, ViewGroup.LayoutParams(400, 172))
            attachAndLayout(host, 400, 800)

            drawWithHardwareCanvas(host, 400, 800)
            assertNotNull("Live backdrop must be created for quality=$q", ReflectionHelpers.getField<Any?>(host, "backdrop"))
            assertNotNull("Live renderer must be active for quality=$q", ReflectionHelpers.getField<Any?>(edgeBlur, "renderer"))

            // Verify bottom-edge orientation renders cleanly as well.
            edgeBlur.edge = WitScrollEdgeBlurView.Edge.BOTTOM
            drawWithHardwareCanvas(host, 400, 800)
            assertNotNull(ReflectionHelpers.getField<Any?>(edgeBlur, "renderer"))
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun liquidGlassLayout_preservesReentrantInvalidationDuringCrossFadeDraw() {
        val host = WitLiquidGlassLayout(activity).apply {
            quality = WitLiquidGlassQuality.STANDARD
        }
        val animatedChild = FrameDrivenChildView(activity, totalAnimatedFrames = 3)
        val edgeBlur = WitScrollEdgeBlurView(activity).apply {
            quality = WitLiquidGlassQuality.STANDARD
            anchorHeightPx = 100
        }
        host.addView(animatedChild, ViewGroup.LayoutParams(400, 800))
        host.addView(edgeBlur, ViewGroup.LayoutParams(400, 140))
        attachAndLayout(host, 400, 800)

        for (frame in 1..3) {
            drawWithHardwareCanvas(host, 400, 800)
            assertNotNull("Live backdrop must be recorded on frame $frame", ReflectionHelpers.getField<Any?>(host, "backdrop"))
            assertEquals("Frame $frame must render animated child", frame, animatedChild.drawCount)
            assertTrue(
                "backdropDirty must stay true after re-entrant invalidation on frame $frame",
                ReflectionHelpers.getField<Boolean>(host, "backdropDirty"),
            )
        }

        drawWithHardwareCanvas(host, 400, 800)
        assertEquals(4, animatedChild.drawCount)
        assertFalse(
            "backdropDirty must settle to false once animation finishes",
            ReflectionHelpers.getField<Boolean>(host, "backdropDirty"),
        )

        drawWithHardwareCanvas(host, 400, 800)
        assertEquals(4, animatedChild.drawCount)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun attachAndLayout(host: ViewGroup, width: Int, height: Int) {
        activity.setContentView(host, ViewGroup.LayoutParams(width, height))
        val attachInfo = ReflectionHelpers.getField<Any>(host, "mAttachInfo")
        ReflectionHelpers.setField(attachInfo, "mHardwareAccelerated", true)
        assertTrue("Host must report hardware acceleration enabled", host.isHardwareAccelerated)
        host.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, width, height)
    }

    private fun drawWithHardwareCanvas(host: ViewGroup, width: Int, height: Int) {
        val node = RenderNode("TestFrame")
        node.setPosition(0, 0, width, height)
        val canvas = node.beginRecording()
        assertTrue("Expected hardware-accelerated RecordingCanvas", canvas.isHardwareAccelerated)
        try {
            host.draw(canvas)
        } finally {
            node.endRecording()
        }
    }

    private class FrameDrivenChildView(
        context: Context,
        private val totalAnimatedFrames: Int,
    ) : View(context) {
        var drawCount: Int = 0
            private set

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            drawCount++
            if (drawCount <= totalAnimatedFrames) {
                // Emulate TransitionDrawable.draw() -> invalidateSelf() -> View.invalidate()
                invalidate()
            }
        }
    }
}
