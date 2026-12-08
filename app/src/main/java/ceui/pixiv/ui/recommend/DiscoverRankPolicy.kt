package ceui.pixiv.ui.recommend

import androidx.annotation.StringRes
import ceui.lisa.R
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.usage.MembershipTier

/**
 * 发现页自建榜单的档位规则单一真源。
 *
 * 三档划分原则：
 * - **FREE**：全站收藏榜、浏览量榜、画师总榜、全年龄榜、AI 榜、当前最热、本月收藏（引流门面与安全红线）；
 * - **PRO**：新作榜、系列榜、壁纸榜、动图榜、长篇小说榜、人气画师（高频垂类筛选）；
 * - **MAX**：标签榜、热门搜索（含标签详情页）、每日推荐、画师均分榜、年代榜（语料高赞墙 / 个性化计算 / 质量淘金 / 历史考古）。
 *
 * 所有付费档榜单均采用「首屏预览（前 [DEFAULT_PREVIEW_LIMIT] 项）+ 翻页 / 筛选器拦截」策略，
 * 不在发现页入口一刀切阻断。
 */
data class RankAccessSpec(
    val route: TemplateRoute,
    val requiredTier: MembershipTier,
    @param:StringRes @get:StringRes val titleRes: Int,
    @param:StringRes @get:StringRes val unlockHeadlineRes: Int,
    @param:StringRes @get:StringRes val benefitLineRes: Int,
    val previewLimit: Int = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
)

object DiscoverRankPolicy {

    /** 免费预览条目上限：覆盖约一屏半至两屏的精华内容，既能充分验证榜单价值又防整页白嫖（如 200 条热门搜索目录）。 */
    const val DEFAULT_PREVIEW_LIMIT = 20

    /** 标签榜首屏上限：对齐 pixshaft-api `/v1/discover/tag-rank` 默认 `limit = 15`，避免弹窗文案与实际预览条数不符。 */
    const val TAG_RANK_PREVIEW_LIMIT = 15

    private val specsByRoute: Map<TemplateRoute, RankAccessSpec> = listOf(
        // ── PRO 档（6 项）──
        RankAccessSpec(
            route = TemplateRoute.MONTH_RANK,
            requiredTier = MembershipTier.PRO,
            titleRes = R.string.month_rank_title,
            unlockHeadlineRes = R.string.rank_gate_headline_pro,
            benefitLineRes = R.string.rank_gate_benefit_month,
        ),
        RankAccessSpec(
            route = TemplateRoute.SERIES_RANK,
            requiredTier = MembershipTier.PRO,
            titleRes = R.string.series_rank_title,
            unlockHeadlineRes = R.string.rank_gate_headline_pro,
            benefitLineRes = R.string.rank_gate_benefit_series,
        ),
        RankAccessSpec(
            route = TemplateRoute.WALLPAPER_RANK,
            requiredTier = MembershipTier.PRO,
            titleRes = R.string.wallpaper_rank_title,
            unlockHeadlineRes = R.string.rank_gate_headline_pro,
            benefitLineRes = R.string.rank_gate_benefit_wallpaper,
        ),
        RankAccessSpec(
            route = TemplateRoute.UGOIRA_RANK,
            requiredTier = MembershipTier.PRO,
            titleRes = R.string.ugoira_rank_title,
            unlockHeadlineRes = R.string.rank_gate_headline_pro,
            benefitLineRes = R.string.rank_gate_benefit_ugoira,
        ),
        RankAccessSpec(
            route = TemplateRoute.NOVEL_LENGTH_RANK,
            requiredTier = MembershipTier.PRO,
            titleRes = R.string.novel_length_rank_title,
            unlockHeadlineRes = R.string.rank_gate_headline_pro,
            benefitLineRes = R.string.rank_gate_benefit_novel_length,
        ),
        RankAccessSpec(
            route = TemplateRoute.TRENDING_ARTISTS,
            requiredTier = MembershipTier.PRO,
            titleRes = R.string.trending_artists_title,
            unlockHeadlineRes = R.string.rank_gate_headline_pro,
            benefitLineRes = R.string.rank_gate_benefit_trending_artists,
        ),

        // ── MAX 档（5 个发现页入口 + 语料标签详情二级页）──
        RankAccessSpec(
            route = TemplateRoute.TAG_RANK,
            requiredTier = MembershipTier.MAX,
            titleRes = R.string.tag_rank,
            unlockHeadlineRes = R.string.rank_gate_headline_max,
            benefitLineRes = R.string.rank_gate_benefit_tag,
            previewLimit = TAG_RANK_PREVIEW_LIMIT,
        ),
        RankAccessSpec(
            route = TemplateRoute.CORPUS_LIBRARY,
            requiredTier = MembershipTier.MAX,
            titleRes = R.string.corpus_library,
            unlockHeadlineRes = R.string.rank_gate_headline_max,
            benefitLineRes = R.string.rank_gate_benefit_corpus_library,
        ),
        RankAccessSpec(
            route = TemplateRoute.CORPUS_TAG_DETAIL,
            requiredTier = MembershipTier.MAX,
            titleRes = R.string.tag_rank,
            unlockHeadlineRes = R.string.rank_gate_headline_max,
            benefitLineRes = R.string.rank_gate_benefit_tag,
        ),
        RankAccessSpec(
            route = TemplateRoute.DAILY_RECOMMENDATIONS,
            requiredTier = MembershipTier.MAX,
            titleRes = R.string.daily_recommendations,
            unlockHeadlineRes = R.string.rank_gate_headline_max,
            benefitLineRes = R.string.rank_gate_benefit_daily_recommendations,
        ),
        RankAccessSpec(
            route = TemplateRoute.ARTIST_AVG_RANK,
            requiredTier = MembershipTier.MAX,
            titleRes = R.string.artist_avg_rank_title,
            unlockHeadlineRes = R.string.rank_gate_headline_max,
            benefitLineRes = R.string.rank_gate_benefit_artist_avg,
        ),
        RankAccessSpec(
            route = TemplateRoute.YEAR_RANK,
            requiredTier = MembershipTier.MAX,
            titleRes = R.string.year_rank_title,
            unlockHeadlineRes = R.string.rank_gate_headline_max,
            benefitLineRes = R.string.rank_gate_benefit_year,
        ),
    ).associateBy { it.route }

    @JvmStatic
    fun specOf(route: TemplateRoute?): RankAccessSpec? = route?.let { specsByRoute[it] }

    @JvmStatic
    fun requiredTierOf(route: TemplateRoute): MembershipTier =
        specsByRoute[route]?.requiredTier ?: MembershipTier.FREE

    /** 返回所有需要 PRO 或 MAX 的路由配置（供单测与策略校验）。 */
    fun allGatedSpecs(): Collection<RankAccessSpec> = specsByRoute.values

    /**
     * 预览态裁剪纯函数：
     * - 仅对真正的榜单内容项计数（跳过 [isAuxiliaryItem] 为 true 的页头提示/作者条等装饰条目），
     *   确保「前 20 项」实打实是 20 条内容，不被页头占走名额；
     * - 只有在「列表非空 且（仍有下一页 或 内容条数超过预览上限）」时才报告 [hasMoreBehindGate]=true，
     *   避免给只有几条数据的稀疏榜单（例如 2007 年仅 8 件作品）误挂升级卡。
     */
    data class PreviewSlice(
        val items: List<FeedItem>,
        val previewContentCount: Int,
        val hasMoreBehindGate: Boolean,
    )

    fun sliceForPreview(
        visibleItems: List<FeedItem>,
        reachedEnd: Boolean,
        previewLimit: Int = DEFAULT_PREVIEW_LIMIT,
        isAuxiliaryItem: (FeedItem) -> Boolean = { false },
    ): PreviewSlice {
        if (visibleItems.isEmpty() || previewLimit <= 0) {
            return PreviewSlice(visibleItems, previewContentCount = 0, hasMoreBehindGate = false)
        }
        val kept = ArrayList<FeedItem>(minOf(visibleItems.size, previewLimit + 2))
        var contentCount = 0
        var truncated = false
        for (item in visibleItems) {
            if (isAuxiliaryItem(item)) {
                kept += item
            } else if (contentCount < previewLimit) {
                kept += item
                contentCount++
            } else {
                truncated = true
                break
            }
        }
        val hasMore = contentCount > 0 && (!reachedEnd || truncated)
        return PreviewSlice(
            items = kept,
            previewContentCount = contentCount,
            hasMoreBehindGate = hasMore,
        )
    }
}
