package ceui.pixiv.ui.detail

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.text.HtmlCompat
import ceui.lisa.helper.replaceWithCustomTabSpans
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.doOnPreDraw
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.activities.UActivity
import ceui.lisa.activities.VActivity
import ceui.lisa.activities.followUser
import ceui.lisa.activities.followedLabelRes
import ceui.lisa.activities.unfollowUser
import ceui.lisa.adapters.LAdapter
import ceui.lisa.core.Container
import ceui.lisa.core.JavaAsync
import ceui.lisa.core.PageData
import ceui.lisa.databinding.CellCommentPreviewBinding
import ceui.lisa.databinding.SectionV3ArchiveNoticeBinding
import ceui.lisa.databinding.SectionV3ArtistBinding
import ceui.lisa.databinding.SectionV3AuthorWorksBinding
import ceui.lisa.databinding.SectionV3CommentsBinding
import ceui.lisa.databinding.SectionV3DescriptionBinding
import ceui.lisa.databinding.SectionV3DetailPanelBinding
import ceui.lisa.databinding.SectionV3HeroBinding
import ceui.lisa.databinding.SectionV3RelatedHeaderBinding
import ceui.lisa.databinding.SectionV3SeriesBinding
import ceui.lisa.databinding.SectionV3StatsBinding
import ceui.lisa.databinding.SectionV3TagsBinding
import ceui.pixiv.api.model.Illust
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.models.TagsBean
import ceui.lisa.utils.ClipBoardUtils
import ceui.lisa.utils.Common
import ceui.lisa.utils.GlideUrlChild
import ceui.lisa.utils.GlideUtil
import ceui.lisa.utils.LocalRuleDb
import ceui.lisa.utils.Params
import ceui.lisa.utils.PixivOperate
import ceui.lisa.utils.SearchTypeUtil
import ceui.pixiv.db.DbCallTracker
import ceui.pixiv.api.model.Comment
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.plaza.PlazaPost
import ceui.pixiv.ui.artlist.Artlist
import ceui.pixiv.utils.playToggleHaptic
import ceui.pixiv.widgets.ProgressTextButton
import ceui.loxia.User
import ceui.pixiv.utils.toTagsBeans
import ceui.pixiv.actions.FollowVisibility
import ceui.pixiv.actions.PixivActions
import ceui.pixiv.feeds.FeedCell
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.comments.CommentEmojiSpanner
import ceui.pixiv.ui.comments.translateComment
import ceui.pixiv.ui.user.binding_loadUserIcon
import ceui.pixiv.utils.buildPinnedTagPreviewJson
import ceui.pixiv.utils.ppppx
import ceui.pixiv.utils.setOnClick
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import timber.log.Timber
import java.text.NumberFormat
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import androidx.core.view.isNotEmpty

/**
 * ArtworkV3 详情页的 header 区块 —— 从 legacy [ArtworkDetailAdapter] 的 10 个 inner ViewHolder
 * 逐个搬成 feeds 的 fullSpan [FeedRenderer]。数据（[FeedItem]）与展示（Renderer）分离,
 * 复用同一批 `SectionV3*` 布局,bind 逻辑近乎逐字对齐旧 VH。
 *
 * 懒加载区块（评论 / 作者其他作品）走 data-in-item(UDF):条目携带数据本身(null=加载中),
 * 首见 null 时回调 Fragment 触发拉取,拉到后经 `feedViewModel.updateItems` 换新条目(数据住
 * FeedViewModel,旋转存活)。相关作品头随初始页一并产出,只有「有 / 无」两态,无独立加载态。
 *
 * 监听器在 `bind` 内注册(而非 [ceui.pixiv.ui.common.staggerIllustRenderer] 那种 `create`):
 * 这些区块每种在整页里**只有一条**(单例 fullSpan header,不是快滚网格的热路径),一次开页只
 * bind 一两次,per-bind 的 lambda 分配可忽略;且关注按钮 / 详情面板折叠等本就是**按当前态**
 * 换绑监听,放 `create` 反而要额外读状态。与被替换的 legacy `ArtworkDetailAdapter` 各 VH 的
 * `onBindViewHolder` 一致。真正的热路径(相关瀑布流卡)仍走 `create`。
 */

// ── 区块条目 ────────────────────────────────────────────────────────────────

class ArtworkArchiveNoticeItem(
    val illust: Illust,
) : FeedItem {
    override val feedKey: Any get() = "artwork_archive_notice"
    override fun equals(other: Any?) = other is ArtworkArchiveNoticeItem && other.illust.id == illust.id
    override fun hashCode() = illust.id.hashCode()
}

class ArtworkHeroItem(
    val illust: Illust,
    /**
     * 信息区那个补位的翻译按钮是否显示:只在整页**没有**简介区块时显示,否则和简介区自带的
     * 翻译按钮重复。初值按 bean 的 caption 判(与 [ArtworkV3FeedSource.buildArtworkHeaderItems]
     * 产出简介块的条件一致);简介后台补入时由 ArtworkV3Fragment.syncDescSection 翻成 false ——
     * 那条路径换的是**另一个** bean 实例,光看 [illust] 永远还是空 caption,收不起来。
     */
    val showTranslate: Boolean = illust.caption.isNullOrEmpty(),
) : FeedItem {
    override val feedKey: Any get() = "artwork_hero"
    override fun equals(other: Any?) =
        other is ArtworkHeroItem && other.illust === illust && other.showTranslate == showTranslate

    override fun hashCode() = System.identityHashCode(illust) * 31 + showTranslate.hashCode()
}

class ArtworkSeriesItem(val illust: Illust) : FeedItem {
    override val feedKey: Any get() = "artwork_series"
    override fun equals(other: Any?) = other is ArtworkSeriesItem && other.illust === illust
    override fun hashCode() = System.identityHashCode(illust)
}

enum class ArtworkDescMode {
    NORMAL,
    RESTRICTED_EMPTY,
    EMPTY_CONFIRMED,
}

data class ArtworkDescItem(
    val caption: String,
    val title: String = "",
    val mode: ArtworkDescMode = ArtworkDescMode.NORMAL,
    val isFetchingWebCaption: Boolean = false,
) : FeedItem {
    override val feedKey: Any get() = "artwork_desc"
}

class ArtworkStatsItem(val illust: Illust) : FeedItem {
    override val feedKey: Any get() = "artwork_stats"
    override fun equals(other: Any?) = other is ArtworkStatsItem && other.illust === illust
    override fun hashCode() = System.identityHashCode(illust)
}

class ArtworkTagsItem(
    val illust: Illust,
    /**
     * issue #1023: 标签能被用户就地增删（pixiv 社区标签，见 [PixivTagEditOperate]），池里会换成
     * 带新 tags 的实例 —— 只按 illust 身份判等的话 DiffUtil 看不见这种变化，
     * 编辑完 chip 不刷新。和 [ArtworkArtistItem] 把关注态纳入判等是同一个道理。
     */
    private val tagSignature: String =
        illust.tags.orEmpty().joinToString("|") { it.name.orEmpty() },
) : FeedItem {
    override val feedKey: Any get() = "artwork_tags"
    override fun equals(other: Any?) =
        other is ArtworkTagsItem && other.illust === illust && other.tagSignature == tagSignature

    override fun hashCode() = System.identityHashCode(illust) * 31 + tagSignature.hashCode()
}

/** 关注态参与相等性:关注切换时只这条重绑。 */
class ArtworkArtistItem(
    val illust: Illust,
    val isFollowed: Boolean = resolveIsFollowed(illust),
    // 可见性必须进 equals：从画师主页拿到「原来是私密关注」返回时,is_followed 没变,
    // 只有这个字段变了。不带上它 DiffUtil 就判定条目没动,作者栏会一直停在「已关注」。
    val isPrivateFollow: Boolean = resolvePrivateFollow(illust),
) : FeedItem {
    override val feedKey: Any get() = "artwork_artist"
    override fun equals(other: Any?) =
        other is ArtworkArtistItem && other.illust === illust &&
            other.isFollowed == isFollowed && other.isPrivateFollow == isPrivateFollow

    override fun hashCode() =
        (System.identityHashCode(illust) * 31 + isFollowed.hashCode()) * 31 + isPrivateFollow.hashCode()

    companion object {
        // illust.user 只是快照。作者主页打开会 ObjectPool.updateUser 换掉池条目, illust.user 变孤儿。
        // 权威关注态先读池,池空再退回快照。对齐 legacy ArtworkDetailItem.Artist.resolveIsFollowed。
        fun resolveIsFollowed(illust: Illust): Boolean {
            val user = illust.user ?: return false
            return resolveIsFollowed(user)
        }

        fun resolveIsFollowed(user: User): Boolean {
            return ObjectPool.currentUserFollowed(user.id) ?: (user.is_followed == true)
        }

        fun resolvePrivateFollow(illust: Illust): Boolean {
            val user = illust.user ?: return false
            return FollowVisibility.isPrivate(user.id)
        }
    }
}

class ArtworkDetailPanelItem(val illust: Illust) : FeedItem {
    override val feedKey: Any get() = "artwork_detail_panel"
    override fun equals(other: Any?) = other is ArtworkDetailPanelItem && other.illust === illust
    override fun hashCode() = System.identityHashCode(illust)
}

/**
 * 评论预览(懒)。
 *
 * ⚠️ 「拉过没有」是 [fetched] 说了算，**不是** `comments == null`。两者曾经是同一个信号，
 * 结果是这样一条 bug：弱网下评论区块懒加载失败（[SectionLoader] 把它移出 triggered、条目仍
 * `comments == null`）→ 用户在输入框发了一条评论 → [prepend] 把 comments 从 null 变成
 * `[新评论]` → 渲染器的重试触发条件 `comments == null` 从此永不成立 → 本视图生命周期内评论区
 * 只剩用户自己那一条，服务端已有的评论全部看不到。本地插入与「已从服务端拉过」是两件事，分开表达。
 */
data class ArtworkCommentsItem(
    val illustId: Long,
    val illustTitle: String,
    val illustAuthorId: Long,
    val comments: List<Comment>? = null,
    /** 是否已成功从服务端拉过一次评论预览。false = 还该（重）拉，与本地已插入几条无关。 */
    val fetched: Boolean = false,
    /**
     * #592: 评论接口对 app-api 屏蔽的作品永久 404,重试无意义 —— 存下人类可读的报错文案
     * (getHumanReadableMessage,优先服务端 user_message)渲染出来,而不是转圈
     * (转圈=还在等结果,而这里已经有结果了:拉不到)。
     */
    val loadFailedMessage: String? = null,
    /**
     * 离线快照生成时没勾「包含评论」(快照数据 `comments == null`)。空态要说「快照未包含评论」，
     * 而不是「还没有评论」—— 后者是快照收录了评论、但那一刻确实一条都没有。
     * 由 [ceui.pixiv.snapshot.SnapshotArtworkFeedSource] 建条目时定下；渲染侧别再回查
     * SnapshotRuntimeCache：那是 4 格 LRU，详情页还活着时就可能被别的快照挤掉，回查会误判成「未包含」。
     */
    val commentsExcludedFromSnapshot: Boolean = false,
    /** 作者已关闭此作品的评论（`comment_access_control == 1`）：隐藏输入入口并呈现关闭提示。 */
    val commentsDisabled: Boolean = false,
) : FeedItem {
    override val feedKey: Any get() = "artwork_comments"

    /** 还在等首次拉取结果（本地也没有可展示的评论、未确认关闭、也没有定论性失败）→ 渲染加载态。 */
    val isLoading: Boolean
        get() = !fetched && !commentsDisabled && loadFailedMessage == null && comments == null

    /** 懒加载拉到的评论并入(本地已发的排前,按 id 去重)。 */
    fun withComments(loaded: List<Comment>, commentsDisabled: Boolean = this.commentsDisabled) =
        copy(
            comments = if (commentsDisabled) {
                loaded.distinctBy { it.id }
            } else {
                ((comments ?: emptyList()) + loaded).distinctBy { it.id }
            },
            fetched = true,
            loadFailedMessage = null,
            commentsDisabled = commentsDisabled,
        )

    /** 详情补拉 / 评论接口回写确认了评论开关态时同步状态。 */
    fun withCommentsDisabled(disabled: Boolean): ArtworkCommentsItem = when {
        commentsDisabled == disabled -> this
        disabled -> copy(
            commentsDisabled = true,
            fetched = true,
            comments = emptyList(),
            loadFailedMessage = null,
        )
        else -> copy(
            commentsDisabled = false,
            fetched = false,
            comments = null,
            loadFailedMessage = null,
        )
    }

    /** 定论性失败(永久 404):不再等、不再重试,渲染报错文案。 */
    fun withLoadFailed(message: String) = copy(loadFailedMessage = message)

    /** 本地新发的顶层评论插到最前(按 id 去重)。刻意不动 [fetched]：发评论不等于拉过评论。 */
    fun prepend(comment: Comment) =
        copy(comments = (listOf(comment) + (comments ?: emptyList())).distinctBy { it.id })
}

/** 作者其他作品(懒):works == null 表示还没拉。 */
data class ArtworkAuthorWorksItem(
    val authorName: String,
    val userId: Long,
    val works: List<Illust>? = null,
) : FeedItem {
    override val feedKey: Any get() = "artwork_author_works"
    override fun equals(other: Any?) =
        other is ArtworkAuthorWorksItem && other.userId == userId && other.works === works

    override fun hashCode() = userId.hashCode() * 31 + System.identityHashCode(works)
}

/** 相关作品头:滚到可见才懒加载(见 [ArtworkSection.RELATED]),加载态 / 空态 / 有相关三态。 */
data class ArtworkRelatedHeaderItem(
    val illustId: Long,
    val illustTitle: String,
    /** null=还没滚到这里(未加载,显加载态) / false=无相关(空态) / true=有相关(显「查看更多」)。 */
    val state: Boolean? = null,
) : FeedItem {
    override val feedKey: Any get() = "artwork_related_header"
}

/** 收录了当前作品的热门公开画单(懒加载)。 */
data class ArtworkArtlistsItem(
    val illustId: Long,
    val totalCount: Int = 0,
    val lists: List<Artlist>? = null,
    val fetched: Boolean = false,
) : FeedItem {
    override val feedKey: Any get() = "artwork_artlists"
    override fun equals(other: Any?) =
        other is ArtworkArtlistsItem &&
            other.illustId == illustId &&
            other.totalCount == totalCount &&
            other.fetched == fetched &&
            other.lists === lists

    override fun hashCode() =
        (illustId.hashCode() * 31 + totalCount) * 31 + System.identityHashCode(lists)
}

/** 广场中引用了当前作品的公开讨论(懒加载)。 */
data class ArtworkPlazaItem(
    val illustId: Long,
    val objectType: String = "illust",
    val posts: List<PlazaPost>? = null,
    val fetched: Boolean = false,
) : FeedItem {
    override val feedKey: Any get() = "artwork_plaza"
    override fun equals(other: Any?) =
        other is ArtworkPlazaItem &&
            other.illustId == illustId &&
            other.objectType == objectType &&
            other.fetched == fetched &&
            other.posts === posts

    override fun hashCode() =
        (illustId.hashCode() * 31 + objectType.hashCode()) * 31 + System.identityHashCode(posts)
}

// ── Renderer ────────────────────────────────────────────────────────────────

/**
 * 只刷翻译按钮 / 转圈(见 [ArtworkV3Fragment.setTranslatingState])。全量重绑会重设标题、简介
 * 文本,把用户等译文时长按选中的文字清掉(两者都 textIsSelectable)。
 */
internal val PAYLOAD_TRANSLATING_STATE = Any()

private fun isTranslatingStateOnly(payloads: List<Any>) =
    payloads.isNotEmpty() && payloads.all { it === PAYLOAD_TRANSLATING_STATE }

internal fun ArtworkV3Fragment.archiveNoticeRenderer() =
    feedRenderer<ArtworkArchiveNoticeItem, SectionV3ArchiveNoticeBinding>(
        inflate = SectionV3ArchiveNoticeBinding::inflate,
        fullSpan = true,
    ) { cell ->
        val illust = cell.item.illust
        val ctx = requireContext()
        val palette = ceui.pixiv.witstudio.theme.V3Palette.from(ctx)
        val b = cell.binding
        b.archiveNoticeCard.background = ceui.pixiv.witstudio.theme.shape(
            ctx.dpF(16f),
            palette.alpha10,
            palette.alpha20,
            ctx.hairlinePx(),
        )
        b.archiveNoticeIcon.imageTintList = ColorStateList.valueOf(palette.primary)

        val user = illust.user
        val canOpenArtistWorks =
            !ceui.lisa.BuildConfig.IS_LITE &&
                user != null &&
                user.id > 0L &&
                ceui.pixiv.ui.prime.CorpusTopicSupport.isAvailable()
        b.archiveNoticeAction.isVisible = canOpenArtistWorks
        if (canOpenArtistWorks && user != null) {
            b.archiveNoticeAction.setTextColor(Color.WHITE)
            b.archiveNoticeAction.background = ctx.ripple(
                ceui.pixiv.witstudio.theme.shape(ctx.dpF(999f), palette.primary),
                ceui.pixiv.witstudio.theme.shape(ctx.dpF(999f), Color.WHITE),
            )
            b.archiveNoticeAction.pressScale(0.95f)
            b.archiveNoticeAction.setOnClickListener { v ->
                WitHaptics.tick(v)
                ceui.pixiv.ui.prime.CorpusNavigation.openArtistWorks(
                    context = ctx,
                    artistId = user.id,
                    artistName = user.name,
                    artistAvatarUrl = user.profile_image_urls?.medium,
                )
            }
        } else {
            b.archiveNoticeAction.setOnClickListener(null)
        }
    }

internal fun ArtworkV3Fragment.heroRenderer() =
    feedRenderer<ArtworkHeroItem, SectionV3HeroBinding>(
        inflate = SectionV3HeroBinding::inflate,
        fullSpan = true,
        bindPayloads = { cell, payloads ->
            isTranslatingStateOnly(payloads).also { if (it) bindMetaTranslateState(cell.binding) }
        },
    ) { cell ->
        val illust = cell.item.illust
        val ctx = requireContext()
        val b = cell.binding
        b.heroTitle.text = illust.title
        val canSearchTitle = !isSnapshotMode && !illust.title.isNullOrBlank()
        bindSelectableTitleTap(b.heroTitle, enabled = canSearchTitle) {
            showArtworkTitleSearchMenu(ctx, illust, includeSeriesShortcut = false)
        }
        b.metaSearch.isVisible = canSearchTitle
        if (canSearchTitle) {
            b.metaSearch.setOnClickListener {
                WitHaptics.tick(it)
                showArtworkTitleSearchMenu(ctx, illust, includeSeriesShortcut = false)
            }
        } else {
            b.metaSearch.setOnClickListener(null)
        }
        b.metaType.text = when (illust.type) {
            "manga" -> ctx.getString(R.string.v3_type_manga)
            "ugoira" -> ctx.getString(R.string.v3_type_ugoira)
            else -> ctx.getString(R.string.v3_type_illustration)
        }
        val ext = page0Extension(illust)
        b.metaExt.isVisible = ext != null
        b.metaExtSep.isVisible = ext != null
        if (ext != null) b.metaExt.text = ext
        b.metaDate.text = Common.getLocalYYYYMMDDHHMMString(illust.create_date)
        b.metaPages.text = if (illust.page_count == 1) ctx.getString(R.string.v3_page_count_one)
        else ctx.getString(R.string.v3_page_count_many, illust.page_count)
        // 信息区翻译按钮：仅当作品无简介时显示。有简介的作品简介区已提供翻译按钮
        //（见 descRenderer），而简介区整体只在 caption 非空时才产出（见
        // ArtworkV3FeedSource.buildArtworkHeaderItems），无简介时这里补一个翻译标题的入口。
        b.metaTranslateContainer.isVisible = cell.item.showTranslate
        bindMetaTranslateState(b)
        b.metaTranslate.setOnClickListener {
            if (isTranslating) return@setOnClickListener
            setTranslatingState(true)
            translateTitleAndCaption(illust.title, null) { loading ->
                setTranslatingState(loading)
            }
        }
    }

internal fun ArtworkV3Fragment.seriesRenderer() =
    feedRenderer<ArtworkSeriesItem, SectionV3SeriesBinding>(
        inflate = SectionV3SeriesBinding::inflate,
        fullSpan = true,
    ) { cell ->
        val illust = cell.item.illust
        val ctx = requireContext()
        val b = cell.binding
        val series = illust.series ?: return@feedRenderer
        b.seriesName.text = series.title
        val d = ctx.resources.displayMetrics.density
        b.seriesStrip.background = palette.seriesStripBg(20f * d)
        b.seriesIcon.background = palette.seriesIconBg(10f * d)
        b.seriesName.setTextColor(palette.seriesStripText)
        b.seriesLabel.setTextColor(palette.seriesStripText)
        b.seriesChevron.setTextColor(palette.seriesStripText)
        b.root.setOnClickListener {
            if (isSnapshotMode) {
                Common.showToast(ctx.getString(R.string.snapshot_unsupported_toast))
                return@setOnClickListener
            }
            val intent = Intent(ctx, TemplateActivity::class.java)
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.MANGA_SERIES_DETAIL.key)
            // series.id 是 Long：走 TemplateActivity 认的 ARG_SERIES_ID(long)，别塞进 getIntExtra 读的 MANGA_SERIES_ID
            intent.putExtra(IllustSeriesFragment.ARG_SERIES_ID, series.id)
            ctx.startActivity(intent)
        }
        applyTouchScale(b.root)
    }

internal fun ArtworkV3Fragment.descRenderer() =
    feedRenderer<ArtworkDescItem, SectionV3DescriptionBinding>(
        inflate = SectionV3DescriptionBinding::inflate,
        fullSpan = true,
        recycle = { cell -> clearPendingDescPreDraw(cell.binding) },
        bindPayloads = { cell, payloads ->
            isTranslatingStateOnly(payloads).also { if (it) bindDescTranslateState(cell.binding) }
        },
    ) { cell ->
        val b = cell.binding
        when (cell.item.mode) {
            ArtworkDescMode.NORMAL -> {
                b.descDownload.isVisible = true
                b.descTranslateContainer.isVisible = true
                b.descRestrictedActions.isVisible = false
                // HTML 解析对长 caption 不便宜;caption 不变(滚动来回重绑)就跳过重解析。
                if (b.description.tag != cell.item.caption) {
                    b.description.tag = cell.item.caption
                    // 使用 HtmlCompat 配合 LinkMovementMethod，使带链接的简介可正常渲染并点击。
                    descFullCaption = HtmlCompat.fromHtml(
                        cell.item.caption,
                        HtmlCompat.FROM_HTML_MODE_COMPACT,
                    ).replaceWithCustomTabSpans()
                    b.description.movementMethod = LinkMovementMethod.getInstance()
                }
                applyDescCollapseState(b)
                b.descToggle.setOnClickListener {
                    descExpanded = !descExpanded
                    applyDescCollapseState(b)
                    if (!descExpanded) scrollDescBackIntoView(b.root)
                }
                b.descDownload.setOnClickListener {
                    downloadDescCaption()
                }
                bindDescTranslateState(b)
                b.descTranslate.setOnClickListener {
                    if (isTranslating) return@setOnClickListener
                    val plain = (
                        descFullCaption ?: HtmlCompat.fromHtml(
                            cell.item.caption,
                            HtmlCompat.FROM_HTML_MODE_COMPACT,
                        )
                        ).toString().trim()
                    setTranslatingState(true)
                    translateTitleAndCaption(cell.item.title, plain) { loading ->
                        setTranslatingState(loading)
                    }
                }
            }
            ArtworkDescMode.RESTRICTED_EMPTY -> {
                clearPendingDescPreDraw(b)
                b.description.tag = null
                b.descDownload.isVisible = false
                b.descTranslateContainer.isVisible = false
                b.descToggle.isVisible = false
                b.description.maxLines = Int.MAX_VALUE
                b.description.movementMethod = null
                b.description.setText(R.string.v3_desc_restricted_notice)
                b.descRestrictedActions.isVisible = true
                b.descRestrictedFetch.isEnabled = !cell.item.isFetchingWebCaption
                b.descRestrictedFetch.alpha = if (cell.item.isFetchingWebCaption) 0.5f else 1f
                b.descRestrictedProgress.isVisible = cell.item.isFetchingWebCaption
                b.descRestrictedFetch.setOnClickListener {
                    onRestrictedFetchWebCaptionClicked()
                }
            }
            ArtworkDescMode.EMPTY_CONFIRMED -> {
                clearPendingDescPreDraw(b)
                b.description.tag = null
                b.descDownload.isVisible = false
                b.descTranslateContainer.isVisible = false
                b.descToggle.isVisible = false
                b.descRestrictedActions.isVisible = false
                b.description.maxLines = Int.MAX_VALUE
                b.description.movementMethod = null
                b.description.setText(R.string.v3_desc_restricted_empty)
            }
        }
    }

private fun ArtworkV3Fragment.bindMetaTranslateState(b: SectionV3HeroBinding) {
    b.metaTranslate.isInvisible = isTranslating
    b.metaTranslate.isEnabled = !isTranslating
    b.metaTranslateProgress.isVisible = isTranslating
}

private fun ArtworkV3Fragment.bindDescTranslateState(b: SectionV3DescriptionBinding) {
    b.descTranslate.isInvisible = isTranslating
    b.descTranslate.isEnabled = !isTranslating
    b.descTranslateProgress.isVisible = isTranslating
}

/** 简介折叠阈值(#965):超过这个行数才折,issue 建议 3~5 行,取上限。 */
private const val DESC_COLLAPSED_LINES = 5

/**
 * 超长简介折叠(#965)。折叠不能只靠 maxLines:无 ellipsize 时 layout 仍排全文,被裁的
 * 行只是藏在可视区外,textIsSelectable 的点按(bringPointIntoView)和 LinkMovementMethod
 * 的拖动都会把隐藏行滚出来,表现为「点一下简介顶部/底部,文字自己变了」。所以折叠态在
 * 文本层面截到第 [DESC_COLLAPSED_LINES] 行止:layout 高度 == 可视高度,无处可滚;可见
 * 部分的链接照常可点。全文行数要等 layout 出来才知道,截断和 toggle 可见性都放
 * doOnPreDraw 里做:先摆全文让 TextView 排版,量出超长再换截断文本。每次注册前主动取消
 * 同一个 TextView 上尚未执行的旧回调,并在执行时复核 caption/full 身份,避免同帧重绑时旧
 * caption 的回调覆盖新内容。
 */
private fun ArtworkV3Fragment.applyDescCollapseState(b: SectionV3DescriptionBinding) {
    val full = descFullCaption ?: return
    val expectedCaption = b.description.tag
    b.description.maxLines = if (descExpanded) Int.MAX_VALUE else DESC_COLLAPSED_LINES
    b.description.text = full
    b.description.scrollTo(0, 0)
    b.descToggle.setText(
        if (descExpanded) R.string.v3_desc_collapse else R.string.v3_desc_expand
    )
    clearPendingDescPreDraw(b)
    lateinit var request: OneShotPreDrawListener
    request = b.description.doOnPreDraw {
        // 新一次 bind/toggle 已取代本次请求时绝不再碰当前 holder。
        if (b.description.getTag(R.id.v3_desc_predraw_listener) !== request) {
            return@doOnPreDraw
        }
        b.description.setTag(R.id.v3_desc_predraw_listener, null)
        if (b.description.tag != expectedCaption || descFullCaption !== full) {
            return@doOnPreDraw
        }
        val layout = b.description.layout ?: return@doOnPreDraw
        val overflow = layout.lineCount > DESC_COLLAPSED_LINES
        b.descToggle.isVisible = overflow
        if (!descExpanded && overflow) {
            // 即使平台 Layout 给出异常 offset,也不能让展示逻辑把详情页带崩。
            val end = layout.getLineEnd(DESC_COLLAPSED_LINES - 1).coerceIn(0, full.length)
            b.description.text = full.subSequence(0, end).trimEnd()
        }
    }
    b.description.setTag(R.id.v3_desc_predraw_listener, request)
}

private fun clearPendingDescPreDraw(b: SectionV3DescriptionBinding) {
    (b.description.getTag(R.id.v3_desc_predraw_listener) as? OneShotPreDrawListener)
        ?.removeListener()
    b.description.setTag(R.id.v3_desc_predraw_listener, null)
}

internal fun ArtworkV3Fragment.statsRenderer() =
    feedRenderer<ArtworkStatsItem, SectionV3StatsBinding>(
        inflate = SectionV3StatsBinding::inflate,
        fullSpan = true,
        create = { cell ->
            val wrap = cell.binding.statBookmarkWrap
            applyTouchScale(wrap)
            wrap.setOnClickListener {
                if (isSnapshotMode) {
                    Common.showToast(wrap.context.getString(R.string.snapshot_unsupported_toast))
                    return@setOnClickListener
                }
                val illust = cell.item.illust
                val ctx = wrap.context
                ctx.startActivity(
                    Intent(ctx, TemplateActivity::class.java).apply {
                        putExtra(Params.CONTENT, illust)
                        putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.ILLUST_LIKERS.key)
                    }
                )
            }
        },
    ) { cell ->
        val illust = cell.item.illust
        val fmt = NumberFormat.getNumberInstance()
        cell.binding.statViews.text = fmt.format(illust.total_view ?: 0)
        cell.binding.statBookmarks.text = fmt.format(illust.total_bookmarks ?: 0)
    }

internal fun ArtworkV3Fragment.tagsRenderer() =
    feedRenderer<ArtworkTagsItem, SectionV3TagsBinding>(
        inflate = SectionV3TagsBinding::inflate,
        fullSpan = true,
    ) { cell ->
        val illust = cell.item.illust
        val b = cell.binding
        b.tagsFlow.searchIndex = 0 // illust tab
        // issue #1023: 标签行末尾的「编辑标签」块 —— 对齐网页版那个「+」。属性要在 setTags 之前
        // 赋值：是否挂点击监听在渲染时决定（见 V3TagFlowView.onOverflowClick 的 KDoc）。
        if (isSnapshotMode) {
            b.tagsFlow.overflowActionIcon = null
            b.tagsFlow.overflowActionText = null
            b.tagsFlow.onOverflowClick = null
            b.tagsFlow.onPinTag = null
            b.tagsFlow.onViewAuthorWorks = null
            b.tagsFlow.onTagClick = {
                Common.showToast(getString(R.string.snapshot_unsupported_toast))
            }
            b.tagsFlow.onTagLongClick = { name ->
                Common.copy(requireContext(), name)
            }
        } else {
            b.tagsFlow.onTagClick = null
            b.tagsFlow.onTagLongClick = null
            // 作者与类型来自当前作品；进入详情、展开菜单均不请求标签统计（#1102）。
            b.tagsFlow.onViewAuthorWorks = illust.user?.id?.takeIf { it > 0L }?.let { userId ->
                { name ->
                    startActivity(Intent(requireContext(), TemplateActivity::class.java).apply {
                        putExtra(Params.USER_ID, userId)
                        putExtra(Params.KEY_WORD, name)
                        putExtra(TemplateActivity.EXTRA_FRAGMENT, if (illust.isManga()) {
                            TemplateRoute.USER_MANGA_BY_TAG.key
                        } else {
                            TemplateRoute.USER_ILLUSTS_BY_TAG.key
                        })
                    })
                }
            }
            b.tagsFlow.overflowActionIcon = R.drawable.ic_add_black_24dp
            b.tagsFlow.overflowActionText = getString(R.string.work_tag_edit_entry)
            b.tagsFlow.onOverflowClick = {
                // 变更经 fragment result 回来（listener 在 ArtworkV3Fragment 里注册，键
                // TagEditSheet.REQUEST_TAGS_CHANGED），所以这里只管把 sheet 拉起来，不持有任何回调。
                TagEditSheet.show(childFragmentManager, illust.id)
            }
            b.tagsFlow.onPinTag = { name, translated, newPinned ->
                JavaAsync.appScope.launch(DbCallTracker.pageContextElement(this@tagsRenderer)) {
                    try {
                        LocalRuleDb.execute {
                            val tagBean = TagsBean().apply {
                                this.name = name
                                this.translated_name = translated
                            }
                            val previewJson = if (newPinned) buildPinnedTagPreviewJson(tagBean, illust) else null
                            PixivOperate.insertPinnedSearchHistory(
                                name,
                                SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD,
                                newPinned,
                                previewJson,
                            )
                        }
                        Common.showToast(R.string.operate_success)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Timber.w(e, "ArtworkSectionRenderers.onPinTag failed")
                    }
                }
            }
        }
        b.tagsFlow.setTags(illust.tags.orEmpty())
        b.synonymMatch.setWorkTags(illust.tags.orEmpty().toTagsBeans())
    }

internal fun ArtworkV3Fragment.artistRenderer() =
    feedRenderer<ArtworkArtistItem, SectionV3ArtistBinding>(
        inflate = SectionV3ArtistBinding::inflate,
        fullSpan = true,
    ) { cell ->
        val illust = cell.item.illust
        val ctx = requireContext()
        val b = cell.binding
        val user = illust.user ?: return@feedRenderer
        b.artistName.text = user.name
        b.artistHandle.text = "@${user.account ?: ""}"

        val openUser = View.OnClickListener {
            if (isSnapshotMode) {
                Common.showToast(ctx.getString(R.string.snapshot_unsupported_toast))
                return@OnClickListener
            }
            val intent = Intent(ctx, UActivity::class.java)
            intent.putExtra(Params.USER_ID, user.id)
            ctx.startActivity(intent)
        }
        b.artistCard.setOnClickListener(openUser)
        b.artistName.setOnClickListener(openUser)
        b.artistName.setOnLongClickListener {
            ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
            Common.copy(ctx, user.name.orEmpty())
            true
        }
        b.artistHandle.setOnClickListener(openUser)
        b.artistHandle.setOnLongClickListener {
            ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
            Common.copy(ctx, b.artistHandle.text?.toString().orEmpty()); true
        }
        // 走仓库既有的头像加载口:它自带「同一 URL 就直接 return、不重发请求」的短路
        // (见 [binding_loadUserIcon]),挑的还是 findMaxSizeUrl 而不是 medium。
        // 作者栏是 viewType 独占的(整页只有这一条),复用时格子上留着的必然还是这张头像 ——
        // 重绑本来就不该让它重走一次解码 / 淡入。
        b.artistAvatar.binding_loadUserIcon(user)

        applyTouchScale(b.artistCard)

        bindArtistFollowState(b, user, if (isSnapshotMode) cell.item.isFollowed else null)
        b.artistBio.isVisible = !user.comment.isNullOrBlank()
        if (b.artistBio.isVisible) b.artistBio.text = user.comment
    }

private fun ArtworkV3Fragment.bindArtistFollowState(
    b: SectionV3ArtistBinding,
    user: User,
    isFollowedOverride: Boolean? = null,
) {
    val ctx = requireContext()
    val userId = user.id
    if (isFollowedOverride != null) {
        // 快照只读：显示快照那一刻的关注态，但点击不产生任何动作。
        if (isFollowedOverride) {
            b.followBtn.text = ctx.getString(R.string.user_followed)
            palette.applyUnfollowBtn(b.followBtn)
        } else {
            b.followBtn.text = ctx.getString(R.string.follow)
            palette.applyFollowBtn(b.followBtn)
            b.followBtn.setTextColor(Color.WHITE)
        }
        b.followBtn.setOnClickListener {
            Common.showToast(ctx.getString(R.string.snapshot_unsupported_toast))
        }
        b.followBtn.setOnLongClickListener {
            ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
            Common.showToast(ctx.getString(R.string.snapshot_unsupported_toast))
            true
        }
        return
    }
    val isFollowed = ArtworkArtistItem.resolveIsFollowed(user)
    if (isFollowed) {
        b.followBtn.text = ctx.getString(followedLabelRes(userId))
        palette.applyUnfollowBtn(b.followBtn)
        b.followBtn.setOnClick {
            playToggleHaptic(it, false)
            unfollowUser(it, userId)
        }
        b.followBtn.setOnLongClickListener {
            ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
            PixivActions.switchFollowVisibility(userId); true
        }
    } else {
        b.followBtn.text = ctx.getString(R.string.follow)
        palette.applyFollowBtn(b.followBtn)
        b.followBtn.setTextColor(Color.WHITE)
        b.followBtn.setOnClick {
            playToggleHaptic(it, true)
            followUser(it, userId, PixivActions.defaultFollowRestrict())
        }
        b.followBtn.setOnLongClickListener {
            ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
            followUser(b.followBtn, userId, Params.TYPE_PRIVATE); true
        }
    }
}

internal fun ArtworkV3Fragment.detailPanelRenderer() =
    feedRenderer<ArtworkDetailPanelItem, SectionV3DetailPanelBinding>(
        inflate = SectionV3DetailPanelBinding::inflate,
        fullSpan = true,
    ) { cell ->
        val illust = cell.item.illust
        val b = cell.binding
        // 只在换了作品时重建 chips(~30 个 view + 一堆 getString);单例 header,滚动来回重绑不重建。
        if (b.detailGrid.tag !== illust) {
            b.detailGrid.tag = illust
            b.detailGrid.removeAllViews()
            buildDetailChips(b, illust)
        }
        // 展开态归 Fragment 字段(滚走再滚回不重置);绑定时按当前态还原,不放动画。
        applyDetailPanelExpanded(b.detailGrid, b.detailArrow, detailPanelExpanded, animate = false)
        b.detailHeader.setOnClickListener {
            detailPanelExpanded = !detailPanelExpanded
            applyDetailPanelExpanded(b.detailGrid, b.detailArrow, detailPanelExpanded, animate = true)
        }
    }

private fun ArtworkV3Fragment.buildDetailChips(b: SectionV3DetailPanelBinding, illust: Illust) {
    val ctx = requireContext()
    fun s(resId: Int) = ctx.getString(resId)
    val chips = listOf(
        s(R.string.v3_detail_artwork_id) to illust.id.toString(),
        s(R.string.v3_detail_user_id) to (illust.user?.id?.toString() ?: "--"),
        s(R.string.v3_detail_type) to when (illust.type) {
            "manga" -> s(R.string.v3_type_manga)
            "ugoira" -> s(R.string.v3_type_ugoira)
            else -> s(R.string.v3_type_illustration)
        },
        s(R.string.v3_detail_resolution) to "${illust.width} × ${illust.height}",
        s(R.string.v3_detail_pages) to illust.page_count.toString(),
        // AI 卡与屏蔽/仅看 AI 同一口径（[IllustNovelFilter.isAiWork]）：官方 ai_type==2 显示
        // 「是 (AI)」，仅标签命中显示「是 (标签命中)」——两者都算 AI，但要让用户看出这条是
        // 被标签规则判定的，否则会以为官方标了 AI。
        s(R.string.v3_detail_ai) to when {
            illust.illust_ai_type == 2 -> s(R.string.v3_detail_ai_yes)
            IllustNovelFilter.isAiWork(illust) -> s(R.string.v3_detail_ai_yes_tag)
            else -> s(R.string.v3_detail_ai_no)
        },
        s(R.string.v3_detail_restriction) to when (illust.x_restrict) {
            1 -> "R-18"
            2 -> "R-18G"
            else -> s(R.string.v3_detail_all_ages)
        },
        s(R.string.v3_detail_published) to Common.getLocalYYYYMMDDHHMMString(illust.create_date),
    )
    for (i in chips.indices step 2) {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            if (i > 0) layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 8.ppppx }
        }
        row.addView(createDetailChip(ctx, chips[i].first, chips[i].second, illust))
        if (i + 1 < chips.size) {
            row.addView(View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(8.ppppx, 1)
            })
            row.addView(createDetailChip(ctx, chips[i + 1].first, chips[i + 1].second, illust))
        }
        b.detailGrid.addView(row)
    }
}

private fun ArtworkV3Fragment.createDetailChip(
    ctx: android.content.Context,
    label: String,
    value: String,
    illust: Illust,
): LinearLayout {
    return LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.v3_detail_chip_bg)
        setPadding(12.ppppx, 10.ppppx, 12.ppppx, 10.ppppx)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        addView(TextView(ctx).apply {
            text = label.uppercase(); textSize = 9f
            setTextColor(ctx.getColor(R.color.v3_text_3)); letterSpacing = 0.08f; alpha = 0.7f
        })
        val artworkIdLabel = ctx.getString(R.string.v3_detail_artwork_id)
        val userIdLabel = ctx.getString(R.string.v3_detail_user_id)
        val aiLabel = ctx.getString(R.string.v3_detail_ai)
        val restrictionLabel = ctx.getString(R.string.v3_detail_restriction)
        addView(TextView(ctx).apply {
            text = value; textSize = 13f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setTypeface(
                if (label == artworkIdLabel || label == userIdLabel) Typeface.MONOSPACE else typeface,
                Typeface.BOLD,
            )
            setTextColor(
                when {
                    label == artworkIdLabel || label == userIdLabel -> palette.textAccent
                    // 标签命中的同样算 AI，用同一个紫色。`label == aiLabel` 必须放在前面短路：
                    // 其余 7 张卡不该为一次标签匹配买单（isAiWork 要读设置、逐条规范化比较）。
                    label == aiLabel && IllustNovelFilter.isAiWork(illust) ->
                        ctx.getColor(R.color.v3_purple)
                    label == aiLabel -> ctx.getColor(R.color.v3_green)
                    label == restrictionLabel && (illust.x_restrict ?: 0) > 0 -> ctx.getColor(R.color.v3_pink)
                    label == restrictionLabel -> ctx.getColor(R.color.v3_blue)
                    else -> ctx.getColor(R.color.v3_text_1)
                },
            )
            alpha = if (label == artworkIdLabel || label == userIdLabel) 1f else 0.8f
        })
        setOnClickListener { Common.copy(ctx, value) }
    }
}

internal fun ArtworkV3Fragment.commentsRenderer() =
    feedRenderer<ArtworkCommentsItem, SectionV3CommentsBinding>(
        inflate = SectionV3CommentsBinding::inflate,
        fullSpan = true,
        attach = { cell ->
            // 按「拉过没有」判定，不是按「列表空不空」——本地发出的评论不能顶替服务端拉取
            // （见 [ArtworkCommentsItem.fetched]）；详情接口已确认作者关闭评论时不必再发无意义请求。
            if (!cell.item.fetched && !cell.item.commentsDisabled) onSectionVisible(ArtworkSection.COMMENTS)
        },
    ) { cell ->
        val item = cell.item
        val ctx = requireContext()
        val b = cell.binding

        fun openCommentList() {
            val intent = Intent(ctx, TemplateActivity::class.java)
            if (isSnapshotMode) {
                // 没勾「包含评论」的快照点进来只会是一页空列表；经典详情页已经就地提示了，
                // V3 这边跟上，别让用户白跳一次。判据读条目，不回查 LRU 缓存（见
                // [ArtworkCommentsItem.commentsExcludedFromSnapshot]）；评论页缓存缺失时会自己从磁盘重读。
                if (item.commentsExcludedFromSnapshot) {
                    Common.showToast(ctx.getString(R.string.snapshot_no_comments_toast))
                    return
                }
                intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.SNAPSHOT_COMMENTS.key)
                // CommentsFragment 的 args 按 getLong 读，这里 illustId 已是 Long。
                // objectArthurId 一旦是 0，CommentFeedItem.isAuthor 恒 false，作者本人的评论就不再有「作者」标记。
                intent.putExtra("objectId", item.illustId)
                intent.putExtra("objectArthurId", item.illustAuthorId)
                intent.putExtra("objectType", ceui.pixiv.api.model.ObjectType.ILLUST)
                intent.putExtra(
                    ceui.pixiv.snapshot.SnapshotManagerFragment.ARG_SNAPSHOT_ID,
                    snapshotId,
                )
            } else {
                intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.COMMENTS.key)
                intent.putExtra(Params.ILLUST_ID, item.illustId)
                intent.putExtra(Params.ILLUST_TITLE, item.illustTitle)
            }
            ctx.startActivity(intent)
        }

        val commentsDisabled = item.commentsDisabled
        b.commentsMore.isVisible = !commentsDisabled || !item.comments.isNullOrEmpty()
        b.commentsMore.setTextColor(palette.textAccent)
        b.commentsMore.setOnClick { openCommentList() }

        val showAddEntry = !isSnapshotMode && !commentsDisabled
        b.addCommentEntry.isVisible = showAddEntry
        b.addCommentAvatar.isVisible = showAddEntry
        val density = ctx.resources.displayMetrics.density
        if (showAddEntry) {
            b.addCommentEntry.background = palette.settingsCardBg(22f * density, (1 * density).toInt())
            b.addCommentAvatar.binding_loadUserIcon(SessionManager.loggedInUser)
            b.addCommentEntry.setOnClick { showComposer() }
        }

        b.commentsDisabledBanner.isVisible = commentsDisabled
        if (commentsDisabled) {
            b.commentsDisabledBanner.background = palette.settingsCardBg(22f * density, (1 * density).toInt())
        }

        renderCommentsPreview(b, item)
    }

private fun ArtworkV3Fragment.renderCommentsPreview(
    b: SectionV3CommentsBinding,
    item: ArtworkCommentsItem,
) {
    val ctx = requireContext()
    val illustAuthorId = item.illustAuthorId
    val isLoading = item.isLoading
    b.commentsLoading.isVisible = isLoading
    if (isLoading) {
        b.commentsList.isVisible = false
        b.commentsEmpty.isVisible = false
        return
    }
    // 非加载态时 comments 可能仍是 null(定论性失败),统一空列表处理。
    val comments = item.comments ?: emptyList()
    b.commentsList.isVisible = comments.isNotEmpty()
    b.commentsEmpty.isVisible = comments.isEmpty() && !item.commentsDisabled
    // 同一个 TextView 兼任空态和失败态：快照未收录评论与已收录但为空要区分，失败优先显示报错(#592)。
    b.commentsEmpty.text = item.loadFailedMessage ?: ctx.getString(
        if (item.commentsExcludedFromSnapshot) {
            R.string.snapshot_no_comments_toast
        } else {
            R.string.v3_no_comments_yet
        },
    )

    // 评论列表实例不变(滚动来回重绑)就跳过重新 inflate 三张预览卡;发新评论 / 首次拉到会换实例。
    if (b.commentsList.tag === comments) return
    b.commentsList.tag = comments

    b.commentsList.removeAllViews()

    val inflater = android.view.LayoutInflater.from(ctx)
    val accent = palette.textAccent
    comments.forEach { comment ->
        val cellB = CellCommentPreviewBinding.inflate(inflater, b.commentsList, false)
        // 条目间 hairline：第一条上面不画（下面就是「添加评论」胶囊）。这里整段重建，
        // 不存在列表页那种「插入后相邻条目不重绑」的问题，所以放在 cell 里最省。
        cellB.rowDivider.isVisible = b.commentsList.isNotEmpty()

        cellB.userName.text = comment.user.name
        cellB.commentTime.text = comment.displayCommentDate()

        val isArthur = illustAuthorId == comment.user.id
        cellB.arthurLabel.isVisible = isArthur
        if (isArthur) {
            cellB.arthurLabel.backgroundTintList = ColorStateList.valueOf(palette.alpha15)
            cellB.arthurLabel.setTextColor(accent)
        }
        cellB.userIcon.strokeColor = ColorStateList.valueOf(
            if (isArthur) accent else ctx.getColor(R.color.v3_border_2),
        )
        comment.user.profile_image_urls?.medium?.let {
            illustGlide.load(GlideUrlChild(it)).circleCrop().into(cellB.userIcon)
        }

        val stampUrl = comment.stamp?.stamp_url
        cellB.commentStamp.isVisible = stampUrl != null
        cellB.commentContent.isVisible = stampUrl == null
        if (stampUrl != null) {
            illustGlide.load(GlideUrlChild(stampUrl)).into(cellB.commentStamp)
        } else {
            cellB.commentContent.text = CommentEmojiSpanner.format(
                ctx, comment.comment, cellB.commentContent.textSize.toInt(),
            )
        }

        cellB.root.setOnLongClickListener {
            ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
            val text = comment.comment
            if (isSnapshotMode) {
                if (!text.isNullOrBlank()) ClipBoardUtils.putTextIntoClipboard(ctx, text)
            } else {
                showV3Menu("PreviewCommentMenu") {
                    if (!text.isNullOrBlank()) {
                        item(ctx.getString(R.string.string_173), R.drawable.baseline_content_copy_24) {
                            ClipBoardUtils.putTextIntoClipboard(ctx, text)
                        }
                        item(ctx.getString(R.string.string_translate_caption), R.drawable.ic_baseline_translate_24) {
                            translateComment(text)
                        }
                    }
                    item(ctx.getString(R.string.string_174), R.drawable.ic_supervisor_account_black_24dp) {
                        val intent = Intent(ctx, UActivity::class.java)
                        intent.putExtra(Params.USER_ID, comment.user.id)
                        ctx.startActivity(intent)
                    }
                }
            }
            true
        }

        b.commentsList.addView(cellB.root)
    }
}

internal fun ArtworkV3Fragment.authorWorksRenderer() =
    feedRenderer<ArtworkAuthorWorksItem, SectionV3AuthorWorksBinding>(
        inflate = SectionV3AuthorWorksBinding::inflate,
        fullSpan = true,
        attach = { cell ->
            if (cell.item.works == null) onSectionVisible(ArtworkSection.AUTHOR_WORKS)
        },
    ) { cell ->
        val item = cell.item
        val ctx = requireContext()
        val b = cell.binding
        b.authorWorksLabel.text =
            ctx.getString(R.string.v3_author_works, item.authorName).uppercase()
        b.authorWorksSeeAll.setTextColor(palette.textAccent)
        b.authorWorksSeeAll.setOnClickListener {
            val intent = Intent(ctx, TemplateActivity::class.java)
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.USER_ILLUSTS.key)
            intent.putExtra(Params.USER_ID, item.userId)
            ctx.startActivity(intent)
        }
        renderAuthorWorks(b, item.works)
    }

private fun ArtworkV3Fragment.renderAuthorWorks(
    b: SectionV3AuthorWorksBinding,
    works: List<Illust>?,
) {
    val ctx = requireContext()
    if (works == null) {
        b.authorWorksLoading.isVisible = true
        b.authorWorksRv.isVisible = false
        b.authorWorksSeeAll.isVisible = false
        return
    }
    b.authorWorksLoading.isVisible = false
    if (works.isEmpty()) {
        b.authorWorksLabel.isVisible = false
        b.authorWorksRv.isVisible = false
        b.authorWorksSeeAll.isVisible = false
        return
    }
    b.authorWorksLabel.isVisible = true
    b.authorWorksRv.isVisible = true
    b.authorWorksSeeAll.isVisible = true

    if (b.authorWorksRv.tag !== works) {
        b.authorWorksRv.tag = works
        if (b.authorWorksRv.layoutManager == null) {
            b.authorWorksRv.layoutManager =
                LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
            b.authorWorksRv.addItemDecoration(object : RecyclerView.ItemDecoration() {
                override fun getItemOffsets(
                    outRect: android.graphics.Rect, view: View,
                    parent: RecyclerView, state: RecyclerView.State,
                ) {
                    // 末卡不加尾距,滚到最右时正好停在 RV 的 12dp 内边距处
                    if (parent.getChildAdapterPosition(view) < state.itemCount - 1) {
                        outRect.right = 8.ppppx
                    }
                }
            })
        }
        val worksList = works.toMutableList()
        val lAdapter = LAdapter(worksList, ctx)
        lAdapter.setOnItemClickListener { _, position, _ ->
            val pageData = PageData(worksList)
            Container.get().addPageToMap(pageData)
            val intent = Intent(ctx, VActivity::class.java)
            intent.putExtra(Params.POSITION, position)
            intent.putExtra(Params.PAGE_UUID, pageData.uuid)
            ctx.startActivity(intent)
        }
        b.authorWorksRv.adapter = lAdapter
        val lp = b.authorWorksRv.layoutParams
        lp.height = lAdapter.imageSize + ctx.resources.getDimensionPixelSize(R.dimen.sixteen_dp)
        b.authorWorksRv.layoutParams = lp
    }
}

internal fun ArtworkV3Fragment.relatedHeaderRenderer() =
    feedRenderer<ArtworkRelatedHeaderItem, SectionV3RelatedHeaderBinding>(
        inflate = SectionV3RelatedHeaderBinding::inflate,
        fullSpan = true,
        attach = { cell ->
            if (cell.item.state == null) onSectionVisible(ArtworkSection.RELATED)
        },
    ) { cell ->
        val item = cell.item
        val ctx = requireContext()
        val b = cell.binding
        b.relatedSeeMore.setTextColor(palette.textAccent)
        b.relatedSeeMore.setOnClick {
            val intent = Intent(ctx, TemplateActivity::class.java)
            intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.RELATED_ILLUSTS.key)
            intent.putExtra(Params.ILLUST_ID, item.illustId)
            intent.putExtra(Params.ILLUST_TITLE, item.illustTitle)
            ctx.startActivity(intent)
        }
        b.relatedLoadingContainer.isVisible = item.state == null
        // 插画侧走瀑布流骨架(列数与下方相关作品瀑布流一致),转圈只留给复用本布局的小说详情
        b.relatedSkeleton.spanCount = illustSpanCount
        b.relatedSkeleton.isVisible = true
        b.relatedLoadingSpinner.isVisible = false
        b.relatedSeeMore.isVisible = item.state == true
        b.relatedEmpty.isVisible = item.state == false
    }

internal fun ArtworkV3Fragment.artlistsSectionRenderer() =
    feedRenderer<ArtworkArtlistsItem, ArtworkArtlistsSectionBinding>(
        inflate = ArtworkArtlistsSectionBinding::inflate,
        fullSpan = true,
        recycle = { it.binding.root.recycle() },
        attach = { cell ->
            if (!cell.item.fetched && cell.item.lists == null) {
                onSectionVisible(ArtworkSection.COMMUNITY)
            }
        },
    ) { cell ->
        cell.binding.root.bind(cell.item)
    }

internal fun ArtworkV3Fragment.plazaDiscussionsRenderer() =
    feedRenderer<ArtworkPlazaItem, ArtworkPlazaSectionBinding>(
        inflate = ArtworkPlazaSectionBinding::inflate,
        fullSpan = true,
        recycle = { it.binding.root.recycle() },
        attach = { cell ->
            if (!cell.item.fetched && cell.item.posts == null) {
                onSectionVisible(ArtworkSection.COMMUNITY)
            }
        },
    ) { cell ->
        cell.binding.root.bind(cell.item)
    }

// ── helpers ───────────────────────────────────────────────────────────────

/** 第 0 P 原图 URL 的文件后缀(大写,如 PNG / JPG);拿不到返回 null。对齐旧 VH。 */
private fun page0Extension(illust: Illust): String? {
    val url = if (illust.page_count <= 1) {
        illust.meta_single_page?.original_image_url
    } else {
        illust.meta_pages?.getOrNull(0)?.image_urls?.original
    }
    val clean = url?.substringBefore('?')?.substringBefore('#') ?: return null
    val dot = clean.lastIndexOf('.')
    if (dot < 0 || dot == clean.length - 1) return null
    val ext = clean.substring(dot + 1)
    if (ext.length > 5 || ext.contains('/')) return null
    return ext.uppercase()
}

private fun applyTouchScale(view: View, scale: Float = 0.97f) {
    view.setOnTouchListener { v, event ->
        when (event.action) {
            MotionEvent.ACTION_DOWN ->
                v.animate().scaleX(scale).scaleY(scale).setDuration(200).start()

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                v.animate().scaleX(1f).scaleY(1f).setDuration(200).start()
        }
        false
    }
}
