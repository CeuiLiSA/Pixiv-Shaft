package ceui.pixiv.ui.settings

import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.databinding.FragmentCloudSyncSettingsBinding
import ceui.pixiv.sync.CloudSyncSnapshot
import ceui.pixiv.sync.MoonImportResult
import ceui.pixiv.sync.SyncCollections
import ceui.pixiv.sync.SyncPhase
import ceui.pixiv.sync.SyncState
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.v3.setupV3Toolbar
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.theme.V3Palette
import com.hjq.toast.Toaster
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * 跨端云同步 V2 设置页（Android ↔ iOS，免费全量开放，普通账号 Bearer 零配对）。
 * 视觉与交互沿用 V3 设置配方：`bg_v3_card`、`V3Palette` 胶囊按钮、48dp 热区与 720dp 宽屏限宽。
 */
@AndroidEntryPoint
class CloudSyncSettingsFragment : Fragment(R.layout.fragment_cloud_sync_settings) {

    private val binding by viewBinding(FragmentCloudSyncSettingsBinding::bind)
    private val viewModel by viewModels<CloudSyncSettingsViewModel>()

    private data class CollectionRowHolder(
        val collection: String,
        val titleRes: Int,
        val descRes: Int,
        val switchView: SwitchCompat,
        val countView: TextView,
    )

    private val rowHolders = ArrayList<CollectionRowHolder>()
    private var rendering = false
    private var showingSyncProgress = false
    private var showingImportProgress = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupV3Toolbar(binding.root, getString(R.string.cloud_sync_title), content = binding.scrollView)
        constrainContentWidth()
        tintButtons()
        buildCollectionRows()

        binding.syncMasterSwitch.setOnCheckedChangeListener { _, checked ->
            if (!rendering) {
                viewModel.setMasterEnabled(checked)
            }
        }
        binding.syncNowBtn.setOnClickListener { viewModel.syncNow() }
        binding.syncImportMoonBtn.setOnClickListener { confirmLegacyImport() }
        binding.syncQrLoginBtn.setOnClickListener {
            startActivity(Intent(requireContext(), TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.QR_LOGIN.key)
            })
        }
        binding.syncSwitchOwnerBtn.setOnClickListener { confirmSwitchOwner() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(viewModel.snapshot, viewModel.importingLegacy) { snap, busy ->
                        snap to busy
                    }.collect { (snap, busy) ->
                        renderSnapshot(snap, busy)
                    }
                }
                launch { viewModel.effects.collect(::handleEffect) }
            }
        }
    }

    override fun onDestroyView() {
        showingSyncProgress = false
        showingImportProgress = false
        rowHolders.clear()
        super.onDestroyView()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refresh()
    }

    private fun constrainContentWidth() {
        val density = resources.displayMetrics.density
        val maxPx = (720f * density).toInt()
        if (resources.displayMetrics.widthPixels > maxPx) {
            val lp = binding.contentColumn.layoutParams
            lp.width = maxPx
            binding.contentColumn.layoutParams = lp
        }
    }

    private fun tintButtons() {
        val palette = V3Palette.from(requireContext())
        binding.syncNowBtn.background = palette.pillPrimary()
        binding.syncNowBtn.setTextColor(palette.onPrimary)

        binding.syncImportMoonBtn.background = palette.pillSecondary()
        binding.syncImportMoonBtn.setTextColor(palette.textAccent)

        binding.syncQrLoginBtn.background = palette.pillSecondary()
        binding.syncQrLoginBtn.setTextColor(palette.textAccent)

        binding.syncSwitchOwnerBtn.background = palette.pillPrimary()
        binding.syncSwitchOwnerBtn.setTextColor(palette.onPrimary)
    }

    private fun buildCollectionRows() {
        rowHolders.clear()
        binding.syncCollectionsContainer.removeAllViews()

        val specs = listOf(
            Triple(SyncCollections.MUTES, R.string.cloud_sync_col_mutes, R.string.cloud_sync_col_mutes_desc),
            Triple(SyncCollections.SYNONYMS, R.string.cloud_sync_col_synonyms, R.string.cloud_sync_col_synonyms_desc),
            Triple(SyncCollections.PINNED, R.string.cloud_sync_col_pinned, R.string.cloud_sync_col_pinned_desc),
            Triple(SyncCollections.WATCH_LATER, R.string.cloud_sync_col_watch_later, R.string.cloud_sync_col_watch_later_desc),
            Triple(SyncCollections.READING_PROGRESS, R.string.cloud_sync_col_reading_progress, R.string.cloud_sync_col_reading_progress_desc),
            Triple(SyncCollections.READING_MARKS, R.string.cloud_sync_col_reading_marks, R.string.cloud_sync_col_reading_marks_desc),
            Triple(SyncCollections.PREFERENCES, R.string.cloud_sync_col_preferences, R.string.cloud_sync_col_preferences_desc),
        )

        val ctx = requireContext()
        val dp = resources.displayMetrics.density
        val text1 = ContextCompat.getColor(ctx, R.color.v3_text_1)
        val text2 = ContextCompat.getColor(ctx, R.color.v3_text_2)
        val hairlineColor = V3Palette.from(ctx).cardHairline

        specs.forEachIndexed { index, (collection, titleRes, descRes) ->
            if (index > 0) {
                val divider = View(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        maxOf(1, (0.5f * dp).toInt()),
                    ).apply {
                        topMargin = (8 * dp).toInt()
                        bottomMargin = (8 * dp).toInt()
                    }
                    setBackgroundColor(hairlineColor)
                }
                binding.syncCollectionsContainer.addView(divider)
            }

            val row = LinearLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = (56 * dp).toInt()
                setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
            }

            val texts = LinearLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (12 * dp).toInt()
                }
                orientation = LinearLayout.VERTICAL
            }

            val headerLine = LinearLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val titleView = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                setText(titleRes)
                setTextColor(text1)
                textSize = 15f
            }

            val countView = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = (8 * dp).toInt()
                }
                setTextColor(text2)
                textSize = 12f
                fontFeatureSettings = "tnum"
            }

            headerLine.addView(titleView)
            headerLine.addView(countView)

            val descView = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = (2 * dp).toInt()
                }
                setText(descRes)
                setTextColor(text2)
                textSize = 12f
                setLineSpacing(0f, 1.3f)
            }

            texts.addView(headerLine)
            texts.addView(descView)

            val switchView = SwitchCompat(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                minimumWidth = (48 * dp).toInt()
                minimumHeight = (48 * dp).toInt()
                setOnCheckedChangeListener { _, isChecked ->
                    if (!rendering) {
                        WitHaptics.toggle(this, isChecked)
                        viewModel.setCollectionEnabled(collection, isChecked)
                    }
                }
            }

            row.addView(texts)
            row.addView(switchView)
            binding.syncCollectionsContainer.addView(row)
            rowHolders.add(CollectionRowHolder(collection, titleRes, descRes, switchView, countView))
        }
    }

    private fun renderSnapshot(snapshot: CloudSyncSnapshot, importingLegacy: Boolean) {
        rendering = true
        try {
            binding.syncMasterSwitch.isChecked = snapshot.enabled
            val isSyncing = snapshot.syncState is SyncState.Syncing
            val mismatch = snapshot.syncState as? SyncState.AccountMismatch
            if (isSyncing != showingSyncProgress) {
                showingSyncProgress = isSyncing
                if (isSyncing) binding.syncNowBtn.showProgress() else binding.syncNowBtn.hideProgress()
            }
            binding.syncNowBtn.isEnabled =
                snapshot.enabled &&
                snapshot.enabledCollections.isNotEmpty() &&
                !isSyncing &&
                snapshot.currentUid > 0L &&
                mismatch == null

            if (importingLegacy != showingImportProgress) {
                showingImportProgress = importingLegacy
                if (importingLegacy) binding.syncImportMoonBtn.showProgress() else binding.syncImportMoonBtn.hideProgress()
            }
            binding.syncImportMoonBtn.isEnabled =
                !importingLegacy && snapshot.currentUid > 0L && mismatch == null

            binding.syncStatusBadge.text = formatStatusBadge(snapshot)
            binding.syncAccountMeta.text = formatAccountMeta(snapshot)

            binding.syncMismatchBox.isVisible = mismatch != null
            if (mismatch != null) {
                binding.syncMismatchText.text = getString(
                    R.string.cloud_sync_mismatch_desc,
                    mismatch.ownerUid,
                    mismatch.currentUid,
                )
            }

            for (holder in rowHolders) {
                holder.switchView.isChecked = holder.collection in snapshot.enabledCollections
                holder.switchView.isEnabled = snapshot.enabled
                val count = snapshot.localCounts[holder.collection]
                holder.countView.text = if (count != null) {
                    getString(R.string.cloud_sync_local_count, count)
                } else {
                    ""
                }
            }
        } finally {
            rendering = false
        }
    }

    private fun formatStatusBadge(snapshot: CloudSyncSnapshot): String {
        if (snapshot.currentUid <= 0L) return getString(R.string.cloud_sync_status_logged_out)
        if (!snapshot.enabled) return getString(R.string.cloud_sync_status_off)
        return when (val st = snapshot.syncState) {
            is SyncState.Syncing -> when (st.phase) {
                SyncPhase.CHECKING_META -> getString(R.string.cloud_sync_status_checking)
                SyncPhase.PULLING -> getString(R.string.cloud_sync_status_pulling)
                SyncPhase.PUSHING -> getString(R.string.cloud_sync_status_pushing)
            }
            is SyncState.Synced -> if (st.pendingCount > 0) {
                getString(R.string.cloud_sync_status_pending, st.pendingCount)
            } else {
                getString(R.string.cloud_sync_status_synced)
            }
            is SyncState.Disabled -> getString(R.string.cloud_sync_status_server_unavailable)
            is SyncState.AccountMismatch -> getString(R.string.cloud_sync_status_mismatch)
            is SyncState.Error -> getString(R.string.cloud_sync_status_error, st.message)
            is SyncState.Idle -> if (snapshot.pendingCount > 0) {
                getString(R.string.cloud_sync_status_pending, snapshot.pendingCount)
            } else {
                getString(R.string.cloud_sync_status_ready)
            }
        }
    }

    private fun formatAccountMeta(snapshot: CloudSyncSnapshot): String {
        if (snapshot.currentUid <= 0L) {
            return getString(R.string.cloud_sync_login_required)
        }
        val uidLine = getString(R.string.cloud_sync_account_uid, snapshot.currentUid)
        val timeLine = if (snapshot.lastSyncAt > 0L) {
            val formatted = DateUtils.formatDateTime(
                requireContext(),
                snapshot.lastSyncAt,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME,
            )
            getString(R.string.cloud_sync_last_time, formatted)
        } else {
            getString(R.string.cloud_sync_never_synced)
        }
        return if (snapshot.pendingCount > 0) {
            "$uidLine · $timeLine · ${getString(R.string.cloud_sync_pending_short, snapshot.pendingCount)}"
        } else {
            "$uidLine · $timeLine"
        }
    }

    private fun confirmLegacyImport() {
        WitDialog.MessageDialogBuilder(requireContext())
            .setTitle(R.string.cloud_sync_import_legacy_title)
            .setMessage(R.string.cloud_sync_import_legacy_message)
            .addAction(getString(R.string.string_187)) { d, _ -> d.dismiss() }
            .addAction(0, getString(R.string.sure), WitDialogAction.ACTION_PROP_POSITIVE) { d, _ ->
                d.dismiss()
                viewModel.importFromLegacyMoon()
            }
            .create()
            .show()
    }

    private fun confirmSwitchOwner() {
        val currentUid = viewModel.snapshot.value.currentUid
        if (currentUid <= 0L) return
        WitDialog.MessageDialogBuilder(requireContext())
            .setTitle(R.string.cloud_sync_switch_owner_title)
            .setMessage(getString(R.string.cloud_sync_switch_owner_message, currentUid))
            .addAction(getString(R.string.string_187)) { d, _ -> d.dismiss() }
            .addAction(0, getString(R.string.sure), WitDialogAction.ACTION_PROP_POSITIVE) { d, _ ->
                d.dismiss()
                viewModel.switchOwnerToCurrentAccount()
            }
            .create()
            .show()
    }

    private fun handleEffect(effect: CloudSyncSettingsViewModel.Effect) {
        when (effect) {
            CloudSyncSettingsViewModel.Effect.LoginRequired -> {
                rendering = true
                binding.syncMasterSwitch.isChecked = viewModel.snapshot.value.enabled
                rendering = false
                Toaster.show(getString(R.string.cloud_sync_login_required))
            }
            is CloudSyncSettingsViewModel.Effect.LegacyImportDone -> {
                val msg = when (val res = effect.result) {
                    is MoonImportResult.Imported -> getString(
                        R.string.cloud_sync_import_legacy_success,
                        res.version,
                        res.muteCount,
                        res.pinnedUserCount,
                    )
                    MoonImportResult.NotFound -> getString(R.string.moon_sync_no_remote)
                    MoonImportResult.NotLoggedIn -> getString(R.string.cloud_sync_login_required)
                    is MoonImportResult.AccountMismatch -> getString(
                        R.string.cloud_sync_mismatch_desc,
                        res.ownerUid,
                        res.currentUid,
                    )
                    is MoonImportResult.Failed -> getString(R.string.cloud_sync_import_legacy_failed, res.message)
                }
                Toaster.show(msg)
            }
        }
    }
}
