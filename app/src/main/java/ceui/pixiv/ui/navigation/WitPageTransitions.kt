package ceui.pixiv.ui.navigation

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.ContextCompat
import ceui.lisa.R
import ceui.lisa.activities.ImageDetailActivity
import ceui.lisa.activities.MainActivity
import ceui.lisa.activities.OutWakeActivity
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.UActivity
import ceui.pixiv.witstudio.theme.motionEnabled

/**
 * Coordinates symmetric cross-Activity open/close transitions across the app while staying fully
 * compatible with Android 14+ Predictive Back (`enableOnBackInvokedCallback="true"`).
 *
 * Design rules:
 * - On Android 14+ (API 34+), declares both `OVERRIDE_TRANSITION_OPEN` and
 *   `OVERRIDE_TRANSITION_CLOSE` upfront in `onCreate()` via [Activity.overrideActivityTransition]
 *   so SystemUI predictive back gestures and explicit `finish()` / toolbar-back actions share the
 *   exact same smooth symmetric close choreography (never calling `overridePendingTransition` in
 *   `finish()` on API 34+).
 * - For origin-anchored launches (`STYLE_ORIGIN_REVEAL`, e.g. Artwork card -> `VActivity`,
 *   Artlist card -> `ArtlistDetailFragment`, Search icon -> `FragmentSearch`), OPEN uses
 *   `makeClipRevealAnimation` from the tapped view and CLOSE mirrors it with a spatial depth
 *   retract back into the returning list instead of AOSP's abrupt 66ms horizontal cut.
 * - Automatically skips translucent / self-animated viewers (e.g. [ImageDetailActivity]),
 *   trampolines ([OutWakeActivity]), launchers ([MainActivity]), and suppresses open replay on
 *   configuration recreations (`savedInstanceState != null`).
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

    /**
     * Resolves the transition style to forward from a trampoline Activity (e.g. `UActivity` ->
     * `UserActivityV3`). Since an origin `makeClipRevealAnimation` `ActivityOptions` bundle cannot
     * be forwarded across a second bare `startActivity()`, `STYLE_ORIGIN_REVEAL` is downgraded to
     * `STYLE_DEFAULT` so the destination still receives a smooth open animation instead of a cut.
     */
    internal fun resolveTrampolineForwardedStyle(sourceIntent: Intent?): Int {
        val style = sourceIntent?.getIntExtra(EXTRA_TRANSITION_STYLE, STYLE_DEFAULT) ?: STYLE_DEFAULT
        return if (style == STYLE_ORIGIN_REVEAL) STYLE_DEFAULT else style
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

    internal fun resolveCloseAnimPair(
        activity: Activity,
        motionEnabledProvider: () -> Boolean = ::motionEnabled,
    ): Pair<Int, Int>? {
        if (!motionEnabledProvider()) return null
        if (shouldSkipActivity(activity)) return null

        val style = activity.intent?.getIntExtra(EXTRA_TRANSITION_STYLE, STYLE_DEFAULT) ?: STYLE_DEFAULT
        return when (style) {
            STYLE_NONE -> null
            STYLE_ORIGIN_REVEAL -> R.anim.wit_origin_close_enter to R.anim.wit_origin_close_exit
            STYLE_MODAL -> R.anim.wit_page_modal_close_enter to R.anim.wit_page_modal_close_exit
            else -> R.anim.wit_page_close_enter to R.anim.wit_page_close_exit
        }
    }

    /**
     * Called once from [ceui.lisa.activities.BaseActivity.onCreate]. Registers symmetric open and
     * close transitions upfront via [Activity.overrideActivityTransition] on API 34+ so both
     * toolbar back (`finish()`) and predictive back gestures stay smooth and cohesive.
     */
    @JvmStatic
    fun applyTransitions(activity: Activity, savedInstanceState: Bundle?) {
        val openPair = resolveOpenAnimPair(activity, savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val transitionBg = ContextCompat.getColor(activity, R.color.v3_bg)
            if (openPair != null) {
                activity.overrideActivityTransition(
                    Activity.OVERRIDE_TRANSITION_OPEN,
                    openPair.first,
                    openPair.second,
                    transitionBg,
                )
            }
            val closePair = resolveCloseAnimPair(activity)
            if (closePair != null) {
                activity.overrideActivityTransition(
                    Activity.OVERRIDE_TRANSITION_CLOSE,
                    closePair.first,
                    closePair.second,
                    transitionBg,
                )
            }
        } else if (openPair != null) {
            @Suppress("DEPRECATION")
            activity.overridePendingTransition(openPair.first, openPair.second)
        }
    }

    /**
     * Legacy close transition hook for Android 13 (API 33) and below. No-op on API 34+ where
     * `OVERRIDE_TRANSITION_CLOSE` is already registered upfront in [applyTransitions].
     */
    @JvmStatic
    fun applyLegacyCloseTransition(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val closePair = resolveCloseAnimPair(activity) ?: return
        @Suppress("DEPRECATION")
        activity.overridePendingTransition(closePair.first, closePair.second)
    }

    private fun shouldSkipActivity(activity: Activity): Boolean {
        if (activity is MainActivity ||
            activity is ImageDetailActivity ||
            activity is OutWakeActivity ||
            (activity is UActivity && Shaft.sSettings?.isUseArtworkV3 == true)
        ) {
            return true
        }
        return isTranslucentOrUnanimatedWindow(activity)
    }

    private fun isTranslucentOrUnanimatedWindow(activity: Activity): Boolean {
        val theme = activity.theme ?: return false
        val tv = TypedValue()
        return try {
            val translucent = theme.resolveAttribute(android.R.attr.windowIsTranslucent, tv, true) &&
                tv.type == TypedValue.TYPE_INT_BOOLEAN &&
                tv.data != 0
            if (translucent) return true
            val hasAnimStyle = theme.resolveAttribute(android.R.attr.windowAnimationStyle, tv, true)
            hasAnimStyle && (tv.type == TypedValue.TYPE_NULL || (tv.resourceId == 0 && tv.data == 0))
        } catch (_: RuntimeException) {
            false
        }
    }
}
