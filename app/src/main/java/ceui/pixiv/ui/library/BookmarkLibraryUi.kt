package ceui.pixiv.ui.library

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.view.MenuItem
import androidx.core.graphics.ColorUtils
import ceui.lisa.utils.Common
import ceui.pixiv.actionqueue.QueueState
import ceui.pixiv.actions.PixivActionQueue
import ceui.pixiv.actions.PixivActions
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.databinding.FragmentBookmarkLibraryBinding
import ceui.lisa.utils.DensityUtil
import ceui.lisa.utils.Params
import ceui.pixiv.db.mirror.BookmarkMirrorService
import ceui.pixiv.db.mirror.BookmarkMirrorStateEntity
import ceui.pixiv.db.mirror.BookmarkShelf
import ceui.pixiv.db.mirror.BookmarkShelfStats
import ceui.pixiv.db.mirror.BookmarkSort
import ceui.pixiv.db.folder.FolderItemKey
import ceui.pixiv.db.folder.FolderItemSnapshot
import ceui.pixiv.db.folder.UserFolderRepository
import ceui.pixiv.db.mirror.BooleanQueryError
import ceui.pixiv.db.mirror.BooleanQueryParser
import ceui.pixiv.db.mirror.BooleanQueryResult
import ceui.pixiv.db.mirror.DownloadFilter
import ceui.pixiv.db.mirror.FollowingFolderFilter
import ceui.pixiv.db.mirror.FollowingSearchScope
import ceui.pixiv.ui.folder.FolderNavigation
import ceui.pixiv.ui.folder.showItemFolderPickerSheet
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.db.mirror.MirrorPhase
import ceui.pixiv.db.mirror.MirrorRestrict
import ceui.pixiv.session.SessionManager
import ceui.pixiv.db.mirror.ValidityFilter
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.FeedViewModel
import ceui.pixiv.feeds.LoadState
import ceui.pixiv.snapshot.saveFollowingSnapshotFromMenu
import ceui.pixiv.ui.common.downloadedMarkerStoreOrNull
import ceui.pixiv.utils.NetworkStateManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale

/**
 * 本地库页面的全部接线，插画收藏、小说收藏、关注三个版本**共用同一份**。
 *
 * 为什么单独成一个类而不是放进某个基类：插画列表继承 [ceui.pixiv.ui.common.IllustFeedFragment]、
 * 小说列表继承 [ceui.pixiv.ui.common.NovelFeedFragment]、关注列表继承
 * [ceui.pixiv.ui.common.UserFeedFragment]（三套完全不同的卡片、点击语义、骨架图和
 * LayoutManager），Kotlin 又没有多继承。要么把这三百多行复制三份、从此各自漂移，
 * 要么抽成一个只依赖「binding + 列表 VM + feed VM」的普通类 —— 后者显然更划算：
 * 页面之间的逻辑差异只有「一行 payload 解析成哪种卡」这一处，其余只是文案与可选项，
 * 集中在 [LibraryProfile]。
 *
 * 生命周期跟着 **view** 走：宿主在 onViewCreated 建、onDestroyView 调 [destroy]。
 * 所有可变的视图态（chip 引用、状态快照、待重置代号）都收在这里，宿主自己不留。
 */
internal class BookmarkLibraryUi(
    private val fragment: Fragment,
    private val binding: FragmentBookmarkLibraryBinding,
    private val listView: RecyclerView,
    private val viewModel: BookmarkLibraryViewModel,
    private val feedViewModel: FeedViewModel<String>,
    private val contentType: MirrorContentType,
    /** 当前列表上有多少条目。判断「屏幕上这份是不是已经过期」要用，见 [refreshIfStale]。 */
    private val itemCount: () -> Int,
    private val bookmarkMirror: BookmarkMirrorService? = null,
    private val pixivActionQueue: PixivActionQueue? = null,
    private val networkStateManager: NetworkStateManager? = null,
    private val folderRepository: UserFolderRepository? = null,
    private val onFolderFilterChipClick: (() -> Unit)? = null,
    private val folderFilterChipLabel: ((FollowingFolderFilter?) -> String)? = null,
) {

    private var sortChip: TextView? = null
    private var folderChip: TextView? = null
    private var fileTagChip: TextView? = null
    private var reverseChip: TextView? = null
    private var randomChip: TextView? = null
    private var filterChip: TextView? = null
    private var invalidChip: TextView? = null
    private var clearChip: TextView? = null
    private var downloadChip: TextView? = null
    private var syncingChip: TextView? = null
    private var searchScopeGroup: LibraryFilterViews.ChoiceGroup? = null

    private var pendingSearch: Runnable? = null
    private var destroyed = false

    /**
     * 触发换条件时列表所处的「代号」。等到提交上来的代号**变了**（= 新一代真的落地了）
     * 才把列表拨回顶部，见 [applyFilterChange] / [onListCommitted]。
     */
    private var resetAfterGeneration: Int? = null

    /**
     * 上一次已同步上屏的统计快照，用来认出库内变动（行数增减或首尾序号变化）。
     *
     * 它是**当前这个书架**的快照，所以换书架时必须清空（见 [switchShelf]）。
     */
    private var lastKnownStats: BookmarkShelfStats? = null

    /** 上一次已同步上屏的增量剔除版本号；只有增量维护真正删减数据才会自增。 */
    private var lastKnownPruneVersion: Long = 0L
    /** 用户在列表下方浏览期间发生的变动暂存标记；等回顶时无缝上屏。 */
    private var hasPendingStaleWhileScrolled = false

    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            if (hasPendingStaleWhileScrolled && !recyclerView.canScrollVertically(-1)) {
                hasPendingStaleWhileScrolled = false
                refreshIfStale()
            }
        }
    }

    /** 最近一次拿到的全部书架状态；切书架时按当前 shelfKey 重新挑一条出来。 */
    private var latestStates: List<BookmarkMirrorStateEntity> = emptyList()

    private enum class CleanupPhase {
        IDLE,
        ENQUEUING,
        RUNNING_HERE,
        OBSERVING_EXTERNAL,
    }

    /** 主写操作队列最近一次状态；驱动失效清理横幅的实时队列进度。 */
    private var latestQueueState: QueueState = QueueState.Idle

    /** 正在从本地库捞待清理的 targetId，防连点弹出多个确认框。 */
    private var cleanupFetchingIds = false

    /** 本页失效清理横幅的状态机：区分未发起、入队中、本页发起运行中与外部/重进观察。 */
    private var cleanupPhase: CleanupPhase = CleanupPhase.IDLE

    /** 批量清理二次确认弹窗；视图销毁时一并关闭，避免窗口泄漏或退页后回调撞 requireContext()。 */
    private var cleanupDialog: WitDialog? = null

    private val context get() = fragment.requireContext()

    private val profile = LibraryProfile.of(contentType)

    private fun isShelfComplete(): Boolean = viewModel.mirrorState.value?.isFirstSyncDone == true

    // ─────────────────────────── 装配 ───────────────────────────

    fun install() {
        setUpToolbar()
        setUpMenu()
        setUpShelfSwitch()
        setUpSearch()
        setUpChips()
        setUpCleanupBanner()
        observeState()

        setUpPullToRefresh()
        listView.addOnScrollListener(scrollListener)

        // 打开收藏库本身就是一次「用户在看这个书架」的信号：让引擎马上补一次增量，
        // 而不是等下一个例行窗口。补的过程静默，页面照常用本地数据。
        bookmarkMirror?.ensureShelf(viewModel.shelf, reason = "打开收藏库")
    }

    /**
     * 页面重新回到前台。**必须在 onResume 上再对一次**，不能只在 onViewCreated：
     * 「在网页端收藏几张 → 切回 app 看看」是最典型的动作，而那个来回根本不会销毁本页的
     * view —— 只挂在 install 上的话，回来看到的还是走之前那份，用户的结论就是
     * 「网页端收藏的东西 app 里看不到」。
     */
    fun onResumed() {
        if (destroyed) return
        bookmarkMirror?.ensureShelf(viewModel.shelf, reason = "回到收藏库")
        viewModel.refreshFollowingCoverage()
        if (hasPendingStaleWhileScrolled && !listView.canScrollVertically(-1)) {
            hasPendingStaleWhileScrolled = false
            refreshIfStale()
        }
    }

    /**
     * 下拉刷新 = **去服务端对一次表头** + 重查本地。
     *
     * 框架默认只做后者（`feedViewModel.refresh()`），对本页来说等于什么都没做：本地源
     * 读的就是镜像表，镜像不动，再查一百次也还是同一批。而「下拉刷新」恰恰是用户想说
     * 「我在别处收藏了东西，去看看」时唯一会做的动作 —— 它必须真的去同步，否则这套
     * 镜像对「网页端/别的设备上的收藏」就是个死胡同。
     *
     * 同步是异步的（受全局限速，约 10 秒两页），所以下拉的转圈会先随本地重查停下；
     * 新收藏落库后由 [refreshIfStale] 接手上屏。
     */
    private fun setUpPullToRefresh() {
        val refreshLayout = binding.feedRoot.feedRefreshLayout
        // 顶栏收起时先把下拉交给 AppBarLayout 展开，否则列表已在顶部时会抢先触发刷新。
        refreshLayout.setOnChildScrollUpCallback { _, _ ->
            binding.appBar.top < 0 || listView.canScrollVertically(-1)
        }
        refreshLayout.setOnRefreshListener {
            val mirror = bookmarkMirror
            mirror?.syncNow(viewModel.shelf, reason = "下拉刷新")
            if (viewModel.allFollowingShelves) {
                val privateShelf = BookmarkShelf(
                    viewModel.shelf.ownerUid,
                    MirrorContentType.USER,
                    MirrorRestrict.PRIVATE,
                )
                if (latestStates.any { it.shelfKey == privateShelf.key }) {
                    mirror?.syncNow(privateShelf, reason = "下拉刷新")
                }
            }
            feedViewModel.refresh()
        }
    }

    fun destroy() {
        destroyed = true
        cleanupDialog?.dismiss()
        cleanupDialog = null
        listView.removeOnScrollListener(scrollListener)
        pendingSearch?.let { binding.searchInput.removeCallbacks(it) }
        pendingSearch = null
        sortChip = null
        folderChip = null
        fileTagChip = null
        reverseChip = null
        randomChip = null
        filterChip = null
        invalidChip = null
        clearChip = null
        downloadChip = null
        syncingChip = null
        searchScopeGroup = null
    }

    // ─────────────────────────── 对外 ───────────────────────────

    /**
     * 换筛选 / 排序 / 书架之后重新出列表。
     *
     * **不能用 `FeedFragment.forceRefresh()`**：它先 `smoothScrollToPosition(0)` 再刷新，
     * 而平滑滚动带动画、结束时机跟新一代数据落地是两回事；更要紧的是框架只在「新旧两代
     * 真的会撕」时才顺带清 LayoutManager 的跨代残留，走 DiffUtil 那条分支就不清。而本页
     * 每次换条件都是整代替换，上一代留在 SGLM 里的 span 偏移会让新一代首屏**左列顶部空出
     * 一大块**（真机截图复现过）。所以这里记下当前代号，等新一代真正提交完再确定性地复位。
     */
    fun applyFilterChange() {
        resetAfterGeneration = feedViewModel.uiState.value.refreshGeneration
        feedViewModel.refresh()
    }

    fun onListCommitted(state: FeedUiState) {
        resumeGrowingTail()
        // 认代号而不是认一个布尔标记：onListCommitted 每次提交都会来，**包括往下滑追加的页**。
        // 用布尔的话，只要有一次「置了标记但那一代刷新没提交上来」（连续快切时前一次 refresh
        // 会被后一次 cancel），残留的 true 就会被下一次追加页消费掉 —— 用户正滑到一半，
        // 列表突然被拨回顶部。代号变了才动手，追加页的代号不变，绝不会误伤。
        val target = resetAfterGeneration ?: return
        if (state.refreshGeneration == target) return
        resetAfterGeneration = null
        // 空的一代没有顶可回，而且**不能**碰 SGLM：空列表上留下的滚动目标会让它早退、不清各列
        // 的行缓存，下一代数据进来时一张卡都排不出（切到空的悄悄收藏再切回公开就是一片空白）。
        if (state.items.isEmpty()) return
        when (val manager = listView.layoutManager) {
            is StaggeredGridLayoutManager -> {
                // invalidateSpanAssignments 能清掉上一代「位置 → 列」的分配；scrollToPositionWithOffset(0,0)
                // 把偏移也定死，否则会拿旧 anchor 凑一个偏移出来，刷完停在「顶部偏下」。
                // 注意它清不掉各列自己的行缓存（Span.mCachedStart / mCachedEnd），那个要靠下面的抖动重建。
                val animator = listView.itemAnimator
                listView.itemAnimator = null
                manager.invalidateSpanAssignments()
                // 换条件时列表常常停在中间：回顶那一刻位置 0 还在屏上、且已滑出顶部，SGLM 会把
                // paddingTop - getDecoratedStart(item0)（正数）当锚点偏移写进各列的参考行，某一列
                // 于是拿到正的起排 y（下一代数据进来时那一列顶部空出一块）。只有这种情形才需要重建
                // 列状态；列表本来就在顶部时偏移是 0，位置 0 已回收时走 mInvalidateOffsets 干净分支，
                // 都不用。重建手段：setSpanCount 是唯一会 new Span[] 的公开口，抖一次列数即可。
                val firstVisible = manager.findViewByPosition(0)
                // 竖向 SGLM 里 getDecoratedStart(item0) 等于 getDecoratedTop(item0) - topMargin
                //（getDecoratedStart 是 OrientationHelper 的方法，LayoutManager 上没有）。
                val firstStart = firstVisible?.let {
                    manager.getDecoratedTop(it) -
                        ((it.layoutParams as? RecyclerView.LayoutParams)?.topMargin ?: 0)
                }
                if (firstStart != null && firstStart < listView.paddingTop) {
                    val spanCount = manager.spanCount
                    manager.setSpanCount(spanCount + 1)
                    manager.setSpanCount(spanCount)
                }
                manager.scrollToPositionWithOffset(0, 0)
                if (animator != null) {
                    listView.post { listView.itemAnimator = animator }
                }
            }
            is LinearLayoutManager -> manager.scrollToPositionWithOffset(0, 0)
            else -> manager?.scrollToPosition(0)
        }
    }

    /**
     * 空态要分清三种「空」，不然用户没法知道该等还是该改条件：
     * 条件筛没了 / 镜像还没补到这个书架 / 是真的一件都没收藏。
     */
    fun emptyStateText(): CharSequence = when {
        viewModel.filter.value.hasAnyCondition -> context.getString(profile.emptyFiltered)
        !isShelfComplete() -> context.getString(R.string.bookmark_library_empty_syncing)
        else -> context.getString(profile.empty)
    }

    // ─────────────────────────── 接线 ───────────────────────────

    /** 顶部 inset 由根布局承担；这里处理返回键和列表底部安全区。 */
    private fun setUpToolbar() {
        binding.toolbar.setNavigationOnClickListener { fragment.requireActivity().finish() }
        ViewCompat.setOnApplyWindowInsetsListener(binding.coordinator) { _, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            listView.updatePadding(bottom = insets.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun setUpMenu() {
        binding.toolbar.menu.clear()
        val onBar = ceui.pixiv.ui.common.ToolbarThemeColors.foreground(context)

        val folderItem = binding.toolbar.menu.add(0, MENU_FOLDERS, 90, R.string.folders_title)
        folderItem.setIcon(R.drawable.ic_v3_folder_24)
        folderItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        folderItem.icon = folderItem.icon?.mutate()?.also { it.setTint(onBar) }

        val moreItem = binding.toolbar.menu.add(0, R.id.action_more, 100, R.string.more_actions)
        moreItem.setIcon(ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert)
        moreItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        moreItem.icon = moreItem.icon?.mutate()?.also { it.setTint(onBar) }

        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_FOLDERS -> {
                    FolderNavigation.openFolders(context)
                    true
                }
                R.id.action_more -> {
                    val anchor = binding.toolbar.findViewById<View>(R.id.action_more) ?: binding.toolbar
                    showLibraryMoreMenu(anchor)
                    true
                }
                else -> false
            }
        }
    }

    private fun showLibraryMoreMenu(anchor: View) {
        val barBg = ceui.pixiv.ui.common.ToolbarThemeColors.background(context)
        WitLiquidGlassMenu.show(anchor) {
            borderless = true
            startPlatterColor = barBg
            anchorIconRes = ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert
            item(context.getString(R.string.folders_title), R.drawable.ic_v3_folder_24) {
                FolderNavigation.openFolders(context)
            }
            activeBookmarkTagForFiling()?.let { activeTag ->
                item(
                    context.getString(R.string.folders_file_tag_menu, activeTag.displayName),
                    R.drawable.ic_v3_folder_add_24,
                ) {
                    openFileActiveBookmarkTagSheet(activeTag)
                }
            }
            item(context.getString(profile.openClassic), R.drawable.ic_history_black_24dp) {
                openClassicCollection()
            }
            item(context.getString(R.string.bookmark_library_rebuild), R.drawable.ic_fix_black_24dp) {
                rebuildMirror()
            }
            if (isShelfComplete()) {
                item(context.getString(profile.cleanupMenu), R.drawable.ic_delete_black_24dp) {
                    focusInvalidForCleanup()
                }
            }
            if (contentType == MirrorContentType.ILLUST && ceui.pixiv.ui.artlist.ArtlistNavigation.isAvailable()) {
                item(context.getString(R.string.artlist_mine_title), R.drawable.ic_collections_black_24dp) {
                    ceui.pixiv.ui.artlist.ArtlistNavigation.mine(context)
                }
            }
            if (contentType == MirrorContentType.USER) {
                item(context.getString(R.string.snapshot_following_save), R.drawable.ic_snapshot_24) {
                    saveFollowingSnapshotFromMenu(fragment, viewModel.shelf.ownerUid, bookmarkMirror)
                }
                item(context.getString(R.string.following_export_menu), R.drawable.ic_v3_export_24) {
                    FollowingExportSheet.show(fragment, viewModel)
                }
            }
        }
    }

    /**
     * 打开原始的双 tab 收藏 / 关注页。带 [Params.FLAG] 标记，那边据此**不再**把入口重定向回本页，
     * 否则用户从本页点进去会被立刻弹回来，两个页面互相踢皮球。
     */
    private fun openClassicCollection() {
        fragment.startActivity(
            Intent(context, TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, profile.classicRoute.key)
                putExtra(Params.FLAG, true)
            }
        )
    }

    private fun rebuildMirror() {
        val shelf = viewModel.shelf
        Timber.tag(TAG).i("用户手动重建镜像 %s", shelf.label)
        bookmarkMirror?.rebuildShelf(shelf)
        // **刻意不在这里刷新**：清空发生在 rebuildShelf 自己的协程里，这里立刻刷只会
        // 读到清空前的数据（真机复现过：清空 2 行之后 2ms，那次查询读到的还是 2 行）。
        // 交给 [refreshIfStale] —— 清空落库后统计中的行数会掉到 0，它自然会把屏幕对齐，
        // 回填补进来之后再对齐一次。少一次抢跑的刷新，也就少一个需要兜的时序。
    }

    /**
     * 公开 / 悄悄收藏切换。点「悄悄收藏」本身就是一次明确的用户意图，所以顺带把那个书架
     * 注册进镜像（`trackBookmarkShelfVisit` 同款的隐私边界：没主动看过就不会去拉）。
     */
    private fun setUpShelfSwitch() {
        if (contentType == MirrorContentType.USER) {
            binding.shelfAll.visibility = View.VISIBLE
            binding.shelfAll.setText(R.string.following_shelf_all)
            binding.shelfPublic.setText(R.string.following_shelf_public)
            binding.shelfPrivate.setText(R.string.following_shelf_private)
            val compactMinW = DensityUtil.dp2px(68f)
            val compactPadH = DensityUtil.dp2px(12f)
            val padV = DensityUtil.dp2px(7f)
            listOf(binding.shelfAll, binding.shelfPublic, binding.shelfPrivate).forEach { tab ->
                // android:minWidth 同时写了 View 与 TextView 两份最小宽度，只改 TextView 那份不生效
                tab.minimumWidth = compactMinW
                tab.minWidth = compactMinW
                tab.setPadding(compactPadH, padV, compactPadH, padV)
            }
            binding.shelfAll.setOnClickListener { switchToAllFollowing() }
        } else {
            binding.shelfAll.visibility = View.GONE
            binding.shelfPublic.setText(profile.publicShelf)
            binding.shelfPrivate.setText(profile.privateShelf)
        }
        binding.shelfPublic.setOnClickListener { switchShelf(MirrorRestrict.PUBLIC) }
        binding.shelfPrivate.setOnClickListener { switchShelf(MirrorRestrict.PRIVATE) }
        renderShelfSwitch()
    }

    private fun switchShelf(restrict: MirrorRestrict) {
        val current = viewModel.shelf
        if (!viewModel.allFollowingShelves && current.restrict == restrict) return
        val next = current.copy(restrict = restrict)
        if (!viewModel.switchShelf(next)) return
        val mirror = bookmarkMirror
        if (mirror != null) {
            viewModel.updateReconcilePruneVersion(mirror.getReconcilePruneVersion(next.key))
        }
        lastKnownStats = null
        lastKnownPruneVersion = 0L
        hasPendingStaleWhileScrolled = false
        binding.searchInput.setText("")
        binding.searchSyntaxError.visibility = View.GONE
        mirror?.ensureShelf(next, reason = "收藏库切换到${next.restrict.apiValue}")
        renderShelfSwitch()
        applyMirrorState(refresh = false)
        applyFilterChange()
    }

    /**
     * 关注库「全部（公开 + 悄悄）」全局检索（#1418）。
     * 只联合查询本地镜像中已有的数据；绝不静默注册未曾打开过的悄悄书架，也不发起批量接口。
     */
    private fun switchToAllFollowing() {
        if (contentType != MirrorContentType.USER) return
        val uid = viewModel.shelf.ownerUid
        val publicShelf = BookmarkShelf(uid, MirrorContentType.USER, MirrorRestrict.PUBLIC)
        val privateShelf = BookmarkShelf(uid, MirrorContentType.USER, MirrorRestrict.PRIVATE)
        if (!viewModel.switchToAllFollowingShelves(publicShelf, listOf(privateShelf.key))) return
        val mirror = bookmarkMirror
        if (mirror != null) {
            viewModel.updateReconcilePruneVersion(
                mirror.getReconcilePruneVersion(publicShelf.key) +
                    mirror.getReconcilePruneVersion(privateShelf.key),
            )
        }
        lastKnownStats = null
        lastKnownPruneVersion = 0L
        hasPendingStaleWhileScrolled = false
        binding.searchInput.setText("")
        binding.searchSyntaxError.visibility = View.GONE
        mirror?.ensureShelf(publicShelf, reason = "关注库切换到全部")
        renderShelfSwitch()
        applyMirrorState(refresh = false)
        applyFilterChange()
    }

    private fun renderShelfSwitch() {
        val allMode = contentType == MirrorContentType.USER && viewModel.allFollowingShelves
        val isPublic = !allMode && viewModel.shelf.restrict == MirrorRestrict.PUBLIC
        val isPrivate = !allMode && viewModel.shelf.restrict == MirrorRestrict.PRIVATE
        binding.shelfAll.isSelected = allMode
        binding.shelfPublic.isSelected = isPublic
        binding.shelfPrivate.isSelected = isPrivate
    }

    private fun setUpSearch() {
        val input = binding.searchInput
        updateSearchHint()
        input.setText(viewModel.filter.value.keyword)
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val keyword = s?.toString().orEmpty()
                pendingSearch?.let { input.removeCallbacks(it) }
                pendingSearch = null
                if (!isShelfComplete()) return
                val task = Runnable {
                    pendingSearch = null
                    if (destroyed || !isShelfComplete()) return@Runnable
                    when (val parsed = BooleanQueryParser.parse(keyword)) {
                        is BooleanQueryResult.Invalid -> {
                            binding.searchSyntaxError.visibility = View.VISIBLE
                            binding.searchSyntaxError.text = syntaxErrorText(parsed.error)
                        }
                        BooleanQueryResult.Empty, is BooleanQueryResult.Parsed -> {
                            binding.searchSyntaxError.visibility = View.GONE
                            if (viewModel.updateFilter { it.copy(keyword = keyword) }) applyFilterChange()
                        }
                    }
                }
                pendingSearch = task
                input.postDelayed(task, SEARCH_DEBOUNCE_MS)
            }
        })
        if (contentType == MirrorContentType.USER) {
            setUpFollowingSearchScope()
        } else {
            binding.searchScopeRow.visibility = View.GONE
        }
    }

    private fun setUpFollowingSearchScope() {
        val container = binding.searchScopeRow
        container.removeAllViews()
        val scopes = listOf(
            FollowingSearchScope.ALL to context.getString(R.string.following_search_scope_all),
            FollowingSearchScope.TAG to context.getString(R.string.following_search_scope_tag),
            FollowingSearchScope.BIO to context.getString(R.string.following_search_scope_bio),
        )
        val group = LibraryFilterViews(context).connectedGroup(scopes.map { it.second }) { index ->
            val target = scopes[index].first
            if (viewModel.updateFilter { it.copy(followingSearchScope = target) }) {
                updateSearchHint()
                if (viewModel.filter.value.keyword.isNotBlank()) {
                    applyFilterChange()
                }
            }
        }
        searchScopeGroup = group
        container.addView(
            group.view,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        renderFollowingSearchScope()
    }

    private fun renderFollowingSearchScope() {
        if (contentType != MirrorContentType.USER) return
        val complete = isShelfComplete()
        binding.searchScopeRow.visibility = if (complete) View.VISIBLE else View.GONE
        val current = viewModel.filter.value.followingSearchScope
        val index = when (current) {
            FollowingSearchScope.ALL -> 0
            FollowingSearchScope.TAG -> 1
            FollowingSearchScope.BIO -> 2
        }
        searchScopeGroup?.select(index)
        updateSearchHint()
    }

    private fun updateSearchHint() {
        val hintRes = if (contentType == MirrorContentType.USER) {
            when (viewModel.filter.value.followingSearchScope) {
                FollowingSearchScope.ALL -> R.string.following_library_search_hint_all
                FollowingSearchScope.TAG -> R.string.following_library_search_hint_tag
                FollowingSearchScope.BIO -> R.string.following_library_search_hint_bio
            }
        } else {
            profile.searchHint
        }
        binding.searchInput.setHint(hintRes)
    }

    private fun syntaxErrorText(error: BooleanQueryError): String = when (error) {
        BooleanQueryError.UNMATCHED_PAREN -> context.getString(R.string.library_query_error_paren)
        BooleanQueryError.UNEXPECTED_OPERATOR -> context.getString(R.string.library_query_error_operator)
        BooleanQueryError.EMPTY_GROUP -> context.getString(R.string.library_query_error_empty_group)
        BooleanQueryError.TOO_MANY_TERMS -> context.getString(R.string.library_query_error_too_many_terms, BooleanQueryParser.MAX_TERMS)
    }

    private fun setUpChips() {
        val row = binding.chipRow
        row.removeAllViews()

        sortChip = addChip(row, "") { BookmarkFilterSheet.show(fragment) }
        if (contentType == MirrorContentType.USER && onFolderFilterChipClick != null) {
            folderChip = addChip(row, context.getString(R.string.folders_following_chip_label)) {
                onFolderFilterChipClick.invoke()
            }
        }
        // 倒序是本页存在的直接理由（#1323），必须是一键，不能埋进面板
        reverseChip = addChip(row, context.getString(R.string.bookmark_chip_oldest_first)) {
            val next = if (viewModel.filter.value.sort == BookmarkSort.BOOKMARK_OLDEST) {
                BookmarkSort.BOOKMARK_NEWEST
            } else {
                BookmarkSort.BOOKMARK_OLDEST
            }
            if (viewModel.updateFilter { it.copy(sort = next) }) applyFilterChange()
        }
        randomChip = addChip(row, context.getString(R.string.bookmark_chip_random)) {
            // 已经在随机态时再点 = 重新洗牌，所以种子每次都换
            val alreadyRandom = viewModel.filter.value.sort.isRandom
            val changed = viewModel.updateFilter {
                if (alreadyRandom) {
                    it.copy(randomSeed = System.currentTimeMillis())
                } else {
                    it.copy(sort = BookmarkSort.RANDOM, randomSeed = System.currentTimeMillis())
                }
            }
            if (changed) applyFilterChange()
        }
        filterChip = addChip(row, context.getString(R.string.bookmark_chip_filter)) {
            BookmarkFilterSheet.show(fragment)
        }
        if (contentType != MirrorContentType.USER && folderRepository != null) {
            fileTagChip = addChip(row, context.getString(R.string.folders_add_to_folder)) {
                activeBookmarkTagForFiling()?.let { openFileActiveBookmarkTagSheet(it) }
            }.apply {
                visibility = View.GONE
            }
        }
        invalidChip = addChip(row, context.getString(profile.invalidChip)) {
            val next = if (viewModel.filter.value.validity == ValidityFilter.INVALID_ONLY) {
                ValidityFilter.ANY
            } else {
                ValidityFilter.INVALID_ONLY
            }
            if (viewModel.updateFilter { it.copy(validity = next) }) applyFilterChange()
        }
        if (contentType == MirrorContentType.ILLUST) {
            downloadChip = addChip(row, "") {
                val next = when (viewModel.filter.value.download) {
                    DownloadFilter.ANY -> DownloadFilter.DOWNLOADED
                    DownloadFilter.DOWNLOADED -> DownloadFilter.PARTIAL
                    DownloadFilter.PARTIAL -> DownloadFilter.NOT_DOWNLOADED
                    DownloadFilter.NOT_DOWNLOADED -> DownloadFilter.ANY
                }
                if (viewModel.updateFilter { it.copy(download = next) }) applyFilterChange()
            }
        }
        clearChip = addChip(row, context.getString(R.string.bookmark_chip_clear)) {
            binding.searchInput.setText("")
            binding.searchSyntaxError.visibility = View.GONE
            if (viewModel.clearConditions()) applyFilterChange()
        }
        syncingChip = addChip(row, context.getString(R.string.bookmark_chip_syncing)) {}.apply {
            isClickable = false
            isFocusable = false
        }
        renderChips()
    }

    private fun addChip(row: ViewGroup, text: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            this.text = text
            textSize = 13f
            setTextColor(context.resources.getColorStateList(R.color.bookmark_chip_text, null))
            setBackgroundResource(R.drawable.bg_bookmark_chip)
            updatePadding(
                left = DensityUtil.dp2px(14f), right = DensityUtil.dp2px(14f),
                top = DensityUtil.dp2px(7f), bottom = DensityUtil.dp2px(7f),
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { it.rightMargin = DensityUtil.dp2px(8f) }
            row.addView(this)
        }

    private fun renderChips() {
        val complete = isShelfComplete()
        binding.searchInput.isEnabled = complete
        syncingChip?.visibility = if (complete) View.GONE else View.VISIBLE
        listOfNotNull(sortChip, folderChip, reverseChip, randomChip, filterChip, invalidChip, downloadChip)
            .forEach { it.visibility = if (complete) View.VISIBLE else View.GONE }
        if (!complete) {
            fileTagChip?.visibility = View.GONE
            pendingSearch?.let { binding.searchInput.removeCallbacks(it) }
            pendingSearch = null
            binding.searchInput.setText("")
            binding.searchSyntaxError.visibility = View.GONE
            binding.searchInput.clearFocus()
            clearChip?.visibility = View.GONE
            renderFollowingSearchScope()
            return
        }
        renderFollowingSearchScope()
        val filter = viewModel.filter.value
        // 条件被别处清空了（筛选面板里的「清空」），搜索框要跟着空掉。
        // 只做「清空」这一个方向、且只在框里确实还有字时动手：绝不拿 filter 去覆盖用户
        // 正在敲的内容 —— 输入防抖期间 filter 根本不会发射，所以这里也不会和打字打架。
        val input = binding.searchInput
        if (filter.keyword.isEmpty() && input.text.isNotEmpty() &&
            pendingSearch == null && binding.searchSyntaxError.visibility != View.VISIBLE
        ) {
            input.setText("")
        }

        sortChip?.text = context.getString(profile.sortLabel(filter.sort))
        // 排序 chip 只在「不是默认排序」时点亮：默认态点亮一片，选中态就不再是信息了
        sortChip?.isActivated = filter.sort != BookmarkSort.BOOKMARK_NEWEST
        folderChip?.let { chip ->
            chip.text = folderFilterChipLabel?.invoke(filter.folderFilter)
                ?: context.getString(R.string.folders_following_chip_label)
            chip.isActivated = filter.folderFilter != null
        }
        reverseChip?.isActivated = filter.sort == BookmarkSort.BOOKMARK_OLDEST
        randomChip?.isActivated = filter.sort.isRandom

        val conditions = filter.activeConditionCount
        filterChip?.text = if (conditions > 0) {
            context.getString(R.string.bookmark_chip_filter_count, conditions)
        } else {
            context.getString(R.string.bookmark_chip_filter)
        }
        filterChip?.isActivated = conditions > 0
        invalidChip?.isActivated = filter.validity == ValidityFilter.INVALID_ONLY
        downloadChip?.apply {
            text = when (filter.download) {
                DownloadFilter.ANY -> context.getString(R.string.bookmark_chip_download_any)
                DownloadFilter.DOWNLOADED -> context.getString(R.string.bookmark_download_filter_downloaded)
                DownloadFilter.PARTIAL -> context.getString(R.string.illust_badge_partially_downloaded)
                DownloadFilter.NOT_DOWNLOADED -> context.getString(R.string.bookmark_download_filter_not_downloaded)
            }
            isActivated = filter.download != DownloadFilter.ANY
        }
        // 「清空」只在真有东西可清时出现：常驻一个永远灰着的按钮只是噪音
        clearChip?.visibility = if (filter.hasAnyCondition) View.VISIBLE else View.GONE

        // 插画/小说收藏库按单个标签筛选时，在筛选栏即时浮现「收入文件夹」胶囊（#1463）
        val activeTag = if (complete) activeBookmarkTagForFiling() else null
        fileTagChip?.apply {
            visibility = if (activeTag != null) View.VISIBLE else View.GONE
            isActivated = activeTag != null
        }
    }

    private data class ActiveBookmarkTagInfo(
        val displayName: String,
        val translatedName: String,
        val count: Int,
    )

    private fun activeBookmarkTagForFiling(): ActiveBookmarkTagInfo? {
        if (contentType == MirrorContentType.USER || folderRepository == null) return null
        if (SessionManager.loggedInUid <= 0L) return null
        val tags = viewModel.filter.value.tagNames
        if (tags.size != 1) return null
        val key = tags.first().trim()
        if (key.isEmpty()) return null
        val facet = viewModel.tagFacets.value.firstOrNull { it.tagName.equals(key, ignoreCase = true) }
        return ActiveBookmarkTagInfo(
            displayName = facet?.displayName?.takeIf { it.isNotBlank() } ?: key,
            translatedName = facet?.translatedName.orEmpty(),
            count = facet?.hitCount ?: (viewModel.resultCount.value ?: 0).coerceAtLeast(0),
        )
    }

    private fun openFileActiveBookmarkTagSheet(tag: ActiveBookmarkTagInfo) {
        val repo = folderRepository ?: return
        val workType = if (contentType == MirrorContentType.NOVEL) "novel" else "illust"
        val restrict = if (viewModel.shelf.restrict == MirrorRestrict.PRIVATE) "private" else "public"
        showItemFolderPickerSheet(
            context = context,
            lifecycleScope = fragment.viewLifecycleOwner.lifecycleScope,
            repository = repo,
            snapshot = FolderItemSnapshot.fromBookmarkTag(
                tagName = tag.displayName,
                workType = workType,
                restrict = restrict,
                count = tag.count,
                translatedName = tag.translatedName,
                source = FolderItemKey.BOOKMARK_TAG_SOURCE_MIRROR,
            ),
        )
    }

    /**
     * 失效条目批量清理横幅：右侧破坏性胶囊按 V3 规范用日夜 `v3_danger` 语义色（不跟随主色），
     * 可见 36dp + 上下各 6dp 透明沿补足 48dp 触控热区。
     */
    private fun setUpCleanupBanner() {
        val action = binding.cleanupAction
        val danger = context.color(R.color.v3_danger)
        val fill = ColorUtils.setAlphaComponent(danger, 0x24)
        val stroke = ColorUtils.setAlphaComponent(danger, 0x66)
        val insetY = context.dp(6)
        action.typeface = context.v3Font(600)
        action.setTextColor(danger)
        action.minHeight = context.dp(48)
        action.background = InsetDrawable(
            RippleDrawable(
                ColorStateList.valueOf(ColorUtils.setAlphaComponent(danger, 0x33)),
                shape(context.dpF(18f), fill, stroke, context.hairlinePx()),
                shape(context.dpF(18f), Color.WHITE),
            ),
            0, insetY, 0, insetY,
        )
        val padV = insetY + context.dp(6)
        action.setPadding(context.dp(14), padV, context.dp(14), padV)
        action.isClickable = true
        action.isFocusable = true
        action.pressScale()
        action.setOnClickListener { confirmCleanupInvalid() }
        renderCleanupBanner()
    }

    private fun isCleanupQueueBusy(): Boolean =
        cleanupPhase == CleanupPhase.ENQUEUING ||
            cleanupPhase == CleanupPhase.RUNNING_HERE ||
            pendingCountOf(latestQueueState) > 0

    /** 顶栏菜单入口：未切到「已失效」时先切过去让用户核对对象；已在「已失效」页则直接弹确认框。 */
    private fun focusInvalidForCleanup() {
        if (!isShelfComplete()) return
        if (viewModel.updateFilter { it.copy(validity = ValidityFilter.INVALID_ONLY) }) {
            applyFilterChange()
            return
        }
        renderCleanupBanner()
        if (isCleanupQueueBusy()) return
        if (viewModel.resultCount.value == 0) {
            Common.showToast(context.getString(R.string.library_cleanup_empty))
        } else {
            confirmCleanupInvalid()
        }
    }

    private fun onActionQueueState(state: QueueState) {
        latestQueueState = state
        val pending = pendingCountOf(state)
        val viewingInvalid = viewModel.filter.value.validity == ValidityFilter.INVALID_ONLY
        if (state !is QueueState.Idle) {
            when (cleanupPhase) {
                CleanupPhase.ENQUEUING -> cleanupPhase = CleanupPhase.RUNNING_HERE
                CleanupPhase.IDLE -> if (viewingInvalid && pending > 0) {
                    cleanupPhase = CleanupPhase.OBSERVING_EXTERNAL
                }
                CleanupPhase.RUNNING_HERE, CleanupPhase.OBSERVING_EXTERNAL -> Unit
            }
        } else {
            when (cleanupPhase) {
                CleanupPhase.RUNNING_HERE -> {
                    cleanupPhase = CleanupPhase.IDLE
                    if (viewingInvalid) applyFilterChange()
                    Common.showToast(context.getString(R.string.library_cleanup_done_toast))
                }
                CleanupPhase.OBSERVING_EXTERNAL -> {
                    cleanupPhase = CleanupPhase.IDLE
                    if (viewingInvalid) applyFilterChange()
                }
                CleanupPhase.IDLE, CleanupPhase.ENQUEUING -> Unit
            }
        }
        renderCleanupBanner()
    }

    private fun renderCleanupBanner() {
        if (destroyed) return
        val banner = binding.cleanupBanner
        val pending = pendingCountOf(latestQueueState)
        val viewingInvalid = viewModel.filter.value.validity == ValidityFilter.INVALID_ONLY
        val initiatedHere = cleanupPhase == CleanupPhase.ENQUEUING || cleanupPhase == CleanupPhase.RUNNING_HERE
        val showQueueProgress = initiatedHere || (viewingInvalid && pending > 0)
        if (showQueueProgress) {
            banner.visibility = View.VISIBLE
            binding.cleanupAction.visibility = View.GONE
            binding.cleanupSpinner.visibility = when (latestQueueState) {
                is QueueState.CoolingDown, is QueueState.Suspended -> View.GONE
                else -> View.VISIBLE
            }
            binding.cleanupTitle.text = when {
                pending > 0 -> context.getString(R.string.library_cleanup_queue_running, formatCount(pending))
                cleanupPhase == CleanupPhase.RUNNING_HERE -> context.getString(R.string.library_cleanup_done_toast)
                else -> context.getString(R.string.library_cleanup_queue_preparing)
            }
            binding.cleanupSubtitle.text = when (latestQueueState) {
                is QueueState.CoolingDown -> context.getString(R.string.library_cleanup_queue_cooling)
                is QueueState.Suspended -> context.getString(R.string.library_cleanup_queue_suspended)
                else -> context.getString(R.string.library_cleanup_queue_hint)
            }
            return
        }

        val count = viewModel.resultCount.value ?: 0
        if (isShelfComplete() && viewingInvalid && count > 0) {
            banner.visibility = View.VISIBLE
            binding.cleanupSpinner.visibility = View.GONE
            binding.cleanupTitle.text = context.getString(profile.cleanupReadyTitle, formatCount(count))
            binding.cleanupSubtitle.text = context.getString(R.string.library_cleanup_ready_subtitle)
            binding.cleanupAction.visibility = View.VISIBLE
            binding.cleanupAction.text = context.getString(profile.cleanupAction)
            binding.cleanupAction.isEnabled = !cleanupFetchingIds
        } else {
            banner.visibility = View.GONE
        }
    }

    private fun confirmCleanupInvalid() {
        if (destroyed || cleanupFetchingIds || isCleanupQueueBusy() || !isShelfComplete()) return
        val filter = viewModel.filter.value
        if (filter.validity != ValidityFilter.INVALID_ONLY) return
        cleanupFetchingIds = true
        binding.cleanupAction.isEnabled = false
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val ids = try {
                BookmarkLibraryRepo.targetIds(filter)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "读取待清理失效条目失败")
                emptyList()
            } finally {
                cleanupFetchingIds = false
                if (!destroyed) binding.cleanupAction.isEnabled = true
            }
            if (destroyed || isCleanupQueueBusy() || !isShelfComplete() || viewModel.filter.value != filter) {
                return@launch
            }
            if (ids.isEmpty()) {
                Common.showToast(context.getString(R.string.library_cleanup_empty))
                renderCleanupBanner()
                return@launch
            }
            val duration = formatCleanupDuration(PixivActions.estimatedQueueSeconds(ids.size))
            val dialog = WitDialog.MessageDialogBuilder(context)
                .setTitle(profile.cleanupConfirmTitle)
                .setMessage(context.getString(profile.cleanupConfirmMessage, formatCount(ids.size), duration))
                .addAction(R.string.cancel) { d, _ -> d.dismiss() }
                .addAction(0, R.string.bulk_bookmark_confirm_go, WitDialogAction.ACTION_PROP_NEGATIVE) { d, _ ->
                    d.dismiss()
                    if (destroyed || isCleanupQueueBusy() || !isShelfComplete() || viewModel.filter.value != filter) {
                        return@addAction
                    }
                    val enqueued = PixivActions.cleanupInvalidItems(contentType, ids)
                    if (enqueued == 0) {
                        Common.showToast(context.getString(R.string.library_cleanup_empty))
                        return@addAction
                    }
                    cleanupPhase = if (latestQueueState !is QueueState.Idle) {
                        CleanupPhase.RUNNING_HERE
                    } else {
                        CleanupPhase.ENQUEUING
                    }
                    renderCleanupBanner()
                    Common.showToast(context.getString(profile.cleanupEnqueuedToast, enqueued))
                }
                .create()
            dialog.setOnDismissListener {
                if (cleanupDialog === dialog) cleanupDialog = null
            }
            cleanupDialog?.dismiss()
            cleanupDialog = dialog
            dialog.show()
        }
    }

    private fun formatCleanupDuration(seconds: Int): String = if (seconds < 60) {
        context.getString(R.string.library_cleanup_duration_seconds, seconds)
    } else {
        context.getString(R.string.library_cleanup_duration_minutes, (seconds + 59) / 60)
    }

    private fun pendingCountOf(state: QueueState): Int = when (state) {
        is QueueState.Idle -> 0
        is QueueState.Working -> state.pending
        is QueueState.CoolingDown -> state.pending
        is QueueState.Suspended -> state.pending
    }

    private fun observeState() {
        val uid = viewModel.shelf.ownerUid
        val mirror = bookmarkMirror
        val actionQueue = pixivActionQueue
        val downloadStore = if (contentType == MirrorContentType.ILLUST) {
            fragment.requireContext().downloadedMarkerStoreOrNull()
        } else {
            null
        }
        downloadStore?.let { viewModel.trackDownloadRevision(it.revision.value) }
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            fragment.viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.filter.collectLatest {
                        renderChips()
                        renderCleanupBanner()
                    }
                }
                launch { viewModel.resultCount.collectLatest { renderCleanupBanner() } }
                if (downloadStore != null) {
                    launch {
                        downloadStore.observeRevision().collect { revision ->
                            if (viewModel.onDownloadRevision(downloadStore, revision)) {
                                feedViewModel.refresh()
                            }
                        }
                    }
                }
                if (actionQueue != null) {
                    launch {
                        try {
                            actionQueue.queueState.collectLatest { onActionQueueState(it) }
                        } finally {
                            if (cleanupPhase == CleanupPhase.ENQUEUING) {
                                cleanupPhase = CleanupPhase.RUNNING_HERE
                            }
                        }
                    }
                }
                // 行数变化可能发生在读页途中；加载结束后补判一次，避免最后一批永远不上屏。
                launch {
                    feedViewModel.uiState.collectLatest {
                        resumeGrowingTail()
                        if (it.refresh is LoadState.Idle) {
                            refreshIfStale()
                        }
                    }
                }
                launch {
                    // 进度条上的「已 N 件」跟着镜像行数走；顺带在这里判「屏幕上的内容是不是
                    // 已经过期」——等当前书架的统计查完再判断。观察首尾边界和行数，
                    // 取消旧收藏与回填恰好抵消时，总数不变也要唤醒续页。
                    viewModel.shelfStats.collectLatest {
                        renderSyncBanner()
                        refreshIfStale()
                    }
                }
                if (mirror != null) {
                    launch {
                        mirror.observeState(uid).collectLatest { states ->
                            latestStates = states
                            applyMirrorState()
                        }
                    }
                    launch {
                        // 按 owner 订阅：页面可以就地切书架，按 shelfKey 订的话每切一次都要重订
                        mirror.observeOwnerCount(uid).collectLatest {
                            viewModel.onMirrorChanged()
                            renderSyncBanner()
                        }
                    }
                    launch {
                        mirror.reconcilePruneVersions.collectLatest { versions ->
                            val version = viewModel.filter.value.allShelfKeys.sumOf { versions[it] ?: 0L }
                            if (version != viewModel.reconcilePruneVersion.value) {
                                viewModel.updateReconcilePruneVersion(version)
                                refreshIfStale()
                            }
                        }
                    }
                }
            }
        }
        // 掉网 / 恢复联网都要重画进度条：文案里「正在补齐 / 当前无网络」这两句的真假只取决于
        // 网络，而网络变化不会引起镜像表或状态表的任何写入 —— 不单独看着它，用户掉线后
        // 那句「正在后台补齐」会一直挂在那儿骗人，直到别的事件碰巧触发一次重绘。
        networkStateManager?.networkState
            ?.observe(fragment.viewLifecycleOwner) { renderSyncBanner() }
    }

    /**
     * 屏幕上这份列表和库里对不上了 → 自动重查一次。
     *
     * 判据刻意只是**两边条数的对账**，不掺「镜像同步到哪一步了」：
     *
     * - `库里被清空而屏幕上还有东西`：刚点了「重建本地镜像」—— `rebuildShelf` 是
     *   fire-and-forget 的，清空在它自己的协程里，页面这边只能靠计数掉到 0 认出来。
     *   **不能放宽成「库里 < 屏幕」**：取消收藏会即时删掉镜像行而卡片留在屏幕上（与原收藏页
     *   一致，只翻空那颗心），列表一旦已经全部加载完（几十条的小书架、或滑到了底），每取消一次
     *   都会被判成对不上，然后 [applyFilterChange] 把用户从列表深处拽回顶部。那几张卡片留着
     *   就是原收藏页的既有行为，不值得为它重排整个列表。
     * - `屏幕为空而库里有货`：本地源查到 0 行时返回的 `nextCursor` 是 null，feeds 框架据此
     *   判定「到底了」，从此不再问数据源要任何东西。所以镜像补进第一批之后，得有人推它一把。
     *
     * **不要**再拿 `isFirstSyncDone` 当条件（上一版就栽在这儿）：它恰好在最后一页落库的
     * 同一时刻翻成 true，于是「补齐中且空」这条判据在最需要它的那一瞬间失效 —— 回填明明
     * 完成了，页面却永远停在「正在补齐…」的空态上（真机复现）。条数对账没有这个时序缝隙。
     *
     * 只在两边真的对不上时动手，用户的滚动位置不会被无谓地拽回顶部。有筛选条件时一律不管：
     * 那种「空」是条件没筛到。
     */
    private fun refreshIfStale() {
        if (destroyed) return
        // 已经有一次刷新在路上（换书架 / 换筛选刚发出去的那次）：此刻屏幕上本来就是旧的，
        // 而且正在被修。拿这份必然过期的 shown 去和新库比，只会得出一个恒真的结论，然后
        // 再排一次多余的刷新——真机实测「切到更小的书架」每次都因此连查两遍。
        // 闸门判据用「刷新是否还在路上」而不是「resetAfterGeneration 是否非空」：
        // resetAfterGeneration 只在「代号变了」时由 onListCommitted 清掉，而 refresh **失败**
        // 时代号不会变、onListCommitted 也不会被调用，它就会永久非空 → 本方法从此早退 →
        // 页面失去唯一自动对齐入口，停在上次成功提交的那一代（切到私人时恰好是空页，
        // 导致永久空白，直到退出重进重建 VM）。判据改成 Loading 之后，刷新失败（refresh=Error）
        // 也会放行，库里行数一变又能自动重查一次。
        if (feedViewModel.uiState.value.refresh is LoadState.Loading) return
        if (viewModel.filter.value.hasAnyCondition) return
        val shown = itemCount()
        val stats = viewModel.shelfStats.value ?: return
        val stored = stats.total
        val previous = lastKnownStats
        val pruneVersion = viewModel.reconcilePruneVersion.value

        if (refreshNewHeadIfNeeded()) {
            lastKnownStats = stats
            lastKnownPruneVersion = pruneVersion
            hasPendingStaleWhileScrolled = false
            return
        }

        val clearedWhileShown = stored == 0 && shown > 0
        val consumed = viewModel.consumedRows
        val emptyButStored = shown == 0 && stored > 0 &&
            (consumed == null || consumed < stored ||
                feedViewModel.uiState.value.refresh is LoadState.Error)

        // 库内发生变动：
        // 1. 增长：条目增加或最新序号变大（本地或远端新增收藏，均应上屏/暂存）；
        // 2. 增量对账剔除：由增量工作（滑窗对账/重扫）下发的远端取消，才允许从屏上移除；
        //    用户在本地取消收藏仅减少行数，卡片原地保留，不得触发刷新或暂存。
        val isGrowth = previous != null && (
            stored > previous.total ||
                (stats.newestBookmarkSeq ?: 0L) > (previous.newestBookmarkSeq ?: 0L)
        )
        // 首次观察（含旋屏重建、切书架）只立基准：VM 里的版本号可能早已被上一份界面上过屏
        val isIncrementalPrune = previous != null && pruneVersion != lastKnownPruneVersion
        val statsChanged = isGrowth || isIncrementalPrune
        val atTop = !listView.canScrollVertically(-1)
        val complete = viewModel.mirrorState.value?.isFirstSyncDone == true

        // 尾部增长优先续接，不重排这一代：
        // - 回填期（未补齐）任何变动都按续尾处理 —— 回填期从不为表头/删除重查（见下面的 complete），
        //   若在这里要求「表头未变」，回填中途一次本地收藏/取消就会让基准再也对不上，之后每批回填都续不上尾；
        // - 补齐之后只认「行数增、表头不变」：最后一批回填常与完成态同时到达，用户停在列表下方时也得续上。
        val isPureTailGrowth = statsChanged && (
            !complete ||
                (stored > (previous?.total ?: 0) && stats.newestBookmarkSeq == previous?.newestBookmarkSeq)
            )
        if (isPureTailGrowth && feedViewModel.uiState.value.refresh is LoadState.Idle &&
            viewModel.growingTailCursor() != null) {
            resumeGrowingTail()
            lastKnownStats = stats
            lastKnownPruneVersion = pruneVersion
            return
        }

        // 整架清空（重建）不能暂存：清空落库的统计可能先于「未完成」的状态到达，此刻 complete 仍是旧的 true；
        // 等状态翻成未完成，下一批回填进来 stored 就不再是 0，这条判据再也认不出，旧卡片会挂到重建补齐为止。
        if (statsChanged && complete && !atTop && !clearedWhileShown) {
            // 用户正在下方浏览：暂存标记，回顶时再重查，绝不在浏览中途拽回顶部
            hasPendingStaleWhileScrolled = true
            return
        }

        val changedWhileAtTop = statsChanged && complete

        if (!clearedWhileShown && !emptyButStored && !changedWhileAtTop) {
            if (previous == null || !statsChanged) {
                // 本地取消收藏导致的行数减少（!statsChanged）：卡片留在屏幕上，只对齐统计基准，不触发重查
                lastKnownStats = stats
                lastKnownPruneVersion = pruneVersion
            }
            return
        }

        lastKnownStats = stats
        lastKnownPruneVersion = pruneVersion
        hasPendingStaleWhileScrolled = false
        Timber.tag(TAG).d(
            "列表与库对不上，自动重查（库内 %d 行 / 屏幕 %d 条，变动上屏=%b，增量剔除=%b）",
            stored, shown, changedWhileAtTop, isIncrementalPrune,
        )
        feedViewModel.refresh()
    }


    /** 重开暂时到底的游标；用户尚未触底时只准备游标，继续由 feeds 的预取触发翻页。 */
    private fun resumeGrowingTail() {
        if (destroyed) return
        if (refreshNewHeadIfNeeded()) return
        val state = feedViewModel.uiState.value
        if (!state.hasLoadedOnce || state.refresh !is LoadState.Idle ||
            state.append !is LoadState.Idle || state.appendPaused) return
        val cursor = viewModel.growingTailCursor() ?: return
        if (state.reachedEnd) {
            // 非空游标却 reachedEnd 表示空页追载触及上限，不得绕过 feeds 的保护。
            if (feedViewModel.currentCursor != null) return
            feedViewModel.adoptCursor(cursor)
        }
        if (!listView.canScrollVertically(1)) feedViewModel.loadMore()
    }

    /** 读页途中到达的新表头也要补判；旧尾页尚未读完不能遮住这次新增。 */
    private fun refreshNewHeadIfNeeded(): Boolean {
        val state = feedViewModel.uiState.value
        if (!state.hasLoadedOnce || state.refresh !is LoadState.Idle || !isShelfComplete() ||
            viewModel.filter.value.hasAnyCondition || !viewModel.hasNewHead ||
            listView.canScrollVertically(-1)) return false
        feedViewModel.refresh()
        return true
    }

    /** 从最近一份状态列表里挑出当前书架状态（全部模式下合并公开/悄悄状态），喂给 VM 并重画进度条。 */
    private fun applyMirrorState(refresh: Boolean = true) {
        val state = if (viewModel.allFollowingShelves) {
            val keys = viewModel.filter.value.allShelfKeys
            val registered = keys.mapNotNull { k -> latestStates.firstOrNull { it.shelfKey == k } }
            registered.firstOrNull { !it.isFirstSyncDone } ?: registered.firstOrNull()
        } else {
            val key = viewModel.shelf.key
            latestStates.firstOrNull { it.shelfKey == key }
        }
        val wasComplete = isShelfComplete()
        val reset = viewModel.setMirrorState(state)
        if (reset && refresh) applyFilterChange()
        renderSyncBanner()
        if (reset || wasComplete != isShelfComplete()) {
            renderChips()
            renderCleanupBanner()
        }
        if (feedViewModel.uiState.value.showEmptyState) {
            binding.feedRoot.feedStateText.text = emptyStateText()
        }
    }

    private fun renderSyncBanner() {
        val state = viewModel.mirrorState.value
        val total = viewModel.shelfStats.value?.total ?: 0
        val syncing = state != null && !state.isFirstSyncDone
        if (!syncing && viewModel.allFollowingShelves && state?.isFirstSyncDone == true) {
            val privateKey = BookmarkShelf(
                viewModel.shelf.ownerUid,
                MirrorContentType.USER,
                MirrorRestrict.PRIVATE,
            ).key
            val hasPrivateMirror = latestStates.any { it.shelfKey == privateKey && it.isFirstSyncDone }
            if (!hasPrivateMirror) {
                binding.syncBanner.visibility = View.VISIBLE
                binding.syncSpinner.visibility = View.GONE
                binding.syncText.text = context.getString(R.string.following_all_missing_private_hint)
                return
            }
        }
        binding.syncBanner.visibility = if (syncing) View.VISIBLE else View.GONE
        if (!syncing || state == null) return
        val offline = networkStateManager?.networkState?.value?.isOnline != true
        binding.syncText.text = when {
            offline -> context.getString(R.string.bookmark_library_sync_offline)
            state.cooldownUntil > System.currentTimeMillis() ->
                context.getString(R.string.bookmark_library_sync_cooldown)
            state.phase == MirrorPhase.BACKFILLING ->
                context.getString(profile.syncing, formatCount(total))
            else -> context.getString(profile.syncQueued)
        }
        binding.syncSpinner.visibility =
            if (offline || state.cooldownUntil > System.currentTimeMillis()) View.INVISIBLE else View.VISIBLE
    }

    fun refreshFolderChip() {
        if (!destroyed) renderChips()
    }

    private fun formatCount(value: Int): String = String.format(Locale.getDefault(), "%,d", value)

    companion object {
        private const val TAG = "BookmarkLibrary"
        private const val SEARCH_DEBOUNCE_MS = 280L
        private const val MENU_REBUILD = 1
        private const val MENU_CLASSIC = 2
        private const val MENU_EXPORT = 3
        private const val MENU_ARTLISTS = 4
        private const val MENU_FOLDERS = 5

        /** 内容类型入参。**必须由路由方引用这个常量**，别在别处再抄一遍字面量。 */
        const val ARG_CONTENT_TYPE = "bookmark_library_content_type"

        /** 从文件夹直达收藏标签时的预筛标签名。 */
        const val ARG_INITIAL_TAG = "bookmark_library_initial_tag"

        /** 从文件夹直达关注库时的预筛文件夹 ID。 */
        const val ARG_INITIAL_FOLDER_ID = "bookmark_library_initial_folder_id"

        /** 从文件夹总览直达「未归类画师」筛选。 */
        const val ARG_INITIAL_UNFILED = "bookmark_library_initial_unfiled"

        /** 从入参解出本页要看的书架。 */
        fun shelfFromArguments(args: android.os.Bundle, ownerUid: Long): BookmarkShelf = BookmarkShelf(
            ownerUid = Params.getUserId(args).takeIf { it > 0L } ?: ownerUid,
            contentType = MirrorContentType.of(args.getInt(ARG_CONTENT_TYPE, 0))
                ?: MirrorContentType.ILLUST,
            restrict = MirrorRestrict.ofApiValue(args.getString(Params.STAR_TYPE)),
        )
    }
}
