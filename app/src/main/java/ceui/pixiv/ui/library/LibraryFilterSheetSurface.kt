package ceui.pixiv.ui.library

import android.graphics.Color
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.core.view.updateLayoutParams
import ceui.pixiv.utils.letDrawBehindNavBar
import ceui.pixiv.witstudio.theme.dp
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlin.math.roundToInt

internal fun BottomSheetDialog.configureLibraryFilterSurface(toolbar: View?) {
    val sheet = checkNotNull(findViewById<View>(com.google.android.material.R.id.design_bottom_sheet))
    val sheetBehavior = behavior
    fun fitBelowToolbar() {
        val height = toolbar?.libraryFilterSheetHeight()
            ?: (context.resources.displayMetrics.heightPixels * 0.88).roundToInt()
        sheetBehavior.maxHeight = height
        // Material's maxHeight setter does not request a layout. Set the real height before show().
        sheet.updateLayoutParams { this.height = height }
    }
    fitBelowToolbar()
    if (toolbar != null && !toolbar.isLaidOut) toolbar.doOnLayout { fitBelowToolbar() }
    sheetBehavior.skipCollapsed = true
    sheetBehavior.state = BottomSheetBehavior.STATE_EXPANDED
    sheet.setBackgroundColor(Color.TRANSPARENT)
    sheet.letDrawBehindNavBar()
}

private fun View.libraryFilterSheetHeight(): Int {
    val root = rootView
    val windowHeight = root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
    val location = IntArray(2)
    root.getLocationOnScreen(location)
    val windowTop = location[1]

    val toolbarBottom = if (isLaidOut) {
        // Anchor to the toolbar's expanded position even when the AppBar has scrolled away.
        val viewport = (parent as? AppBarLayout)?.parent as? View
        (viewport ?: this).getLocationOnScreen(location)
        location[1] + if (viewport == null) height else bottom
    } else {
        val statusBar = ViewCompat.getRootWindowInsets(this)
            ?.getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout())?.top ?: 0
        val toolbarHeight = layoutParams?.height?.takeIf { it > 0 } ?: context.dp(56)
        windowTop + statusBar + toolbarHeight
    }
    return (windowHeight - (toolbarBottom - windowTop)).coerceAtLeast(1)
}
