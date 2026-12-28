package ceui.pixiv.ui.navigation.drawer

import android.view.View
import ceui.lisa.R
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.haptic.WitHaptics
import com.hjq.toast.Toaster

/** 把列表的手势接到 [DrawerMenuViewModel]，首页抽屉与设置页共用同一套触感、提示和确认。 */
internal class DrawerMenuBinder(
    private val list: DrawerMenuListView,
    private val viewModel: DrawerMenuViewModel,
    private val onOpen: (DrawerEntry) -> Unit,
) : DrawerMenuListView.Listener {

    override fun onOpen(entry: DrawerEntry) = onOpen.invoke(entry)

    override fun onEditRequested() = viewModel.setEditing(true)

    override fun onHide(source: View, entry: DrawerEntry) {
        WitHaptics.toggle(source, false)
        viewModel.hide(entry)
    }

    override fun onShow(source: View, entry: DrawerEntry) {
        WitHaptics.toggle(source, true)
        viewModel.show(entry)
    }

    override fun onPin(source: View, entry: DrawerEntry) {
        if (viewModel.pin(entry)) {
            WitHaptics.toggle(source, true)
        } else {
            WitHaptics.reject(source)
            Toaster.show(list.context.getString(R.string.drawer_quick_full, DrawerCustomization.MAX_QUICK))
        }
    }

    override fun onUnpin(source: View, entry: DrawerEntry) {
        WitHaptics.toggle(source, false)
        viewModel.unpin(entry)
    }

    override fun onQuickReordered(order: List<DrawerEntry>) = viewModel.reorderQuick(order)

    override fun onSectionReordered(section: DrawerSection, order: List<DrawerEntry>) =
        viewModel.reorderSection(section, order)

    override fun onResetRequested() {
        val context = list.context
        WitDialog.MessageDialogBuilder(context)
            .setTitle(context.getString(R.string.novel_header_reset))
            .setMessage(context.getString(R.string.drawer_reset_message))
            .addAction(R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .addAction(0, R.string.novel_header_reset, WitDialogAction.ACTION_PROP_NEGATIVE) { dialog, _ ->
                dialog.dismiss()
                viewModel.reset()
                WitHaptics.confirm(list)
            }
            .show()
    }
}
