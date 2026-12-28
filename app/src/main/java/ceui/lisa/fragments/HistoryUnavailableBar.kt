package ceui.lisa.fragments

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import ceui.lisa.R
import ceui.lisa.databinding.BarHistoryCloudUnavailableBinding
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.google.android.material.snackbar.BaseTransientBottomBar
import com.google.android.material.snackbar.ContentViewCallback

internal enum class HistoryNoticeReason(@StringRes val notice: Int, @StringRes val detail: Int, @StringRes val action: Int) {
    Service(R.string.history_cloud_retry, R.string.history_cloud_retry_details, R.string.history_cloud_retry_action),
    Permission(R.string.history_cloud_permission_required, R.string.history_cloud_permission_details, R.string.history_device_access),
}

internal class HistoryUnavailableBar(
    parent: ViewGroup,
    val reason: HistoryNoticeReason,
    onAction: () -> Unit,
    private val onEmailRecovery: (() -> Unit)? = null,
    private val binding: BarHistoryCloudUnavailableBinding =
        BarHistoryCloudUnavailableBinding.inflate(LayoutInflater.from(parent.context), parent, false),
) : BaseTransientBottomBar<HistoryUnavailableBar>(parent, binding.root, ContentAnimation) {
    private var explanation: WitDialog? = null
    val isExplaining: Boolean get() = explanation?.isShowing == true

    init {
        val context = binding.root.context
        val palette = V3Palette.from(context)
        duration = LENGTH_INDEFINITE
        val container = getView()
        ViewCompat.setBackgroundTintList(container, null)
        container.background = shape(context.dpF(20f), palette.cardFill, palette.cardHairline, context.hairlinePx())
        binding.historyCloudNoticeMessage.typeface = context.v3Font(500)
        binding.historyCloudNoticeMessage.setText(reason.notice)
        binding.historyCloudNoticeDetails.apply {
            typeface = context.v3Font(600)
            setTextColor(palette.textAccent)
            setOnClickListener { explain(onAction) }
        }
        binding.historyCloudNoticeClose.setOnClickListener { close() }
    }

    fun close() {
        explanation?.dismiss()
        dismiss()
    }

    private fun explain(onAction: () -> Unit) {
        if (isExplaining) return
        val builder = WitDialog.MessageDialogBuilder(binding.root.context)
            .setTitle(R.string.history_cloud_what_happened)
            .setMessage(reason.detail)
            .setStackedMultilineActions()
            .addAction(0, reason.action, WitDialogAction.ACTION_PROP_POSITIVE) { _, _ ->
                close()
                onAction()
            }
        onEmailRecovery?.let { recover ->
            builder.addAction(R.string.history_device_restore_by_email) { _, _ ->
                close()
                recover()
            }
        }
        val dialog = builder
            .addAction(R.string.history_device_close) { window, _ -> window.dismiss() }
            .create()
        explanation = dialog
        dialog.setOnDismissListener {
            if (explanation === dialog) explanation = null
        }
        dialog.show()
    }

    private object ContentAnimation : ContentViewCallback {
        override fun animateContentIn(delay: Int, duration: Int) = Unit
        override fun animateContentOut(delay: Int, duration: Int) = Unit
    }
}
