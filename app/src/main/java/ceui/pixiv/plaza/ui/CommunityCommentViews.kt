package ceui.pixiv.plaza.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import ceui.pixiv.witstudio.haptic.WitHaptics
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import ceui.lisa.R
import ceui.lisa.utils.GlideUrlChild
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.SkeletonBlock
import ceui.pixiv.plaza.PlazaPost
import ceui.pixiv.session.SessionManager
import ceui.pixiv.sticker.StickerImageView
import ceui.pixiv.sticker.StickerPicker
import ceui.pixiv.utils.DateParse
import ceui.pixiv.witstudio.theme.V3Palette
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
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import com.google.android.flexbox.FlexWrap
import com.google.android.flexbox.FlexboxLayout
import java.text.NumberFormat

internal interface CommentThreadCallbacks {
    fun onLike(comment: PlazaPost)
    fun onReact(comment: PlazaPost, emoji: String)
    fun onReply(comment: PlazaPost)
    fun onDelete(comment: PlazaPost)
    fun onImage(comment: PlazaPost, index: Int, view: View)
    fun onExpandThread(rootComment: PlazaPost)
    fun onAuthorClick(uid: Long)
}

/**
 * Full-width tinted section header band ("评论 (N)"), referencing ProjZ comment section divider
 * while inheriting V3 day/night palette and Montserrat typography.
 */
internal class CommentSectionHeaderView(context: Context) : FrameLayout(context) {
    private val palette = V3Palette.from(context)
    private val titleView = context.label("", 13.5f, 600, context.color(R.color.v3_text_2)).apply {
        fontFeatureSettings = "tnum"
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val inner = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(16), context.dp(10), context.dp(16), context.dp(10))
        addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
    }

    init {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        val tint = ColorUtils.compositeColors(
            V3Palette.withAlpha(palette.primary, if (palette.isDark) 0.10f else 0.06f),
            context.color(R.color.v3_bg),
        )
        setBackgroundColor(tint)
        addView(inner, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
        addView(
            View(context).apply { setBackgroundColor(palette.cardHairline) },
            LayoutParams(LayoutParams.MATCH_PARENT, context.hairlinePx(), Gravity.BOTTOM),
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val fullW = MeasureSpec.getSize(widthMeasureSpec)
        val capped = minOf(fullW, context.dp(720))
        if (inner.layoutParams.width != capped) {
            inner.layoutParams.width = capped
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun bind(count: Int) {
        titleView.text = context.getString(R.string.plaza_comments_title, count)
    }
}

/**
 * Unified comment thread row for both Plaza posts and Artlists:
 * - Root comment with 36dp avatar, optional [Author] badge, collapsible body ("See All"),
 *   optional media thumbnails, heart + emoji/sticker reaction pills + add-reaction pill,
 *   and relative-time + Reply footer.
 * - Indented 2nd-level replies aligned to the root comment text column, showing "Reply to: Name",
 *   full reactions, and inline "Read More (N)" expansion.
 */
internal class CommentThreadView(
    context: Context,
    private val glide: RequestManager = Glide.with(context),
    private val viewerUid: () -> Long = { SessionManager.loggedInUid },
) : FrameLayout(context) {

    private val palette = V3Palette.from(context)
    private val column = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val rootEntry = CommentEntryView(context, glide, viewerUid, isChild = false)
    private val childContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val readMoreLabel = context.label("", 13f, 600, palette.textAccent).apply {
        fontFeatureSettings = "tnum"
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val readMoreSpinner = ProgressBar(context).apply {
        indeterminateTintList = ColorStateList.valueOf(palette.textAccent)
        isVisible = false
    }
    private val readMoreRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(44)
        setPadding(context.dp(64), context.dp(4), context.dp(16), context.dp(10))
        background = context.ripple(null, shape(0f, Color.WHITE))
        isClickable = true
        isFocusable = true
        addView(readMoreLabel, LinearLayout.LayoutParams(-2, -2))
        addView(
            readMoreSpinner,
            LinearLayout.LayoutParams(context.dp(16), context.dp(16)).apply { marginStart = context.dp(8) },
        )
        isVisible = false
    }
    private val bottomDivider = View(context).apply {
        setBackgroundColor(palette.cardHairline)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val childPool = ArrayList<CommentEntryView>()
    private val expandedTextIds = HashSet<Long>()

    init {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        column.addView(rootEntry, LinearLayout.LayoutParams(-1, -2))
        column.addView(childContainer, LinearLayout.LayoutParams(-1, -2))
        column.addView(readMoreRow, LinearLayout.LayoutParams(-1, -2))
        addView(column, LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
        addView(bottomDivider, LayoutParams(-1, context.hairlinePx(), Gravity.BOTTOM))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val fullW = MeasureSpec.getSize(widthMeasureSpec)
        val capped = minOf(fullW, context.dp(720))
        if (column.layoutParams.width != capped) {
            column.layoutParams.width = capped
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun bind(
        root: PlazaPost,
        targetOwnerUid: Long,
        expansion: CommentThreadExpansion?,
        busyIds: Set<Long>,
        callbacks: CommentThreadCallbacks,
    ) {
        rootEntry.bind(
            comment = root,
            targetOwnerUid = targetOwnerUid,
            busy = root.id in busyIds,
            textExpanded = root.id in expandedTextIds,
            onToggleTextExpand = {
                if (!expandedTextIds.add(root.id)) expandedTextIds.remove(root.id)
                rootEntry.setTextExpanded(root.id in expandedTextIds)
            },
            callbacks = callbacks,
        )

        val children = mergedThreadReplies(root, expansion)
        val remaining = remainingThreadRepliesCount(root, children.size, expansion)
        val loadingMore = expansion?.loading == true

        // Recycle surplus child views cleanly
        for (i in children.size until childPool.size) {
            childPool[i].clear()
        }
        childContainer.removeAllViews()
        childContainer.isVisible = children.isNotEmpty()

        children.forEachIndexed { idx, child ->
            val divider = View(context).apply {
                setBackgroundColor(palette.cardHairline)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            childContainer.addView(
                divider,
                LinearLayout.LayoutParams(-1, context.hairlinePx()).apply {
                    marginStart = context.dp(if (idx == 0) 64 else 104)
                    marginEnd = context.dp(16)
                },
            )
            val entry = if (idx < childPool.size) {
                childPool[idx]
            } else {
                CommentEntryView(context, glide, viewerUid, isChild = true).also { childPool.add(it) }
            }
            entry.bind(
                comment = child,
                targetOwnerUid = targetOwnerUid,
                busy = child.id in busyIds,
                textExpanded = child.id in expandedTextIds,
                onToggleTextExpand = {
                    if (!expandedTextIds.add(child.id)) expandedTextIds.remove(child.id)
                    entry.setTextExpanded(child.id in expandedTextIds)
                },
                callbacks = callbacks,
            )
            childContainer.addView(entry, LinearLayout.LayoutParams(-1, -2))
        }

        val showReadMore = remaining > 0 || loadingMore
        readMoreRow.isVisible = showReadMore
        if (showReadMore) {
            readMoreSpinner.isVisible = loadingMore
            readMoreLabel.text = if (loadingMore) {
                context.getString(R.string.comment_loading_replies)
            } else {
                context.getString(R.string.comment_read_more_replies, remaining)
            }
            readMoreRow.isEnabled = !loadingMore
            readMoreRow.setOnClickListener {
                if (!loadingMore) callbacks.onExpandThread(root)
            }
        } else {
            readMoreRow.setOnClickListener(null)
        }
    }

    fun clear() {
        rootEntry.clear()
        childPool.forEach { it.clear() }
        expandedTextIds.clear()
    }
}

/**
 * Single comment row (root or nested child reply).
 * Measures real body line count without ellipsize to decide "See All" visibility cleanly.
 */
private class CommentEntryView(
    context: Context,
    private val glide: RequestManager,
    private val viewerUid: () -> Long,
    private val isChild: Boolean,
) : LinearLayout(context) {

    private val palette = V3Palette.from(context)
    private var renderedAvatarKey: Pair<Long, String?>? = null
    private var renderedImageKeys: List<String>? = null
    private var isTextExpanded = false
    private var currentCommentId = 0L

    private val avatar = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = palette.pillSecondary(context.dpF(999f), context.hairlinePx())
        clipToOutline = true
    }
    private val authorBadge = context.label(
        context.getString(R.string.comment_badge_author),
        10.5f,
        700,
        palette.textAccent,
    ).apply {
        setPadding(context.dp(6), context.dp(2), context.dp(6), context.dp(2))
        background = shape(context.dpF(6f), palette.alpha15, palette.alpha30, context.hairlinePx())
        maxLines = 1
        isVisible = false
    }
    private val nameView = context.label("", if (isChild) 13.5f else 14f, 600, context.color(R.color.v3_text_1)).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val moreBtn = ImageView(context).apply {
        setImageResource(R.drawable.ic_more_vert_black_24dp)
        imageTintList = ColorStateList.valueOf(context.color(R.color.v3_text_2))
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = context.getString(R.string.plaza_more_menu)
        background = context.ripple(null, shape(context.dpF(999f), Color.WHITE))
        isClickable = true
        isFocusable = true
    }
    private val replyToView = context.label("", 12f, 500, context.color(R.color.v3_text_2)).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isVisible = false
    }
    private val bodyView = context.label("", if (isChild) 14f else 14.5f, 400, context.color(R.color.v3_text_1)).apply {
        lineHeightRatio(1.52f)
        // Intentionally NO ellipsize so real full lineCount can be measured in onMeasure per V3 spec.
    }
    private val seeAllView = context.label(context.getString(R.string.comment_see_all), 13f, 600, palette.textAccent).apply {
        setPadding(0, context.dp(4), context.dp(12), context.dp(4))
        isClickable = true
        isFocusable = true
        isVisible = false
    }
    private val mediaRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        isVisible = false
    }
    private val stickerReactionsBox = FlexboxLayout(context).apply {
        flexWrap = FlexWrap.WRAP
        isVisible = false
    }
    private val reactionsBox = FlexboxLayout(context).apply {
        flexWrap = FlexWrap.WRAP
    }
    private val timeView = context.label("", 12f, 500, context.color(R.color.v3_text_2)).apply {
        fontFeatureSettings = "tnum"
        maxLines = 1
    }
    private val replyBtn = context.label(
        context.getString(R.string.plaza_reply),
        12.5f,
        600,
        context.color(R.color.v3_text_1),
    ).apply {
        setPadding(context.dp(10), context.dp(6), context.dp(10), context.dp(6))
        background = context.ripple(null, shape(context.dpF(10f), Color.WHITE))
        isClickable = true
        isFocusable = true
        pressScale(0.95f)
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.TOP
        setPaddingRelative(
            context.dp(if (isChild) 64 else 16),
            context.dp(if (isChild) 10 else 14),
            context.dp(16),
            context.dp(10),
        )

        val avatarSize = context.dp(if (isChild) 30 else 36)
        val avatarGap = context.dp(if (isChild) 10 else 12)
        addView(avatar, LayoutParams(avatarSize, avatarSize).apply { marginEnd = avatarGap })

        val rightCol = LinearLayout(context).apply { orientation = VERTICAL }

        val headerRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(authorBadge, LayoutParams(-2, -2).apply { marginEnd = context.dp(6) })
            addView(nameView, LayoutParams(0, -2, 1f))
            addView(
                moreBtn,
                LayoutParams(context.dp(40), context.dp(36)).apply {
                    marginEnd = -context.dp(10)
                    topMargin = -context.dp(6)
                    bottomMargin = -context.dp(6)
                },
            )
        }
        rightCol.addView(headerRow, LayoutParams(-1, -2))
        rightCol.addView(replyToView, LayoutParams(-1, -2).apply { topMargin = context.dp(2) })
        rightCol.addView(bodyView, LayoutParams(-1, -2).apply { topMargin = context.dp(5) })
        rightCol.addView(seeAllView, LayoutParams(-2, -2).apply { topMargin = context.dp(2) })
        rightCol.addView(mediaRow, LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
        rightCol.addView(stickerReactionsBox, LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
        rightCol.addView(reactionsBox, LayoutParams(-1, -2).apply { topMargin = context.dp(6) })

        val footerRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(timeView, LayoutParams(-2, -2))
            addView(replyBtn, LayoutParams(-2, -2).apply { marginStart = context.dp(8) })
        }
        rightCol.addView(footerRow, LayoutParams(-1, -2).apply { topMargin = context.dp(2) })

        addView(rightCol, LayoutParams(0, -2, 1f))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (!bodyView.isVisible || isTextExpanded || bodyView.layout == null) return
        val shouldShowToggle = bodyView.lineCount > COLLAPSED_MAX_LINES
        if (seeAllView.isVisible != shouldShowToggle) {
            seeAllView.isVisible = shouldShowToggle
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    fun setTextExpanded(expanded: Boolean) {
        isTextExpanded = expanded
        bodyView.maxLines = if (expanded) Int.MAX_VALUE else COLLAPSED_MAX_LINES
        seeAllView.text = context.getString(
            if (expanded) R.string.comment_see_less else R.string.comment_see_all,
        )
        requestLayout()
    }

    fun bind(
        comment: PlazaPost,
        targetOwnerUid: Long,
        busy: Boolean,
        textExpanded: Boolean,
        onToggleTextExpand: () -> Unit,
        callbacks: CommentThreadCallbacks,
    ) {
        currentCommentId = comment.id
        isTextExpanded = textExpanded

        // Avatar
        val avatarKey = comment.uid to comment.avatarUrl
        if (renderedAvatarKey != avatarKey) {
            renderedAvatarKey = avatarKey
            glide.load(comment.avatarUrl?.let { GlideUrlChild(it) })
                .placeholder(R.drawable.chat_avatar_placeholder)
                .error(R.drawable.chat_avatar_placeholder)
                .circleCrop()
                .into(avatar)
        }
        avatar.contentDescription = context.getString(R.string.plaza_view_profile, comment.displayName)
        avatar.setOnClickListener { callbacks.onAuthorClick(comment.uid) }

        // Author badge + display name
        authorBadge.isVisible = targetOwnerUid > 0L && comment.uid == targetOwnerUid
        nameView.text = comment.displayName.ifBlank { "#${comment.uid}" }
        nameView.setOnClickListener { callbacks.onAuthorClick(comment.uid) }

        moreBtn.isEnabled = !busy
        moreBtn.setOnClickListener {
            context.showPostMenu(comment, callbacks::onDelete)
        }

        // Reply-to subtitle (matching ProjZ "Reply to: Carl Richard")
        val targetName = comment.replyToDisplayName?.takeIf { it.isNotBlank() }
        val showReplyTo = isChild && targetName != null &&
            (comment.replyTo != comment.threadRootId || comment.replyToUid != comment.uid)
        replyToView.isVisible = showReplyTo
        if (showReplyTo) {
            val prefix = context.getString(R.string.comment_reply_to_prefix)
            val full = "$prefix $targetName"
            replyToView.text = SpannableStringBuilder(full).apply {
                val start = prefix.length + 1
                setSpan(ForegroundColorSpan(palette.textAccent), start, full.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(Typeface.BOLD), start, full.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        // Body text + collapsible "See All" (no ellipsize so bodyView.lineCount reports true full lines)
        bodyView.text = comment.text
        bodyView.isVisible = comment.text.isNotBlank()
        val likelyLong = comment.text.length > 120 || comment.text.count { it == '\n' } >= COLLAPSED_MAX_LINES
        bodyView.maxLines = if (isTextExpanded) Int.MAX_VALUE else COLLAPSED_MAX_LINES
        seeAllView.isVisible = bodyView.isVisible && (isTextExpanded || likelyLong)
        seeAllView.text = context.getString(
            if (isTextExpanded) R.string.comment_see_less else R.string.comment_see_all,
        )
        seeAllView.setOnClickListener { onToggleTextExpand() }

        // Optional attached images
        bindMedia(comment, callbacks)

        // Reactions row (heart + emoji/sticker reactions + add reaction button)
        bindReactions(comment, busy, callbacks)

        // Footer: relative time + Reply
        timeView.text = DateParse.getTimeAgo(context, comment.createdAt)
        replyBtn.setOnClickListener {
            WitHaptics.tick(it)
            callbacks.onReply(comment)
        }
    }

    private fun bindMedia(comment: PlazaPost, callbacks: CommentThreadCallbacks) {
        val imgs = comment.images
        mediaRow.isVisible = imgs.isNotEmpty()
        if (imgs.isEmpty()) {
            if (renderedImageKeys != null) {
                clearMediaViews()
                renderedImageKeys = null
            }
            return
        }
        val viewer = viewerUid()
        val keys = imgs.take(5).map { "media:$viewer:${it.mediaId}" }
        if (renderedImageKeys == keys) return
        clearMediaViews()
        renderedImageKeys = keys
        val thumbSize = context.dp(if (imgs.size == 1) 128 else 58)
        val gap = context.dp(6)
        imgs.take(5).forEachIndexed { idx, image ->
            val photo = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = shape(context.dpF(10f), palette.alpha08)
                clipToOutline = true
                contentDescription = context.getString(R.string.plaza_image_accessibility, idx + 1, imgs.size)
                setOnClickListener { callbacks.onImage(comment, idx, this) }
            }
            val height = if (imgs.size == 1 && image.width > 0 && image.height > 0) {
                (thumbSize * image.height / image.width).coerceIn(context.dp(84), context.dp(170))
            } else thumbSize
            mediaRow.addView(
                photo,
                LayoutParams(thumbSize, height).apply { if (idx > 0) marginStart = gap },
            )
            glide.load(PlazaMediaUrl(image, viewer, preview = true))
                .override(thumbSize, height)
                .dontAnimate()
                .error(android.R.drawable.ic_menu_report_image)
                .into(photo)
        }
    }

    private fun bindReactions(
        comment: PlazaPost,
        busy: Boolean,
        callbacks: CommentThreadCallbacks,
    ) {
        reactionsBox.removeAllViews()
        val numbers = NumberFormat.getIntegerInstance(context.resources.configuration.locales[0])
        val pillHeight = context.dp(28).coerceAtLeast(
            (context.resources.configuration.fontScale * context.dp(28)).toInt(),
        )

        fun addPill(
            text: String,
            icon: Int? = null,
            selected: Boolean = false,
            description: String,
            stickerId: Long? = null,
            iconTint: Int? = null,
            onClick: (ImageView?) -> Unit,
        ) {
            val outer = FrameLayout(context).apply {
                minimumWidth = context.dp(40)
                minimumHeight = context.dp(40)
                isClickable = true
                isFocusable = true
                isEnabled = !busy
                isSelected = selected
                alpha = if (busy) 0.55f else 1f
                contentDescription = description
                pressScale(0.94f)
            }
            val inner = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
                minimumWidth = context.dp(36)
                isDuplicateParentStateEnabled = true
                setPadding(context.dp(10), 0, context.dp(10), 0)
                background = context.ripple(
                    if (selected) shape(999f, palette.alpha20, palette.alpha30, context.hairlinePx())
                    else shape(999f, palette.alpha08),
                    shape(999f, Color.WHITE),
                )
            }
            var glyph: ImageView? = null
            if (stickerId != null) {
                val size = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, 17f, resources.displayMetrics,
                ).toInt()
                inner.addView(
                    StickerImageView(context).apply { bind(stickerId, resourceSize = 64) },
                    LayoutParams(size, size),
                )
            }
            if (icon != null) {
                glyph = ImageView(context).apply {
                    setImageResource(icon)
                    imageTintList = ColorStateList.valueOf(
                        iconTint ?: if (selected) palette.textAccent else context.color(R.color.v3_text_2),
                    )
                }
                inner.addView(glyph, LayoutParams(context.dp(17), context.dp(17)))
            }
            if (text.isNotEmpty()) {
                val split = if (icon == null && stickerId == null) text.split(" ", limit = 2) else listOf(text.trim())
                split.forEachIndexed { idx, value ->
                    val isEmoji = split.size == 2 && idx == 0
                    inner.addView(
                        context.label(
                            value,
                            if (isEmoji) 15.5f else 12.5f,
                            if (isEmoji) 400 else 600,
                            if (selected) palette.textAccent else context.color(R.color.v3_text_2),
                        ).apply { if (!isEmoji) fontFeatureSettings = "tnum" },
                        LayoutParams(-2, -2).apply {
                            if (idx > 0 || icon != null || stickerId != null) marginStart = context.dp(5)
                        },
                    )
                }
            }
            outer.setOnClickListener { onClick(glyph) }
            outer.addView(inner, FrameLayout.LayoutParams(-2, pillHeight, Gravity.CENTER))
            reactionsBox.addView(
                outer,
                FlexboxLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(4) },
            )
        }

        // 1. Heart like pill
        addPill(
            text = if (comment.likeCount > 0) numbers.format(comment.likeCount) else "",
            icon = if (comment.liked) R.drawable.ic_like_heart_fill else R.drawable.ic_like_heart_outline,
            selected = comment.liked,
            description = context.getString(if (comment.liked) R.string.plaza_unlike else R.string.plaza_like),
            iconTint = if (comment.liked) context.color(R.color.v3_pink) else null,
        ) { glyph ->
            if (glyph != null && motionEnabled()) {
                glyph.animate().cancel()
                glyph.scaleX = 1f
                glyph.scaleY = 1f
                glyph.animate().scaleX(1.25f).scaleY(1.25f).setDuration(120)
                    .withEndAction {
                        glyph.animate().scaleX(1f).scaleY(1f).setDuration(220)
                            .setInterpolator(OvershootInterpolator()).start()
                    }.start()
            }
            callbacks.onLike(comment)
        }

        // 2. Illustrated Shaft-chan sticker reactions render as square tiles above compact pills.
        val (squareStickers, pillReactions) = comment.reactions.partition(::isSquareStickerReaction)
        stickerReactionsBox.bindSquareStickerReactions(
            reactions = squareStickers,
            palette = palette,
            tileDp = 68,
            busy = busy,
            onReact = { reaction -> callbacks.onReact(comment, reaction.emoji) },
        )
        (reactionsBox.layoutParams as? MarginLayoutParams)?.let { lp ->
            val top = context.dp(if (squareStickers.isNotEmpty()) 2 else 6)
            if (lp.topMargin != top) {
                lp.topMargin = top
                reactionsBox.layoutParams = lp
            }
        }

        // 3. Compact emoji & Weaver sticker reaction pills
        pillReactions.forEach { reaction ->
            val count = numbers.format(reaction.count)
            addPill(
                text = if (reaction.stickerId != null) count else "${reaction.emoji} $count",
                selected = reaction.selected,
                description = context.getString(
                    R.string.plaza_react_emoji,
                    if (reaction.stickerId != null) context.getString(R.string.sticker_title) else reaction.emoji,
                ),
                stickerId = reaction.stickerId,
            ) {
                callbacks.onReact(comment, reaction.emoji)
            }
        }

        // 3. Add reaction (+emoji/sticker) pill
        addPill(
            text = "",
            icon = R.drawable.chat_ic_emoji,
            description = context.getString(R.string.plaza_add_reaction),
        ) {
            StickerPicker.show(context) { sticker ->
                callbacks.onReact(comment, "sticker:${sticker.stickerId}")
            }
        }
    }

    private fun clearMediaViews() {
        for (i in 0 until mediaRow.childCount) {
            val child = mediaRow.getChildAt(i)
            if (child is ImageView) glide.clear(child)
        }
        mediaRow.removeAllViews()
    }

    fun clear() {
        glide.clear(avatar)
        renderedAvatarKey = null
        clearMediaViews()
        renderedImageKeys = null
        stickerReactionsBox.removeAllViews()
        stickerReactionsBox.isVisible = false
    }

    companion object {
        private const val COLLAPSED_MAX_LINES = 4
    }
}

/** Lightweight comment skeleton matching CommentThreadView geometry. */
internal class CommentListSkeletonView(context: Context) : FeedSkeletonView(context) {
    init {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(320))
    }

    override fun buildBlocks(w: Float, h: Float, out: MutableList<SkeletonBlock>) {
        val colW = minOf(w, 720f * density)
        val left = (w - colW) / 2f + 16f * density
        val avatar = 36f * density
        val textLeft = left + 48f * density
        val textW = (colW - 80f * density).coerceAtLeast(80f * density)
        val rowH = 104f * density
        var y = 16f * density
        repeat(3) {
            if (y + 84f * density > h) return
            out += SkeletonBlock(RectF(left, y, left + avatar, y + avatar), avatar / 2f)
            out += SkeletonBlock(RectF(textLeft, y + 2f * density, textLeft + textW * 0.34f, y + 16f * density), 7f * density)
            out += SkeletonBlock(RectF(textLeft, y + 26f * density, textLeft + textW, y + 40f * density), 7f * density)
            out += SkeletonBlock(RectF(textLeft, y + 46f * density, textLeft + textW * 0.68f, y + 60f * density), 7f * density)
            out += SkeletonBlock(RectF(textLeft, y + 68f * density, textLeft + 52f * density, y + 88f * density), 10f * density)
            out += SkeletonBlock(RectF(textLeft + 60f * density, y + 68f * density, textLeft + 106f * density, y + 88f * density), 10f * density)
            y += rowH
        }
    }
}
