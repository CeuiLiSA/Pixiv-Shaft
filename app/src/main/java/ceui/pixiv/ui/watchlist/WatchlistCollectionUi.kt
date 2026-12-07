package ceui.pixiv.ui.watchlist

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.MenuItem
import android.widget.EditText
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.widget.SearchView
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.MenuItemCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.utils.Common
import ceui.pixiv.ui.common.ToolbarThemeColors
import ceui.pixiv.utils.ppppx
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 追更列表（漫画 / 小说两个 tab）共享的本地筛选状态。
 * 宿主作用域是 [ceui.lisa.fragments.FragmentCollection]，切换 tab 保持当前搜索词与「仅看已失效」状态。
 */
data class WatchlistFilterState(
    val query: String = "",
    val onlyInvalid: Boolean = false,
) {
    val isActive: Boolean get() = query.isNotBlank() || onlyInvalid
}

class WatchlistFilterViewModel : ViewModel() {
    private val _state = MutableStateFlow(WatchlistFilterState())
    val state: StateFlow<WatchlistFilterState> = _state.asStateFlow()

    fun setQuery(query: String) {
        val normalized = query.trim()
        _state.update { if (it.query == normalized) it else it.copy(query = normalized) }
    }

    fun toggleOnlyInvalid(): Boolean {
        var next = false
        _state.update {
            next = !it.onlyInvalid
            it.copy(onlyInvalid = next)
        }
        return next
    }
}

/**
 * [ceui.lisa.fragments.FragmentCollection]（type == 3 追更列表）的 Toolbar 接线：
 * 搜索框与「仅看已失效」开关，输入经 [WatchlistFilterViewModel] 同步到两个追更 tab。
 */
object WatchlistCollectionUi {

    @JvmStatic
    fun setupToolbar(fragment: Fragment, toolbar: Toolbar) {
        if (toolbar.menu.findItem(R.id.action_search) != null) return
        toolbar.inflateMenu(R.menu.watchlist_actions)

        val context = fragment.requireContext()
        val vm = ViewModelProvider(fragment)[WatchlistFilterViewModel::class.java]

        val searchItem = toolbar.menu.findItem(R.id.action_search)
        val invalidItem = toolbar.menu.findItem(R.id.action_invalid_only)

        tintMenuIcon(searchItem, ToolbarThemeColors.foreground(context))
        updateInvalidItemAppearance(context, invalidItem, vm.state.value.onlyInvalid)

        setupSearchView(fragment, vm, searchItem)
    }

    @JvmStatic
    fun onMenuItemClick(fragment: Fragment, toolbar: Toolbar, item: MenuItem): Boolean {
        if (item.itemId != R.id.action_invalid_only) return false
        val vm = ViewModelProvider(fragment)[WatchlistFilterViewModel::class.java]
        val onlyInvalid = vm.toggleOnlyInvalid()
        val context = fragment.requireContext()
        updateInvalidItemAppearance(context, item, onlyInvalid)
        Common.showToast(
            context.getString(
                if (onlyInvalid) {
                    R.string.watchlist_filter_invalid_on_toast
                } else {
                    R.string.watchlist_filter_invalid_off_toast
                }
            )
        )
        return true
    }

    private fun setupSearchView(
        fragment: Fragment,
        vm: WatchlistFilterViewModel,
        searchItem: MenuItem?,
    ) {
        if (searchItem == null) return
        val searchView = MenuItemCompat.getActionView(searchItem) as? SearchView ?: return
        val context = fragment.requireContext()
        val fg = ToolbarThemeColors.foreground(context)
        searchView.queryHint = context.getString(R.string.watchlist_search_hint)
        searchView.maxWidth = Int.MAX_VALUE
        searchView.findViewById<EditText>(androidx.appcompat.R.id.search_src_text)?.apply {
            setTextColor(fg)
            setHintTextColor(ColorUtils.setAlphaComponent(fg, 153))
        }

        val backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (searchItem.isActionViewExpanded) searchItem.collapseActionView()
                isEnabled = false
            }
        }
        fragment.requireActivity().onBackPressedDispatcher
            .addCallback(fragment.viewLifecycleOwner, backCallback)

        var debounceJob: Job? = null
        MenuItemCompat.setOnActionExpandListener(
            searchItem,
            object : MenuItemCompat.OnActionExpandListener {
                override fun onMenuItemActionExpand(item: MenuItem): Boolean {
                    backCallback.isEnabled = true
                    return true
                }

                override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                    debounceJob?.cancel()
                    vm.setQuery("")
                    backCallback.isEnabled = false
                    return true
                }
            }
        )

        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                debounceJob?.cancel()
                vm.setQuery(query.orEmpty())
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                debounceJob?.cancel()
                debounceJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
                    delay(180)
                    vm.setQuery(newText.orEmpty())
                }
                return true
            }
        })
    }

    private fun updateInvalidItemAppearance(context: Context, item: MenuItem?, onlyInvalid: Boolean) {
        if (item == null) return
        item.isChecked = onlyInvalid
        val fg = ToolbarThemeColors.foreground(context)
        val baseIcon = ContextCompat.getDrawable(context, R.drawable.ic_baseline_filter_24)?.mutate() ?: return
        if (!onlyInvalid) {
            baseIcon.setTint(fg)
            item.icon = baseIcon
            return
        }
        // Toolbar 背景本身就是主题 primary，不能用 primary 给激活图标着色；改用反色实心圆底（fg 底 + bg 图标），全主题高对比。
        val bg = ToolbarThemeColors.background(context)
        val size = baseIcon.intrinsicWidth.takeIf { it > 0 } ?: 24.ppppx
        val height = baseIcon.intrinsicHeight.takeIf { it > 0 } ?: 24.ppppx
        val circle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fg)
            setSize(size, height)
        }
        baseIcon.setTint(bg)
        val inset = 4.ppppx
        item.icon = object : LayerDrawable(arrayOf(circle, baseIcon)) {
            override fun getIntrinsicWidth(): Int = size
            override fun getIntrinsicHeight(): Int = height
        }.apply {
            setLayerInset(1, inset, inset, inset, inset)
        }
    }

    private fun tintMenuIcon(item: MenuItem?, color: Int) {
        val icon = item?.icon?.mutate() ?: return
        icon.setTint(color)
        item.icon = icon
    }
}
