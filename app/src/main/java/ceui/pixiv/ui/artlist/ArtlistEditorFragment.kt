package ceui.pixiv.ui.artlist

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.utils.Common
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.shaftapi.MediaHttpTransport
import ceui.pixiv.ui.v3.setupV3Toolbar
import ceui.pixiv.witstudio.dialog.WitBottomSheet
import ceui.pixiv.witstudio.theme.*
import com.bumptech.glide.Glide
import java.io.File
import kotlinx.coroutines.launch

class ArtlistEditorFragment : Fragment(R.layout.fragment_artlist_editor) {
    private val model: ArtlistEditorModel by viewModels()
    private var coverSourceSheet: WitBottomSheet? = null
    private var groupAssignSheet: ArtlistGroupAssignSheet? = null

    private val pickCover =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (view == null || uri == null || parentFragmentManager.isStateSaved) return@registerForActivityResult
            if (parentFragmentManager.findFragmentByTag(ArtlistCoverCropDialogFragment.TAG) != null) {
                return@registerForActivityResult
            }
            ArtlistCoverCropDialogFragment.newInstance(uri)
                .show(parentFragmentManager, ArtlistCoverCropDialogFragment.TAG)
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val context = requireContext()
        val palette = V3Palette.from(context)
        val fields = view.findViewById<LinearLayout>(R.id.artlist_editor_fields)
        val scroll = view.findViewById<View>(R.id.artlist_editor_scroll)
        setupV3Toolbar(view, getString(if (model.listId > 0) R.string.artlist_edit else R.string.artlist_create), scroll)
        scroll.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = minOf(right - left, context.dp(720))
            if (fields.layoutParams.width != width) {
                fields.layoutParams = FrameLayout.LayoutParams(width, -2, Gravity.CENTER_HORIZONTAL)
            }
        }

        fun launchGalleryPicker() {
            if (model.state.value.loading || model.state.value.saving) return
            MediaHttpTransport.prewarm()
            pickCover.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }

        fun openWorkCoverPicker(workCount: Int) {
            if (model.state.value.loading || model.state.value.saving) return
            if (parentFragmentManager.isStateSaved) return
            if (parentFragmentManager.findFragmentByTag(ArtlistWorkCoverPickerDialogFragment.TAG) != null) return
            MediaHttpTransport.prewarm()
            ArtlistWorkCoverPickerDialogFragment.newInstance(
                listId = model.listId,
                uid = model.editorUid,
                expectedWorkCount = workCount,
            ).show(parentFragmentManager, ArtlistWorkCoverPickerDialogFragment.TAG)
        }

        parentFragmentManager.setFragmentResultListener(
            ArtlistCoverCropDialogFragment.REQUEST_KEY,
            viewLifecycleOwner,
        ) { _, bundle ->
            val path = bundle.getString(ArtlistCoverCropDialogFragment.RESULT_CROPPED_PATH)
            if (!path.isNullOrBlank()) {
                model.setCroppedCover(path)
            }
        }

        parentFragmentManager.setFragmentResultListener(
            ArtlistWorkCoverPickerDialogFragment.REQUEST_KEY,
            viewLifecycleOwner,
        ) { _, bundle ->
            if (bundle.getBoolean(ArtlistWorkCoverPickerDialogFragment.RESULT_OPEN_GALLERY, false)) {
                launchGalleryPicker()
                return@setFragmentResultListener
            }
            val path = bundle.getString(ArtlistWorkCoverPickerDialogFragment.RESULT_CROPPED_PATH)
            if (!path.isNullOrBlank()) {
                model.setCroppedCover(path)
            }
        }

        fun openCoverPicker() {
            val current = model.state.value
            if (current.loading || current.saving) return
            if (model.listId > 0L && current.workCount > 0) {
                showCoverSourceSheet(
                    context = context,
                    workCount = current.workCount,
                    onPickFromWorks = { openWorkCoverPicker(current.workCount) },
                    onPickFromGallery = { launchGalleryPicker() },
                )
            } else {
                launchGalleryPicker()
            }
        }

        fun add(child: View, gap: Int = 16) =
            fields.addView(child, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(gap) })

        add(
            context.label(getString(R.string.artlist_public_hint), 14f, 400, context.color(R.color.v3_text_2))
                .apply { lineHeightRatio(1.5f) },
            0,
        )

        // ── Cover section (1:1 cropped custom cover, optional; falls back to existing work cover) ──
        add(context.label(getString(R.string.artlist_cover), 18f, 600, context.color(R.color.v3_text_1)), 24)
        val coverCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = context.card()
            setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(16))
        }
        val coverFrame = FrameLayout(context).apply {
            background = shape(
                context.dpF(17f),
                context.color(R.color.v3_surface_2),
                palette.cardHairline,
                context.hairlinePx(),
            )
            clipToOutline = true
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.artlist_cover_choose)
            pressScale()
            setOnClickListener { openCoverPicker() }
        }
        val coverPreview = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val coverPlaceholderIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_collections_black_24dp)
            imageTintList = ColorStateList.valueOf(context.color(R.color.v3_text_2))
            alpha = 0.55f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val coverUploadBadge = context.label("", 11f, 600, palette.onPrimary).apply {
            gravity = Gravity.CENTER
            setBackgroundColor(palette.primary)
            isVisible = false
        }
        coverFrame.addView(coverPreview, FrameLayout.LayoutParams(-1, -1))
        coverFrame.addView(coverPlaceholderIcon, FrameLayout.LayoutParams(context.dp(28), context.dp(28), Gravity.CENTER))
        coverFrame.addView(coverUploadBadge, FrameLayout.LayoutParams(-1, context.dp(24), Gravity.BOTTOM))

        val coverControls = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val coverHint = context.label(
            getString(R.string.artlist_cover_default_hint),
            13f,
            400,
            context.color(R.color.v3_text_2),
        ).apply {
            lineHeightRatio(1.45f)
        }
        val chooseCoverButton = context.artlistButton(getString(R.string.artlist_cover_choose), primary = false) {
            openCoverPicker()
        }
        val restoreDefaultButton = context.label(
            getString(R.string.artlist_cover_restore_default),
            13f,
            600,
            context.color(R.color.v3_text_2),
        ).apply {
            gravity = Gravity.CENTER
            minHeight = context.dp(48)
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
            background = context.ripple(
                shape(context.dpF(999f), Color.TRANSPARENT),
                shape(context.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            isVisible = false
            pressScale()
            setOnClickListener { model.restoreDefaultCover() }
        }
        coverControls.addView(coverHint, LinearLayout.LayoutParams(-1, -2))
        coverControls.addView(
            chooseCoverButton,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) },
        )
        coverControls.addView(
            restoreDefaultButton,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(4) },
        )

        coverCard.addView(coverFrame, LinearLayout.LayoutParams(context.dp(96), context.dp(96)))
        coverCard.addView(
            coverControls,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(16) },
        )
        add(coverCard, 10)

        // ── Name & Description fields ──
        add(context.label(getString(R.string.artlist_name), 18f, 600, context.color(R.color.v3_text_1)), 28)
        val name = EditText(context).apply {
            hint = getString(R.string.artlist_name_hint)
            setText(model.name)
            textSize = 17f
            typeface = context.v3Font(500)
            setTextColor(context.color(R.color.v3_text_1))
            setHintTextColor(context.color(R.color.v3_text_2))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(InputFilter.LengthFilter(120))
            minHeight = context.dp(56)
            setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(16))
            background = context.card()
            doAfterTextChanged { model.name = it?.toString().orEmpty() }
        }
        add(name, 10)

        add(context.label(getString(R.string.artlist_description), 18f, 600, context.color(R.color.v3_text_1)), 28)
        val description = EditText(context).apply {
            hint = getString(R.string.artlist_description_hint)
            setText(model.description)
            textSize = 15f
            typeface = context.v3Font(400)
            setTextColor(context.color(R.color.v3_text_1))
            setHintTextColor(context.color(R.color.v3_text_2))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(InputFilter.LengthFilter(2000))
            minLines = 5
            gravity = Gravity.TOP
            setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(16))
            background = context.card()
            doAfterTextChanged { model.description = it?.toString().orEmpty() }
        }
        add(description, 10)

        // ── Content Rating (SFW vs NSFW) & Optional Personal Group ──
        add(context.label(getString(R.string.artlist_editor_rating_section), 18f, 600, context.color(R.color.v3_text_1)), 28)
        val ratingSelector = ArtlistRatingSelectorView(
            context = context,
            sfwTitle = getString(R.string.artlist_editor_rating_sfw_title),
            sfwDesc = getString(R.string.artlist_editor_rating_sfw_desc),
            nsfwTitle = getString(R.string.artlist_editor_rating_nsfw_title),
            nsfwDesc = getString(R.string.artlist_editor_rating_nsfw_desc),
            initialNsfw = model.state.value.isNsfw,
        ) { selectedNsfw ->
            model.setIsNsfw(selectedNsfw)
        }
        add(ratingSelector, 10)

        add(context.label(getString(R.string.artlist_editor_group_section), 18f, 600, context.color(R.color.v3_text_1)), 28)
        val groupIconHost = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(palette.alpha15)
                val r = context.dpF(13f)
                val cut = context.dpF(5f)
                cornerRadii = floatArrayOf(r, r, r, r, cut, cut, r, r)
            }
        }
        val groupIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_local_folder)
            imageTintList = ColorStateList.valueOf(palette.textAccent)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        groupIconHost.addView(groupIcon, FrameLayout.LayoutParams(context.dp(20), context.dp(20), Gravity.CENTER))
        val groupNameView = context.label(getString(R.string.artlist_group_ungrouped), 15.5f, 600, context.color(R.color.v3_text_1)).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val groupSubView = context.label(getString(R.string.artlist_editor_group_hint), 12.5f, 400, context.color(R.color.v3_text_2)).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val groupNsfwChip = context.label(
            getString(R.string.artlist_badge_nsfw),
            10f,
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
            isVisible = false
        }
        val groupChevron = ImageView(context).apply {
            setImageResource(R.drawable.ic_v3_chevron_24)
            imageTintList = ColorStateList.valueOf(context.color(R.color.v3_text_2))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val groupCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(64)
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
            background = context.ripple(context.card(22), shape(context.dpF(22f), Color.WHITE))
            isClickable = true
            isFocusable = true
            pressScale(0.98f)
            addView(groupIconHost, LinearLayout.LayoutParams(context.dp(40), context.dp(40)))
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(groupNameView, LinearLayout.LayoutParams(-1, -2))
                addView(groupSubView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(2) })
            }
            addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(12); marginEnd = context.dp(8) })
            addView(groupNsfwChip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = context.dp(6) })
            addView(groupChevron, LinearLayout.LayoutParams(context.dp(20), context.dp(20)))
            setOnClickListener {
                val cur = model.state.value
                if (cur.loading || cur.saving) return@setOnClickListener
                groupAssignSheet?.dismiss()
                groupAssignSheet = showArtlistGroupAssignSheet(
                    context = context,
                    targetList = null,
                    currentGroupId = cur.groupId,
                    groups = cur.availableGroups,
                    onSelectGroup = { picked -> model.setSelectedGroup(picked) },
                    onCreateGroup = { newName, newNsfw, onCreated, onErr ->
                        model.createGroupAndSelect(newName, newNsfw, onCreated, onErr)
                    },
                )
            }
        }
        add(groupCard, 10)
        model.loadAvailableGroups()

        val error = context.label("", 14f, 400, context.color(R.color.v3_danger)).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            lineHeightRatio(1.5f)
        }
        add(error)

        val save = context.artlistButton(getString(R.string.artlist_save_changes), true) {
            model.save(context.applicationContext.contentResolver)
        }
        add(save)

        var renderedCoverKey: Any? = Unit
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.state.collect { state ->
                    if (name.text.toString() != model.name) name.setText(model.name)
                    if (description.text.toString() != model.description) description.setText(model.description)

                    val interactive = !state.loading && !state.saving
                    groupAssignSheet?.render(state.availableGroups)
                    name.isEnabled = interactive
                    description.isEnabled = interactive
                    ratingSelector.setInteractive(interactive)
                    ratingSelector.setNsfw(state.isNsfw)
                    groupCard.isEnabled = interactive
                    groupCard.alpha = if (interactive) 1f else 0.58f
                    val groupDisplayName = state.groupName?.takeIf { it.isNotBlank() }
                    groupNameView.text = groupDisplayName ?: getString(R.string.artlist_group_ungrouped)
                    groupNsfwChip.isVisible = groupDisplayName != null && state.groupNsfw
                    val iconTint = if (groupDisplayName != null && state.groupNsfw) {
                        ArtlistRoseAccent.textColor(palette)
                    } else {
                        palette.textAccent
                    }
                    val iconFill = if (groupDisplayName != null && state.groupNsfw) {
                        ArtlistRoseAccent.badgeFill(palette)
                    } else {
                        palette.alpha15
                    }
                    (groupIconHost.background as? GradientDrawable)?.setColor(iconFill)
                    groupIcon.imageTintList = ColorStateList.valueOf(iconTint)
                    coverFrame.isEnabled = interactive
                    chooseCoverButton.isEnabled = interactive
                    restoreDefaultButton.isEnabled = interactive
                    save.isEnabled = interactive

                    val hasCustom = state.hasCustomCover
                    coverHint.setText(
                        if (hasCustom) R.string.artlist_cover_custom_hint else R.string.artlist_cover_default_hint,
                    )
                    chooseCoverButton.setText(
                        if (hasCustom) R.string.artlist_cover_change else R.string.artlist_cover_choose,
                    )
                    coverFrame.contentDescription = getString(
                        if (hasCustom) R.string.artlist_cover_change else R.string.artlist_cover_choose,
                    )
                    restoreDefaultButton.isVisible = hasCustom

                    val uploadProgress = state.uploadProgress
                    coverUploadBadge.isVisible = state.saving && uploadProgress != null
                    if (uploadProgress != null) {
                        coverUploadBadge.text = "$uploadProgress%"
                    }

                    save.text = when {
                        state.saving && uploadProgress != null ->
                            getString(R.string.artlist_cover_uploading, uploadProgress)
                        state.saving -> getString(R.string.artlist_saving)
                        else -> getString(R.string.artlist_save_changes)
                    }

                    val coverModel: Any? = when {
                        state.localCoverPath != null -> File(state.localCoverPath)
                        !state.coverCleared && state.serverCoverImage != null &&
                            state.serverCoverImage.previewUrl.isNotBlank() ->
                            ArtlistCoverMediaUrl(state.serverCoverImage, preview = true)
                        else -> artlistCoverUrl(state.fallbackCover)?.let(GlideUtil::getUrl)
                    }
                    val coverKey: Any? = when (coverModel) {
                        is File -> "file:${coverModel.absolutePath}"
                        is ArtlistCoverMediaUrl -> "media:${coverModel.cacheKey}:${coverModel.toStringUrl()}"
                        else -> coverModel?.toString()
                    }
                    if (coverKey != renderedCoverKey) {
                        renderedCoverKey = coverKey
                        coverPlaceholderIcon.isVisible = coverModel == null
                        if (coverModel != null) {
                            Glide.with(this@ArtlistEditorFragment)
                                .load(coverModel)
                                .centerCrop()
                                .placeholder(ColorDrawable(context.color(R.color.v3_surface_2)))
                                .into(coverPreview)
                        } else {
                            Glide.with(this@ArtlistEditorFragment).clear(coverPreview)
                            coverPreview.setImageDrawable(null)
                        }
                    }

                    error.text = state.error
                    error.isVisible = state.error != null

                    state.completed?.let { item ->
                        model.consumeResult()
                        Common.showToast(R.string.artlist_operation_done)
                        if (model.listId == 0L && arguments?.getBoolean(ArtlistNavigation.RETURN_TO_PICKER) != true) {
                            ArtlistNavigation.open(context, item.id)
                        }
                        requireActivity().finish()
                    }
                }
            }
        }
        MediaHttpTransport.prewarm()
    }

    override fun onDestroyView() {
        coverSourceSheet?.dismiss()
        coverSourceSheet = null
        groupAssignSheet?.dismiss()
        groupAssignSheet = null
        super.onDestroyView()
    }

    private fun showCoverSourceSheet(
        context: Context,
        workCount: Int,
        onPickFromWorks: () -> Unit,
        onPickFromGallery: () -> Unit,
    ) {
        coverSourceSheet?.dismiss()
        val palette = V3Palette.from(context)
        val sheet = WitBottomSheet(context, maxWidthDp = 640, cornerRadiusDp = 28, showDragHandle = true)
        val bgColor = context.color(R.color.v3_bg)
        var picked = false

        fun buildOptionCard(
            iconRes: Int,
            title: String,
            subtitle: String,
            featured: Boolean,
            onClick: () -> Unit,
        ): View {
            val fill = if (featured) {
                ColorUtils.compositeColors(palette.alpha10, bgColor)
            } else {
                palette.cardFill
            }
            val stroke = if (featured) palette.alpha30 else palette.cardHairline
            val iconFill = if (featured) palette.alpha20 else context.color(R.color.v3_surface_2)
            val iconTint = if (featured) palette.textAccent else context.color(R.color.v3_text_1)
            val chevronTint = if (featured) palette.textAccent else context.color(R.color.v3_text_2)

            return LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = context.dp(72)
                setPadding(context.dp(16), context.dp(14), context.dp(14), context.dp(14))
                background = context.ripple(
                    shape(context.dpF(20f), fill, stroke, context.hairlinePx()),
                    shape(context.dpF(20f), Color.WHITE),
                )
                isClickable = true
                isFocusable = true
                pressScale()

                val iconHost = FrameLayout(context).apply {
                    background = GradientDrawable().apply {
                        setColor(iconFill)
                        val r = context.dpF(15f)
                        val cut = context.dpF(6f)
                        cornerRadii = floatArrayOf(r, r, r, r, cut, cut, r, r)
                    }
                    addView(
                        ImageView(context).apply {
                            setImageResource(iconRes)
                            imageTintList = ColorStateList.valueOf(iconTint)
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        },
                        FrameLayout.LayoutParams(context.dp(22), context.dp(22), Gravity.CENTER),
                    )
                }

                val textCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(
                        context.label(title, 15f, 600, context.color(R.color.v3_text_1)).apply {
                            lineHeightRatio(1.35f)
                        },
                    )
                    addView(
                        context.label(subtitle, 12.5f, 400, context.color(R.color.v3_text_2)).apply {
                            lineHeightRatio(1.4f)
                            fontFeatureSettings = "tnum"
                        },
                        LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(3) },
                    )
                }

                val chevron = ImageView(context).apply {
                    setImageResource(R.drawable.ic_v3_chevron_24)
                    imageTintList = ColorStateList.valueOf(chevronTint)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }

                addView(iconHost, LinearLayout.LayoutParams(context.dp(44), context.dp(44)))
                addView(
                    textCol,
                    LinearLayout.LayoutParams(0, -2, 1f).apply {
                        marginStart = context.dp(14)
                        marginEnd = context.dp(10)
                    },
                )
                addView(chevron, LinearLayout.LayoutParams(context.dp(20), context.dp(20)))
                setOnClickListener {
                    if (picked) return@setOnClickListener
                    picked = true
                    sheet.dismiss()
                    onClick()
                }
            }
        }

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(6), context.dp(20), context.dp(20))

            addView(
                context.label(
                    getString(R.string.artlist_cover_source_title),
                    20f,
                    700,
                    context.color(R.color.v3_text_1),
                ).apply {
                    ViewCompat.setAccessibilityHeading(this, true)
                },
            )
            addView(
                context.label(
                    getString(R.string.artlist_cover_source_subtitle),
                    13f,
                    400,
                    context.color(R.color.v3_text_2),
                ).apply {
                    lineHeightRatio(1.45f)
                },
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = context.dp(6)
                    bottomMargin = context.dp(16)
                },
            )

            addView(
                buildOptionCard(
                    iconRes = R.drawable.ic_collections_black_24dp,
                    title = getString(R.string.artlist_cover_source_works_title),
                    subtitle = getString(R.string.artlist_cover_source_works_subtitle, workCount),
                    featured = true,
                    onClick = onPickFromWorks,
                ),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(10) },
            )
            addView(
                buildOptionCard(
                    iconRes = R.drawable.ic_setcat_photo,
                    title = getString(R.string.artlist_cover_source_gallery_title),
                    subtitle = getString(R.string.artlist_cover_source_gallery_subtitle),
                    featured = false,
                    onClick = onPickFromGallery,
                ),
                LinearLayout.LayoutParams(-1, -2),
            )
        }

        val scroll = NestedScrollView(context).apply {
            isFillViewport = true
            addView(content)
        }
        sheet.setSheetContent(scroll)
        sheet.setOnDismissListener {
            if (coverSourceSheet === sheet) {
                coverSourceSheet = null
            }
        }
        coverSourceSheet = sheet
        sheet.show()
    }
}
