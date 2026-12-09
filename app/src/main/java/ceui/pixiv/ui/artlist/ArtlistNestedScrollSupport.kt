package ceui.pixiv.ui.artlist

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import ceui.pixiv.widgets.HapticSwipeRefreshLayout
import kotlin.math.abs
import kotlin.math.sign

/**
 * [HapticSwipeRefreshLayout] subclass that yields horizontal swipes to an inner [androidx.viewpager2.widget.ViewPager2]
 * so left/right tab swiping never gets hijacked by pull-to-refresh.
 */
class ArtlistSwipeRefreshLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : HapticSwipeRefreshLayout(context, attrs) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var horizontalDrag = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                horizontalDrag = false
            }

            MotionEvent.ACTION_MOVE -> {
                if (horizontalDrag) return false
                val dx = abs(ev.x - downX)
                val dy = abs(ev.y - downY)
                if (dx > touchSlop && dx > dy) {
                    horizontalDrag = true
                    return false
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                horizontalDrag = false
            }
        }
        return super.onInterceptTouchEvent(ev)
    }
}

/**
 * Official ViewPager2 nested-scrollable-host wrapper for horizontal rails/carousels living inside
 * a horizontal [androidx.viewpager2.widget.ViewPager2] page. Disallows parent interception only
 * while the child can scroll horizontally in the dragged direction; yields back to ViewPager2
 * at carousel edges and on vertical scrolls.
 */
internal class ArtlistHorizontalScrollGuard(
    context: Context,
    child: View? = null,
) : FrameLayout(context) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var initialX = 0f
    private var initialY = 0f

    init {
        if (child != null) {
            addView(child, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
    }

    private val scrollableChild: View?
        get() = if (childCount > 0) getChildAt(0) else null

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        handleInterceptTouchEvent(e)
        return super.onInterceptTouchEvent(e)
    }

    private fun handleInterceptTouchEvent(e: MotionEvent) {
        val child = scrollableChild ?: return
        val canScrollLeft = child.canScrollHorizontally(-1)
        val canScrollRight = child.canScrollHorizontally(1)
        if (!canScrollLeft && !canScrollRight) return

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                initialX = e.x
                initialY = e.y
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - initialX
                val dy = e.y - initialY
                val absDx = abs(dx)
                val absDy = abs(dy)
                if (absDx > touchSlop || absDy > touchSlop) {
                    if (absDy > absDx) {
                        // Vertical gesture: release parent so vertical RecyclerView / AppBarLayout scrolls freely.
                        parent?.requestDisallowInterceptTouchEvent(false)
                    } else {
                        // Horizontal gesture: keep disallowing ViewPager2 only if child can scroll in this direction.
                        val direction = (-dx.sign).toInt()
                        val canScroll = direction != 0 && child.canScrollHorizontally(direction)
                        parent?.requestDisallowInterceptTouchEvent(canScroll)
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
    }
}
