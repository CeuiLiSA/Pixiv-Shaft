package ceui.pixiv.ui.prime

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.network.ShaftApiV2
import ceui.lisa.network.ShaftApiV2Client
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.ui.recommend.AI_ONLY
import ceui.pixiv.ui.recommend.NOVEL_LENGTH_LONG
import ceui.pixiv.ui.recommend.NOVEL_LENGTH_MEDIUM
import ceui.pixiv.ui.recommend.NOVEL_LENGTH_SHORT
import ceui.pixiv.ui.recommend.RankType
import ceui.pixiv.ui.search.v3.V3BottomSheetBase
import ceui.pixiv.ui.usage.PlanEntitlements
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.ripple
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.google.android.flexbox.FlexWrap
import com.google.android.flexbox.FlexboxLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Advanced V3 Filter Sheet for V2 `/api/v1/discover/most-bookmarked?q=...` search.
 *
 * Enforces every backend invariant visually and structurally:
 * - `ai` (`exclude` / `only`) is ONLY shown for `illust` / `manga` (hidden & cleared for `novel`);
 * - `length` (`short` / `medium` / `long`, PRO) is ONLY shown for `novel`;
 * - `month` (PRO) and `year` (MAX) are strictly mutually exclusive — picking one clears the other!
 * - `tag` (PRO) validates 1–64 UTF-16 code units without control characters.
 */
@AndroidEntryPoint
class CorpusV2FilterSheet : V3BottomSheetBase() {

    @Inject lateinit var analytics: Analytics

    @Inject lateinit var entitlements: PlanEntitlements

    interface Host {
        fun onApplyV2AdvancedFilters(
            ai: String?,
            length: String?,
            tag: String?,
            month: String?,
            year: String?,
        )
    }

    override val maxHeightFraction: Float = 0.88f

    private var workType: String = RankType.ILLUST
    private var selectedAi: String? = null
    private var selectedLength: String? = null
    private var selectedMonth: String? = null
    private var selectedYear: String? = null
    private var initialTag: String = ""

    private var months: List<ShaftApiV2.MonthBucket> = emptyList()
    private var years: List<ShaftApiV2.YearBucket> = emptyList()
    private var loadingMonths = false
    private var loadingYears = false
    private var monthsError = false
    private var yearsError = false

    private lateinit var aiFlow: FlexboxLayout
    private lateinit var lengthFlow: FlexboxLayout
    private lateinit var tagInput: EditText
    private lateinit var tagError: TextView
    private lateinit var timeModeFlow: FlexboxLayout
    private lateinit var timeBucketsFlow: FlexboxLayout
    private lateinit var timeLoading: ProgressBar

    private var timeMode: TimeMode = TimeMode.ANY

    private enum class TimeMode { ANY, MONTH, YEAR }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val args = arguments ?: Bundle()
        workType = args.getString(ARG_TYPE) ?: RankType.ILLUST
        val source = savedInstanceState ?: args
        selectedAi = source.getString(ARG_AI)?.takeIf { workType != RankType.NOVEL }
        selectedLength = source.getString(ARG_LENGTH)?.takeIf { workType == RankType.NOVEL }
        selectedMonth = source.getString(ARG_MONTH)
        selectedYear = if (selectedMonth.isNullOrBlank()) source.getString(ARG_YEAR) else null
        initialTag = source.getString(ARG_TAG).orEmpty()
        val savedMode = savedInstanceState?.getString(STATE_TIME_MODE)
            ?.let { runCatching { TimeMode.valueOf(it) }.getOrNull() }
        timeMode = savedMode ?: when {
            !selectedMonth.isNullOrBlank() -> TimeMode.MONTH
            !selectedYear.isNullOrBlank() -> TimeMode.YEAR
            else -> TimeMode.ANY
        }
        if (savedInstanceState == null) {
            analytics.corpusFilter(
                scope = Analytics.CorpusScope.WORKS,
                key = Analytics.CorpusFilterKey.ADVANCED_SHEET,
                value = Analytics.CorpusFilterValue.OPEN,
                currentTier = entitlements.currentCorpusUserTier(),
                method = Analytics.CorpusFilterMethod.SHEET,
            )
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(ARG_AI, selectedAi)
        outState.putString(ARG_LENGTH, selectedLength)
        outState.putString(ARG_MONTH, selectedMonth)
        outState.putString(ARG_YEAR, selectedYear)
        outState.putString(STATE_TIME_MODE, timeMode.name)
        if (::tagInput.isInitialized) {
            outState.putString(ARG_TAG, tagInput.text?.toString().orEmpty())
        }
    }

    override fun onStart() {
        super.onStart()
        val sheet = dialog?.findViewById<View>(
            com.google.android.material.R.id.design_bottom_sheet,
        ) ?: return
        BottomSheetBehavior.from(sheet).maxWidth = requireContext().dp(560)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        val palette = V3Palette.from(ctx)
        val pageBg = ctx.color(R.color.v3_bg)

        // V3BottomSheetBase 将 design_bottom_sheet 置透明并覆写 root 的 bottom padding 为 systemBars|ime，
        // 故由单层 root 自绘 28dp 顶部圆角 v3_bg 实底，各子区块自带水平留白，底按钮自带 20dp bottomMargin。
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            background = GradientDrawable().apply {
                val r = ctx.dpF(28f)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(pageBg)
            }
            clipToOutline = true
        }
        val dragHandle = View(ctx).apply {
            background = shape(ctx.dpF(2f), palette.cardHairline)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(
            dragHandle,
            LinearLayout.LayoutParams(ctx.dp(36), ctx.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = ctx.dp(10)
                bottomMargin = ctx.dp(4)
            },
        )

        // Header
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(20), 0, ctx.dp(12), 0)
            addView(
                ctx.label(ctx.getString(R.string.corpus_search_filter_sheet_title), 20f, 700, ctx.color(R.color.v3_text_1)),
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            addView(
                ctx.label(ctx.getString(R.string.corpus_filter_reset), 13.5f, 600, palette.textAccent).apply {
                    gravity = Gravity.CENTER
                    minHeight = ctx.dp(44)
                    setPadding(ctx.dp(10), 0, ctx.dp(10), 0)
                    background = ctx.ripple(null, shape(ctx.dpF(12f), Color.WHITE))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { v ->
                        WitHaptics.tick(v)
                        analytics.corpusFilter(
                            scope = Analytics.CorpusScope.WORKS,
                            key = Analytics.CorpusFilterKey.ADVANCED_SHEET,
                            value = Analytics.CorpusFilterValue.RESET,
                            currentTier = entitlements.currentCorpusUserTier(),
                            method = Analytics.CorpusFilterMethod.SHEET,
                        )
                        selectedAi = null
                        selectedLength = null
                        selectedMonth = null
                        selectedYear = null
                        timeMode = TimeMode.ANY
                        tagInput.text?.clear()
                        tagError.isVisible = false
                        renderAll(palette)
                    }
                },
                LinearLayout.LayoutParams(-2, -2),
            )
            val closeBtn = ImageView(ctx).apply {
                setImageResource(R.drawable.ic_close_black_24dp)
                imageTintList = ColorStateList.valueOf(ctx.color(R.color.v3_text_2))
                setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(12))
                background = ctx.ripple(null, shape(ctx.dpF(999f), Color.WHITE))
                isClickable = true
                isFocusable = true
                contentDescription = ctx.getString(R.string.cancel)
                setOnClickListener { dismiss() }
            }
            addView(closeBtn, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
        }
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        val scroller = ScrollView(ctx).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
        }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(8), ctx.dp(20), ctx.dp(12))
        }

        // 1. AI filter (illust / manga only)
        if (workType != RankType.NOVEL) {
            content.addView(sectionTitle(ctx, ctx.getString(R.string.corpus_search_filter_section_ai)))
            aiFlow = FlexboxLayout(ctx).apply { flexWrap = FlexWrap.WRAP }
            content.addView(aiFlow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) })
        } else {
            aiFlow = FlexboxLayout(ctx)
        }

        // 2. Novel length (novel only, PRO)
        if (workType == RankType.NOVEL) {
            content.addView(sectionTitle(ctx, ctx.getString(R.string.corpus_search_filter_section_length)))
            lengthFlow = FlexboxLayout(ctx).apply { flexWrap = FlexWrap.WRAP }
            content.addView(lengthFlow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) })
        } else {
            lengthFlow = FlexboxLayout(ctx)
        }

        // 3. Exact tag refinement (PRO)
        content.addView(
            sectionTitle(ctx, ctx.getString(R.string.corpus_search_filter_section_tag)),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(18) },
        )
        tagInput = EditText(ctx).apply {
            background = null
            setText(initialTag)
            hint = ctx.getString(R.string.corpus_search_filter_tag_hint)
            setTextColor(ctx.color(R.color.v3_text_1))
            setHintTextColor(ctx.color(R.color.v3_text_2))
            textSize = 14.5f
            typeface = ctx.v3Font(500)
            isSingleLine = true
            setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(12))
        }
        val tagCard = LinearLayout(ctx).apply {
            background = ctx.card(18)
            addView(tagInput, LinearLayout.LayoutParams(-1, -2))
        }
        content.addView(tagCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) })
        tagError = ctx.label("", 12f, 500, ctx.color(R.color.v3_danger)).apply { isVisible = false }
        content.addView(tagError, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(4) })

        // 4. Published time (Month PRO vs Year MAX — mutually exclusive)
        content.addView(
            sectionTitle(ctx, ctx.getString(R.string.corpus_search_filter_section_time)),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(18) },
        )
        timeModeFlow = FlexboxLayout(ctx).apply { flexWrap = FlexWrap.WRAP }
        content.addView(timeModeFlow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(8) })

        timeLoading = ProgressBar(ctx).apply { isVisible = false }
        content.addView(
            timeLoading,
            LinearLayout.LayoutParams(ctx.dp(24), ctx.dp(24)).apply {
                topMargin = ctx.dp(10)
                gravity = Gravity.CENTER_HORIZONTAL
            },
        )
        timeBucketsFlow = FlexboxLayout(ctx).apply { flexWrap = FlexWrap.WRAP }
        content.addView(timeBucketsFlow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dp(10) })

        scroller.addView(content, ViewGroup.LayoutParams(-1, -2))
        root.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f))

        // Apply primary pill
        val applyBtn = ctx.label(
            ctx.getString(R.string.corpus_search_filter_apply),
            15f,
            700,
            palette.onPrimary,
        ).apply {
            gravity = Gravity.CENTER
            minHeight = ctx.dp(50)
            setPadding(ctx.dp(20), ctx.dp(13), ctx.dp(20), ctx.dp(13))
            background = ctx.ripple(
                palette.pillPrimary(ctx.dpF(999f)),
                shape(ctx.dpF(999f), Color.WHITE),
            )
            isClickable = true
            isFocusable = true
            pressScale(0.97f)
            setOnClickListener { v ->
                WitHaptics.tick(v)
                commitFilters()
            }
        }
        root.addView(
            applyBtn,
            LinearLayout.LayoutParams(-1, -2).apply {
                marginStart = ctx.dp(20)
                marginEnd = ctx.dp(20)
                topMargin = ctx.dp(12)
                bottomMargin = ctx.dp(20)
            },
        )

        renderAll(palette)
        if (timeMode == TimeMode.MONTH) loadMonthsIfNeeded()
        if (timeMode == TimeMode.YEAR) loadYearsIfNeeded()
        return root
    }

    private fun sectionTitle(ctx: Context, text: CharSequence): TextView =
        ctx.label(text, 13.5f, 600, ctx.color(R.color.v3_text_2))

    private fun renderAll(palette: V3Palette) {
        val ctx = context ?: return
        if (workType != RankType.NOVEL) {
            aiFlow.removeAllViews()
            val aiOptions = listOf(
                null to ctx.getString(R.string.corpus_search_ai_all),
                "exclude" to ctx.getString(R.string.corpus_search_ai_exclude),
                AI_ONLY to ctx.getString(R.string.corpus_search_ai_only),
            )
            aiOptions.forEach { (key, label) ->
                aiFlow.addView(
                    choiceChip(ctx, palette, label, selectedAi == key) {
                        selectedAi = key
                        renderAll(palette)
                    },
                )
            }
        }

        if (workType == RankType.NOVEL) {
            lengthFlow.removeAllViews()
            val lenOptions = listOf(
                null to ctx.getString(R.string.corpus_search_length_all),
                NOVEL_LENGTH_SHORT to ctx.getString(R.string.corpus_search_length_short),
                NOVEL_LENGTH_MEDIUM to ctx.getString(R.string.corpus_search_length_medium),
                NOVEL_LENGTH_LONG to ctx.getString(R.string.corpus_search_length_long),
            )
            lenOptions.forEach { (key, label) ->
                lengthFlow.addView(
                    choiceChip(ctx, palette, label, selectedLength == key) {
                        selectedLength = key
                        renderAll(palette)
                    },
                )
            }
        }

        timeModeFlow.removeAllViews()
        val modes = listOf(
            TimeMode.ANY to ctx.getString(R.string.corpus_search_filter_time_any),
            TimeMode.MONTH to ctx.getString(R.string.corpus_search_filter_time_month),
            TimeMode.YEAR to ctx.getString(R.string.corpus_search_filter_time_year),
        )
        modes.forEach { (mode, label) ->
            timeModeFlow.addView(
                choiceChip(ctx, palette, label, timeMode == mode) {
                    timeMode = mode
                    when (mode) {
                        TimeMode.ANY -> {
                            selectedMonth = null
                            selectedYear = null
                        }
                        TimeMode.MONTH -> {
                            selectedYear = null
                            loadMonthsIfNeeded()
                        }
                        TimeMode.YEAR -> {
                            selectedMonth = null
                            loadYearsIfNeeded()
                        }
                    }
                    renderAll(palette)
                },
            )
        }

        renderTimeBuckets(palette)
    }

    private fun syncTimeLoadingVisibility() {
        timeLoading.isVisible = when (timeMode) {
            TimeMode.MONTH -> loadingMonths && months.isEmpty()
            TimeMode.YEAR -> loadingYears && years.isEmpty()
            TimeMode.ANY -> false
        }
    }

    private fun renderTimeBuckets(palette: V3Palette) {
        val ctx = context ?: return
        syncTimeLoadingVisibility()
        timeBucketsFlow.removeAllViews()
        when (timeMode) {
            TimeMode.ANY -> Unit
            TimeMode.MONTH -> {
                if (months.isEmpty() && !loadingMonths && monthsError) {
                    timeBucketsFlow.addView(
                        buildTimeRetryRow(ctx, palette) {
                            analytics.corpusFeedAction(
                                scope = Analytics.CorpusScope.WORKS,
                                action = Analytics.CorpusFeedAction.FILTER_BUCKETS_RETRY,
                                currentTier = entitlements.currentCorpusUserTier(),
                                method = Analytics.CorpusInteractionMethod.MONTH,
                            )
                            loadMonthsIfNeeded(force = true)
                        },
                    )
                    return
                }
                months.forEach { bucket ->
                    val active = selectedMonth == bucket.month
                    val label = "${bucket.month} (${FirstPartyApiSupport.formatCompactCount(bucket.count.toLong())})"
                    timeBucketsFlow.addView(
                        choiceChip(ctx, palette, label, active) {
                            selectedMonth = if (active) null else bucket.month
                            selectedYear = null
                            renderTimeBuckets(palette)
                        },
                    )
                }
            }
            TimeMode.YEAR -> {
                if (years.isEmpty() && !loadingYears && yearsError) {
                    timeBucketsFlow.addView(
                        buildTimeRetryRow(ctx, palette) {
                            analytics.corpusFeedAction(
                                scope = Analytics.CorpusScope.WORKS,
                                action = Analytics.CorpusFeedAction.FILTER_BUCKETS_RETRY,
                                currentTier = entitlements.currentCorpusUserTier(),
                                method = Analytics.CorpusInteractionMethod.YEAR,
                            )
                            loadYearsIfNeeded(force = true)
                        },
                    )
                    return
                }
                years.forEach { bucket ->
                    val active = selectedYear == bucket.year
                    val label = "${bucket.year} (${FirstPartyApiSupport.formatCompactCount(bucket.count.toLong())})"
                    timeBucketsFlow.addView(
                        choiceChip(ctx, palette, label, active) {
                            selectedYear = if (active) null else bucket.year
                            selectedMonth = null
                            renderTimeBuckets(palette)
                        },
                    )
                }
            }
        }
    }

    private fun buildTimeRetryRow(
        ctx: Context,
        palette: V3Palette,
        onRetry: () -> Unit,
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
        background = shape(ctx.dpF(14f), palette.alpha08, palette.cardHairline, ctx.hairlinePx())
        addView(
            ctx.label(ctx.getString(R.string.corpus_stats_unavailable), 12.5f, 500, ctx.color(R.color.v3_text_2)),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = ctx.dp(10) },
        )
        addView(
            ctx.label(ctx.getString(R.string.corpus_stats_retry), 12.5f, 700, palette.textAccent).apply {
                gravity = Gravity.CENTER
                minHeight = ctx.dp(36)
                setPadding(ctx.dp(12), ctx.dp(6), ctx.dp(12), ctx.dp(6))
                background = ctx.ripple(
                    palette.pillSecondary(ctx.dpF(999f), ctx.hairlinePx()),
                    shape(ctx.dpF(999f), Color.WHITE),
                )
                isClickable = true
                isFocusable = true
                pressScale(0.95f)
                setOnClickListener { v ->
                    WitHaptics.tick(v)
                    onRetry()
                }
            },
            LinearLayout.LayoutParams(-2, -2),
        )
        layoutParams = FlexboxLayout.LayoutParams(-1, -2)
    }

    private fun loadMonthsIfNeeded(force: Boolean = false) {
        if ((!force && months.isNotEmpty()) || loadingMonths) return
        loadingMonths = true
        monthsError = false
        syncTimeLoadingVisibility()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                months = ShaftApiV2Client.service.discoverMonths(type = workType).months.orEmpty()
                loadingMonths = false
                monthsError = false
                if (isAdded && view != null) {
                    renderTimeBuckets(V3Palette.from(requireContext()))
                }
            } catch (ce: CancellationException) {
                loadingMonths = false
                throw ce
            } catch (t: Throwable) {
                loadingMonths = false
                monthsError = true
                Timber.w(t, "discoverMonths failed")
                analytics.corpusFeedAction(
                    scope = Analytics.CorpusScope.WORKS,
                    action = Analytics.CorpusFeedAction.FILTER_BUCKETS_FAIL,
                    currentTier = entitlements.currentCorpusUserTier(),
                    method = Analytics.CorpusInteractionMethod.MONTH,
                    failureCause = t,
                )
                if (isAdded && view != null) {
                    renderTimeBuckets(V3Palette.from(requireContext()))
                }
            }
        }
    }

    private fun loadYearsIfNeeded(force: Boolean = false) {
        if ((!force && years.isNotEmpty()) || loadingYears) return
        loadingYears = true
        yearsError = false
        syncTimeLoadingVisibility()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                years = ShaftApiV2Client.service.discoverYears(type = workType).years.orEmpty()
                loadingYears = false
                yearsError = false
                if (isAdded && view != null) {
                    renderTimeBuckets(V3Palette.from(requireContext()))
                }
            } catch (ce: CancellationException) {
                loadingYears = false
                throw ce
            } catch (t: Throwable) {
                loadingYears = false
                yearsError = true
                Timber.w(t, "discoverYears failed")
                analytics.corpusFeedAction(
                    scope = Analytics.CorpusScope.WORKS,
                    action = Analytics.CorpusFeedAction.FILTER_BUCKETS_FAIL,
                    currentTier = entitlements.currentCorpusUserTier(),
                    method = Analytics.CorpusInteractionMethod.YEAR,
                    failureCause = t,
                )
                if (isAdded && view != null) {
                    renderTimeBuckets(V3Palette.from(requireContext()))
                }
            }
        }
    }

    private fun choiceChip(
        ctx: Context,
        palette: V3Palette,
        text: CharSequence,
        selected: Boolean,
        onClick: () -> Unit,
    ): TextView = ctx.label(
        text,
        12.5f,
        if (selected) 700 else 500,
        if (selected) palette.textAccent else ctx.color(R.color.v3_text_2),
    ).apply {
        fontFeatureSettings = "tnum"
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(ctx.dp(12), ctx.dp(7), ctx.dp(12), ctx.dp(7))
        val fill = if (selected) palette.alpha20 else palette.alpha08
        val stroke = if (selected) palette.alpha30 else palette.cardHairline
        background = ctx.ripple(
            shape(ctx.dpF(999f), fill, stroke, ctx.hairlinePx()),
            shape(ctx.dpF(999f), Color.WHITE),
        )
        isClickable = true
        isFocusable = true
        pressScale(0.95f)
        setOnClickListener { v ->
            WitHaptics.selection(v)
            onClick()
        }
        layoutParams = FlexboxLayout.LayoutParams(-2, -2).apply {
            marginEnd = ctx.dp(8)
            bottomMargin = ctx.dp(8)
        }
    }

    private fun commitFilters() {
        val ctx = context ?: return
        val rawTag = tagInput.text?.toString()?.trim().orEmpty()
        viewLifecycleOwner.lifecycleScope.launch {
            val cleanTag = if (rawTag.isEmpty()) {
                null
            } else {
                when (val check = FirstPartyApiSupport.validateQueryOffMain(rawTag, FirstPartyApiSupport.V2_MAX_QUERY_CHARS)) {
                    is FirstPartyQueryValidation.Valid -> check.query
                    is FirstPartyQueryValidation.TooLong -> {
                        tagError.text = ctx.getString(R.string.corpus_search_error_too_long, check.maxChars)
                        tagError.isVisible = true
                        return@launch
                    }
                    FirstPartyQueryValidation.InvalidCharacters -> {
                        tagError.text = ctx.getString(R.string.corpus_search_error_invalid)
                        tagError.isVisible = true
                        return@launch
                    }
                    is FirstPartyQueryValidation.Withheld -> {
                        tagError.text = ctx.getString(R.string.corpus_channel_editor_error_withheld)
                        tagError.isVisible = true
                        return@launch
                    }
                    FirstPartyQueryValidation.Empty -> null
                }
            }
            val finalMonth = if (timeMode == TimeMode.MONTH) selectedMonth else null
            val finalYear = if (timeMode == TimeMode.YEAR && finalMonth == null) selectedYear else null
            val host = parentFragment as? Host ?: activity as? Host
            host?.onApplyV2AdvancedFilters(
                ai = selectedAi.takeIf { workType != RankType.NOVEL },
                length = selectedLength.takeIf { workType == RankType.NOVEL },
                tag = cleanTag,
                month = finalMonth,
                year = finalYear,
            )
            dismissAllowingStateLoss()
        }
    }

    companion object {
        private const val TAG = "CorpusV2FilterSheet"
        private const val ARG_TYPE = "v2_type"
        private const val ARG_AI = "v2_ai"
        private const val ARG_LENGTH = "v2_length"
        private const val ARG_TAG = "v2_tag"
        private const val ARG_MONTH = "v2_month"
        private const val ARG_YEAR = "v2_year"
        private const val STATE_TIME_MODE = "state_v2_time_mode"

        fun show(
            fm: FragmentManager,
            type: String,
            ai: String?,
            length: String?,
            tag: String?,
            month: String?,
            year: String?,
        ) {
            if (fm.isStateSaved || fm.findFragmentByTag(TAG) != null) return
            CorpusV2FilterSheet().apply {
                arguments = bundleOf(
                    ARG_TYPE to type,
                    ARG_AI to ai,
                    ARG_LENGTH to length,
                    ARG_TAG to tag,
                    ARG_MONTH to month,
                    ARG_YEAR to year,
                )
            }.show(fm, TAG)
        }
    }
}
