package ceui.pixiv.ui.navigation.drawer

import android.graphics.Color
import android.view.View
import android.view.animation.PathInterpolator
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.databinding.ActivityCoverBinding
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.cardSurface
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import java.util.function.IntConsumer
import kotlinx.coroutines.launch

/**
 * 首页抽屉的宿主：安全区、账号卡 ↔ 编辑栏的切换、滑出时的跟手展开，以及把点击交回
 * `MainActivity` 分发（[onOpen] 收到的是入口的 action id）。
 *
 * 账号卡的内容（头像、昵称、档位）仍由 `MainActivity` 跟着会话绑定，这里只管外观。
 */
class HomeDrawerMenu(
    private val activity: ComponentActivity,
    private val binding: ActivityCoverBinding,
    private val viewModel: DrawerMenuViewModel,
    private val onOpen: IntConsumer,
) {
    private val list: DrawerMenuListView = binding.drawerMenu
    private var started = false
    private var showingEditBar = false

    val isEditing: Boolean get() = viewModel.uiState.value.editing

    init {
        viewModel.setEditing(false)
        styleHeader()
        applyInsets()
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                binding.drawerHeaderDivider.isInvisible = !recyclerView.canScrollVertically(-1)
            }
        })
        binding.drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerSlide(drawerView: View, slideOffset: Float) = list.reveal(slideOffset)

            override fun onDrawerClosed(drawerView: View) {
                exitEditing()
            }
        })
    }

    /**
     * 首帧之后才真正铺条目：抽屉在冷启动时是关着的，不该挤占首页首帧。
     * 由 `MainActivity` 的逐帧队列调用；用户抢先拉抽屉时就地补一次，重复调用无副作用。
     */
    fun start() {
        if (started) return
        started = true
        viewModel.refresh()
        list.listener = DrawerMenuBinder(list, viewModel) { onOpen.accept(it.actionId) }
        render(viewModel.uiState.value)
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect(::render)
            }
        }
    }

    /** 门控输入可能变了（换号、画像就绪、远端开关、从设置页回来）。没铺过条目时不用管，start 会重读。 */
    fun refresh() {
        if (started) viewModel.refresh()
    }

    fun setUnreadCount(count: Int) = viewModel.setUnreadCount(count)

    /** @return true = 刚才在编辑态，这次返回只用来退出编辑。 */
    fun exitEditing(): Boolean {
        if (!isEditing) return false
        viewModel.setEditing(false)
        return true
    }

    private fun render(state: DrawerMenuUiState) {
        list.submit(state.toItems())
        if (state.editing != showingEditBar) {
            showingEditBar = state.editing
            if (state.editing) {
                swapHeader(binding.drawerHeader, binding.drawerEditBar)
            } else {
                swapHeader(binding.drawerEditBar, binding.drawerHeader)
            }
        }
    }

    /** 两张头部叠在同一格里、始终占着位置，切换只动透明度和位移，下面的列表不会跳。 */
    private fun swapHeader(outgoing: View, incoming: View) {
        outgoing.animate().cancel()
        incoming.animate().cancel()
        incoming.isVisible = true
        if (!motionEnabled()) {
            outgoing.isInvisible = true
            incoming.alpha = 1f
            incoming.translationY = 0f
            return
        }
        val shift = activity.dpF(10f)
        outgoing.animate().alpha(0f).translationY(-shift).setStartDelay(0).setDuration(120)
            .withEndAction { outgoing.isInvisible = true }.start()
        incoming.alpha = 0f
        incoming.translationY = shift
        incoming.animate().alpha(1f).translationY(0f).setStartDelay(60).setDuration(240)
            .setInterpolator(EASING).start()
    }

    private fun styleHeader() {
        val palette = V3Palette.from(activity)
        binding.drawerHeader.background = activity.cardSurface(22)
        binding.drawerEditDone.apply {
            background = activity.ripple(palette.pillPrimary(), shape(activity.dpF(99f), Color.WHITE))
            setTextColor(palette.onPrimary)
            setOnClickListener { exitEditing() }
            pressScale()
        }
        ViewCompat.setAccessibilityHeading(binding.drawerEditTitle, true)
    }

    /** 抽屉铺满整屏高：头部让出状态栏，列表末尾让出手势条，横屏时起始侧让出挖孔。 */
    private fun applyInsets() {
        val header = binding.drawerHeaderHost
        ViewCompat.setOnApplyWindowInsetsListener(binding.navView) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val rtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val side = activity.dp(12)
            val startInset = if (rtl) bars.right else bars.left
            binding.navView.startCutoutPx = startInset
            val start = side + startInset
            header.setPaddingRelative(start, bars.top + activity.dp(12), side, activity.dp(8))
            list.setPaddingRelative(start, 0, side, bars.bottom + activity.dp(24))
            insets
        }
    }

    private companion object {
        val EASING = PathInterpolator(.2f, .9f, .25f, 1f)
    }
}
