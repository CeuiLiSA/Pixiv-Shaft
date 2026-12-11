package ceui.pixiv.qrlogin

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.databinding.FragmentQrLoginScanBinding
import ceui.lisa.utils.GlideUtil
import ceui.pixiv.qrlogin.QrLoginViewModel.InputMode
import ceui.pixiv.qrlogin.QrLoginViewModel.Phase
import ceui.pixiv.qrlogin.QrLoginViewModel.UiState
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.v3.setupV3Toolbar
import ceui.pixiv.utils.hideKeyboard
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.iconTile
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pillButton
import ceui.pixiv.witstudio.theme.shape
import com.bumptech.glide.Glide
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.shape.ShapeAppearanceModel
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/**
 * 已登录 Android 端扫码 / PIN 登录页面（V3 设置/表单配方）：
 * 支持「扫描二维码」与「输入 8 位 PIN 码」双入口 → 确认设备与账号 →
 * P-256 ECDH + AES-256-GCM 端到端加密回传登录态（后台静默联动云同步）。
 */
@AndroidEntryPoint
class QrLoginScanFragment : Fragment(R.layout.fragment_qr_login_scan) {

    private val binding by viewBinding(FragmentQrLoginScanBinding::bind)
    private val viewModel by viewModels<QrLoginViewModel>()

    private var camera: BarcodeView? = null
    private var rendered: UiState? = null

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            viewModel.onCameraPermissionResult(granted)
        }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            when (viewModel.state.value.phase) {
                Phase.CONFIRM, Phase.ERROR -> viewModel.cancelAndReturnToInput(hasCameraPermission())
                else -> Unit
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupV3Toolbar(binding.root, getString(R.string.qr_login_title), binding.scrollView)
        constrainContentWidth()
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback)

        if (hasCameraPermission()) {
            viewModel.onCameraPermissionResult(true)
        } else if (!viewModel.askedCameraOnce && viewModel.state.value.phase == Phase.INPUT) {
            viewModel.askedCameraOnce = true
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect(::render)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.onCameraPermissionResult(hasCameraPermission())
        camera?.resume()
    }

    override fun onPause() {
        camera?.pause()
        super.onPause()
    }

    override fun onDestroyView() {
        releaseCamera()
        rendered = null
        super.onDestroyView()
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestCameraPermission() {
        if (hasCameraPermission()) {
            viewModel.onCameraPermissionResult(true)
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun constrainContentWidth() {
        val density = resources.displayMetrics.density
        val maxPx = (720f * density).toInt()
        if (resources.displayMetrics.widthPixels > maxPx) {
            val lp = binding.qrContent.layoutParams
            lp.width = maxPx
            binding.qrContent.layoutParams = lp
        }
    }

    private fun releaseCamera() {
        camera?.stopDecoding()
        camera?.pause()
        camera = null
    }

    private fun render(state: UiState) {
        val previous = rendered
        rendered = state
        if (previous == state) return

        // 在 PIN 输入页仅更新输入文本与提交按钮可用态，绝不重建 EditText 打断键盘与光标。
        if (previous != null &&
            previous.phase == Phase.INPUT &&
            state.phase == Phase.INPUT &&
            previous.inputMode == InputMode.PIN &&
            state.inputMode == InputMode.PIN &&
            previous.hasCameraPermission == state.hasCameraPermission
        ) {
            binding.qrContent.findViewWithTag<View>(TAG_PIN_SUBMIT)?.let { btn ->
                val ready = state.pinInput.length == QrLoginCode.PIN_LENGTH
                btn.isEnabled = ready
                btn.alpha = if (ready) 1f else 0.45f
            }
            return
        }

        if (state.phase != Phase.INPUT || state.inputMode != InputMode.PIN) {
            hideKeyboard()
        }

        backCallback.isEnabled = state.phase == Phase.CONFIRM || state.phase == Phase.ERROR
        binding.root.keepScreenOn = state.phase in setOf(Phase.INPUT, Phase.CLAIMING, Phase.CONFIRM, Phase.APPROVING)
        releaseCamera()
        binding.qrContent.removeAllViews()
        binding.scrollView.scrollTo(0, 0)

        val content = binding.qrContent
        when (state.phase) {
            Phase.NOT_LOGGED_IN -> renderNotLoggedIn(content)
            Phase.INPUT -> renderInput(content, state)
            Phase.CLAIMING -> renderBusy(content, R.string.qr_login_claiming_title, R.string.qr_login_claiming_body)
            Phase.CONFIRM -> renderConfirm(content, state)
            Phase.APPROVING -> renderBusy(content, R.string.qr_login_approving_title, R.string.qr_login_approving_body)
            Phase.COMPLETE -> renderComplete(content)
            Phase.ERROR -> renderError(content, state)
        }
    }

    private fun renderNotLoggedIn(content: LinearLayout) {
        val panel = content.panel(
            title = getString(R.string.qr_login_not_logged_in_title),
            description = getString(R.string.qr_login_not_logged_in_body),
            icon = R.drawable.ic_v3_qr_scan_24,
            hero = true,
        )
        panel.action(R.string.qr_login_go_login, primary = true) {
            startActivity(Intent(requireContext(), TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.LOGIN.key)
            })
        }
    }

    private fun renderInput(content: LinearLayout, state: UiState) {
        renderModeSwitcher(content, state.inputMode)
        when (state.inputMode) {
            InputMode.SCAN -> {
                if (state.hasCameraPermission) {
                    renderScanner(content)
                } else {
                    renderPermissionCard(content)
                }
            }
            InputMode.PIN -> renderPinEntry(content, state.pinInput)
        }
    }

    private fun renderModeSwitcher(content: LinearLayout, active: InputMode) {
        val context = requireContext()
        val palette = V3Palette.from(context)
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = shape(context.dp(24).toFloat(), palette.alpha08)
            val pad = context.dp(4)
            setPadding(pad, pad, pad, pad)
        }

        fun tab(@StringRes labelRes: Int, mode: InputMode): TextView {
            val selected = active == mode
            return context.label(
                getString(labelRes),
                14f,
                if (selected) 700 else 500,
                if (selected) palette.onPrimary else context.color(R.color.v3_text_2),
            ).apply {
                gravity = Gravity.CENTER
                minHeight = context.dp(44)
                background = if (selected) {
                    shape(context.dp(20).toFloat(), palette.primary)
                } else {
                    null
                }
                isSelected = selected
                setOnClickListener { viewModel.selectInputMode(mode) }
            }
        }

        bar.addView(tab(R.string.qr_login_tab_scan, InputMode.SCAN), LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(tab(R.string.qr_login_tab_pin, InputMode.PIN), LinearLayout.LayoutParams(0, -2, 1f))

        content.addView(bar, LinearLayout.LayoutParams(-1, -2))
    }

    private fun renderPermissionCard(content: LinearLayout) {
        val panel = content.panel(
            title = getString(R.string.qr_login_permission_title),
            description = getString(R.string.qr_login_permission_body),
            icon = R.drawable.ic_v3_qr_scan_24,
        )
        panel.action(R.string.qr_login_grant_camera, primary = true, action = ::requestCameraPermission)
        panel.action(R.string.qr_login_switch_to_pin, primary = false) {
            viewModel.selectInputMode(InputMode.PIN)
        }
    }

    private fun renderScanner(content: LinearLayout) {
        val context = requireContext()
        val panel = content.panel(
            title = getString(R.string.qr_login_scan_title),
            description = getString(R.string.qr_login_scan_body),
            icon = R.drawable.ic_v3_qr_scan_24,
        )

        val guide = View(context).apply {
            background = shape(
                context.dp(14).toFloat(),
                Color.TRANSPARENT,
                0xD9FFFFFF.toInt(),
                context.dp(2),
            )
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.INVISIBLE
        }
        val preview = BarcodeView(context).apply {
            val view = this
            decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
            addStateListener(object : CameraPreview.StateListener {
                override fun previewSized() {
                    if (camera !== view) return
                    val frame = framingRect ?: return
                    guide.layoutParams = FrameLayout.LayoutParams(frame.width(), frame.height()).apply {
                        gravity = Gravity.TOP or Gravity.LEFT
                        leftMargin = frame.left
                        topMargin = frame.top
                    }
                    guide.visibility = View.VISIBLE
                }

                override fun previewStarted() = Unit
                override fun previewStopped() = Unit
                override fun cameraClosed() = Unit
                override fun cameraError(error: Exception) {
                    if (camera === view) viewModel.onCameraError()
                }
            })
            decodeSingle { result ->
                if (camera === view) {
                    viewModel.onQrScanned(result.text.orEmpty())
                }
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        panel.addView(
            FrameLayout(context).apply {
                background = shape(context.dp(18).toFloat(), Color.BLACK)
                clipToOutline = true
                addView(preview, FrameLayout.LayoutParams(-1, -1))
                addView(guide, FrameLayout.LayoutParams(0, 0))
            },
            LinearLayout.LayoutParams(-1, context.dp(256)).apply {
                topMargin = context.dp(16)
            },
        )

        content.panel(
            title = getString(R.string.qr_login_how_to_title),
            description = getString(R.string.qr_login_how_to_body),
            icon = null,
        )

        camera = preview
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            preview.resume()
        }
    }

    private fun renderPinEntry(content: LinearLayout, initialPin: String) {
        val context = requireContext()
        val palette = V3Palette.from(context)
        val panel = content.panel(
            title = getString(R.string.qr_login_pin_title),
            description = getString(R.string.qr_login_pin_body),
            icon = R.drawable.ic_v3_qr_scan_24,
        )

        val input = EditText(context).apply {
            setText(initialPin)
            setSelection(text?.length ?: 0)
            hint = getString(R.string.qr_login_pin_hint)
            setHintTextColor(context.color(R.color.v3_text_2))
            setTextColor(context.color(R.color.v3_text_1))
            textSize = 24f
            letterSpacing = 0.22f
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            textDirection = View.TEXT_DIRECTION_LTR
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(12))
            background = shape(context.dp(16).toFloat(), palette.alpha08)
            val padH = context.dp(16)
            val padV = context.dp(14)
            setPadding(padH, padV, padH, padV)
            minHeight = context.dp(56)
            addTextChangedListener(object : TextWatcher {
                private var editing = false
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (editing) return
                    val raw = s?.toString().orEmpty()
                    val digits = raw.filter { it in '0'..'9' }.take(QrLoginCode.PIN_LENGTH)
                    if (digits != raw) {
                        editing = true
                        setText(digits)
                        setSelection(digits.length)
                        editing = false
                    }
                    viewModel.onPinChanged(digits)
                }
            })
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE &&
                    viewModel.state.value.pinInput.length == QrLoginCode.PIN_LENGTH
                ) {
                    hideKeyboard()
                    viewModel.submitPin()
                    true
                } else {
                    false
                }
            }
        }
        panel.addView(
            input,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(18) },
        )

        val submitBtn = context.pillButton(getString(R.string.qr_login_pin_submit), primary = true) {
            hideKeyboard()
            viewModel.submitPin()
        }.apply {
            tag = TAG_PIN_SUBMIT
            lineHeightRatio(1.35f)
            val ready = initialPin.length == QrLoginCode.PIN_LENGTH
            isEnabled = ready
            alpha = if (ready) 1f else 0.45f
        }
        panel.addView(
            submitBtn,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(18) },
        )

        content.panel(
            title = getString(R.string.qr_login_how_to_title),
            description = getString(R.string.qr_login_how_to_body),
            icon = null,
        )
    }

    private fun renderConfirm(content: LinearLayout, state: UiState) {
        val context = requireContext()
        val session = state.scannedSession ?: return
        val palette = V3Palette.from(context)
        val deviceLabel = formatTargetDevice(session)

        // 1. 目标设备确认卡
        val targetPanel = content.panel(
            title = getString(R.string.qr_login_confirm_title, deviceLabel),
            description = getString(R.string.qr_login_confirm_body),
            icon = R.drawable.ic_v3_qr_scan_24,
            hero = true,
        )

        // 安全说明胶囊条
        targetPanel.addView(
            context.label(getString(R.string.qr_login_e2ee_badge), 12f, 600, palette.textAccent).apply {
                background = shape(context.dp(12).toFloat(), palette.alpha08)
                setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
                lineHeightRatio(1.35f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(14) },
        )

        // 2. 当前账号与确认操作卡
        val actionCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.card(22)
            val pad = context.dp(20)
            setPadding(pad, pad, pad, pad)
        }
        state.account?.let { acc ->
            val accRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val avatar = ShapeableImageView(context).apply {
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                shapeAppearanceModel = ShapeAppearanceModel.builder()
                    .setAllCornerSizes(ShapeAppearanceModel.PILL)
                    .build()
                setImageResource(R.drawable.no_profile)
            }
            if (!acc.avatarUrl.isNullOrBlank()) {
                Glide.with(this)
                    .load(GlideUtil.getUrl(acc.avatarUrl))
                    .error(R.drawable.no_profile)
                    .into(avatar)
            }
            accRow.addView(avatar, LinearLayout.LayoutParams(context.dp(48), context.dp(48)))

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            textCol.addView(
                context.label(acc.name.ifBlank { "UID ${acc.uid}" }, 16f, 700).apply {
                    maxLines = 1
                },
                LinearLayout.LayoutParams(-1, -2),
            )
            val metaText = if (acc.account.isNotBlank()) {
                "@${acc.account} · UID ${acc.uid}"
            } else {
                "UID ${acc.uid}"
            }
            textCol.addView(
                context.label(metaText, 13f, 400, context.color(R.color.v3_text_2)).apply {
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(2) },
            )
            accRow.addView(
                textCol,
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(14) },
            )
            actionCard.addView(accRow, LinearLayout.LayoutParams(-1, -2))
        }

        actionCard.action(R.string.qr_login_confirm_action, primary = true) {
            viewModel.approve()
        }
        actionCard.action(R.string.cancel, primary = false) {
            viewModel.cancelAndReturnToInput(hasCameraPermission())
        }

        content.addView(
            actionCard,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(14) },
        )
    }

    private fun renderBusy(
        content: LinearLayout,
        @StringRes titleRes: Int,
        @StringRes bodyRes: Int,
    ) {
        val context = requireContext()
        val palette = V3Palette.from(context)
        val panel = content.panel(
            title = getString(titleRes),
            description = getString(bodyRes),
            icon = R.drawable.ic_v3_qr_scan_24,
        )
        val indicator = LinearProgressIndicator(context).apply {
            trackColor = palette.alpha15
            setIndicatorColor(palette.textAccent)
            trackThickness = context.dp(4)
            trackCornerRadius = context.dp(2)
            isIndeterminate = true
        }
        panel.addView(
            indicator,
            LinearLayout.LayoutParams(-1, context.dp(12)).apply { topMargin = context.dp(18) },
        )
    }

    private fun renderComplete(content: LinearLayout) {
        val panel = content.panel(
            title = getString(R.string.qr_login_complete_title),
            description = getString(R.string.qr_login_complete_body),
            icon = R.drawable.ic_check_24dp,
            hero = true,
        )
        panel.action(R.string.qr_login_done, primary = true) {
            requireActivity().finish()
        }
    }

    private fun renderError(content: LinearLayout, state: UiState) {
        val resolvedRes = if (state.errorMessageRes != 0) state.errorMessageRes else R.string.qr_login_error_network
        val panel = content.panel(
            title = getString(R.string.qr_login_error_title),
            description = getString(resolvedRes),
            icon = R.drawable.ic_error_black_24dp,
        )
        val retryLabel = if (state.inputMode == InputMode.PIN) {
            R.string.qr_login_retry_pin
        } else {
            R.string.qr_login_rescan
        }
        panel.action(retryLabel, primary = true) {
            viewModel.cancelAndReturnToInput(hasCameraPermission())
        }
        panel.action(R.string.qr_login_close, primary = false) {
            requireActivity().finish()
        }
    }

    private fun formatTargetDevice(session: ScannedTargetSession): String {
        val platformLabel = when (session.targetPlatform.lowercase()) {
            "ios" -> "iOS"
            "android" -> "Android"
            "web" -> "Web"
            "desktop" -> "Desktop"
            else -> ""
        }
        val device = session.targetDeviceName.trim()
        return when {
            device.isNotEmpty() && platformLabel.isNotEmpty() && !device.contains(platformLabel, ignoreCase = true) ->
                "$device ($platformLabel)"
            device.isNotEmpty() -> device
            platformLabel.isNotEmpty() -> getString(R.string.qr_login_device_platform_fallback, platformLabel)
            else -> getString(R.string.qr_login_device_unknown)
        }
    }

    private fun LinearLayout.panel(
        title: String,
        description: String,
        icon: Int? = R.drawable.ic_v3_qr_scan_24,
        hero: Boolean = false,
    ): LinearLayout {
        val context = context
        val padding = context.dp(20)
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.card(if (hero) 30 else 22)
            setPadding(padding, padding, padding, padding)
            if (icon != null) {
                val tile = if (icon == R.drawable.ic_check_24dp) {
                    val green = context.color(R.color.v3_green)
                    context.iconTile(icon, tint = green, fill = ColorUtils.setAlphaComponent(green, 26))
                } else {
                    context.iconTile(icon)
                }
                addView(tile, LinearLayout.LayoutParams(context.dp(48), context.dp(48)))
            }
            addView(
                context.label(title, if (hero) 24f else 20f, 700).apply {
                    lineHeightRatio(1.24f)
                    ViewCompat.setAccessibilityHeading(this, true)
                },
                LinearLayout.LayoutParams(-1, -2).apply { if (icon != null) topMargin = context.dp(14) },
            )
            addView(
                context.label(description, 14f, 400, context.color(R.color.v3_text_2)).apply {
                    lineHeightRatio(1.5f)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
            )
        }
        addView(
            panel,
            LinearLayout.LayoutParams(-1, -2).apply {
                if (childCount > 0) topMargin = context.dp(14)
            },
        )
        return panel
    }

    private fun LinearLayout.action(@StringRes textRes: Int, primary: Boolean, action: () -> Unit) {
        addView(
            context.pillButton(getString(textRes), primary, action = action).apply {
                lineHeightRatio(1.35f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(if (primary) 18 else 10) },
        )
    }

    private companion object {
        const val TAG_PIN_SUBMIT = "qr_login_pin_submit"
    }
}
