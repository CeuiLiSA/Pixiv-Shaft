package ceui.pixiv.chat.ui

import android.text.Selection
import android.text.Spannable
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.core.text.util.LinkifyCompat

/** LinkMovementMethod handles UP even when the view already handled a long press. */
internal fun TextView.bindChatLinks(row: View, enabled: Boolean, linkColor: Int) {
    if (!enabled || !LinkifyCompat.addLinks(this, Linkify.WEB_URLS)) {
        movementMethod = null
        setOnLongClickListener(null)
        isLongClickable = false
        isClickable = false
        return
    }
    var handledLongPress = false
    movementMethod = object : LinkMovementMethod() {
        override fun onTouchEvent(widget: TextView, buffer: Spannable, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> handledLongPress = false
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (handledLongPress) {
                    Selection.removeSelection(buffer)
                    return true
                }
            }
            return super.onTouchEvent(widget, buffer, event)
        }
    }
    setOnLongClickListener {
        handledLongPress = row.performLongClick()
        handledLongPress
    }
    setLinkTextColor(linkColor)
}
