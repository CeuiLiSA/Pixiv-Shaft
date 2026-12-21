package ceui.pixiv.ui.settings

import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.AppCompatTextView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import ceui.lisa.http.CfEdgeDiscovery
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.dialog.WitDialogView
import kotlinx.coroutines.launch

object CfEdgeDiscoveryDialog {
    @JvmStatic
    fun show(context: Context, owner: LifecycleOwner, discovery: CfEdgeDiscovery) {
        lateinit var reportView: AppCompatTextView
        val builder = object : WitDialog.MessageDialogBuilder(context) {
            override fun onCreateContent(dialog: WitDialog, parent: WitDialogView, context: Context): View? =
                super.onCreateContent(dialog, parent, context)?.also {
                    reportView = (it as ViewGroup).getChildAt(0) as AppCompatTextView
                }
        }
        val dialog = builder
            .setTitle("Cloudflare 边缘探测")
            .setMessage(discovery.currentReport())
            .addAction(0, "立即探测", WitDialogAction.ACTION_PROP_POSITIVE) { _, _ -> discovery.runNow(owner) }
            .addAction("清理记录") { _, _ -> discovery.clearMeasurements() }
            .create()
        dialog.show()
        val observation = owner.lifecycleScope.launch {
            discovery.report.collect { if (it.isNotBlank()) reportView.text = it }
        }
        dialog.setOnDismissListener { observation.cancel() }
    }
}
