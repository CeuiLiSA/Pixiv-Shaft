package ceui.pixiv.ui.navigation

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.ContextCompat
import ceui.lisa.R
import ceui.lisa.activities.ImageDetailActivity
import ceui.lisa.activities.MainActivity
import ceui.lisa.activities.OutWakeActivity
import ceui.pixiv.witstudio.theme.motionEnabled

/**
 * Coordinates cross-Activity transitions across the app without interfering with Android 14+
 * native Predictive Back (`enableOnBackInvokedCallback="true"`).
 *
 * Design rules:
 * - Only customizes **OPEN** transitions (`OVERRIDE_TRANSITION_OPEN` on API 34+ or origin-anchored
 *   `makeClipRevealAnimation`). **CLOSE** stays owned by the system so edge-scrubbed predictive
 *   back remains 100% native and uninterrupted.
 * - Automatically skips translucent / self-animated viewers (e.g. [ImageDetailActivity]),
 *   trampolines ([OutWakeActivity]), launchers ([MainActivity]), and configuration recreations
 *   (`savedInstanceState != null`).
 * - Honors [motionEnabled] everywhere and degrades safely for non-Activity [Context] callers.
 */
object WitPageTransitions {

    const val EXTRA_TRANSITION_STYLE = "wit_transition_style"

    const val STYLE_DEFAULT = 0
    const val STYLE_ORIGIN_REVEAL = 1
    const val STYLE_MODAL = 2
    const val STYLE_NONE = 3

    /**
     * Launches [intent] expanding out of [originView]'s on-screen bounds when attached & laid out,
     * falling back gracefully to the modern default depth-push transition when unavailable.
     */
    @JvmStatic
    @JvmOverloads
    fun startFromOrigin(
        context: Context,
        intent: Intent,
        originView: View? = null,
        motionEnabledProvider: () -> Boolean = ::motionEnabled,
    ) {
        val options = buildOriginRevealOptions(originView, motionEnabledProvider)
        if (options != null) {
            intent.putExtra(EXTRA_TRANSITION_STYLE, STYLE_ORIGIN_REVEAL)
            ContextCompat.startActivity(context, intent, options)
        } else {
            context.startActivity(intent)
        }
    }

    /** Launches [intent] with the subtle vertical modal lift + background depth transition. */
    @JvmStatic
    fun startModal(context: Context, intent: Intent) {
        intent.putExtra(EXTRA_TRANSITION_STYLE, STYLE_MODAL)
        context.startActivity(intent)
    }

    internal fun buildOriginRevealOptions(
        originView: View?,
        motionEnabledProvider: () -> Boolean = ::motionEnabled,
    ): Bundle? {
        if (!motionEnabledProvider()) return null
        val view = originView ?: return null
        if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return null
        return runCatching {
            ActivityOptionsCompat.makeClipRevealAnimation(
                view,
                0,
                0,
                view.width,
                view.height,
            ).toBundle()
        }.getOrNull()
    }

    internal fun resolveOpenAnimPair(
        activity: Activity,
        savedInstanceState: Bundle?,
        motionEnabledProvider: () -> Boolean = ::motionEnabled,
    ): Pair<Int, Int>? {
        if (savedInstanceState != null) return null
        if (!motionEnabledProvider()) return null
        if (shouldSkipActivity(activity)) return null

        val style = activity.intent?.getIntExtra(EXTRA_TRANSITION_STYLE, STYLE_DEFAULT) ?: STYLE_DEFAULT
        return when (style) {
            STYLE_ORIGIN_REVEAL, STYLE_NONE -> null
            STYLE_MODAL -> R.anim.wit_page_modal_enter to R.anim.wit_page_modal_exit_behind
            else -> R.anim.wit_page_open_enter to R.anim.wit_page_open_exit
        }
    }

    /**
     * Called once from [ceui.lisa.activities.BaseActivity.onCreate]. Applies ONLY the open
     * transition so system Predictive Back handles close gestures natively on Android 14+.
     */
    @JvmStatic
    fun applyOpenTransition(activity: Activity, savedInstanceState: Bundle?) {
        val (enterAnim, exitAnim) = resolveOpenAnimPair(activity, savedInstanceState) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            activity.overrideActivityTransition(
                Activity.OVERRIDE_TRANSITION_OPEN,
                enterAnim,
                exitAnim,
            )
        } else {
            @Suppress("DEPRECATION")
            activity.overridePendingTransition(enterAnim, exitAnim)
        }
    }

    private fun shouldSkipActivity(activity: Activity): Boolean {
        if (activity is MainActivity ||
            activity is ImageDetailActivity ||
            activity is OutWakeActivity
        ) {
            return true
        }
        return isTranslucentOrUnanimatedWindow(activity)
    }

    private fun isTranslucentOrUnanimatedWindow(activity: Activity): Boolean {
        val attrs = intArrayOf(
            android.R.attr.windowIsTranslucent,
            android.R.attr.windowAnimationStyle,
        )
        val ta = activity.obtainStyledAttributes(attrs)
        return try {
            val translucent = ta.getBoolean(0, false)
            val animDisabled = ta.hasValue(1) && ta.getResourceId(1, -1) == 0
            translucent || animDisabled
        } catch (_: RuntimeException) {
            false
        } finally {
            ta.recycle()
        }
    }
}
