package ceui.pixiv.ui.history

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.PersistableBundle
import android.text.InputType
import android.text.format.DateFormat
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.core.graphics.ColorUtils
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.databinding.DialogHistoryDeviceAccessBinding
import ceui.pixiv.db.HistoryViewer
import ceui.pixiv.witstudio.dialog.WitBottomSheet
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.button.MaterialButton
import dagger.hilt.android.AndroidEntryPoint
import java.util.Date
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@AndroidEntryPoint
class HistoryDeviceDialog : DialogFragment() {
    private val form by viewModels<HistoryDeviceViewModel>()
    private val recoveryEnabled: Boolean get() = requireArguments().getBoolean(RECOVERY)
    private val emailRecoveryEnabled: Boolean get() = requireArguments().getBoolean(EMAIL_RECOVERY)
    private var renderJob: Job? = null
    private var expandedAdminHelpScreen: HistoryDeviceScreen? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isCancelable = false
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val args = requireArguments()
        val enableSyncOnSuccess = args.getBoolean(ENABLE_SYNC)
        form.open(
            HistoryViewer(args.getLong(UID), requireNotNull(args.getString(GENERATION))),
            openEmail = args.getBoolean(OPEN_EMAIL),
            emailRecoveryEnabled = emailRecoveryEnabled,
        )
        val sheet = if (enableSyncOnSuccess) {
            WitBottomSheet(requireContext(), maxWidthDp = 480, cornerRadiusDp = 28)
        } else {
            null
        }
        val dialog = sheet ?: WitDialog.CustomDialogBuilder(requireContext())
            .setTitle(R.string.history_device_access)
            .setLayout(R.layout.dialog_history_device_access_centered)
            .create()
            .apply { window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) }
        val authorization = sheet?.let {
            DialogHistoryDeviceAccessBinding.inflate(LayoutInflater.from(it.context)).also { binding ->
                it.setSheetContent(binding.root)
                style(binding)
                styleAuthorizationEntry(binding)
            }
        }
        val content = authorization?.root ?: requireNotNull(dialog.findViewById<View>(R.id.history_device_content))
        val binding = DeviceFormViews(content)
        if (authorization == null) styleCentered(binding)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        sheet?.behavior?.isDraggable = false
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val authorizationBack = sheet?.let {
            it.onBackPressedDispatcher.addCallback(it, enabled = false) {
                if (canDismissIdleSheet(form.state.value)) dismiss()
            }
        }
        binding.historyDeviceInput.doAfterTextChanged { form.draft(it.toString()) }
        binding.historyDeviceInput.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE || !form.state.value.acceptsInput) {
                return@setOnEditorActionListener false
            }
            form.primary()
            true
        }
        binding.historyDevicePrimary.setOnClickListener {
            when (form.state.value.screen) {
                HistoryDeviceScreen.ShowPair, HistoryDeviceScreen.ShowRecovery -> copySecret()
                else -> form.primary()
            }
        }
        binding.historyDeviceSecondary.setOnClickListener {
            if (form.state.value.trusted) form.chooseEmailSetup() else form.chooseSavedRecovery()
        }
        binding.historyDeviceEmailRecovery.setOnClickListener { form.chooseEmailRecovery() }
        binding.historyDeviceAdminRecoveryToggle.apply {
            val palette = V3Palette.from(context)
            typeface = context.v3Font(600)
            setTextColor(actionColors(palette.textAccent, context.color(R.color.v3_text_3)))
            setOnClickListener {
                val state = form.state.value
                expandedAdminHelpScreen = state.screen.takeUnless { it == expandedAdminHelpScreen }
                renderAdminHelp(binding, state)
            }
        }
        binding.historyDeviceBack.setOnClickListener { form.back() }
        authorization?.historyDeviceCloseAction?.setOnClickListener {
            if (!form.state.value.busy) dismiss()
        }

        renderJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                form.state.collect { state ->
                    if (sheet != null && authorizationBack != null) {
                        val canDismiss = canDismissIdleSheet(state)
                        authorizationBack.isEnabled = canDismiss
                        val behavior = sheet.behavior
                        val dismissWasAllowed = behavior.isHideable
                        behavior.isDraggable = canDismiss
                        behavior.isHideable = canDismiss
                        if (dismissWasAllowed && !canDismiss) {
                            // An in-flight swipe can outlast the transition into an email-code step.
                            behavior.state = BottomSheetBehavior.STATE_EXPANDED
                        }
                    }
                    if (state.screen == HistoryDeviceScreen.Closed) {
                        dismissAllowingStateLoss()
                    } else {
                        if (state.screen == HistoryDeviceScreen.Complete && enableSyncOnSuccess) {
                            parentFragmentManager.setFragmentResult(ENABLE_SYNC_RESULT, args)
                        }
                        render(binding, state, authorization)
                    }
                }
            }
        }
        return dialog
    }

    override fun onDestroyView() {
        renderJob?.cancel()
        renderJob = null
        expandedAdminHelpScreen = null
        super.onDestroyView()
    }

    private fun style(binding: DialogHistoryDeviceAccessBinding) {
        val context = binding.root.context
        val palette = V3Palette.from(context)
        val toner = ColorUtils.compositeColors(palette.alpha15, palette.cardFill)
        val quiet = ColorUtils.compositeColors(palette.alpha08, palette.cardFill)
        val text = context.color(R.color.v3_text_1)
        val muted = context.color(R.color.v3_text_2)
        val round = context.dpF(15f)
        val small = context.dpF(7f)

        binding.historyDeviceIcon.background = shape(round, toner).apply {
            cornerRadii = floatArrayOf(round, round, round, round, round, round, small, small)
        }
        binding.historyDeviceIcon.imageTintList = ColorStateList.valueOf(palette.textAccent)
        binding.historyDeviceTitle.typeface = context.v3Font(700)
        ViewCompat.setAccessibilityHeading(binding.historyDeviceTitle, true)
        binding.historyDeviceDescription.typeface = context.v3Font(400)
        binding.historyDeviceInputLabel.typeface = context.v3Font(600)
        binding.historyDeviceDestination.typeface = context.v3Font(600)
        binding.historyDeviceEmailStatus.typeface = context.v3Font(400)

        binding.historyDeviceDestinationCard.background =
            shape(context.dpF(20f), palette.cardFill, palette.cardHairline, context.hairlinePx())
        binding.historyDeviceSecret.background =
            shape(context.dpF(20f), toner, palette.cardHairline, context.hairlinePx())
        binding.historyDeviceInput.background =
            shape(context.dpF(14f), palette.cardFill, palette.cardHairline, context.hairlinePx())

        binding.historyDevicePrimary.apply {
            typeface = context.v3Font(600)
            cornerRadius = context.dp(26)
            backgroundTintList = actionColors(palette.primary, quiet)
            setTextColor(actionColors(palette.onPrimary, muted))
            iconTint = textColors
            pressScale()
        }
        listOf(binding.historyDeviceSecondary, binding.historyDeviceEmailRecovery).forEach { button ->
            button.typeface = context.v3Font(600)
            button.cornerRadius = context.dp(26)
            button.backgroundTintList = actionColors(toner, quiet)
            button.setTextColor(actionColors(text, muted))
            button.iconTint = actionColors(palette.textAccent, muted)
            button.pressScale()
        }
        listOf(binding.historyDeviceBack, binding.historyDeviceCloseAction).forEach { button ->
            button.typeface = context.v3Font(600)
            button.setTextColor(actionColors(muted, context.color(R.color.v3_text_3)))
            button.pressScale()
        }
    }

    private fun styleCentered(binding: DeviceFormViews) {
        val context = binding.historyDeviceDescription.context
        val palette = V3Palette.from(context)
        val muted = context.color(R.color.v3_text_2)
        val quiet = ColorUtils.compositeColors(palette.alpha08, palette.cardFill)
        val hairline = context.hairlinePx()
        val primaryFill = colorWithContrast(palette.primary, Color.WHITE, Color.BLACK)
        val recoveryText = centeredActionText(context.color(R.color.v3_text_1), quiet)
        val disabledText = centeredActionText(muted, palette.cardFill)
        val recoveryRipple = if (ColorUtils.calculateLuminance(recoveryText) > ColorUtils.calculateLuminance(quiet)) {
            Color.BLACK
        } else {
            Color.WHITE
        }
        binding.historyDeviceDescription.typeface = context.v3Font(400)
        binding.historyDeviceDestination.typeface = context.v3Font(600)
        binding.historyDeviceEmailStatus.typeface = context.v3Font(400)
        binding.historyDeviceError.typeface = context.v3Font(400)
        binding.historyDeviceInputLabel.typeface = context.v3Font(600)
        binding.historyDeviceDestinationCard.background = shape(context.dpF(16f), quiet, palette.cardHairline, hairline)
        binding.historyDeviceSecret.background = shape(context.dpF(16f), quiet, palette.cardHairline, hairline)
        binding.historyDeviceInput.apply {
            typeface = context.v3Font(500)
            backgroundTintList = null
            background = StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_enabled, android.R.attr.state_focused),
                    shape(context.dpF(14f), palette.cardFill, palette.textAccent, hairline),
                )
                addState(intArrayOf(), shape(context.dpF(14f), palette.cardFill, palette.cardHairline, hairline))
            }
        }
        val recoveryButtons = listOf(binding.historyDeviceSecondary, binding.historyDeviceEmailRecovery)
        (recoveryButtons + binding.historyDevicePrimary).forEach { button ->
            button.typeface = context.v3Font(600)
            button.stateListAnimator = null
            button.elevation = 0f
            button.backgroundTintMode = PorterDuff.Mode.SRC_IN
            button.pressScale()
        }
        binding.historyDevicePrimary.apply {
            backgroundTintList = actionColors(primaryFill, palette.cardFill)
            setTextColor(actionColors(Color.WHITE, disabledText))
            rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(Color.BLACK, 28))
        }
        recoveryButtons.forEach { button ->
            button.backgroundTintList = actionColors(quiet, palette.cardFill)
            button.setTextColor(actionColors(recoveryText, disabledText))
            button.rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(recoveryRipple, 28))
        }
        binding.historyDeviceBack.apply {
            typeface = context.v3Font(600)
            setTextColor(actionColors(muted, context.color(R.color.v3_text_3)))
            pressScale()
        }
    }

    private fun centeredActionText(preferred: Int, background: Int): Int {
        val opaqueText = ColorUtils.compositeColors(preferred, background)
        val fallback = if (ColorUtils.calculateContrast(Color.BLACK, background) >
            ColorUtils.calculateContrast(Color.WHITE, background)
        ) {
            Color.BLACK
        } else {
            Color.WHITE
        }
        return colorWithContrast(opaqueText, background, fallback)
    }

    private fun colorWithContrast(color: Int, against: Int, fallback: Int): Int {
        if (ColorUtils.calculateContrast(color, against) >= MIN_ACTION_CONTRAST) return color
        var low = 1
        var high = 255
        while (low < high) {
            val amount = (low + high) / 2
            val mixed = ColorUtils.blendARGB(color, fallback, amount / 255f)
            if (ColorUtils.calculateContrast(mixed, against) >= MIN_ACTION_CONTRAST) {
                high = amount
            } else {
                low = amount + 1
            }
        }
        return ColorUtils.blendARGB(color, fallback, low / 255f)
    }

    private fun canDismissIdleSheet(state: HistoryDeviceState): Boolean =
        !state.busy && state.secret == null && (state.screen == HistoryDeviceScreen.Menu || state.screen == HistoryDeviceScreen.Complete)

    private fun styleAuthorizationEntry(binding: DialogHistoryDeviceAccessBinding) {
        val context = binding.root.context
        binding.historyDeviceIcon.isVisible = false
        binding.historyDeviceTitle.apply {
            setText(R.string.history_device_authorization_required)
            textSize = 22f
            updateLayoutParams<LinearLayout.LayoutParams> { marginStart = 0 }
        }
        binding.historyDeviceCloseAction.apply {
            text = null
            contentDescription = context.getString(R.string.history_device_close)
            minimumWidth = context.dp(48)
            setPaddingRelative(0, 0, 0, 0)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = 0
            iconSize = context.dp(24)
            iconTint = textColors
            setIconResource(R.drawable.ic_close_black_24dp)
        }
        binding.historyDeviceBack.apply {
            minimumWidth = context.dp(48)
            textSize = 14f
            updateLayoutParams<LinearLayout.LayoutParams> {
                width = ViewGroup.LayoutParams.WRAP_CONTENT
                gravity = Gravity.START
            }
        }
        listOf(binding.historyDeviceSecondary, binding.historyDeviceEmailRecovery).forEach { button ->
            button.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            button.insetTop = 0
            button.insetBottom = 0
        }
    }

    private fun styleRecoveryOptions(secondary: MaterialButton, email: MaterialButton) {
        val context = secondary.context
        val grouped = secondary.isVisible && email.isVisible
        val outer = context.dpF(20f)
        val inner = if (grouped) context.dpF(5f) else outer
        secondary.shapeAppearanceModel = secondary.shapeAppearanceModel.toBuilder()
            .setAllCornerSizes(outer)
            .setBottomLeftCornerSize(inner)
            .setBottomRightCornerSize(inner)
            .build()
        email.shapeAppearanceModel = email.shapeAppearanceModel.toBuilder()
            .setAllCornerSizes(outer)
            .setTopLeftCornerSize(inner)
            .setTopRightCornerSize(inner)
            .build()
        email.updateLayoutParams<ViewGroup.MarginLayoutParams> { topMargin = context.dp(if (grouped) 2 else 8) }
    }

    private fun actionColors(enabled: Int, disabled: Int): ColorStateList = ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
        intArrayOf(disabled, enabled),
    )

    private fun render(
        binding: DeviceFormViews,
        state: HistoryDeviceState,
        authorization: DialogHistoryDeviceAccessBinding?,
    ) {
        val screen = state.screen
        authorization?.historyDeviceCloseAction?.isEnabled = !state.busy
        authorization?.historyDeviceIcon?.setImageResource(
            if (screen == HistoryDeviceScreen.Complete) R.drawable.ic_check_24dp else R.drawable.ic_history_black_24dp,
        )
        binding.historyDeviceDescription.text = description(state)
        renderAdminHelp(binding, state)
        val destination = state.maskedEmail
            ?: getString(R.string.history_device_email_recorded).takeIf { state.emailAvailable == true }
        binding.historyDeviceDestinationCard.isVisible = destination != null && when (screen) {
            HistoryDeviceScreen.Menu, HistoryDeviceScreen.Email, HistoryDeviceScreen.ConfirmEmail,
            HistoryDeviceScreen.RecoverByEmail,
            -> true
            else -> false
        }
        binding.historyDeviceDestination.text = destination
        binding.historyDeviceEmailStatus.apply {
            val window = state.emailWindow
            val expiry = window?.expiresAt
            isVisible = expiry != null
            text = expiry?.let {
                val message = if (window?.canClaim == true) {
                    R.string.history_device_email_recovery_code_active
                } else {
                    R.string.history_device_email_recovery_code_locked
                }
                getString(message, DateFormat.getTimeFormat(requireContext()).format(Date(it)))
            }
        }
        binding.historyDeviceError.apply {
            isVisible = state.error != null
            state.error?.let(::setText)
        }
        binding.historyDeviceSecret.apply {
            isVisible = state.secret != null
            if (authorization != null) textSize = if (screen == HistoryDeviceScreen.ShowPair) 30f else 22f
            text = state.secret
        }
        if (binding.historyDeviceInputGroup.isVisible && !state.acceptsInput) {
            val input = binding.historyDeviceInput
            dialog?.window?.let { WindowCompat.getInsetsController(it, input).hide(WindowInsetsCompat.Type.ime()) }
            input.clearFocus()
        }
        binding.historyDeviceInputGroup.isVisible = state.acceptsInput
        binding.historyDeviceInput.apply {
            isEnabled = !state.busy
            if (state.acceptsInput) {
                val type = when (screen) {
                    HistoryDeviceScreen.EnterRecovery ->
                        InputType.TYPE_CLASS_TEXT or
                            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    else -> InputType.TYPE_CLASS_NUMBER
                }
                if (inputType != type) inputType = type
                val label = when (screen) {
                    HistoryDeviceScreen.EnterPair -> R.string.history_device_pair_label
                    HistoryDeviceScreen.EnterRecovery -> R.string.history_device_recovery_label
                    else -> R.string.history_device_mail_label
                }
                binding.historyDeviceInputLabel.setText(label)
                setHint(if (screen == HistoryDeviceScreen.EnterPair) R.string.history_device_enter_pair else label)
                if (text?.toString() != state.draft) {
                    setText(state.draft)
                    setSelection(state.draft.length)
                }
            } else if (!text.isNullOrEmpty()) {
                setText("")
            }
        }
        binding.historyDevicePrimary.apply {
            isVisible = when (screen) {
                HistoryDeviceScreen.Loading, HistoryDeviceScreen.Complete -> false
                HistoryDeviceScreen.ShowPair, HistoryDeviceScreen.ShowRecovery -> state.secret != null
                HistoryDeviceScreen.Email, HistoryDeviceScreen.RecoverByEmail -> state.emailWindow?.canClaim != false
                else -> true
            }
            isEnabled = !state.busy
            if (isVisible) setText(if (state.busy) R.string.history_device_wait else actionLabel(state))
        }
        authorization?.historyDevicePrimary?.setIconResource(
            if (!state.busy && (screen == HistoryDeviceScreen.ShowPair || screen == HistoryDeviceScreen.ShowRecovery)) {
                R.drawable.baseline_content_copy_24
            } else {
                0
            },
        )
        binding.historyDeviceSecondary.apply {
            isVisible = screen == HistoryDeviceScreen.Menu &&
                (if (state.trusted) emailRecoveryEnabled else recoveryEnabled)
            isEnabled = !state.busy
            setText(if (state.trusted) R.string.history_device_bind_email else R.string.history_device_restore)
        }
        binding.historyDeviceEmailRecovery.apply {
            isVisible = screen == HistoryDeviceScreen.Menu && emailRecoveryEnabled
            isEnabled = !state.busy
        }
        if (screen == HistoryDeviceScreen.Menu) {
            styleRecoveryOptions(binding.historyDeviceSecondary, binding.historyDeviceEmailRecovery)
        }
        binding.historyDeviceBack.apply {
            isVisible = authorization == null || (screen != HistoryDeviceScreen.Menu && screen != HistoryDeviceScreen.Loading)
            isEnabled = !state.busy
            setText(
                when (screen) {
                    HistoryDeviceScreen.Loading, HistoryDeviceScreen.Menu -> R.string.history_device_close
                    HistoryDeviceScreen.ShowRecovery, HistoryDeviceScreen.Complete -> R.string.history_device_done
                    else -> R.string.history_device_back
                },
            )
        }
    }

    private fun renderAdminHelp(binding: DeviceFormViews, state: HistoryDeviceState) {
        val showHelp = recoveryEnabled && !state.trusted && when (state.screen) {
            HistoryDeviceScreen.Menu, HistoryDeviceScreen.EnterRecovery -> true
            HistoryDeviceScreen.RecoverByEmail -> state.emailWindow?.canClaim == false || when (state.error) {
                R.string.history_device_rate_limited,
                R.string.history_device_email_recovery_verify_binding,
                R.string.history_device_email_recovery_send_failed,
                R.string.history_device_recovery_email_unavailable,
                R.string.history_device_unavailable,
                -> true
                else -> false
            }
            else -> false
        }
        if (!showHelp || expandedAdminHelpScreen != state.screen) expandedAdminHelpScreen = null
        val expanded = expandedAdminHelpScreen != null
        binding.historyDeviceAdminRecoveryToggle.apply {
            isVisible = showHelp
            isEnabled = !state.busy
            setText(if (expanded) R.string.v3_desc_collapse else R.string.history_device_admin_recovery_toggle)
        }
        binding.historyDeviceAdminRecoveryHint.apply {
            isVisible = expanded
            text = if (expanded) {
                getString(R.string.history_device_admin_recovery_hint, requireArguments().getLong(UID).toString())
            } else {
                null
            }
        }
    }

    private fun description(state: HistoryDeviceState): String = when (state.screen) {
        HistoryDeviceScreen.Loading -> getString(R.string.history_device_wait)
        HistoryDeviceScreen.Menu -> getString(
            when {
                state.trusted && emailRecoveryEnabled -> R.string.history_device_trusted
                state.trusted -> R.string.history_device_trusted_pair_only
                recoveryEnabled && emailRecoveryEnabled -> R.string.history_device_untrusted
                else -> R.string.history_device_untrusted_pair_only
            },
        )
        HistoryDeviceScreen.EnterPair -> getString(R.string.history_device_pair_input)
        HistoryDeviceScreen.ShowPair -> getString(
            R.string.history_device_pair_result,
            DateFormat.getTimeFormat(requireContext()).format(Date(requireNotNull(state.expiresAt))),
        )
        HistoryDeviceScreen.Email -> getString(R.string.history_device_recovery_email_destination)
        HistoryDeviceScreen.ConfirmEmail -> getString(R.string.history_device_confirm_email_message)
        HistoryDeviceScreen.ShowRecovery -> getString(R.string.history_device_recovery_code_message)
        HistoryDeviceScreen.EnterRecovery -> getString(R.string.history_device_enter_recovery)
        HistoryDeviceScreen.RecoverByEmail -> getString(R.string.history_device_email_recovery_message)
        HistoryDeviceScreen.Complete -> getString(
            if (form.syncEnabled) R.string.history_device_ready else R.string.history_device_ready_enable_sync,
        )
        HistoryDeviceScreen.Closed -> ""
    }

    private fun actionLabel(state: HistoryDeviceState): Int = when (state.screen) {
        HistoryDeviceScreen.Menu ->
            if (state.trusted) R.string.history_device_generate_pair else R.string.history_device_enter_pair
        HistoryDeviceScreen.EnterPair -> R.string.history_device_pair_action
        HistoryDeviceScreen.ShowPair -> R.string.history_device_copy_pair
        HistoryDeviceScreen.Email -> if (state.emailCodeExpired) {
            R.string.history_device_email_recovery_resend
        } else {
            R.string.history_device_send_mail
        }
        HistoryDeviceScreen.ConfirmEmail -> R.string.history_device_confirm_email
        HistoryDeviceScreen.ShowRecovery -> R.string.history_device_copy_recovery
        HistoryDeviceScreen.EnterRecovery -> R.string.history_device_restore_action
        HistoryDeviceScreen.RecoverByEmail -> when {
            state.emailWindow?.canClaim == true -> R.string.history_device_restore_action
            state.emailCodeExpired -> R.string.history_device_email_recovery_resend
            else -> R.string.history_device_send_mail
        }
        else -> R.string.history_device_done
    }

    private fun copySecret() {
        if (!form.canCopy()) return
        val secret = form.state.value.secret ?: return
        val clipboard = requireContext().getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText(getString(R.string.history_device_access), secret)
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        clipboard.setPrimaryClip(clip)
        Toast.makeText(requireContext(), R.string.history_device_copied, Toast.LENGTH_SHORT).show()
    }

    private class DeviceFormViews(root: View) {
        val historyDeviceDescription: TextView = ViewCompat.requireViewById(root, R.id.history_device_description)
        val historyDeviceAdminRecoveryToggle: MaterialButton =
            ViewCompat.requireViewById(root, R.id.history_device_admin_recovery_toggle)
        val historyDeviceAdminRecoveryHint: TextView =
            ViewCompat.requireViewById(root, R.id.history_device_admin_recovery_hint)
        val historyDeviceDestinationCard: View = ViewCompat.requireViewById(root, R.id.history_device_destination_card)
        val historyDeviceDestination: TextView = ViewCompat.requireViewById(root, R.id.history_device_destination)
        val historyDeviceEmailStatus: TextView = ViewCompat.requireViewById(root, R.id.history_device_email_status)
        val historyDeviceError: TextView = ViewCompat.requireViewById(root, R.id.history_device_error)
        val historyDeviceSecret: TextView = ViewCompat.requireViewById(root, R.id.history_device_secret)
        val historyDeviceInputGroup: View = ViewCompat.requireViewById(root, R.id.history_device_input_group)
        val historyDeviceInput: EditText = ViewCompat.requireViewById(root, R.id.history_device_input)
        val historyDeviceInputLabel: TextView = ViewCompat.requireViewById(root, R.id.history_device_input_label)
        val historyDevicePrimary: MaterialButton = ViewCompat.requireViewById(root, R.id.history_device_primary)
        val historyDeviceSecondary: MaterialButton = ViewCompat.requireViewById(root, R.id.history_device_secondary)
        val historyDeviceEmailRecovery: MaterialButton = ViewCompat.requireViewById(root, R.id.history_device_email_recovery)
        val historyDeviceBack: TextView = ViewCompat.requireViewById(root, R.id.history_device_back)
    }

    companion object {
        const val TAG = "history-device-access"
        private const val MIN_ACTION_CONTRAST = 4.5
        internal const val ENABLE_SYNC_RESULT = "history-device-enable-sync"
        private const val ENABLE_SYNC = "enable_sync_on_success"
        private const val UID = "viewer_uid"
        private const val GENERATION = "viewer_generation"
        private const val RECOVERY = "recovery_enabled"
        private const val EMAIL_RECOVERY = "email_recovery_enabled"
        private const val OPEN_EMAIL = "open_email_recovery"

        internal fun resultViewer(result: Bundle): HistoryViewer? =
            result.getString(GENERATION)?.let { HistoryViewer(result.getLong(UID), it) }

        fun newInstance(
            viewer: HistoryViewer,
            recovery: Boolean,
            emailRecovery: Boolean = false,
            enableSyncOnSuccess: Boolean = false,
            openEmailRecovery: Boolean = false,
        ): HistoryDeviceDialog =
            HistoryDeviceDialog().apply {
                arguments = bundleOf(
                    UID to viewer.uid,
                    GENERATION to viewer.generation,
                    RECOVERY to recovery,
                    EMAIL_RECOVERY to emailRecovery,
                    ENABLE_SYNC to enableSyncOnSuccess,
                    OPEN_EMAIL to openEmailRecovery,
                )
            }
    }
}
