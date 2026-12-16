package ceui.pixiv.ui.recommend

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.databinding.CellTagRankBinding
import ceui.lisa.databinding.FragmentToolbarFeedBinding
import ceui.lisa.utils.Common
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.api.Client
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.FeedUiState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.shaftapi.CorpusTag
import ceui.pixiv.ui.common.addUserCardDecoration
import ceui.pixiv.ui.common.setUpToolbar
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.prime.CorpusTagsFragment
import ceui.pixiv.ui.prime.CorpusTopicNavigation
import ceui.pixiv.ui.prime.CorpusTopicSupport
import ceui.pixiv.ui.prime.corpusMaxRestrict
import ceui.pixiv.ui.prime.currentCorpusUserTier
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.witstudio.dialog.WitDialog
import com.bumptech.glide.Glide
import dagger.hilt.android.AndroidEntryPoint
import java.text.NumberFormat
import javax.inject.Inject

@AndroidEntryPoint
class TagRankFragment : FeedFragment(R.layout.fragment_toolbar_feed) {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val binding by viewBinding(FragmentToolbarFeedBinding::bind)
    private val numberFormat = NumberFormat.getIntegerInstance()
    private val previewGlide by lazy(LazyThreadSafetyMode.NONE) { Glide.with(this) }
    override val applyBottomSafeInset = true

    override val feedViewModel by feedViewModels<String> {
        FeedSource { cursor ->
            val resumed = RankPreviewPaging.isResume(cursor)
            val page = Client.pixshaft.tagRank(
                r18 = corpusMaxRestrict(),
                cursor = cursor.takeUnless { resumed },
                limit = PAGE_SIZE,
            )
            FeedPage(
                page.tags.map(::TagRankItem),
                RankPreviewPaging.nextCursor(
                    page.next_cursor, page.preview, page.tags.size, DiscoverRankPolicy.DEFAULT_PREVIEW_LIMIT, resumed),
            )
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setUpToolbar(binding, feedBinding.feedListView)
        binding.toolbarTitle.setText(R.string.tag_rank)
        observeRankEntitlement(entitlements, TemplateRoute.TAG_RANK, analytics) { rerenderFeedState() }
    }

    override fun canLoadMore(state: FeedUiState): Boolean =
        super.canLoadMore(state) && !isRankPreviewGated(TemplateRoute.TAG_RANK, entitlements)

    override fun transformDisplayItems(visibleItems: List<FeedItem>, state: FeedUiState): List<FeedItem> =
        applyRankPreviewGate(TemplateRoute.TAG_RANK, entitlements, analytics, visibleItems, state)

    override fun onListReady(listView: RecyclerView) {
        listView.itemAnimator = null
        listView.addUserCardDecoration()
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> = listOf(
        feedRenderer<TagRankItem, CellTagRankBinding>(
            inflate = CellTagRankBinding::inflate,
            create = { cell ->
                cell.binding.setupRankPreviewCard()
                cell.binding.root.setOnClickListener {
                    analytics.corpusEntry(
                        entry = Analytics.CorpusEntry.TAG_RANK_CARD,
                        scope = Analytics.CorpusScope.TAG_DETAIL,
                        currentTier = entitlements.currentCorpusUserTier(),
                    )
                    val intent = Intent(it.context, TemplateActivity::class.java).apply {
                        putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.CORPUS_TAG_DETAIL.key)
                        putExtra(CorpusTagsFragment.ARG_TAG, cell.item.tag.name)
                    }
                    it.context.startActivity(intent)
                }
                cell.binding.root.setOnLongClickListener {
                    ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                    showTagQuickMenu(cell.item.tag.name)
                    true
                }
            },
            recycle = { cell -> cell.binding.clearRankImagePreviews() },
        ) { cell ->
            val tag = cell.item.tag
            cell.binding.tagName.text = tag.name
            cell.binding.workCount.text = getString(R.string.corpus_tag_work_count, numberFormat.format(tag.count))
            cell.binding.bindRankImagePreviews(tag.preview, previewGlide)
        },
        rankUpgradeFooterRenderer(analytics, entitlements) {
            showRankUpgradeSheet(it.route, previewCount = it.previewCount)
        },
    )

    private fun showTagQuickMenu(tagName: String) {
        val ctx = context ?: return
        val topicTag = CorpusTopicSupport.normalizeSingleTopicTag(tagName)
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        if (CorpusTopicSupport.isAvailable() && topicTag != null) {
            labels += ctx.getString(R.string.corpus_topic_authors)
            actions += {
                if (isRankPreviewGated(TemplateRoute.TAG_RANK, entitlements)) {
                    if (showRankUpgradeSheet(TemplateRoute.TAG_RANK, RankUpgradeSheet.Trigger.TOPIC_ACTION)) {
                        trackRankGateActionBlock(
                            analytics = analytics,
                            entitlements = entitlements,
                            route = TemplateRoute.TAG_RANK,
                            trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
                            method = Analytics.RankGateBlockMethod.TOPIC_AUTHORS,
                        )
                    }
                } else {
                    analytics.corpusEntry(
                        entry = Analytics.CorpusEntry.TAG_RANK_CARD,
                        scope = Analytics.CorpusScope.TOPIC_AUTHORS,
                        currentTier = entitlements.currentCorpusUserTier(),
                    )
                    CorpusTopicNavigation.openAuthors(ctx, topicTag)
                }
            }
            labels += ctx.getString(R.string.corpus_topic_updates)
            actions += {
                if (isRankPreviewGated(TemplateRoute.TAG_RANK, entitlements)) {
                    if (showRankUpgradeSheet(TemplateRoute.TAG_RANK, RankUpgradeSheet.Trigger.TOPIC_ACTION)) {
                        trackRankGateActionBlock(
                            analytics = analytics,
                            entitlements = entitlements,
                            route = TemplateRoute.TAG_RANK,
                            trigger = Analytics.RankGateTrigger.TOPIC_ACTION,
                            method = Analytics.RankGateBlockMethod.TOPIC_UPDATES,
                        )
                    }
                } else {
                    analytics.corpusEntry(
                        entry = Analytics.CorpusEntry.TAG_RANK_CARD,
                        scope = Analytics.CorpusScope.TOPIC_UPDATES,
                        currentTier = entitlements.currentCorpusUserTier(),
                    )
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
        private const val PAGE_SIZE = 30

        @JvmStatic
        fun newInstance(): TagRankFragment = TagRankFragment()
    }
}

private data class TagRankItem(val tag: CorpusTag) : FeedItem {
    override val feedKey: Any get() = tag.name
}
