package ceui.pixiv.ui.notification

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.transformer.CpuBlurTransformation
import ceui.lisa.utils.GlideUrlChild
import ceui.pixiv.community.CommunityNotificationItem
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.SkeletonBlock
import ceui.pixiv.sticker.StickerImageView
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.utils.DateParse
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.RequestManager
import com.bumptech.glide.request.RequestOptions

internal class CommunityNotificationRowBinding(
    private val view: CommunityNotificationRowView,
) : ViewBinding {
    override fun getRoot(): CommunityNotificationRowView = view
}

/**
 * Edge-to-edge V3 notification row following the plaza/comment flat-row recipe:
 * - Unread indicator: 3dp themed accent bar + gentle alpha08 surface wash.
 * - Avatar: 44dp circular actor avatar (or twin stacked avatars when grouped), tappable to profile.
 * - Content: bold actor name + action description + optional emoji/sticker pill + optional reply
 *   quote block + target reference & relative time (v3_text_2 for >= 4.5:1 readability).
 * - Trailing slot: 52dp rounded target thumbnail OR 48dp-touch-target inline "Follow back" pill.
 */
internal class CommunityNotificationRowView(context: Context) : FrameLayout(context) {
    private val palette = V3Palette.from(context)
    private val baseBg = context.color(R.color.v3_bg)
    private val unreadBg = ColorUtils.compositeColors(palette.alpha08, baseBg)
    private val quoteBg = ColorUtils.compositeColors(palette.alpha08, palette.cardFill)

    private val unreadStrip = View(context).apply {
        background = shape(context.dpF(3f), palette.primary)
        isVisible = false
    }

    private val contentRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.TOP
        setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
    }

    private val avatarBox = FrameLayout(context).apply {
        isClickable = true
        isFocusable = true
    }

    private val primaryAvatar = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = shape(context.dpF(999f), context.color(R.color.v3_surface_2))
        clipToOutline = true
    }

    private val secondaryAvatar = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = shape(context.dpF(999f), context.color(R.color.v3_surface_2), baseBg, context.dp(2))
        clipToOutline = true
        isVisible = false
    }

    private val textColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }

    private val headlineRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val headlineText = context.label("", 14f, 400, context.color(R.color.v3_text_1)).apply {
        lineHeightRatio(1.4f)
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
    }

    private val reactionPill = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
        background = shape(context.dpF(999f), palette.alpha08, palette.alpha15, context.hairlinePx())
        isVisible = false
    }

    private val reactionEmoji = context.label("", 15f, 500, context.color(R.color.v3_text_1)).apply {
        isVisible = false
    }

    private val reactionSticker = StickerImageView(context).apply {
        isVisible = false
    }

    private val quoteBox = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = shape(context.dpF(12f), quoteBg)
        setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
        isVisible = false
    }

    private val quoteBar = View(context).apply {
        background = shape(context.dpF(2f), palette.primary)
    }

    private val quoteText = context.label("", 13.5f, 400, readableInkOn(quoteBg)).apply {
        lineHeightRatio(1.4f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    private val metaText = context.label("", 12f, 500, context.color(R.color.v3_text_2)).apply {
        lineHeightRatio(1.4f)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        fontFeatureSettings = "tnum"
    }

    private val targetThumb = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = shape(context.dpF(12f), context.color(R.color.v3_surface_2))
        clipToOutline = true
        isVisible = false
    }

    private val followButton = context.label("", 13f, 600, palette.onPrimary).apply {
        gravity = Gravity.CENTER
        minWidth = context.dp(74)
        minHeight = context.dp(48)
        setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(6))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isClickable = true
        isFocusable = true
        pressScale()
        isVisible = false
    }

    private var boundAvatarKey: Pair<String?, String?>? = null
    private var boundThumbKey: Pair<String?, Boolean>? = null
    private var boundStickerId: Long? = null

    init {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        isClickable = true
        isFocusable = true

        avatarBox.addView(
            primaryAvatar,
            LayoutParams(context.dp(44), context.dp(44), Gravity.TOP or Gravity.START),
        )
        avatarBox.addView(
            secondaryAvatar,
            LayoutParams(context.dp(24), context.dp(24), Gravity.BOTTOM or Gravity.END),
        )
        contentRow.addView(
            avatarBox,
            LinearLayout.LayoutParams(context.dp(48), context.dp(48)).apply {
                marginEnd = context.dp(10)
            },
        )

        reactionPill.addView(reactionEmoji, LinearLayout.LayoutParams(-2, -2))
        reactionPill.addView(reactionSticker, LinearLayout.LayoutParams(context.dp(22), context.dp(22)))

        headlineRow.addView(headlineText, LinearLayout.LayoutParams(0, -2, 1f))
        textColumn.addView(headlineRow, LinearLayout.LayoutParams(-1, -2))
        textColumn.addView(
            reactionPill,
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(6) },
        )

        quoteBox.addView(
            quoteBar,
            LinearLayout.LayoutParams(context.dp(3), context.dp(28)).apply { marginEnd = context.dp(8) },
        )
        quoteBox.addView(quoteText, LinearLayout.LayoutParams(0, -2, 1f))
        textColumn.addView(
            quoteBox,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
        )
        textColumn.addView(
            metaText,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) },
        )

        contentRow.addView(
            textColumn,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = context.dp(12) },
        )
        contentRow.addView(
            targetThumb,
            LinearLayout.LayoutParams(context.dp(52), context.dp(52)).apply { gravity = Gravity.TOP },
        )
        contentRow.addView(
            followButton,
            LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_VERTICAL },
        )

        addView(contentRow, LayoutParams(-1, -2))
        addView(
            unreadStrip,
            LayoutParams(context.dp(3), LayoutParams.MATCH_PARENT, Gravity.START).apply {
                topMargin = context.dp(14)
                bottomMargin = context.dp(14)
            },
        )
    }

    private fun readableInkOn(bg: Int): Int {
        val primary = context.color(R.color.v3_text_1)
        return if (ColorUtils.calculateContrast(primary, bg) >= 4.5) primary
        else if (ColorUtils.calculateContrast(Color.WHITE, bg) > ColorUtils.calculateContrast(Color.BLACK, bg)) {
            Color.WHITE
        } else {
            Color.BLACK
        }
    }

    fun bind(
        item: CommunityNotificationItem,
        isFollowingActor: Boolean,
        followBusy: Boolean,
        blurR18: Boolean,
        glide: RequestManager,
        onRowClick: () -> Unit,
        onAvatarClick: () -> Unit,
        onFollowClick: () -> Unit,
    ) {
        val unread = !item.read
        unreadStrip.isVisible = unread
        val rowBg = if (unread) unreadBg else baseBg
        background = context.ripple(ColorDrawable(rowBg), ColorDrawable(Color.WHITE))
        setOnClickListener { onRowClick() }
        avatarBox.setOnClickListener { onAvatarClick() }
        avatarBox.contentDescription = context.getString(R.string.plaza_view_profile, item.actorName.ifBlank { item.actorUid.toString() })

        // Primary & optional stacked secondary avatar for grouped likes/saves
        val secondUrl = item.extraActors.firstOrNull()?.avatarUrl
        val avatarKey = item.actorAvatarUrl to if (item.actorCount > 1) secondUrl else null
        if (boundAvatarKey != avatarKey) {
            boundAvatarKey = avatarKey
            loadCircleAvatar(glide, primaryAvatar, item.actorAvatarUrl)
            if (item.actorCount > 1) {
                secondaryAvatar.isVisible = true
                loadCircleAvatar(glide, secondaryAvatar, secondUrl)
            } else {
                glide.clear(secondaryAvatar)
                secondaryAvatar.isVisible = false
            }
        }
        primaryAvatar.background = if (unread) {
            shape(context.dpF(999f), context.color(R.color.v3_surface_2), palette.primary, context.dpF(1.5f).toInt().coerceAtLeast(1))
        } else {
            shape(context.dpF(999f), context.color(R.color.v3_surface_2))
        }

        // Headline: Bold actor(s) + action verb
        headlineText.text = buildHeadline(item)

        // Reaction preview pill
        val reaction = item.reactionKey?.takeIf { item.type == "plaza_react" && it.isNotBlank() }
        if (reaction != null) {
            reactionPill.isVisible = true
            val stickerId = reaction.takeIf { it.startsWith("sticker:") }?.substringAfter(':')?.toLongOrNull()
            if (stickerId != null) {
                reactionEmoji.isVisible = false
                reactionSticker.isVisible = true
                if (boundStickerId != stickerId) {
                    boundStickerId = stickerId
                    reactionSticker.bind(stickerId, resourceSize = 64)
                }
            } else {
                if (boundStickerId != null) {
                    boundStickerId = null
                    reactionSticker.bind(null)
                }
                reactionSticker.isVisible = false
                reactionEmoji.isVisible = true
                reactionEmoji.text = reaction
            }
        } else {
            if (boundStickerId != null) {
                boundStickerId = null
                reactionSticker.bind(null)
            }
            reactionPill.isVisible = false
            reactionSticker.isVisible = false
            reactionEmoji.isVisible = false
        }

        // Reply snippet quote block
        val snippet = item.snippet.trim()
        if (snippet.isNotEmpty() && (
                item.type == "plaza_reply" ||
                    item.type == "plaza_comment_reply" ||
                    item.type == "artlist_comment" ||
                    item.type == "artlist_comment_reply"
                )
        ) {
            quoteBox.isVisible = true
            quoteText.text = snippet
        } else {
            quoteBox.isVisible = false
        }

        // Target reference + relative time
        val timeLabel = DateParse.getTimeAgo(context, item.createdAt)
        val contextLabel = when {
            (item.type == "artlist_save" || item.type == "artlist_comment") && item.targetTitle.isNotBlank() ->
                context.getString(R.string.community_notif_target_artlist, item.targetTitle)
            item.targetTitle.isNotBlank() -> item.targetTitle
            else -> ""
        }
        metaText.text = listOf(contextLabel, timeLabel).filter { it.isNotBlank() }.joinToString(" · ")

        // Trailing element: inline follow-back button for community_follow, else target thumbnail
        if (item.type == "community_follow") {
            glide.clear(targetThumb)
            boundThumbKey = null
            targetThumb.isVisible = false
            followButton.isVisible = true
            followButton.isEnabled = !followBusy
            followButton.alpha = if (followBusy) 0.55f else 1f
            val insetPx = context.dp(6)
            val pillDrawable = if (isFollowingActor) {
                palette.pillSecondary(999f, context.hairlinePx())
            } else {
                palette.pillPrimary(999f)
            }
            followButton.background = ZeroPaddingInsetDrawable(pillDrawable, 0, insetPx, 0, insetPx)
            followButton.setTextColor(if (isFollowingActor) palette.textAccent else palette.onPrimary)
            followButton.setText(
                if (isFollowingActor) R.string.community_mutual_followed
                else R.string.community_follow_back,
            )
            followButton.setOnClickListener { if (!followBusy) onFollowClick() }
        } else {
            followButton.isVisible = false
            val thumbUrl = item.targetThumbUrl?.takeIf { it.isNotBlank() }
            val shouldBlur = blurR18 && item.targetXRestrict > 0
            if (thumbUrl != null) {
                targetThumb.isVisible = true
                val thumbKey = thumbUrl to shouldBlur
                if (boundThumbKey != thumbKey) {
                    boundThumbKey = thumbKey
                    val model: Any = if (thumbUrl.contains("pximg.net")) GlideUrlChild(thumbUrl) else thumbUrl
                    val req = glide.load(model)
                        .placeholder(R.drawable.bg_loading_placeholder)
                        .centerCrop()
                    if (shouldBlur) {
                        req.apply(RequestOptions.bitmapTransform(CpuBlurTransformation(25, 3))).into(targetThumb)
                    } else {
                        req.into(targetThumb)
                    }
                }
            } else {
                glide.clear(targetThumb)
                boundThumbKey = null
                targetThumb.isVisible = false
            }
        }
    }

    private fun loadCircleAvatar(glide: RequestManager, view: ImageView, url: String?) {
        if (url.isNullOrBlank()) {
            glide.clear(view)
            view.setImageResource(R.drawable.chat_avatar_placeholder)
            return
        }
        val model: Any = if (url.contains("pximg.net")) GlideUrlChild(url) else url
        glide.load(model)
            .placeholder(R.drawable.chat_avatar_placeholder)
            .error(R.drawable.chat_avatar_placeholder)
            .circleCrop()
            .into(view)
    }

    private fun buildHeadline(item: CommunityNotificationItem): CharSequence {
        val primaryName = item.actorName.ifBlank { item.actorUid.toString() }
        val actorText = if (item.actorCount > 1) {
            val secondName = item.extraActors.firstOrNull()?.name?.takeIf { it.isNotBlank() }
            if (item.actorCount == 2 && secondName != null) {
                context.getString(R.string.community_notif_actors_two, primaryName, secondName)
            } else if (secondName != null) {
                context.getString(R.string.community_notif_actors_many, primaryName, secondName, item.actorCount)
            } else {
                context.getString(R.string.community_notif_actors_count, primaryName, item.actorCount)
            }
        } else {
            primaryName
        }

        val actionText = when (item.type) {
            "plaza_reply" -> context.getString(R.string.community_notif_action_reply_post)
            "plaza_comment_reply" -> context.getString(R.string.community_notif_action_reply_comment)
            "artlist_comment" -> context.getString(R.string.community_notif_action_comment_artlist)
            "artlist_comment_reply" -> context.getString(R.string.community_notif_action_reply_comment)
            "plaza_like" -> context.getString(
                if (item.replyId != null && item.artlistId != null) R.string.community_notif_action_like_comment
                else R.string.community_notif_action_like_post,
            )
            "plaza_react" -> context.getString(
                if (item.replyId != null && item.artlistId != null) R.string.community_notif_action_react_comment
                else R.string.community_notif_action_react_post,
            )
            "artlist_save" -> context.getString(R.string.community_notif_action_save_artlist)
            "community_follow" -> context.getString(R.string.community_notif_action_follow)
            else -> context.getString(R.string.community_notif_action_generic)
        }

        return SpannableStringBuilder().apply {
            append(actorText)
            setSpan(StyleSpan(Typeface.BOLD), 0, actorText.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(context.color(R.color.v3_text_1)), 0, actorText.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append(" ")
            val actionStart = length
            append(actionText)
            setSpan(ForegroundColorSpan(context.color(R.color.v3_text_2)), actionStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    fun clear(glide: RequestManager) {
        glide.clear(primaryAvatar)
        glide.clear(secondaryAvatar)
        glide.clear(targetThumb)
        if (boundStickerId != null) {
            boundStickerId = null
            reactionSticker.bind(null)
        }
        boundAvatarKey = null
        boundThumbKey = null
    }
}

/** Shimmer skeleton aligned to [CommunityNotificationRowView] geometry. */
internal class CommunityNotificationSkeletonView(context: Context) : FeedSkeletonView(context) {
    override fun buildBlocks(w: Float, h: Float, out: MutableList<SkeletonBlock>) {
        val pad = 16f * density
        val contentW = w - pad * 2f
        if (contentW <= 0f) return
        val avatar = 44f * density
        val thumb = 52f * density
        val textLeft = pad + 58f * density
        val textW = (w - pad - thumb - 12f * density - textLeft).coerceAtLeast(80f * density)
        val rowHeight = 88f * density
        var y = 14f * density
        while (y < h) {
            out.add(block(pad, y, avatar, avatar, avatar / 2f))
            out.add(block(textLeft, y + 2f * density, textW * 0.85f, 14f * density, 5f * density))
            out.add(block(textLeft, y + 24f * density, textW * 0.56f, 12f * density, 5f * density))
            out.add(block(textLeft, y + 44f * density, textW * 0.34f, 11f * density, 4f * density))
            out.add(block(w - pad - thumb, y, thumb, thumb, 12f * density))
            y += rowHeight
        }
    }
}

/**
 * InsetDrawable that keeps 48dp touch targets without letting InsetDrawable overwrite the view's
 * own padding (per `docs/v3-design-philosophy.md` transparent-rim pill convention).
 */
internal class ZeroPaddingInsetDrawable(
    drawable: Drawable,
    insetLeft: Int,
    insetTop: Int,
    insetRight: Int,
    insetBottom: Int,
) : InsetDrawable(drawable, insetLeft, insetTop, insetRight, insetBottom) {
    override fun getPadding(padding: Rect): Boolean {
        padding.set(0, 0, 0, 0)
        return false
    }
}

/**
 * Compact 48dp V3 toolbar bell action view with a live semantic-danger unread count pill.
 * Tapping opens [TemplateRoute.NOTIFICATION_CENTER] directly on the community interaction tab.
 */
internal class CommunityBellActionView(context: Context) : FrameLayout(context) {
    private val pillBackdrop = View(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isVisible = false
    }

    private val icon = ImageView(context).apply {
        setImageResource(R.drawable.ic_notifications_black_24dp)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
    }

    private val badge = TextView(context).apply {
        typeface = context.v3Font(700)
        textSize = 10f
        fontFeatureSettings = "tnum"
        setTextColor(ContextCompat.getColor(context, R.color.always_white))
        gravity = Gravity.CENTER
        includeFontPadding = false
        minWidth = context.dp(17)
        minHeight = context.dp(17)
        setPadding(context.dp(4), 0, context.dp(4), 0)
        background = shape(context.dpF(999f), ceui.pixiv.community.CommunityUnreadObserver.BADGE_RED_COLOR)
        isVisible = false
    }

    init {
        val size = context.dp(48)
        minimumWidth = size
        minimumHeight = size
        layoutParams = ViewGroup.LayoutParams(size, size)
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.community_notif_tab_title)
        pressScale()

        val iconTint = ceui.pixiv.ui.common.ToolbarThemeColors.foreground(context)
        icon.imageTintList = ColorStateList.valueOf(iconTint)
        addView(pillBackdrop, LayoutParams(context.dp(38), context.dp(38), Gravity.CENTER))
        addView(icon, LayoutParams(context.dp(24), context.dp(24), Gravity.CENTER))
        addView(
            badge,
            LayoutParams(LayoutParams.WRAP_CONTENT, context.dp(17), Gravity.TOP or Gravity.END).apply {
                topMargin = context.dp(6)
                marginEnd = context.dp(4)
            },
        )
        setOnClickListener {
            context.startActivity(
                Intent(context, TemplateActivity::class.java).apply {
                    putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.NOTIFICATION_CENTER.key)
                    putExtra(NotificationPagerFragment.EXTRA_INITIAL_TAB, NotificationPagerFragment.TAB_COMMUNITY)
                },
            )
        }
    }

    /** Styles the bell into a floating circular V3 frosted chrome pill matching detail/list top bars. */
    fun applyFrostedPillStyle(
        @androidx.annotation.ColorInt iconColor: Int,
        @androidx.annotation.ColorInt fillColor: Int,
        @androidx.annotation.ColorInt strokeColor: Int,
        strokePx: Int,
    ) {
        pillBackdrop.isVisible = true
        pillBackdrop.background = shape(context.dpF(999f), fillColor, strokeColor, strokePx)
        icon.imageTintList = ColorStateList.valueOf(iconColor)
        (icon.layoutParams as? LayoutParams)?.let { lp ->
            lp.width = context.dp(20)
            lp.height = context.dp(20)
            icon.layoutParams = lp
        }
    }

    /** Styles the bell as a clean borderless top-bar icon action with circular touch ripple. */
    fun applyBorderlessStyle(
        @androidx.annotation.ColorInt iconColor: Int,
        @androidx.annotation.ColorInt rippleColor: Int,
    ) {
        pillBackdrop.isVisible = false
        pillBackdrop.background = null
        background = ZeroPaddingInsetDrawable(
            android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(rippleColor),
                null,
                shape(context.dpF(999f), Color.WHITE),
            ),
            context.dp(4),
            context.dp(4),
            context.dp(4),
            context.dp(4),
        )
        icon.imageTintList = ColorStateList.valueOf(iconColor)
        (icon.layoutParams as? LayoutParams)?.let { lp ->
            lp.width = context.dp(22)
            lp.height = context.dp(22)
            icon.layoutParams = lp
        }
        (badge.layoutParams as? LayoutParams)?.let { lp ->
            lp.topMargin = context.dp(7)
            lp.marginEnd = context.dp(6)
            badge.layoutParams = lp
        }
    }

    fun updateUnread(count: Int) {
        if (count <= 0) {
            badge.isVisible = false
            contentDescription = context.getString(R.string.community_notif_tab_title)
        } else {
            val label = if (count > 99) "99+" else count.toString()
            badge.text = label
            badge.isVisible = true
            contentDescription = context.getString(R.string.community_notif_unread_cd, count)
        }
    }
}
