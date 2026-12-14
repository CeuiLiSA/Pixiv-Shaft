package ceui.pixiv.ui.artlist

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import ceui.pixiv.utils.playToggleHaptic
import ceui.pixiv.witstudio.haptic.WitHaptics
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.transformer.CpuBlurTransformation
import ceui.lisa.utils.GlideUtil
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
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.google.android.material.tabs.TabLayout
import kotlin.math.abs

internal const val ARTLIST_SHEET_OVERLAP_DP = 20
internal const val ARTLIST_SHEET_CORNER_DP = 26
internal const val ARTLIST_CONTENT_MAX_WIDTH_DP = 720
internal const val ARTLIST_HERO_TOP_GAP_DP = 8
internal const val ARTLIST_HERO_BOTTOM_GAP_DP = 18

internal class ArtlistWorksHeaderBinding(
    private val view: ArtlistWorksHeaderView,
) : ViewBinding {
    override fun getRoot(): ArtlistWorksHeaderView = view
}

internal data class ArtlistHeroState(
    val list: Artlist,
    val insights: ArtlistDetailInsights,
    val isOwner: Boolean,
    val ownerAvatarUrl: String?,
    val ownerCommunity: UserCommunitySummary?,
    val followingOwner: Boolean?,
    val followBusy: Boolean,
)

internal interface ArtlistHeroCallbacks {
    fun onCoverClick()
    fun onCopyLinkClick()
    fun onQuickActionClick()
    fun onCuratorClick()
    fun onFollowCuratorClick()
    fun onGroupClick() = Unit
}

internal data class ArtlistStickyTabState(
    val workCount: Int,
    val commentCount: Int,
    val activeTab: ArtlistDetailTab,
    val hasWorks: Boolean,
)

internal data class ArtlistWorksHeaderState(
    val list: Artlist,
    val insights: ArtlistDetailInsights,
    val displayedWorkCount: Int,
    val typeFilter: ArtlistWorkTypeFilter,
    val selectedTag: String?,
    val selectedArtistId: Long?,
    val descriptionExpanded: Boolean,
    val isOwner: Boolean = false,
)

internal interface ArtlistWorksHeaderCallbacks {
    fun onToggleDescription()
    fun onArtistClick(artist: ArtlistArtistStat)
    fun onArtistLongClick(artist: ArtlistArtistStat)
    fun onOpenArtistProfile(uid: Long)
    fun onTagClick(tag: ArtlistTagStat)
    fun onTagLongClick(tag: ArtlistTagStat)
    fun onSearchTagClick(tagName: String)
    fun onSelectTypeFilter(filter: ArtlistWorkTypeFilter)
    fun onClearFilters()
    fun onSeeAllOverview()
    fun onQuickAddBookmarks() = Unit
}

/**
 * Full-bleed atmospheric Hero stage hosted as Child 0 of [com.google.android.material.appbar.AppBarLayout]
 * (`scroll|exitUntilCollapsed`). Its `minimumHeight` is kept equal to `toolbarHeightPx + ARTLIST_SHEET_OVERLAP_DP`
 * so the overlapping curved [ArtlistStickyTabBarView] (with `-ARTLIST_SHEET_OVERLAP_DP` topMargin) pins
 * flush against the exact bottom edge of the floating top toolbar.
 */
internal class ArtlistHeroView(
    context: Context,
    private val glide: RequestManager,
) : FrameLayout(context) {

    private val palette = V3Palette.from(context)
    private val overlapPx = context.dp(ARTLIST_SHEET_OVERLAP_DP)
    private var appliedToolbarHeightPx = -1
    private var boundCoverUrl: String? = UNSET_KEY
    private var boundAvatarUrl: String? = UNSET_KEY
    private var lastSavedState: Boolean? = null
    private var pendingBackdropTask: Runnable? = null

    private val heroBackdrop = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = artlistHeroFallbackDrawable(palette.primary)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val heroScrim = View(context).apply {
        background = artlistHeroScrimDrawable(palette.primary)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val heroContent = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(16), context.dp(60), context.dp(16), overlapPx + context.dp(ARTLIST_HERO_BOTTOM_GAP_DP))
    }

    // Stacked cover deck
    private val stackBack2 = View(context).apply {
        background = shape(context.dpF(16f), 0x26FFFFFF, 0x24FFFFFF, context.hairlinePx())
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isVisible = false
    }
    private val stackBack1 = View(context).apply {
        background = shape(context.dpF(18f), 0x3BFFFFFF, 0x2EFFFFFF, context.hairlinePx())
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isVisible = false
    }
    private val coverImage = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val coverPlaceholderIcon = ImageView(context).apply {
        setImageResource(R.drawable.ic_collections_black_24dp)
        imageTintList = ColorStateList.valueOf(0x99FFFFFF.toInt())
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val coverBorder = View(context).apply {
        background = shape(context.dpF(20f), Color.TRANSPARENT, 0x4DFFFFFF, context.dp(1).coerceAtLeast(2))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val coverCountBadge = context.label("", 10.5f, 700, Color.WHITE).apply {
        fontFeatureSettings = "tnum"
        gravity = Gravity.CENTER
        setPadding(context.dp(7), context.dp(3), context.dp(7), context.dp(3))
        background = shape(context.dpF(99f), 0xA8090D16.toInt(), 0x33FFFFFF, context.hairlinePx())
        maxLines = 1
    }
    private val coverFrame = FrameLayout(context).apply {
        background = shape(context.dpF(20f), 0x33000000)
        clipToOutline = true
        elevation = context.dpF(6f)
        addView(coverImage, LayoutParams(-1, -1))
        addView(coverPlaceholderIcon, LayoutParams(context.dp(34), context.dp(34), Gravity.CENTER))
        addView(coverBorder, LayoutParams(-1, -1))
        addView(
            coverCountBadge,
            LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = context.dp(6)
                bottomMargin = context.dp(6)
            },
        )
    }
    private val coverDeck = FrameLayout(context).apply {
        isClickable = true
        isFocusable = true
        pressScale(0.95f)
        addView(stackBack2, LayoutParams(context.dp(72), context.dp(72), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        addView(
            stackBack1,
            LayoutParams(context.dp(84), context.dp(84), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = context.dp(4)
            },
        )
        addView(
            coverFrame,
            LayoutParams(context.dp(96), context.dp(96), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = context.dp(8)
            },
        )
    }

    // Identity right column
    private val titleView = context.label("", 20f, 700, Color.WHITE).apply {
        lineHeightRatio(1.24f)
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        if (Build.VERSION.SDK_INT >= 29) breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
        setShadowLayer(context.dpF(4f), 0f, context.dpF(1.5f), 0x55000000)
    }
    private val idPillText = context.label("", 11f, 600, 0xF2FFFFFF.toInt()).apply {
        fontFeatureSettings = "tnum"
        letterSpacing = 0.04f
        maxLines = 1
    }
    private val idPill = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
        background = context.ripple(
            shape(context.dpF(999f), 0x2BFFFFFF, 0x36FFFFFF, context.hairlinePx()),
            shape(context.dpF(999f), Color.WHITE),
        )
        isClickable = true
        isFocusable = true
        pressScale(0.95f)
        addView(idPillText, LinearLayout.LayoutParams(-2, -2))
        addView(
            ImageView(context).apply {
                setImageResource(R.drawable.chat_ic_content_copy)
                imageTintList = ColorStateList.valueOf(0xD9FFFFFF.toInt())
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(context.dp(12), context.dp(12)).apply { marginStart = context.dp(5) },
        )
    }
    private val nsfwPill = context.label(
        context.getString(R.string.artlist_badge_nsfw),
        10.5f,
        700,
        ArtlistRoseAccent.glassBadgeText(),
    ).apply {
        letterSpacing = 0.04f
        maxLines = 1
        setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
        background = shape(
            context.dpF(999f),
            ArtlistRoseAccent.glassBadgeFill(),
            ArtlistRoseAccent.glassBadgeStroke(),
            context.hairlinePx(),
        )
        isVisible = false
    }
    private val groupPill = context.label("", 11f, 600, Color.WHITE).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(context.dp(9), context.dp(4), context.dp(9), context.dp(4))
        isClickable = true
        isFocusable = true
        pressScale(0.95f)
        isVisible = false
    }
    private val updatedText = context.label("", 11.5f, 500, 0xD9FFFFFF.toInt()).apply {
        setPadding(0, context.dp(4), 0, context.dp(4))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val metricsText = context.label("", 13f, 500, 0xE6FFFFFF.toInt()).apply {
        fontFeatureSettings = "tnum"
        lineHeightRatio(1.35f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val quickActionCircle = FrameLayout(context).apply {
        background = shape(context.dpF(999f), 0x2EFFFFFF, 0x40FFFFFF, context.hairlinePx())
    }
    private val quickActionIcon = ImageView(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val quickActionBtn = FrameLayout(context).apply {
        minimumWidth = context.dp(48)
        minimumHeight = context.dp(48)
        isClickable = true
        isFocusable = true
        pressScale(0.90f)
        quickActionCircle.addView(quickActionIcon, LayoutParams(context.dp(20), context.dp(20), Gravity.CENTER))
        addView(quickActionCircle, LayoutParams(context.dp(40), context.dp(40), Gravity.CENTER))
    }

    // Frosted curator strip
    private val curatorMonogram = context.label("", 14f, 700, Color.WHITE).apply {
        gravity = Gravity.CENTER
        background = shape(context.dpF(999f), V3Palette.withAlpha(palette.primary, 0.72f))
    }
    private val curatorAvatar = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = shape(context.dpF(999f), Color.TRANSPARENT)
        clipToOutline = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val curatorAvatarRing = FrameLayout(context).apply {
        background = shape(context.dpF(999f), Color.TRANSPARENT, 0x66FFFFFF, context.dp(1).coerceAtLeast(2))
        setPadding(context.dp(2), context.dp(2), context.dp(2), context.dp(2))
        addView(curatorMonogram, LayoutParams(-1, -1))
        addView(curatorAvatar, LayoutParams(-1, -1))
    }
    private val curatorName = context.label("", 13.5f, 600, Color.WHITE).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    @VisibleForTesting
    internal val curatorRoleBadge: TextView = context.label(
        context.getString(R.string.artlist_detail_curator_badge),
        10f,
        700,
        0xF0FFFFFF.toInt(),
    ).apply {
        gravity = Gravity.CENTER
        setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
        background = shape(context.dpF(99f), 0x2BFFFFFF)
        maxLines = 1
    }
    private val curatorSubtitle = context.label("", 11.5f, 500, 0xCCFFFFFF.toInt()).apply {
        fontFeatureSettings = "tnum"
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val curatorFollowPill = context.label("", 12f, 600, Color.WHITE).apply {
        gravity = Gravity.CENTER
        minHeight = context.dp(48)
        maxWidth = context.dp(120)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(context.dp(12), context.dp(4), context.dp(12), context.dp(4))
        isClickable = true
        isFocusable = true
        pressScale(0.94f)
        isVisible = false
    }
    private val curatorChevron = ImageView(context).apply {
        setImageResource(R.drawable.ic_v3_chevron_24)
        imageTintList = ColorStateList.valueOf(0xCCFFFFFF.toInt())
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    @VisibleForTesting
    internal val curatorStrip: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(54)
        setPadding(context.dp(12), context.dp(8), context.dp(10), context.dp(8))
        background = context.ripple(
            shape(context.dpF(18f), 0x24FFFFFF, 0x33FFFFFF, context.hairlinePx()),
            shape(context.dpF(18f), Color.WHITE),
        )
        isClickable = true
        isFocusable = true
        pressScale(0.98f)
    }

    init {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        val identityRight = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleView, LinearLayout.LayoutParams(-1, -2))
            val handleRow = ArtlistWrapLayout(context, hGapPx = context.dp(7), vGapPx = context.dp(5)).apply {
                addView(idPill, ViewGroup.LayoutParams(-2, -2))
                addView(nsfwPill, ViewGroup.LayoutParams(-2, -2))
                addView(groupPill, ViewGroup.LayoutParams(-2, -2))
                addView(updatedText, ViewGroup.LayoutParams(-2, -2))
            }
            addView(handleRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
            val metricsRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(metricsText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = context.dp(6) })
                addView(quickActionBtn, LinearLayout.LayoutParams(-2, -2))
            }
            addView(metricsRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(4) })
        }

        val identityRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            addView(coverDeck, LinearLayout.LayoutParams(context.dp(96), context.dp(104)))
            addView(
                identityRight,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    marginStart = context.dp(14)
                    topMargin = context.dp(4)
                },
            )
        }

        // Keep the role badge as a direct child of curatorStrip (gravity = CENTER_VERTICAL) so
        // it sits vertically centered alongside the avatar, metadata block, and chevron/follow pill.
        val curatorMetaCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(curatorName, LinearLayout.LayoutParams(-1, -2))
            addView(curatorSubtitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(2) })
        }
        curatorStrip.addView(curatorAvatarRing, LinearLayout.LayoutParams(context.dp(36), context.dp(36)))
        curatorStrip.addView(
            curatorMetaCol,
            LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = context.dp(10)
                marginEnd = context.dp(8)
            },
        )
        curatorStrip.addView(
            curatorRoleBadge,
            LinearLayout.LayoutParams(-2, -2).apply {
                marginEnd = context.dp(6)
            },
        )
        curatorStrip.addView(curatorFollowPill, LinearLayout.LayoutParams(-2, -2))
        curatorStrip.addView(curatorChevron, LinearLayout.LayoutParams(context.dp(18), context.dp(18)))

        heroContent.addView(identityRow, LinearLayout.LayoutParams(-1, -2))
        heroContent.addView(curatorStrip, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(14) })

        addView(heroBackdrop, LayoutParams(-1, -1))
        addView(heroScrim, LayoutParams(-1, -1))
        addView(heroContent, LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val fullWidth = MeasureSpec.getSize(widthMeasureSpec)
        val capped = minOf(fullWidth, context.dp(ARTLIST_CONTENT_MAX_WIDTH_DP))
        if (heroContent.layoutParams.width != capped) {
            heroContent.layoutParams.width = capped
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    /**
     * Synchronizes both top breathing room and collapsed `minimumHeight` with the exact measured
     * height of the floating top toolbar (C).
     */
    fun applyTopToolbarHeight(toolbarHeightPx: Int) {
        val clamped = toolbarHeightPx.coerceAtLeast(context.dp(52))
        if (appliedToolbarHeightPx == clamped) return
        appliedToolbarHeightPx = clamped
        heroContent.updatePadding(top = clamped + context.dp(ARTLIST_HERO_TOP_GAP_DP))
        val targetMinHeight = clamped + overlapPx
        if (minimumHeight != targetMinHeight) {
            minimumHeight = targetMinHeight
            requestLayout()
        }
    }

    fun setCollapseVisualProgress(progress: Float) {
        val clamped = progress.coerceIn(0f, 1f)
        val targetAlpha = if (clamped <= 0.72f) {
            1f
        } else {
            (1f - (clamped - 0.72f) / 0.28f).coerceIn(0f, 1f)
        }
        if (abs(heroContent.alpha - targetAlpha) > 0.004f) {
            heroContent.alpha = targetAlpha
        }
    }

    fun bind(state: ArtlistHeroState, callbacks: ArtlistHeroCallbacks) {
        val list = state.list
        val insights = state.insights

        stackBack1.isVisible = list.workCount >= 2
        stackBack2.isVisible = list.workCount >= 3
        coverCountBadge.text = if (list.workCount > 0) {
            list.workCount.toString()
        } else {
            context.getString(R.string.artlist_detail_public_tag)
        }
        coverDeck.setOnClickListener { callbacks.onCoverClick() }

        val coverModel = artlistCoverModel(list)
            ?: insights.mosaicCovers.firstOrNull()?.let(GlideUtil::getUrl)
        val coverKey = artlistCoverKey(coverModel)
        if (boundCoverUrl != coverKey) {
            boundCoverUrl = coverKey
            bindHeroCover(coverModel, coverKey)
        }

        titleView.text = list.name
        idPillText.text = context.getString(R.string.artlist_detail_id_badge, list.id)
        idPill.setOnClickListener {
            WitHaptics.tick(it)
            callbacks.onCopyLinkClick()
        }
        nsfwPill.isVisible = list.isNsfw
        val groupLabel = list.groupName?.takeIf { it.isNotBlank() }
        val canOrganize = state.isOwner || list.saved
        groupPill.isVisible = groupLabel != null
        if (groupLabel != null) {
            groupPill.text = groupLabel
            val bg = if (list.groupNsfw) {
                groupPill.setTextColor(ArtlistRoseAccent.glassBadgeText())
                shape(context.dpF(999f), 0x4CE11D48, 0x80FB7185.toInt(), context.hairlinePx())
            } else {
                groupPill.setTextColor(Color.WHITE)
                shape(context.dpF(999f), 0x36FFFFFF, 0x52FFFFFF, context.hairlinePx())
            }
            groupPill.background = if (canOrganize) {
                context.ripple(bg, shape(context.dpF(999f), Color.WHITE))
            } else {
                bg
            }
            groupPill.isClickable = canOrganize
            groupPill.setOnClickListener(
                if (canOrganize) {
                    View.OnClickListener { v ->
                        WitHaptics.tick(v)
                        callbacks.onGroupClick()
                    }
                } else {
                    null
                },
            )
        }
        val ts = if (list.updatedAt > 0L) list.updatedAt else list.createdAt
        val rel = formatArtlistRelativeTime(context, ts)
        updatedText.isVisible = rel.isNotBlank()
        if (updatedText.isVisible) {
            updatedText.text = context.getString(R.string.artlist_detail_updated_ago, rel)
        }
        metricsText.text = buildMetricsText(list, insights)

        bindQuickAction(state, callbacks)
        bindCuratorStrip(state, callbacks)
    }

    private fun bindHeroCover(coverModel: Any?, coverKey: String?) {
        pendingBackdropTask?.let(heroBackdrop::removeCallbacks)
        pendingBackdropTask = null
        if (coverModel == null) {
            glide.clear(coverImage)
            glide.clear(heroBackdrop)
            coverImage.setImageDrawable(null)
            coverPlaceholderIcon.isVisible = true
            heroBackdrop.setImageDrawable(null)
            heroBackdrop.background = artlistHeroFallbackDrawable(palette.primary)
            heroScrim.background = artlistHeroScrimDrawable(palette.primary)
            return
        }
        coverPlaceholderIcon.isVisible = false
        glide.clear(heroBackdrop)
        heroBackdrop.setImageDrawable(null)
        heroBackdrop.background = artlistHeroFallbackDrawable(palette.primary)
        glide.asBitmap()
            .load(coverModel)
            .centerCrop()
            .placeholder(ColorDrawable(0x22000000))
            .listener(object : RequestListener<Bitmap> {
                override fun onLoadFailed(
                    e: GlideException?,
                    model: Any?,
                    target: Target<Bitmap>,
                    isFirstResource: Boolean,
                ): Boolean = false

                override fun onResourceReady(
                    resource: Bitmap,
                    model: Any,
                    target: Target<Bitmap>?,
                    dataSource: DataSource,
                    isFirstResource: Boolean,
                ): Boolean {
                    val accent = extractCoverAccentColor(resource, palette.primary)
                    heroScrim.background = artlistHeroScrimDrawable(accent)
                    // Load blurred backdrop only after the cover fetch completes so Glide hits
                    // its disk cache instead of issuing two parallel downloads for the same URL.
                    pendingBackdropTask?.let(heroBackdrop::removeCallbacks)
                    val task = Runnable {
                        pendingBackdropTask = null
                        if (boundCoverUrl != coverKey) return@Runnable
                        glide.load(coverModel)
                            .transform(CpuBlurTransformation(HERO_BLUR_RADIUS, HERO_BLUR_SAMPLING))
                            .into(heroBackdrop)
                    }
                    pendingBackdropTask = task
                    heroBackdrop.post(task)
                    return false
                }
            })
            .into(coverImage)
    }

    private fun buildMetricsText(list: Artlist, insights: ArtlistDetailInsights): CharSequence {
        val sb = SpannableStringBuilder()
        fun appendStat(num: String, suffix: String) {
            if (sb.isNotEmpty()) sb.append("  ·  ")
            val start = sb.length
            sb.append(num)
            sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(Color.WHITE), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append(" ")
            sb.append(suffix)
        }
        appendStat(list.workCount.toString(), context.getString(R.string.artlist_detail_unit_works))
        appendStat(list.saveCount.toString(), context.getString(R.string.artlist_detail_unit_saves))
        if (insights.distinctArtistCount > 0) {
            appendStat(insights.distinctArtistCount.toString(), context.getString(R.string.artlist_detail_unit_artists))
        }
        return sb
    }

    private fun bindQuickAction(state: ArtlistHeroState, callbacks: ArtlistHeroCallbacks) {
        if (state.isOwner) {
            quickActionBtn.contentDescription = context.getString(R.string.artlist_edit)
            quickActionCircle.background = shape(context.dpF(999f), 0x2EFFFFFF, 0x45FFFFFF, context.hairlinePx())
            quickActionIcon.setImageResource(R.drawable.ic_collections_black_24dp)
            quickActionIcon.imageTintList = ColorStateList.valueOf(Color.WHITE)
            lastSavedState = null
        } else {
            val saved = state.list.saved
            quickActionBtn.contentDescription = context.getString(
                if (saved) R.string.artlist_collected else R.string.artlist_collect,
            )
            if (saved) {
                quickActionCircle.background = shape(context.dpF(999f), 0x4DF43F5E, 0x80FB7185.toInt(), context.hairlinePx())
                quickActionIcon.setImageResource(R.drawable.ic_favorite_black_24dp)
                quickActionIcon.imageTintList = ColorStateList.valueOf(0xFFFF6B81.toInt())
                if (lastSavedState == false && motionEnabled()) {
                    quickActionIcon.animate().cancel()
                    quickActionIcon.scaleX = 0.72f
                    quickActionIcon.scaleY = 0.72f
                    quickActionIcon.animate().scaleX(1.18f).scaleY(1.18f).setDuration(140)
                        .withEndAction {
                            quickActionIcon.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
                        }.start()
                }
            } else {
                quickActionCircle.background = shape(context.dpF(999f), 0x2EFFFFFF, 0x45FFFFFF, context.hairlinePx())
                quickActionIcon.setImageResource(R.drawable.ic_favorite_border_black_24dp)
                quickActionIcon.imageTintList = ColorStateList.valueOf(Color.WHITE)
            }
            lastSavedState = saved
        }
        quickActionBtn.setOnClickListener {
            if (state.isOwner) {
                WitHaptics.selection(it)
            } else {
                playToggleHaptic(it, !state.list.saved)
            }
            callbacks.onQuickActionClick()
        }
    }

    private fun bindCuratorStrip(state: ArtlistHeroState, callbacks: ArtlistHeroCallbacks) {
        val list = state.list
        val displayName = list.ownerName.ifBlank { context.getString(R.string.artlist_creator_uid, list.uid) }
        curatorName.text = displayName
        curatorMonogram.text = curatorInitial(displayName)

        val avatarUrl = state.ownerAvatarUrl
        if (boundAvatarUrl != avatarUrl) {
            boundAvatarUrl = avatarUrl
            if (avatarUrl.isNullOrBlank()) {
                glide.clear(curatorAvatar)
                curatorAvatar.setImageDrawable(null)
                curatorAvatar.isVisible = false
                curatorMonogram.isVisible = true
            } else {
                curatorAvatar.isVisible = true
                curatorMonogram.isVisible = true
                glide.load(GlideUtil.getUrl(avatarUrl))
                    .circleCrop()
                    .into(curatorAvatar)
            }
        }

        curatorSubtitle.text = formatCuratorSubtitle(state.ownerCommunity)

        val showFollow = state.followingOwner != null
        curatorFollowPill.isVisible = showFollow
        curatorChevron.isVisible = !showFollow
        if (showFollow) {
            val following = state.followingOwner == true
            curatorFollowPill.isEnabled = !state.followBusy
            curatorFollowPill.alpha = if (state.followBusy) 0.55f else 1f
            val pillBg = if (following) {
                shape(context.dpF(999f), 0x24FFFFFF, 0x38FFFFFF, context.hairlinePx())
            } else {
                shape(context.dpF(999f), 0xE6FFFFFF.toInt())
            }
            curatorFollowPill.background = ZeroPaddingInsetDrawable(pillBg, 0, context.dp(9), 0, context.dp(9))
            curatorFollowPill.setTextColor(if (following) 0xEBFFFFFF.toInt() else 0xFF141720.toInt())
            curatorFollowPill.setText(
                if (following) R.string.community_followed_short else R.string.community_follow_short,
            )
            curatorFollowPill.setOnClickListener {
                if (!state.followBusy) callbacks.onFollowCuratorClick()
            }
        }

        curatorStrip.setOnClickListener { callbacks.onCuratorClick() }
    }

    private fun formatCuratorSubtitle(summary: UserCommunitySummary?): String {
        if (summary == null || summary.degraded) {
            return context.getString(R.string.artlist_detail_curator_profile_hint)
        }
        val parts = ArrayList<String>(3)
        if (summary.artlistCount > 0) {
            parts.add(context.getString(R.string.artlist_detail_curator_lists_count, summary.artlistCount))
        }
        if (summary.artlistSaveTotal > 0) {
            parts.add(context.getString(R.string.artlist_detail_curator_saves_count, formatCompactMetric(summary.artlistSaveTotal.toLong())))
        }
        if (summary.followerCount > 0) {
            parts.add(context.getString(R.string.artlist_detail_curator_followers_count, formatCompactMetric(summary.followerCount.toLong())))
        }
        return if (parts.isEmpty()) {
            context.getString(R.string.artlist_detail_curator_profile_hint)
        } else {
            parts.joinToString(" · ")
        }
    }

    fun recycle() {
        pendingBackdropTask?.let(heroBackdrop::removeCallbacks)
        pendingBackdropTask = null
        boundCoverUrl = UNSET_KEY
        boundAvatarUrl = UNSET_KEY
        glide.clear(coverImage)
        glide.clear(heroBackdrop)
        glide.clear(curatorAvatar)
    }

    companion object {
        private const val UNSET_KEY = "__unset__"
        private const val HERO_BLUR_RADIUS = 22
        private const val HERO_BLUR_SAMPLING = 4
    }
}

/**
 * Curved V3 sheet cap + real Material [TabLayout] + trailing slideshow pill, hosted as the
 * pinned non-scrolling Child 1 of [com.google.android.material.appbar.AppBarLayout].
 *
 * When expanded, its 26dp top corners sit over the blurred Hero backdrop; as the Hero collapses,
 * its top corners smoothly flatten to 0dp and pin seamlessly against the exact bottom of the C toolbar.
 */
internal class ArtlistStickyTabBarView(
    context: Context,
) : LinearLayout(context) {

    private val palette = V3Palette.from(context)
    private val maxCornerRadiusPx = context.dpF(ARTLIST_SHEET_CORNER_DP.toFloat())
    @VisibleForTesting
    internal var currentCornerRadiusPx: Float = maxCornerRadiusPx
        private set

    private val sheetBackground = GradientDrawable().apply {
        setColor(context.color(R.color.v3_bg))
        cornerRadii = floatArrayOf(
            maxCornerRadiusPx,
            maxCornerRadiusPx,
            maxCornerRadiusPx,
            maxCornerRadiusPx,
            0f,
            0f,
            0f,
            0f,
        )
    }

    // Custom views for the 3 TabLayout tabs (Works / Overview / Comments)
    private val tabWorksLabel = context.label(
        context.getString(R.string.artlist_detail_tab_works),
        15f,
        700,
        context.color(R.color.v3_text_1),
    ).apply { maxLines = 1 }
    private val tabWorksCount = context.label("", 11f, 700, palette.textAccent).apply {
        fontFeatureSettings = "tnum"
        gravity = Gravity.CENTER
        setPadding(context.dp(7), context.dp(2), context.dp(7), context.dp(2))
        background = shape(context.dpF(99f), palette.alpha15)
        maxLines = 1
        isVisible = false
    }
    private val tabWorksCustomView = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(tabWorksLabel, LayoutParams(-2, -2))
        addView(tabWorksCount, LayoutParams(-2, -2).apply { marginStart = context.dp(6) })
    }

    private val tabOverviewLabel = context.label(
        context.getString(R.string.artlist_detail_tab_overview),
        15f,
        500,
        context.color(R.color.v3_text_2),
    ).apply {
        gravity = Gravity.CENTER
        maxLines = 1
    }

    private val tabCommentsLabel = context.label(
        context.getString(R.string.artlist_detail_tab_comments),
        15f,
        500,
        context.color(R.color.v3_text_2),
    ).apply { maxLines = 1 }
    private val tabCommentsCount = context.label("", 11f, 700, palette.textAccent).apply {
        fontFeatureSettings = "tnum"
        gravity = Gravity.CENTER
        setPadding(context.dp(7), context.dp(2), context.dp(7), context.dp(2))
        background = shape(context.dpF(99f), palette.alpha15)
        maxLines = 1
        isVisible = false
    }
    private val tabCommentsCustomView = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(tabCommentsLabel, LayoutParams(-2, -2))
        addView(tabCommentsCount, LayoutParams(-2, -2).apply { marginStart = context.dp(6) })
    }

    val tabLayout: TabLayout = (LayoutInflater.from(context).inflate(
        R.layout.view_artlist_tab_layout,
        this,
        false,
    ) as TabLayout).apply {
        val gradient = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(palette.primary, palette.scrollProgressMid),
        ).apply {
            cornerRadius = context.dpF(99f)
            setSize(-1, context.dp(3))
        }
        setSelectedTabIndicator(InsetDrawable(gradient, context.dp(4), 0, context.dp(4), 0))
        setSelectedTabIndicatorColor(Color.TRANSPARENT)
        tabRippleColor = ColorStateList.valueOf(palette.alpha20)
    }

    private val slideshowBtn = context.label(
        context.getString(R.string.artlist_detail_slideshow),
        12.5f,
        600,
        palette.textAccent,
    ).apply {
        gravity = Gravity.CENTER
        minHeight = context.dp(48)
        setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
        val pill = palette.pillSecondary(context.dpF(999f), context.hairlinePx())
        background = ZeroPaddingInsetDrawable(
            context.ripple(pill, shape(context.dpF(999f), Color.WHITE)),
            0,
            context.dp(8),
            0,
            context.dp(8),
        )
        ContextCompat.getDrawable(context, R.drawable.ic_baseline_play_arrow_24)?.mutate()?.let { icon ->
            icon.setTint(palette.textAccent)
            icon.setBounds(0, 0, context.dp(16), context.dp(16))
            setCompoundDrawablesRelative(icon, null, null, null)
            compoundDrawablePadding = context.dp(3)
        }
        isClickable = true
        isFocusable = true
        pressScale(0.95f)
        isVisible = false
    }

    private val tabBarRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(6), context.dp(6), context.dp(12), 0)
        addView(tabLayout, LayoutParams(0, context.dp(48), 1f))
        addView(slideshowBtn, LayoutParams(-2, -2).apply { marginStart = context.dp(6) })
    }

    private val tabDivider = View(context).apply {
        setBackgroundColor(palette.cardHairline)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        orientation = VERTICAL
        background = sheetBackground
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        addView(tabBarRow, LayoutParams(-1, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
        addView(tabDivider, LayoutParams(-1, context.hairlinePx()))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val fullWidth = MeasureSpec.getSize(widthMeasureSpec)
        val capped = minOf(fullWidth, context.dp(ARTLIST_CONTENT_MAX_WIDTH_DP))
        if (tabBarRow.layoutParams.width != capped) {
            tabBarRow.layoutParams.width = capped
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    /** Configures each tab created by [com.google.android.material.tabs.TabLayoutMediator]. */
    fun configureTab(tab: TabLayout.Tab, position: Int) {
        val kind = ArtlistDetailTab.entries.getOrElse(position) { ArtlistDetailTab.WORKS }
        val custom: View = when (kind) {
            ArtlistDetailTab.WORKS -> tabWorksCustomView
            ArtlistDetailTab.OVERVIEW -> tabOverviewLabel
            ArtlistDetailTab.COMMENTS -> tabCommentsCustomView
        }
        (custom.parent as? ViewGroup)?.removeView(custom)
        tab.customView = custom
        tab.contentDescription = when (kind) {
            ArtlistDetailTab.WORKS -> context.getString(R.string.artlist_detail_tab_works)
            ArtlistDetailTab.OVERVIEW -> context.getString(R.string.artlist_detail_tab_overview)
            ArtlistDetailTab.COMMENTS -> context.getString(R.string.artlist_detail_tab_comments)
        }
        tab.view.minimumWidth = 0
        tab.view.setPaddingRelative(context.dp(12), 0, context.dp(12), 0)
    }

    fun bind(state: ArtlistStickyTabState, onSlideshowClick: () -> Unit) {
        tabWorksCount.text = state.workCount.toString()
        tabWorksCount.isVisible = state.workCount > 0
        tabCommentsCount.text = state.commentCount.toString()
        tabCommentsCount.isVisible = state.commentCount > 0

        val worksActive = state.activeTab == ArtlistDetailTab.WORKS
        val overviewActive = state.activeTab == ArtlistDetailTab.OVERVIEW
        val commentsActive = state.activeTab == ArtlistDetailTab.COMMENTS

        tabWorksLabel.typeface = context.v3Font(if (worksActive) 700 else 500)
        tabWorksLabel.setTextColor(context.color(if (worksActive) R.color.v3_text_1 else R.color.v3_text_2))

        tabOverviewLabel.typeface = context.v3Font(if (overviewActive) 700 else 500)
        tabOverviewLabel.setTextColor(context.color(if (overviewActive) R.color.v3_text_1 else R.color.v3_text_2))

        tabCommentsLabel.typeface = context.v3Font(if (commentsActive) 700 else 500)
        tabCommentsLabel.setTextColor(context.color(if (commentsActive) R.color.v3_text_1 else R.color.v3_text_2))

        slideshowBtn.isVisible = worksActive && state.hasWorks
        slideshowBtn.setOnClickListener { onSlideshowClick() }
    }

    /**
     * Smoothly flattens the 26dp rounded top sheet corners into 0dp right as the tab bar reaches
     * the pinned toolbar bottom so there are no dark hero corner cutouts when docked at line C.
     */
    fun setCornerCollapseProgress(progress: Float) {
        val clamped = progress.coerceIn(0f, 1f)
        val flattenT = ((clamped - 0.78f) / 0.22f).coerceIn(0f, 1f)
        val radius = maxCornerRadiusPx * (1f - flattenT)
        if (abs(radius - currentCornerRadiusPx) > 0.25f || (flattenT == 1f && currentCornerRadiusPx != 0f) || (flattenT == 0f && currentCornerRadiusPx != maxCornerRadiusPx)) {
            currentCornerRadiusPx = radius
            sheetBackground.cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
        }
    }
}

/**
 * Full-span showcase header modules rendered at position 0 of the Works tab inside ViewPager2:
 * Curator note peek -> Featured artists horizontal rail -> Top tags strip -> Works section header,
 * type filters, and active filter banner.
 */
internal class ArtlistWorksHeaderView(
    context: Context,
    private val glide: RequestManager,
) : FrameLayout(context) {

    private val palette = V3Palette.from(context)
    private var boundArtistsKey: Any? = null
    private var boundTagsKey: Any? = null
    private var boundTypeBarKey: Any? = null

    private val body = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }

    // Curator note peek card
    private val noteText = context.label("", 14f, 400, context.color(R.color.v3_text_1)).apply {
        lineHeightRatio(1.52f)
    }
    private val noteExpandHint = context.label("", 12f, 600, palette.textAccent).apply {
        isVisible = false
    }
    private val noteCard = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        background = context.ripple(context.card(18), shape(context.dpF(18f), Color.WHITE))
        setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
        isClickable = true
        isFocusable = true
        val bar = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(palette.primary, palette.scrollProgressMid),
            ).apply { cornerRadius = context.dpF(99f) }
        }
        addView(bar, LinearLayout.LayoutParams(context.dp(3), LinearLayout.LayoutParams.MATCH_PARENT).apply { marginEnd = context.dp(11) })
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(noteText, LinearLayout.LayoutParams(-1, -2))
            addView(noteExpandHint, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(6) })
        }
        addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))
        isVisible = false
    }

    // Featured artists horizontal rail
    private val artistsSection = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isVisible = false
    }
    private val artistsHeaderHost = FrameLayout(context)
    private val artistsAdapter = ArtistRailAdapter()
    private val artistsRail = RecyclerView(context).apply {
        clipToPadding = false
        isNestedScrollingEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        itemAnimator = null
        setPadding(context.dp(16), context.dp(4), context.dp(16), context.dp(4))
        layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
        adapter = artistsAdapter
        addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                if (parent.getChildAdapterPosition(view) < state.itemCount - 1) {
                    outRect.right = context.dp(10)
                }
            }
        })
    }

    // Top tags horizontal strip
    private val tagsSection = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isVisible = false
    }
    private val tagsHeaderHost = FrameLayout(context)
    private val tagsChipRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(16), 0, context.dp(16), 0)
    }
    private val tagsScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(tagsChipRow, LayoutParams(-2, -2))
    }

    // Works section header + type filters + active filter bar
    private val worksBarSection = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isVisible = false
    }
    private val worksHeaderHost = FrameLayout(context)
    private val typeFilterRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(16), 0, context.dp(16), 0)
    }
    private val typeFilterScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(typeFilterRow, LayoutParams(-2, -2))
    }
    private val typeFilterHost = ArtlistHorizontalScrollGuard(context, typeFilterScroll).apply {
        isVisible = false
    }
    private val activeFilterSummary = context.label("", 12.5f, 600, palette.textAccent).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val activeFilterJump = context.label("", 12f, 600, palette.textAccent).apply {
        gravity = Gravity.CENTER
        minHeight = context.dp(40)
        setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
        background = context.ripple(shape(context.dpF(999f), palette.alpha15), shape(context.dpF(999f), Color.WHITE))
        isClickable = true
        isFocusable = true
        pressScale(0.95f)
        isVisible = false
    }
    private val activeFilterClear = context.label(context.getString(R.string.artlist_detail_filter_clear), 12f, 600, context.color(R.color.v3_text_2)).apply {
        gravity = Gravity.CENTER
        minHeight = context.dp(40)
        setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
        background = context.ripple(
            shape(context.dpF(999f), context.color(R.color.v3_surface_2)),
            shape(context.dpF(999f), Color.WHITE),
        )
        isClickable = true
        isFocusable = true
        pressScale(0.95f)
    }
    private val activeFilterBanner = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(12), context.dp(6), context.dp(8), context.dp(6))
        background = shape(context.dpF(14f), palette.alpha08, palette.alpha20, context.hairlinePx())
        addView(activeFilterSummary, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = context.dp(8) })
        addView(activeFilterJump, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(6) })
        addView(activeFilterClear, LinearLayout.LayoutParams(-2, -2))
        isVisible = false
    }

    init {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        body.addView(
            noteCard,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(context.dp(16), context.dp(14), context.dp(16), 0)
            },
        )

        artistsSection.addView(
            artistsHeaderHost,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(context.dp(16), context.dp(10), context.dp(14), context.dp(2))
            },
        )
        artistsSection.addView(ArtlistHorizontalScrollGuard(context, artistsRail), LinearLayout.LayoutParams(-1, -2))
        body.addView(artistsSection, LinearLayout.LayoutParams(-1, -2))

        tagsSection.addView(
            tagsHeaderHost,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(context.dp(16), context.dp(8), context.dp(14), context.dp(2))
            },
        )
        tagsSection.addView(ArtlistHorizontalScrollGuard(context, tagsScroll), LinearLayout.LayoutParams(-1, -2))
        body.addView(tagsSection, LinearLayout.LayoutParams(-1, -2))

        worksBarSection.addView(
            worksHeaderHost,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(context.dp(16), context.dp(10), context.dp(14), context.dp(4))
            },
        )
        worksBarSection.addView(typeFilterHost, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(4) })
        worksBarSection.addView(
            activeFilterBanner,
            LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(context.dp(16), context.dp(4), context.dp(16), context.dp(4))
            },
        )
        body.addView(worksBarSection, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(8) })

        addView(body, LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val fullWidth = MeasureSpec.getSize(widthMeasureSpec)
        val capped = minOf(fullWidth, context.dp(ARTLIST_CONTENT_MAX_WIDTH_DP))
        if (body.layoutParams.width != capped) {
            body.layoutParams.width = capped
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun bind(state: ArtlistWorksHeaderState, callbacks: ArtlistWorksHeaderCallbacks) {
        val list = state.list
        val insights = state.insights

        // 1. Curator Note Peek
        val hasDesc = list.description.isNotBlank()
        noteCard.isVisible = hasDesc
        if (hasDesc) {
            noteText.text = list.description
            val expanded = state.descriptionExpanded
            noteText.maxLines = if (expanded) Int.MAX_VALUE else 3
            noteText.ellipsize = if (expanded) null else TextUtils.TruncateAt.END
            val mightTruncate = list.description.length > 72 || list.description.count { it == '\n' } >= 2
            noteExpandHint.isVisible = mightTruncate || expanded
            noteExpandHint.setText(if (expanded) R.string.artlist_detail_collapse else R.string.artlist_detail_expand)
            noteCard.setOnClickListener {
                if (mightTruncate || expanded) {
                    callbacks.onToggleDescription()
                } else {
                    callbacks.onSeeAllOverview()
                }
            }
        }

        // 2. Featured Artists Horizontal Rail
        val hasArtists = insights.topArtists.isNotEmpty()
        artistsSection.isVisible = hasArtists
        if (hasArtists) {
            artistsHeaderHost.removeAllViews()
            artistsHeaderHost.addView(
                context.artlistSectionHeader(
                    title = context.getString(R.string.artlist_detail_section_artists),
                    countText = context.getString(R.string.artlist_detail_artists_count_pill, insights.distinctArtistCount),
                    trailingText = context.getString(R.string.artlist_detail_see_all),
                    onTrailingClick = callbacks::onSeeAllOverview,
                ),
            )
            val displayedArtists = if (insights.isServerFull) insights.topArtists else insights.topArtists.take(12)
            val artistsKey = Pair(displayedArtists, state.selectedArtistId)
            if (boundArtistsKey != artistsKey) {
                boundArtistsKey = artistsKey
                artistsAdapter.submit(displayedArtists, state.selectedArtistId, callbacks)
            }
        }

        // 3. Top Tags Harmonized Multi-Hue Strip
        val hasTags = insights.topTags.isNotEmpty()
        tagsSection.isVisible = hasTags
        if (hasTags) {
            tagsHeaderHost.removeAllViews()
            tagsHeaderHost.addView(
                context.artlistSectionHeader(
                    title = context.getString(R.string.artlist_detail_section_tags),
                    trailingText = context.getString(R.string.artlist_detail_see_all),
                    onTrailingClick = callbacks::onSeeAllOverview,
                ),
            )
            val tagsKey = Pair(insights.topTags.take(12), state.selectedTag)
            if (boundTagsKey != tagsKey) {
                boundTagsKey = tagsKey
                rebuildTagChips(insights.topTags.take(12), state.selectedTag, callbacks)
            }
        }

        // 4. Works Section Bar + Type Filters + Active Filter Banner
        val showWorksBar = list.workCount > 0 || insights.loadedCount > 0
        worksBarSection.isVisible = showWorksBar
        if (showWorksBar) {
            val isFiltered = state.typeFilter != ArtlistWorkTypeFilter.ALL ||
                !state.selectedTag.isNullOrBlank() ||
                state.selectedArtistId != null
            val countPill = if (isFiltered) {
                "${state.displayedWorkCount} / ${insights.loadedCount}"
            } else {
                list.workCount.toString()
            }
            worksHeaderHost.removeAllViews()
            worksHeaderHost.addView(
                context.artlistSectionHeader(
                    title = context.getString(R.string.artlist_detail_section_works),
                    countText = countPill,
                    trailingText = if (state.isOwner) context.getString(R.string.artlist_quick_add_bookmarks) else null,
                    onTrailingClick = if (state.isOwner) callbacks::onQuickAddBookmarks else null,
                ),
            )

            val showTypeBar = insights.hasMultipleTypes || state.typeFilter != ArtlistWorkTypeFilter.ALL
            typeFilterHost.isVisible = showTypeBar
            if (showTypeBar) {
                val typeKey = listOf(insights.illustCount, insights.mangaCount, insights.ugoiraCount, state.typeFilter)
                if (boundTypeBarKey != typeKey) {
                    boundTypeBarKey = typeKey
                    rebuildTypeFilterPills(insights, state.typeFilter, callbacks)
                }
            }

            activeFilterBanner.isVisible = isFiltered
            if (isFiltered) {
                bindActiveFilterBanner(state, callbacks)
            }
        }
    }

    private fun rebuildTagChips(
        tags: List<ArtlistTagStat>,
        selectedTag: String?,
        callbacks: ArtlistWorksHeaderCallbacks,
    ) {
        tagsChipRow.removeAllViews()
        val pageBg = context.color(R.color.v3_bg)
        tags.forEachIndexed { index, tag ->
            val selected = selectedTag != null && selectedTag.equals(tag.name, ignoreCase = true)
            val colors = artlistTagChipColors(palette, pageBg, index, selected)
            val sb = SpannableStringBuilder().apply {
                append("# ")
                setSpan(ForegroundColorSpan(colors.hashColor), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val labelStart = length
                append(tag.displayLabel)
                setSpan(ForegroundColorSpan(colors.textColor), labelStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (tag.count > 1) {
                    val cStart = length
                    append("  ${tag.count}")
                    setSpan(ForegroundColorSpan(V3Palette.withAlpha(colors.textColor, 0.72f)), cStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            val chip = context.label(sb, 12.5f, 600, colors.textColor).apply {
                fontFeatureSettings = "tnum"
                gravity = Gravity.CENTER_VERTICAL
                minHeight = context.dp(48)
                maxLines = 1
                setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
                val pill = shape(context.dpF(999f), colors.fill, colors.stroke, context.hairlinePx())
                background = ZeroPaddingInsetDrawable(
                    context.ripple(pill, shape(context.dpF(999f), Color.WHITE)),
                    0,
                    context.dp(8),
                    0,
                    context.dp(8),
                )
                isClickable = true
                isFocusable = true
                pressScale(0.95f)
                setOnClickListener { callbacks.onTagClick(tag) }
                setOnLongClickListener {
                    WitHaptics.prepareLongClick(it)
                    callbacks.onTagLongClick(tag)
                    true
                }
            }
            tagsChipRow.addView(
                chip,
                LinearLayout.LayoutParams(-2, -2).apply {
                    if (index < tags.lastIndex) marginEnd = context.dp(8)
                },
            )
        }
    }

    private fun rebuildTypeFilterPills(
        insights: ArtlistDetailInsights,
        active: ArtlistWorkTypeFilter,
        callbacks: ArtlistWorksHeaderCallbacks,
    ) {
        typeFilterRow.removeAllViews()
        val entries = buildList {
            add(ArtlistWorkTypeFilter.ALL to context.getString(R.string.artlist_detail_type_all))
            if (insights.illustCount > 0 || active == ArtlistWorkTypeFilter.ILLUST) {
                add(ArtlistWorkTypeFilter.ILLUST to context.getString(R.string.artlist_detail_type_illust, insights.illustCount))
            }
            if (insights.mangaCount > 0 || active == ArtlistWorkTypeFilter.MANGA) {
                add(ArtlistWorkTypeFilter.MANGA to context.getString(R.string.artlist_detail_type_manga, insights.mangaCount))
            }
            if (insights.ugoiraCount > 0 || active == ArtlistWorkTypeFilter.UGOIRA) {
                add(ArtlistWorkTypeFilter.UGOIRA to context.getString(R.string.artlist_detail_type_ugoira, insights.ugoiraCount))
            }
        }
        entries.forEachIndexed { index, (filter, text) ->
            val selected = filter == active
            val fill = if (selected) palette.alpha20 else palette.alpha08
            val stroke = if (selected) palette.alpha30 else palette.alpha15
            val fg = if (selected) palette.textAccent else context.color(R.color.v3_text_2)
            val pill = context.label(text, 12.5f, if (selected) 700 else 500, fg).apply {
                fontFeatureSettings = "tnum"
                gravity = Gravity.CENTER
                minHeight = context.dp(44)
                setPadding(context.dp(13), context.dp(5), context.dp(13), context.dp(5))
                val bg = shape(context.dpF(999f), fill, stroke, context.hairlinePx())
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
                setOnClickListener { callbacks.onSelectTypeFilter(filter) }
            }
            typeFilterRow.addView(
                pill,
                LinearLayout.LayoutParams(-2, -2).apply {
                    if (index < entries.lastIndex) marginEnd = context.dp(8)
                },
            )
        }
    }

    private fun bindActiveFilterBanner(state: ArtlistWorksHeaderState, callbacks: ArtlistWorksHeaderCallbacks) {
        val parts = ArrayList<String>(3)
        val selectedArtist = state.selectedArtistId?.let { id ->
            state.insights.topArtists.firstOrNull { it.uid == id }
        }
        if (selectedArtist != null) {
            parts.add(selectedArtist.name)
        }
        if (!state.selectedTag.isNullOrBlank()) {
            val tagStat = state.insights.topTags.firstOrNull { it.name.equals(state.selectedTag, ignoreCase = true) }
            parts.add("#${tagStat?.displayLabel ?: state.selectedTag}")
        }
        if (state.typeFilter != ArtlistWorkTypeFilter.ALL) {
            parts.add(
                when (state.typeFilter) {
                    ArtlistWorkTypeFilter.ILLUST -> context.getString(R.string.artlist_detail_type_illust_short)
                    ArtlistWorkTypeFilter.MANGA -> context.getString(R.string.artlist_detail_type_manga_short)
                    ArtlistWorkTypeFilter.UGOIRA -> context.getString(R.string.artlist_detail_type_ugoira_short)
                    ArtlistWorkTypeFilter.ALL -> ""
                },
            )
        }
        activeFilterSummary.text = context.getString(
            R.string.artlist_detail_filter_summary,
            parts.joinToString(" · "),
        )
        when {
            selectedArtist != null -> {
                activeFilterJump.isVisible = true
                activeFilterJump.text = context.getString(R.string.artlist_detail_open_artist)
                activeFilterJump.setOnClickListener { callbacks.onOpenArtistProfile(selectedArtist.uid) }
            }
            !state.selectedTag.isNullOrBlank() -> {
                activeFilterJump.isVisible = true
                activeFilterJump.text = context.getString(R.string.artlist_detail_search_tag)
                activeFilterJump.setOnClickListener { callbacks.onSearchTagClick(state.selectedTag) }
            }
            else -> {
                activeFilterJump.isVisible = false
            }
        }
        activeFilterClear.setOnClickListener { callbacks.onClearFilters() }
    }

    fun recycle() {
        boundArtistsKey = null
        boundTagsKey = null
        boundTypeBarKey = null
    }

    private inner class ArtistRailAdapter : RecyclerView.Adapter<ArtistRailAdapter.Holder>() {
        private var items: List<ArtlistArtistStat> = emptyList()
        private var selectedUid: Long? = null
        private var callbacks: ArtlistWorksHeaderCallbacks? = null

        fun submit(
            newItems: List<ArtlistArtistStat>,
            selectedArtistId: Long?,
            cb: ArtlistWorksHeaderCallbacks,
        ) {
            items = newItems
            selectedUid = selectedArtistId
            callbacks = cb
            notifyDataSetChanged()
        }

        inner class Holder(val cell: ArtistRailCell) : RecyclerView.ViewHolder(cell)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(ArtistRailCell(parent.context))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            val cb = callbacks ?: return
            holder.cell.bind(item, item.uid == selectedUid, cb)
        }

        override fun onViewRecycled(holder: Holder) {
            holder.cell.recycle()
        }
    }

    private inner class ArtistRailCell(context: Context) : LinearLayout(context) {
        private val ring = FrameLayout(context)
        private val monogram = context.label("", 16f, 700, palette.textAccent).apply {
            gravity = Gravity.CENTER
            background = shape(context.dpF(999f), palette.alpha15)
        }
        private val avatar = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = shape(context.dpF(999f), Color.TRANSPARENT)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val countBadge = context.label("", 10f, 700, palette.onPrimary).apply {
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            setPadding(context.dp(5), context.dp(1), context.dp(5), context.dp(1))
            background = palette.pillPrimary(context.dpF(99f))
            maxLines = 1
        }
        private val nameLabel = context.label("", 11.5f, 500, context.color(R.color.v3_text_1)).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = RecyclerView.LayoutParams(context.dp(66), -2)
            setPadding(context.dp(2), context.dp(4), context.dp(2), context.dp(4))
            isClickable = true
            isFocusable = true
            pressScale(0.94f)

            val avatarHost = FrameLayout(context)
            ring.setPadding(context.dp(2), context.dp(2), context.dp(2), context.dp(2))
            ring.addView(monogram, FrameLayout.LayoutParams(-1, -1))
            ring.addView(avatar, FrameLayout.LayoutParams(-1, -1))
            avatarHost.addView(ring, FrameLayout.LayoutParams(context.dp(54), context.dp(54), Gravity.CENTER))
            avatarHost.addView(
                countBadge,
                FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END),
            )
            addView(avatarHost, LayoutParams(context.dp(58), context.dp(56)))
            addView(nameLabel, LayoutParams(-1, -2).apply { topMargin = context.dp(5) })
        }

        fun bind(item: ArtlistArtistStat, selected: Boolean, cb: ArtlistWorksHeaderCallbacks) {
            ring.background = if (selected) {
                shape(context.dpF(999f), Color.TRANSPARENT, palette.primary, context.dp(2).coerceAtLeast(3))
            } else {
                shape(context.dpF(999f), Color.TRANSPARENT, palette.cardHairline, context.dp(1).coerceAtLeast(2))
            }
            monogram.text = curatorInitial(item.name)
            if (item.avatarUrl.isNullOrBlank()) {
                glide.clear(avatar)
                avatar.setImageDrawable(null)
            } else {
                glide.load(GlideUtil.getUrl(item.avatarUrl))
                    .circleCrop()
                    .into(avatar)
            }
            countBadge.text = "×${item.workCount}"
            countBadge.isVisible = item.workCount > 1
            nameLabel.text = item.name
            nameLabel.setTextColor(if (selected) palette.textAccent else context.color(R.color.v3_text_1))
            nameLabel.typeface = context.v3Font(if (selected) 700 else 500)
            setOnClickListener { cb.onArtistClick(item) }
            setOnLongClickListener {
                WitHaptics.prepareLongClick(it)
                cb.onArtistLongClick(item)
                true
            }
        }

        fun recycle() {
            glide.clear(avatar)
        }
    }
}
