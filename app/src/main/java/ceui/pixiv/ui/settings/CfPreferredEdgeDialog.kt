package ceui.pixiv.ui.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.http.CfPreferredEdgeController
import ceui.lisa.http.CfPreferredEdgeState
import ceui.lisa.http.CfPreferredEdgeStatus
import ceui.lisa.http.CfPreferredEdgeValidator
import ceui.lisa.http.CloudflareIpv4Ranges
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogView
import ceui.pixiv.witstudio.dialog.WitTipDialog
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 「Cloudflare 优选域名 / IP」设置项的输入与实时校验弹窗（仅 github 渠道可见）。
 *
 * - 留空确认：清除优选配置，恢复自动。
 * - 输入 IPv4：同步校验是否落在 Cloudflare 已公开 IPv4 段内；非法则在输入框下方显示红色提示。
 * - 输入域名：确认后立即关闭输入弹窗并展示不可关闭的加载环；
 *   成功后关闭加载环（界面不留任何弹窗）；
 *   失败则关闭加载环并恢复输入弹窗，同时在输入框下方显示红色失败原因。
 */
object CfPreferredEdgeDialog {

    @JvmStatic
    fun observe(
        owner: LifecycleOwner,
        controller: CfPreferredEdgeController,
        onState: Consumer<CfPreferredEdgeState>,
    ) {
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                controller.state.collect { onState.accept(it) }
            }
        }
    }

    @JvmStatic
    fun show(
        context: Context,
        controller: CfPreferredEdgeController,
        onUpdated: Runnable,
    ) {
        val state = controller.currentState()
        val initialError = if (state.status == CfPreferredEdgeStatus.INVALID) {
            context.getString(R.string.cf_preferred_edge_invalid_desc, state.configured)
        } else {
            null
        }
        showInternal(
            context = context,
            controller = controller,
            onUpdated = onUpdated,
            initialInput = state.configured,
            errorText = initialError,
        )
    }

    private fun showInternal(
        context: Context,
        controller: CfPreferredEdgeController,
        onUpdated: Runnable,
        initialInput: String,
        errorText: String?,
    ) {
        val builder = CfEditTextDialogBuilder(context, initialError = errorText)
        builder.setTitle(R.string.cf_preferred_edge_title)
            .setPlaceholder(context.getString(R.string.cf_preferred_edge_hint))
            .setDefaultText(initialInput)
            .setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            .addTitleAction(
                R.drawable.ic_help_outline_black_24dp,
                context.getString(R.string.github_proxy_help_desc),
            ) {
                WitDialog.MessageDialogBuilder(context)
                    .setTitle(R.string.cf_preferred_edge_title)
                    .setMessage(context.getString(R.string.cf_preferred_edge_tip))
                    .addAction(R.string.sure) { d, _ -> d.dismiss() }
                    .show()
            }
            .addAction(context.getString(R.string.string_142)) { dialog, _ -> dialog.dismiss() }
            .addAction(context.getString(R.string.sure)) { dialog, _ ->
                val raw = builder.editText.text?.toString()?.trim().orEmpty()
                val normalized = CloudflareIpv4Ranges.normalizeInput(raw)
                if (normalized == null) {
                    builder.showError(context.getString(R.string.cf_preferred_edge_invalid_syntax))
                    return@addAction
                }
                if (normalized.isEmpty()) {
                    dialog.dismiss()
                    CoroutineScope(
                        Dispatchers.Main.immediate + SupervisorJob() + CoroutineName("cf-preferred-edge-clear")
                    ).launch {
                        controller.applyInput("")
                        onUpdated.run()
                    }
                    return@addAction
                }
                if (CloudflareIpv4Ranges.isIpv4Literal(normalized)) {
                    if (!CloudflareIpv4Ranges.isCloudflareIpv4(normalized)) {
                        builder.showError(context.getString(R.string.cf_preferred_edge_non_cf_ip))
                        return@addAction
                    }
                    dialog.dismiss()
                    CoroutineScope(
                        Dispatchers.Main.immediate + SupervisorJob() + CoroutineName("cf-preferred-edge-ip")
                    ).launch {
                        controller.applyInput(raw)
                        onUpdated.run()
                    }
                    return@addAction
                }

                // 域名：立即收起输入弹窗，弹出不可关闭的加载环；成功后不留任何弹窗，失败恢复输入弹窗并带红字提醒。
                dialog.dismiss()
                val loading = WitTipDialog.Builder(context)
                    .setTipWord(context.getString(R.string.cf_preferred_edge_checking))
                    .create()
                loading.setCancelable(false)
                loading.setCanceledOnTouchOutside(false)
                loading.show()

                CoroutineScope(
                    Dispatchers.Main.immediate + SupervisorJob() + CoroutineName("cf-preferred-edge-domain")
                ).launch {
                    val result = controller.applyInput(raw)
                    if (loading.isShowing) {
                        try {
                            loading.dismiss()
                        } catch (_: Throwable) {}
                    }
                    if (!isContextAlive(context)) return@launch

                    when (result) {
                        is CfPreferredEdgeValidator.ApplyResult.Cleared,
                        is CfPreferredEdgeValidator.ApplyResult.Applied -> {
                            onUpdated.run()
                        }
                        is CfPreferredEdgeValidator.ApplyResult.Rejected -> {
                            val errMsg = when (result.reason) {
                                CfPreferredEdgeValidator.RejectReason.INVALID_SYNTAX ->
                                    context.getString(R.string.cf_preferred_edge_invalid_syntax)
                                CfPreferredEdgeValidator.RejectReason.NON_CF_IP ->
                                    context.getString(R.string.cf_preferred_edge_non_cf_ip)
                                CfPreferredEdgeValidator.RejectReason.DNS_NON_CF_IP ->
                                    context.getString(R.string.cf_preferred_edge_dns_non_cf_ip)
                                CfPreferredEdgeValidator.RejectReason.DNS_FAILED ->
                                    context.getString(R.string.cf_preferred_edge_dns_failed)
                            }
                            showInternal(
                                context = context,
                                controller = controller,
                                onUpdated = onUpdated,
                                initialInput = raw,
                                errorText = errMsg,
                            )
                        }
                    }
                }
            }

        builder.create().show()
    }

    private fun isContextAlive(context: Context): Boolean {
        var cur: Context? = context
        while (cur is ContextWrapper) {
            if (cur is Activity) {
                return !cur.isFinishing && !cur.isDestroyed
            }
            cur = cur.baseContext
        }
        return true
    }

    private class CfEditTextDialogBuilder(
        context: Context,
        private val initialError: String? = null,
    ) : WitDialog.EditTextDialogBuilder(context) {

        private var errorView: TextView? = null

        fun showError(message: String?) {
            val tv = errorView ?: return
            if (message.isNullOrEmpty()) {
                tv.text = ""
                tv.visibility = View.GONE
            } else {
                tv.text = message
                tv.visibility = View.VISIBLE
            }
        }

        override fun onCreateContent(
            dialog: WitDialog,
            parent: WitDialogView,
            context: Context,
        ): View {
            val container = super.onCreateContent(dialog, parent, context) as LinearLayout
            val tv = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(ContextCompat.getColor(context, R.color.v3_danger))
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 8f, context.resources.displayMetrics).toInt()
                }
                layoutParams = lp
                if (initialError.isNullOrEmpty()) {
                    visibility = View.GONE
                } else {
                    text = initialError
                    visibility = View.VISIBLE
                }
            }
            errorView = tv
            container.addView(tv)

            editText.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (tv.visibility == View.VISIBLE) {
                        tv.visibility = View.GONE
                    }
                }
            })
            return container
        }
    }
}
