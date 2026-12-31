package ceui.pixiv.chat.ui

import android.view.View
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.pixiv.chat.api.toAppError
import ceui.pixiv.chat.core.AppError
import ceui.pixiv.chat.forward.ChatForwardManager
import ceui.pixiv.session.SessionManager
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.haptic.WitHaptics
import com.hjq.toast.Toaster

internal interface ForwardPreviewHost {
    fun forwardPreviewAdapter(): RecyclerView.Adapter<*>?
}

// FragmentManager restores dialogs after process death, but the selected
// messages deliberately live only in the owner's ViewModel.
internal fun FragmentManager.discardOrphanedForwardDialogs(
    hasSelection: Boolean,
    hasCheckedMessages: Boolean = false,
): Boolean {
    var discarded = false
    fun discard(tag: String, requestKey: String) {
        clearFragmentResult(requestKey)
        val dialog = findFragmentByTag(tag) as? DialogFragment ?: return
        dialog.dismissNow()
        discarded = true
    }
    // Mode is chosen before a pending forward exists. Rotation keeps the
    // checked messages, including those outside the current page.
    if (!hasCheckedMessages) discard(ChatForwardModeSheet.TAG, ChatForwardModeSheet.REQUEST_KEY)
    if (!hasSelection) {
        discard(ChatForwardConfirmDialog.TAG, ChatForwardConfirmDialog.REQUEST_KEY)
        discard(ChatForwardTargetSheet.FRAGMENT_TAG, ChatForwardTargetSheet.REQUEST_KEY)
    }
    return discarded
}

internal fun Throwable.recordUnavailable(): Boolean = when (toAppError()) {
    is AppError.NotFound, is AppError.Gone -> true
    else -> false
}

internal suspend fun Fragment.observeForwardResults(manager: ChatForwardManager, root: View) {
    manager.events.collect { result ->
        if (SessionManager.loggedInUid != result.actor) return@collect
        val first = result.targets.first()
        if (result.failures.isEmpty()) {
            WitHaptics.confirm(root)
            val message = when {
                result.targets.size > 1 -> getString(
                    R.string.chat_forward_success_multi_targets_toast,
                    first.title,
                    result.targets.size,
                )
                else -> getString(R.string.chat_forward_success_toast, first.title)
            }
            Toaster.showShort(message)
        } else {
            WitHaptics.reject(root)
            val lines = result.targets.joinToString("\n") { target ->
                val reason = when (result.failures[target]) {
                    null -> R.string.chat_forward_sent
                    "global_send_disabled" -> R.string.chat_global_closed_hint
                    "attachment_not_found", "forward_source_unavailable" -> R.string.chat_forward_source_gone
                    "forward_too_large" -> R.string.chat_forward_too_large
                    "unknown_kind" -> R.string.chat_forward_unsupported
                    ChatForwardManager.CODE_ACCOUNT_MISMATCH, ChatForwardManager.CODE_DISCONNECTED ->
                        R.string.chat_forward_not_connected
                    else -> R.string.chat_forward_unconfirmed
                }
                "${target.title} · ${getString(reason)}"
            }
            val remaining = result.pending.sumOf { it.commands.size - it.next }
            val dialog = WitDialog.MessageDialogBuilder(requireContext())
                .setTitle(getString(R.string.chat_forward_pending, result.sentCount, remaining))
                .setMessage(lines)
                .addAction(getString(android.R.string.cancel)) { _, _ -> manager.dismissFailure(result) }
                .addAction(getString(R.string.chat_forward_retry_pending)) { _, _ -> manager.retry(result) }
                .show()
            dialog.setOnCancelListener { manager.dismissFailure(result) }
            try {
                manager.awaitDecision(result)
            } finally {
                dialog.dismiss()
            }
        }
    }
}
