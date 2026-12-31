package ceui.pixiv.chat.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import ceui.lisa.R
import ceui.pixiv.chat.forward.ChatForwardRecord
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.v3Font

/**
 * WeChat-style combined chat-record card ("合并转发 / 聊天记录") dressed in the V3 language:
 *  - Header: compact themed 17/17/17/7-proportioned record icon badge + bold title
 *  - Body: up to 4 chronological preview lines (`Sender: snippet`)
 *  - Hairline divider
 *  - Footer: `聊天记录` label + tonal tabular-numeral count pill (`共 N 条`)
 *
 * Used inside both [ChatMessageAdapter] bubbles and nested records in [ChatForwardDetailFragment].
 */
class ChatForwardCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val density get() = resources.displayMetrics.density
    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    private val iconTile: FrameLayout
    private val iconView: ImageView
    private val titleView: TextView
    private val previewContainer: LinearLayout
    private val divider: View
    private val footerLabel: TextView
    private val countPill: TextView

    init {
        orientation = VERTICAL

        val headerRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        iconTile = FrameLayout(context).apply {
            layoutParams = LayoutParams(dp(24f), dp(24f))
        }
        iconView = ImageView(context).apply {
            setImageResource(R.drawable.chat_ic_chat_record)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = FrameLayout.LayoutParams(dp(14f), dp(14f), Gravity.CENTER)
        }
        iconTile.addView(iconView)
        headerRow.addView(iconTile)

        titleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = context.v3Font(600)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8f)
            }
        }
        headerRow.addView(titleView)
        addView(headerRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        previewContainer = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        addView(
            previewContainer,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8f)
            },
        )

        divider = View(context)
        addView(
            divider,
            LayoutParams(LayoutParams.MATCH_PARENT, maxOf(1, dp(0.5f))).apply {
                topMargin = dp(10f)
                bottomMargin = dp(7f)
            },
        )

        val footerRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        footerLabel = TextView(context).apply {
            setText(R.string.chat_forward_record_badge)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = context.v3Font(500)
            includeFontPadding = false
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        footerRow.addView(footerLabel)

        countPill = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = context.v3Font(600)
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            setPadding(dp(7f), dp(2.5f), dp(7f), dp(2.5f))
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8f)
            }
        }
        footerRow.addView(countPill)
        addView(footerRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun bind(record: ChatForwardRecord, palette: V3Palette) {
        val ctx = context
        val text1 = ContextCompat.getColor(ctx, R.color.v3_text_1)
        val text2 = ContextCompat.getColor(ctx, R.color.v3_text_2)

        val tileRadius = 9f * density
        iconTile.background = GradientDrawable().apply {
            cornerRadii = floatArrayOf(
                tileRadius,
                tileRadius,
                tileRadius,
                tileRadius,
                tileRadius,
                tileRadius,
                3.5f * density,
                3.5f * density,
            )
            setColor(ColorUtils.compositeColors(palette.alpha15, palette.cardFill))
        }
        iconView.imageTintList = ColorStateList.valueOf(palette.textAccent)

        titleView.text = record.title
        titleView.setTextColor(text1)

        val lines = record.previewLines(
            maxLines = 4,
            imagePlaceholder = ctx.getString(R.string.chat_image_message),
            stickerPlaceholder = ctx.getString(R.string.sticker_message),
            recordPrefix = ctx.getString(R.string.chat_forward_record_prefix),
        )
        previewContainer.removeAllViews()
        lines.forEachIndexed { index, line ->
            val tv = TextView(ctx).apply {
                text = line
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(text2)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setLineSpacing(dp(2f).toFloat(), 1f)
            }
            previewContainer.addView(
                tv,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    if (index > 0) topMargin = dp(4f)
                },
            )
        }

        divider.setBackgroundColor(palette.cardHairline)
        footerLabel.setTextColor(text2)

        countPill.text = ctx.getString(R.string.chat_forward_record_count, record.totalCount)
        countPill.setTextColor(palette.textAccent)
        countPill.background = GradientDrawable().apply {
            cornerRadius = 999f
            setColor(ColorUtils.compositeColors(palette.alpha10, palette.cardFill))
        }
    }
}
