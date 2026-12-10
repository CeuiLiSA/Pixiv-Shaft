package ceui.pixiv.ui.prime

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.core.view.updatePaddingRelative
import androidx.core.widget.TextViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.activities.UActivity
import ceui.lisa.databinding.CellTopicAuthorMiniBinding
import ceui.lisa.databinding.CellTopicUpdatesBannerBinding
import ceui.lisa.databinding.ItemCorpusTopicAuthorsStripBinding
import ceui.lisa.databinding.ItemCorpusTopicTagsHeaderBinding
import ceui.lisa.utils.GlideUtil
import ceui.lisa.utils.Params
import ceui.lisa.view.HorizontalSpaceDecoration
import ceui.pixiv.api.model.UserPreview
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.RequestManager
import java.text.NumberFormat

/**
 * 列表顶部的 V3「题材作者」内联横条条目。
 *
 * [wrapInCard] 为 false 时无界贴边（用于插画瀑布流顶部，和首页榜单头同口径）；
 * 为 true 时套 22dp cardSurface（用于搜索用户页顶部，对齐下方 720dp 用户卡列）。
 */
data class TopicAuthorsStripItem(
    val tag: String,
    val authors: List<UserPreview>,
    val showTagInHeader: Boolean = false,
    val wrapInCard: Boolean = false,
    override val hidden: Boolean = false,
    val allAuthors: List<UserPreview> = authors,
) : FeedItem {
    override val feedKey: Any get() = "topic_authors_strip:$tag"
}

/**
 * 「精选更新」顶部横滑标签条目：列出本次聚合的标签，点击去搜该标签、长按弹出统一标签菜单（含「题材作者」）。
 */
data class TopicTagsHeaderItem(
    val tags: List<String>,
) : FeedItem {
    override val feedKey: Any get() = "topic_tags_header"
}

internal fun topicAuthorsStripRenderer(
    glide: RequestManager,
    onSeeAll: ((String) -> Unit)? = null,
) = feedRenderer<TopicAuthorsStripItem, ItemCorpusTopicAuthorsStripBinding>(
    inflate = ItemCorpusTopicAuthorsStripBinding::inflate,
    fullSpan = true,
    create = { cell ->
        val b = cell.binding
        val ctx = b.root.context
        val palette = V3Palette.from(ctx)
        b.stripTitle.typeface = ctx.v3Font(600)
        b.stripCount.typeface = ctx.v3Font(600)
        b.stripCount.fontFeatureSettings = "tnum"
        b.stripCount.setTextColor(palette.textAccent)
        b.stripCount.background = palette.tagCountBg(999f)

        b.stripSeeAll.typeface = ctx.v3Font(600)
        b.stripSeeAll.setTextColor(palette.textAccent)
        TextViewCompat.setCompoundDrawableTintList(
            b.stripSeeAll,
            ColorStateList.valueOf(palette.textAccent),
        )
        b.stripSeeAll.background = ctx.ripple(null, shape(999f, Color.WHITE))
        b.stripSeeAll.pressScale()
        b.stripSeeAll.setOnClickListener {
            val tag = cell.itemOrNull?.tag ?: return@setOnClickListener
            if (onSeeAll != null) {
                onSeeAll(tag)
            } else {
                CorpusTopicGate.openAuthorsFromContext(b.root.context, tag)
            }
        }

        val adapter = TopicAuthorMiniAdapter(glide, palette)
        b.stripList.apply {
            layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
            this.adapter = adapter
            itemAnimator = null
            setItemViewCacheSize(0)
            addItemDecoration(HorizontalSpaceDecoration(ctx.dp(4)))
        }
    },
    recycle = { cell ->
        val rv = cell.binding.stripList
        for (i in 0 until rv.childCount) {
            val vh = rv.getChildViewHolder(rv.getChildAt(i)) as? TopicAuthorMiniAdapter.Holder
            vh?.binding?.authorAvatar?.let { glide.clear(it) }
        }
        rv.recycledViewPool.clear()
    },
) { cell ->
    val b = cell.binding
    val item = cell.item
    val ctx = b.root.context
    val palette = V3Palette.from(ctx)

    if (item.wrapInCard) {
        val fill = ColorUtils.compositeColors(palette.alpha08, palette.cardFill)
        b.stripRoot.background = shape(
            radiusPx = ctx.dpF(22f),
            fill = fill,
            stroke = palette.cardHairline,
            strokePx = ctx.hairlinePx(),
        )
        b.stripRoot.updatePaddingRelative(top = ctx.dp(6), bottom = ctx.dp(10))
        b.stripHeader.updatePaddingRelative(start = ctx.dp(16), end = ctx.dp(8))
        b.stripList.updatePaddingRelative(start = ctx.dp(12), end = ctx.dp(12))
    } else {
        b.stripRoot.background = null
        b.stripRoot.updatePaddingRelative(top = ctx.dp(4), bottom = ctx.dp(6))
        b.stripHeader.updatePaddingRelative(start = ctx.dp(12), end = ctx.dp(4))
        b.stripList.updatePaddingRelative(start = ctx.dp(8), end = ctx.dp(8))
    }

    b.stripTitle.text = if (item.showTagInHeader) {
        ctx.getString(R.string.corpus_topic_authors_for_tag, item.tag)
    } else {
        ctx.getString(R.string.corpus_topic_authors)
    }
    b.stripCount.isVisible = item.authors.isNotEmpty()
    b.stripCount.text = NumberFormat.getIntegerInstance().format(item.authors.size)

    val adapter = b.stripList.adapter as? TopicAuthorMiniAdapter
    val tagChanged = b.stripList.tag != item.tag
    b.stripList.tag = item.tag
    adapter?.submitList(item.authors) {
        if (tagChanged) {
            b.stripList.scrollToPosition(0)
        }
    }
}

internal fun topicTagsHeaderRenderer() = feedRenderer<TopicTagsHeaderItem, ItemCorpusTopicTagsHeaderBinding>(
    inflate = ItemCorpusTopicTagsHeaderBinding::inflate,
    fullSpan = true,
    create = { cell ->
        cell.binding.topicTagsFlow.showHashPrefix = true
        cell.binding.topicTagsFlow.showTranslation = false
    },
) { cell ->
    cell.binding.topicTagsFlow.setTagNames(cell.item.tags)
}

/**
 * 复用 V3 精选更新入口卡绑定器（用于「我置顶的内容 → 标签」首卡与「搜索首页」）。
 */
object TopicUpdatesBannerBinder {

    @JvmStatic
    fun bind(
        binding: CellTopicUpdatesBannerBinding,
        title: CharSequence,
        subtitle: CharSequence,
        onClick: View.OnClickListener,
    ) {
        val ctx = binding.root.context
        val palette = V3Palette.from(ctx)
        val fill = ColorUtils.compositeColors(palette.alpha08, palette.cardFill)
        val cardRadius = ctx.dpF(22f)
        binding.bannerRoot.background = ctx.ripple(
            shape(cardRadius, fill, palette.cardHairline, ctx.hairlinePx()),
            shape(cardRadius, Color.WHITE),
        )
        binding.bannerRoot.pressScale()

        val r = ctx.dpF(17f)
        val cut = ctx.dpF(7f)
        binding.bannerIconTile.background = GradientDrawable().apply {
            cornerRadii = floatArrayOf(r, r, r, r, r, r, cut, cut)
            setColor(palette.alpha20)
        }
        binding.bannerIcon.imageTintList = ColorStateList.valueOf(palette.textAccent)
        binding.bannerChevron.imageTintList = ColorStateList.valueOf(palette.textAccent)

        binding.bannerTitle.typeface = ctx.v3Font(600)
        binding.bannerTitle.text = title
        binding.bannerSubtitle.typeface = ctx.v3Font(400)
        binding.bannerSubtitle.text = subtitle
        binding.bannerSubtitle.isVisible = subtitle.isNotBlank()

        binding.bannerRoot.setOnClickListener(onClick)
    }
}

private class TopicAuthorMiniAdapter(
    private val glide: RequestManager,
    private val palette: V3Palette,
) : ListAdapter<UserPreview, TopicAuthorMiniAdapter.Holder>(DIFF) {

    class Holder(val binding: CellTopicAuthorMiniBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = CellTopicAuthorMiniBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        val ctx = binding.root.context
        binding.root.background = ctx.ripple(null, shape(ctx.dpF(14f), Color.WHITE))
        binding.root.pressScale()
        binding.authorAvatar.strokeColor = ColorStateList.valueOf(palette.alpha50)
        binding.authorName.typeface = ctx.v3Font(500)
        val holder = Holder(binding)
        binding.root.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
            val uid = getItem(pos).user?.id?.takeIf { it > 0L } ?: return@setOnClickListener
            ctx.startActivity(Intent(ctx, UActivity::class.java).putExtra(Params.USER_ID, uid))
        }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val user = getItem(position).user
        val b = holder.binding
        b.authorName.text = user?.name.orEmpty()
        glide.load(GlideUtil.getUrl(user?.profile_image_urls?.medium))
            .placeholder(R.color.v3_surface_2)
            .error(R.drawable.no_profile)
            .into(b.authorAvatar)
    }

    override fun onViewRecycled(holder: Holder) {
        super.onViewRecycled(holder)
        glide.clear(holder.binding.authorAvatar)
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<UserPreview>() {
            override fun areItemsTheSame(oldItem: UserPreview, newItem: UserPreview): Boolean =
                oldItem.user?.id == newItem.user?.id

            override fun areContentsTheSame(oldItem: UserPreview, newItem: UserPreview): Boolean =
                oldItem.user == newItem.user
        }
    }
}
