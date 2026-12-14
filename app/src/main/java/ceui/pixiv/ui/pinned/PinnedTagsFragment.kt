package ceui.pixiv.ui.pinned

import android.graphics.Color
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.text.inSpans
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.databinding.CellItemPinnedTagBinding
import ceui.lisa.databinding.CellTopicUpdatesBannerBinding
import ceui.lisa.databinding.FragmentPinnedTabListBinding
import ceui.lisa.utils.Common
import ceui.lisa.utils.SearchTypeUtil
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.prime.CorpusTopicGate
import ceui.pixiv.ui.prime.CorpusTopicSupport
import ceui.pixiv.ui.prime.PersonalTopicSourceKind
import ceui.pixiv.ui.prime.TopicUpdatesBannerBinder
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.ui.user.binding_loadSquareMedia
import ceui.pixiv.utils.clearGlideOnRecycle
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.cardSurface
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * 「我置顶的内容」的「标签」Tab（[PinnedTabsFragment] 第 1 页）。
 *
 * 与宿主共享 [PinnedContentViewModel]，自动承接多语言关键词过滤、Tab 实时计数与跨 Tab 同步。
 */
@AndroidEntryPoint
class PinnedTagsFragment : Fragment(R.layout.fragment_pinned_tab_list) {

    @Inject lateinit var entitlements: PlanEntitlements

    @Inject lateinit var analytics: Analytics

    private val binding by viewBinding(FragmentPinnedTabListBinding::bind)
    private val viewModel: PinnedContentViewModel by viewModels({ requireParentFragment() })

    private var recyclerView: RecyclerView? = null
    private var adapter: PinnedTagsAdapter? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        recyclerView = binding.recyclerView

        val listAdapter = PinnedTagsAdapter(
            onClick = { item -> openSearchEntity(requireContext(), item.entity, lifecycleScope) },
            onLongClick = ::showItemMenu,
            onUnpin = ::onClickDeletePinnedTag,
            onOpenTopicUpdates = { tags ->
                val ctx = requireContext()
                val title = CorpusTopicSupport.titleFor(ctx, PersonalTopicSourceKind.PINNED)
                val summary = CorpusTopicSupport.formatTagSummary(ctx, tags)
                CorpusTopicGate.openUpdates(this, entitlements, analytics, tags, title, summary)
            },
        ).also { adapter = it }

        PinnedTabListHelper.setup(
            binding = binding,
            adapter = listAdapter,
            onRefresh = { viewModel.refreshAll(showSpinner = true) },
            onClearSearch = { viewModel.clearSearchQuery() },
        )

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.refreshing.collect { binding.refreshLayout.isRefreshing = it }
                }
                launch {
                    combine(
                        viewModel.filteredTags,
                        viewModel.searchQuery,
                        viewModel.hasLoaded,
                        viewModel.pinnedTopicTags,
                    ) { items, query, loaded, topicTags ->
                        PinnedTagsRenderState(items, query, loaded, topicTags)
                    }.collect { state ->
                        val rows = buildList {
                            if (CorpusTopicSupport.isAvailable() &&
                                state.query.isBlank() &&
                                state.items.isNotEmpty() &&
                                state.topicTags.isNotEmpty()
                            ) {
                                add(PinnedTagsRow.TopicUpdatesBanner(state.topicTags))
                            }
                            state.items.forEach { add(PinnedTagsRow.TagCard(it)) }
                        }
                        listAdapter.submitList(rows)
                        PinnedTabListHelper.renderEmptyState(
                            binding = binding,
                            hasLoaded = state.loaded,
                            isEmpty = state.items.isEmpty(),
                            query = state.query,
                            defaultEmptyRes = R.string.pinned_empty,
                        )
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        recyclerView?.adapter = null
        recyclerView = null
        adapter = null
        super.onDestroyView()
    }

    private fun showItemMenu(item: PinnedTagItemHolder) {
        val ctx = context ?: return
        val keyword = item.entity.keyword.orEmpty()
        val translated = item.tag.translated_name?.takeIf { it.isNotBlank() && it != keyword }
        val labels = mutableListOf(ctx.getString(R.string.v3_tag_menu_copy_original))
        val actions = mutableListOf<() -> Unit>({ Common.copy(ctx, keyword) })
        if (!item.isCombo && translated != null) {
            labels += ctx.getString(R.string.v3_tag_menu_copy_translation)
            actions += { Common.copy(ctx, translated) }
        }
        if (CorpusTopicSupport.isAvailable() &&
            item.entity.searchType == SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD
        ) {
            CorpusTopicSupport.extractSingleSearchTag(item.entity.keyword)?.let { tag ->
                labels += ctx.getString(R.string.corpus_topic_authors)
                actions += { CorpusTopicGate.openAuthors(this, entitlements, analytics, tag) }
                labels += ctx.getString(R.string.corpus_topic_updates)
                actions += {
                    CorpusTopicGate.openUpdates(
                        this,
                        entitlements,
                        analytics,
                        listOf(tag),
                        ctx.getString(R.string.corpus_topic_updates),
                        CorpusTopicSupport.formatTagSummary(ctx, listOf(tag)),
                    )
                }
            }
        }
        labels += ctx.getString(R.string.string_443)
        actions += { onClickDeletePinnedTag(item) }

        WitDialog.MenuDialogBuilder(ctx)
            .setTitle(item.displayName)
            .addItems(labels.toTypedArray()) { dialog, which ->
                dialog.dismiss()
                actions[which].invoke()
            }
            .show()
    }

    private fun onClickDeletePinnedTag(item: PinnedTagItemHolder) {
        val ctx = context ?: return
        val entity = item.entity
        val displayName = item.displayName
        WitDialog.MessageDialogBuilder(ctx)
            .setTitle(R.string.string_143)
            .setMessage(ctx.getString(R.string.unpin_tag_confirm_message, displayName))
            .addAction(R.string.string_142) { dialog, _ -> dialog.dismiss() }
            .addAction(0, R.string.string_443, WitDialogAction.ACTION_PROP_NEGATIVE) { dialog, _ ->
                viewModel.deletePinnedTag(entity)
                Common.showToast(R.string.unpin_tag_success)
                dialog.dismiss()
            }
            .show()
    }

    fun showClearAllDialog() {
        val ctx = context ?: return
        WitDialog.MessageDialogBuilder(ctx)
            .setTitle(R.string.string_143)
            .setMessage(R.string.clear_pinned_tags_msg)
            .addAction(R.string.string_142) { dialog, _ -> dialog.dismiss() }
            .addAction(0, R.string.string_141, WitDialogAction.ACTION_PROP_NEGATIVE) { dialog, _ ->
                viewModel.clearPinnedTags()
                Common.showToast(R.string.pinned_tags_cleared)
                dialog.dismiss()
            }
            .show()
    }

    private data class PinnedTagsRenderState(
        val items: List<PinnedTagItemHolder>,
        val query: String,
        val loaded: Boolean,
        val topicTags: List<String>,
    )

    private sealed class PinnedTagsRow {
        data class TopicUpdatesBanner(
            val tags: List<String>,
            val signature: String = tags.joinToString("\u001F"),
        ) : PinnedTagsRow()
        data class TagCard(val item: PinnedTagItemHolder) : PinnedTagsRow()
    }

    private class PinnedTagsAdapter(
        private val onClick: (PinnedTagItemHolder) -> Unit,
        private val onLongClick: (PinnedTagItemHolder) -> Unit,
        private val onUnpin: (PinnedTagItemHolder) -> Unit,
        private val onOpenTopicUpdates: (List<String>) -> Unit,
    ) : ListAdapter<PinnedTagsRow, RecyclerView.ViewHolder>(DIFF) {

        class BannerHolder(
            val binding: CellTopicUpdatesBannerBinding,
        ) : RecyclerView.ViewHolder(binding.root)

        class TagHolder(
            val binding: CellItemPinnedTagBinding,
            val accentColor: Int,
        ) : RecyclerView.ViewHolder(binding.root)

        override fun getItemViewType(position: Int): Int = when (getItem(position)) {
            is PinnedTagsRow.TopicUpdatesBanner -> TYPE_BANNER
            is PinnedTagsRow.TagCard -> TYPE_TAG
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            if (viewType == TYPE_BANNER) {
                return BannerHolder(CellTopicUpdatesBannerBinding.inflate(inflater, parent, false))
            }
            val binding = CellItemPinnedTagBinding.inflate(inflater, parent, false)
            val ctx = binding.root.context
            val accentColor = V3Palette.from(ctx).textAccent
            binding.root.background = ctx.cardSurface(22)
            binding.pinnedTagTitle.typeface = ctx.v3Font(600)
            binding.pinnedTagSubtitle.typeface = ctx.v3Font(400)
            binding.deletePin.background = ctx.ripple(null, shape(999f, Color.WHITE))
            val holder = TagHolder(binding, accentColor)
            binding.root.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                val row = if (pos != RecyclerView.NO_POSITION) getItem(pos) as? PinnedTagsRow.TagCard else null
                row?.let { onClick(it.item) }
            }
            binding.root.setOnLongClickListener {
                ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                val pos = holder.bindingAdapterPosition
                val row = if (pos != RecyclerView.NO_POSITION) getItem(pos) as? PinnedTagsRow.TagCard else null
                row?.let { onLongClick(it.item) }
                true
            }
            binding.deletePin.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                val row = if (pos != RecyclerView.NO_POSITION) getItem(pos) as? PinnedTagsRow.TagCard else null
                row?.let { onUnpin(it.item) }
            }
            return holder
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = getItem(position)) {
                is PinnedTagsRow.TopicUpdatesBanner -> {
                    val b = (holder as BannerHolder).binding
                    val ctx = b.root.context
                    val title = CorpusTopicSupport.titleFor(ctx, PersonalTopicSourceKind.PINNED)
                    val summary = CorpusTopicSupport.formatTagSummary(ctx, row.tags)
                    TopicUpdatesBannerBinder.bind(b, title, summary) {
                        onOpenTopicUpdates(row.tags)
                    }
                }

                is PinnedTagsRow.TagCard -> bindTagCard(holder as TagHolder, row.item)
            }
        }

        private fun bindTagCard(holder: TagHolder, item: PinnedTagItemHolder) {
            val b = holder.binding
            b.illustsPreview.isVisible = item.hasPreview
            b.illust1.binding_loadSquareMedia(item.illust0)
            b.illust2.binding_loadSquareMedia(item.illust1)
            b.illust3.binding_loadSquareMedia(item.illust2)

            val res = b.root.resources
            if (item.isCombo) {
                val accent = holder.accentColor
                b.pinnedTagTitle.maxLines = 2
                b.pinnedTagTitle.text = SpannableStringBuilder().apply {
                    item.terms.forEachIndexed { index, term ->
                        if (index > 0) {
                            append(" ")
                            inSpans(ForegroundColorSpan(accent)) { append("+") }
                            append(" ")
                        }
                        append(term)
                    }
                }
                b.pinnedTagSubtitle.text =
                    res.getQuantityString(R.plurals.pinned_tag_combo_count, item.terms.size, item.terms.size)
            } else {
                b.pinnedTagTitle.maxLines = 1
                b.pinnedTagTitle.text = item.tag.translated_name ?: item.tag.name
                b.pinnedTagSubtitle.text = item.tag.name
            }
            b.pinnedTagSubtitle.isVisible = item.showSubtitle
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            super.onViewRecycled(holder)
            if (holder is TagHolder) {
                holder.binding.illust1.clearGlideOnRecycle()
                holder.binding.illust2.clearGlideOnRecycle()
                holder.binding.illust3.clearGlideOnRecycle()
            }
        }

        private companion object {
            const val TYPE_BANNER = 0
            const val TYPE_TAG = 1

            val DIFF = object : DiffUtil.ItemCallback<PinnedTagsRow>() {
                override fun areItemsTheSame(oldItem: PinnedTagsRow, newItem: PinnedTagsRow): Boolean =
                    when {
                        oldItem is PinnedTagsRow.TopicUpdatesBanner && newItem is PinnedTagsRow.TopicUpdatesBanner -> true
                        oldItem is PinnedTagsRow.TagCard && newItem is PinnedTagsRow.TagCard ->
                            oldItem.item.entity.id == newItem.item.entity.id
                        else -> false
                    }

                override fun areContentsTheSame(oldItem: PinnedTagsRow, newItem: PinnedTagsRow): Boolean =
                    when {
                        oldItem is PinnedTagsRow.TopicUpdatesBanner && newItem is PinnedTagsRow.TopicUpdatesBanner ->
                            oldItem.signature == newItem.signature
                        oldItem is PinnedTagsRow.TagCard && newItem is PinnedTagsRow.TagCard ->
                            oldItem.item.entity.keyword == newItem.item.entity.keyword &&
                                oldItem.item.entity.previewIllustsJson == newItem.item.entity.previewIllustsJson &&
                                oldItem.item.entity.searchType == newItem.item.entity.searchType
                        else -> false
                    }
            }
        }
    }
}
