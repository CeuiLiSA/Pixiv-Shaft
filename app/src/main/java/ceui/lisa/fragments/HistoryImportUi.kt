package ceui.lisa.fragments

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.utils.Common
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.BrowseHistoryImport
import ceui.pixiv.db.HistoryImportEnqueueResult
import ceui.pixiv.db.HistoryImportGuide
import ceui.pixiv.db.HistoryImportJob
import ceui.pixiv.db.HistoryViewer
import ceui.pixiv.session.SessionManager
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogView
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.pillButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import timber.log.Timber

internal class HistoryImportUi(
    private val lifecycle: LifecycleOwner,
    appBar: ViewGroup,
    private val history: BrowseHistory,
    private val imports: BrowseHistoryImport,
    private val session: SessionManager,
) {
    private val context = appBar.context
    private val palette = V3Palette.from(context)
    private val status = context.label("", 13f, 600, palette.textSecondary).apply {
        setBackgroundColor(palette.cardFill)
        setPadding(context.dp(20), context.dp(10), context.dp(20), context.dp(10))
        gravity = Gravity.CENTER_VERTICAL
        minHeight = context.dp(48)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        isVisible = false
    }

    private var guideDialog: WitDialog? = null
    private var manualDialog: WitDialog? = null

    init {
        appBar.addView(status, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        lifecycle.lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                try {
                    history.viewer.collectLatest { owner ->
                        guideDialog?.dismiss()
                        manualDialog?.dismiss()
                        if (owner.uid <= 0) return@collectLatest
                        imports.guide(owner).catch { Timber.w(it, "Cannot check legacy history import guide") }
                            .collect { guide ->
                                guideDialog?.dismiss()
                                if (history.isCurrentViewer(owner) && manualDialog?.isShowing != true) {
                                    guideDialog = when (guide) {
                                        HistoryImportGuide.Hidden -> null
                                        HistoryImportGuide.Offer -> showOffer(owner)
                                        HistoryImportGuide.EntryHint -> showEntryHint(owner)
                                    }
                                }
                            }
                    }
                } finally {
                    guideDialog?.dismiss()
                    manualDialog?.dismiss()
                    guideDialog = null
                    manualDialog = null
                }
            }
        }
        lifecycle.lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                history.viewer.collectLatest { owner ->
                    renderStatus(owner, null)
                    if (owner.uid <= 0) return@collectLatest
                    var previousJob: HistoryImportJob? = null
                    var observed = false
                    imports.progress(owner).catch { Timber.w(it, "Cannot display history import status") }
                        .collect { job ->
                            if (observed && job?.completed == true && job != previousJob &&
                                history.isCurrentViewer(owner)
                            ) {
                                Common.showToast(context.getString(R.string.view_history_import_success, job.copied))
                            }
                            renderStatus(owner, job)
                            previousJob = job
                            observed = true
                        }
                }
            }
        }
    }

    fun confirmDeviceImport() {
        if (guideDialog?.isShowing == true || manualDialog?.isShowing == true) return
        val owner = history.viewer.value.takeIf { it.uid > 0 && history.isCurrentViewer(it) } ?: return
        val cloud = history.syncRequested()
        manualDialog = showDialog(
            R.string.import_device_history_to_account,
            context.getString(R.string.import_device_history_account_confirm, owner.uid.toString()) + cloudNote(cloud),
            R.string.sure,
            secondary = R.string.string_142,
            cancelable = true,
            onPrimary = { requestImport(owner, allDevice = true, allowCloud = cloud) },
        )
    }

    private fun showOffer(owner: HistoryViewer): WitDialog {
        val accountName = session.loggedInUser?.takeIf { it.id == owner.uid }?.name?.takeIf { it.isNotBlank() }
        val account = if (accountName == null) {
            context.getString(R.string.history_import_account_uid, owner.uid.toString())
        } else {
            context.getString(R.string.history_import_account_name, accountName, owner.uid.toString())
        }
        val cloud = history.syncRequested()
        return showDialog(
            R.string.history_import_legacy_title,
            context.getString(R.string.history_import_legacy_message, account) + cloudNote(cloud),
            R.string.history_import_now,
            secondary = R.string.update_later,
            onPrimary = { requestImport(owner, allDevice = false, allowCloud = cloud) },
            onSecondary = { imports.deferGuide(owner) },
        )
    }

    private suspend fun requestImport(owner: HistoryViewer, allDevice: Boolean, allowCloud: Boolean): Boolean =
        when (imports.enqueue(owner, allDevice, allowCloud)) {
            HistoryImportEnqueueResult.Queued -> true
            HistoryImportEnqueueResult.AlreadyPending -> {
                if (history.isCurrentViewer(owner)) {
                    Common.showToast(context.getString(R.string.history_import_already_pending))
                }
                true
            }
            HistoryImportEnqueueResult.Stale -> false
        }
    private fun showEntryHint(owner: HistoryViewer): WitDialog = showDialog(
        R.string.history_import_hint_title,
        context.getString(
            R.string.history_import_hint_message,
            context.getString(R.string.view_history),
            context.getString(R.string.device_browse_history),
            context.getString(R.string.import_device_history_to_account),
        ),
        R.string.inapp_push_dismiss,
        onPrimary = { imports.acknowledgeHint(owner) },
    )

    private fun cloudNote(enabled: Boolean): String = "\n\n" + context.getString(
        if (enabled) R.string.history_import_cloud_on else R.string.history_import_cloud_off,
    )

    private fun showDialog(
        @StringRes title: Int,
        message: String,
        @StringRes primary: Int,
        @StringRes secondary: Int? = null,
        cancelable: Boolean = false,
        onPrimary: suspend () -> Boolean,
        onSecondary: (suspend () -> Boolean)? = null,
    ): WitDialog {
        return object : WitDialog.MessageDialogBuilder(context) {
            override fun onCreateOperatorLayout(dialog: WitDialog, parent: WitDialogView, context: Context): View {
                val buttons = mutableListOf<TextView>()
                fun submit(operation: suspend () -> Boolean) {
                    buttons.forEach { it.isEnabled = false }
                    lifecycle.lifecycleScope.launch {
                        try {
                            if (operation()) dialog.dismiss()
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            showWriteFailure(error)
                        } finally {
                            buttons.forEach { it.isEnabled = true }
                        }
                    }
                }
                return LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(context.dp(24), 0, context.dp(24), context.dp(16))
                    buttons += context.pillButton(context.getString(primary)) { submit(onPrimary) }
                    if (secondary != null) {
                        buttons += context.pillButton(context.getString(secondary), primary = false) {
                            if (onSecondary == null) dialog.dismiss() else submit(onSecondary)
                        }
                    }
                    buttons.forEachIndexed { index, button ->
                        addView(
                            button,
                            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                if (index > 0) topMargin = context.dp(8)
                            },
                        )
                    }
                }
            }
        }.setTitle(title).setMessage(message).setCancelable(cancelable).setCanceledOnTouchOutside(cancelable).show()
    }

    private fun renderStatus(owner: HistoryViewer, job: HistoryImportJob?) {
        val active = job?.takeUnless { it.completed }
        status.isVisible = active != null
        val failure = active?.failure
        status.setOnClickListener(null)
        status.isClickable = false
        status.isFocusable = false
        if (active == null) return
        status.setTextColor(if (failure == null) palette.textSecondary else palette.textAccent)
        val label = when (failure) {
            null -> R.string.history_import_progress
            BrowseHistoryImport.FAILURE_STORAGE -> R.string.history_import_storage_full
            else -> R.string.history_import_retry
        }
        status.text = context.getString(label, active.processed)
        if (failure != null) {
            status.isFocusable = true
            status.setOnClickListener {
                lifecycle.lifecycleScope.launch {
                    try {
                        imports.retry(owner, active.requestId)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        showWriteFailure(error)
                    }
                }
            }
        }
    }

    private fun showWriteFailure(error: Exception) {
        Timber.w(error, "Cannot update browse history import")
        Common.showToast(context.getString(R.string.history_import_save_failed))
    }
}
