package ceui.pixiv.ui.prime

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import androidx.core.view.isVisible
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.databinding.CellItemCorpusTagBinding
import ceui.lisa.databinding.FragmentToolbarFeedBinding
import ceui.lisa.utils.Common
import ceui.lisa.view.LinearItemDecoration
import ceui.loxia.ImageUrls
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.shaftapi.CorpusTag
import ceui.pixiv.ui.common.setUpToolbar
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.recommend.DiscoverRankPolicy
import ceui.pixiv.ui.recommend.RankPreviewPaging
import ceui.pixiv.ui.recommend.RankUpgradeSheet
import ceui.pixiv.ui.recommend.applyRankPreviewGate
import ceui.pixiv.ui.recommend.isRankPreviewGated
import ceui.pixiv.ui.recommend.observeRankEntitlement
import ceui.pixiv.ui.recommend.rankUpgradeFooterRenderer
import ceui.pixiv.ui.recommend.showRankUpgradeSheet
import ceui.pixiv.ui.recommend.trackRankGateActionBlock
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.ui.user.binding_loadSquareMedia
import ceui.pixiv.utils.ppppx
import ceui.pixiv.witstudio.dialog.WitDialog
import dagger.hilt.android.AndroidEntryPoint
import java.text.NumberFormat
import javax.inject.Inject

/**
 * 「热门搜索」的标签目录 —— 一级页。
 *
 * 和 [PrimeTagsFragment] 是同一种货架，数据来路完全不同：那份目录是一年前策展、随 APK
 * 发布的 202 个标签，这份来自 pixshaft-api 的作品库，**每天都在自己变厚**。搜索缓存每回填
 * 一页，服务端就把那 30 个作品拆出来按 id 去重存下来，标签目录跟着重算——所以谁搜出来的
 * 都算数，看的人不用登录、不占额度，服务端也从不替我们去请求 pixiv。
 *
 * 目录只有一页（服务端按作品数取前 [CATALOG_LIMIT] 个），所以游标恒为 null：这不是一条
 * 无尽流，是一份货架清单。点进某个标签之后的作品才翻页（见 [CorpusTagDetailFragment]）。
 * 唯一的例外是服务端只回了预览（[RankPreviewPaging]）。
 */
@AndroidEntryPoint
class CorpusTagsFragment : FeedFragment(R.layout.fragment_toolbar_feed) {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val binding by viewBinding(FragmentToolbarFeedBinding::bind)

    override val feedViewModel by feedViewModels<String> {
        FeedSource { cursor ->
            val list = Client.pixshaft.corpusTags(
                limit = CATALOG_LIMIT,
                minWorks = SHELF_MIN_WORKS,
                r18 = corpusMaxRestrict(),
            )
            // 服务端只回预览时交出占位游标：免费用户据此看到升级卡，解锁后带票重拉整份目录。
            FeedPage(
                list.tags.map { CorpusTagItemHolder(it) },
                RankPreviewPaging.nextCursor(
                    serverNext = null,
                    preview = list.preview,
                    itemCount = list.tags.size,
                    previewLimit = DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT,
                    resumed = RankPreviewPaging.isResume(cursor),
                ),
            )
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setUpToolbar(binding, feedBinding.feedListView)
        binding.toolbarTitle.text = getString(R.string.corpus_library)
        observeRankEntitlement(entitlements, TemplateRoute.CORPUS_LIBRARY, analytics) { rerenderFeedState() }
    }

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(TemplateRoute.CORPUS_LIBRARY, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> =
        applyRankPreviewGate(TemplateRoute.CORPUS_LIBRARY, entitlements, analytics, visibleItems, state)

    override fun onListReady(listView: RecyclerView) {
        // 和 PrimeTagsFragment 同一套间距，两份目录看起来是同一种东西。
        listView.addItemDecoration(LinearItemDecoration(18.ppppx))
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> {
        return listOf(
            corpusTagRenderer(),
            rankUpgradeFooterRenderer(analytics, entitlements) {
                showRankUpgradeSheet(it.route, previewCount = it.previewCount)
            },
        )
    }

    override fun onCreateSkeletonView(layoutManager: RecyclerView.LayoutManager): FeedSkeletonView {
        return TagShelfSkeletonView(requireContext())
    }

    private fun corpusTagRenderer() = feedRenderer<CorpusTagItemHolder, CellItemCorpusTagBinding>(
        inflate = CellItemCorpusTagBinding::inflate,
        create = { cell ->
            cell.binding.root.setOnClickListener { openTag(cell.item.tag) }
            cell.binding.root.setOnLongClickListener {
                ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                showTagQuickMenu(cell.item.tag.name)
                true
            }
        },
    ) { cell ->
        val b = cell.binding
        val item = cell.item
        b.tagName.text = item.tag.name
        b.tagCount.text = item.countText
        b.illustsPreview.isVisible = item.tag.preview.isNotEmpty()
        b.illust1.binding_loadSquareMedia(item.illust0)
        b.illust2.binding_loadSquareMedia(item.illust1)
        b.illust3.binding_loadSquareMedia(item.illust2)
    }

    private fun openTag(tag: CorpusTag) {
        val intent = Intent(requireContext(), TemplateActivity::class.java)
        intent.putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.CORPUS_TAG_DETAIL.key)
        intent.putExtra(ARG_TAG, tag.name)
        startActivity(intent)
    }

    private fun showTagQuickMenu(tagName: String) {
        val ctx = context ?: return
        val topicTag = CorpusTopicSupport.normalizeSingleTopicTag(tagName)
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        if (CorpusTopicSupport.isAvailable() && topicTag != null) {
            labels += ctx.getString(R.string.corpus_topic_authors)
            actions += {
                if (isRankPreviewGated(TemplateRoute.CORPUS_LIBRARY, entitlements)) {
                    if (showRankUpgradeSheet(TemplateRoute.CORPUS_LIBRARY, RankUpgradeSheet.Trigger.TOPIC_ACTION)) {
                        trackRankGateActionBlock(
                            analytics = analytics,
                            entitlements = entitlements,
                            route = TemplateRoute.CORPUS_LIBRARY,
                            trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
                            method = Analytics.RankGateBlockMethod.TOPIC_AUTHORS,
                        )
                    }
                } else {
                    CorpusTopicNavigation.openAuthors(ctx, topicTag)
                }
            }
            labels += ctx.getString(R.string.corpus_topic_updates)
            actions += {
                if (isRankPreviewGated(TemplateRoute.CORPUS_LIBRARY, entitlements)) {
                    if (showRankUpgradeSheet(TemplateRoute.CORPUS_LIBRARY, RankUpgradeSheet.Trigger.TOPIC_ACTION)) {
                        trackRankGateActionBlock(
                            analytics = analytics,
                            entitlements = entitlements,
                            route = TemplateRoute.CORPUS_LIBRARY,
                            trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
                            method = Analytics.RankGateBlockMethod.TOPIC_UPDATES,
                        )
                    }
                } else {
                    CorpusTopicNavigation.openUpdates(
                        ctx,
                        listOf(topicTag),
                        ctx.getString(R.string.corpus_topic_updates),
                        "#$topicTag",
                    )
                }
            }
        }
        labels += ctx.getString(R.string.v3_tag_menu_copy_original)
        actions += { Common.copy(ctx, tagName) }
        WitDialog.MenuDialogBuilder(ctx)
            .setTitle(tagName)
            .addItems(labels.toTypedArray()) { dialog, which ->
                dialog.dismiss()
                actions[which].invoke()
            }
            .show()
    }

    companion object {
        const val ARG_TAG = "corpusTag"

        /** 服务端把 limit 卡在 200；目录是一屏屏翻的清单，不是无尽流。 */
        private const val CATALOG_LIMIT = 200

        /** 少于这个数的标签点进去凑不满一屏，不值得摆进货架。 */
        private const val SHELF_MIN_WORKS = 30
    }
}

/**
 * 目录里的一条。预览图借 [Illust] 这个壳传给 `binding_loadSquareMedia`（同 [PrimeTagItemHolder]），
 * 它们只是缩略图，不是可点开的作品。
 */
data class CorpusTagItemHolder(val tag: CorpusTag) : FeedItem {

    override val feedKey: Any get() = tag.name

    val countText: String
        get() = Shaft.getContext().getString(
            R.string.corpus_tag_work_count,
            NumberFormat.getIntegerInstance().format(tag.count),
        )

    val illust0: Illust? get() = tag.preview.getOrNull(0)?.toPreviewIllust()
    val illust1: Illust? get() = tag.preview.getOrNull(1)?.toPreviewIllust()
    val illust2: Illust? get() = tag.preview.getOrNull(2)?.toPreviewIllust()
}

private fun String.toPreviewIllust(): Illust {
    return Illust(id = 0, image_urls = ImageUrls(square_medium = this))
}
