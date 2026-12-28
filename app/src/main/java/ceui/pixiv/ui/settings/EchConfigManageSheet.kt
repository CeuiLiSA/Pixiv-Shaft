package ceui.pixiv.ui.settings

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.widget.NestedScrollView
import ceui.lisa.R
import ceui.lisa.http.CronetEchConfigStore
import ceui.lisa.http.CronetEchCoordinator
import ceui.lisa.http.CronetEchManager
import ceui.lisa.http.DnsWireCodec
import ceui.lisa.http.SystemDnsEchResolver
import ceui.lisa.utils.Common
import ceui.lisa.utils.SystemBarMetrics
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.witstudio.dialog.WitBottomSheet
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogView
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * 试验性 · ECH（Encrypted Client Hello）配置管理与链路诊断 BottomSheet：
 * - 查看 / 复制当前生效或缓存的 RFC 9849 `ECHConfigList`（含结构化人类可读解析与 Base64）；
 * - 手动导入（支持 Base64 / Base64URL / Hex）并校验后立即热同步到原生 Hook 与 Cronet；
 * - 测试专用 TCP 路径 `retry_configs` 换取（含 `config_id` 错配强测）；
 * - 测试系统 DNS `TYPE_HTTPS(65)`（`DnsResolver` + Raw UDP:53）获取并回显完整轨迹。
 */
object EchConfigManageSheet {

    private sealed class EchoState {
        data object Idle : EchoState()
        data class Running(val message: String) : EchoState()
        data class ManualImported(
            val bytes: ByteArray,
            val applyResult: CronetEchCoordinator.ApplyConfigResult,
        ) : EchoState()

        data class ConfigUnchanged(val bytes: ByteArray, val fallbackPlainQuic: Boolean) : EchoState()

        data class ResetToSeed(
            val applyResult: CronetEchCoordinator.ApplyConfigResult,
        ) : EchoState()

        data class TcpTestCompleted(
            val result: CronetEchCoordinator.TcpExchangeTestResult,
        ) : EchoState()

        data class SystemDnsCompleted(
            val result: SystemDnsEchResolver.ProbeResult,
            val currentBytes: ByteArray,
        ) : EchoState()

        data class AppliedFetched(
            val source: String,
            val bytes: ByteArray,
        ) : EchoState()
    }

    @JvmStatic
    fun show(context: Context, onUpdated: Runnable? = null): WitBottomSheet {
        val sheet = WitBottomSheet(context)
        val palette = V3Palette.from(context)
        val scope = CoroutineScope(
            Dispatchers.Main.immediate + SupervisorJob() + CoroutineName("ech-config-manage"),
        )
        val sheetAlive = AtomicBoolean(true)
        var runningJob: Job? = null

        val surfaceColor = context.color(R.color.v3_bg)
        val cardFill = ColorUtils.compositeColors(context.color(R.color.v3_surface_3), surfaceColor)
        val dangerColor = ContextCompat.getColor(context, R.color.v3_danger)
        val greenColor = ContextCompat.getColor(context, R.color.v3_green)
        val textPrimary = context.color(R.color.v3_text_1)
        val textSecondary = context.color(R.color.v3_text_2)
        val textTertiary = context.color(R.color.v3_text_3)

        var snapshot = initialFallbackSnapshot(context)
        var echoState: EchoState = EchoState.Idle

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(16), context.dp(4), context.dp(16), context.dp(12))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, context.dp(10))
        }
        val titleView = TextView(context).apply {
            text = context.getString(R.string.ech_sheet_title)
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPrimary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        header.addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        val contentContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scrollView = NestedScrollView(context).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        scrollView.addView(contentContainer, LinearLayout.LayoutParams(-1, -2))
        root.addView(scrollView, LinearLayout.LayoutParams(-1, 0, 1f))

        fun isBusy(): Boolean = echoState is EchoState.Running

        fun buildCard(): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
            background = GradientDrawable().apply {
                cornerRadius = context.dpF(14f)
                setColor(cardFill)
                setStroke(context.hairlinePx(), palette.cardHairline)
            }
        }

        fun buildSectionTitle(textStr: String): TextView = TextView(context).apply {
            text = textStr
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPrimary)
        }

        fun buildActionChip(
            label: String,
            enabled: Boolean = true,
            fillColor: Int = Color.TRANSPARENT,
            textColor: Int = textSecondary,
            strokeColor: Int = palette.cardHairline,
            onClick: () -> Unit,
        ): View {
            val touchSize = context.dp(48)
            val pill = TextView(context).apply {
                text = label
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                alpha = if (enabled) 1f else 0.4f
                setTextColor(textColor)
                setPadding(context.dp(12), context.dp(7), context.dp(12), context.dp(7))
                background = GradientDrawable().apply {
                    cornerRadius = context.dpF(10f)
                    setColor(fillColor)
                    if (strokeColor != Color.TRANSPARENT) {
                        setStroke(context.hairlinePx(), strokeColor)
                    }
                }
            }
            return FrameLayout(context).apply {
                minimumWidth = touchSize
                minimumHeight = touchSize
                isEnabled = enabled
                contentDescription = label
                addView(pill, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
                if (enabled) {
                    setOnClickListener { onClick() }
                }
            }
        }

        lateinit var renderContent: () -> Unit

        fun refreshSnapshotAsync() {
            scope.launch {
                val loaded = runCatching {
                    withContext(Dispatchers.IO) {
                        CronetEchManager.getConfigSnapshot(context)
                    }
                }.getOrNull()
                if (!sheetAlive.get() || loaded == null) return@launch
                snapshot = loaded
                renderContent()
            }
        }

        fun applyConfigAndEcho(bytes: ByteArray, source: String) {
            runningJob?.cancel()
            runningJob = scope.launch {
                val applied = withContext(Dispatchers.IO) {
                    CronetEchManager.applyConfig(context, bytes, source)
                }
                if (!sheetAlive.get()) return@launch
                snapshot = withContext(Dispatchers.IO) { CronetEchManager.getConfigSnapshot(context) }
                if (!sheetAlive.get()) return@launch
                if (applied != null && applied.applied) {
                    echoState = when {
                        !applied.updated -> EchoState.ConfigUnchanged(bytes, snapshot.fallbackPlainQuic)
                        source == CronetEchConfigStore.SOURCE_MANUAL_IMPORT -> EchoState.ManualImported(bytes, applied)
                        else -> EchoState.AppliedFetched(source, bytes)
                    }
                    if (applied.updated) onUpdated?.run()
                }
                renderContent()
            }
        }

        fun promptManualImport(initialInput: String = "", initialError: String? = null) {
            val builder = EchImportDialogBuilder(context, initialError)
            builder.setTitle(R.string.ech_import_title)
                .setPlaceholder(context.getString(R.string.ech_import_hint))
                .setDefaultText(initialInput)
                .setInputType(
                    InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                )
                .addAction(R.string.string_142) { dialog, _ -> dialog.dismiss() }
                .addAction(R.string.sure) { dialog, _ ->
                    val raw = builder.editText.text?.toString()?.trim().orEmpty()
                    if (raw.isEmpty()) {
                        builder.showError(context.getString(R.string.ech_import_error_empty))
                        return@addAction
                    }
                    val decoded = CronetEchConfigStore.decodeUserInput(raw)
                    if (decoded == null) {
                        builder.showError(context.getString(R.string.ech_import_error_invalid))
                        return@addAction
                    }
                    dialog.dismiss()
                    applyConfigAndEcho(decoded, CronetEchConfigStore.SOURCE_MANUAL_IMPORT)
                }
                .create()
                .show()
        }

        fun resetToSeed() {
            if (isBusy()) return
            runningJob?.cancel()
            runningJob = scope.launch {
                val res = withContext(Dispatchers.IO) {
                    CronetEchManager.resetToSeed(context)
                }
                if (!sheetAlive.get()) return@launch
                snapshot = withContext(Dispatchers.IO) { CronetEchManager.getConfigSnapshot(context) }
                if (!sheetAlive.get()) return@launch
                if (res != null) {
                    echoState = EchoState.ResetToSeed(res)
                    onUpdated?.run()
                }
                Common.showToast(context.getString(R.string.ech_reset_seed_done))
                renderContent()
            }
        }

        fun startExchangeTest(useQuic: Boolean, forceRetryProbe: Boolean) {
            if (isBusy()) return
            runningJob?.cancel()
            val transportLabel = if (useQuic) "QUIC" else "TCP"
            val edgeIp = ceui.lisa.http.CronetInterceptor.getActiveEdgeIp()
            echoState = EchoState.Running(
                context.getString(
                    R.string.ech_test_running_exchange,
                    edgeIp,
                    transportLabel,
                ),
            )
            renderContent()
            lateinit var jobRef: Job
            jobRef = scope.launch {
                try {
                    val result = runInterruptible(Dispatchers.IO) {
                        if (useQuic) {
                            CronetEchManager.testQuicExchange(
                                context = context,
                                forceRetryProbe = forceRetryProbe,
                                cancelCheck = { !sheetAlive.get() || !isActive },
                            )
                        } else {
                            CronetEchManager.testTcpExchange(
                                context = context,
                                forceRetryProbe = forceRetryProbe,
                                cancelCheck = { !sheetAlive.get() || !isActive },
                            )
                        }
                    }
                    if (!sheetAlive.get()) return@launch
                    if (result == null) {
                        echoState = EchoState.Idle
                        renderContent()
                        return@launch
                    }
                    snapshot = withContext(Dispatchers.IO) { CronetEchManager.getConfigSnapshot(context) }
                    if (!sheetAlive.get()) return@launch
                    echoState = EchoState.TcpTestCompleted(result)
                    if (result.appliedToRuntime) {
                        onUpdated?.run()
                    }
                    renderContent()
                } catch (_: CancellationException) {
                    // Dismissed or superseded
                } catch (t: Throwable) {
                    if (!sheetAlive.get()) return@launch
                    echoState = EchoState.TcpTestCompleted(
                        CronetEchCoordinator.TcpExchangeTestResult(
                            outcome = CronetEchCoordinator.TcpExchangeOutcomeKind.REQUEST_FAILED,
                            edgeIp = edgeIp,
                            forceRetryProbe = forceRetryProbe,
                            httpCode = null,
                            protocol = null,
                            elapsedMs = 0L,
                            previousBytes = snapshot.configBytes,
                            capturedBytes = null,
                            updated = false,
                            appliedToRuntime = false,
                            matchesCurrent = false,
                            error = t.message ?: t.javaClass.simpleName,
                            useQuic = useQuic,
                        ),
                    )
                    renderContent()
                } finally {
                    if (runningJob === jobRef) {
                        runningJob = null
                    }
                }
            }
            runningJob = jobRef
        }

        fun startSystemDnsTest() {
            if (isBusy()) return
            runningJob?.cancel()
            echoState = EchoState.Running(context.getString(R.string.ech_test_running_dns))
            renderContent()
            lateinit var jobRef: Job
            jobRef = scope.launch {
                try {
                    val result = runInterruptible(Dispatchers.IO) {
                        CronetEchManager.testSystemDns(
                            context = context,
                            cancelCheck = { !sheetAlive.get() || !isActive },
                        )
                    }
                    if (!sheetAlive.get()) return@launch
                    snapshot = withContext(Dispatchers.IO) { CronetEchManager.getConfigSnapshot(context) }
                    if (!sheetAlive.get()) return@launch
                    echoState = EchoState.SystemDnsCompleted(
                        result = result,
                        currentBytes = snapshot.configBytes,
                    )
                    renderContent()
                } catch (_: CancellationException) {
                    // Dismissed or superseded
                } catch (t: Throwable) {
                    if (!sheetAlive.get()) return@launch
                    echoState = EchoState.SystemDnsCompleted(
                        result = SystemDnsEchResolver.ProbeResult(
                            host = SystemDnsEchResolver.CLOUDFLARE_ECH_HOST,
                            echConfigList = null,
                            method = SystemDnsEchResolver.QueryMethod.NONE,
                            dnsServer = null,
                            dnsServersDiscovered = emptyList(),
                            elapsedMs = 0L,
                            attempts = emptyList(),
                            error = t.message ?: t.javaClass.simpleName,
                        ),
                        currentBytes = snapshot.configBytes,
                    )
                    renderContent()
                } finally {
                    if (runningJob === jobRef) {
                        runningJob = null
                    }
                }
            }
            runningJob = jobRef
        }

        renderContent = {
            contentContainer.removeAllViews()

            val statusCard = buildCard()
            statusCard.addView(buildSectionTitle(context.getString(R.string.ech_status_card_title)))

            val switchLine = TextView(context).apply {
                text = context.getString(
                    R.string.ech_status_line_switch,
                    context.getString(if (snapshot.tryEchEnabled) R.string.ech_status_on else R.string.ech_status_off),
                    context.getString(if (snapshot.directConnectEnabled) R.string.ech_status_on else R.string.ech_status_off),
                    context.getString(if (snapshot.nativeHooksAvailable) R.string.ech_status_hook_ready else R.string.ech_status_hook_unready),
                )
                textSize = 12.5f
                setTextColor(textSecondary)
            }
            statusCard.addView(
                switchLine,
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) },
            )

            val quicStatusLabel = when {
                snapshot.activeForQuic -> context.getString(R.string.ech_status_quic_active)
                snapshot.fallbackPlainQuic -> context.getString(R.string.ech_status_quic_fallback)
                else -> context.getString(R.string.ech_status_quic_idle)
            }
            val quicLine = TextView(context).apply {
                text = context.getString(
                    R.string.ech_status_line_quic,
                    quicStatusLabel,
                    snapshot.quicAcceptedCount,
                    snapshot.quicRejectedCount,
                    snapshot.tcpAcceptedCount,
                    snapshot.tcpRejectedCount,
                )
                textSize = 12.5f
                setTextColor(
                    when {
                        snapshot.activeForQuic -> greenColor
                        snapshot.fallbackPlainQuic -> dangerColor
                        else -> textSecondary
                    },
                )
            }
            statusCard.addView(
                quicLine,
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(4) },
            )

            if (!snapshot.tryEchEnabled || !snapshot.directConnectEnabled) {
                val hintTv = TextView(context).apply {
                    text = context.getString(R.string.ech_status_inactive_hint)
                    textSize = 12f
                    setTextColor(textSecondary)
                    setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
                    background = GradientDrawable().apply {
                        cornerRadius = context.dpF(10f)
                        setColor(palette.alpha08)
                    }
                }
                statusCard.addView(
                    hintTv,
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
                )
            }
            contentContainer.addView(
                statusCard,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(10) },
            )

            val currentCard = buildCard()
            currentCard.addView(buildSectionTitle(context.getString(R.string.ech_current_card_title)))

            val sourceLabel = formatSourceLabel(context, snapshot.source)
            val updatedLabel = formatUpdatedTime(context, snapshot.updatedAtMs)
            val metaTv = TextView(context).apply {
                text = context.getString(
                    R.string.ech_current_meta,
                    sourceLabel,
                    snapshot.configBytes.size,
                    updatedLabel,
                )
                textSize = 12.5f
                setTextColor(palette.textAccent)
            }
            currentCard.addView(
                metaTv,
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) },
            )

            val parsedText = formatParsedEchConfigList(context, snapshot.configBytes)
            val parsedTv = TextView(context).apply {
                text = parsedText
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(textPrimary)
                setTextIsSelectable(true)
                setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = context.dpF(10f)
                    setColor(surfaceColor)
                    setStroke(context.hairlinePx(), palette.cardHairline)
                }
            }
            currentCard.addView(
                parsedTv,
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
            )

            val b64Tv = TextView(context).apply {
                text = "Base64: ${snapshot.configBase64}"
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(textSecondary)
                setTextIsSelectable(true)
                setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = context.dpF(10f)
                    setColor(palette.alpha08)
                }
            }
            currentCard.addView(
                b64Tv,
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) },
            )

            val currentActions = WrapActionLayout(context, hGap = context.dp(4), vGap = context.dp(2)).apply {
                setPadding(0, context.dp(4), 0, 0)
            }
            currentActions.addView(
                buildActionChip(
                    label = context.getString(R.string.ech_btn_copy_base64),
                    fillColor = palette.alpha20,
                    textColor = palette.textAccent,
                    strokeColor = Color.TRANSPARENT,
                ) {
                    Common.copy(context, snapshot.configBase64)
                },
            )
            currentActions.addView(
                buildActionChip(
                    label = context.getString(R.string.ech_btn_copy_detail),
                ) {
                    val summary = buildString {
                        append(metaTv.text).append('\n')
                        append(parsedText).append('\n')
                        append("Base64: ").append(snapshot.configBase64).append('\n')
                        append("Hex: ").append(snapshot.configHex)
                    }
                    Common.copy(context, summary)
                },
            )
            currentActions.addView(
                buildActionChip(
                    label = context.getString(R.string.ech_btn_manual_import),
                    enabled = !isBusy(),
                    textColor = palette.textAccent,
                ) {
                    promptManualImport()
                },
            )
            currentActions.addView(
                buildActionChip(
                    label = context.getString(R.string.ech_btn_reset_seed),
                    enabled = !isBusy(),
                    textColor = textSecondary,
                ) {
                    resetToSeed()
                },
            )
            currentCard.addView(currentActions, LinearLayout.LayoutParams(-1, -2))

            contentContainer.addView(
                currentCard,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(10) },
            )

            val testCard = buildCard()
            testCard.addView(buildSectionTitle(context.getString(R.string.ech_test_card_title)))

            val busy = isBusy()
            val testActions = WrapActionLayout(context, hGap = context.dp(4), vGap = context.dp(2)).apply {
                setPadding(0, context.dp(6), 0, context.dp(4))
            }
            testActions.addView(
                buildActionChip(
                    label = context.getString(R.string.ech_btn_test_quic_exchange),
                    enabled = !busy,
                    fillColor = palette.primary,
                    textColor = palette.onPrimary,
                    strokeColor = Color.TRANSPARENT,
                ) {
                    startExchangeTest(useQuic = true, forceRetryProbe = false)
                },
            )
            testActions.addView(
                buildActionChip(
                    label = context.getString(R.string.ech_btn_test_quic_force_retry),
                    enabled = !busy,
                    fillColor = palette.alpha20,
                    textColor = palette.textAccent,
                    strokeColor = Color.TRANSPARENT,
                ) {
                    startExchangeTest(useQuic = true, forceRetryProbe = true)
                },
            )
            testActions.addView(
                buildActionChip(
                    label = context.getString(R.string.ech_btn_test_tcp_exchange),
                    enabled = !busy,
                    fillColor = palette.alpha20,
                    textColor = palette.textAccent,
                    strokeColor = Color.TRANSPARENT,
                ) {
                    startExchangeTest(useQuic = false, forceRetryProbe = false)
                },
            )
            testActions.addView(
                buildActionChip(
                    label = context.getString(R.string.ech_btn_test_tcp_force_retry),
                    enabled = !busy,
                    fillColor = palette.alpha20,
                    textColor = palette.textAccent,
                    strokeColor = Color.TRANSPARENT,
                ) {
                    startExchangeTest(useQuic = false, forceRetryProbe = true)
                },
            )
            testActions.addView(
                buildActionChip(
                    label = context.getString(R.string.ech_btn_test_system_dns),
                    enabled = !busy,
                    fillColor = palette.alpha20,
                    textColor = palette.textAccent,
                    strokeColor = Color.TRANSPARENT,
                ) {
                    startSystemDnsTest()
                },
            )
            testCard.addView(testActions, LinearLayout.LayoutParams(-1, -2))

            val echoView = buildEchoPanel(
                context = context,
                state = echoState,
                palette = palette,
                surfaceColor = surfaceColor,
                textPrimary = textPrimary,
                textSecondary = textSecondary,
                textTertiary = textTertiary,
                greenColor = greenColor,
                dangerColor = dangerColor,
                onApplyCandidate = { source, bytes ->
                    applyConfigAndEcho(bytes, source)
                },
            )
            testCard.addView(
                echoView,
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) },
            )

            contentContainer.addView(
                testCard,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(6) },
            )
        }

        renderContent()
        refreshSnapshotAsync()

        val closeBtn = TextView(context).apply {
            text = context.getString(R.string.sure)
            textSize = 14.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(palette.onPrimary)
            setPadding(0, context.dp(12), 0, context.dp(12))
            background = GradientDrawable().apply {
                cornerRadius = context.dpF(12f)
                setColor(palette.primary)
            }
            setOnClickListener { sheet.dismiss() }
        }
        root.addView(
            closeBtn,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
        )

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
            sheetAlive.set(false)
            runningJob?.cancel()
            scope.cancel()
            onUpdated?.run()
        }
        sheet.show()
        return sheet
    }

    private fun buildEchoPanel(
        context: Context,
        state: EchoState,
        palette: V3Palette,
        surfaceColor: Int,
        textPrimary: Int,
        textSecondary: Int,
        textTertiary: Int,
        greenColor: Int,
        dangerColor: Int,
        onApplyCandidate: (source: String, bytes: ByteArray) -> Unit,
    ): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
        }

        fun applyBoxBorder(accentColor: Int?) {
            box.background = GradientDrawable().apply {
                cornerRadius = context.dpF(12f)
                setColor(
                    if (accentColor != null) {
                        ColorUtils.compositeColors(ColorUtils.setAlphaComponent(accentColor, 18), surfaceColor)
                    } else {
                        surfaceColor
                    },
                )
                setStroke(
                    context.hairlinePx(),
                    accentColor?.let { ColorUtils.setAlphaComponent(it, 110) } ?: palette.cardHairline,
                )
            }
        }

        fun addHeadline(textStr: String, colorInt: Int) {
            box.addView(
                TextView(context).apply {
                    text = textStr
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(colorInt)
                },
                LinearLayout.LayoutParams(-1, -2),
            )
        }

        fun addDetail(textStr: String, colorInt: Int = textSecondary, mono: Boolean = false) {
            box.addView(
                TextView(context).apply {
                    text = textStr
                    textSize = 12f
                    if (mono) typeface = Typeface.MONOSPACE
                    setTextColor(colorInt)
                    setTextIsSelectable(true)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) },
            )
        }

        fun addCandidateActions(bytes: ByteArray, source: String, showApply: Boolean) {
            val row = WrapActionLayout(context, hGap = context.dp(6), vGap = context.dp(4)).apply {
                setPadding(0, context.dp(6), 0, 0)
            }
            val b64 = CronetEchConfigStore.encodeBase64(bytes)
            fun makePill(label: String, bg: Int, fg: Int, onClick: () -> Unit): View {
                val tv = TextView(context).apply {
                    text = label
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(fg)
                    setPadding(context.dp(12), context.dp(7), context.dp(12), context.dp(7))
                    background = GradientDrawable().apply {
                        cornerRadius = context.dpF(10f)
                        setColor(bg)
                        if (bg == Color.TRANSPARENT) {
                            setStroke(context.hairlinePx(), palette.cardHairline)
                        }
                    }
                }
                return FrameLayout(context).apply {
                    minimumWidth = context.dp(48)
                    minimumHeight = context.dp(48)
                    addView(tv, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
                    setOnClickListener { onClick() }
                }
            }
            if (showApply) {
                row.addView(
                    makePill(
                        label = context.getString(R.string.ech_btn_apply_fetched),
                        bg = palette.primary,
                        fg = palette.onPrimary,
                    ) { onApplyCandidate(source, bytes) },
                )
            }
            row.addView(
                makePill(
                    label = context.getString(R.string.ech_btn_copy_base64),
                    bg = Color.TRANSPARENT,
                    fg = palette.textAccent,
                ) { Common.copy(context, b64) },
            )
            box.addView(row, LinearLayout.LayoutParams(-1, -2))
        }

        when (state) {
            EchoState.Idle -> {
                applyBoxBorder(null)
                box.addView(
                    TextView(context).apply {
                        text = context.getString(R.string.ech_empty_result_placeholder)
                        textSize = 12f
                        setTextColor(textTertiary)
                    },
                    LinearLayout.LayoutParams(-1, -2),
                )
            }

            is EchoState.Running -> {
                applyBoxBorder(palette.textAccent)
                addHeadline(state.message, palette.textAccent)
            }

            is EchoState.ManualImported -> {
                applyBoxBorder(greenColor)
                addHeadline(
                    context.getString(
                        R.string.ech_import_success_echo,
                        state.bytes.size,
                        formatSourceLabel(context, state.applyResult.source),
                    ),
                    greenColor,
                )
                addDetail(
                    context.getString(
                        if (state.applyResult.needEngineRotate) {
                            R.string.ech_import_runtime_applied
                        } else {
                            R.string.ech_import_runtime_pending
                        },
                    ),
                    textSecondary,
                )
                addDetail(formatParsedEchConfigList(context, state.bytes), textPrimary, mono = true)
            }

            is EchoState.ConfigUnchanged -> {
                applyBoxBorder(null)
                addHeadline(context.getString(R.string.ech_config_unchanged), textPrimary)
                if (state.fallbackPlainQuic) {
                    addDetail(context.getString(R.string.ech_config_unchanged_fallback), textSecondary)
                }
                addDetail(formatParsedEchConfigList(context, state.bytes), textPrimary, mono = true)
            }

            is EchoState.ResetToSeed -> {
                applyBoxBorder(palette.textAccent)
                addHeadline(context.getString(R.string.ech_reset_seed_done), palette.textAccent)
                addDetail(formatParsedEchConfigList(context, state.applyResult.configBytes), textPrimary, mono = true)
            }

            is EchoState.AppliedFetched -> {
                applyBoxBorder(greenColor)
                addHeadline(
                    context.getString(
                        R.string.ech_apply_fetched_done,
                        formatSourceLabel(context, state.source),
                    ),
                    greenColor,
                )
                addDetail(formatParsedEchConfigList(context, state.bytes), textPrimary, mono = true)
            }

            is EchoState.TcpTestCompleted -> {
                val r = state.result
                val transportLabel = if (r.useQuic) "QUIC" else "TCP"
                val modeStr = context.getString(
                    if (r.forceRetryProbe) R.string.ech_test_tcp_mode_mismatched else R.string.ech_test_tcp_mode_current,
                )
                val httpStr = r.httpCode?.toString() ?: "-"
                val protoStr = r.protocol ?: "-"
                val meta = context.getString(
                    R.string.ech_test_exchange_meta,
                    r.edgeIp,
                    transportLabel,
                    modeStr,
                    httpStr,
                    protoStr,
                    r.elapsedMs,
                )
                when (r.outcome) {
                    CronetEchCoordinator.TcpExchangeOutcomeKind.RETRY_CONFIGS_CAPTURED -> {
                        applyBoxBorder(greenColor)
                        val headline = if (r.forceRetryProbe) {
                            val diffLabel = context.getString(
                                if (r.matchesCurrent) R.string.ech_test_tcp_probe_diff_same else R.string.ech_test_tcp_probe_diff_changed,
                            )
                            context.getString(
                                R.string.ech_test_exchange_result_captured_probe,
                                transportLabel,
                                diffLabel,
                            )
                        } else if (r.updated) {
                            context.getString(R.string.ech_test_exchange_result_captured_updated, transportLabel)
                        } else {
                            context.getString(R.string.ech_test_exchange_result_captured_same, transportLabel)
                        }
                        addHeadline(headline, greenColor)
                        addDetail(meta, textSecondary)
                        val captured = r.capturedBytes
                        if (captured != null) {
                            addDetail(formatParsedEchConfigList(context, captured), textPrimary, mono = true)
                            addDetail("Base64: ${CronetEchConfigStore.encodeBase64(captured)}", textSecondary, mono = true)
                            val candidateSource = if (r.useQuic) {
                                CronetEchConfigStore.SOURCE_QUIC_RETRY
                            } else {
                                CronetEchConfigStore.SOURCE_TCP_RETRY
                            }
                            addCandidateActions(
                                bytes = captured,
                                source = candidateSource,
                                showApply = !r.appliedToRuntime && !r.matchesCurrent,
                            )
                        }
                    }

                    CronetEchCoordinator.TcpExchangeOutcomeKind.ACCEPTED_WITHOUT_RETRY -> {
                        applyBoxBorder(palette.textAccent)
                        addHeadline(
                            context.getString(R.string.ech_test_exchange_result_accepted, transportLabel),
                            palette.textAccent,
                        )
                        addDetail(meta, textSecondary)
                        addDetail(formatParsedEchConfigList(context, r.previousBytes), textPrimary, mono = true)
                    }

                    CronetEchCoordinator.TcpExchangeOutcomeKind.REJECTED_NO_RETRY -> {
                        applyBoxBorder(dangerColor)
                        addHeadline(
                            context.getString(R.string.ech_test_exchange_result_rejected, transportLabel),
                            dangerColor,
                        )
                        addDetail(meta, textSecondary)
                        r.error?.let { addDetail(context.getString(R.string.ech_test_error_line, it), dangerColor) }
                    }

                    CronetEchCoordinator.TcpExchangeOutcomeKind.HOOKS_UNAVAILABLE -> {
                        applyBoxBorder(dangerColor)
                        addHeadline(context.getString(R.string.ech_test_tcp_result_hooks_unavail), dangerColor)
                        addDetail(meta, textSecondary)
                    }

                    CronetEchCoordinator.TcpExchangeOutcomeKind.REQUEST_FAILED -> {
                        applyBoxBorder(dangerColor)
                        addHeadline(
                            context.getString(R.string.ech_test_exchange_result_failed, transportLabel),
                            dangerColor,
                        )
                        addDetail(meta, textSecondary)
                        r.error?.let { addDetail(context.getString(R.string.ech_test_error_line, it), dangerColor) }
                    }
                }
            }

            is EchoState.SystemDnsCompleted -> {
                val r = state.result
                val methodLabel = when (r.method) {
                    SystemDnsEchResolver.QueryMethod.DNS_RESOLVER_API29 ->
                        context.getString(R.string.ech_test_dns_method_api29)

                    SystemDnsEchResolver.QueryMethod.RAW_UDP_DNS ->
                        context.getString(R.string.ech_test_dns_method_udp)

                    SystemDnsEchResolver.QueryMethod.NONE ->
                        context.getString(R.string.ech_test_dns_method_none)
                }
                val meta = context.getString(
                    R.string.ech_test_dns_meta,
                    r.host,
                    methodLabel,
                    r.dnsServer ?: "-",
                    r.elapsedMs,
                )
                val dnsList = if (r.dnsServersDiscovered.isEmpty()) "-" else r.dnsServersDiscovered.joinToString(", ")
                val bytes = r.echConfigList
                if (r.isSuccess && bytes != null) {
                    applyBoxBorder(greenColor)
                    val same = bytes.contentEquals(state.currentBytes)
                    val diffLabel = context.getString(
                        if (same) R.string.ech_test_tcp_probe_diff_same else R.string.ech_test_tcp_probe_diff_changed,
                    )
                    addHeadline(context.getString(R.string.ech_test_dns_result_success, diffLabel), greenColor)
                    addDetail(meta, textSecondary)
                    addDetail(context.getString(R.string.ech_test_dns_servers, dnsList), textSecondary)
                    if (r.attempts.isNotEmpty()) {
                        addDetail(formatDnsAttempts(context, r.attempts), textSecondary, mono = true)
                    }
                    addDetail(formatParsedEchConfigList(context, bytes), textPrimary, mono = true)
                    addDetail("Base64: ${CronetEchConfigStore.encodeBase64(bytes)}", textSecondary, mono = true)
                    addCandidateActions(
                        bytes = bytes,
                        source = CronetEchConfigStore.SOURCE_SYSTEM_DNS,
                        showApply = !same,
                    )
                } else {
                    applyBoxBorder(dangerColor)
                    addHeadline(context.getString(R.string.ech_test_dns_result_fail), dangerColor)
                    addDetail(meta, textSecondary)
                    addDetail(context.getString(R.string.ech_test_dns_servers, dnsList), textSecondary)
                    r.error?.let { addDetail(context.getString(R.string.ech_test_error_line, it), dangerColor) }
                    if (r.attempts.isNotEmpty()) {
                        addDetail(formatDnsAttempts(context, r.attempts), textSecondary, mono = true)
                    }
                }
            }
        }

        return box
    }

    private fun formatDnsAttempts(
        context: Context,
        attempts: List<SystemDnsEchResolver.AttemptDetail>,
    ): String = buildString {
        append(context.getString(R.string.ech_test_dns_attempts_header))
        for ((idx, item) in attempts.withIndex()) {
            append('\n')
            val statusMark = if (item.success) "OK" else "MISS"
            append("${idx + 1}. [$statusMark] ${item.target} (${item.elapsedMs} ms): ${item.detail}")
        }
    }

    @JvmStatic
    fun formatSourceLabel(context: Context, source: String): String = when (source) {
        CronetEchConfigStore.SOURCE_SEED -> context.getString(R.string.ech_source_seed)
        CronetEchConfigStore.SOURCE_QUIC_RETRY -> context.getString(R.string.ech_source_quic_retry)
        CronetEchConfigStore.SOURCE_TCP_RETRY -> context.getString(R.string.ech_source_tcp_retry)
        CronetEchConfigStore.SOURCE_TCP_CONFIRMED -> context.getString(R.string.ech_source_tcp_confirmed)
        CronetEchConfigStore.SOURCE_SYSTEM_DNS -> context.getString(R.string.ech_source_system_dns)
        CronetEchConfigStore.SOURCE_MANUAL_IMPORT -> context.getString(R.string.ech_source_manual)
        else -> source
    }

    private fun formatUpdatedTime(context: Context, updatedAtMs: Long): String {
        if (updatedAtMs <= 0L) return context.getString(R.string.ech_time_builtin_seed)
        return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(updatedAtMs))
    }

    @JvmStatic
    fun formatParsedEchConfigList(context: Context, bytes: ByteArray): String {
        val info = DnsWireCodec.inspectEchConfigList(bytes)
            ?: return context.getString(R.string.ech_parse_invalid)
        if (!info.valid || info.entries.isEmpty()) {
            return context.getString(R.string.ech_parse_invalid)
        }
        return buildString {
            append(context.getString(R.string.ech_parse_summary, info.entries.size))
            info.entries.forEachIndexed { idx, entry ->
                append('\n')
                if (entry.configId != null && entry.kemId != null && entry.publicName != null) {
                    val hpkeText = if (entry.cipherSuites.isEmpty()) {
                        "-"
                    } else {
                        entry.cipherSuites.joinToString(", ") { suite ->
                            "${DnsWireCodec.formatKdfName(suite.kdfId)}/${DnsWireCodec.formatAeadName(suite.aeadId)}"
                        }
                    }
                    append(
                        context.getString(
                            R.string.ech_parse_entry_v13,
                            idx + 1,
                            entry.version,
                            entry.configId,
                            entry.publicName,
                            entry.maxNameLength ?: 0,
                            DnsWireCodec.formatKemName(entry.kemId),
                            entry.publicKeyLength ?: 0,
                            hpkeText,
                            entry.extensionsLength ?: 0,
                        ),
                    )
                } else {
                    append(
                        context.getString(
                            R.string.ech_parse_entry_unknown,
                            idx + 1,
                            entry.version,
                            entry.rawLength,
                        ),
                    )
                }
            }
        }
    }

    private fun initialFallbackSnapshot(context: Context): CronetEchCoordinator.ConfigSnapshot {
        val stored = CronetEchManager.peekStoredConfig()
        val settings = runCatching {
            EntryPointAccessors.fromApplication(
                context.applicationContext ?: context,
                EchSettingsEntryPoint::class.java,
            ).settingsProvider().current()
        }.getOrNull()
        val tryEch = settings != null && settings.isTryEch
        val direct = settings != null && settings.isDirectConnect
        return CronetEchCoordinator.ConfigSnapshot(
            configBytes = stored.bytes,
            configBase64 = CronetEchConfigStore.encodeBase64(stored.bytes),
            configHex = CronetEchConfigStore.encodeHex(stored.bytes),
            source = stored.source,
            updatedAtMs = stored.updatedAtMs,
            tryEchEnabled = tryEch,
            directConnectEnabled = direct,
            nativeHooksAvailable = false,
            activeForQuic = false,
            fallbackPlainQuic = false,
            tcpAcceptedCount = 0L,
            tcpRejectedCount = 0L,
            quicAcceptedCount = 0L,
            quicRejectedCount = 0L,
            lastAccepted = false,
            lastIsQuic = false,
        )
    }

    private class EchImportDialogBuilder(
        context: Context,
        private val initialError: String?,
    ) : WitDialog.EditTextDialogBuilder(context) {

        private var errorView: TextView? = null

        fun showError(message: String?) {
            val tv = errorView ?: return
            if (message.isNullOrEmpty()) {
                tv.text = ""
                tv.visibility = View.GONE
            } else {
                tv.text = message
                tv.visibility = View.VISIBLE
            }
        }

        override fun onCreateContent(
            dialog: WitDialog,
            parent: WitDialogView,
            context: Context,
        ): View {
            val container = super.onCreateContent(dialog, parent, context) as LinearLayout
            editText.minLines = 3
            editText.maxLines = 6
            editText.typeface = Typeface.MONOSPACE
            editText.textSize = 12.5f

            val tv = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(ContextCompat.getColor(context, R.color.v3_danger))
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = TypedValue.applyDimension(
                        TypedValue.COMPLEX_UNIT_DIP,
                        8f,
                        context.resources.displayMetrics,
                    ).toInt()
                }
                layoutParams = lp
                if (initialError.isNullOrEmpty()) {
                    visibility = View.GONE
                } else {
                    text = initialError
                    visibility = View.VISIBLE
                }
            }
            errorView = tv
            container.addView(tv)

            editText.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (tv.visibility == View.VISIBLE) {
                        tv.visibility = View.GONE
                    }
                }
            })
            return container
        }
    }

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

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface EchSettingsEntryPoint {
    fun settingsProvider(): SettingsProvider
}
