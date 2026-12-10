package ceui.pixiv.ui.recommend

import android.content.Context
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.graphics.ColorUtils
import androidx.core.os.ConfigurationCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentManager
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.pixiv.ui.search.v3.V3BottomSheetBase
import ceui.pixiv.utils.screenHeight
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.IconButton
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.motionEnabled
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.rowSurface
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.google.android.material.bottomsheet.BottomSheetBehavior
import java.time.Month
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.sqrt

/**
 * 现代 V3 榜单时间选择器 Sheet（年代收藏榜按年份 Bento 卡片网格、本月新作榜按年分组月历网格）。
 *
 * 继承 [V3BottomSheetBase] 统一获得 28dp 顶角、edge-to-edge 导航栏避让与平板 480dp 限宽：
 * - **Year Grid（年代收藏榜）**：3 列 Bento 卡片（大字体/窄屏自动 2 列、平板 4 列），
 *   单屏容纳约 15–18 年，每张卡自带 Montserrat Bold 年份 + 作品量级 + 底部相对占比微条，
 *   一眼看清历史分布并一次点选切换；
 * - **Month Grid（本月新作榜）**：自动将 `YYYY-MM` 按年份分组，渲染「年份分节头 + 本地化月历 Bento 网格」，
 *   取代过去滚动 36 条单调纯文字列表的旧交互；
 * - **回调**：挂在宿主 fragment 的 `childFragmentManager` 上，通过 `parentFragment as? Host`
 *   在旋转与进程重建后天然恢复链路，并在关闭时通知宿主将顶栏胶囊箭头旋回原位。
 */
class RankPickerSheet : V3BottomSheetBase() {

    enum class Style {
        YEAR_GRID,
        MONTH_GRID,
        LIST,
    }

    /** 宿主契约。[onRankOptionPicked] 收服务端稳定 key（年份 / `YYYY-MM`）。 */
    interface Host {
        fun onRankOptionPicked(key: String)
        fun onRankPickerDismissed() {}
    }

    override val maxHeightFraction: Float = 0.84f

    private var listView: RecyclerView? = null
    private var dismissRunnable: Runnable? = null
    private var picked: Boolean = false

    override fun onStart() {
        super.onStart()
        val sheet = dialog?.findViewById<View>(
            com.google.android.material.R.id.design_bottom_sheet,
        ) ?: return
        BottomSheetBehavior.from(sheet).maxWidth = requireContext().dp(MAX_SHEET_WIDTH_DP)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val v3 = V3Palette.from(ctx)
        val args = requireArguments()
        val title = args.getString(ARG_TITLE).orEmpty()
        val keys = args.getStringArray(ARG_KEYS) ?: emptyArray()
        val labels = args.getStringArray(ARG_LABELS) ?: emptyArray()
        val sublabels = args.getStringArray(ARG_SUBLABELS) ?: emptyArray()
        val counts = args.getIntArray(ARG_COUNTS) ?: IntArray(0)
        val selected = args.getInt(ARG_SELECTED, -1)
        val style = args.getString(ARG_STYLE)
            ?.let { runCatching { Style.valueOf(it) }.getOrNull() }
            ?: Style.YEAR_GRID

        val root = ConstraintLayout(ctx).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            background = GradientDrawable().apply {
                val r = ctx.dpF(28f)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(ctx.color(R.color.v3_bg))
            }
            clipToOutline = true
        }

        if (keys.isEmpty()) {
            return root
        }

        val handleId = View.generateViewId()
        val headerId = View.generateViewId()
        val dividerId = View.generateViewId()

        // 顶部拖拽条
        val dragHandle = View(ctx).apply {
            id = handleId
            background = shape(ctx.dpF(2f), v3.cardHairline)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(
            dragHandle,
            ConstraintLayout.LayoutParams(ctx.dp(36), ctx.dp(4)).apply {
                topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                topMargin = ctx.dp(10)
            },
        )

        // 标题行：标题 + 当前选中摘要（左侧） + 48dp 关闭按钮（右侧）
        val headerRow = LinearLayout(ctx).apply {
            id = headerId
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(ctx.dp(24), ctx.dp(2), ctx.dp(12), ctx.dp(14))
        }
        val titleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleView = ctx.label(title, size = 21f, weight = 700, color = ctx.color(R.color.v3_text_1)).apply {
            ViewCompat.setAccessibilityHeading(this, true)
        }
        titleCol.addView(titleView)

        val selectedSummary = buildSelectedSummary(keys, labels, counts, selected)
        if (selectedSummary != null) {
            val subtitleView = ctx.label(
                selectedSummary,
                size = 13f,
                weight = 500,
                color = ctx.color(R.color.v3_text_2),
            ).apply {
                fontFeatureSettings = "tnum"
            }
            titleCol.addView(
                subtitleView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = ctx.dp(3) },
            )
        }

        headerRow.addView(
            titleCol,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = ctx.dp(8)
            },
        )
        headerRow.addView(
            IconButton(
                context = ctx,
                drawable = R.drawable.ic_close_black_24dp,
                description = ctx.getString(R.string.rank_gate_sheet_close),
                tint = ctx.color(R.color.v3_text_2),
            ).apply {
                setOnClickListener { dismissAllowingStateLoss() }
            },
            LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)),
        )
        root.addView(
            headerRow,
            ConstraintLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topToBottom = handleId
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                topMargin = ctx.dp(6)
            },
        )

        // 极细通栏分隔线，滚动时稳住粘性页头边界
        val divider = View(ctx).apply {
            id = dividerId
            setBackgroundResource(R.drawable.hairline_divider)
        }
        root.addView(
            divider,
            ConstraintLayout.LayoutParams(0, 1).apply {
                topToBottom = headerId
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            },
        )

        val locale = ConfigurationCompat.getLocales(resources.configuration)[0] ?: Locale.getDefault()
        val entries = RankPickerModel.buildEntries(
            style = style,
            keys = keys,
            labels = labels,
            sublabels = sublabels,
            counts = counts,
            selectedIndex = selected,
            locale = locale,
        )

        val sheetWidthDp = minOf(resources.configuration.screenWidthDp, MAX_SHEET_WIDTH_DP)
        val spanCount = if (style == Style.LIST) {
            1
        } else {
            RankPickerModel.computeSpanCount(sheetWidthDp, resources.configuration.fontScale)
        }

        lateinit var pickerAdapter: PickerAdapter
        pickerAdapter = PickerAdapter(
            initialEntries = entries,
            style = style,
            palette = v3,
        ) { position, key ->
            if (picked) return@PickerAdapter
            picked = true
            pickerAdapter.selectPosition(position)
            val finish = Runnable {
                dismissRunnable = null
                if (!isAdded) return@Runnable
                (parentFragment as? Host)?.onRankOptionPicked(key)
                dismissAllowingStateLoss()
            }
            if (motionEnabled()) {
                dismissRunnable = finish
                listView?.postDelayed(finish, PICK_CONFIRM_DELAY_MS)
            } else {
                finish.run()
            }
        }

        val spanLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int =
                if (entries.getOrNull(position) is RankPickerModel.Entry.GridTile) 1 else spanCount
        }.apply {
            isSpanIndexCacheEnabled = true
        }
        val gridLm = GridLayoutManager(ctx, spanCount).apply {
            spanSizeLookup = spanLookup
        }

        val rv = RecyclerView(ctx).apply {
            layoutManager = gridLm
            adapter = pickerAdapter
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPaddingRelative(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(20))
            if (style != Style.LIST) {
                addItemDecoration(BentoGridDecoration(ctx.dp(8), spanCount, spanLookup, entries))
            }
        }
        listView = rv

        val selectedPos = RankPickerModel.selectedEntryPosition(entries)
        if (selectedPos > spanCount) {
            gridLm.scrollToPositionWithOffset(selectedPos, screenHeight / 5)
        }

        // constrainedHeight + WRAP_CONTENT：条目少时紧贴内容零空底，条目多时精确封顶于 maxHeight - headerHeight 内滚动。
        root.addView(
            rv,
            ConstraintLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                constrainedHeight = true
                topToBottom = dividerId
                bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                verticalBias = 0f
            },
        )
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val keys = arguments?.getStringArray(ARG_KEYS)
        if (keys.isNullOrEmpty()) {
            dismissAllowingStateLoss()
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        (parentFragment as? Host)?.onRankPickerDismissed()
    }

    override fun onDestroyView() {
        dismissRunnable?.let { listView?.removeCallbacks(it) }
        dismissRunnable = null
        listView = null
        picked = false
        super.onDestroyView()
    }

    private fun buildSelectedSummary(
        keys: Array<String>,
        labels: Array<String>,
        counts: IntArray,
        selected: Int,
    ): String? {
        if (selected !in keys.indices) return null
        val label = labels.getOrElse(selected) { keys[selected] }
        val count = counts.getOrNull(selected) ?: 0
        return if (count > 0) "$label · ${formatRankCount(count)}" else label
    }

    private class PickerAdapter(
        initialEntries: List<RankPickerModel.Entry>,
        private val style: Style,
        private val palette: V3Palette,
        private val onPick: (position: Int, key: String) -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var items: List<RankPickerModel.Entry> = initialEntries
        private var selectedPosition: Int = RankPickerModel.selectedEntryPosition(initialEntries)

        fun selectPosition(newPos: Int) {
            if (newPos == selectedPosition || newPos !in items.indices) return
            val oldPos = selectedPosition
            selectedPosition = newPos
            items = items.mapIndexed { idx, entry ->
                when (entry) {
                    is RankPickerModel.Entry.GridTile -> entry.copy(selected = idx == newPos)
                    is RankPickerModel.Entry.ListRow -> entry.copy(selected = idx == newPos)
                    is RankPickerModel.Entry.SectionHeader -> entry
                }
            }
            if (oldPos in items.indices) notifyItemChanged(oldPos)
            notifyItemChanged(newPos)
        }

        override fun getItemViewType(position: Int): Int = when (items[position]) {
            is RankPickerModel.Entry.SectionHeader -> VIEW_SECTION
            is RankPickerModel.Entry.GridTile -> VIEW_TILE
            is RankPickerModel.Entry.ListRow -> VIEW_ROW
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            return when (viewType) {
                VIEW_SECTION -> SectionHolder(ctx, palette)
                VIEW_TILE -> TileHolder(ctx, style, palette)
                else -> RowHolder(ctx, palette)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val entry = items[position]) {
                is RankPickerModel.Entry.SectionHeader -> {
                    (holder as SectionHolder).bind(entry, isFirst = position == 0)
                }

                is RankPickerModel.Entry.GridTile -> {
                    (holder as TileHolder).bind(entry) { view ->
                        WitHaptics.selection(view)
                        onPick(position, entry.key)
                    }
                }

                is RankPickerModel.Entry.ListRow -> {
                    (holder as RowHolder).bind(entry, position, items.size) { view ->
                        WitHaptics.selection(view)
                        onPick(position, entry.key)
                    }
                }
            }
        }

        private class SectionHolder(
            ctx: Context,
            palette: V3Palette,
        ) : RecyclerView.ViewHolder(
            LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            },
        ) {
            private val root = itemView as LinearLayout
            private val titleView: TextView
            private val countView: TextView

            init {
                val accentBar = View(ctx).apply {
                    background = shape(ctx.dpF(999f), palette.textAccent)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                titleView = ctx.label("", size = 15f, weight = 700, color = ctx.color(R.color.v3_text_1)).apply {
                    fontFeatureSettings = "tnum"
                    ViewCompat.setAccessibilityHeading(this, true)
                }
                countView = ctx.label("", size = 12f, weight = 500, color = ctx.color(R.color.v3_text_2)).apply {
                    fontFeatureSettings = "tnum"
                }
                root.addView(
                    accentBar,
                    LinearLayout.LayoutParams(ctx.dp(4), ctx.dp(14)).apply { marginEnd = ctx.dp(8) },
                )
                root.addView(
                    titleView,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                root.addView(countView)
            }

            fun bind(entry: RankPickerModel.Entry.SectionHeader, isFirst: Boolean) {
                val ctx = root.context
                root.setPaddingRelative(
                    ctx.dp(4),
                    ctx.dp(if (isFirst) 2 else 18),
                    ctx.dp(4),
                    ctx.dp(8),
                )
                titleView.text = entry.title
                countView.isVisible = entry.totalCount > 0
                countView.text = formatRankCount(entry.totalCount)
            }
        }

        private class TileHolder(
            ctx: Context,
            style: Style,
            private val palette: V3Palette,
        ) : RecyclerView.ViewHolder(
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                minimumHeight = ctx.dp(if (style == Style.YEAR_GRID) 78 else 70)
                setPaddingRelative(ctx.dp(12), ctx.dp(11), ctx.dp(12), ctx.dp(11))
                isClickable = true
                isFocusable = true
                pressScale(0.96f)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            },
        ) {
            private val root = itemView as LinearLayout
            private val labelView: TextView
            private val checkBadge: FrameLayout
            private val countView: TextView
            private val volumeBar: VolumeSparkBar

            private val primaryTextColor = ctx.color(R.color.v3_text_1)
            private val secondaryTextColor = ctx.color(R.color.v3_text_2)
            private val trackColor = ctx.color(R.color.v3_surface_3)
            private val selectedFill = ColorUtils.compositeColors(palette.alpha20, palette.cardFill)
            private val selectedTextColor = palette.textTagAux
            private val selectedCountColor = ColorUtils.setAlphaComponent(palette.textTagAux, 0xE6)

            init {
                val topRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                labelView = ctx.label("", size = 16.5f, weight = 700, color = primaryTextColor).apply {
                    fontFeatureSettings = "tnum"
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }
                val checkIcon = ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_check_24dp)
                    imageTintList = ColorStateList.valueOf(palette.onPrimary)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                checkBadge = FrameLayout(ctx).apply {
                    background = shape(ctx.dpF(999f), palette.primary)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    addView(checkIcon, FrameLayout.LayoutParams(ctx.dp(12), ctx.dp(12), Gravity.CENTER))
                }
                topRow.addView(
                    labelView,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = ctx.dp(4)
                    },
                )
                topRow.addView(checkBadge, LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)))

                countView = ctx.label("", size = 12f, weight = 500, color = secondaryTextColor).apply {
                    fontFeatureSettings = "tnum"
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }
                volumeBar = VolumeSparkBar(ctx)

                root.addView(
                    topRow,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
                root.addView(
                    countView,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = ctx.dp(4) },
                )
                root.addView(
                    volumeBar,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(3)).apply {
                        topMargin = ctx.dp(10)
                    },
                )
            }

            fun bind(entry: RankPickerModel.Entry.GridTile, onClick: (View) -> Unit) {
                val ctx = root.context
                val radius = ctx.dpF(18f)
                val bgShape = if (entry.selected) {
                    shape(radius, selectedFill, palette.textAccent, kotlin.math.round(ctx.dpF(1.5f)).toInt().coerceAtLeast(2))
                } else {
                    shape(radius, palette.cardFill, palette.cardHairline, ctx.hairlinePx())
                }
                root.background = ctx.ripple(bgShape, shape(radius, Color.WHITE))
                root.isSelected = entry.selected

                labelView.text = entry.displayLabel
                labelView.setTextColor(if (entry.selected) selectedTextColor else primaryTextColor)
                checkBadge.visibility = if (entry.selected) View.VISIBLE else View.INVISIBLE

                val countLabel = formatRankCount(entry.count)
                countView.text = countLabel
                countView.setTextColor(if (entry.selected) selectedCountColor else secondaryTextColor)

                volumeBar.setValues(
                    fraction = entry.volumeFraction,
                    trackColor = trackColor,
                    fillColor = if (entry.selected) palette.primary else palette.alpha50,
                )

                root.contentDescription = "${entry.fullLabel}, $countLabel"
                root.setOnClickListener(onClick)
            }
        }

        private class RowHolder(
            ctx: Context,
            private val palette: V3Palette,
        ) : RecyclerView.ViewHolder(
            LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = ctx.dp(54)
                setPaddingRelative(ctx.dp(18), ctx.dp(12), ctx.dp(16), ctx.dp(12))
                isClickable = true
                isFocusable = true
                pressScale(0.98f)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = ctx.dp(2) }
            },
        ) {
            private val root = itemView as LinearLayout
            private val titleView: TextView
            private val subView: TextView
            private val countView: TextView
            private val checkView: ImageView
            private val primaryTextColor = ctx.color(R.color.v3_text_1)
            private val secondaryTextColor = ctx.color(R.color.v3_text_2)

            init {
                val textCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                titleView = ctx.label("", size = 15.5f, weight = 600, color = primaryTextColor).apply {
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }
                subView = ctx.label("", size = 12f, weight = 400, color = secondaryTextColor).apply {
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }
                textCol.addView(titleView)
                textCol.addView(
                    subView,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = ctx.dp(2) },
                )
                countView = ctx.label("", size = 13f, weight = 500, color = secondaryTextColor).apply {
                    fontFeatureSettings = "tnum"
                }
                checkView = ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_check_24dp)
                    imageTintList = ColorStateList.valueOf(palette.textAccent)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }

                root.addView(
                    textCol,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = ctx.dp(12)
                    },
                )
                root.addView(countView)
                root.addView(
                    checkView,
                    LinearLayout.LayoutParams(ctx.dp(20), ctx.dp(20)).apply { marginStart = ctx.dp(10) },
                )
            }

            fun bind(entry: RankPickerModel.Entry.ListRow, index: Int, total: Int, onClick: (View) -> Unit) {
                val ctx = root.context
                root.background = ctx.rowSurface(index, total)
                root.isSelected = entry.selected
                titleView.text = entry.label
                titleView.setTextColor(if (entry.selected) palette.textAccent else primaryTextColor)
                subView.text = entry.sublabel
                subView.isVisible = entry.sublabel.isNotEmpty()
                countView.text = formatRankCount(entry.count)
                countView.setTextColor(if (entry.selected) palette.textAccent else secondaryTextColor)
                checkView.isVisible = entry.selected
                root.setOnClickListener(onClick)
            }
        }

        private companion object {
            const val VIEW_SECTION = 0
            const val VIEW_TILE = 1
            const val VIEW_ROW = 2
        }
    }

    /** 轻量单 View 相对占比微条：在网格卡底部直绘胶囊底轨与比例填充，零嵌套开销。 */
    private class VolumeSparkBar(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private var fraction: Float = 0f
        @ColorInt private var trackColor: Int = Color.TRANSPARENT
        @ColorInt private var fillColor: Int = Color.TRANSPARENT

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun setValues(fraction: Float, @ColorInt trackColor: Int, @ColorInt fillColor: Int) {
            this.fraction = fraction.coerceIn(0f, 1f)
            this.trackColor = trackColor
            this.fillColor = fillColor
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val r = h / 2f
            paint.color = trackColor
            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, r, r, paint)

            if (fraction > 0f) {
                val fillW = (w * fraction).coerceAtLeast(h)
                paint.color = fillColor
                if (layoutDirection == LAYOUT_DIRECTION_RTL) {
                    rect.set(w - fillW, 0f, w, h)
                } else {
                    rect.set(0f, 0f, fillW, h)
                }
                canvas.drawRoundRect(rect, r, r, paint)
            }
        }
    }

    /**
     * 均匀的 Bento 卡片间距装饰：同一行内严格等宽且左右外缘齐平，跨分节头后重新从第 0 列计数，
     * 避免分组网格行首/行尾卡片宽度不齐。
     */
    private class BentoGridDecoration(
        private val gapPx: Int,
        private val spanCount: Int,
        private val spanLookup: GridLayoutManager.SpanSizeLookup,
        private val entries: List<RankPickerModel.Entry>,
    ) : RecyclerView.ItemDecoration() {

        override fun getItemOffsets(
            outRect: Rect,
            view: View,
            parent: RecyclerView,
            state: RecyclerView.State,
        ) {
            val pos = parent.getChildAdapterPosition(view)
            if (pos == RecyclerView.NO_POSITION || pos !in entries.indices) return
            if (entries[pos] !is RankPickerModel.Entry.GridTile) return

            val col = spanLookup.getSpanIndex(pos, spanCount).coerceIn(0, spanCount - 1)
            val isRtl = parent.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val startGap = col * gapPx / spanCount
            val endGap = gapPx - (col + 1) * gapPx / spanCount
            if (isRtl) {
                outRect.right = startGap
                outRect.left = endGap
            } else {
                outRect.left = startGap
                outRect.right = endGap
            }
            outRect.bottom = gapPx
        }
    }

    companion object {
        const val TAG = "RankPickerSheet"
        private const val MAX_SHEET_WIDTH_DP = 480
        private const val PICK_CONFIRM_DELAY_MS = 110L
        private const val ARG_TITLE = "title"
        private const val ARG_KEYS = "keys"
        private const val ARG_LABELS = "labels"
        private const val ARG_SUBLABELS = "sublabels"
        private const val ARG_COUNTS = "counts"
        private const val ARG_SELECTED = "selected"
        private const val ARG_STYLE = "style"

        /**
         * [fm] 传宿主的 `childFragmentManager`（回调靠 `parentFragment` 解析，旋转后自动恢复）。
         * TAG 去重挡连点。
         */
        @JvmStatic
        fun show(
            fm: FragmentManager,
            title: String,
            keys: Array<String>,
            labels: Array<String>,
            sublabels: Array<String>,
            counts: IntArray,
            selected: Int,
            style: Style = Style.YEAR_GRID,
        ): Boolean {
            if (fm.isStateSaved || fm.findFragmentByTag(TAG) != null) return false
            RankPickerSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_TITLE, title)
                    putStringArray(ARG_KEYS, keys)
                    putStringArray(ARG_LABELS, labels)
                    putStringArray(ARG_SUBLABELS, sublabels)
                    putIntArray(ARG_COUNTS, counts)
                    putInt(ARG_SELECTED, selected)
                    putString(ARG_STYLE, style.name)
                }
            }.show(fm, TAG)
            return true
        }
    }
}

/**
 * 榜单时间选择器的纯逻辑模型：网格列数自适应、分布占比曲线、按年分组月历、选中定位。
 * 无 Android View 依赖，便于纯 JVM 单测覆盖所有边界条件。
 */
internal object RankPickerModel {

    sealed interface Entry {
        data class SectionHeader(
            val title: String,
            val totalCount: Int,
        ) : Entry

        data class GridTile(
            val key: String,
            val displayLabel: String,
            val fullLabel: String,
            val count: Int,
            val volumeFraction: Float,
            val selected: Boolean,
        ) : Entry

        data class ListRow(
            val key: String,
            val label: String,
            val sublabel: String,
            val count: Int,
            val selected: Boolean,
        ) : Entry
    }

    /** 响应式列数：大字体或超窄屏退 2 列保可读，平板放宽到 4 列，常规手机 3 列最利扫视。 */
    fun computeSpanCount(sheetWidthDp: Int, fontScale: Float): Int = when {
        fontScale >= 1.6f || sheetWidthDp < 340 -> 2
        sheetWidthDp >= 440 && fontScale < 1.35f -> 4
        else -> 3
    }

    /**
     * 平方根压缩的相对占比曲线：年代分布高度倾斜（如 2026 占半壁、2007 仅几十件），
     * 线性映射会让早年柱条不可见；平方根既保住单调量级对比，又让所有非零年份都有清晰视觉锚点。
     */
    fun computeVolumeFraction(count: Int, maxCount: Int): Float {
        if (count <= 0 || maxCount <= 0) return 0f
        return sqrt(count.toDouble() / maxCount.toDouble()).toFloat().coerceIn(0.08f, 1f)
    }

    fun buildEntries(
        style: RankPickerSheet.Style,
        keys: Array<String>,
        labels: Array<String>,
        sublabels: Array<String>,
        counts: IntArray,
        selectedIndex: Int,
        locale: Locale = Locale.getDefault(),
    ): List<Entry> {
        if (keys.isEmpty()) return emptyList()
        val maxCount = counts.maxOrNull() ?: 0

        return when (style) {
            RankPickerSheet.Style.LIST -> keys.indices.map { i ->
                Entry.ListRow(
                    key = keys[i],
                    label = labels.getOrElse(i) { keys[i] },
                    sublabel = sublabels.getOrElse(i) { "" },
                    count = counts.getOrElse(i) { 0 },
                    selected = i == selectedIndex,
                )
            }

            RankPickerSheet.Style.YEAR_GRID -> keys.indices.map { i ->
                val label = labels.getOrElse(i) { keys[i] }
                val count = counts.getOrElse(i) { 0 }
                Entry.GridTile(
                    key = keys[i],
                    displayLabel = label,
                    fullLabel = label,
                    count = count,
                    volumeFraction = computeVolumeFraction(count, maxCount),
                    selected = i == selectedIndex,
                )
            }

            RankPickerSheet.Style.MONTH_GRID -> {
                val parsed = keys.indices.mapNotNull { i ->
                    parseYearMonth(keys[i])?.let { it to i }
                }
                // 仅当全部条目都符合 YYYY-MM 才按年分组；否则平稳退回平铺卡片，不丢任何数据。
                if (parsed.size != keys.size) {
                    buildEntries(
                        style = RankPickerSheet.Style.YEAR_GRID,
                        keys = keys,
                        labels = labels,
                        sublabels = sublabels,
                        counts = counts,
                        selectedIndex = selectedIndex,
                        locale = locale,
                    )
                } else {
                    val grouped = LinkedHashMap<String, MutableList<Pair<Int, Int>>>()
                    for ((ym, idx) in parsed) {
                        val (year, month) = ym
                        grouped.getOrPut(year) { mutableListOf() }.add(month to idx)
                    }
                    buildList(grouped.size + keys.size) {
                        for ((year, monthIndices) in grouped) {
                            val yearTotal = monthIndices.sumOf { (_, idx) -> counts.getOrElse(idx) { 0 } }
                            add(Entry.SectionHeader(title = year, totalCount = yearTotal))
                            for ((monthNum, idx) in monthIndices) {
                                val count = counts.getOrElse(idx) { 0 }
                                add(
                                    Entry.GridTile(
                                        key = keys[idx],
                                        displayLabel = formatShortMonth(monthNum, locale),
                                        fullLabel = labels.getOrElse(idx) { keys[idx] },
                                        count = count,
                                        volumeFraction = computeVolumeFraction(count, maxCount),
                                        selected = idx == selectedIndex,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    fun selectedEntryPosition(entries: List<Entry>): Int = entries.indexOfFirst { entry ->
        when (entry) {
            is Entry.GridTile -> entry.selected
            is Entry.ListRow -> entry.selected
            is Entry.SectionHeader -> false
        }
    }

    internal fun parseYearMonth(raw: String): Pair<String, Int>? {
        val parts = raw.split('-')
        if (parts.size != 2 || parts[0].length != 4) return null
        if (!parts[0].all(Char::isDigit)) return null
        val month = parts[1].toIntOrNull() ?: return null
        if (month !in 1..12) return null
        return parts[0] to month
    }

    internal fun formatShortMonth(month: Int, locale: Locale): String {
        val m = Month.of(month.coerceIn(1, 12))
        val text = m.getDisplayName(TextStyle.SHORT_STANDALONE, locale).trim()
        return text.ifEmpty { String.format(Locale.US, "%02d", month) }
    }
}

/**
 * 榜单场景的计数缩写：`2349100` → `"2.35M"`，`12345` → `"12.3k"`，`988` → `"988"`。
 * `Locale.US` 钉死小数点，避免 ru/tr 等 locale 输出逗号小数。
 */
internal fun formatRankCount(n: Int): String = when {
    n >= 10_000_000 -> String.format(Locale.US, "%.1fM", n / 1_000_000f)
    n >= 1_000_000 -> String.format(Locale.US, "%.2fM", n / 1_000_000f)
    n >= 1_000 -> String.format(Locale.US, "%.1fk", n / 1_000f)
    else -> n.toString()
}
