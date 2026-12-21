package ceui.pixiv.ui.library

import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.databinding.FragmentBookmarkLibraryBinding
import ceui.lisa.databinding.ItemFollowingFolderShelfBinding
import ceui.lisa.utils.Params
import ceui.pixiv.actions.PixivActionQueue
import ceui.pixiv.db.folder.FolderBadge
import ceui.pixiv.db.folder.FolderItemSnapshot
import ceui.pixiv.db.folder.FolderMaterial
import ceui.pixiv.db.folder.UserFolderRepository
import ceui.pixiv.db.folder.UserFolderSummary
import ceui.pixiv.db.mirror.BookmarkMirrorService
import ceui.pixiv.db.mirror.BookmarkShelf
import ceui.pixiv.db.mirror.FollowingFolderFilter
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.db.mirror.MirrorRestrict
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.UserFeedFragment
import ceui.pixiv.ui.common.UserFeedItem
import ceui.pixiv.ui.folder.FolderNavigation
import ceui.pixiv.ui.folder.SkeuomorphicFolderView
import ceui.pixiv.ui.folder.showFolderEditorSheet
import ceui.pixiv.ui.folder.showFollowingFolderFilterSheet
import ceui.pixiv.ui.folder.showItemFolderPickerSheet
import ceui.pixiv.utils.NetworkStateManager
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.cardSurface
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch

/**
 * 关注库 —— 「我的关注」的本地镜像版，[BookmarkLibraryFragment] / [NovelBookmarkLibraryFragment]
 * 的第三个兄弟。
 *
 * 现已接入统一自定义文件夹系统（#1463）：
 * - 顶部横滑拟物化 3D 文件夹架（无文件夹时收拢为一行邀请卡，筛选/搜索时自动隐身）；
 * - 筛选栏「文件夹」胶囊一键按文件夹或「未归类画师」筛选；
 * - 画师卡批量附带彩色文件夹徽章（零 N+1），长按任意已关注画师卡可即时「收入文件夹」。
 */
@AndroidEntryPoint
class FollowingLibraryFragment :
    UserFeedFragment(R.layout.fragment_bookmark_library, fadePreviewImagesOnLoad = true),
    BookmarkFilterSheet.Host {

    @Inject lateinit var bookmarkMirror: BookmarkMirrorService

    @Inject lateinit var pixivActionQueue: PixivActionQueue

    @Inject lateinit var networkStateManager: NetworkStateManager

    @Inject lateinit var folderRepository: UserFolderRepository

    private val initialShelf: BookmarkShelf by lazy(LazyThreadSafetyMode.NONE) {
        BookmarkLibraryUi.shelfFromArguments(requireArguments(), SessionManager.loggedInUid)
            .copy(contentType = MirrorContentType.USER)
    }

    private val initialFolderFilter: FollowingFolderFilter? by lazy(LazyThreadSafetyMode.NONE) {
        val args = arguments ?: return@lazy null
        when {
            args.getBoolean(BookmarkLibraryUi.ARG_INITIAL_UNFILED, false) -> FollowingFolderFilter.Unfiled
            args.getLong(BookmarkLibraryUi.ARG_INITIAL_FOLDER_ID, 0L) > 0L ->
                FollowingFolderFilter.InFolder(args.getLong(BookmarkLibraryUi.ARG_INITIAL_FOLDER_ID))
            else -> null
        }
    }

    // 从文件夹总览/详情跳入关注库按文件夹或未归类筛选时，默认切到「全部（公开+悄悄）」以便与未归类统计口径一致
    private val wantsAllFollowingInitially: Boolean by lazy(LazyThreadSafetyMode.NONE) {
        initialFolderFilter != null
    }

    private val libraryViewModel: BookmarkLibraryViewModel by viewModels()

    private fun bindInitialFollowingShelves(vm: BookmarkLibraryViewModel) {
        val alreadyBound = vm.bound
        vm.bind(initialShelf, initialFolderFilter = initialFolderFilter)
        if (!alreadyBound && wantsAllFollowingInitially) {
            val uid = initialShelf.ownerUid
            val publicShelf = BookmarkShelf(uid, MirrorContentType.USER, MirrorRestrict.PUBLIC)
            val privateShelf = BookmarkShelf(uid, MirrorContentType.USER, MirrorRestrict.PRIVATE)
            vm.switchToAllFollowingShelves(publicShelf, listOf(privateShelf.key))
        }
    }

    override val feedViewModel by feedViewModels {
        val vm = libraryViewModel.also { bindInitialFollowingShelves(it) }
        BookmarkLibraryFeedSource(vm, MirrorContentType.USER)
    }

    private var ui: BookmarkLibraryUi? = null
    private var latestFolders: List<UserFolderSummary> = emptyList()
    private var latestArtistBadges: Map<Long, List<FolderBadge>> = emptyMap()
    private var hasReceivedInitialBadges: Boolean = false
    private var hasReceivedInitialFolders: Boolean = false
    private var latestUnfiledCount: Int = 0

    override val supportsUserCardLongClick: Boolean = true

    override val emptyStateText: CharSequence
        get() = ui?.emptyStateText() ?: super.emptyStateText

    override fun onBookmarkFilterChanged() {
        ui?.applyFilterChange()
    }

    override fun onListCommitted(state: FeedUiState) {
        super.onListCommitted(state)
        ui?.onListCommitted(state)
    }

    override fun onListReady(listView: RecyclerView) {
        super.onListReady(listView)
        listView.clipChildren = false
        listView.clipToPadding = false
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        listOf(folderShelfRenderer()) + super.onCreateRenderers()

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> {
        val badgesMap = latestArtistBadges
        val enriched = if (badgesMap.isEmpty()) {
            visibleItems
        } else {
            visibleItems.map { item ->
                if (item is UserFeedItem) {
                    val uid = item.user?.id ?: 0L
                    val badges = badgesMap[uid].orEmpty()
                    if (badges.isEmpty()) item else item.withFolderBadges(badges)
                } else {
                    item
                }
            }
        }

        val hasFilter = libraryViewModel.filter.value.hasAnyCondition
        if (hasFilter || visibleItems.isEmpty() || SessionManager.loggedInUid <= 0L) {
            return enriched
        }
        val shelfItem = FollowingFolderShelfItem(folders = latestFolders)
        return listOf(shelfItem) + enriched
    }

    override fun onUserCardLongClick(item: UserFeedItem): Boolean {
        val artistId = item.user?.id ?: return false
        if (artistId <= 0L || SessionManager.loggedInUid <= 0L) return false
        showItemFolderPickerSheet(
            context = requireContext(),
            lifecycleScope = viewLifecycleOwner.lifecycleScope,
            repository = folderRepository,
            snapshot = FolderItemSnapshot.fromUserPreview(item.preview),
        )
        return true
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bindInitialFollowingShelves(libraryViewModel)
        ui = BookmarkLibraryUi(
            fragment = this,
            binding = FragmentBookmarkLibraryBinding.bind(view),
            listView = feedBinding.feedListView,
            viewModel = libraryViewModel,
            feedViewModel = feedViewModel,
            contentType = MirrorContentType.USER,
            itemCount = { feedViewModel.uiState.value.items.size },
            bookmarkMirror = bookmarkMirror,
            pixivActionQueue = pixivActionQueue,
            networkStateManager = networkStateManager,
            onFolderFilterChipClick = { openFolderFilterSheet() },
            folderFilterChipLabel = { filter -> resolveFolderChipLabel(filter) },
        ).also { it.install() }

        observeFolders()
    }

    private fun observeFolders() {
        val uid = SessionManager.loggedInUid
        if (uid <= 0L) return
        viewLifecycleOwner.lifecycleScope.launch {
            folderRepository.syncFromServer(uid, force = false)
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    folderRepository.observeFolderSummaries(uid).collect { summaries ->
                        latestFolders = summaries
                        latestUnfiledCount = folderRepository.countUnfiledFollowingArtists(uid)
                        // 若当前按某文件夹筛选而该文件夹已被删除，自动回到「全部已关注」避免卡在失效筛选态
                        val activeFolderFilter = libraryViewModel.filter.value.folderFilter
                        if (hasReceivedInitialFolders &&
                            activeFolderFilter is FollowingFolderFilter.InFolder &&
                            summaries.none { it.id == activeFolderFilter.folderId }
                        ) {
                            if (libraryViewModel.updateFilter { it.copy(folderFilter = null) }) {
                                ui?.applyFilterChange()
                            }
                        }
                        hasReceivedInitialFolders = true
                        ui?.refreshFolderChip()
                        rerenderFeedState()
                    }
                }
                launch {
                    folderRepository.observeArtistBadges(uid).collect { badges ->
                        val changed = badges != latestArtistBadges
                        latestArtistBadges = badges
                        rerenderFeedState()
                        // 当前激活文件夹/未归类筛选时，成员归属变动必须重查 SQLite 让画师即时进出列表
                        if (hasReceivedInitialBadges && changed && libraryViewModel.filter.value.folderFilter != null) {
                            libraryViewModel.refreshCounts()
                            feedViewModel.refresh()
                        }
                        hasReceivedInitialBadges = true
                    }
                }
            }
        }
    }

    private fun resolveFolderChipLabel(filter: FollowingFolderFilter?): String = when (filter) {
        null -> getString(R.string.folders_following_chip_label)
        FollowingFolderFilter.Unfiled -> getString(R.string.folders_following_filter_unfiled)
        is FollowingFolderFilter.InFolder -> {
            latestFolders.firstOrNull { it.id == filter.folderId }?.name
                ?: getString(R.string.folders_following_chip_label)
        }
    }

    private fun openFolderFilterSheet() {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val uid = SessionManager.loggedInUid
            if (uid > 0L) {
                latestUnfiledCount = folderRepository.countUnfiledFollowingArtists(uid)
            }
            if (!isAdded) return@launch
            showFollowingFolderFilterSheet(
                context = ctx,
                folders = latestFolders,
                unfiledCount = latestUnfiledCount,
                currentFilter = libraryViewModel.filter.value.folderFilter,
                onSelect = { next ->
                    if (libraryViewModel.updateFilter { it.copy(folderFilter = next) }) {
                        ui?.applyFilterChange()
                    }
                },
                onManageFolders = {
                    FolderNavigation.openFolders(ctx)
                },
            )
        }
    }

    private fun folderShelfRenderer() = feedRenderer<FollowingFolderShelfItem, ItemFollowingFolderShelfBinding>(
        inflate = ItemFollowingFolderShelfBinding::inflate,
        create = { cell ->
            val b = cell.binding
            val ctx = b.root.context
            val palette = V3Palette.from(ctx)
            b.shelfManageAll.setTextColor(palette.textAccent)
            b.shelfManageAll.setOnClickListener {
                WitHaptics.selection(it)
                FolderNavigation.openFolders(ctx)
            }
            val shelfAdapter = FollowingFolderShelfAdapter(
                onOpenDetail = { summary -> FolderNavigation.openFolderDetail(ctx, summary.id) },
                onPreviewClick = { preview -> FolderNavigation.openPreview(ctx, preview) },
            )
            b.shelfRecycler.layoutManager = LinearLayoutManager(ctx, RecyclerView.HORIZONTAL, false)
            b.shelfRecycler.adapter = shelfAdapter
            b.shelfRecycler.setTag(R.id.shelf_recycler, shelfAdapter)
            b.shelfInviteCard.background = ctx.cardSurface(22)
            b.shelfInviteCard.clipToOutline = true
            b.shelfInviteCard.pressScale(0.985f)
            b.shelfInviteIcon.bind("", FolderMaterial.SOLID, hasItems = true)
            b.shelfInviteCta.background = ctx.ripple(
                palette.pillSecondary(999f, ctx.hairlinePx()),
                shape(999f, Color.WHITE),
            )
            b.shelfInviteCta.setTextColor(palette.textAccent)
            b.shelfInviteCard.setOnClickListener {
                WitHaptics.selection(it)
                showFolderEditorSheet(ctx, viewLifecycleOwner.lifecycleScope) { name, desc, colorHex, material, reqId ->
                    folderRepository.createFolder(name, desc, colorHex, material, requestId = reqId)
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
        },
        bind = { cell ->
            val item = cell.item
            val b = cell.binding
            val folders = item.folders
            if (folders.isEmpty()) {
                b.shelfPopulatedSection.isVisible = false
                b.shelfInviteCard.isVisible = true
                return@feedRenderer
            }
            b.shelfPopulatedSection.isVisible = true
            b.shelfInviteCard.isVisible = false

            val shelfAdapter = b.shelfRecycler.getTag(R.id.shelf_recycler) as? FollowingFolderShelfAdapter
            shelfAdapter?.submitList(folders.take(12))
        },
    )

    override fun onResume() {
        super.onResume()
        ui?.onResumed()
        val uid = SessionManager.loggedInUid
        if (uid > 0L) {
            viewLifecycleOwner.lifecycleScope.launch {
                folderRepository.syncFromServer(uid, force = false)
            }
        }
    }

    override fun onDestroyView() {
        ui?.destroy()
        ui = null
        super.onDestroyView()
    }

    companion object {
        @JvmStatic
        @JvmOverloads
        fun newInstance(
            userId: Long = SessionManager.loggedInUid,
            starType: String = Params.TYPE_PUBLIC,
        ): FollowingLibraryFragment = FollowingLibraryFragment().apply {
            arguments = Bundle().apply {
                putLong(Params.USER_ID, userId)
                putString(Params.STAR_TYPE, starType)
                putInt(BookmarkLibraryUi.ARG_CONTENT_TYPE, MirrorContentType.USER.code)
            }
        }
    }
}

private data class FollowingFolderShelfItem(
    val folders: List<UserFolderSummary>,
) : FeedItem {
    override val feedKey: Any = "following_folder_shelf"
}

/** 关注库顶部横滑 3D 文件夹架适配器（DiffUtil 局部复用，避免重绑闪烁与重分配）。 */
private class FollowingFolderShelfAdapter(
    private val onOpenDetail: (UserFolderSummary) -> Unit,
    private val onPreviewClick: (ceui.pixiv.db.folder.FolderItemPreview) -> Unit,
) : ListAdapter<UserFolderSummary, FollowingFolderShelfAdapter.Holder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val ctx = parent.context
        val tile = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            background = ctx.card(18)
            setPadding(ctx.dp(8), ctx.dp(6), ctx.dp(8), ctx.dp(10))
            layoutParams = RecyclerView.LayoutParams(-2, -2).apply {
                marginEnd = ctx.dp(10)
            }
        }
        val folderView = SkeuomorphicFolderView(ctx)
        val nameView = ctx.label(
            "",
            12f,
            700,
            ctx.color(ceui.pixiv.witstudio.R.color.wit_text_1),
        ).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tile.addView(folderView, LinearLayout.LayoutParams(ctx.dp(106), ViewGroup.LayoutParams.WRAP_CONTENT))
        tile.addView(nameView, LinearLayout.LayoutParams(ctx.dp(102), -2).apply { topMargin = ctx.dp(4) })
        return Holder(tile, folderView, nameView)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val summary = getItem(position)
        val isSameFolder = holder.boundFolderId == summary.id
        holder.boundFolderId = summary.id

        val isOpen = openFolderId == summary.id
        holder.folderView.bindFolder(
            colorHex = summary.colorHex,
            material = summary.material,
            tabBadgeText = summary.itemCount.toString(),
            previews = summary.previewCards,
            isOpen = isOpen,
            animateStateChange = isSameFolder,
        )
        holder.folderView.contentDescription = summary.name
        holder.folderView.onOpenStateChanged = { nowOpen ->
            val prevOpen = openFolderId
            val nextOpen = if (nowOpen) summary.id else null
            if (prevOpen != nextOpen) {
                openFolderId = nextOpen
                if (prevOpen != null) {
                    val prevIdx = currentList.indexOfFirst { it.id == prevOpen }
                    if (prevIdx >= 0) notifyItemChanged(prevIdx, PAYLOAD_IN_PLACE)
                }
            }
        }
        holder.folderView.onOpenFolderBodyClick = { onOpenDetail(summary) }
        holder.folderView.onPreviewCardClick = { preview -> onPreviewClick(preview) }
        holder.folderView.onFolderLongClick = { onOpenDetail(summary) }
        holder.nameView.text = summary.name
        holder.nameView.setOnClickListener { onOpenDetail(summary) }
        holder.itemView.setOnClickListener { onOpenDetail(summary) }
    }

    private var openFolderId: Long? = null

    class Holder(
        root: View,
        val folderView: SkeuomorphicFolderView,
        val nameView: TextView,
    ) : RecyclerView.ViewHolder(root) {
        var boundFolderId: Long = -1L
    }

    companion object {
        private val PAYLOAD_IN_PLACE = Any()
        private val DIFF = object : DiffUtil.ItemCallback<UserFolderSummary>() {
            override fun areItemsTheSame(a: UserFolderSummary, b: UserFolderSummary): Boolean = a.id == b.id
            override fun areContentsTheSame(a: UserFolderSummary, b: UserFolderSummary): Boolean = a == b
            override fun getChangePayload(a: UserFolderSummary, b: UserFolderSummary): Any = PAYLOAD_IN_PLACE
        }
    }
}
