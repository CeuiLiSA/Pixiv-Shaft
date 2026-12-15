package ceui.pixiv.ui.history

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.CompoundButton
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.utils.Common
import ceui.lisa.utils.Local
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.HistoryViewer
import ceui.pixiv.db.browseHistory
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.dialog.WitTipDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

object CloudHistoryConsent {
    private const val PENDING_ENABLE = "history-cloud-sync-enable"
    private const val CHECK_TIMEOUT_MILLIS = 20_000L

    @JvmStatic
    fun bindSwitch(fragment: Fragment, row: View, button: CompoundButton) {
        val history = browseHistory(fragment.requireContext())
        val viewOwner = fragment.viewLifecycleOwner
        val manager = fragment.childFragmentManager
        val state = fragment.savedStateRegistry
        val restored = state.consumeRestoredStateForKey(PENDING_ENABLE)
        var pendingOwner: HistoryViewer? = null
        var loading: WitTipDialog? = null

        fun dismissLoading() {
            loading?.dismiss()
            loading = null
        }

        state.registerSavedStateProvider(PENDING_ENABLE) {
            pendingOwner?.let { bundleOf("uid" to it.uid, "generation" to it.generation) } ?: Bundle()
        }
        viewOwner.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                dismissLoading()
                state.unregisterSavedStateProvider(PENDING_ENABLE)
            }
        })

        fun render() {
            val enabled = pendingOwner == null
            row.isEnabled = enabled
            button.isEnabled = enabled
            button.isChecked = history.syncRequested()
        }

        fun updatePreference(enabled: Boolean) {
            setEnabled(history, enabled)
            render()
            Common.showToast(fragment.getString(R.string.string_428), 2)
        }

        fun openRecovery(owner: HistoryViewer, available: HistoryDeviceCapabilities) {
            if (!available.pairing || manager.isStateSaved) {
                Common.showToast(R.string.history_device_unavailable)
                return
            }
            if (manager.findFragmentByTag(HistoryDeviceDialog.TAG) != null) return
            try {
                HistoryDeviceDialog.newInstance(
                    owner,
                    available.recovery,
                    available.emailRecovery,
                    enableSyncOnSuccess = true,
                ).show(manager, HistoryDeviceDialog.TAG)
            } catch (_: IllegalStateException) {
                Common.showToast(R.string.history_device_unavailable)
            }
        }

        fun checkPermission(owner: HistoryViewer) {
            if (pendingOwner != null || !history.isCurrentViewer(owner) || history.syncRequested()) {
                render()
                return
            }
            pendingOwner = owner
            render()
            viewOwner.lifecycleScope.launch {
                try {
                    val stillCurrent = viewOwner.lifecycle.withResumed {
                        if (!history.isCurrentViewer(owner)) {
                            false
                        } else {
                            val dialog = WitTipDialog.Builder(fragment.requireContext())
                                .setTipWord(fragment.getText(R.string.history_checking_permission))
                                .create(cancelable = false)
                            loading = dialog
                            dialog.show()
                            true
                        }
                    }
                    if (!stillCurrent) return@launch
                    val verdict = try {
                        withTimeoutOrNull(CHECK_TIMEOUT_MILLIS) { history.checkSyncPermission(owner) }
                            ?: HistoryEnablePermission.Unavailable
                    } finally {
                        dismissLoading()
                    }
                    viewOwner.lifecycle.withResumed {
                        if (!history.isCurrentViewer(owner)) return@withResumed
                        when (verdict) {
                            HistoryEnablePermission.Granted -> updatePreference(true)
                            is HistoryEnablePermission.NeedsVerification -> openRecovery(owner, verdict.capabilities)
                            HistoryEnablePermission.Unavailable -> Common.showToast(R.string.history_cloud_retry)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    dismissLoading()
                    viewOwner.lifecycle.withResumed {
                        if (history.isCurrentViewer(owner)) Common.showToast(R.string.history_cloud_retry)
                    }
                } finally {
                    dismissLoading()
                    pendingOwner = null
                    if (viewOwner.lifecycle.currentState != Lifecycle.State.DESTROYED) render()
                }
            }
        }

        button.setOnCheckedChangeListener(null)
        render()
        manager.setFragmentResultListener(HistoryDeviceDialog.ENABLE_SYNC_RESULT, viewOwner) { _, result ->
            val owner = HistoryDeviceDialog.resultViewer(result) ?: return@setFragmentResultListener
            if (history.isCurrentViewer(owner) && !history.syncRequested()) updatePreference(true)
        }
        row.setOnClickListener { if (button.isEnabled) button.performClick() }
        button.setOnCheckedChangeListener { _, enabled ->
            if (pendingOwner != null || enabled == history.syncRequested()) return@setOnCheckedChangeListener
            if (!enabled) {
                updatePreference(false)
                return@setOnCheckedChangeListener
            }

            val owner = history.viewer.value
            if (owner.uid <= 0L) {
                render()
                promptLogin(fragment)
            } else {
                checkPermission(owner)
            }
        }
        if (restored != null) {
            val owner = history.viewer.value
            if (owner.uid > 0L && owner.uid == restored.getLong("uid") &&
                owner.generation == restored.getString("generation")
            ) {
                checkPermission(owner)
            }
        }
    }

    @JvmStatic
    fun bindEmailRecovery(fragment: Fragment, row: View, address: TextView) {
        val history = browseHistory(fragment.requireContext())
        val viewOwner = fragment.viewLifecycleOwner
        viewOwner.lifecycleScope.launch {
            history.viewer.collect { owner ->
                address.text = maskedHistoryRecoveryEmail(owner) ?: fragment.getText(R.string.history_device_recovery_email_label)
            }
        }
        row.setOnClickListener {
            val owner = history.viewer.value
            if (owner.uid <= 0L) {
                promptLogin(fragment)
                return@setOnClickListener
            }

            val manager = fragment.childFragmentManager
            if (manager.isStateSaved || manager.findFragmentByTag(HistoryDeviceDialog.TAG) != null) return@setOnClickListener
            HistoryDeviceDialog.newInstance(owner, recovery = true, emailRecovery = true, openEmailRecovery = true)
                .show(manager, HistoryDeviceDialog.TAG)
        }
    }

    private fun setEnabled(history: BrowseHistory, enabled: Boolean) {
        Shaft.sSettings.isCloudHistorySync = enabled
        Shaft.sSettings.isCloudHistoryConsentShown = true
        Local.setSettings(Shaft.sSettings)
        history.updateSyncPreference(enabled)
    }

    private fun promptLogin(fragment: Fragment) {
        WitDialog.MessageDialogBuilder(fragment.requireContext())
            .setTitle(R.string.cloud_history_sync)
            .setMessage(R.string.moon_login_required)
            .addAction(R.string.string_187) { dialog, _ -> dialog.dismiss() }
            .addAction(0, R.string.refresh_token_dialog_positive, WitDialogAction.ACTION_PROP_POSITIVE) { dialog, _ ->
                dialog.dismiss()
                fragment.startActivity(
                    Intent(fragment.requireContext(), TemplateActivity::class.java)
                        .putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.LOGIN.key),
                )
            }
            .show()
    }

    @JvmStatic
    fun clearCloudHistory(activity: FragmentActivity, uid: Long) {
        if (uid <= 0L) {
            Common.showToast(activity.getString(R.string.moon_login_required))
            return
        }
        val history = browseHistory(activity)
        val owner = history.viewer.value.takeIf { it.uid == uid } ?: return
        WitDialog.MessageDialogBuilder(activity)
            .setTitle(R.string.clear_cloud_history_confirm_title)
            .setMessage(R.string.clear_cloud_history_confirm_message)
            .addAction(R.string.string_187) { dialog, _ -> dialog.dismiss() }
            .addAction(0, R.string.sure, WitDialogAction.ACTION_PROP_NEGATIVE) { dialog, _ ->
                dialog.dismiss()
                activity.lifecycleScope.launch {
                    val accepted = history.clearCloud(owner)
                    Common.showToast(
                        activity.getString(
                            if (accepted) {
                                R.string.clear_cloud_history_queued
                            } else {
                                R.string.cloud_history_verification_unavailable
                            },
                        )
                    )
                }
            }
            .show()
    }
}
