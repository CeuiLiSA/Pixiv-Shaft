package ceui.pixiv.witstudio.dialog

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import ceui.pixiv.witstudio.R
import ceui.pixiv.witstudio.motion.WitMotionCurves
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.motionEnabled
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog

/**
 * Themed V3 sheet surface with tactile spring content settle and responsive drag-handle feedback;
 * Material continues to own dragging, dismissal, predictive back, and nested scrolling.
 */
public class WitBottomSheet @JvmOverloads constructor(
    context: Context,
    private val maxWidthDp: Int = 640,
    private val cornerRadiusDp: Int = 16,
    private val showDragHandle: Boolean = true,
) : BottomSheetDialog(context, R.style.ThemeOverlay_Wit_BottomSheet) {
    private val palette = V3Palette.from(context)
    private var padBottomInset = true
    private var contentViewRef: View? = null
    private var contentSettleSpring: SpringAnimation? = null
    private var handleScaleSpring: SpringAnimation? = null
    private var contentPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var handleBehaviorCallback: BottomSheetBehavior.BottomSheetCallback? = null

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
    private fun dpF(value: Float): Float = value * context.resources.displayMetrics.density

    private val dragHandleView: View? = if (showDragHandle) {
        View(context).apply {
            background = GradientDrawable().apply {
                setColor(palette.cardHairline)
                cornerRadius = dp(2).toFloat()
            }
            alpha = HANDLE_IDLE_ALPHA
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    } else {
        null
    }

    private val surface = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.wit_bg))
            val radius = dp(cornerRadiusDp).toFloat()
            cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
        }
        clipToOutline = true
        dragHandleView?.let { handle ->
            addView(
                handle,
                LinearLayout.LayoutParams(dp(32), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = dp(10)
                    bottomMargin = dp(10)
                },
            )
        }
    }

    /** Scrollable content can own the bottom inset so items draw behind the navigation bar. */
    @JvmOverloads
    public fun setSheetContent(content: View, padBottomInset: Boolean = true) {
        this.padBottomInset = padBottomInset
        contentViewRef = content
        val contentIndex = if (showDragHandle) 1 else 0
        while (surface.childCount > contentIndex) surface.removeViewAt(contentIndex)
        surface.addView(content, LinearLayout.LayoutParams(-1, -2))
        setContentView(surface)
    }

    override fun onStart() {
        super.onStart()
        behavior.maxWidth = dp(maxWidthDp)
        behavior.skipCollapsed = true
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        val sheet = findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        sheet.setBackgroundColor(Color.TRANSPARENT)
        // A single owner for safe-area padding; the themed surface reaches the screen edge.
        sheet.setPadding(0, 0, 0, 0)
        ViewCompat.setOnApplyWindowInsetsListener(sheet) { _, insets -> insets }
        ViewCompat.setOnApplyWindowInsetsListener(surface) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, 0, bars.right, if (padBottomInset) bars.bottom else 0)
            insets
        }
        window?.let { WindowInsetsControllerCompat(it, surface).isAppearanceLightNavigationBars = !palette.isDark }
        ViewCompat.requestApplyInsets(surface)

        installSheetMotion()
    }

    override fun onStop() {
        clearSheetMotion()
        super.onStop()
    }

    private fun installSheetMotion() {
        clearSheetMotion()
        if (!motionEnabled()) return

        dragHandleView?.let { handle ->
            val callback = object : BottomSheetBehavior.BottomSheetCallback() {
                override fun onStateChanged(bottomSheet: View, newState: Int) {
                    animateHandleDragState(handle, dragging = newState == BottomSheetBehavior.STATE_DRAGGING)
                }

                override fun onSlide(bottomSheet: View, slideOffset: Float) = Unit
            }
            handleBehaviorCallback = callback
            behavior.addBottomSheetCallback(callback)
        }

        val content = contentViewRef ?: return
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val vto = content.viewTreeObserver
                if (vto.isAlive) vto.removeOnPreDrawListener(this)
                if (contentPreDrawListener === this) contentPreDrawListener = null
                startContentSettleSpring(content)
                return true
            }
        }
        contentPreDrawListener = listener
        content.viewTreeObserver.addOnPreDrawListener(listener)
    }

    private fun startContentSettleSpring(content: View) {
        val travelPx = dpF(CONTENT_SETTLE_TRAVEL_DP)
        content.translationY = travelPx
        content.alpha = CONTENT_START_ALPHA
        val holder = FloatValueHolder(0f)
        val spring = SpringAnimation(holder).apply {
            spring = SpringForce(WitMotionCurves.SPRING_SCALE).apply {
                stiffness = WitMotionCurves.SHEET_STIFFNESS
                dampingRatio = WitMotionCurves.SHEET_DAMPING
            }
            minimumVisibleChange = WitMotionCurves.SPRING_MIN_VISIBLE_CHANGE
            addUpdateListener { _, value, _ ->
                val p = (value / WitMotionCurves.SPRING_SCALE).coerceIn(0f, 1f)
                content.translationY = travelPx * (1f - p)
                content.alpha = WitMotionCurves.lerp(CONTENT_START_ALPHA, 1f, WitMotionCurves.smoothstep(p))
            }
            addEndListener { anim, _, _, _ ->
                if (contentSettleSpring === anim) contentSettleSpring = null
                content.translationY = 0f
                content.alpha = 1f
            }
        }
        contentSettleSpring = spring
        spring.start()
    }

    private fun animateHandleDragState(handle: View, dragging: Boolean) {
        val targetScale = if (dragging) HANDLE_DRAG_SCALE_X else 1f
        val targetAlpha = if (dragging) 1f else HANDLE_IDLE_ALPHA
        val running = handleScaleSpring
        if (running != null && running.isRunning) {
            running.animateToFinalPosition(targetScale * WitMotionCurves.SPRING_SCALE)
            handle.alpha = targetAlpha
            return
        }
        running?.cancel()
        val holder = FloatValueHolder(handle.scaleX * WitMotionCurves.SPRING_SCALE)
        val anim = SpringAnimation(holder).apply {
            spring = SpringForce(targetScale * WitMotionCurves.SPRING_SCALE).apply {
                stiffness = WitMotionCurves.PILL_STIFFNESS
                dampingRatio = WitMotionCurves.PILL_DAMPING
            }
            minimumVisibleChange = WitMotionCurves.SPRING_MIN_VISIBLE_CHANGE
            addUpdateListener { _, value, _ ->
                handle.scaleX = (value / WitMotionCurves.SPRING_SCALE).coerceIn(0.8f, 1.6f)
            }
            addEndListener { springAnim, _, _, _ ->
                if (handleScaleSpring === springAnim) handleScaleSpring = null
            }
        }
        handleScaleSpring = anim
        handle.alpha = targetAlpha
        anim.start()
    }

    private fun clearSheetMotion() {
        contentPreDrawListener?.let { listener ->
            contentViewRef?.viewTreeObserver?.let { vto ->
                if (vto.isAlive) vto.removeOnPreDrawListener(listener)
            }
        }
        contentPreDrawListener = null
        handleBehaviorCallback?.let { cb ->
            behavior.removeBottomSheetCallback(cb)
        }
        handleBehaviorCallback = null
        contentSettleSpring?.cancel()
        contentSettleSpring = null
        handleScaleSpring?.cancel()
        handleScaleSpring = null
        contentViewRef?.let { content ->
            content.translationY = 0f
            content.alpha = 1f
        }
        dragHandleView?.let { handle ->
            handle.scaleX = 1f
            handle.alpha = HANDLE_IDLE_ALPHA
        }
    }

    private companion object {
        private const val CONTENT_SETTLE_TRAVEL_DP = 14f
        private const val CONTENT_START_ALPHA = 0.65f
        private const val HANDLE_IDLE_ALPHA = 0.72f
        private const val HANDLE_DRAG_SCALE_X = 1.38f
    }
}
