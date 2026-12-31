package ceui.pixiv.chat.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.InputFilter
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatDialog
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.toDrawable
import androidx.core.os.bundleOf
import androidx.fragment.app.setFragmentResult
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.utils.GlideUrlChild
import ceui.pixiv.chat.forward.ForwardTarget
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.Glide
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.shape.ShapeAppearanceModel
import java.util.Locale

/**
 * WeChat-exact forward confirmation modal dressed in V3:
 *  - Supports both single recipient (avatar + name) and multi-recipient (overlapping avatar stack
 *    + "分别发送给：A、B 等 N 个聊天")
 *  - Rich chronological content preview (single message / one-by-one list / combined chat record)
 *  - Optional "给对方留言" input (sent strictly AFTER the forwarded messages)
 *  - Cancel / Send primary pill
 */
class ChatForwardConfirmDialog : AppCompatDialogFragment() {

    private var commentInput: EditText? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val palette = chatPalette(ctx)
        val d = resources.displayMetrics.density
        fun dp(v: Float): Int = (v * d + 0.5f).toInt()

        val args = requireArguments()
        val isGlobals = args.getBooleanArray(ARG_TARGET_GLOBALS) ?: booleanArrayOf(false)
        val targetTitles = args.getStringArrayList(ARG_TARGET_TITLES).orEmpty()
        val targetAvatars = args.getStringArrayList(ARG_TARGET_AVATARS).orEmpty()
        val previewBadge = args.getString(ARG_PREVIEW_BADGE).orEmpty()
        val previewLines = args.getStringArrayList(ARG_PREVIEW_LINES).orEmpty()
        val totalCount = args.getInt(ARG_TOTAL_COUNT, 1)

        val targetCount = targetTitles.size.coerceAtLeast(1)
        val text1 = ContextCompat.getColor(ctx, R.color.v3_text_1)
        val text2 = ContextCompat.getColor(ctx, R.color.v3_text_2)
        val bgColor = ContextCompat.getColor(ctx, R.color.v3_bg)
        val hairline = maxOf(1, dp(0.5f))

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(20f), dp(20f), dp(18f))
            background = GradientDrawable().apply {
                cornerRadius = 26f * d
                setColor(bgColor)
                setStroke(hairline, palette.cardHairline)
            }
        }

        // Eyebrow: 发送给： / 分别发送给：
        card.addView(
            TextView(ctx).apply {
                setText(
                    if (targetCount > 1) {
                        R.string.chat_forward_confirm_send_to_multi
                    } else {
                        R.string.chat_forward_confirm_send_to
                    },
                )
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = ctx.v3Font(600)
                setTextColor(text2)
                includeFontPadding = false
            },
        )

        // Give the full recipient list its own line so the avatar stack cannot squeeze it out.
        val stackRecipients = targetCount > 1
        val recipientRow = LinearLayout(ctx).apply {
            orientation = if (stackRecipients) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val avatarSize = dp(if (targetCount > 1) 36f else 42f)
        val shownAvatars = minOf(targetCount, 4)
        val avatarStack = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (i in 0 until shownAvatars) {
            val isGlobal = isGlobals.getOrNull(i) == true
            val avatarUrl = targetAvatars.getOrNull(i)?.takeIf { it.isNotBlank() }
            val avatarItem: View = if (isGlobal) {
                FrameLayout(ctx).apply {
                    background = palette.seriesIconBg(14f * d)
                    addView(
                        ImageView(ctx).apply {
                            setImageResource(R.drawable.ic_chat_black_24dp)
                            imageTintList = ColorStateList.valueOf(palette.onPrimary)
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        },
                        FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.CENTER),
                    )
                }
            } else {
                ShapeableImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    shapeAppearanceModel = ShapeAppearanceModel.builder()
                        .setAllCornerSizes(ShapeAppearanceModel.PILL)
                        .build()
                    strokeColor = ColorStateList.valueOf(if (targetCount > 1) bgColor else palette.alpha30)
                    strokeWidth = (if (targetCount > 1) 2f else 1f) * d
                    if (avatarUrl == null) {
                        setImageResource(R.drawable.chat_avatar_placeholder)
                    } else {
                        Glide.with(this)
                            .load(GlideUrlChild(avatarUrl))
                            .placeholder(R.drawable.chat_avatar_placeholder)
                            .into(this)
                    }
                }
            }
            avatarStack.addView(
                avatarItem,
                LinearLayout.LayoutParams(avatarSize, avatarSize).apply {
                    if (i > 0) marginStart = -dp(10f)
                },
            )
        }
        if (targetCount > shownAvatars) {
            avatarStack.addView(
                TextView(ctx).apply {
                    text = String.format(Locale.US, "+%d", targetCount - shownAvatars)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = ctx.v3Font(700)
                    fontFeatureSettings = "tnum"
                    setTextColor(palette.textAccent)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(ColorUtils.compositeColors(palette.alpha15, palette.cardFill))
                        setStroke(dp(2f), bgColor)
                    }
                },
                LinearLayout.LayoutParams(avatarSize, avatarSize).apply {
                    marginStart = -dp(10f)
                },
            )
        }
        recipientRow.addView(avatarStack)

        val recipientTitle = targetTitles.joinToString("、")
        recipientRow.addView(
            TextView(ctx).apply {
                text = recipientTitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (targetCount > 1) 14.5f else 16.5f)
                typeface = ctx.v3Font(700)
                setTextColor(text1)
                includeFontPadding = false
            },
            if (stackRecipients) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8f)
                }
            } else {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(12f)
                }
            },
        )
        card.addView(
            recipientRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12f)
            },
        )

        if (isGlobals.any { it }) {
            card.addView(
                TextView(ctx).apply {
                    setText(R.string.chat_forward_public_warning)
                    setTextColor(ContextCompat.getColor(ctx, R.color.v3_danger))
                    typeface = ctx.v3Font(600)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setPadding(0, dp(12f), 0, 0)
                },
            )
        }

        // Hairline
        card.addView(
            View(ctx).apply { setBackgroundColor(palette.cardHairline) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, hairline).apply {
                topMargin = dp(14f)
                bottomMargin = dp(14f)
            },
        )

        // Preview tonal container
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
        val previewCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        if (previewBadge.isNotEmpty()) {
            previewCol.addView(
                TextView(ctx).apply {
                    text = previewBadge
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = ctx.v3Font(600)
                    setTextColor(palette.textAccent)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                },
            )
        }
        previewLines.take(4).forEachIndexed { idx, line ->
            previewCol.addView(
                TextView(ctx).apply {
                    text = line
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(text2)
                    maxLines = if (previewLines.size == 1) 3 else 1
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0 || previewBadge.isNotEmpty()) topMargin = dp(4f)
                },
            )
        }
        if (totalCount > 4) {
            previewCol.addView(
                TextView(ctx).apply {
                    text = getString(R.string.chat_forward_preview_more, totalCount)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(text2)
                    includeFontPadding = false
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(4f)
                },
            )
        }
        previewBox.addView(
            previewCol,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10f)
            },
        )
        card.addView(previewBox)

        val toggle = TextView(ctx).apply {
            setText(R.string.chat_forward_preview_full)
            setTextColor(palette.textAccent)
            typeface = ctx.v3Font(600)
            minHeight = dp(48f)
            gravity = Gravity.CENTER
        }
        card.addView(toggle)

        // Optional leave-a-message EditText (WeChat signature feature)
        val input = EditText(ctx).apply {
            setText(savedInstanceState?.getString(RESULT_COMMENT).orEmpty())
            hint = getString(R.string.chat_forward_leave_message_hint)
            setTextColor(text1)
            setHintTextColor(text2)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            maxLines = 3
            filters = arrayOf(InputFilter.LengthFilter(500))
            setPadding(dp(14f), dp(11f), dp(14f), dp(11f))
            background = GradientDrawable().apply {
                cornerRadius = 14f * d
                setColor(
                    ColorUtils.compositeColors(
                        V3Palette.withAlpha(palette.primary, if (palette.isDark) 0.14f else 0.06f),
                        palette.cardFill,
                    ),
                )
                setStroke(hairline, palette.cardHairline)
            }
        }
        commentInput = input
        card.addView(
            input,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14f)
            },
        )

        // Action pills row: Cancel + Send
        val actions = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val cancelBtn = TextView(ctx).apply {
            setText(android.R.string.cancel)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = ctx.v3Font(600)
            setTextColor(palette.textSecondary)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            background = RippleDrawable(
                ColorStateList.valueOf(palette.alpha20),
                palette.pillSecondary(999f, maxOf(1, dp(1f))),
                GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(Color.WHITE)
                },
            )
            setOnClickListener {
                WitHaptics.tick(it)
                dismiss()
            }
        }

        val sendBtn = TextView(ctx).apply {
            text = if (isGlobals.any { it }) {
                getString(R.string.chat_forward_send_public)
            } else if (targetCount > 1) {
                getString(R.string.chat_forward_send_multi_targets, targetCount)
            } else {
                getString(R.string.chat_forward_confirm_send)
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = ctx.v3Font(600)
            fontFeatureSettings = "tnum"
            setTextColor(palette.onPrimary)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            background = RippleDrawable(
                ColorStateList.valueOf(V3Palette.withAlpha(palette.onPrimary, 0.22f)),
                palette.pillPrimary(999f),
                GradientDrawable().apply {
                    cornerRadius = 999f
                    setColor(Color.WHITE)
                },
            )
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(80L).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        v.animate().scaleX(1f).scaleY(1f).setDuration(130L).start()
                }
                false
            }
            setOnClickListener {
                isEnabled = false
                WitHaptics.confirm(it)
                val note = commentInput?.text?.toString()?.trim().orEmpty()
                setFragmentResult(REQUEST_KEY, bundleOf(RESULT_COMMENT to note))
                dismiss()
            }
        }

        listOf(cancelBtn, sendBtn).forEach {
            it.minHeight = dp(48f)
            it.setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
        }
        actions.addView(cancelBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(
            sendBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.35f).apply { marginStart = dp(10f) },
        )
        card.addView(
            actions,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(18f)
            },
        )

        val scroll = ScrollView(ctx).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val outer = FrameLayout(ctx).apply {
            setPadding(dp(20f), dp(16f), dp(20f), dp(16f))
            addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        return AppCompatDialog(ctx, ceui.pixiv.witstudio.R.style.ThemeOverlay_Wit_Dialog).apply {
            setContentView(outer)
            // Swap panels inside the same dialog. The recipient list and draft remain untouched.
            val preview = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                background = GradientDrawable().apply {
                    cornerRadius = 26f * d
                    setColor(bgColor)
                }
                clipToOutline = true
            }
            val list = RecyclerView(ctx).apply {
                layoutManager = LinearLayoutManager(ctx)
                itemAnimator = null
            }
            val back = object : OnBackPressedCallback(false) {
                override fun handleOnBackPressed() {
                    isEnabled = false
                    list.adapter = null
                    preview.visibility = View.GONE
                    scroll.visibility = View.VISIBLE
                }
            }
            onBackPressedDispatcher.addCallback(back)
            val close = TextView(ctx).apply {
                setText(R.string.chat_forward_preview_hide)
                setTextColor(palette.textAccent)
                typeface = ctx.v3Font(600)
                minHeight = dp(48f)
                gravity = Gravity.CENTER
                setOnClickListener { back.handleOnBackPressed() }
            }
            preview.addView(close)
            preview.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            outer.addView(
                preview,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.74f).toInt()),
            )
            toggle.setOnClickListener {
                val adapter = (parentFragment as? ForwardPreviewHost)?.forwardPreviewAdapter() ?: return@setOnClickListener
                input.clearFocus()
                androidx.core.view.WindowInsetsControllerCompat(checkNotNull(window), input)
                    .hide(androidx.core.view.WindowInsetsCompat.Type.ime())
                list.adapter = adapter
                scroll.visibility = View.GONE
                preview.visibility = View.VISIBLE
                back.isEnabled = true
            }
            window?.apply {
                setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
                val maxWidth = minOf(resources.displayMetrics.widthPixels, dp(440f))
                setLayout(maxWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(RESULT_COMMENT, commentInput?.text?.toString())
    }

    override fun onDestroyView() {
        commentInput = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "ChatForwardConfirmDialog"
        const val REQUEST_KEY = "ChatForwardConfirmDialog:result"
        const val RESULT_COMMENT = "comment"

        private const val ARG_TARGET_GLOBALS = "targetGlobals"
        private const val ARG_TARGET_TITLES = "targetTitles"
        private const val ARG_TARGET_AVATARS = "targetAvatars"
        private const val ARG_PREVIEW_BADGE = "previewBadge"
        private const val ARG_PREVIEW_LINES = "previewLines"
        private const val ARG_TOTAL_COUNT = "totalCount"

        fun newInstance(
            targets: List<ForwardTarget>,
            previewBadge: String,
            previewLines: List<String>,
            totalCount: Int,
        ): ChatForwardConfirmDialog = ChatForwardConfirmDialog().apply {
            arguments = bundleOf(
                ARG_TARGET_GLOBALS to BooleanArray(targets.size) { targets[it] is ForwardTarget.Global },
                ARG_TARGET_TITLES to ArrayList(targets.map { it.title }),
                ARG_TARGET_AVATARS to ArrayList(
                    targets.map { (it as? ForwardTarget.DirectMessage)?.avatarUrl.orEmpty() },
                ),
                ARG_PREVIEW_BADGE to previewBadge,
                ARG_PREVIEW_LINES to ArrayList(previewLines),
                ARG_TOTAL_COUNT to totalCount,
            )
        }
    }
}
