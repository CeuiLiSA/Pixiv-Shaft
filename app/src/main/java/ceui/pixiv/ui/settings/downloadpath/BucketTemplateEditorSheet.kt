package ceui.pixiv.ui.settings.downloadpath

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.DrawableRes
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.graphics.ColorUtils
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.isEmpty
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.FragmentManager
import ceui.lisa.R
import ceui.pixiv.download.DownloadsRegistry
import ceui.pixiv.download.model.Bucket
import ceui.pixiv.download.template.DefaultTemplates
import ceui.pixiv.download.template.PageNumbering
import ceui.pixiv.download.template.TemplateSamples
import ceui.pixiv.download.template.TemplateValidator
import ceui.pixiv.ui.library.LibraryFilterViews
import ceui.pixiv.ui.search.v3.V3BottomSheetBase
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.IconButton
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.iconTile
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.noticeCard
import ceui.pixiv.witstudio.theme.pillButton
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.rowShape
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.google.android.flexbox.FlexWrap
import com.google.android.flexbox.FlexboxLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.materialswitch.MaterialSwitch
import com.hjq.toast.Toaster

/**
 * 单类型路径与文件名编辑工作台（双模式 BottomSheet）：
 * - **可视化积木模式**：面向普通用户，用中文积木开关目录层级、拼装文件名顺序、切换连接符；
 * - **高级模板模式**：面向进阶用户，带实时语法着色输入框 + 紧贴输入框下方的一键插入变量/条件条 + 可折叠语法速查；
 * - 顶部提供多场景实时目录树预览（插画可切换 多图 R18 / 单图全年龄 / AI；小说可切换 系列 / 单篇）与人话校验提示。
 */
internal class BucketTemplateEditorSheet : V3BottomSheetBase() {

    private enum class EditorMode { VISUAL, ADVANCED }

    override val maxHeightFraction: Float = 0.92f

    private lateinit var bucket: Bucket
    private lateinit var initialTemplate: String
    private lateinit var storageLabel: String
    private lateinit var policyLabel: String
    private lateinit var cachedNumbering: PageNumbering

    private var draftTemplate: String = ""
    private var mode: EditorMode = EditorMode.VISUAL
    private var visualSpec: VisualTemplateSpec? = null
    private var visualDetachedFromDraft: Boolean = false
    private var selectedBlockIndex: Int = -1
    private var activeScenario: TemplateSamples.PreviewScenario = TemplateSamples.PreviewScenario.DEFAULT
    private var showConditionsTab: Boolean = false
    private var referenceExpanded: Boolean = false

    private var isUpdatingEditText = false
    private var isApplyingHighlight = false

    // View handles
    private lateinit var previewTree: PathTreePreviewView
    private lateinit var copyPreviewBtn: TextView
    private lateinit var validationContainer: LinearLayout
    private val scenarioButtons = mutableListOf<Pair<TemplateSamples.PreviewScenario, TextView>>()
    private lateinit var modeGroup: LibraryFilterViews.ChoiceGroup
    private lateinit var visualPane: LinearLayout
    private lateinit var advancedPane: LinearLayout
    private lateinit var visualCustomNotice: View
    private lateinit var templateEdit: EditText
    private lateinit var templateBox: FrameLayout
    private lateinit var saveBtn: TextView
    private lateinit var resetBtn: TextView

    // Visual pane dynamic containers
    private lateinit var rootChipFlow: FlexboxLayout
    private lateinit var activeBlocksFlow: FlexboxLayout
    private lateinit var blockOrderBar: LinearLayout
    private lateinit var availableBlocksFlow: FlexboxLayout
    private var authorGroup: LibraryFilterViews.ChoiceGroup? = null
    private var r18Group: LibraryFilterViews.ChoiceGroup? = null
    private var aiGroup: LibraryFilterViews.ChoiceGroup? = null
    private var dateGroup: LibraryFilterViews.ChoiceGroup? = null
    private var multiPageSwitch: MaterialSwitch? = null
    private var seriesSwitch: MaterialSwitch? = null
    private var separatorGroup: LibraryFilterViews.ChoiceGroup? = null
    private var isBindingVisualControls = false

    // Advanced pane dynamic containers
    private lateinit var insertChipsFlow: FlexboxLayout
    private lateinit var referenceBody: LinearLayout
    private lateinit var referenceChevron: ImageView

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            attemptClose()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val args = requireArguments()
        bucket = Bucket.valueOf(args.getString(ARG_BUCKET) ?: Bucket.Illust.name)
        initialTemplate = args.getString(ARG_TEMPLATE) ?: DefaultTemplates.SOURCES.getValue(bucket)
        storageLabel = args.getString(ARG_STORAGE_LABEL).orEmpty()
        policyLabel = args.getString(ARG_POLICY_LABEL).orEmpty()
        // Sheet 展示期间主页页码规则不可改，在创建时缓存一次，避免打字热路径重复读 MMKV 与 Gson 反序列化。
        cachedNumbering = DownloadsRegistry.store.loadOrFallback().pageNumbering

        if (savedInstanceState != null) {
            draftTemplate = savedInstanceState.getString(STATE_DRAFT) ?: initialTemplate
            mode = savedInstanceState.getString(STATE_MODE)
                ?.let { runCatching { EditorMode.valueOf(it) }.getOrNull() }
                ?: EditorMode.VISUAL
            activeScenario = savedInstanceState.getString(STATE_SCENARIO)
                ?.let { runCatching { TemplateSamples.PreviewScenario.valueOf(it) }.getOrNull() }
                ?: TemplateSamples.PreviewScenario.DEFAULT
            showConditionsTab = savedInstanceState.getBoolean(STATE_COND_TAB, false)
            referenceExpanded = savedInstanceState.getBoolean(STATE_REF_EXPANDED, false)
        } else {
            draftTemplate = initialTemplate
            val parsed = VisualTemplateBuilder.tryParse(draftTemplate, bucket)
            mode = if (parsed != null) EditorMode.VISUAL else EditorMode.ADVANCED
        }
        syncVisualSpecFromDraft()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_DRAFT, draftTemplate)
        outState.putString(STATE_MODE, mode.name)
        outState.putString(STATE_SCENARIO, activeScenario.name)
        outState.putBoolean(STATE_COND_TAB, showConditionsTab)
        outState.putBoolean(STATE_REF_EXPANDED, referenceExpanded)
    }

    override fun onDestroyView() {
        scenarioButtons.clear()
        super.onDestroyView()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // 在仅执行一次的 onViewCreated 注册返回回调，避免前后台切换多次走 onStart() 重复挂载。
        (dialog as? BottomSheetDialog)?.onBackPressedDispatcher?.addCallback(viewLifecycleOwner, backCallback)
        refreshDirtyProtection()
    }

    override fun onStart() {
        super.onStart()
        val bsDialog = dialog as? BottomSheetDialog ?: return
        val sheet = bsDialog.findViewById<View>(
            com.google.android.material.R.id.design_bottom_sheet,
        )
        if (sheet != null) {
            BottomSheetBehavior.from(sheet).maxWidth = requireContext().dp(MAX_SHEET_WIDTH_DP)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val v3 = V3Palette.from(ctx)
        val parts = LibraryFilterViews(ctx)

        val root = ConstraintLayout(ctx).apply {
            layoutParams = ViewGroup.LayoutParams(-1, -2)
            background = GradientDrawable().apply {
                val r = ctx.dpF(28f)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(ctx.color(R.color.v3_bg))
            }
            clipToOutline = true
        }

        val handleId = View.generateViewId()
        val headerId = View.generateViewId()
        val topDividerId = View.generateViewId()
        val bottomDividerId = View.generateViewId()
        val footerId = View.generateViewId()

        // 1. 顶部拖拽条
        root.addView(
            View(ctx).apply {
                id = handleId
                background = shape(ctx.dpF(2f), v3.cardHairline)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            ConstraintLayout.LayoutParams(ctx.dp(36), ctx.dp(4)).apply {
                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                topMargin = ctx.dp(10)
            },
        )

        // 2. 标题栏
        val header = LinearLayout(ctx).apply {
            id = headerId
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(ctx.dp(20), ctx.dp(4), ctx.dp(10), ctx.dp(12))
            addView(
                ctx.iconTile(bucketIconRes(bucket), size = 40),
                LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)),
            )
            addView(
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(
                        ctx.label(
                            getString(DownloadPathCatalog.bucketTitleRes(bucket)),
                            19f,
                            700,
                            ctx.color(R.color.v3_text_1),
                        ).apply { ViewCompat.setAccessibilityHeading(this, true) },
                    )
                    val metaSummary = listOf(storageLabel, policyLabel).filter { it.isNotBlank() }.joinToString(" · ")
                    if (metaSummary.isNotEmpty()) {
                        addView(
                            ctx.label(metaSummary, 12f, 500, ctx.color(R.color.v3_text_2)),
                            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) },
                        )
                    }
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    marginStart = ctx.dp(12)
                    marginEnd = ctx.dp(6)
                },
            )
            addView(
                IconButton(
                    context = ctx,
                    drawable = R.drawable.ic_close_black_24dp,
                    description = getString(R.string.rank_gate_sheet_close),
                    tint = ctx.color(R.color.v3_text_2),
                ).apply { setOnClickListener { attemptClose() } },
                LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)),
            )
        }
        root.addView(
            header,
            ConstraintLayout.LayoutParams(0, -2).apply {
                topToBottom = handleId
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                topMargin = ctx.dp(4)
            },
        )

        root.addView(
            View(ctx).apply {
                id = topDividerId
                setBackgroundResource(R.drawable.hairline_divider)
            },
            ConstraintLayout.LayoutParams(0, 1).apply {
                topToBottom = headerId
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            },
        )

        // 3. 底部固定操作栏
        root.addView(
            View(ctx).apply {
                id = bottomDividerId
                setBackgroundResource(R.drawable.hairline_divider)
            },
            ConstraintLayout.LayoutParams(0, 1).apply {
                bottomToTop = footerId
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            },
        )

        val footer = LinearLayout(ctx).apply {
            id = footerId
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(20), ctx.dp(12), ctx.dp(20), ctx.dp(14))

            resetBtn = ctx.pillButton(getString(R.string.download_path_btn_reset), primary = false) {
                WitHaptics.selection(resetBtn)
                val defaultSrc = DefaultTemplates.SOURCES.getValue(bucket)
                applyDraftFromExternal(defaultSrc)
            }
            saveBtn = ctx.pillButton(getString(R.string.dp_editor_save), primary = true) {
                saveAndClose()
            }
            addView(resetBtn, LinearLayout.LayoutParams(-2, -2))
            addView(
                saveBtn,
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.dp(10) },
            )
        }
        root.addView(
            footer,
            ConstraintLayout.LayoutParams(0, -2).apply {
                bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            },
        )

        // 4. 中间可滚动工作区
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(14), ctx.dp(20), ctx.dp(20))
        }

        // 4a. 实时目录树预览卡
        body.addView(buildPreviewCard(ctx, v3, parts), matchWidth())

        // 4b. 模式切换（可视化积木 | 高级模板）
        modeGroup = parts.connectedGroup(
            listOf(
                getString(R.string.dp_mode_visual),
                getString(R.string.dp_mode_advanced),
            ),
        ) { idx ->
            val target = if (idx == 0) EditorMode.VISUAL else EditorMode.ADVANCED
            if (target != mode) {
                mode = target
                if (mode == EditorMode.VISUAL) {
                    syncVisualSpecFromDraft()
                    renderVisualPaneState(ctx, v3)
                } else {
                    syncEditTextFromDraft()
                }
                updateModeVisibility()
            }
        }
        body.addView(modeGroup.view, matchWidth(top = 14))

        // 4c. 可视化积木面板
        visualPane = buildVisualPane(ctx, v3, parts)
        body.addView(visualPane, matchWidth(top = 16))

        // 4d. 高级模板面板
        advancedPane = buildAdvancedPane(ctx, v3, parts)
        body.addView(advancedPane, matchWidth(top = 16))

        val scroll = NestedScrollView(ctx).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = false
            addView(body, ViewGroup.LayoutParams(-1, -2))
        }
        root.addView(
            scroll,
            ConstraintLayout.LayoutParams(0, ConstraintLayout.LayoutParams.WRAP_CONTENT).apply {
                constrainedHeight = true
                topToBottom = topDividerId
                bottomToTop = bottomDividerId
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            },
        )

        // 初始同步
        modeGroup.select(if (mode == EditorMode.VISUAL) 0 else 1)
        renderVisualPaneState(ctx, v3)
        syncEditTextFromDraft()
        updateModeVisibility()
        refreshPreviewAndValidation()

        return root
    }

    // ─────────────────────────── 实时预览卡 ───────────────────────────

    private fun buildPreviewCard(
        ctx: Context,
        v3: V3Palette,
        parts: LibraryFilterViews,
    ): LinearLayout {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ctx.card(22)
            setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))
        }

        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                ctx.label(getString(R.string.download_path_label_preview), 12f, 700, v3.textAccent).apply {
                    letterSpacing = 0.04f
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            copyPreviewBtn = ctx.label(getString(R.string.dp_copy_preview), 12f, 600, v3.textAccent).apply {
                gravity = Gravity.CENTER
                minHeight = ctx.dp(48)
                val insetY = ctx.dp(9)
                background = android.graphics.drawable.InsetDrawable(
                    ctx.ripple(shape(ctx.dpF(999f), v3.alpha15), shape(ctx.dpF(999f), Color.WHITE)),
                    0,
                    insetY,
                    0,
                    insetY,
                )
                setPadding(ctx.dp(10), ctx.dp(4) + insetY, ctx.dp(10), ctx.dp(4) + insetY)
                isClickable = true
                isFocusable = true
                pressScale()
                setOnClickListener {
                    copyRenderedPreview(it)
                }
            }
            addView(copyPreviewBtn, LinearLayout.LayoutParams(-2, -2))
        }
        card.addView(headerRow, matchWidth())

        previewTree = PathTreePreviewView(ctx)
        val treeBoxBg = ColorUtils.compositeColors(ctx.color(R.color.v3_surface_2), v3.cardFill)
        val treeBox = FrameLayout(ctx).apply {
            background = shape(ctx.dpF(14f), treeBoxBg)
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
            isLongClickable = true
            setOnLongClickListener {
                it.isHapticFeedbackEnabled = WitHaptics.isChannelEnabled(WitHaptics.Channel.CONTROLS)
                copyRenderedPreview(previewTree)
                true
            }
            addView(previewTree, FrameLayout.LayoutParams(-1, -2))
        }
        card.addView(treeBox, matchWidth(top = 4))

        val scenarios = TemplateSamples.scenariosFor(bucket)
        scenarioButtons.clear()
        if (scenarios.size > 1) {
            val strip = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            scenarios.forEachIndexed { idx, scenario ->
                val chip = ctx.label(scenarioLabel(scenario), 12f, 500, ctx.color(R.color.v3_text_2)).apply {
                    gravity = Gravity.CENTER
                    isSingleLine = true
                    minHeight = ctx.dp(48)
                    isClickable = true
                    isFocusable = true
                    pressScale()
                    setOnClickListener {
                        if (activeScenario != scenario) {
                            WitHaptics.selection(it)
                            activeScenario = scenario
                            updateScenarioButtons(ctx, v3)
                            refreshPreviewAndValidation()
                        }
                    }
                }
                scenarioButtons += scenario to chip
                strip.addView(
                    chip,
                    LinearLayout.LayoutParams(-2, -2).apply { if (idx > 0) marginStart = ctx.dp(8) },
                )
            }
            updateScenarioButtons(ctx, v3)
            card.addView(
                HorizontalScrollView(ctx).apply {
                    isHorizontalScrollBarEnabled = false
                    overScrollMode = View.OVER_SCROLL_NEVER
                    addView(strip)
                },
                matchWidth(top = 6),
            )
        }

        validationContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            isVisible = false
        }
        card.addView(validationContainer, matchWidth(top = 8))

        return card
    }

    // ─────────────────────────── 可视化积木面板 ───────────────────────────

    private fun buildVisualPane(
        ctx: Context,
        v3: V3Palette,
        parts: LibraryFilterViews,
    ): LinearLayout {
        val pane = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        visualCustomNotice = ctx.noticeCard(
            R.drawable.ic_v3_info_outline_24,
            getString(R.string.dp_visual_detached_notice),
        ).apply { isVisible = false }
        pane.addView(visualCustomNotice, matchWidth(bottom = 12))

        // 快捷模板条（每个桶最常用的现成组合，一键直达）
        val quickTemplates = DownloadPathCatalog.quickTemplatesFor(bucket)
        if (quickTemplates.isNotEmpty()) {
            pane.addView(sectionTitle(ctx, getString(R.string.dp_section_quick_presets)), matchWidth())
            pane.addView(buildQuickTemplateStrip(ctx, v3, quickTemplates), matchWidth(top = 8, bottom = 18))
        }

        // 1. 根目录名称
        pane.addView(sectionTitle(ctx, getString(R.string.dp_section_root_folder)), matchWidth())
        rootChipFlow = FlexboxLayout(ctx).apply { flexWrap = FlexWrap.WRAP }
        pane.addView(rootChipFlow, matchWidth(top = 8, bottom = 18))

        // 2. 文件夹分类
        val folderCard = buildFolderControls(ctx, parts)
        if (folderCard != null) {
            pane.addView(sectionTitle(ctx, getString(R.string.dp_section_folder_rules)), matchWidth())
            pane.addView(folderCard, matchWidth(top = 8, bottom = 18))
        }

        // 3. 文件名组成积木
        pane.addView(sectionTitle(ctx, getString(R.string.dp_section_filename_blocks)), matchWidth())
        pane.addView(
            ctx.label(getString(R.string.dp_section_filename_blocks_hint), 12f, 400, ctx.color(R.color.v3_text_2))
                .apply { lineHeightRatio(1.4f) },
            matchWidth(top = 3),
        )

        val blocksCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ctx.card(22)
            setPadding(ctx.dp(14), ctx.dp(14), ctx.dp(14), ctx.dp(14))
        }
        activeBlocksFlow = FlexboxLayout(ctx).apply { flexWrap = FlexWrap.WRAP }
        blocksCard.addView(activeBlocksFlow, matchWidth())

        blockOrderBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isVisible = false
        }
        blocksCard.addView(blockOrderBar, matchWidth(top = 10))

        blocksCard.addView(
            View(ctx).apply { setBackgroundResource(R.drawable.hairline_divider) },
            LinearLayout.LayoutParams(-1, 1).apply {
                topMargin = ctx.dp(12)
                bottomMargin = ctx.dp(10)
            },
        )
        blocksCard.addView(
            ctx.label(getString(R.string.dp_add_more_blocks), 12f, 600, ctx.color(R.color.v3_text_2)),
            matchWidth(),
        )
        availableBlocksFlow = FlexboxLayout(ctx).apply { flexWrap = FlexWrap.WRAP }
        blocksCard.addView(availableBlocksFlow, matchWidth(top = 6))

        pane.addView(blocksCard, matchWidth(top = 8, bottom = 18))

        // 4. 连接符号
        pane.addView(sectionTitle(ctx, getString(R.string.dp_section_separator)), matchWidth())
        separatorGroup = parts.connectedGroup(
            listOf(
                getString(R.string.dp_sep_space),
                getString(R.string.dp_sep_underscore),
                getString(R.string.dp_sep_hyphen),
            ),
        ) { idx ->
            if (isBindingVisualControls) return@connectedGroup
            mutateVisualSpec { it.copy(separator = NameSeparator.entries[idx]) }
        }
        pane.addView(separatorGroup!!.view, matchWidth(top = 8))

        return pane
    }

    private fun buildFolderControls(ctx: Context, parts: LibraryFilterViews): View? {
        val container = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val switchRows = mutableListOf<View>()

        val supportsAuthor = bucket in setOf(Bucket.Illust, Bucket.Ugoira, Bucket.Novel, Bucket.NovelSeries, Bucket.Caption)
        val supportsR18 = bucket in setOf(Bucket.Illust, Bucket.Ugoira, Bucket.Novel, Bucket.NovelSeries)
        val supportsAi = bucket in setOf(Bucket.Illust, Bucket.Ugoira)
        val supportsMultiPage = bucket == Bucket.Illust
        val supportsSeries = bucket == Bucket.Novel || bucket == Bucket.NovelSeries

        if (supportsMultiPage) {
            val (row, sw) = buildSwitchSegment(
                ctx = ctx,
                parts = parts,
                title = getString(R.string.dp_folder_multipage),
                hint = getString(R.string.dp_folder_multipage_hint),
            ) { checked ->
                if (!isBindingVisualControls) mutateVisualSpec { it.copy(multiPageFolder = checked) }
            }
            multiPageSwitch = sw
            switchRows += row
        }

        if (supportsSeries) {
            val (row, sw) = buildSwitchSegment(
                ctx = ctx,
                parts = parts,
                title = getString(R.string.dp_folder_series),
                hint = getString(R.string.dp_folder_series_hint),
            ) { checked ->
                if (!isBindingVisualControls) mutateVisualSpec { it.copy(seriesFolder = checked) }
            }
            seriesSwitch = sw
            switchRows += row
        }

        if (switchRows.isNotEmpty()) {
            val swBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            switchRows.forEachIndexed { index, row ->
                row.background = ctx.rowShape(index, switchRows.size)
                swBox.addView(
                    row,
                    LinearLayout.LayoutParams(-1, -2).apply { if (index > 0) topMargin = ctx.dp(2) },
                )
            }
            container.addView(swBox, matchWidth())
        }

        // 连通按钮组直接铺在 Sheet 的 v3_bg 底上（遵循 V3 规范，避免套进 cardFill 行里产生空洞感）。
        fun addGroupRow(title: String, control: View) {
            val topGap = if (container.isEmpty()) 0 else 14
            container.addView(
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(ctx.label(title, 13.5f, 600, ctx.color(R.color.v3_text_1)), matchWidth())
                    addView(control, matchWidth(top = 6))
                },
                matchWidth(top = topGap),
            )
        }

        if (supportsAuthor) {
            val group = parts.connectedGroup(
                listOf(
                    getString(R.string.dp_opt_none),
                    getString(R.string.dp_author_with_id),
                    getString(R.string.dp_author_name_only),
                ),
            ) { idx ->
                if (!isBindingVisualControls) mutateVisualSpec { it.copy(authorFolder = AuthorFolderMode.entries[idx]) }
            }
            authorGroup = group
            addGroupRow(getString(R.string.dp_folder_author), group.view)
        }

        if (supportsR18) {
            val group = parts.connectedGroup(
                listOf(
                    getString(R.string.dp_opt_none),
                    getString(R.string.dp_r18_only),
                    getString(R.string.dp_r18_and_sfw),
                ),
            ) { idx ->
                if (!isBindingVisualControls) mutateVisualSpec { it.copy(r18Folder = R18FolderMode.entries[idx]) }
            }
            r18Group = group
            addGroupRow(getString(R.string.dp_folder_r18), group.view)
        }

        if (supportsAi) {
            val group = parts.connectedGroup(
                listOf(
                    getString(R.string.dp_opt_none),
                    getString(R.string.dp_ai_only),
                    getString(R.string.dp_ai_and_human),
                ),
            ) { idx ->
                if (!isBindingVisualControls) mutateVisualSpec { it.copy(aiFolder = AiFolderMode.entries[idx]) }
            }
            aiGroup = group
            addGroupRow(getString(R.string.dp_folder_ai), group.view)
        }

        val dGroup = parts.connectedGroup(
            listOf(
                getString(R.string.dp_opt_none),
                getString(R.string.dp_date_ym),
                getString(R.string.dp_date_y_ym),
            ),
        ) { idx ->
            if (!isBindingVisualControls) mutateVisualSpec { it.copy(dateFolder = DateFolderMode.entries[idx]) }
        }
        dateGroup = dGroup
        addGroupRow(getString(R.string.dp_folder_date), dGroup.view)

        return container.takeIf { it.isNotEmpty() }
    }

    private fun buildSwitchSegment(
        ctx: Context,
        parts: LibraryFilterViews,
        title: String,
        hint: String,
        onToggle: (Boolean) -> Unit,
    ): Pair<View, MaterialSwitch> {
        val (row, sw) = parts.switchRow(title) { target ->
            onToggle(target)
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(4), ctx.dp(16), ctx.dp(12))
            addView(row, matchWidth())
            addView(
                ctx.label(hint, 12f, 400, ctx.color(R.color.v3_text_2)).apply {
                    lineHeightRatio(1.4f)
                    setPaddingRelative(0, 0, ctx.dp(60), 0)
                },
                matchWidth(),
            )
        }
        return box to sw
    }

    private fun buildQuickTemplateStrip(
        ctx: Context,
        v3: V3Palette,
        items: List<QuickTemplateItem>,
    ): View {
        val strip = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        items.forEachIndexed { idx, item ->
            val chip = ctx.label(getString(item.labelRes), 13f, 600, v3.textAccent).apply {
                gravity = Gravity.CENTER
                minHeight = ctx.dp(48)
                setPadding(ctx.dp(14), ctx.dp(6), ctx.dp(14), ctx.dp(6))
                val visible = shape(ctx.dpF(999f), v3.alpha15, v3.alpha30, ctx.hairlinePx())
                background = android.graphics.drawable.InsetDrawable(
                    ctx.ripple(visible, shape(ctx.dpF(999f), Color.WHITE)),
                    0,
                    ctx.dp(6),
                    0,
                    ctx.dp(6),
                )
                setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(12))
                isClickable = true
                isFocusable = true
                pressScale()
                setOnClickListener {
                    WitHaptics.selection(it)
                    applyDraftFromExternal(item.template)
                }
            }
            strip.addView(
                chip,
                LinearLayout.LayoutParams(-2, -2).apply { if (idx > 0) marginStart = ctx.dp(8) },
            )
        }
        return HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(strip)
        }
    }

    private fun renderVisualPaneState(ctx: Context, v3: V3Palette) {
        val spec = visualSpec ?: VisualTemplateBuilder.defaultSpecFor(bucket).also { visualSpec = it }
        visualCustomNotice.isVisible = visualDetachedFromDraft

        isBindingVisualControls = true
        try {
            authorGroup?.select(spec.authorFolder.ordinal)
            r18Group?.select(spec.r18Folder.ordinal)
            aiGroup?.select(spec.aiFolder.ordinal)
            dateGroup?.select(spec.dateFolder.ordinal)
            multiPageSwitch?.isChecked = spec.multiPageFolder
            seriesSwitch?.isChecked = spec.seriesFolder
            separatorGroup?.select(spec.separator.ordinal)
        } finally {
            isBindingVisualControls = false
        }

        renderRootChips(ctx, v3, spec)
        renderFilenameBlocks(ctx, v3, spec)
    }

    private fun renderRootChips(ctx: Context, v3: V3Palette, spec: VisualTemplateSpec) {
        rootChipFlow.removeAllViews()
        val presets = VisualTemplateBuilder.defaultRootOptions(bucket)
        val options = linkedListOfDistinct(presets, spec.rootFolder)

        fun addChip(labelText: String, selected: Boolean, onClick: () -> Unit) {
            val fill = if (selected) {
                ColorUtils.compositeColors(v3.alpha20, ctx.color(R.color.v3_bg))
            } else {
                ColorUtils.compositeColors(ctx.color(R.color.v3_surface_3), ctx.color(R.color.v3_bg))
            }
            val stroke = if (selected) v3.alpha30 else null
            val radius = ctx.dpF(if (selected) 18f else 10f)
            val tv = ctx.label(
                labelText,
                13f,
                if (selected) 600 else 500,
                if (selected) v3.textTag else ctx.color(R.color.v3_text_1),
            ).apply {
                gravity = Gravity.CENTER
                minHeight = ctx.dp(48)
                val visible = ctx.ripple(
                    shape(radius, fill, stroke, if (stroke != null) ctx.hairlinePx() else 0),
                    shape(radius, Color.WHITE),
                )
                background = android.graphics.drawable.InsetDrawable(visible, 0, ctx.dp(6), 0, ctx.dp(6))
                setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(12))
                isClickable = true
                isFocusable = true
                isSelected = selected
                pressScale()
                setOnClickListener {
                    WitHaptics.selection(it)
                    onClick()
                }
            }
            rootChipFlow.addView(
                tv,
                FlexboxLayout.LayoutParams(-2, -2).apply {
                    marginEnd = ctx.dp(8)
                    flexShrink = 0f
                },
            )
        }

        options.forEach { folder ->
            val display = folder.ifEmpty { getString(R.string.dp_root_none) }
            addChip(display, spec.rootFolder == folder) {
                mutateVisualSpec { it.copy(rootFolder = folder) }
            }
        }
        if (options.none { it.isEmpty() }) {
            addChip(getString(R.string.dp_root_none), spec.rootFolder.isEmpty()) {
                mutateVisualSpec { it.copy(rootFolder = "") }
            }
        }
        addChip(getString(R.string.dp_root_custom), selected = false) {
            promptCustomRootFolder(spec.rootFolder)
        }
    }

    private fun promptCustomRootFolder(current: String) {
        val ctx = requireContext()
        val builder = WitDialog.EditTextDialogBuilder(ctx)
        builder.setTitle(R.string.dp_root_custom_title)
            .setPlaceholder(getString(R.string.dp_root_custom_hint))
            .setDefaultText(current)
            .setInputType(InputType.TYPE_CLASS_TEXT)
            .addAction(android.R.string.cancel) { d, _ -> d.dismiss() }
            .addAction(0, android.R.string.ok, WitDialogAction.ACTION_PROP_POSITIVE) { d, _ ->
                val entered = builder.editText.text?.toString()?.trim().orEmpty()
                    .replace('\\', '/')
                    .trim('/')
                if (entered.any { it == '{' || it == '}' || it == '[' || it == ']' }) {
                    Toaster.show(getString(R.string.dp_root_custom_invalid))
                    return@addAction
                }
                d.dismiss()
                mutateVisualSpec { it.copy(rootFolder = entered) }
            }
            .show()
        builder.editText.imeOptions = EditorInfo.IME_ACTION_DONE
        builder.editText.setSelection(builder.editText.text?.length ?: 0)
    }

    private fun renderFilenameBlocks(ctx: Context, v3: V3Palette, spec: VisualTemplateSpec) {
        activeBlocksFlow.removeAllViews()
        val blocks = spec.filenameBlocks
        if (selectedBlockIndex !in blocks.indices) {
            selectedBlockIndex = -1
        }

        blocks.forEachIndexed { index, block ->
            val focused = index == selectedBlockIndex
            val fill = if (focused) {
                v3.primary
            } else {
                ColorUtils.compositeColors(v3.alpha20, v3.cardFill)
            }
            val textColor = if (focused) v3.onPrimary else v3.textTag
            val stroke = if (focused) null else v3.alpha30
            val pill = ctx.label("${index + 1}. ${getString(block.labelRes)}", 13f, 600, textColor).apply {
                gravity = Gravity.CENTER_VERTICAL
                minHeight = ctx.dp(48)
                val visible = ctx.ripple(
                    shape(ctx.dpF(18f), fill, stroke, if (stroke != null) ctx.hairlinePx() else 0),
                    shape(ctx.dpF(18f), Color.WHITE),
                )
                background = android.graphics.drawable.InsetDrawable(visible, 0, ctx.dp(6), 0, ctx.dp(6))
                setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(12))
                isClickable = true
                isFocusable = true
                pressScale()
                setOnClickListener {
                    WitHaptics.tick(it)
                    selectedBlockIndex = if (selectedBlockIndex == index) -1 else index
                    renderFilenameBlocks(ctx, v3, visualSpec ?: spec)
                }
            }
            activeBlocksFlow.addView(
                pill,
                FlexboxLayout.LayoutParams(-2, -2).apply {
                    marginEnd = ctx.dp(6)
                    flexShrink = 0f
                },
            )
            if (index < blocks.lastIndex) {
                val sepSymbol = when (spec.separator) {
                    NameSeparator.SPACE -> "␣"
                    NameSeparator.UNDERSCORE -> "_"
                    NameSeparator.HYPHEN -> "-"
                }
                activeBlocksFlow.addView(
                    ctx.label(sepSymbol, 12f, 600, ctx.color(R.color.v3_text_2)).apply {
                        gravity = Gravity.CENTER
                        minHeight = ctx.dp(48)
                    },
                    FlexboxLayout.LayoutParams(-2, -2).apply {
                        marginEnd = ctx.dp(6)
                        flexShrink = 0f
                    },
                )
            }
        }

        // 选中某颗积木时在下方露出「左移 / 右移 / 移除」操作条
        blockOrderBar.removeAllViews()
        if (selectedBlockIndex in blocks.indices) {
            blockOrderBar.isVisible = true
            val idx = selectedBlockIndex
            val canLeft = idx > 0
            val canRight = idx < blocks.lastIndex
            val canRemove = blocks.size > 1

            blockOrderBar.addView(
                miniActionPill(ctx, v3, getString(R.string.dp_block_move_left), enabled = canLeft) {
                    val next = blocks.toMutableList()
                    val moved = next.removeAt(idx)
                    next.add(idx - 1, moved)
                    selectedBlockIndex = idx - 1
                    mutateVisualSpec { it.copy(filenameBlocks = next) }
                },
            )
            blockOrderBar.addView(
                miniActionPill(ctx, v3, getString(R.string.dp_block_move_right), enabled = canRight) {
                    val next = blocks.toMutableList()
                    val moved = next.removeAt(idx)
                    next.add(idx + 1, moved)
                    selectedBlockIndex = idx + 1
                    mutateVisualSpec { it.copy(filenameBlocks = next) }
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.dp(8) },
            )
            blockOrderBar.addView(
                miniActionPill(ctx, v3, getString(R.string.dp_block_remove), enabled = canRemove, danger = true) {
                    val next = blocks.toMutableList().apply { removeAt(idx) }
                    selectedBlockIndex = -1
                    mutateVisualSpec { it.copy(filenameBlocks = next) }
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.dp(8) },
            )
        } else {
            blockOrderBar.isVisible = false
        }

        // 下方待添加积木
        availableBlocksFlow.removeAllViews()
        val available = VisualTemplateBuilder.availableBlocks(bucket)
            .filter { candidate ->
                candidate !in blocks &&
                    !(candidate == FilenameBlock.PAGE_MULTI_ONLY && FilenameBlock.PAGE_ALWAYS in blocks) &&
                    !(candidate == FilenameBlock.PAGE_ALWAYS && FilenameBlock.PAGE_MULTI_ONLY in blocks) &&
                    !(candidate == FilenameBlock.ID && FilenameBlock.ID_PREFIXED in blocks)
            }

        if (available.isEmpty()) {
            availableBlocksFlow.addView(
                ctx.label(getString(R.string.dp_all_blocks_added), 12f, 400, ctx.color(R.color.v3_text_2)),
            )
        } else {
            val idleFill = ColorUtils.compositeColors(ctx.color(R.color.v3_surface_3), v3.cardFill)
            available.forEach { block ->
                val chip = ctx.label("+ ${getString(block.labelRes)}", 13f, 500, ctx.color(R.color.v3_text_1)).apply {
                    gravity = Gravity.CENTER
                    minHeight = ctx.dp(48)
                    val visible = ctx.ripple(shape(ctx.dpF(10f), idleFill), shape(ctx.dpF(10f), Color.WHITE))
                    background = android.graphics.drawable.InsetDrawable(visible, 0, ctx.dp(6), 0, ctx.dp(6))
                    setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(12))
                    isClickable = true
                    isFocusable = true
                    pressScale()
                    setOnClickListener {
                        WitHaptics.tick(it)
                        val next = blocks + block
                        selectedBlockIndex = next.lastIndex
                        mutateVisualSpec { s -> s.copy(filenameBlocks = next) }
                    }
                }
                availableBlocksFlow.addView(
                    chip,
                    FlexboxLayout.LayoutParams(-2, -2).apply {
                        marginEnd = ctx.dp(8)
                        flexShrink = 0f
                    },
                )
            }
        }
    }

    private fun miniActionPill(
        ctx: Context,
        v3: V3Palette,
        text: String,
        enabled: Boolean,
        danger: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        val dangerColor = ctx.color(R.color.v3_danger)
        val fg = if (danger) dangerColor else v3.textAccent
        val fill = if (danger) {
            ColorUtils.setAlphaComponent(dangerColor, 0x1F)
        } else {
            v3.alpha15
        }
        return ctx.label(text, 12.5f, 600, fg).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(48)
            val visible = ctx.ripple(shape(ctx.dpF(999f), fill), shape(ctx.dpF(999f), Color.WHITE))
            background = android.graphics.drawable.InsetDrawable(visible, 0, ctx.dp(8), 0, ctx.dp(8))
            setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(10))
            isEnabled = enabled
            isClickable = enabled
            isFocusable = enabled
            alpha = if (enabled) 1f else 0.38f
            if (enabled) {
                pressScale()
                setOnClickListener {
                    WitHaptics.tick(it)
                    onClick()
                }
            }
        }
    }

    // ─────────────────────────── 高级模板面板 ───────────────────────────

    private fun buildAdvancedPane(
        ctx: Context,
        v3: V3Palette,
        parts: LibraryFilterViews,
    ): LinearLayout {
        val pane = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        pane.addView(sectionTitle(ctx, getString(R.string.download_path_label_template)), matchWidth())

        // 外层卡片承接圆角与聚焦描边，内部 EditText 保持透明（遵循 V3 表单规范）。
        templateBox = FrameLayout(ctx).apply {
            background = ctx.card(20)
            setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(16), ctx.dp(12))
        }
        templateEdit = EditText(ctx).apply {
            background = null
            setTextColor(ctx.color(R.color.v3_text_1))
            setHintTextColor(ctx.color(R.color.v3_text_2))
            hint = getString(R.string.dp_template_input_hint)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setLineSpacing(0f, 1.35f)
            minLines = 3
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            }
            setOnFocusChangeListener { _, hasFocus ->
                templateBox.background = if (hasFocus) {
                    shape(ctx.dpF(20f), v3.cardFill, v3.textAccent, ctx.dpF(1.5f).toInt().coerceAtLeast(1))
                } else {
                    ctx.card(20)
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (s == null || isApplyingHighlight) return
                    applySyntaxHighlight(s, ctx, v3)
                    if (isUpdatingEditText) return
                    draftTemplate = s.toString()
                    refreshPreviewAndValidation()
                    refreshDirtyProtection()
                }
            })
        }
        templateBox.addView(templateEdit, FrameLayout.LayoutParams(-1, -2))
        pane.addView(templateBox, matchWidth(top = 8))

        // 紧贴输入框下方的一键插入条（不丢焦点！）
        val condTokens = DownloadPathCatalog.insertConditionsFor(bucket)
        val insertHeaderRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                ctx.label(getString(R.string.dp_insert_at_cursor), 13f, 600, ctx.color(R.color.v3_text_1)),
                LinearLayout.LayoutParams(0, -2, 1f),
            )
        }
        pane.addView(insertHeaderRow, matchWidth(top = 14))

        if (condTokens.isNotEmpty()) {
            val insertTabs = parts.connectedGroup(
                listOf(
                    getString(R.string.dp_tab_variables),
                    getString(R.string.dp_tab_conditions),
                ),
            ) { idx ->
                showConditionsTab = idx == 1
                renderInsertChips(ctx, v3)
            }
            insertTabs.select(if (showConditionsTab) 1 else 0)
            pane.addView(insertTabs.view, matchWidth(top = 8))
        }

        insertChipsFlow = FlexboxLayout(ctx).apply { flexWrap = FlexWrap.WRAP }
        renderInsertChips(ctx, v3)
        pane.addView(insertChipsFlow, matchWidth(top = 8))

        // 快捷范例（同样在高级模式触手可及）
        val quickTemplates = DownloadPathCatalog.quickTemplatesFor(bucket)
        if (quickTemplates.isNotEmpty()) {
            pane.addView(sectionTitle(ctx, getString(R.string.dp_section_quick_presets)), matchWidth(top = 18))
            pane.addView(buildQuickTemplateStrip(ctx, v3, quickTemplates), matchWidth(top = 8))
        }

        // 可折叠「语法速查」卡片
        pane.addView(buildCollapsibleReferenceCard(ctx, v3), matchWidth(top = 18))

        return pane
    }

    private fun renderInsertChips(ctx: Context, v3: V3Palette) {
        insertChipsFlow.removeAllViews()
        val tokens = if (showConditionsTab) {
            DownloadPathCatalog.insertConditionsFor(bucket)
        } else {
            DownloadPathCatalog.insertVariablesFor(bucket)
        }
        val surface = ctx.color(R.color.v3_bg)
        val fill = ColorUtils.compositeColors(v3.alpha15, surface)

        tokens.forEach { token ->
            val sb = SpannableStringBuilder(getString(token.humanLabelRes))
            val codeStart = sb.length
            sb.append("  ").append(token.codeLabel)
            sb.setSpan(
                ForegroundColorSpan(v3.textAccent),
                codeStart,
                sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            sb.setSpan(
                StyleSpan(Typeface.BOLD),
                codeStart,
                sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )

            val chip = ctx.label(sb, 12.5f, 500, ctx.color(R.color.v3_text_1)).apply {
                gravity = Gravity.CENTER_VERTICAL
                minHeight = ctx.dp(48)
                val visible = ctx.ripple(
                    shape(ctx.dpF(12f), fill, v3.alpha30, ctx.hairlinePx()),
                    shape(ctx.dpF(12f), Color.WHITE),
                )
                background = android.graphics.drawable.InsetDrawable(visible, 0, ctx.dp(6), 0, ctx.dp(6))
                setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(12))
                isClickable = true
                isFocusable = true
                pressScale()
                setOnClickListener {
                    WitHaptics.tick(it)
                    insertSnippetIntoEditor(token.insert)
                }
            }
            insertChipsFlow.addView(
                chip,
                FlexboxLayout.LayoutParams(-2, -2).apply {
                    marginEnd = ctx.dp(8)
                    flexShrink = 0f
                },
            )
        }
    }

    private fun insertSnippetIntoEditor(snippet: String) {
        if (!templateEdit.hasFocus()) {
            templateEdit.requestFocus()
        }
        val editable = templateEdit.editableText
        val start = templateEdit.selectionStart.coerceIn(0, editable.length)
        val end = templateEdit.selectionEnd.coerceIn(start, editable.length)
        editable.replace(start, end, snippet)
        templateEdit.setSelection((start + snippet.length).coerceAtMost(editable.length))
    }

    private fun buildCollapsibleReferenceCard(ctx: Context, v3: V3Palette): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ctx.card(20)
        }

        referenceChevron = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_baseline_keyboard_arrow_down_24)
            imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_2))
            rotation = if (referenceExpanded) 180f else 0f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        val toggleRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ctx.dp(52)
            setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(14), ctx.dp(12))
            background = ctx.ripple(null, shape(ctx.dpF(20f), Color.WHITE))
            isClickable = true
            isFocusable = true
            addView(
                ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_v3_info_outline_24)
                    imageTintList = ColorStateList.valueOf(v3.textAccent)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)),
            )
            addView(
                ctx.label(getString(R.string.dp_syntax_guide_title), 14f, 600, ctx.color(R.color.v3_text_1)),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.dp(10) },
            )
            addView(referenceChevron, LinearLayout.LayoutParams(ctx.dp(22), ctx.dp(22)))
            setOnClickListener {
                WitHaptics.tick(it)
                referenceExpanded = !referenceExpanded
                referenceBody.isVisible = referenceExpanded
                referenceChevron.animate().rotation(if (referenceExpanded) 180f else 0f).setDuration(180L).start()
            }
        }
        card.addView(toggleRow, matchWidth())

        referenceBody = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), 0, ctx.dp(16), ctx.dp(14))
            isVisible = referenceExpanded
        }
        referenceBody.addView(
            ctx.label(getString(R.string.dp_syntax_guide_intro), 12.5f, 400, ctx.color(R.color.v3_text_2))
                .apply { lineHeightRatio(1.5f) },
            matchWidth(bottom = 10),
        )

        val allTokens = DownloadPathCatalog.insertVariablesFor(bucket) + DownloadPathCatalog.insertConditionsFor(bucket)
        allTokens.forEach { token ->
            val sb = SpannableStringBuilder(token.codeLabel)
            sb.setSpan(ForegroundColorSpan(v3.textAccent), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append("  ").append(getString(token.explainRes))
            referenceBody.addView(
                ctx.label(sb, 12f, 400, ctx.color(R.color.v3_text_2)).apply {
                    lineHeightRatio(1.45f)
                },
                matchWidth(top = 4),
            )
        }
        card.addView(referenceBody, matchWidth())
        return card
    }

    private class TemplateColorSpan(color: Int) : ForegroundColorSpan(color)
    private class TemplateBoldSpan : StyleSpan(Typeface.BOLD)

    private fun applySyntaxHighlight(editable: Editable, ctx: Context, v3: V3Palette) {
        isApplyingHighlight = true
        try {
            // 只清除自身挂载的语法着色 span，避免误删中日韩输入法（IME）正在组合的 SPAN_COMPOSING 高亮。
            editable.getSpans(0, editable.length, TemplateColorSpan::class.java)
                .forEach { editable.removeSpan(it) }
            editable.getSpans(0, editable.length, TemplateBoldSpan::class.java)
                .forEach { editable.removeSpan(it) }

            val condColor = ctx.color(R.color.v3_green)
            val slashColor = ctx.color(R.color.v3_text_2)
            for (span in TemplateSyntaxHighlighter.tokenize(editable.toString())) {
                if (span.end > editable.length) continue
                val color = when (span.kind) {
                    TemplateSyntaxHighlighter.TokenKind.VARIABLE -> v3.textAccent
                    TemplateSyntaxHighlighter.TokenKind.CONDITION -> condColor
                    TemplateSyntaxHighlighter.TokenKind.SLASH -> slashColor
                }
                editable.setSpan(
                    TemplateColorSpan(color),
                    span.start,
                    span.end,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                editable.setSpan(
                    TemplateBoldSpan(),
                    span.start,
                    span.end,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        } finally {
            isApplyingHighlight = false
        }
    }

    // ─────────────────────────── 状态同步 & 校验 ───────────────────────────

    private fun syncVisualSpecFromDraft() {
        val parsed = VisualTemplateBuilder.tryParse(draftTemplate, bucket)
        if (parsed != null) {
            visualSpec = parsed
            visualDetachedFromDraft = false
        } else {
            visualSpec = VisualTemplateBuilder.defaultSpecFor(bucket)
            visualDetachedFromDraft = true
        }
    }

    private fun mutateVisualSpec(transform: (VisualTemplateSpec) -> VisualTemplateSpec) {
        val current = visualSpec ?: VisualTemplateBuilder.defaultSpecFor(bucket)
        val next = transform(current)
        visualSpec = next
        visualDetachedFromDraft = false
        draftTemplate = VisualTemplateBuilder.build(next, bucket)
        val ctx = context ?: return
        renderVisualPaneState(ctx, V3Palette.from(ctx))
        syncEditTextFromDraft()
        refreshPreviewAndValidation()
        refreshDirtyProtection()
    }

    private fun applyDraftFromExternal(newTemplate: String) {
        draftTemplate = newTemplate
        selectedBlockIndex = -1
        syncVisualSpecFromDraft()
        val ctx = context ?: return
        renderVisualPaneState(ctx, V3Palette.from(ctx))
        syncEditTextFromDraft()
        refreshPreviewAndValidation()
        refreshDirtyProtection()
    }

    private fun syncEditTextFromDraft() {
        if (!::templateEdit.isInitialized) return
        if (templateEdit.text.toString() == draftTemplate) return
        isUpdatingEditText = true
        try {
            templateEdit.setText(draftTemplate)
            templateEdit.setSelection(draftTemplate.length)
        } finally {
            isUpdatingEditText = false
        }
    }

    private fun updateModeVisibility() {
        visualPane.isVisible = mode == EditorMode.VISUAL
        advancedPane.isVisible = mode == EditorMode.ADVANCED
    }

    private fun refreshPreviewAndValidation() {
        val ctx = context ?: return
        val numbering = cachedNumbering
        val validation = TemplateValidator.validate(draftTemplate, bucket)

        when (val pages = TemplateSamples.previewPages(draftTemplate, bucket, activeScenario, numbering)) {
            is TemplateSamples.PagesPreview.Ok -> {
                if (validation.ok) {
                    previewTree.renderPaths(
                        storageLabel = null,
                        pages = pages.pages,
                        totalPages = pages.totalPages,
                        morePagesText = if (pages.totalPages > pages.pages.size) {
                            getString(R.string.dp_tree_more_pages, pages.totalPages)
                        } else {
                            null
                        },
                        compact = true,
                    )
                } else {
                    previewTree.renderError(formatIssue(ctx, validation.errors.first()))
                }
            }
            is TemplateSamples.PagesPreview.Failure -> {
                val errText = validation.errors.firstOrNull()?.let { formatIssue(ctx, it) } ?: pages.message
                previewTree.renderError(errText)
            }
        }

        // 警告提示（非阻断）与错误提示（多条时补充）
        validationContainer.removeAllViews()
        val warnings = validation.warnings
        val extraErrors = if (validation.errors.size > 1) validation.errors.drop(1) else emptyList()
        val shownIssues = extraErrors + warnings
        validationContainer.isVisible = shownIssues.isNotEmpty()
        shownIssues.forEachIndexed { idx, issue ->
            val isError = issue.severity == TemplateValidator.Severity.Error
            val tint = if (isError) ctx.color(R.color.v3_danger) else V3Palette.from(ctx).textAccent
            val badgeBg = if (isError) {
                ColorUtils.setAlphaComponent(tint, 0x1A)
            } else {
                V3Palette.from(ctx).alpha15
            }
            val row = ctx.label(formatIssue(ctx, issue), 12f, 500, tint).apply {
                lineHeightRatio(1.4f)
                background = shape(ctx.dpF(10f), badgeBg)
                setPadding(ctx.dp(10), ctx.dp(7), ctx.dp(10), ctx.dp(7))
            }
            validationContainer.addView(row, matchWidth(top = if (idx > 0) 6 else 0))
        }

        saveBtn.isEnabled = validation.ok
        saveBtn.alpha = if (validation.ok) 1f else 0.45f
        val canCopy = previewTree.copyablePath() != null
        copyPreviewBtn.isVisible = canCopy
        val isDefault = draftTemplate == DefaultTemplates.SOURCES.getValue(bucket)
        resetBtn.isEnabled = !isDefault
        resetBtn.alpha = if (isDefault) 0.45f else 1f
    }

    private fun copyRenderedPreview(anchor: View) {
        val path = previewTree.copyablePath() ?: return
        val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("download_path_preview", path))
        WitHaptics.confirm(anchor)
        Toaster.show(getString(R.string.dp_preview_copied))
    }

    private fun formatIssue(ctx: Context, issue: TemplateValidator.Issue): String {
        val resId = DownloadPathValidationLocalization.localizedMessageResOrNull(issue)
        return if (resId != null) ctx.getString(resId) else issue.message
    }

    private fun saveAndClose() {
        val result = TemplateValidator.validate(draftTemplate, bucket)
        if (!result.ok) {
            WitHaptics.reject(saveBtn)
            return
        }
        WitHaptics.confirm(saveBtn)
        parentFragmentManager.setFragmentResult(
            REQUEST_KEY,
            bundleOf(
                RESULT_BUCKET to bucket.name,
                RESULT_TEMPLATE to draftTemplate,
            ),
        )
        backCallback.isEnabled = false
        dismissAllowingStateLoss()
    }

    private fun isDirty(): Boolean = draftTemplate != initialTemplate

    private fun refreshDirtyProtection() {
        val dirty = isDirty()
        backCallback.isEnabled = dirty
        isCancelable = !dirty
    }

    private fun attemptClose() {
        if (!isDirty()) {
            dismissAllowingStateLoss()
            return
        }
        WitDialog.MessageDialogBuilder(requireContext())
            .setTitle(R.string.dp_unsaved_title)
            .setMessage(R.string.dp_unsaved_message)
            .addAction(R.string.dp_unsaved_keep_editing) { d, _ -> d.dismiss() }
            .addAction(0, R.string.dp_unsaved_discard, WitDialogAction.ACTION_PROP_NEGATIVE) { d, _ ->
                d.dismiss()
                backCallback.isEnabled = false
                isCancelable = true
                dismissAllowingStateLoss()
            }
            .show()
    }

    private fun updateScenarioButtons(ctx: Context, v3: V3Palette) {
        val insetY = ctx.dp(8)
        scenarioButtons.forEach { (scenario, btn) ->
            val selected = scenario == activeScenario
            val bg = if (selected) {
                shape(ctx.dpF(999f), v3.alpha20, v3.alpha30, ctx.hairlinePx())
            } else {
                shape(ctx.dpF(999f), v3.alpha08, v3.alpha15, ctx.hairlinePx())
            }
            btn.isSelected = selected
            btn.typeface = ctx.v3Font(if (selected) 600 else 500)
            btn.setTextColor(if (selected) v3.textAccent else ctx.color(R.color.v3_text_2))
            btn.background = android.graphics.drawable.InsetDrawable(
                ctx.ripple(bg, shape(ctx.dpF(999f), Color.WHITE)),
                0,
                insetY,
                0,
                insetY,
            )
            btn.setPadding(ctx.dp(12), ctx.dp(6) + insetY, ctx.dp(12), ctx.dp(6) + insetY)
        }
    }

    private fun scenarioLabel(scenario: TemplateSamples.PreviewScenario): String = when (scenario) {
        TemplateSamples.PreviewScenario.DEFAULT -> when (bucket) {
            Bucket.Novel -> getString(R.string.dp_scenario_novel_series)
            else -> getString(R.string.dp_scenario_multi_r18)
        }
        TemplateSamples.PreviewScenario.ILLUST_SINGLE_SFW -> getString(R.string.dp_scenario_single_sfw)
        TemplateSamples.PreviewScenario.ILLUST_MULTI_AI -> getString(R.string.dp_scenario_multi_ai)
        TemplateSamples.PreviewScenario.NOVEL_STANDALONE -> getString(R.string.dp_scenario_novel_standalone)
    }

    private fun sectionTitle(ctx: Context, text: String): TextView =
        ctx.label(text, 14f, 700, ctx.color(R.color.v3_text_1)).apply {
            ViewCompat.setAccessibilityHeading(this, true)
        }

    private fun matchWidth(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(-1, -2).apply {
            val ctx = requireContext()
            topMargin = ctx.dp(top)
            bottomMargin = ctx.dp(bottom)
        }

    private fun linkedListOfDistinct(presets: List<String>, current: String): List<String> {
        val out = LinkedHashSet<String>()
        out.addAll(presets)
        if (current.isNotBlank()) out.add(current)
        return out.toList()
    }

    @DrawableRes
    private fun bucketIconRes(bucket: Bucket): Int = when (bucket) {
        Bucket.Illust -> R.drawable.ic_setcat_photo
        Bucket.Ugoira -> R.drawable.ic_baseline_play_arrow_24
        Bucket.Novel -> R.drawable.ic_baseline_menu_book_24
        Bucket.NovelSeries -> R.drawable.ic_baseline_list_24
        Bucket.Caption -> R.drawable.ic_baseline_comment_24
        Bucket.Backup -> R.drawable.ic_setcat_backup
        Bucket.Log -> R.drawable.ic_v3_info_outline_24
        Bucket.TempCache -> R.drawable.ic_v3_info_outline_24
    }

    companion object {
        const val TAG = "BucketTemplateEditorSheet"
        const val REQUEST_KEY = "download_path_bucket_editor"
        const val RESULT_BUCKET = "bucket"
        const val RESULT_TEMPLATE = "template"

        private const val ARG_BUCKET = "arg_bucket"
        private const val ARG_TEMPLATE = "arg_template"
        private const val ARG_STORAGE_LABEL = "arg_storage_label"
        private const val ARG_POLICY_LABEL = "arg_policy_label"

        private const val STATE_DRAFT = "state_draft"
        private const val STATE_MODE = "state_mode"
        private const val STATE_SCENARIO = "state_scenario"
        private const val STATE_COND_TAB = "state_cond_tab"
        private const val STATE_REF_EXPANDED = "state_ref_expanded"

        private const val MAX_SHEET_WIDTH_DP = 540

        fun show(
            fm: FragmentManager,
            bucket: Bucket,
            currentTemplate: String,
            storageLabel: String,
            policyLabel: String,
        ) {
            if (fm.isStateSaved || fm.findFragmentByTag(TAG) != null) return
            BucketTemplateEditorSheet().apply {
                arguments = bundleOf(
                    ARG_BUCKET to bucket.name,
                    ARG_TEMPLATE to currentTemplate,
                    ARG_STORAGE_LABEL to storageLabel,
                    ARG_POLICY_LABEL to policyLabel,
                )
            }.show(fm, TAG)
        }
    }
}
