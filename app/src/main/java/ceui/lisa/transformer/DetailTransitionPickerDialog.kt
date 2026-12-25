package ceui.lisa.transformer

import android.content.Context
import ceui.lisa.R
import ceui.pixiv.witstudio.dialog.WitDialog

/**
 * 作品一级详情翻页动画统一选择弹窗（供「设置 · 看图与详情」与 [ceui.lisa.activities.VActivity] 顶部快捷胶囊共用）。
 */
object DetailTransitionPickerDialog {

    fun interface OnStyleSelectedListener {
        fun onStyleSelected(style: IllustDetailTransitionStyle)
    }

    @JvmStatic
    fun show(
        context: Context,
        currentStyle: IllustDetailTransitionStyle,
        listener: OnStyleSelectedListener,
    ): WitDialog {
        val styles = IllustDetailTransitionStyle.allEntries()
        val currentIndex = IllustDetailTransitionStyle.indexOfId(currentStyle.id)
        val titles = Array(styles.size) { index ->
            context.getString(styles[index].titleRes)
        }
        val builder = WitDialog.CheckableDialogBuilder(context)
            .setTitle(R.string.detail_page_transform_title)
            .setCheckedIndex(currentIndex)
            .setCollapsibleHint(context.getString(R.string.detail_page_transform_hint))
        builder.addTitleAction(
            R.drawable.ic_help_outline_black_24dp,
            context.getString(R.string.detail_page_transform_help_desc),
        ) {
            builder.setHintExpanded(!builder.isHintExpanded)
        }
        builder.addItems(titles) { dialog, which ->
            if (which != currentIndex) {
                listener.onStyleSelected(IllustDetailTransitionStyle.fromIndex(which))
            }
            dialog.dismiss()
        }
        val dialog = builder.create()
        for (i in styles.indices) {
            builder.setItemStatus(i, context.getString(styles[i].subtitleRes), null)
        }
        dialog.show()
        return dialog
    }
}
