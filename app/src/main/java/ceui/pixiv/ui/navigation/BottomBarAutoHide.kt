package ceui.pixiv.ui.navigation

import android.os.Bundle
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.recyclerview.widget.RecyclerView
import ceui.pixiv.witstudio.widget.WitDockMotion
import com.google.android.material.behavior.HideViewOnScrollBehavior
import java.util.WeakHashMap

/**
 * 首页底栏「下滑收起 / 上滑恢复」。
 *
 * 两种底栏样式对应两套收放形态：
 * - **悬浮模式**（[floatingMode] = true）：摘掉 `HideViewOnScrollBehavior`，改走 [WitDockMotion]，
 *   以底边中点为轴做 `scale 1.0 ↔ 0.72` + `alpha 1.0 ↔ 0.0` 的近临界阻尼收放，贴合悬浮液态玻璃胶囊；
 * - **经典贴底模式**（[floatingMode] = false）：沿用官方 [HideViewOnScrollBehavior] 纵向滑出。
 *
 * 触发统一由本类主动喂给底栏：五个 tab 里有三个（推荐 / 动态 / R18）内部自带一层
 * CoordinatorLayout，嵌套滚动在内层就被吃掉——androidx 的 CoordinatorLayout 只实现
 * NestedScrollingParent3、不是 NestedScrollingChild，纯 XML 挂 behavior 在那三个 tab 上纹丝不动。
 * 这里通过递归的 [FragmentManager.FragmentLifecycleCallbacks] 给竖向滚动容器挂监听，
 * 将滚动方向翻译成收起或恢复。
 *
 * 「底栏固定常显」开关切换时无需重启：见 [setEnabled]。
 */
class BottomBarAutoHide(private val bar: View) {

    /** 是否开启随滚动自动收起；false = 用户要求底栏固定常显。 */
    private var enabled = true

    /** 当前是否处于悬浮胶囊底栏样式；true 走底边缩放淡出，false 走经典纵向滑出。 */
    private var floatingMode = false

    /** 悬浮模式下当前是否处于收起态（用于去重，避免同方向滚动反复重启动画）。 */
    private var dockHidden = false

    /** 抖动阈值：手指刚落下的一两像素不该把底栏抽走。 */
    private val slop = ViewConfiguration.get(bar.context).scaledTouchSlop

    /** 同方向累计位移，越过 [slop] 才动，方向一变立即清零。 */
    private var accumulated = 0

    /** 已挂过监听的滚动容器；ViewPager 复用页面时不重复挂。 */
    private val bound = WeakHashMap<View, Unit>()

    @Suppress("UNCHECKED_CAST")
    private val behavior: HideViewOnScrollBehavior<View>?
        get() = (bar.layoutParams as? CoordinatorLayout.LayoutParams)?.behavior
            as? HideViewOnScrollBehavior<View>

    fun install(activity: FragmentActivity) {
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(
            object : FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentViewCreated(
                    fm: FragmentManager,
                    f: Fragment,
                    v: View,
                    savedInstanceState: Bundle?,
                ) {
                    bindScrollers(v)
                }
            },
            true,
        )
    }

    /**
     * 切换悬浮胶囊模式 / 经典贴底模式。
     *
     * 悬浮模式下必须摘掉 [HideViewOnScrollBehavior]：否则「发现 / 我」两个 tab 的外层
     * CoordinatorLayout 仍会把嵌套滚动喂给它，与 [WitDockMotion] 的缩放淡出同时打架。
     */
    fun setFloatingMode(floating: Boolean) {
        if (floatingMode == floating) return
        floatingMode = floating
        accumulated = 0
        syncBehaviorAndReset()
    }

    /**
     * 动态开关「随滚动自动收起」：开关一改立刻生效，不用重启。
     *
     * 关闭时除停止监听外，还必须从 layoutParams 上摘掉 [HideViewOnScrollBehavior] 并把
     * [WitDockMotion] / behavior 改过的变换与可见性一并复位（侧栏模式下 GONE 不碰）。
     */
    fun setEnabled(enabled: Boolean) {
        if (this.enabled == enabled) return
        this.enabled = enabled
        accumulated = 0
        syncBehaviorAndReset()
    }

    /** 底栏必须重新露出的时刻（换 tab 等）：不然收起状态下切过去，新 tab 也没底栏可点。 */
    fun reveal() {
        accumulated = 0
        if (bar.visibility == View.GONE || !bar.isLaidOut) return
        if (floatingMode) {
            if (dockHidden || bar.visibility == View.INVISIBLE) {
                dockHidden = false
                WitDockMotion.show(bar)
            }
            return
        }
        val behavior = behavior ?: return
        // behavior 的滑动距离是 onLayoutChild 里量出来的，没排版过就调用会拿到空的 delegate。
        behavior.slideIn(bar)
    }

    private fun syncBehaviorAndReset() {
        dockHidden = false
        WitDockMotion.reset(bar)
        val params = bar.layoutParams as? CoordinatorLayout.LayoutParams ?: return
        val shouldAttachBehavior = enabled && !floatingMode
        if (shouldAttachBehavior) {
            if (params.behavior == null) {
                params.behavior = HideViewOnScrollBehavior<View>()
                // 新 behavior 的滑动距离在 onLayoutChild 里量，不重排一次 slideIn / slideOut 是空转。
                bar.requestLayout()
            }
            return
        }
        val existing = params.behavior as? HideViewOnScrollBehavior<View>
        if (existing != null && bar.isLaidOut) {
            existing.slideIn(bar, false)
        }
        bar.translationY = 0f
        // 收起时可能被置为 INVISIBLE；侧栏模式下 MainActivity 用的是 GONE，不能一起改回来。
        if (bar.visibility == View.INVISIBLE) {
            bar.visibility = View.VISIBLE
        }
        if (params.behavior != null) {
            params.behavior = null
            bar.requestLayout()
        }
    }

    internal fun onScrollDelta(dy: Int) {
        if (!enabled || dy == 0) return
        // 侧栏模式下底栏是 GONE：没东西可收，而且 CoordinatorLayout 不排版 GONE 的子 view。
        if (bar.visibility == View.GONE || !bar.isLaidOut) return
        if ((accumulated > 0) != (dy > 0)) {
            accumulated = 0
        }
        accumulated += dy
        if (accumulated > slop) {
            hideBar()
            accumulated = 0
        } else if (accumulated < -slop) {
            showBar()
            accumulated = 0
        }
    }

    private fun hideBar() {
        if (floatingMode) {
            if (dockHidden) return
            dockHidden = true
            WitDockMotion.hide(bar)
        } else {
            behavior?.slideOut(bar)
        }
    }

    private fun showBar() {
        if (floatingMode) {
            if (!dockHidden) return
            dockHidden = false
            WitDockMotion.show(bar)
        } else {
            behavior?.slideIn(bar)
        }
    }

    /**
     * 只认竖向位移：横向货架（发现 tab 的各条 rail、动态 tab 的推荐用户）dy 恒为 0，挂上也不会
     * 误触发，不必额外判 LayoutManager 方向。
     */
    private fun bindScrollers(view: View) {
        when (view) {
            is RecyclerView -> {
                if (bound.put(view, Unit) == null) {
                    view.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                        override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                            onScrollDelta(dy)
                        }
                    })
                }
                // RecyclerView 的孩子是 item，视图创建这一刻还没有，不必往下走。
                return
            }

            is NestedScrollView -> {
                if (bound.put(view, Unit) == null) {
                    view.setOnScrollChangeListener(
                        NestedScrollView.OnScrollChangeListener { _, _, y, _, oldY ->
                            onScrollDelta(y - oldY)
                        }
                    )
                }
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                bindScrollers(view.getChildAt(i))
            }
        }
    }
}
