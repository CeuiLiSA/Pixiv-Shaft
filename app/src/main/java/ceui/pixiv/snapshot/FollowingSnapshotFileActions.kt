package ceui.pixiv.snapshot

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.utils.Common
import ceui.pixiv.db.mirror.BookmarkMirrorService
import ceui.pixiv.session.SessionManager
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/** 关注快照的系统文件选择器和本地操作。 */
internal class FollowingSnapshotFileActions(
    private val fragment: Fragment,
    private val bookmarkMirrorProvider: () -> BookmarkMirrorService,
    private val onSelectionFinished: () -> Unit,
) {
    private data class ExportRequest(val ownerUid: Long, val ids: List<String>)

    private var pendingImportOwnerUid = 0L
    private var pendingExport: ExportRequest? = null
    private var activeDialog: WitDialog? = null
    private var loadingDialog: WitDialog? = null

    private val importLauncher = fragment.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val ownerUid = pendingImportOwnerUid
        pendingImportOwnerUid = 0L
        if (ownerUid > 0 && uris.isNotEmpty()) importFiles(ownerUid, uris)
    }

    private val singleExportLauncher = fragment.registerForActivityResult(
        ActivityResultContracts.CreateDocument(FollowingSnapshotArchive.MIME_TYPE),
    ) { uri -> onExportDestination(uri, folder = false) }

    private val folderExportLauncher = fragment.registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri -> onExportDestination(uri, folder = true) }

    fun restoreState(state: Bundle) {
        pendingImportOwnerUid = state.getLong(STATE_IMPORT_OWNER)
        val ids = state.getStringArrayList(STATE_EXPORT_IDS)
        val ownerUid = state.getLong(STATE_EXPORT_OWNER)
        if (ownerUid > 0 && !ids.isNullOrEmpty()) pendingExport = ExportRequest(ownerUid, ids)
    }

    fun saveState(state: Bundle) {
        state.putLong(STATE_IMPORT_OWNER, pendingImportOwnerUid)
        pendingExport?.let {
            state.putLong(STATE_EXPORT_OWNER, it.ownerUid)
            state.putStringArrayList(STATE_EXPORT_IDS, ArrayList(it.ids))
        }
    }

    fun launchImport() {
        val ownerUid = currentOwner() ?: return
        pendingImportOwnerUid = ownerUid
        importLauncher.launch(FollowingSnapshotArchive.importMimeTypes)
    }

    fun launchExport(records: List<FollowingSnapshotRecord>) {
        if (records.isEmpty()) return
        val ownerUid = currentOwner() ?: return
        pendingExport = ExportRequest(ownerUid, records.map { it.id })
        if (records.size == 1) {
            val record = records.single()
            singleExportLauncher.launch(FollowingSnapshotArchive.fileName(record.sourceUid, record.capturedAt))
        } else {
            folderExportLauncher.launch(null)
        }
    }

    fun dismissDialogs() {
        activeDialog?.let { if (it.isShowing) it.dismiss() }
        activeDialog = null
        loadingDialog?.let { if (it.isShowing) it.dismiss() }
        loadingDialog = null
    }

    fun confirmDelete(records: List<FollowingSnapshotRecord>) {
        if (records.isEmpty()) return
        val ownerUid = currentOwner() ?: return
        val ids = records.mapTo(HashSet()) { it.id }
        val context = fragment.context ?: return
        activeDialog?.let { if (it.isShowing) it.dismiss() }
        val dialog = WitDialog.MessageDialogBuilder(context)
            .setTitle(R.string.snapshot_batch_delete)
            .setMessage(context.getString(R.string.snapshot_batch_delete_confirm, ids.size))
            .addAction(R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .addAction(0, R.string.snapshot_delete, WitDialogAction.ACTION_PROP_NEGATIVE) { dialog, _ ->
                dialog.dismiss()
                delete(ownerUid, ids)
            }
            .create()
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        activeDialog = dialog
        dialog.show()
    }

    private fun delete(ownerUid: Long, ids: Set<String>) {
        val owner = fragment.viewLifecycleOwnerLiveData.value ?: return
        val uiContext = fragment.context ?: return
        val appContext = uiContext.applicationContext
        owner.lifecycleScope.launch {
            try {
                val deleted = bookmarkMirrorProvider().deleteFollowingSnapshots(ownerUid, ids)
                val message = if (deleted == ids.size) {
                    uiContext.getString(R.string.snapshot_delete_success)
                } else {
                    uiContext.getString(R.string.snapshot_following_delete_result, deleted, ids.size - deleted)
                }
                Common.showToast(message)
                if (deleted > 0) onSelectionFinished()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.w(error, "删除关注快照失败")
                Common.showToast(uiContext.getString(R.string.snapshot_delete_failed))
            }
        }
    }

    private fun importFiles(ownerUid: Long, uris: List<Uri>) = runFileOperation(R.string.snapshot_importing) { uiContext, appContext ->
        val mirror = bookmarkMirrorProvider()
        var added = 0
        var skipped = 0
        var failed = 0
        for (uri in uris) {
            try {
                val data = withContext(Dispatchers.IO) { FollowingSnapshotArchive.read(appContext, uri) }
                when (mirror.importFollowingSnapshot(ownerUid, data)) {
                    FollowingSnapshotImportResult.ADDED -> added++
                    FollowingSnapshotImportResult.DUPLICATE,
                    FollowingSnapshotImportResult.OUTSIDE_RETENTION -> skipped++
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.w(error, "导入关注快照失败")
                failed++
            }
        }
        Common.showToast(uiContext.getString(R.string.snapshot_following_import_result, added, skipped, failed))
    }

    private fun onExportDestination(uri: Uri?, folder: Boolean) {
        val request = pendingExport
        pendingExport = null
        if (uri == null || request == null) return
        runFileOperation(R.string.snapshot_exporting) { uiContext, appContext ->
            val mirror = bookmarkMirrorProvider()
            var exported = 0
            var failureReasonRes: Int? = null
            for (id in request.ids) {
                try {
                    val data = mirror.exportFollowingSnapshot(request.ownerUid, id)
                    withContext(Dispatchers.IO) {
                        if (folder) FollowingSnapshotArchive.writeToDirectory(appContext, uri, data)
                        else FollowingSnapshotArchive.write(appContext, uri, data)
                    }
                    exported++
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    failureReasonRes = (error as? FollowingSnapshotException)?.userMessageRes
                    Timber.w(error, "导出关注快照失败")
                }
            }
            when {
                exported == request.ids.size -> {
                    Common.showToast(uiContext.getString(R.string.snapshot_export_success))
                    onSelectionFinished()
                }
                request.ids.size == 1 -> {
                    val message = failureReasonRes?.let {
                        uiContext.getString(R.string.snapshot_export_failed, uiContext.getString(it))
                    } ?: uiContext.getString(R.string.snapshot_following_export_failed)
                    Common.showToast(message)
                }
                else -> Common.showToast(
                    uiContext.getString(R.string.snapshot_following_export_result, exported, request.ids.size - exported),
                )
            }
        }
    }

    private fun runFileOperation(message: Int, action: suspend (uiContext: Context, appContext: Context) -> Unit) {
        val owner = fragment.viewLifecycleOwnerLiveData.value ?: return
        val uiContext = fragment.context ?: return
        val appContext = uiContext.applicationContext
        loadingDialog?.let { if (it.isShowing) it.dismiss() }
        val dialog = fragment.showSnapshotLoadingDialog(uiContext.getString(message))
        loadingDialog = dialog
        owner.lifecycleScope.launch {
            try {
                action(uiContext, appContext)
            } finally {
                if (loadingDialog === dialog) {
                    loadingDialog = null
                    if (dialog.isShowing) dialog.dismiss()
                }
            }
        }
    }

    private fun currentOwner(): Long? {
        val uid = SessionManager.loggedInUid
        if (uid > 0) return uid
        Common.showToast(fragment.getString(R.string.snapshot_following_sign_in))
        return null
    }

    private companion object {
        const val STATE_IMPORT_OWNER = "followingImportOwnerUid"
        const val STATE_EXPORT_OWNER = "followingExportOwnerUid"
        const val STATE_EXPORT_IDS = "followingExportIds"
    }
}
