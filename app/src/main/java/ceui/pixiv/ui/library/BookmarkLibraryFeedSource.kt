package ceui.pixiv.ui.library

import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedPagingPolicy
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.db.mirror.AgeFilter
import ceui.pixiv.db.mirror.AiFilter
import ceui.pixiv.db.mirror.BookmarkFilter
import ceui.pixiv.db.mirror.BookmarkSort
import ceui.pixiv.db.mirror.BooleanQueryParser
import ceui.pixiv.db.mirror.BooleanQueryResult
import ceui.pixiv.db.mirror.FollowingArtistProfileEntity
import ceui.pixiv.db.mirror.FollowingArtistTagCategory
import ceui.pixiv.db.mirror.FollowingArtistTagEntity
import ceui.pixiv.db.mirror.FollowingSearchScope
import ceui.pixiv.db.mirror.BookmarkMirrorMetadata
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.ui.common.FollowingArtistSearchMeta
import ceui.pixiv.ui.common.FollowingMatchedTag
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.common.NovelFeedItem
import ceui.pixiv.ui.common.UserFeedItem
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/** 默认顺序带稳定的收藏序号；其他排序仍用 offset。游标只在本地列表内流转。 */
internal data class BookmarkLibraryCursor(val consumed: Int, val afterSeq: Long? = null) {
    override fun toString(): String = afterSeq?.let { "$consumed@$it" } ?: consumed.toString()

    companion object {
        fun parse(value: String?): BookmarkLibraryCursor {
            val parts = value?.split('@', limit = 2).orEmpty()
            return BookmarkLibraryCursor(
                parts.firstOrNull()?.toIntOrNull() ?: 0,
                parts.getOrNull(1)?.toLongOrNull(),
            )
        }
    }
}

/**
 * 收藏库的数据源：**纯本地**，一次查一页镜像表。
 *
 * ## 游标为什么是 String
 *
 * 本页复用 [ceui.pixiv.ui.common.IllustFeedFragment]（白拿标准瀑布流卡、长按菜单、
 * 详情回传、收藏红心广播同步），而它把游标类型钉死成 `String`。本地分页真正需要的
 * 是本地分页位置，所以这里把已读行数与默认排序的收藏序号编码进字符串。
 * 页面同时把 `detailContinuationCursor` 覆写成 null —— 详情页的续拉会把游标当
 * `@Url` 直接请求，本地 offset 绝不能流到那条路上去。
 *
 * ## 分页边界
 *
 * 默认收藏顺序按上一页最后一条的 bookmarkSeq 续读：边同步边浏览时，用户可能取消已读
 * 收藏或新增表头，行数 offset 会随之漂移、跳过未读内容。其他排序 / 筛选仍使用 offset；
 * 每种排序又都补了 `targetId DESC` 作全序兜底键（见 [ceui.pixiv.db.mirror.BookmarkMirrorQuery]），
 * 并列行的次序不会在两次查询之间抖动。
 *
 * ## 内容过滤跟着「它替代的那个页面」走
 *
 * **不是 `raw`（完全不过滤）**。本页替代的是「我的插画/小说收藏」，而那两个页面的既定
 * 立场是：反刷屏阈值（小说的字数/超长 tag）不该裁剪用户自己的藏书，但**屏蔽标签 / 屏蔽
 * 画师 / R18 / AI 屏蔽照常生效** —— 那几条是用户对特定对象或类别的显式表态，换个入口
 * 就绕过去，等于这个新页面偷偷把用户明确说过不想看的东西放了进来。
 *
 * 两处让步，都用仓库既有的那条规则（「点进专属页就别再用全局过滤把它清空」）：
 * - 用户在筛选面板里**显式选了分级**（R-18 / R-18G / 全年龄）→ 跳过全局 R18 过滤，
 *   否则那个控件会变成一个永远筛出 0 条的死按钮；
 * - 显式选了 AI 档同理。
 *
 * 「作品状态」那一维交给 SQL（[BookmarkMirrorQuery]）：它还要能**反过来只看失效的**，
 * 好让用户找出来清理，所以这里一律 `skipVisibleFilter`，不做二次挡。
 *
 * ## 零 Fragment 捕获
 *
 * 只持有 [viewModel]（同一 ViewModelStore、同生命周期），筛选条件每次 [load] 现读 ——
 * 用户在 sheet 里改完条件，页面调一次 `forceRefresh()` 就是新结果，数据源不用重建。
 */
class BookmarkLibraryFeedSource(
    private val viewModel: BookmarkLibraryViewModel,
    /** 决定每行 payload 解析成插画卡、小说卡还是用户卡。同一张表、同一套查询，只有这一步不同。 */
    private val contentType: MirrorContentType,
    private val mirrorMetadata: BookmarkMirrorMetadata? = null,
) : FeedSource<String> {

    override suspend fun load(cursor: String?): FeedPage<String> {
        val position = BookmarkLibraryCursor.parse(cursor)
        val offset = position.consumed
        val filter = viewModel.filter.value
        val knownStats = viewModel.shelfStats.value
        val stableOrder = !filter.isMultiShelf && filter.sort == BookmarkSort.BOOKMARK_NEWEST && !filter.hasAnyCondition
        if (filter.shelfKey.isEmpty()) {
            Timber.tag(TAG).w("VM 尚未绑定书架，返回空页")
            return FeedPage(emptyList(), null)
        }
        val rows = BookmarkLibraryRepo.page(filter, PAGE_SIZE, offset, position.afterSeq.takeIf { stableOrder })
        val ownerUid = if (contentType == MirrorContentType.USER && viewModel.bound) viewModel.shelf.ownerUid else 0L
        val artistIds = if (contentType == MirrorContentType.USER && ownerUid > 0L) {
            rows.map { it.targetId }.distinct()
        } else {
            emptyList()
        }
        // 关注库每页批量一次查询本地档案与标签，避免逐卡 N+1；零网络请求。
        val artistProfiles = if (artistIds.isNotEmpty()) {
            BookmarkLibraryRepo.followingProfilesByIds(ownerUid, artistIds)
        } else {
            emptyMap()
        }
        val artistTags = if (artistIds.isNotEmpty()) {
            BookmarkLibraryRepo.followingTagsForArtists(ownerUid, artistIds)
        } else {
            emptyMap()
        }
        val metadata = mirrorMetadata?.takeIf { rows.any { row -> row.metadataRevision != null } }
        val illusts = if (metadata != null && contentType == MirrorContentType.ILLUST) {
            withContext(Dispatchers.IO) { metadata.readIllusts(rows) }
        } else {
            null
        }
        val novels = if (metadata != null && contentType == MirrorContentType.NOVEL) {
            withContext(Dispatchers.IO) { metadata.readNovels(rows) }
        } else {
            null
        }
        val items: List<FeedItem> = withContext(Dispatchers.Default) {
            val positiveTerms = when (val parsed = BooleanQueryParser.parse(filter.keyword)) {
                is BooleanQueryResult.Parsed -> parsed.positiveTerms
                else -> emptyList()
            }
            rows.mapIndexedNotNull { index, row ->
                when (contentType) {
                    MirrorContentType.ILLUST ->
                        IllustFeedItem.of(
                            if (illusts != null) illusts[index] else BookmarkLibraryRepo.toIllust(row),
                            skipR18Filter = filter.age != AgeFilter.ANY,
                            skipAiFilter = filter.ai != AiFilter.ANY,
                            skipVisibleFilter = true,
                        )
                    MirrorContentType.NOVEL ->
                        (if (novels != null) novels[index] else BookmarkLibraryRepo.toNovel(row))?.let { novel ->
                            NovelFeedItem.of(
                                novel,
                                skipR18Filter = filter.age != AgeFilter.ANY,
                                skipAiFilter = filter.ai != AiFilter.ANY,
                                skipSpamFilter = true,
                            )
                        }
                    MirrorContentType.USER ->
                        BookmarkLibraryRepo.toUserPreview(row)
                            ?.takeIf { it.user != null }
                            ?.let { preview ->
                                val meta = buildFollowingMeta(
                                    filter = filter,
                                    positiveTerms = positiveTerms,
                                    preview = preview,
                                    profile = artistProfiles[row.targetId],
                                    cachedTags = artistTags[row.targetId].orEmpty(),
                                )
                                UserFeedItem(preview, meta)
                            }
                }
            }
        }
        // 不足一页 = 到底了。注意判据是**查回来的行数**而不是映射后的条目数：
        // 中间夹着几条反序列化失败的坏行时，用条目数会提前判定到底，把后面的收藏全吞掉。
        val nextCursor = if (rows.size < PAGE_SIZE) {
            null
        } else {
            BookmarkLibraryCursor(
                offset + rows.size,
                rows.last().bookmarkSeq.takeIf { stableOrder },
            ).toString()
        }
        // 锚点取原始 SQL 行，不能取被全局屏蔽规则过滤后的卡片。
        viewModel.recordLoadedPage(
            filter,
            offset + rows.size,
            rows.lastOrNull()?.bookmarkSeq,
            firstBookmarkSeq = rows.firstOrNull()?.bookmarkSeq,
            firstPage = cursor == null,
            queriedStats = knownStats,
            exhaustedAt = knownStats.takeIf { rows.size < PAGE_SIZE },
        )
        return FeedPage(items, nextCursor)
    }

    /**
     * 本地翻页没有网络代价，所以**间隔闸门**（`minPageIntervalMs`）可以整个去掉 ——
     * 那一条是为了别把 pixiv 打成 429 才存在的，对着自己的 SQLite 只会让用户滑到一半白等。
     *
     * 但**页数预算必须留着**，不能直接用 [FeedPagingPolicy.Unlimited]：预算除了限流，
     * 还是唯一约束「列表能长到多大」的东西。[FeedViewModel] 是把翻过的页**累加**在内存里的，
     * 而收藏几万件的用户在这里一路甩下去是零成本的 —— 3 万条 `Illust`（每条带 tags /
     * user / image_urls）能吃掉上百 MB，直接 OOM。留着预算：连着甩满
     * [BURST_PAGE_BUDGET] 页（约 1800 件）就停下来等用户点 footer，而只要停手超过
     * `burstIdleResetMs` 预算就归零 —— 正常人怎么翻都碰不到，跑飞的那种翻法会被截住。
     */
    private fun buildFollowingMeta(
        filter: BookmarkFilter,
        positiveTerms: List<String>,
        preview: ceui.pixiv.api.model.UserPreview,
        profile: FollowingArtistProfileEntity?,
        cachedTags: List<FollowingArtistTagEntity>,
    ): FollowingArtistSearchMeta? {
        val wantsBio = filter.followingSearchScope == FollowingSearchScope.BIO ||
            (filter.followingSearchScope == FollowingSearchScope.ALL && filter.keyword.isNotBlank())
        val bio = if (wantsBio) {
            profile?.comment?.trim()?.takeIf { it.isNotEmpty() }
                ?: preview.user?.comment?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }

        val tagMatchers = buildList {
            if (filter.followingSearchScope != FollowingSearchScope.BIO) {
                addAll(positiveTerms)
            }
            addAll(filter.tagNames)
        }.filter { it.isNotBlank() }.distinct()

        val matchedTags = if (tagMatchers.isNotEmpty()) {
            val candidates = LinkedHashMap<String, FollowingMatchedTag>()
            cachedTags.forEach { t ->
                candidates[t.tagName] = FollowingMatchedTag(
                    displayName = t.displayName,
                    translatedName = t.translatedName,
                    workCount = t.workCount,
                    categoryMask = t.categoryMask,
                )
            }
            // 兜底预览作品里的标签（尚未进入本地标签表时同样可点）
            preview.illusts.asSequence().filter { it.visible != false }.forEach { work ->
                val workMask = if (work.type == "manga") {
                    FollowingArtistTagCategory.MANGA
                } else {
                    FollowingArtistTagCategory.ILLUST
                }
                work.tags.orEmpty().forEach { tag ->
                    val name = tag.name?.takeIf { it.isNotBlank() } ?: return@forEach
                    val key = name.lowercase(Locale.ROOT)
                    if (key !in candidates) {
                        candidates[key] = FollowingMatchedTag(
                            displayName = name,
                            translatedName = tag.translated_name.orEmpty(),
                            workCount = 0,
                            categoryMask = workMask,
                        )
                    }
                }
            }
            preview.novels.orEmpty().asSequence().filter { it.visible != false }.flatMap { it.tags.orEmpty().asSequence() }
                .forEach { tag ->
                    val name = tag.name?.takeIf { it.isNotBlank() } ?: return@forEach
                    val key = name.lowercase(Locale.ROOT)
                    if (key !in candidates) {
                        candidates[key] = FollowingMatchedTag(
                            displayName = name,
                            translatedName = tag.translated_name.orEmpty(),
                            workCount = 0,
                            categoryMask = FollowingArtistTagCategory.NOVEL,
                        )
                    }
                }
            candidates.values
                .filter { candidate ->
                    val nameLower = candidate.displayName.lowercase(Locale.ROOT)
                    val transLower = candidate.translatedName.lowercase(Locale.ROOT)
                    tagMatchers.any { term ->
                        nameLower.contains(term) || transLower.contains(term)
                    }
                }
                .sortedWith(compareByDescending<FollowingMatchedTag> { it.workCount }.thenBy { it.displayName })
                .take(MAX_MATCHED_TAGS_PER_CARD)
        } else {
            emptyList()
        }

        val showMeta = filter.hasAnyCondition || filter.isMultiShelf || matchedTags.isNotEmpty() || bio != null
        if (!showMeta && profile == null) return null

        val meta = FollowingArtistSearchMeta(
            illustCount = profile?.illustCount ?: -1,
            mangaCount = profile?.mangaCount ?: -1,
            novelCount = profile?.novelCount ?: -1,
            hasIllust = profile?.hasIllust == true,
            hasManga = profile?.hasManga == true,
            hasUgoira = profile?.hasUgoira == true,
            hasNovel = profile?.hasNovel == true,
            hasAi = profile?.hasAi == true,
            hasR18 = profile?.hasR18 == true,
            hasR18G = profile?.hasR18G == true,
            bioSnippet = bio,
            matchedTags = matchedTags,
        )
        return meta.takeIf { it.hasContent }
    }

    override fun pagingPolicy(): FeedPagingPolicy = LOCAL_POLICY

    private companion object {
        const val TAG = "BookmarkLibrary"
        const val MAX_MATCHED_TAGS_PER_CARD = 6

        /** 本地一页 60 条：查询是索引扫描，反序列化才是大头，60 条约几毫秒。 */
        const val PAGE_SIZE = 60

        /** 一串连着翻最多累积多少页（× [PAGE_SIZE] ≈ 1800 件）。 */
        const val BURST_PAGE_BUDGET = 30

        val LOCAL_POLICY = FeedPagingPolicy(
            maxAutoPages = BURST_PAGE_BUDGET,
            minPageIntervalMs = 0L,
        )
    }
}
