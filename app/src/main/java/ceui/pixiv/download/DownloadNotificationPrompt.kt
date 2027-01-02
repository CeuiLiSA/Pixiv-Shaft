package ceui.pixiv.download

import android.Manifest
import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.DialogFragment
import ceui.lisa.R
import ceui.pixiv.witstudio.dialog.WitDialog
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class DownloadNotificationPrompt : DialogFragment() {
    @Inject lateinit var settings: DownloadNotificationSettings

    private val revoked get() = arguments?.getBoolean(ARG_REVOKED) == true
    private val openSettings get() = arguments?.getBoolean(ARG_OPEN_SETTINGS) == true
    private var requesting = false
    private var rationaleBefore = false
    private val permission = Manifest.permission.POST_NOTIFICATIONS
    private val launcher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        settings.onPermissionResult(
            granted,
            rationaleBefore,
            shouldShowRequestPermissionRationale(permission),
            enableProgressOnGrant = !revoked,
            allowRetryOnDismiss = !revoked,
        )
        dismissAllowingStateLoss()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isCancelable = revoked
        requesting = savedInstanceState?.getBoolean("requesting") == true
        rationaleBefore = savedInstanceState?.getBoolean("rationale_before") == true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("requesting", requesting)
        outState.putBoolean("rationale_before", rationaleBefore)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val action = if (openSettings) {
            R.string.download_notification_revoked_settings
        } else {
            R.string.download_progress_notification_request_button
        }
        val title = if (revoked) {
            R.string.download_notification_revoked_title
        } else {
            R.string.download_progress_notification_title
        }
        val secondary = if (revoked) {
            R.string.download_notification_revoked_ignore
        } else {
            R.string.download_progress_notification_skip
        }
        val message = if (revoked) {
            buildString {
                append(getString(R.string.download_notification_revoked_message, getString(action)))
                if (arguments?.getBoolean(ARG_KEEP_ALIVE) == true) {
                    append("\n\n")
                    append(getString(R.string.download_notification_revoked_keep_alive))
                }
            }
        } else {
            getString(R.string.download_progress_notification_intro)
        }
        return WitDialog.MessageDialogBuilder(requireContext())
            .setTitle(title)
            .setMessage(message)
            .setCancelable(revoked)
            .setCanceledOnTouchOutside(revoked)
            .setStackedMultilineActions()
            .addAction(action) { dialog, _ ->
                if (requesting) return@addAction
                finishNotice()
                if (openSettings) {
                    settings.openSystemSettings(requireActivity(), DownloadNotificationSettings.Access.APP_SETTINGS)
                    dismiss()
                    return@addAction
                }
                rationaleBefore = shouldShowRequestPermissionRationale(permission)
                requesting = true
                dialog.hide()
                launcher.launch(permission)
            }
            .addAction(secondary) { _, _ ->
                if (requesting) return@addAction
                finishNotice()
                dismiss()
            }
            .create()
    }

    override fun onCancel(dialog: DialogInterface) {
        if (revoked) settings.finishLossNotice()
        super.onCancel(dialog)
    }

    private fun finishNotice() {
        if (revoked) settings.finishLossNotice() else settings.finishIntroduction()
    }

    override fun onStart() {
        super.onStart()
        if (requesting) dialog?.hide()
    }

    internal companion object {
        private const val ARG_REVOKED = "revoked"
        private const val ARG_KEEP_ALIVE = "keep_alive"
        private const val ARG_OPEN_SETTINGS = "open_settings"

        fun permissionRevoked(state: DownloadNotificationSettings.State) = DownloadNotificationPrompt().apply {
            arguments = Bundle().apply {
                putBoolean(ARG_REVOKED, true)
                putBoolean(ARG_KEEP_ALIVE, state.keepAlive)
                putBoolean(ARG_OPEN_SETTINGS, state.access == DownloadNotificationSettings.Access.APP_SETTINGS)
            }
        }
    }
}
