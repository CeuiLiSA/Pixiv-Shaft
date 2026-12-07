package ceui.pixiv.ui.debug

import android.content.Context
import ceui.lisa.R
import ceui.pixiv.db.DbCallTracker
import ceui.pixiv.witstudio.dialog.WitDialog

/**
 * 仅 Debug 可见：在「设置 → 试验性」中手动触发一次数据库高耗时模拟，
 * 弹窗选择「前台」或「后台」，用于分别验证旧版不可取消弹窗与非本页横幅 Banner。
 */
object DebugDbStallTrigger {

    @JvmStatic
    fun show(context: Context) {
        val items: Array<CharSequence> = arrayOf(
            context.getString(R.string.debug_db_stall_option_foreground),
            context.getString(R.string.debug_db_stall_option_background),
        )
        WitDialog.MenuDialogBuilder(context)
            .setTitle(context.getString(R.string.debug_db_stall_dialog_title))
            .addItems(items) { dialog, which ->
                dialog.dismiss()
                DbCallTracker.simulateSlowCallForDebug(fromCurrentPage = (which == 0))
            }
            .show()
    }
}
