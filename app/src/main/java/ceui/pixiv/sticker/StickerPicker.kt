package ceui.pixiv.sticker

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.doOnAttach
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import ceui.lisa.R
import ceui.pixiv.services.appServices
import ceui.pixiv.witstudio.dialog.WitBottomSheet
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.v3Font
import ceui.pixiv.witstudio.widget.WitRoundButton
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal enum class StickerTab(
    val source: StickerSource,
    val packKey: String,
    @StringRes val labelRes: Int,
    val cellDp: Int,
    val paddingDp: Int,
    val resourceSize: Int,
    val minColumns: Int,
    val maxColumns: Int,
) {
    SHAFT_CHAN(
        source = StickerSource.SHAFT_CHAN,
        packKey = StickerCatalog.SHAFT_CHAN_TYPE,
        labelRes = R.string.sticker_shaft_chan,
        cellDp = 84,
        paddingDp = 4,
        resourceSize = 256,
        minColumns = 3,
        maxColumns = 8,
    ),
    CUSTOMIZED(
        source = StickerSource.WEAVER,
        packKey = "customized",
        labelRes = R.string.sticker_customized,
        cellDp = 48,
        paddingDp = 8,
        resourceSize = 64,
        minColumns = 3,
        maxColumns = 12,
    ),
    STATIC(
        source = StickerSource.WEAVER,
        packKey = "static",
        labelRes = R.string.sticker_static,
        cellDp = 48,
        paddingDp = 8,
        resourceSize = 64,
        minColumns = 3,
        maxColumns = 12,
    ),
    ANIMATION(
        source = StickerSource.WEAVER,
        packKey = "animation",
        labelRes = R.string.sticker_animation,
        cellDp = 48,
        paddingDp = 8,
        resourceSize = 64,
        minColumns = 3,
        maxColumns = 12,
    ),
}

object StickerPicker {
    fun show(context: Context, onSelected: (Sticker) -> Unit): WitBottomSheet {
        val repository = context.appServices().stickerRepository
        return show(
            context = context,
            stateFor = repository::state,
            prepare = { source -> repository.prepare(source, recheck = true) },
            onSelected = onSelected,
        )
    }

    internal fun show(
        context: Context,
        stateFor: (StickerSource) -> StateFlow<StickerState>,
        prepare: (StickerSource) -> Unit,
        onSelected: (Sticker) -> Unit,
    ): WitBottomSheet {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val dialog = WitBottomSheet(context)
        val content = PickerContent(
            context = context,
            prepare = prepare,
            currentState = { source -> stateFor(source).value },
            inline = false,
            close = { dialog.dismiss() },
            selected = { sticker ->
                dialog.dismiss()
                onSelected(sticker)
            },
        )
        dialog.setSheetContent(content, padBottomInset = false)
        ViewCompat.setAccessibilityPaneTitle(content, context.getString(R.string.sticker_title))
        dialog.setOnDismissListener { scope.cancel() }
        dialog.show()
        content.onBecameVisible()
        StickerSource.values().forEach { source ->
            val flow = stateFor(source)
            scope.launch {
                flow.collect { state -> content.render(source, state) }
            }
        }
        return dialog
    }

    internal class PickerContent(
        context: Context,
        private val prepare: (StickerSource) -> Unit,
        private val currentState: (StickerSource) -> StickerState,
        private val inline: Boolean = false,
        close: (() -> Unit)? = null,
        selected: (Sticker) -> Unit,
    ) : LinearLayout(context) {
        private val tabsList = StickerTab.values().toList()
        private var activeTabIndex = 0
        private val pages = tabsList.map { tab ->
            StickerTabPage(
                context = context,
                tab = tab,
                applyBottomInset = !inline,
                onRetry = { prepare(tab.source) },
                onSelected = { sticker, readyGeneration ->
                    val latest = currentState(tab.source) as? StickerState.Ready
                    if (latest?.data?.generation == readyGeneration) {
                        StickerLog.i("sticker_selected source=%s id=%d", tab.source, sticker.stickerId)
                        selected(sticker)
                    }
                },
            )
        }
        private val pager = ViewPager2(context)
        val tabs = StickerCategoryTabs(context, tabsList.map { it.labelRes }) { index ->
            pager.setCurrentItem(index, true)
        }

        init {
            orientation = VERTICAL
            val palette = V3Palette.from(context)
            val header = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(context, 20), 0, 0, 0)
                minimumHeight = dp(context, if (inline) 48 else 56)
                addView(tabs, LayoutParams(0, -2, 1f))
                if (close != null) {
                    val closeButton = TextView(context).apply {
                        setText(R.string.sticker_close)
                        textSize = 16f
                        gravity = Gravity.CENTER_VERTICAL
                        setTextColor(palette.textAccent)
                        val selectable = TypedValue()
                        context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, selectable, true)
                        setBackgroundResource(selectable.resourceId)
                        setPadding(dp(context, 20), 0, dp(context, 20), 0)
                        minimumHeight = dp(context, 48)
                        isFocusable = true
                        setOnClickListener { close() }
                    }
                    addView(closeButton, LayoutParams(-2, -2))
                }
            }
            addView(header, LayoutParams(-1, -2))

            pager.adapter = object : RecyclerView.Adapter<PageHolder>() {
                override fun getItemCount() = pages.size

                override fun getItemViewType(position: Int) = position

                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
                    val frame = FrameLayout(parent.context).apply {
                        layoutParams = ViewGroup.LayoutParams(-1, -1)
                    }
                    return PageHolder(frame)
                }

                override fun onBindViewHolder(holder: PageHolder, position: Int) {
                    val page = pages[position]
                    if (page.parent !== holder.frame) {
                        (page.parent as? ViewGroup)?.removeView(page)
                        holder.frame.removeAllViews()
                        holder.frame.addView(page, FrameLayout.LayoutParams(-1, -1))
                    }
                }

                override fun onViewRecycled(holder: PageHolder) {
                    holder.frame.removeAllViews()
                }
            }
            pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageScrolled(position: Int, positionOffset: Float, positionOffsetPixels: Int) {
                    tabs.setScrollPosition(position, positionOffset)
                }

                override fun onPageSelected(position: Int) {
                    tabs.setSelectedIndex(position)
                    if (position == activeTabIndex) return
                    val previousSource = tabsList[activeTabIndex].source
                    activeTabIndex = position
                    val tab = tabsList[position]
                    StickerLog.d("panel_tab source=%s type=%s", tab.source, tab.packKey)
                    if (tab.source != previousSource || currentState(tab.source) !is StickerState.Ready) {
                        prepare(tab.source)
                    }
                }

                override fun onPageScrollStateChanged(state: Int) {
                    if (state == ViewPager2.SCROLL_STATE_IDLE) tabs.setScrollPosition(pager.currentItem, 0f)
                }
            })
            addView(pager, LayoutParams(-1, 0, 1f))
        }

        fun onBecameVisible() {
            val activeTab = tabsList[activeTabIndex.coerceIn(tabsList.indices)]
            StickerLog.i(
                "panel_requested inline=%s source=%s state=%s",
                inline,
                activeTab.source,
                currentState(activeTab.source).javaClass.simpleName,
            )
            prepare(activeTab.source)
            StickerSource.values().forEach { source -> render(source, currentState(source)) }
        }

        fun render(source: StickerSource, state: StickerState) {
            pages.forEach { page ->
                if (page.tab.source == source) {
                    page.render(state)
                }
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            if (inline) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                return
            }
            val desired = minOf(dp(context, 420), (resources.displayMetrics.heightPixels * .68f).toInt())
            val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                desired
            } else {
                minOf(desired, MeasureSpec.getSize(heightMeasureSpec))
            }
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        }

        private class PageHolder(val frame: FrameLayout) : RecyclerView.ViewHolder(frame)
    }
}

/**
 * Independent per-tab surface holding either its loading/error overlay or its lazily created
 * local sticker grid. Switching away never loses scroll state, and an unready source never blocks
 * tabs owned by another source.
 */
internal class StickerTabPage(
    context: Context,
    val tab: StickerTab,
    private val applyBottomInset: Boolean,
    onRetry: () -> Unit,
    private val onSelected: (Sticker, String) -> Unit,
) : FrameLayout(context) {
    private var displayedGeneration: String? = null
    private var cachedGeneration: String? = null
    private var cachedGrid: RecyclerView? = null

    private val spinner = ProgressBar(context)
    private val status = TextView(context).apply {
        textSize = 15f
        gravity = Gravity.CENTER
        setTextColor(ContextCompat.getColor(context, R.color.v3_text_2))
        typeface = context.v3Font(400)
    }
    private val retry = WitRoundButton(context).apply {
        setText(R.string.sticker_retry)
        val palette = V3Palette.from(context)
        setWitBackgroundColor(palette.primary)
        setTextColor(palette.onPrimary)
        minimumHeight = dp(context, 48)
        setPadding(dp(context, 24), 0, dp(context, 24), 0)
        setOnClickListener { onRetry() }
        visibility = View.GONE
    }
    private val loading = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(context, 24), dp(context, 16), dp(context, 24), dp(context, 16))
        addView(spinner, LinearLayout.LayoutParams(dp(context, 32), dp(context, 32)))
        addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 16) })
        addView(retry, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(context, 16) })
    }

    init {
        addView(loading, LayoutParams(-1, -1))
    }

    fun render(state: StickerState) {
        when (state) {
            is StickerState.Ready -> {
                val pack = state.data.catalog.packs[tab.packKey]
                if (pack == null) {
                    showBlocked(StickerState.Loading())
                    return
                }
                if (displayedGeneration != state.data.generation) {
                    StickerLog.i("panel_open source=%s type=%s generation=%s", tab.source, tab.packKey, state.data.generation)
                    removeAllViews()
                    val grid = cachedGrid?.takeIf { cachedGeneration == state.data.generation }
                        ?: buildGrid(pack.stickers(), state.data.generation)
                    cachedGrid = grid
                    cachedGeneration = state.data.generation
                    addView(grid, LayoutParams(-1, -1))
                    if (width > 0) updateSpanCount(grid, width)
                    displayedGeneration = state.data.generation
                }
            }
            else -> showBlocked(state)
        }
    }

    private fun showBlocked(state: StickerState) {
        if (displayedGeneration != null || loading.parent == null) {
            removeAllViews()
            addView(loading, LayoutParams(-1, -1))
            displayedGeneration = null
            StickerLog.i("panel_blocked source=%s type=%s state=%s", tab.source, tab.packKey, state.javaClass.simpleName)
        }
        spinner.visibility = if (state is StickerState.Failed) View.GONE else View.VISIBLE
        retry.visibility = if (state is StickerState.Failed) View.VISIBLE else View.GONE
        status.text = when (state) {
            is StickerState.Failed -> context.getString(
                R.string.sticker_failed,
                state.error.localizedMessage ?: state.error.javaClass.simpleName,
            )
            is StickerState.Loading -> when (state.phase) {
                "download" -> context.getString(
                    R.string.sticker_downloading,
                    if (state.total == 0L) 0 else (100 * state.bytes / state.total).toInt(),
                )
                "extract" -> context.getString(R.string.sticker_extracting)
                else -> context.getString(R.string.sticker_checking)
            }
            else -> context.getString(R.string.sticker_checking)
        }
    }

    private fun buildGrid(stickers: List<Sticker>, generation: String): RecyclerView =
        RecyclerView(context).apply {
            layoutManager = GridLayoutManager(context, tab.minColumns).apply { isItemPrefetchEnabled = false }
            adapter = StickerAdapter(stickers, tab) { sticker -> onSelected(sticker, generation) }
            itemAnimator = null
            setHasFixedSize(true)
            setItemViewCacheSize(0)
            clipToPadding = false
            setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 8))
            if (applyBottomInset) {
                ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
                    val bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()).bottom
                    view.updatePadding(bottom = dp(context, 8) + bottom)
                    insets
                }
            }
            doOnAttach { ViewCompat.requestApplyInsets(it) }
        }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cachedGrid?.let { updateSpanCount(it, w) }
    }

    private fun updateSpanCount(grid: RecyclerView, widthPx: Int) {
        val usable = widthPx - grid.paddingLeft - grid.paddingRight
        if (usable <= 0) return
        val columns = (usable / dp(context, tab.cellDp)).coerceIn(tab.minColumns, tab.maxColumns)
        val manager = grid.layoutManager as GridLayoutManager
        if (manager.spanCount != columns) manager.spanCount = columns
    }
}

/** Reader settings' 42dp track / 36dp segment, inset inside 48dp touch targets. */
internal class StickerCategoryTabs(
    context: Context,
    labels: List<Int> = StickerTab.values().map { it.labelRes },
    private val onSelected: (Int) -> Unit,
) : HorizontalScrollView(context) {
    private val cells = ArrayList<TextView>(labels.size)
    private var selectedIndex = 0
    private var scrollPosition = 0f
    private val palette = V3Palette.from(context)
    private val normalTextColor = ContextCompat.getColor(context, R.color.v3_text_1)
    private val indicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.primary }
    private val indicatorBounds = RectF()
    private val row = object : LinearLayout(context) {
        override fun dispatchDraw(canvas: Canvas) {
            if (cells.isNotEmpty()) {
                val start = scrollPosition.toInt().coerceIn(cells.indices)
                val end = (start + 1).coerceAtMost(cells.lastIndex)
                val offset = scrollPosition - start
                val from = cells[start]
                val to = cells[end]
                indicatorBounds.set(
                    from.left + (to.left - from.left) * offset,
                    dp(context, 6).toFloat(),
                    from.right + (to.right - from.right) * offset,
                    height - dp(context, 6).toFloat(),
                )
                val radius = dp(context, 11).toFloat()
                canvas.drawRoundRect(indicatorBounds, radius, radius, indicatorPaint)
            }
            super.dispatchDraw(canvas)
        }
    }

    init {
        isHorizontalScrollBarEnabled = false
        row.apply {
            background = InsetDrawable(
                ContextCompat.getDrawable(context, R.drawable.bg_reader_segment_track),
                0,
                dp(context, 3),
                0,
                dp(context, 3),
            )
            setPadding(dp(context, 3), 0, dp(context, 3), 0)
        }
        val font = context.v3Font(500)
        labels.forEachIndexed { index, label ->
            val cell = TextView(context).apply {
                setText(label)
                textSize = 13f
                typeface = font
                gravity = Gravity.CENTER
                setSingleLine()
                minWidth = dp(context, 48)
                minimumHeight = dp(context, 48)
                val rippleColor = TypedValue().also {
                    context.theme.resolveAttribute(android.R.attr.colorControlHighlight, it, true)
                }.data
                val mask = GradientDrawable().apply {
                    cornerRadius = dp(context, 11).toFloat()
                    setColor(android.graphics.Color.WHITE)
                }
                background = InsetDrawable(
                    RippleDrawable(ColorStateList.valueOf(rippleColor), null, mask),
                    0,
                    dp(context, 6),
                    0,
                    dp(context, 6),
                )
                setPadding(dp(context, 10), dp(context, 6), dp(context, 10), dp(context, 6))
                setTextColor(if (index == 0) palette.onPrimary else normalTextColor)
                isSelected = index == 0
                isFocusable = true
                setOnClickListener { select(index) }
                setOnKeyListener { _, key, event ->
                    val direction = when (key) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> if (layoutDirection == View.LAYOUT_DIRECTION_RTL) 1 else -1
                        KeyEvent.KEYCODE_DPAD_RIGHT -> if (layoutDirection == View.LAYOUT_DIRECTION_RTL) -1 else 1
                        else -> 0
                    }
                    if (direction != 0 && event.action == KeyEvent.ACTION_DOWN) {
                        val target = (index + direction).coerceIn(0, cells.lastIndex)
                        select(target)
                        cells[target].requestFocus()
                        true
                    } else {
                        false
                    }
                }
                ViewCompat.setAccessibilityDelegate(
                    this,
                    object : AccessibilityDelegateCompat() {
                        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                            super.onInitializeAccessibilityNodeInfo(host, info)
                            info.className = "android.widget.RadioButton"
                            info.isCheckable = true
                            info.isChecked = host.isSelected
                        }
                    },
                )
            }
            cells.add(cell)
            row.addView(cell, LinearLayout.LayoutParams(-2, -2))
        }
        addView(row, LayoutParams(-2, -2))
    }

    fun select(index: Int) {
        if (index !in cells.indices || index == selectedIndex) return
        setSelectedIndex(index)
        onSelected(index)
    }

    fun setSelectedIndex(index: Int) {
        if (index !in cells.indices) return
        selectedIndex = index
        cells.forEachIndexed { i, cell -> cell.isSelected = i == index }
    }

    /** Driven by the pager for dragging, settling, reversing and cancelled swipes alike. */
    fun setScrollPosition(position: Int, offset: Float) {
        scrollPosition = (position + offset).coerceIn(0f, cells.lastIndex.toFloat())
        cells.forEachIndexed { index, cell ->
            val coverage = (1f - abs(index - scrollPosition)).coerceIn(0f, 1f)
            cell.setTextColor(ColorUtils.blendARGB(normalTextColor, palette.onPrimary, coverage))
        }
        row.invalidate()
        val from = cells[scrollPosition.toInt()]
        val to = cells[(scrollPosition.toInt() + 1).coerceAtMost(cells.lastIndex)]
        val fraction = scrollPosition % 1f
        val center = (from.left + from.right) / 2f * (1f - fraction) + (to.left + to.right) / 2f * fraction
        scrollTo((center - width / 2f).toInt().coerceAtLeast(0), 0)
    }
}

private class StickerAdapter(
    private val items: List<Sticker>,
    private val tab: StickerTab,
    private val selected: (Sticker) -> Unit,
) : RecyclerView.Adapter<StickerAdapter.Holder>() {
    init {
        setHasStableIds(true)
    }

    class Holder(val root: View, val image: StickerImageView, val caption: TextView?) : RecyclerView.ViewHolder(root)

    override fun getItemCount() = items.size

    override fun getItemId(position: Int) = items[position].stickerId

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val context = parent.context
        val holder = if (tab.source == StickerSource.SHAFT_CHAN) {
            val image = StickerImageView(context)
            val caption = TextView(context).apply {
                textSize = 11f
                typeface = context.v3Font(500)
                setTextColor(ContextCompat.getColor(context, R.color.v3_text_2))
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val rippleColor = TypedValue().also {
                context.theme.resolveAttribute(android.R.attr.colorControlHighlight, it, true)
            }.data
            val mask = GradientDrawable().apply {
                cornerRadius = dp(context, 14).toFloat()
                setColor(android.graphics.Color.WHITE)
            }
            val tile = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = ViewGroup.LayoutParams(-1, -2)
                val pad = dp(context, tab.paddingDp)
                setPadding(pad, dp(context, 6), pad, dp(context, 6))
                background = RippleDrawable(ColorStateList.valueOf(rippleColor), null, mask)
                isFocusable = true
                val artSize = dp(context, 72)
                addView(image, LinearLayout.LayoutParams(artSize, artSize))
                addView(
                    caption,
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 3) },
                )
            }
            Holder(tile, image, caption)
        } else {
            val image = StickerImageView(context).apply {
                val pad = dp(context, tab.paddingDp)
                layoutParams = ViewGroup.LayoutParams(-1, dp(context, tab.cellDp))
                setPadding(pad, pad, pad, pad)
                isFocusable = true
            }
            Holder(image, image, null)
        }
        holder.root.setOnClickListener {
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) selected(items[position])
        }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val sticker = items[position]
        holder.image.bind(sticker.stickerId, sticker.name, resourceSize = tab.resourceSize)
        holder.caption?.text = sticker.name
        TooltipCompat.setTooltipText(
            holder.root,
            if (tab.source == StickerSource.SHAFT_CHAN) sticker.name.takeIf { it.isNotBlank() } else null,
        )
    }

    override fun onViewRecycled(holder: Holder) {
        holder.image.bind(null)
        holder.caption?.text = null
        TooltipCompat.setTooltipText(holder.root, null)
    }
}

internal fun dp(context: Context, size: Int) = (size * context.resources.displayMetrics.density).toInt()
