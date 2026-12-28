package ceui.lisa.transformer

import android.app.Activity
import android.content.Context
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.activities.VActivity
import ceui.lisa.utils.Common
import ceui.lisa.utils.Local
import ceui.pixiv.witstudio.dialog.WitDialog

/**
 * 作品一级详情翻页动画统一选择弹窗（供「设置 · 看图与详情」与作品详情页右上角「更多」菜单共用）。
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

    /** 详情页右上角「更多」菜单项文案：展示当前生效的翻页动画风格。 */
    @JvmStatic
    fun menuItemLabel(context: Context): String {
        val current = IllustDetailPageTransformer.currentConfiguredStyle()
        return context.getString(
            R.string.detail_page_transform_menu,
            context.getString(current.titleRes),
        )
    }

    /**
     * 作品详情页右上角「更多」菜单快捷入口：弹出统一选择器，选中后落盘配置；
     * 若宿主为 [VActivity]，立即热切当前 ViewPager 的翻页着色器。
     */
    @JvmStatic
    fun showForDetailActivity(activity: Activity): WitDialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val current = IllustDetailPageTransformer.currentConfiguredStyle()
        return show(activity, current) { selected ->
            Shaft.sSettings?.let { settings ->
                settings.detailPageTransformerType = selected.id
                Local.setSettings(settings)
            }
            (activity as? VActivity)?.applyDetailTransitionStyle(selected)
            Common.showToast(activity.getString(R.string.string_428))
        }
    }
}
