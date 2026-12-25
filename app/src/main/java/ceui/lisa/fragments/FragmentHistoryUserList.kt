package ceui.lisa.fragments

import android.os.Bundle
import android.view.View
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LiveData
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.feeds.updateItems
import ceui.pixiv.ui.history.HistorySync
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import dagger.hilt.android.AndroidEntryPoint
import java.text.SimpleDateFormat
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@AndroidEntryPoint
class FragmentHistoryUserList : FeedFragment(ceui.pixiv.feeds.R.layout.fragment_feed), SelectableHistoryTab {

    @Inject lateinit var history: BrowseHistory

    @Inject lateinit var historySync: HistorySync
    private var historyViewport: HistoryViewport? = null
    private var syncedLocalSeq: Long? = null
    private val searchVm: HistorySearchSharedViewModel by activityViewModels()

    // 历史页主动刷新（下拉刷新、备份导入后重读）期望回到顶部查看最新历史（或新导入的条目），
    // 避免 DiffUtil 保留旧 anchor 把新首项塞到屏幕外。
    override val resetScrollOnRefresh: Boolean = true

    private val selectionVm: HistorySelectionViewModel by viewModels()

    // 懒加载:同 FragmentHistoryList,ViewPager tab 只在真正可见时才拉。
    override val feedViewModel by feedViewModels(autoLoad = false) { HistoryFeedSource(USER_TAB, searchVm, history, historySync) }

    /** 时间格式化器:renderer 复用,别每次 onBind 都 new SimpleDateFormat。 */
    internal val userTimeFormat by lazy {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        listOf(historyUserRenderer())

    override fun onCreateLayoutManager(): RecyclerView.LayoutManager =
        LinearLayoutManager(requireContext())

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        historyViewport?.onCommitted(state)
    }

    override fun onDestroyView() {
        historyViewport = null
        super.onDestroyView()
    }

    override fun onListReady(listView: RecyclerView) {
        // 不动 itemAnimator：删除/批量删除走增量 removeItems，由 DiffUtil 驱动删除与补位动画；
        // 选择态变更带 PAYLOAD_HISTORY_SELECTION，由 DefaultItemAnimator 原地重绑不跑 crossfade。
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState?.containsKey(STATE_SYNCED_LOCAL_SEQ) == true) {
            syncedLocalSeq = savedInstanceState.getLong(STATE_SYNCED_LOCAL_SEQ)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        syncedLocalSeq?.let { outState.putLong(STATE_SYNCED_LOCAL_SEQ, it) }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        historyViewport = HistoryViewport(
            viewLifecycleOwner,
            feedBinding.feedListView,
            feedViewModel,
            searchVm,
            history,
            historySync,
            USER_TAB,
            onRestorePermission = { (parentFragment as? FragmentHistoryTabs)?.openHistoryDeviceDialog(it) },
            onEmailRecovery = { (parentFragment as? FragmentHistoryTabs)?.openHistoryDeviceDialog(it, openEmailRecovery = true) },
            readSyncedLocalSeq = { syncedLocalSeq },
            writeSyncedLocalSeq = { syncedLocalSeq = it },
        )

        selectionVm.selectionMode.observe(viewLifecycleOwner) { syncSelection() }
        selectionVm.selectedIds.observe(viewLifecycleOwner) { syncSelection() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                feedViewModel.uiState.collect { syncSelection() }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                searchVm.scopes(history).collect { scope ->
                    val applied = searchVm.appliedScope(USER_TAB) ?: return@collect
                    if (applied == scope) return@collect
                    selectionVm.setSelectionMode(false)
                    feedViewModel.invalidateScope(viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                }
            }
        }
        // 同 FragmentHistoryList：view 重建复位选择态，避免残留勾选框退不出去。
        selectionVm.setSelectionMode(false)
    }

    // ── 多选态回灌 feed（差异守卫防止 uiState.collect ↔ updateItems 死循环）─────────────
    private fun syncSelection() {
        if (view == null) return
        val mode = selectionVm.selectionMode.value == true
        val selected = selectionVm.selectedIds.value.orEmpty()
        val needsUpdate = feedViewModel.uiState.value.items.any { item ->
            item is HistoryUserFeedItem &&
                (item.isSelectionMode != mode || item.isSelected != (item.entity.target in selected))
        }
        if (!needsUpdate) return
        feedViewModel.updateItems<HistoryUserFeedItem> {
            it.copy(isSelectionMode = mode, isSelected = it.entity.target in selected)
        }
    }

    // ── renderer 回调（HistoryUserFeed.kt 里的扩展 renderer 调用）────────────────────
    internal fun toggleUserHistorySelect(entity: HistoryRecord) = selectionVm.toggle(entity.target)

    internal fun confirmDeleteUserHistory(entity: HistoryRecord) {
        val act = activity ?: return
        WitDialog.MessageDialogBuilder(act)
            .setTitle(R.string.string_143)
            .setMessage(R.string.string_352)
            .addAction(R.string.string_142) { d, _ -> d.dismiss() }
            .addAction(0, R.string.string_141, WitDialogAction.ACTION_PROP_NEGATIVE) { d, _ ->
                d.dismiss()
                deleteUsers(listOf(entity))
            }
            .show()
    }

    private fun deleteUsers(entities: List<HistoryRecord>, onComplete: (Int) -> Unit = {}) {
        if (entities.isEmpty()) {
            onComplete(0)
            return
        }
        val ids = entities.map { it.target }.toSet()
        viewLifecycleOwner.lifecycleScope.launch {
            // 同 FragmentHistoryList.deleteHistory：删除本体不随 view 生死，防半途取消「复活」。
            withContext(NonCancellable) { history.delete(entities) }
            if (view == null) return@launch
            feedViewModel.removeItems { (it as? HistoryUserFeedItem)?.entity?.target in ids }
            onComplete(ids.size)
        }
    }

    private fun loadedEntities(): List<HistoryRecord> =
        feedViewModel.uiState.value.items.filterIsInstance<HistoryUserFeedItem>().map { it.entity }

    /** host 一键清空/导入备份/同意云同步后调一下，让本 tab 重新拉数据源并回顶。 */
    fun reloadFromDao() {
        if (view == null) return
        feedViewModel.refresh()
    }

    // ── SelectableHistoryTab ────────────────────────────────────────────────────
    override val selectedCount: LiveData<Int> get() = selectionVm.selectedCount
    override fun hasItems(): Boolean = loadedEntities().isNotEmpty()
    override fun isAllSelected(): Boolean {
        val ids = loadedEntities().map { it.target }
        return ids.isNotEmpty() && selectionVm.selectedIds.value.orEmpty().containsAll(ids)
    }
    override fun enterSelectionMode() = selectionVm.setSelectionMode(true)
    override fun exitSelectionMode() = selectionVm.setSelectionMode(false)
    override fun toggleSelectAll() {
        val ids = loadedEntities().map { it.target }
        if (ids.isNotEmpty() && selectionVm.selectedIds.value.orEmpty().containsAll(ids)) {
            selectionVm.clear()
        } else {
            selectionVm.setSelected(ids.toSet())
        }
    }
    private companion object {
        const val STATE_SYNCED_LOCAL_SEQ = "history_user_synced_local_seq"
        const val USER_TAB = -1
    }

    override fun deleteSelected(onComplete: (Int) -> Unit) {
        val selected = selectionVm.selectedIds.value.orEmpty()
        val targets = loadedEntities().filter { it.target in selected }
        deleteUsers(targets) { deleted ->
            selectionVm.setSelectionMode(false)
            onComplete(deleted)
        }
    }
}
