package ceui.pixiv.ui.pivision

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.method.LinkMovementMethod
import android.text.style.URLSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.text.HtmlCompat
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.databinding.ItemPivisionActionLinkBinding
import ceui.lisa.databinding.ItemPivisionArtworkCardBinding
import ceui.lisa.databinding.ItemPivisionBodySkeletonBinding
import ceui.lisa.databinding.ItemPivisionEmbeddedArticleBinding
import ceui.lisa.databinding.ItemPivisionFooterWebBinding
import ceui.lisa.databinding.ItemPivisionHeadingBinding
import ceui.lisa.databinding.ItemPivisionHeroBinding
import ceui.lisa.databinding.ItemPivisionImageBinding
import ceui.lisa.databinding.ItemPivisionParagraphBinding
import ceui.lisa.databinding.ItemPivisionQuoteBinding
import ceui.lisa.databinding.ItemPivisionRelatedCardBinding
import ceui.lisa.databinding.ItemPivisionRelatedSectionBinding
import ceui.lisa.databinding.ItemPivisionTagsBinding
import ceui.lisa.utils.GlideUtil
import ceui.lisa.view.HorizontalSpaceDecoration
import ceui.loxia.Tag
import ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable
import ceui.pixiv.utils.clearGlideOnRecycle
import ceui.pixiv.utils.playToggleHaptic
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.Glide

internal sealed class PivisionRow {
    abstract val stableId: String

    data class Hero(
        val coverUrl: String?,
        val categoryLabel: String?,
        val categorySlug: String?,
        val publishDate: String?,
        val title: String,
        val metrics: List<PivisionBentoMetric>,
        val leadHtml: String?,
        val leadPlain: String?,
        val leadTranslation: PivisionLeadTranslationState,
        val showInteractiveNotice: Boolean,
    ) : PivisionRow() {
        override val stableId: String = "hero"
    }

    data object BodySkeleton : PivisionRow() {
        override val stableId: String = "body_skeleton"
    }

    data class ArtworkCard(
        val block: PivisionBlock.Artwork,
        val isBookmarked: Boolean,
        val isBookmarking: Boolean,
    ) : PivisionRow() {
        override val stableId: String = "artwork_${block.ordinalIndex}_${block.illustId}"
    }

    data class Heading(
        val index: Int,
        val block: PivisionBlock.Heading,
    ) : PivisionRow() {
        override val stableId: String = "heading_$index"
    }

    data class Paragraph(
        val index: Int,
        val block: PivisionBlock.Paragraph,
    ) : PivisionRow() {
        override val stableId: String = "paragraph_$index"
    }

    data class Quote(
        val index: Int,
        val block: PivisionBlock.Quote,
    ) : PivisionRow() {
        override val stableId: String = "quote_$index"
    }

    data class EditorialImage(
        val index: Int,
        val block: PivisionBlock.EditorialImage,
    ) : PivisionRow() {
        override val stableId: String = "image_${index}_${block.imageUrl}"
    }

    data class EmbeddedArticle(
        val index: Int,
        val block: PivisionBlock.EmbeddedArticle,
    ) : PivisionRow() {
        override val stableId: String = "embedded_${index}_${block.url}"
    }

    data class ActionLink(
        val index: Int,
        val block: PivisionBlock.ActionLink,
    ) : PivisionRow() {
        override val stableId: String = "link_${index}_${block.url}"
    }

    data class Tags(
        val tags: List<PivisionTag>,
    ) : PivisionRow() {
        override val stableId: String = "tags"
    }

    data class RelatedSection(
        val index: Int,
        val section: PivisionRelatedSection,
    ) : PivisionRow() {
        override val stableId: String = "related_$index"
    }

    data object FooterWeb : PivisionRow() {
        override val stableId: String = "footer_web"
    }
}

internal interface PivisionArticleCallbacks {
    fun onCoverClick(imageUrl: String)
    fun onArtworkClick(artwork: PivisionBlock.Artwork)
    fun onArtistClick(artistId: Long)
    fun onBookmarkClick(artwork: PivisionBlock.Artwork, anchor: View)
    fun onEditorialImageClick(image: PivisionBlock.EditorialImage)
    fun onEmbeddedArticleClick(article: PivisionBlock.EmbeddedArticle)
    fun onRelatedArticleClick(article: PivisionRelatedArticle)
    fun onActionLinkClick(link: PivisionBlock.ActionLink)
    fun onInlineUrlClick(url: String)
    fun onLeadTranslateClick(plainText: String)
    fun onOpenWebFallbackClick()
}

internal class PivisionArticleAdapter(
    private val palette: V3Palette,
    private val callbacks: PivisionArticleCallbacks,
) : ListAdapter<PivisionRow, RecyclerView.ViewHolder>(DIFF) {

    private var horizontalSidePaddingPx: Int = 0
    private var leadExpanded: Boolean = false

    fun updateColumnSidePadding(paddingPx: Int) {
        if (paddingPx <= 0 || paddingPx == horizontalSidePaddingPx) return
        horizontalSidePaddingPx = paddingPx
        notifyItemRangeChanged(0, itemCount, PAYLOAD_COLUMN_PADDING)
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is PivisionRow.Hero -> TYPE_HERO
        is PivisionRow.BodySkeleton -> TYPE_BODY_SKELETON
        is PivisionRow.ArtworkCard -> TYPE_ARTWORK
        is PivisionRow.Heading -> TYPE_HEADING
        is PivisionRow.Paragraph -> TYPE_PARAGRAPH
        is PivisionRow.Quote -> TYPE_QUOTE
        is PivisionRow.EditorialImage -> TYPE_IMAGE
        is PivisionRow.EmbeddedArticle -> TYPE_EMBEDDED
        is PivisionRow.ActionLink -> TYPE_ACTION_LINK
        is PivisionRow.Tags -> TYPE_TAGS
        is PivisionRow.RelatedSection -> TYPE_RELATED
        is PivisionRow.FooterWeb -> TYPE_FOOTER_WEB
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_HERO -> HeroVH(ItemPivisionHeroBinding.inflate(inflater, parent, false))
            TYPE_BODY_SKELETON -> BodySkeletonVH(ItemPivisionBodySkeletonBinding.inflate(inflater, parent, false))
            TYPE_ARTWORK -> ArtworkVH(ItemPivisionArtworkCardBinding.inflate(inflater, parent, false))
            TYPE_HEADING -> HeadingVH(ItemPivisionHeadingBinding.inflate(inflater, parent, false))
            TYPE_PARAGRAPH -> ParagraphVH(ItemPivisionParagraphBinding.inflate(inflater, parent, false))
            TYPE_QUOTE -> QuoteVH(ItemPivisionQuoteBinding.inflate(inflater, parent, false))
            TYPE_IMAGE -> ImageVH(ItemPivisionImageBinding.inflate(inflater, parent, false))
            TYPE_EMBEDDED -> EmbeddedArticleVH(ItemPivisionEmbeddedArticleBinding.inflate(inflater, parent, false))
            TYPE_ACTION_LINK -> ActionLinkVH(ItemPivisionActionLinkBinding.inflate(inflater, parent, false))
            TYPE_TAGS -> TagsVH(ItemPivisionTagsBinding.inflate(inflater, parent, false))
            TYPE_RELATED -> RelatedSectionVH(ItemPivisionRelatedSectionBinding.inflate(inflater, parent, false))
            TYPE_FOOTER_WEB -> FooterWebVH(ItemPivisionFooterWebBinding.inflate(inflater, parent, false))
            else -> error("Unknown PivisionRow viewType=$viewType")
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        bindHolder(holder, getItem(position), emptyList())
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>,
    ) {
        bindHolder(holder, getItem(position), payloads)
    }

    private fun bindHolder(holder: RecyclerView.ViewHolder, row: PivisionRow, payloads: List<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_COLUMN_PADDING }) {
            applyColumnPaddingToHolder(holder)
            return
        }
        when (holder) {
            is HeroVH -> holder.bind(row as PivisionRow.Hero, payloads)
            is BodySkeletonVH -> Unit
            is ArtworkVH -> holder.bind(row as PivisionRow.ArtworkCard, payloads)
            is HeadingVH -> holder.bind(row as PivisionRow.Heading)
            is ParagraphVH -> holder.bind(row as PivisionRow.Paragraph)
            is QuoteVH -> holder.bind(row as PivisionRow.Quote)
            is ImageVH -> holder.bind(row as PivisionRow.EditorialImage)
            is EmbeddedArticleVH -> holder.bind(row as PivisionRow.EmbeddedArticle)
            is ActionLinkVH -> holder.bind(row as PivisionRow.ActionLink)
            is TagsVH -> holder.bind(row as PivisionRow.Tags)
            is RelatedSectionVH -> holder.bind(row as PivisionRow.RelatedSection)
            is FooterWebVH -> holder.bind()
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        when (holder) {
            is HeroVH -> {
                holder.clearPendingPreDraw()
                holder.binding.bannerImage.clearGlideOnRecycle()
            }
            is ArtworkVH -> {
                holder.binding.artworkImage.clearGlideOnRecycle()
                holder.binding.artistAvatar.clearGlideOnRecycle()
            }
            is QuoteVH -> holder.binding.speakerAvatar.clearGlideOnRecycle()
            is ImageVH -> holder.binding.editorialImage.clearGlideOnRecycle()
            is EmbeddedArticleVH -> holder.binding.thumb.clearGlideOnRecycle()
            is RelatedSectionVH -> holder.recycle()
        }
    }

    private fun effectiveSidePadding(context: Context): Int =
        if (horizontalSidePaddingPx > 0) horizontalSidePaddingPx else context.dp(18)

    private fun applyColumnPaddingToHolder(holder: RecyclerView.ViewHolder) {
        val side = effectiveSidePadding(holder.itemView.context)
        when (holder) {
            is HeroVH -> holder.binding.editorialHeaderColumn.updatePadding(left = side, right = side)
            is ArtworkVH -> holder.binding.columnWrap.updatePadding(left = side, right = side)
            is HeadingVH -> holder.binding.columnWrap.updatePadding(left = side, right = side)
            is ParagraphVH -> holder.binding.columnWrap.updatePadding(left = side, right = side)
            is QuoteVH -> holder.binding.columnWrap.updatePadding(left = side, right = side)
            is ImageVH -> holder.binding.columnWrap.updatePadding(left = side, right = side)
            is EmbeddedArticleVH -> holder.binding.columnWrap.updatePadding(left = side, right = side)
            is ActionLinkVH -> holder.binding.columnWrap.updatePadding(left = side, right = side)
            is TagsVH -> holder.binding.columnWrap.updatePadding(left = side, right = side)
            is RelatedSectionVH -> {
                holder.binding.headerWrap.updatePadding(left = side, right = side)
                holder.binding.relatedCarousel.updatePadding(left = side, right = side)
            }
            is FooterWebVH -> holder.binding.columnWrap.updatePadding(left = side, right = side)
        }
    }

    // ── ViewHolders ──────────────────────────────────────────────────────

    private inner class BodySkeletonVH(
        val binding: ItemPivisionBodySkeletonBinding,
    ) : RecyclerView.ViewHolder(binding.root)

    private inner class HeroVH(
        val binding: ItemPivisionHeroBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        private var lastCoverUrl: String? = null
        private var currentLeadPlain: String? = null
        private var currentLeadHtml: String? = null

        init {
            val ctx = binding.root.context
            val stroke = ctx.hairlinePx()
            val bgColor = ctx.color(R.color.v3_bg)

            binding.bannerPlaceholder.background = palette.bannerPlaceholder()
            binding.bannerBrandBadge.background = PivisionArticleV3Helper.pillDrawable(
                ctx.dpF(999f),
                0x7212111A,
                0x3DFFFFFF,
                stroke,
            )
            binding.editorialSheet.background = PivisionArticleV3Helper.floatingSheetBackground(ctx, palette, bgColor)
            binding.metricsBento.background = palette.settingsCardBg(ctx.dpF(20f), stroke)
            binding.leadAccentRail.background = PivisionArticleV3Helper.sectionAccentBar(ctx, palette)
            binding.leadText.movementMethod = LinkMovementMethod.getInstance()

            styleMicroPill(binding.leadToggle, active = false)
            styleMicroPill(binding.leadTranslate, active = false)
            binding.leadToggle.pressScale(0.96f)
            binding.leadTranslate.pressScale(0.96f)
            val translateIcon = ContextCompat.getDrawable(ctx, R.drawable.ic_baseline_translate_24)?.mutate()?.apply {
                setBounds(0, 0, ctx.dp(14), ctx.dp(14))
                setTint(ctx.color(R.color.v3_text_2))
            }
            binding.leadTranslate.setCompoundDrawablesRelative(translateIcon, null, null, null)
            binding.leadTranslate.compoundDrawablePadding = ctx.dp(5)

            binding.unsupportedNotice.background = ctx.ripple(
                PivisionArticleV3Helper.pillDrawable(
                    ctx.dpF(16f),
                    palette.alpha15,
                    palette.alpha30,
                    stroke,
                ),
                shape(ctx.dpF(16f), Color.WHITE),
            )
            binding.unsupportedNoticeText.setTextColor(palette.textAccent)
            binding.unsupportedNoticeChevron.imageTintList = ColorStateList.valueOf(palette.textAccent)
            binding.unsupportedNotice.pressScale(0.98f)
            binding.unsupportedNotice.setOnClickListener { callbacks.onOpenWebFallbackClick() }

            binding.leadToggle.setOnClickListener {
                leadExpanded = !leadExpanded
                applyLeadCollapseState(binding.leadText.tag as? CharSequence)
            }
            binding.leadTranslate.setOnClickListener {
                val plain = currentLeadPlain.orEmpty()
                if (plain.isNotEmpty()) callbacks.onLeadTranslateClick(plain)
            }
        }

        fun bind(row: PivisionRow.Hero, payloads: List<Any>) {
            val ctx = binding.root.context
            val side = effectiveSidePadding(ctx)
            binding.editorialHeaderColumn.updatePadding(left = side, right = side)

            if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_LEAD_TRANSLATION }) {
                renderLead(row)
                return
            }

            // Cover curtain (only re-trigger Glide if URL changed, avoiding flicker on preview -> loaded)
            val coverUrl = row.coverUrl?.takeIf { it.isNotBlank() }
            if (coverUrl != lastCoverUrl) {
                lastCoverUrl = coverUrl
                if (coverUrl != null) {
                    binding.bannerImage.isVisible = true
                    Glide.with(binding.bannerImage)
                        .load(GlideUtil.getUrl(coverUrl))
                        .into(binding.bannerImage)
                    binding.bannerStage.setOnClickListener { callbacks.onCoverClick(coverUrl) }
                } else {
                    binding.bannerImage.clearGlideOnRecycle()
                    binding.bannerImage.isVisible = false
                    binding.bannerStage.setOnClickListener(null)
                }
            }

            // Category semantic pill (WCAG AA >= 4.5:1)
            val catLabel = row.categoryLabel?.takeIf { it.isNotBlank() }
            binding.categoryPill.isVisible = catLabel != null
            if (catLabel != null) {
                val pillColors = PivisionArticleV3Helper.categoryPillPalette(row.categorySlug, palette.isDark)
                binding.categoryPill.text = catLabel
                binding.categoryPill.setTextColor(pillColors.text)
                binding.categoryPill.background = PivisionArticleV3Helper.pillDrawable(
                    ctx.dpF(999f),
                    pillColors.fill,
                    pillColors.stroke,
                    ctx.hairlinePx(),
                )
            }

            val dateText = PivisionArticleV3Helper.formatDisplayDate(row.publishDate)
            binding.publishDate.isVisible = dateText.isNotEmpty()
            binding.publishDate.text = dateText

            binding.articleTitle.text = PivisionArticleV3Helper.formatDisplayTitle(row.title)

            // 3-cell Symmetric Editorial Bento strip
            renderBentoStrip(row.metrics)

            // Editorial Lead + Translate
            renderLead(row)

            binding.unsupportedNotice.isVisible = row.showInteractiveNotice
        }

        private fun renderBentoStrip(metrics: List<PivisionBentoMetric>) {
            val container = binding.metricsBento
            container.isVisible = metrics.isNotEmpty()
            if (metrics.isEmpty()) return

            val ctx = container.context
            container.removeAllViews()
            val stroke = ctx.hairlinePx()
            val text1 = ctx.color(R.color.v3_text_1)
            val text2 = ctx.color(R.color.v3_text_2)

            metrics.forEachIndexed { idx, metric ->
                if (idx > 0) {
                    val divider = View(ctx).apply {
                        setBackgroundColor(palette.cardHairline)
                        layoutParams = LinearLayout.LayoutParams(stroke, ctx.dp(26)).apply {
                            gravity = Gravity.CENTER_VERTICAL
                        }
                    }
                    container.addView(divider)
                }
                val cell = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setPadding(ctx.dp(4), ctx.dp(2), ctx.dp(4), ctx.dp(2))
                }
                val valueView = TextView(ctx).apply {
                    typeface = ctx.v3Font(700)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
                    setTextColor(text1)
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    gravity = Gravity.CENTER
                    text = formatBentoValue(ctx, metric)
                }
                val labelView = TextView(ctx).apply {
                    typeface = ctx.v3Font(500)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(text2)
                    maxLines = 1
                    gravity = Gravity.CENTER
                    text = formatBentoLabel(ctx, metric.kind)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = ctx.dp(2) }
                }
                cell.addView(valueView)
                cell.addView(labelView)
                container.addView(cell)
            }
        }

        private fun formatBentoValue(ctx: Context, metric: PivisionBentoMetric): String = when (metric.kind) {
            PivisionBentoMetricKind.READ_MINUTES -> ctx.getString(R.string.pivision_v3_read_minutes_value, metric.count)
            else -> metric.count.toString()
        }

        private fun formatBentoLabel(ctx: Context, kind: PivisionBentoMetricKind): String = when (kind) {
            PivisionBentoMetricKind.WORKS -> ctx.getString(R.string.pivision_v3_metric_works)
            PivisionBentoMetricKind.ARTISTS -> ctx.getString(R.string.pivision_v3_metric_artists)
            PivisionBentoMetricKind.IMAGES -> ctx.getString(R.string.pivision_v3_metric_images)
            PivisionBentoMetricKind.TAGS -> ctx.getString(R.string.pivision_v3_metric_tags)
            PivisionBentoMetricKind.RELATED -> ctx.getString(R.string.pivision_v3_metric_related)
            PivisionBentoMetricKind.READ_MINUTES -> ctx.getString(R.string.pivision_v3_metric_read_time)
        }

        private fun renderLead(row: PivisionRow.Hero) {
            val plain = row.leadPlain?.trim().orEmpty()
            currentLeadPlain = plain
            currentLeadHtml = row.leadHtml
            binding.leadPanel.isVisible = plain.isNotEmpty()
            if (plain.isEmpty()) return

            val ctx = binding.root.context
            val tr = row.leadTranslation
            val showTranslated = tr.showTranslated && !tr.translatedText.isNullOrBlank()
            val fullDisplay: CharSequence = if (showTranslated) {
                tr.translatedText.orEmpty()
            } else {
                buildEditorialSpanned(row.leadHtml ?: plain)
            }
            binding.leadText.tag = fullDisplay

            binding.leadTranslate.text = when {
                tr.isTranslating -> ctx.getString(R.string.string_translating)
                showTranslated -> ctx.getString(R.string.user_v3_bio_original)
                else -> ctx.getString(R.string.string_translate_caption)
            }
            styleMicroPill(binding.leadTranslate, active = showTranslated || tr.isTranslating)
            applyLeadCollapseState(fullDisplay)
        }

        private fun applyLeadCollapseState(fullDisplay: CharSequence?) {
            val display = fullDisplay ?: return
            binding.leadText.maxLines = if (leadExpanded) Int.MAX_VALUE else LEAD_COLLAPSED_LINES
            binding.leadText.text = display
            binding.leadToggle.setText(if (leadExpanded) R.string.v3_desc_collapse else R.string.v3_desc_expand)
            clearPendingPreDraw()
            lateinit var listener: OneShotPreDrawListener
            listener = binding.leadText.doOnPreDraw {
                if (binding.leadText.getTag(R.id.v3_desc_predraw_listener) === listener) {
                    binding.leadText.setTag(R.id.v3_desc_predraw_listener, null)
                    val layout = binding.leadText.layout ?: return@doOnPreDraw
                    val overflow = layout.lineCount > LEAD_COLLAPSED_LINES
                    binding.leadToggle.isVisible = overflow
                    if (!leadExpanded && overflow) {
                        val end = layout.getLineEnd(LEAD_COLLAPSED_LINES - 1).coerceIn(0, display.length)
                        val rawSlice = display.subSequence(0, end)
                        val trimmed = rawSlice.trimEnd()
                        val ellipsized = if (trimmed.length < display.length) {
                            val endsWithNewline =
                                rawSlice.length > trimmed.length && rawSlice[trimmed.length] == '\n'
                            val body = if (!endsWithNewline && trimmed.length > 1) {
                                trimmed.subSequence(0, trimmed.length - 1).trimEnd()
                            } else {
                                trimmed
                            }
                            SpannableStringBuilder(body).append("…")
                        } else {
                            SpannableStringBuilder(trimmed)
                        }
                        binding.leadText.text = ellipsized
                    }
                }
            }
            binding.leadText.setTag(R.id.v3_desc_predraw_listener, listener)
        }

        fun clearPendingPreDraw() {
            (binding.leadText.getTag(R.id.v3_desc_predraw_listener) as? OneShotPreDrawListener)?.removeListener()
            binding.leadText.setTag(R.id.v3_desc_predraw_listener, null)
        }

        private fun styleMicroPill(view: TextView, active: Boolean) {
            val ctx = view.context
            val fill = if (active) palette.alpha20 else ctx.color(R.color.v3_surface_2)
            val strokeColor = if (active) palette.alpha30 else Color.TRANSPARENT
            val textColor = if (active) palette.textAccent else ctx.color(R.color.v3_text_2)
            val pill = PivisionArticleV3Helper.pillDrawable(
                ctx.dpF(999f),
                fill,
                strokeColor,
                if (active) ctx.hairlinePx() else 0,
            )
            view.background = ZeroPaddingInsetDrawable(
                ctx.ripple(pill, shape(ctx.dpF(999f), Color.WHITE)),
                0,
                ctx.dp(4),
                0,
                ctx.dp(4),
            )
            view.setTextColor(textColor)
            view.compoundDrawablesRelative[0]?.mutate()?.setTint(textColor)
        }
    }

    private inner class ArtworkVH(
        val binding: ItemPivisionArtworkCardBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundRow: PivisionRow.ArtworkCard? = null

        init {
            val ctx = binding.root.context
            val stroke = ctx.hairlinePx()
            binding.cardRoot.background = palette.settingsCardBg(ctx.dpF(22f), stroke)
            binding.cardRoot.clipToOutline = true

            val glassBadgeBg = PivisionArticleV3Helper.pillDrawable(
                ctx.dpF(999f),
                0x7212111A,
                0x3DFFFFFF,
                stroke,
            )
            binding.artworkIndexBadge.background = glassBadgeBg
            binding.verticalLongBadge.background = PivisionArticleV3Helper.pillDrawable(
                ctx.dpF(999f),
                0x7212111A,
                0x3DFFFFFF,
                stroke,
            )
            binding.commentaryDivider.setBackgroundColor(palette.cardHairline)
            binding.commentaryText.movementMethod = LinkMovementMethod.getInstance()

            binding.artworkStage.pressScale(0.985f)
            binding.bookmarkBtnWrap.pressScale(0.90f)
            binding.artistAvatarHit.pressScale(0.94f)

            binding.artworkStage.setOnClickListener {
                boundRow?.let { callbacks.onArtworkClick(it.block) }
            }
            binding.artworkMetaHit.setOnClickListener {
                boundRow?.let { callbacks.onArtworkClick(it.block) }
            }
            binding.artistAvatarHit.setOnClickListener {
                val current = boundRow ?: return@setOnClickListener
                if (current.block.artistId > 0L) {
                    callbacks.onArtistClick(current.block.artistId)
                } else {
                    callbacks.onArtworkClick(current.block)
                }
            }
            binding.bookmarkBtnWrap.setOnClickListener { view ->
                val current = boundRow ?: return@setOnClickListener
                if (current.block.illustId > 0L) {
                    playToggleHaptic(view, !current.isBookmarked)
                    callbacks.onBookmarkClick(current.block, view)
                }
            }
        }

        fun bind(row: PivisionRow.ArtworkCard, payloads: List<Any>) {
            val prevBookmarked = boundRow?.isBookmarked
            val sameIllust = boundRow?.block?.illustId == row.block.illustId
            boundRow = row

            val ctx = binding.root.context
            val side = effectiveSidePadding(ctx)
            binding.columnWrap.updatePadding(left = side, right = side)

            if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_BOOKMARK }) {
                bindBookmarkVisual(
                    row = row,
                    animatePop = sameIllust && prevBookmarked == false && row.isBookmarked,
                )
                return
            }

            val block = row.block
            binding.artworkIndexBadge.text = PivisionArticleV3Helper.formatArtworkIndex(block.ordinalIndex)
            binding.verticalLongBadge.isVisible = block.isVerticalLong
            binding.artworkImage.maxHeight = if (block.isVerticalLong) ctx.dp(460) else ctx.dp(720)

            Glide.with(binding.artworkImage)
                .load(GlideUtil.getUrl(block.imageUrl))
                .placeholder(R.color.v3_surface_2)
                .into(binding.artworkImage)

            val avatarUrl = block.artistAvatarUrl?.takeIf { it.isNotBlank() }
            if (avatarUrl != null) {
                Glide.with(binding.artistAvatar)
                    .load(GlideUtil.getUrl(avatarUrl))
                    .placeholder(R.color.v3_surface_2)
                    .into(binding.artistAvatar)
            } else {
                binding.artistAvatar.setImageResource(R.drawable.no_profile)
            }

            binding.artworkTitle.text = block.title.ifBlank { "#${block.illustId}" }
            binding.artistName.text = block.artistName
            binding.artistName.isVisible = block.artistName.isNotBlank()
            if (block.artistId > 0L) {
                binding.artistName.setOnClickListener {
                    boundRow?.block?.artistId?.takeIf { it > 0L }?.let(callbacks::onArtistClick)
                }
            } else {
                binding.artistName.setOnClickListener(null)
                binding.artistName.isClickable = false
            }
            binding.bookmarkBtnWrap.isVisible = block.illustId > 0L
            bindBookmarkVisual(row = row, animatePop = false)

            val commentaryHtml = block.commentaryHtml?.takeIf { it.isNotBlank() }
            binding.commentaryContainer.isVisible = commentaryHtml != null
            if (commentaryHtml != null) {
                binding.commentaryText.text = buildEditorialSpanned(commentaryHtml)
            }
        }

        private fun bindBookmarkVisual(row: PivisionRow.ArtworkCard, animatePop: Boolean) {
            val ctx = binding.root.context
            val stroke = ctx.hairlinePx()
            binding.bookmarkProgress.isVisible = row.isBookmarking
            binding.bookmarkIcon.isVisible = !row.isBookmarking

            if (row.isBookmarked) {
                val likedFill = if (palette.isDark) 0x33FF4060 else 0x1FFF4060
                val likedStroke = if (palette.isDark) 0x55FF4060 else 0x38FF4060
                binding.bookmarkBtnBg.background = PivisionArticleV3Helper.pillDrawable(
                    ctx.dpF(999f),
                    likedFill,
                    likedStroke,
                    stroke,
                )
                binding.bookmarkIcon.setImageResource(R.drawable.ic_like_heart_fill)
                binding.bookmarkIcon.imageTintList = ColorStateList.valueOf(0xFFFF4060.toInt())
                if (animatePop && motionEnabled()) {
                    binding.bookmarkIcon.animate().cancel()
                    binding.bookmarkIcon.scaleX = 0.8f
                    binding.bookmarkIcon.scaleY = 0.8f
                    binding.bookmarkIcon.animate()
                        .scaleX(1.24f)
                        .scaleY(1.24f)
                        .setDuration(130L)
                        .withEndAction {
                            binding.bookmarkIcon.animate()
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(160L)
                                .start()
                        }
                        .start()
                }
            } else {
                binding.bookmarkBtnBg.background = PivisionArticleV3Helper.pillDrawable(
                    ctx.dpF(999f),
                    ctx.color(R.color.v3_surface_2),
                    palette.cardHairline,
                    stroke,
                )
                binding.bookmarkIcon.setImageResource(R.drawable.ic_like_heart_outline)
                binding.bookmarkIcon.imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_2))
            }
        }
    }

    private inner class HeadingVH(
        val binding: ItemPivisionHeadingBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            binding.accentBar.background = PivisionArticleV3Helper.sectionAccentBar(binding.root.context, palette)
        }

        fun bind(row: PivisionRow.Heading) {
            val ctx = binding.root.context
            val side = effectiveSidePadding(ctx)
            val isH1 = row.block.level <= 1
            binding.columnWrap.updatePadding(
                left = side,
                right = side,
                top = ctx.dp(if (isH1) 20 else 14),
                bottom = ctx.dp(if (isH1) 8 else 4),
            )
            binding.accentBar.isVisible = isH1
            binding.headingText.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isH1) 18f else 15.5f)
            binding.headingText.typeface = ctx.v3Font(if (isH1) 700 else 600)
            binding.headingText.text = row.block.text
        }
    }

    private inner class ParagraphVH(
        val binding: ItemPivisionParagraphBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            binding.paragraphText.movementMethod = LinkMovementMethod.getInstance()
        }

        fun bind(row: PivisionRow.Paragraph) {
            val side = effectiveSidePadding(binding.root.context)
            binding.columnWrap.updatePadding(left = side, right = side)
            binding.paragraphText.text = buildEditorialSpanned(row.block.html)
        }
    }

    private inner class QuoteVH(
        val binding: ItemPivisionQuoteBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            val ctx = binding.root.context
            val tintedFill = ColorUtils.compositeColors(palette.alpha08, palette.cardFill)
            binding.quoteCard.background = PivisionArticleV3Helper.pillDrawable(
                ctx.dpF(18f),
                tintedFill,
                palette.cardHairline,
                ctx.hairlinePx(),
            )
            binding.quoteRail.background = PivisionArticleV3Helper.sectionAccentBar(ctx, palette)
            binding.speakerLabel.setTextColor(palette.textAccent)
            binding.quoteText.movementMethod = LinkMovementMethod.getInstance()
        }

        fun bind(row: PivisionRow.Quote) {
            val ctx = binding.root.context
            val side = effectiveSidePadding(ctx)
            binding.columnWrap.updatePadding(left = side, right = side)

            val block = row.block
            val avatar = block.avatarUrl?.takeIf { it.isNotBlank() }
            binding.speakerAvatar.isVisible = avatar != null
            binding.quoteRail.isVisible = avatar == null
            if (avatar != null) {
                Glide.with(binding.speakerAvatar)
                    .load(GlideUtil.getUrl(avatar))
                    .placeholder(R.color.v3_surface_2)
                    .into(binding.speakerAvatar)
            } else {
                binding.speakerAvatar.clearGlideOnRecycle()
            }

            val label = block.speakerLabel ?: if (block.isQuestion) {
                ctx.getString(R.string.pivision_v3_question_badge)
            } else {
                null
            }
            binding.speakerLabel.isVisible = !label.isNullOrBlank()
            binding.speakerLabel.text = label.orEmpty()
            binding.quoteText.text = buildEditorialSpanned(block.html)
        }
    }

    private inner class ImageVH(
        val binding: ItemPivisionImageBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundImage: PivisionBlock.EditorialImage? = null

        init {
            val ctx = binding.root.context
            binding.imageCard.background = palette.settingsCardBg(ctx.dpF(18f), ctx.hairlinePx())
            binding.imageCard.clipToOutline = true
            binding.imageCard.pressScale(0.985f)
            binding.imageCard.setOnClickListener {
                boundImage?.let(callbacks::onEditorialImageClick)
            }
        }

        fun bind(row: PivisionRow.EditorialImage) {
            boundImage = row.block
            val side = effectiveSidePadding(binding.root.context)
            binding.columnWrap.updatePadding(left = side, right = side)
            Glide.with(binding.editorialImage)
                .load(GlideUtil.getUrl(row.block.imageUrl))
                .placeholder(R.color.v3_surface_2)
                .into(binding.editorialImage)
            val caption = row.block.caption?.takeIf { it.isNotBlank() }
            binding.imageCaption.isVisible = caption != null
            binding.imageCaption.text = caption.orEmpty()
        }
    }

    private inner class EmbeddedArticleVH(
        val binding: ItemPivisionEmbeddedArticleBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundBlock: PivisionBlock.EmbeddedArticle? = null

        init {
            val ctx = binding.root.context
            val stroke = ctx.hairlinePx()
            binding.cardRoot.background = ctx.ripple(
                palette.settingsCardBg(ctx.dpF(20f), stroke),
                shape(ctx.dpF(20f), Color.WHITE),
            )
            binding.cardRoot.pressScale(0.97f)
            binding.cardRoot.setOnClickListener {
                boundBlock?.let(callbacks::onEmbeddedArticleClick)
            }
        }

        fun bind(row: PivisionRow.EmbeddedArticle) {
            boundBlock = row.block
            val ctx = binding.root.context
            val side = effectiveSidePadding(ctx)
            binding.columnWrap.updatePadding(left = side, right = side)

            val thumb = row.block.thumbnailUrl?.takeIf { it.isNotBlank() }
            binding.thumb.isVisible = thumb != null
            if (thumb != null) {
                Glide.with(binding.thumb)
                    .load(GlideUtil.getUrl(thumb))
                    .placeholder(R.color.v3_surface_2)
                    .into(binding.thumb)
            } else {
                binding.thumb.clearGlideOnRecycle()
            }

            val cat = row.block.categoryLabel?.takeIf { it.isNotBlank() }
            binding.category.isVisible = cat != null
            if (cat != null) {
                val colors = PivisionArticleV3Helper.categoryPillPalette(null, palette.isDark)
                binding.category.text = cat
                binding.category.setTextColor(colors.text)
                binding.category.background = PivisionArticleV3Helper.pillDrawable(
                    ctx.dpF(999f),
                    colors.fill,
                    colors.stroke,
                    ctx.hairlinePx(),
                )
            }
            binding.title.text = PivisionArticleV3Helper.formatDisplayTitle(row.block.title)
        }
    }

    private inner class ActionLinkVH(
        val binding: ItemPivisionActionLinkBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundBlock: PivisionBlock.ActionLink? = null

        init {
            val ctx = binding.root.context
            val stroke = ctx.hairlinePx()
            binding.linkCard.background = ctx.ripple(
                palette.settingsCardBg(ctx.dpF(18f), stroke),
                shape(ctx.dpF(18f), Color.WHITE),
            )
            binding.iconContainer.background = PivisionArticleV3Helper.asymmetricIconContainer(ctx, palette)
            binding.linkIcon.imageTintList = ColorStateList.valueOf(palette.textAccent)
            binding.linkCard.pressScale(0.97f)
            binding.linkCard.setOnClickListener {
                boundBlock?.let(callbacks::onActionLinkClick)
            }
        }

        fun bind(row: PivisionRow.ActionLink) {
            boundBlock = row.block
            val side = effectiveSidePadding(binding.root.context)
            binding.columnWrap.updatePadding(left = side, right = side)

            binding.linkTitle.text = row.block.label
            val subtitle = row.block.subtitle
                ?: PivisionArticleV3Helper.extractHostHint(row.block.url).takeIf { it.isNotBlank() }
            binding.linkSubtitle.isVisible = !subtitle.isNullOrBlank()
            binding.linkSubtitle.text = subtitle.orEmpty()
            binding.linkIcon.setImageResource(
                if (row.block.novelId > 0L) R.drawable.ic_baseline_menu_book_24 else R.drawable.ic_v3_social_link,
            )
        }
    }

    private inner class TagsVH(
        val binding: ItemPivisionTagsBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            binding.accentBar.background = PivisionArticleV3Helper.sectionAccentBar(binding.root.context, palette)
        }

        fun bind(row: PivisionRow.Tags) {
            val side = effectiveSidePadding(binding.root.context)
            binding.columnWrap.updatePadding(left = side, right = side)
            val loxiaTags = row.tags.map { Tag(name = it.name, translated_name = null) }
            binding.tagFlow.setTags(loxiaTags)
        }
    }

    private inner class RelatedSectionVH(
        val binding: ItemPivisionRelatedSectionBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        private val carouselAdapter = RelatedCarouselAdapter(palette) { article ->
            callbacks.onRelatedArticleClick(article)
        }

        init {
            val ctx = binding.root.context
            binding.accentBar.background = PivisionArticleV3Helper.sectionAccentBar(ctx, palette)
            binding.relatedCarousel.layoutManager =
                LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
            binding.relatedCarousel.itemAnimator = null
            binding.relatedCarousel.addItemDecoration(HorizontalSpaceDecoration(ctx.dp(12)))
            binding.relatedCarousel.adapter = carouselAdapter
        }

        fun bind(row: PivisionRow.RelatedSection) {
            val ctx = binding.root.context
            val side = effectiveSidePadding(ctx)
            binding.headerWrap.updatePadding(left = side, right = side)
            binding.relatedCarousel.updatePadding(left = side, right = side)
            binding.sectionTitle.text = row.section.title.ifBlank {
                ctx.getString(R.string.pivision_v3_section_related_default)
            }
            carouselAdapter.submitList(row.section.articles)
        }

        fun recycle() {
            carouselAdapter.submitList(null)
        }
    }

    private inner class FooterWebVH(
        val binding: ItemPivisionFooterWebBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            val ctx = binding.root.context
            val stroke = ctx.hairlinePx()
            binding.footerWebCard.background = ctx.ripple(
                palette.settingsCardBg(ctx.dpF(18f), stroke),
                shape(ctx.dpF(18f), Color.WHITE),
            )
            binding.footerWebCard.pressScale(0.97f)
            binding.footerWebCard.setOnClickListener {
                callbacks.onOpenWebFallbackClick()
            }
        }

        fun bind() {
            val side = effectiveSidePadding(binding.root.context)
            binding.columnWrap.updatePadding(left = side, right = side)
        }
    }

    private fun buildEditorialSpanned(rawHtml: String): CharSequence {
        val spanned = HtmlCompat.fromHtml(rawHtml, HtmlCompat.FROM_HTML_MODE_COMPACT)
        val trimmedEnd = spanned.toString().trimEnd()
        val builder = SpannableStringBuilder(spanned, 0, trimmedEnd.length)
        val spans = builder.getSpans(0, builder.length, URLSpan::class.java)
        for (span in spans) {
            val start = builder.getSpanStart(span)
            val end = builder.getSpanEnd(span)
            val flags = builder.getSpanFlags(span)
            val targetUrl = span.url
            builder.removeSpan(span)
            builder.setSpan(
                object : URLSpan(targetUrl) {
                    override fun onClick(widget: View) {
                        if (!targetUrl.isNullOrBlank()) {
                            callbacks.onInlineUrlClick(targetUrl)
                        }
                    }
                },
                start,
                end,
                flags,
            )
        }
        return builder
    }

    private class RelatedCarouselAdapter(
        private val palette: V3Palette,
        private val onClick: (PivisionRelatedArticle) -> Unit,
    ) : ListAdapter<PivisionRelatedArticle, RelatedCarouselAdapter.CardVH>(RELATED_DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardVH {
            val binding = ItemPivisionRelatedCardBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false,
            )
            return CardVH(binding)
        }

        override fun onBindViewHolder(holder: CardVH, position: Int) {
            holder.bind(getItem(position))
        }

        override fun onViewRecycled(holder: CardVH) {
            super.onViewRecycled(holder)
            holder.binding.cover.clearGlideOnRecycle()
        }

        inner class CardVH(
            val binding: ItemPivisionRelatedCardBinding,
        ) : RecyclerView.ViewHolder(binding.root) {

            private var boundArticle: PivisionRelatedArticle? = null

            init {
                val ctx = binding.root.context
                binding.cardRoot.background = ctx.ripple(
                    palette.settingsCardBg(ctx.dpF(20f), ctx.hairlinePx()),
                    shape(ctx.dpF(20f), Color.WHITE),
                )
                binding.cardRoot.clipToOutline = true
                binding.cardRoot.pressScale(0.96f)
                binding.cardRoot.setOnClickListener {
                    boundArticle?.let(onClick)
                }
            }

            fun bind(article: PivisionRelatedArticle) {
                boundArticle = article
                binding.title.text = PivisionArticleV3Helper.formatDisplayTitle(article.title)
                val thumb = article.thumbnailUrl?.takeIf { it.isNotBlank() }
                if (thumb != null) {
                    Glide.with(binding.cover)
                        .load(GlideUtil.getUrl(thumb))
                        .placeholder(R.color.v3_surface_2)
                        .into(binding.cover)
                } else {
                    binding.cover.setImageResource(R.color.v3_surface_2)
                }
            }
        }

        private companion object {
            val RELATED_DIFF = object : DiffUtil.ItemCallback<PivisionRelatedArticle>() {
                override fun areItemsTheSame(a: PivisionRelatedArticle, b: PivisionRelatedArticle): Boolean =
                    a.url == b.url

                override fun areContentsTheSame(a: PivisionRelatedArticle, b: PivisionRelatedArticle): Boolean =
                    a == b
            }
        }
    }

    companion object {
        private const val LEAD_COLLAPSED_LINES = 5

        private const val TYPE_HERO = 0
        private const val TYPE_BODY_SKELETON = 1
        private const val TYPE_ARTWORK = 2
        private const val TYPE_HEADING = 3
        private const val TYPE_PARAGRAPH = 4
        private const val TYPE_QUOTE = 5
        private const val TYPE_IMAGE = 6
        private const val TYPE_EMBEDDED = 7
        private const val TYPE_ACTION_LINK = 8
        private const val TYPE_TAGS = 9
        private const val TYPE_RELATED = 10
        private const val TYPE_FOOTER_WEB = 11

        private const val PAYLOAD_BOOKMARK = "bookmark"
        private const val PAYLOAD_LEAD_TRANSLATION = "lead_translation"
        private const val PAYLOAD_COLUMN_PADDING = "column_padding"

        val DIFF = object : DiffUtil.ItemCallback<PivisionRow>() {
            override fun areItemsTheSame(oldItem: PivisionRow, newItem: PivisionRow): Boolean =
                oldItem.stableId == newItem.stableId

            override fun areContentsTheSame(oldItem: PivisionRow, newItem: PivisionRow): Boolean =
                oldItem == newItem

            override fun getChangePayload(oldItem: PivisionRow, newItem: PivisionRow): Any? {
                if (oldItem is PivisionRow.ArtworkCard && newItem is PivisionRow.ArtworkCard &&
                    oldItem.block == newItem.block
                ) {
                    return PAYLOAD_BOOKMARK
                }
                if (oldItem is PivisionRow.Hero && newItem is PivisionRow.Hero &&
                    oldItem.copy(leadTranslation = newItem.leadTranslation) == newItem
                ) {
                    return PAYLOAD_LEAD_TRANSLATION
                }
                return null
            }
        }
    }
}
