package ceui.pixiv.ui.settings

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.os.ConfigurationCompat
import androidx.core.widget.NestedScrollView
import ceui.lisa.R
import ceui.lisa.http.DohAlpnProtocol
import ceui.lisa.http.DohEndpointConfig
import ceui.lisa.http.DohEndpointItem
import ceui.lisa.http.DohProbeResult
import ceui.lisa.http.DohService
import ceui.lisa.http.DohUrlValidationError
import ceui.lisa.http.DohUrlValidationResult
import ceui.lisa.utils.Common
import ceui.lisa.utils.SystemBarMetrics
import ceui.pixiv.witstudio.dialog.WitBottomSheet
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.dialog.WitDialogView
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/**
 * 安全 DNS（DoH）管理 BottomSheet：
 * - 内置项仅支持启用/禁用、调整顺序，不可删除；
 * - 支持添加完整 `https://...` 自定义 DoH 端点、删除自定义项；
 * - 支持单项测试与全部并行测试；
 * - 简体中文环境下红字提示不推荐使用国内 DNS；
 * - 点击保存时检查已启用的国内 DNS 并弹窗二次确认。
 */
object SecureDnsManageSheet {

    private data class AlpnDraftItem(
        val protocol: DohAlpnProtocol,
        val enabled: Boolean,
    )

    private sealed class ItemTestState {
        data object Idle : ItemTestState()
        data object Running : ItemTestState()
        data class Success(
            val latencyMs: Long,
            val ips: List<String>,
            val protocol: String? = null,
        ) : ItemTestState()

        data class Failure(val latencyMs: Long, val message: String) : ItemTestState()
    }

    fun interface OnSaveListener {
        fun onSave(
            endpoints: List<DohEndpointItem>,
            alpnOrder: List<String>,
            h3TimeoutMs: Int,
            concurrent: Boolean,
        )
    }

    @JvmStatic
    @JvmOverloads
    fun show(
        context: Context,
        initialEndpoints: List<DohEndpointItem>,
        initialAlpnOrder: List<String>? = DohEndpointConfig.getEffectiveAlpnIds(),
        initialH3TimeoutMs: Int = DohEndpointConfig.getEffectiveH3TimeoutMs(),
        initialConcurrent: Boolean = DohEndpointConfig.getEffectiveConcurrentEnabled(),
        onSave: OnSaveListener,
    ): WitBottomSheet {
        val sheet = WitBottomSheet(context)
        val palette = V3Palette.from(context)
        val scope = CoroutineScope(
            Dispatchers.Main.immediate + SupervisorJob() + CoroutineName("secure-dns-manage")
        )
        var sheetAlive = true

        val draft = DohEndpointConfig.normalize(initialEndpoints).toMutableList()
        val baselineAlpnOrder = DohEndpointConfig.normalizeAlpnOrder(initialAlpnOrder)
        val alpnDraft = buildList {
            for (proto in baselineAlpnOrder) {
                add(AlpnDraftItem(proto, enabled = true))
            }
            for (proto in DohEndpointConfig.ALL_ALPN_PROTOCOLS) {
                if (proto !in baselineAlpnOrder) {
                    add(AlpnDraftItem(proto, enabled = false))
                }
            }
        }.toMutableList()
        val baselineH3TimeoutMs = DohEndpointConfig.normalizeH3TimeoutMs(initialH3TimeoutMs)
        var h3TimeoutDraft = baselineH3TimeoutMs
        var concurrentDraft = initialConcurrent
        var isAlpnMode = false
        val testStates = HashMap<String, ItemTestState>()
        val runningJobs = HashMap<String, Job>()

        val surfaceColor = context.color(R.color.v3_bg)
        val cardFill = ColorUtils.compositeColors(context.color(R.color.v3_surface_3), surfaceColor)
        val dangerColor = ContextCompat.getColor(context, R.color.v3_danger)
        val greenColor = ContextCompat.getColor(context, R.color.v3_green)
        val textPrimary = context.color(R.color.v3_text_1)
        val textSecondary = context.color(R.color.v3_text_2)
        val textTertiary = context.color(R.color.v3_text_3)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(16), context.dp(4), context.dp(16), context.dp(12))
        }

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        lateinit var renderList: () -> Unit

        fun startTestForItem(item: DohEndpointItem) {
            val alpnSnapshot = alpnDraft.filter { it.enabled }.map { it.protocol }
            if (alpnSnapshot.isEmpty()) {
                Common.showToast(context.getString(R.string.secure_dns_alpn_need_one_enabled), 2)
                return
            }
            runningJobs.remove(item.id)?.cancel()
            val testedUrl = item.url
            val h3TimeoutSnapshot = h3TimeoutDraft
            val usePathSelection = (alpnSnapshot == baselineAlpnOrder && h3TimeoutSnapshot == baselineH3TimeoutMs)
            testStates[item.id] = ItemTestState.Running
            renderList()
            var jobRef: Job? = null
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val result = runInterruptible(Dispatchers.IO) {
                        DohService.probeEndpointBlocking(
                            endpointUrl = testedUrl,
                            alpnOrder = alpnSnapshot,
                            h3TimeoutMs = h3TimeoutSnapshot,
                            usePathSelection = usePathSelection,
                        )
                    }
                    val stillMatchesUrl = draft.any { it.id == item.id && it.url == testedUrl }
                    if (!sheetAlive || !stillMatchesUrl) return@launch
                    testStates[item.id] = when (result) {
                        is DohProbeResult.Success -> ItemTestState.Success(
                            latencyMs = result.latencyMs,
                            ips = result.ips,
                            protocol = result.protocol,
                        )

                        is DohProbeResult.Failure -> ItemTestState.Failure(result.latencyMs, result.message)
                    }
                    if (!isAlpnMode) {
                        renderList()
                    }
                } catch (_: CancellationException) {
                    // 弹窗关闭或被新测试替换时静默取消
                } finally {
                    if (runningJobs[item.id] === jobRef) {
                        runningJobs.remove(item.id)
                    }
                }
            }
            jobRef = job
            runningJobs[item.id] = job
            job.start()
        }

        fun testAllParallel() {
            val snapshot = draft.toList()
            for (item in snapshot) {
                startTestForItem(item)
            }
        }

        fun persistAndDismiss() {
            onSave.onSave(
                DohEndpointConfig.normalize(draft),
                alpnDraft.filter { it.enabled }.map { it.protocol.id },
                h3TimeoutDraft,
                concurrentDraft,
            )
            sheet.dismiss()
        }

        fun promptEndpointDialog(editingIndex: Int? = null) {
            val editingItem = editingIndex?.let { draft.getOrNull(it) }
            val builder = object : WitDialog.EditTextDialogBuilder(context) {
                override fun onCreateContent(
                    dialog: WitDialog,
                    parent: WitDialogView,
                    context: Context,
                ): View {
                    val base = super.onCreateContent(dialog, parent, context)
                    val container = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                    }
                    container.addView(base, LinearLayout.LayoutParams(-1, -2))

                    val quickRow = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(context.dp(20), 0, context.dp(20), context.dp(10))
                    }

                    fun buildQuickChip(label: String, onClick: () -> Unit): TextView = TextView(context).apply {
                        text = label
                        textSize = 12f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(palette.textAccent)
                        setPadding(context.dp(10), context.dp(5), context.dp(10), context.dp(5))
                        background = GradientDrawable().apply {
                            cornerRadius = context.dpF(8f)
                            setColor(palette.alpha20)
                        }
                        setOnClickListener { onClick() }
                    }

                    val httpsChip = buildQuickChip("https://") {
                        val et = editText
                        val editable = et.text ?: return@buildQuickChip
                        val current = editable.toString()
                        when {
                            current.startsWith("https://", ignoreCase = true) -> {
                                et.setSelection(current.length)
                            }

                            current.startsWith("http://", ignoreCase = true) -> {
                                editable.replace(0, "http://".length, "https://")
                                et.setSelection(editable.length)
                            }

                            else -> {
                                editable.insert(0, "https://")
                                et.setSelection(editable.length)
                            }
                        }
                    }
                    quickRow.addView(
                        httpsChip,
                        LinearLayout.LayoutParams(-2, -2).apply {
                            marginEnd = context.dp(8)
                        }
                    )

                    fun insertPathSegment(segment: String) {
                        val et = editText
                        val editable = et.text ?: return
                        val start = et.selectionStart.coerceAtLeast(0).coerceAtMost(editable.length)
                        val end = et.selectionEnd.coerceAtLeast(0).coerceAtMost(editable.length)
                        val selStart = minOf(start, end)
                        val selEnd = maxOf(start, end)
                        val beforeChar = if (selStart > 0) editable[selStart - 1] else null
                        val insertText = if (beforeChar == null || beforeChar == '/') segment else "/$segment"
                        editable.replace(selStart, selEnd, insertText)
                        et.setSelection((selStart + insertText.length).coerceAtMost(editable.length))
                    }

                    listOf("dns-query", "resolve", "query").forEachIndexed { idx, segment ->
                        val chip = buildQuickChip(segment) { insertPathSegment(segment) }
                        quickRow.addView(
                            chip,
                            LinearLayout.LayoutParams(-2, -2).apply {
                                if (idx < 2) marginEnd = context.dp(8)
                            }
                        )
                    }

                    val quickScroll = HorizontalScrollView(context).apply {
                        isHorizontalScrollBarEnabled = false
                        addView(quickRow, LinearLayout.LayoutParams(-2, -2))
                    }
                    container.addView(quickScroll, LinearLayout.LayoutParams(-1, -2))
                    return container
                }
            }

            builder.setTitle(
                if (editingItem != null) R.string.secure_dns_edit_title else R.string.secure_dns_add_title
            )
                .setPlaceholder(context.getString(R.string.secure_dns_add_hint))
                .setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            if (editingItem != null) {
                builder.setDefaultText(editingItem.url)
            }
            builder.addAction(context.getString(R.string.secure_dns_cancel)) { dialog, _ -> dialog.dismiss() }
                .addAction(
                    context.getString(if (editingItem != null) R.string.sure else R.string.secure_dns_add)
                ) { dialog, _ ->
                    val raw = builder.editText.text?.toString().orEmpty()
                    val validation = DohEndpointConfig.validateCustomUrl(
                        rawInput = raw,
                        existingItems = draft,
                        excludeItemId = editingItem?.id,
                    )
                    when (validation) {
                        is DohUrlValidationResult.Valid -> {
                            if (editingItem != null && editingIndex != null) {
                                runningJobs.remove(editingItem.id)?.cancel()
                                testStates.remove(editingItem.id)
                                draft[editingIndex] = editingItem.copy(
                                    name = validation.displayName,
                                    url = validation.normalizedUrl,
                                )
                            } else {
                                draft.add(
                                    DohEndpointConfig.createCustomItem(
                                        normalizedUrl = validation.normalizedUrl,
                                        displayName = validation.displayName,
                                    )
                                )
                            }
                            renderList()
                            dialog.dismiss()
                        }

                        is DohUrlValidationResult.Invalid -> {
                            val msgRes = when (validation.error) {
                                DohUrlValidationError.EMPTY -> R.string.secure_dns_error_empty
                                DohUrlValidationError.NOT_HTTPS -> R.string.secure_dns_error_not_https
                                DohUrlValidationError.INVALID_URL -> R.string.secure_dns_error_invalid_url
                                DohUrlValidationError.DUPLICATE -> R.string.secure_dns_error_duplicate
                            }
                            Common.showToast(context.getString(msgRes), 2)
                        }
                    }
                }
                .create()
                .show()
        }

        fun onSaveClicked() {
            if (draft.none { it.enabled }) {
                Common.showToast(context.getString(R.string.secure_dns_need_one_enabled), 2)
                return
            }
            if (alpnDraft.none { it.enabled }) {
                Common.showToast(context.getString(R.string.secure_dns_alpn_need_one_enabled), 2)
                return
            }
            val domesticEnabled = DohEndpointConfig.findDomesticEnabledItems(draft)
            if (domesticEnabled.isEmpty()) {
                persistAndDismiss()
                return
            }
            val names = domesticEnabled.joinToString("、") { it.name.ifBlank { it.url } }
            WitDialog.MessageDialogBuilder(context)
                .setTitle(R.string.secure_dns_domestic_confirm_title)
                .setMessage(context.getString(R.string.secure_dns_domestic_confirm_message, names))
                .addAction(context.getString(R.string.secure_dns_domestic_confirm_back)) { dialog, _ ->
                    dialog.dismiss()
                }
                .addAction(
                    0,
                    context.getString(R.string.secure_dns_domestic_confirm_save),
                    WitDialogAction.ACTION_PROP_NEGATIVE,
                ) { dialog, _ ->
                    dialog.dismiss()
                    persistAndDismiss()
                }
                .create()
                .show()
        }

        // ── 顶部标题栏 + ALPN 切换 / 全部测试 / 添加 ─────────────────────────
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, context.dp(8))
        }
        val titleView = TextView(context).apply {
            text = context.getString(R.string.manage_secure_dns_title)
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPrimary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        header.addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))

        fun buildHeaderPill(label: String, fillColor: Int, textColor: Int, onClick: () -> Unit): TextView = TextView(context).apply {
            text = label
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textColor)
            setPadding(context.dp(12), context.dp(7), context.dp(12), context.dp(7))
            background = GradientDrawable().apply {
                cornerRadius = context.dpF(18f)
                setColor(fillColor)
            }
            setOnClickListener { onClick() }
        }

        lateinit var updateModeChrome: () -> Unit

        val alpnBtn = buildHeaderPill(
            label = context.getString(R.string.secure_dns_alpn),
            fillColor = palette.alpha20,
            textColor = palette.textAccent,
            onClick = {
                isAlpnMode = !isAlpnMode
                updateModeChrome()
                renderList()
            },
        )
        header.addView(
            alpnBtn,
            LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = context.dp(8)
            }
        )
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        val endpointsToolbar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, context.dp(10))
        }
        val testAllBtn = buildHeaderPill(
            label = context.getString(R.string.secure_dns_test_all),
            fillColor = palette.alpha20,
            textColor = palette.textAccent,
            onClick = { testAllParallel() },
        )
        endpointsToolbar.addView(
            testAllBtn,
            LinearLayout.LayoutParams(-2, -2).apply {
                marginEnd = context.dp(8)
            }
        )

        val addBtn = buildHeaderPill(
            label = "+ ${context.getString(R.string.secure_dns_add)}",
            fillColor = palette.primary,
            textColor = palette.onPrimary,
            onClick = { promptEndpointDialog() },
        )
        endpointsToolbar.addView(addBtn, LinearLayout.LayoutParams(-2, -2))
        root.addView(endpointsToolbar, LinearLayout.LayoutParams(-1, -2))

        val alpnHintView = TextView(context).apply {
            text = context.getString(R.string.secure_dns_alpn_hint)
            textSize = 12.5f
            setTextColor(textSecondary)
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
            background = GradientDrawable().apply {
                cornerRadius = context.dpF(10f)
                setColor(palette.alpha08)
            }
            visibility = View.GONE
        }
        root.addView(
            alpnHintView,
            LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = context.dp(10)
            }
        )

        // ── 简体中文环境下红字提示不推荐使用国内 DNS ────────────────────────
        var warningView: TextView? = null
        if (isSimplifiedChinese(context)) {
            warningView = TextView(context).apply {
                text = context.getString(R.string.secure_dns_sheet_domestic_warning)
                textSize = 12.5f
                setTextColor(dangerColor)
                setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = context.dpF(10f)
                    setColor(ColorUtils.setAlphaComponent(dangerColor, 24))
                    setStroke(context.hairlinePx(), ColorUtils.setAlphaComponent(dangerColor, 90))
                }
            }
            root.addView(
                warningView,
                LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = context.dp(10)
                }
            )
        }

        updateModeChrome = {
            alpnBtn.background = GradientDrawable().apply {
                cornerRadius = context.dpF(18f)
                setColor(if (isAlpnMode) palette.primary else palette.alpha20)
            }
            alpnBtn.setTextColor(if (isAlpnMode) palette.onPrimary else palette.textAccent)
            endpointsToolbar.visibility = if (isAlpnMode) View.GONE else View.VISIBLE
            alpnHintView.visibility = if (isAlpnMode) View.VISIBLE else View.GONE
            warningView?.visibility = if (isAlpnMode) View.GONE else View.VISIBLE
        }
        updateModeChrome()

        // ── 列表滚动区域 ─────────────────────────────────────────────────
        val scrollView = NestedScrollView(context).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        scrollView.addView(listContainer, LinearLayout.LayoutParams(-1, -2))
        root.addView(scrollView, LinearLayout.LayoutParams(-1, 0, 1f))

        fun buildActionChip(
            label: String,
            enabled: Boolean = true,
            textColor: Int = textSecondary,
            contentDesc: String? = null,
            onClick: () -> Unit,
        ): View {
            val touchSize = context.dp(48)
            val pill = TextView(context).apply {
                text = label
                textSize = 12f
                gravity = Gravity.CENTER
                alpha = if (enabled) 1f else 0.35f
                setTextColor(textColor)
                setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
                background = GradientDrawable().apply {
                    cornerRadius = context.dpF(8f)
                    setColor(Color.TRANSPARENT)
                    setStroke(context.hairlinePx(), palette.cardHairline)
                }
            }
            return FrameLayout(context).apply {
                minimumWidth = touchSize
                minimumHeight = touchSize
                isEnabled = enabled
                contentDescription = contentDesc ?: label
                addView(pill, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
                if (enabled) {
                    setOnClickListener { onClick() }
                }
            }
        }

        fun buildConcurrentCard(): View {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
                background = GradientDrawable().apply {
                    cornerRadius = context.dpF(14f)
                    setColor(cardFill)
                    setStroke(context.hairlinePx(), palette.cardHairline)
                }
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val checkBox = CheckBox(context).apply {
                isChecked = concurrentDraft
                buttonTintList = ColorStateList.valueOf(palette.primary)
                setOnCheckedChangeListener { _, checked ->
                    concurrentDraft = checked
                }
            }
            row.addView(
                checkBox,
                LinearLayout.LayoutParams(-2, -2).apply {
                    marginEnd = context.dp(6)
                }
            )
            val title = TextView(context).apply {
                text = context.getString(R.string.secure_dns_concurrent_title)
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(textPrimary)
            }
            row.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            card.addView(row, LinearLayout.LayoutParams(-1, -2))
            val hint = TextView(context).apply {
                text = context.getString(R.string.secure_dns_concurrent_hint)
                textSize = 12f
                setTextColor(textSecondary)
            }
            card.addView(
                hint,
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = context.dp(4)
                }
            )
            return card
        }

        renderList = {
            listContainer.removeAllViews()
            if (isAlpnMode) {
                val enabledAlpn = alpnDraft.filter { it.enabled }.toMutableList()
                val disabledAlpn = alpnDraft.filter { !it.enabled }.toMutableList()

                fun commitAlpnPartition() {
                    alpnDraft.clear()
                    alpnDraft.addAll(enabledAlpn)
                    alpnDraft.addAll(disabledAlpn)
                    renderList()
                }

                enabledAlpn.forEachIndexed { index, alpnItem ->
                    val proto = alpnItem.protocol
                    val card = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
                        background = GradientDrawable().apply {
                            cornerRadius = context.dpF(14f)
                            setColor(cardFill)
                            setStroke(context.hairlinePx(), palette.cardHairline)
                        }
                    }

                    val topRow = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }

                    val checkBox = CheckBox(context).apply {
                        isChecked = true
                        buttonTintList = ColorStateList.valueOf(palette.primary)
                        setOnCheckedChangeListener { _, checked ->
                            if (!checked) {
                                enabledAlpn.removeAt(index)
                                disabledAlpn.add(alpnItem.copy(enabled = false))
                                commitAlpnPartition()
                            }
                        }
                    }
                    topRow.addView(
                        checkBox,
                        LinearLayout.LayoutParams(-2, -2).apply {
                            marginEnd = context.dp(6)
                        }
                    )

                    val rankTv = TextView(context).apply {
                        text = "#${index + 1}"
                        textSize = 11.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(palette.textAccent)
                        setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
                        background = GradientDrawable().apply {
                            cornerRadius = context.dpF(8f)
                            setColor(palette.alpha20)
                        }
                    }
                    topRow.addView(
                        rankTv,
                        LinearLayout.LayoutParams(-2, -2).apply {
                            marginEnd = context.dp(10)
                        }
                    )

                    val nameTv = TextView(context).apply {
                        text = proto.label
                        textSize = 15f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(textPrimary)
                    }
                    topRow.addView(nameTv, LinearLayout.LayoutParams(0, -2, 1f))

                    val transportTv = TextView(context).apply {
                        text = context.getString(
                            if (proto == DohAlpnProtocol.HTTP_3) {
                                R.string.secure_dns_alpn_transport_quic
                            } else {
                                R.string.secure_dns_alpn_transport_tcp
                            }
                        )
                        textSize = 11f
                        setTextColor(textSecondary)
                        setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
                        background = GradientDrawable().apply {
                            cornerRadius = context.dpF(6f)
                            setColor(ColorUtils.setAlphaComponent(textSecondary, 24))
                        }
                    }
                    topRow.addView(transportTv, LinearLayout.LayoutParams(-2, -2))
                    card.addView(topRow, LinearLayout.LayoutParams(-1, -2))

                    val actionsRow = WrapActionLayout(context, hGap = context.dp(4), vGap = context.dp(2)).apply {
                        setPadding(0, context.dp(4), 0, 0)
                    }
                    val upBtn = buildActionChip(
                        label = "↑",
                        enabled = index > 0,
                        contentDesc = context.getString(R.string.secure_dns_move_up),
                    ) {
                        val moved = enabledAlpn.removeAt(index)
                        enabledAlpn.add(index - 1, moved)
                        commitAlpnPartition()
                    }
                    actionsRow.addView(upBtn)

                    val downBtn = buildActionChip(
                        label = "↓",
                        enabled = index < enabledAlpn.lastIndex,
                        contentDesc = context.getString(R.string.secure_dns_move_down),
                    ) {
                        val moved = enabledAlpn.removeAt(index)
                        enabledAlpn.add(index + 1, moved)
                        commitAlpnPartition()
                    }
                    actionsRow.addView(downBtn)
                    card.addView(actionsRow, LinearLayout.LayoutParams(-1, -2))

                    listContainer.addView(
                        card,
                        LinearLayout.LayoutParams(-1, -2).apply {
                            bottomMargin = context.dp(8)
                        }
                    )
                }

                disabledAlpn.forEachIndexed { disabledIndex, alpnItem ->
                    val proto = alpnItem.protocol
                    val card = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
                        background = GradientDrawable().apply {
                            cornerRadius = context.dpF(14f)
                            setColor(cardFill)
                            setStroke(context.hairlinePx(), palette.cardHairline)
                        }
                    }

                    val checkBox = CheckBox(context).apply {
                        isChecked = false
                        buttonTintList = ColorStateList.valueOf(palette.primary)
                        setOnCheckedChangeListener { _, checked ->
                            if (checked) {
                                disabledAlpn.removeAt(disabledIndex)
                                enabledAlpn.add(alpnItem.copy(enabled = true))
                                commitAlpnPartition()
                            }
                        }
                    }
                    card.addView(
                        checkBox,
                        LinearLayout.LayoutParams(-2, -2).apply {
                            marginEnd = context.dp(6)
                        }
                    )

                    val nameTv = TextView(context).apply {
                        text = proto.label
                        textSize = 15f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(textSecondary)
                    }
                    card.addView(nameTv, LinearLayout.LayoutParams(0, -2, 1f))

                    val transportTv = TextView(context).apply {
                        text = context.getString(
                            if (proto == DohAlpnProtocol.HTTP_3) {
                                R.string.secure_dns_alpn_transport_quic
                            } else {
                                R.string.secure_dns_alpn_transport_tcp
                            }
                        )
                        textSize = 11f
                        setTextColor(textSecondary)
                        setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
                        background = GradientDrawable().apply {
                            cornerRadius = context.dpF(6f)
                            setColor(ColorUtils.setAlphaComponent(textSecondary, 24))
                        }
                    }
                    card.addView(transportTv, LinearLayout.LayoutParams(-2, -2))

                    listContainer.addView(
                        card,
                        LinearLayout.LayoutParams(-1, -2).apply {
                            bottomMargin = context.dp(8)
                        }
                    )
                }

                val h3Card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
                    background = GradientDrawable().apply {
                        cornerRadius = context.dpF(14f)
                        setColor(cardFill)
                        setStroke(context.hairlinePx(), palette.cardHairline)
                    }
                }

                val timeoutRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val timeoutLabel = TextView(context).apply {
                    text = context.getString(R.string.secure_dns_h3_timeout_title)
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(textPrimary)
                }
                timeoutRow.addView(timeoutLabel, LinearLayout.LayoutParams(0, -2, 1f))

                val minusBtn = buildActionChip(
                    label = "-",
                    enabled = h3TimeoutDraft > DohEndpointConfig.MIN_H3_TIMEOUT_MS,
                    contentDesc = context.getString(R.string.secure_dns_h3_timeout_decrease),
                ) {
                    h3TimeoutDraft = (h3TimeoutDraft - DohEndpointConfig.H3_TIMEOUT_STEP_MS)
                        .coerceAtLeast(DohEndpointConfig.MIN_H3_TIMEOUT_MS)
                    renderList()
                }
                timeoutRow.addView(minusBtn)

                val timeoutValueTv = TextView(context).apply {
                    text = "$h3TimeoutDraft ms"
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(palette.textAccent)
                    gravity = Gravity.CENTER
                    minWidth = context.dp(68)
                }
                timeoutRow.addView(timeoutValueTv, LinearLayout.LayoutParams(-2, -2))

                val plusBtn = buildActionChip(
                    label = "+",
                    enabled = h3TimeoutDraft < DohEndpointConfig.MAX_H3_TIMEOUT_MS,
                    contentDesc = context.getString(R.string.secure_dns_h3_timeout_increase),
                ) {
                    h3TimeoutDraft = (h3TimeoutDraft + DohEndpointConfig.H3_TIMEOUT_STEP_MS)
                        .coerceAtMost(DohEndpointConfig.MAX_H3_TIMEOUT_MS)
                    renderList()
                }
                timeoutRow.addView(plusBtn)
                h3Card.addView(timeoutRow, LinearLayout.LayoutParams(-1, -2))

                listContainer.addView(
                    h3Card,
                    LinearLayout.LayoutParams(-1, -2).apply {
                        bottomMargin = context.dp(8)
                    }
                )
            } else {
                listContainer.addView(
                    buildConcurrentCard(),
                    LinearLayout.LayoutParams(-1, -2).apply {
                        bottomMargin = context.dp(8)
                    }
                )
                draft.forEachIndexed { index, item ->
                    val card = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
                        background = GradientDrawable().apply {
                            cornerRadius = context.dpF(14f)
                            setColor(cardFill)
                            setStroke(context.hairlinePx(), palette.cardHairline)
                        }
                    }

                    // 顶部：复选框 + 名称/标签/URL/状态
                    val topRow = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }

                    val checkBox = CheckBox(context).apply {
                        isChecked = item.enabled
                        buttonTintList = ColorStateList.valueOf(palette.primary)
                        setOnCheckedChangeListener { _, checked ->
                            draft[index] = item.copy(enabled = checked)
                        }
                    }
                    topRow.addView(
                        checkBox,
                        LinearLayout.LayoutParams(-2, -2).apply {
                            marginEnd = context.dp(6)
                        }
                    )

                    val infoCol = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                    }

                    val nameRow = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val nameTv = TextView(context).apply {
                        text = item.name.ifBlank { DohEndpointConfig.deriveDisplayName(item.url) }
                        textSize = 14.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(textPrimary)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    nameRow.addView(nameTv, LinearLayout.LayoutParams(0, -2, 1f))

                    val badgeTv = TextView(context).apply {
                        text = context.getString(
                            if (item.builtIn) R.string.secure_dns_builtin_tag else R.string.secure_dns_custom_tag
                        )
                        textSize = 10.5f
                        setTextColor(if (item.builtIn) palette.textAccent else textSecondary)
                        setPadding(context.dp(7), context.dp(2), context.dp(7), context.dp(2))
                        background = GradientDrawable().apply {
                            cornerRadius = context.dpF(6f)
                            setColor(if (item.builtIn) palette.alpha20 else ColorUtils.setAlphaComponent(textSecondary, 24))
                        }
                    }
                    nameRow.addView(
                        badgeTv,
                        LinearLayout.LayoutParams(-2, -2).apply {
                            marginStart = context.dp(6)
                        }
                    )
                    infoCol.addView(nameRow, LinearLayout.LayoutParams(-1, -2))

                    val urlTv = TextView(context).apply {
                        text = item.url
                        textSize = 12f
                        setTextColor(textSecondary)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                    }
                    infoCol.addView(
                        urlTv,
                        LinearLayout.LayoutParams(-1, -2).apply {
                            topMargin = context.dp(2)
                        }
                    )

                    val state = testStates[item.id] ?: ItemTestState.Idle
                    if (state != ItemTestState.Idle) {
                        val statusTv = TextView(context).apply {
                            textSize = 11.5f
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                            when (state) {
                                ItemTestState.Idle -> Unit
                                ItemTestState.Running -> {
                                    text = context.getString(R.string.secure_dns_testing)
                                    setTextColor(textTertiary)
                                }

                                is ItemTestState.Success -> {
                                    val detail = if (!state.protocol.isNullOrBlank()) {
                                        "${state.protocol} · ${state.ips.joinToString(", ")}"
                                    } else {
                                        state.ips.joinToString(", ")
                                    }
                                    text = context.getString(
                                        R.string.secure_dns_test_success,
                                        state.latencyMs,
                                        detail,
                                    )
                                    setTextColor(greenColor)
                                }

                                is ItemTestState.Failure -> {
                                    text = context.getString(
                                        R.string.secure_dns_test_fail,
                                        state.message,
                                        state.latencyMs,
                                    )
                                    setTextColor(dangerColor)
                                }
                            }
                        }
                        infoCol.addView(
                            statusTv,
                            LinearLayout.LayoutParams(-1, -2).apply {
                                topMargin = context.dp(3)
                            }
                        )
                    }

                    topRow.addView(infoCol, LinearLayout.LayoutParams(0, -2, 1f))
                    card.addView(topRow, LinearLayout.LayoutParams(-1, -2))

                    // 底部操作行：支持窄屏/大字体自动换行，所有按钮保持 48dp 最小触控区
                    val actionsRow = WrapActionLayout(context, hGap = context.dp(4), vGap = context.dp(2)).apply {
                        setPadding(0, context.dp(4), 0, 0)
                    }

                    val upBtn = buildActionChip(
                        label = "↑",
                        enabled = index > 0,
                        contentDesc = context.getString(R.string.secure_dns_move_up),
                    ) {
                        val moved = draft.removeAt(index)
                        draft.add(index - 1, moved)
                        renderList()
                    }
                    actionsRow.addView(upBtn)

                    val downBtn = buildActionChip(
                        label = "↓",
                        enabled = index < draft.lastIndex,
                        contentDesc = context.getString(R.string.secure_dns_move_down),
                    ) {
                        val moved = draft.removeAt(index)
                        draft.add(index + 1, moved)
                        renderList()
                    }
                    actionsRow.addView(downBtn)

                    val isTesting = state == ItemTestState.Running
                    val testBtn = buildActionChip(
                        label = context.getString(R.string.secure_dns_test_single),
                        enabled = !isTesting,
                        textColor = palette.textAccent,
                    ) {
                        startTestForItem(item)
                    }
                    actionsRow.addView(testBtn)

                    if (!item.builtIn) {
                        val editBtn = buildActionChip(
                            label = context.getString(R.string.secure_dns_edit),
                            enabled = true,
                            textColor = textSecondary,
                        ) {
                            promptEndpointDialog(editingIndex = index)
                        }
                        actionsRow.addView(editBtn)

                        val deleteBtn = buildActionChip(
                            label = context.getString(R.string.secure_dns_delete),
                            enabled = true,
                            textColor = dangerColor,
                        ) {
                            runningJobs.remove(item.id)?.cancel()
                            testStates.remove(item.id)
                            draft.removeAt(index)
                            renderList()
                        }
                        actionsRow.addView(deleteBtn)
                    }

                    card.addView(actionsRow, LinearLayout.LayoutParams(-1, -2))

                    listContainer.addView(
                        card,
                        LinearLayout.LayoutParams(-1, -2).apply {
                            bottomMargin = context.dp(8)
                        }
                    )
                }
            }
        }

        renderList()

        // ── 底部取消 / 保存栏 ────────────────────────────────────────────
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, context.dp(8), 0, 0)
        }

        val cancelBtn = TextView(context).apply {
            text = context.getString(R.string.secure_dns_cancel)
            textSize = 14.5f
            gravity = Gravity.CENTER
            setTextColor(textSecondary)
            setPadding(0, context.dp(12), 0, context.dp(12))
            background = GradientDrawable().apply {
                cornerRadius = context.dpF(12f)
                setColor(cardFill)
                setStroke(context.hairlinePx(), palette.cardHairline)
            }
            setOnClickListener { sheet.dismiss() }
        }
        footer.addView(
            cancelBtn,
            LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = context.dp(10)
            }
        )

        val saveBtn = TextView(context).apply {
            text = context.getString(R.string.secure_dns_save)
            textSize = 14.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(palette.onPrimary)
            setPadding(0, context.dp(12), 0, context.dp(12))
            background = GradientDrawable().apply {
                cornerRadius = context.dpF(12f)
                setColor(palette.primary)
            }
            setOnClickListener { onSaveClicked() }
        }
        footer.addView(saveBtn, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(footer, LinearLayout.LayoutParams(-1, -2))

        val targetSheetHeight = (
            context.resources.displayMetrics.heightPixels -
                SystemBarMetrics.statusBarHeight(context) -
                SystemBarMetrics.toolbarHeight(context)
            ).coerceAtLeast(context.dp(360))
        sheet.setSheetContent(root)
        sheet.setOnShowListener {
            sheet.behavior.maxHeight = targetSheetHeight
            sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { bs ->
                bs.layoutParams = bs.layoutParams.apply { height = targetSheetHeight }
            }
            (root.parent as? View)?.let { surface ->
                surface.layoutParams = surface.layoutParams.apply { height = targetSheetHeight }
            }
            root.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        sheet.setOnDismissListener {
            sheetAlive = false
            runningJobs.values.forEach { it.cancel() }
            runningJobs.clear()
            scope.cancel()
        }
        sheet.show()
        return sheet
    }

    private fun isSimplifiedChinese(context: Context): Boolean {
        val locale = ConfigurationCompat.getLocales(context.resources.configuration)[0]
            ?: Locale.getDefault()
        if (locale.language != "zh") return false
        return locale.script != "Hant" && locale.country !in setOf("TW", "HK", "MO")
    }

    /** 窄屏或大字体下允许操作按钮自动换行的流式布局。 */
    private class WrapActionLayout(
        context: Context,
        private val hGap: Int,
        private val vGap: Int,
    ) : ViewGroup(context) {

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxWidth = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
            val unlimited = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            var rowWidth = 0
            var rowHeight = 0
            var totalHeight = paddingTop + paddingBottom
            var usedMaxWidth = 0

            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == GONE) continue
                child.measure(unlimited, unlimited)
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                val needed = if (rowWidth == 0) cw else rowWidth + hGap + cw
                if (maxWidth > 0 && rowWidth > 0 && needed > maxWidth) {
                    totalHeight += rowHeight + vGap
                    usedMaxWidth = maxOf(usedMaxWidth, rowWidth)
                    rowWidth = cw
                    rowHeight = ch
                } else {
                    rowWidth = needed
                    rowHeight = maxOf(rowHeight, ch)
                }
            }
            if (rowHeight > 0) {
                totalHeight += rowHeight
                usedMaxWidth = maxOf(usedMaxWidth, rowWidth)
            }
            setMeasuredDimension(
                resolveSize(usedMaxWidth + paddingLeft + paddingRight, widthMeasureSpec),
                resolveSize(totalHeight, heightMeasureSpec),
            )
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val maxWidth = (r - l) - paddingLeft - paddingRight
            var x = paddingLeft
            var y = paddingTop
            var rowHeight = 0

            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == GONE) continue
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                if (x > paddingLeft && x - paddingLeft + cw > maxWidth) {
                    x = paddingLeft
                    y += rowHeight + vGap
                    rowHeight = 0
                }
                child.layout(x, y, x + cw, y + ch)
                x += cw + hGap
                rowHeight = maxOf(rowHeight, ch)
            }
        }
    }
}
