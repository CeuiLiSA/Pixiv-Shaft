package ceui.pixiv.ui.search

import android.view.View
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import android.widget.TextView
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import ceui.pixiv.witstudio.R as WitR
import ceui.pixiv.witstudio.motion.WitMotionCurves
import ceui.pixiv.witstudio.motion.WitMotionHandle
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale

/**
 * Shared native motion cues for global search ([ceui.lisa.fragments.FragmentSearch]),
 * search results ([ceui.lisa.activities.SearchActivity]), and library search surfaces.
 *
 * Uses pure RenderNode properties (`alpha`, `translationX/Y`, `scaleX/Y`), cancels in-flight
 * animations before reversing, and honors [motionEnabled] everywhere.
 */
internal object SearchMotionHelper {

    private val fluidDecelerate = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val fluidAccelerate = PathInterpolator(0.4f, 0f, 1f, 1f)

    @JvmStatic
    fun installPressScale(vararg views: View?) {
        for (v in views) {
            v?.pressScale(0.94f)
        }
    }

    /**
     * Spring-cushioned entrance for the search pill & trailing mode/cancel action on page open.
     * Returns a [WitMotionHandle] for deterministic cleanup in `onDestroyView`.
     */
    @JvmStatic
    @JvmOverloads
    fun animateSearchBarEntrance(
        searchBar: View,
        trailingAction: View? = null,
        motionEnabledProvider: () -> Boolean = ::motionEnabled,
    ): WitMotionHandle {
        if (!motionEnabledProvider()) return NoOpHandle
        return SearchBarEntranceHandle(searchBar, trailingAction).also { it.start() }
    }

    /**
     * Tactile scale+alpha pop for search clear buttons. Safely handles rapid text changes by
     * tracking target state in a view tag and cancelling any running animator before reversing.
     */
    @JvmStatic
    @JvmOverloads
    fun animateClearButton(
        view: View,
        show: Boolean,
        hiddenVisibility: Int = View.INVISIBLE,
        motionEnabledProvider: () -> Boolean = ::motionEnabled,
    ) {
        val currentTarget = view.getTag(WitR.id.wit_motion_target_visible) as? Boolean
        if (currentTarget == show && (!show || view.visibility == View.VISIBLE)) return
        view.setTag(WitR.id.wit_motion_target_visible, show)
        view.animate().cancel()

        if (!motionEnabledProvider()) {
            view.alpha = 1f
            view.scaleX = 1f
            view.scaleY = 1f
            view.visibility = if (show) View.VISIBLE else hiddenVisibility
            return
        }

        if (show) {
            if (view.visibility != View.VISIBLE) {
                view.alpha = 0f
                view.scaleX = 0.65f
                view.scaleY = 0.65f
                view.visibility = View.VISIBLE
            }
            view.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(160L)
                .setInterpolator(fluidDecelerate)
                .start()
        } else {
            if (view.visibility != View.VISIBLE) {
                view.visibility = hiddenVisibility
                view.alpha = 1f
                view.scaleX = 1f
                view.scaleY = 1f
                return
            }
            view.animate()
                .alpha(0f)
                .scaleX(0.65f)
                .scaleY(0.65f)
                .setDuration(120L)
                .setInterpolator(fluidAccelerate)
                .withEndAction {
                    if (view.getTag(WitR.id.wit_motion_target_visible) == false) {
                        view.visibility = hiddenVisibility
                        view.alpha = 1f
                        view.scaleX = 1f
                        view.scaleY = 1f
                    }
                }
                .start()
        }
    }

    /**
     * Smoothly unfolds or retracts the autocomplete suggestion overlay anchored beneath the
     * search bar. Always cancels any in-flight transition first so rapid keystrokes never race.
     */
    @JvmStatic
    @JvmOverloads
    fun animateHintDropdown(
        hintList: View,
        show: Boolean,
        onHidden: Runnable? = null,
        motionEnabledProvider: () -> Boolean = ::motionEnabled,
    ) {
        val currentTarget = hintList.getTag(WitR.id.wit_motion_target_visible) as? Boolean
        if (currentTarget == show) {
            if (show && hintList.visibility == View.VISIBLE) return
            if (!show) {
                if (hintList.visibility != View.VISIBLE) {
                    onHidden?.run()
                    return
                }
                // Already fading out to GONE; avoid restarting the hide timer on duplicate LiveData emissions.
                if (onHidden == null) return
            }
        }
        hintList.setTag(WitR.id.wit_motion_target_visible, show)
        hintList.animate().cancel()

        if (!motionEnabledProvider()) {
            hintList.alpha = 1f
            hintList.translationY = 0f
            hintList.scaleY = 1f
            hintList.visibility = if (show) View.VISIBLE else View.GONE
            if (!show) onHidden?.run()
            return
        }

        val dropPx = hintList.context.dpF(10f)
        hintList.pivotY = 0f
        if (show) {
            if (hintList.visibility != View.VISIBLE) {
                hintList.alpha = 0f
                hintList.translationY = -dropPx
                hintList.scaleY = 0.96f
                hintList.visibility = View.VISIBLE
            }
            hintList.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleY(1f)
                .setDuration(210L)
                .setInterpolator(fluidDecelerate)
                .start()
        } else {
            if (hintList.visibility != View.VISIBLE) {
                hintList.visibility = View.GONE
                hintList.alpha = 1f
                hintList.translationY = 0f
                hintList.scaleY = 1f
                onHidden?.run()
                return
            }
            hintList.animate()
                .alpha(0f)
                .translationY(-dropPx * 0.75f)
                .scaleY(0.97f)
                .setDuration(140L)
                .setInterpolator(fluidAccelerate)
                .withEndAction {
                    if (hintList.getTag(WitR.id.wit_motion_target_visible) == false) {
                        hintList.visibility = View.GONE
                        hintList.alpha = 1f
                        hintList.translationY = 0f
                        hintList.scaleY = 1f
                        onHidden?.run()
                    }
                }
                .start()
        }
    }

    /**
     * Staggered entrance cue for newly populated search sections (pinned authors, pinned tags,
     * history, trending tags). Callers invoke this only once per view lifecycle so returning via
     * `onResume` never replays or flickers.
     */
    @JvmStatic
    @JvmOverloads
    fun revealSectionOnce(
        section: View,
        slotIndex: Int,
        motionEnabledProvider: () -> Boolean = ::motionEnabled,
    ) {
        section.animate().cancel()
        if (!motionEnabledProvider()) {
            section.alpha = 1f
            section.translationY = 0f
            return
        }
        val travelPx = section.context.dpF(12f + slotIndex.coerceIn(0, 4) * 4f)
        section.alpha = 0f
        section.translationY = travelPx
        section.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay((slotIndex.coerceIn(0, 4) * 24L))
            .setDuration(230L)
            .setInterpolator(fluidDecelerate)
            .withEndAction {
                section.alpha = 1f
                section.translationY = 0f
            }
            .start()
    }

    /** Subtle tactile confirmation when switching the active search mode / placeholder hint. */
    @JvmStatic
    @JvmOverloads
    fun animateHintTextSwap(
        inputBox: TextView,
        newHint: CharSequence,
        motionEnabledProvider: () -> Boolean = ::motionEnabled,
    ) {
        inputBox.hint = newHint
        if (!motionEnabledProvider()) return
        inputBox.animate().cancel()
        inputBox.scaleX = 0.985f
        inputBox.scaleY = 0.985f
        inputBox.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .setInterpolator(fluidDecelerate)
            .start()
    }

    /**
     * Smoothly reveals an inline hint/error line; hides immediately so synchronous visibility
     * checks in filters remain deterministic.
     */
    @JvmStatic
    @JvmOverloads
    fun showInlineNotice(
        view: View,
        show: Boolean,
        motionEnabledProvider: () -> Boolean = ::motionEnabled,
    ) {
        view.animate().cancel()
        if (!show) {
            view.visibility = View.GONE
            view.alpha = 1f
            view.translationY = 0f
            return
        }
        val wasVisible = view.visibility == View.VISIBLE
        view.visibility = View.VISIBLE
        if (wasVisible || !motionEnabledProvider()) {
            view.alpha = 1f
            view.translationY = 0f
            return
        }
        view.alpha = 0f
        view.translationY = -view.context.dpF(6f)
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(170L)
            .setInterpolator(fluidDecelerate)
            .withEndAction {
                view.alpha = 1f
                view.translationY = 0f
            }
            .start()
    }

    @JvmStatic
    fun clearViewMotion(vararg views: View?) {
        for (v in views) {
            v ?: continue
            v.animate().cancel()
            v.setTag(WitR.id.wit_motion_target_visible, null)
            v.alpha = 1f
            v.translationX = 0f
            v.translationY = 0f
            v.scaleX = 1f
            v.scaleY = 1f
        }
    }

    private object NoOpHandle : WitMotionHandle {
        override val isActive: Boolean = false
        override fun cancel(resetViews: Boolean) = Unit
    }

    private class SearchBarEntranceHandle(
        private val searchBar: View,
        private val trailingAction: View?,
    ) : WitMotionHandle {
        private var spring: SpringAnimation? = null
        private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
        private var attachListener: View.OnAttachStateChangeListener? = null
        private var finished = false

        override val isActive: Boolean
            get() = !finished

        fun start() {
            val detach = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    cancel(resetViews = true)
                }
            }
            attachListener = detach
            searchBar.addOnAttachStateChangeListener(detach)

            val listener = object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    removePreDraw(this)
                    if (finished) return true
                    launchSpring()
                    return true
                }
            }
            preDrawListener = listener
            searchBar.viewTreeObserver.addOnPreDrawListener(listener)
        }

        private fun launchSpring() {
            val actionTravel = searchBar.context.dpF(10f) *
                if (searchBar.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1f else 1f
            if (searchBar.width > 0) {
                searchBar.pivotX = searchBar.width * 0.5f
                searchBar.pivotY = searchBar.height * 0.5f
            }
            applyFrame(0f, actionTravel)

            val holder = FloatValueHolder(0f)
            spring = SpringAnimation(holder).apply {
                spring = SpringForce(WitMotionCurves.SPRING_SCALE).apply {
                    stiffness = WitMotionCurves.ENTER_STIFFNESS
                    dampingRatio = WitMotionCurves.ENTER_DAMPING
                }
                minimumVisibleChange = WitMotionCurves.SPRING_MIN_VISIBLE_CHANGE
                addUpdateListener { _, value, _ ->
                    if (finished) return@addUpdateListener
                    val p = (value / WitMotionCurves.SPRING_SCALE).coerceIn(0f, 1.04f)
                    applyFrame(p, actionTravel)
                }
                addEndListener { _, canceled, _, _ ->
                    if (!canceled && !finished) {
                        finish(resetViews = true)
                    }
                }
                start()
            }
        }

        private fun applyFrame(p: Float, actionTravel: Float) {
            val clamped = p.coerceIn(0f, 1f)
            val alpha = WitMotionCurves.smoothstep(WitMotionCurves.segmentProgress(clamped, 0f, 0.58f))
            searchBar.alpha = alpha
            val scale = WitMotionCurves.lerp(0.955f, 1f, p)
            searchBar.scaleX = scale
            searchBar.scaleY = scale
            trailingAction?.let { action ->
                val actionP = WitMotionCurves.segmentProgress(clamped, 0.16f, 0.92f)
                action.alpha = WitMotionCurves.smoothstep(actionP)
                action.translationX = actionTravel * (1f - actionP)
            }
        }

        override fun cancel(resetViews: Boolean) {
            finish(resetViews = resetViews)
        }

        private fun finish(resetViews: Boolean) {
            if (finished) return
            finished = true
            removePreDraw(preDrawListener)
            attachListener?.let { searchBar.removeOnAttachStateChangeListener(it) }
            attachListener = null
            val running = spring
            spring = null
            running?.cancel()
            if (resetViews) {
                searchBar.alpha = 1f
                searchBar.scaleX = 1f
                searchBar.scaleY = 1f
                trailingAction?.let {
                    it.alpha = 1f
                    it.translationX = 0f
                }
            }
        }

        private fun removePreDraw(listener: ViewTreeObserver.OnPreDrawListener?) {
            if (listener == null) return
            val vto = searchBar.viewTreeObserver
            if (vto.isAlive) vto.removeOnPreDrawListener(listener)
            if (preDrawListener === listener) preDrawListener = null
        }
    }
}
