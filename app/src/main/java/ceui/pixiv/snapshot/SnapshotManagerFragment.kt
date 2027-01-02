package ceui.pixiv.snapshot

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.os.BundleCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentPagerAdapter
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.viewpager.widget.ViewPager
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.databinding.FragmentSnapshotManagerBinding
import ceui.lisa.utils.Common
import ceui.pixiv.actions.PixivActionQueue
import ceui.pixiv.db.mirror.BookmarkMirrorService
import ceui.pixiv.db.mirror.BooleanQueryError
import ceui.pixiv.db.mirror.BooleanQueryParser
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.library.LibraryFilterViews
import ceui.pixiv.ui.library.addLibraryToolbarChip
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.utils.hideKeyboard
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import com.google.android.material.bottomsheet.BottomSheetDialog
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * 离线快照管理页：仿照 FragmentHistoryTabs，使用 viewpager_with_tablayout。
 * 作品按全部 / 插画 / 漫画浏览，关注按保存时间浏览。
 * 支持多选批量导出到 SAF 文件夹，也支持多选批量删除（含自动快照）。
 */
@AndroidEntryPoint
class SnapshotManagerFragment : Fragment() {

    @Inject lateinit var pixivActionQueue: PixivActionQueue

    @Inject lateinit var bookmarkMirror: BookmarkMirrorService

    private enum class SelectionPurpose { EXPORT, DELETE }

    private var _binding: FragmentSnapshotManagerBinding? = null
    private val binding get() = checkNotNull(_binding)

    private var quotaBanner: SnapshotQuotaBanner? = null
    private var hasBackfill = false
    private val followingFiles = FollowingSnapshotFileActions(
        fragment = this,
        bookmarkMirrorProvider = { bookmarkMirror },
    ) {
        if (activeSelectionTab is FollowingSnapshotFragment) exitSelectionMode()
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) importSnapshots(uris)
    }

    private val exportFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) exportSelectedToFolder(uri)
    }

    private var pendingSingleExportId: String? = null
    private val singleExportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        val id = pendingSingleExportId ?: return@registerForActivityResult
        if (uri != null) {
            val appContext = requireContext().applicationContext
            lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { SnapshotRepository.export(appContext, id, uri) }
                    Common.showToast(appContext.getString(R.string.snapshot_export_success))
                } catch (e: Exception) {
                    Timber.w(e, "[Snapshot] export failed, id=%s", id)
                    Common.showToast(appContext.getString(R.string.snapshot_export_failed, e.message ?: ""))
                }
            }
        }
    }

    private val search = MutableStateFlow(SnapshotSearch())
    internal val snapshotSearch = search.asStateFlow()
    private var searchSortChip: TextView? = null
    private var searchReverseChip: TextView? = null
    private var searchRandomChip: TextView? = null
    private var searchFilterChip: TextView? = null
    private var searchResetChip: TextView? = null
    private var searchIdScopeGroup: LibraryFilterViews.ChoiceGroup? = null
    private var searchFilterDialog: BottomSheetDialog? = null
    private var deletingSnapshots = false
    private var inSelectionMode = false
    private var selectionPurpose: SelectionPurpose? = null
    private var activeSelectionTab: Fragment? = null
    private lateinit var selectionBackCallback: OnBackPressedCallback

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.let(followingFiles::restoreState)
        if (savedInstanceState != null) {
            search.value = SnapshotSearch(
                text = savedInstanceState.getString(STATE_SEARCH_TEXT).orEmpty(),
                idField = SnapshotIdField.entries.firstOrNull { it.name == savedInstanceState.getString(STATE_SEARCH_ID_FIELD) },
                filters = BundleCompat.getParcelable(savedInstanceState, STATE_SEARCH_FILTERS, SnapshotFilters::class.java)
                    ?: SnapshotFilters(),
            )
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        followingFiles.saveState(outState)
        outState.putString(STATE_SEARCH_TEXT, search.value.text)
        outState.putString(STATE_SEARCH_ID_FIELD, search.value.idField?.name)
        outState.putParcelable(STATE_SEARCH_FILTERS, search.value.filters)
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View = FragmentSnapshotManagerBinding.inflate(inflater, container, false).also { _binding = it }.root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.toolbar.title = " "
        binding.toolbarTitle.text = getString(R.string.snapshot_manager_title)
        binding.toolbar.setNavigationOnClickListener { requireActivity().finish() }

        val quotaBanner = SnapshotQuotaBanner(this, binding).also {
            this.quotaBanner = it
            it.applyTheme()
        }

        val tabs = listOf(
            getString(R.string.string_390) to null,   // 全部
            getString(R.string.type_illust) to "illust",
            getString(R.string.type_manga) to "manga",
        )
        val fragments = tabs.map { (_, filter) ->
            SnapshotListFragment.newInstance(filter).apply { quotaBanner.attach(this) }
        }

        binding.viewPager.adapter = object : FragmentPagerAdapter(
            childFragmentManager, BEHAVIOR_RESUME_ONLY_CURRENT_FRAGMENT
        ) {
            override fun getItem(position: Int): Fragment =
                if (position == FOLLOWING_TAB) FollowingSnapshotFragment() else fragments[position]

            override fun getCount(): Int = tabs.size + 1

            override fun getPageTitle(position: Int): CharSequence =
                if (position == FOLLOWING_TAB) getString(R.string.snapshot_following_tab) else tabs[position].first
        }
        binding.tabLayout.setupWithViewPager(binding.viewPager)
        val onBar = ceui.pixiv.ui.common.ToolbarThemeColors.foreground(requireContext())
        binding.tabLayout.setTabTextColors(V3Palette.withAlpha(onBar, 0.85f), onBar)
        binding.tabLayout.setSelectedTabIndicatorColor(onBar)

        binding.toolbar.inflateMenu(R.menu.menu_snapshot_manager)
        tintMenuIconsWhite()
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_import_snapshot -> {
                    if (binding.viewPager.currentItem == FOLLOWING_TAB) followingFiles.launchImport()
                    else importLauncher.launch(arrayOf("application/zip", "application/octet-stream"))
                    true
                }
                R.id.action_more -> {
                    val anchor = binding.toolbar.findViewById<View>(R.id.action_more) ?: binding.toolbar
                    val barBg = ceui.pixiv.ui.common.ToolbarThemeColors.background(requireContext())
                    WitLiquidGlassMenu.show(anchor) {
                        borderless = true
                        startPlatterColor = barBg
                        anchorIconRes = ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert
                        item(getString(R.string.snapshot_backfill_title)) {
                            openBackfill()
                        }
                    }
                    true
                }
                R.id.action_batch_export -> {
                    enterSelectionMode(SelectionPurpose.EXPORT)
                    true
                }
                R.id.action_batch_delete -> {
                    enterSelectionMode(SelectionPurpose.DELETE)
                    true
                }
                R.id.action_cancel_selection -> {
                    exitSelectionMode()
                    true
                }
                R.id.action_select_all_toggle -> {
                    toggleSelectAll()
                    true
                }
                R.id.action_export_selected -> {
                    exportSelected()
                    true
                }
                R.id.action_delete_selected -> {
                    confirmDeleteSelected()
                    true
                }
                else -> false
            }
        }

        // 选择态返回键:优先退选择态而不是关页(对齐 FragmentHistoryTabs —— 本页就是仿它做的)。
        // enabled 只在选择态为 true;不带 owner 之外的东西,跟着 viewLifecycleOwner 走。
        selectionBackCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                exitSelectionMode()
            }
        }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, selectionBackCallback)

        binding.viewPager.addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
            override fun onPageSelected(position: Int) {
                if (inSelectionMode) exitSelectionMode()
                if (position == FOLLOWING_TAB) {
                    binding.snapshotSearchInput.clearFocus()
                    hideKeyboard()
                }
                quotaBanner?.onTabSelected(position)
                updatePageActions()
            }
        })

        setupSearch()
        updatePageActions()
        observeBackfill()
    }

    private fun setupSearch() {
        val parts = LibraryFilterViews(requireContext())
        val row = binding.snapshotSearchFilters.chipRow
        searchSortChip = row.addLibraryToolbarChip("", ::openSearchFilters)
        searchReverseChip = row.addLibraryToolbarChip(getString(R.string.bookmark_chip_oldest_first)) {
            val current = search.value
            val next = if (current.filters.sort == SnapshotSort.OLDEST) SnapshotSort.NEWEST else SnapshotSort.OLDEST
            applySearch(current.copy(filters = current.filters.withSort(next)))
        }
        searchRandomChip = row.addLibraryToolbarChip(getString(R.string.bookmark_chip_random)) {
            val current = search.value
            applySearch(current.copy(filters = current.filters.withSort(SnapshotSort.RANDOM)))
        }
        searchFilterChip = row.addLibraryToolbarChip(getString(R.string.bookmark_chip_filter), ::openSearchFilters)
        searchResetChip = row.addLibraryToolbarChip(getString(R.string.bookmark_chip_clear)) {
            applySearch(search.value.clearConditions())
        }
        val fields = listOf(R.string.snapshot_search_work_id, R.string.snapshot_search_author_id)
        searchIdScopeGroup = parts.connectedGroup(fields.map { getString(it) }) { index ->
            pickSearchIdField(SnapshotIdField.entries[index])
        }.also { binding.snapshotSearchIdScope.addView(it.view) }

        binding.snapshotSearchInput.setText(search.value.text)
        binding.snapshotSearchInput.setOnFocusChangeListener { _, focused ->
            if (focused) binding.appBar.setExpanded(true, false)
        }
        binding.snapshotSearchInput.doAfterTextChanged { editable ->
            val text = editable?.toString()?.trim().orEmpty()
            if (text != search.value.text) search.value = search.value.copy(text = text, idField = null)
            updateSearchControls()
        }
        binding.snapshotSearchInput.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            hideKeyboard()
            binding.snapshotSearchInput.clearFocus()
            true
        }
        binding.snapshotSearchClear.setOnClickListener { binding.snapshotSearchInput.text?.clear() }
    }

    private fun openSearchFilters() {
        if (searchFilterDialog != null || inSelectionMode || deletingSnapshots) return
        val cards = (currentSnapshotTab() as? SnapshotListFragment)?.cachedCards() ?: return
        hideKeyboard()
        binding.snapshotSearchInput.clearFocus()
        searchFilterDialog = SnapshotFilterSheet(requireContext(), search.value, cards).show(
            toolbar = binding.toolbar,
            onChange = ::applySearch,
            onDismiss = { searchFilterDialog = null },
        )
    }

    private fun applySearch(next: SnapshotSearch) {
        val textChanged = next.text != search.value.text
        search.value = next
        if (textChanged) binding.snapshotSearchInput.setText(next.text)
        updateSearchControls()
    }

    private fun pickSearchIdField(field: SnapshotIdField) {
        search.value = search.value.copy(idField = field)
        hideKeyboard()
        binding.snapshotSearchInput.clearFocus()
        updateSearchControls()
    }

    internal fun onSnapshotResultsChanged(tab: SnapshotListFragment) {
        if (_binding == null || currentSnapshotTab() !== tab) return
        if (activeSelectionTab === tab && selectionPurpose == SelectionPurpose.DELETE &&
            tab.ambiguousSearchId && search.value.idField == null
        ) {
            exitSelectionMode()
        } else {
            updateSearchControls()
        }
    }

    private fun updateSearchControls() {
        val query = search.value
        val tab = currentSnapshotTab() as? SnapshotListFragment
        val result = tab?.takeIf { it.renderedSearch == query }
        val ambiguous = result?.ambiguousSearchId == true
        val needsIdField = ambiguous && query.idField == null
        val canEdit = !inSelectionMode && !deletingSnapshots
        val showSearch = binding.viewPager.currentItem != FOLLOWING_TAB
        binding.snapshotSearchPanel.isVisible = showSearch && (!inSelectionMode || query.text.isNotEmpty())
        binding.snapshotSearchInput.isEnabled = canEdit
        binding.snapshotSearchClear.isVisible = canEdit && !binding.snapshotSearchInput.text.isNullOrEmpty()
        binding.snapshotSearchFilters.root.isVisible = canEdit
        val sort = query.filters.sort
        val ready = tab?.cachedCards() != null
        searchSortChip?.apply {
            isEnabled = ready
            text = sort.toolbarLabel(context)
            isActivated = sort != SnapshotSort.NEWEST
        }
        searchReverseChip?.isActivated = sort == SnapshotSort.OLDEST
        searchRandomChip?.isActivated = sort == SnapshotSort.RANDOM
        val filters = query.activeConditionCount
        searchFilterChip?.apply {
            isEnabled = ready
            text = if (filters > 0) getString(R.string.bookmark_chip_filter_count, filters) else getString(R.string.bookmark_chip_filter)
            isActivated = filters > 0
        }
        searchResetChip?.isVisible = query.hasConditions

        val error = query.queryError
        binding.snapshotSearchCount.isVisible = !inSelectionMode && (error != null || (query.hasConditions && result != null))
        binding.snapshotSearchCount.setTextColor(
            ContextCompat.getColor(requireContext(), if (error == null) R.color.v3_text_2 else R.color.v3_danger),
        )
        binding.snapshotSearchCount.text = when {
            error != null -> queryErrorText(error)
            needsIdField -> getString(R.string.snapshot_search_pick_id)
            result != null -> getString(R.string.snapshot_search_count, result.displayedCount())
            else -> ""
        }
        binding.snapshotSearchIdScope.isVisible = canEdit && (ambiguous || query.idField != null)
        searchIdScopeGroup?.select(query.idField?.ordinal ?: -1)
        binding.toolbar.menu.findItem(R.id.action_batch_delete)?.isEnabled =
            canEdit && (!showSearch || (!needsIdField && result?.hasItems(includeAuto = true) == true))
    }

    private fun queryErrorText(error: BooleanQueryError): String = when (error) {
        BooleanQueryError.UNMATCHED_PAREN -> getString(R.string.library_query_error_paren)
        BooleanQueryError.UNEXPECTED_OPERATOR -> getString(R.string.library_query_error_operator)
        BooleanQueryError.EMPTY_GROUP -> getString(R.string.library_query_error_empty_group)
        BooleanQueryError.TOO_MANY_TERMS -> getString(R.string.library_query_error_too_many_terms, BooleanQueryParser.MAX_TERMS)
    }

    /**
     * 补齐收藏快照的进度条：有一轮时显示，点开进度页。补齐每生成一件，列表要能看到它 ——
     * 防抖 1.5 秒再重读，几十件连着生成时不至于每两秒整页重排一次。
     */
    private fun observeBackfill() {
        val ctx = requireContext()
        val onBar = ceui.pixiv.ui.common.ToolbarThemeColors.foreground(ctx)
        binding.snapshotBackfillStripTitle.setTextColor(onBar)
        binding.snapshotBackfillStripValue.setTextColor(onBar)
        binding.snapshotBackfillStripChevron.imageTintList = ColorStateList.valueOf(onBar)
        binding.snapshotBackfillStrip.background = RippleDrawable(
            ColorStateList.valueOf(V3Palette.withAlpha(onBar, 0.2f)),
            null,
            GradientDrawable().apply {
                cornerRadius = resources.displayMetrics.density * 12
                setColor(Color.WHITE)
            },
        )
        binding.snapshotBackfillStrip.setOnClickListener { openBackfill() }

        val backfill = pixivActionQueue.snapshotBackfill
        var lastDone: Int? = null
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                backfill.state.collect { state ->
                    val run = state.run
                    hasBackfill = run != null
                    binding.snapshotBackfillStrip.isVisible = hasBackfill && binding.viewPager.currentItem != FOLLOWING_TAB
                    if (run != null) {
                        val status = when (state.phase) {
                            SnapshotBackfillPhase.RUNNING -> R.string.snapshot_backfill_status_running
                            SnapshotBackfillPhase.FINISHED -> R.string.snapshot_backfill_status_finished
                            SnapshotBackfillPhase.PAUSED,
                            SnapshotBackfillPhase.PAUSED_LOW_STORAGE -> R.string.snapshot_backfill_status_paused
                            else -> R.string.snapshot_backfill_status_waiting
                        }
                        binding.snapshotBackfillStripValue.text = getString(
                            R.string.snapshot_backfill_strip_value, run.settled, run.discovered, getString(status),
                        )
                    }
                    val done = run?.done
                    if (lastDone != null && done != null && done != lastDone) scheduleBackfillReload()
                    lastDone = done
                }
            }
        }
    }

    private var backfillReload: Job? = null

    private fun scheduleBackfillReload() {
        // 合并这段时间内完成的作品，连续补齐也不会一直推迟刷新。
        if (backfillReload?.isActive == true) return
        backfillReload = viewLifecycleOwner.lifecycleScope.launch {
            delay(1_500)
            reloadAllTabs(resetScroll = false)
        }
    }

    private fun openBackfill() {
        startActivity(
            Intent(requireContext(), TemplateActivity::class.java)
                .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.SNAPSHOT_BACKFILL.key)
                .putExtra("hideStatusBar", false)
        )
    }

    override fun onResume() {
        super.onResume()
        // FragmentPagerAdapter 重建后可能复用旧 Fragment，回调要重新挂到实际实例上。
        childFragmentManager.fragments
            .filterIsInstance<SnapshotListFragment>()
            .forEach { quotaBanner?.attach(it) }
        quotaBanner?.onResumed(binding.viewPager.currentItem)
        updatePageActions()
    }

    private fun updatePageActions() {
        val artworkPage = binding.viewPager.currentItem != FOLLOWING_TAB
        val menu = binding.toolbar.menu
        menu.setGroupVisible(R.id.group_normal, !inSelectionMode)
        menu.findItem(R.id.action_more)?.isVisible = artworkPage && !inSelectionMode
        menu.findItem(R.id.action_import_snapshot)?.setShowAsAction(
            if (artworkPage) MenuItem.SHOW_AS_ACTION_IF_ROOM else MenuItem.SHOW_AS_ACTION_ALWAYS,
        )
        binding.snapshotBackfillStrip.isVisible = artworkPage && hasBackfill
        updateSearchControls()
    }

    override fun onDestroyView() {
        searchFilterDialog?.dismiss()
        searchFilterDialog = null
        searchSortChip = null
        searchReverseChip = null
        searchRandomChip = null
        searchFilterChip = null
        searchResetChip = null
        searchIdScopeGroup = null
        followingFiles.dismissDialogs()
        exitSelectionMode()
        quotaBanner = null
        super.onDestroyView()
        _binding = null
    }

    private fun currentSnapshotTab(): Fragment? {
        val pos = binding.viewPager.currentItem
        val tag = "android:switcher:${binding.viewPager.id}:$pos"
        return childFragmentManager.findFragmentByTag(tag)
    }

    private fun enterSelectionMode(purpose: SelectionPurpose) {
        if (inSelectionMode) return
        val tab = currentSnapshotTab() ?: return
        when (tab) {
            is FollowingSnapshotFragment -> {
                if (!tab.enterSelectionMode()) {
                    val message = if (SessionManager.loggedInUid <= 0L) {
                        R.string.snapshot_following_sign_in
                    } else {
                        R.string.snapshot_following_no_history
                    }
                    Common.showToast(getString(message))
                    return
                }
                tab.onSelectionCountChanged = { refreshSelectionToolbar() }
            }
            is SnapshotListFragment -> {
                val includeAuto = purpose == SelectionPurpose.DELETE
                if (tab.renderedSearch != search.value) return
                if (includeAuto && (deletingSnapshots || (tab.ambiguousSearchId && search.value.idField == null))) return
                if (!tab.hasItems(includeAuto)) {
                    Common.showToast(getString(R.string.snapshot_empty))
                    return
                }
                tab.enterSelectionMode(includeAuto)
                tab.onSelectionCountChanged = { refreshSelectionToolbar() }
            }
            else -> return
        }
        inSelectionMode = true
        binding.snapshotSearchInput.clearFocus()
        hideKeyboard()
        selectionPurpose = purpose
        activeSelectionTab = tab
        selectionBackCallback.isEnabled = true
        applySelectionToolbar()
    }

    private fun exitSelectionMode() {
        if (!inSelectionMode) return
        inSelectionMode = false
        selectionBackCallback.isEnabled = false
        selectionPurpose = null
        when (val tab = activeSelectionTab) {
            is FollowingSnapshotFragment -> {
                tab.onSelectionCountChanged = null
                tab.exitSelectionMode()
            }
            is SnapshotListFragment -> {
                tab.onSelectionCountChanged = null
                tab.exitSelectionMode()
            }
        }
        activeSelectionTab = null
        restoreNormalToolbar()
    }

    private fun applySelectionToolbar() {
        val menu = binding.toolbar.menu
        menu.setGroupVisible(R.id.group_normal, false)
        menu.setGroupVisible(R.id.group_selection, true)
        menu.findItem(R.id.action_export_selected)?.isVisible = selectionPurpose != SelectionPurpose.DELETE
        menu.findItem(R.id.action_delete_selected)?.isVisible = selectionPurpose != SelectionPurpose.EXPORT
        tintMenuIconsWhite()
        val onBar = ceui.pixiv.ui.common.ToolbarThemeColors.foreground(requireContext())
        binding.toolbar.navigationIcon =
            ContextCompat.getDrawable(requireContext(), R.drawable.ic_close_black_24dp)
                ?.mutate()?.apply { setTint(onBar) }
        binding.toolbar.setNavigationOnClickListener { exitSelectionMode() }
        updateSearchControls()
        refreshSelectionToolbar()
    }

    private fun restoreNormalToolbar() {
        val menu = binding.toolbar.menu
        menu.setGroupVisible(R.id.group_selection, false)
        updatePageActions()
        tintMenuIconsWhite()
        binding.toolbarTitle.text = getString(R.string.snapshot_manager_title)
        binding.toolbar.navigationIcon =
            ContextCompat.getDrawable(requireContext(), R.drawable.ic_toolbar_back_24)
        binding.toolbar.setNavigationOnClickListener { requireActivity().finish() }
    }

    private fun toggleSelectAll() {
        when (val tab = activeSelectionTab) {
            is FollowingSnapshotFragment -> tab.toggleSelectAll()
            is SnapshotListFragment -> tab.toggleSelectAll()
        }
        refreshSelectionToolbar()
    }

    private fun refreshSelectionToolbar() {
        val tab = activeSelectionTab
        val (count, allSelected) = when (tab) {
            is FollowingSnapshotFragment -> tab.selectedCount() to tab.isAllSelected()
            is SnapshotListFragment -> tab.selectedCount() to tab.isAllSelected()
            else -> return
        }
        binding.toolbarTitle.text = getString(R.string.snapshot_selected_count, count)
        val menu = binding.toolbar.menu
        menu.findItem(R.id.action_export_selected)?.isEnabled = count > 0
        menu.findItem(R.id.action_delete_selected)?.isEnabled = count > 0
        menu.findItem(R.id.action_select_all_toggle)?.apply {
            val selectable = (tab as? SnapshotListFragment)?.selectableCount()
            isEnabled = selectable == null || selectable > 0
            setIcon(if (allSelected) R.drawable.ic_deselect_24 else R.drawable.ic_select_all_24)
            icon?.mutate()?.setTint(ceui.pixiv.ui.common.ToolbarThemeColors.foreground(requireContext()))
            title = when {
                allSelected -> getString(R.string.bulk_select_clear_all)
                selectable != null && search.value.hasConditions -> getString(R.string.snapshot_search_select_all, selectable)
                else -> getString(R.string.bulk_select_select_all)
            }
        }
    }

    private fun confirmDeleteSelected() {
        val tab = activeSelectionTab
        if (tab is FollowingSnapshotFragment) {
            followingFiles.confirmDelete(tab.selectedRecords())
            return
        }
        if (deletingSnapshots || tab !is SnapshotListFragment || tab.renderedSearch != search.value) return
        val items = tab.selectedCards()
        if (items.isEmpty()) return
        WitDialog.MessageDialogBuilder(requireContext())
            .setTitle(R.string.snapshot_batch_delete)
            .setMessage(getString(R.string.snapshot_batch_delete_confirm, items.size))
            .addAction(R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .addAction(0, R.string.snapshot_delete, WitDialogAction.ACTION_PROP_NEGATIVE) { dialog, _ ->
                dialog.dismiss()
                deleteSnapshots(items)
            }
            .show()
    }

    private fun deleteSnapshots(items: List<SnapshotCard>) {
        if (deletingSnapshots) return
        val appContext = requireContext().applicationContext
        val progress = showSnapshotLoadingDialog(getString(R.string.snapshot_batch_deleting))
        deletingSnapshots = true
        exitSelectionMode()
        lifecycleScope.launch {
            try {
                val counts = withContext(Dispatchers.IO) {
                    val counts = IntArray(SnapshotDeleteResult.entries.size)
                    items.forEach { card ->
                        val outcome = try {
                            SnapshotRepository.deleteSelected(appContext, card)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.w(e, "[Snapshot] delete failed, id=%s", card.snapshotId)
                            SnapshotDeleteResult.FAILED
                        }
                        counts[outcome.ordinal]++
                    }
                    counts
                }
                reloadAllTabs(resetScroll = false, reflow = true)
                Common.showToast(
                    appContext.getString(
                        R.string.snapshot_batch_delete_result,
                        counts[SnapshotDeleteResult.DELETED.ordinal],
                        counts[SnapshotDeleteResult.SKIPPED.ordinal],
                        counts[SnapshotDeleteResult.FAILED.ordinal],
                    )
                )
            } finally {
                if (progress.isShowing) progress.dismiss()
                deletingSnapshots = false
                if (_binding != null) updateSearchControls()
            }
        }
    }

    private fun tintMenuIconsWhite() {
        val onBar = ceui.pixiv.ui.common.ToolbarThemeColors.foreground(requireContext())
        val menu = binding.toolbar.menu
        for (i in 0 until menu.size()) {
            menu.getItem(i)?.icon?.mutate()?.setTint(onBar)
        }
    }

    private fun exportSelected() {
        val tab = activeSelectionTab
        if (tab is FollowingSnapshotFragment) {
            followingFiles.launchExport(tab.selectedRecords())
            return
        }
        val items = (tab as? SnapshotListFragment)?.selectedSnapshots() ?: return
        if (items.isEmpty()) return
        if (items.size == 1) {
            // 只选一个时保持原有 CreateDocument 单文件导出体验。
            val summary = items.first()
            pendingSingleExportId = summary.manifest.snapshotId
            singleExportLauncher.launch(summary.manifest.safeExportFileName())
        } else {
            exportFolderLauncher.launch(null)
        }
    }

    private fun exportSelectedToFolder(uri: android.net.Uri) {
        val tab = activeSelectionTab as? SnapshotListFragment ?: return
        val items = tab.selectedSnapshots()
        if (items.isEmpty()) return
        val dialog = showSnapshotLoadingDialog(getString(R.string.snapshot_exporting))
        // 批量导出是秒级 IO；循环里再 requireContext() 的话，中途转屏 detach 会抛 ISE，
        // 表现成「导了一半突然失败」。开工前取一次 application context 即可。
        val appContext = requireContext().applicationContext
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    items.forEach { SnapshotRepository.exportToDirectory(appContext, it.manifest.snapshotId, uri) }
                }
                Common.showToast(appContext.getString(R.string.snapshot_export_success))
                exitSelectionMode()
            } catch (e: Exception) {
                Common.showToast(appContext.getString(R.string.snapshot_export_failed, e.message ?: ""))
            } finally {
                if (dialog.isShowing) dialog.dismiss()
            }
        }
    }

    private fun importSnapshots(uris: List<android.net.Uri>) {
        val dialog = showSnapshotLoadingDialog(getString(R.string.snapshot_importing))
        // 同 exportSelectedToFolder：多文件导入期间可能转屏，循环里不再碰 fragment。
        val appContext = requireContext().applicationContext
        lifecycleScope.launch {
            var success = 0
            var failed = 0
            try {
                withContext(Dispatchers.IO) {
                    uris.forEach { uri ->
                        try {
                            SnapshotRepository.import(appContext, uri)
                            success++
                        } catch (e: Exception) {
                            // 结果只有一个「成功 N / 失败 M」的计数，不落日志就完全无从诊断。
                            Timber.w(e, "[Snapshot] import failed, uri=%s", uri)
                            failed++
                        }
                    }
                }
            } finally {
                if (dialog.isShowing) dialog.dismiss()
            }
            Common.showToast(appContext.getString(R.string.snapshot_import_multi_result, success, failed))
            // 无论导入成功或失败，都重读磁盘并回顶：列表与磁盘状态对齐，新卡插到顶部（提交是增量的，带插入动画）。
            reloadAllTabs(resetScroll = true)
        }
    }

    /**
     * [resetScroll] 用于导入后回顶露出新快照；[reflow] 用于批量删除后留在当前位置并重排瀑布流列，
     * 避免把补齐暂缓的新表头直接插到旧锚点上方。例行刷新与后台补齐两者都传 false。
     */
    private fun reloadAllTabs(resetScroll: Boolean, reflow: Boolean = false) {
        childFragmentManager.fragments
            .filterIsInstance<SnapshotListFragment>()
            .forEach { it.reload(resetScroll = resetScroll, reflow = reflow) }
    }

    companion object {
        private const val FOLLOWING_TAB = 3
        private const val STATE_SEARCH_TEXT = "snapshot_search_text"
        private const val STATE_SEARCH_ID_FIELD = "snapshot_search_id_field"
        private const val STATE_SEARCH_FILTERS = "snapshot_search_filters"
        const val ARG_SNAPSHOT_ID = "snapshotId"
        const val ARG_SNAPSHOT_IS_AUTO = "snapshotIsAuto"
    }
}
