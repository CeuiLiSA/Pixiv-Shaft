package ceui.pixiv.ui.artlist

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.transformer.CpuBlurTransformation
import ceui.lisa.utils.GlideUtil
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.SkeletonBlock
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.IllustMuteStore
import ceui.pixiv.utils.playToggleHaptic
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.*
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import kotlin.math.max

internal class ArtlistViewBinding(private val view: ArtlistCardView) : ViewBinding {
    override fun getRoot() = view
}

/** Covers have no reveal overlay; keep individually muted works out of this image surface (AI filter is exempt in artlists). */
internal fun artlistCoverUrl(cover: Illust?): String? = cover?.takeUnless {
    IllustMuteStore.isMuted(it.id)
}?.image_urls?.medium

/** Higher-resolution safe cover for wide spotlight banners, preserving the same individual-mute guard. */
internal fun artlistSpotlightUrl(cover: Illust?): String? = cover?.takeUnless {
    IllustMuteStore.isMuted(it.id)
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

internal fun resolveCachedCuratorAvatar(item: Artlist, viewerUid: Long): String? {
    item.ownerAvatarUrl?.takeIf { it.isNotBlank() }?.let { return it }
    val ownerUid = item.uid
    if (ownerUid <= 0L) return null
    if (ownerUid == viewerUid) {
        SessionManager.loggedInUser
            ?.takeIf { it.id == ownerUid }
            ?.profile_image_urls
            ?.findMaxSizeUrl()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
    }
    return ObjectPool.current<User>(ownerUid)
        ?.profile_image_urls
        ?.findMaxSizeUrl()
        ?.takeIf { it.isNotBlank() }
}

/**
 * Modern social gallery card echoing the redesigned 1st-level Artlist Detail Hero:
 * - Browse mode: 22dp card with full-bleed cover-tinted atmospheric stage, 1:1 stacked cover deck,
 *   editorial typography, glass context pill & relative time, tabular metrics, quick save/edit circle,
 *   gradient-bar curator note, and interactive curator footer.
 * - Picker mode: compact horizontal 22dp row with 64dp 1:1 cover deck, concise counts, and clear status pill.
 * Content column caps cleanly to 720dp on wide screens.
 */
internal class ArtlistCardView(
    context: Context,
    private val glide: RequestManager? = null,
    private val accentCache: LruCache<String, Int>? = null,
) : FrameLayout(context) {

    private val palette = V3Palette.from(context)
    private val requestManager: RequestManager
        get() = glide ?: Glide.with(this)

    @Volatile
    private var boundBrowseCoverKey: String? = UNSET_KEY
    private var boundPickerCoverKey: String? = UNSET_KEY
    private var boundAvatarUrl: String? = UNSET_KEY
    private var lastSavedListId: Long = -1L
    private var lastSavedState: Boolean? = null
    private var pendingBackdropTask: Runnable? = null

    private val cardSlot = FrameLayout(context)

    // ── Browse Mode Views ────────────────────────────────────────────────────────
    private val browseContent = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = context.cardSurface(22)
        clipToOutline = true
        isClickable = true
        isFocusable = true
        pressScale(0.985f)
    }
    private val browseOutlineOverlay = View(context).apply {
        background = shape(context.dpF(22f), Color.TRANSPARENT, palette.cardHairline, context.hairlinePx())
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val browseRoot = FrameLayout(context).apply {
        addView(browseContent, LayoutParams(-1, -2))
        addView(browseOutlineOverlay, LayoutParams(-1, -1))
    }

    // Atmospheric Top Stage
    private val stageBackdrop = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = artlistHeroFallbackDrawable(palette.primary)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val stageScrim = View(context).apply {
        background = artlistCardScrimDrawable(palette.primary)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val stackBack2 = View(context).apply {
        background = shape(context.dpF(13f), 0x26FFFFFF, 0x24FFFFFF, context.hairlinePx())
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isVisible = false
    }
    private val stackBack1 = View(context).apply {
        background = shape(context.dpF(15f), 0x3BFFFFFF, 0x30FFFFFF, context.hairlinePx())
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
        background = shape(context.dpF(16f), Color.TRANSPARENT, 0x4DFFFFFF, context.dp(1).coerceAtLeast(2))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val coverCountBadge = context.label("", 10f, 700, Color.WHITE).apply {
        fontFeatureSettings = "tnum"
        setPadding(context.dp(6), context.dp(2), context.dp(6), context.dp(2))
        background = shape(context.dpF(99f), 0xAD090D16.toInt(), 0x33FFFFFF, context.hairlinePx())
        maxLines = 1
    }
    private val coverFrame = FrameLayout(context).apply {
        background = shape(context.dpF(16f), 0x33000000)
        clipToOutline = true
        elevation = context.dpF(4f)
        addView(coverImage, LayoutParams(-1, -1))
        addView(coverPlaceholderIcon, LayoutParams(context.dp(28), context.dp(28), Gravity.CENTER))
        addView(coverBorder, LayoutParams(-1, -1))
        addView(
            coverCountBadge,
            LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = context.dp(5)
                bottomMargin = context.dp(5)
            },
        )
    }
    private val coverDeck = FrameLayout(context).apply {
        addView(stackBack2, LayoutParams(context.dp(62), context.dp(62), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        addView(
            stackBack1,
            LayoutParams(context.dp(73), context.dp(73), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = context.dp(4)
            },
        )
        addView(
            coverFrame,
            LayoutParams(context.dp(84), context.dp(84), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = context.dp(8)
            },
        )
    }

    private val titleView = context.label("", 16.5f, 700, Color.WHITE).apply {
        lineHeightRatio(1.24f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        if (Build.VERSION.SDK_INT >= 29) {
            breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
        }
        setShadowLayer(context.dpF(3f), 0f, context.dpF(1f), 0x52000000)
    }
    private val quickActionCircle = FrameLayout(context).apply {
        background = shape(context.dpF(999f), 0x2EFFFFFF, 0x45FFFFFF, context.hairlinePx())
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
        isVisible = false
        quickActionCircle.addView(quickActionIcon, LayoutParams(context.dp(18), context.dp(18), Gravity.CENTER))
        addView(quickActionCircle, LayoutParams(context.dp(34), context.dp(34), Gravity.CENTER))
    }
    private val contextPill = context.label("", 10.5f, 600, 0xF2FFFFFF.toInt()).apply {
        fontFeatureSettings = "tnum"
        letterSpacing = 0.02f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
    }
    private val nsfwPill = context.label(context.getString(R.string.artlist_badge_nsfw), 10f, 700, ArtlistRoseAccent.glassBadgeText()).apply {
        letterSpacing = 0.04f
        maxLines = 1
        setPadding(context.dp(7), context.dp(3), context.dp(7), context.dp(3))
        background = shape(
            context.dpF(999f),
            ArtlistRoseAccent.glassBadgeFill(),
            ArtlistRoseAccent.glassBadgeStroke(),
            context.hairlinePx(),
        )
        isVisible = false
    }
    private val groupPill = context.label("", 10.5f, 600, Color.WHITE).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
        isVisible = false
    }
    private val updatedView = context.label("", 11f, 500, 0xD6FFFFFF.toInt()).apply {
        setPadding(0, context.dp(3), 0, context.dp(3))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isVisible = false
    }
    private val metaWrapRow = ArtlistWrapLayout(context, hGapPx = context.dp(7), vGapPx = context.dp(4))
    private val metricsView = context.label("", 12.5f, 500, 0xDEFFFFFF.toInt()).apply {
        fontFeatureSettings = "tnum"
        lineHeightRatio(1.32f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    private val stageInner = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(14), context.dp(13), context.dp(6), context.dp(13))
    }

    // Bottom V3 Surface (Curator Note + Curator Identity Footer)
    private val footerBody = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val noteBar = View(context).apply {
        background = artlistAccentBarDrawable(palette, context.dpF(99f), palette.cardFill)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val descriptionView = context.label("", 13.5f, 400, context.color(R.color.v3_text_2)).apply {
        lineHeightRatio(1.48f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val noteRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(noteBar, LinearLayout.LayoutParams(context.dp(3), LinearLayout.LayoutParams.MATCH_PARENT).apply {
            marginEnd = context.dp(10)
        })
        addView(descriptionView, LinearLayout.LayoutParams(0, -2, 1f))
        isVisible = false
    }

    private val curatorMonogram = context.label("", 11f, 700, palette.textAccent).apply {
        gravity = Gravity.CENTER
        background = shape(context.dpF(999f), palette.alpha15)
    }
    private val curatorAvatar = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = shape(context.dpF(999f), Color.TRANSPARENT)
        clipToOutline = true
        isVisible = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val curatorAvatarRing = FrameLayout(context).apply {
        background = shape(context.dpF(999f), Color.TRANSPARENT, palette.cardHairline, context.hairlinePx())
        setPadding(context.dp(1), context.dp(1), context.dp(1), context.dp(1))
        addView(curatorMonogram, LayoutParams(-1, -1))
        addView(curatorAvatar, LayoutParams(-1, -1))
    }
    private val curatorName = context.label("", 13f, 600, context.color(R.color.v3_text_1)).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val curatorRoleBadge = context.label(
        context.getString(R.string.artlist_detail_curator_badge),
        10f,
        600,
        palette.textAccent,
    ).apply {
        setPadding(context.dp(6), context.dp(2), context.dp(6), context.dp(2))
        background = shape(context.dpF(99f), palette.alpha10)
        maxLines = 1
    }
    private val curatorIdentityRow = SnugTrailingRow(context, gapPx = context.dp(6)).apply {
        addView(curatorName)
        addView(curatorRoleBadge)
    }
    private val curatorTapGroup = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(44)
        setPadding(0, context.dp(4), context.dp(8), context.dp(4))
        addView(curatorAvatarRing, LinearLayout.LayoutParams(context.dp(26), context.dp(26)))
        addView(curatorIdentityRow, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(8) })
    }
    private val curatorChevron = ImageView(context).apply {
        setImageResource(R.drawable.ic_v3_chevron_24)
        imageTintList = ColorStateList.valueOf(V3Palette.withAlpha(context.color(R.color.v3_text_2), 0.72f))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val curatorRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(14), context.dp(2), context.dp(10), context.dp(4))
        addView(curatorTapGroup, LinearLayout.LayoutParams(0, -2, 1f))
        addView(curatorChevron, LinearLayout.LayoutParams(context.dp(18), context.dp(18)).apply { marginEnd = context.dp(2) })
    }

    // ── Picker Mode Views (Compact Horizontal Target Row) ────────────────────────
    private val pickerStackBack = View(context).apply {
        background = shape(context.dpF(12f), palette.alpha15, palette.cardHairline, context.hairlinePx())
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isVisible = false
    }
    private val pickerCoverImage = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val pickerCoverPlaceholder = ImageView(context).apply {
        setImageResource(R.drawable.ic_collections_black_24dp)
        imageTintList = ColorStateList.valueOf(V3Palette.withAlpha(palette.textAccent, 0.55f))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val pickerCoverBadge = context.label("", 9.5f, 700, Color.WHITE).apply {
        fontFeatureSettings = "tnum"
        setPadding(context.dp(5), context.dp(1), context.dp(5), context.dp(1))
        background = shape(context.dpF(99f), 0xAD090D16.toInt())
        maxLines = 1
    }
    private val pickerCoverFrame = FrameLayout(context).apply {
        background = shape(context.dpF(14f), context.color(R.color.v3_surface_2))
        clipToOutline = true
        addView(pickerCoverImage, LayoutParams(-1, -1))
        addView(pickerCoverPlaceholder, LayoutParams(context.dp(24), context.dp(24), Gravity.CENTER))
        addView(
            pickerCoverBadge,
            LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = context.dp(4)
                bottomMargin = context.dp(4)
            },
        )
    }
    private val pickerCoverDeck = FrameLayout(context).apply {
        addView(pickerStackBack, LayoutParams(context.dp(54), context.dp(54), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        addView(
            pickerCoverFrame,
            LayoutParams(context.dp(64), context.dp(64), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = context.dp(4)
            },
        )
    }
    private val pickerTitle = context.label("", 15.5f, 700, context.color(R.color.v3_text_1)).apply {
        lineHeightRatio(1.26f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val pickerDesc = context.label("", 12.5f, 400, context.color(R.color.v3_text_2)).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isVisible = false
    }
    private val pickerMeta = context.label("", 12f, 500, context.color(R.color.v3_text_2)).apply {
        fontFeatureSettings = "tnum"
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val pickerBadgeRow = ArtlistWrapLayout(context, hGapPx = context.dp(5), vGapPx = context.dp(3)).apply {
        isVisible = false
    }
    private val pickerNsfwChip = context.label(
        context.getString(R.string.artlist_badge_nsfw),
        9.5f,
        700,
        ArtlistRoseAccent.textColor(palette),
    ).apply {
        setPadding(context.dp(6), context.dp(2), context.dp(6), context.dp(2))
        background = shape(
            context.dpF(99f),
            ArtlistRoseAccent.badgeFill(palette),
            ArtlistRoseAccent.badgeStroke(palette),
            context.hairlinePx(),
        )
        maxLines = 1
        isVisible = false
    }
    private val pickerGroupChip = context.label("", 10f, 600, palette.textAccent).apply {
        setPadding(context.dp(6), context.dp(2), context.dp(6), context.dp(2))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isVisible = false
    }
    private val pickerStatusPill = context.label("", 12f, 600, palette.textAccent).apply {
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = context.dp(112)
        setPadding(context.dp(10), context.dp(6), context.dp(10), context.dp(6))
    }
    private val pickerRoot = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(88)
        setPadding(context.dp(12), context.dp(12), context.dp(12), context.dp(12))
        background = context.cardSurface(22)
        isClickable = true
        isFocusable = true
        pressScale(0.985f)
        isVisible = false
    }

    init {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setPadding(context.dp(16), context.dp(6), context.dp(16), context.dp(6))

        // Assemble Browse Atmospheric Stage:
        // Place quickActionBtn as a dedicated trailing top-aligned column inside stageInner so
        // single-line titles stay tightly grouped with metaWrapRow and metricsView while making
        // horizontal collisions with metaWrapRow/metricsView mathematically impossible at any scale.
        metaWrapRow.addView(contextPill)
        metaWrapRow.addView(nsfwPill)
        metaWrapRow.addView(groupPill)
        metaWrapRow.addView(updatedView)

        val identityCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleView, LinearLayout.LayoutParams(-1, -2))
            addView(metaWrapRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(7) })
            addView(metricsView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(7) })
        }

        stageInner.addView(coverDeck, LinearLayout.LayoutParams(context.dp(84), context.dp(92)))
        stageInner.addView(
            identityCol,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(13) },
        )
        stageInner.addView(
            quickActionBtn,
            LinearLayout.LayoutParams(context.dp(48), context.dp(48)).apply {
                gravity = Gravity.TOP
                marginStart = context.dp(2)
            },
        )
        val stageContainer = FrameLayout(context).apply {
            addView(stageBackdrop, LayoutParams(-1, -1))
            addView(stageScrim, LayoutParams(-1, -1))
            addView(stageInner, LayoutParams(-1, -2))
        }

        footerBody.addView(noteRow, LinearLayout.LayoutParams(-1, -2))
        footerBody.addView(curatorRow, LinearLayout.LayoutParams(-1, -2))

        browseContent.addView(stageContainer, LinearLayout.LayoutParams(-1, -2))
        browseContent.addView(footerBody, LinearLayout.LayoutParams(-1, -2))

        // Assemble Picker Row
        pickerBadgeRow.addView(pickerNsfwChip)
        pickerBadgeRow.addView(pickerGroupChip)
        val pickerCenter = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(pickerTitle, LinearLayout.LayoutParams(-1, -2))
            addView(pickerDesc, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(3) })
            addView(pickerBadgeRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(4) })
            addView(pickerMeta, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(4) })
        }
        pickerRoot.addView(pickerCoverDeck, LinearLayout.LayoutParams(context.dp(64), context.dp(68)))
        pickerRoot.addView(
            pickerCenter,
            LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = context.dp(12)
                marginEnd = context.dp(10)
            },
        )
        pickerRoot.addView(pickerStatusPill, LinearLayout.LayoutParams(-2, -2))

        cardSlot.addView(browseRoot, LayoutParams(-1, -2))
        cardSlot.addView(pickerRoot, LayoutParams(-1, -2))
        addView(cardSlot, LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val capped = minOf(available, context.dp(720))
        if (cardSlot.layoutParams.width != capped) {
            cardSlot.layoutParams.width = capped
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun bind(
        item: Artlist,
        picker: Boolean = false,
        isOwner: Boolean = false,
        saveBusy: Boolean = false,
        showCuratorRow: Boolean = true,
        ownerAvatarUrl: String? = null,
        highlightQuery: String? = null,
        onQuickActionClick: (() -> Unit)? = null,
        onOwnerClick: (() -> Unit)? = null,
        onLongClick: (() -> Unit)? = null,
        onClick: (() -> Unit)? = null,
    ) {
        if (picker) {
            browseRoot.isVisible = false
            pickerRoot.isVisible = true
            bindPicker(item, onClick)
        } else {
            pickerRoot.isVisible = false
            browseRoot.isVisible = true
            bindBrowse(
                item = item,
                isOwner = isOwner,
                saveBusy = saveBusy,
                showCuratorRow = showCuratorRow,
                ownerAvatarUrl = ownerAvatarUrl,
                highlightQuery = highlightQuery,
                onQuickActionClick = onQuickActionClick,
                onOwnerClick = onOwnerClick,
                onLongClick = onLongClick,
                onClick = onClick,
            )
        }
    }

    private fun bindBrowse(
        item: Artlist,
        isOwner: Boolean,
        saveBusy: Boolean,
        showCuratorRow: Boolean,
        ownerAvatarUrl: String?,
        highlightQuery: String?,
        onQuickActionClick: (() -> Unit)?,
        onOwnerClick: (() -> Unit)?,
        onLongClick: (() -> Unit)?,
        onClick: (() -> Unit)?,
    ) {
        // 1. Cover deck & atmospheric backdrop
        stackBack1.isVisible = item.workCount >= 2
        stackBack2.isVisible = item.workCount >= 3
        coverCountBadge.text = if (item.workCount > 0) {
            formatCompactMetric(item.workCount.toLong())
        } else {
            context.getString(R.string.artlist_detail_public_tag)
        }

        val coverModel = artlistCoverModel(item)
        val coverKey = artlistCoverKey(coverModel)
        if (boundBrowseCoverKey != coverKey) {
            boundBrowseCoverKey = coverKey
            bindBrowseCover(coverModel, coverKey)
        }

        // 2. Title & quick action (heart save or owner edit)
        titleView.text = highlightArtlistMatch(item.name, highlightQuery, 0xFFFFE082.toInt())
        bindQuickAction(item, isOwner, saveBusy, onQuickActionClick)

        // 3. Context pill (overlap > owner > #ID), NSFW & Group micro-pills, and relative updated time
        when {
            item.overlapCount > 0 -> {
                contextPill.text = context.getString(R.string.artlist_overlap_badge, item.overlapCount)
                contextPill.setTextColor(Color.WHITE)
                contextPill.background = shape(context.dpF(999f), 0x42FFFFFF, 0x62FFFFFF, context.hairlinePx())
            }
            isOwner -> {
                contextPill.text = context.getString(R.string.artlist_mine_title)
                contextPill.setTextColor(0xF5FFFFFF.toInt())
                contextPill.background = shape(context.dpF(999f), 0x2EFFFFFF, 0x42FFFFFF, context.hairlinePx())
            }
            else -> {
                contextPill.text = context.getString(R.string.artlist_detail_id_badge, item.id)
                contextPill.setTextColor(0xEEFFFFFF.toInt())
                contextPill.background = shape(context.dpF(999f), 0x26FFFFFF, 0x36FFFFFF, context.hairlinePx())
            }
        }
        val showNsfw = item.isNsfw && (ArtlistRepository.r18 > 0 || isOwner || item.saved)
        nsfwPill.isVisible = showNsfw
        val gName = item.groupName?.takeIf { it.isNotBlank() }
        groupPill.isVisible = gName != null
        if (gName != null) {
            groupPill.text = gName
            if (item.groupNsfw) {
                groupPill.setTextColor(ArtlistRoseAccent.glassBadgeText())
                groupPill.background = shape(
                    context.dpF(999f),
                    0x4CE11D48,
                    0x80FB7185.toInt(),
                    context.hairlinePx(),
                )
            } else {
                groupPill.setTextColor(Color.WHITE)
                groupPill.background = shape(context.dpF(999f), 0x36FFFFFF, 0x52FFFFFF, context.hairlinePx())
            }
        }
        val ts = if (item.updatedAt > 0L) item.updatedAt else item.createdAt
        val rel = formatArtlistRelativeTime(context, ts)
        updatedView.isVisible = rel.isNotBlank()
        if (updatedView.isVisible) {
            updatedView.text = context.getString(R.string.artlist_detail_updated_ago, rel)
        }

        // 4. Tabular metrics
        metricsView.text = buildCardMetrics(item)

        // 5. Bottom V3 Surface: Curator note + Curator identity strip
        val hasDesc = item.description.isNotBlank()
        noteRow.isVisible = hasDesc
        if (hasDesc) {
            descriptionView.text = highlightArtlistMatch(item.description, highlightQuery, palette.textAccent)
            noteRow.setPadding(
                context.dp(14),
                context.dp(12),
                context.dp(14),
                context.dp(if (showCuratorRow) 2 else 13),
            )
        }

        curatorRow.isVisible = showCuratorRow
        if (showCuratorRow) {
            val author = item.ownerName.ifBlank { context.getString(R.string.artlist_creator_uid, item.uid) }
            curatorName.text = highlightArtlistMatch(author, highlightQuery, palette.textAccent)
            curatorMonogram.text = curatorInitial(author)
            if (boundAvatarUrl != ownerAvatarUrl) {
                boundAvatarUrl = ownerAvatarUrl
                if (ownerAvatarUrl.isNullOrBlank()) {
                    requestManager.clear(curatorAvatar)
                    curatorAvatar.setImageDrawable(null)
                    curatorAvatar.isVisible = false
                    curatorMonogram.isVisible = true
                } else {
                    curatorAvatar.isVisible = true
                    curatorMonogram.isVisible = true
                    requestManager.load(GlideUtil.getUrl(ownerAvatarUrl))
                        .circleCrop()
                        .into(curatorAvatar)
                }
            }
            if (onOwnerClick != null && item.uid > 0L) {
                curatorTapGroup.minimumHeight = context.dp(48)
                curatorTapGroup.background = context.ripple(null, shape(context.dpF(12f), Color.WHITE))
                curatorTapGroup.isClickable = true
                curatorTapGroup.isFocusable = true
                curatorTapGroup.setOnClickListener { onOwnerClick() }
            } else {
                curatorTapGroup.minimumHeight = context.dp(42)
                curatorTapGroup.background = null
                curatorTapGroup.isClickable = false
                curatorTapGroup.isFocusable = false
                curatorTapGroup.setOnClickListener(null)
            }
        }
        footerBody.isVisible = hasDesc || showCuratorRow
        browseContent.setOnClickListener { onClick?.invoke() }
        if (onLongClick != null) {
            browseContent.setOnLongClickListener { v ->
                WitHaptics.prepareLongClick(v)
                onLongClick()
                true
            }
        } else {
            browseContent.setOnLongClickListener(null)
        }
    }

    private fun bindBrowseCover(coverModel: Any?, coverKey: String?) {
        pendingBackdropTask?.let(stageBackdrop::removeCallbacks)
        pendingBackdropTask = null
        if (coverModel == null) {
            requestManager.clear(coverImage)
            requestManager.clear(stageBackdrop)
            coverImage.setImageDrawable(null)
            coverPlaceholderIcon.isVisible = true
            stageBackdrop.setImageDrawable(null)
            stageBackdrop.background = artlistHeroFallbackDrawable(palette.primary)
            stageScrim.background = artlistCardScrimDrawable(palette.primary)
            return
        }
        coverPlaceholderIcon.isVisible = false
        val cachedAccent = coverKey?.let { accentCache?.get(it) }
        stageScrim.background = artlistCardScrimDrawable(cachedAccent ?: palette.primary)
        requestManager.clear(stageBackdrop)
        stageBackdrop.setImageDrawable(null)
        stageBackdrop.background = artlistHeroFallbackDrawable(cachedAccent ?: palette.primary)

        val coverPx = context.dp(84).coerceAtLeast(96)
        requestManager.asBitmap()
            .load(coverModel)
            .override(coverPx, coverPx)
            .centerCrop()
            .placeholder(ColorDrawable(0x26000000))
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
                    if (cachedAccent == null) {
                        extractCoverAccentColorAsync(
                            bitmap = resource,
                            fallback = palette.primary,
                            targetView = stageScrim,
                            isStillValid = { boundBrowseCoverKey == coverKey },
                        ) { extracted ->
                            if (coverKey != null) accentCache?.put(coverKey, extracted)
                            stageScrim.background = artlistCardScrimDrawable(extracted)
                        }
                    }
                    // Load ultra-lightweight 96px blurred ambient backdrop after cover fetch completes
                    // so Glide reuses the same disk entry with zero duplicate network traffic.
                    pendingBackdropTask?.let(stageBackdrop::removeCallbacks)
                    val task = Runnable {
                        pendingBackdropTask = null
                        if (boundBrowseCoverKey != coverKey) return@Runnable
                        requestManager.load(coverModel)
                            .override(CARD_BACKDROP_SIZE_PX, CARD_BACKDROP_SIZE_PX)
                            .centerCrop()
                            .transform(CpuBlurTransformation(CARD_BLUR_RADIUS, CARD_BLUR_SAMPLING))
                            .into(stageBackdrop)
                    }
                    pendingBackdropTask = task
                    stageBackdrop.post(task)
                    return false
                }
            })
            .into(coverImage)
    }

    private fun bindQuickAction(
        item: Artlist,
        isOwner: Boolean,
        saveBusy: Boolean,
        onQuickActionClick: (() -> Unit)?,
    ) {
        if (onQuickActionClick == null) {
            quickActionBtn.isVisible = false
            quickActionBtn.setOnClickListener(null)
            resetQuickActionScale()
            stageInner.setPaddingRelative(context.dp(14), context.dp(13), context.dp(14), context.dp(13))
            return
        }
        stageInner.setPaddingRelative(context.dp(14), context.dp(13), context.dp(6), context.dp(13))
        quickActionBtn.isVisible = true
        quickActionBtn.isEnabled = !saveBusy
        quickActionBtn.alpha = if (saveBusy) 0.52f else 1f

        val sameList = lastSavedListId == item.id
        if (isOwner) {
            resetQuickActionScale()
            quickActionBtn.contentDescription = context.getString(R.string.artlist_edit)
            quickActionCircle.background = shape(context.dpF(999f), 0x2EFFFFFF, 0x45FFFFFF, context.hairlinePx())
            quickActionIcon.setImageResource(R.drawable.ic_collections_black_24dp)
            quickActionIcon.imageTintList = ColorStateList.valueOf(Color.WHITE)
            lastSavedListId = item.id
            lastSavedState = null
            quickActionBtn.setOnClickListener { v ->
                WitHaptics.tick(v)
                onQuickActionClick()
            }
        } else {
            val saved = item.saved
            quickActionBtn.contentDescription = context.getString(
                if (saved) R.string.artlist_collected else R.string.artlist_collect,
            )
            if (saved) {
                quickActionCircle.background = shape(context.dpF(999f), 0x52F43F5E, 0x88FB7185.toInt(), context.hairlinePx())
                quickActionIcon.setImageResource(R.drawable.ic_favorite_black_24dp)
                quickActionIcon.imageTintList = ColorStateList.valueOf(0xFFFF6B81.toInt())
                if (sameList && lastSavedState == false && motionEnabled()) {
                    quickActionIcon.animate().cancel()
                    quickActionIcon.scaleX = 0.72f
                    quickActionIcon.scaleY = 0.72f
                    quickActionIcon.animate().scaleX(1.22f).scaleY(1.22f).setDuration(140)
                        .withEndAction {
                            quickActionIcon.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
                        }.start()
                } else {
                    resetQuickActionScale()
                }
            } else {
                resetQuickActionScale()
                quickActionCircle.background = shape(context.dpF(999f), 0x2EFFFFFF, 0x45FFFFFF, context.hairlinePx())
                quickActionIcon.setImageResource(R.drawable.ic_favorite_border_black_24dp)
                quickActionIcon.imageTintList = ColorStateList.valueOf(Color.WHITE)
            }
            lastSavedListId = item.id
            lastSavedState = saved
            quickActionBtn.setOnClickListener { v ->
                if (!saveBusy) {
                    playToggleHaptic(v, !saved)
                    onQuickActionClick()
                }
            }
        }
    }

    private fun resetQuickActionScale() {
        quickActionIcon.animate().cancel()
        quickActionIcon.scaleX = 1f
        quickActionIcon.scaleY = 1f
    }

    private fun buildCardMetrics(item: Artlist): CharSequence {
        val sb = SpannableStringBuilder()
        fun appendStat(num: String, unit: String) {
            if (sb.isNotEmpty()) sb.append("  ·  ")
            val start = sb.length
            sb.append(num)
            sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(Color.WHITE), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append(" ")
            sb.append(unit)
        }
        appendStat(formatCompactMetric(item.workCount.toLong()), context.getString(R.string.artlist_detail_unit_works))
        appendStat(formatCompactMetric(item.saveCount.toLong()), context.getString(R.string.artlist_detail_unit_saves))
        return sb
    }

    private fun bindPicker(item: Artlist, onClick: (() -> Unit)?) {
        pickerStackBack.isVisible = item.workCount >= 2
        pickerCoverBadge.text = formatCompactMetric(item.workCount.toLong())
        pickerCoverBadge.isVisible = item.workCount > 0

        val coverModel = artlistCoverModel(item)
        val coverKey = artlistCoverKey(coverModel)
        if (boundPickerCoverKey != coverKey) {
            boundPickerCoverKey = coverKey
            if (coverModel == null) {
                requestManager.clear(pickerCoverImage)
                pickerCoverImage.setImageDrawable(null)
                pickerCoverPlaceholder.isVisible = true
            } else {
                pickerCoverPlaceholder.isVisible = false
                requestManager.load(coverModel)
                    .centerCrop()
                    .placeholder(ColorDrawable(context.color(R.color.v3_surface_2)))
                    .into(pickerCoverImage)
            }
        }

        pickerTitle.text = item.name
        pickerDesc.text = item.description
        pickerDesc.isVisible = item.description.isNotBlank()
        val showPickerNsfw = item.isNsfw
        val pickerGroup = item.groupName?.takeIf { it.isNotBlank() }
        pickerNsfwChip.isVisible = showPickerNsfw
        pickerGroupChip.isVisible = pickerGroup != null
        if (pickerGroup != null) {
            pickerGroupChip.text = pickerGroup
            if (item.groupNsfw) {
                pickerGroupChip.setTextColor(ArtlistRoseAccent.textColor(palette))
                pickerGroupChip.background = shape(
                    context.dpF(99f),
                    ArtlistRoseAccent.badgeFill(palette),
                    ArtlistRoseAccent.badgeStroke(palette),
                    context.hairlinePx(),
                )
            } else {
                pickerGroupChip.setTextColor(palette.textAccent)
                pickerGroupChip.background = shape(
                    context.dpF(99f),
                    palette.alpha10,
                    palette.alpha20,
                    context.hairlinePx(),
                )
            }
        }
        pickerBadgeRow.isVisible = showPickerNsfw || pickerGroup != null
        pickerMeta.text = context.getString(R.string.artlist_counts, item.workCount, item.saveCount)

        if (item.containsWork) {
            val green = context.color(R.color.v3_green)
            pickerStatusPill.setText(R.string.artlist_added)
            pickerStatusPill.setTextColor(green)
            pickerStatusPill.background = shape(
                context.dpF(999f),
                V3Palette.withAlpha(green, 0.14f),
                V3Palette.withAlpha(green, 0.34f),
                context.hairlinePx(),
            )
            ContextCompat.getDrawable(context, R.drawable.ic_check_24dp)?.mutate()?.let { icon ->
                icon.setTint(green)
                icon.setBounds(0, 0, context.dp(14), context.dp(14))
                pickerStatusPill.setCompoundDrawablesRelative(icon, null, null, null)
                pickerStatusPill.compoundDrawablePadding = context.dp(4)
            }
            pickerTitle.alpha = 0.72f
            pickerMeta.alpha = 0.72f
            pickerRoot.isClickable = false
            pickerRoot.setOnClickListener(null)
        } else {
            pickerStatusPill.setText(R.string.artlist_add)
            pickerStatusPill.setTextColor(palette.textAccent)
            pickerStatusPill.background = shape(
                context.dpF(999f),
                palette.alpha15,
                palette.alpha30,
                context.hairlinePx(),
            )
            ContextCompat.getDrawable(context, R.drawable.ic_add_black_24dp)?.mutate()?.let { icon ->
                icon.setTint(palette.textAccent)
                icon.setBounds(0, 0, context.dp(14), context.dp(14))
                pickerStatusPill.setCompoundDrawablesRelative(icon, null, null, null)
                pickerStatusPill.compoundDrawablePadding = context.dp(3)
            }
            pickerTitle.alpha = 1f
            pickerMeta.alpha = 1f
            pickerRoot.isClickable = true
            pickerRoot.setOnClickListener { onClick?.invoke() }
        }
    }

    fun recycle() {
        pendingBackdropTask?.let(stageBackdrop::removeCallbacks)
        pendingBackdropTask = null
        resetQuickActionScale()
        boundBrowseCoverKey = UNSET_KEY
        boundPickerCoverKey = UNSET_KEY
        boundAvatarUrl = UNSET_KEY
        lastSavedListId = -1L
        lastSavedState = null
        requestManager.clear(coverImage)
        requestManager.clear(stageBackdrop)
        requestManager.clear(curatorAvatar)
        requestManager.clear(pickerCoverImage)
    }

    /** Test-only direct cover setter matching [ArtlistDeviceTest] offline bitmap rendering. */
    internal fun setCoverBitmapForTest(bitmap: Bitmap) {
        requestManager.clear(coverImage)
        requestManager.clear(stageBackdrop)
        coverPlaceholderIcon.isVisible = false
        coverImage.setImageBitmap(bitmap)
        stageBackdrop.setImageBitmap(bitmap)
        val accent = extractCoverAccentColor(bitmap, palette.primary)
        stageScrim.background = artlistCardScrimDrawable(accent)
    }

    companion object {
        private const val UNSET_KEY = "__unset__"
        private const val CARD_BACKDROP_SIZE_PX = 96
        private const val CARD_BLUR_RADIUS = 14
        private const val CARD_BLUR_SAMPLING = 2
    }
}

internal fun highlightArtlistMatch(text: String, query: String?, highlightColor: Int): CharSequence {
    val tokens = query?.trim()
        ?.split(Regex("\\s+"))
        ?.filter { it.isNotBlank() && !it.startsWith("#") }
        ?.take(5)
        .orEmpty()
    if (tokens.isEmpty() || text.isEmpty()) return text
    val lowerText = text.lowercase()
    var sb: SpannableStringBuilder? = null
    for (tok in tokens) {
        val needle = tok.lowercase()
        var from = 0
        while (true) {
            val idx = lowerText.indexOf(needle, from)
            if (idx < 0) break
            val end = (idx + needle.length).coerceAtMost(text.length)
            val builder = sb ?: SpannableStringBuilder(text).also { sb = it }
            builder.setSpan(ForegroundColorSpan(highlightColor), idx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            builder.setSpan(StyleSpan(Typeface.BOLD), idx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            from = end
        }
    }
    return sb ?: text
}

/**
 * Single-line horizontal row that keeps a shrinkable primary label snug against a trailing badge,
 * guaranteeing the badge is never clipped on 320dp screens or 1.6x/2.0x enlarged fonts.
 */
internal class SnugTrailingRow(
    context: Context,
    private val gapPx: Int,
) : ViewGroup(context) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availWidth = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val primary = getChildAt(0)
        val trailing = getChildAt(1)
        val unboundedH = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

        var trailingW = 0
        var trailingH = 0
        if (trailing != null && trailing.visibility != GONE) {
            trailing.measure(MeasureSpec.makeMeasureSpec(availWidth, MeasureSpec.AT_MOST), unboundedH)
            trailingW = trailing.measuredWidth
            trailingH = trailing.measuredHeight
        }

        var primaryW = 0
        var primaryH = 0
        if (primary != null && primary.visibility != GONE) {
            val remaining = if (trailingW > 0) (availWidth - trailingW - gapPx).coerceAtLeast(0) else availWidth
            primary.measure(MeasureSpec.makeMeasureSpec(remaining, MeasureSpec.AT_MOST), unboundedH)
            primaryW = primary.measuredWidth
            primaryH = primary.measuredHeight
        }

        val totalW = paddingLeft + primaryW + (if (primaryW > 0 && trailingW > 0) gapPx else 0) + trailingW + paddingRight
        val totalH = paddingTop + max(primaryH, trailingH) + paddingBottom
        setMeasuredDimension(
            resolveSize(totalW, widthMeasureSpec),
            resolveSize(totalH, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val primary = getChildAt(0)
        val trailing = getChildAt(1)
        val innerH = (b - t) - paddingTop - paddingBottom
        var x = paddingLeft
        if (primary != null && primary.visibility != GONE) {
            val top = paddingTop + (innerH - primary.measuredHeight) / 2
            primary.layout(x, top, x + primary.measuredWidth, top + primary.measuredHeight)
            x += primary.measuredWidth
        }
        if (trailing != null && trailing.visibility != GONE) {
            if (x > paddingLeft) x += gapPx
            val top = paddingTop + (innerH - trailing.measuredHeight) / 2
            trailing.layout(x, top, x + trailing.measuredWidth, top + trailing.measuredHeight)
        }
    }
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
    private val primaryBtn = context.artlistButton("", primary = true) {
        onPrimary?.invoke()
    }.apply { isVisible = false }
    private val resetBtn = context.artlistButton(context.getString(R.string.artlist_detail_filter_reset), primary = false) {
        onReset?.invoke()
    }.apply { isVisible = false }
    private var onPrimary: (() -> Unit)? = null
    private var onReset: (() -> Unit)? = null

    init {
        layoutParams = ViewGroup.LayoutParams(-1, -2)
        body.addView(iconTile, LinearLayout.LayoutParams(context.dp(56), context.dp(56)))
        body.addView(message, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(14) })
        body.addView(primaryBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(16) })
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

    fun bind(
        text: CharSequence,
        canResetFilter: Boolean,
        primaryActionText: CharSequence? = null,
        onPrimaryAction: (() -> Unit)? = null,
        onResetFilter: () -> Unit,
    ) {
        message.text = text
        primaryBtn.isVisible = !primaryActionText.isNullOrBlank() && onPrimaryAction != null
        if (primaryBtn.isVisible) {
            primaryBtn.setTextWithIcon(primaryActionText!!, R.drawable.ic_add_black_24dp, sizeDp = 18, gapDp = 6)
        }
        onPrimary = onPrimaryAction
        resetBtn.isVisible = canResetFilter
        onReset = onResetFilter
    }
}

internal class ArtlistSkeleton(
    context: Context,
    private val picker: Boolean = false,
) : FeedSkeletonView(context) {
    override fun buildBlocks(w: Float, h: Float, out: MutableList<SkeletonBlock>) {
        val cardWidth = minOf(w - 32 * density, 720 * density)
        if (cardWidth <= 0f) return
        val cardLeft = (w - cardWidth) / 2f
        val innerPad = 14 * density
        val contentLeft = cardLeft + innerPad
        val contentW = (cardWidth - innerPad * 2f).coerceAtLeast(80 * density)
        var top = 12 * density

        if (picker) {
            val coverSize = 64 * density
            val pillW = 72 * density
            while (top < h) {
                out.add(block(contentLeft, top + 12 * density, coverSize, coverSize, 14 * density))
                val textLeft = contentLeft + coverSize + 12 * density
                val textW = (contentW - coverSize - pillW - 24 * density).coerceAtLeast(60 * density)
                out.add(block(textLeft, top + 16 * density, textW * 0.85f, 16 * density, 5 * density))
                out.add(block(textLeft, top + 40 * density, textW * 0.60f, 12 * density, 4 * density))
                out.add(block(textLeft, top + 58 * density, textW * 0.48f, 11 * density, 4 * density))
                out.add(block(cardLeft + cardWidth - innerPad - pillW, top + 30 * density, pillW, 28 * density, 14 * density))
                top += 100 * density
            }
            return
        }

        val coverSize = 84 * density
        while (top < h) {
            // 1:1 cover deck + atmospheric stage text rows + quick action circle
            val stageTop = top + 14 * density
            out.add(block(contentLeft, stageTop + 6 * density, coverSize, coverSize, 16 * density))
            val textLeft = contentLeft + coverSize + 13 * density
            val circleSize = 34 * density
            val titleW = (cardLeft + cardWidth - innerPad - textLeft - circleSize - 8 * density).coerceAtLeast(80 * density)
            out.add(block(textLeft, stageTop + 8 * density, titleW * 0.92f, 18 * density, 6 * density))
            out.add(block(cardLeft + cardWidth - innerPad - circleSize, stageTop + 6 * density, circleSize, circleSize, 17 * density))
            out.add(block(textLeft, stageTop + 34 * density, titleW * 0.56f, 16 * density, 8 * density))
            out.add(block(textLeft, stageTop + 62 * density, titleW * 0.72f, 14 * density, 5 * density))

            // Curator note line
            val noteTop = stageTop + coverSize + 24 * density
            out.add(block(contentLeft, noteTop, contentW * 0.84f, 13 * density, 4 * density))

            // Curator avatar + name footer
            val footerTop = noteTop + 24 * density
            out.add(block(contentLeft, footerTop, 26 * density, 26 * density, 13 * density))
            out.add(block(contentLeft + 34 * density, footerTop + 6 * density, contentW * 0.34f, 13 * density, 4 * density))

            top += 206 * density
        }
    }
}
