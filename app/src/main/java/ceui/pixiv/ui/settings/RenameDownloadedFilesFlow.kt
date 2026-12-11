package ceui.pixiv.ui.settings

import android.content.Context
import android.util.TypedValue
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.utils.Common
import ceui.pixiv.download.maintenance.RenameSweeper
import ceui.pixiv.ui.bulk.FetchProgressDialog
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.dialog.WitDialogView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 「按最新下载设置整理并迁移已下载文件」的交互流程（issue #567 / #1363）。
 * 结构照抄 [ceui.pixiv.ui.download.ImportLocalDownloadsFlow]：
 * 说明 → 扫描（可取消，绝不写库/改盘）→ 预览统计 → 确认 → 执行（FetchProgressDialog 进度）。
 */
class RenameDownloadedFilesFlow(private val host: Fragment) {

    private var scanJob: Job? = null
    private var activeDialog: WitDialog? = null
    private var observedViewLifecycle: Lifecycle? = null

    private val viewDestroyObserver = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            dismissActiveDialog()
            scanJob?.cancel()
            scanJob = null
            owner.lifecycle.removeObserver(this)
            if (observedViewLifecycle === owner.lifecycle) {
                observedViewLifecycle = null
            }
        }
    }

    /** 路径 / 命名模板改动落盘后追问一句。 */
    fun promptAfterTemplateChange() {
        promptAfterChange(R.string.rename_dl_prompt_after_save)
    }

    /** 存储位置改动落盘后追问一句；用户选择暂不迁移或取消弹窗时触发 [onDismissWithoutRun]。 */
    fun promptAfterStorageChange(onDismissWithoutRun: () -> Unit = {}) {
        promptAfterChange(R.string.rename_dl_prompt_after_storage, onDismissWithoutRun)
    }

    /** 页码起始 / 补零等其他规则改动落盘后追问一句（含 Java 调用方）。 */
    @JvmOverloads
    fun promptAfterRuleChange(onDismissWithoutRun: () -> Unit = {}) {
        promptAfterChange(R.string.rename_dl_prompt_after_rule, onDismissWithoutRun)
    }

    private fun promptAfterChange(
        messageRes: Int,
        onDismissWithoutRun: () -> Unit = {},
    ) {
        if (scanJob?.isActive == true || !isHostReadyForDialog()) return
        val ctx = host.context ?: return
        var handled = false
        fun notifyDismissWithoutRun() {
            if (handled) return
            handled = true
            onDismissWithoutRun()
        }
        val dialog = WitDialog.MessageDialogBuilder(ctx)
            .setTitle(R.string.rename_dl_title)
            .setMessage(messageRes)
            .addAction(R.string.rename_dl_later) { d, _ ->
                d.dismiss()
                notifyDismissWithoutRun()
            }
            .addAction(0, R.string.rename_dl_go, WitDialogAction.ACTION_PROP_POSITIVE) { d, _ ->
                handled = true
                d.dismiss()
                scan()
            }
            .create()
        dialog.setOnCancelListener { notifyDismissWithoutRun() }
        showDialog(dialog)
    }

    /** 设置页常驻入口：先把「会做什么、不会做什么」讲清楚再扫。 */
    fun start() {
        if (scanJob?.isActive == true || activeDialog?.isShowing == true || !isHostReadyForDialog()) return
        val ctx = host.context ?: return
        val dialog = WitDialog.MessageDialogBuilder(ctx)
            .setTitle(R.string.rename_dl_title)
            .setMessage(R.string.rename_dl_intro)
            .addAction(R.string.cancel) { d, _ -> d.dismiss() }
            .addAction(0, R.string.rename_dl_scan, WitDialogAction.ACTION_PROP_POSITIVE) { d, _ ->
                d.dismiss()
                scan()
            }
            .create()
        showDialog(dialog)
    }

    // ---- 扫描 ---------------------------------------------------------------

    private fun scan() {
        if (scanJob?.isActive == true || !isHostReadyForDialog()) return
        val ctx = host.context ?: return
        val status = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ContextCompat.getColor(ctx, R.color.rank_text_color))
            text = host.getString(R.string.rename_dl_scanning_start)
        }
        val progressDialog = object : WitDialog.CustomDialogBuilder(ctx) {
            override fun onCreateContent(dialog: WitDialog, parent: WitDialogView, context: Context): View =
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(context, 24), dp(context, 8), dp(context, 24), dp(context, 8))
                    addView(status)
                }
        }
            .setTitle(host.getString(R.string.rename_dl_scanning_title))
            .addAction(host.getString(R.string.cancel)) { d, _ ->
                scanJob?.cancel()
                d.dismiss()
            }
            .create()
        progressDialog.setCanceledOnTouchOutside(false)
        progressDialog.setOnCancelListener { scanJob?.cancel() }
        showDialog(progressDialog)

        scanJob = host.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val plan = RenameSweeper.plan(ctx.applicationContext) { scanned, toProcess ->
                    // 回调在 IO 线程。先用稳定的 Context 算好文本再向 status 自己 post；
                    // Runnable 执行时绝不能碰 host Fragment（可能已 detach）。
                    val text = ctx.getString(R.string.rename_dl_scanning_status, scanned, toProcess)
                    status.post { status.text = text }
                }
                if (progressDialog.isShowing) runCatching { progressDialog.dismiss() }
                if (!isHostReadyForDialog()) return@launch
                showPreview(plan)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "扫描失败")
                Common.showToast(ctx.getString(R.string.rename_dl_failed, e.message ?: ""))
            } finally {
                if (progressDialog.isShowing) runCatching { progressDialog.dismiss() }
                if (scanJob === coroutineContext[Job]) scanJob = null
            }
        }
    }

    // ---- 预览 + 确认 ---------------------------------------------------------

    private fun showPreview(plan: RenameSweeper.RenamePlan) {
        if (!isHostReadyForDialog()) return
        val ctx = host.context ?: return
        if (plan.entries.isEmpty()) {
            val dialog = WitDialog.MessageDialogBuilder(ctx)
                .setTitle(R.string.rename_dl_title)
                .setMessage(previewText(plan, empty = true))
                .addAction(R.string.sure) { d, _ -> d.dismiss() }
                .create()
            showDialog(dialog)
            return
        }
        val dialog = WitDialog.MessageDialogBuilder(ctx)
            .setTitle(R.string.rename_dl_preview_title)
            .setMessage(previewText(plan, empty = false))
            .addAction(R.string.cancel) { d, _ -> d.dismiss() }
            .addAction(0, R.string.rename_dl_confirm, WitDialogAction.ACTION_PROP_POSITIVE) { d, _ ->
                d.dismiss()
                commit(plan)
            }
            .create()
        showDialog(dialog)
    }

    private fun previewText(plan: RenameSweeper.RenamePlan, empty: Boolean): CharSequence = buildString {
        if (empty) appendLine(host.getString(R.string.rename_dl_empty))
        appendLine(host.getString(R.string.rename_dl_stat_total, plan.totalRows))
        if (plan.alreadyMatching > 0) {
            appendLine(host.getString(R.string.rename_dl_stat_matching, plan.alreadyMatching))
        }
        if (!empty) {
            appendLine(host.getString(R.string.rename_dl_stat_to_rename, plan.entries.size))
            val moveCount = plan.moveCount
            val renameOnlyCount = plan.renameOnlyCount
            val syncOnlyCount = plan.syncDbOnlyCount
            if (moveCount > 0) {
                appendLine("· " + host.getString(R.string.rename_dl_stat_breakdown_move, moveCount))
            }
            if (renameOnlyCount > 0) {
                appendLine("· " + host.getString(R.string.rename_dl_stat_breakdown_rename, renameOnlyCount))
            }
            if (syncOnlyCount > 0) {
                appendLine("· " + host.getString(R.string.rename_dl_stat_breakdown_sync, syncOnlyCount))
            }
        }
        val skips = listOf(
            plan.fileMissing to R.string.rename_dl_stat_missing,
            plan.needsEnrich to R.string.rename_dl_stat_enrich,
            plan.unknownPage to R.string.rename_dl_stat_page,
            plan.unknownSeriesOrder to R.string.rename_dl_stat_series_order,
            plan.nameConflicts to R.string.rename_dl_stat_conflict,
            plan.targetUnwritable to R.string.rename_dl_stat_unwritable,
            plan.broken to R.string.rename_dl_stat_broken,
            plan.ugoiraCacheZips to R.string.rename_dl_stat_cache_zip,
        ).filter { it.first > 0 }
        if (skips.isNotEmpty()) {
            appendLine()
            skips.forEach { (count, res) -> appendLine("· " + host.getString(res, count)) }
        }
    }.trimEnd()

    // ---- 执行 ---------------------------------------------------------------

    private fun commit(plan: RenameSweeper.RenamePlan) {
        if (!isHostReadyForDialog() || host.childFragmentManager.isStateSaved) return
        val ctx = host.context ?: return
        FetchProgressDialog.show(
            host.childFragmentManager,
            RenameSweeper.commit(ctx.applicationContext, plan),
            FetchProgressDialog.Config(
                title = "organize-downloads",
                headerCmd = "\$ shaft organize --apply-current-settings",
                showOpenManager = false,
                itemNoun = "files",
                stepNoun = "file",
                completedVerb = "organized",
                canceledVerb = "organized",
                closeHintRes = R.string.rename_dl_progress_close_hint,
                canceledLineRes = R.string.rename_dl_progress_canceled,
                doneTitleRes = R.string.rename_dl_progress_done_title,
                doneTotalRes = R.string.rename_dl_progress_done_total,
                donePagesRes = R.string.rename_dl_progress_done_pages,
                doneExtraRes = emptyList(),
                failedTitleRes = R.string.rename_dl_progress_failed_title,
                failedMessageRes = R.string.rename_dl_progress_failed_message,
                failedPartialRes = R.string.rename_dl_progress_failed_partial,
                keepOpenUntilDone = true,
            ),
        )
    }

    private fun isHostReadyForDialog(): Boolean {
        if (!host.isAdded || host.view == null) return false
        val activity = host.activity ?: return false
        return !activity.isFinishing && !activity.isDestroyed
    }

    private fun observeViewLifecycle() {
        val lifecycle = runCatching { host.viewLifecycleOwner.lifecycle }.getOrNull() ?: return
        if (observedViewLifecycle === lifecycle) return
        observedViewLifecycle?.removeObserver(viewDestroyObserver)
        lifecycle.addObserver(viewDestroyObserver)
        observedViewLifecycle = lifecycle
    }

    private fun showDialog(dialog: WitDialog) {
        if (!isHostReadyForDialog()) return
        observeViewLifecycle()
        dismissActiveDialog()
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        dialog.show()
    }

    private fun dismissActiveDialog() {
        val current = activeDialog ?: return
        activeDialog = null
        if (current.isShowing) {
            runCatching { current.dismiss() }
        }
    }

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).toInt()

    private companion object {
        const val TAG = "RenameDownloadedFiles"
    }
}
