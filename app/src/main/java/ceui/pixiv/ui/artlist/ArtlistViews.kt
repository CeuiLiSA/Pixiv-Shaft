package ceui.pixiv.ui.artlist

import android.content.Context
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.utils.GlideUtil
import ceui.lisa.helper.IllustNovelFilter
import ceui.pixiv.api.model.Illust
import ceui.pixiv.ui.common.IllustMuteStore
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.SkeletonBlock
import ceui.pixiv.witstudio.theme.*
import com.bumptech.glide.Glide
import com.bumptech.glide.load.model.GlideUrl

internal class ArtlistViewBinding(private val view: ArtlistCardView) : ViewBinding {
    override fun getRoot() = view
}

/** Covers have no reveal overlay; keep masked works out of this image surface. */
internal fun artlistCoverUrl(cover: Illust?): String? = cover?.takeUnless {
    IllustMuteStore.isMuted(it.id) || IllustNovelFilter.shouldBlurAi(it)
}?.image_urls?.medium

/** Higher-resolution safe cover for wide spotlight banners, preserving the same masking guard. */
internal fun artlistSpotlightUrl(cover: Illust?): String? = cover?.takeUnless {
    IllustMuteStore.isMuted(it.id) || IllustNovelFilter.shouldBlurAi(it)
}?.let { it.image_urls?.large ?: it.image_urls?.medium }

/**
 * Stable Glide cache key across rotating signed download URLs for custom artlist covers.
 * Distinct model identity per transport URL prevents reviving an expired signature.
 */
internal class ArtlistCoverMediaUrl(
    cover: ArtlistCoverImage,
    preview: Boolean = true,
) : GlideUrl(if (preview) cover.previewUrl else cover.url) {
    private val mediaKey = if (preview && cover.previewUrl != cover.url) {
        "artlist-cover-v1:${cover.mediaId}:medium"
    } else {
        "artlist-cover-v1:${cover.mediaId}"
    }

    override fun getCacheKey(): String = mediaKey

    override fun equals(other: Any?): Boolean =
        other is ArtlistCoverMediaUrl && mediaKey == other.mediaKey && toStringUrl() == other.toStringUrl()

    override fun hashCode(): Int = 31 * mediaKey.hashCode() + toStringUrl().hashCode()
}

/** Prefer custom uploaded cover when present; otherwise fall back to the existing work cover logic. */
internal fun artlistCoverModel(item: Artlist): Any? {
    val custom = item.coverImage
    if (custom != null && custom.previewUrl.isNotBlank()) {
        return ArtlistCoverMediaUrl(custom, preview = true)
    }
    return artlistCoverUrl(item.cover)?.let(GlideUtil::getUrl)
}

/** Deduplication key for Glide cover models (distinguishes custom media IDs from Pixiv work URLs). */
internal fun artlistCoverKey(model: Any?): String? = when (model) {
    is ArtlistCoverMediaUrl -> "media:${model.cacheKey}"
    is GlideUrl -> model.toStringUrl()
    else -> model?.toString()
}

internal fun Context.artlistButton(title: CharSequence, primary: Boolean = false, action: () -> Unit): TextView {
    val palette = V3Palette.from(this)
    return label(title, 14f, 600, if (primary) palette.onPrimary else palette.textAccent).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(18), dp(12), dp(18), dp(12))
        background = if (primary) palette.pillPrimary() else palette.pillSecondary()
        lineHeightRatio(1.35f)
        isFocusable = true
        pressScale()
        setOnClickListener { action() }
    }
}

/** Cover and typography share V3 resources; only the content column is capped on tablets. */
internal class ArtlistCardView(context: Context, private val header: Boolean = false) : FrameLayout(context) {
    private val body = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(16))
        if (!header) background = context.cardSurface()
    }
    private val cover = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = shape(context.dpF(17f), context.color(R.color.v3_surface_2))
        clipToOutline = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val title = context.label("", if (header) 26f else 19f, 700, context.color(R.color.v3_text_1)).apply {
        lineHeightRatio(1.3f)
        if (!header) { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
    }
    private val ownerRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val owner = context.label("", 13f, 500, context.color(R.color.v3_text_2)).apply {
        lineHeightRatio(1.4f)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val ownerFollowPill = context.label("", 12f, 600, V3Palette.from(context).textAccent).apply {
        gravity = Gravity.CENTER
        minHeight = context.dp(48)
        minWidth = context.dp(68)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(context.dp(12), context.dp(4), context.dp(12), context.dp(4))
        isClickable = true
        isFocusable = true
        pressScale()
        isVisible = false
    }
    private val description = context.label("", 14f, 400, context.color(R.color.v3_text_2)).apply {
        lineHeightRatio(1.5f)
        if (!header) { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
    }
    private val counts = context.label("", 13f, 500, context.color(R.color.v3_text_2)).apply { lineHeightRatio(1.4f) }
    private val overlapBadge = context.label("", 12f, 600, V3Palette.from(context).textAccent).apply {
        setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
        background = shape(context.dpF(99f), V3Palette.from(context).alpha08)
        isVisible = false
    }
    private val status = context.label("", 14f, 600, V3Palette.from(context).textAccent)
    private val actions = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val empty = context.label("", 14f, 400, context.color(R.color.v3_text_2)).apply {
        gravity = Gravity.CENTER; lineHeightRatio(1.6f)
        setPadding(0, context.dp(32), 0, context.dp(32))
    }

    init {
        layoutParams = android.view.ViewGroup.LayoutParams(-1, -2)
        setPadding(context.dp(16), context.dp(6), context.dp(16), context.dp(6))
        addView(body, LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
        body.addView(cover, LinearLayout.LayoutParams(-1, context.dp(if (header) 180 else 150)))
        ownerRow.addView(owner, LinearLayout.LayoutParams(0, -2, 1f))
        ownerRow.addView(ownerFollowPill, LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(8) })
        listOf(title, ownerRow, description, counts, status, actions, empty).forEach { view ->
            body.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) })
        }
        val overlapIndex = body.indexOfChild(counts) + 1
        body.addView(overlapBadge, overlapIndex, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(8) })
        if (!header) { body.isClickable = true; body.isFocusable = true }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        body.layoutParams.width = minOf(available, context.dp(720))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun bind(
        item: Artlist,
        picker: Boolean = false,
        onOwnerClick: (() -> Unit)? = null,
        followingOwner: Boolean? = null,
        followBusy: Boolean = false,
        onFollowOwnerClick: (() -> Unit)? = null,
        onClick: (() -> Unit)? = null,
    ) {
        val palette = V3Palette.from(context)
        title.text = item.name
        val author = item.ownerName.ifBlank { context.getString(R.string.artlist_creator_uid, item.uid) }
        owner.text = context.getString(R.string.artlist_creator, author)
        if (onOwnerClick != null && header) {
            owner.setTextColor(palette.textAccent)
            owner.isClickable = true
            owner.isFocusable = true
            owner.minHeight = context.dp(48)
            owner.gravity = Gravity.CENTER_VERTICAL
            owner.setOnClickListener { onOwnerClick() }
        } else {
            owner.setTextColor(context.color(R.color.v3_text_2))
            owner.isClickable = false
            owner.isFocusable = false
            owner.minHeight = 0
            owner.setOnClickListener(null)
        }
        val showFollow = header && followingOwner != null && onFollowOwnerClick != null
        ownerFollowPill.isVisible = showFollow
        if (showFollow) {
            val isFollowing = followingOwner == true
            ownerFollowPill.isEnabled = !followBusy
            ownerFollowPill.alpha = if (followBusy) 0.55f else 1f
            val pillDrawable = if (isFollowing) {
                shape(context.dpF(999f), context.color(R.color.v3_surface_2), palette.cardHairline, context.hairlinePx())
            } else {
                shape(context.dpF(999f), palette.alpha15, palette.alpha30, context.hairlinePx())
            }
            ownerFollowPill.background = ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable(
                pillDrawable, 0, context.dp(9), 0, context.dp(9),
            )
            ownerFollowPill.setTextColor(if (isFollowing) context.color(R.color.v3_text_2) else palette.textAccent)
            ownerFollowPill.setText(
                if (isFollowing) R.string.community_followed_short else R.string.community_follow_curator,
            )
            ownerFollowPill.setOnClickListener { if (!followBusy) onFollowOwnerClick?.invoke() }
        }
        description.text = item.description
        description.isVisible = item.description.isNotBlank()
        counts.text = context.getString(R.string.artlist_counts, item.workCount, item.saveCount)
        overlapBadge.isVisible = item.overlapCount > 0 && !header && !picker
        if (overlapBadge.isVisible) {
            overlapBadge.text = context.getString(R.string.artlist_overlap_badge, item.overlapCount)
        }
        status.isVisible = picker
        status.setText(if (item.containsWork) R.string.artlist_added else R.string.artlist_add)
        body.setOnClickListener { onClick?.invoke() }
        Glide.with(this).load(artlistCoverModel(item)).centerCrop()
            .placeholder(ColorDrawable(context.color(R.color.v3_surface_2))).into(cover)
        actions.removeAllViews()
        empty.isVisible = false
    }

    fun action(title: CharSequence, primary: Boolean = false, callback: () -> Unit) {
        actions.addView(context.artlistButton(title, primary, callback), LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = context.dp(8)
        })
    }

    fun empty(text: CharSequence) { empty.text = text; empty.isVisible = true }
    fun recycle() { Glide.with(this).clear(cover) }
}

internal class ArtlistRelatedBinding(private val view: ArtlistRelatedView) : ViewBinding {
    override fun getRoot(): ArtlistRelatedView = view

    companion object {
        fun inflate(
            @Suppress("UNUSED_PARAMETER") inflater: LayoutInflater,
            parent: ViewGroup,
            @Suppress("UNUSED_PARAMETER") attachToParent: Boolean,
        ): ArtlistRelatedBinding = ArtlistRelatedBinding(ArtlistRelatedView(parent.context))
    }
}

internal class ArtlistRelatedView(context: Context) : FrameLayout(context) {
    private var renderedItems: List<Artlist>? = null
    private val body = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, context.dp(18), 0, context.dp(10))
    }
    private val headerHost = FrameLayout(context)
    private val carousel = RecyclerView(context).apply {
        clipToPadding = false
        isNestedScrollingEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        itemAnimator = null
        setPadding(context.dp(16), context.dp(4), context.dp(16), context.dp(20))
        layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
        addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                if (parent.getChildAdapterPosition(view) < state.itemCount - 1) outRect.right = context.dp(10)
            }
        })
    }

    init {
        layoutParams = ViewGroup.LayoutParams(-1, -2)
        headerHost.addView(
            context.artlistSectionHeader(context.getString(R.string.artlist_related_title)),
            LayoutParams(-1, -2),
        )
        body.addView(
            headerHost,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(context.dp(16), 0, context.dp(16), context.dp(8))
            },
        )
        body.addView(ArtlistHorizontalScrollGuard(context, carousel), LinearLayout.LayoutParams(-1, -2))
        addView(body, LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = MeasureSpec.getSize(widthMeasureSpec)
        val capped = minOf(available, context.dp(720))
        if (body.layoutParams.width != capped) {
            body.layoutParams.width = capped
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun bind(lists: List<Artlist>) {
        if (renderedItems == lists) return
        renderedItems = lists
        carousel.adapter = RelatedAdapter(lists)
    }

    private class RelatedAdapter(private val items: List<Artlist>) : RecyclerView.Adapter<RelatedAdapter.Holder>() {
        class Holder(val card: RelatedCard) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder = Holder(RelatedCard(parent.context))
        override fun getItemCount(): Int = items.size
        override fun onBindViewHolder(holder: Holder, position: Int) = holder.card.bind(items[position])
        override fun onViewRecycled(holder: Holder) = holder.card.recycle()
    }

    private class RelatedCard(context: Context) : LinearLayout(context) {
        private val palette = V3Palette.from(context)
        private val cover = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = shape(context.dpF(14f), context.color(R.color.v3_surface_2))
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val badge = context.label("", 11f, 600, palette.textAccent).apply {
            setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
            background = shape(context.dpF(99f), palette.alpha10)
            maxLines = 1
        }
        private val name = context.label("", 14f, 600, context.color(R.color.v3_text_1)).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val meta = context.label("", 12f, 500, context.color(R.color.v3_text_2)).apply {
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        init {
            orientation = VERTICAL
            layoutParams = RecyclerView.LayoutParams(context.dp(216), -2)
            setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(12))
            background = context.cardSurface(20)
            isClickable = true
            isFocusable = true
            pressScale()

            addView(cover, LayoutParams(-1, context.dp(108)))
            addView(badge, LayoutParams(-2, -2).apply { topMargin = context.dp(8) })
            addView(name, LayoutParams(-1, -2).apply { topMargin = context.dp(6) })
            addView(meta, LayoutParams(-1, -2).apply { topMargin = context.dp(3) })
        }

        fun bind(item: Artlist) {
            badge.isVisible = item.overlapCount > 0
            if (badge.isVisible) {
                badge.text = context.getString(R.string.artlist_overlap_badge, item.overlapCount)
            }
            name.text = item.name
            val author = item.ownerName.ifBlank { context.getString(R.string.artlist_creator_uid, item.uid) }
            meta.text = "$author · ${context.getString(R.string.artlist_counts, item.workCount, item.saveCount)}"
            Glide.with(this).load(artlistCoverModel(item)).centerCrop()
                .placeholder(ColorDrawable(context.color(R.color.v3_surface_2))).into(cover)
            setOnClickListener { ArtlistNavigation.open(context, item.id) }
        }

        fun recycle() {
            Glide.with(this).clear(cover)
        }
    }
}

internal class ArtlistDetailEmptyBinding(
    private val view: ArtlistDetailEmptyView,
) : ViewBinding {
    override fun getRoot(): ArtlistDetailEmptyView = view
}

internal class ArtlistDetailEmptyView(context: Context) : FrameLayout(context) {
    private val body = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(context.dp(24), context.dp(36), context.dp(24), context.dp(44))
    }
    private val iconTile = context.iconTile(R.drawable.ic_collections_black_24dp, size = 56)
    private val message = context.label("", 14f, 400, context.color(R.color.v3_text_2)).apply {
        gravity = Gravity.CENTER
        lineHeightRatio(1.6f)
    }
    private val resetBtn = context.artlistButton(context.getString(R.string.artlist_detail_filter_reset), primary = false) {
        onReset?.invoke()
    }.apply { isVisible = false }
    private var onReset: (() -> Unit)? = null

    init {
        layoutParams = ViewGroup.LayoutParams(-1, -2)
        body.addView(iconTile, LinearLayout.LayoutParams(context.dp(56), context.dp(56)))
        body.addView(message, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(14) })
        body.addView(resetBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(14) })
        addView(body, LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = MeasureSpec.getSize(widthMeasureSpec)
        val capped = minOf(available, context.dp(720))
        if (body.layoutParams.width != capped) {
            body.layoutParams.width = capped
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun bind(text: CharSequence, canResetFilter: Boolean, onResetFilter: () -> Unit) {
        message.text = text
        resetBtn.isVisible = canResetFilter
        onReset = onResetFilter
    }
}

internal class ArtlistDetailSkeletonView(context: Context) : FeedSkeletonView(context) {
    override fun buildBlocks(w: Float, h: Float, out: MutableList<SkeletonBlock>) {
        val colWidth = minOf(w - 32 * density, 688 * density)
        if (colWidth <= 0) return
        val left = (w - colWidth) / 2f
        val topBase = 92 * density

        // Hero cover + title + metrics skeleton
        val coverSize = 96 * density
        out.add(block(left, topBase, coverSize, coverSize, 20 * density))
        val textLeft = left + coverSize + 14 * density
        val textW = (colWidth - coverSize - 14 * density).coerceAtLeast(80 * density)
        out.add(block(textLeft, topBase + 6 * density, textW * 0.85f, 22 * density, 6 * density))
        out.add(block(textLeft, topBase + 36 * density, textW * 0.48f, 18 * density, 9 * density))
        out.add(block(textLeft, topBase + 66 * density, textW * 0.70f, 16 * density, 6 * density))

        // Curator strip skeleton
        val curatorTop = topBase + coverSize + 16 * density
        out.add(block(left, curatorTop, colWidth, 54 * density, 18 * density))

        // Tab bar + chips skeleton
        val tabTop = curatorTop + 82 * density
        out.add(block(left, tabTop, 72 * density, 22 * density, 8 * density))
        out.add(block(left + 88 * density, tabTop, 56 * density, 22 * density, 8 * density))
        val chipTop = tabTop + 42 * density
        out.add(block(left, chipTop, 92 * density, 30 * density, 15 * density))
        out.add(block(left + 102 * density, chipTop, 78 * density, 30 * density, 15 * density))
        out.add(block(left + 190 * density, chipTop, 104 * density, 30 * density, 15 * density))

        // Two-column work tiles skeleton
        val gridTop = chipTop + 50 * density
        val gap = 8 * density
        val tileW = (w - 24 * density) / 2f
        var yLeft = gridTop
        var yRight = gridTop
        val heights = floatArrayOf(210f, 168f, 185f, 224f)
        var idx = 0
        while (minOf(yLeft, yRight) < h && idx < 8) {
            val th = heights[idx % heights.size] * density
            if (yLeft <= yRight) {
                out.add(block(8 * density, yLeft, tileW, th, 14 * density))
                yLeft += th + gap
            } else {
                out.add(block(16 * density + tileW, yRight, tileW, th, 14 * density))
                yRight += th + gap
            }
            idx++
        }
    }
}

internal class ArtlistSkeleton(context: Context) : FeedSkeletonView(context) {
    override fun buildBlocks(w: Float, h: Float, out: MutableList<SkeletonBlock>) {
        val width = minOf(w - 64 * density, 688 * density)
        if (width <= 0) return
        val left = (w - width) / 2
        var top = 22 * density
        while (top < h) {
            out.add(block(left, top, width, 150 * density, 17 * density))
            out.add(block(left, top + 164 * density, width * .65f, 20 * density, 4 * density))
            out.add(block(left, top + 196 * density, width * .45f, 13 * density, 4 * density))
            out.add(block(left, top + 224 * density, width * .8f, 14 * density, 4 * density))
            top += 284 * density
        }
    }
}
