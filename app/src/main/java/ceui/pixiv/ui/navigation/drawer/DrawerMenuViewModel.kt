package ceui.pixiv.ui.navigation.drawer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class DrawerMenuUiState(
    val layout: DrawerMenuLayout,
    val editing: Boolean = false,
    /** 与默认不同，才有「恢复默认」可言。 */
    val customized: Boolean = false,
    val unreadCount: Int = 0,
)

@HiltViewModel
class DrawerMenuViewModel @Inject constructor(
    private val store: DrawerMenuStore,
    private val gatesSource: DrawerGatesSource,
) : ViewModel() {

    private var gates = gatesSource.current()
    private var editing = false
    private var unreadCount = 0

    private val _uiState = MutableStateFlow(build())
    val uiState: StateFlow<DrawerMenuUiState> = _uiState.asStateFlow()

    init {
        // 设置页与首页抽屉各有一个 ViewModel，任一边改了另一边都要跟上
        viewModelScope.launch { store.customization.collect { publish() } }
    }

    /** 门控输入（账号、画像、远端开关）或存档可能在别处变过，重算一遍；没变时不会产生新状态。 */
    fun refresh() {
        store.reload()
        gates = gatesSource.current()
        publish()
    }

    fun setEditing(value: Boolean) {
        editing = value
        publish()
    }

    fun setUnreadCount(value: Int) {
        unreadCount = value.coerceAtLeast(0)
        publish()
    }

    /** @return false = 常用区已满，没有固定成功。 */
    fun pin(entry: DrawerEntry): Boolean {
        if (_uiState.value.layout.quick.size >= DrawerCustomization.MAX_QUICK) return false
        edit { it.pin(entry) }
        return true
    }

    fun unpin(entry: DrawerEntry) = edit { it.unpin(entry) }

    fun hide(entry: DrawerEntry) = edit { it.hide(entry) }

    fun show(entry: DrawerEntry) = edit { it.show(entry) }

    fun reorderQuick(visible: List<DrawerEntry>) = edit { it.reorderQuick(visible) }

    fun reorderSection(section: DrawerSection, visible: List<DrawerEntry>) =
        edit { it.reorderSection(section, visible) }

    fun reset() = edit { DrawerCustomization.DEFAULT }

    private fun edit(transform: (DrawerCustomization) -> DrawerCustomization) {
        store.update(transform)
        publish()
    }

    private fun publish() {
        _uiState.value = build()
    }

    private fun build(): DrawerMenuUiState {
        val customization = store.customization.value
        return DrawerMenuUiState(
            layout = customization.layout(gates),
            editing = editing,
            customized = customization != DrawerCustomization.DEFAULT,
            unreadCount = unreadCount,
        )
    }
}
