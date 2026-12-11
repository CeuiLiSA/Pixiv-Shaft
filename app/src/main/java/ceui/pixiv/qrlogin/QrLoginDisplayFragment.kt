package ceui.pixiv.qrlogin

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.activities.MainActivity
import ceui.lisa.databinding.FragmentQrLoginScanBinding
import ceui.pixiv.qrlogin.QrLoginDisplayViewModel.Effect
import ceui.pixiv.qrlogin.QrLoginDisplayViewModel.Phase
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.v3.setupV3Toolbar
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.iconTile
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pillButton
import ceui.pixiv.witstudio.theme.shape
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.zxing.BarcodeFormat
import com.hjq.toast.Toaster
import com.journeyapps.barcodescanner.BarcodeEncoder
import dagger.hilt.android.AndroidEntryPoint
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 未登录 Android 端扫码 / PIN 登录展示页（V3 设置/表单配方）：
 * 展示临时 P-256 公钥绑定的二维码与 8 位 PIN 码，等待其他已登录的 Shaft 客户端扫码或输入 PIN 授权。
 */
@AndroidEntryPoint
class QrLoginDisplayFragment : Fragment(R.layout.fragment_qr_login_scan) {

    private val binding by viewBinding(FragmentQrLoginScanBinding::bind)
    private val viewModel by viewModels<QrLoginDisplayViewModel>()

    private var rendered: Phase? = null
    private var countdownJob: Job? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupV3Toolbar(binding.root, getString(R.string.qr_login_title), binding.scrollView)
        constrainContentWidth()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.state.collect { render(it.phase) }
                }
                launch {
                    viewModel.effects.collect { effect ->
                        when (effect) {
                            is Effect.LoggedIn -> {
                                val intent = Intent(requireContext(), MainActivity::class.java).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                                }
                                startActivity(intent)
                                requireActivity().finish()
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.checkExpiration()
    }

    override fun onDestroyView() {
        countdownJob?.cancel()
        countdownJob = null
        rendered = null
        super.onDestroyView()
    }

    private fun constrainContentWidth() {
        val density = resources.displayMetrics.density
        val maxPx = (580f * density).toInt()
        if (resources.displayMetrics.widthPixels > maxPx) {
            val lp = binding.qrContent.layoutParams
            lp.width = maxPx
            binding.qrContent.layoutParams = lp
        }
    }

    private fun render(phase: Phase) {
        if (rendered == phase) return
        rendered = phase
        countdownJob?.cancel()
        countdownJob = null

        binding.root.keepScreenOn = phase is Phase.Waiting || phase is Phase.Scanned || phase is Phase.Completing
        binding.qrContent.removeAllViews()
        binding.scrollView.scrollTo(0, 0)

        val content = binding.qrContent
        when (phase) {
            Phase.Loading -> renderBusy(content, R.string.qr_login_title, R.string.qr_login_creating)
            is Phase.Waiting -> renderWaiting(content, phase)
            is Phase.Scanned -> renderScanned(content, phase)
            Phase.Completing -> renderBusy(content, R.string.qr_login_completing_title, R.string.qr_login_completing_body)
            Phase.Rejected -> renderResult(content, R.string.qr_login_rejected_title, R.string.qr_login_rejected_body)
            Phase.Expired -> renderResult(content, R.string.qr_login_expired_title, R.string.qr_login_expired_body)
            is Phase.Failed -> renderResult(content, R.string.qr_login_failed_title, phase.messageRes)
        }
    }

    private fun renderWaiting(content: LinearLayout, phase: Phase.Waiting) {
        val context = requireContext()
        val palette = V3Palette.from(context)

        val panel = content.panel(
            title = getString(R.string.qr_login_target_title),
            description = getString(R.string.qr_login_target_subtitle),
            icon = null,
            centered = true,
        )

        val bitmap = runCatching {
            BarcodeEncoder().encodeBitmap(phase.qrText, BarcodeFormat.QR_CODE, 640, 640)
        }.getOrNull()
        if (bitmap != null) {
            val qrFrame = LinearLayout(context).apply {
                gravity = Gravity.CENTER
                background = shape(context.dp(18).toFloat(), Color.WHITE)
                val pad = context.dp(14)
                setPadding(pad, pad, pad, pad)
            }
            val qrView = ImageView(context).apply {
                setImageBitmap(bitmap)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val size = context.dp(216)
            qrFrame.addView(qrView, LinearLayout.LayoutParams(size, size))
            panel.addView(
                qrFrame,
                LinearLayout.LayoutParams(-2, -2).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = context.dp(18)
                },
            )
        }

        val countdownView = createCountdownPill(panel, phase.expiresAtRealtimeMs)
        startCountdown(countdownView, phase.expiresAtRealtimeMs)

        // 分隔提示
        panel.addView(
            context.label(getString(R.string.qr_login_or_pin_divider), 12f, 500, context.color(R.color.v3_text_2)).apply {
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(16) },
        )

        // 大号 8 位 PIN 码
        panel.addView(
            context.label(QrLoginCode.formatPin(phase.pinCode), 32f, 700, palette.textAccent).apply {
                gravity = Gravity.CENTER
                fontFeatureSettings = "tnum"
                letterSpacing = 0.16f
                textDirection = View.TEXT_DIRECTION_LTR
                background = shape(context.dp(16).toFloat(), palette.alpha08)
                setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) },
        )

        // 复制 PIN / 刷新双按钮
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val copyBtn = context.pillButton(getString(R.string.qr_login_copy_pin), primary = false) {
            copyPinSensitive(phase.pinCode)
            Toaster.show(R.string.qr_login_pin_copied)
        }.apply { lineHeightRatio(1.35f) }
        val refreshBtn = context.pillButton(getString(R.string.qr_login_refresh), primary = false) {
            viewModel.startNewSession()
        }.apply { lineHeightRatio(1.35f) }

        row.addView(copyBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = context.dp(6) })
        row.addView(refreshBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(6) })
        panel.addView(
            row,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(14) },
        )

        renderGuideCard(content)
    }

    private fun renderScanned(content: LinearLayout, phase: Phase.Scanned) {
        val context = requireContext()
        val palette = V3Palette.from(context)
        val subtitle = when {
            phase.scannerDevice.isNotBlank() && phase.scannerName.isNotBlank() ->
                getString(R.string.qr_login_scanned_by_device_and_account, phase.scannerDevice, phase.scannerName)
            phase.scannerDevice.isNotBlank() ->
                getString(R.string.qr_login_scanned_by_device, phase.scannerDevice)
            else ->
                getString(R.string.qr_login_scanned_generic)
        }
        val panel = content.panel(
            title = getString(R.string.qr_login_scanned_title),
            description = subtitle,
            icon = R.drawable.ic_v3_qr_scan_24,
            centered = false,
        )
        val countdownView = createCountdownPill(panel, phase.expiresAtRealtimeMs)
        startCountdown(countdownView, phase.expiresAtRealtimeMs)

        val indicator = LinearProgressIndicator(context).apply {
            trackColor = palette.alpha15
            setIndicatorColor(palette.textAccent)
            trackThickness = context.dp(4)
            trackCornerRadius = context.dp(2)
            isIndeterminate = true
        }
        panel.addView(
            indicator,
            LinearLayout.LayoutParams(-1, context.dp(12)).apply { topMargin = context.dp(16) },
        )
        panel.action(R.string.qr_login_refresh, primary = false) {
            viewModel.startNewSession()
        }
        renderGuideCard(content)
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

    private fun renderResult(
        content: LinearLayout,
        @StringRes titleRes: Int,
        @StringRes bodyRes: Int,
    ) {
        val panel = content.panel(
            title = getString(titleRes),
            description = getString(bodyRes),
            icon = R.drawable.ic_error_black_24dp,
        )
        panel.action(R.string.qr_login_regenerate, primary = true) {
            viewModel.startNewSession()
        }
        panel.action(R.string.qr_login_close, primary = false) {
            requireActivity().finish()
        }
        renderGuideCard(content)
    }

    private fun renderGuideCard(content: LinearLayout) {
        val context = requireContext()
        val palette = V3Palette.from(context)
        val guide = content.panel(
            title = getString(R.string.qr_login_how_to_title),
            description = getString(R.string.qr_login_target_guide_body),
            icon = null,
        )
        guide.addView(
            context.label(getString(R.string.qr_login_e2ee_badge), 12f, 600, palette.textAccent).apply {
                background = shape(context.dp(12).toFloat(), palette.alpha08)
                setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
                lineHeightRatio(1.35f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(12) },
        )
    }

    private fun createCountdownPill(parent: LinearLayout, expiresAtRealtimeMs: Long): TextView {
        val context = requireContext()
        val pill = context.label(formatRemaining(expiresAtRealtimeMs), 12f, 600, context.color(R.color.v3_text_2)).apply {
            fontFeatureSettings = "tnum"
            background = shape(context.dp(14).toFloat(), context.color(R.color.v3_bg))
            setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
        }
        parent.addView(
            pill,
            LinearLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = context.dp(14)
            },
        )
        return pill
    }

    private fun startCountdown(targetView: TextView, expiresAtRealtimeMs: Long) {
        countdownJob?.cancel()
        countdownJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                targetView.text = formatRemaining(expiresAtRealtimeMs)
                if (SystemClock.elapsedRealtime() >= expiresAtRealtimeMs) {
                    viewModel.checkExpiration()
                    break
                }
                delay(1_000L)
            }
        }
    }

    private fun formatRemaining(expiresAtRealtimeMs: Long): String {
        val remainingSec = ((expiresAtRealtimeMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L) + 999L) / 1000L
        val formatted = String.format(Locale.US, "%02d:%02d", remainingSec / 60L, remainingSec % 60L)
        return getString(R.string.qr_login_expires_in, formatted)
    }

    private fun copyPinSensitive(pin: String) {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText("PIN", pin)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        cm.setPrimaryClip(clip)
    }

    private fun LinearLayout.panel(
        title: String,
        description: String,
        icon: Int? = R.drawable.ic_v3_qr_scan_24,
        centered: Boolean = false,
    ): LinearLayout {
        val context = context
        val padding = context.dp(20)
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.card(22)
            setPadding(padding, padding, padding, padding)
            if (icon != null) {
                val tile = context.iconTile(icon)
                addView(tile, LinearLayout.LayoutParams(context.dp(48), context.dp(48)))
            }
            addView(
                context.label(title, 20f, 700).apply {
                    lineHeightRatio(1.24f)
                    if (centered) gravity = Gravity.CENTER_HORIZONTAL
                    ViewCompat.setAccessibilityHeading(this, true)
                },
                LinearLayout.LayoutParams(-1, -2).apply { if (icon != null) topMargin = context.dp(14) },
            )
            addView(
                context.label(description, 14f, 400, context.color(R.color.v3_text_2)).apply {
                    lineHeightRatio(1.5f)
                    if (centered) gravity = Gravity.CENTER_HORIZONTAL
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
}
