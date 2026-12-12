package ceui.pixiv.ui.artlist

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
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
import ceui.pixiv.api.model.Illust
import ceui.pixiv.community.UserCommunitySummary
import ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.rowSurface
import ceui.pixiv.witstudio.theme.shape
import com.bumptech.glide.RequestManager
import kotlin.math.max
import kotlin.math.roundToInt

internal class ArtlistOverviewBinding(
    private val view: ArtlistOverviewView,
) : ViewBinding {
    override fun getRoot(): ArtlistOverviewView = view
}

internal interface ArtlistOverviewCallbacks {
    fun onSpotlightWorkClick(illust: Illust)
    fun onCopyDescription(text: String)
    fun onEditArtlist()
    fun onFilterByTag(tag: ArtlistTagStat)
    fun onSearchTag(tagName: String)
    fun onOpenArtistProfile(uid: Long)
    fun onFilterByArtist(artist: ArtlistArtistStat)
    fun onCopyArtlistId(id: Long)
    fun onCopyShareLink(id: Long)
    fun onShareArtlist()
    fun onOpenCuratorProfile()
    fun onFollowCurator()
}

/**
 * Rich ProjZ-inspired Overview showcase for the Artlist Detail page:
 * Spotlight carousel -> Insights Bento & Composition -> Full Description -> Multi-Hue Tags Cloud
 * -> Ranked Featured Artists -> Archive & Curator Info Table.
 */
internal class ArtlistOverviewView(
    context: Context,
    private val glide: RequestManager,
) : FrameLayout(context) {

    private val palette = V3Palette.from(context)
    private var lastBoundItem: ArtlistOverviewItem? = null
    private var lastBoundOwner: Boolean? = null

    private val body = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, context.dp(14), 0, context.dp(12))
    }

    // 1. Spotlight Carousel
    private val spotlightSection = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isVisible = false
    }
    private val spotlightHeaderHost = FrameLayout(context)
    private val spotlightAdapter = SpotlightAdapter()
    private val spotlightDots = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
    }
    private val spotlightLayoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
    private val spotlightCarousel = RecyclerView(context).apply {
        clipToPadding = false
        isNestedScrollingEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        itemAnimator = null
        setPadding(context.dp(16), context.dp(6), context.dp(16), context.dp(6))
        layoutManager = spotlightLayoutManager
        adapter = spotlightAdapter
        addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                if (parent.getChildAdapterPosition(view) < state.itemCount - 1) {
                    outRect.right = context.dp(12)
                }
            }
        })
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                updateSpotlightDots()
            }
        })
    }

    // 2. Insights Bento & Composition
    private val insightsSection = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val insightsCard = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = context.card(22)
        setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(16))
    }

    // 3. Description
    private val descSection = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    // 4. Tags Cloud
    private val tagsSection = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isVisible = false
    }

    // 5. Ranked Artists
    private val artistsSection = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isVisible = false
    }
    private val trackedArtistAvatars = ArrayList<ImageView>()

    // 6. Archive & Curator Info Table
    private val archiveSection = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var archiveCuratorAvatar: ImageView? = null

    init {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        spotlightSection.addView(
            spotlightHeaderHost,
            LinearLayout.LayoutParams(-1, -2).apply { setMargins(context.dp(16), 0, context.dp(14), context.dp(2)) },
        )
        spotlightSection.addView(
            ArtlistHorizontalScrollGuard(context, spotlightCarousel),
            LinearLayout.LayoutParams(-1, -2),
        )
        spotlightSection.addView(
            spotlightDots,
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = context.dp(6)
                bottomMargin = context.dp(8)
            },
        )

        body.addView(spotlightSection, LinearLayout.LayoutParams(-1, -2))
        body.addView(insightsSection, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
        body.addView(descSection, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(18) })
        body.addView(tagsSection, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(18) })
        body.addView(artistsSection, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(18) })
        body.addView(archiveSection, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(18) })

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

    fun bind(item: ArtlistOverviewItem, isOwner: Boolean, callbacks: ArtlistOverviewCallbacks) {
        if (lastBoundItem == item && lastBoundOwner == isOwner) return
        lastBoundItem = item
        lastBoundOwner = isOwner

        clearTrackedImages()

        bindSpotlight(item.insights, callbacks)
        bindInsightsBento(item.list, item.insights)
        bindDescription(item.list, isOwner, callbacks)
        bindTagsCloud(item.insights, callbacks)
        bindRankedArtists(item.insights, callbacks)
        bindArchiveInfo(item, callbacks)
    }

    private fun bindSpotlight(insights: ArtlistDetailInsights, callbacks: ArtlistOverviewCallbacks) {
        val works = insights.spotlightWorks
        spotlightSection.isVisible = works.isNotEmpty()
        if (works.isEmpty()) return

        spotlightHeaderHost.removeAllViews()
        spotlightHeaderHost.addView(
            context.artlistSectionHeader(
                title = context.getString(R.string.artlist_detail_section_spotlight),
                countText = "TOP ${works.size}",
            ),
        )
        spotlightAdapter.submit(works, callbacks)
        rebuildSpotlightDots(works.size, activeIndex = 0)
    }

    private fun rebuildSpotlightDots(count: Int, activeIndex: Int) {
        spotlightDots.removeAllViews()
        spotlightDots.isVisible = count > 1
        if (count <= 1) return
        for (i in 0 until count) {
            val active = i == activeIndex
            val dot = View(context).apply {
                background = shape(
                    context.dpF(99f),
                    if (active) palette.primary else palette.alpha30,
                )
            }
            spotlightDots.addView(
                dot,
                LinearLayout.LayoutParams(
                    context.dp(if (active) 18 else 6),
                    context.dp(4),
                ).apply {
                    if (i < count - 1) marginEnd = context.dp(5)
                },
            )
        }
    }

    private fun updateSpotlightDots() {
        val count = spotlightAdapter.itemCount
        if (count <= 1) return
        val pos = spotlightLayoutManager.findFirstCompletelyVisibleItemPosition()
            .takeIf { it >= 0 }
            ?: spotlightLayoutManager.findFirstVisibleItemPosition().coerceIn(0, count - 1)
        if (spotlightDots.childCount != count) {
            rebuildSpotlightDots(count, pos)
            return
        }
        for (i in 0 until count) {
            val child = spotlightDots.getChildAt(i)
            val active = i == pos
            val targetW = context.dp(if (active) 18 else 6)
            if (child.layoutParams.width != targetW) {
                child.layoutParams.width = targetW
                child.background = shape(context.dpF(99f), if (active) palette.primary else palette.alpha30)
                child.requestLayout()
            }
        }
    }

    private fun bindInsightsBento(list: Artlist, insights: ArtlistDetailInsights) {
        insightsSection.removeAllViews()
        insightsSection.addView(
            context.artlistSectionHeader(context.getString(R.string.artlist_detail_section_insights)),
            LinearLayout.LayoutParams(-1, -2).apply { setMargins(context.dp(16), 0, context.dp(16), context.dp(10)) },
        )

        insightsCard.removeAllViews()

        // 2x2 Bento Stat Grid
        val row1 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val row2 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

        val workRatio = (list.workCount.toFloat() / MAX_ARTLIST_WORKS.toFloat()).coerceIn(0f, 1f)
        row1.addView(
            bentoTile(
                value = list.workCount.toString(),
                label = context.getString(R.string.artlist_detail_stat_works),
                sub = context.getString(R.string.artlist_detail_stat_capacity, list.workCount, MAX_ARTLIST_WORKS),
                progressFraction = workRatio,
            ),
            LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = context.dp(10) },
        )
        row1.addView(
            bentoTile(
                value = formatCompactMetric(list.saveCount.toLong()),
                label = context.getString(R.string.artlist_detail_stat_saves),
                sub = context.getString(R.string.artlist_detail_public_sync_short),
            ),
            LinearLayout.LayoutParams(0, -1, 1f),
        )

        val artistVal = if (insights.distinctArtistCount > 0) insights.distinctArtistCount.toString() else "—"
        val artistSub = if (insights.loadedCount > 0) {
            context.getString(
                if (insights.isServerFull) R.string.artlist_detail_stat_full_basis else R.string.artlist_detail_stat_loaded_basis,
                insights.loadedCount,
            )
        } else {
            context.getString(R.string.artlist_detail_stat_no_works_sub)
        }
        row2.addView(
            bentoTile(
                value = artistVal,
                label = context.getString(R.string.artlist_detail_stat_artists),
                sub = artistSub,
            ),
            LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = context.dp(10) },
        )

        val fourthValue: String
        val fourthLabel: String
        val fourthSub: String
        if (insights.totalBookmarks > 0L) {
            fourthValue = formatCompactMetric(insights.totalBookmarks)
            fourthLabel = context.getString(R.string.artlist_detail_stat_bookmarks)
            fourthSub = context.getString(R.string.artlist_detail_stat_pages_sub, insights.totalPages)
        } else {
            fourthValue = if (insights.totalPages > 0) insights.totalPages.toString() else "—"
            fourthLabel = context.getString(R.string.artlist_detail_stat_pages)
            fourthSub = context.getString(R.string.artlist_detail_stat_pages_hint)
        }
        row2.addView(
            bentoTile(
                value = fourthValue,
                label = fourthLabel,
                sub = fourthSub,
            ),
            LinearLayout.LayoutParams(0, -1, 1f),
        )

        insightsCard.addView(row1, LinearLayout.LayoutParams(-1, -2))
        insightsCard.addView(row2, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) })

        // Composition Bar (Illust / Manga / Ugoira)
        if (insights.loadedCount > 0) {
            val divider = View(context).apply { setBackgroundColor(palette.cardHairline) }
            insightsCard.addView(
                divider,
                LinearLayout.LayoutParams(-1, context.hairlinePx()).apply {
                    topMargin = context.dp(14)
                    bottomMargin = context.dp(12)
                },
            )
            insightsCard.addView(
                context.label(
                    context.getString(R.string.artlist_detail_composition_title),
                    12.5f,
                    600,
                    context.color(R.color.v3_text_2),
                ),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(8) },
            )

            val (cIllust, cManga, cUgoira) = artlistCompositionColors(palette)
            val segments = buildList {
                if (insights.illustCount > 0) add(Triple(context.getString(R.string.artlist_detail_type_illust_short), insights.illustCount, cIllust))
                if (insights.mangaCount > 0) add(Triple(context.getString(R.string.artlist_detail_type_manga_short), insights.mangaCount, cManga))
                if (insights.ugoiraCount > 0) add(Triple(context.getString(R.string.artlist_detail_type_ugoira_short), insights.ugoiraCount, cUgoira))
            }

            val barRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            segments.forEachIndexed { idx, (_, count, colorInt) ->
                val seg = View(context).apply {
                    background = shape(context.dpF(99f), colorInt)
                }
                barRow.addView(
                    seg,
                    LinearLayout.LayoutParams(0, context.dp(8), count.toFloat()).apply {
                        if (idx < segments.lastIndex) marginEnd = context.dp(3)
                    },
                )
            }
            insightsCard.addView(barRow, LinearLayout.LayoutParams(-1, context.dp(8)))

            val legend = ArtlistWrapLayout(context, hGapPx = context.dp(14), vGapPx = context.dp(6))
            for ((name, count, colorInt) in segments) {
                val pct = ((count * 100f) / insights.loadedCount.coerceAtLeast(1)).roundToInt()
                val item = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(
                        View(context).apply { background = shape(context.dpF(99f), colorInt) },
                        LinearLayout.LayoutParams(context.dp(8), context.dp(8)).apply { marginEnd = context.dp(6) },
                    )
                    addView(
                        context.label("$name $count ($pct%)", 12f, 500, context.color(R.color.v3_text_2)).apply {
                            fontFeatureSettings = "tnum"
                        },
                        LinearLayout.LayoutParams(-2, -2),
                    )
                }
                legend.addView(item)
            }
            insightsCard.addView(legend, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) })
        }

        insightsSection.addView(
            insightsCard,
            LinearLayout.LayoutParams(-1, -2).apply { setMargins(context.dp(16), 0, context.dp(16), 0) },
        )
    }

    private fun bentoTile(
        value: String,
        label: String,
        sub: String,
        progressFraction: Float? = null,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = shape(context.dpF(16f), palette.alpha08, palette.cardHairline, context.hairlinePx())
        setPadding(context.dp(13), context.dp(11), context.dp(13), context.dp(11))

        addView(
            context.label(label, 12f, 600, context.color(R.color.v3_text_2)).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(-1, -2),
        )
        addView(
            context.label(value, 22f, 700, context.color(R.color.v3_text_1)).apply {
                fontFeatureSettings = "tnum"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(4) },
        )
        addView(
            context.label(sub, 11.5f, 500, context.color(R.color.v3_text_2)).apply {
                fontFeatureSettings = "tnum"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(2) },
        )
        if (progressFraction != null) {
            val track = FrameLayout(context).apply {
                background = shape(context.dpF(99f), palette.alpha15)
            }
            val fill = View(context).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(palette.primary, palette.scrollProgressMid),
                ).apply { cornerRadius = context.dpF(99f) }
            }
            track.addView(
                fill,
                FrameLayout.LayoutParams(
                    context.dp((progressFraction.coerceAtLeast(0.04f) * 110).roundToInt()),
                    context.dp(4),
                ),
            )
            addView(track, LinearLayout.LayoutParams(-1, context.dp(4)).apply { topMargin = context.dp(8) })
        }
    }

    private fun bindDescription(list: Artlist, isOwner: Boolean, callbacks: ArtlistOverviewCallbacks) {
        descSection.removeAllViews()
        val hasDesc = list.description.isNotBlank()
        descSection.addView(
            context.artlistSectionHeader(
                title = context.getString(R.string.artlist_detail_section_description),
                trailingText = if (hasDesc) context.getString(R.string.artlist_detail_copy) else null,
                onTrailingClick = if (hasDesc) {
                    { callbacks.onCopyDescription(list.description) }
                } else {
                    null
                },
            ),
            LinearLayout.LayoutParams(-1, -2).apply { setMargins(context.dp(16), 0, context.dp(14), context.dp(8)) },
        )

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.card(22)
            setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(16))
        }
        if (hasDesc) {
            card.addView(
                context.label(list.description, 15f, 400, context.color(R.color.v3_text_1)).apply {
                    lineHeightRatio(1.58f)
                    setTextIsSelectable(true)
                },
                LinearLayout.LayoutParams(-1, -2),
            )
        } else {
            card.addView(
                context.label(
                    context.getString(R.string.artlist_detail_description_empty),
                    14f,
                    400,
                    context.color(R.color.v3_text_2),
                ).apply { lineHeightRatio(1.5f) },
                LinearLayout.LayoutParams(-1, -2),
            )
            if (isOwner) {
                val addBtn = context.artlistButton(context.getString(R.string.artlist_detail_add_description), primary = false) {
                    callbacks.onEditArtlist()
                }
                card.addView(addBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(12) })
            }
        }
        descSection.addView(
            card,
            LinearLayout.LayoutParams(-1, -2).apply { setMargins(context.dp(16), 0, context.dp(16), 0) },
        )
    }

    private fun bindTagsCloud(insights: ArtlistDetailInsights, callbacks: ArtlistOverviewCallbacks) {
        tagsSection.removeAllViews()
        val tags = insights.topTags
        tagsSection.isVisible = tags.isNotEmpty()
        if (tags.isEmpty()) return

        tagsSection.addView(
            context.artlistSectionHeader(
                title = context.getString(R.string.artlist_detail_section_tags),
                countText = tags.size.toString(),
            ),
            LinearLayout.LayoutParams(-1, -2).apply { setMargins(context.dp(16), 0, context.dp(16), context.dp(10)) },
        )

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.card(22)
            setPadding(context.dp(14), context.dp(14), context.dp(14), context.dp(14))
        }
        val wrap = ArtlistWrapLayout(context, hGapPx = context.dp(8), vGapPx = context.dp(2))
        val cardFill = palette.cardFill
        tags.forEachIndexed { index, tag ->
            val colors = artlistTagChipColors(palette, cardFill, index, selected = false)
            val sb = SpannableStringBuilder().apply {
                append("# ")
                setSpan(ForegroundColorSpan(colors.hashColor), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val s = length
                append(tag.displayLabel)
                setSpan(ForegroundColorSpan(colors.textColor), s, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (tag.count > 1) {
                    val cs = length
                    append("  ${tag.count}")
                    setSpan(ForegroundColorSpan(V3Palette.withAlpha(colors.textColor, 0.72f)), cs, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            val pill = context.label(sb, 12.5f, 600, colors.textColor).apply {
                fontFeatureSettings = "tnum"
                gravity = Gravity.CENTER_VERTICAL
                minHeight = context.dp(44)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(context.dp(12), context.dp(5), context.dp(12), context.dp(5))
                val bg = shape(context.dpF(999f), colors.fill, colors.stroke, context.hairlinePx())
                background = ZeroPaddingInsetDrawable(
                    context.ripple(bg, shape(context.dpF(999f), Color.WHITE)),
                    0,
                    context.dp(6),
                    0,
                    context.dp(6),
                )
                isClickable = true
                isFocusable = true
                pressScale(0.95f)
                setOnClickListener { callbacks.onFilterByTag(tag) }
                setOnLongClickListener {
                    ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                    ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                    callbacks.onSearchTag(tag.name)
                    true
                }
            }
            wrap.addView(pill)
        }
        card.addView(wrap, LinearLayout.LayoutParams(-1, -2))
        card.addView(
            context.label(
                context.getString(R.string.artlist_detail_tags_hint),
                11.5f,
                400,
                context.color(R.color.v3_text_2),
            ),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
        )
        tagsSection.addView(
            card,
            LinearLayout.LayoutParams(-1, -2).apply { setMargins(context.dp(16), 0, context.dp(16), 0) },
        )
    }

    private fun bindRankedArtists(insights: ArtlistDetailInsights, callbacks: ArtlistOverviewCallbacks) {
        artistsSection.removeAllViews()
        val artists = insights.topArtists.take(8)
        artistsSection.isVisible = artists.isNotEmpty()
        if (artists.isEmpty()) return

        artistsSection.addView(
            context.artlistSectionHeader(
                title = context.getString(R.string.artlist_detail_section_artists),
                countText = context.getString(R.string.artlist_detail_artists_count_pill, insights.distinctArtistCount),
            ),
            LinearLayout.LayoutParams(-1, -2).apply { setMargins(context.dp(16), 0, context.dp(16), context.dp(10)) },
        )

        val listCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        artists.forEachIndexed { index, artist ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = context.dp(64)
                setPadding(context.dp(14), context.dp(10), context.dp(12), context.dp(10))
                background = context.rowSurface(index, artists.size)
                isClickable = true
                isFocusable = true
                pressScale(0.98f)
                setOnClickListener { callbacks.onOpenArtistProfile(artist.uid) }
            }

            // Avatar with monogram fallback
            val avatarHost = FrameLayout(context)
            val mono = context.label(curatorInitial(artist.name), 15f, 700, palette.textAccent).apply {
                gravity = Gravity.CENTER
                background = shape(context.dpF(999f), palette.alpha15)
            }
            val avatar = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = shape(context.dpF(999f), Color.TRANSPARENT)
                clipToOutline = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            avatarHost.addView(mono, FrameLayout.LayoutParams(-1, -1))
            avatarHost.addView(avatar, FrameLayout.LayoutParams(-1, -1))
            if (!artist.avatarUrl.isNullOrBlank()) {
                trackedArtistAvatars.add(avatar)
                glide.load(GlideUtil.getUrl(artist.avatarUrl)).circleCrop().into(avatar)
            }
            row.addView(avatarHost, LinearLayout.LayoutParams(context.dp(42), context.dp(42)))

            val meta = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(
                    context.label(artist.name, 14.5f, 600, context.color(R.color.v3_text_1)).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(-1, -2),
                )
                val sub = if (artist.totalBookmarks > 0L) {
                    context.getString(
                        R.string.artlist_detail_artist_row_sub_with_likes,
                        artist.workCount,
                        formatCompactMetric(artist.totalBookmarks),
                    )
                } else {
                    context.getString(R.string.artlist_detail_artist_row_sub, artist.workCount)
                }
                addView(
                    context.label(sub, 12f, 500, context.color(R.color.v3_text_2)).apply {
                        fontFeatureSettings = "tnum"
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(2) },
                )
            }
            row.addView(
                meta,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    marginStart = context.dp(12)
                    marginEnd = context.dp(8)
                },
            )

            // Up to 2 tiny preview thumbs of this artist's works in this artlist
            for (thumbUrl in artist.previewUrls.take(2)) {
                val thumb = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = shape(context.dpF(10f), context.color(R.color.v3_surface_2))
                    clipToOutline = true
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                trackedArtistAvatars.add(thumb)
                glide.load(GlideUtil.getUrl(thumbUrl)).centerCrop().into(thumb)
                row.addView(
                    thumb,
                    LinearLayout.LayoutParams(context.dp(34), context.dp(34)).apply { marginEnd = context.dp(5) },
                )
            }

            // Filter pill button
            val filterChip = context.label(context.getString(R.string.artlist_detail_artist_filter_btn), 12f, 600, palette.textAccent).apply {
                gravity = Gravity.CENTER
                minHeight = context.dp(44)
                setPadding(context.dp(11), context.dp(4), context.dp(11), context.dp(4))
                val pill = palette.pillSecondary(context.dpF(999f), context.hairlinePx())
                background = ZeroPaddingInsetDrawable(
                    context.ripple(pill, shape(context.dpF(999f), Color.WHITE)),
                    0,
                    context.dp(7),
                    0,
                    context.dp(7),
                )
                isClickable = true
                isFocusable = true
                pressScale(0.94f)
                setOnClickListener { callbacks.onFilterByArtist(artist) }
            }
            row.addView(filterChip, LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(3) })

            listCol.addView(
                row,
                LinearLayout.LayoutParams(-1, -2).apply {
                    if (index > 0) topMargin = context.dp(2)
                },
            )
        }
        artistsSection.addView(
            listCol,
            LinearLayout.LayoutParams(-1, -2).apply { setMargins(context.dp(16), 0, context.dp(16), 0) },
        )
    }

    private fun bindArchiveInfo(item: ArtlistOverviewItem, callbacks: ArtlistOverviewCallbacks) {
        archiveSection.removeAllViews()
        val list = item.list

        archiveSection.addView(
            context.artlistSectionHeader(context.getString(R.string.artlist_detail_section_archive)),
            LinearLayout.LayoutParams(-1, -2).apply { setMargins(context.dp(16), 0, context.dp(16), context.dp(10)) },
        )

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.card(22)
            setPadding(context.dp(16), context.dp(6), context.dp(16), context.dp(6))
        }

        var rowCount = 0
        fun appendInfoRow(
            label: String,
            value: String,
            actionText: String? = null,
            onClick: (() -> Unit)? = null,
        ) {
            if (rowCount > 0) {
                card.addView(
                    View(context).apply { setBackgroundColor(palette.cardHairline) },
                    LinearLayout.LayoutParams(-1, context.hairlinePx()),
                )
            }
            rowCount++
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = context.dp(48)
                setPadding(0, context.dp(10), 0, context.dp(10))
                if (onClick != null) {
                    background = context.ripple(null, shape(context.dpF(12f), Color.WHITE))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onClick() }
                }
            }
            row.addView(
                context.label(label, 13.5f, 500, context.color(R.color.v3_text_2)).apply {
                    maxLines = 1
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(12) },
            )
            row.addView(
                context.label(value, 13.5f, 600, context.color(R.color.v3_text_1)).apply {
                    fontFeatureSettings = "tnum"
                    gravity = Gravity.END
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            if (!actionText.isNullOrBlank()) {
                row.addView(
                    context.label(actionText, 12f, 600, palette.textAccent).apply {
                        setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
                        background = shape(context.dpF(99f), palette.alpha10)
                    },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(8) },
                )
            }
            card.addView(row, LinearLayout.LayoutParams(-1, -2))
        }

        appendInfoRow(
            label = context.getString(R.string.artlist_detail_info_id),
            value = "#${list.id}",
            actionText = context.getString(R.string.artlist_detail_copy),
        ) { callbacks.onCopyArtlistId(list.id) }

        appendInfoRow(
            label = context.getString(R.string.artlist_detail_info_link),
            value = "pixshaft.com/artlists/${list.id}",
            actionText = context.getString(R.string.artlist_detail_share_short),
        ) { callbacks.onShareArtlist() }

        if (list.createdAt > 0L) {
            appendInfoRow(
                label = context.getString(R.string.artlist_detail_info_created),
                value = formatArtlistDate(context, list.createdAt),
            )
        }
        if (list.updatedAt > 0L) {
            val rel = formatArtlistRelativeTime(context, list.updatedAt)
            val date = formatArtlistDate(context, list.updatedAt)
            val combined = if (rel.isNotBlank() && rel != date) "$rel · $date" else date
            appendInfoRow(
                label = context.getString(R.string.artlist_detail_info_updated),
                value = combined,
            )
        }

        appendInfoRow(
            label = context.getString(R.string.artlist_detail_info_visibility),
            value = context.getString(R.string.artlist_detail_info_visibility_public),
        )

        // Curator row inside archive card
        card.addView(
            View(context).apply { setBackgroundColor(palette.cardHairline) },
            LinearLayout.LayoutParams(-1, context.hairlinePx()),
        )
        card.addView(buildCuratorArchiveRow(item, callbacks), LinearLayout.LayoutParams(-1, -2))

        archiveSection.addView(
            card,
            LinearLayout.LayoutParams(-1, -2).apply { setMargins(context.dp(16), 0, context.dp(16), 0) },
        )
    }

    private fun buildCuratorArchiveRow(
        item: ArtlistOverviewItem,
        callbacks: ArtlistOverviewCallbacks,
    ): LinearLayout {
        val list = item.list
        val author = list.ownerName.ifBlank { context.getString(R.string.artlist_creator_uid, list.uid) }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(62)
            setPadding(0, context.dp(10), 0, context.dp(10))
            background = context.ripple(null, shape(context.dpF(14f), Color.WHITE))
            isClickable = true
            isFocusable = true
            setOnClickListener { callbacks.onOpenCuratorProfile() }
        }
        val avatarHost = FrameLayout(context)
        val mono = context.label(curatorInitial(author), 15f, 700, palette.textAccent).apply {
            gravity = Gravity.CENTER
            background = shape(context.dpF(999f), palette.alpha15)
        }
        val avatar = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = shape(context.dpF(999f), Color.TRANSPARENT)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        avatarHost.addView(mono, FrameLayout.LayoutParams(-1, -1))
        avatarHost.addView(avatar, FrameLayout.LayoutParams(-1, -1))
        if (!item.ownerAvatarUrl.isNullOrBlank()) {
            archiveCuratorAvatar = avatar
            glide.load(GlideUtil.getUrl(item.ownerAvatarUrl)).circleCrop().into(avatar)
        }
        row.addView(avatarHost, LinearLayout.LayoutParams(context.dp(40), context.dp(40)))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                context.label(author, 14.5f, 600, context.color(R.color.v3_text_1)).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(-1, -2),
            )
            addView(
                context.label(formatCuratorSub(item.ownerCommunity), 12f, 500, context.color(R.color.v3_text_2)).apply {
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(2) },
            )
        }
        row.addView(
            textCol,
            LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = context.dp(10)
                marginEnd = context.dp(8)
            },
        )

        if (item.followingOwner != null) {
            val following = item.followingOwner == true
            val followBtn = context.label(
                context.getString(if (following) R.string.community_followed_short else R.string.community_follow_curator),
                12f,
                600,
                if (following) context.color(R.color.v3_text_2) else palette.onPrimary,
            ).apply {
                gravity = Gravity.CENTER
                minHeight = context.dp(48)
                setPadding(context.dp(12), context.dp(5), context.dp(12), context.dp(5))
                val pill = if (following) {
                    shape(context.dpF(999f), context.color(R.color.v3_surface_2), palette.cardHairline, context.hairlinePx())
                } else {
                    palette.pillPrimary(context.dpF(999f))
                }
                background = ZeroPaddingInsetDrawable(pill, 0, context.dp(8), 0, context.dp(8))
                isEnabled = !item.followBusy
                alpha = if (item.followBusy) 0.55f else 1f
                isClickable = true
                isFocusable = true
                pressScale(0.95f)
                setOnClickListener { if (!item.followBusy) callbacks.onFollowCurator() }
            }
            row.addView(followBtn, LinearLayout.LayoutParams(-2, -2))
        } else {
            row.addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_v3_chevron_24)
                    imageTintList = ColorStateList.valueOf(context.color(R.color.v3_text_2))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(context.dp(18), context.dp(18)),
            )
        }
        return row
    }

    private fun formatCuratorSub(summary: UserCommunitySummary?): String {
        if (summary == null || summary.degraded) {
            return context.getString(R.string.artlist_detail_curator_profile_hint)
        }
        val parts = ArrayList<String>(3)
        if (summary.artlistCount > 0) parts.add(context.getString(R.string.artlist_detail_curator_lists_count, summary.artlistCount))
        if (summary.artlistSaveTotal > 0) parts.add(context.getString(R.string.artlist_detail_curator_saves_count, formatCompactMetric(summary.artlistSaveTotal.toLong())))
        if (summary.followerCount > 0) parts.add(context.getString(R.string.artlist_detail_curator_followers_count, formatCompactMetric(summary.followerCount.toLong())))
        return if (parts.isEmpty()) context.getString(R.string.artlist_detail_curator_profile_hint) else parts.joinToString(" · ")
    }

    private fun clearTrackedImages() {
        for (iv in trackedArtistAvatars) {
            glide.clear(iv)
        }
        trackedArtistAvatars.clear()
        archiveCuratorAvatar?.let(glide::clear)
        archiveCuratorAvatar = null
    }

    fun recycle() {
        lastBoundItem = null
        lastBoundOwner = null
        clearTrackedImages()
        spotlightAdapter.submit(emptyList(), null)
    }

    private inner class SpotlightAdapter : RecyclerView.Adapter<SpotlightAdapter.Holder>() {
        private var items: List<ArtlistSpotlightWork> = emptyList()
        private var callbacks: ArtlistOverviewCallbacks? = null

        fun submit(newItems: List<ArtlistSpotlightWork>, cb: ArtlistOverviewCallbacks?) {
            items = newItems
            callbacks = cb
            notifyDataSetChanged()
        }

        inner class Holder(val card: SpotlightCard) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(SpotlightCard(parent.context))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val cb = callbacks ?: return
            holder.card.bind(items[position], cb)
        }

        override fun onViewRecycled(holder: Holder) {
            holder.card.recycle()
        }
    }

    private inner class SpotlightCard(context: Context) : FrameLayout(context) {
        private val cover = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val scrim = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x14000000, 0x08000000, 0xCC070910.toInt()),
            )
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val rankBadge = context.label("", 11f, 700, Color.WHITE).apply {
            fontFeatureSettings = "tnum"
            setPadding(context.dp(9), context.dp(4), context.dp(9), context.dp(4))
            background = shape(context.dpF(99f), 0xA6090D16.toInt(), 0x33FFFFFF, context.hairlinePx())
            maxLines = 1
        }
        private val pageBadge = context.label("", 11f, 700, Color.WHITE).apply {
            fontFeatureSettings = "tnum"
            setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
            background = shape(context.dpF(99f), 0xA6090D16.toInt(), 0x33FFFFFF, context.hairlinePx())
            maxLines = 1
            isVisible = false
        }
        private val titleLabel = context.label("", 15f, 700, Color.WHITE).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val artistAvatar = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = shape(context.dpF(999f), 0x33FFFFFF)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val artistLabel = context.label("", 12f, 500, 0xD9FFFFFF.toInt()).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        init {
            layoutParams = RecyclerView.LayoutParams(context.dp(276), context.dp(168))
            background = shape(context.dpF(20f), context.color(R.color.v3_surface_2), palette.cardHairline, context.hairlinePx())
            clipToOutline = true
            isClickable = true
            isFocusable = true
            pressScale(0.97f)

            addView(cover, LayoutParams(-1, -1))
            addView(scrim, LayoutParams(-1, -1))
            addView(
                rankBadge,
                LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                    marginStart = context.dp(10)
                    topMargin = context.dp(10)
                },
            )
            addView(
                pageBadge,
                LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
                    marginEnd = context.dp(10)
                    topMargin = context.dp(10)
                },
            )

            val footer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(12))
                addView(titleLabel, LinearLayout.LayoutParams(-1, -2))
                val artistRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(artistAvatar, LinearLayout.LayoutParams(context.dp(18), context.dp(18)))
                    addView(artistLabel, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(6) })
                }
                addView(artistRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(4) })
            }
            addView(footer, LayoutParams(-1, -2, Gravity.BOTTOM))
        }

        fun bind(entry: ArtlistSpotlightWork, callbacks: ArtlistOverviewCallbacks) {
            val work = entry.illust
            val likes = work.total_bookmarks ?: 0
            rankBadge.text = if (likes > 0) {
                "#${entry.rank} · ♥ ${formatCompactMetric(likes.toLong())}"
            } else {
                "#${entry.rank}"
            }
            pageBadge.isVisible = work.page_count > 1
            if (pageBadge.isVisible) {
                pageBadge.text = "${work.page_count}P"
            }
            titleLabel.text = work.title.orEmpty().ifBlank { "#${work.id}" }
            artistLabel.text = work.user?.name.orEmpty()
            val avatarUrl = work.user?.profile_image_urls?.findMaxSizeUrl()
            artistAvatar.isVisible = !avatarUrl.isNullOrBlank()
            if (artistAvatar.isVisible) {
                glide.load(GlideUtil.getUrl(avatarUrl)).circleCrop().into(artistAvatar)
            } else {
                glide.clear(artistAvatar)
            }
            glide.load(GlideUtil.getUrl(entry.coverUrl))
                .centerCrop()
                .placeholder(ColorDrawable(context.color(R.color.v3_surface_2)))
                .into(cover)
            setOnClickListener { callbacks.onSpotlightWorkClick(work) }
        }

        fun recycle() {
            glide.clear(cover)
            glide.clear(artistAvatar)
        }
    }

    companion object {
        private const val MAX_ARTLIST_WORKS = 1000
    }
}

/** Lightweight multi-row wrap layout for tag clouds and composition legends. */
internal class ArtlistWrapLayout(
    context: Context,
    private val hGapPx: Int,
    private val vGapPx: Int,
) : ViewGroup(context) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxWidth = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val childWidthSpec = MeasureSpec.makeMeasureSpec(maxWidth.coerceAtLeast(0), MeasureSpec.AT_MOST)
        val childHeightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

        var x = 0
        var y = 0
        var rowHeight = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            child.measure(childWidthSpec, childHeightSpec)
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            if (x > 0 && x + hGapPx + cw > maxWidth) {
                y += rowHeight + vGapPx
                x = 0
                rowHeight = 0
            }
            if (x > 0) x += hGapPx
            x += cw
            rowHeight = max(rowHeight, ch)
        }
        val totalHeight = y + rowHeight + paddingTop + paddingBottom
        setMeasuredDimension(
            MeasureSpec.getSize(widthMeasureSpec),
            resolveSize(totalHeight, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxWidth = (r - l) - paddingLeft - paddingRight
        var x = paddingLeft
        var y = paddingTop
        var rowHeight = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            if (x > paddingLeft && (x - paddingLeft) + hGapPx + cw > maxWidth) {
                y += rowHeight + vGapPx
                x = paddingLeft
                rowHeight = 0
            }
            if (x > paddingLeft) x += hGapPx
            child.layout(x, y, x + cw, y + ch)
            x += cw
            rowHeight = max(rowHeight, ch)
        }
    }
}
