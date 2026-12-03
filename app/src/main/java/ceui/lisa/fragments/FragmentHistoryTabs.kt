package ceui.lisa.fragments

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.net.toUri
import androidx.core.view.MenuItemCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentPagerAdapter
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Observer
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.viewpager.widget.ViewPager
import ceui.lisa.R
import ceui.lisa.activities.BaseActivity
import ceui.lisa.databinding.RowHistoryOnlineSearchBinding
import ceui.lisa.databinding.ViewpagerWithTablayoutBinding
import ceui.lisa.download.IllustDownload
import ceui.lisa.interfaces.Callback
import ceui.lisa.utils.Common
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.HistoryViewer
import ceui.pixiv.ui.history.HistoryDeviceAccess
import ceui.pixiv.ui.history.HistoryDeviceCapabilities
import ceui.pixiv.ui.history.HISTORY_ONLINE_SEARCH_QUERY_MAX
import ceui.pixiv.ui.history.HistoryDeviceDialog
import ceui.pixiv.ui.history.HistoryOnlineSearchResult
import ceui.pixiv.ui.history.HistorySync
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.history.BrowseHistoryBackup
import timber.log.Timber
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.v3Font
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@AndroidEntryPoint
class FragmentHistoryTabs : Fragment(R.layout.viewpager_with_tablayout) {

    @Inject lateinit var history: BrowseHistory

    @Inject lateinit var deviceAccess: HistoryDeviceAccess

    @Inject lateinit var historySync: HistorySync

    private var deviceEnrollment: Pair<HistoryViewer, HistoryDeviceCapabilities>? = null
    private val binding by viewBinding(ViewpagerWithTablayoutBinding::bind)
    private val searchVm: HistorySearchSharedViewModel by activityViewModels()

    private var searchDebounceJob: Job? = null
    private var onlineSearchJob: Job? = null
    private val onlineSearchLoading = MutableStateFlow(false)
    private val historyPage = MutableStateFlow(0)

    // —— 多选删除(contextual toolbar)——
    // 一次只有当前可见 tab 进选择态:host 把 toolbar 换成 ✕/已选 N 项/全选/删除,
    // 子 tab(SelectableHistoryTab)管自己列表选中态。切 tab/返回即退出。
    private var inSelectionMode = false
    private var activeSelectionTab: SelectableHistoryTab? = null
    private var selectedCountObserver: Observer<Int>? = null
    private lateinit var selectionBackCallback: OnBackPressedCallback

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.toolbar.title = " "
        binding.toolbarTitle.text = getString(R.string.view_history)
        binding.toolbar.setNavigationOnClickListener { activity?.finish() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                deviceEnrollment = null
                combine(history.viewer, searchVm.deviceMode, ::Pair).collectLatest { (owner, deviceMode) ->
                    if (owner != deviceEnrollment?.first) deviceEnrollment = null
                    if (owner.uid <= 0L) return@collectLatest
                    try {
                        val capabilities = deviceEnrollment?.second ?: deviceAccess.capabilities(owner)
                        if (!history.isCurrentViewer(owner)) return@collectLatest
                        deviceEnrollment = owner to capabilities
                        if (!deviceMode && capabilities.pairing) deviceAccess.registerRetainedDevice(owner)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Device enrollment is independent of the history timeline.
                    }
                }
            }
        }

        val tabs = listOf(
            getString(R.string.string_246) to 0,    // 插画/漫画
            getString(R.string.string_237) to 1,    // 小说
            getString(R.string.tab_user) to -1,     // 用户
        )

        val fragments = tabs.map { (_, type) ->
            if (type >= 0) {
                FragmentHistoryList.newInstance(type)
            } else {
                FragmentHistoryUserList()
            }
        }

        binding.viewPager.adapter = object : FragmentPagerAdapter(
            childFragmentManager, BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT
        ) {
            override fun getItem(position: Int): Fragment = fragments[position]
            override fun getCount(): Int = tabs.size
            override fun getPageTitle(position: Int): CharSequence = tabs[position].first
        }
        binding.tabLayout.setupWithViewPager(binding.viewPager)

        setupSearchMenu()
        setupOnlineHistorySearch()

        // 选择态返回键:优先退选择态而不是关页。enabled 只在选择态为 true。
        // 注册在 setupSearchMenu(搜索收起 callback)之后 → 选择态优先级更高;两者
        // 不会同时 enabled(进选择态前会收起搜索框)。
        selectionBackCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                exitSelectionMode()
            }
        }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, selectionBackCallback)

        // 切 tab 时退出选择态:选中态是 per-tab 的,跨 tab 操作语义不清。
        binding.viewPager.addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
            override fun onPageSelected(position: Int) {
                if (historyPage.value != position) {
                    onlineSearchJob?.cancel()
                    searchVm.stopOnlineSearch()
                    historyPage.value = position
                }
                if (inSelectionMode) exitSelectionMode()
            }
        })

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                searchVm.scopes(history).collect { scope ->
                    binding.toolbarTitle.text = getString(
                        if (scope.uid == 0L) R.string.device_browse_history else R.string.view_history,
                    )
                }
            }
        }
    }

    /** 让现存的子 tab 各自重走 VM.loadFirst(),按当前 useRemote() 重读数据源并回顶。 */
    private fun reloadAllTabs() {
        // 可能从后台协程(导入/清空成功后)回调,此时 fragment 已 detach 则 childFragmentManager 会抛。
        if (!isAdded) return
        childFragmentManager.fragments.forEach { child ->
            when (child) {
                is FragmentHistoryList -> child.reloadFromDao()
                is FragmentHistoryUserList -> child.reloadFromDao()
            }
        }
    }

    /**
     * inflate R.menu.history_v3 到 toolbar，SearchView 输入 debounce 200ms 后
     * 写入共享 query；delete 按钮触发一键清空弹窗 (#886)。
     */
    private fun setupSearchMenu() {
        val onBar = ceui.pixiv.ui.common.ToolbarThemeColors.foreground(requireContext())
        binding.toolbar.inflateMenu(R.menu.history_v3)
        binding.toolbar.menu.findItem(R.id.action_more)?.let { item ->
            item.icon = item.icon?.mutate()?.also { it.setTint(onBar) }
        }
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_delete -> { showClearAllDialog(); true }
                R.id.action_more -> {
                    val anchor = binding.toolbar.findViewById<View>(R.id.action_more) ?: binding.toolbar
                    showHistoryMoreMenu(anchor)
                    true
                }
                R.id.action_select_all_toggle -> { activeSelectionTab?.toggleSelectAll(); refreshSelectionToolbar(); true }
                R.id.action_delete_selected -> { confirmDeleteSelected(); true }
                else -> false
            }
        }
        val searchItem: MenuItem = binding.toolbar.menu.findItem(R.id.action_search) ?: return
        val searchView = MenuItemCompat.getActionView(searchItem) as? SearchView ?: return
        searchView.queryHint = getString(R.string.history_search_hint)
        searchView.maxWidth = Int.MAX_VALUE
        // 展开搜索框后,优先用返回手势/键收起搜索框,不直接退出 activity。
        // callback.isEnabled 在 expand/collapse listener 里切。
        val backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (searchItem.isActionViewExpanded) searchItem.collapseActionView()
                isEnabled = false
            }
        }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback)
        // SearchView 文字/提示色跟随当前顶栏前景色：彩色顶栏为白字，白色主题日间为深墨字。
        searchView.findViewById<EditText>(androidx.appcompat.R.id.search_src_text)?.apply {
            setTextColor(onBar)
            setHintTextColor(androidx.core.graphics.ColorUtils.setAlphaComponent(onBar, 0xB3))
        }

        MenuItemCompat.setOnActionExpandListener(searchItem, object : MenuItemCompat.OnActionExpandListener {
            override fun onMenuItemActionExpand(item: MenuItem): Boolean {
                searchVm.setQuery("")
                backCallback.isEnabled = true
                return true
            }

            override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                searchDebounceJob?.cancel()
                onlineSearchJob?.cancel()
                searchVm.setQuery(null)
                backCallback.isEnabled = false
                return true
            }
        })

        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                searchDebounceJob?.cancel()
                searchVm.setQuery(query.orEmpty().trim())
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                if (newText.orEmpty().trim() != searchVm.currentScope(history).query.orEmpty()) {
                    onlineSearchJob?.cancel()
                    searchVm.stopOnlineSearch()
                }
                searchDebounceJob?.cancel()
                searchDebounceJob = viewLifecycleOwner.lifecycleScope.launch {
                    delay(200)
                    searchVm.setQuery(newText.orEmpty().trim())
                }
                return true
            }
        })
    }

    private fun setupOnlineHistorySearch() {
        val row = RowHistoryOnlineSearchBinding.inflate(layoutInflater, binding.appBar, true)
        val palette = V3Palette.from(row.root.context)
        val barFill = palette.cardFill
        val actionFill = ColorUtils.compositeColors(ColorUtils.setAlphaComponent(palette.primary, 36), barFill)
        fun foreground(background: Int): Int =
            if (ColorUtils.calculateContrast(Color.BLACK, background) >= ColorUtils.calculateContrast(Color.WHITE, background)) {
                Color.BLACK
            } else {
                Color.WHITE
            }
        row.root.setBackgroundColor(barFill)
        row.historyOnlineSearchStatus.typeface = row.root.context.v3Font(500)
        row.historyOnlineSearchStatus.setTextColor(foreground(barFill))
        row.historyOnlineSearchLocal.typeface = row.root.context.v3Font(600)
        row.historyOnlineSearchLocal.setTextColor(foreground(barFill))
        row.historyOnlineSearchAction.apply {
            typeface = context.v3Font(600)
            backgroundTintList = ColorStateList.valueOf(actionFill)
            setTextColor(foreground(actionFill))
        }
        historyPage.value = binding.viewPager.currentItem
        row.historyOnlineSearchAction.setOnClickListener {
            if (searchVm.currentScope(history).onlineTab != null &&
                searchVm.onlineNotice.value == HistoryOnlineSearchNotice.Permission
            ) {
                openHistoryDeviceDialog(history.viewer.value)
            } else {
                queryCloudHistory()
            }
        }
        row.historyOnlineSearchLocal.setOnClickListener {
            onlineSearchJob?.cancel()
            searchVm.stopOnlineSearch()
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    searchVm.scopes(history),
                    historyPage,
                    searchVm.onlineNotice,
                    onlineSearchLoading,
                    historySync.changed.onStart { emit(history.viewer.value) },
                ) { scope, page, notice, loading, _ -> OnlineSearchControls(scope, page, notice, loading) }
                    .collectLatest { controls ->
                        val viewer = history.viewer.value
                        searchVm.stopOnlineSearchForOtherAccount(viewer)
                        val online = controls.scope.onlineTab == historyTabKey(controls.page)
                        val query = controls.scope.query
                        val canSearch = controls.scope.uid > 0L && controls.scope.uid == viewer.uid &&
                            controls.scope.generation == viewer.generation && history.syncRequested() &&
                            query != null && validOnlineHistoryQuery(query) && historySync.canOfferOnlineSearch(viewer)
                        if (!canSearch && online) searchVm.stopOnlineSearch()
                        val incomplete = canSearch && !online && !controls.loading &&
                            !historySync.hasCompleteCloudCoverage(viewer, historyTypes(controls.page))
                        row.root.isVisible = canSearch && (online || controls.loading || incomplete)
                        row.historyOnlineSearchStatus.isVisible = online
                        row.historyOnlineSearchStatus.setText(
                            when (controls.notice) {
                                HistoryOnlineSearchNotice.Partial -> R.string.history_search_online_partial
                                HistoryOnlineSearchNotice.Permission -> R.string.history_cloud_permission_required
                                HistoryOnlineSearchNotice.Retry -> R.string.history_cloud_retry
                                null -> R.string.history_search_online_results
                            },
                        )
                        row.historyOnlineSearchLocal.isVisible = online
                        row.historyOnlineSearchAction.isVisible = !online || controls.notice != null || controls.loading
                        row.historyOnlineSearchAction.isEnabled = !controls.loading
                        row.historyOnlineSearchAction.setText(
                            when {
                                controls.loading -> R.string.history_searching_online
                                !online -> R.string.history_search_online
                                controls.notice == HistoryOnlineSearchNotice.Permission -> R.string.history_device_access
                                else -> R.string.retry
                            },
                        )
                    }
            }
        }
    }

    private fun queryCloudHistory() {
        if (onlineSearchLoading.value || !history.syncRequested()) return
        val searchView = binding.toolbar.menu.findItem(R.id.action_search)?.actionView as? SearchView
        if (searchDebounceJob?.isActive == true && searchView != null) {
            searchDebounceJob?.cancel()
            searchVm.setQuery(searchView.query.toString())
        }
        val scope = searchVm.currentScope(history)
        val query = scope.query ?: return
        val viewer = history.viewer.value
        if (scope.uid != viewer.uid || scope.generation != viewer.generation || !validOnlineHistoryQuery(query)) return
        val page = historyPage.value
        searchView?.clearFocus()
        onlineSearchJob = viewLifecycleOwner.lifecycleScope.launch {
            onlineSearchLoading.value = true
            try {
                val result = historySync.searchOnline(viewer, historyTypes(page), query)
                if (searchVm.currentScope(history) != scope || historyPage.value != page || !history.isCurrentViewer(viewer)) {
                    return@launch
                }
                when (result) {
                    is HistoryOnlineSearchResult.Page -> if (result.partial) {
                        Common.showToast(getString(R.string.history_search_online_partial))
                    } else {
                        searchVm.showOnlineSearch(scope, historyTabKey(page), result)
                    }
                    HistoryOnlineSearchResult.PermissionRequired -> {
                        Common.showToast(getString(R.string.history_cloud_permission_required))
                        openHistoryDeviceDialog(viewer)
                    }
                    HistoryOnlineSearchResult.RestartRequired, HistoryOnlineSearchResult.Unavailable ->
                        Common.showToast(getString(R.string.history_cloud_retry))
                    HistoryOnlineSearchResult.Inactive -> Unit
                }
            } finally {
                onlineSearchLoading.value = false
            }
        }
    }

    private fun historyTabKey(page: Int): Int = if (page == 2) -1 else page

    private fun validOnlineHistoryQuery(query: String): Boolean =
        query.length in 1..HISTORY_ONLINE_SEARCH_QUERY_MAX && '\u0000' !in query

    private data class OnlineSearchControls(
        val scope: HistoryFeedScope,
        val page: Int,
        val notice: HistoryOnlineSearchNotice?,
        val loading: Boolean,
    )

    // —— 多选删除 contextual toolbar —— //

    /** 当前可见的子 tab(按 FragmentPagerAdapter 的 tag 取活实例,旋转后也准)。 */
    private fun currentSelectableTab(): SelectableHistoryTab? {
        val pos = binding.viewPager.currentItem
        val tag = "android:switcher:${binding.viewPager.id}:$pos"
        return childFragmentManager.findFragmentByTag(tag) as? SelectableHistoryTab
    }

    private fun showHistoryMoreMenu(anchor: View) {
        val barBg = ceui.pixiv.ui.common.ToolbarThemeColors.background(requireContext())
        WitLiquidGlassMenu.show(anchor) {
            borderless = true
            startPlatterColor = barBg
            anchorIconRes = ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert
            item(getString(R.string.history_multi_select), R.drawable.ic_select_all_24) {
                enterSelectionMode()
            }
            item(getString(R.string.view_history_export), R.drawable.ic_v3_export_24) {
                exportHistory()
            }
            item(getString(R.string.view_history_import), R.drawable.ic_file_download_black_24dp) {
                pickImportFile()
            }
            val owner = history.viewer.value
            if (owner.uid > 0L) {
                val enrollment = deviceEnrollment?.takeIf { it.first == owner }?.second
                if (enrollment?.pairing == true) {
                    item(getString(R.string.history_device_access), R.drawable.ic_baseline_settings_24) {
                        openHistoryDeviceDialog(owner)
                    }
                }
                val deviceMode = searchVm.deviceMode.value
                val label = if (deviceMode) R.string.view_history else R.string.device_browse_history
                item(getString(label), R.drawable.ic_baseline_remove_red_eye_24) {
                    exitSelectionMode()
                    searchVm.switchDeviceMode()
                }
                if (deviceMode) {
                    item(getString(R.string.import_device_history_to_account), R.drawable.ic_file_download_black_24dp) {
                        confirmDeviceImport()
                    }
                }
            }
        }
    }

    internal fun openHistoryDeviceDialog(owner: HistoryViewer) {
        val lifecycleOwner = viewLifecycleOwnerLiveData.value ?: return
        lifecycleOwner.lifecycleScope.launch {
            if (!history.isCurrentViewer(owner)) return@launch
            val enrollment = deviceEnrollment?.takeIf { it.first == owner }?.second ?: try {
                deviceAccess.capabilities(owner)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (!history.isCurrentViewer(owner) || !isAdded) return@launch
            if (enrollment?.pairing != true) {
                Common.showToast(getString(R.string.history_device_unavailable))
                return@launch
            }
            val manager = childFragmentManager
            if (!manager.isStateSaved && manager.findFragmentByTag(HistoryDeviceDialog.TAG) == null) {
                HistoryDeviceDialog.newInstance(owner, enrollment.recovery, enrollment.emailRecovery)
                    .show(manager, HistoryDeviceDialog.TAG)
            }
        }
    }

    /** 进选择态:让当前 tab 显示勾选框,toolbar 换成 ✕/已选 N 项/全选/删除。 */
    private fun enterSelectionMode() {
        if (inSelectionMode) return
        val tab = currentSelectableTab() ?: return
        if (!tab.hasItems()) {
            Common.showToast(getString(R.string.string_254))
            return
        }
        // 收起搜索框(防止选择态跟展开的 SearchView 抢 toolbar)。
        binding.toolbar.menu.findItem(R.id.action_search)?.collapseActionView()
        inSelectionMode = true
        activeSelectionTab = tab
        tab.enterSelectionMode()
        val obs = Observer<Int> { refreshSelectionToolbar() }
        tab.selectedCount.observe(viewLifecycleOwner, obs)
        selectedCountObserver = obs
        applySelectionToolbar()
        selectionBackCallback.isEnabled = true
    }

    /** 退选择态:清当前 tab 选中,toolbar 还原成普通态。 */
    private fun exitSelectionMode() {
        if (!inSelectionMode) return
        inSelectionMode = false
        selectionBackCallback.isEnabled = false
        selectedCountObserver?.let { activeSelectionTab?.selectedCount?.removeObserver(it) }
        selectedCountObserver = null
        activeSelectionTab?.exitSelectionMode()
        activeSelectionTab = null
        restoreNormalToolbar()
    }

    private fun applySelectionToolbar() {
        val onBar = ceui.pixiv.ui.common.ToolbarThemeColors.foreground(requireContext())
        val menu = binding.toolbar.menu
        menu.setGroupVisible(R.id.group_normal, false)
        menu.setGroupVisible(R.id.group_selection, true)
        binding.toolbar.navigationIcon =
            ContextCompat.getDrawable(requireContext(), R.drawable.ic_close_black_24dp)
                ?.mutate()?.apply { setTint(onBar) }
        binding.toolbar.setNavigationOnClickListener { exitSelectionMode() }
        refreshSelectionToolbar()
    }

    private fun restoreNormalToolbar() {
        val menu = binding.toolbar.menu
        menu.setGroupVisible(R.id.group_selection, false)
        menu.setGroupVisible(R.id.group_normal, true)
        binding.toolbarTitle.text = getString(
            if (searchVm.currentScope(history).uid == 0L) R.string.device_browse_history else R.string.view_history,
        )
        binding.toolbar.navigationIcon =
            ContextCompat.getDrawable(requireContext(), R.drawable.ic_toolbar_back_24)
        binding.toolbar.setNavigationOnClickListener { activity?.finish() }
    }

    /** 刷 toolbar 标题(已选 N 项)+ 删除键可用态 + 全选/取消全选图标。 */
    private fun refreshSelectionToolbar() {
        val tab = activeSelectionTab ?: return
        val count = tab.selectedCount.value ?: 0
        binding.toolbarTitle.text = getString(R.string.history_selected_count, count)
        val menu = binding.toolbar.menu
        menu.findItem(R.id.action_delete_selected)?.isEnabled = count > 0
        val allSelected = tab.isAllSelected()
        menu.findItem(R.id.action_select_all_toggle)?.apply {
            setIcon(if (allSelected) R.drawable.ic_deselect_24 else R.drawable.ic_select_all_24)
            setTitle(if (allSelected) R.string.bulk_select_clear_all else R.string.bulk_select_select_all)
        }
        tintSelectionIcons()
    }

    /** 选择态菜单图标跟随当前顶栏前景色。 */
    private fun tintSelectionIcons() {
        val onBar = ceui.pixiv.ui.common.ToolbarThemeColors.foreground(requireContext())
        val menu = binding.toolbar.menu
        intArrayOf(R.id.action_select_all_toggle, R.id.action_delete_selected).forEach { id ->
            menu.findItem(id)?.let { item ->
                item.icon = item.icon?.mutate()?.also { it.setTint(onBar) }
            }
        }
    }

    private fun confirmDeleteSelected() {
        val tab = activeSelectionTab ?: return
        val count = tab.selectedCount.value ?: 0
        if (count == 0) return
        val act = activity ?: return
        WitDialog.MessageDialogBuilder(act)
            .setTitle(R.string.string_143)
            .setMessage(getString(R.string.history_multi_delete_message, count))
            .addAction(R.string.string_142) { d, _ -> d.dismiss() }
            .addAction(0, R.string.string_141, WitDialogAction.ACTION_PROP_NEGATIVE) { d, _ ->
                d.dismiss()
                tab.deleteSelected { deleted ->
                    // 批量删 N 条要逐条打远端,耗时;期间宿主 view 若被销毁(旋转等),
                    // 回调里碰 binding(exitSelectionMode→restoreNormalToolbar)会崩。
                    // 对齐子 fragment 的 withBinding 防护:view 没了就只让 VM 自己收尾。
                    if (view == null) return@deleteSelected
                    if (deleted > 0) {
                        Common.showToast(getString(R.string.history_multi_delete_done, deleted))
                    }
                    exitSelectionMode()
                }
            }
            .show()
    }

    private fun showClearAllDialog() {
        val act = activity ?: return
        val scope = searchVm.currentScope(history)
        WitDialog.MessageDialogBuilder(act)
            .setTitle(R.string.string_143)
            .setMessage(R.string.clear_browse_history_message)
            .addAction(R.string.string_142) { d, _ -> d.dismiss() }
            .addAction(0, R.string.string_141, WitDialogAction.ACTION_PROP_NEGATIVE) { d, _ ->
                d.dismiss()
                if (searchVm.currentScope(history).uid != scope.uid) return@addAction
                viewLifecycleOwner.lifecycleScope.launch {
                    history.clear(scope.uid)
                    reloadAllTabs()
                    Common.showToast(act.getString(R.string.string_220))
                }
            }
            .show()
    }

    private fun confirmDeviceImport() {
        val act = activity ?: return
        val owner = history.viewer.value.takeIf { it.uid > 0L } ?: return
        WitDialog.MessageDialogBuilder(act)
            .setTitle(R.string.import_device_history_to_account)
            .setMessage(getString(R.string.import_device_history_account_confirm, owner.uid.toString()))
            .addAction(R.string.string_142) { d, _ -> d.dismiss() }
            .addAction(0, R.string.sure, WitDialogAction.ACTION_PROP_POSITIVE) { d, _ ->
                d.dismiss()
                if (history.viewer.value != owner) return@addAction
                viewLifecycleOwner.lifecycleScope.launch {
                    val count = history.importDeviceHistory(owner)
                    if (history.viewer.value != owner) return@launch
                    Common.showToast(getString(R.string.view_history_import_success, count))
                }
            }
            .show()
    }

    /**
     * 导出全部本地浏览历史(插画/漫画/小说/用户)到 Backup 桶模板目录（默认 Download/ShaftBackups，
     * 文件名由 Backup 桶模板决定）。读库在 IO,落盘复用 [IllustDownload.downloadBackupFile]
     * (走 MediaStore + 分享同设置页备份)。
     */
    private fun exportHistory() {
        val act = activity as? BaseActivity<*> ?: return
        val uid = searchVm.currentScope(history).uid
        viewLifecycleOwner.lifecycleScope.launch {
            val hasData = withContext(Dispatchers.IO) {
                BrowseHistoryBackup.hasAnythingToExport(history, uid)
            }
            if (!hasData) {
                Common.showToast(act.getString(R.string.view_history_export_empty))
                return@launch
            }
            // fileWriter 流式导出:分页读库逐条直写文件,不再全量 toJson 成巨型
            // String(大历史库 OOM,#981);落盘链路本身也已在 IO 线程。
            val exported = AtomicInteger()
            IllustDownload.downloadBackupFile(
                act, BROWSE_HISTORY_FILE_NAME,
                Callback<File> { file ->
                    exported.set(BrowseHistoryBackup.exportToFile(history, uid, file))
                },
                Callback<Uri> {
                    Common.showToast(act.getString(R.string.view_history_export_success, exported.get()))
                },
            )
        }
    }

    /** 选一个备份文件导入。对齐屏蔽记录(FragmentViewPager)的 SAF OpenDocument 姿势。 */
    private fun pickImportFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val initialUri =
                    "content://com.android.externalstorage.documents/document/primary:Download".toUri()
                putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri)
            }
        }
        startActivityForResult(intent, REQUEST_CODE_IMPORT_HISTORY)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CODE_IMPORT_HISTORY || resultCode != Activity.RESULT_OK) return
        val uri = data?.data
        // 抓住此刻(onActivityResult 必然 attached)的 context 做后续 getString / contentResolver。
        // IO 读文件期间宿主 Activity 可能被系统销毁(低内存/不保留活动),fragment detach 后
        // requireContext() 会抛 ISE——尤其 catch 里的报错 toast 自己再崩一次(Crashlytics)。
        val ctx = context ?: return
        if (uri == null) {
            Common.showToast(ctx.getString(R.string.view_history_import_no_file))
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val json = withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)
                        ?.use { it.readBytes().toString(Charsets.UTF_8) }
                }
                if (json.isNullOrBlank()) {
                    Common.showToast(ctx.getString(R.string.view_history_import_invalid))
                    return@launch
                }
                val imported = BrowseHistoryBackup.importFromJson(history, json)
                if (imported == 0) {
                    Common.showToast(ctx.getString(R.string.view_history_import_invalid))
                    return@launch
                }
                if (searchVm.currentScope(history).uid > 0L) {
                    exitSelectionMode()
                    searchVm.switchDeviceMode()
                } else {
                    reloadAllTabs()
                }
                Common.showToast(ctx.getString(R.string.view_history_import_success, imported))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "browse history import failed")
                Common.showToast(ctx.getString(R.string.view_history_import_failed, e.message ?: ""))
            }
        }
    }

    companion object {
        private const val BROWSE_HISTORY_FILE_NAME = "Shaft-BrowseHistory.json"
        private const val REQUEST_CODE_IMPORT_HISTORY = 20083
    }
}
