package ceui.pixiv.ui.common

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.util.TypedValue
import androidx.annotation.AttrRes
import androidx.annotation.ColorInt
import androidx.appcompat.widget.Toolbar
import androidx.core.graphics.ColorUtils
import androidx.core.view.MenuItemCompat
import ceui.lisa.R

/**
 * 顶栏（Toolbar / AppBar / 顶栏 TabLayout / 状态栏）语义色解析入口。
 *
 * 十档彩色主题下 `shaftToolbarBackground == colorPrimary`、`shaftOnToolbar == #FFFFFF`；
 * 内置白色主题「初雪白」（`AppTheme.Index10`）在日间解出纯瓷白顶栏 (#FFFFFF) + 深墨前景 (#1A1A2E)，
 * 夜间解出黑曜石顶栏 (#14151A) + 雪白前景 (#F4F4F8)；浅色自定义色（如 #FFFFFF）同样自动翻深墨前景。
 */
object ToolbarThemeColors {

    @JvmStatic
    @ColorInt
    fun background(context: Context): Int {
        val resolved = resolveColorAttr(context, R.attr.shaftToolbarBackground)
            ?: resolveColorAttr(context, androidx.appcompat.R.attr.colorPrimary)
            ?: 0xFF686BDD.toInt()
        return resolved or (0xFF shl 24)
    }

    @JvmStatic
    @ColorInt
    fun foreground(context: Context): Int {
        val resolved = resolveColorAttr(context, R.attr.shaftOnToolbar)
        if (resolved != null) return resolved
        return if (isLightBackground(background(context))) 0xFF1A1A2E.toInt() else Color.WHITE
    }

    @JvmStatic
    @ColorInt
    fun mutedForeground(context: Context): Int {
        val resolved = resolveColorAttr(context, R.attr.shaftOnToolbarMuted)
        if (resolved != null) return resolved
        return ColorUtils.setAlphaComponent(foreground(context), 0xB3)
    }

    @JvmStatic
    fun isLightBackground(@ColorInt color: Int): Boolean =
        ColorUtils.calculateLuminance(color or (0xFF shl 24)) > 0.5

    @ColorInt
    private fun resolveColorAttr(context: Context, @AttrRes attr: Int): Int? {
        val tv = TypedValue()
        if (!context.theme.resolveAttribute(attr, tv, true)) return null
        return when {
            tv.resourceId != 0 && tv.type == TypedValue.TYPE_STRING -> null
            tv.resourceId != 0 -> androidx.core.content.ContextCompat.getColor(context, tv.resourceId)
            tv.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT -> tv.data
            else -> null
        }
    }
}

/**
 * 顶栏（toolbar_layout.xml 那套）上的 menu icon 统一按当前顶栏前景色着色（彩色顶栏为白，
 * 白色主题日间为深墨，disabled 时半透明）。项目里的 V3 菜单 icon（ic_v3_export_24 /
 * ic_select_all_24 …）fillColor 焊死的是 v3_text_1，那是给 v3_bg 浅底 sheet 用的。
 * inflateMenu / setIcon 之后调一次即可。
 *
 * 走 MenuItemCompat：MenuItem.setIconTintList 是 API 26 才进 framework 的接口方法，
 * 直接赋值在 API 24/25 会 NoSuchMethodError。
 */
fun Toolbar.tintMenuIconsWhite() {
    val fg = ToolbarThemeColors.foreground(context)
    val tintList = ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
        intArrayOf(ColorUtils.setAlphaComponent(fg, 0x80), fg),
    )
    val menu = menu
    for (i in 0 until menu.size()) {
        MenuItemCompat.setIconTintList(menu.getItem(i), tintList)
    }
}
