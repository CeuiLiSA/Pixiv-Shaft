package ceui.lisa.fragments

import android.content.Intent
import android.graphics.drawable.Drawable
import android.widget.ImageView
import androidx.core.view.isVisible
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.databinding.CellHistoryIllustV3Binding
import ceui.lisa.databinding.CellHistoryNovelV3Binding
import ceui.lisa.helper.IllustNovelFilter
import ceui.pixiv.api.model.Illust
import ceui.loxia.ImageUrls
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.lisa.utils.GlideUtil
import ceui.lisa.utils.Params
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.HistoryCursor
import ceui.pixiv.db.HistoryRecord
import ceui.pixiv.db.toCursor
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedPagingPolicy
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.ui.history.HistoryOnlineSearchResult
import ceui.pixiv.ui.history.HistorySync
import ceui.pixiv.snapshot.SnapshotIndex
import ceui.pixiv.ui.common.resolveIllustThumbnailUrl
import ceui.pixiv.ui.common.tryOpenNovelReaderDirect
import ceui.pixiv.utils.clearGlideOnRecycle
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import ceui.pixiv.ui.navigation.TemplateRoute

/** 历史卡封面高度下限 = 宽的 0.5 倍(对齐改造前 `coerceAtLeast(itemWidth / 2)` 的语义)。 */
private const val MIN_HISTORY_HEIGHT_RATIO = 0.5f
/** 历史卡封面高度上限 = 宽的 2.0 倍(对齐收藏页瀑布流 staggerIllustRenderer 的钳制区间)。 */
private const val MAX_HISTORY_HEIGHT_RATIO = 2.0f

private data class HistoryImageRequest(val url: String?, val width: Int, val height: Int)

internal fun ImageView.bindHistoryImage(
    url: GlideUrl?,
    width: Int = Target.SIZE_ORIGINAL,
    height: Int = Target.SIZE_ORIGINAL,
    placeholder: Int = 0,
) {
    // GlideUrl carries per-request headers. Compare the actual image and decode size here.
    val request = HistoryImageRequest(url?.cacheKey, width, height)
    if (getTag(R.id.tag_image_url) == request) return
    setTag(R.id.tag_image_url, request)
    val base = Glide.with(context).load(url).placeholder(placeholder)
    val load = if (width != Target.SIZE_ORIGINAL) base.override(width, height) else base
    load.listener(object : RequestListener<Drawable> {
        override fun onLoadFailed(
            e: GlideException?,
            model: Any?,
            target: Target<Drawable>,
            isFirstResource: Boolean,
        ): Boolean {
            if (getTag(R.id.tag_image_url) === request) setTag(R.id.tag_image_url, null)
            return false
        }

        override fun onResourceReady(
            resource: Drawable,
            model: Any,
            target: Target<Drawable>?,
            dataSource: DataSource,
            isFirstResource: Boolean,
        ): Boolean = false
    }).into(this)
}

internal fun ImageView.recycleHistoryImage() {
    setTag(R.id.tag_image_url, null)
    clearGlideOnRecycle()
}

sealed interface HistoryFeedItem : FeedItem {
    val entity: HistoryRecord
    val visitTime: Long
    override val feedKey: Any get() = entity.target
}

internal fun HistoryFeedItem.withVisitTime(time: Long): HistoryFeedItem {
    if (time <= visitTime) return this
    return when (this) {
        is HistoryIllustFeedItem -> copy(visitTime = time)
        is HistoryNovelFeedItem -> copy(visitTime = time)
        is HistoryUserFeedItem -> copy(visitTime = time)
    }
}

internal fun HistoryFeedItem.withUpdatedRecord(fresh: HistoryRecord): HistoryFeedItem {
    val preserved = fresh.copy(viewedAt = entity.viewedAt)
    val nextVisitTime = maxOf(visitTime, fresh.viewedAt)
    if (preserved == entity) return withVisitTime(nextVisitTime)
    return when (val rebuilt = historyFeedItem(preserved).withVisitTime(nextVisitTime)) {
        is HistoryIllustFeedItem -> {
            val old = this as? HistoryIllustFeedItem
            rebuilt.copy(
                isSelectionMode = old?.isSelectionMode == true,
                isSelected = old?.isSelected == true,
            )
        }
        is HistoryNovelFeedItem -> {
            val old = this as? HistoryNovelFeedItem
            rebuilt.copy(
                isSelectionMode = old?.isSelectionMode == true,
                isSelected = old?.isSelected == true,
            )
        }
        is HistoryUserFeedItem -> {
            val old = this as? HistoryUserFeedItem
            rebuilt.copy(
                isSelectionMode = old?.isSelectionMode == true,
                isSelected = old?.isSelected == true,
            )
        }
    }
}

data class HistoryIllustFeedItem(
    override val entity: HistoryRecord,
    val illust: Illust,
    val isPlaceholder: Boolean = false,
    val isSelectionMode: Boolean = false,
    val isSelected: Boolean = false,
    override val visitTime: Long = entity.viewedAt,
) : HistoryFeedItem {
    override fun equals(other: Any?): Boolean =
        other is HistoryIllustFeedItem && other.entity == entity &&
            other.isSelectionMode == isSelectionMode && other.isSelected == isSelected && other.visitTime == visitTime

    override fun hashCode(): Int = 31 * (
        31 * (31 * entity.hashCode() + isSelectionMode.hashCode()) + isSelected.hashCode()
        ) + visitTime.hashCode()
}

data class HistoryNovelFeedItem(
    override val entity: HistoryRecord,
    val novel: Novel,
    val isSelectionMode: Boolean = false,
    val isSelected: Boolean = false,
    override val visitTime: Long = entity.viewedAt,
) : HistoryFeedItem {
    override fun equals(other: Any?): Boolean =
        other is HistoryNovelFeedItem && other.entity == entity &&
            other.isSelectionMode == isSelectionMode && other.isSelected == isSelected && other.visitTime == visitTime

    override fun hashCode(): Int = 31 * (
        31 * (31 * entity.hashCode() + isSelectionMode.hashCode()) + isSelected.hashCode()
        ) + visitTime.hashCode()
}

sealed interface HistoryFeedCursor {
    val scope: HistoryFeedScope

    data class Local(override val scope: HistoryFeedScope, val anchor: HistoryCursor) : HistoryFeedCursor

    data class Online(
        override val scope: HistoryFeedScope,
        val before: String,
        val generation: String,
    ) : HistoryFeedCursor
}

class HistoryFeedSource(
    private val historyType: Int,
    private val searchVm: HistorySearchSharedViewModel,
    private val history: BrowseHistory,
    private val sync: HistorySync,
) : FeedSource<HistoryFeedCursor> {

    private val types = historyTypes(historyType)

    override fun pagingPolicy(): FeedPagingPolicy = FeedPagingPolicy.Unlimited

    override suspend fun load(cursor: HistoryFeedCursor?): FeedPage<HistoryFeedCursor> {
        val scope = searchVm.currentScope(history)
        if (cursor != null && cursor.scope != scope) throw CancellationException("History scope changed")
        if (cursor == null) searchVm.markApplied(historyType, scope)
        if (scope.onlineTab == historyType) return loadOnline(scope, cursor as? HistoryFeedCursor.Online)
        val page = withContext(Dispatchers.IO) {
            val rows = readHistoryRows(history, sync, scope, types, (cursor as? HistoryFeedCursor.Local)?.anchor, PAGE_SIZE + 1)
            val visible = rows.take(PAGE_SIZE)
            val next = if (rows.size > PAGE_SIZE) HistoryFeedCursor.Local(scope, visible.last().toCursor()) else null
            FeedPage<HistoryFeedCursor>(visible.map(::historyFeedItem), next)
        }
        if (searchVm.currentScope(history) != scope) throw CancellationException("History scope changed")
        seedHistorySnapshots(page.items)
        return page
    }

    private suspend fun loadOnline(
        scope: HistoryFeedScope,
        cursor: HistoryFeedCursor.Online?,
    ): FeedPage<HistoryFeedCursor> {
        val viewer = history.viewer.value
        val seed = if (cursor == null) searchVm.consumeFirstOnlinePage(scope) else null
        val result = seed ?: sync.searchOnline(
            viewer,
            types,
            requireNotNull(scope.query),
            cursor?.before,
            cursor?.generation,
        )
        if (searchVm.currentScope(history) != scope) throw CancellationException("History scope changed")
        val notice = when (result) {
            is HistoryOnlineSearchResult.Page -> {
                if (!result.partial) {
                    searchVm.showOnlineNotice(scope, null)
                    val items = withContext(Dispatchers.IO) { result.rows.map(::historyFeedItem) }
                    return FeedPage(items, result.nextCursor?.let { HistoryFeedCursor.Online(scope, it, result.generation) })
                }
                HistoryOnlineSearchNotice.Partial
            }
            HistoryOnlineSearchResult.PermissionRequired -> HistoryOnlineSearchNotice.Permission
            HistoryOnlineSearchResult.Unavailable, HistoryOnlineSearchResult.RestartRequired -> HistoryOnlineSearchNotice.Retry
            HistoryOnlineSearchResult.Inactive -> {
                searchVm.stopOnlineSearch()
                throw CancellationException("History search closed")
            }
        }
        searchVm.showOnlineNotice(scope, notice)
        throw IOException()
    }

    private companion object {
        const val PAGE_SIZE = 30
    }
}

internal fun historyTypes(tab: Int): List<String> = when (tab) {
    0 -> listOf("illust", "manga")
    1 -> listOf("novel")
    else -> listOf("user")
}

internal fun readHistoryRows(
    history: BrowseHistory,
    sync: HistorySync,
    scope: HistoryFeedScope,
    types: List<String>,
    before: HistoryCursor?,
    limit: Int,
): List<HistoryRecord> {
    val local = history.page(scope.uid, types, scope.query, before, limit)
    val viewer = history.viewer.value
    if (scope.uid == 0L || viewer.uid != scope.uid || viewer.generation != scope.generation ||
        history.savesHistory()
    ) {
        return local
    }
    val cloud = sync.project(viewer, types, scope.query, before, limit)
    if (cloud.isEmpty()) return local
    val rows = local.associateByTo(linkedMapOf()) { it.target }
    for (remote in cloud) {
        val existing = rows[remote.target]
        rows[remote.target] = if (existing == null) {
            remote
        } else {
            existing.copy(
                viewedAt = maxOf(existing.viewedAt, remote.viewedAt),
                title = existing.title ?: remote.title,
                payload = existing.payload.ifEmpty { remote.payload },
                thumbnailUrl = existing.thumbnailUrl ?: remote.thumbnailUrl,
                name = existing.name ?: remote.name,
            )
        }
    }
    return rows.values.sortedWith(
        compareByDescending<HistoryRecord> { it.viewedAt }.thenBy { it.targetType }.thenByDescending { it.targetId },
    ).take(limit)
}

internal fun historyFeedItem(row: HistoryRecord): HistoryFeedItem =
    when (row.targetType) {
        "user" -> row.toUserFeedItem()
        "novel" -> {
            val snapshot = readHistorySnapshot(row, Novel::class.java)?.takeIf { it.id == row.targetId }
            HistoryNovelFeedItem(
                row,
                snapshot ?: Novel(
                    id = row.targetId,
                    title = row.title,
                    user = row.name?.let { User(name = it) },
                    image_urls = row.thumbnailUrl?.let { ImageUrls(medium = it) },
                )
            )
        }
        else -> {
            val snapshot = readHistorySnapshot(row, Illust::class.java)?.takeIf { it.id == row.targetId }
            HistoryIllustFeedItem(
                row,
                snapshot ?: Illust(
                    id = row.targetId,
                    type = row.targetType,
                    title = row.title,
                    user = row.name?.let { User(name = it) },
                    image_urls = row.thumbnailUrl?.let { ImageUrls(medium = it) },
                ),
                isPlaceholder = snapshot == null
            )
        }
    }

private fun <T> readHistorySnapshot(row: HistoryRecord, type: Class<T>): T? =
    runCatching { Shaft.sGson.fromJson(row.payload, type) }.getOrNull()

internal fun seedHistorySnapshots(items: List<FeedItem>) {
    items.filterIsInstance<HistoryIllustFeedItem>().forEach {
        if (!it.isPlaceholder && ObjectPool.current<Illust>(it.illust.id) == null) {
            ObjectPool.seedUntrusted(it.illust)
        }
    }
}

// ── Renderers（原 HistoryIllustViewHolder / HistoryNovelViewHolder 的绑定逻辑）──────────
// 定义成 FragmentHistoryList 扩展：renderer 只在 onCreateRenderers() 里 new，随 view 生死，
// 引用 fragment 的方法安全（不违反 FeedSource 的零捕获约定）。

/** 已挂载或重新挂载的历史插画卡直接读快照索引刷新快照标记；多选态不显示。 */
internal fun renderHistorySnapshotButton(binding: CellHistoryIllustV3Binding, item: HistoryIllustFeedItem) {
    binding.snapshotButton.isVisible =
        !item.isSelectionMode && SnapshotIndex.entryFor(item.illust.id) != null
}

fun FragmentHistoryList.historyIllustRenderer(): FeedRenderer<HistoryIllustFeedItem, CellHistoryIllustV3Binding> =
    feedRenderer(
        inflate = CellHistoryIllustV3Binding::inflate,
        create = { cell ->
            // 监听只挂一次,点击那一刻经 cell.item 取当下条目(框架约定:绑定零 lambda 分配)
            val binding = cell.binding
            binding.root.setOnClickListener {
                val item = cell.itemOrNull ?: return@setOnClickListener
                if (item.isSelectionMode) {
                    toggleHistorySelect(item.entity)
                } else if (item.isPlaceholder) {
                    val context = binding.root.context
                    context.startActivity(
                        Intent(context, TemplateActivity::class.java).apply {
                            putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.PLAZA_OPEN_ILLUST.key)
                            putExtra(Params.ILLUST_ID, item.entity.targetId)
                        }
                    )
                } else {
                    openHistoryIllust(item.illust)
                }
            }
            binding.root.setOnLongClickListener {
                val item = cell.itemOrNull ?: return@setOnLongClickListener false
                ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                if (!item.isSelectionMode) confirmDeleteHistory(item.entity)
                true
            }
            binding.deleteItem.setOnClickListener {
                cell.itemOrNull?.let { item -> confirmDeleteHistory(item.entity) }
            }
            binding.author.setOnClickListener {
                cell.itemOrNull?.illust?.user?.id?.takeIf { it > 0L }?.let { uid -> openHistoryUser(uid) }
            }
            // 快照标记：这件作品本地有快照时，点它直接进离线详情页（不走在线详情）。
            // 索引在点击那一刻现读 —— 期间快照可能刚被删掉，读到 null 就当没这个按钮。
            binding.snapshotButton.setOnClickListener {
                val item = cell.itemOrNull ?: return@setOnClickListener
                if (item.isSelectionMode) return@setOnClickListener
                val entry = SnapshotIndex.entryFor(item.illust.id) ?: return@setOnClickListener
                openHistorySnapshot(entry)
            }
        },
        recycle = { it.binding.illustImage.recycleHistoryImage() },
        attach = { cell -> cell.itemOrNull?.let { renderHistorySnapshotButton(cell.binding, it) } },
        // Only card controls and the displayed time changed. Keep the current cover request.
        changePayload = { old, new ->
            if (old.entity == new.entity &&
                (
                    old.visitTime != new.visitTime ||
                        old.isSelectionMode != new.isSelectionMode || old.isSelected != new.isSelected
                    )
            ) {
                PAYLOAD_HISTORY_SELECTION
            } else {
                null
            }
        },
        bindPayloads = { cell, payloads ->
            val item = cell.item
            if (payloads.isNotEmpty() && payloads.all { it === PAYLOAD_HISTORY_SELECTION }) {
                cell.binding.time.text = formatHistoryTime(cell.binding.root.context, item.visitTime)
                HistorySelectBadge.bindSelection(
                    cell.binding.selectCheck, cell.binding.deleteItem,
                    item.isSelectionMode, item.isSelected,
                )
                // 进入/退出多选时重算，仍不重发封面请求。
                renderHistorySnapshotButton(cell.binding, item)
                true
            } else {
                false
            }
        },
    ) { cell ->
        val binding = cell.binding
        val item = cell.item
        val illust = item.illust
        val entity = item.entity
        val context = binding.root.context

        // 只按元数据驱动宽高比,宽度交给瀑布流列自身(DynamicHeightImageView 在 onMeasure 用真实
        // 列宽算高,对齐 recy_illust_stagger)。
        //
        // 这里曾经是 `itemWidth = (screenWidth - 4dp*6) / 2` 再把像素宽高钉死在 layoutParams 上。
        // 那个 /2 是 legacy 写死两列时代的残留:LayoutManager 改成跟随「每行几列」设置之后,3/4 列
        // 时 ImageView 仍按屏宽/2 量,塞进屏宽/3 的卡里被横向裁掉,而高度又按错的宽度算出来,
        // 卡整体高 1.5~2 倍。默认值是 2 列,所以只在非默认档露馅。
        // 顺带治了绝对像素的老毛病:复用的卡片横竖屏切换后会揣着旧方向的尺寸。
        val ratio = if (illust.width > 0 && illust.height > 0) {
            (illust.height.toFloat() / illust.width)
                .coerceIn(MIN_HISTORY_HEIGHT_RATIO, MAX_HISTORY_HEIGHT_RATIO)
        } else {
            1f
        }
        binding.illustImage.setHeightRatio(ratio)
        // 请求尺寸必须显式 override,不能靠 Glide 自己量。
        //
        // 旧代码把像素宽高钉在 layoutParams 上,恰好命中 Glide SizeDeterminer 的第一个分支
        //（`paramSize > 0` 直接采用）—— 它是无意中在替 override 干活。改成 wrap_content 之后
        // paramSize 是 -2,会掉到 `view.getHeight()`,而 setHeightRatio 只 requestLayout()、
        // 不同步改 getHeight(),bind 又发生在 measure 之前 → 复用的 holder 上读到的是**上一条目
        // 的高**。scaleType=centerCrop 让 into(ImageView) 按「请求尺寸的宽高比」解码裁图,随后
        // view 按新 ratio 重新量高、再 centerCrop 一次 → 二次裁切放大,图糊且只剩一小块
        //（Glide 不会因为 relayout 重发请求）。同 recy_illust_stagger 那段注释治的病。
        val columnWidth = historyColumnWidthPx
        binding.illustImage.bindHistoryImage(
            resolveIllustThumbnailUrl(illust),
            columnWidth,
            (columnWidth * ratio).toInt().coerceAtLeast(1),
            R.color.v3_surface_2,
        )
        binding.title.text = illust.title ?: context.getString(R.string.history_record_id, entity.targetId.toString())
        binding.author.text = illust.user?.name.orEmpty()
        binding.time.text = formatHistoryTime(context, item.visitTime)

        when {
            illust.isGif() -> { binding.pSize.isVisible = true; binding.pSize.text = getString(R.string.illust_badge_gif) }
            illust.page_count > 1 -> {
                binding.pSize.isVisible = true
                binding.pSize.text = String.format(Locale.getDefault(), "%dP", illust.page_count)
            }
            else -> binding.pSize.isVisible = false
        }

        HistorySelectBadge.bindSelection(
            binding.selectCheck, binding.deleteItem, item.isSelectionMode, item.isSelected,
        )
        // 有离线快照的作品在封面右下角挂一枚标记（点开直接进离线详情页）。判定读
        // SnapshotIndex 的内存 Map，绑定热路径上零 IO；索引建好 / 快照增删时由
        // FragmentHistoryList.observeSnapshotRevision 刷新屏上卡片。多选态不显示，见布局注释。
        renderHistorySnapshotButton(binding, item)
    }

fun FragmentHistoryList.historyNovelRenderer(): FeedRenderer<HistoryNovelFeedItem, CellHistoryNovelV3Binding> =
    feedRenderer(
        inflate = CellHistoryNovelV3Binding::inflate,
        create = { cell ->
            // 同 historyIllustRenderer:监听只挂一次,点击时经 cell.item 取当下条目
            val binding = cell.binding
            binding.root.setOnClickListener { v ->
                val item = cell.itemOrNull ?: return@setOnClickListener
                if (item.isSelectionMode) {
                    toggleHistorySelect(item.entity)
                } else if (!v.context.tryOpenNovelReaderDirect(item.novel.id)) {
                    v.context.startActivity(Intent(v.context, TemplateActivity::class.java).apply {
                        putExtra(Params.CONTENT, item.novel)
                        putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.NOVEL_DETAIL.key)
                        putExtra("hideStatusBar", true)
                    })
                }
            }
            binding.root.setOnLongClickListener {
                val item = cell.itemOrNull ?: return@setOnLongClickListener false
                ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                if (!item.isSelectionMode) confirmDeleteHistory(item.entity)
                true
            }
            binding.deleteItem.setOnClickListener {
                cell.itemOrNull?.let { item -> confirmDeleteHistory(item.entity) }
            }
            binding.author.setOnClickListener {
                cell.itemOrNull?.novel?.user?.id?.takeIf { it > 0L }?.let { uid -> openHistoryUser(uid) }
            }
        },
        recycle = { it.binding.illustImage.recycleHistoryImage() },
        // 同 historyIllustRenderer：选择态只刷勾标与删除钮，避免重发 Glide 造成封面闪烁。
        changePayload = { old, new ->
            if (old.entity == new.entity &&
                (
                    old.visitTime != new.visitTime ||
                        old.isSelectionMode != new.isSelectionMode || old.isSelected != new.isSelected
                    )
            ) {
                PAYLOAD_HISTORY_SELECTION
            } else {
                null
            }
        },
        bindPayloads = { cell, payloads ->
            val item = cell.item
            HistorySelectBadge.bindSelectionPayload(
                payloads, cell.binding.selectCheck, cell.binding.deleteItem,
                item.isSelectionMode, item.isSelected,
            ).also { bound ->
                if (bound) cell.binding.time.text = formatHistoryTime(cell.binding.root.context, item.visitTime)
            }
        },
    ) { cell ->
        val binding = cell.binding
        val item = cell.item
        val novel = item.novel
        val entity = item.entity
        val context = binding.root.context

        binding.illustImage.bindHistoryImage(
            GlideUtil.getUrl(novel.image_urls?.medium),
            placeholder = R.color.v3_surface_2,
        )
        binding.title.text = novel.title ?: context.getString(R.string.history_record_id, entity.targetId.toString())
        binding.author.text = novel.user?.name.orEmpty()
        binding.time.text = formatHistoryTime(context, item.visitTime)
        // AI 角标：官方标记或标签命中（issue #1252，与屏蔽/详情页同口径）
        binding.badgeAi.isVisible = IllustNovelFilter.isAiWork(novel)

        HistorySelectBadge.bindSelection(
            binding.selectCheck, binding.deleteItem, item.isSelectionMode, item.isSelected,
        )
    }
