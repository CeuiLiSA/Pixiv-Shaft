package ceui.pixiv.ui.folder

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.databinding.FragmentFolderDetailBinding
import ceui.lisa.databinding.ItemFolderCollectionCardBinding
import ceui.lisa.databinding.ItemFolderDetailHeroBinding
import ceui.lisa.databinding.ItemFolderEmptyNoticeBinding
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.db.folder.FolderApiException
import ceui.pixiv.db.folder.FolderDetailTypeFilter
import ceui.pixiv.db.folder.FolderItemKey
import ceui.pixiv.db.folder.FolderItemType
import ceui.pixiv.db.folder.UserFolderItemEntity
import ceui.pixiv.db.folder.UserFolderRepository
import ceui.pixiv.db.folder.UserFolderSummary
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.ui.artlist.ArtlistNavigation
import ceui.pixiv.ui.common.UserFeedFragment
import ceui.pixiv.ui.common.UserFeedItem
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.cardSurface
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu
import com.bumptech.glide.Glide
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 统一自定义文件夹详情页（#1463，路由 [ceui.pixiv.ui.navigation.TemplateRoute.FOLDER_DETAIL]）。
 *
 * 继承 [UserFeedFragment] 复用完整 V3 画师三图卡片与实时关注态同步，并扩展渲染：
 * - Position 0：可互动 3D 拟物文件夹主视觉 + 类型筛选（全部 / 画师 / 画单 / 收藏标签）+ 文件夹内搜索；
 * - 画师项（`artist`）：原生 `recy_user_preview`（自动从本地关注镜像水合 3 张近期作品）；
 * - 画单项（`artlist`）：V3 22dp 收藏卡，点击直达画单详情；
 * - 收藏标签项（`bookmark_tag`）：V3 22dp 收藏卡（自带镜像作品封面），点击直达对应书架预筛标签；
 * - 任意项长按或点击 `⋯`：移出此文件夹（带 Undo 撤销）、管理所属文件夹、打开详情。
 */
@AndroidEntryPoint
class FolderDetailFragment : UserFeedFragment(
    contentLayoutId = R.layout.fragment_folder_detail,
    fadePreviewImagesOnLoad = false,
    requireKnownFollowState = true,
) {

    @Inject
    lateinit var repository: UserFolderRepository

    private val binding by viewBinding(FragmentFolderDetailBinding::bind)

    private val folderId: Long by lazy {
        requireArguments().getLong(FolderNavigation.EXTRA_FOLDER_ID, 0L)
    }

    private val palette: V3Palette by lazy(LazyThreadSafetyMode.NONE) {
        V3Palette.from(requireContext())
    }

    private val filterViewModel: FolderDetailFilterViewModel by viewModels()

    private var latestSummary: UserFolderSummary? = null
    private var latestItems: List<UserFolderItemEntity> = emptyList()
    private var latestItemsByKey: Map<String, UserFolderItemEntity> = emptyMap()
    private var suppressSearchWatcher: Boolean = false

    override val loadMoreEnabled: Boolean = false
    override val supportsUserCardLongClick: Boolean = true

    override val feedViewModel by feedViewModels<Unit> {
        val repo = repository
        val fid = folderId
        val filterVm = filterViewModel
        FolderDetailSyncSource(repo, fid, filterVm)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val ctx = requireContext()
        val iconTint = ColorStateList.valueOf(palette.floatingPillContent)
        binding.folderDetailBack.imageTintList = iconTint
        binding.folderDetailAddBtn.imageTintList = iconTint
        binding.folderDetailMoreBtn.imageTintList = iconTint

        binding.folderDetailBack.setOnClickListener { activity?.finish() }
        binding.folderDetailAddBtn.setOnClickListener { openAddContentSheet() }
        binding.folderDetailMoreBtn.setOnClickListener { anchor -> showTopMoreMenu(anchor) }

        ViewCompat.setOnApplyWindowInsetsListener(binding.folderDetailGlassRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.folderDetailTopBar.updatePadding(top = bars.top + ctx.dp(6))
            feedBinding.feedListView.updatePadding(bottom = bars.bottom + ctx.dp(32))
            insets
        }

        if (folderId <= 0L) {
            Toast.makeText(ctx, R.string.folders_err_not_found, Toast.LENGTH_SHORT).show()
            activity?.finish()
            return
        }

        // 监听下拉刷新/首屏同步返回的 404（远端已删除），及时提示并退出，避免停留在死白页
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                filterViewModel.folderNotFound.collect { missing ->
                    if (missing && isAdded) {
                        Toast.makeText(requireContext(), R.string.folders_err_not_found, Toast.LENGTH_SHORT).show()
                        activity?.finish()
                    }
                }
            }
        }

        // 实时合并 Room 文件夹概要 + 成员 + 类型筛选 + 搜索关键字（collectLatest 取消快速输入时的旧水合任务）
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    repository.observeFolderSummary(folderId),
                    repository.observeFolderItems(folderId),
                    filterViewModel.typeFilter,
                    filterViewModel.searchQuery,
                ) { summary, items, filter, query ->
                    DetailSnapshot(summary, items, filter, query)
                }.collectLatest { snap ->
                    applySnapshot(snap)
                }
            }
        }
    }

    override fun onListReady(listView: RecyclerView) {
        super.onListReady(listView)
        listView.clipChildren = false
        listView.clipToPadding = false
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        listOf(heroRenderer(), collectionCardRenderer(), emptyNoticeRenderer()) + super.onCreateRenderers()

    override fun onUserCardLongClick(item: UserFeedItem): Boolean {
        val artistId = item.user?.id ?: return false
        val entity = latestItemsByKey[FolderItemKey.artist(artistId)] ?: return false
        val list = feedBinding.feedListView
        var anchor: View = binding.folderDetailMoreBtn
        for (i in 0 until list.childCount) {
            val child = list.getChildAt(i)
            val vh = list.getChildViewHolder(child)
            if (vh != null && vh.bindingAdapterPosition >= 0) {
                val bound = feedViewModel.uiState.value.items.getOrNull(vh.bindingAdapterPosition)
                if (bound is UserFeedItem && bound.user?.id == artistId) {
                    anchor = child
                    break
                }
            }
        }
        showItemActionMenu(anchor, entity)
        return true
    }

    private suspend fun applySnapshot(snap: DetailSnapshot) {
        val summary = snap.summary
        if (summary == null) {
            if (latestSummary != null && isAdded) {
                activity?.finish()
            }
            return
        }
        latestSummary = summary
        latestItems = snap.items
        latestItemsByKey = snap.items.associateBy { it.itemKey }
        binding.folderDetailBarTitle.text = summary.name

        val feedItems = buildFolderDetailFeedItems(
            repository = repository,
            summary = summary,
            items = snap.items,
            filter = snap.filter,
            query = snap.query,
        )
        feedViewModel.mutateItems { feedItems }
    }

    private fun heroRenderer() = feedRenderer<FolderDetailHeroItem, ItemFolderDetailHeroBinding>(
        inflate = ItemFolderDetailHeroBinding::inflate,
        create = { cell ->
            val b = cell.binding
            val ctx = b.root.context
            b.heroCard.background = ctx.card(22)
            b.heroAddBtn.background = ctx.ripple(palette.pillPrimary(999f), shape(999f, Color.WHITE))
            b.heroAddBtn.setTextColor(palette.onPrimary)
            b.heroAddBtn.pressScale()
            b.heroAddBtn.setOnClickListener {
                WitHaptics.selection(it)
                openAddContentSheet()
            }

            b.heroEditBtn.background = ctx.ripple(
                palette.pillSecondary(999f, ctx.hairlinePx()),
                shape(999f, Color.WHITE),
            )
            b.heroEditBtn.setTextColor(palette.textAccent)
            b.heroEditBtn.pressScale()
            b.heroEditBtn.setOnClickListener {
                WitHaptics.selection(it)
                openEditAppearanceSheet()
            }

            b.heroSearchBox.background = shape(
                ctx.dpF(16f),
                palette.cardFill,
                palette.cardHairline,
                ctx.hairlinePx(),
            )
            b.heroSearchClear.imageTintList = ColorStateList.valueOf(ctx.color(ceui.pixiv.witstudio.R.color.wit_text_3))
            b.heroSearchClear.setOnClickListener {
                WitHaptics.selection(it)
                b.heroSearchInput.setText("")
            }
            b.heroSearchInput.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val text = s?.toString().orEmpty()
                    b.heroSearchClear.isVisible = text.isNotEmpty()
                    if (suppressSearchWatcher) return
                    filterViewModel.searchQuery.value = text
                }
            })

            b.filterAll.pressScale(0.96f)
            b.filterArtists.pressScale(0.96f)
            b.filterArtlists.pressScale(0.96f)
            b.filterBookmarkTags.pressScale(0.96f)

            b.filterAll.setOnClickListener {
                WitHaptics.selection(it)
                filterViewModel.typeFilter.value = FolderDetailTypeFilter.ALL
            }
            b.filterArtists.setOnClickListener {
                WitHaptics.selection(it)
                filterViewModel.typeFilter.value = FolderDetailTypeFilter.ARTIST
            }
            b.filterArtlists.setOnClickListener {
                WitHaptics.selection(it)
                filterViewModel.typeFilter.value = FolderDetailTypeFilter.ARTLIST
            }
            b.filterBookmarkTags.setOnClickListener {
                WitHaptics.selection(it)
                filterViewModel.typeFilter.value = FolderDetailTypeFilter.BOOKMARK_TAG
            }

            b.heroFolderView.onPreviewCardClick = { preview ->
                FolderNavigation.openPreview(ctx, preview)
            }
        },
        bind = { cell ->
            val item = cell.item
            val b = cell.binding
            val ctx = b.root.context
            val s = item.summary

            b.heroFolderView.bindFolder(
                colorHex = s.colorHex,
                material = s.material,
                tabBadgeText = s.itemCount.toString(),
                previews = s.previewCards,
                isOpen = b.heroFolderView.isOpen(),
                animateStateChange = false,
            )
            b.heroTitle.text = s.name
            b.heroDescription.text = s.description
            b.heroDescription.isVisible = s.description.isNotBlank()
            b.heroStats.text = ctx.getString(
                R.string.folders_composition_summary,
                s.artistCount,
                s.artlistCount,
                s.bookmarkTagCount,
            )

            val showArtlists = ArtlistNavigation.isAvailable() || s.artlistCount > 0
            b.filterAll.text = ctx.getString(R.string.folders_detail_all, s.itemCount)
            b.filterArtists.text = ctx.getString(R.string.folders_detail_artists, s.artistCount)
            b.filterArtlists.isVisible = showArtlists
            b.filterArtlists.text = ctx.getString(R.string.folders_detail_artlists, s.artlistCount)
            b.filterBookmarkTags.text = ctx.getString(R.string.folders_detail_bookmark_tags, s.bookmarkTagCount)

            styleDetailFilterChip(b.filterAll, item.activeFilter == FolderDetailTypeFilter.ALL)
            styleDetailFilterChip(b.filterArtists, item.activeFilter == FolderDetailTypeFilter.ARTIST)
            styleDetailFilterChip(b.filterArtlists, item.activeFilter == FolderDetailTypeFilter.ARTLIST)
            styleDetailFilterChip(b.filterBookmarkTags, item.activeFilter == FolderDetailTypeFilter.BOOKMARK_TAG)

            val expectedQuery = filterViewModel.searchQuery.value
            if (b.heroSearchInput.text?.toString() != expectedQuery) {
                suppressSearchWatcher = true
                b.heroSearchInput.setText(expectedQuery)
                b.heroSearchInput.setSelection(expectedQuery.length)
                suppressSearchWatcher = false
            }
            b.heroSearchClear.isVisible = expectedQuery.isNotEmpty()
        },
    )

    private fun collectionCardRenderer() = feedRenderer<FolderCollectionFeedItem, ItemFolderCollectionCardBinding>(
        inflate = ItemFolderCollectionCardBinding::inflate,
        create = { cell ->
            val b = cell.binding
            val ctx = b.root.context
            b.collectionCardRoot.background = ctx.cardSurface(22)
            b.collectionCardRoot.clipToOutline = true
            b.collectionCardRoot.pressScale(0.985f)

            val thumbR = ctx.dpF(14f)
            b.collectionThumbBox.background = shape(thumbR, palette.alpha15, palette.alpha30, ctx.hairlinePx())
            b.collectionThumbBox.clipToOutline = true
            b.collectionThumbBox.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, thumbR)
                }
            }
            b.collectionThumbGlyph.setTextColor(palette.textAccent)
            b.collectionTypePill.background = shape(999f, palette.alpha15)
            b.collectionTypePill.setTextColor(palette.textAccent)
            b.collectionMoreBtn.imageTintList = ColorStateList.valueOf(palette.floatingPillContent)

            b.collectionCardRoot.setOnClickListener {
                val entity = cell.itemOrNull?.entity ?: return@setOnClickListener
                WitHaptics.selection(it)
                FolderNavigation.openItem(ctx, entity)
            }
            b.collectionCardRoot.setOnLongClickListener { view ->
                val entity = cell.itemOrNull?.entity ?: return@setOnLongClickListener false
                WitHaptics.longPress(view)
                showItemActionMenu(view, entity)
                true
            }
            b.collectionMoreBtn.setOnClickListener { anchor ->
                val entity = cell.itemOrNull?.entity ?: return@setOnClickListener
                showItemActionMenu(anchor, entity)
            }
        },
        bind = { cell ->
            val item = cell.item
            val b = cell.binding
            val ctx = b.root.context
            val entity = item.entity
            val isTag = entity.type == FolderItemType.BOOKMARK_TAG

            b.collectionTypePill.text = ctx.getString(
                if (isTag) R.string.folders_item_type_bookmark_tag else R.string.folders_item_type_artlist,
            )

            if (isTag) {
                val meta = FolderItemKey.parseBookmarkTagMeta(entity.metaJson)
                val shelfLabelRes = when {
                    meta.isNovel && meta.isPrivate -> R.string.folders_item_btag_novel_private
                    meta.isNovel -> R.string.folders_item_btag_novel_public
                    meta.isPrivate -> R.string.folders_item_btag_illust_private
                    else -> R.string.folders_item_btag_illust_public
                }
                b.collectionMetaInline.text = ctx.getString(shelfLabelRes)
                val rawTitle = entity.title.ifBlank { entity.targetId }
                b.collectionTitle.text = if (rawTitle.startsWith("#")) rawTitle else "#$rawTitle"
                val subParts = ArrayList<String>(2)
                if (meta.translatedName.isNotBlank()) subParts += meta.translatedName
                if (meta.count > 0) subParts += ctx.getString(R.string.folders_item_artlist_works, meta.count)
                b.collectionSubtitle.text = subParts.joinToString(" · ")
                b.collectionSubtitle.isVisible = subParts.isNotEmpty()
            } else {
                val meta = FolderItemKey.parseArtlistMeta(entity.metaJson)
                b.collectionMetaInline.text = if (meta.workCount > 0) {
                    ctx.getString(R.string.folders_item_artlist_works, meta.workCount)
                } else {
                    ""
                }
                b.collectionTitle.text = entity.title.ifBlank { "#${entity.targetId}" }
                val sub = entity.subtitle.ifBlank { meta.ownerName }
                b.collectionSubtitle.text = sub
                b.collectionSubtitle.isVisible = sub.isNotBlank()
            }

            val imgUrl = entity.previewImageUrl.ifBlank { entity.avatarUrl }
            if (imgUrl.isNotBlank()) {
                b.collectionThumbImage.isVisible = true
                b.collectionThumbGlyph.isVisible = false
                runCatching {
                    Glide.with(b.collectionThumbImage)
                        .load(GlideUtil.getUrl(imgUrl))
                        .centerCrop()
                        .into(b.collectionThumbImage)
                }
            } else {
                runCatching { Glide.with(b.collectionThumbImage).clear(b.collectionThumbImage) }
                b.collectionThumbImage.isVisible = false
                b.collectionThumbGlyph.isVisible = true
                b.collectionThumbGlyph.text = if (isTag) "#" else "✦"
            }
        },
        recycle = { cell ->
            runCatching { Glide.with(cell.binding.collectionThumbImage).clear(cell.binding.collectionThumbImage) }
        },
    )

    private fun emptyNoticeRenderer() = feedRenderer<FolderDetailEmptyItem, ItemFolderEmptyNoticeBinding>(
        inflate = ItemFolderEmptyNoticeBinding::inflate,
        create = { cell ->
            val cta = cell.binding.folderEmptyCta
            val ctx = cta.context
            cta.background = ctx.ripple(
                palette.pillSecondary(999f, ctx.hairlinePx()),
                shape(999f, Color.WHITE),
            )
            cta.setTextColor(palette.textAccent)
            cta.pressScale()
            cta.setOnClickListener {
                WitHaptics.selection(it)
                openAddContentSheet()
            }
        },
        bind = { cell ->
            val item = cell.item
            val ctx = cell.binding.root.context
            if (item.isFiltered) {
                cell.binding.folderEmptyTitle.text = ctx.getString(R.string.folders_detail_empty_filtered)
                cell.binding.folderEmptyDesc.isVisible = false
                cell.binding.folderEmptyCta.isVisible = false
            } else {
                cell.binding.folderEmptyTitle.text = ctx.getString(R.string.folders_detail_empty_title)
                cell.binding.folderEmptyDesc.text = ctx.getString(R.string.folders_detail_empty_desc)
                cell.binding.folderEmptyDesc.isVisible = true
                cell.binding.folderEmptyCta.isVisible = true
            }
        },
    )

    private fun styleDetailFilterChip(chip: TextView, selected: Boolean) {
        val ctx = chip.context
        val bg = if (selected) {
            palette.pillPrimary(999f)
        } else {
            shape(999f, palette.cardFill, palette.cardHairline, ctx.hairlinePx())
        }
        chip.background = ctx.ripple(bg, shape(999f, Color.WHITE))
        chip.setTextColor(
            if (selected) palette.onPrimary else ctx.color(ceui.pixiv.witstudio.R.color.wit_text_2),
        )
    }

    private fun openAddContentSheet() {
        val summary = latestSummary ?: return
        val existingKeys = latestItems.map { it.itemKey }.toSet()
        showFolderAddContentSheet(
            context = requireContext(),
            lifecycleScope = viewLifecycleOwner.lifecycleScope,
            repository = repository,
            folderId = summary.id,
            folderName = summary.name,
            existingItemKeys = existingKeys,
        ) { add, removeKeys ->
            repository.updateFolderItems(summary.id, add = add, removeKeys = removeKeys)
        }
    }

    private fun openEditAppearanceSheet() {
        val summary = latestSummary ?: return
        showFolderEditorSheet(
            context = requireContext(),
            lifecycleScope = viewLifecycleOwner.lifecycleScope,
            initial = summary.folder,
            initialPreviews = summary.previewCards,
            initialItemCount = summary.itemCount,
        ) { name, desc, colorHex, material, _ ->
            repository.updateFolder(
                folderId = summary.id,
                name = name,
                description = desc,
                colorHex = colorHex,
                material = material,
            ).onSuccess {
                if (isAdded) {
                    Toast.makeText(requireContext(), R.string.folders_updated_toast, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showTopMoreMenu(anchor: View) {
        val summary = latestSummary ?: return
        val ctx = requireContext()
        WitLiquidGlassMenu.show(binding.folderDetailGlassRoot, anchor) {
            item(ctx.getString(R.string.folders_add_content), R.drawable.ic_add_black_24dp) {
                openAddContentSheet()
            }
            item(ctx.getString(R.string.folders_edit_appearance)) {
                openEditAppearanceSheet()
            }
            divider()
            item(
                label = ctx.getString(R.string.folders_delete),
                icon = R.drawable.ic_delete_black_24dp,
                destructive = true,
            ) {
                showDeleteFolderDialog(ctx, summary.name) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        repository.deleteFolder(summary.id)
                            .onSuccess {
                                Toast.makeText(ctx, ctx.getString(R.string.folders_deleted_toast, summary.name), Toast.LENGTH_SHORT).show()
                                activity?.finish()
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
                    }
                }
            }
        }
    }

    private fun showItemActionMenu(anchor: View, entity: UserFolderItemEntity) {
        val ctx = requireContext()
        WitLiquidGlassMenu.show(binding.folderDetailGlassRoot, anchor) {
            item(ctx.getString(R.string.folders_detail_open_item)) {
                FolderNavigation.openItem(ctx, entity)
            }
            item(ctx.getString(R.string.folders_detail_manage_folders), R.drawable.ic_v3_folder_24) {
                showItemFolderPickerSheet(
                    context = ctx,
                    lifecycleScope = viewLifecycleOwner.lifecycleScope,
                    repository = repository,
                    snapshot = entity.toSnapshot(),
                )
            }
            divider()
            item(
                label = ctx.getString(R.string.folders_detail_remove_from_this),
                icon = R.drawable.ic_delete_black_24dp,
                destructive = true,
            ) {
                removeItemWithUndo(entity)
            }
        }
    }

    private fun removeItemWithUndo(entity: UserFolderItemEntity) {
        val snapshot = entity.toSnapshot()
        val label = entity.title.ifBlank { entity.targetId }
        viewLifecycleOwner.lifecycleScope.launch {
            repository.removeItemFromFolder(folderId, entity.itemKey)
                .onSuccess {
                    if (!isAdded) return@onSuccess
                    Snackbar.make(
                        binding.folderDetailGlassRoot,
                        getString(R.string.folders_removed_item_toast, label),
                        Snackbar.LENGTH_LONG,
                    ).setAction(R.string.folders_undo) {
                        viewLifecycleOwner.lifecycleScope.launch {
                            repository.restoreItemToFolder(folderId, snapshot)
                                .onSuccess {
                                    if (isAdded) {
                                        Toast.makeText(requireContext(), R.string.folders_restored_toast, Toast.LENGTH_SHORT).show()
                                    }
                                }
                        }
                    }.show()
                }
                .onFailure { err ->
                    if (isAdded) {
                        Toast.makeText(
                            requireContext(),
                            err.message ?: getString(R.string.folders_err_action_failed),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
        }
    }

    private data class DetailSnapshot(
        val summary: UserFolderSummary?,
        val items: List<UserFolderItemEntity>,
        val filter: FolderDetailTypeFilter,
        val query: String,
    )

    companion object {
        @JvmStatic
        fun newInstance(folderId: Long): FolderDetailFragment = FolderDetailFragment().apply {
            arguments = Bundle().apply {
                putLong(FolderNavigation.EXTRA_FOLDER_ID, folderId)
            }
        }
    }
}

private data class FolderDetailHeroItem(
    val summary: UserFolderSummary,
    val activeFilter: FolderDetailTypeFilter,
) : FeedItem {
    override val feedKey: Any = "folder_hero:${summary.id}"
}

private data class FolderCollectionFeedItem(
    val entity: UserFolderItemEntity,
) : FeedItem {
    override val feedKey: Any = "folder_item:${entity.itemKey}"
}

private data class FolderDetailEmptyItem(
    val isFiltered: Boolean,
) : FeedItem {
    override val feedKey: Any = "folder_empty"
}

/**
 * 详情页筛选与搜索条件兄弟 ViewModel（与 [FolderDetailSyncSource] 共享同一 ViewModelStore，
 * 零 Fragment 捕获，配置变更不丢失筛选条件，下拉刷新零闪白）。
 */
internal class FolderDetailFilterViewModel : ViewModel() {
    val typeFilter = MutableStateFlow(FolderDetailTypeFilter.ALL)
    val searchQuery = MutableStateFlow("")
    val folderNotFound = MutableStateFlow(false)
}

private suspend fun buildFolderDetailFeedItems(
    repository: UserFolderRepository,
    summary: UserFolderSummary,
    items: List<UserFolderItemEntity>,
    filter: FolderDetailTypeFilter,
    query: String,
): List<FeedItem> {
    val normalizedQuery = query.trim().lowercase(Locale.ROOT)
    val filtered = items.filter { item ->
        val typeMatch = when (filter) {
            FolderDetailTypeFilter.ALL -> true
            FolderDetailTypeFilter.ARTIST -> item.type == FolderItemType.ARTIST
            FolderDetailTypeFilter.ARTLIST -> item.type == FolderItemType.ARTLIST
            FolderDetailTypeFilter.BOOKMARK_TAG -> item.type == FolderItemType.BOOKMARK_TAG
        }
        if (!typeMatch) return@filter false
        if (normalizedQuery.isEmpty()) return@filter true
        item.title.lowercase(Locale.ROOT).contains(normalizedQuery) ||
            item.subtitle.lowercase(Locale.ROOT).contains(normalizedQuery) ||
            item.targetId.lowercase(Locale.ROOT).contains(normalizedQuery)
    }

    val hydratedArtists = repository.hydrateArtistUserPreviews(filtered)
    val feedItems = ArrayList<FeedItem>(filtered.size + 2)
    feedItems.add(FolderDetailHeroItem(summary = summary, activeFilter = filter))

    if (filtered.isEmpty()) {
        feedItems.add(FolderDetailEmptyItem(isFiltered = items.isNotEmpty()))
    } else {
        for (item in filtered) {
            when (item.type) {
                FolderItemType.ARTIST -> {
                    val artistId = item.numericTargetId ?: continue
                    val preview = hydratedArtists[artistId] ?: continue
                    feedItems.add(UserFeedItem(preview = preview))
                }

                FolderItemType.ARTLIST,
                FolderItemType.BOOKMARK_TAG,
                -> {
                    feedItems.add(FolderCollectionFeedItem(item))
                }
            }
        }
    }
    return feedItems
}

/**
 * 详情页下拉刷新源（零 Fragment 捕获）：下拉刷新同步云端最新成员并直接构建完整当前筛选结果，
 * 避免旧列表短暂被占位首屏清空闪烁。
 */
private class FolderDetailSyncSource(
    private val repository: UserFolderRepository,
    private val folderId: Long,
    private val filterViewModel: FolderDetailFilterViewModel,
) : FeedSource<Unit> {
    override suspend fun load(cursor: Unit?): FeedPage<Unit> {
        val syncResult = repository.syncFolderDetail(folderId)
        val err = syncResult.exceptionOrNull()
        if (err is FolderApiException && err.code == "folder_not_found") {
            filterViewModel.folderNotFound.value = true
            return FeedPage(items = emptyList(), nextCursor = null)
        }
        val summary = repository.observeFolderSummary(folderId).first()
            ?: return FeedPage(items = emptyList(), nextCursor = null)
        val items = repository.observeFolderItems(folderId).first()
        val feedItems = buildFolderDetailFeedItems(
            repository = repository,
            summary = summary,
            items = items,
            filter = filterViewModel.typeFilter.value,
            query = filterViewModel.searchQuery.value,
        )
        return FeedPage(items = feedItems, nextCursor = null)
    }
}
