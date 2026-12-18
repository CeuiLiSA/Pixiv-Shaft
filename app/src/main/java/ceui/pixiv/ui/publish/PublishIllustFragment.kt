package ceui.pixiv.ui.publish

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.activities.VActivity
import ceui.lisa.core.Container
import ceui.lisa.core.PageData
import ceui.lisa.utils.Params
import ceui.pixiv.api.model.Illust
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.v3.setupV3Toolbar
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.setTextWithIcon
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.google.android.flexbox.AlignItems
import com.google.android.flexbox.FlexWrap
import com.google.android.flexbox.FlexboxLayout
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import com.hjq.toast.Toaster
import dagger.hilt.android.AndroidEntryPoint
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.launch

/**
 * Pixiv 插画投稿工作台（V3）：
 *
 * 完整覆盖 Pixiv AppAPI v2 插画投稿所需全部元素（多图画布与拖拽排序、标题、作品说明、
 * 推荐标签与中日双语联想标签、年龄限制、性描写联动声明、AI 生成作品、4 档公开范围、
 * 评论/珍藏册/标签编辑权限/用户企划四项互动开关、非阻断投稿须知确认、发布前卡片预览、
 * 字节级上传进度与转码轮询、以及 V3 异形成品页）。
 */
@AndroidEntryPoint
class PublishIllustFragment : Fragment(R.layout.fragment_publish_illust) {

    @Inject
    lateinit var settingsProvider: SettingsProvider

    private val viewModel: PublishIllustViewModel by viewModels()

    private var pendingPickerRemainingSlots: Int = PublishLimits.MAX_IMAGES

    private val multiPhotoPicker =
        registerForActivityResult(
            object : ActivityResultContracts.PickMultipleVisualMedia() {
                override fun createIntent(context: Context, input: PickVisualMediaRequest): Intent {
                    val intent = super.createIntent(context, input)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        intent.action == MediaStore.ACTION_PICK_IMAGES
                    ) {
                        val systemLimit = MediaStore.getPickImagesMaxLimit()
                        val effectiveMax = PublishPhotoPickerPolicy.resolveMultiSelectMax(
                            remainingSlots = pendingPickerRemainingSlots,
                            systemMaxLimit = systemLimit,
                        )
                        intent.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, effectiveMax)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                            intent.putExtra(MediaStore.EXTRA_PICK_IMAGES_IN_ORDER, true)
                            PublishPhotoPickerPolicy.resolveSafeAccentColorLong(V3Palette.from(context).primary)
                                ?.let { accentLong ->
                                    intent.putExtra(MediaStore.EXTRA_PICK_IMAGES_ACCENT_COLOR, accentLong)
                                }
                        }
                    }
                    return intent
                }
            },
        ) { uris ->
            handlePickedUris(uris)
        }

    private val singlePhotoPicker =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) {
                handlePickedUris(listOf(uri))
            }
        }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            val state = viewModel.uiState.value
            val ctx = requireContext()
            when {
                state.stage.isInFlight -> {
                    WitDialog.MessageDialogBuilder(ctx)
                        .setTitle(ctx.getString(R.string.publish_back_uploading_title))
                        .setMessage(ctx.getString(R.string.publish_back_uploading_message))
                        .addAction(ctx.getString(R.string.publish_sheet_understood)) { d, _ -> d.dismiss() }
                        .show()
                }
                state.draft.hasMeaningfulContent -> {
                    WitDialog.MessageDialogBuilder(ctx)
                        .setTitle(ctx.getString(R.string.publish_exit_dialog_title))
                        .setMessage(ctx.getString(R.string.publish_exit_dialog_message))
                        .addAction(ctx.getString(R.string.publish_exit_save_draft)) { d, _ ->
                            d.dismiss()
                            viewModel.saveDraftAndClose()
                        }
                        .addAction(ctx.getString(R.string.publish_exit_keep_editing)) { d, _ ->
                            d.dismiss()
                        }
                        .addAction(
                            0,
                            R.string.publish_exit_discard,
                            WitDialogAction.ACTION_PROP_NEGATIVE,
                        ) { d, _ ->
                            d.dismiss()
                            viewModel.discardDraftAndClose()
                        }
                        .show()
                }
                else -> {
                    isEnabled = false
                    requireActivity().onBackPressedDispatcher.onBackPressed()
                }
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        val kit = PublishStudioKit(ctx)
        val palette = kit.palette

        val toolbar = setupV3Toolbar(view, getString(R.string.publish_illust_title), content = null)
        val clearMenuItem = toolbar.menu.add(R.string.publish_toolbar_clear).apply {
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            isVisible = false
            setOnMenuItemClickListener {
                confirmClearDraft()
                true
            }
        }

        val editorContainer = view.findViewById<LinearLayout>(R.id.publish_editor_container)
        val scroll = view.findViewById<NestedScrollView>(R.id.publish_scroll)
        val column = view.findViewById<LinearLayout>(R.id.publish_column)
        val dock = view.findViewById<LinearLayout>(R.id.publish_dock)
        val dockHairline = view.findViewById<View>(R.id.publish_dock_hairline)
        val dockInner = view.findViewById<LinearLayout>(R.id.publish_dock_inner)
        val statusHost = view.findViewById<FrameLayout>(R.id.publish_status_container)

        dock.setBackgroundColor(palette.cardFill)
        dockHairline.setBackgroundColor(palette.cardHairline)

        // 720dp 平板/宽屏居中内容列
        scroll.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val maxW = minOf(r - l, ctx.dp(720))
            if (column.layoutParams.width != maxW) {
                column.layoutParams = FrameLayout.LayoutParams(maxW, -2, Gravity.CENTER_HORIZONTAL)
            }
        }
        dock.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val maxW = minOf(r - l, ctx.dp(720))
            if (dockInner.layoutParams.width != maxW) {
                dockInner.layoutParams = LinearLayout.LayoutParams(maxW, -2).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            }
        }

        // 底栏与全屏状态页自动避让系统导航栏与软键盘
        ViewCompat.setOnApplyWindowInsetsListener(dock) { v, insets ->
            val bottom = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime(),
            ).bottom
            v.updatePadding(bottom = bottom)
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(statusHost) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            v.updatePadding(bottom = bottom)
            insets
        }
        ViewCompat.requestApplyInsets(view)

        backCallback.isEnabled = viewModel.shouldInterceptBack()
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback)

        // ── Result listeners for Preview Sheet & Lightbox ──
        parentFragmentManager.setFragmentResultListener(
            PublishArtworkPreviewDialog.REQUEST_KEY,
            viewLifecycleOwner,
        ) { _, bundle ->
            if (bundle.getBoolean(PublishArtworkPreviewDialog.RESULT_CONFIRM_PUBLISH, false)) {
                viewModel.submitPublish()
            }
        }
        parentFragmentManager.setFragmentResultListener(
            PublishMediaLightboxDialog.REQUEST_KEY,
            viewLifecycleOwner,
        ) { _, bundle ->
            val promote = bundle.getInt(PublishMediaLightboxDialog.RESULT_PROMOTE_INDEX, -1)
            if (promote > 0) viewModel.promoteToCover(promote)
            val removeId = bundle.getString(PublishMediaLightboxDialog.RESULT_REMOVE_ID)
            if (!removeId.isNullOrBlank()) viewModel.removeMedia(removeId)
        }

        // ══════════════════════════════════════════════════════════════════
        // 0. 可恢复草稿横幅（条件出现）
        // ══════════════════════════════════════════════════════════════════
        val draftBanner = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val fill = ColorUtils.compositeColors(palette.alpha10, palette.cardFill)
            background = shape(ctx.dpF(20f), fill, palette.alpha30, ctx.hairlinePx())
            setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(10), ctx.dp(12))
            isVisible = false
        }
        draftBanner.addView(
            ctx.label(getString(R.string.publish_draft_banner_title), 13.5f, 600, kit.text1).apply {
                lineHeightRatio(1.35f)
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        val restoreBtn = kit.tonalPill(getString(R.string.publish_draft_banner_restore), minHeightDp = 40) {
            viewModel.restoreSavedDraft()
        }.apply {
            textSize = 12.5f
            setPadding(ctx.dp(14), ctx.dp(6), ctx.dp(14), ctx.dp(6))
        }
        draftBanner.addView(restoreBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.dp(8) })
        val ignoreDraftBtn = FrameLayout(ctx).apply {
            minimumWidth = ctx.dp(40)
            minimumHeight = ctx.dp(40)
            contentDescription = getString(R.string.publish_draft_banner_dismiss)
            background = ctx.ripple(null, shape(999f, Color.WHITE))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                WitHaptics.tick(it)
                viewModel.dismissSavedDraftBanner()
            }
            addView(
                ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_close_black_24dp)
                    imageTintList = ColorStateList.valueOf(kit.text2)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                FrameLayout.LayoutParams(ctx.dp(18), ctx.dp(18), Gravity.CENTER),
            )
        }
        draftBanner.addView(ignoreDraftBtn, LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)).apply { marginStart = ctx.dp(4) })
        column.addView(
            draftBanner,
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dp(14) },
        )

        // ══════════════════════════════════════════════════════════════════
        // 1. Zone 1 · 作品画布舞台
        // ══════════════════════════════════════════════════════════════════
        val (stageHeader, stageBadge) = kit.sectionHeader(
            title = getString(R.string.publish_section_artwork),
            badgeText = getString(R.string.publish_badge_required),
        )
        column.addView(stageHeader, LinearLayout.LayoutParams(-1, -2))

        val artworkStage = PublishArtworkStageView(
            context = ctx,
            kit = kit,
            onAddImages = ::launchImagePicker,
            onSelectPreview = { idx -> viewModel.selectPreviewIndex(idx) },
            onOpenLightbox = { idx ->
                PublishMediaLightboxDialog.show(parentFragmentManager, viewModel.uiState.value.draft.media, idx)
            },
            onPromoteCover = { idx -> viewModel.promoteToCover(idx) },
            onMoveMedia = { from, to -> viewModel.moveMedia(from, to) },
            onRemoveMedia = { id -> viewModel.removeMedia(id) },
        )
        column.addView(artworkStage, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(12) })

        // ══════════════════════════════════════════════════════════════════
        // 2. Zone 2 · 作品信息与智能标签工作台
        // ══════════════════════════════════════════════════════════════════
        val (infoHeader, infoBadge) = kit.sectionHeader(
            title = getString(R.string.publish_section_info),
            badgeText = getString(R.string.publish_badge_required),
        )
        column.addView(infoHeader, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(26) })

        val infoCard = kit.studioCard(18)

        // ── 标题 ──
        val titleCounter = ctx.label("0 / ${PublishLimits.MAX_TITLE_LENGTH}", 12f, 600, kit.text2).apply {
            fontFeatureSettings = "tnum"
        }
        infoCard.addView(
            kit.fieldHeaderRow(getString(R.string.publish_field_title), badge = titleCounter),
            LinearLayout.LayoutParams(-1, -2),
        )
        val titleRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleInput = EditText(ctx).apply {
            id = R.id.publish_input_title
            hint = getString(R.string.publish_field_title_hint)
            background = null
            textSize = 18f
            typeface = ctx.v3Font(600)
            setTextColor(kit.text1)
            setHintTextColor(kit.text2)
            isSingleLine = true
            minHeight = ctx.dp(48)
            setPadding(0, ctx.dp(8), 0, ctx.dp(8))
            includeFontPadding = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(InputFilter.LengthFilter(PublishLimits.MAX_TITLE_LENGTH))
            imeOptions = EditorInfo.IME_ACTION_NEXT
            isSaveEnabled = false
        }
        val titleClearBtn = FrameLayout(ctx).apply {
            minimumWidth = ctx.dp(40)
            minimumHeight = ctx.dp(40)
            contentDescription = getString(R.string.publish_clear_input)
            background = ctx.ripple(null, shape(999f, Color.WHITE))
            isVisible = false
            isClickable = true
            isFocusable = true
            setOnClickListener {
                WitHaptics.tick(it)
                titleInput.setText("")
            }
            addView(
                ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_close_black_24dp)
                    imageTintList = ColorStateList.valueOf(kit.text2)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                FrameLayout.LayoutParams(ctx.dp(16), ctx.dp(16), Gravity.CENTER),
            )
        }
        titleRow.addView(titleInput, LinearLayout.LayoutParams(0, -2, 1f))
        titleRow.addView(titleClearBtn, LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)))
        infoCard.addView(titleRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) })

        infoCard.addView(
            View(ctx).apply { setBackgroundColor(palette.cardHairline) },
            LinearLayout.LayoutParams(-1, ctx.hairlinePx()).apply {
                topMargin = ctx.dp(6)
                bottomMargin = ctx.dp(14)
            },
        )

        // ── 说明文 ──
        val captionCounter = ctx.label("0 / ${PublishLimits.MAX_CAPTION_LENGTH}", 12f, 500, kit.text2).apply {
            fontFeatureSettings = "tnum"
        }
        infoCard.addView(
            kit.fieldHeaderRow(getString(R.string.publish_field_caption), badge = captionCounter),
            LinearLayout.LayoutParams(-1, -2),
        )
        val captionInput = EditText(ctx).apply {
            id = R.id.publish_input_caption
            hint = getString(R.string.publish_field_caption_hint)
            background = null
            textSize = 14.5f
            gravity = Gravity.TOP or Gravity.START
            minHeight = ctx.dp(92)
            setPadding(0, ctx.dp(8), 0, ctx.dp(6))
            includeFontPadding = false
            setTextColor(kit.text1)
            setHintTextColor(kit.text2)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            typeface = ctx.v3Font(400)
            lineHeightRatio(1.6f)
            filters = arrayOf(InputFilter.LengthFilter(PublishLimits.MAX_CAPTION_LENGTH))
            isSaveEnabled = false
        }
        infoCard.addView(captionInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) })

        infoCard.addView(
            View(ctx).apply { setBackgroundColor(palette.cardHairline) },
            LinearLayout.LayoutParams(-1, ctx.hairlinePx()).apply {
                topMargin = ctx.dp(8)
                bottomMargin = ctx.dp(14)
            },
        )

        // ── 智能双语标签工作台 ──
        val tagsCounterBadge = ctx.label("0 / ${PublishLimits.MAX_TAGS}", 12f, 600, kit.text2).apply {
            fontFeatureSettings = "tnum"
            setPadding(ctx.dp(9), ctx.dp(3), ctx.dp(9), ctx.dp(3))
        }
        infoCard.addView(
            kit.fieldHeaderRow(getString(R.string.publish_field_tags), badge = tagsCounterBadge),
            LinearLayout.LayoutParams(-1, -2),
        )
        infoCard.addView(
            ctx.label(getString(R.string.publish_field_tags_helper), 12f, 400, kit.text2).apply {
                lineHeightRatio(1.4f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(3) },
        )

        val addedTagsFlow = FlexboxLayout(ctx).apply {
            flexWrap = FlexWrap.WRAP
            alignItems = AlignItems.CENTER
            isVisible = false
        }
        infoCard.addView(addedTagsFlow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) })

        // Tag Input Pill Bar
        val tagInputWrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = shape(ctx.dpF(16f), kit.surfaceIdleOnCard, palette.cardHairline, ctx.hairlinePx())
            setPadding(ctx.dp(14), ctx.dp(4), ctx.dp(6), ctx.dp(4))
            minimumHeight = ctx.dp(50)
        }
        val hashGlyph = ctx.label("#", 16f, 700, palette.textAccent)
        val tagInput = EditText(ctx).apply {
            id = R.id.publish_input_tag
            hint = getString(R.string.publish_field_tags_hint)
            background = null
            textSize = 14f
            typeface = ctx.v3Font(500)
            setTextColor(kit.text1)
            setHintTextColor(kit.text2)
            isSingleLine = true
            minHeight = ctx.dp(42)
            imeOptions = EditorInfo.IME_ACTION_DONE
            inputType = InputType.TYPE_CLASS_TEXT
            isSaveEnabled = false
        }
        val addTagBtn = ctx.label(getString(R.string.publish_tag_add_btn), 13f, 600, palette.onPrimary).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(36)
            setPadding(ctx.dp(14), ctx.dp(6), ctx.dp(14), ctx.dp(6))
            background = ctx.ripple(shape(ctx.dpF(999f), palette.primary), shape(ctx.dpF(999f), Color.WHITE))
            isVisible = false
            isClickable = true
            isFocusable = true
            pressScale()
            setOnClickListener {
                if (viewModel.addCustomTagFromQuery()) {
                    WitHaptics.selection(it)
                }
            }
        }
        tagInputWrap.addView(hashGlyph, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.dp(6) })
        tagInputWrap.addView(tagInput, LinearLayout.LayoutParams(0, -2, 1f))
        tagInputWrap.addView(addTagBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.dp(6) })
        infoCard.addView(tagInputWrap, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(10) })

        // Live Bilingual Autocomplete Dropdown Panel
        val suggestPanel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(ctx.dpF(18f), kit.surfaceIdleOnCard, palette.alpha30, ctx.hairlinePx())
            setPadding(ctx.dp(6), ctx.dp(6), ctx.dp(6), ctx.dp(6))
            isVisible = false
        }
        infoCard.addView(suggestPanel, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) })

        // Recommended Tags Strip (/v1/illust/tags/recommended)
        val recommendedWrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            isVisible = false
        }
        recommendedWrap.addView(
            ctx.label(getString(R.string.publish_tags_recommended_label), 12f, 600, kit.text2),
            LinearLayout.LayoutParams(-1, -2),
        )
        val recommendedScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val recommendedRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        recommendedScroll.addView(recommendedRow)
        recommendedWrap.addView(recommendedScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(4) })
        infoCard.addView(recommendedWrap, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(12) })

        column.addView(infoCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(12) })

        // ══════════════════════════════════════════════════════════════════
        // 3. Zone 3 · 分级与内容声明（零跳转，原地分段点选）
        // ══════════════════════════════════════════════════════════════════
        val (ratingHeader, ratingStatusBadge) = kit.sectionHeader(
            title = getString(R.string.publish_section_classification),
            badgeText = getString(R.string.publish_badge_confirmed),
            badgeSeed = kit.green,
        )
        column.addView(ratingHeader, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(26) })

        val classificationCard = kit.studioCard(18)

        // ── 作品种类（一级选插画后的二级作品种类：插画 / 漫画，对应 POST /v2/upload/illust 的 type 字段）──
        classificationCard.addView(
            kit.fieldHeaderRow(
                title = getString(R.string.publish_field_work_type),
                infoContentDescription = getString(R.string.publish_info_work_type_title),
                onInfoClick = { PublishInfoSheet.show(parentFragmentManager, PublishInfoTopic.WORK_TYPE) },
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        val workTypeSegment = kit.connectedSegments(
            options = listOf(
                PublishStudioKit.SegmentOption(getString(R.string.publish_work_type_illust), null),
                PublishStudioKit.SegmentOption(getString(R.string.publish_work_type_manga), null),
            ),
            onSelect = { idx ->
                viewModel.selectWorkType(PublishWorkType.entries[idx])
            },
        )
        classificationCard.addView(
            workTypeSegment.container,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(4) },
        )

        classificationCard.addView(
            View(ctx).apply { setBackgroundColor(palette.cardHairline) },
            LinearLayout.LayoutParams(-1, ctx.hairlinePx()).apply {
                topMargin = ctx.dp(14)
                bottomMargin = ctx.dp(10)
            },
        )

        // ── 年龄限制 ──
        classificationCard.addView(
            kit.fieldHeaderRow(
                title = getString(R.string.publish_field_age_rating),
                infoContentDescription = getString(R.string.publish_info_age_title),
                onInfoClick = { PublishInfoSheet.show(parentFragmentManager, PublishInfoTopic.AGE_RATING) },
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        val ageRatingSegment = kit.connectedSegments(
            options = listOf(
                PublishStudioKit.SegmentOption(getString(R.string.publish_rating_all), null),
                PublishStudioKit.SegmentOption("R-18", kit.pink),
                PublishStudioKit.SegmentOption("R-18G", kit.danger),
            ),
            onSelect = { idx ->
                val rating = PublishAgeRating.entries[idx]
                viewModel.selectAgeRating(rating)
            },
        )
        classificationCard.addView(
            ageRatingSegment.container,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(4) },
        )

        classificationCard.addView(
            View(ctx).apply { setBackgroundColor(palette.cardHairline) },
            LinearLayout.LayoutParams(-1, ctx.hairlinePx()).apply {
                topMargin = ctx.dp(14)
                bottomMargin = ctx.dp(10)
            },
        )

        // ── 性描写 ──
        classificationCard.addView(
            kit.fieldHeaderRow(
                title = getString(R.string.publish_field_sexual),
                infoContentDescription = getString(R.string.publish_info_sexual_title),
                onInfoClick = { PublishInfoSheet.show(parentFragmentManager, PublishInfoTopic.SEXUAL_CONTENT) },
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        val sexualSegment = kit.connectedSegments(
            options = listOf(
                PublishStudioKit.SegmentOption(getString(R.string.publish_sexual_none), null),
                PublishStudioKit.SegmentOption(getString(R.string.publish_sexual_contains), kit.pink),
            ),
            onSelect = { idx ->
                viewModel.selectSexualContent(PublishSexualContent.entries[idx])
            },
        )
        classificationCard.addView(
            sexualSegment.container,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(4) },
        )
        val sexualHintBanner = ctx.label("", 12f, 500, kit.text2).apply {
            lineHeightRatio(1.4f)
            setPadding(ctx.dp(12), ctx.dp(9), ctx.dp(12), ctx.dp(9))
            isVisible = false
        }
        classificationCard.addView(
            sexualHintBanner,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) },
        )

        classificationCard.addView(
            View(ctx).apply { setBackgroundColor(palette.cardHairline) },
            LinearLayout.LayoutParams(-1, ctx.hairlinePx()).apply {
                topMargin = ctx.dp(14)
                bottomMargin = ctx.dp(10)
            },
        )

        // ── AI 生成作品 ──
        classificationCard.addView(
            kit.fieldHeaderRow(
                title = getString(R.string.publish_field_ai),
                infoContentDescription = getString(R.string.publish_info_ai_title),
                onInfoClick = { PublishInfoSheet.show(parentFragmentManager, PublishInfoTopic.AI_GENERATED) },
            ),
            LinearLayout.LayoutParams(-1, -2),
        )
        val aiSegment = kit.connectedSegments(
            options = listOf(
                PublishStudioKit.SegmentOption(getString(R.string.publish_ai_no), null),
                PublishStudioKit.SegmentOption(getString(R.string.publish_ai_yes), null),
            ),
            onSelect = { idx ->
                viewModel.selectAiType(PublishAiType.entries[idx])
            },
        )
        classificationCard.addView(
            aiSegment.container,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(4) },
        )

        column.addView(classificationCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(12) })

        // ══════════════════════════════════════════════════════════════════
        // 4. Zone 4 · 发布范围与渐进式互动设置
        // ══════════════════════════════════════════════════════════════════
        val (visHeader, _) = kit.sectionHeader(
            title = getString(R.string.publish_section_visibility),
            badgeText = null,
        )
        column.addView(visHeader, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(26) })

        val visibilitySelector = kit.visibilityCards(
            specs = listOf(
                PublishStudioKit.VisibilityCardSpec(
                    PublishVisibility.PUBLIC,
                    R.drawable.ic_publish_visibility_public_24,
                    getString(R.string.publish_vis_public_title),
                    getString(R.string.publish_vis_public_desc),
                ),
                PublishStudioKit.VisibilityCardSpec(
                    PublishVisibility.LOGIN_ONLY,
                    R.drawable.ic_publish_visibility_login_24,
                    getString(R.string.publish_vis_login_title),
                    getString(R.string.publish_vis_login_desc),
                ),
                PublishStudioKit.VisibilityCardSpec(
                    PublishVisibility.MYPIXIV,
                    R.drawable.ic_publish_visibility_mypixiv_24,
                    getString(R.string.publish_vis_mypixiv_title),
                    getString(R.string.publish_vis_mypixiv_desc),
                ),
                PublishStudioKit.VisibilityCardSpec(
                    PublishVisibility.PRIVATE,
                    R.drawable.ic_publish_visibility_private_24,
                    getString(R.string.publish_vis_private_title),
                    getString(R.string.publish_vis_private_desc),
                ),
            ),
            onSelect = { scope -> viewModel.selectVisibility(scope) },
        )
        column.addView(visibilitySelector.root, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(12) })

        // ── 更多互动设置（折叠摘要 + 展开为 4 条 20/5 连通开关行）──
        val advancedToggleCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ctx.ripple(
                shape(ctx.dpF(20f), palette.cardFill, palette.cardHairline, ctx.hairlinePx()),
                shape(ctx.dpF(20f), Color.WHITE),
            )
            setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(14), ctx.dp(14))
            minimumHeight = ctx.dp(62)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                WitHaptics.tick(it)
                viewModel.toggleAdvancedExpanded()
            }
        }
        val advCopy = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        advCopy.addView(ctx.label(getString(R.string.publish_advanced_title), 15f, 600, kit.text1))
        val advSummaryText = ctx.label("", 12.5f, 400, kit.text2).apply {
            lineHeightRatio(1.35f)
        }
        advCopy.addView(advSummaryText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(3) })
        val advChevron = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_baseline_keyboard_arrow_down_24)
            imageTintList = ColorStateList.valueOf(kit.text2)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        advancedToggleCard.addView(advCopy, LinearLayout.LayoutParams(0, -2, 1f))
        advancedToggleCard.addView(advChevron, LinearLayout.LayoutParams(ctx.dp(24), ctx.dp(24)).apply { marginStart = ctx.dp(8) })
        column.addView(advancedToggleCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(14) })

        val advancedRowsHost = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            isVisible = false
        }
        val (commentsRow, commentsSwitch) = kit.connectedSwitchRow(
            index = 0,
            total = 4,
            title = getString(R.string.publish_toggle_comments_title),
            subtitle = getString(R.string.publish_toggle_comments_desc),
            onToggle = { viewModel.setCommentsEnabled(it) },
        )
        val (citationRow, citationSwitch) = kit.connectedSwitchRow(
            index = 1,
            total = 4,
            title = getString(R.string.publish_toggle_citation_title),
            subtitle = getString(R.string.publish_toggle_citation_desc),
            onToggle = { viewModel.setAllowCitationWork(it) },
            onInfoClick = { PublishInfoSheet.show(parentFragmentManager, PublishInfoTopic.CITATION_WORK) },
        )
        val (tagEditRow, tagEditSwitch) = kit.connectedSwitchRow(
            index = 2,
            total = 4,
            title = getString(R.string.publish_toggle_tag_edit_title),
            subtitle = getString(R.string.publish_toggle_tag_edit_desc),
            onToggle = { viewModel.setAllowOthersEditTags(it) },
        )
        val (userEventRow, userEventSwitch) = kit.connectedSwitchRow(
            index = 3,
            total = 4,
            title = getString(R.string.publish_toggle_user_event_title),
            subtitle = getString(R.string.publish_toggle_user_event_desc),
            onToggle = { viewModel.setUserEvent(it) },
            onInfoClick = { PublishInfoSheet.show(parentFragmentManager, PublishInfoTopic.USER_EVENT) },
        )
        listOf(commentsRow, citationRow, tagEditRow, userEventRow).forEachIndexed { i, row ->
            advancedRowsHost.addView(
                row,
                LinearLayout.LayoutParams(-1, -2).apply {
                    if (i > 0) topMargin = ctx.dp(2)
                },
            )
        }
        column.addView(advancedRowsHost, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) })

        // ══════════════════════════════════════════════════════════════════
        // 5. Zone 5 · 非阻断式合规确认卡片（替代原版强制遮挡弹窗）
        // ══════════════════════════════════════════════════════════════════
        val guidelinesCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            background = ctx.ripple(
                shape(ctx.dpF(20f), palette.cardFill, palette.cardHairline, ctx.hairlinePx()),
                shape(ctx.dpF(20f), Color.WHITE),
            )
            setPadding(ctx.dp(14), ctx.dp(14), ctx.dp(14), ctx.dp(14))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val next = !viewModel.uiState.value.draft.guidelinesAcknowledged
                WitHaptics.toggle(it, next)
                viewModel.setGuidelinesAcknowledged(next)
            }
        }
        val guidelinesCheckBox = FrameLayout(ctx).apply {
            addView(
                ImageView(ctx).apply {
                    id = R.id.publish_guidelines_check_icon
                    setImageResource(R.drawable.ic_check_24dp)
                    imageTintList = ColorStateList.valueOf(palette.onPrimary)
                    isVisible = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                FrameLayout.LayoutParams(ctx.dp(14), ctx.dp(14), Gravity.CENTER),
            )
        }
        val guidelinesCheckIcon = guidelinesCheckBox.findViewById<ImageView>(R.id.publish_guidelines_check_icon)
        guidelinesCard.addView(
            guidelinesCheckBox,
            LinearLayout.LayoutParams(ctx.dp(22), ctx.dp(22)).apply { topMargin = ctx.dp(2) },
        )
        val guidelinesCopy = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        guidelinesCopy.addView(
            ctx.label(getString(R.string.publish_guidelines_inline_text), 13f, 500, kit.text1).apply {
                lineHeightRatio(1.45f)
            },
            LinearLayout.LayoutParams(-1, -2),
        )
        val viewGuidelinesLink = ctx.label(
            getString(R.string.publish_guidelines_view_rules),
            12.5f,
            600,
            palette.textAccent,
        ).apply {
            minHeight = ctx.dp(36)
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener {
                WitHaptics.tick(it)
                PublishInfoSheet.show(parentFragmentManager, PublishInfoTopic.GUIDELINES)
            }
        }
        guidelinesCopy.addView(viewGuidelinesLink, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ctx.dp(2) })
        guidelinesCard.addView(
            guidelinesCopy,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.dp(12) },
        )
        column.addView(guidelinesCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(18) })

        // ══════════════════════════════════════════════════════════════════
        // 6. Sticky Bottom Action Dock（错误条 / 缺项快跳条 / 预览 + 发布）
        // ══════════════════════════════════════════════════════════════════
        val errorBanner = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val fill = ColorUtils.compositeColors(
                ColorUtils.setAlphaComponent(kit.danger, if (palette.isDark) 0x33 else 0x1E),
                palette.cardFill,
            )
            background = shape(ctx.dpF(14f), fill, ColorUtils.setAlphaComponent(kit.danger, 0x55), ctx.hairlinePx())
            setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(8), ctx.dp(10))
            isVisible = false
        }
        val errorBannerText = ctx.label("", 12.5f, 600, kit.danger).apply { lineHeightRatio(1.35f) }
        val errorDismissBtn = FrameLayout(ctx).apply {
            minimumWidth = ctx.dp(36)
            minimumHeight = ctx.dp(36)
            contentDescription = getString(R.string.publish_dismiss_error)
            isClickable = true
            isFocusable = true
            setOnClickListener { viewModel.dismissFailure() }
            addView(
                ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_close_black_24dp)
                    imageTintList = ColorStateList.valueOf(kit.danger)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                FrameLayout.LayoutParams(ctx.dp(16), ctx.dp(16), Gravity.CENTER),
            )
        }
        errorBanner.addView(errorBannerText, LinearLayout.LayoutParams(0, -2, 1f))
        errorBanner.addView(errorDismissBtn, LinearLayout.LayoutParams(ctx.dp(36), ctx.dp(36)))
        dockInner.addView(errorBanner, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dp(10) })

        val readinessScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(ctx.dp(18))
            overScrollMode = View.OVER_SCROLL_NEVER
            isVisible = false
        }
        val readinessRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        readinessScroll.addView(readinessRow)
        dockInner.addView(readinessScroll, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ctx.dp(10) })

        val dockButtonRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        lateinit var previewBtn: View
        previewBtn = kit.tonalPill(
            text = getString(R.string.publish_dock_preview),
            iconRes = R.drawable.ic_baseline_remove_red_eye_24,
            minHeightDp = 56,
        ) {
            hideSoftKeyboard(view)
            PublishArtworkPreviewDialog.show(
                fm = parentFragmentManager,
                draft = viewModel.uiState.value.draft,
                anchorView = previewBtn,
                liquidGlassQualityOrdinal = settingsProvider.current()?.liquidGlassQuality ?: 0,
            )
        }
        val publishBtn = ctx.label("", 15.5f, 600, palette.onPrimary).apply {
            id = R.id.publish_btn_submit
            pressScale()
            setOnClickListener {
                val st = viewModel.uiState.value
                if (st.isReadyToPublish) {
                    WitHaptics.selection(it)
                    viewModel.submitPublish()
                } else {
                    WitHaptics.tick(it)
                    viewModel.submitPublish()
                }
            }
        }
        dockButtonRow.addView(previewBtn, LinearLayout.LayoutParams(-2, -2))
        dockButtonRow.addView(
            publishBtn,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ctx.dp(10) },
        )
        dockInner.addView(dockButtonRow, LinearLayout.LayoutParams(-1, -2))

        // ══════════════════════════════════════════════════════════════════
        // 7. 全屏上传进度 / 成功展示层
        // ══════════════════════════════════════════════════════════════════
        val statusOverlay = PublishStatusOverlayView(
            context = ctx,
            kit = kit,
            onViewPublished = { viewModel.openPublishedWork() },
            onPublishAnother = { viewModel.resetForAnotherPublish() },
            onClose = { requireActivity().finish() },
        )
        statusHost.addView(statusOverlay, FrameLayout.LayoutParams(-1, -1))

        // ══════════════════════════════════════════════════════════════════
        // Input listeners (wired cleanly without feedback loops)
        // ══════════════════════════════════════════════════════════════════
        titleInput.doAfterTextChanged { editable ->
            val str = editable?.toString().orEmpty()
            titleClearBtn.isVisible = str.isNotEmpty()
            viewModel.updateTitle(str)
        }
        captionInput.doAfterTextChanged { editable ->
            viewModel.updateCaption(editable?.toString().orEmpty())
        }
        tagInput.doAfterTextChanged { editable ->
            val raw = editable?.toString().orEmpty()
            if (raw.endsWith(",") || raw.endsWith("，")) {
                val stripped = raw.dropLast(1)
                viewModel.updateTagQuery(stripped)
                val added = viewModel.addCustomTagFromQuery()
                if (added) {
                    WitHaptics.selection(tagInput)
                    if (!editable.isNullOrEmpty()) {
                        editable.clear()
                    }
                } else if (editable != null && editable.toString() != stripped) {
                    editable.replace(0, editable.length, stripped)
                }
                return@doAfterTextChanged
            }
            viewModel.updateTagQuery(raw)
        }
        tagInput.setOnEditorActionListener { _, actionId, event ->
            val isSubmit = actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isSubmit) {
                if (viewModel.addCustomTagFromQuery()) {
                    WitHaptics.selection(tagInput)
                }
                true
            } else {
                false
            }
        }

        // ── Smooth scroll helper for missing items ──
        fun scrollToTarget(issue: PublishReadinessIssue) {
            val targetView: View = when (issue) {
                PublishReadinessIssue.NO_IMAGES -> {
                    launchImagePicker()
                    stageHeader
                }
                PublishReadinessIssue.INVALID_IMAGE,
                PublishReadinessIssue.IMAGE_COUNT_EXCEEDED,
                PublishReadinessIssue.TOTAL_SIZE_EXCEEDED,
                -> stageHeader
                PublishReadinessIssue.TITLE_EMPTY,
                PublishReadinessIssue.TITLE_TOO_LONG,
                -> {
                    titleInput.requestFocus()
                    infoHeader
                }
                PublishReadinessIssue.CAPTION_TOO_LONG -> {
                    captionInput.requestFocus()
                    captionInput
                }
                PublishReadinessIssue.NO_TAGS,
                PublishReadinessIssue.TOO_MANY_TAGS,
                -> {
                    tagInput.requestFocus()
                    tagInputWrap
                }
                PublishReadinessIssue.GUIDELINES_NOT_ACKNOWLEDGED -> guidelinesCard
            }
            scroll.post {
                val y = relativeTopTo(targetView, column) - ctx.dp(12)
                scroll.smoothScrollTo(0, y.coerceAtLeast(0))
            }
        }

        // ── Cached render keys to prevent unnecessary view rebuilds ──
        var lastAddedTags: List<PublishTagItem>? = null
        var lastSuggestKey: SuggestRenderKey? = null
        var lastRecommendedKey: Pair<List<PublishTagItem>, Set<String>>? = null
        var lastIssuesKey: List<PublishReadinessIssue>? = null
        var lastPublishBtnStyle: PublishStudioKit.DockPrimaryButtonStyle? = null
        var lastPublishBtnLabel: String? = null
        var lastShowOverlay = false

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        val draft = state.draft
                        backCallback.isEnabled = viewModel.shouldInterceptBack()
                        clearMenuItem.isVisible = draft.hasMeaningfulContent && !state.isInputLocked

                        val showOverlay = state.stage.isInFlight || state.stage is PublishStage.Succeeded
                        if (showOverlay && !lastShowOverlay) {
                            hideSoftKeyboard(view)
                        }
                        lastShowOverlay = showOverlay
                        editorContainer.isVisible = !showOverlay
                        statusHost.isVisible = showOverlay
                        statusOverlay.render(state)

                        draftBanner.isVisible = state.hasRestorableDraft && !draft.hasMeaningfulContent

                        // 1. Artwork stage & badge
                        artworkStage.render(state)
                        when {
                            draft.media.isEmpty() ->
                                kit.styleStatusBadge(stageBadge, getString(R.string.publish_badge_required))
                            draft.media.any { !it.isValid } || draft.totalSizeBytes > PublishLimits.MAX_TOTAL_BYTES ->
                                kit.styleStatusBadge(stageBadge, getString(R.string.publish_badge_need_fix), kit.danger)
                            else ->
                                kit.styleStatusBadge(
                                    stageBadge,
                                    getString(R.string.publish_badge_images_ready, draft.media.size),
                                    kit.green,
                                )
                        }

                        // 2. Info fields
                        if (titleInput.text?.toString() != draft.title) {
                            titleInput.setText(draft.title)
                            titleInput.setSelection(draft.title.length)
                        }
                        if (captionInput.text?.toString() != draft.caption) {
                            captionInput.setText(draft.caption)
                            captionInput.setSelection(draft.caption.length)
                        }
                        if (tagInput.text?.toString() != state.tagQuery) {
                            tagInput.setText(state.tagQuery)
                            tagInput.setSelection(state.tagQuery.length)
                        }
                        titleClearBtn.isVisible = draft.title.isNotEmpty() && !state.isInputLocked
                        titleCounter.text = "${draft.title.length} / ${PublishLimits.MAX_TITLE_LENGTH}"
                        titleCounter.setTextColor(
                            if (draft.title.length > PublishLimits.MAX_TITLE_LENGTH) kit.danger else kit.text2,
                        )
                        captionCounter.text = "${draft.caption.length} / ${PublishLimits.MAX_CAPTION_LENGTH}"
                        captionCounter.setTextColor(
                            if (draft.caption.length > PublishLimits.MAX_CAPTION_LENGTH) kit.danger else kit.text2,
                        )

                        val infoReady = draft.title.trim().isNotEmpty() &&
                            draft.title.trim().length <= PublishLimits.MAX_TITLE_LENGTH &&
                            draft.tags.isNotEmpty()
                        kit.styleStatusBadge(
                            infoBadge,
                            if (infoReady) {
                                getString(R.string.publish_badge_done)
                            } else {
                                getString(R.string.publish_badge_required)
                            },
                            if (infoReady) kit.green else palette.primary,
                        )

                        kit.styleStatusBadge(
                            tagsCounterBadge,
                            "${draft.tags.size} / ${PublishLimits.MAX_TAGS}",
                            if (draft.tags.isNotEmpty()) kit.green else palette.primary,
                            neutral = draft.tags.isEmpty(),
                        )

                        // Added tags flow (diff-guarded)
                        if (lastAddedTags != draft.tags) {
                            lastAddedTags = draft.tags
                            addedTagsFlow.removeAllViews()
                            addedTagsFlow.isVisible = draft.tags.isNotEmpty()
                            draft.tags.forEach { tag ->
                                val chip = kit.addedTagChip(
                                    item = tag,
                                    removeDescription = getString(R.string.publish_tag_remove_desc, tag.name),
                                    onRemove = { viewModel.removeTag(tag.name) },
                                )
                                addedTagsFlow.addView(
                                    chip,
                                    FlexboxLayout.LayoutParams(-2, -2).apply {
                                        marginEnd = ctx.dp(6)
                                        topMargin = -ctx.dp(4)
                                        bottomMargin = -ctx.dp(4)
                                    },
                                )
                            }
                        }

                        // Tag input add CTA & autocomplete panel
                        val normalizedQuery = PublishTagNormalizer.normalize(state.tagQuery)
                        val atTagLimit = draft.tags.size >= PublishLimits.MAX_TAGS
                        tagInput.isEnabled = !state.isInputLocked && !atTagLimit
                        addTagBtn.isVisible = normalizedQuery.isNotEmpty() && !atTagLimit && !state.isInputLocked

                        val addedLower = draft.tags.mapTo(HashSet()) { it.name.lowercase() }
                        val suggestKey = SuggestRenderKey(
                            query = normalizedQuery,
                            loading = state.isLoadingSuggestions,
                            suggestions = state.tagSuggestions,
                            addedLower = addedLower,
                            atTagLimit = atTagLimit,
                        )
                        if (lastSuggestKey != suggestKey) {
                            lastSuggestKey = suggestKey
                            renderSuggestions(
                                panel = suggestPanel,
                                kit = kit,
                                query = normalizedQuery,
                                loading = state.isLoadingSuggestions,
                                suggestions = state.tagSuggestions,
                                existingTags = draft.tags,
                                atTagLimit = atTagLimit,
                            )
                        }

                        val recKey = state.recommendedTags to addedLower
                        if (lastRecommendedKey != recKey) {
                            lastRecommendedKey = recKey
                            val available = state.recommendedTags.filterNot { it.name.lowercase() in addedLower }
                            recommendedWrap.isVisible = available.isNotEmpty() && !atTagLimit
                            recommendedRow.removeAllViews()
                            available.take(12).forEachIndexed { idx, rec ->
                                val chip = kit.quickAddTagChip(rec) { viewModel.addTag(rec) }
                                recommendedRow.addView(
                                    chip,
                                    LinearLayout.LayoutParams(-2, -2).apply {
                                        if (idx > 0) marginStart = ctx.dp(6)
                                    },
                                )
                            }
                        }

                        // 3. Classification
                        workTypeSegment.select(draft.workType.ordinal)
                        ageRatingSegment.select(draft.ageRating.ordinal)
                        sexualSegment.select(
                            draft.effectiveSexualContent.ordinal,
                            locked = draft.isSexualContentLockedByRating,
                        )
                        when {
                            draft.isSexualContentLockedByRating -> {
                                sexualHintBanner.isVisible = true
                                val fill = ColorUtils.compositeColors(
                                    ColorUtils.setAlphaComponent(kit.pink, if (palette.isDark) 0x2B else 0x18),
                                    palette.cardFill,
                                )
                                sexualHintBanner.background = shape(ctx.dpF(12f), fill)
                                sexualHintBanner.setTextColor(kit.contrastText(kit.pink, fill))
                                sexualHintBanner.text = getString(R.string.publish_sexual_locked_by_r18_hint)
                            }
                            draft.sfwSexualContent == PublishSexualContent.CONTAINS -> {
                                sexualHintBanner.isVisible = true
                                val fill = ColorUtils.compositeColors(palette.alpha10, palette.cardFill)
                                sexualHintBanner.background = shape(ctx.dpF(12f), fill)
                                sexualHintBanner.setTextColor(kit.text2)
                                sexualHintBanner.text = getString(R.string.publish_sexual_sensitive_hint)
                            }
                            else -> sexualHintBanner.isVisible = false
                        }
                        aiSegment.select(draft.aiType.ordinal)

                        val ratingBadgeSeed = when (draft.ageRating) {
                            PublishAgeRating.ALL_AGES -> kit.green
                            PublishAgeRating.R18 -> kit.pink
                            PublishAgeRating.R18G -> kit.danger
                        }
                        val workTypeSummary = when (draft.workType) {
                            PublishWorkType.ILLUST -> getString(R.string.publish_work_type_illust)
                            PublishWorkType.MANGA -> getString(R.string.publish_work_type_manga)
                        }
                        val ratingSummary = workTypeSummary + " · " + when (draft.ageRating) {
                            PublishAgeRating.ALL_AGES -> getString(R.string.publish_rating_all)
                            PublishAgeRating.R18 -> "R-18"
                            PublishAgeRating.R18G -> "R-18G"
                        } + " · " + if (draft.aiType == PublishAiType.AI_GENERATED) {
                            getString(R.string.publish_ai_badge)
                        } else {
                            getString(R.string.publish_ai_human_short)
                        }
                        kit.styleStatusBadge(ratingStatusBadge, ratingSummary, ratingBadgeSeed)

                        // 4. Visibility & Advanced switches
                        visibilitySelector.select(draft.visibility)
                        if (commentsSwitch.isChecked != draft.commentsEnabled) {
                            commentsSwitch.isChecked = draft.commentsEnabled
                        }
                        if (citationSwitch.isChecked != draft.allowCitationWork) {
                            citationSwitch.isChecked = draft.allowCitationWork
                        }
                        if (tagEditSwitch.isChecked != draft.allowOthersEditTags) {
                            tagEditSwitch.isChecked = draft.allowOthersEditTags
                        }
                        if (userEventSwitch.isChecked != draft.isUserEvent) {
                            userEventSwitch.isChecked = draft.isUserEvent
                        }
                        advancedRowsHost.isVisible = state.advancedExpanded
                        val targetRot = if (state.advancedExpanded) 180f else 0f
                        if (advChevron.rotation != targetRot) {
                            if (motionEnabled()) {
                                advChevron.animate().rotation(targetRot).setDuration(180L).start()
                            } else {
                                advChevron.rotation = targetRot
                            }
                        }
                        advSummaryText.text = buildAdvancedSummary(draft)

                        // 5. Guidelines checkbox
                        val ack = draft.guidelinesAcknowledged
                        guidelinesCheckIcon.isVisible = ack
                        guidelinesCheckBox.background = if (ack) {
                            shape(ctx.dpF(7f), palette.primary)
                        } else {
                            shape(ctx.dpF(7f), Color.TRANSPARENT, kit.text2, ctx.dpF(1.5f).toInt().coerceAtLeast(1))
                        }

                        // 6. Sticky Dock
                        val failedStage = state.stage as? PublishStage.Failed
                        errorBanner.isVisible = failedStage != null
                        if (failedStage != null) {
                            errorBannerText.text = failedStage.message
                        }

                        val issues = state.issues
                        readinessScroll.isVisible = issues.isNotEmpty() && failedStage == null
                        if (lastIssuesKey != issues) {
                            lastIssuesKey = issues
                            readinessRow.removeAllViews()
                            if (issues.isNotEmpty()) {
                                readinessRow.addView(
                                    ctx.label(getString(R.string.publish_dock_missing_prefix), 12f, 500, kit.text2),
                                    LinearLayout.LayoutParams(-2, -2).apply { marginEnd = ctx.dp(6) },
                                )
                                issues.forEachIndexed { idx, issue ->
                                    val chip = kit.readinessIssueChip(issueShortLabel(issue)) {
                                        scrollToTarget(issue)
                                    }
                                    readinessRow.addView(
                                        chip,
                                        LinearLayout.LayoutParams(-2, -2).apply {
                                            if (idx > 0) marginStart = ctx.dp(6)
                                        },
                                    )
                                }
                            }
                        }

                        val dockBtnStyle = PublishStudioKit.resolveDockButtonStyle(
                            isReadyToPublish = state.isReadyToPublish,
                            hasIssues = issues.isNotEmpty(),
                        )
                        val primaryLabel = when {
                            failedStage != null && state.isReadyToPublish -> getString(R.string.publish_dock_retry)
                            state.isReadyToPublish -> getString(
                                if (draft.workType == PublishWorkType.MANGA) {
                                    R.string.publish_dock_publish_manga
                                } else {
                                    R.string.publish_dock_publish
                                },
                            )
                            issues.isNotEmpty() -> getString(R.string.publish_dock_publish_disabled, issues.size)
                            else -> getString(
                                R.string.publish_stage_inspecting,
                                state.inspectingMediaCount.coerceAtLeast(1),
                            )
                        }
                        val styleChanged = lastPublishBtnStyle != dockBtnStyle
                        if (styleChanged) {
                            lastPublishBtnStyle = dockBtnStyle
                            kit.stylePrimaryDockButton(publishBtn, dockBtnStyle)
                        }
                        if (styleChanged || lastPublishBtnLabel != primaryLabel) {
                            lastPublishBtnLabel = primaryLabel
                            publishBtn.setTextWithIcon(
                                primaryLabel,
                                if (dockBtnStyle == PublishStudioKit.DockPrimaryButtonStyle.ACTIVE) {
                                    R.drawable.ic_publish_illust_24
                                } else {
                                    null
                                },
                            )
                        }
                    }
                }

                launch {
                    viewModel.effects.collect { effect ->
                        when (effect) {
                            is PublishEffect.ScrollToIssue -> scrollToTarget(effect.issue)
                            is PublishEffect.ShowMediaRemovedUndo -> {
                                Snackbar.make(
                                    view,
                                    getString(R.string.publish_media_removed_snackbar, effect.displayName),
                                    Snackbar.LENGTH_LONG,
                                ).setAction(R.string.publish_undo) {
                                    viewModel.undoRemoveMedia()
                                }.show()
                            }
                            is PublishEffect.ShowMessage -> {
                                Toaster.showShort(getString(messageStringRes(effect.reason)))
                            }
                            is PublishEffect.OpenPublishedIllust -> openPublishedIllust(effect.illustId, effect.illust)
                            PublishEffect.CloseScreen -> requireActivity().finish()
                        }
                    }
                }
            }
        }
    }

    private fun renderSuggestions(
        panel: LinearLayout,
        kit: PublishStudioKit,
        query: String,
        loading: Boolean,
        suggestions: List<PublishTagItem>,
        existingTags: List<PublishTagItem>,
        atTagLimit: Boolean,
    ) {
        val ctx = panel.context
        panel.removeAllViews()
        if (query.isEmpty() || atTagLimit) {
            panel.isVisible = false
            return
        }
        panel.isVisible = true

        if (loading) {
            val loadingRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
            }
            loadingRow.addView(
                ProgressBar(ctx).apply {
                    indeterminateTintList = ColorStateList.valueOf(kit.palette.primary)
                },
                LinearLayout.LayoutParams(ctx.dp(16), ctx.dp(16)).apply { marginEnd = ctx.dp(8) },
            )
            loadingRow.addView(
                ctx.label(getString(R.string.publish_tag_suggest_loading), 13f, 500, kit.text2),
                LinearLayout.LayoutParams(-2, -2),
            )
            panel.addView(loadingRow)
        }

        val addedLower = existingTags.mapTo(HashSet()) { it.name.lowercase() }
        val filtered = suggestions.filterNot { it.name.lowercase() in addedLower }.take(6)

        filtered.forEach { item ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = ctx.dp(48)
                background = ctx.ripple(null, shape(ctx.dpF(12f), Color.WHITE))
                setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (viewModel.addTag(item)) {
                        WitHaptics.selection(it)
                    }
                }
            }
            val copy = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            copy.addView(ctx.label("#${item.name}", 14f, 600, kit.text1))
            if (!item.translatedName.isNullOrBlank()) {
                copy.addView(
                    ctx.label(item.translatedName, 12f, 500, kit.palette.textAccent),
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(2) },
                )
            }
            row.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
            if (item.workCount != null && item.workCount > 0) {
                row.addView(
                    ctx.label(
                        getString(R.string.publish_tag_work_count, PublishFormatters.formatWorkCount(item.workCount)),
                        11.5f,
                        500,
                        kit.text2,
                    ).apply { fontFeatureSettings = "tnum" },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = ctx.dp(8) },
                )
            }
            row.addView(
                ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_add_black_24dp)
                    imageTintList = ColorStateList.valueOf(kit.palette.textAccent)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)).apply { marginStart = ctx.dp(8) },
            )
            panel.addView(row, LinearLayout.LayoutParams(-1, -2))
        }

        val exactExists = filtered.any { it.name.equals(query, ignoreCase = true) } ||
            query.lowercase() in addedLower
        if (!exactExists) {
            val customRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = ctx.dp(46)
                background = ctx.ripple(null, shape(ctx.dpF(12f), Color.WHITE))
                setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (viewModel.addCustomTagFromQuery()) {
                        WitHaptics.selection(it)
                    }
                }
            }
            customRow.addView(
                ctx.label(getString(R.string.publish_tag_add_custom, query), 13.5f, 600, kit.palette.textAccent),
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            panel.addView(customRow, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun buildAdvancedSummary(draft: PublishDraftData): String {
        val parts = mutableListOf(
            if (draft.commentsEnabled) {
                getString(R.string.publish_adv_summary_comments_on)
            } else {
                getString(R.string.publish_adv_summary_comments_off)
            },
            if (draft.allowCitationWork) {
                getString(R.string.publish_adv_summary_citation_on)
            } else {
                getString(R.string.publish_adv_summary_citation_off)
            },
            if (draft.allowOthersEditTags) {
                getString(R.string.publish_adv_summary_tag_edit_on)
            } else {
                getString(R.string.publish_adv_summary_tag_edit_off)
            },
        )
        if (draft.isUserEvent) {
            parts += getString(R.string.publish_adv_summary_event_on)
        }
        return parts.joinToString(" · ")
    }

    private fun issueShortLabel(issue: PublishReadinessIssue): String = when (issue) {
        PublishReadinessIssue.NO_IMAGES -> getString(R.string.publish_issue_no_images)
        PublishReadinessIssue.INVALID_IMAGE -> getString(R.string.publish_issue_invalid_image)
        PublishReadinessIssue.IMAGE_COUNT_EXCEEDED -> getString(R.string.publish_issue_too_many_images)
        PublishReadinessIssue.TOTAL_SIZE_EXCEEDED -> getString(R.string.publish_issue_total_size)
        PublishReadinessIssue.TITLE_EMPTY -> getString(R.string.publish_issue_title_empty)
        PublishReadinessIssue.TITLE_TOO_LONG -> getString(R.string.publish_issue_title_long)
        PublishReadinessIssue.CAPTION_TOO_LONG -> getString(R.string.publish_issue_caption_long)
        PublishReadinessIssue.NO_TAGS -> getString(R.string.publish_issue_no_tags)
        PublishReadinessIssue.TOO_MANY_TAGS -> getString(R.string.publish_issue_too_many_tags)
        PublishReadinessIssue.GUIDELINES_NOT_ACKNOWLEDGED -> getString(R.string.publish_issue_guidelines)
    }

    private fun messageStringRes(reason: PublishMessageReason): Int = when (reason) {
        PublishMessageReason.DUPLICATE_TAG -> R.string.publish_msg_duplicate_tag
        PublishMessageReason.MAX_TAGS_REACHED -> R.string.publish_msg_max_tags
        PublishMessageReason.MAX_IMAGES_REACHED -> R.string.publish_msg_max_images
        PublishMessageReason.SOME_IMAGES_SKIPPED_DUPLICATE -> R.string.publish_msg_duplicate_images_skipped
        PublishMessageReason.DRAFT_SAVED -> R.string.publish_msg_draft_saved
        PublishMessageReason.DRAFT_RESTORED -> R.string.publish_msg_draft_restored
        PublishMessageReason.DRAFT_CLEARED -> R.string.publish_msg_draft_cleared
    }

    private fun launchImagePicker() {
        val state = viewModel.uiState.value
        if (state.isInputLocked) return
        val remaining = PublishLimits.MAX_IMAGES - state.draft.media.size
        if (remaining <= 0) {
            Toaster.showShort(R.string.publish_msg_max_images)
            return
        }
        val request = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        if (remaining == 1) {
            singlePhotoPicker.launch(request)
        } else {
            pendingPickerRemainingSlots = remaining
            multiPhotoPicker.launch(request)
        }
    }

    private fun handlePickedUris(uris: List<Uri>) {
        if (view == null || uris.isEmpty()) return
        val resolver = requireContext().contentResolver
        uris.forEach { uri ->
            runCatching {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        viewModel.addMediaUriStrings(uris.map { it.toString() })
    }

    private fun confirmClearDraft() {
        val ctx = requireContext()
        WitDialog.MessageDialogBuilder(ctx)
            .setTitle(ctx.getString(R.string.publish_clear_confirm_title))
            .setMessage(ctx.getString(R.string.publish_clear_confirm_message))
            .addAction(ctx.getString(R.string.publish_exit_keep_editing)) { d, _ -> d.dismiss() }
            .addAction(
                0,
                R.string.publish_toolbar_clear,
                WitDialogAction.ACTION_PROP_NEGATIVE,
            ) { d, _ ->
                d.dismiss()
                viewModel.clearFormDraft()
            }
            .show()
    }

    private fun openPublishedIllust(illustId: Long, illust: Illust?) {
        val ctx = requireContext()
        if (illust != null) {
            val uuid = UUID.randomUUID().toString()
            Container.get().addPageToMap(PageData(uuid, null, listOf(illust)))
            startActivity(
                Intent(ctx, VActivity::class.java).apply {
                    putExtra(Params.POSITION, 0)
                    putExtra(Params.PAGE_UUID, uuid)
                },
            )
            return
        }
        if (illustId > 0L) {
            startActivity(
                Intent(ctx, TemplateActivity::class.java).apply {
                    putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.PLAZA_OPEN_ILLUST.key)
                    putExtra(Params.ILLUST_ID, illustId)
                },
            )
        }
    }

    private fun hideSoftKeyboard(anchor: View) {
        anchor.findFocus()?.clearFocus()
        activity?.window?.let { window ->
            WindowInsetsControllerCompat(window, anchor).hide(WindowInsetsCompat.Type.ime())
        }
    }

    private fun relativeTopTo(child: View, ancestor: View): Int {
        var top = 0
        var current: View? = child
        while (current != null && current !== ancestor) {
            top += current.top
            current = current.parent as? View
        }
        return top
    }

    private data class SuggestRenderKey(
        val query: String,
        val loading: Boolean,
        val suggestions: List<PublishTagItem>,
        val addedLower: Set<String>,
        val atTagLimit: Boolean,
    )
}

/**
 * Android 原生底部弹窗 Photo Picker 策略：
 * - 单次多选上限始终受限于 [android.provider.MediaStore.getPickImagesMaxLimit]（常见为 100），
 *   严禁传入大于系统上限的 200，避免抛出 IllegalArgumentException 退化成全屏文件管理器；
 * - API 35+ 传入主题强调色前校验亮度区间 (0.05, 0.90)，过暗/过亮（如初雪白）自动回落系统动态配色。
 */
internal object PublishPhotoPickerPolicy {

    fun resolveMultiSelectMax(remainingSlots: Int, systemMaxLimit: Int): Int {
        val safeSystemMax = systemMaxLimit.coerceAtLeast(2)
        return remainingSlots.coerceIn(2, safeSystemMax)
    }

    fun resolveSafeAccentColorLong(argbColor: Int): Long? {
        val opaque = (argbColor and 0x00FFFFFF) or 0xFF000000.toInt()
        val lum = ColorUtils.calculateLuminance(opaque)
        if (lum <= 0.05 || lum >= 0.90) return null
        return opaque.toLong() and 0xFFFFFFFFL
    }
}
