package ceui.pixiv.ui.artlist

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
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
import androidx.core.view.isVisible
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
import ceui.pixiv.witstudio.theme.*
import com.bumptech.glide.Glide
import java.io.File
import kotlinx.coroutines.launch

class ArtlistEditorFragment : Fragment(R.layout.fragment_artlist_editor) {
    private val model: ArtlistEditorModel by viewModels()

    private val pickCover =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (view == null || uri == null) return@registerForActivityResult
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

        parentFragmentManager.setFragmentResultListener(
            ArtlistCoverCropDialogFragment.REQUEST_KEY,
            viewLifecycleOwner,
        ) { _, bundle ->
            val path = bundle.getString(ArtlistCoverCropDialogFragment.RESULT_CROPPED_PATH)
            if (!path.isNullOrBlank()) {
                model.setCroppedCover(path)
            }
        }

        fun openCoverPicker() {
            if (model.state.value.loading || model.state.value.saving) return
            MediaHttpTransport.prewarm()
            pickCover.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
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
                    name.isEnabled = interactive
                    description.isEnabled = interactive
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
}
