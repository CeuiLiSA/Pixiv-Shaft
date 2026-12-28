package ceui.pixiv.ui.detail

import android.text.TextUtils
import ceui.lisa.BuildConfig
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.core.Mapper
import ceui.lisa.database.AppDatabase
import ceui.lisa.model.ListIllust
import ceui.pixiv.api.model.Illust
import ceui.lisa.http.fromJson
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Comment
import ceui.pixiv.api.model.ObjectType
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.artlist.ArtlistRepository
import ceui.pixiv.ui.artlist.WorkCommunityResponse
import ceui.pixiv.utils.fetchFullIllustDetail
import ceui.pixiv.utils.reconcileViewerStateFromMirror
import ceui.pixiv.utils.isFullDetail
import ceui.pixiv.utils.isRestrictedCaptionMissing
import ceui.pixiv.db.RecordType
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.ui.common.IllustFeedItem
import ceui.pixiv.ui.comments.CommentTarget
import ceui.pixiv.ui.comments.CommentsFirstPageCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * ArtworkV3 详情页的 feeds 数据源。零捕获:只持有 [illustId]。
 *
 * - 首页 `load(null)`:解析出完整详情 bean → 拼「顶部大图页 + header 区块 + 相关作品第 1 页」,
 *   cursor = 相关 nextUrl;
 * - 翻页 `load(cursor)`:拉相关下一页。
 *
 * 相关作品**不随首屏加载**——首屏只出大图 + header,相关等区块滚到可见才懒载(见 [ArtworkSection]),
 * 对齐用户「进页时别发多余请求」的诉求。
 */
class ArtworkV3FeedSource(
    private val illustId: Long,
    /** false = 平板排版：作品图由舞台渲染（ArtworkTabletStage），列表里不出图片条目。 */
    private val includePages: Boolean = true,
) : FeedSource<String> {

    override suspend fun load(cursor: String?): FeedPage<String> {
        if (cursor != null) {
            // 翻页:相关作品第 2 页起(第 1 页由「相关」区块滚到可见时才懒加载,见 ArtworkSection.RELATED)。
            Timber.tag(ARTWORK_LAZY_TAG).d("load(cursor) 相关翻页 illustId=%d cursor=%s", illustId, cursor)
            val (related, nextUrl) = fetchArtworkRelated(illustId, cursor)
            return FeedPage(related, nextUrl)
        }

        // 首屏只出「顶部大图 + header」;相关作品**不在此拉**——否则刚点进页面就立刻发 related
        // 请求(用户明明还没往下翻)。等「相关作品」区块真正滚到可见,ArtworkSection.RELATED 才拉
        // 第 1 页并原子追加条目/交接游标，重新开启分页。cursor=null 表示暂无下一页。
        Timber.tag(ARTWORK_LAZY_TAG).d("进页 load(null) 开始 illustId=%d", illustId)
        val illust = reconcileViewerStateFromMirror(resolveFullIllust())
        Timber.tag(ARTWORK_LAZY_TAG).d(
            "进页只出「大图 + header」,不拉 related/comments/authorWorks illustId=%d", illustId,
        )
        val pages = if (includePages) buildArtworkPageItems(illust) else emptyList()
        val captionSource = ObjectPool.current<Illust>(illust.id) ?: illust
        return FeedPage(pages + buildArtworkHeaderItems(illust, captionSource), null)
    }

    /**
     * 解析完整详情 bean,依次:
     * 1. 池里已是完整版 → 直接用(从列表页进来的常态,零请求);
     * 2. 回 v1/illust/detail 拉完整版(顺带覆盖池)——覆盖精简来源 / 深链接;
     * 3. 拉取失败 / 已删,但池里有(精简)bean → 降级用它(issue #569:按 Tag 筛选等);
     * 4. 池空 + 拉取失败(离线深链接 / widget 冷启)→ 退回浏览历史 DB,
     *    入池后返回,避免离线时看过的作品也整页空白(对齐 legacy loadData 的兜底链)。
     *
     * ⚠️ 这一步是**首屏的阻塞路径**:它一走网络,整页就没有任何条目可提交,详情页(骨架图为 null)
     * 会画出全屏转圈。所以判据只能问一件事——「池里这条 bean 够不够把首屏画出来」,也就是
     * [isFullDetail] 的图片字段。**不要**再往这里挂「顺便补个字段」类的条件:那类补拉一律走后台
     * (见 [ArtworkV3ViewModel] 的 caption 补拉),落池后靠 observer 增量改条目。
     *
     * 兜底链全部落空时**抛异常**,不返回 null:返回 null 会被 [load] 变成一页「成功的空结果」,
     * 于是 [ceui.pixiv.feeds.FeedUiState.showEmptyState] 亮起——用户看到的是「居然啥也没有」
     * 加一张空态插图(和作品被删一个样),既没有「点击重试」,联网后
     * [ceui.pixiv.feeds.FeedFragment.onNetworkRestored] 也不会自动刷新(它只认全屏错误态)。
     * 飞行模式下点开一个没看过的作品就是这个死胡同。抛出去才能进
     * [ceui.pixiv.feeds.FeedUiState.showFullscreenError],拿回重试入口与联网自动刷新。
     */
    private suspend fun resolveFullIllust(): Illust {
        val existing = ObjectPool.get<Illust>(illustId).value
        if (existing != null && existing.isFullDetail()) {
            Timber.tag(ARTWORK_LAZY_TAG).d("resolveFullIllust: 池里已是完整版,零 API 直接用 illustId=%d", illustId)
            return existing
        }
        Timber.tag(ARTWORK_LAZY_TAG).d(
            "resolveFullIllust: 池里%s,回 v1/illust/detail 拉完整版(唯一进页 API) illustId=%d",
            if (existing == null) "无此作品" else "只有精简版", illustId,
        )
        // 传输层异常留一份:它决定错误态是「网络不可用 + 去网络测试」还是「无权限查看的作品」。
        var transportError: Throwable? = null
        fetchFullIllustDetail(illustId, onTransportError = { transportError = it })?.let { return it }
        Timber.tag(ARTWORK_LAZY_TAG).w("resolveFullIllust: 拉完整版失败,降级/兜底 illustId=%d", illustId)
        if (existing != null) return existing
        val cached = withContext(Dispatchers.IO) {
            val row = runCatching {
                AppDatabase.getAppDatabase(Shaft.getContext()).generalDao()
                    .getByRecordTypeAndId(RecordType.VIEW_ILLUST_HISTORY, illustId)
                    ?.typedObject<Illust>()
            }.getOrNull()
            // 顺带覆盖池让 FAB VM 的 observer fire。
            // ObjectPool.update 内部 setValue 抛后台线程异常会自愈成 postValue,IO 线程调用安全。
            // 历史快照的 viewer 态是浏览当时的:同样清成未知并标记不可信,交给镜像补。
            row?.also { ObjectPool.seedUntrusted(it) }
        }
        if (cached != null) return cached
        throw transportError ?: IllustDetailUnavailableException()
    }

    /**
     * 接口答复了、但这条作品拿不到(已删 / 无权限 / 兜底 web 也拿不到)。
     * message 直接给用户看(走 FeedFragment 的 humanReadableErrorOf → AppError.Unknown),
     * 所以用的是经典页同一句 [R.string.string_206],而不是英文调试串。
     */
    private class IllustDetailUnavailableException : IllegalStateException(
        Shaft.getContext().getString(R.string.string_206)
    )

    companion object {
        /** 顶部大图页条目:ugoira 单条;静态图折叠时只 p0,否则全 P。 */
        fun buildArtworkPageItems(illust: Illust): List<FeedItem> {
            if (illust.isGif()) return listOf(ArtworkUgoiraItem(illust.id))
            val pageCount = illust.page_count.coerceAtLeast(1)
            // 设置里开了「多图自动展开」(#1090)就一次产出全 P：折叠态从一开始就不存在，
            // 于是没有插入通知、没有「展开剩余 X 张」覆盖层。默认仍是只出 p0。
            val autoExpand = Shaft.sSettings.isArtworkV3AutoExpandMultiPage
            val visible =
                if (CollapsibleIllustAdapter.shouldCollapse(pageCount) && !autoExpand) 1 else pageCount
            return (0 until visible).map { artworkPageItem(illust.id, it) }
        }

        /** header 区块条目,顺序对齐 legacy ArtworkV3ViewModel.doBuildHeaderItems。 */
        private fun buildArtworkHeaderItems(illust: Illust, captionSource: Illust): List<FeedItem> {
            val list = mutableListOf<FeedItem>()
            if (ceui.pixiv.utils.CorpusArchiveFallback.isArchivedIllust(illust.id)) {
                list.add(ArtworkArchiveNoticeItem(illust))
            }
            list.add(ArtworkHeroItem(illust, showTranslate = captionSource.caption.isNullOrEmpty()))
            if (illust.series != null && !TextUtils.isEmpty(illust.series.title)) {
                list.add(ArtworkSeriesItem(illust))
            }
            list.add(ArtworkArtistItem(illust))
            captionSource.toArtworkDescItem()?.let(list::add)
            list.add(ArtworkTagsItem(illust))
            list.add(ArtworkStatsItem(illust))
            list.add(ArtworkDetailPanelItem(illust))
            // 设置里关了「显示评论区」就不产出这块：区块从未可见，懒加载也就不会发评论请求
            if (Shaft.sSettings.isArtworkV3ShowComments) {
                list.add(
                    ArtworkCommentsItem(
                        illustId = illust.id,
                        illustTitle = illust.title ?: "",
                        illustAuthorId = illust.user?.id ?: 0L,
                        commentsDisabled = illust.isCommentsDisabled,
                    )
                )
            }
            list.add(ArtworkAuthorWorksItem(illust.user?.name ?: "", illust.user?.id ?: 0L))
            if (!BuildConfig.IS_LITE) {
                list.add(ArtworkArtlistsItem(illust.id))
                if (SessionManager.loggedInUid > 0L) {
                    val objectType = if (illust.type == "manga") "manga" else "illust"
                    list.add(ArtworkPlazaItem(illust.id, objectType))
                }
            }
            // 相关作品头初始 state=null(加载中);等区块滚到可见才拉,见 ArtworkSection.RELATED
            list.add(ArtworkRelatedHeaderItem(illust.id, illust.title ?: ""))
            return list
        }
    }
}

internal fun Illust.toArtworkDescItem(fetching: Boolean = false): ArtworkDescItem? {
    val mode = when {
        !caption.isNullOrEmpty() -> ArtworkDescMode.NORMAL
        !BuildConfig.IS_LITE && isWebCaptionEmpty -> ArtworkDescMode.EMPTY_CONFIRMED
        isRestrictedCaptionMissing() -> ArtworkDescMode.RESTRICTED_EMPTY
        else -> return null
    }
    return ArtworkDescItem(caption.orEmpty(), title.orEmpty(), mode, fetching && mode == ArtworkDescMode.RESTRICTED_EMPTY)
}

/** 详情页懒加载诊断日志统一 tag:`adb logcat -s ArtworkV3Lazy` 即可验证「按需加载」。 */
internal const val ARTWORK_LAZY_TAG = "ArtworkV3Lazy"

// ── 详情页各区块的纯数据抓取(data layer):无 View / 无 Fragment 依赖,可独立测。 ──
// 懒加载区块的「何时拉」由 [ArtworkSection] 编排,这里只管「怎么拉」。每个 fetcher 进来先打一条
// 「API 发出」——进页时若看不到这些,就证明相关 / 评论 / 作者作品都没在进页时白发请求。

/**
 * 相关作品一页(共享给数据源翻页 [ArtworkV3FeedSource.load] 与 [ArtworkSection.RELATED] 的懒加载)。
 * 走全局 Mapper 就地过滤(屏蔽 tag / 作者 / 作品 + R18 + AI);Mapper 已过滤,raw
 * 不二次过滤(否则「仅看 AI」等会误删)。main-safe。
 */
internal suspend fun fetchArtworkRelated(
    illustId: Long,
    cursor: String?,
): Pair<List<FeedItem>, String?> = withContext(Dispatchers.IO) {
    Timber.tag(ARTWORK_LAZY_TAG).d("API 发出: 相关作品 illustId=%d cursor=%s", illustId, cursor)
    val url = cursor ?: "https://app-api.pixiv.net/v2/illust/related?illust_id=$illustId"
    val parsed = Client.appApi.generalGet(url).fromJson(Shaft.sGson, ListIllust::class.java)
        ?: return@withContext emptyList<FeedItem>() to null
    if (parsed.illusts != null) {
        Mapper<ListIllust>().apply(parsed)
    }
    val items = parsed.list.orEmpty().mapNotNull { IllustFeedItem.raw(it) }
    items to parsed.next_url
}

/** 详情页评论预览懒加载结果：前 3 条真实评论 + 服务端权威的评论开关状态。 */
internal data class ArtworkCommentsPreview(
    val comments: List<Comment>,
    val commentsDisabled: Boolean,
)

/**
 * 评论预览(前 3 条)。错误交给调用方 [ArtworkSection.COMMENTS](永久 404 标失败态,
 * 其余交 SectionLoader 重试),取消必须透传。main-safe。
 *
 * 接口返回的是整页(约 30 条 + next_url),预览只画 3 条,整页存进 [CommentsFirstPageCache]:
 * 点「查看更多」进评论列表页直接接走,不为同一页再发第二次请求。
 * 同步把响应里的 `comment_access_control` 回写到 [ObjectPool]，让详情页与评论页保持一致。
 */
internal suspend fun fetchArtworkComments(illustId: Long): ArtworkCommentsPreview = withContext(Dispatchers.IO) {
    Timber.tag(ARTWORK_LAZY_TAG).d("API 发出: 评论预览 illustId=%d", illustId)
    val response = Client.appApi.getIllustComments(illustId)
    CommentsFirstPageCache.shared.put(CommentTarget(illustId, ObjectType.ILLUST), response)
    response.comment_access_control?.let { ObjectPool.updateIllustCommentAccessControl(illustId, it) }
    ArtworkCommentsPreview(
        comments = response.visibleComments().take(3),
        commentsDisabled = response.isCommentsDisabled,
    )
}

/** 作者其他作品(前 10 条,排除当前作品)。走全局 Mapper 过滤。main-safe。 */
internal suspend fun fetchAuthorWorks(
    userId: Long,
    excludeIllustId: Long,
): List<Illust> = withContext(Dispatchers.IO) {
    Timber.tag(ARTWORK_LAZY_TAG).d("API 发出: 作者其他作品 userId=%d", userId)
    val resp = Client.appApi.getUserSubmitIllust(userId, "illust")
    if (resp.illusts != null) Mapper<ListIllust>().apply(resp)
    resp.list?.filter { it.id != excludeIllustId }?.take(10) ?: emptyList()
}

/** 单次聚合拉取收录了当前作品的热门画单与广场讨论。main-safe。 */
internal suspend fun fetchArtworkCommunity(
    illustId: Long,
    objectType: String,
): WorkCommunityResponse = withContext(Dispatchers.IO) {
    Timber.tag(ARTWORK_LAZY_TAG).d(
        "API 发出: 作品社区聚合(画单+广场) illustId=%d type=%s", illustId, objectType,
    )
    ArtlistRepository.workCommunity(
        SessionManager.loggedInUid,
        illustId,
        objectType = objectType,
        artlistLimit = 6,
        plazaLimit = 3,
    )
}
