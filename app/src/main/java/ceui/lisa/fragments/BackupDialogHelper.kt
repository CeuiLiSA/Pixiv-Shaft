package ceui.lisa.fragments

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.widget.AppCompatImageView
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.database.AppDatabase
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.history.BackupHistoryMode
import ceui.pixiv.witstudio.R as WitR
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.dialog.WitDialogView
import ceui.pixiv.witstudio.theme.WitDisplay
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

object BackupDialogHelper {

    private data class BackupCounts(
        val legacyCount: Int,
        val currentAccountCount: Int,
    )

    private data class HistoryOption(
        val mode: BackupHistoryMode,
        val label: String,
    )

    @JvmStatic
    @JvmOverloads
    fun showLocalBackupDialog(
        fragment: Fragment,
        onConfirm: (BackupHistoryMode) -> Unit,
        onLoadingFinished: Runnable? = null,
    ) {
        val activity = fragment.activity
        if (activity == null || activity.isFinishing || activity.isDestroyed || fragment.view == null) {
            onLoadingFinished?.run()
            return
        }
        val appContext = activity.applicationContext
        val currentUid = SessionManager.loggedInUid

        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val counts = try {
                withContext(Dispatchers.IO) {
                    val db = AppDatabase.getAppDatabase(appContext)
                    val legacyCount = db.downloadDao().viewHistoryCount
                    val currentCount = db.localHistoryDao().countByUid(currentUid)
                    BackupCounts(legacyCount, currentCount)
                }
            } finally {
                onLoadingFinished?.run()
            }
            if (!fragment.isAdded || activity.isFinishing || activity.isDestroyed) return@launch
            showBackupOptionsDialog(activity, counts, onConfirm)
        }
    }

    private fun showBackupOptionsDialog(
        activity: FragmentActivity,
        counts: BackupCounts,
        onConfirm: (BackupHistoryMode) -> Unit,
    ) {
        val options = buildList {
            if (counts.legacyCount > 0) {
                add(
                    HistoryOption(
                        BackupHistoryMode.CURRENT_ACCOUNT,
                        activity.getString(R.string.backup_history_option_new_current, counts.currentAccountCount),
                    )
                )
                add(
                    HistoryOption(
                        BackupHistoryMode.ALL_ACCOUNTS_ISOLATED,
                        activity.getString(R.string.backup_history_option_new_all_isolated),
                    )
                )
                add(
                    HistoryOption(
                        BackupHistoryMode.ALL_ACCOUNTS_MERGED,
                        activity.getString(R.string.backup_history_option_new_all_merged),
                    )
                )
                add(
                    HistoryOption(
                        BackupHistoryMode.LEGACY_GLOBAL,
                        activity.getString(R.string.backup_history_option_legacy_global, counts.legacyCount),
                    )
                )
            } else {
                add(
                    HistoryOption(
                        BackupHistoryMode.CURRENT_ACCOUNT,
                        activity.getString(R.string.backup_history_option_current_only, counts.currentAccountCount),
                    )
                )
                add(
                    HistoryOption(
                        BackupHistoryMode.ALL_ACCOUNTS_ISOLATED,
                        activity.getString(R.string.backup_history_option_all_isolated),
                    )
                )
                add(
                    HistoryOption(
                        BackupHistoryMode.ALL_ACCOUNTS_MERGED,
                        activity.getString(R.string.backup_history_option_all_merged),
                    )
                )
            }
        }

        val builder = LocalBackupDialogBuilder(activity, options)
        builder
            .setTitle(activity.getString(R.string.string_420))
            .addAction(activity.getString(R.string.string_187)) { dialog, _ ->
                dialog.dismiss()
            }
            .addAction(0, R.string.sure, WitDialogAction.ACTION_PROP_POSITIVE) { dialog, _ ->
                onConfirm(builder.selectedMode())
                dialog.dismiss()
            }
            .create()
            .show()
    }

    @JvmStatic
    fun resolveSingleAccountUidOnRestore(
        activity: FragmentActivity?,
        sourceUid: Long,
        currentUid: Long,
    ): Long {
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            throw CancellationException("Host activity unavailable during UID selection")
        }
        val result = AtomicLong(currentUid)
        val answered = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.post {
            if (activity.isFinishing || activity.isDestroyed ||
                activity.lifecycle.currentState == Lifecycle.State.DESTROYED
            ) {
                latch.countDown()
                return@post
            }
            var dialog: WitDialog? = null
            var observer: LifecycleEventObserver? = null
            try {
                val currentLabel = if (currentUid > 0L) {
                    "UID: $currentUid"
                } else {
                    activity.getString(R.string.restore_history_uid_device)
                }
                val created = WitDialog.MessageDialogBuilder(activity)
                    .setCancelable(false)
                    .setCanceledOnTouchOutside(false)
                    .setStackedMultilineActions()
                    .setTitle(R.string.restore_history_uid_mismatch_title)
                    .setMessage(
                        activity.getString(
                            R.string.restore_history_uid_mismatch_message,
                            sourceUid,
                            currentLabel,
                        )
                    )
                    .addAction(
                        activity.getString(R.string.restore_history_to_source_uid, sourceUid)
                    ) { d, _ ->
                        result.set(sourceUid)
                        answered.set(true)
                        d.dismiss()
                        latch.countDown()
                    }
                    .addAction(
                        0,
                        R.string.restore_history_to_current_uid,
                        WitDialogAction.ACTION_PROP_POSITIVE,
                    ) { d, _ ->
                        result.set(currentUid)
                        answered.set(true)
                        d.dismiss()
                        latch.countDown()
                    }
                    .create()
                dialog = created
                val lifecycleObserver = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_DESTROY) {
                        if (created.isShowing) {
                            runCatching { created.dismiss() }
                        }
                        latch.countDown()
                    }
                }
                observer = lifecycleObserver
                activity.lifecycle.addObserver(lifecycleObserver)
                created.setOnDismissListener {
                    activity.lifecycle.removeObserver(lifecycleObserver)
                    latch.countDown()
                }
                created.show()
            } catch (t: Throwable) {
                Timber.w(t, "Failed to show restore UID mismatch dialog")
                observer?.let { activity.lifecycle.removeObserver(it) }
                dialog?.let { runCatching { it.dismiss() } }
                latch.countDown()
            }
        }
        try {
            latch.await()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("Interrupted during UID selection")
        }
        if (!answered.get()) {
            throw CancellationException("Restore cancelled before UID selection")
        }
        return result.get()
    }

    private class LocalBackupDialogBuilder(
        context: Context,
        private val options: List<HistoryOption>,
    ) : WitDialog.CustomDialogBuilder(context) {

        private var checked = false
        private var selectedIndex = 0
        private var checkBoxView: AppCompatImageView? = null
        private var optionsContainer: LinearLayout? = null
        private var warningView: AppCompatTextView? = null
        private val radioViews = ArrayList<AppCompatImageView>(options.size)

        fun selectedMode(): BackupHistoryMode =
            if (!checked) BackupHistoryMode.NONE else options[selectedIndex].mode

        override fun onCreateContent(
            dialog: WitDialog,
            parent: WitDialogView,
            context: Context,
        ): View {
            val padH = WitDisplay.dp2px(context, 24)
            val padTop = WitDisplay.dp2px(context, if (hasTitle()) 8 else 24)
            val padBottom = WitDisplay.dp2px(context, 16)

            val column = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padH, padTop, padH, padBottom)
            }

            val mainRow = buildCheckRow(
                context,
                context.getString(R.string.string_423),
                indentDp = 0,
                textColorRes = WitR.color.wit_text_1,
            ) { checkBoxView = it }.apply {
                setOnClickListener {
                    checked = !checked
                    syncState(context)
                }
            }
            column.addView(
                mainRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )

            val indentDp = 22 + 10
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            val warning = AppCompatTextView(context).apply {
                text = context.getString(R.string.backup_history_isolated_old_version_warning)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(palette.textAccent)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(WitDisplay.dp2px(context, indentDp + 32), WitDisplay.dp2px(context, 4), 0, WitDisplay.dp2px(context, 4))
                visibility = View.GONE
            }
            warningView = warning

            radioViews.clear()
            options.forEachIndexed { index, option ->
                lateinit var iconRef: AppCompatImageView
                val optionRow = buildCheckRow(
                    context,
                    option.label,
                    indentDp = indentDp,
                    textColorRes = WitR.color.wit_text_2,
                ) { iconRef = it }.apply {
                    setOnClickListener {
                        selectedIndex = index
                        syncState(context)
                    }
                }
                radioViews.add(iconRef)
                container.addView(
                    optionRow,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = WitDisplay.dp2px(context, 8)
                    },
                )
                if (option.mode == BackupHistoryMode.ALL_ACCOUNTS_ISOLATED) {
                    container.addView(
                        warning,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                }
            }

            optionsContainer = container
            column.addView(
                container,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )

            syncState(context)
            return wrapWithScroll(column)
        }

        private fun syncState(context: Context) {
            val offColor = ContextCompat.getColor(context, WitR.color.wit_text_3)
            checkBoxView?.let { icon ->
                icon.setImageResource(
                    if (checked) {
                        WitR.drawable.wit_ic_dialog_checkbox_on
                    } else {
                        WitR.drawable.wit_ic_dialog_checkbox_off
                    }
                )
                icon.imageTintList = ColorStateList.valueOf(if (checked) palette.textAccent else offColor)
            }
            optionsContainer?.visibility = if (checked) View.VISIBLE else View.GONE
            radioViews.forEachIndexed { index, icon ->
                val selected = index == selectedIndex
                icon.setImageResource(
                    if (selected) {
                        WitR.drawable.wit_ic_dialog_checkbox_on
                    } else {
                        WitR.drawable.wit_ic_dialog_checkbox_off
                    }
                )
                icon.imageTintList = ColorStateList.valueOf(if (selected) palette.textAccent else offColor)
            }
            val showWarning = checked && options[selectedIndex].mode == BackupHistoryMode.ALL_ACCOUNTS_ISOLATED
            warningView?.visibility = if (showWarning) View.VISIBLE else View.GONE
        }

        private fun buildCheckRow(
            context: Context,
            label: CharSequence,
            indentDp: Int,
            textColorRes: Int,
            registerIcon: (AppCompatImageView) -> Unit,
        ): LinearLayout {
            val size = WitDisplay.dp2px(context, 22)
            val space = WitDisplay.dp2px(context, 10)
            return LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = WitDisplay.dp2px(context, 40)
                if (indentDp > 0) {
                    setPadding(WitDisplay.dp2px(context, indentDp), 0, 0, 0)
                }
                val icon = AppCompatImageView(context)
                registerIcon(icon)
                addView(
                    icon,
                    LinearLayout.LayoutParams(size, size).apply {
                        marginEnd = space
                    },
                )
                addView(
                    AppCompatTextView(context).apply {
                        text = label
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        setTextColor(ContextCompat.getColor(context, textColorRes))
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
            }
        }
    }
}
