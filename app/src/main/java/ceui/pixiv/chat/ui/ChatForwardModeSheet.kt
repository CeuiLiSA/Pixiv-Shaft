package ceui.pixiv.chat.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.os.bundleOf
import androidx.fragment.app.setFragmentResult
import ceui.lisa.R
import ceui.pixiv.chat.forward.ChatForwardRecordCodec
import ceui.pixiv.chat.forward.ForwardMode
import ceui.pixiv.witstudio.dialog.WitBottomSheet
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.v3Font
import com.hjq.toast.Toaster

/**
 * WeChat-style forward mode chooser ("逐条转发" vs "合并转发"), crafted in V3 + MD3-Expressive:
 *  - Shows chronological mini-preview of the selected messages so the user can confirm order
 *  - Two connected segmented cards (outer 22dp / inner 6dp, 4dp gap) with themed 17/17/17/7 icon tiles
 *  - Tactile 0.97 press-scale + crisp haptic feedback
 */
class ChatForwardModeSheet : AppCompatDialogFragment() {

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val palette = chatPalette(ctx)
        val d = resources.displayMetrics.density
        fun dp(v: Float): Int = (v * d + 0.5f).toInt()

        val args = requireArguments()
        val count = args.getInt(ARG_COUNT, 1)
        val recordTitle = args.getString(ARG_RECORD_TITLE).orEmpty()
        val previewLines = args.getStringArrayList(ARG_PREVIEW_LINES).orEmpty()

        val text1 = ContextCompat.getColor(ctx, R.color.v3_text_1)
        val text2 = ContextCompat.getColor(ctx, R.color.v3_text_2)
        val hairline = maxOf(1, dp(0.5f))

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(4f), dp(16f), dp(18f))
        }

        // Header: title + tabular count badge
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(ctx).apply {
                setText(R.string.chat_forward_choose_mode)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = ctx.v3Font(700)
                setTextColor(text1)
                includeFontPadding = false
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(
            TextView(ctx).apply {
                text = getString(R.string.chat_multi_selected_count, count)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = ctx.v3Font(600)
                fontFeatureSettings = "tnum"
                setTextColor(palette.textAccent)
                includeFontPadding = false
                setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
                background = GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(ColorUtils.compositeColors(palette.alpha15, palette.cardFill))
                }
            },
        )
        root.addView(header)

        // Chronological mini-preview box
        if (previewLines.isNotEmpty()) {
            val previewBox = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(12f), dp(10f), dp(14f), dp(10f))
                background = GradientDrawable().apply {
                    cornerRadius = 16f * d
                    setColor(V3Palette.withAlpha(palette.primary, if (palette.isDark) 0.14f else 0.07f))
                    setStroke(hairline, palette.alpha15)
                }
            }
            previewBox.addView(
                View(ctx).apply {
                    background = GradientDrawable().apply {
                        cornerRadius = 999f
                        setColor(palette.primary)
                    }
                },
                LinearLayout.LayoutParams(dp(3f), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                    topMargin = dp(2f)
                    bottomMargin = dp(2f)
                },
            )
            val linesCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
            }
            previewLines.take(3).forEachIndexed { idx, line ->
                linesCol.addView(
                    TextView(ctx).apply {
                        text = line
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setTextColor(text2)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        includeFontPadding = false
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        if (idx > 0) topMargin = dp(4f)
                    },
                )
            }
            if (count > 3) {
                linesCol.addView(
                    TextView(ctx).apply {
                        text = getString(R.string.chat_forward_preview_more, count)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = ctx.v3Font(500)
                        setTextColor(palette.textAccent)
                        includeFontPadding = false
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(5f)
                    },
                )
            }
            previewBox.addView(
                linesCol,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(10f)
                },
            )
            root.addView(
                previewBox,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(14f)
                },
            )
        }

        // Connected MD3-E option cards (WeChat parity: one-by-one capped at 9 messages)
        val oneByOneAllowed = count <= ChatForwardRecordCodec.MAX_ONE_BY_ONE_FORWARD_COUNT
        val oneByOneCard = buildModeCard(
            palette = palette,
            iconRes = R.drawable.chat_ic_forward_single,
            title = getString(R.string.chat_forward_one_by_one),
            subtitle = if (oneByOneAllowed) {
                getString(R.string.chat_forward_one_by_one_desc, count)
            } else {
                getString(R.string.chat_forward_one_by_one_limit_desc, ChatForwardRecordCodec.MAX_ONE_BY_ONE_FORWARD_COUNT)
            },
            isFirst = true,
            isLast = false,
            enabled = oneByOneAllowed,
            onClick = { v ->
                if (oneByOneAllowed) {
                    choose(ForwardMode.ONE_BY_ONE)
                } else {
                    WitHaptics.reject(v)
                    Toaster.showShort(
                        getString(
                            R.string.chat_forward_one_by_one_limit_toast,
                            ChatForwardRecordCodec.MAX_ONE_BY_ONE_FORWARD_COUNT,
                        ),
                    )
                }
            },
        )
        root.addView(
            oneByOneCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16f)
            },
        )

        val combinedCard = buildModeCard(
            palette = palette,
            iconRes = R.drawable.chat_ic_forward_merge,
            title = getString(R.string.chat_forward_combined),
            subtitle = getString(R.string.chat_forward_combined_desc, recordTitle),
            isFirst = false,
            isLast = true,
            enabled = true,
            onClick = { choose(ForwardMode.COMBINED) },
        )
        root.addView(
            combinedCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3f)
            },
        )

        return WitBottomSheet(ctx, cornerRadiusDp = 24).apply {
            setSheetContent(root)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildModeCard(
        palette: V3Palette,
        @DrawableRes iconRes: Int,
        title: String,
        subtitle: String,
        isFirst: Boolean,
        isLast: Boolean,
        enabled: Boolean,
        onClick: (View) -> Unit,
    ): View {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun dp(v: Float): Int = (v * d + 0.5f).toInt()
        val outer = 22f * d
        val inner = 6f * d
        val top = if (isFirst) outer else inner
        val bottom = if (isLast) outer else inner
        val radii = floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)

        val fill = GradientDrawable().apply {
            cornerRadii = radii
            setColor(palette.cardFill)
            setStroke(maxOf(1, dp(0.5f)), palette.cardHairline)
        }
        val mask = GradientDrawable().apply {
            cornerRadii = radii
            setColor(Color.WHITE)
        }

        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(74f)
            setPadding(dp(12f), dp(14f), dp(14f), dp(14f))
            alpha = if (enabled) 1f else 0.54f
            isClickable = true
            isFocusable = true
            background = RippleDrawable(
                ColorStateList.valueOf(V3Palette.withAlpha(palette.textAccent, 0.16f)),
                fill,
                mask,
            )
        }

        val tileRadius = 17f * d
        val iconTile = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44f), dp(44f))
            background = GradientDrawable().apply {
                cornerRadii = floatArrayOf(
                    tileRadius,
                    tileRadius,
                    tileRadius,
                    tileRadius,
                    tileRadius,
                    tileRadius,
                    7f * d,
                    7f * d,
                )
                setColor(ColorUtils.compositeColors(palette.alpha15, palette.cardFill))
            }
        }
        iconTile.addView(
            ImageView(ctx).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(palette.textAccent)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            FrameLayout.LayoutParams(dp(22f), dp(22f), Gravity.CENTER),
        )
        row.addView(iconTile)

        val textCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        textCol.addView(
            TextView(ctx).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = ctx.v3Font(600)
                setTextColor(ContextCompat.getColor(ctx, R.color.v3_text_1))
                includeFontPadding = false
            },
        )
        textCol.addView(
            TextView(ctx).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(ContextCompat.getColor(ctx, R.color.v3_text_2))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4f)
            },
        )
        row.addView(
            textCol,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(14f)
                marginEnd = dp(8f)
            },
        )

        row.addView(
            ImageView(ctx).apply {
                setImageResource(R.drawable.ic_v3_chevron_24)
                imageTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.v3_text_2))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(20f), dp(20f)),
        )

        row.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90L).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
            }
            false
        }
        row.setOnClickListener { v ->
            if (enabled) WitHaptics.selection(v)
            onClick(v)
        }
        return row
    }

    private fun choose(mode: ForwardMode) {
        setFragmentResult(REQUEST_KEY, bundleOf(RESULT_MODE to mode.name))
        dismiss()
    }

    companion object {
        const val TAG = "ChatForwardModeSheet"
        const val REQUEST_KEY = "ChatForwardModeSheet:result"
        const val RESULT_MODE = "mode"

        private const val ARG_COUNT = "count"
        private const val ARG_RECORD_TITLE = "recordTitle"
        private const val ARG_PREVIEW_LINES = "previewLines"

        fun newInstance(
            count: Int,
            recordTitle: String,
            previewLines: List<String>,
        ): ChatForwardModeSheet = ChatForwardModeSheet().apply {
            arguments = bundleOf(
                ARG_COUNT to count,
                ARG_RECORD_TITLE to recordTitle,
                ARG_PREVIEW_LINES to ArrayList(previewLines),
            )
        }
    }
}
