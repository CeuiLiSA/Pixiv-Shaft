package ceui.pixiv.plaza.ui

import android.graphics.Color
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.isVisible
import ceui.lisa.R
import ceui.pixiv.plaza.PlazaReaction
import ceui.pixiv.sticker.StickerCatalog
import ceui.pixiv.sticker.StickerImageView
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import com.google.android.flexbox.FlexboxLayout
import java.text.NumberFormat

internal fun isSquareStickerReaction(reaction: PlazaReaction): Boolean =
    reaction.stickerId?.let(StickerCatalog::isShaftChanStickerId) == true

private class SquareStickerTileHolder(
    val stickerId: Long,
    val artwork: StickerImageView,
    val badge: TextView,
    var selected: Boolean?,
)

/**
 * Renders illustrated first-party stickers (Shaft-chan) as legible V3 rounded-square tiles with a
 * docked corner count badge, rather than squeezing full-body artwork into an 18sp text pill.
 *
 * Reuses existing tile views in place when the ordered sticker IDs are unchanged so busy/selected
 * rebinds never tear down [StickerImageView] or interrupt the tap bounce animation.
 */
internal fun FlexboxLayout.bindSquareStickerReactions(
    reactions: List<PlazaReaction>,
    palette: V3Palette,
    tileDp: Int,
    busy: Boolean,
    onReact: (PlazaReaction) -> Unit,
) {
    val valid = reactions.filter { it.stickerId != null }
    if (valid.isEmpty()) {
        if (childCount > 0) removeAllViews()
        isVisible = false
        return
    }
    isVisible = true

    val numbers = NumberFormat.getIntegerInstance(context.resources.configuration.locales[0])
    val tileSize = context.dp(tileDp)
    val artPadding = context.dp(5)
    val radius = context.dpF(16f)
    val selectedStroke = context.dp(1).coerceAtLeast(context.hairlinePx())
    val cappedFontScale = context.resources.configuration.fontScale.coerceIn(1f, 1.35f)
    val badgeMinHeight = context.dp(18)
    val badgeMaxWidth = (tileSize - context.dp(8)).coerceAtLeast(badgeMinHeight)

    val canReuseInPlace = childCount == valid.size && (0 until childCount).all { idx ->
        (getChildAt(idx).tag as? SquareStickerTileHolder)?.stickerId == valid[idx].stickerId
    }
    if (!canReuseInPlace) {
        removeAllViews()
    }

    valid.forEachIndexed { idx, reaction ->
        val stickerId = reaction.stickerId ?: return@forEachIndexed
        val countText = numbers.format(reaction.count)
        val tile: FrameLayout
        val holder: SquareStickerTileHolder
        if (canReuseInPlace) {
            tile = getChildAt(idx) as FrameLayout
            holder = tile.tag as SquareStickerTileHolder
            val lp = tile.layoutParams
            if (lp.width != tileSize || lp.height != tileSize) {
                lp.width = tileSize
                lp.height = tileSize
                tile.layoutParams = lp
            }
        } else {
            val artwork = StickerImageView(context).apply {
                setPadding(artPadding, artPadding, artPadding, artPadding)
                bind(stickerId, resourceSize = 256)
            }
            val badge = context.label(
                countText,
                11f,
                700,
                context.color(R.color.v3_text_2),
            ).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f * cappedFontScale)
                fontFeatureSettings = "tnum"
                includeFontPadding = false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    isFallbackLineSpacing = false
                }
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                minWidth = badgeMinHeight
                minHeight = badgeMinHeight
                maxWidth = badgeMaxWidth
                setPadding(context.dp(5), context.dp(1), context.dp(5), context.dp(1))
            }
            holder = SquareStickerTileHolder(
                stickerId = stickerId,
                artwork = artwork,
                badge = badge,
                selected = null,
            )
            tile = FrameLayout(context).apply {
                tag = holder
                isClickable = true
                isFocusable = true
                pressScale(0.94f)
                addView(artwork, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
                addView(
                    badge,
                    FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                        marginEnd = context.dp(4)
                        bottomMargin = context.dp(4)
                    },
                )
            }
            addView(
                tile,
                FlexboxLayout.LayoutParams(tileSize, tileSize).apply {
                    marginEnd = context.dp(8)
                    bottomMargin = context.dp(4)
                },
            )
        }

        tile.isEnabled = !busy
        tile.isSelected = reaction.selected
        tile.alpha = if (busy) 0.55f else 1f
        tile.contentDescription = context.getString(
            R.string.plaza_react_emoji,
            "${context.getString(R.string.sticker_shaft_chan)} $countText",
        )
        holder.badge.text = countText
        holder.badge.maxWidth = badgeMaxWidth

        if (holder.selected != reaction.selected) {
            holder.selected = reaction.selected
            tile.background = context.ripple(
                if (reaction.selected) {
                    shape(radius, palette.alpha20, palette.alpha30, selectedStroke)
                } else {
                    shape(radius, palette.alpha08, palette.cardHairline, context.hairlinePx())
                },
                shape(radius, Color.WHITE),
            )
            holder.badge.setTextColor(
                if (reaction.selected) palette.onPrimary else context.color(R.color.v3_text_2),
            )
            holder.badge.background = if (reaction.selected) {
                shape(999f, palette.primary)
            } else {
                shape(999f, palette.cardFill, palette.cardHairline, context.hairlinePx())
            }
        }

        tile.setOnClickListener {
            if (motionEnabled()) {
                holder.artwork.animate().cancel()
                holder.artwork.scaleX = 1f
                holder.artwork.scaleY = 1f
                holder.artwork.animate().scaleX(1.1f).scaleY(1.1f).setDuration(110)
                    .withEndAction {
                        holder.artwork.animate().scaleX(1f).scaleY(1f).setDuration(200)
                            .setInterpolator(OvershootInterpolator()).start()
                    }
                    .start()
            }
            onReact(reaction)
        }
    }
}
