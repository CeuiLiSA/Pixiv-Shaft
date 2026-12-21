package ceui.pixiv.ui.folder

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import ceui.lisa.R
import ceui.pixiv.db.folder.FolderItemPreview
import ceui.pixiv.db.folder.FolderMaterial
import ceui.pixiv.db.folder.FolderOverviewFilter
import ceui.pixiv.db.folder.FolderSortMode
import ceui.pixiv.db.folder.UserFolderRepository
import ceui.pixiv.db.folder.UserFolderSummary
import ceui.pixiv.ui.artlist.ArtlistNavigation
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.IconButton
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pillButton
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.sectionLabel
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.widget.WitLiquidGlassLayout
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import dagger.hilt.android.AndroidEntryPoint
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.launch

private val FOLDER_BG = ceui.pixiv.witstudio.R.color.wit_bg
private val FOLDER_TEXT_1 = ceui.pixiv.witstudio.R.color.wit_text_1
private val FOLDER_TEXT_2 = ceui.pixiv.witstudio.R.color.wit_text_2
private val FOLDER_TEXT_3 = ceui.pixiv.witstudio.R.color.wit_text_3

/**
 * 统一自定义文件夹总览页（#1463，路由 [ceui.pixiv.ui.navigation.TemplateRoute.FOLDERS]）。
 *
 * 采用 React Bits 风格 3D 拟物化文件夹卡片网格：
 * - 单击闭合文件夹：物理弹簧翻折前盖 `-64°` 并扇形弹开最多 5 张真实预览卡，同时在卡底浮现「打开文件夹 ›」胶囊；
 * - 单击弹出的任意预览卡：直接跳入对应画师主页 / 画单详情 / 收藏标签库；
 * - 再次点击已展开文件夹本体或「打开文件夹 ›」：进入 [FolderDetailFragment]；
 * - 长按或点击 `⋯`：展开液态玻璃菜单（打开 / 添加内容 / 编辑外观 / 上移 / 下移 / 删除）；
 * - 系统返回键优先收起已展开的文件夹，再退出页面。
 */
@AndroidEntryPoint
class FoldersFragment : Fragment() {

    @Inject
    lateinit var repository: UserFolderRepository

    private val viewModel: FoldersViewModel by viewModels()

    private lateinit var glassRoot: WitLiquidGlassLayout
    private lateinit var topBar: LinearLayout
    private lateinit var subtitleView: TextView
    private lateinit var sortBtn: IconButton
    private lateinit var filterRow: LinearLayout
    private lateinit var filterAllChip: TextView
    private lateinit var filterArtistsChip: TextView
    private lateinit var filterCollectionsChip: TextView
    private lateinit var unfiledChip: TextView
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var initialLoadingView: ProgressBar
    private lateinit var emptyStateScroll: ScrollView
    private lateinit var filteredEmptyView: TextView
    private lateinit var fabView: TextView

    private lateinit var adapter: FolderGridAdapter
    private var latestState: FoldersUiState = FoldersUiState()
    private val creatingPresets = HashSet<Int>()

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (latestState.openFolderId != null) {
                viewModel.setOpenFolder(null)
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)

        glassRoot = WitLiquidGlassLayout(ctx).apply {
            setBackgroundColor(ctx.color(FOLDER_BG))
            clipChildren = false
            clipToPadding = false
        }

        val pageCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        glassRoot.addView(pageCol, FrameLayout.LayoutParams(-1, -1))

        // 1. 顶部 V3 栏
        topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(6), ctx.dp(6), ctx.dp(8), ctx.dp(6))
        }
        val backBtn = IconButton(
            ctx,
            R.drawable.ic_v3_chevron_left_24,
            ctx.getString(R.string.folders_cd_back),
        ).apply {
            setOnClickListener {
                if (latestState.openFolderId != null) {
                    viewModel.setOpenFolder(null)
                } else {
                    activity?.finish()
                }
            }
        }
        val titleCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(
            ctx.label(ctx.getString(R.string.folders_title), 21f, 800, ctx.color(FOLDER_TEXT_1)).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(-1, -2),
        )
        subtitleView = ctx.label(ctx.getString(R.string.folders_subtitle_empty), 12f, 500, ctx.color(FOLDER_TEXT_2)).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(subtitleView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) })

        sortBtn = IconButton(
            ctx,
            R.drawable.ic_v3_sort_24,
            ctx.getString(R.string.folders_sort_title),
        ).apply {
            setOnClickListener { showSortMenu(it) }
        }
        val createBtn = IconButton(
            ctx,
            R.drawable.ic_v3_folder_add_24,
            ctx.getString(R.string.folders_new),
        ).apply {
            setOnClickListener { openCreateEditor() }
        }

        topBar.addView(backBtn, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
        topBar.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.dp(4) })
        topBar.addView(sortBtn, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
        topBar.addView(createBtn, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
        pageCol.addView(topBar, LinearLayout.LayoutParams(-1, -2))

        // 2. 横滑筛选胶囊条
        val filterScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(ctx.dp(16), ctx.dp(4), ctx.dp(16), ctx.dp(8))
            clipToPadding = false
        }
        filterRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        filterAllChip = createFilterChip(ctx, ctx.getString(R.string.folders_filter_all)) {
            viewModel.setFilter(FolderOverviewFilter.ALL)
        }
        filterArtistsChip = createFilterChip(ctx, ctx.getString(R.string.folders_filter_artists)) {
            viewModel.setFilter(FolderOverviewFilter.HAS_ARTISTS)
        }
        filterCollectionsChip = createFilterChip(ctx, ctx.getString(R.string.folders_filter_collections)) {
            viewModel.setFilter(FolderOverviewFilter.HAS_COLLECTIONS)
        }
        unfiledChip = createFilterChip(ctx, "") {
            WitHaptics.selection(it)
            FolderNavigation.openUnfiledFollowingArtists(ctx)
        }.apply { isVisible = false }

        listOf(filterAllChip, filterArtistsChip, filterCollectionsChip, unfiledChip).forEachIndexed { idx, chip ->
            filterRow.addView(
                chip,
                LinearLayout.LayoutParams(-2, ctx.dp(38)).apply {
                    if (idx > 0) marginStart = ctx.dp(8)
                },
            )
        }
        filterScroll.addView(filterRow, ViewGroup.LayoutParams(-2, -2))
        pageCol.addView(filterScroll, LinearLayout.LayoutParams(-1, -2))

        // 3. 主内容舞台（网格 + 交互空态 + 筛选无结果提示）
        val contentStage = FrameLayout(ctx).apply {
            clipChildren = false
            clipToPadding = false
        }

        val spanCount = computeSpanCount(ctx)
        adapter = FolderGridAdapter(
            palette = palette,
            onToggleOpen = { summary, nowOpen ->
                viewModel.setOpenFolder(if (nowOpen) summary.id else null)
            },
            onOpenDetail = { summary ->
                FolderNavigation.openFolderDetail(ctx, summary.id)
            },
            onPreviewCardClick = { preview ->
                FolderNavigation.openPreview(ctx, preview)
            },
            onMoreClick = { anchor, summary ->
                showFolderMenu(anchor, summary)
            },
        )

        recyclerView = RecyclerView(ctx).apply {
            layoutManager = GridLayoutManager(ctx, spanCount)
            this.adapter = this@FoldersFragment.adapter
            clipChildren = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(96))
        }
        contentStage.addView(recyclerView, FrameLayout.LayoutParams(-1, -1))

        initialLoadingView = ProgressBar(ctx).apply {
            isVisible = false
        }
        contentStage.addView(initialLoadingView, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        emptyStateScroll = buildInteractiveEmptyState(ctx, palette)
        contentStage.addView(emptyStateScroll, FrameLayout.LayoutParams(-1, -1))

        filteredEmptyView = ctx.label(
            ctx.getString(R.string.folders_detail_empty_filtered),
            14f,
            500,
            ctx.color(FOLDER_TEXT_2),
        ).apply {
            gravity = Gravity.CENTER
            isVisible = false
        }
        contentStage.addView(filteredEmptyView, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))

        // 统一把内容舞台包进 SwipeRefreshLayout：无论空态、离线失败还是有内容均可下拉刷新
        swipeRefresh = SwipeRefreshLayout(ctx).apply {
            clipChildren = false
            clipToPadding = false
            setColorSchemeColors(palette.primary)
            setOnChildScrollUpCallback { _, _ ->
                when {
                    recyclerView.isVisible -> recyclerView.canScrollVertically(-1)
                    emptyStateScroll.isVisible -> emptyStateScroll.canScrollVertically(-1)
                    else -> false
                }
            }
            setOnRefreshListener { viewModel.refresh(force = true) }
            addView(contentStage, ViewGroup.LayoutParams(-1, -1))
        }

        pageCol.addView(swipeRefresh, LinearLayout.LayoutParams(-1, 0, 1f))

        // 4. 底部悬浮 Extended FAB（空态隐藏，遵循「空态单主 CTA」原则）
        fabView = ctx.pillButton(
            text = ctx.getString(R.string.folders_new),
            primary = true,
            icon = R.drawable.ic_add_black_24dp,
        ) {
            openCreateEditor()
        }.apply {
            elevation = ctx.dpF(6f)
            isVisible = false
        }
        glassRoot.addView(
            fabView,
            FrameLayout.LayoutParams(-2, ctx.dp(50), Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = ctx.dp(18)
                bottomMargin = ctx.dp(20)
            },
        )

        // 全面屏安全区
        ViewCompat.setOnApplyWindowInsetsListener(glassRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.updatePadding(top = bars.top + ctx.dp(6))
            recyclerView.updatePadding(bottom = bars.bottom + ctx.dp(96))
            emptyStateScroll.updatePadding(bottom = bars.bottom + ctx.dp(24))
            (fabView.layoutParams as FrameLayout.LayoutParams).bottomMargin = bars.bottom + ctx.dp(20)
            fabView.requestLayout()
            insets
        }

        return glassRoot
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state -> renderState(state) }
                }
                launch {
                    viewModel.events.collect { event ->
                        when (event) {
                            is FoldersUiEvent.Toast -> {
                                val text = event.message?.takeIf { it.isNotBlank() }
                                    ?: getString(event.fallbackRes)
                                Toast.makeText(requireContext(), text, Toast.LENGTH_SHORT).show()
                            }
                            is FoldersUiEvent.OpenDetail -> {
                                FolderNavigation.openFolderDetail(requireContext(), event.folderId)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refresh(force = false)
        viewModel.refreshUnfiledCount()
    }

    private fun renderState(state: FoldersUiState) {
        latestState = state
        backCallback.isEnabled = state.openFolderId != null

        val ctx = requireContext()
        val palette = V3Palette.from(ctx)

        subtitleView.text = if (state.allFolders.isEmpty()) {
            ctx.getString(R.string.folders_subtitle_empty)
        } else {
            ctx.getString(R.string.folders_subtitle_stats, state.allFolders.size, state.totalDistinctItems)
        }

        styleFilterChip(filterAllChip, state.filter == FolderOverviewFilter.ALL, palette)
        styleFilterChip(filterArtistsChip, state.filter == FolderOverviewFilter.HAS_ARTISTS, palette)
        styleFilterChip(filterCollectionsChip, state.filter == FolderOverviewFilter.HAS_COLLECTIONS, palette)

        unfiledChip.isVisible = state.unfiledArtistCount > 0 && state.allFolders.isNotEmpty()
        if (unfiledChip.isVisible) {
            unfiledChip.text = ctx.getString(R.string.folders_filter_unfiled_artists, state.unfiledArtistCount)
            styleFilterChip(unfiledChip, selected = false, palette = palette, tonalAccent = true)
        }

        val hasAny = state.allFolders.isNotEmpty()
        val hasVisible = state.visibleFolders.isNotEmpty()
        val waitingFirstSync = !hasAny && !state.initialSyncDone && state.loggedIn
        swipeRefresh.isRefreshing = state.syncing && !waitingFirstSync
        initialLoadingView.isVisible = waitingFirstSync
        emptyStateScroll.isVisible = !hasAny && !waitingFirstSync
        recyclerView.isVisible = hasAny && hasVisible
        filteredEmptyView.isVisible = hasAny && !hasVisible
        fabView.isVisible = hasAny

        val gridItems = state.visibleFolders.map { summary ->
            FolderGridCellItem(summary = summary, isOpen = state.openFolderId == summary.id)
        }
        adapter.submitList(gridItems)
    }

    private fun openCreateEditor() {
        val ctx = requireContext()
        if (!latestState.loggedIn) {
            Toast.makeText(ctx, R.string.folders_login_required, Toast.LENGTH_SHORT).show()
            return
        }
        showFolderEditorSheet(ctx, viewLifecycleOwner.lifecycleScope) { name, desc, colorHex, material, reqId ->
            viewModel.createFolderResult(name, desc, colorHex, material, requestId = reqId)
                .onSuccess { created ->
                    if (isAdded) {
                        Toast.makeText(
                            ctx,
                            ctx.getString(R.string.folders_created_toast, created.name),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
        }
    }

    private fun showSortMenu(anchor: View) {
        val ctx = requireContext()
        val current = latestState.sortMode
        WitLiquidGlassMenu.show(glassRoot, anchor) {
            item(
                label = ctx.getString(R.string.folders_sort_custom),
                checked = current == FolderSortMode.CUSTOM,
            ) { viewModel.setSortMode(FolderSortMode.CUSTOM) }
            item(
                label = ctx.getString(R.string.folders_sort_recent),
                checked = current == FolderSortMode.RECENT_UPDATED,
            ) { viewModel.setSortMode(FolderSortMode.RECENT_UPDATED) }
            item(
                label = ctx.getString(R.string.folders_sort_most_items),
                checked = current == FolderSortMode.MOST_ITEMS,
            ) { viewModel.setSortMode(FolderSortMode.MOST_ITEMS) }
            item(
                label = ctx.getString(R.string.folders_sort_name),
                checked = current == FolderSortMode.NAME_ASC,
            ) { viewModel.setSortMode(FolderSortMode.NAME_ASC) }
        }
    }

    private fun showFolderMenu(anchor: View, summary: UserFolderSummary) {
        val ctx = requireContext()
        val ordered = latestState.allFolders
        val index = ordered.indexOfFirst { it.id == summary.id }
        val allowReorder = latestState.sortMode == FolderSortMode.CUSTOM &&
            latestState.filter == FolderOverviewFilter.ALL &&
            ordered.size > 1
        WitLiquidGlassMenu.show(glassRoot, anchor) {
            item(ctx.getString(R.string.folders_open), R.drawable.ic_v3_folder_24) {
                FolderNavigation.openFolderDetail(ctx, summary.id)
            }
            item(ctx.getString(R.string.folders_add_content), R.drawable.ic_add_black_24dp) {
                openAddContentForFolder(summary)
            }
            item(ctx.getString(R.string.folders_edit_appearance)) {
                showFolderEditorSheet(
                    context = ctx,
                    lifecycleScope = viewLifecycleOwner.lifecycleScope,
                    initial = summary.folder,
                    initialPreviews = summary.previewCards,
                    initialItemCount = summary.itemCount,
                ) { name, desc, colorHex, material, _ ->
                    viewModel.updateFolderResult(summary.id, name, desc, colorHex, material)
                        .onSuccess {
                            if (isAdded) {
                                Toast.makeText(ctx, R.string.folders_updated_toast, Toast.LENGTH_SHORT).show()
                            }
                        }
                }
            }
            if (allowReorder && index > 0) {
                item(ctx.getString(R.string.folders_move_up)) {
                    viewModel.moveFolder(summary.id, -1)
                }
            }
            if (allowReorder && index in 0 until ordered.lastIndex) {
                item(ctx.getString(R.string.folders_move_down)) {
                    viewModel.moveFolder(summary.id, +1)
                }
            }
            divider()
            item(
                label = ctx.getString(R.string.folders_delete),
                icon = R.drawable.ic_delete_black_24dp,
                destructive = true,
            ) {
                showDeleteFolderDialog(ctx, summary.name) {
                    viewModel.deleteFolder(summary.id) {
                        Toast.makeText(ctx, ctx.getString(R.string.folders_deleted_toast, summary.name), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun openAddContentForFolder(summary: UserFolderSummary) {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            // 立即用本地镜像成员秒开面板，零网络等待阻塞，同时后台静默刷新该文件夹详情
            val currentKeys = repository.listFolderItemKeys(summary.id)
            if (!isAdded) return@launch
            showFolderAddContentSheet(
                context = ctx,
                lifecycleScope = viewLifecycleOwner.lifecycleScope,
                repository = repository,
                folderId = summary.id,
                folderName = summary.name,
                existingItemKeys = currentKeys,
            ) { add, removeKeys ->
                viewModel.updateFolderItemsResult(summary.id, add, removeKeys)
            }
            repository.syncFolderDetail(summary.id)
        }
    }

    private fun buildInteractiveEmptyState(ctx: Context, palette: V3Palette): ScrollView {
        val scroll = ScrollView(ctx).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVisible = false
        }
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(ctx.dp(24), ctx.dp(24), ctx.dp(24), ctx.dp(48))
        }
        scroll.addView(col, ViewGroup.LayoutParams(-1, -2))

        // 可点击交互的 3D 示范文件夹
        val demoFolder = SkeuomorphicFolderView(ctx).apply {
            bindFolder(
                colorHex = "#5227FF",
                material = FolderMaterial.SOLID,
                tabBadgeText = "✦",
                previews = emptyList(),
                isOpen = false,
                animateStateChange = false,
            )
        }
        col.addView(demoFolder, LinearLayout.LayoutParams(ctx.dp(188), ViewGroup.LayoutParams.WRAP_CONTENT))

        col.addView(
            ctx.label(ctx.getString(R.string.folders_empty_title), 20f, 800, ctx.color(FOLDER_TEXT_1)).apply {
                gravity = Gravity.CENTER
                lineHeightRatio(1.3f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(18) },
        )
        col.addView(
            ctx.label(ctx.getString(R.string.folders_empty_desc), 14f, 400, ctx.color(FOLDER_TEXT_2)).apply {
                gravity = Gravity.CENTER
                lineHeightRatio(1.55f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) },
        )

        // 唯一主 CTA
        val primaryCta = ctx.pillButton(
            text = ctx.getString(R.string.folders_empty_cta),
            primary = true,
            icon = R.drawable.ic_v3_folder_add_24,
        ) {
            openCreateEditor()
        }
        col.addView(
            primaryCta,
            LinearLayout.LayoutParams(-2, ctx.dp(50)).apply { topMargin = ctx.dp(22) },
        )

        // 4 个一键预设推荐
        col.addView(
            ctx.sectionLabel(ctx.getString(R.string.folders_starter_label)),
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = ctx.dp(28) },
        )

        val presets = buildList {
            add(Triple(R.string.folders_preset_illustration, "#5227FF", FolderMaterial.SOLID))
            add(Triple(R.string.folders_preset_scenery, "#0EA5E9", FolderMaterial.GLASS))
            if (ArtlistNavigation.isAvailable()) {
                add(Triple(R.string.folders_preset_artlists, "#F59E0B", FolderMaterial.SOLID))
            }
            add(Triple(R.string.folders_preset_bookmarks, "#10B981", FolderMaterial.MATTE))
        }
        val gridRow1 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val gridRow2 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        presets.forEachIndexed { idx, (nameRes, hex, mat) ->
            val name = ctx.getString(nameRes)
            val cardBtn = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = ctx.dp(52)
                setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
                background = ctx.ripple(ctx.card(18), shape(ctx.dpF(18f), Color.WHITE))
                isClickable = true
                isFocusable = true
                pressScale(0.96f)
                setOnClickListener { btn ->
                    if (!creatingPresets.add(nameRes)) return@setOnClickListener
                    WitHaptics.confirm(btn)
                    if (!latestState.loggedIn) {
                        creatingPresets.remove(nameRes)
                        Toast.makeText(ctx, R.string.folders_login_required, Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    btn.isEnabled = false
                    btn.alpha = 0.6f
                    val reqId = UUID.randomUUID().toString()
                    viewLifecycleOwner.lifecycleScope.launch {
                        try {
                            viewModel.createFolderResult(name, "", hex, mat, requestId = reqId)
                                .onSuccess { created ->
                                    if (isAdded) {
                                        Toast.makeText(
                                            ctx,
                                            ctx.getString(R.string.folders_created_toast, created.name),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                }
                                .onFailure { err ->
                                    if (isAdded) {
                                        Toast.makeText(
                                            ctx,
                                            err.message ?: ctx.getString(R.string.folders_err_action_failed),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                }
                        } finally {
                            creatingPresets.remove(nameRes)
                            btn.isEnabled = true
                            btn.alpha = 1f
                        }
                    }
                }
            }
            cardBtn.addView(
                MiniSkeuomorphicFolderIcon(ctx).apply { bind(hex, mat, hasItems = true) },
                LinearLayout.LayoutParams(ctx.dp(32), ctx.dp(32)),
            )
            cardBtn.addView(
                ctx.label(name, 13f, 700, ctx.color(FOLDER_TEXT_1)).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.dp(8) },
            )
            val targetRow = if (idx < 2) gridRow1 else gridRow2
            targetRow.addView(
                cardBtn,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (idx % 2 == 1) marginStart = ctx.dp(10)
                },
            )
        }
        col.addView(gridRow1, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(12) })
        if (gridRow2.childCount > 0) {
            col.addView(gridRow2, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(10) })
        }

        return scroll
    }

    private fun createFilterChip(ctx: Context, text: String, onClick: (View) -> Unit): TextView =
        ctx.label(text, 13f, 600, ctx.color(FOLDER_TEXT_2)).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(38)
            setPadding(ctx.dp(14), ctx.dp(8), ctx.dp(14), ctx.dp(8))
            isClickable = true
            isFocusable = true
            pressScale(0.96f)
            setOnClickListener {
                WitHaptics.selection(it)
                onClick(it)
            }
        }

    private fun styleFilterChip(
        chip: TextView,
        selected: Boolean,
        palette: V3Palette,
        tonalAccent: Boolean = false,
    ) {
        val ctx = chip.context
        val bg = when {
            selected -> palette.pillPrimary(999f)
            tonalAccent -> palette.pillSecondary(999f, ctx.hairlinePx())
            else -> shape(999f, palette.cardFill, palette.cardHairline, ctx.hairlinePx())
        }
        chip.background = ctx.ripple(bg, shape(999f, Color.WHITE))
        chip.setTextColor(
            when {
                selected -> palette.onPrimary
                tonalAccent -> palette.textAccent
                else -> ctx.color(FOLDER_TEXT_2)
            },
        )
    }

    private fun computeSpanCount(ctx: Context): Int {
        val widthDp = ctx.resources.configuration.screenWidthDp
        return when {
            widthDp >= 900 -> 4
            widthDp >= 600 -> 3
            else -> 2
        }
    }

    companion object {
        @JvmStatic
        fun newInstance(): FoldersFragment = FoldersFragment()
    }
}

private data class FolderGridCellItem(
    val summary: UserFolderSummary,
    val isOpen: Boolean,
)

private class FolderGridAdapter(
    private val palette: V3Palette,
    private val onToggleOpen: (UserFolderSummary, Boolean) -> Unit,
    private val onOpenDetail: (UserFolderSummary) -> Unit,
    private val onPreviewCardClick: (FolderItemPreview) -> Unit,
    private val onMoreClick: (View, UserFolderSummary) -> Unit,
) : ListAdapter<FolderGridCellItem, FolderGridAdapter.Holder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val ctx = parent.context
        val card = FrameLayout(ctx).apply {
            clipChildren = false
            clipToPadding = false
            background = ctx.card(22)
            layoutParams = RecyclerView.LayoutParams(-1, -2).apply {
                setMargins(ctx.dp(6), ctx.dp(6), ctx.dp(6), ctx.dp(8))
            }
        }

        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(ctx.dp(10), ctx.dp(8), ctx.dp(10), ctx.dp(14))
        }
        card.addView(col, FrameLayout.LayoutParams(-1, -2))

        // 文件夹视觉舞台：将「打开文件夹 ›」胶囊叠放于前盖下方区域，展开/收起零高度跳变、绝不打断 3D 弹簧
        val folderStage = FrameLayout(ctx).apply {
            clipChildren = false
            clipToPadding = false
        }
        val folderView = SkeuomorphicFolderView(ctx)
        folderStage.addView(
            folderView,
            FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val openPill = ctx.label(ctx.getString(R.string.folders_open_with_arrow), 12f, 700, palette.onPrimary).apply {
            gravity = Gravity.CENTER
            setPadding(ctx.dp(14), ctx.dp(6), ctx.dp(14), ctx.dp(6))
            background = ctx.ripple(palette.pillPrimary(999f), shape(999f, Color.WHITE))
            elevation = ctx.dpF(4f)
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            visibility = View.GONE
            alpha = 0f
        }
        folderStage.addView(
            openPill,
            FrameLayout.LayoutParams(-2, ctx.dp(32), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = ctx.dp(6)
            },
        )
        col.addView(
            folderStage,
            LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(6)
            },
        )

        val titleView = ctx.label("", 15f, 700, ctx.color(FOLDER_TEXT_1)).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(
            titleView,
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = ctx.dp(8)
            },
        )

        val metaView = ctx.label("", 12f, 500, ctx.color(FOLDER_TEXT_2)).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(
            metaView,
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = ctx.dp(2)
            },
        )

        val moreBtn = IconButton(
            ctx,
            ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert,
            ctx.getString(R.string.folders_cd_more),
        )
        card.addView(
            moreBtn,
            FrameLayout.LayoutParams(ctx.dp(44), ctx.dp(44), Gravity.TOP or Gravity.END),
        )

        return Holder(card, folderView, openPill, titleView, metaView, moreBtn)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val cell = getItem(position)
        val summary = cell.summary
        val ctx = holder.itemView.context

        val wasSameFolder = holder.boundFolderId == summary.id
        val openStateChanged = wasSameFolder && holder.boundIsOpen != cell.isOpen
        holder.boundFolderId = summary.id
        holder.boundIsOpen = cell.isOpen

        // 展开态平滑抬升 Z 层级并点亮同色微光边框，使扇形卡片与聚焦卡从网格中脱颖而出
        val targetZ = if (cell.isOpen) ctx.dpF(12f) else 0f
        if (openStateChanged && motionEnabled()) {
            holder.itemView.animate().translationZ(targetZ).setDuration(220L).start()
        } else {
            holder.itemView.animate().cancel()
            holder.itemView.translationZ = targetZ
        }
        holder.itemView.background = if (cell.isOpen) {
            val accent = FolderColorPresets.parseHexOrNull(summary.colorHex) ?: palette.primary
            shape(
                ctx.dpF(22f),
                palette.cardFill,
                FolderColorPalette.withAlpha(accent, if (palette.isDark) 0.55f else 0.42f),
                ctx.dpF(1.5f).toInt().coerceAtLeast(ctx.hairlinePx()),
            )
        } else {
            ctx.card(22)
        }

        holder.folderView.bindFolder(
            colorHex = summary.colorHex,
            material = summary.material,
            tabBadgeText = summary.itemCount.toString(),
            previews = summary.previewCards,
            isOpen = cell.isOpen,
            animateStateChange = wasSameFolder,
        )
        holder.folderView.onOpenStateChanged = { nowOpen ->
            onToggleOpen(summary, nowOpen)
        }
        holder.folderView.onOpenFolderBodyClick = {
            onOpenDetail(summary)
        }
        holder.folderView.onPreviewCardClick = { preview ->
            onPreviewCardClick(preview)
        }
        holder.folderView.onFolderLongClick = { anchor ->
            onMoreClick(anchor, summary)
        }

        bindOpenPill(holder.openPill, open = cell.isOpen, animate = openStateChanged && motionEnabled())
        holder.openPill.setOnClickListener {
            WitHaptics.selection(it)
            onOpenDetail(summary)
        }

        val metaText = formatFolderCompositionShort(ctx, summary)
        holder.folderView.contentDescription = "${summary.name}, $metaText"
        holder.titleView.text = summary.name
        holder.metaView.text = metaText
        // 点击标题/副标题区一键直达详情，消除卡片底半部死区；长按卡片任意区域同样呼出操作菜单
        val openDirect = View.OnClickListener {
            WitHaptics.selection(it)
            onOpenDetail(summary)
        }
        val openMenuLong = View.OnLongClickListener { view ->
            WitHaptics.longPress(view)
            onMoreClick(view, summary)
            true
        }
        holder.titleView.setOnClickListener(openDirect)
        holder.metaView.setOnClickListener(openDirect)
        holder.itemView.setOnClickListener(openDirect)
        holder.titleView.setOnLongClickListener(openMenuLong)
        holder.metaView.setOnLongClickListener(openMenuLong)
        holder.itemView.setOnLongClickListener(openMenuLong)
        holder.moreBtn.setOnClickListener { onMoreClick(it, summary) }
    }

    private fun bindOpenPill(pill: TextView, open: Boolean, animate: Boolean) {
        pill.animate().cancel()
        val shiftPx = pill.context.dpF(8f)
        if (!animate) {
            pill.visibility = if (open) View.VISIBLE else View.GONE
            pill.alpha = if (open) 1f else 0f
            pill.scaleX = if (open) 1f else 0.86f
            pill.scaleY = if (open) 1f else 0.86f
            pill.translationY = if (open) 0f else shiftPx
            return
        }
        if (open) {
            if (pill.visibility != View.VISIBLE) {
                pill.alpha = 0f
                pill.scaleX = 0.86f
                pill.scaleY = 0.86f
                pill.translationY = shiftPx
                pill.visibility = View.VISIBLE
            }
            pill.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationY(0f)
                .setStartDelay(70L)
                .setDuration(240L)
                .setInterpolator(OvershootInterpolator(1.35f))
                .withEndAction(null)
                .start()
        } else if (pill.visibility == View.VISIBLE) {
            pill.animate()
                .alpha(0f)
                .scaleX(0.88f)
                .scaleY(0.88f)
                .translationY(shiftPx)
                .setStartDelay(0L)
                .setDuration(140L)
                .setInterpolator(null)
                .withEndAction { pill.visibility = View.GONE }
                .start()
        }
    }

    class Holder(
        root: View,
        val folderView: SkeuomorphicFolderView,
        val openPill: TextView,
        val titleView: TextView,
        val metaView: TextView,
        val moreBtn: IconButton,
    ) : RecyclerView.ViewHolder(root) {
        var boundFolderId: Long = -1L
        var boundIsOpen: Boolean = false
    }

    companion object {
        /** 始终返回非空 payload，确保 RecyclerView 原位复用同一 ViewHolder，3D 弹簧与胶囊动效不被交叉淡入打断。 */
        private val PAYLOAD_IN_PLACE = Any()
        private val DIFF = object : DiffUtil.ItemCallback<FolderGridCellItem>() {
            override fun areItemsTheSame(a: FolderGridCellItem, b: FolderGridCellItem): Boolean =
                a.summary.id == b.summary.id

            override fun areContentsTheSame(a: FolderGridCellItem, b: FolderGridCellItem): Boolean =
                a == b

            override fun getChangePayload(a: FolderGridCellItem, b: FolderGridCellItem): Any = PAYLOAD_IN_PLACE
        }
    }
}
