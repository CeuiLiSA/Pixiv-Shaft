package ceui.pixiv.ui.navigation.drawer

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pillButton

/**
 * 侧边栏的入口列表：常用磁贴 + 连通分段的分组行，浏览与编辑是同一个列表的两种状态（#1482）。
 *
 * 首页抽屉和「设置 · 自定义侧边栏」共用它，编辑时看到的就是最终的样子。
 * 只负责画和手势：[submit] 进、[Listener] 出，数据的真源在 [DrawerMenuStore]。
 */
internal class DrawerMenuListView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : RecyclerView(context, attrs) {

    interface Listener {
        fun onOpen(entry: DrawerEntry)
        fun onEditRequested()
        fun onHide(source: View, entry: DrawerEntry)
        fun onShow(source: View, entry: DrawerEntry)
        fun onPin(source: View, entry: DrawerEntry)
        fun onUnpin(source: View, entry: DrawerEntry)
        fun onQuickReordered(order: List<DrawerEntry>)
        fun onSectionReordered(section: DrawerSection, order: List<DrawerEntry>)
        fun onResetRequested()
    }

    var listener: Listener? = null

    private val palette = V3Palette.from(context)
    private val menuAdapter = MenuAdapter()
    private var items = mutableListOf<DrawerItem>()
    private var tileColumns = SPAN_COUNT

    /** 手里正拖着的那一条。上一条的归位动画没走完就又拖起一条时，以最新这条为准。 */
    private var dragged: ViewHolder? = null
    private var pending: List<DrawerItem>? = null

    private val grid = GridLayoutManager(context, SPAN_COUNT).apply {
        spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int =
                if (items.getOrNull(position) is DrawerItem.Tile) SPAN_COUNT / tileColumns else SPAN_COUNT
        }
    }

    private val cellActions = object : DrawerCellActions {
        override fun open(entry: DrawerEntry) = listener?.onOpen(entry) ?: Unit
        override fun enterEditing() = listener?.onEditRequested() ?: Unit
        override fun hide(source: View, entry: DrawerEntry) = listener?.onHide(source, entry) ?: Unit
        override fun show(source: View, entry: DrawerEntry) = listener?.onShow(source, entry) ?: Unit
        override fun pin(source: View, entry: DrawerEntry) = listener?.onPin(source, entry) ?: Unit
        override fun unpin(source: View, entry: DrawerEntry) = listener?.onUnpin(source, entry) ?: Unit
        override fun reset() = listener?.onResetRequested() ?: Unit
        override fun moveBy(entry: DrawerEntry, delta: Int) {
            val from = items.indexOfFirst { it.reorderableEntry == entry }
            val to = from + delta
            if (from < 0 || !canSwap(from, to)) return
            move(from, to)
            commitOrder(to)
        }
    }

    private val touchHelper = ItemTouchHelper(DragCallback())

    init {
        layoutManager = grid
        adapter = menuAdapter
        clipToPadding = false
        // 拖起来的行会放大并带阴影，不能被列表边缘裁掉
        clipChildren = false
        isVerticalScrollBarEnabled = false
        setHasFixedSize(true)
        recycledViewPool.setMaxRecycledViews(TYPE_ROW, 16)
        itemAnimator = DefaultItemAnimator().apply {
            supportsChangeAnimations = false
            addDuration = 180
            removeDuration = 120
            moveDuration = 280
        }
        addItemDecoration(TileGapDecoration())
        touchHelper.attachToRecyclerView(this)
    }

    /** 同步 diff：全表不过四十来条，换来的是拖动落定与状态回流之间没有竞态。 */
    fun submit(next: List<DrawerItem>) {
        if (dragged != null) {
            pending = next
            return
        }
        // 刚松手的行还在归位就被甩出屏幕时，顺序是在滚动过程里提交的，此刻改适配器会直接抛异常
        if (isComputingLayout) {
            pending = next
            post { pending?.let(::submit) }
            return
        }
        pending = null
        val old = items.toList()
        if (old == next) return
        val oldTileCount = old.count { it is DrawerItem.Tile }
        val newTileCount = next.count { it is DrawerItem.Tile }
        items = next.toMutableList()
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = old.size
            override fun getNewListSize() = next.size
            override fun areItemsTheSame(o: Int, n: Int) = old[o].id == next[n].id
            override fun areContentsTheSame(o: Int, n: Int) = old[o] == next[n]

            // 带 payload 才会原地复用 ViewHolder，浏览 ↔ 编辑的形变动画靠它
            override fun getChangePayload(o: Int, n: Int): Any = PAYLOAD_MORPH
        }).dispatchUpdatesTo(menuAdapter)
        if (oldTileCount != newTileCount) invalidateItemDecorations()
    }

    /**
     * 抽屉滑出时，越靠下的条目跟得越慢，形成一道顺势展开的波。进度由抽屉位置驱动而不是计时，
     * 所以手指停在半路它也停在半路；只动 translationX，不触发布局。
     */
    fun reveal(progress: Float) {
        val lag = if (progress >= 1f || !motionEnabled() || height == 0) 0f else 1f - progress
        val direction = if (layoutDirection == LAYOUT_DIRECTION_RTL) 1 else -1
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val depth = (child.top.toFloat() / height.coerceAtLeast(1)).coerceIn(0f, 1f)
            child.translationX = direction * lag * context.dp(REVEAL_BASE_DP + (REVEAL_DEPTH_DP * depth).toInt())
        }
    }

    /** 抽屉合上途中被回收的条目带着 [reveal] 的位移进了缓存，再次上屏时要清掉，否则整行歪着。 */
    override fun onChildAttachedToWindow(child: View) {
        super.onChildAttachedToWindow(child)
        child.translationX = 0f
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        // 常用快捷卡默认每行 2 列（左图标右文字）；窄抽屉或字体放大时退回 1 列，保住单行可读
        val content = View.MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight
        val wanted = context.dp(TILE_MIN_WIDTH_DP) * resources.configuration.fontScale.coerceAtLeast(1f)
        val columns = if (content >= wanted * 2) 2 else 1
        if (columns != tileColumns) {
            tileColumns = columns
            grid.spanSizeLookup.invalidateSpanIndexCache()
            invalidateItemDecorations()
            for (i in 0 until childCount) {
                (getChildAt(i) as? DrawerTileView)?.setSingleColumn(columns == 1)
            }
        }
        super.onMeasure(widthSpec, heightSpec)
    }

    /** 2 列 Bento 快捷卡内侧留 8dp 缝、外侧与下方分段行齐平；末行底距交回下方 SectionHeader。 */
    private inner class TileGapDecoration : ItemDecoration() {
        override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: State) {
            if (view !is DrawerTileView) return
            val gap = context.dp(TILE_GAP_DP)
            val lp = view.layoutParams as? GridLayoutManager.LayoutParams ?: return
            if (tileColumns > 1 && lp.spanSize < SPAN_COUNT) {
                val half = gap / 2
                val isStart = lp.spanIndex == 0
                val rtl = parent.layoutDirection == LAYOUT_DIRECTION_RTL
                if (isStart) {
                    if (rtl) outRect.left = half else outRect.right = half
                } else {
                    if (rtl) outRect.right = half else outRect.left = half
                }
            }
            val pos = parent.getChildAdapterPosition(view)
            if (pos != NO_POSITION) {
                val nextRowStart = pos + (tileColumns - lp.spanIndex)
                if (items.getOrNull(nextRowStart) is DrawerItem.Tile) {
                    outRect.bottom = gap
                }
            }
        }
    }

    // ── 拖动 ──────────────────────────────────────────────────────────

    /** 能被拖的条目：编辑态的磁贴，以及分组里（不含「已隐藏」）的行。 */
    private val DrawerItem.reorderableEntry: DrawerEntry?
        get() = when (this) {
            is DrawerItem.Tile -> entry.takeIf { editing }
            is DrawerItem.Row -> entry.takeIf { editing && !hidden }
            else -> null
        }

    /** 只在同一块区域内换位：磁贴与磁贴、同一分组的行与行。跨区移动用图钉和减号。 */
    private fun canSwap(from: Int, to: Int): Boolean {
        val a = items.getOrNull(from) ?: return false
        val b = items.getOrNull(to) ?: return false
        val entryA = a.reorderableEntry ?: return false
        val entryB = b.reorderableEntry ?: return false
        return if (a is DrawerItem.Tile) {
            b is DrawerItem.Tile
        } else {
            b is DrawerItem.Row && entryA.section == entryB.section
        }
    }

    private fun move(from: Int, to: Int) {
        val moved = items.removeAt(from)
        items.add(to, moved)
        menuAdapter.notifyItemMoved(from, to)
        when (moved) {
            is DrawerItem.Row -> renumber(moved.entry.section)
            is DrawerItem.Tile -> invalidateItemDecorations()
            else -> Unit
        }
    }

    /** 换位后邻居的分段圆角立刻跟上，不等松手；缓存在屏外的那几行改为重新绑定。 */
    private fun renumber(section: DrawerSection) {
        var index = 0
        items.forEachIndexed { position, item ->
            if (item !is DrawerItem.Row || item.hidden || item.entry.section != section) return@forEachIndexed
            if (item.index != index) {
                items[position] = item.copy(index = index)
                val holder = findViewHolderForAdapterPosition(position) as? RowHolder
                if (holder != null) {
                    holder.row.setSegment(index, item.total)
                } else {
                    menuAdapter.notifyItemChanged(position, PAYLOAD_MORPH)
                }
            }
            index++
        }
    }

    private fun commitOrder(position: Int) {
        val target = listener ?: return
        when (val item = items.getOrNull(position)) {
            is DrawerItem.Tile -> target.onQuickReordered(items.filterIsInstance<DrawerItem.Tile>().map { it.entry })
            is DrawerItem.Row -> target.onSectionReordered(
                item.entry.section,
                items.filterIsInstance<DrawerItem.Row>()
                    .filter { !it.hidden && it.entry.section == item.entry.section }
                    .map { it.entry },
            )
            else -> Unit
        }
    }

    private inner class DragCallback : ItemTouchHelper.Callback() {

        override fun isItemViewSwipeEnabled(): Boolean = false

        override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: ViewHolder): Int {
            val vertical = ItemTouchHelper.UP or ItemTouchHelper.DOWN
            return when (items.getOrNull(viewHolder.bindingAdapterPosition)?.takeIf { it.reorderableEntry != null }) {
                is DrawerItem.Tile -> makeMovementFlags(vertical or ItemTouchHelper.START or ItemTouchHelper.END, 0)
                is DrawerItem.Row -> makeMovementFlags(vertical, 0)
                else -> 0
            }
        }

        override fun canDropOver(recyclerView: RecyclerView, current: ViewHolder, target: ViewHolder): Boolean =
            canSwap(current.bindingAdapterPosition, target.bindingAdapterPosition)

        /**
         * 过半就换位：挑中心离手里这块最近的那个，且要比它自己原来的格子更近。
         * 平台默认要整块越过目标才算，网格磁贴之间拖起来明显迟钝。
         */
        override fun chooseDropTarget(
            selected: ViewHolder,
            dropTargets: MutableList<ViewHolder>,
            curX: Int,
            curY: Int,
        ): ViewHolder? {
            fun distance(view: View): Int {
                val dx = view.left + view.width / 2 - (curX + selected.itemView.width / 2)
                val dy = view.top + view.height / 2 - (curY + selected.itemView.height / 2)
                return dx * dx + dy * dy
            }
            val home = distance(selected.itemView)
            return dropTargets.minByOrNull { distance(it.itemView) }?.takeIf { distance(it.itemView) < home }
        }

        override fun onMove(recyclerView: RecyclerView, viewHolder: ViewHolder, target: ViewHolder): Boolean {
            val from = viewHolder.bindingAdapterPosition
            val to = target.bindingAdapterPosition
            if (!canSwap(from, to)) return false
            move(from, to)
            WitHaptics.tick(viewHolder.itemView)
            return true
        }

        override fun onSwiped(viewHolder: ViewHolder, direction: Int) = Unit

        override fun onSelectedChanged(viewHolder: ViewHolder?, actionState: Int) {
            super.onSelectedChanged(viewHolder, actionState)
            if (actionState != ItemTouchHelper.ACTION_STATE_DRAG || viewHolder == null) return
            dragged = viewHolder
            WitHaptics.longPress(viewHolder.itemView)
            (viewHolder as? DraggableHolder)?.setDragging(true)
        }

        override fun clearView(recyclerView: RecyclerView, viewHolder: ViewHolder) {
            super.clearView(recyclerView, viewHolder)
            if (dragged === viewHolder) dragged = null
            (viewHolder as? DraggableHolder)?.setDragging(false)
            WitHaptics.selection(viewHolder.itemView)
            commitOrder(viewHolder.bindingAdapterPosition)
            // 顺序没变就不会有新状态回流，拖动期间压下的那份这时补上
            pending?.let(::submit)
        }
    }

    // ── 条目 ──────────────────────────────────────────────────────────

    private abstract class DraggableHolder(view: View) : ViewHolder(view) {
        abstract fun setDragging(value: Boolean)
    }

    private class RowHolder(val row: DrawerRowView) : DraggableHolder(row) {
        override fun setDragging(value: Boolean) = row.setDragging(value)
    }

    private class TileHolder(val tile: DrawerTileView) : DraggableHolder(tile) {
        override fun setDragging(value: Boolean) = tile.setDragging(value)
    }

    private class PlainHolder(view: View) : ViewHolder(view)

    private inner class MenuAdapter : Adapter<ViewHolder>() {

        override fun getItemCount(): Int = items.size

        override fun getItemViewType(position: Int): Int = when (items[position]) {
            is DrawerItem.QuickHeader -> TYPE_QUICK_HEADER
            is DrawerItem.Tile -> TYPE_TILE
            is DrawerItem.Row -> TYPE_ROW
            is DrawerItem.SectionHeader, is DrawerItem.HiddenHeader -> TYPE_SECTION
            DrawerItem.QuickEmpty, DrawerItem.HiddenEmpty -> TYPE_HINT
            DrawerItem.Reset -> TYPE_RESET
            DrawerItem.Customize -> TYPE_CUSTOMIZE
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val context = parent.context
            return when (viewType) {
                TYPE_QUICK_HEADER -> PlainHolder(DrawerQuickHeaderView(context, palette, cellActions).full(topDp = 4, bottomDp = 0))
                TYPE_TILE -> TileHolder(DrawerTileView(context, palette, cellActions).full())
                TYPE_ROW -> {
                    val row = DrawerRowView(context, palette, cellActions).full(bottomDp = 2)
                    RowHolder(row).also { holder -> row.setOnHandleDown { touchHelper.startDrag(holder) } }
                }
                TYPE_SECTION -> PlainHolder(sectionTitle(context, palette).full(topDp = 18, bottomDp = 8, sideDp = 8))
                TYPE_HINT -> PlainHolder(drawerHint(context, palette).full())
                TYPE_RESET -> PlainHolder(
                    actionRow(context, R.string.novel_header_reset, null) { cellActions.reset() }
                )
                else -> PlainHolder(
                    actionRow(context, R.string.drawer_customize_title, R.drawable.ic_drawer_customize_24) {
                        WitHaptics.contextOpen(it)
                        cellActions.enterEditing()
                    }
                )
            }
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) = bind(holder, position, animate = false)

        override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) =
            bind(holder, position, animate = payloads.isNotEmpty())

        private fun bind(holder: ViewHolder, position: Int, animate: Boolean) {
            when (val item = items[position]) {
                is DrawerItem.QuickHeader -> (holder.itemView as DrawerQuickHeaderView).bind(item)
                is DrawerItem.Tile -> (holder as TileHolder).tile.bind(item, animate, singleColumn = tileColumns == 1)
                is DrawerItem.Row -> (holder as RowHolder).row.bind(item, animate)
                is DrawerItem.SectionHeader -> (holder.itemView as TextView).setText(item.section.titleRes)
                is DrawerItem.HiddenHeader -> {
                    val title = context.getString(R.string.drawer_section_hidden)
                    (holder.itemView as TextView).text = if (item.count > 0) "$title  ${item.count}" else title
                }
                DrawerItem.QuickEmpty -> (holder.itemView as TextView).setText(R.string.drawer_quick_empty)
                DrawerItem.HiddenEmpty -> (holder.itemView as TextView).setText(R.string.drawer_hidden_empty)
                DrawerItem.Reset, DrawerItem.Customize -> Unit
            }
        }

        private fun <T : View> T.full(topDp: Int = 0, bottomDp: Int = 0, sideDp: Int = 0): T = apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(topDp)
                bottomMargin = context.dp(bottomDp)
                marginStart = context.dp(sideDp)
                marginEnd = context.dp(sideDp)
            }
        }

        private fun actionRow(context: Context, text: Int, icon: Int?, onClick: (View) -> Unit): View {
            val button = context.pillButton(context.getString(text), primary = false, icon = icon) {}
            button.setOnClickListener(onClick)
            return FrameLayout(context).apply {
                addView(button, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER_HORIZONTAL))
            }.full(topDp = 20)
        }
    }

    private companion object {
        const val SPAN_COUNT = 2
        const val TILE_MIN_WIDTH_DP = 110
        const val TILE_GAP_DP = 8
        const val REVEAL_BASE_DP = 10
        const val REVEAL_DEPTH_DP = 44
        const val PAYLOAD_MORPH = "morph"

        const val TYPE_QUICK_HEADER = 1
        const val TYPE_TILE = 2
        const val TYPE_ROW = 3
        const val TYPE_SECTION = 4
        const val TYPE_HINT = 5
        const val TYPE_RESET = 6
        const val TYPE_CUSTOMIZE = 7
    }
}
