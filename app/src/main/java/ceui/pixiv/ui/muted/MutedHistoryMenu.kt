package ceui.pixiv.ui.muted

import android.view.View
import ceui.lisa.R
import ceui.pixiv.ui.common.ToolbarThemeColors
import ceui.pixiv.witstudio.widget.WitLiquidGlassMenu

/**
 * 屏蔽记录页右上角更多菜单（液态玻璃风格）。
 * 用户要求：无选项图标。
 */
object MutedHistoryMenu {

    @JvmStatic
    fun show(
        anchor: View,
        onExport: Runnable,
        onImport: Runnable,
    ) {
        val context = anchor.context
        val barBg = ToolbarThemeColors.background(context)
        WitLiquidGlassMenu.show(anchor) {
            borderless = true
            startPlatterColor = barBg
            anchorIconRes = ceui.pixiv.witstudio.R.drawable.wit_ic_more_vert
            item(context.getString(R.string.mute_records_export)) {
                onExport.run()
            }
            item(context.getString(R.string.mute_records_import)) {
                onImport.run()
            }
        }
    }
}
