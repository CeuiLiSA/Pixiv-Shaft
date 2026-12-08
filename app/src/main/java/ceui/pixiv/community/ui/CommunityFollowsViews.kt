package ceui.pixiv.community.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.view.isVisible
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.utils.GlideUrlChild
import ceui.pixiv.community.CommunityFollowEntry
import ceui.pixiv.feeds.FeedSkeletonView
import ceui.pixiv.feeds.SkeletonBlock
import ceui.pixiv.ui.notification.ZeroPaddingInsetDrawable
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
import com.bumptech.glide.RequestManager
import java.util.Locale

internal class CommunityFollowRowBinding(
    private val view: CommunityFollowRowView,
) : ViewBinding {
    override fun getRoot(): CommunityFollowRowView = view
}

/**
 * Normalizes Unix timestamps that may arrive in seconds or milliseconds to epoch milliseconds.
 */
internal fun normalizeEpochMillis(raw: Long): Long = when {
    raw <= 0L -> 0L
    raw < 100_000_000_000L -> raw * 1000L
    else -> raw
}

/**
 * Edge-to-edge V3 row for community following / followers lists:
 * - 44dp circular avatar (Glide circular image or themed monogram when avatar URL is absent)
 * - Display name (15sp 600 v3_text_1) + UID & relative follow time (12sp 500 v3_text_2 tnum)
 * - Trailing follow / unfollow / follow-back / mutual pill (48dp touch height, <= 42% row width cap)
 */
internal class CommunityFollowRowView(context: Context) : LinearLayout(context) {
    private val palette = V3Palette.from(context)
    private val baseBg = context.color(R.color.v3_bg)
    private val insetY = context.dp(6)

    private val avatarBox = FrameLayout(context)

    private val monogramView = context.label("", 17f, 700, palette.textAccent).apply {
        gravity = Gravity.CENTER
        background = shape(context.dpF(999f), palette.alpha15)
        isVisible = false
    }

    private val avatarImage = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = shape(context.dpF(999f), context.color(R.color.v3_surface_2))
        clipToOutline = true
    }

    private val textColumn = LinearLayout(context).apply {
        orientation = VERTICAL
    }

    private val nameView = context.label("", 15f, 600, context.color(R.color.v3_text_1)).apply {
        lineHeightRatio(1.35f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    private val metaView = context.label("", 12f, 500, context.color(R.color.v3_text_2)).apply {
        lineHeightRatio(1.4f)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        fontFeatureSettings = "tnum"
    }

    private val followButton = context.label("", 13f, 600, palette.onPrimary).apply {
        gravity = Gravity.CENTER
        minWidth = context.dp(72)
        minHeight = context.dp(48)
        setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        isClickable = true
        isFocusable = true
        pressScale()
    }

    private var boundAvatarUrl: String? = null
    private var avatarLoaded = false

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
        background = context.ripple(ColorDrawable(baseBg), ColorDrawable(Color.WHITE))
        isClickable = true
        isFocusable = true

        avatarBox.addView(monogramView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        avatarBox.addView(avatarImage, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(
            avatarBox,
            LayoutParams(context.dp(44), context.dp(44)).apply {
                marginEnd = context.dp(12)
            },
        )

        textColumn.addView(nameView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        textColumn.addView(
            metaView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(3)
            },
        )
        addView(
            textColumn,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = context.dp(12)
            },
        )
        addView(followButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val inner = MeasureSpec.getSize(widthMeasureSpec) - paddingStart - paddingEnd
        if (inner > 0 && followButton.isVisible) {
            val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            followButton.measure(unspecified, unspecified)
            val cap = (inner * 0.42f).toInt()
            val lp = followButton.layoutParams as LayoutParams
            lp.width = if (followButton.measuredWidth > cap) cap else LayoutParams.WRAP_CONTENT
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun bind(
        entry: CommunityFollowEntry,
        isFollowing: Boolean,
        followBusy: Boolean,
        isSelf: Boolean,
        glide: RequestManager,
        onRowClick: () -> Unit,
        onFollowClick: () -> Unit,
    ) {
        val displayName = entry.displayName.trim().ifBlank {
            context.getString(R.string.plaza_blocked_uid, entry.uid)
        }
        nameView.text = displayName
        contentDescription = context.getString(R.string.plaza_view_profile, displayName)
        setOnClickListener { onRowClick() }

        val uidText = context.getString(R.string.plaza_blocked_uid, entry.uid)
        val timeText = DateParse.getTimeAgo(context, normalizeEpochMillis(entry.followedAt))
        metaView.text = listOf(uidText, timeText).filter { it.isNotBlank() }.joinToString(" · ")

        bindAvatar(entry.avatarUrl?.trim()?.takeIf { it.isNotEmpty() }, displayName, glide)

        followButton.isVisible = !isSelf && entry.uid > 0L
        if (followButton.isVisible) {
            followButton.isEnabled = !followBusy
            followButton.alpha = if (followBusy) 0.55f else 1f
            val (labelRes, bgDrawable, textColor) = when {
                isFollowing && entry.followedBy -> Triple(
                    R.string.community_mutual_followed,
                    palette.pillSecondary(999f, context.hairlinePx()),
                    palette.textAccent,
                )
                isFollowing -> Triple(
                    R.string.community_followed_short,
                    shape(context.dpF(999f), context.color(R.color.v3_surface_2), palette.cardHairline, context.hairlinePx()),
                    context.color(R.color.v3_text_2),
                )
                entry.followedBy -> Triple(
                    R.string.community_follow_back,
                    palette.pillPrimary(999f),
                    palette.onPrimary,
                )
                else -> Triple(
                    R.string.community_follow_short,
                    palette.pillPrimary(999f),
                    palette.onPrimary,
                )
            }
            followButton.setText(labelRes)
            followButton.setTextColor(textColor)
            followButton.background = ZeroPaddingInsetDrawable(bgDrawable, 0, insetY, 0, insetY)
            followButton.setOnClickListener { if (!followBusy) onFollowClick() }
        }
    }

    private fun bindAvatar(url: String?, displayName: String, glide: RequestManager) {
        if (url == null) {
            if (avatarLoaded) {
                glide.clear(avatarImage)
                avatarLoaded = false
                boundAvatarUrl = null
            }
            avatarImage.isVisible = false
            monogramView.isVisible = true
            monogramView.text = firstGlyph(displayName)
            return
        }
        monogramView.isVisible = false
        avatarImage.isVisible = true
        if (!avatarLoaded || boundAvatarUrl != url) {
            boundAvatarUrl = url
            avatarLoaded = true
            val model: Any = if (url.contains("pximg.net")) GlideUrlChild(url) else url
            glide.load(model)
                .placeholder(R.drawable.chat_avatar_placeholder)
                .error(R.drawable.chat_avatar_placeholder)
                .circleCrop()
                .into(avatarImage)
        }
    }

    private fun firstGlyph(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return "#"
        val cp = trimmed.codePointAt(0)
        return String(Character.toChars(cp)).uppercase(Locale.getDefault())
    }

    fun clear(glide: RequestManager) {
        glide.clear(avatarImage)
        boundAvatarUrl = null
        avatarLoaded = false
    }
}

/** Shimmer skeleton aligned to [CommunityFollowRowView] geometry. */
internal class CommunityFollowSkeletonView(context: Context) : FeedSkeletonView(context) {
    override fun buildBlocks(w: Float, h: Float, out: MutableList<SkeletonBlock>) {
        val pad = 16f * density
        val contentW = w - pad * 2f
        if (contentW <= 0f) return
        val avatar = 44f * density
        val pillW = minOf(84f * density, contentW * 0.36f)
        val pillH = 34f * density
        val textLeft = pad + avatar + 12f * density
        val textW = (w - pad - pillW - 12f * density - textLeft).coerceAtLeast(64f * density)
        val rowHeight = 72f * density
        var y = 14f * density
        while (y < h) {
            out.add(block(pad, y, avatar, avatar, avatar / 2f))
            out.add(block(textLeft, y + 4f * density, textW * 0.72f, 15f * density, 5f * density))
            out.add(block(textLeft, y + 26f * density, textW * 0.48f, 12f * density, 4f * density))
            out.add(block(w - pad - pillW, y + 5f * density, pillW, pillH, pillH / 2f))
            y += rowHeight
        }
    }
}
