package ceui.pixiv.utils

import android.view.View
import androidx.core.view.isVisible
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce

private var View.visibleOrInvisible: Boolean
    get() = visibility == View.VISIBLE
    set(value) {
        visibility = if (value) View.VISIBLE else View.INVISIBLE
    }

fun View.animateFadeInQuickly(): SpringAnimation {
    alpha = 0F
    isVisible = true
    val anim = SpringAnimation(this, DynamicAnimation.ALPHA, 1F).apply {
        spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
        spring.stiffness = 300F
    }
    anim.addEndListener { _, _, _, _ ->
        alpha = 1F
    }.start()
    return anim
}

fun View.animateFadeOutQuickly(): SpringAnimation {
    alpha = 1F
    val anim = SpringAnimation(this, DynamicAnimation.ALPHA, 0F).apply {
        spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
        spring.stiffness = 300F
    }
    anim.addUpdateListener { _, value, _ ->
        if (value < 0.2F) {
            visibleOrInvisible = false
        }
    }.addEndListener { _, _, _, _ ->
        alpha = 0F
    }.start()
    return anim
}
