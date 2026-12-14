package ceui.pixiv.ui.artlist

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import ceui.lisa.R
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.witstudio.dialog.WitBottomSheet
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.haptic.WitHaptics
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
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.bumptech.glide.Glide
import org.json.JSONArray

/**
 * Harmonized rose semantic accent for NSFW groups and rating indicators.
 * Calibrated for >= 4.5:1 contrast across both light and dark V3 surfaces.
 */
internal object ArtlistRoseAccent {
    fun textColor(palette: V3Palette): Int = if (palette.isDark) 0xFFFF7A93.toInt() else 0xFFBE123C.toInt()
    fun badgeFill(palette: V3Palette): Int = if (palette.isDark) 0x2EFF4D73 else 0x1AE11D48
    fun badgeStroke(palette: V3Palette): Int = if (palette.isDark) 0x66FF7A93 else 0x4DE11D48
    fun dotColor(palette: V3Palette): Int = if (palette.isDark) 0xFFFF6B81.toInt() else 0xFFE11D48.toInt()
    fun glassBadgeFill(): Int = 0x6BE11D48
    fun glassBadgeStroke(): Int = 0x99FB7185.toInt()
    fun glassBadgeText(): Int = 0xFFFFE4E9.toInt()
}

/**
 * Lightweight local history for plaza artlist search terms.
 * Keeps up to 10 deduplicated terms per device in SharedPreferences.
 */
internal object ArtlistSearchHistoryStore {
    private const val PREF_NAME = "artlist_search_history"
    private const val KEY_TERMS = "recent_terms"
    private const val MAX_ITEMS = 10

    fun list(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TERMS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val term = arr.optString(i).trim()
                    if (term.isNotEmpty()) add(term)
                }
            }
        }.getOrDefault(emptyList())
    }

    fun record(context: Context, term: String): List<String> {
        val cleaned = term.trim()
        if (cleaned.isEmpty()) return list(context)
        val next = buildList {
            add(cleaned)
            for (item in list(context)) {
                if (!item.equals(cleaned, ignoreCase = true) && size < MAX_ITEMS) {
                    add(item)
                }
            }
        }
        save(context, next)
        return next
    }

    fun remove(context: Context, term: String): List<String> {
        val next = list(context).filterNot { it.equals(term, ignoreCase = true) }
        save(context, next)
        return next
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().remove(KEY_TERMS).apply()
    }

    private fun save(context: Context, items: List<String>) {
        val arr = JSONArray()
        items.forEach(arr::put)
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TERMS, arr.toString())
            .apply()
    }
}

/**
 * Reusable tactile two-card rating selector (SFW vs NSFW) shared between
 * the Artlist Editor and the Group Create/Edit bottom sheet.
 */
internal class ArtlistRatingSelectorView(
    context: Context,
    sfwTitle: String,
    sfwDesc: String,
    nsfwTitle: String,
    nsfwDesc: String,
    initialNsfw: Boolean,
    private val onChanged: (Boolean) -> Unit,
) : LinearLayout(context) {

    private val palette = V3Palette.from(context)
    private var selectedNsfw = initialNsfw
    private var interactive = true

    private val sfwCard: RatingOptionCard
    private val nsfwCard: RatingOptionCard

    init {
        orientation = HORIZONTAL
        sfwCard = RatingOptionCard(
            context = context,
            title = sfwTitle,
            desc = sfwDesc,
            isNsfwOption = false,
        ) {
            if (interactive && selectedNsfw) {
                WitHaptics.selection(it)
                setNsfw(false)
                onChanged(false)
            }
        }
        nsfwCard = RatingOptionCard(
            context = context,
            title = nsfwTitle,
            desc = nsfwDesc,
            isNsfwOption = true,
        ) {
            if (interactive && !selectedNsfw) {
                WitHaptics.selection(it)
                setNsfw(true)
                onChanged(true)
            }
        }
        addView(sfwCard, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = context.dp(10) })
        addView(nsfwCard, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        sync()
    }

    fun setNsfw(nsfw: Boolean) {
        selectedNsfw = nsfw
        sync()
    }

    fun setInteractive(enabled: Boolean) {
        interactive = enabled
        sfwCard.isEnabled = enabled
        nsfwCard.isEnabled = enabled
        alpha = if (enabled) 1f else 0.58f
    }

    private fun sync() {
        sfwCard.setSelectedState(!selectedNsfw)
        nsfwCard.setSelectedState(selectedNsfw)
    }

    private inner class RatingOptionCard(
        context: Context,
        title: String,
        desc: String,
        private val isNsfwOption: Boolean,
        onClick: (View) -> Unit,
    ) : LinearLayout(context) {
        private val badgeDot = View(context)
        private val checkRing = FrameLayout(context)
        private val checkIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_check_24dp)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            isVisible = false
        }
        private val titleLabel = context.label(title, 14.5f, 700, context.color(R.color.v3_text_1)).apply {
            lineHeightRatio(1.28f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val descLabel = context.label(desc, 12f, 400, context.color(R.color.v3_text_2)).apply {
            lineHeightRatio(1.42f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }

        init {
            orientation = VERTICAL
            setPadding(context.dp(14), context.dp(13), context.dp(14), context.dp(14))
            minimumHeight = context.dp(96)
            isClickable = true
            isFocusable = true
            pressScale(0.97f)

            val topRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(badgeDot, LayoutParams(context.dp(10), context.dp(10)))
                addView(View(context), LayoutParams(0, 1, 1f))
                checkRing.addView(checkIcon, FrameLayout.LayoutParams(context.dp(13), context.dp(13), Gravity.CENTER))
                addView(checkRing, LayoutParams(context.dp(20), context.dp(20)))
            }
            addView(topRow, LayoutParams(-1, -2))
            addView(titleLabel, LayoutParams(-1, -2).apply { topMargin = context.dp(10) })
            addView(descLabel, LayoutParams(-1, -2).apply { topMargin = context.dp(4) })
            setOnClickListener(onClick)
        }

        fun setSelectedState(selected: Boolean) {
            val bgColor = context.color(R.color.v3_bg)
            val accent = if (isNsfwOption) ArtlistRoseAccent.dotColor(palette) else palette.primary
            val accentText = if (isNsfwOption) ArtlistRoseAccent.textColor(palette) else palette.textAccent
            val fill = when {
                selected && isNsfwOption -> ColorUtils.compositeColors(ArtlistRoseAccent.badgeFill(palette), bgColor)
                selected -> ColorUtils.compositeColors(palette.alpha10, bgColor)
                else -> palette.cardFill
            }
            val stroke = when {
                selected && isNsfwOption -> ArtlistRoseAccent.badgeStroke(palette)
                selected -> palette.primary
                else -> palette.cardHairline
            }
            val strokeWidth = if (selected) context.dpF(1.5f).toInt().coerceAtLeast(2) else context.hairlinePx()
            background = context.ripple(
                shape(context.dpF(20f), fill, stroke, strokeWidth),
                shape(context.dpF(20f), Color.WHITE),
            )
            badgeDot.background = shape(context.dpF(99f), if (selected) accent else V3Palette.withAlpha(accent, 0.45f))
            if (selected) {
                checkRing.background = shape(context.dpF(99f), accent)
                checkIcon.isVisible = true
                checkIcon.imageTintList = ColorStateList.valueOf(if (isNsfwOption) Color.WHITE else palette.onPrimary)
                titleLabel.setTextColor(accentText)
            } else {
                checkRing.background = shape(
                    context.dpF(99f),
                    Color.TRANSPARENT,
                    palette.cardHairline,
                    context.dpF(1.5f).toInt().coerceAtLeast(2),
                )
                checkIcon.isVisible = false
                titleLabel.setTextColor(context.color(R.color.v3_text_1))
            }
        }
    }
}

/**
 * Full-featured V3 bottom sheet for creating, editing, and deleting personal artlist groups,
 * including a one-tap SFW / NSFW quick-start preset when the user has no groups yet.
 */
internal class ArtlistGroupManagerSheet(
    private val context: Context,
    private val onCreateGroup: (name: String, isNsfw: Boolean, onDone: () -> Unit, onError: (String) -> Unit) -> Unit,
    private val onCreateStarterGroups: (sfwName: String, nsfwName: String, onDone: () -> Unit, onError: (String) -> Unit) -> Unit,
    private val onUpdateGroup: (groupId: Long, name: String, isNsfw: Boolean, onDone: () -> Unit, onError: (String) -> Unit) -> Unit,
    private val onDeleteGroup: (groupId: Long, onDone: () -> Unit, onError: (String) -> Unit) -> Unit,
) {
    private val palette = V3Palette.from(context)
    private val sheet = WitBottomSheet(context, maxWidthDp = 640, cornerRadiusDp = 28, showDragHandle = true)
    private val listContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val errorLabel = context.label("", 13f, 400, context.color(R.color.v3_danger)).apply {
        lineHeightRatio(1.45f)
        isVisible = false
    }
    private var editorSheet: WitBottomSheet? = null
    private var latestGroups: List<ArtlistGroup> = emptyList()
    private var busy = false

    init {
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(6), context.dp(20), context.dp(22))
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                context.label(
                    context.getString(R.string.artlist_group_manage),
                    20f,
                    700,
                    context.color(R.color.v3_text_1),
                ).apply {
                    ViewCompat.setAccessibilityHeading(this, true)
                },
            )
            addView(
                context.label(
                    context.getString(R.string.artlist_group_manage_subtitle),
                    13f,
                    400,
                    context.color(R.color.v3_text_2),
                ).apply {
                    lineHeightRatio(1.45f)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(4) },
            )
        }
        val newBtn = context.label(
            context.getString(R.string.artlist_group_create),
            13f,
            600,
            palette.onPrimary,
        ).apply {
            gravity = Gravity.CENTER
            minHeight = context.dp(40)
            setPadding(context.dp(14), context.dp(8), context.dp(14), context.dp(8))
            background = context.ripple(
                palette.pillPrimary(context.dpF(999f)),
                shape(context.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener { v ->
                if (busy) return@setOnClickListener
                WitHaptics.tick(v)
                openGroupEditor(existing = null)
            }
        }
        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = context.dp(10) })
        headerRow.addView(newBtn, LinearLayout.LayoutParams(-2, -2))

        content.addView(headerRow, LinearLayout.LayoutParams(-1, -2))
        content.addView(
            errorLabel,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) },
        )
        content.addView(
            listContainer,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(16) },
        )

        val scroll = NestedScrollView(context).apply {
            isFillViewport = true
            addView(content)
        }
        sheet.setSheetContent(scroll)
        sheet.setOnDismissListener {
            editorSheet?.dismiss()
            editorSheet = null
        }
    }

    fun show(initialGroups: List<ArtlistGroup>) {
        render(initialGroups)
        sheet.show()
    }

    fun render(groups: List<ArtlistGroup>) {
        latestGroups = groups
        listContainer.removeAllViews()
        if (groups.isEmpty()) {
            listContainer.addView(buildStarterPresetCard(), LinearLayout.LayoutParams(-1, -2))
            return
        }
        groups.forEachIndexed { index, group ->
            listContainer.addView(
                buildGroupRow(group),
                LinearLayout.LayoutParams(-1, -2).apply {
                    if (index > 0) topMargin = context.dp(10)
                },
            )
        }
    }

    fun dismiss() {
        editorSheet?.dismiss()
        editorSheet = null
        sheet.dismiss()
    }

    private fun buildStarterPresetCard(): View {
        val bgColor = context.color(R.color.v3_bg)
        val fill = ColorUtils.compositeColors(palette.alpha10, bgColor)
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(context.dpF(22f), fill, palette.alpha30, context.hairlinePx())
            setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(16))

            val top = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val iconTile = FrameLayout(context).apply {
                    background = GradientDrawable().apply {
                        setColor(palette.alpha20)
                        val r = context.dpF(15f)
                        val cut = context.dpF(6f)
                        cornerRadii = floatArrayOf(r, r, r, r, cut, cut, r, r)
                    }
                    addView(
                        ImageView(context).apply {
                            setImageResource(R.drawable.ic_local_folder)
                            imageTintList = ColorStateList.valueOf(palette.textAccent)
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        },
                        FrameLayout.LayoutParams(context.dp(22), context.dp(22), Gravity.CENTER),
                    )
                }
                val col = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(
                        context.label(
                            context.getString(R.string.artlist_group_preset_title),
                            15.5f,
                            700,
                            context.color(R.color.v3_text_1),
                        ),
                    )
                    addView(
                        context.label(
                            context.getString(R.string.artlist_group_preset_desc),
                            13f,
                            400,
                            context.color(R.color.v3_text_2),
                        ).apply { lineHeightRatio(1.45f) },
                        LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(3) },
                    )
                }
                addView(iconTile, LinearLayout.LayoutParams(context.dp(44), context.dp(44)))
                addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(12) })
            }
            addView(top, LinearLayout.LayoutParams(-1, -2))

            val presetBtn = context.artlistButton(
                context.getString(R.string.artlist_group_preset_action),
                primary = true,
            ) {
                if (busy) return@artlistButton
                busy = true
                errorLabel.isVisible = false
                onCreateStarterGroups(
                    context.getString(R.string.artlist_group_preset_sfw_name),
                    context.getString(R.string.artlist_group_preset_nsfw_name),
                    {
                        busy = false
                    },
                    { err ->
                        busy = false
                        errorLabel.text = err
                        errorLabel.isVisible = true
                    },
                )
            }
            addView(presetBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(14) })
        }
    }

    private fun buildGroupRow(group: ArtlistGroup): View {
        val isNsfw = group.isNsfw
        val iconFill = if (isNsfw) ArtlistRoseAccent.badgeFill(palette) else palette.alpha15
        val iconTint = if (isNsfw) ArtlistRoseAccent.textColor(palette) else palette.textAccent

        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(68)
            setPadding(context.dp(14), context.dp(12), context.dp(8), context.dp(12))
            background = shape(context.dpF(20f), palette.cardFill, palette.cardHairline, context.hairlinePx())

            val iconHost = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    setColor(iconFill)
                    val r = context.dpF(14f)
                    val cut = context.dpF(5f)
                    cornerRadii = floatArrayOf(r, r, r, r, cut, cut, r, r)
                }
                addView(
                    ImageView(context).apply {
                        setImageResource(R.drawable.ic_local_folder)
                        imageTintList = ColorStateList.valueOf(iconTint)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    FrameLayout.LayoutParams(context.dp(20), context.dp(20), Gravity.CENTER),
                )
            }

            val titleRow = SnugTrailingRow(context, gapPx = context.dp(6)).apply {
                addView(
                    context.label(group.name, 15f, 600, context.color(R.color.v3_text_1)).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                )
                addView(
                    context.label(
                        context.getString(R.string.artlist_badge_nsfw),
                        10f,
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
                        isVisible = isNsfw
                    },
                )
            }
            val ratingLabel = context.getString(
                if (isNsfw) R.string.artlist_rating_nsfw else R.string.artlist_rating_sfw,
            )
            val metaCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleRow, LinearLayout.LayoutParams(-1, -2))
                addView(
                    context.label(
                        context.getString(R.string.artlist_group_count_meta, group.artlistCount, ratingLabel),
                        12f,
                        500,
                        context.color(R.color.v3_text_2),
                    ).apply {
                        fontFeatureSettings = "tnum"
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(3) },
                )
            }

            val editBtn = FrameLayout(context).apply {
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.artlist_group_edit)
                background = context.ripple(shape(context.dpF(999f), Color.TRANSPARENT), shape(context.dpF(999f), Color.WHITE))
                pressScale(0.90f)
                addView(
                    ImageView(context).apply {
                        setImageResource(R.drawable.ic_collections_black_24dp)
                        imageTintList = ColorStateList.valueOf(context.color(R.color.v3_text_2))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    FrameLayout.LayoutParams(context.dp(19), context.dp(19), Gravity.CENTER),
                )
                setOnClickListener { v ->
                    if (busy) return@setOnClickListener
                    WitHaptics.tick(v)
                    openGroupEditor(existing = group)
                }
            }
            val deleteBtn = FrameLayout(context).apply {
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.artlist_group_delete)
                background = context.ripple(shape(context.dpF(999f), Color.TRANSPARENT), shape(context.dpF(999f), Color.WHITE))
                pressScale(0.90f)
                addView(
                    ImageView(context).apply {
                        setImageResource(R.drawable.ic_delete_black_24dp)
                        imageTintList = ColorStateList.valueOf(context.color(R.color.v3_danger))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    FrameLayout.LayoutParams(context.dp(19), context.dp(19), Gravity.CENTER),
                )
                setOnClickListener { v ->
                    if (busy) return@setOnClickListener
                    WitHaptics.tick(v)
                    confirmDelete(group)
                }
            }

            addView(iconHost, LinearLayout.LayoutParams(context.dp(40), context.dp(40)))
            addView(metaCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(12) })
            addView(editBtn, LinearLayout.LayoutParams(context.dp(44), context.dp(44)))
            addView(deleteBtn, LinearLayout.LayoutParams(context.dp(44), context.dp(44)))
        }
    }

    private fun confirmDelete(group: ArtlistGroup) {
        WitDialog.MessageDialogBuilder(context)
            .setTitle(R.string.artlist_group_delete)
            .setMessage(context.getString(R.string.artlist_group_delete_confirm, group.name))
            .addAction(R.string.cancel) { d, _ -> d.dismiss() }
            .addAction(0, R.string.artlist_group_delete, WitDialogAction.ACTION_PROP_NEGATIVE) { d, _ ->
                d.dismiss()
                busy = true
                errorLabel.isVisible = false
                onDeleteGroup(
                    group.id,
                    { busy = false },
                    { err ->
                        busy = false
                        errorLabel.text = err
                        errorLabel.isVisible = true
                    },
                )
            }
            .show()
    }

    private fun openGroupEditor(existing: ArtlistGroup?) {
        editorSheet?.dismiss()
        editorSheet = showArtlistGroupEditorSheet(
            context = context,
            existing = existing,
            onSubmit = { name, isNsfw, onSuccess, onError ->
                if (existing == null) {
                    onCreateGroup(name, isNsfw, onSuccess, onError)
                } else {
                    onUpdateGroup(existing.id, name, isNsfw, onSuccess, onError)
                }
            },
        )
    }
}

/**
 * Clean V3 bottom sheet to create or edit a single artlist group (name + SFW/NSFW toggle).
 */
internal fun showArtlistGroupEditorSheet(
    context: Context,
    existing: ArtlistGroup? = null,
    onSubmit: (name: String, isNsfw: Boolean, onSuccess: () -> Unit, onError: (String) -> Unit) -> Unit,
): WitBottomSheet {
    val sheet = WitBottomSheet(context, maxWidthDp = 600, cornerRadiusDp = 28, showDragHandle = true)
    var isNsfw = existing?.isNsfw ?: false
    var submitting = false

    val nameInput = EditText(context).apply {
        hint = context.getString(R.string.artlist_group_name_hint)
        setText(existing?.name.orEmpty())
        setSelection(text.length)
        textSize = 16f
        typeface = context.v3Font(500)
        setTextColor(context.color(R.color.v3_text_1))
        setHintTextColor(context.color(R.color.v3_text_2))
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        filters = arrayOf(InputFilter.LengthFilter(60))
        minHeight = context.dp(54)
        setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
        background = context.card(18)
    }

    val errorView = context.label("", 13f, 400, context.color(R.color.v3_danger)).apply {
        lineHeightRatio(1.45f)
        isVisible = false
    }

    val ratingSelector = ArtlistRatingSelectorView(
        context = context,
        sfwTitle = context.getString(R.string.artlist_group_type_sfw_title),
        sfwDesc = context.getString(R.string.artlist_group_type_sfw_desc),
        nsfwTitle = context.getString(R.string.artlist_group_type_nsfw_title),
        nsfwDesc = context.getString(R.string.artlist_group_type_nsfw_desc),
        initialNsfw = isNsfw,
    ) { selected ->
        isNsfw = selected
    }

    lateinit var submitBtn: TextView
    submitBtn = context.artlistButton(
        context.getString(if (existing == null) R.string.artlist_group_create else R.string.artlist_save_changes),
        primary = true,
    ) {
        if (submitting) return@artlistButton
        val cleaned = nameInput.text?.toString().orEmpty().trim()
        if (cleaned.isEmpty() || cleaned.codePointCount(0, cleaned.length) > 30) {
            errorView.text = context.getString(R.string.artlist_group_name_required)
            errorView.isVisible = true
            return@artlistButton
        }
        submitting = true
        submitBtn.isEnabled = false
        nameInput.isEnabled = false
        ratingSelector.setInteractive(false)
        errorView.isVisible = false
        onSubmit(
            cleaned,
            isNsfw,
            {
                submitting = false
                sheet.dismiss()
            },
            { msg ->
                submitting = false
                submitBtn.isEnabled = true
                nameInput.isEnabled = true
                ratingSelector.setInteractive(true)
                errorView.text = msg
                errorView.isVisible = true
            },
        )
    }

    val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(20), context.dp(6), context.dp(20), context.dp(24))

        addView(
            context.label(
                context.getString(if (existing == null) R.string.artlist_group_create else R.string.artlist_group_edit),
                20f,
                700,
                context.color(R.color.v3_text_1),
            ).apply {
                ViewCompat.setAccessibilityHeading(this, true)
            },
        )
        addView(
            context.label(
                context.getString(R.string.artlist_group_name_label),
                14f,
                600,
                context.color(R.color.v3_text_1),
            ),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(18) },
        )
        addView(nameInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
        addView(
            context.label(
                context.getString(R.string.artlist_group_type_label),
                14f,
                600,
                context.color(R.color.v3_text_1),
            ),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(18) },
        )
        addView(ratingSelector, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
        addView(errorView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) })
        addView(submitBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(18) })
    }

    val scroll = NestedScrollView(context).apply {
        isFillViewport = true
        addView(content)
    }
    sheet.setSheetContent(scroll)
    sheet.show()
    return sheet
}

/**
 * Live-updatable bottom sheet to assign an artlist (owned or saved) to a personal group or move it to ungrouped,
 * with inline "New group" creation. Supports [render] when groups finish loading asynchronously and cleans up
 * any child editor sheet on [dismiss].
 */
internal class ArtlistGroupAssignSheet(
    private val context: Context,
    private val targetList: Artlist?,
    private val currentGroupId: Long?,
    private val onSelectGroup: (ArtlistGroup?) -> Unit,
    private val onCreateGroup: ((name: String, isNsfw: Boolean, onCreated: (ArtlistGroup) -> Unit, onError: (String) -> Unit) -> Unit)? = null,
) {
    private val palette = V3Palette.from(context)
    private val bgColor = context.color(R.color.v3_bg)
    private val sheet = WitBottomSheet(context, maxWidthDp = 600, cornerRadiusDp = 28, showDragHandle = true)
    private val optionsHost = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var renderedGroups: List<ArtlistGroup>? = null
    private var editorSheet: WitBottomSheet? = null
    private var picked = false

    init {
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(6), context.dp(20), context.dp(22))

            addView(
                context.label(
                    context.getString(R.string.artlist_group_assign_title),
                    20f,
                    700,
                    context.color(R.color.v3_text_1),
                ).apply {
                    ViewCompat.setAccessibilityHeading(this, true)
                },
            )
            addView(
                context.label(
                    context.getString(R.string.artlist_group_assign_subtitle),
                    13f,
                    400,
                    context.color(R.color.v3_text_2),
                ).apply { lineHeightRatio(1.45f) },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(4) },
            )

            if (targetList != null) {
                val previewRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
                    background = shape(context.dpF(16f), palette.alpha08, palette.cardHairline, context.hairlinePx())

                    val thumb = ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        background = shape(context.dpF(10f), context.color(R.color.v3_surface_2))
                        clipToOutline = true
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    val coverModel = artlistCoverModel(targetList)
                    if (coverModel != null) {
                        Glide.with(context).load(coverModel).centerCrop()
                            .placeholder(ColorDrawable(context.color(R.color.v3_surface_2))).into(thumb)
                    }
                    val infoCol = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(
                            context.label(targetList.name, 14f, 600, context.color(R.color.v3_text_1)).apply {
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            },
                        )
                        addView(
                            context.label(
                                context.getString(R.string.artlist_counts, targetList.workCount, targetList.saveCount),
                                12f,
                                500,
                                context.color(R.color.v3_text_2),
                            ).apply { fontFeatureSettings = "tnum" },
                            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(2) },
                        )
                    }
                    addView(thumb, LinearLayout.LayoutParams(context.dp(40), context.dp(40)))
                    addView(infoCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(10) })
                    if (targetList.isNsfw) {
                        addView(
                            context.label(
                                context.getString(R.string.artlist_badge_nsfw),
                                10.5f,
                                700,
                                ArtlistRoseAccent.textColor(palette),
                            ).apply {
                                setPadding(context.dp(7), context.dp(3), context.dp(7), context.dp(3))
                                background = shape(
                                    context.dpF(99f),
                                    ArtlistRoseAccent.badgeFill(palette),
                                    ArtlistRoseAccent.badgeStroke(palette),
                                    context.hairlinePx(),
                                )
                            },
                            LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(8) },
                        )
                    }
                }
                addView(previewRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(14) })
            }

            addView(optionsHost, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(14) })

            if (onCreateGroup != null) {
                val createRow = context.artlistButton(
                    context.getString(R.string.artlist_group_create),
                    primary = false,
                ) {
                    sheet.dismiss()
                    editorSheet?.dismiss()
                    editorSheet = showArtlistGroupEditorSheet(
                        context = context,
                        existing = null,
                    ) { name, isNsfw, onSuccess, onError ->
                        onCreateGroup.invoke(
                            name,
                            isNsfw,
                            { created ->
                                editorSheet = null
                                onSuccess()
                                onSelectGroup(created)
                            },
                            onError,
                        )
                    }
                }
                addView(createRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(12) })
            }
        }

        val scroll = NestedScrollView(context).apply {
            isFillViewport = true
            addView(content)
        }
        sheet.setSheetContent(scroll)
    }

    fun show(initialGroups: List<ArtlistGroup>) {
        render(initialGroups)
        sheet.show()
    }

    fun render(groups: List<ArtlistGroup>) {
        if (renderedGroups == groups) return
        renderedGroups = groups
        optionsHost.removeAllViews()
        optionsHost.addView(
            buildChoiceRow(
                title = context.getString(R.string.artlist_group_ungrouped),
                subtitle = null,
                isNsfw = false,
                selected = currentGroupId == null,
                iconRes = R.drawable.ic_collections_black_24dp,
            ) { onSelectGroup(null) },
            LinearLayout.LayoutParams(-1, -2),
        )
        groups.forEach { group ->
            val ratingText = context.getString(
                if (group.isNsfw) R.string.artlist_rating_nsfw else R.string.artlist_rating_sfw,
            )
            optionsHost.addView(
                buildChoiceRow(
                    title = group.name,
                    subtitle = context.getString(R.string.artlist_group_count_meta, group.artlistCount, ratingText),
                    isNsfw = group.isNsfw,
                    selected = currentGroupId == group.id,
                ) { onSelectGroup(group) },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
            )
        }
    }

    fun dismiss() {
        editorSheet?.dismiss()
        editorSheet = null
        sheet.dismiss()
    }

    private fun buildChoiceRow(
        title: String,
        subtitle: String?,
        isNsfw: Boolean,
        selected: Boolean,
        iconRes: Int = R.drawable.ic_local_folder,
        onClick: () -> Unit,
    ): View {
        val accent = if (isNsfw) ArtlistRoseAccent.dotColor(palette) else palette.primary
        val accentText = if (isNsfw) ArtlistRoseAccent.textColor(palette) else palette.textAccent
        val fill = when {
            selected && isNsfw -> ColorUtils.compositeColors(ArtlistRoseAccent.badgeFill(palette), bgColor)
            selected -> ColorUtils.compositeColors(palette.alpha10, bgColor)
            else -> palette.cardFill
        }
        val stroke = when {
            selected && isNsfw -> ArtlistRoseAccent.badgeStroke(palette)
            selected -> palette.alpha30
            else -> palette.cardHairline
        }
        val iconFill = when {
            isNsfw -> ArtlistRoseAccent.badgeFill(palette)
            selected -> palette.alpha20
            else -> context.color(R.color.v3_surface_2)
        }
        val iconTint = when {
            isNsfw -> ArtlistRoseAccent.textColor(palette)
            selected -> palette.textAccent
            else -> context.color(R.color.v3_text_2)
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(60)
            setPadding(context.dp(14), context.dp(11), context.dp(14), context.dp(11))
            background = context.ripple(
                shape(context.dpF(18f), fill, stroke, context.hairlinePx()),
                shape(context.dpF(18f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.98f)

            val iconTile = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    setColor(iconFill)
                    val r = context.dpF(13f)
                    val cut = context.dpF(5f)
                    cornerRadii = floatArrayOf(r, r, r, r, cut, cut, r, r)
                }
                addView(
                    ImageView(context).apply {
                        setImageResource(iconRes)
                        imageTintList = ColorStateList.valueOf(iconTint)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    FrameLayout.LayoutParams(context.dp(19), context.dp(19), Gravity.CENTER),
                )
            }

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                val topLine = SnugTrailingRow(context, gapPx = context.dp(6)).apply {
                    addView(
                        context.label(title, 15f, if (selected) 700 else 600, if (selected) accentText else context.color(R.color.v3_text_1)).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        },
                    )
                    addView(
                        context.label(
                            context.getString(R.string.artlist_badge_nsfw),
                            10f,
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
                            isVisible = isNsfw
                        },
                    )
                }
                addView(topLine, LinearLayout.LayoutParams(-1, -2))
                if (!subtitle.isNullOrBlank()) {
                    addView(
                        context.label(subtitle, 12f, 500, context.color(R.color.v3_text_2)).apply {
                            fontFeatureSettings = "tnum"
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(2) },
                    )
                }
            }

            val indicator = FrameLayout(context).apply {
                if (selected) {
                    background = shape(context.dpF(99f), accent)
                    addView(
                        ImageView(context).apply {
                            setImageResource(R.drawable.ic_check_24dp)
                            imageTintList = ColorStateList.valueOf(if (isNsfw) Color.WHITE else palette.onPrimary)
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        },
                        FrameLayout.LayoutParams(context.dp(14), context.dp(14), Gravity.CENTER),
                    )
                } else {
                    background = shape(
                        context.dpF(99f),
                        Color.TRANSPARENT,
                        palette.cardHairline,
                        context.dpF(1.5f).toInt().coerceAtLeast(2),
                    )
                }
            }

            addView(iconTile, LinearLayout.LayoutParams(context.dp(38), context.dp(38)))
            addView(
                textCol,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    marginStart = context.dp(12)
                    marginEnd = context.dp(8)
                },
            )
            addView(indicator, LinearLayout.LayoutParams(context.dp(22), context.dp(22)))
            setOnClickListener { v ->
                if (picked) return@setOnClickListener
                picked = true
                WitHaptics.selection(v)
                sheet.dismiss()
                onClick()
            }
        }
    }
}

internal fun showArtlistGroupAssignSheet(
    context: Context,
    targetList: Artlist?,
    currentGroupId: Long?,
    groups: List<ArtlistGroup>,
    onSelectGroup: (ArtlistGroup?) -> Unit,
    onCreateGroup: ((name: String, isNsfw: Boolean, onCreated: (ArtlistGroup) -> Unit, onError: (String) -> Unit) -> Unit)? = null,
): ArtlistGroupAssignSheet = ArtlistGroupAssignSheet(
    context = context,
    targetList = targetList,
    currentGroupId = currentGroupId,
    onSelectGroup = onSelectGroup,
    onCreateGroup = onCreateGroup,
).apply { show(groups) }
