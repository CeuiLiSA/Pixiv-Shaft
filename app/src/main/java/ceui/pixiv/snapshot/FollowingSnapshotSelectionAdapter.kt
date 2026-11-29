package ceui.pixiv.snapshot

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.fragments.PAYLOAD_HISTORY_SELECTION
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape

internal class FollowingSnapshotSelectionAdapter(
    private val formatTime: (Long) -> String,
    private val onToggle: (String) -> Unit,
) : ListAdapter<FollowingSnapshotSelectionAdapter.Item, FollowingSnapshotSelectionAdapter.Holder>(
    object : DiffUtil.ItemCallback<Item>() {
        override fun areItemsTheSame(old: Item, new: Item) = old.summary.record.id == new.summary.record.id
        override fun areContentsTheSame(old: Item, new: Item) = old == new

        override fun getChangePayload(old: Item, new: Item): Any? =
            if (old.summary == new.summary && old.selected != new.selected) PAYLOAD_HISTORY_SELECTION else null
    },
) {
    data class Item(val summary: FollowingSnapshotSummary, val selected: Boolean)

    class Holder(
        root: View,
        val title: TextView,
        val source: TextView,
        val details: TextView,
        val check: AppCompatCheckBox,
    ) : RecyclerView.ViewHolder(root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val context = parent.context
        val palette = V3Palette.from(context)
        val muted = context.color(R.color.v3_text_2)
        val title = context.label("", 16f, 600).apply { lineHeightRatio(1.25f) }
        val source = context.label("", 13f, 500, muted).apply { lineHeightRatio(1.3f) }
        val details = context.label("", 13f, 400, muted).apply { lineHeightRatio(1.3f) }
        val check = AppCompatCheckBox(context).apply {
            buttonTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(palette.textAccent, muted),
            )
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val root = LinearLayout(context).apply {
            layoutParams = RecyclerView.LayoutParams(-1, -2)
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(48)
            setPaddingRelative(0, context.dp(12), 0, context.dp(12))
            background = context.ripple(null, shape(0f, Color.WHITE))
            isFocusable = true
            ViewCompat.setScreenReaderFocusable(this, true)
            ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = CheckBox::class.java.name
                    info.isCheckable = true
                    info.isChecked = check.isChecked
                }
            })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(title)
                addView(source, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(4) })
                addView(details, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(4) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(check, LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(8) })
        }
        return Holder(root, title, source, details, check)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val (summary, selected) = getItem(position)
        val context = holder.itemView.context
        val record = summary.record
        holder.title.text = formatTime(record.capturedAt)
        holder.source.text = record.sourceLabel(context)
        holder.details.text = if (summary.automatic == null) {
            context.getString(R.string.snapshot_following_read_failed)
        } else {
            val publicSide = sideLabel(context, R.string.public_like_user, summary.publicCount)
            val privateSide = sideLabel(context, R.string.private_like_user, summary.privateCount)
            val mode = context.getString(if (summary.automatic) R.string.snapshot_auto_badge else R.string.snapshot_following_manual)
            context.getString(R.string.snapshot_following_selection_details, mode, publicSide, privateSide)
        }
        bindChecked(holder, selected)
        holder.itemView.setOnClickListener { onToggle(record.id) }
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: List<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it === PAYLOAD_HISTORY_SELECTION }) {
            bindChecked(holder, getItem(position).selected)
        } else {
            onBindViewHolder(holder, position)
        }
    }

    private fun bindChecked(holder: Holder, selected: Boolean) {
        holder.check.isChecked = selected
        holder.check.jumpDrawablesToCurrentState()
    }

    private fun sideLabel(context: Context, label: Int, count: Int?): String {
        val value = if (count != null) context.getString(R.string.snapshot_following_selection_count, count)
            else context.getString(R.string.snapshot_following_selection_unsynced)
        return context.getString(R.string.snapshot_following_selection_side, context.getString(label), value)
    }
}

internal fun FollowingSnapshotRecord.sourceLabel(context: Context): String {
    val owner = context.getString(R.string.snapshot_following_source_uid, sourceUid)
    return if (imported) context.getString(R.string.snapshot_following_time_source, owner,
        context.getString(R.string.snapshot_following_imported)) else owner
}
