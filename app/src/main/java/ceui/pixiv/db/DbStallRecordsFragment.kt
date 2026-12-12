package ceui.pixiv.db

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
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
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.utils.Common
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.v3.setupV3Toolbar
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import dagger.hilt.android.AndroidEntryPoint
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.launch

fun openDbStallRecordsPage(context: Context) {
    val intent = Intent(context, TemplateActivity::class.java).apply {
        putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.DB_STALL_RECORDS.key)
        if (context !is android.app.Activity) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
    context.startActivity(intent)
}

/**
 * 「本地数据库耗时异常记录」查看页（V3「下载 / 历史 / 管理」配方）。
 *
 * - 入口：设置 → 试验性（发行包可见），以及非本页卡顿横幅的「发生了什么」。
 * - 支持：去重显示切换、全部复制、全部清除（二次确认使用 destructive 样式）。
 */
@AndroidEntryPoint
class DbStallRecordsFragment : Fragment() {

    @Inject
    lateinit var recordStore: DbStallRecordStore

    @Inject
    lateinit var stallBanner: DbStallBanner

    private var deduplicated = false
    private var currentRecords: List<DbStallRecord> = emptyList()
    private val expandedKeys = HashSet<String>()

    private lateinit var summaryCountText: TextView
    private lateinit var summaryDescText: TextView
    private lateinit var segAllBtn: TextView
    private lateinit var segDedupBtn: TextView
    private lateinit var copyAllBtn: TextView
    private lateinit var clearAllBtn: TextView
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyContainer: LinearLayout
    private lateinit var adapter: RecordsAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val p = V3Palette.from(ctx)

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ctx.color(R.color.v3_bg))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val toolbarView = inflater.inflate(R.layout.toolbar_layout, root, false)
        root.addView(toolbarView)

        val hostFrame = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        root.addView(hostFrame)

        // 宽屏限宽 720dp 居中（遵循 V3 管理页配方）
        val column = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER_HORIZONTAL,
            )
        }
        hostFrame.addView(column)
        hostFrame.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val maxW = ctx.dp(720)
            val targetW = if (v.width > maxW) maxW else ViewGroup.LayoutParams.MATCH_PARENT
            val lp = column.layoutParams as FrameLayout.LayoutParams
            if (lp.width != targetW) {
                lp.width = targetW
                column.layoutParams = lp
            }
        }

        val contentColumn = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        column.addView(contentColumn)

        // ── 顶部紧凑汇总卡 + 操作区 ──
        val headerWrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(16), ctx.dp(8))
        }
        contentColumn.addView(headerWrap)

        val summaryCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ctx.card(22)
            setPadding(ctx.dp(18), ctx.dp(16), ctx.dp(18), ctx.dp(16))
        }
        headerWrap.addView(summaryCard)

        summaryCountText = ctx.label("0 / ${DbStallRecordStore.MAX_RECORDS}", 26f, 700, ctx.color(R.color.v3_text_1)).apply {
            fontFeatureSettings = "tnum"
        }
        summaryCard.addView(summaryCountText)

        summaryDescText = ctx.label("", 13f, 400, ctx.color(R.color.v3_text_2)).apply {
            lineHeightRatio(1.4f)
            setPadding(0, ctx.dp(4), 0, 0)
        }
        summaryCard.addView(summaryDescText)

        // ── 模式分段 + 动作条 ──
        val controlsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, ctx.dp(12), 0, 0)
        }
        headerWrap.addView(controlsRow)

        val segmentTrack = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        controlsRow.addView(segmentTrack)

        segAllBtn = buildSegmentButton(ctx, getString(R.string.db_stall_records_mode_all), isStart = true) {
            if (deduplicated) {
                deduplicated = false
                renderState()
            }
        }
        segDedupBtn = buildSegmentButton(ctx, getString(R.string.db_stall_records_mode_dedup), isStart = false) {
            if (!deduplicated) {
                deduplicated = true
                renderState()
            }
        }
        segmentTrack.addView(segAllBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        segmentTrack.addView(View(ctx), LinearLayout.LayoutParams(ctx.dp(2), 1))
        segmentTrack.addView(segDedupBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val actionsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, ctx.dp(10), 0, 0)
        }
        headerWrap.addView(actionsRow)

        copyAllBtn = ctx.label(getString(R.string.db_stall_records_copy_all), 13f, 600, p.textAccent).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(48)
            setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8))
            background = ctx.ripple(p.pillSecondary(999f, ctx.hairlinePx()), shape(999f, Color.WHITE))
            isClickable = true
            isFocusable = true
            pressScale()
            setOnClickListener {
                if (currentRecords.isEmpty()) return@setOnClickListener
                val text = DbStallRecordStore.formatForCopy(currentRecords, deduplicated)
                Common.copy(ctx, text)
                Common.showToast(getString(R.string.db_stall_records_copied))
            }
        }
        actionsRow.addView(copyAllBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        actionsRow.addView(View(ctx), LinearLayout.LayoutParams(ctx.dp(10), 1))

        val dangerColor = ctx.color(R.color.v3_danger)
        val dangerBg = ColorUtils.compositeColors(ColorUtils.setAlphaComponent(dangerColor, 26), p.cardFill)
        val dangerStroke = ColorUtils.setAlphaComponent(dangerColor, 76)
        clearAllBtn = ctx.label(getString(R.string.db_stall_records_clear_all), 13f, 600, dangerColor).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(48)
            setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8))
            background = ctx.ripple(shape(999f, dangerBg, dangerStroke, ctx.hairlinePx()), shape(999f, Color.WHITE))
            isClickable = true
            isFocusable = true
            pressScale()
            setOnClickListener { confirmClearAll() }
        }
        actionsRow.addView(clearAllBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // ── 列表与空态 ──
        val listHost = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        contentColumn.addView(listHost)

        adapter = RecordsAdapter()
        recyclerView = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            itemAnimator = null
            clipToPadding = false
            setPadding(ctx.dp(16), ctx.dp(4), ctx.dp(16), ctx.dp(24))
            adapter = this@DbStallRecordsFragment.adapter
        }
        listHost.addView(
            recyclerView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        emptyContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(ctx.dp(24), ctx.dp(48), ctx.dp(24), ctx.dp(48))
            isVisible = false
        }
        val emptyIcon = ImageView(ctx).apply {
            setImageResource(R.mipmap.empty_img)
            imageTintList = android.content.res.ColorStateList.valueOf(p.alpha60)
        }
        emptyContainer.addView(emptyIcon, LinearLayout.LayoutParams(ctx.dp(120), ctx.dp(120)))
        val emptyText = ctx.label(getString(R.string.db_stall_records_empty), 14f, 400, ctx.color(R.color.v3_text_2)).apply {
            gravity = Gravity.CENTER
            setPadding(0, ctx.dp(14), 0, 0)
        }
        emptyContainer.addView(emptyText)
        listHost.addView(
            emptyContainer,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        setupV3Toolbar(root, getString(R.string.db_stall_records_title), null)

        val baseBottom = recyclerView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(recyclerView) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, baseBottom + bottom)
            insets
        }

        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        recordStore.ensureLoaded()
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                recordStore.records.collect { list ->
                    currentRecords = list
                    renderState()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        stallBanner.dismissQuietly()
    }

    private fun confirmClearAll() {
        if (currentRecords.isEmpty()) return
        WitDialog.MessageDialogBuilder(requireContext())
            .setTitle(R.string.db_stall_records_clear_confirm_title)
            .setMessage(getString(R.string.db_stall_records_clear_confirm_msg, currentRecords.size))
            .addAction(R.string.string_cancel) { dlg, _ -> dlg.dismiss() }
            .addAction(0, R.string.db_stall_records_clear_all, WitDialogAction.ACTION_PROP_NEGATIVE) { dlg, _ ->
                recordStore.clearAll()
                expandedKeys.clear()
                Common.showToast(getString(R.string.db_stall_records_cleared))
                dlg.dismiss()
            }
            .show()
    }

    private fun renderState() {
        val ctx = context ?: return
        val total = currentRecords.size
        val groups = if (deduplicated) DbStallRecordStore.deduplicate(currentRecords) else emptyList()

        if (deduplicated) {
            summaryCountText.text = "${groups.size}"
            summaryDescText.text = getString(
                R.string.db_stall_records_summary_dedup,
                groups.size,
                total,
                DbStallRecordStore.MAX_RECORDS,
            )
        } else {
            summaryCountText.text = "$total / ${DbStallRecordStore.MAX_RECORDS}"
            summaryDescText.text = getString(
                R.string.db_stall_records_summary_all,
                total,
                DbStallRecordStore.MAX_RECORDS,
            )
        }

        updateSegmentStyle(segAllBtn, selected = !deduplicated, isStart = true)
        updateSegmentStyle(segDedupBtn, selected = deduplicated, isStart = false)

        val hasData = total > 0
        copyAllBtn.isEnabled = hasData
        copyAllBtn.alpha = if (hasData) 1f else 0.42f
        clearAllBtn.isEnabled = hasData
        clearAllBtn.alpha = if (hasData) 1f else 0.42f

        recyclerView.isVisible = hasData
        emptyContainer.isVisible = !hasData

        val rows = if (deduplicated) {
            groups.map { RowItem.Dedup(it) }
        } else {
            currentRecords.map { RowItem.Raw(it) }
        }
        adapter.submit(rows)
    }

    private fun buildSegmentButton(
        ctx: Context,
        title: String,
        isStart: Boolean,
        onClick: () -> Unit,
    ): TextView = ctx.label(title, 13f, 500, ctx.color(R.color.v3_text_2)).apply {
        gravity = Gravity.CENTER
        minHeight = ctx.dp(48)
        setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
        isClickable = true
        isFocusable = true
        pressScale()
        setOnClickListener { onClick() }
    }

    private fun updateSegmentStyle(btn: TextView, selected: Boolean, isStart: Boolean) {
        val ctx = btn.context
        val p = V3Palette.from(ctx)
        val outer = ctx.dpF(20f)
        val inner = ctx.dpF(8f)
        val radii = if (selected) {
            floatArrayOf(outer, outer, outer, outer, outer, outer, outer, outer)
        } else if (isStart) {
            floatArrayOf(outer, outer, inner, inner, inner, inner, outer, outer)
        } else {
            floatArrayOf(inner, inner, outer, outer, outer, outer, inner, inner)
        }
        val fill = if (selected) {
            ColorUtils.compositeColors(p.alpha20, p.cardFill)
        } else {
            ctx.color(R.color.v3_surface_2)
        }
        val bg = GradientDrawable().apply {
            cornerRadii = radii
            setColor(fill)
            if (selected) setStroke(ctx.hairlinePx(), p.alpha30)
        }
        val mask = GradientDrawable().apply {
            cornerRadii = radii
            setColor(Color.WHITE)
        }
        btn.background = ctx.ripple(bg, mask)
        btn.typeface = ctx.v3Font(if (selected) 600 else 500)
        btn.setTextColor(if (selected) p.textTag else ctx.color(R.color.v3_text_2))
    }

    private sealed interface RowItem {
        val key: String

        data class Raw(val record: DbStallRecord) : RowItem {
            override val key: String = "raw_${record.id}"
        }

        data class Dedup(val group: DbStallDedupGroup) : RowItem {
            override val key: String = "dedup_${group.normalizedSql}"
        }
    }

    private inner class RecordsAdapter : RecyclerView.Adapter<RecordsAdapter.Holder>() {

        private val items = ArrayList<RowItem>()
        private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

        fun submit(newItems: List<RowItem>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val p = V3Palette.from(ctx)

            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = ctx.ripple(ctx.card(22), shape(ctx.dpF(22f), Color.WHITE))
                setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = ctx.dp(10)
                }
                isClickable = true
                isFocusable = true
            }

            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            card.addView(topRow)

            val sourceBadge = ctx.label("", 11f, 600, p.textTag).apply {
                setPadding(ctx.dp(8), ctx.dp(3), ctx.dp(8), ctx.dp(3))
            }
            topRow.addView(sourceBadge)

            val countBadge = ctx.label("", 11f, 700, p.textAccent).apply {
                fontFeatureSettings = "tnum"
                setPadding(ctx.dp(8), ctx.dp(3), ctx.dp(8), ctx.dp(3))
                background = shape(999f, ColorUtils.compositeColors(p.alpha15, p.cardFill))
                isVisible = false
            }
            topRow.addView(
                countBadge,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = ctx.dp(6)
                },
            )

            topRow.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))

            val timeText = ctx.label("", 12f, 400, ctx.color(R.color.v3_text_2)).apply {
                fontFeatureSettings = "tnum"
            }
            topRow.addView(timeText)

            val durationText = ctx.label("", 18f, 700, p.textAccent).apply {
                fontFeatureSettings = "tnum"
                setPadding(0, ctx.dp(8), 0, 0)
            }
            card.addView(durationText)

            val metaText = ctx.label("", 12f, 400, ctx.color(R.color.v3_text_2)).apply {
                lineHeightRatio(1.35f)
                setPadding(0, ctx.dp(4), 0, 0)
            }
            card.addView(metaText)

            val sqlBg = ColorUtils.compositeColors(p.alpha08, p.cardFill)
            val sqlText = TextView(ctx).apply {
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(ctx.color(R.color.v3_text_1))
                setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
                background = shape(ctx.dpF(12f), sqlBg)
                ellipsize = TextUtils.TruncateAt.END
            }
            card.addView(
                sqlText,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = ctx.dp(8)
                },
            )

            return Holder(card, sourceBadge, countBadge, timeText, durationText, metaText, sqlText)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            val ctx = holder.itemView.context
            val p = V3Palette.from(ctx)
            val expanded = item.key in expandedKeys

            holder.sqlText.maxLines = if (expanded) Int.MAX_VALUE else 4
            holder.sqlText.ellipsize = if (expanded) null else TextUtils.TruncateAt.END

            when (item) {
                is RowItem.Raw -> {
                    val r = item.record
                    bindSourceBadge(ctx, p, holder.sourceBadge, r.fromCurrentPage)
                    holder.countBadge.isVisible = false
                    holder.timeText.text = timeFormat.format(Date(r.timestampMs))
                    val firstRowPart = if (r.firstRowMs >= 0L) {
                        getString(R.string.db_stall_records_first_row, r.firstRowMs)
                    } else {
                        ""
                    }
                    holder.durationText.text = getString(R.string.db_stall_records_duration_ms, r.durationMs) + firstRowPart
                    holder.durationText.setTextColor(
                        if (r.durationMs >= 5_000L) ctx.color(R.color.v3_danger) else p.textAccent
                    )
                    holder.metaText.text = buildMeta(
                        hostPage = r.hostPageName,
                        thread = r.thread,
                        inFlight = r.inFlightCount,
                        caller = r.callerSummary,
                    )
                    holder.sqlText.text = r.sql
                }
                is RowItem.Dedup -> {
                    val g = item.group
                    bindSourceBadge(ctx, p, holder.sourceBadge, g.anyFromCurrentPage)
                    holder.countBadge.isVisible = true
                    holder.countBadge.text = "×${g.count}"
                    holder.timeText.text = timeFormat.format(Date(g.latestTimestampMs))
                    holder.durationText.text = getString(
                        R.string.db_stall_records_dedup_duration,
                        g.maxDurationMs,
                        g.latestDurationMs,
                    )
                    holder.durationText.setTextColor(
                        if (g.maxDurationMs >= 5_000L) ctx.color(R.color.v3_danger) else p.textAccent
                    )
                    holder.metaText.text = buildMeta(
                        hostPage = g.latestHostPageName,
                        thread = g.latestThread,
                        inFlight = null,
                        caller = g.latestCallerSummary,
                    )
                    holder.sqlText.text = g.normalizedSql
                }
            }

            holder.itemView.setOnClickListener {
                if (!expandedKeys.add(item.key)) {
                    expandedKeys.remove(item.key)
                }
                notifyItemChanged(position)
            }
            holder.itemView.setOnLongClickListener {
                ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                ceui.pixiv.witstudio.haptic.WitHaptics.prepareLongClick(it)
                val text = when (item) {
                    is RowItem.Raw -> DbStallRecordStore.formatForCopy(listOf(item.record), deduplicated = false)
                    is RowItem.Dedup -> item.group.normalizedSql
                }
                Common.copy(ctx, text)
                Common.showToast(getString(R.string.db_stall_records_copied))
                true
            }
        }

        private fun bindSourceBadge(ctx: Context, p: V3Palette, badge: TextView, fromCurrentPage: Boolean) {
            if (fromCurrentPage) {
                badge.text = getString(R.string.db_stall_records_source_current)
                badge.setTextColor(p.textTag)
                badge.background = shape(999f, ColorUtils.compositeColors(p.alpha20, p.cardFill))
            } else {
                badge.text = getString(R.string.db_stall_records_source_background)
                badge.setTextColor(ctx.color(R.color.v3_text_2))
                badge.background = shape(999f, ctx.color(R.color.v3_surface_2))
            }
        }

        private fun buildMeta(
            hostPage: String?,
            thread: String,
            inFlight: Int?,
            caller: String?,
        ): String = buildString {
            hostPage?.let { append(getString(R.string.db_stall_records_meta_page, it)).append(" · ") }
            append(getString(R.string.db_stall_records_meta_thread, thread))
            inFlight?.let { append(" · ").append(getString(R.string.db_stall_records_meta_inflight, it)) }
            caller?.let { append('\n').append(getString(R.string.db_stall_records_meta_caller, it)) }
        }

        inner class Holder(
            view: View,
            val sourceBadge: TextView,
            val countBadge: TextView,
            val timeText: TextView,
            val durationText: TextView,
            val metaText: TextView,
            val sqlText: TextView,
        ) : RecyclerView.ViewHolder(view)
    }
}
