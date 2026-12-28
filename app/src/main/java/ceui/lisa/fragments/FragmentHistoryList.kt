package ceui.lisa.fragments

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LiveData
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.UActivity
import ceui.lisa.activities.VActivity
import ceui.lisa.core.Container
import ceui.lisa.core.PageData
import ceui.lisa.databinding.CellHistoryIllustV3Binding
import ceui.lisa.helper.StaggeredManager
import ceui.lisa.utils.DensityUtil
import ceui.lisa.utils.Params
import ceui.lisa.view.SpacesItemDecoration
import ceui.pixiv.api.model.Illust
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.feeds.FeedCell
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.feeds.updateItems
import ceui.pixiv.snapshot.SnapshotIndex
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

/**
 * 浏览历史「插画/漫画」「小说」tab（feeds 框架版）。
 *
 * 列表数据、刷新/翻页/空态全部交给 [FeedFragment] + [HistoryFeedSource]；搜索由宿主
 * [FragmentHistoryTabs] 通过 activity-scope [HistorySearchSharedViewModel] 下发，query
 * 变化触发 feed refresh（source 读取当前 query 切数据源）。多选态住在 [HistorySelectionViewModel]，
 * 通过 [updateItems] 回灌到卡片的 isSelectionMode/isSelected（[syncSelection]，自带差异守卫防死循环）。
 * 删除走 [BrowseHistory.delete] + [FeedViewModel.removeItems]，就地摘条不整列重拉。
 */
@AndroidEntryPoint
class FragmentHistoryList : FeedFragment(ceui.pixiv.feeds.R.layout.fragment_feed), SelectableHistoryTab {

    @Inject lateinit var history: BrowseHistory

    @Inject lateinit var historySync: HistorySync
    private var historyViewport: HistoryViewport? = null
    private var syncedLocalSeq: Long? = null

    // 历史页主动刷新（下拉刷新、搜索切换、备份导入后重读）期望回到顶部查看最新历史（或新导入的条目），
    // 且回顶走 resetToTop 归零列状态，避免 DiffUtil 保留旧 anchor 把新首项塞到屏幕外。
    override val resetScrollOnRefresh: Boolean = true

    private val historyType: Int by lazy { arguments?.getInt(ARG_TYPE, 0) ?: 0 }
    private val searchVm: HistorySearchSharedViewModel by activityViewModels()
    private val selectionVm: HistorySelectionViewModel by viewModels()

    // 懒加载:三 tab 在同一 ViewPager(BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT),只在 tab 真正
    // 可见(首次 RESUMED)才拉,避免开页就并发三次网络请求。
    override val feedViewModel by feedViewModels(autoLoad = false) {
        HistoryFeedSource(historyType, searchVm, history, historySync)
    }

    /** 时间格式化器:renderer 复用,别每次 onBind 都 new SimpleDateFormat。按视图 Context 惰性初始化，不依赖 Fragment attach。 */
    private var cachedHistoryTimeFormat: SimpleDateFormat? = null

    internal fun formatHistoryTime(context: Context, time: Long): String {
        val format = cachedHistoryTimeFormat ?: SimpleDateFormat(
            context.getString(R.string.string_350),
            Locale.getDefault(),
        ).also { cachedHistoryTimeFormat = it }
        return format.format(time)
    }

    /**
     * 插画历史当前列宽（px），与标准瀑布流 IllustFeedFragment.illustColumnWidthPx 同源：
     * 取 LayoutManager 实时宽度与列数（列数随列表宽度自适应），首帧兜底屏宽。
     */
    internal val historyColumnWidthPx: Int
        get() {
            val listWidth = feedBinding.feedListView.layoutManager?.width?.takeIf { it > 0 }
                ?: resources.displayMetrics.widthPixels
            val spanCount = (feedBinding.feedListView.layoutManager as? StaggeredGridLayoutManager)
                ?.spanCount ?: Shaft.sSettings.lineCount
            return (listWidth / spanCount).coerceAtLeast(1)
        }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        listOf(historyIllustRenderer(), historyNovelRenderer())

    override fun onCreateLayoutManager(): RecyclerView.LayoutManager {
        // 插画历史跟随用户「每行几列」设置（与全仓插画瀑布流同源，见 IllustFeedFragment）——
        // 曾经这里硬编码成 2，是唯一一条自成一派、无视该设置的插画列表。小说历史是竖向单列卡。
        // 用 StaggeredManager 而不是裸 StaggeredGridLayoutManager：后者存在的理由就是吞掉
        // AOSP predictive-layout 在 fling + 插页同帧时的内部崩溃。
        if (historyType == TYPE_NOVEL) return StaggeredManager(1, RecyclerView.VERTICAL)
        return StaggeredManager.adaptive(requireContext(), Shaft.sSettings.lineCount)
    }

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
        // 插画历史的间距对齐全站其它插画瀑布流(IllustFeedFragment 同款 8dp SpacesItemDecoration:
        // 按 lineCount 分档给左/中/右不同的左右偏移,边缘 8dp、中缝 8dp)。原先是靠 cell_history_illust_v3
        // 自带的 5dp layout_margin 撑间距 —— 比全站标准窄一圈、几乎贴着屏幕边,且不跟 lineCount 走。
        // 小说历史是单列:SpacesItemDecoration 按 spanIndex 算左右偏移,单列会算出左 8dp/右 4dp 的
        // 偏心,故不挂,继续用 cell_history_novel_v3 自带的 margin。
        if (historyType != TYPE_NOVEL) {
            listView.addItemDecoration(SpacesItemDecoration(DensityUtil.dp2px(8.0f)))
        }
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
            historyType,
            onRestorePermission = { (parentFragment as? FragmentHistoryTabs)?.openHistoryDeviceDialog(it) },
            onEmailRecovery = { (parentFragment as? FragmentHistoryTabs)?.openHistoryDeviceDialog(it, openEmailRecovery = true) },
            readSyncedLocalSeq = { syncedLocalSeq },
            writeSyncedLocalSeq = { syncedLocalSeq = it },
        )

        // 选中态变化 → 回灌卡片
        selectionVm.selectionMode.observe(viewLifecycleOwner) { syncSelection() }
        selectionVm.selectedIds.observe(viewLifecycleOwner) { syncSelection() }
        // 追页后新卡以「非多选」态入列，跟随当前多选态回灌
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                feedViewModel.uiState.collect { syncSelection() }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                searchVm.scopes(history).collect { scope ->
                    val applied = searchVm.appliedScope(historyType) ?: return@collect
                    if (applied == scope) return@collect
                    selectionVm.setSelectionMode(false)
                    feedViewModel.invalidateScope(viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                }
            }
        }
        // 旋转等 view 重建时选择态可能还留着，但 host toolbar 已回普通态 → 复位。
        selectionVm.setSelectionMode(false)

        observeSnapshotRevision()
    }

    /** 本页插画卡上一次渲染时的 [SnapshotIndex.revision]，见 [observeSnapshotRevision]。 */
    private var lastSnapshotRevision = SnapshotIndex.revision

    /**
     * 订阅快照索引版本号，变了就直接刷新屏上插画卡的快照标记。
     *
     * 两件事都由它兜住：索引**刚扫完**（首屏那几张卡绑定时 Map 还是空的，标记晚一步出现），
     * 以及快照被**增删**（刚离线化完退回列表、管理页删掉某个快照）。和屏蔽名单同理，
     * 短列表 / 已在屏幕上的卡不会自己回收重绑，只能靠这条通知。
     *
     * 离屏卡下次绑定时读取新索引；小说卡没有快照标记。
     */
    private fun observeSnapshotRevision() {
        // 兜底预热：Shaft 启动时已经排过一次，这里只防「预热还没跑完就滑到首屏」。
        // ensureLoaded 幂等，扫描跑完自己 bump 版本号，下面的订阅收到就补绑。
        SnapshotIndex.ensureLoaded(requireContext().applicationContext)
        SnapshotIndex.revisionLive.observe(viewLifecycleOwner) { revision ->
            if (revision == lastSnapshotRevision) return@observe
            lastSnapshotRevision = revision
            val list = feedBinding.feedListView
            for (index in 0 until list.childCount) {
                val cell = list.getChildViewHolder(list.getChildAt(index)) as? FeedCell<*, *> ?: continue
                val binding = cell.binding as? CellHistoryIllustV3Binding ?: continue
                val item = cell.itemOrNull as? HistoryIllustFeedItem ?: continue
                renderHistorySnapshotButton(binding, item)
            }
        }
    }

    // ── 多选态回灌 feed（差异守卫防止 uiState.collect ↔ updateItems 死循环）─────────────
    private fun syncSelection() {
        if (view == null) return
        val mode = selectionVm.selectionMode.value == true
        val selected = selectionVm.selectedIds.value.orEmpty()
        val needsUpdate = feedViewModel.uiState.value.items.any { item ->
            when (item) {
                is HistoryIllustFeedItem ->
                    item.isSelectionMode != mode || item.isSelected != (item.entity.target in selected)
                is HistoryNovelFeedItem ->
                    item.isSelectionMode != mode || item.isSelected != (item.entity.target in selected)
                else -> false
            }
        }
        if (!needsUpdate) return
        feedViewModel.updateItems<HistoryIllustFeedItem> {
            it.copy(isSelectionMode = mode, isSelected = it.entity.target in selected)
        }
        feedViewModel.updateItems<HistoryNovelFeedItem> {
            it.copy(isSelectionMode = mode, isSelected = it.entity.target in selected)
        }
    }

    // ── renderer 回调（HistoryFeed.kt 里的扩展 renderer 调用）────────────────────────
    internal fun toggleHistorySelect(entity: HistoryRecord) = selectionVm.toggle(entity.target)

    internal fun openHistoryUser(uid: Long) {
        startActivity(
            Intent(requireContext(), UActivity::class.java).apply {
                putExtra(Params.USER_ID, uid)
            }
        )
    }

    /** 卡片上的快照标记 → 离线详情页；与瀑布流卡共用 [ceui.pixiv.snapshot.openSnapshotViewer]。 */
    internal fun openHistorySnapshot(entry: SnapshotIndex.Entry) {
        ceui.pixiv.snapshot.openSnapshotViewer(requireContext(), viewLifecycleOwner, entry)
    }

    internal fun openHistoryIllust(illust: Illust) {
        val all = loadedIllusts()
        if (all.isEmpty()) return
        val pageData = PageData(all)
        Container.get().addPageToMap(pageData)
        val index = all.indexOfFirst { it.id == illust.id && it.type == illust.type }.coerceAtLeast(0)
        startActivity(
            Intent(requireContext(), VActivity::class.java).apply {
                putExtra(Params.POSITION, index)
                putExtra(Params.PAGE_UUID, pageData.uuid)
            }
        )
    }

    internal fun confirmDeleteHistory(entity: HistoryRecord) {
        val act = activity ?: return
        WitDialog.MessageDialogBuilder(act)
            .setTitle(R.string.string_143)
            .setMessage(R.string.string_352)
            .addAction(R.string.string_142) { d, _ -> d.dismiss() }
            .addAction(0, R.string.string_141, WitDialogAction.ACTION_PROP_NEGATIVE) { d, _ ->
                d.dismiss()
                deleteHistory(listOf(entity))
            }
            .show()
    }

    private fun deleteHistory(entities: List<HistoryRecord>, onComplete: (Int) -> Unit = {}) {
        if (entities.isEmpty()) {
            onComplete(0)
            return
        }
        val ids = entities.map { it.target }.toSet()
        viewLifecycleOwner.lifecycleScope.launch {
            // 删除本体不随 view 生死：点完删除立刻退出页面会取消本协程，把逐条删除拦腰斩断，
            // 剩余条目本地/远端都没删、下次进来「复活」。NonCancellable 保证这一批删完；
            // 之后的列表更新才归 view 管，view 没了协程在此结束即可。
            withContext(NonCancellable) { history.delete(entities) }
            if (view == null) return@launch
            feedViewModel.removeItems { item ->
                (item as? HistoryIllustFeedItem)?.entity?.target in ids ||
                    (item as? HistoryNovelFeedItem)?.entity?.target in ids
            }
            onComplete(ids.size)
        }
    }

    // ── 当前已加载数据快照 ──────────────────────────────────────────────────────
    private fun loadedEntities(): List<HistoryRecord> =
        feedViewModel.uiState.value.items.mapNotNull { item ->
            when (item) {
                is HistoryIllustFeedItem -> item.entity
                is HistoryNovelFeedItem -> item.entity
                else -> null
            }
        }

    private fun loadedIllusts(): List<Illust> =
        feedViewModel.uiState.value.items.filterIsInstance<HistoryIllustFeedItem>()
            .filterNot { it.isPlaceholder }.map { it.illust }

    /** host 一键清空/导入备份/同意云同步后调一下，让本 tab 重新拉数据源并回顶。 */
    fun reloadFromDao() {
        if (view == null) return
        feedViewModel.refresh()
    }

    // ── SelectableHistoryTab：多选删除，具体状态在 [selectionVm] ──────────────────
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
    override fun deleteSelected(onComplete: (Int) -> Unit) {
        val selected = selectionVm.selectedIds.value.orEmpty()
        val targets = loadedEntities().filter { it.target in selected }
        deleteHistory(targets) { deleted ->
            selectionVm.setSelectionMode(false)
            onComplete(deleted)
        }
    }

    companion object {
        private const val ARG_TYPE = "history_type"
        private const val STATE_SYNCED_LOCAL_SEQ = "history_synced_local_seq"
        private const val TYPE_NOVEL = 1

        fun newInstance(type: Int): FragmentHistoryList = FragmentHistoryList().apply {
            arguments = Bundle().apply { putInt(ARG_TYPE, type) }
        }
    }
}
