package ceui.pixiv.ui.prime

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputFilter
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.database.AppDatabase
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.utils.Common
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.ui.artlist.artlistTagChipColors
import ceui.pixiv.ui.search.SearchRiskPolicy
import ceui.pixiv.ui.search.v3.V3BottomSheetBase
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.google.android.flexbox.FlexWrap
import com.google.android.flexbox.FlexboxLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * V3 Bottom Sheet for creating or editing a local per-account custom interest channel.
 *
 * Follows V3 form recipe:
 * - Sheet title + close button
 * - 22dp card for Channel Name
 * - 22dp card for Tag Composer (preserves spaces inside tags like `Blue Archive`, 1–12 tags,
 *   deduped, checks muted tags & [SearchRiskPolicy])
 * - Quick-pick suggestions from pinned tags / recent search tags
 * - Single solid primary CTA ("保存频道")
 */
@AndroidEntryPoint
class CorpusChannelEditorSheet : V3BottomSheetBase() {

    @Inject lateinit var channelStore: CorpusChannelStore

    @Inject lateinit var analytics: Analytics

    @Inject lateinit var entitlements: PlanEntitlements

    override val maxHeightFraction: Float = 0.88f

    private var editChannelId: String? = null
    private var entrySource: Analytics.CorpusChannelEntry? = null
    private val selectedTags = ArrayList<String>()
    private val suggestionTags = ArrayList<String>()
    private var excludeAi = false
    private var draftName: String = ""
    private var draftTagInput: String = ""
    private var isSaving = false

    private lateinit var nameInput: EditText
    private lateinit var tagInput: EditText
    private lateinit var countBadge: TextView
    private lateinit var errorLabel: TextView
    private lateinit var selectedFlow: FlexboxLayout
    private lateinit var suggestionSection: LinearLayout
    private lateinit var suggestionFlow: FlexboxLayout
    private lateinit var excludeAiSwitchLabel: TextView
    private lateinit var excludeAiCheck: ImageView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        editChannelId = arguments?.getString(ARG_CHANNEL_ID)
        entrySource = arguments?.getString(ARG_ENTRY)
            ?.let { name -> runCatching { Analytics.CorpusChannelEntry.valueOf(name) }.getOrNull() }
        excludeAi = savedInstanceState?.getBoolean(STATE_EXCLUDE_AI)
            ?: arguments?.getBoolean(ARG_EXCLUDE_AI, false)
            ?: false
        draftName = savedInstanceState?.getString(STATE_NAME)
            ?: arguments?.getString(ARG_INITIAL_NAME).orEmpty()
        draftTagInput = savedInstanceState?.getString(STATE_TAG_INPUT).orEmpty()
        val initialTags = savedInstanceState?.getStringArrayList(STATE_TAGS)
            ?: arguments?.getStringArrayList(ARG_INITIAL_TAGS)
            ?: arrayListOf()
        selectedTags.clear()
        initialTags.forEach { tag ->
            val trimmed = tag.trim()
            if (trimmed.isNotEmpty() && trimmed !in selectedTags && selectedTags.size < CorpusChannelStore.MAX_TAGS_PER_CHANNEL) {
                selectedTags.add(trimmed)
            }
        }
        if (savedInstanceState == null) {
            analytics.corpusChannel(
                action = Analytics.CorpusChannelAction.EDITOR_OPEN,
                currentTier = entitlements.currentCorpusUserTier(),
                entry = entrySource,
                method = if (editChannelId == null) {
                    Analytics.CorpusChannelMethod.CREATE
                } else {
                    Analytics.CorpusChannelMethod.EDIT
                },
                itemCount = selectedTags.size,
            )
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(STATE_TAGS, ArrayList(selectedTags))
        outState.putBoolean(STATE_EXCLUDE_AI, excludeAi)
        if (::nameInput.isInitialized) {
            outState.putString(STATE_NAME, nameInput.text?.toString().orEmpty())
        }
        if (::tagInput.isInitialized) {
            outState.putString(STATE_TAG_INPUT, tagInput.text?.toString().orEmpty())
        }
    }

    override fun onStart() {
        super.onStart()
        val sheet = dialog?.findViewById<View>(
            com.google.android.material.R.id.design_bottom_sheet,
        ) ?: return
        BottomSheetBehavior.from(sheet).maxWidth = requireContext().dp(560)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val pageBg = ctx.color(R.color.v3_bg)

        // V3BottomSheetBase 将 design_bottom_sheet 置透明并覆写 root 的 bottom padding 为 systemBars|ime，
        // 故由单层 sheetRoot 自绘 28dp 顶部圆角 v3_bg 实底，各子区块自带水平留白，底按钮自带 20dp bottomMargin。
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            background = GradientDrawable().apply {
                val r = ctx.dpF(28f)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(pageBg)
            }
            clipToOutline = true
        }
        val dragHandle = View(ctx).apply {
            background = shape(ctx.dpF(2f), palette.cardHairline)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(
            dragHandle,
            LinearLayout.LayoutParams(ctx.dp(36), ctx.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = ctx.dp(10)
                bottomMargin = ctx.dp(4)
            },
        )

        // Top row: title + close
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(20), 0, ctx.dp(12), 0)
            val titleText = if (editChannelId == null) {
                ctx.getString(R.string.corpus_channel_editor_title_create)
            } else {
                ctx.getString(R.string.corpus_channel_editor_title_edit)
            }
            addView(
                ctx.label(titleText, 20f, 700, ctx.color(R.color.v3_text_1)),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            val closeBtn = ImageView(ctx).apply {
                setImageResource(R.drawable.ic_close_black_24dp)
                imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_2))
                setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(12))
                background = ctx.ripple(null, shape(ctx.dpF(999f), Color.WHITE))
                isClickable = true
                isFocusable = true
                contentDescription = ctx.getString(R.string.cancel)
                setOnClickListener { dismiss() }
            }
            addView(closeBtn, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
        }
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        val scroller = ScrollView(ctx).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
        }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(8), ctx.dp(20), ctx.dp(12))
        }

        // 1. Channel name card
        content.addView(
            ctx.label(ctx.getString(R.string.corpus_channel_editor_name_label), 13.5f, 600, ctx.color(R.color.v3_text_2)),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dp(8) },
        )
        nameInput = EditText(ctx).apply {
            background = null
            setText(draftName)
            hint = ctx.getString(R.string.corpus_channel_editor_name_hint)
            setTextColor(ctx.color(R.color.v3_text_1))
            setHintTextColor(ctx.color(R.color.v3_text_2))
            textSize = 15f
            typeface = ctx.v3Font(500)
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(CorpusChannelStore.MAX_CHANNEL_NAME_CHARS))
            setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))
        }
        val nameCard = LinearLayout(ctx).apply {
            background = ctx.card(22)
            addView(nameInput, LinearLayout.LayoutParams(-1, -2))
        }
        content.addView(nameCard, LinearLayout.LayoutParams(-1, -2))

        // 2. Tags composer card
        val tagsHeader = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                ctx.label(ctx.getString(R.string.corpus_channel_editor_tags_label), 13.5f, 600, ctx.color(R.color.v3_text_2)),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            countBadge = ctx.label("", 12f, 700, palette.textAccent).apply {
                fontFeatureSettings = "tnum"
                setPadding(ctx.dp(8), ctx.dp(3), ctx.dp(8), ctx.dp(3))
                background = shape(ctx.dpF(999f), palette.alpha15)
            }
            addView(countBadge, LinearLayout.LayoutParams(-2, -2))
        }
        content.addView(
            tagsHeader,
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = ctx.dp(18)
                bottomMargin = ctx.dp(8)
            },
        )

        val tagCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ctx.card(22)
            setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(14))
        }

        val inputRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tagInput = EditText(ctx).apply {
            background = shape(ctx.dpF(14f), palette.alpha08, palette.cardHairline, ctx.hairlinePx())
            if (draftTagInput.isNotEmpty()) setText(draftTagInput)
            hint = ctx.getString(R.string.corpus_channel_editor_tag_hint)
            setTextColor(ctx.color(R.color.v3_text_1))
            setHintTextColor(ctx.color(R.color.v3_text_2))
            textSize = 14f
            typeface = ctx.v3Font(500)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_DONE ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    tryAddInputTag()
                    true
                } else {
                    false
                }
            }
        }
        val addBtn = ctx.label(
            ctx.getString(R.string.corpus_channel_editor_tag_add),
            13f,
            700,
            palette.textAccent,
        ).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(42)
            setPadding(ctx.dp(14), ctx.dp(8), ctx.dp(14), ctx.dp(8))
            background = ctx.ripple(
                palette.pillSecondary(ctx.dpF(14f), ctx.hairlinePx()),
                shape(ctx.dpF(14f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.95f)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                tryAddInputTag()
            }
        }
        inputRow.addView(tagInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        inputRow.addView(addBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.dp(8) })
        tagCard.addView(inputRow, LinearLayout.LayoutParams(-1, -2))

        errorLabel = ctx.label("", 12f, 500, ctx.color(R.color.v3_danger)).apply {
            isVisible = false
        }
        tagCard.addView(errorLabel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(6) })

        selectedFlow = FlexboxLayout(ctx).apply {
            flexWrap = FlexWrap.WRAP
        }
        tagCard.addView(selectedFlow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(10) })
        content.addView(tagCard, LinearLayout.LayoutParams(-1, -2))

        // 3. Exclude AI toggle row (22dp card)
        val aiCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ctx.ripple(ctx.card(22), shape(ctx.dpF(22f), Color.WHITE))
            setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))
            isClickable = true
            isFocusable = true
            pressScale(0.98f)
            setOnClickListener { v ->
                WitHaptics.selection(v)
                excludeAi = !excludeAi
                renderExcludeAiRow(palette)
            }
            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                excludeAiSwitchLabel = ctx.label(
                    ctx.getString(R.string.corpus_filter_exclude_ai),
                    14.5f,
                    600,
                    ctx.color(R.color.v3_text_1),
                )
                addView(excludeAiSwitchLabel, LinearLayout.LayoutParams(-1, -2))
                addView(
                    ctx.label(
                        ctx.getString(R.string.corpus_filter_ai_note),
                        12f,
                        400,
                        ctx.color(R.color.v3_text_2),
                    ),
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) },
                )
            }
            addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            excludeAiCheck = ImageView(ctx).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(excludeAiCheck, LinearLayout.LayoutParams(ctx.dp(24), ctx.dp(24)).apply { marginStart = ctx.dp(12) })
        }
        content.addView(aiCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(14) })

        // 4. Quick-pick suggestions from pinned/recent tags
        suggestionSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            isVisible = false
            addView(
                ctx.label(
                    ctx.getString(R.string.corpus_channel_editor_suggestions),
                    13.5f,
                    600,
                    ctx.color(R.color.v3_text_2),
                ),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dp(8) },
            )
            suggestionFlow = FlexboxLayout(ctx).apply { flexWrap = FlexWrap.WRAP }
            addView(suggestionFlow, LinearLayout.LayoutParams(-1, -2))
        }
        content.addView(suggestionSection, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(18) })

        scroller.addView(content, ViewGroup.LayoutParams(-1, -2))
        root.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f))

        // Bottom primary save CTA
        val saveBtn = ctx.label(
            ctx.getString(R.string.corpus_channel_editor_save),
            15f,
            700,
            palette.onPrimary,
        ).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(50)
            setPadding(ctx.dp(20), ctx.dp(13), ctx.dp(20), ctx.dp(13))
            background = ctx.ripple(
                palette.pillPrimary(ctx.dpF(999f)),
                shape(ctx.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.97f)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                saveChannel()
            }
        }
        root.addView(
            saveBtn,
            LinearLayout.LayoutParams(-1, -2).apply {
                marginStart = ctx.dp(20)
                marginEnd = ctx.dp(20)
                topMargin = ctx.dp(12)
                bottomMargin = ctx.dp(20)
            },
        )

        renderExcludeAiRow(palette)
        renderSelectedTags(palette, pageBg)
        loadSuggestions()
        return root
    }

    private fun renderExcludeAiRow(palette: V3Palette) {
        val ctx = requireContext()
        if (excludeAi) {
            excludeAiCheck.setImageResource(R.drawable.ic_check_circle_black_24dp)
            excludeAiCheck.imageTintList = ColorStateList.valueOf(palette.primary)
            excludeAiSwitchLabel.setTextColor(palette.textAccent)
        } else {
            excludeAiCheck.setImageResource(R.drawable.ic_check_circle_black_24dp)
            excludeAiCheck.imageTintList = ColorStateList.valueOf(palette.alpha20)
            excludeAiSwitchLabel.setTextColor(ctx.color(R.color.v3_text_1))
        }
    }

    private fun tryAddInputTag() {
        val raw = tagInput.text?.toString().orEmpty()
        if (raw.isBlank()) return
        addTag(raw, clearInput = true)
    }

    private fun addTag(raw: String, clearInput: Boolean) {
        val ctx = context ?: return
        errorLabel.isVisible = false
        if (selectedTags.size >= CorpusChannelStore.MAX_TAGS_PER_CHANNEL) {
            trackValidationError(Analytics.CorpusChannelValidationError.LIMIT)
            showError(ctx.getString(R.string.corpus_channel_editor_error_limit, CorpusChannelStore.MAX_TAGS_PER_CHANNEL))
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val validation = FirstPartyApiSupport.validateQueryOffMain(raw, FirstPartyApiSupport.CORPUS_MAX_SELECTOR_CHARS)
            val validTag = when (validation) {
                is FirstPartyQueryValidation.Valid -> validation.query
                FirstPartyQueryValidation.Empty,
                is FirstPartyQueryValidation.TooLong,
                FirstPartyQueryValidation.InvalidCharacters,
                -> {
                    trackValidationError(Analytics.CorpusChannelValidationError.INVALID)
                    showError(ctx.getString(R.string.corpus_channel_editor_error_invalid_tag))
                    return@launch
                }
                is FirstPartyQueryValidation.Withheld -> {
                    trackValidationError(Analytics.CorpusChannelValidationError.WITHHELD)
                    showError(ctx.getString(R.string.corpus_channel_editor_error_withheld))
                    return@launch
                }
            }
            if (validTag in selectedTags) {
                trackValidationError(Analytics.CorpusChannelValidationError.DUPLICATE)
                showError(ctx.getString(R.string.corpus_channel_editor_error_duplicate))
                return@launch
            }
            val muted = withContext(Dispatchers.IO) {
                val list = runCatching { IllustNovelFilter.getMutedTags() }.getOrElse { emptyList() }
                IllustNovelFilter.isTagNameMuted(validTag, list)
            }
            if (muted) {
                trackValidationError(Analytics.CorpusChannelValidationError.MUTED)
                showError(ctx.getString(R.string.corpus_channel_editor_error_muted))
                return@launch
            }
            if (!isAdded || view == null) return@launch
            // 挂起期间可能并发重入，落地前二次校验重复与上限
            if (validTag in selectedTags) {
                trackValidationError(Analytics.CorpusChannelValidationError.DUPLICATE)
                showError(ctx.getString(R.string.corpus_channel_editor_error_duplicate))
                return@launch
            }
            if (selectedTags.size >= CorpusChannelStore.MAX_TAGS_PER_CHANNEL) {
                trackValidationError(Analytics.CorpusChannelValidationError.LIMIT)
                showError(ctx.getString(R.string.corpus_channel_editor_error_limit, CorpusChannelStore.MAX_TAGS_PER_CHANNEL))
                return@launch
            }
            selectedTags.add(validTag)
            if (clearInput) tagInput.text?.clear()
            val palette = V3Palette.from(ctx)
            renderSelectedTags(palette, ctx.color(R.color.v3_bg))
            renderSuggestions(palette, ctx.color(R.color.v3_bg))
        }
    }

    private fun showError(message: String) {
        errorLabel.text = message
        errorLabel.isVisible = true
    }

    private fun trackValidationError(error: Analytics.CorpusChannelValidationError) {
        analytics.corpusChannel(
            action = Analytics.CorpusChannelAction.EDITOR_VALIDATION_FAIL,
            currentTier = entitlements.currentCorpusUserTier(),
            entry = entrySource,
            validationError = error,
        )
    }

    private fun renderSelectedTags(palette: V3Palette, pageBg: Int) {
        val ctx = context ?: return
        countBadge.text = ctx.getString(
            R.string.corpus_channel_editor_tags_count,
            selectedTags.size,
            CorpusChannelStore.MAX_TAGS_PER_CHANNEL,
        )
        selectedFlow.removeAllViews()
        selectedTags.forEachIndexed { idx, tag ->
            val colors = artlistTagChipColors(palette, pageBg, idx, selected = false)
            val chip = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ctx.dp(11), ctx.dp(6), ctx.dp(8), ctx.dp(6))
                background = ctx.ripple(
                    shape(ctx.dpF(999f), colors.fill, colors.stroke, ctx.hairlinePx()),
                    shape(ctx.dpF(999f), Color.WHITE),
                )
                isClickable = true
                isFocusable = true
                pressScale(0.95f)
                setOnClickListener { v ->
                    WitHaptics.tick(v)
                    selectedTags.remove(tag)
                    errorLabel.isVisible = false
                    renderSelectedTags(palette, pageBg)
                    renderSuggestions(palette, pageBg)
                }
                addView(
                    ctx.label("#$tag", 12.5f, 600, colors.textColor).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(-2, -2),
                )
                addView(
                    ImageView(ctx).apply {
                        setImageResource(R.drawable.ic_close_black_24dp)
                        imageTintList = ColorStateList.valueOf(colors.hashColor)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(ctx.dp(14), ctx.dp(14)).apply { marginStart = ctx.dp(4) },
                )
            }
            selectedFlow.addView(
                chip,
                FlexboxLayout.LayoutParams(-2, -2).apply {
                    marginEnd = ctx.dp(8)
                    bottomMargin = ctx.dp(8)
                },
            )
        }
    }

    private fun loadSuggestions() {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        val passed = arguments?.getStringArrayList(ARG_SUGGESTED_TAGS).orEmpty()
        viewLifecycleOwner.lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val dao = AppDatabase.getAppDatabase(appCtx).searchDao()
                val muted = runCatching { IllustNovelFilter.getMutedTags() }.getOrElse { emptyList() }
                val pinned = CorpusTopicSupport.extractTopicTagsFromPinned(dao.getAllPinned(), muted)
                val history = CorpusTopicSupport.extractTopicTagsFromHistory(dao.getRecentUnpinned(24), muted)
                CorpusChannelStore.sanitizeTags(passed + pinned + history, muted, checkRisk = true)
            }
            if (!isAdded) return@launch
            suggestionTags.clear()
            suggestionTags.addAll(loaded.take(16))
            val palette = V3Palette.from(ctx)
            renderSuggestions(palette, ctx.color(R.color.v3_bg))
        }
    }

    private fun renderSuggestions(palette: V3Palette, pageBg: Int) {
        val ctx = context ?: return
        val remaining = suggestionTags.filterNot { it in selectedTags }
        suggestionSection.isVisible = remaining.isNotEmpty()
        suggestionFlow.removeAllViews()
        remaining.forEach { tag ->
            val chip = ctx.label("+ $tag", 12.5f, 500, ctx.color(R.color.v3_text_1)).apply {
                setPadding(ctx.dp(12), ctx.dp(7), ctx.dp(12), ctx.dp(7))
                background = ctx.ripple(
                    shape(ctx.dpF(999f), palette.alpha08, palette.cardHairline, ctx.hairlinePx()),
                    shape(ctx.dpF(999f), Color.WHITE),
                )
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                isClickable = true
                isFocusable = true
                pressScale(0.95f)
                setOnClickListener { v ->
                    WitHaptics.tick(v)
                    analytics.corpusChannel(
                        action = Analytics.CorpusChannelAction.EDITOR_PICK_SUGGESTION,
                        currentTier = entitlements.currentCorpusUserTier(),
                        entry = entrySource,
                    )
                    addTag(tag, clearInput = false)
                }
            }
            suggestionFlow.addView(
                chip,
                FlexboxLayout.LayoutParams(-2, -2).apply {
                    marginEnd = ctx.dp(8)
                    bottomMargin = ctx.dp(8)
                },
            )
        }
    }

    private fun saveChannel() {
        val ctx = context ?: return
        if (isSaving) return
        isSaving = true
        val pendingInput = tagInput.text?.toString()?.trim().orEmpty()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val candidateTags = ArrayList(selectedTags)
                if (pendingInput.isNotEmpty()) {
                    val validated = FirstPartyApiSupport.validateQueryOffMain(
                        pendingInput,
                        FirstPartyApiSupport.CORPUS_MAX_SELECTOR_CHARS,
                    )
                    if (validated is FirstPartyQueryValidation.Valid &&
                        validated.query !in candidateTags &&
                        candidateTags.size < CorpusChannelStore.MAX_TAGS_PER_CHANNEL
                    ) {
                        candidateTags.add(validated.query)
                    }
                }
                if (candidateTags.isEmpty()) {
                    trackValidationError(Analytics.CorpusChannelValidationError.EMPTY_TAGS)
                    showError(ctx.getString(R.string.corpus_channel_editor_error_empty_tags))
                    return@launch
                }
                val rawName = nameInput.text?.toString().orEmpty()
                val isCreate = editChannelId == null
                val saved = if (isCreate) {
                    channelStore.createChannel(rawName, candidateTags, excludeAi = excludeAi)
                } else {
                    channelStore.updateChannel(editChannelId!!, rawName, candidateTags, excludeAi = excludeAi)
                }
                if (saved == null) {
                    trackValidationError(Analytics.CorpusChannelValidationError.EMPTY_TAGS)
                    showError(ctx.getString(R.string.corpus_channel_editor_error_empty_tags))
                    return@launch
                }
                analytics.corpusChannel(
                    action = if (isCreate) Analytics.CorpusChannelAction.CREATE else Analytics.CorpusChannelAction.UPDATE,
                    currentTier = entitlements.currentCorpusUserTier(),
                    entry = entrySource,
                    method = if (saved.excludeAi) {
                        Analytics.CorpusChannelMethod.EXCLUDE_AI
                    } else {
                        Analytics.CorpusChannelMethod.INCLUDE_AI
                    },
                    itemCount = saved.tags.size,
                )
                Common.showToast(ctx.getString(R.string.corpus_channel_saved_toast, saved.name))
                dismissAllowingStateLoss()
            } finally {
                isSaving = false
            }
        }
    }

    companion object {
        private const val TAG = "CorpusChannelEditorSheet"
        private const val ARG_CHANNEL_ID = "ch_id"
        private const val ARG_INITIAL_NAME = "ch_name"
        private const val ARG_INITIAL_TAGS = "ch_tags"
        private const val ARG_EXCLUDE_AI = "ch_no_ai"
        private const val ARG_SUGGESTED_TAGS = "ch_suggested"
        private const val ARG_ENTRY = "ch_entry"
        private const val STATE_TAGS = "state_tags"
        private const val STATE_EXCLUDE_AI = "state_no_ai"
        private const val STATE_NAME = "state_name"
        private const val STATE_TAG_INPUT = "state_tag_input"

        fun showCreate(
            fm: FragmentManager,
            initialTags: List<String> = emptyList(),
            initialName: String? = null,
            suggestedTags: List<String> = emptyList(),
            entry: Analytics.CorpusChannelEntry? = null,
        ) {
            if (fm.isStateSaved || fm.findFragmentByTag(TAG) != null) return
            CorpusChannelEditorSheet().apply {
                arguments = bundleOf(
                    ARG_INITIAL_NAME to initialName,
                    ARG_INITIAL_TAGS to ArrayList(initialTags),
                    ARG_SUGGESTED_TAGS to ArrayList(suggestedTags),
                    ARG_ENTRY to entry?.name,
                )
            }.show(fm, TAG)
        }

        fun showEdit(
            fm: FragmentManager,
            channel: CorpusChannel,
            suggestedTags: List<String> = emptyList(),
            entry: Analytics.CorpusChannelEntry? = null,
        ) {
            if (fm.isStateSaved || fm.findFragmentByTag(TAG) != null) return
            CorpusChannelEditorSheet().apply {
                arguments = bundleOf(
                    ARG_CHANNEL_ID to channel.id,
                    ARG_INITIAL_NAME to channel.name,
                    ARG_INITIAL_TAGS to ArrayList(channel.tags),
                    ARG_EXCLUDE_AI to channel.excludeAi,
                    ARG_SUGGESTED_TAGS to ArrayList(suggestedTags),
                    ARG_ENTRY to entry?.name,
                )
            }.show(fm, TAG)
        }
    }
}

/**
 * Reusable quick-picker: adds [tag] to an existing local channel or creates a new channel seeded with [tag].
 */
internal fun Fragment.showAddTagToChannelDialog(
    channelStore: CorpusChannelStore,
    tag: String,
    suggestedTags: List<String> = emptyList(),
    analytics: Analytics? = null,
    entitlements: PlanEntitlements? = null,
    entry: Analytics.CorpusChannelEntry? = null,
) {
    val ctx = context ?: return
    viewLifecycleOwner.lifecycleScope.launch {
        val validated = FirstPartyApiSupport.validateQueryOffMain(
            tag,
            FirstPartyApiSupport.CORPUS_MAX_SELECTOR_CHARS,
        )
        val cleanTag = (validated as? FirstPartyQueryValidation.Valid)?.query ?: return@launch
        val channels = channelStore.ensureLoaded()
        if (!isAdded) return@launch
        if (channels.isEmpty()) {
            CorpusChannelEditorSheet.showCreate(
                fm = parentFragmentManager,
                initialTags = listOf(cleanTag),
                initialName = cleanTag,
                suggestedTags = suggestedTags,
                entry = entry,
            )
            return@launch
        }
        val labels = ArrayList<String>(channels.size + 1)
        val actions = ArrayList<() -> Unit>(channels.size + 1)
        channels.forEach { ch ->
            labels.add("${ch.name}  (${ch.tags.size}/${CorpusChannelStore.MAX_TAGS_PER_CHANNEL})")
            actions.add {
                viewLifecycleOwner.lifecycleScope.launch {
                    val updated = channelStore.addTagToChannel(ch.id, cleanTag)
                    if (updated != null) {
                        if (analytics != null && entitlements != null && updated.tags.size > ch.tags.size) {
                            analytics.corpusChannel(
                                action = Analytics.CorpusChannelAction.ADD_TAG,
                                currentTier = entitlements.currentCorpusUserTier(),
                                entry = entry,
                                itemCount = updated.tags.size,
                            )
                        }
                        Common.showToast(ctx.getString(R.string.corpus_channel_added_tag_toast, updated.name))
                    }
                }
            }
        }
        labels.add(ctx.getString(R.string.corpus_channel_pick_create_new))
        actions.add {
            CorpusChannelEditorSheet.showCreate(
                fm = parentFragmentManager,
                initialTags = listOf(cleanTag),
                initialName = cleanTag,
                suggestedTags = suggestedTags,
                entry = entry,
            )
        }
        WitDialog.MenuDialogBuilder(ctx)
            .setTitle(ctx.getString(R.string.corpus_channel_pick_title))
            .addItems(labels.toTypedArray()) { dialog, which ->
                dialog.dismiss()
                actions.getOrNull(which)?.invoke()
            }
            .show()
    }
}
